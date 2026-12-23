// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node.forge

import cats.Monad
import cats.mtl.Raise
import cats.syntax.all.*
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.consensus.BlockRef
import xyz.kd5ujc.scarab.consensus.leios.{
  CertifyDecision,
  CertifyDefect,
  LeiosVoting,
  VersionWord16
}
import xyz.kd5ujc.scarab.crypto.bls.RbHash
import xyz.kd5ujc.scarab.ledger.{
  ChainError,
  DijkstraBlockDefect,
  ForgeCertifyProblem,
  ForgeError,
  NodeError,
  PosixClock
}
import xyz.kd5ujc.scarab.ledger.StorageError
import xyz.kd5ujc.scarab.ledger.era.EraPParams
import xyz.kd5ujc.scarab.ledger.era.rules.LeiosClosureDefect
import xyz.kd5ujc.scarab.ledger.rules.EraLedger
import xyz.kd5ujc.scarab.ledger.state.{Dijkstra, NewEpochState}
import xyz.kd5ujc.scarab.network.LocalTxMonitorServer.TxMeasure
import xyz.kd5ujc.scarab.node.Fatal
import xyz.kd5ujc.scarab.node.mempool.{EbMeasure, Mempool, Rejection}
import xyz.kd5ujc.scarab.protocol.EbPoint
import xyz.kd5ujc.scarab.protocol.LeiosWord.Word64

/** The parent a Dijkstra ranking block of a slot is forged on: the chain `chain` at its tip `tip`,
  * the tip's ledger state unticked (`unticked`) and ticked to the slot (`ticked`), and what the tip
  * announced, read from its chain-dependent state ticked to the slot
  * (`tickedProtocolStateLeiosAnnouncement`, which the tick clears across an epoch boundary).
  */
final case class DijkstraParent[S](
    chain: S,
    tip: Option[BlockRef],
    unticked: NewEpochState[Dijkstra],
    ticked: NewEpochState[Dijkstra],
    announced: Option[EbPoint]
):
  /** `validatedUnder`, `toVersionWord16 . pvMajor` of the protocol version of the parameters of
    * `ticked` (`Shelley/Ledger/Forge.hs:112-115`, ouroboros-consensus a65b396b), of
    * `fbCurrentTickedLedgerState`, the parent ticked to the slot whether the block certifies or
    * not: the major version the transaction cache records the endorser block's transactions as
    * validated under.
    */
  def protVer: VersionWord16 =
    VersionWord16.toVersionWord16(
      EraPParams.dijkstra.ppProtocolVersionL.get(ticked.es.ls.utxo.gov.cgsCurPParams).pvMajor
    )

/** What the forge loop's partition of a slot comes to (`partitionMempool`): the ranking block's
  * body and the endorser block it announces, the pool's held transactions the rules had no verdict
  * on, and the certify decision it was made by.
  */
final case class DijkstraPartition(
    body: BlockBuilder.Assembly,
    withheld: Map[Mempool.Ticket, Rejection],
    decision: CertifyDecision
)

/** The Dijkstra branch of the forge loop (ouroboros-consensus 2416493b
  * `ouroboros-consensus-diffusion/src/ouroboros-consensus-diffusion/Ouroboros/Consensus/NodeKernel/Forge.hs`):
  * `decideLeiosCertify` (`:324-396`) and `partitionMempool` (`:731-869`), with the body
  * `forgeShelleyBlock` makes of their outcome (`mkBody`, `mkEb`,
  * `ouroboros-consensus-cardano/src/shelley/Ouroboros/Consensus/Shelley/Ledger/Forge.hs:146-212`).
  */
