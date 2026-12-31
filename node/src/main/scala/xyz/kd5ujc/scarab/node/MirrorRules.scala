// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node

import xyz.kd5ujc.scarab.plutus.PlutusBackend
import cats.{Eval, Monad, Monoid}
import cats.mtl.Raise
import cats.mtl.syntax.all.*
import cats.syntax.all.*
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.consensus.{
  BlockRules,
  ByronRules,
  Compute,
  ConsensusExtras,
  EpochStats,
  PraosConfig,
  ShelleyEntry
}
import xyz.kd5ujc.scarab.consensus.state.{
  EraHistory,
  MirrorClock,
  MirrorState,
  MirrorStep,
  Placement,
  ProtocolState,
  StateMirrorError
}
import xyz.kd5ujc.scarab.ledger.{
  AlonzoBlockDefect,
  ShelleyBlockDefect,
  Block,
  BlockFailure,
  ChainError,
  ConwayBlockDefect,
  Header,
  LedgerDefect,
  LedgerFailure,
  LedgerGlobals,
  Phase2,
  PlutusStats,
  PosixClock,
  Prepared,
  TxsTotals,
  ValidationError
}
import xyz.kd5ujc.scarab.ledger.era.{
  AlonzoBlock,
  AlonzoBlockError,
  Block as EraBlockOf,
  ContextsAhead,
  EraBlockBody,
  EraBlockHeader,
  EraTxError,
  PParams,
  PParamsError,
  PraosBlockHeader,
  ShelleyEraBlock,
  ShelleyGovStateRecord,
  TPraosBlockHeader
}
import xyz.kd5ujc.scarab.ledger.era.conway.{
  ConwayBlock,
  ConwayBlockError,
  ConwayBlockHeader,
  ConwayPParams
}
import xyz.kd5ujc.scarab.ledger.era.rules.{
  AllegraBlockRun,
  AlonzoBlockRun,
  AlonzoRuleDefect,
  BabbageBlockRun,
  BbodyEnv,
  ConwayBlockRun,
  ConwayPhase2,
  ConwayRuleDefect,
  DijkstraPhase2,
  EraBlockRun,
  EraPhase2,
  GovDefect,
  MaryBlockRun,
  ShelleyBbodyBlockRun,
  ShelleyBbodyState,
  ShelleyBlockRun,
  ShelleyRuleDefect,
  UtxoStateDefect
}
import xyz.kd5ujc.scarab.ledger.rules.{
  EraBlock,
  EraLedger,
  EraNes,
  FromByron,
  Globals,
  Handover,
  TickFailure
}
import xyz.kd5ujc.scarab.ledger.state.{
  Allegra,
  Alonzo,
  Babbage,
  Conway,
  EpochNo,
  EraTag,
  Mary,
  NewEpochState,
  Shelley,
  ShelleyBasedEra,
  UtxoTables,
  VocabError
}
import xyz.kd5ujc.scarab.node.read.MirrorEraRead
import xyz.kd5ujc.scarab.node.read.ChainRead.given
import xyz.kd5ujc.scarab.storage.UtxoStore
import xyz.kd5ujc.scarab.protocol.{DijkstraNotYet, Era, ReferenceBuild, StateLayout}
import xyz.kd5ujc.scarab.storage.LeiosStoreError
import xyz.kd5ujc.scarab.consensus.leios.TipCommittee
import xyz.kd5ujc.scarab.ledger.LeiosCertificationDefect
import xyz.kd5ujc.scarab.ledger.rules.contramap

/** Full block validation on the era-indexed state: the rules of [[NodeRules]] with the Haskell
  * ledger state in place of the node's flat one (design `ledger-mirror-step2.md` §4, J2.8).
  *
  * The chain's state is the mirror ([[MirrorState]]: the Haskell `ExtLedgerState` and the node's
  * bookkeeping). A block is applied as the hard-fork combinator applies it: the ledger state is
  * ticked to the block's slot (`Hfc.tick`: the translation into the era the chain has entered), the
  * header is validated against the ticked state (the envelope, the leader check against `nesPd`,
  * the operational certificate, the KES signature), the body is applied by the era's BBODY on the
  * ticked state, and the mirror is rebuilt with the tip, the state, the chain-dependent state and,
  * where the state is of a later era than the mirror's, its two telescopes extended into the era
  * ([[MirrorStep]]). Nothing is converted between the node's flat state and the mirror: the state
  * is the mirror from the first block to the last.
  *
  * The chain's Byron prefix is the Byron rules' ([[NodeRules.byronStep]]) on the Byron state the
  * mirror carries; its hand-over to Shelley is the reference's translation (`Handover`,
  * `translateToShelleyLedgerStateFromUtxo`), built from the Shelley genesis ([[FromByron]]).
  *
  * @param handOver
  *   what the Shelley genesis gives the state a chain enters Shelley with; none for a chain that
  *   starts in Shelley
  * @param byronParams
  *   the Byron parameters of the era history, where the telescopes are placed
  * @param plutus
  *   the Plutus backend of the blocks' scripts ([[PlutusBackend]]): their evaluation and their
  *   admission, with no default
  *
  * @param utxoStore
  *   The backing store of the UTxO set. Without one the state's set holds all of it.
  * @param afterBlock
  *   Called with each block's header, the state it was applied to and the state it produces (the
  *   node uses it to tell the verification pipeline which epoch nonce is current, and to write
  *   state digests).
  * @param compute
  *   Measures the pure rules; without one they are not timed.
  * @param dijkstraObserver
  *   The node's phase-2 observer of a Dijkstra block's batches (`--plutus-cases`,
  *   `DijkstraPhase2.Observation`), as `phase2Observer` is of the other eras' transactions: a
  *   Dijkstra transaction has no flat form for `Phase2.Observation` to hold.
  * @param leios
  *   The endorser-block store a certifying Dijkstra block's closure is read from, and the Leios
  *   committee kept for the epoch ([[MirrorRules.Leios]]); without one no closure is held, and a
  *   certifying block that passes its checks stops the node, as one whose closure is missing does.
  */
