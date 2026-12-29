// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node

import cats.data.{EitherT, NonEmptyChain}
import cats.syntax.all.*
import scala.collection.immutable.SortedSet
import xyz.kd5ujc.scarab.codec.{Bytes, Rational}
import xyz.kd5ujc.scarab.consensus.{DijkstraCrossing, Praos2, PraosConfig}
import xyz.kd5ujc.scarab.consensus.leios.LeiosCertification
import xyz.kd5ujc.scarab.consensus.state.{
  ChainDepState,
  EraHistory,
  MirrorClock,
  MirrorExtras,
  MirrorState,
  MirrorStep,
  Placement,
  ProtocolState,
  StateMirror
}
import xyz.kd5ujc.scarab.ledger.{
  BlockFailure,
  BlockRule,
  ChainError,
  DijkstraBlockDefect,
  ForgeCertifyProblem,
  ForgeError,
  Header,
  LeaderCheck,
  LedgerGlobals,
  LeiosCertRejection,
  LeiosCertificationDefect,
  LeiosHeader,
  NodeError,
  PlutusStats,
  PosixClock,
  Praos2Defect,
  Praos2Error,
  ProviderDefect,
  TxEnv,
  TxIn,
  TxsTotals
}
import xyz.kd5ujc.scarab.ledger.era.{
  BothLevels,
  EraBlockBody,
  EraTx,
  PParams,
  Proposals,
  Tx,
  TxLevel
}
import xyz.kd5ujc.scarab.ledger.era.Block as EraBlockOf
import xyz.kd5ujc.scarab.ledger.era.dijkstra.{
  DijkstraBlock,
  DijkstraBlockError,
  DijkstraBlockHeader,
  EndorserBlock
}
import xyz.kd5ujc.scarab.ledger.era.rules.{
  BbodyPredFailure,
  DijkstraBbody,
  DijkstraBlockRun,
  DijkstraClosure,
  DijkstraPhase2,
  DijkstraRuleDefect,
  DijkstraUtxoContext,
  GovDefect,
  LeiosClosureDefect,
  PoolDefect,
  ShelleyBbodyState,
  UtxoStateDefect
}
import xyz.kd5ujc.scarab.ledger.rules.{EraBlock, EraNes, Globals}
import xyz.kd5ujc.scarab.ledger.state.{
  Dijkstra,
  LeiosCommittee,
  NewEpochState,
  NodeExtras,
  ShelleyBasedEra,
  SlotNo,
  WithOrigin,
  Word64
}
import xyz.kd5ujc.scarab.plutus.PlutusBackend
import xyz.kd5ujc.scarab.protocol.{EbPoint, Era, LeiosTxHash, ReferenceBuild}

/** A Dijkstra block applied on the era types in the Leios build, as `Forker.applyBlock` applies one
  * (ouroboros-consensus e22007791 `Storage/LedgerDB/Forker.hs:474-545`). Every path of the node
  * runs it: block application, and the replay of the received log and of the immutable store, all
  * through [[MirrorRules]], which has no reapplication of its own; so the endorser block a block
  * certifies is applied before its tick wherever the reference applies or reapplies the block
  * (`ReapplyVal` and `ApplyVal` both, `withValues`, `:484-511`), with every check.
  *
  * The order is the reference's, after one check of the node's own: a certificate whose claim chain
  * selection does not hold established (one its check of the certificate on the block's arrival,
  * `checkLeiosCert`, ouroboros-consensus d6856cd1 `Storage/ChainDB/Impl/ChainSel.hs:1503-1545`,
  * could not decide, or a forged block's, whose verdict that check does not use) is judged as that
  * check judges it ([[LeiosClaimCheck.backstop]], read with the block), and its rejection refuses
  * the block as that check refuses it ([[BlockFailure.LeiosCert]]) before any endorser block is
  * applied. Then:
  *   1. for a block that carries a certificate on a parent whose ledger state holds an
  *      announcement, the endorser block it announced read from the store, decoded once, and
  *      applied to that state, unticked, without validation (`applyEndorserBlockIfCertified`,
  *      `:518-545`; [[applyEndorserBlockIfCertified]]): a missing or undecodable endorser block, or
  *      one whose references are not the announced ones, stops the node
  *      ([[DijkstraBlockDefect.Closure]]), as the reference's exceptions do; the certificate itself
  *      is judged by BBODY alone (LEIOSCERT, cardano-ledger 2db03976);
  *   1. the block ticked, BBODY run on it, then its header checked by Praos2 with the ledger view
  *      of the state ticked before BBODY (`tickThenApply`; `applyHelper`,
  *      `Ledger/Extended.hs:297-311`), the state's cumulative transaction bytes gaining the block's
  *      and the endorser block's.
  *
  * BBODY is a body program ([[DijkstraBlockRun.program]]) the caller runs serially or through the
  * node's bounded workers (ADR 0018), each to the same result ([[ready]]), the node's phase-2
  * observer (`--plutus-cases`), if any, told of its batches' scripts as the serial run tells it;
  * the closure's transactions run no script (`ValidateNone`) and are not observed. The steps before
  * it and after it run in the caller's order around it. A verdict on the block is a
  * [[BlockFailure]]; what the node has no verdict on is a [[ChainError]], never a verdict: the
  * follower withholds the block for a limit of this build valid peer input can meet
  * (`BlockNoVerdict.ofDijkstra`), and stops for the rest.
  *
  * The header gate ([[Praos2Headers]]) and this application share Praos2's configuration, the
  * chain-dependent state's translation and the tip ([[Praos2Headers.config]],
  * [[Praos2Headers.translated]], [[Praos2Headers.tipOf]]), and report differently where the
  * reference's two checks do: the gate validates a header against the ledger view forecast from its
  * anchor (`validateHeader` in the ChainSync client, `MiniProtocol/ChainSync/Client.hs:1934-1990`),
  * the envelope checks of every era first, while the application validates it against the view of
  * the block's own ticked state and only after BBODY (`applyHelper`), where Praos2's envelope
  * checks the checkpoints, the block number, slot and previous hash.
  */