object DijkstraForge:

  /** Whether the vote state has a certificate for the block forged in `slot` on `parent`
    * (`prepareBlock`, `NodeKernel/Forge.hs:637-646`, ouroboros-consensus ee9649b0): what the parent
    * announced, the certification gap of the parameters of its state ticked to `slot`, which header
    * validation reads too (`certifiablePolyPraos`,
    * `ouroboros-consensus-protocol/src/ouroboros-consensus-protocol/Ouroboros/Consensus/Protocol/PolyPraos.hs:901-932`),
    * at the era's slot length `slotMillis`, and the vote state's certificate for the parent
    * ([[LeiosVoting.decideLeiosCertify]]). Whether the block then certifies is the closure's to say
    * ([[PreparedForging.ahead]]). A gap that cannot be computed, a parent hash of another width and
    * a certificate on genesis stop the node, as the reference's `error` s do.
    */
  def decide[F[_]: Monad, S](
      slot: BigInt,
      slotMillis: BigInt,
      parent: DijkstraParent[S],
      certifying: LeiosCertifying[F, S]
  )(using fatal: Raise[F, Fatal]): F[CertifyDecision] =
    def stop[A](problem: ForgeCertifyProblem): F[A] =
      fatal.raise[Fatal, A](Fatal.Internal(ForgeError.Certify(problem)))
    val pp = EraLedger.curPParams(parent.ticked.es.ls.utxo.gov)
    val gap = LeiosVoting.minCertificationGap(
      slotMillis,
      pp.leiosAnnouncementPeriodLength,
      pp.leiosVotePeriodLength,
      pp.leiosDiffusionPeriodLength
    )
    val tip: Either[ForgeCertifyProblem, Option[RbHash]] = parent.tip.traverse(t =>
      RbHash.fromBytes(t.hash).toRight(ForgeCertifyProblem.TipHashWidth(t.hash.size))
    )
    (gap.leftMap(ForgeCertifyProblem.Gap(_)), tip).tupled match
      case Left(problem) => stop(problem)
      case Right((minGap, tipHash)) =>
        given Raise[F, CertifyDefect] = new Raise[F, CertifyDefect]:
          def functor = Monad[F]
          def raise[E <: CertifyDefect, A](e: E): F[A] = e match
            case CertifyDefect.OnGenesis => stop(ForgeCertifyProblem.OnGenesis)
        LeiosVoting.decideLeiosCertify[F](
          Word64.clamped(slot),
          parent.announced,
          Some(minGap),
          tipHash,
          certifying.certificate
        )

  /** The block forged in `slot` on `parent` without a block prepared for it, because preparation is
    * off or the tip changed since: an ordinary ranking block of the pool's transactions, which
    * neither certifies nor announces an endorser block, whatever certificate and closure the node
    * holds (`forge`, ouroboros-consensus ee9649b0
    * `ouroboros-consensus-diffusion/src/ouroboros-consensus-diffusion/Ouroboros/Consensus/NodeKernel/Forge.hs:288-357`:
    * `preparedCert = Nothing`, and a capacity of zero for the endorser block). Its body, and the
    * pool's held transactions the rules had no verdict on. Its transactions are those that still
    * apply within a short time ([[SnapshotFor.Limits.unprepared]]).
    */
  def unprepared[F[_]: Monad, S](
      slot: BigInt,
      parent: DijkstraParent[S],
      blockLimit: TxMeasure,
      snapshots: DijkstraSnapshots[F],
      clock: PosixClock
  )(using Raise[F, StorageError]): F[(BlockBuilder.Assembly, Map[Mempool.Ticket, Rejection])] =
    snapshots
      .forSlot(
        parent.ticked,
        parent.tip.map(_.hash),
        slot,
        clock,
        SnapshotFor.Limits.unprepared(blockLimit)
      )
      .map(snapshot =>
        (
          BlockBuilder.Assembly
            .dijkstra(BlockBuilder.ranking(snapshot, blockLimit).transactions, None),
          snapshot.withheld
        )
      )

  /** `partitionMempool` (`NodeKernel/Forge.hs:760-869`, ouroboros-consensus 2416493b) of the block
    * forged in `slot` on `parent`, by `decision`:
    *   - without a certificate, the pool's snapshot of the slot on the parent ticked to it
    *     (`getSnapshotFor`, `:792-797`), its longest prefix that fits the ranking block's
    *     `blockLimit` for the block and the run after it that fits `ebLimit` for its endorser block
    *     (`snapshotPartition snap rbCap ebCap`, `:799-803`);
    *   - with one, the certified closure applied to the unticked parent
    *     ([[LeiosCertifying.closed]], `:826-841`), that state ticked to the slot by `tickAfter`
    *     (`:847-856`), the pool's snapshot of the slot on it, always revalidated
    *     (`getSnapshotForNoCache`, `:858-860`), and the run of it that fits `ebLimit` for the
    *     endorser block, the block itself taking none (`snapshotPartition snap Data.Measure.zero
    *     ebCap`, `:862-867`). Before that, as the reference does, the pool's certifying view, kept
    *     up to date off the forging path and revalidated on the same closure
    *     (`getCertifyingSnapshotFor`, `:805-821` at d91b3557; [[DijkstraSnapshots.certifyingFor]],
    *     kept by `Forger.warming`, #1380); the closure is applied and the pool revalidated here
    *     only when the view does not hold for the slot, the application then taken from the warm's
    *     ([[LeiosCertifying.memoized]]).
    *
    * The body carries the certificate and no transaction when it certifies (`mkBody`,
    * `Shelley/Ledger/Forge.hs:152-160`; [[BlockBuilder.Assembly.dijkstra]]), and announces the
    * endorser block of the run when the run is not empty (`mkEb`, `:176-212`).
    */
  def partition[F[_]: Monad, S](
      slot: BigInt,
      parent: DijkstraParent[S],
      decision: CertifyDecision,
      blockLimit: TxMeasure,
      ebLimit: EbMeasure,
      snapshots: DijkstraSnapshots[F],
      certifying: LeiosCertifying[F, S],
      tickAfter: NewEpochState[Dijkstra] => Either[NodeError, NewEpochState[Dijkstra]],
      clock: PosixClock
  )(using storage: Raise[F, StorageError], fatal: Raise[F, Fatal]): F[DijkstraPartition] =
    decision match
      case CertifyDecision.Certify(certificate, announced) =>
        // the certifying view, kept up to date off the forging path, is the pool already
        // revalidated on the closure; without it, the closure applied and the pool revalidated here
        val revalidated =
          for
            held <- certifying.closure(announced)
            closed <- held.fold(
              Monad[F].pure(
                (ChainError.DijkstraBlock(
                  slot,
                  DijkstraBlockDefect.Closure(LeiosClosureDefect.ReferencesMissing(announced.hash))
                ): NodeError).asLeft[NewEpochState[Dijkstra]]
              )
            )(certifying.closed(parent.chain, parent.tip, parent.unticked, _, slot))
            after <- closed
              .flatMap(tickAfter)
              .fold(e => fatal.raise[Fatal, NewEpochState[Dijkstra]](Fatal.of(e)), Monad[F].pure)
            snapshot <- snapshots.forSlot(
              after,
              parent.tip.map(_.hash),
              slot,
              clock,
              SnapshotFor.Limits(TxMeasure.zero, ebLimit, SnapshotFor.UnpreparedTimeLimit)
            )
          yield snapshot
        for
          view <- snapshots.certifyingFor(announced.hash, parent.tip.map(_.hash), slot)
          snapshot <- view.fold(revalidated)(Monad[F].pure)
        yield
          val split = BlockBuilder.partition(snapshot, TxMeasure.zero, ebLimit)
          DijkstraPartition(
            BlockBuilder.Assembly
              .dijkstra(Vector.empty, Some(certificate), split.endorsing(slot, parent.protVer)),
            snapshot.withheld,
            decision
          )
      case CertifyDecision.NothingAnnounced | CertifyDecision.TooEarly(_, _) |
          CertifyDecision.NoCertificate(_, _) =>
        snapshots
          .forSlot(
            parent.ticked,
            parent.tip.map(_.hash),
            slot,
            clock,
            SnapshotFor.Limits(blockLimit, ebLimit, SnapshotFor.UnpreparedTimeLimit)
          )
          .map { snapshot =>
            val split = BlockBuilder.partition(snapshot, blockLimit, ebLimit)
            DijkstraPartition(
              BlockBuilder.Assembly
                .dijkstra(split.ranking.transactions, None, split.endorsing(slot, parent.protVer)),
              snapshot.withheld,
              decision
            )
          }

  /** The line the forge traces of what preparing a block came to about certifying: why it certifies
    * nothing, `TraceNoLeiosCert`, `TraceNoEndorserBlock` or `TraceEndorserBlockNotApplicable`, or
    * that its closure's application was cut short, `TraceEndorserBlockCutShort`
    * (`NodeKernel/Forge.hs:644-670`, ouroboros-consensus ee9649b0).
    */
  def decided(certification: Certification): Option[LeiosForgeTrace] =
    certification match
      case Certification.Declined(CertifyDecision.NoCertificate(point, announcing)) =>
        Some(LeiosForgeTrace.NoLeiosCert(point.slot.toBigInt, announcing.bytes))
      case Certification.NotHeld(point) => Some(LeiosForgeTrace.NoEndorserBlock(point))
      case Certification.NotApplicable(point, cause) =>
        Some(LeiosForgeTrace.EndorserBlockNotApplicable(point, cause))
      case Certification.CutShort(_, point) => Some(LeiosForgeTrace.EndorserBlockCutShort(point))
      case Certification.Declined(
            CertifyDecision.NothingAnnounced | CertifyDecision.TooEarly(_, _)
          ) | Certification.Certifying(_, _) =>
        None

  /** The line of a forged block that certifies, once its header passed the check
    * (`TraceForgedBlock`'s certified announcement, `NodeKernel/Forge.hs:433-439`,
    * ouroboros-consensus ee9649b0), as `TraceLeiosBlockCertified` of rc-2026w47
    * (`NodeKernel/Forge.hs:383` at 2416493b).
    */
  def certified(slot: BigInt, certification: Certification): Option[LeiosForgeTrace] =
    certification match
      case Certification.CutShort(_, point)   => Some(LeiosForgeTrace.BlockCertified(slot, point))
      case Certification.Certifying(_, point) => Some(LeiosForgeTrace.BlockCertified(slot, point))
      case Certification.Declined(_) | Certification.NotHeld(_) |
          Certification.NotApplicable(_, _) =>
        None

  /** The lines `forgeShelleyBlock` traces of the block `rbHash` forged in `slot` with `body`
    * (`Shelley/Ledger/Forge.hs:124-138, 202-208`, ouroboros-consensus 2416493b): for an endorser
    * block forged with it, its `TraceLeiosBlockForged` and `TraceLeiosBlockAnnounced`, and
    * `TraceLeiosCertifiedAndAnnounced` when the block also certifies; nothing for a block that
    * announces none. W49 takes both the count and the closure size from the body references
    * (cardano-node 2d43d1c5, `Cardano/Node/Tracing/Tracers/LeiosKernel.hs:128-135`).
    */
  def forged(slot: BigInt, rbHash: Bytes, body: BlockBuilder.Assembly): Vector[LeiosForgeTrace] =
    body match
      case BlockBuilder.Assembly.InDijkstra(b, Some(e)) =>
        val eb = e.forged
        Vector(
          LeiosForgeTrace.BlockForged(
            slot,
            eb.point,
            eb.body.size,
            eb.body.encodedSize,
            eb.body.transactions.toVector.map(_._2.toLong).sum
          ),
          LeiosForgeTrace.BlockAnnounced(rbHash, eb.point)
        ) ++ Option.when(b.leiosCertificate.isDefined)(
          LeiosForgeTrace.CertifiedAndAnnounced(slot, rbHash)
        )
      case BlockBuilder.Assembly.InDijkstra(_, None) | BlockBuilder.Assembly.InPraos(_, _) |
          BlockBuilder.Assembly.InTPraos(_, _, _) =>
        Vector.empty