final class MirrorRules[F[_]: Monad](
    config: PraosConfig,
    globals: LedgerGlobals,
    byron: Option[ByronRules.Config],
    handOver: Option[FromByron],
    byronParams: EraHistory.ByronParams,
    plutus: PlutusBackend,
    phase2Observer: Option[MirrorRules.Phase2Observer] = None,
    utxoStore: Option[UtxoStore[F]] = None,
    afterBlock: Option[
      (Header, MirrorState, MirrorState) => Raise[F, xyz.kd5ujc.scarab.ledger.StorageError] ?=> F[
        Unit
      ]
    ] = None,
    compute: Option[Compute[F]] = None,
    parallelPlutus: Option[ParallelPlutus[F]] = None,
    leios: Option[MirrorRules.Leios[F]] = None,
    dijkstraObserver: Option[DijkstraPhase2.Observation => Unit] = None,
    ahead: MirrorRules.Ahead = MirrorRules.Ahead.none
) extends BlockRules[F, MirrorState]:

  private val cpu: Compute[F] = compute.getOrElse(Compute.inline[F])

  def apply(state: MirrorState, header: Header, raw: Bytes)(using
      Raise[F, ValidationError],
      Raise[F, xyz.kd5ujc.scarab.ledger.StorageError],
      Raise[F, xyz.kd5ujc.scarab.ledger.ChainError]
  ): F[MirrorState] = totalled(state, header, raw).map(_._1)

  /** [[apply]], with the totals of the transactions the block brought to the ledger, its own and
    * those of the endorser block it certifies, summed only if they are asked for (`applyBlock`,
    * ouroboros-consensus ee9649b0 `Ouroboros/Consensus/Storage/LedgerDB/Forker.hs:477-516`).
    */
  private[node] def totalled(state: MirrorState, header: Header, raw: Bytes)(using
      Raise[F, ValidationError],
      Raise[F, xyz.kd5ujc.scarab.ledger.StorageError],
      Raise[F, xyz.kd5ujc.scarab.ledger.ChainError]
  ): F[(MirrorState, Eval[TxsTotals])] =
    def run(
        s: MirrorState,
        prepared: Option[Prepared],
        dijkstra: MirrorDijkstra.Read,
        entered: MirrorRules.DijkstraCrossing => F[MirrorState] = c => c.after.pure[F]
    ): F[MirrorState] =
      val applied = parallelPlutus match
        case None =>
          cpu.timed(MirrorRules.stepLabel(s))(
            MirrorRules.applyBlock(
              s,
              header,
              raw,
              config,
              globals,
              byron,
              handOver,
              byronParams,
              plutus,
              phase2Observer,
              prepared,
              dijkstra,
              dijkstraObserver,
              ahead
            )
          )
        case Some(workers) =>
          cpu.timedF(MirrorRules.stepLabel(s))(
            MirrorRules.applyBlockWith[F](
              s,
              header,
              raw,
              config,
              globals,
              byron,
              handOver,
              byronParams,
              plutus,
              phase2Observer,
              prepared,
              dijkstra,
              dijkstraObserver,
              ahead
            )([A] => (body: Phase2.Program[A]) => workers(body))
          )
      applied
        .flatMap {
          case Left(stop) =>
            unmarked(stop) *> MirrorRules.raised[F, MirrorState](header, Left(stop))
          case Right(Left(failure)) => MirrorRules.raised[F, MirrorState](header, Right(failure))
          case Right(Right(accepted)) =>
            MirrorRules.DijkstraCrossing
              .of(s, accepted)
              .fold(accepted.pure[F])(entered)
              .flatTap(next => afterBlock.fold(().pure[F])(f => f(header, s, next)))
        }
    // The read set: what the block's transactions spend or reference, fetched before the pure
    // rules run (the rules then see a complete view of the entries they need).
    def backed(
        store: UtxoStore[F],
        inputs: Set[xyz.kd5ujc.scarab.ledger.TxIn],
        prepared: Option[Prepared],
        dijkstra: MirrorDijkstra.Read
    ): F[MirrorState] =
      val inByron = state.ledger(None).fold(_ => false, _.isEmpty)
      val wanted = state.utxo.missing(inputs)
      for
        // The block that enters Shelley replaces the genesis placeholder by the Byron UTxO, built
        // as a whole at stamp 0: a store that still holds the placeholder (written by a build
        // before the backing skipped Byron states) would treat those entries as stored. Start it
        // empty, so that every entry is written (see `UtxoBacking`).
        _ <- if inByron then store.reset else ().pure[F]
        fetched <-
          if wanted.isEmpty || inByron then
            Map.empty[xyz.kd5ujc.scarab.ledger.TxIn, xyz.kd5ujc.scarab.ledger.TxOut].pure[F]
          // what the store read ahead for this state, and the rest read now (`UtxoStore.readFor`)
          else store.readFor(state.utxo, wanted)
        // A block that enters Dijkstra upgrades the stored outputs its tick did not see, once the
        // rules have accepted it (`MirrorRules.DijkstraCrossing`), so a header or a body that
        // fails them never starts the pass over the store. The mempool, the forger and the local
        // state queries tick the state on their own: until the crossing block is applied, a state
        // they tick into Dijkstra reads the stored outputs with their Conway bytes.
        next <- run(
          MirrorStep.mapUtxo(state)(_.withResident(fetched)),
          prepared,
          dijkstra,
          MirrorRules.entered(store, _)
        )
        flushed <- store.flushed
      yield MirrorStep.mapUtxo(next)(_.settled(flushed))
    header match
      case h: Header.Shelley if MirrorRules.runsDijkstra(globals, h) =>
        dijkstraRead(state, h, raw).flatMap { (read, inputs) =>
          utxoStore
            .fold(run(state, None, read))(backed(_, inputs, None, read))
            .tupleRight(Eval.later(MirrorDijkstra.txsTotals(read)))
        }
      case h: Header.Shelley =>
        val layout = state.ext.layout.stateLayout
        val prepared =
          utxoStore.flatMap(_ => NodeRules.prepare(h, raw, config.verdicts, layout))
        utxoStore
          .fold(run(state, None, MirrorDijkstra.Read.none))(store =>
            backed(
              store,
              prepared.fold(Set.empty[xyz.kd5ujc.scarab.ledger.TxIn])(_.inputs),
              prepared,
              MirrorDijkstra.Read.none
            )
          )
          .tupleRight(
            Eval.later(
              prepared
                .orElse(NodeRules.decodeShelley(raw, layout))
                .foldMap(MirrorRules.txsTotals)
            )
          )
      case _ =>
        run(state, None, MirrorDijkstra.Read.none)
          .tupleRight(Eval.now(Monoid[TxsTotals].empty))

  /** Before the node stops for a certified endorser block that the store does not hold whole, the
    * store's mark that the chain was checked against it is removed, on disk
    * ([[xyz.kd5ujc.scarab.storage.LeiosStore.ChainMark]]), so that the next open checks every
    * chunk. The reference's resolver throws `ChainDbMissingEndorserBlock` there
    * (`getKnownEndorserBlock`, ouroboros-consensus d6856cd1
    * `Storage/ChainDB/Impl/Query.hs:562-576`), which stops the node as database corruption, with no
    * clean-stop marker left (`Node/Exit.hs:113-116`, `Node/Recovery.hs:66-74,93-143` in
    * ouroboros-consensus-diffusion), so that its next start checks every chunk.
    */
  private def unmarked(stop: xyz.kd5ujc.scarab.ledger.ChainError)(using
      Raise[F, xyz.kd5ujc.scarab.ledger.StorageError]
  ): F[Unit] =
    import xyz.kd5ujc.scarab.ledger.era.rules.LeiosClosureDefect as D
    given Raise[F, LeiosStoreError] =
      summon[Raise[F, xyz.kd5ujc.scarab.ledger.StorageError]]
        .contramap(xyz.kd5ujc.scarab.ledger.StorageError.LeiosStore(_))
    val removed =
      leios.traverse_(_.store.markChain(xyz.kd5ujc.scarab.storage.LeiosStore.ChainMark.Unchecked))
    stop match
      case xyz.kd5ujc.scarab.ledger.ChainError.DijkstraBlock(
            _,
            xyz.kd5ujc.scarab.ledger.DijkstraBlockDefect.Closure(defect)
          ) =>
        defect match
          case D.Missing(_) | D.ReferencesMissing(_) => removed
          // bytes the store holds that do not decode, or a closure that does not apply: the check
          // at open reads neither, so a full check would find nothing to cut
          case D.TxUndecodable(_, _, _) | D.ReferencesUndecodable(_, _) | D.InvalidReferences(_) |
              D.NotSupported(_) =>
            ().pure[F]
      case _ => ().pure[F]

  /** The scripts of the queued block `raw` as the speculator evaluates them ahead on `state`, the
    * selected chain at the worker's tip ([[ScriptsAhead]], [[ScriptsAheadEras]]): none for a Byron
    * block or a Dijkstra block of the Leios build, whose era run this does not speculate.
    */
  private[node] def scriptsAhead(
      state: MirrorState,
      header: Header,
      raw: Bytes
  ): Option[ScriptsAhead.Scripts] =
    header match
      case h: Header.Shelley if !MirrorRules.runsDijkstra(globals, h) =>
        ScriptsAheadEras.scripts(
          globals.systemStart,
          Placement(config.geometry, byronParams, config.forks),
          state,
          h,
          raw
        )
      case _ => None

  /** What a Dijkstra block's rules read beyond the state, read before they run
    * ([[MirrorDijkstra.Read]]), and the inputs whose stored outputs they read
    * ([[MirrorDijkstra.readSet]]): the block in the era's types; for a block that carries a
    * certificate on a state whose ledger holds an announcement, the endorser block announced as the
    * endorser-block store holds it, resolved once (`applyEndorserBlockIfCertified`, `Forker.hs:
    * 518-545`, ouroboros-consensus e22007791; [[MirrorDijkstra.resolve]]); and for a block that
    * carries a certificate, its rejection where chain selection holds its claim not established,
    * judged on the committee of `state`, the predecessor's ([[LeiosClaimCheck.backstop]]). A block
    * that does not decode reads nothing, and its failure is carried to the rules, so the bytes are
    * decoded once.
    */
  private def dijkstraRead(state: MirrorState, header: Header, raw: Bytes)(using
      Raise[F, xyz.kd5ujc.scarab.ledger.StorageError]
  ): F[(MirrorDijkstra.Read, Set[xyz.kd5ujc.scarab.ledger.TxIn])] =
    xyz.kd5ujc.scarab.ledger.era.dijkstra.DijkstraBlock
      .decode(raw, globals.referenceBuild) match
      // the bytes' failure carried to the rules, which give its verdict; nothing is read
      case Left(error) =>
        (
          MirrorDijkstra.Read(Some(Left(error)), None, None),
          Set.empty[xyz.kd5ujc.scarab.ledger.TxIn]
        ).pure[F]
      case Right(block) =>
        val txs = xyz.kd5ujc.scarab.ledger.era.EraBlockBody.dijkstra.txSeqBlockBody(block.blockBody)
        // the endorser block's references and its closure (`ResolveEndorserBlock`,
        // ouroboros-consensus e22007791 `Storage/LedgerDB/Forker.hs:639-644`)
        val lookup: xyz.kd5ujc.scarab.protocol.EbPoint => F[MirrorDijkstra.Stored] =
          point =>
            leios.fold[F[MirrorDijkstra.Stored]]((None, None).pure[F]) { l =>
              given Raise[F, LeiosStoreError] =
                summon[Raise[F, xyz.kd5ujc.scarab.ledger.StorageError]]
                  .contramap(xyz.kd5ujc.scarab.ledger.StorageError.LeiosStore(_))
              (l.store.lookupEbBody(point), l.store.lookupEbClosure(point)).tupled
            }
        // a certificate whose claim chain selection does not hold established, judged before the
        // endorser block is applied, on the predecessor's committee
        val predecessorSlot = state.ext.headerState.tip match
          case xyz.kd5ujc.scarab.ledger.state.WithOrigin.At(tip) =>
            Some(xyz.kd5ujc.scarab.protocol.LeiosWord.Word64.clamped(tip.slot.toBigInt))
          case xyz.kd5ujc.scarab.ledger.state.WithOrigin.Origin => None
        val backstop: F[Option[xyz.kd5ujc.scarab.ledger.LeiosCertRejection]] =
          block.blockBody.leiosCert.flatTraverse(cert =>
            (
              leios.fold(xyz.kd5ujc.scarab.consensus.leios.LeiosValidClaims.empty.pure[F])(
                _.claims
              ),
              committeeOf(state)
            ).mapN((held, committee) =>
              LeiosClaimCheck.backstop(
                held,
                cert.certificate,
                header.prevHash,
                predecessorSlot,
                committee
              )
            )
          )
        // the endorser block the block applies (`applyEndorserBlockIfCertified`,
        // ouroboros-consensus e22007791 `Forker.hs:518-545`): the parent ledger state's
        // announcement, where the block carries a certificate
        val applied: F[Option[MirrorDijkstra.Certified]] =
          MirrorStep
            .nesOf(state)
            .flatMap(MirrorDijkstra.announcedPoint(_, block.blockBody.leiosCert.isDefined))
            .traverse(MirrorDijkstra.resolve[F](_, lookup, globals.referenceBuild))
        (applied, backstop).mapN((certified, rejected) =>
          (
            MirrorDijkstra.Read(Some(Right(block)), certified, rejected),
            MirrorDijkstra.readSet(txs, certified)
          )
        )

  /** The committee of `state` 's ledger ([[LeiosCertification.leiosCommitteeOfTip]]), the one kept
    * for an equal basis where there is one, as a committee is kept for its epoch; none for a state
    * of Byron's, whose rules compute none.
    */
  private[node] def committeeOf(state: MirrorState): F[
    Option[Either[LeiosCertificationDefect, Option[TipCommittee]]]
  ] =
    MirrorStep.nesOf(state).traverse { nes =>
      MirrorDijkstra.committeeBasis(nes) match
        case Left(defect)     => Left(defect).pure[F]
        case Right(None)      => Right(None).pure[F]
        case Right(Some(key)) => seated(key._1, key._2).map(_.map(Some(_)))
    }

  /** The committee of a seated ledger committee and its quorum
    * ([[xyz.kd5ujc.scarab.consensus.leios.LeiosCertification.tipCommittee]]), the one kept for an
    * equal basis where there is one: of a state's ledger ([[committeeOf]]) or of a ledger view
    * (`getLeiosCommitteeFromView`, `Shelley/Ledger/Ledger.hs:980-993` at ouroboros-consensus
    * 2416493b), whose committee is the same as the ledger's it was forecast from. The last
    * [[MirrorRules.SeatedCommittees.Size]] are kept, so that the committees of two epochs read
    * around their boundary, by the rules, the vote elections and the voter alike, are each seated
    * once, as the reference's ledger state holds each epoch's committee once for every reader.
    */
  private[node] def seated(
      committee: xyz.kd5ujc.scarab.ledger.state.LeiosCommittee,
      quorum: xyz.kd5ujc.scarab.codec.Rational
  ): F[Either[LeiosCertificationDefect, TipCommittee]] =
    val key = (committee, quorum)
    leios.fold(
      xyz.kd5ujc.scarab.consensus.leios.LeiosCertification
        .tipCommittee(committee, quorum)
        .pure[F]
    ) { l =>
      l.committees.get.flatMap(_.of(key) match
        // used again, it becomes the newest kept
        case Some(held) => l.committees.update(_.kept(key, held)).as(Right(held))
        case None =>
          xyz.kd5ujc.scarab.consensus.leios.LeiosCertification
            .tipCommittee(committee, quorum)
            .traverse(c => l.committees.update(_.kept(key, c)).as(c)))
    }