private[node] object MirrorDijkstra:
  /** The application's steps: the node's stop, the block's refusal, or a value. */
  private[node] type Step[A] = EitherT[[x] =>> Either[ChainError, x], BlockFailure, A]

  /** What a block comes to: the node's stop, the block's refusal, or the state after it. */
  type Applied = Either[ChainError, Either[BlockFailure, MirrorState]]

  /** What the endorser-block store holds for an endorser block: its references' bytes
    * (`lookupEbBody`) and its closure (`lookupEbClosure`).
    */
  type Stored = (Option[Bytes], Option[Vector[(LeiosTxHash, Bytes)]])

  /** The endorser block a block applies before its tick: its point, the parent ledger state's
    * announcement ([[announcedPoint]]), and what the store holds for it, decoded once
    * ([[DijkstraClosure.resolveEndorserBlock]]; `ResolveEndorserBlock` and `decodeEndorserBlock`,
    * ouroboros-consensus e22007791 `Storage/LedgerDB/Forker.hs:639-644`, `Shelley/Leios.hs:86-98`).
    */
  final case class Certified(
      point: EbPoint,
      endorserBlock: Either[LeiosClosureDefect, EndorserBlock]
  )

  /** What [[MirrorRules]] read for a Dijkstra block before its rules run: the block decoded into
    * the era's types, or why its bytes are not one ([[DijkstraBlockError]]), the endorser block it
    * applies as the store holds it ([[resolve]]), and the rejection of its certificate where chain
    * selection did not hold its claim established ([[LeiosClaimCheck.backstop]]). What is not read
    * is computed here: the block decoded, and an endorser block it applies resolved with no store,
    * which meets none; a certificate not judged is not rejected.
    */
  final case class Read(
      block: Option[Either[DijkstraBlockError, EraBlockOf[DijkstraBlockHeader, Dijkstra]]],
      certified: Option[Certified],
      rejected: Option[LeiosCertRejection]
  )

  /** The totals of the transactions a Dijkstra block brings to the ledger (`foldMap snd eb <>
    * blockTxsTotals blk`, ouroboros-consensus ee9649b0
    * `Ouroboros/Consensus/Storage/LedgerDB/Forker.hs:515`; `Shelley/Leios.hs:82-85, 184-188`):
    * those of the endorser block it certifies, then its own.
    */
  def txsTotals(read: Read): TxsTotals =
    read.certified
      .flatMap(_.endorserBlock.toOption)
      .foldMap(eb => TxsTotals.of[Dijkstra](eb.transactions)) |+|
      read.block
        .flatMap(_.toOption)
        .foldMap(b => TxsTotals.of[Dijkstra](EraBlockBody.dijkstra.txSeqBlockBody(b.blockBody)))

  /** `ledgerAnnouncedLeiosPoint (ledgerState st) <* blockLeiosCert blk` (`Forker.hs:532`,
    * ouroboros-consensus e22007791; `Shelley/Leios.hs:65-71`): the point of the parent ledger
    * state's last announcement (`lsLastEbAnnouncement`), at the slot of the header that made it and
    * the hash of the announced references, where the block carries a certificate (`certifies`);
    * none otherwise. Every era's ledger state has the field, and only Dijkstra's BBODY sets it.
    */
  def announcedPoint(parent: EraNes, certifies: Boolean): Option[EbPoint] =
    parent match
      case i: EraNes.InEra[e] =>
        i.nes.es.ls.lastEbAnnouncement
          .filter(_ => certifies)
          .map(a =>
            EbPoint(
              xyz.kd5ujc.scarab.protocol.LeiosWord.Word64.fromUnsigned(a.slotNo.word.bits),
              a.announcement.hash
            )
          )

  /** The endorser block at `point` as the store holds it, its references and its closure from
    * `lookup` (`lookupEbBody`, `lookupEbClosure`), decoded once
    * ([[DijkstraClosure.resolveEndorserBlock]]).
    */
  def resolve[F[_]: cats.Functor](
      point: EbPoint,
      lookup: EbPoint => F[Stored],
      build: ReferenceBuild
  ): F[Certified] =
    lookup(point).map((references, stored) =>
      Certified(point, DijkstraClosure.resolveEndorserBlock(point.hash, references, stored, build))
    )

  object Read:
    val none: Read = Read(None, None, None)

  /** The basis of a state's Leios committee ([[LeiosCertification.committeeBasis]]), none before
    * Dijkstra: what [[MirrorRules]] keeps a committee by.
    */
  def committeeBasis(
      nes: EraNes
  ): Either[LeiosCertificationDefect, Option[(LeiosCommittee, Rational)]] = nes match
    case i: EraNes.InEra[e] => LeiosCertification.committeeBasis(i.nes)(using i.era)

  /** The inputs of transactions, at every level, whose stored outputs the rules read: the keys of
    * an endorser block's closure, each transaction's own (`leiosClosureTxKeySets`, which is
    * `getTransactionKeySets`, `Shelley/Ledger/Leios.hs:198`, ouroboros-consensus 2416493b), in the
    * ledger's order of inputs, so that inputs of one hash code cost no more than others.
    */
  def inputs(txs: Vector[Tx[TxLevel.Top, Dijkstra]]): SortedSet[TxIn] =
    txs.foldLeft(SortedSet.empty[TxIn])((keys, tx) =>
      keys ++ EraTx.dijkstra.bodyOf.allInputs(
        EraTx.dijkstra.body[TxLevel.Top](tx)(using BothLevels.Top)
      )
    )

  /** The keys of a ranking block's transactions (`getBlockKeySets`, `Shelley/Ledger/Ledger.hs:669`,
    * through `neededTxInsForBlock`, cardano-ledger 9df9f98c `Cardano/Ledger/Block.hs:104-110`):
    * their inputs at every level, less those whose transaction is one of the same block, whatever
    * their index, which no store holds.
    */
  def blockInputs(txs: Vector[Tx[TxLevel.Top, Dijkstra]]): SortedSet[TxIn] =
    val b = EraTx.dijkstra.bodyOf
    val ids = txs
      .map(tx =>
        b.id[TxLevel.Top](EraTx.dijkstra.body[TxLevel.Top](tx)(using BothLevels.Top))(using b.top)
      )
      .toSet
    inputs(txs).filterNot(in => ids.contains(in.id))

  /** What a Dijkstra block's rules read from the store: its own keys ([[blockInputs]]) and the
    * endorser block's it applies ([[inputs]]), read with them as `applyEndorserBlockIfCertified`
    * reads both (`readTables`, `Forker.hs:531-545`, ouroboros-consensus e22007791).
    */
  def readSet(
      txs: Vector[Tx[TxLevel.Top, Dijkstra]],
      certified: Option[Certified]
  ): SortedSet[TxIn] =
    blockInputs(txs) ++
      certified
        .flatMap(_.endorserBlock.toOption)
        .fold(SortedSet.empty[TxIn])(eb => inputs(eb.transactions))

  private def halt[A](e: Either[ChainError, A]): Step[A] = EitherT.liftF(e)
  private def refuse[A](e: Either[BlockFailure, A]): Step[A] =
    EitherT.fromEither[[x] =>> Either[ChainError, x]](e)

  private def stop(slot: BigInt, defect: DijkstraBlockDefect): ChainError =
    ChainError.DijkstraBlock(slot, defect)

  /** A defect of the rules as the node meets it on the other eras' path: a quantity of the state
    * outside its type stops the node ([[ChainError.StateOutOfRange]]); a transaction's defect is a
    * [[BlockFailure.Tx]], which `MirrorRules` and the follower read as no verdict where it is one;
    * a BLS library's failure is a provider defect ([[BlockFailure.Unverifiable]]); a script the
    * evaluator cannot judge, named by its transaction, its level and its redeemer, is a
    * transaction's defect too (`LedgerFailure.Unavailable`), which the follower withholds the block
    * for as it does the other eras' (`BlockNoVerdict.Evaluation`, #85), and one the run could not
    * name is [[DijkstraBlockDefect.Unavailable]], withheld the same way; the rest stop the node
    * ([[DijkstraBlockDefect]]).
    */
  private[node] def ruleDefect(
      slot: BigInt,
      defect: DijkstraRuleDefect
  ): Either[ChainError, BlockFailure] =
    defect match
      case DijkstraRuleDefect.Unavailable(cause) =>
        Left(stop(slot, DijkstraBlockDefect.Unavailable(cause)))
      case DijkstraRuleDefect.UtxoState(UtxoStateDefect.Vocab(error)) =>
        Left(ChainError.StateOutOfRange(slot, error))
      case DijkstraRuleDefect.UtxoState(cause: UtxoStateDefect.StoredOutput) =>
        Left(stop(slot, DijkstraBlockDefect.UtxoState(cause)))
      case DijkstraRuleDefect.Ledger(cause) => Right(BlockFailure.Tx(cause))
      case DijkstraRuleDefect.Pool(PoolDefect.BlsKeyUnverifiable(_, error)) =>
        Right(BlockFailure.Unverifiable(BlockRule.Ledger, ProviderDefect.Bls(error)))
      case DijkstraRuleDefect.Gov(GovDefect.Vocab(error)) =>
        Left(ChainError.StateOutOfRange(slot, error))
      case DijkstraRuleDefect.Gov(cause: GovDefect.ProposalIndexOverflow) =>
        Left(stop(slot, DijkstraBlockDefect.Gov(cause)))
      case DijkstraRuleDefect.Leios(LeiosCertificationDefect.Native(cause)) =>
        Right(BlockFailure.Unverifiable(BlockRule.Ledger, ProviderDefect.Bls(cause)))
      case DijkstraRuleDefect.Leios(defect) =>
        Left(stop(slot, DijkstraBlockDefect.Certification(defect)))
      case DijkstraRuleDefect.EndorserBlock(cause) =>
        Left(stop(slot, DijkstraBlockDefect.Closure(LeiosClosureDefect.InvalidReferences(cause))))

  /** A run of the era rules: a defect ([[ruleDefect]]), the refusal's failures, or its value. */
  private def judged[A](
      slot: BigInt,
      run: Either[DijkstraRuleDefect, Either[NonEmptyChain[BbodyPredFailure[Dijkstra]], A]]
  ): Step[A] =
    EitherT(run match
      case Left(defect)          => ruleDefect(slot, defect).map(Left(_))
      case Right(Left(failures)) => Right(Left(BlockFailure.DijkstraBbody(failures)))
      case Right(Right(value))   => Right(Right(value)))

  private[node] def inDijkstra(nes: EraNes): Option[NewEpochState[Dijkstra]] = nes match
    case i: EraNes.InEra[e] =>
      i.era match
        case ShelleyBasedEra.SDijkstra => Some(i.nes)
        case ShelleyBasedEra.SShelley | ShelleyBasedEra.SAllegra | ShelleyBasedEra.SMary |
            ShelleyBasedEra.SAlonzo | ShelleyBasedEra.SBabbage | ShelleyBasedEra.SConway =>
          None

  /** The parameters in force in `nes`. */
  private def pparamsOf(nes: NewEpochState[Dijkstra]): PParams[Dijkstra] =
    nes.es.ls.utxo.gov.cgsCurPParams

  /** The proposals of `nes` 's governance state. */
  private def proposalsOf(nes: NewEpochState[Dijkstra]): Proposals[Dijkstra] =
    nes.es.ls.utxo.gov.cgsProposals

  /** `nes` with `proposals` as its governance state's. */
  private def withProposals(
      nes: NewEpochState[Dijkstra],
      proposals: Proposals[Dijkstra]
  ): NewEpochState[Dijkstra] =
    val ls = nes.es.ls
    nes.copy[Dijkstra](es =
      nes.es.copy[Dijkstra](ls =
        ls.copy[Dijkstra](utxo =
          ls.utxo.copy[Dijkstra](gov = ls.utxo.gov.copy(cgsProposals = proposals))
        )
      )
    )

  /** What every run of the era rules on the block reads beyond the state. */
  private[node] final case class Env(
      slot: BigInt,
      globals: Globals,
      context: DijkstraUtxoContext,
      clock: PosixClock,
      backend: PlutusBackend,
      config: PraosConfig
  )

  /** `applyEndorserBlockIfCertified` (ouroboros-consensus e22007791
    * `Storage/LedgerDB/Forker.hs:515-545`) of the endorser block `certified` on `parent`, the
    * unticked state before the certifying block, whose tip is at `tipSlot`: the endorser block as
    * the store held it, decoded ([[DijkstraClosure.resolveEndorserBlock]]), then applied without
    * validation ([[DijkstraBlockRun.endorserBlock]], `applyEndorserBlockNoValidation`,
    * `Shelley/Leios.hs:127-145`) at [[lastTickSlotNo]] of `parent`, with `parent` 's parameters and
    * account; the state after it.
    */
  private def closure(
      env: Env,
      certified: Certified,
      parent: NewEpochState[Dijkstra],
      tipSlot: Option[SlotNo]
  ): Step[NewEpochState[Dijkstra]] =
    for
      eb <- halt(
        certified.endorserBlock.leftMap(d => stop(env.slot, DijkstraBlockDefect.Closure(d)))
      )
      applied <- judged(
        env.slot,
        DijkstraBlockRun.endorserBlock(
          env.globals,
          lastTickSlotNo(parent, tipSlot),
          pparamsOf(parent),
          parent.es.chainAccount,
          eb,
          env.context,
          parent.es.ls,
          proposalsOf(parent),
          env.backend.evaluator,
          env.config.verdicts,
          env.backend.decoder,
          env.clock.posix
        )
      )
      (ls, after) = applied
    yield withProposals(parent.copy[Dijkstra](es = parent.es.copy[Dijkstra](ls = ls)), after)

  /** The slot TICK last ran at in `parent`, `nesLastTickSlotNo`, which the EB rule reads
    * (cardano-ledger 2db03976 `Rules/Eb.hs:206`, `Shelley/LedgerState/Types.hs:303-305`): TICK set
    * it when it ticked the block that left `parent` (`Shelley/Rules/Tick.hs:277-278`). A state of
    * the 11.1 or 11.2 layout (whose Dijkstra state no build reads) has no such field, nor an
    * endorser block to apply: its tip's slot, zero at the origin, as rc-2026w47 gave the rule
    * (`Leios.hs:237`, ouroboros-consensus 2416493b).
    */
  private def lastTickSlotNo(parent: NewEpochState[Dijkstra], tipSlot: Option[SlotNo]): SlotNo =
    parent.layout match
      case NewEpochState.Layout.Leios(slot)  => slot
      case NewEpochState.Layout.Node12(slot) => slot
      case NewEpochState.Layout.Node11_1(_) | NewEpochState.Layout.Node11_2(_) =>
        SlotNo.fromUnsigned(DijkstraClosure.tipSlot(tipSlot).toLong)

  /** The certified endorser block applied on the forging path (`partitionMempool`,
    * `NodeKernel/Forge.hs:826-841`, ouroboros-consensus 2416493b): the endorser block at `point`,
    * as the store held it and decoded (`resolved`), applied to `parent`, the unticked state of the
    * block forged in `env` 's slot, whose tip is at `tipSlot`, as block application applies it
    * ([[closure]]). Whatever keeps it from applying leaves the forged block without the certificate
    * (`NodeKernel/Forge.hs:669-671`, ouroboros-consensus ee9649b0): a defect of the rules as block
    * application meets it, and a refusal there a [[ForgeCertifyProblem.ClosureRefused]].
    */
  private[node] def closedForForging(
      env: Env,
      point: EbPoint,
      resolved: Either[LeiosClosureDefect, EndorserBlock],
      parent: NewEpochState[Dijkstra],
      tipSlot: Option[SlotNo]
  ): Either[NodeError, NewEpochState[Dijkstra]] =
    closure(env, Certified(point, resolved), parent, tipSlot).value match
      case Left(halted) => Left(halted)
      case Right(Left(refused)) =>
        Left(ForgeError.Certify(ForgeCertifyProblem.ClosureRefused(point.hash, refused)))
      case Right(Right(nes)) => Right(nes)

  /** `applyEndorserBlockIfCertified` (`Forker.hs:518-545`, ouroboros-consensus e22007791): for a
    * block that carries a certificate (`certifies`) on a parent whose ledger state holds an
    * announcement ([[announcedPoint]]), the endorser block announced applied to the parent,
    * unticked ([[closure]]), as the store held it (`certified`, read for that point, or resolved
    * here with no store, which meets none); the parent unchanged otherwise. The certificate itself
    * is not judged here: chain selection's check judges it before (on arrival, or, where that could
    * not decide, as [[ready]] reads [[LeiosClaimCheck.backstop]]'s verdict), and BBODY after
    * (LEIOSCERT). Only Dijkstra has endorser blocks, and only its BBODY records an announcement:
    * one in another era's state, which no state holds, is the node's stop
    * (`NotSupportedApplyEndorserBlock`, `Shelley/Leios.hs:74-77`). The state the block is ticked
    * from.
    */
  private[node] def applyEndorserBlockIfCertified(
      env: Env,
      state: MirrorState,
      stamped: EraNes,
      certifies: Boolean,
      certified: Option[Certified]
  ): Step[EraNes] =
    announcedPoint(stamped, certifies) match
      case None => EitherT.pure(stamped)
      case Some(point) =>
        val read = certified
          .filter(_.point == point)
          .getOrElse(
            resolve[cats.Id](point, _ => (None, None), env.globals.ledger.referenceBuild)
          )
        for
          parent <- halt(
            inDijkstra(stamped).toRight(
              stop(
                env.slot,
                DijkstraBlockDefect.Closure(LeiosClosureDefect.NotSupported(point.hash))
              )
            )
          )
          nes <- closure(
            env,
            read,
            parent,
            state.ext.headerState.tip match
              case WithOrigin.At(tip) => Some(tip.slot)
              case WithOrigin.Origin  => None
          )
        yield EraNes.InEra(ShelleyBasedEra.SDijkstra, nes)

  /** What the hard-fork combinator's tick reads for a block on `state` (`EraBlock.Context`). */
  private[node] def tickContextOf(env: Env, state: MirrorState): EraBlock.Context =
    EraBlock.Context(
      env.globals,
      env.config.forks.transition(env.config.geometry.k),
      MirrorStep.afterVotingOf(state)
    )

  /** The state BBODY runs on: the endorser block a block certifies applied to its parent, unticked
    * ([[applyEndorserBlockIfCertified]], `Forker.hs:509-511`, ouroboros-consensus e22007791), and
    * only then the tick to the block's slot (`tickThenApply`), in Dijkstra.
    */
  private[node] def closedThenTicked(
      env: Env,
      tickContext: EraBlock.Context,
      state: MirrorState,
      announced: Header.Shelley,
      stamped: EraNes,
      certifies: Boolean,
      certified: Option[Certified]
  ): Step[NewEpochState[Dijkstra]] =
    for
      unticked <- applyEndorserBlockIfCertified(env, state, stamped, certifies, certified)
      ticked <- refuse(
        EraBlock.tickedTo(tickContext)(unticked, announced, Era.Dijkstra, announced.hash)
      )
      tickedNes <- refuse(
        inDijkstra(ticked).toRight(BlockFailure.LedgerEra(ticked.toEra, announced.era))
      )
    yield tickedNes

  /** The header checks of Praos2 against the state ticked before BBODY, with the header gate's
    * setup (`Praos2Headers`; `validateHeader`, `HeaderValidation.hs:374-386, 518-526`,
    * ouroboros-consensus 2416493b): the parent's chain-dependent state, translated into Praos2's
    * where it is Praos's (`translateChainDepState`, `Protocol/Praos2.hs:189-209`), ticked with the
    * ticked state's own ledger view (`protocolLedgerView`, `currentForecast`,
    * `Shelley/Ledger/SupportsProtocol.hs:93-102`), then the header's envelope and protocol rules
    * ([[Praos2.validate]]).
    */
  private def headerChecks(
      env: Env,
      state: MirrorState,
      pre: MirrorRules.Pre,
      header: LeiosHeader,
      ticked: NewEpochState[Dijkstra],
      epoch: BigInt
  ): Step[ProtocolState] =
    val config = Praos2Headers.config(env.config)
    val translated = Praos2Headers.translated(pre.protocol)
    def vocab[A](e: Either[xyz.kd5ujc.scarab.ledger.state.VocabError, A]): Step[A] =
      halt(e.leftMap(v => stop(env.slot, DijkstraBlockDefect.Header(Praos2Defect.Vocabulary(v)))))
    for
      slot <- vocab(SlotNo.fromBigInt(env.slot))
      view <- halt(
        DijkstraCrossing
          .forecastInEra(env.globals, slot, WithOrigin.At(slot), ticked)
          .leftMap(e => stop(env.slot, DijkstraBlockDefect.View(e)))
      )
      chainDep <- refuse(
        Praos2Headers.chainDep(translated, Era.Dijkstra).leftMap(BlockFailure.Praos(_))
      )
      at <- vocab(Praos2Headers.tipOf(StateMirror.anchorOf(state.ext.headerState.tip)))
      tick <- halt(
        Praos2
          .tick(config, view, slot, Praos2.ChainState(at, chainDep))
          .leftMap(d => stop(env.slot, DijkstraBlockDefect.Header(d)))
      )
      next <- EitherT[[x] =>> Either[ChainError, x], BlockFailure, Praos2.ChainState](
        Praos2.validate(config, header, tick) match
          case Right(next)             => Right(Right(next))
          case Left(e: Praos2Error)    => Right(Left(BlockFailure.Praos2(e)))
          case Left(d: Praos2Defect)   => Left(stop(env.slot, DijkstraBlockDefect.Header(d)))
          case Left(p: ProviderDefect) => Right(Left(BlockFailure.Unverifiable(BlockRule.Praos, p)))
      )
    yield ProtocolState(ChainDepState.Praos2(next.protocol), translated.extras.copy(epoch = epoch))

  /** BBODY on the ticked state as a body program (`dijkstraBbodyTransition`,
    * [[DijkstraBlockRun.program]]), with its parameters, account and proposals, and the system
    * start and era history of the context, which the node runs serially or through its bounded
    * workers (ADR 0018), each to the same result. The network and the validation policy are the
    * run's own, from the globals.
    */
  private def bbody(
      env: Env,
      ticked: NewEpochState[Dijkstra],
      block: EraBlockOf[DijkstraBlockHeader, Dijkstra],
      observer: Option[DijkstraPhase2.Observation => Unit]
  ): DijkstraBlockRun.Body =
    DijkstraBlockRun.program(
      env.globals,
      DijkstraBbody.mkDijkstraBlockEnv(ticked),
      block,
      env.context.systemStart,
      env.context.epochInfo,
      ShelleyBbodyState[Dijkstra](ticked.es.ls, ticked.bcur),
      proposalsOf(ticked),
      env.backend.evaluator,
      env.config.verdicts,
      env.backend.decoder,
      env.clock.posix,
      observer
    )

  /** What BBODY's result `result` on the ticked state makes of it: the state after it, and the
    * node's phase-2 counters of the block's scripts, from zero; or the refusal or defect.
    */
  private def bbodyAfter(
      env: Env,
      ticked: NewEpochState[Dijkstra],
      result: DijkstraBlockRun.Result
  ): Step[(NewEpochState[Dijkstra], PlutusStats)] =
    judged(env.slot, result).map(applied =>
      (
        withProposals(
          ticked.copy[Dijkstra](
            bcur = applied.state.blocksMade,
            es = ticked.es.copy[Dijkstra](ls = applied.state.ls)
          ),
          applied.proposals
        ),
        applied.plutus
      )
    )

  /** What the era rules read for `announced` 's block on `state`: the slot, the globals, the UTxO
    * rules' context, with every check, and the clock of the state's era history at its tip
    * ([[MirrorClock]]), the plutus backend and the configuration.
    */
  private[node] def envOf(
      state: MirrorState,
      announced: Header.Shelley,
      config: PraosConfig,
      globals: LedgerGlobals,
      byronParams: EraHistory.ByronParams,
      backend: PlutusBackend
  ): Env = envAt(state, announced.slot, announced.era, config, globals, byronParams, backend)

  /** What the era rules read for a block of `era` in `slot` on `state` ([[envOf]]). */
  private[node] def envAt(
      state: MirrorState,
      slot: BigInt,
      era: Era,
      config: PraosConfig,
      globals: LedgerGlobals,
      byronParams: EraHistory.ByronParams,
      backend: PlutusBackend
  ): Env =
    import xyz.kd5ujc.scarab.node.read.ChainRead.given
    val base = Globals(globals, config.geometry)
    val resolved = state.consensus.byron.firstShelleyEpoch.fold(base)(base.resolved)
    val geometry = resolved.geometry
    val placement = Placement(geometry, byronParams, config.forks)
    Env(
      slot,
      resolved,
      DijkstraUtxoContext(
        globals.network,
        globals.systemStart,
        MirrorClock.horizon(state, placement, era, slot),
        TxEnv.Validation.All
      ),
      MirrorClock.of(globals.systemStart, state, placement, era, slot),
      backend,
      config.copy(geometry = geometry)
    )

  /** The state after `announced` 's block `raw` on `state`, whose Shelley-based part before the
    * block is `pre`, its BBODY run serially: see the object's description for the order.
    */
  def apply(
      state: MirrorState,
      pre: MirrorRules.Pre,
      announced: Header.Shelley,
      raw: Bytes,
      config: PraosConfig,
      globals: LedgerGlobals,
      byronParams: EraHistory.ByronParams,
      backend: PlutusBackend,
      read: Read,
      observer: Option[DijkstraPhase2.Observation => Unit] = None
  ): Applied =
    ready(state, pre, announced, raw, config, globals, byronParams, backend, read, observer) match
      case MirrorRules.Ready.Done(applied)   => applied
      case run: MirrorRules.Ready.Running[a] => run.finish(run.program.serial)

  /** [[apply]] up to its BBODY: what the block already came to before it (a refusal, or the node's
    * stop), or BBODY's program on the ticked state ([[DijkstraBlockRun.program]]), which the caller
    * runs serially or through the node's bounded workers (ADR 0018), and what its result makes of
    * the block: the state after it, then its header checked against the state ticked before BBODY,
    * and the state assembled, in the reference's order (`applyHelper`,
    * `Ledger/Extended.hs:297-311`, ouroboros-consensus d91b3557, main's pin, the same at 2416493b).
    */
  private[node] def ready(
      state: MirrorState,
      pre: MirrorRules.Pre,
      announced: Header.Shelley,
      raw: Bytes,
      config: PraosConfig,
      globals: LedgerGlobals,
      byronParams: EraHistory.ByronParams,
      backend: PlutusBackend,
      read: Read,
      observer: Option[DijkstraPhase2.Observation => Unit]
  ): MirrorRules.Ready =
    val slot = announced.slot
    val geometry = config.geometry
    val epoch = geometry.epochOf(slot)
    val placement = Placement(geometry, byronParams, config.forks)
    val env = envOf(state, announced, config, globals, byronParams, backend)
    val tickContext = tickContextOf(env, state)
    // a refusal of the bytes is the block's; the node's own readings that disagree are no verdict
    val decoded: Step[EraBlockOf[DijkstraBlockHeader, Dijkstra]] =
      EitherT[[x] =>> Either[ChainError, x], BlockFailure, EraBlockOf[
        DijkstraBlockHeader,
        Dijkstra
      ]](
        read.block.getOrElse(DijkstraBlock.decode(raw, globals.referenceBuild)) match
          case Right(block)                           => Right(Right(block))
          case Left(DijkstraBlockError.Decode(cause)) => Right(Left(BlockFailure.Decode(cause)))
          case Left(DijkstraBlockError.Era(cause)) => Right(Left(BlockFailure.DijkstraEra(cause)))
          case Left(DijkstraBlockError.Projection(cause)) =>
            Left(stop(slot, DijkstraBlockDefect.Projection(cause)))
      )
    val before: Step[(EraBlockOf[DijkstraBlockHeader, Dijkstra], NewEpochState[Dijkstra])] =
      for
        block <- decoded
        header = block.blockHeader.header
        body = block.blockBody
        _ <- refuse(Either.cond(header.hash == announced.hash, (), BlockFailure.HeaderDiffers))
        // what BlockFetch checks (`blockMatchesHeader`, `Shelley/Ledger/Block.hs:224-231`,
        // ouroboros-consensus 2416493b): the body hash; the declared size is BBODY's
        // (`validateBlockBodySize`, cardano-ledger 9df9f98c `Dijkstra/Rules/Bbody.hs:362`)
        _ <- refuse(
          Either.cond(body.hash.bytes == announced.bodyHash, (), BlockFailure.BodyCommitment)
        )
        // a certificate whose claim chain selection does not hold, judged as its check judges it,
        // before anything is applied: its rejection is the block's invalidity the check gives
        // (`ExtValidationErrorLeiosCert`, ouroboros-consensus d6856cd1 `ChainSel.hs:532-540`)
        _ <- refuse(read.rejected.map(BlockFailure.LeiosCert(_)).toLeft(()))
        // the changes the block makes to the UTxO set carry its number, its closure's among them
        stamped = EraNes.mapUtxo(pre.nes)(_.at(announced.blockNo.toLong))
        tickedNes <- closedThenTicked(
          env,
          tickContext,
          state,
          announced,
          stamped,
          body.leiosCert.isDefined,
          read.certified
        )
      yield (block, tickedNes)
    before.value match
      case Left(halted)         => MirrorRules.Ready.Done(Left(halted))
      case Right(Left(refused)) => MirrorRules.Ready.refused(refused)
      case Right(Right((block, tickedNes))) =>
        MirrorRules.Ready.Running[DijkstraBlockRun.Result](
          bbody(env, tickedNes, block, observer),
          result =>
            // `applyHelper` (`Ledger/Extended.hs:297-311`, ouroboros-consensus d91b3557): the
            // ledger's BBODY first, then `validateHeader` with the ledger view of the state ticked
            // before BBODY
            (for
              ran <- bbodyAfter(env, tickedNes, result)
              (nes, plutus) = ran
              praos <- headerChecks(env, state, pre, block.blockHeader.header, tickedNes, epoch)
              next <- refuse(
                assembled(state, pre, announced, placement, nes, praos, plutus)
              )
            yield next).value
        )

  /** The state after `announced` 's block, once its rules passed: `nes` and `praos` the ledger and
    * protocol states after it, and the node's bookkeeping, its phase-2 counters gaining the block's
    * `plutus`, field by field, as a Conway block's do (#85). The Leios layout keeps no cumulative
    * transaction bytes (ouroboros-consensus e22007791 `Shelley/Ledger/Ledger.hs:841-871`).
    */
  private[node] def assembled(
      state: MirrorState,
      pre: MirrorRules.Pre,
      announced: Header.Shelley,
      placement: Placement,
      nes: NewEpochState[Dijkstra],
      praos: ProtocolState,
      plutus: PlutusStats
  ): Either[BlockFailure, MirrorState] =
    val epoch = placement.geometry.epochOf(announced.slot)
    val consensus = MirrorRules.followed(pre, announced, epoch, LeaderCheck.Threshold)
    MirrorStep
      .dijkstraBlock(
        if pre.entered then state.copy(extras = MirrorExtras.InShelley(NodeExtras.empty, consensus))
        else state,
        placement,
        announced,
        EraNes.InEra(ShelleyBasedEra.SDijkstra, nes),
        praos,
        consensus,
        (if pre.entered then PlutusStats.zero else pre.plutus) |+| plutus
      )
      .leftMap(BlockFailure.Mirror(_))
end MirrorDijkstra