object MirrorRules:

  /** `blockTxsTotals` of a block before Dijkstra (ouroboros-consensus ee9649b0
    * `ouroboros-consensus-cardano/src/shelley/Ouroboros/Consensus/Shelley/Leios.hs:80-85`): none
    * before Conway, whose throughput the reference does not gather, and a Conway block's own
    * transactions.
    */
  private[node] def txsTotals(block: Prepared): TxsTotals = block match
    case Prepared.Shelley(_) | Prepared.Allegra(_) | Prepared.Mary(_) | Prepared.Alonzo(_) |
        Prepared.Babbage(_) =>
      Monoid[TxsTotals].empty
    case Prepared.Conway(read) =>
      read.block.foldMap(b => TxsTotals.of[Conway](EraBlockBody.conway.txSeqBlockBody(b.blockBody)))

  /** What the node made ahead of the rules for its blocks' scripts (#1499, [[ScriptsAhead]]): the
    * contexts of Alonzo's, Babbage's and Conway's transactions, which the rules take only where one
    * is their own collection (`ContextInputs.collected`).
    */
  final case class Ahead(
      alonzo: ContextsAhead[Alonzo],
      babbage: ContextsAhead[Babbage],
      conway: ContextsAhead[Conway]
  )

  object Ahead:
    /** Nothing made ahead. */
    val none: Ahead = Ahead(
      ContextsAhead.none[Alonzo],
      ContextsAhead.none[Babbage],
      ContextsAhead.none[Conway]
    )

  /** The node's phase-2 observer (`--plutus-cases`) of the blocks of the eras before Dijkstra, told
    * of each transaction whose scripts the rules evaluate or could not collect: of Alonzo's,
    * Babbage's and Conway's era runs' observations, made from the era's transaction
    * (`EraPhase2.Observation`, #85). Each is given, so that an observer of one is an observer of
    * the others.
    */
  final case class Phase2Observer(
      alonzo: EraPhase2.Observation[Alonzo] => Unit,
      babbage: EraPhase2.Observation[Babbage] => Unit,
      conway: ConwayPhase2.Observation => Unit
  )

  /** What a Leios build's node reads a certifying block's closure from, and keeps its committees
    * in: the endorser-block store, the last committees seated with their basis
    * ([[MirrorDijkstra.committeeBasis]]), used again for an equal basis, and the claims its chain
    * selection holds established (`claims`, [[LeiosClaimCheck]]), whose certificates are not judged
    * again before their endorser block is applied ([[LeiosClaimCheck.backstop]]).
    */
  final case class Leios[F[_]](
      store: xyz.kd5ujc.scarab.storage.LeiosStore[F],
      committees: cats.effect.Ref[F, SeatedCommittees],
      claims: F[xyz.kd5ujc.scarab.consensus.leios.LeiosValidClaims]
  )

  /** The committees seated last, each with its basis, the ledger committee and the quorum, newest
    * first, at most [[SeatedCommittees.Size]].
    */
  final case class SeatedCommittees private (
      held: Vector[
        (
            (xyz.kd5ujc.scarab.ledger.state.LeiosCommittee, xyz.kd5ujc.scarab.codec.Rational),
            TipCommittee
        )
      ]
  ):
    /** The committee seated for `basis`, if it is kept. */
    def of(
        basis: (xyz.kd5ujc.scarab.ledger.state.LeiosCommittee, xyz.kd5ujc.scarab.codec.Rational)
    ): Option[TipCommittee] =
      held.collectFirst { case (b, c) if b == basis => c }

    /** With `committee` seated for `basis` the newest, the oldest past the size let go. */
    def kept(
        basis: (xyz.kd5ujc.scarab.ledger.state.LeiosCommittee, xyz.kd5ujc.scarab.codec.Rational),
        committee: TipCommittee
    ): SeatedCommittees =
      SeatedCommittees(
        ((basis, committee) +: held.filterNot(_._1 == basis)).take(SeatedCommittees.Size)
      )

  object SeatedCommittees:
    /** Two: the committee of an epoch and of the one after it, which an epoch's boundary has the
      * rules, the vote elections forecast from the immutable tip and the voter read at once.
      */
    val Size: Int = 2

    val empty: SeatedCommittees = SeatedCommittees(Vector.empty)

  /** A block that took the chain into Dijkstra from an earlier era and that the rules accepted: the
    * tick, the header checks against the ticked state and the body all passed. Only
    * [[DijkstraCrossing.of]] builds one, from the state before the block and the state the rules
    * produced, so a block refused anywhere (a header that claims Dijkstra but fails its checks
    * among them) has none.
    *
    * The state before may be of any earlier era: a tick can cross several boundaries at once
    * (`extendToSlot`, ouroboros-consensus 2416493b `HardFork/Combinator/State.hs:195-218`), and the
    * reference upgrades the whole table whenever the eras before and after a block differ
    * (`upgradeTables`, `HardFork/Combinator/Ledger.hs:1254-1287`), each output by the translations
    * of every boundary between its era and the new one, composed (`ejectHardForkTxOut`,
    * `Cardano/Ledger.hs:150-162`, through `txOutTranslations`, `HardFork/Combinator/Ledger.hs:
    * 1242-1248`, and `inPairsToTails` /`extendWithTails`, sop-extras 0.4.2.0
    * `src/Data/SOP/Tails.hs:104-140`). Before Dijkstra those translations keep a native script's
    * bytes (`translateTimelock`, cardano-ledger 9df9f98c `eras/allegra/impl/src/Cardano/Ledger/
    * Allegra/Scripts.hs:214-230`, the `upgradeScript` of Babbage and Conway) and the node's output
    * is unchanged by them, so the composition is Dijkstra's `upgradeTxOut` alone.
    *
    * @param after
    *   the state after the block, in Dijkstra
    * @param utxo
    *   its UTxO set
    */
  final case class DijkstraCrossing private (
      after: MirrorState,
      utxo: xyz.kd5ujc.scarab.ledger.Utxo
  )

  /** The state after `crossing` with the stored outputs its tick did not see upgraded
    * ([[UtxoStore.enteredDijkstra]]), as changes of the crossing block.
    */
  def entered[F[_]: cats.Functor](
      store: xyz.kd5ujc.scarab.storage.UtxoReadView[F],
      crossing: DijkstraCrossing
  )(using Raise[F, xyz.kd5ujc.scarab.ledger.StorageError]): F[MirrorState] =
    UtxoStore
      .enteredDijkstra(store, crossing.utxo)
      .map(u => MirrorStep.mapUtxo(crossing.after)(_ => u))

  object DijkstraCrossing:
    /** The crossing from `before` to `after`, the state the rules made of a block on it; none when
      * the block stays in an era or crosses only boundaries before Dijkstra.
      */
    private[node] def of(before: MirrorState, after: MirrorState): Option[DijkstraCrossing] =
      for
        a <- MirrorStep.nesOf(after)
        utxo <- MirrorStep.utxoOf(after).filter(_ => crosses(MirrorStep.nesOf(before), a))
      yield DijkstraCrossing(after, utxo)

    /** Whether `after` is a Dijkstra state and `before` is not: a state of an earlier Shelley-based
      * era, or none (Byron's).
      */
    def crosses(before: Option[EraNes], after: EraNes): Boolean =
      inDijkstra(after) && !before.exists(inDijkstra)

    private def inDijkstra(e: EraNes): Boolean = e match
      case i: EraNes.InEra[x] => i.era == ShelleyBasedEra.SDijkstra

  /** How a block the rules did not admit is raised: the node's own stop or no verdict, no peer
    * blamed for it (a [[xyz.kd5ujc.scarab.ledger.ChainError]], which `Follower.judge` reads), a
    * quantity of the state out of range ([[stateOutOfRange]]), or the block's refusal.
    */
  private[node] def raised[F[_], A](
      header: Header,
      outcome: Either[ChainError, BlockFailure]
  )(using Raise[F, ValidationError], Raise[F, ChainError]): F[A] =
    outcome match
      case Left(stop) => stop.raise[F, A]
      case Right(failure) =>
        stateOutOfRange(header, failure) match
          case Some(fault) => fault.raise[F, A]
          case None        => ValidationError(header.point, failure).raise[F, A]

  /** A quantity of the ledger state outside its vocabulary type, met by the tick or by a rule of a
    * transaction ([[BlockFailure.stateOutOfRange]]), the consensus state's per-epoch transition
    * counter past `Word32` ([[StateMirrorError.TransitionCounterOverflow]]), or a state with no
    * Leios committee for SNAP's rotation ([[xyz.kd5ujc.scarab.ledger.ChainError.LeiosCommittee]]),
    * or a governance record that does not read into the era's where the tick reads it, entering
    * Dijkstra or Alonzo or at a Conway epoch boundary
    * ([[xyz.kd5ujc.scarab.ledger.ChainError.GovRecord]]): no verdict on the block. The reference
    * aborts with an exception there (`compactCoinOrError`; the counter's `succ`, which throws at
    * `maxBound`) or cannot hold such a state, so this is the node's stop and never a refusal.
    */
  private[node] def stateOutOfRange(
      header: Header,
      failure: BlockFailure
  ): Option[xyz.kd5ujc.scarab.ledger.ChainError] =
    failure match
      case BlockFailure.Tick(TickFailure.LeiosCommittee(cause)) =>
        Some(xyz.kd5ujc.scarab.ledger.ChainError.LeiosCommittee(header.slot, cause))
      case BlockFailure.Tick(TickFailure.GovRecord(cause)) =>
        Some(xyz.kd5ujc.scarab.ledger.ChainError.GovRecord(header.slot, cause))
      case _ =>
        failure.stateOutOfRange
          .orElse(failure match
            case BlockFailure.Mirror(StateMirrorError.TransitionCounterOverflow) =>
              Some(VocabError.OutOfRange(VocabError.Kind.Word32, BigInt(1) << 32))
            case _ => None)
          .map(xyz.kd5ujc.scarab.ledger.ChainError.StateOutOfRange(header.slot, _))

  /** The label a block application is recorded under: a block that crossed an epoch boundary or ran
    * Plutus scripts says so, as those are the steps that take long.
    */
  private[node] def stepLabel(
      before: MirrorState
  )(result: MirrorDijkstra.Applied): String =
    result match
      case Left(_) | Right(Left(_)) => "rejected"
      case Right(Right(after)) =>
        if after.ledgerEpoch != before.ledgerEpoch ||
          after.consensus.follow.completed != before.consensus.follow.completed
        then "epochBoundary"
        else if after.plutus.scripts != before.plutus.scripts then "plutus"
        else "block"

  private def mirror(error: StateMirrorError): BlockFailure =
    BlockFailure.Mirror(error)

  /** The state of a Shelley-based block's chain before it: the new-epoch state of whichever era the
    * chain is in (the Byron hand-over's state for the first Shelley block), the chain-dependent
    * state and the node's bookkeeping.
    */
  private[node] final case class Pre(
      nes: EraNes,
      protocol: ProtocolState,
      consensus: ConsensusExtras,
      plutus: PlutusStats,
      entered: Boolean
  )

  /** The entry into Shelley that the block of `header` makes on `state`. */
  private def entryOf(
      state: MirrorState,
      header: Header.Shelley,
      config: PraosConfig,
      globals: LedgerGlobals,
      byron: Option[ByronRules.Config]
  ): Either[BlockFailure, ShelleyEntry] =
    val chain = state.consensus.byron
    ShelleyEntry.of(chain.firstShelleyEpoch, chain.ledger, header, config, globals, byron)

  /** The state a block is applied to: the mirror's, or, for the first block of Shelley, the one the
    * reference's translation builds from the final Byron UTxO.
    */
  private def before(
      state: MirrorState,
      entry: ShelleyEntry,
      handOver: Option[FromByron]
  ): Either[BlockFailure, Pre] =
    entry match
      case ShelleyEntry.Entering(first, ledger, _, globals) =>
        for
          context <- handOver.toRight(
            BlockFailure.Handover(xyz.kd5ujc.scarab.ledger.HandoverProblem.MissingShelleyContext)
          )
          epoch <- EpochNo.fromBigInt(first).leftMap(v => BlockFailure.Tick(TickFailure.Vocab(v)))
          nes <- Handover
            .toShelley(context, epoch, ledger.utxo, StateLayout.of(globals.referenceBuild))
            .leftMap(BlockFailure.Tick(_))
          extras = state.consensus
        yield Pre(
          EraNes.InEra(ShelleyBasedEra.SShelley, nes),
          state.protocol,
          extras.copy(byron =
            extras.byron.finish.copy(ledger = None, firstShelleyEpoch = Some(first))
          ),
          PlutusStats.zero,
          entered = true
        )
      case ShelleyEntry.Within(_, _) =>
        MirrorStep
          .nesOf(state)
          .toRight(
            BlockFailure.Handover(xyz.kd5ujc.scarab.ledger.HandoverProblem.MissingByronRules)
          )
          .map(nes => Pre(nes, state.protocol, state.consensus, state.plutus, false))

  /** The state after `header` and its block, or why it is refused: a Byron block by the Byron
    * rules, a Shelley-based one by the hard-fork combinator's tick, the header checks and BBODY of
    * its era.
    */
  def applyBlock(
      state: MirrorState,
      header: Header,
      raw: Bytes,
      config: PraosConfig,
      globals: LedgerGlobals,
      byron: Option[ByronRules.Config],
      handOver: Option[FromByron],
      byronParams: EraHistory.ByronParams,
      plutus: PlutusBackend,
      phase2Observer: Option[MirrorRules.Phase2Observer] = None,
      prepared: Option[Prepared] = None,
      dijkstra: MirrorDijkstra.Read = MirrorDijkstra.Read.none,
      dijkstraObserver: Option[DijkstraPhase2.Observation => Unit] = None,
      ahead: MirrorRules.Ahead = MirrorRules.Ahead.none
  ): MirrorDijkstra.Applied =
    applyBlockWith[cats.Id](
      state,
      header,
      raw,
      config,
      globals,
      byron,
      handOver,
      byronParams,
      plutus,
      phase2Observer,
      prepared,
      dijkstra,
      dijkstraObserver,
      ahead
    )([A] => (body: Phase2.Program[A]) => body.serial)

  /** [[applyBlock]] with the body of a Shelley-based block run by `validate`: serially, or through
    * the node's bounded workers (ADR 0018), each to the same result. A Dijkstra block of the Leios
    * build runs its era run's program ([[MirrorDijkstra.ready]]), the others their era's.
    */
  private[node] def applyBlockWith[F[_]: Monad](
      state: MirrorState,
      header: Header,
      raw: Bytes,
      config: PraosConfig,
      globals: LedgerGlobals,
      byron: Option[ByronRules.Config],
      handOver: Option[FromByron],
      byronParams: EraHistory.ByronParams,
      plutus: PlutusBackend,
      phase2Observer: Option[MirrorRules.Phase2Observer],
      prepared: Option[Prepared],
      dijkstra: MirrorDijkstra.Read,
      dijkstraObserver: Option[DijkstraPhase2.Observation => Unit],
      ahead: MirrorRules.Ahead
  )(validate: [A] => Phase2.Program[A] => F[A]): F[MirrorDijkstra.Applied] =
    header match
      // a Dijkstra block of the Leios build, on the era types, whose checkpoints Praos2's envelope
      // checks after BBODY, as `validateHeader` runs after the ledger (`applyHelper`,
      // `Ledger/Extended.hs:297-311`, ouroboros-consensus 2416493b); a release build's keeps the
      // refusal of its era's path (`BlockFailure.NotYet`)
      case h: Header.Shelley if runsDijkstra(globals, h) =>
        entryOf(state, h, config, globals, byron)
          .flatMap(entry => before(state, entry, handOver).map(entry -> _))
          .fold(
            Ready.refused,
            (entry, pre) =>
              MirrorDijkstra.ready(
                state,
                pre,
                h,
                raw,
                entry.configuration,
                entry.constants,
                byronParams,
                plutus,
                dijkstra,
                dijkstraObserver
              )
          ) match
          case Ready.Done(applied)   => applied.pure[F]
          case run: Ready.Running[a] => validate[a](run.program).map(run.finish)
      case _ =>
        config.checkpoints.validate(header) match
          case Left(error) =>
            (Right(Left(BlockFailure.Envelope(error))): MirrorDijkstra.Applied).pure[F]
          case Right(_) =>
            header match
              case h: Header.Byron =>
                val chain = state.consensus
                NodeRules
                  .byronStep(chain.byron, chain.follow, h, raw, byron, globals.referenceBuild)
                  .flatMap((next, follow) =>
                    MirrorStep.byronBlock(state, h, next, follow).leftMap(mirror)
                  )
                  .asRight[xyz.kd5ujc.scarab.ledger.ChainError]
                  .pure[F]
              case h: Header.Shelley =>
                val ready = for
                  entry <- entryOf(state, h, config, globals, byron)
                  pre <- before(state, entry, handOver)
                yield shelley(
                  state,
                  pre,
                  h,
                  raw,
                  entry.configuration,
                  entry.constants,
                  byronParams,
                  plutus,
                  phase2Observer,
                  prepared,
                  ahead
                )
                ready match
                  case Left(failure) => (Right(Left(failure)): MirrorDijkstra.Applied).pure[F]
                  case Right(Ready.Done(applied))   => applied.pure[F]
                  case Right(run: Ready.Running[a]) => validate[a](run.program).map(run.finish)

  /** Whether `header` 's block runs on Dijkstra's era rules: a Dijkstra block under the Leios
    * build, whose Dijkstra this node runs; under a release build it does not (#54).
    */
  private[node] def runsDijkstra(globals: LedgerGlobals, header: Header.Shelley): Boolean =
    header.era == Era.Dijkstra && (globals.referenceBuild match
      case xyz.kd5ujc.scarab.protocol.ReferenceBuild.Leios |
          xyz.kd5ujc.scarab.protocol.ReferenceBuild.Release12_0 =>
        true
      case xyz.kd5ujc.scarab.protocol.ReferenceBuild.Release11_1 |
          xyz.kd5ujc.scarab.protocol.ReferenceBuild.Release11_2 =>
        false)

  /** A Shelley-based block's application before its body runs: what it already came to (a failure
    * before the body, or the node's own stop), or the body's program, which the caller runs
    * serially or through the node's workers, and what its result makes of the block.
    */
  private[node] enum Ready:
    case Done(applied: MirrorDijkstra.Applied)
    case Running[A](program: Phase2.Program[A], finish: A => MirrorDijkstra.Applied)

  private[node] object Ready:
    def refused(failure: BlockFailure): Ready = Done(Right(Left(failure)))

  /** A block of a Shelley-based era before Dijkstra applied to `pre`: a Shelley, Allegra or Mary
    * block by its era's rules ([[shelleyBased]], #85), an Alonzo or Babbage block by its era's
    * rules ([[alonzoBased]]), a Conway block by Conway's ([[conway]]); a block announced as of
    * Byron or, under a release build, of Dijkstra is refused ([[notApplied]]). The era is the
    * announced one, placed by a total match.
    */
  private def shelley(
      state: MirrorState,
      pre: Pre,
      announced: Header.Shelley,
      raw: Bytes,
      config: PraosConfig,
      globals: LedgerGlobals,
      byronParams: EraHistory.ByronParams,
      backend: PlutusBackend,
      phase2Observer: Option[MirrorRules.Phase2Observer],
      prepared: Option[Prepared],
      ahead: MirrorRules.Ahead
  ): Ready =
    val geometry = config.geometry
    val placement = Placement(geometry, byronParams, config.forks)
    // what the tick reads beyond the state
    val ofEra = EraBlock.Context(
      Globals(globals, geometry),
      config.forks.transition(geometry.k),
      MirrorStep.afterVotingOf(state)
    )
    val front = Front(state, pre, announced, config, globals, placement)
    // the clock of the era rules' run, its epoch information as consensus gives it: Alonzo's
    // LEDGERS extends it from the block's slot itself (`AlonzoBlockRun`); Shelley's, Allegra's and
    // Mary's take it as it is (`ShelleyLedgers`)
    def forecast: PosixClock.Forecast =
      MirrorClock.forecast(globals.systemStart, state, placement, announced.era, announced.slot)
    announced.era match
      case Era.Shelley =>
        shelleyBased(
          ShelleyBodyRun,
          front,
          raw,
          forecast,
          ofEra,
          backend,
          prepared.collect { case Prepared.Shelley(read) => read }
        )
      case Era.Allegra =>
        shelleyBased(
          AllegraBodyRun,
          front,
          raw,
          forecast,
          ofEra,
          backend,
          prepared.collect { case Prepared.Allegra(read) => read }
        )
      case Era.Mary =>
        shelleyBased(
          MaryBodyRun,
          front,
          raw,
          forecast,
          ofEra,
          backend,
          prepared.collect { case Prepared.Mary(read) => read }
        )
      case Era.Alonzo =>
        alonzoBased(
          AlonzoBodyRun,
          front,
          raw,
          forecast,
          ofEra,
          backend,
          phase2Observer.map(_.alonzo),
          prepared.collect { case Prepared.Alonzo(read) => read },
          AlonzoBlock.readAlonzo,
          BlockFailure.AlonzoEra(_),
          ahead.alonzo
        )
      case Era.Babbage =>
        alonzoBased(
          BabbageBodyRun,
          front,
          raw,
          forecast,
          ofEra,
          backend,
          phase2Observer.map(_.babbage),
          prepared.collect { case Prepared.Babbage(read) => read },
          AlonzoBlock.readBabbage,
          BlockFailure.BabbageEra(_),
          ahead.babbage
        )
      case Era.Conway =>
        val clock = MirrorClock.conway(globals.systemStart, state, placement, announced.slot)
        conway(
          front,
          raw,
          clock,
          ofEra,
          backend,
          phase2Observer,
          prepared.collect { case Prepared.Conway(read) => read },
          ahead.conway
        )
      case Era.Byron | Era.Dijkstra => notApplied(announced, raw, globals.referenceBuild)

  /** What the checks before a block's body read, and the state they lead to. */
  private final case class Front(
      state: MirrorState,
      pre: Pre,
      announced: Header.Shelley,
      config: PraosConfig,
      globals: LedgerGlobals,
      placement: Placement
  ):
    /** The checks of the block the block decoder read (`block`) before its body: the header is the
      * announced one, the body is the one it commits to, then the state ticked to the block's slot
      * and the header checked against it. The ticked state and the chain-dependent state after the
      * header, with how its leadership was established.
      */
    def checked(
        block: Block.Shelley,
        context: EraBlock.Context
    ): Either[BlockFailure, (EraNes, ProtocolState, xyz.kd5ujc.scarab.ledger.LeaderCheck)] =
      for
        _ <- Either.cond(block.header.hash == announced.hash, (), BlockFailure.HeaderDiffers)
        _ <- Either.cond(
          block.bodySize == announced.bodySize && block.bodyHash == announced.bodyHash,
          (),
          BlockFailure.BodyCommitment
        )
        // Stamped first: the tick can change the set (the redeem outputs leave it on entering
        // Allegra), and a change stamped with the previous block may count as already stored.
        stamped = EraNes.mapUtxo(pre.nes)(_.at(announced.blockNo.toLong))
        ticked <- EraBlock.ticked(context)(stamped, announced, block)
        view = ledgerView(ticked, announced.slot)
        validated <- NodeRules.headerChecks(
          pre.protocol,
          announced,
          ticked.toEra,
          block.bodySize,
          config,
          globals,
          view.params,
          view.genDelegs,
          view.pools
        )
      yield (ticked, validated._1, validated._2)

    /** The mirror after the block `block`, whose body left `nes` and the counters `plutus`. */
    def stepped(
        block: Block.Shelley,
        nes: EraNes,
        praos: ProtocolState,
        leader: xyz.kd5ujc.scarab.ledger.LeaderCheck,
        plutus: PlutusStats
    ): Either[BlockFailure, MirrorState] =
      val consensus = followed(pre, announced, config.geometry.epochOf(announced.slot), leader)
      (if pre.entered then
         MirrorStep.handover(state, placement, block, nes, praos, consensus, plutus)
       else MirrorStep.block(state, placement, block, nes, praos, consensus, plutus))
        .leftMap(mirror)

  /** A block a Shelley-based header announces as of an era whose blocks no rule of this node
    * applies through [[shelley]]: a Dijkstra block of a release build decodes, and no ledger rule
    * of that build's Dijkstra applies it (`BlockFailure.NotYet`; the Leios build's runs on the era
    * types, `MirrorDijkstra`); any other block is of an era other than the announced one, and bytes
    * the block decoder refuses are refused for its cause. Refused before the checks of the header,
    * as the block decoder's refusal is.
    */
  private def notApplied(announced: Header.Shelley, raw: Bytes, build: ReferenceBuild): Ready =
    Ready.refused(
      Block
        .decodeShelley(raw, build)
        .fold(
          BlockFailure.Decode(_),
          {
            case b if b.era == Era.Dijkstra && announced.era == Era.Dijkstra =>
              BlockFailure.NotYet(DijkstraNotYet.Rules)
            case b => BlockFailure.EraAnnounced(b.era, announced.era)
          }
        )
    )

  /** A Conway block by Conway's era rules ([[ConwayBlockRun]], #85): the block read into the era's
    * types once (`prepared`, the verification cache's, or read here), the checks before its body on
    * the block decoder's reading, then BBODY run on the ticked state ([[eraRun]]). Its system
    * start, epoch information, slot to time translation and the clock of its phase-2 observations
    * are one value, `clock`.
    */
  private def conway(
      front: Front,
      raw: Bytes,
      clock: PosixClock.Forecast,
      ctx: EraBlock.Context,
      backend: PlutusBackend,
      phase2Observer: Option[MirrorRules.Phase2Observer],
      prepared: Option[ConwayBlock.Read],
      ahead: ContextsAhead[Conway]
  ): Ready =
    val announced = front.announced
    val slot = announced.slot
    val layout = front.state.ext.layout.stateLayout
    val ready = for
      read <- prepared
        .filter(_.layout == layout)
        .fold(
          ConwayBlock
            .read(raw, layout)
            .leftMap(BlockFailure.Decode(_))
            .flatMap(_.leftMap(b => BlockFailure.EraAnnounced(b.era, announced.era)))
        )(Right(_))
      checked <- front.checked(read.envelope, ctx)
    yield read.block match
      case Left(ConwayBlockError.Decode(error)) => Ready.refused(BlockFailure.Decode(error))
      case Left(ConwayBlockError.OtherEra(era)) =>
        Ready.refused(BlockFailure.EraAnnounced(era, announced.era))
      case Left(ConwayBlockError.Era(cause)) => Ready.refused(BlockFailure.ConwayEra(cause))
      case Left(ConwayBlockError.Projection(cause)) =>
        Ready.Done(Left(ChainError.ConwayBlock(slot, ConwayBlockDefect.Projection(cause))))
      case Right(block) =>
        eraRun(
          ConwayBodyRun,
          front,
          checked,
          read.envelope,
          block,
          clock,
          backend,
          phase2Observer.map(_.conway),
          ahead
        )
    ready.fold(Ready.refused, identity)

  /** A Shelley, Allegra or Mary block by its era's rules ([[ShelleyBlockRun]], [[AllegraBlockRun]],
    * [[MaryBlockRun]], #85), as [[alonzoBased]] applies an Alonzo or Babbage block's: the block
    * read into the era's types once (`prepared`, the verification cache's, or read here from its
    * bytes by the era's reader, in the reference's order), the checks before its body on the block
    * decoder's reading, then BBODY run on the ticked state ([[shelleyRun]]) with the era's epoch
    * information as it is.
    *
    * The era's reader reads the whole block before it gives the block decoder's reading, so a block
    * it refuses is refused before the checks of the header, as the block decoder's refusal is (and
    * as the reference's block decoder refuses it before any rule of the ledger reads it): a field
    * the era's types refuse is the refusal [[ShelleyBodyRun.eraField]], bytes that do not decode
    * the decoder's refusal, and a block of another era the announced era's refusal; readings of the
    * node's own that disagree are no verdict ([[ShelleyBlockDefect.Projection]]).
    */
  private def shelleyBased[E <: EraTag](
      body: ShelleyBodyRun[E],
      front: Front,
      raw: Bytes,
      clock: PosixClock.Forecast,
      ctx: EraBlock.Context,
      backend: PlutusBackend,
      prepared: Option[ShelleyEraBlock.Read[E]]
  ): Ready =
    val announced = front.announced
    val layout = front.state.ext.layout.stateLayout
    def unread(error: AlonzoBlockError): Ready = error match
      case AlonzoBlockError.Decode(cause) => Ready.refused(BlockFailure.Decode(cause))
      case AlonzoBlockError.OtherEra(era) =>
        Ready.refused(BlockFailure.EraAnnounced(era, announced.era))
      case AlonzoBlockError.Era(cause) => Ready.refused(body.eraField(cause))
      case AlonzoBlockError.Projection(cause) =>
        Ready.Done(
          Left(
            ChainError.ShelleyBlock(
              announced.slot,
              announced.era,
              ShelleyBlockDefect.Projection(cause)
            )
          )
        )
    val ready = for
      read <- prepared
        .filter(_.layout == layout)
        .fold(body.read(raw, layout).leftMap(unread))(Right(_))
      checked <- front.checked(read.envelope, ctx).leftMap(Ready.refused)
    yield shelleyRun(body, front, checked, read.envelope, read.block, clock, backend)
    ready.merge

  /** The era run of `body` on the block `block`, from the state the checks before its body ticked
    * it to (`checked`), as [[eraRun]] runs an era's with phase 2: BBODY on BBODY's environment and
    * state of that state ([[mkBbodyEnv]]'s, its parameters in force read with the record they were
    * read from, which the run's read of the governance state takes for that very record rather than
    * read it again, `bbodyIn`, #85; [[bbodyState]]), the rules reading their system start and epoch
    * information from `clock`, run as a body program with no Plutus script ([[Scriptless]]), and
    * what its result makes of the block, each outcome placed by a total match: an admitted block is
    * the mirror after it ([[updateNewEpochState]]), the node's counters as they were, as no Plutus
    * script ran; a refusal is a refused block ([[ShelleyBodyRun.refused]]); a defect is placed by
    * [[shelleyDefect]]. A state the combinator has not brought into the era is refused for it, and
    * parameters in force that do not read into the era's are no verdict
    * ([[ShelleyBlockDefect.Params]]).
    */
  private def shelleyRun[E <: EraTag](
      body: ShelleyBodyRun[E],
      front: Front,
      checked: (EraNes, ProtocolState, xyz.kd5ujc.scarab.ledger.LeaderCheck),
      envelope: Block.Shelley,
      block: EraBlockOf[TPraosBlockHeader, E],
      clock: PosixClock.Forecast,
      backend: PlutusBackend
  ): Ready =
    val announced = front.announced
    val slot = announced.slot
    val (ticked, praos, leader) = checked
    given ShelleyBasedEra[E] = body.era
    ticked match
      case i: EraNes.InEra[e] =>
        NewEpochState.retype(i.era, body.era)(i.nes) match
          // the combinator has not brought the state into the block's era
          case None => Ready.refused(BlockFailure.LedgerEra(EraNes.eraOf(i.era), announced.era))
          case Some(nes) =>
            body.run
              .readPParams(EraLedger.curPParams[E](nes.es.ls.utxo.gov))
              .fold(
                params =>
                  Ready.Done(
                    Left(
                      ChainError
                        .ShelleyBlock(slot, announced.era, ShelleyBlockDefect.Params(params))
                    )
                  ),
                params =>
                  Ready.Running[body.run.Result](
                    Scriptless(() =>
                      body.run.bbodyIn[TPraosBlockHeader](
                        Globals(front.globals, front.config.geometry),
                        params,
                        nes.es.chainAccount,
                        block,
                        clock.systemStart,
                        clock.horizon,
                        bbodyState(nes, announced.blockNo),
                        front.config.verdicts,
                        backend.decoder
                      )(using body.header, body.evidence)
                    ),
                    {
                      case Left(defect) => shelleyDefect(slot, announced.era, defect).map(Left(_))
                      case Right(Left(refusal)) => Right(Left(body.refused(refusal)))
                      case Right(Right(applied)) =>
                        Right(
                          front.stepped(
                            envelope,
                            EraNes.InEra(body.era, updateNewEpochState(nes, applied.state)),
                            praos,
                            leader,
                            front.pre.plutus
                          )
                        )
                    }
                  )
              )

  /** An Alonzo or Babbage block by its era's rules ([[AlonzoBlockRun]], [[BabbageBlockRun]], #85),
    * as [[conway]] applies a Conway block's: the block read into the era's types once (`prepared`,
    * the verification cache's, or read here by `read`), the checks before its body on the block
    * decoder's reading, then BBODY run on the ticked state ([[eraRun]]) with the era's epoch
    * information, which Alonzo's run extends from the block's slot. A field the era's types refuse
    * is the refusal `eraField`.
    */
  private def alonzoBased[E <: EraTag, H](
      body: EraBodyRun[E, H],
      front: Front,
      raw: Bytes,
      clock: PosixClock.Forecast,
      ctx: EraBlock.Context,
      backend: PlutusBackend,
      observer: Option[EraPhase2.Observation[E] => Unit],
      prepared: Option[AlonzoBlock.Read[H, E]],
      read: (Bytes, StateLayout) => Either[ChainError, Either[Block, AlonzoBlock.Read[H, E]]],
      eraField: EraTxError => BlockFailure,
      ahead: ContextsAhead[E]
  ): Ready =
    val announced = front.announced
    val slot = announced.slot
    val layout = front.state.ext.layout.stateLayout
    val ready = for
      eraRead <- prepared
        .filter(_.layout == layout)
        .fold(
          read(raw, layout)
            .leftMap(BlockFailure.Decode(_))
            .flatMap(_.leftMap(b => BlockFailure.EraAnnounced(b.era, announced.era)))
        )(Right(_))
      checked <- front.checked(eraRead.envelope, ctx)
    yield eraRead.block match
      case Left(AlonzoBlockError.Decode(error)) => Ready.refused(BlockFailure.Decode(error))
      case Left(AlonzoBlockError.OtherEra(era)) =>
        Ready.refused(BlockFailure.EraAnnounced(era, announced.era))
      case Left(AlonzoBlockError.Era(cause)) => Ready.refused(eraField(cause))
      case Left(AlonzoBlockError.Projection(cause)) =>
        Ready.Done(
          Left(ChainError.AlonzoBlock(slot, announced.era, AlonzoBlockDefect.Projection(cause)))
        )
      case Right(block) =>
        eraRun(body, front, checked, eraRead.envelope, block, clock, backend, observer, ahead)
    ready.fold(Ready.refused, identity)

  /** The era run of `body` on the block `block`, from the state the checks before its body ticked
    * it to (`checked`): the program of BBODY on BBODY's environment and state of that state
    * ([[eraBody]]), and what its result makes of the block, each outcome placed by a total match:
    * an admitted block is the mirror after it ([[updateNewEpochState]]), its counters added to the
    * node's; a refusal is a refused block ([[EraBodyRun.refused]]); a defect is placed by
    * [[EraBodyRun.defect]]. A state the combinator has not brought into the era is refused for it.
    */
  private def eraRun[E <: EraTag, H](
      body: EraBodyRun[E, H],
      front: Front,
      checked: (EraNes, ProtocolState, xyz.kd5ujc.scarab.ledger.LeaderCheck),
      envelope: Block.Shelley,
      block: EraBlockOf[H, E],
      clock: PosixClock.Forecast,
      backend: PlutusBackend,
      observer: Option[EraPhase2.Observation[E] => Unit],
      ahead: ContextsAhead[E]
  ): Ready =
    val announced = front.announced
    val slot = announced.slot
    val (ticked, praos, leader) = checked
    ticked match
      case i: EraNes.InEra[e] =>
        NewEpochState.retype(i.era, body.era)(i.nes) match
          // the combinator has not brought the state into the block's era
          case None => Ready.refused(BlockFailure.LedgerEra(EraNes.eraOf(i.era), announced.era))
          case Some(nes) =>
            eraBody(
              body,
              Globals(front.globals, front.config.geometry),
              nes,
              announced.blockNo,
              block,
              clock,
              backend,
              front.config.verdicts,
              observer,
              ahead
            ).fold(
              params => Ready.Done(Left(body.paramsDefect(slot, params))),
              program =>
                Ready.Running[body.run.Result](
                  program,
                  {
                    case Left(defect)         => body.defect(slot, defect).map(Left(_))
                    case Right(Left(refusal)) => Right(Left(body.refused(refusal)))
                    case Right(Right(applied)) =>
                      Right(
                        front.stepped(
                          envelope,
                          EraNes.InEra(body.era, updateNewEpochState(nes, applied.state)),
                          praos,
                          leader,
                          front.pre.plutus |+| applied.plutus
                        )
                      )
                  }
                )
            )

  /** BBODY's environment of the new-epoch state `nes` (`mkBbodyEnv`, cardano-ledger f649f975
    * `eras/shelley/impl/src/Cardano/Ledger/Shelley/API/Validation.hs:213-224`, generic in the era):
    * the parameters in force, read into the era's by `pparams`, and the chain account. Parameters
    * that do not read are this node's defect.
    */
  private[node] def mkBbodyEnv[E <: EraTag](
      nes: NewEpochState[E],
      pparams: xyz.kd5ujc.scarab.ledger.ProtocolParams => Either[PParamsError, PParams[E]]
  )(using ShelleyBasedEra[E]): Either[PParamsError, BbodyEnv[E]] =
    pparams(EraLedger.curPParams[E](nes.es.ls.utxo.gov)).map(BbodyEnv[E](_, nes.es.chainAccount))

  /** BBODY's state of the new-epoch state `nes` (`bBodyState`, `Validation.hs:140-143`,
    * cardano-ledger f649f975): its ledger state, with the changes the block of number `blockNo`
    * makes to the UTxO set stamped with its number, as the flat rules stamp them, and its blocks
    * made.
    */
  private[node] def bbodyState[E <: EraTag](
      nes: NewEpochState[E],
      blockNo: BigInt
  ): ShelleyBbodyState[E] =
    val ls = nes.es.ls
    ShelleyBbodyState[E](
      ls.copy[E](utxo = ls.utxo.copy[E](utxo = UtxoTables(ls.utxo.utxo.utxo.at(blockNo.toLong)))),
      nes.bcur
    )

  /** `updateNewEpochState` (`Validation.hs:226-232`, cardano-ledger f649f975, generic in the era):
    * `nes` with BBODY's ledger state and blocks made (`updateNES`).
    */
  private[node] def updateNewEpochState[E <: EraTag](
      nes: NewEpochState[E],
      bbody: ShelleyBbodyState[E]
  ): NewEpochState[E] =
    nes.copy(bcur = bbody.blocksMade, es = nes.es.copy(ls = bbody.ls))

  /** The era run of `body` on the block `block` of number `blockNo` from `ticked`, the state ticked
    * to its slot ([[EraBlockRun.program]]), on BBODY's environment ([[mkBbodyEnv]]) and state
    * ([[bbodyState]]) of that state. The rules read their system start and epoch information from
    * `clock`, and the node's phase-2 observer, if any, is told with it; Alonzo's and Babbage's runs
    * translate their scripts' slots through the clock their LEDGERS annotates through
    * (`ShelleyGovBlockRun`), Conway's through `clock`. Parameters that do not read into the era's
    * are the `Left`.
    */
  private[node] def eraBody[E <: EraTag, H](
      body: EraBodyRun[E, H],
      globals: Globals,
      ticked: NewEpochState[E],
      blockNo: BigInt,
      block: EraBlockOf[H, E],
      clock: PosixClock.Forecast,
      backend: PlutusBackend,
      verdicts: xyz.kd5ujc.scarab.ledger.Verdicts,
      observer: Option[EraPhase2.Observation[E] => Unit],
      ahead: ContextsAhead[E]
  ): Either[PParamsError, body.run.Body] =
    given ShelleyBasedEra[E] = body.era
    mkBbodyEnv[E](ticked, body.pparams).map { env =>
      body.run.program[H](
        globals,
        env,
        block,
        clock.systemStart,
        clock.horizon,
        bbodyState(ticked, blockNo),
        backend.evaluator,
        verdicts,
        backend.decoder,
        clock.posix,
        observer.map(body.run.Observing(_, Some(clock))),
        ahead
      )(using body.header, body.evidence)
    }

  /** Conway's era run on the block `block` of number `blockNo` from `ticked`, the state ticked to
    * its slot ([[eraBody]] of [[ConwayBodyRun]]). Parameters that do not read into Conway's are
    * this node's defect ([[ConwayBlockDefect.Params]]).
    */
  private[node] def conwayBody(
      globals: Globals,
      ticked: NewEpochState[Conway],
      blockNo: BigInt,
      block: EraBlockOf[ConwayBlockHeader, Conway],
      clock: PosixClock.Forecast,
      backend: PlutusBackend,
      verdicts: xyz.kd5ujc.scarab.ledger.Verdicts,
      conwayObserver: Option[ConwayPhase2.Observation => Unit],
      ahead: ContextsAhead[Conway] = ContextsAhead.none[Conway]
  ): Either[ConwayBlockDefect, ConwayBlockRun.Body] =
    eraBody(
      ConwayBodyRun,
      globals,
      ticked,
      blockNo,
      block,
      clock,
      backend,
      verdicts,
      conwayObserver,
      ahead
    )
      .leftMap(ConwayBlockDefect.Params(_))

  /** What the node runs of an era's rules on a block and what it makes of their outcome (#85): the
    * era's block run ([[EraBlockRun]]) with the header evidence its BBODY reads, the reading of the
    * parameters in force into the era's, and the routes of a refusal and of each defect. One
    * instance per era the node applies by its era rules: [[AlonzoBodyRun]], [[BabbageBodyRun]],
    * [[ConwayBodyRun]].
    */
  private[node] trait EraBodyRun[E <: EraTag, H]:
    val run: EraBlockRun[E]
    def era: ShelleyBasedEra[E]
    def header: EraBlockHeader[H, E]
    def evidence: run.Header[H]

    /** The parameters in force read into the era's. */
    def pparams(stored: xyz.kd5ujc.scarab.ledger.ProtocolParams): Either[PParamsError, PParams[E]]

    /** The refused block of a refusal of the run. */
    def refused(refusal: run.Refusal): BlockFailure

    /** What a defect of the run on the block of `slot` comes to for the node. */
    def defect(slot: BigInt, defect: run.RuleDefect): Either[ChainError, BlockFailure]

    /** The node's no verdict on the block of `slot` whose parameters in force do not read. */
    def paramsDefect(slot: BigInt, cause: PParamsError): ChainError

  /** Alonzo's era run ([[AlonzoBlockRun]]) under TPraos's header. */
  private[node] object AlonzoBodyRun extends EraBodyRun[Alonzo, TPraosBlockHeader]:
    val run: AlonzoBlockRun.type = AlonzoBlockRun
    def era: ShelleyBasedEra[Alonzo] = ShelleyBasedEra.SAlonzo
    def header: EraBlockHeader[TPraosBlockHeader, Alonzo] = TPraosBlockHeader.alonzo
    def evidence: run.Header[TPraosBlockHeader] = TPraosBlockHeader.alonzo
    def pparams(
        stored: xyz.kd5ujc.scarab.ledger.ProtocolParams
    ): Either[PParamsError, PParams[Alonzo]] = ShelleyGovStateRecord.alonzo.pparams(stored)
    def refused(refusal: run.Refusal): BlockFailure = BlockFailure.AlonzoBbody(refusal)
    def defect(slot: BigInt, defect: AlonzoRuleDefect): Either[ChainError, BlockFailure] =
      alonzoDefect(slot, Era.Alonzo, defect)
    def paramsDefect(slot: BigInt, cause: PParamsError): ChainError =
      ChainError.AlonzoBlock(slot, Era.Alonzo, AlonzoBlockDefect.Params(cause))

  /** Babbage's era run ([[BabbageBlockRun]]) under Praos's header. */
  private[node] object BabbageBodyRun extends EraBodyRun[Babbage, PraosBlockHeader]:
    val run: BabbageBlockRun.type = BabbageBlockRun
    def era: ShelleyBasedEra[Babbage] = ShelleyBasedEra.SBabbage
    def header: EraBlockHeader[PraosBlockHeader, Babbage] = PraosBlockHeader.babbage
    def evidence: run.Header[PraosBlockHeader] = PraosBlockHeader.babbage
    def pparams(
        stored: xyz.kd5ujc.scarab.ledger.ProtocolParams
    ): Either[PParamsError, PParams[Babbage]] = ShelleyGovStateRecord.babbage.pparams(stored)
    def refused(refusal: run.Refusal): BlockFailure = BlockFailure.BabbageBbody(refusal)
    def defect(slot: BigInt, defect: AlonzoRuleDefect): Either[ChainError, BlockFailure] =
      alonzoDefect(slot, Era.Babbage, defect)
    def paramsDefect(slot: BigInt, cause: PParamsError): ChainError =
      ChainError.AlonzoBlock(slot, Era.Babbage, AlonzoBlockDefect.Params(cause))

  /** Conway's era run ([[ConwayBlockRun]]) under its Praos header. */
  private[node] object ConwayBodyRun extends EraBodyRun[Conway, ConwayBlockHeader]:
    val run: ConwayBlockRun.type = ConwayBlockRun
    def era: ShelleyBasedEra[Conway] = ShelleyBasedEra.SConway
    def header: EraBlockHeader[ConwayBlockHeader, Conway] = ConwayBlockHeader.instance
    def evidence: run.Header[ConwayBlockHeader] = ConwayBlockHeader.instance
    def pparams(
        stored: xyz.kd5ujc.scarab.ledger.ProtocolParams
    ): Either[PParamsError, PParams[Conway]] =
      ConwayPParams.fromStored(stored).map(PParams[Conway](_))
    def refused(refusal: run.Refusal): BlockFailure = BlockFailure.ConwayBbody(refusal)
    def defect(slot: BigInt, defect: ConwayRuleDefect): Either[ChainError, BlockFailure] =
      conwayDefect(slot, defect)
    def paramsDefect(slot: BigInt, cause: PParamsError): ChainError =
      ChainError.ConwayBlock(slot, ConwayBlockDefect.Params(cause))

  /** What the node runs of the rules of an era with no phase 2, Shelley, Allegra or Mary, on a
    * block and what it makes of their outcome (#85), as [[EraBodyRun]] for an era's with phase 2:
    * the era's block run ([[ShelleyBbodyBlockRun]]) under TPraos's header with its header evidence,
    * the era's reader of the block's bytes, and the routes of a refusal and of a field the era's
    * types refuse; the run reads the parameters in force itself (`readPParams`). Its defects are
    * placed by [[shelleyDefect]]. One instance per era: [[ShelleyBodyRun]], [[AllegraBodyRun]],
    * [[MaryBodyRun]].
    */
  private[node] trait ShelleyBodyRun[E <: EraTag]:
    val run: ShelleyBbodyBlockRun[E]
    def era: ShelleyBasedEra[E]
    def header: EraBlockHeader[TPraosBlockHeader, E]
    def evidence: run.Header[TPraosBlockHeader]

    /** The block encoded as the bytes, read into the era's types in the layout given. */
    def read(raw: Bytes, layout: StateLayout): Either[AlonzoBlockError, ShelleyEraBlock.Read[E]]

    /** The refused block of a refusal of the run. */
    def refused(refusal: run.Refusal): BlockFailure

    /** The refused block of a field the era's types refuse. */
    def eraField(cause: EraTxError): BlockFailure

  /** Shelley's era run ([[ShelleyBlockRun]]). */
  private[node] object ShelleyBodyRun extends ShelleyBodyRun[Shelley]:
    val run: ShelleyBlockRun.type = ShelleyBlockRun
    def era: ShelleyBasedEra[Shelley] = ShelleyBasedEra.SShelley
    def header: EraBlockHeader[TPraosBlockHeader, Shelley] = TPraosBlockHeader.shelley
    def evidence: run.Header[TPraosBlockHeader] = TPraosBlockHeader.shelley
    def read(
        raw: Bytes,
        layout: StateLayout
    ): Either[AlonzoBlockError, ShelleyEraBlock.Read[Shelley]] =
      ShelleyEraBlock.readShelley(raw, layout)
    def refused(refusal: run.Refusal): BlockFailure = BlockFailure.ShelleyBbody(refusal)
    def eraField(cause: EraTxError): BlockFailure = BlockFailure.ShelleyEra(cause)

  /** Allegra's era run ([[AllegraBlockRun]]). */
  private[node] object AllegraBodyRun extends ShelleyBodyRun[Allegra]:
    val run: AllegraBlockRun.type = AllegraBlockRun
    def era: ShelleyBasedEra[Allegra] = ShelleyBasedEra.SAllegra
    def header: EraBlockHeader[TPraosBlockHeader, Allegra] = TPraosBlockHeader.allegra
    def evidence: run.Header[TPraosBlockHeader] = TPraosBlockHeader.allegra
    def read(
        raw: Bytes,
        layout: StateLayout
    ): Either[AlonzoBlockError, ShelleyEraBlock.Read[Allegra]] =
      ShelleyEraBlock.readAllegra(raw, layout)
    def refused(refusal: run.Refusal): BlockFailure = BlockFailure.AllegraBbody(refusal)
    def eraField(cause: EraTxError): BlockFailure = BlockFailure.AllegraEra(cause)

  /** Mary's era run ([[MaryBlockRun]]). */
  private[node] object MaryBodyRun extends ShelleyBodyRun[Mary]:
    val run: MaryBlockRun.type = MaryBlockRun
    def era: ShelleyBasedEra[Mary] = ShelleyBasedEra.SMary
    def header: EraBlockHeader[TPraosBlockHeader, Mary] = TPraosBlockHeader.mary
    def evidence: run.Header[TPraosBlockHeader] = TPraosBlockHeader.mary
    def read(
        raw: Bytes,
        layout: StateLayout
    ): Either[AlonzoBlockError, ShelleyEraBlock.Read[Mary]] =
      ShelleyEraBlock.readMary(raw, layout)
    def refused(refusal: run.Refusal): BlockFailure = BlockFailure.MaryBbody(refusal)
    def eraField(cause: EraTxError): BlockFailure = BlockFailure.MaryEra(cause)

  /** The body program of a run of rules that evaluate no Plutus script, Shelley's, Allegra's or
    * Mary's ([[shelleyRun]]): `run` itself, run serially where the node runs the body (`validate`),
    * never prepared for the node's workers, as it has nothing to evaluate ahead (ADR 0018).
    */
  private[node] final class Scriptless[A](run: () => A) extends Phase2.Program[A]:
    def serial: A = run()
    def hasScripts: Boolean = false
    def preparable: Boolean = false
    def declared: xyz.kd5ujc.scarab.plutus.ExUnits = xyz.kd5ujc.scarab.plutus.ExUnits.zero
    // never asked for, as the body is not preparable: a plan with no job, its result the serial
    // run's
    def prepare: Phase2.Plan[A] = new Phase2.Plan[A]:
      type Job = Nothing
      type Completed = Nothing
      def batches: Vector[Vector[Nothing]] = Vector.empty
      def execute(job: Nothing): Nothing = job
      def resolve(completed: Vector[Nothing]): Either[Phase2.Defect, A] = Right(run())

  /** What a defect of Conway's era rules on a block comes to for the node (#85), each placed by a
    * total match with no default:
    *   - a script the evaluator gives no verdict for, named by its transaction, and a verifier's
    *     failure keep the flat rules' routes, the block withheld (`BlockFailure.Tx`, which
    *     `Follower.judge` reads as no verdict);
    *   - a quantity of the state out of range is no verdict, as on the flat rules
    *     ([[ChainError.StateOutOfRange]]);
    *   - the defects of a transaction the flat rules refuse the block for stay a refusal: the same
    *     `BlockFailure.Tx`, the peer that served it treated as for any invalid block;
    *   - the rest is no verdict, the block withheld and the node going on
    *     ([[ChainError.ConwayBlock]], `BlockNoVerdict.ofConway`; issue 567).
    */
  private[node] def conwayDefect(
      slot: BigInt,
      defect: ConwayRuleDefect
  ): Either[ChainError, BlockFailure] =
    def none(cause: ConwayBlockDefect): Either[ChainError, BlockFailure] =
      Left(ChainError.ConwayBlock(slot, cause))
    defect match
      case ConwayRuleDefect.ScriptUnavailable(unavailable) => Right(BlockFailure.Tx(unavailable))
      case ConwayRuleDefect.Unavailable(cause) => none(ConwayBlockDefect.Unavailable(cause))
      case ConwayRuleDefect.Ledger(cause)      => ledgerDefect(slot, cause)
      case ConwayRuleDefect.UtxoState(UtxoStateDefect.Vocab(error)) =>
        Left(ChainError.StateOutOfRange(slot, error))
      case ConwayRuleDefect.UtxoState(cause: UtxoStateDefect.StoredOutput) =>
        none(ConwayBlockDefect.UtxoState(cause))
      case ConwayRuleDefect.Gov(GovDefect.Vocab(error)) =>
        Left(ChainError.StateOutOfRange(slot, error))
      case ConwayRuleDefect.Gov(cause: GovDefect.ProposalIndexOverflow) =>
        none(ConwayBlockDefect.Gov(cause))
      case ConwayRuleDefect.ProposalsRead(cause) => none(ConwayBlockDefect.ProposalsRead(cause))

  /** What a defect of Alonzo's or Babbage's era rules on a block of `era` comes to for the node
    * (#85), placed as [[conwayDefect]] places Conway's, by a total match with no default: a script
    * named by its transaction, a verifier's failure, a quantity of the state out of range and the
    * defects of a transaction the flat rules refuse the block for keep the flat rules' routes; the
    * rest, a script no transaction names, a stored output the era does not read and a record of the
    * governance state that does not read into the era's, is no verdict, the block withheld and the
    * node going on ([[ChainError.AlonzoBlock]], `BlockNoVerdict.ofAlonzo`; issue 567).
    */
  private[node] def alonzoDefect(
      slot: BigInt,
      era: Era,
      defect: AlonzoRuleDefect
  ): Either[ChainError, BlockFailure] =
    def none(cause: AlonzoBlockDefect): Either[ChainError, BlockFailure] =
      Left(ChainError.AlonzoBlock(slot, era, cause))
    defect match
      case AlonzoRuleDefect.ScriptUnavailable(unavailable) => Right(BlockFailure.Tx(unavailable))
      case AlonzoRuleDefect.Unavailable(cause) => none(AlonzoBlockDefect.Unavailable(cause))
      case AlonzoRuleDefect.Ledger(cause)      => ledgerDefect(slot, cause)
      case AlonzoRuleDefect.UtxoState(UtxoStateDefect.Vocab(error)) =>
        Left(ChainError.StateOutOfRange(slot, error))
      case AlonzoRuleDefect.UtxoState(cause: UtxoStateDefect.StoredOutput) =>
        none(AlonzoBlockDefect.UtxoState(cause))
      case AlonzoRuleDefect.GovStateRead(cause) => none(AlonzoBlockDefect.GovStateRead(cause))

  /** What a defect of Shelley's, Allegra's or Mary's era rules on a block of `era` comes to for the
    * node (#85), placed as [[alonzoDefect]] places Alonzo's and Babbage's, by a total match with no
    * default: a quantity of the state out of range, a verifier's failure and the defects of a
    * transaction's own bytes keep the flat rules' routes ([[ledgerDefect]]); a stored output the
    * era does not read, a record of the governance state that does not read into the era's and a
    * pool's parameters in another layout than the node's state of the pool
    * (`LedgerFailure.PoolParamsLayout`), which are the node's own and no fault of the peer, are no
    * verdict ([[ChainError.ShelleyBlock]], `BlockNoVerdict.ofShelley`; issue 567): the block
    * withheld and the node going on while it follows its peers, a restart's replay of the stored
    * tail stopped before it adopts the tail.
    */
  private[node] def shelleyDefect(
      slot: BigInt,
      era: Era,
      defect: ShelleyRuleDefect
  ): Either[ChainError, BlockFailure] =
    def none(cause: ShelleyBlockDefect): Either[ChainError, BlockFailure] =
      Left(ChainError.ShelleyBlock(slot, era, cause))
    defect match
      case ShelleyRuleDefect.Ledger(cause: LedgerFailure.PoolParamsLayout) =>
        none(ShelleyBlockDefect.PoolParamsLayout(cause))
      case ShelleyRuleDefect.Ledger(cause) => ledgerDefect(slot, cause)
      case ShelleyRuleDefect.UtxoState(UtxoStateDefect.Vocab(error)) =>
        Left(ChainError.StateOutOfRange(slot, error))
      case ShelleyRuleDefect.UtxoState(cause: UtxoStateDefect.StoredOutput) =>
        none(ShelleyBlockDefect.UtxoState(cause))
      case ShelleyRuleDefect.GovStateRead(cause) => none(ShelleyBlockDefect.GovStateRead(cause))

  /** A defect of a transaction's rules ([[LedgerDefect]]) as the flat rules route it: a script
    * named by its transaction and a verifier's failure withhold the block (`BlockFailure.Tx`, which
    * `Follower.judge` reads as no verdict), a quantity of the state out of range is no verdict, and
    * the rest is the refusal the flat rules give the block.
    */
  private def ledgerDefect(slot: BigInt, cause: LedgerDefect): Either[ChainError, BlockFailure] =
    cause match
      case unavailable: LedgerFailure.Unavailable   => Right(BlockFailure.Tx(unavailable))
      case unverifiable: LedgerFailure.Unverifiable => Right(BlockFailure.Tx(unverifiable))
      case LedgerFailure.StateOutOfRange(_, error) =>
        Left(ChainError.StateOutOfRange(slot, error))
      // refused, as the flat rules refuse the block for them
      case refused @ (_: LedgerFailure.Vocab | _: LedgerFailure.Undecodable |
          _: LedgerFailure.PoolParamsLayout) =>
        Right(BlockFailure.Tx(refused))

  /** The node's bookkeeping after `announced` 's block, whose leadership `leader` established: the
    * era, the epoch's statistics and the completed epoch's, and the Byron prefix finished.
    */
  private[node] def followed(
      pre: Pre,
      announced: Header.Shelley,
      epoch: BigInt,
      leader: xyz.kd5ujc.scarab.ledger.LeaderCheck
  ): ConsensusExtras =
    val follow = pre.consensus.follow
    val previous = follow.stats.filter(_.epoch == epoch)
    val finished = follow.stats.filter(_.epoch != epoch).orElse(follow.completed)
    pre.consensus.copy(
      follow = follow.copy(
        era = Some(announced.era),
        stats = Some(previous.getOrElse(EpochStats(epoch, announced.era, 0, 0, 0)).record(leader)),
        completed = finished
      ),
      byron = pre.consensus.byron.finish
    )

  /** What the header rules read of the ticked ledger: the parameters in force, the genesis
    * delegations at the slot and the pool distribution of the leader check (`nesPd`).
    */
  private final case class View(
      params: xyz.kd5ujc.scarab.ledger.ProtocolParams,
      genDelegs: Map[Bytes, xyz.kd5ujc.scarab.ledger.GenDelegPair],
      pools: xyz.kd5ujc.scarab.ledger.PoolDistribution
  )

  private def ledgerView(ticked: EraNes, slot: BigInt): View = ticked match
    case i: EraNes.InEra[e] =>
      val ledger = new MirrorEraRead[e](i.nes)(using i.era)
      View(ledger.params, ledger.genDelegsAt(slot), ledger.leaderPools(nextEpoch = false))
