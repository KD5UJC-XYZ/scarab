// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node.mempool

import cats.effect.Async
import cats.syntax.all.*
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.ledger.era.TxLevel
import xyz.kd5ujc.scarab.ledger.era.dijkstra.DijkstraTx
import xyz.kd5ujc.scarab.ledger.era.rules.LedgerMempoolEra
import xyz.kd5ujc.scarab.ledger.state.EraTag
import xyz.kd5ujc.scarab.network.LocalTxMonitorServer
import xyz.kd5ujc.scarab.network.LocalTxMonitorServer.{Held, Snapshot}
import xyz.kd5ujc.scarab.node.ntc.CborOut
import xyz.kd5ujc.scarab.protocol.{Era, ProtocolError, ReferenceBuild}

/** The mempool as the node-to-client LocalTxMonitor sees it (ouroboros-consensus
  * `Ouroboros.Consensus.MiniProtocol.LocalTxMonitor.Server`): a frozen snapshot of the held
  * transactions in arrival order, the slot they were validated for, the size and the capacity.
  *
  * What the reference reports, reproduced here:
  *   - the transactions are those of the era of the pool's ledger, the era of the slot after the
  *     tip, each tagged with it (`LocalTxMonitor/Server.hs:21-106`, ouroboros-consensus 82ecba32),
  *     each in the form its era lists it in ([[MonitorTx]]);
  *   - the slot is the one after the tip (the state is ticked to the successor slot);
  *   - a transaction counts for its [[Capacity.measure]];
  *   - the capacity is the one the pool enforces ([[MempoolState.capacity]], [[Capacity]]), taken
  *     from the state as it is, never recomputed here.
  */
object LocalMonitor:
  /** `[era, #6.24(tx)]`: a transaction of `era` as `LocalTxSubmission` takes it and `NextTx` lists
    * it: the hard-fork combinator's `GenTx` of the era the pool holds it in (`dispatchEncoder`,
    * `HardFork/Combinator/Serialisation/SerialiseNodeToClient.hs:362-374`, ouroboros-consensus
    * 82ecba32), the Shelley-based `GenTx` being CBOR-in-CBOR (`wrapCBORinCBOR`,
    * `Shelley/Ledger/Mempool.hs:256-259`).
    */
  def wrapTx(era: Era, raw: Bytes): Bytes =
    CborOut.build { w =>
      w.array(2).uint(era.index).tag(24).bytes(raw); ()
    }

  /** `LocalTxMonitorTx` (ouroboros-consensus ee9649b0, `ouroboros-consensus-cardano/src/shelley/
    * Ouroboros/Consensus/Shelley/Ledger/Mempool.hs:188-191`): what `ReplyNextTx` carries of a held
    * transaction, the era's `EraLocalTxMonitorTx` (`Shelley/Eras.hs:169-176`), which the server
    * takes from the validated transaction (`validatedTxToLocalTxMonitorTx`,
    * `Shelley/Ledger/Mempool.hs:254-255`; `LocalTxMonitor/Server.hs:62-63` of
    * `ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/MiniProtocol`).
    */
  enum MonitorTx:
    /** Byron to Conway: `MempoolTx`, the transaction in its submission form, the bytes `GenTx` has
      * (`Shelley/Eras.hs:233-235, 298-300`, ouroboros-consensus ee9649b0; Byron's
      * `ByronLocalTxMonitorTx` holds its `GenTx`). The era is one of those ([[SubmissionEra]]), so
      * Dijkstra, which lists its block form, cannot be given this one.
      */
    case Submission(era: MonitorTx.SubmissionEra, raw: Bytes)

    /** Dijkstra: `Tx TopTx DijkstraEra`, the transaction in its block form with the phase-two flag
      * the pool admitted it with (`Shelley/Eras.hs:312-314`, ouroboros-consensus ee9649b0:
      * `unwrapMempoolTx . getValidatedMempoolTx`), so a client tells a phase-two invalid
      * transaction from a valid one.
      */
    case Block(tx: DijkstraTx[TxLevel.Top])

    /** `[era, tx]`: the item tagged with its era (`dispatchEncoder`,
      * `HardFork/Combinator/Serialisation/SerialiseNodeToClient.hs:369-376` of
      * `ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus`, ouroboros-consensus
      * ee9649b0); from Shelley CBOR-in-CBOR, as `GenTx` is (`wrapCBORinCBOR (toEraCBOR @era)`,
      * `Shelley/Ledger/Mempool.hs:331-337`), and in Byron the `GenTx` as it is, its
      * `MempoolPayload`. Dijkstra's `EncCBOR` writes the bytes the transaction memoizes, its block
      * form (`Tx.hs:147-151`, cardano-ledger 8261c3ff, [[DijkstraTx.originalBytes]]); that of
      * `MempoolTx` writes the submission form.
      */
    def encoded: Bytes = this match
      case Submission(MonitorTx.SubmissionEra.Byron, raw) =>
        CborOut.build { w =>
          w.array(2).uint(Era.Byron.index).raw(raw); ()
        }
      case Submission(era, raw) => wrapTx(era.era, raw)
      case Block(tx)            => wrapTx(Era.Dijkstra, DijkstraTx.originalBytes(tx))

  object MonitorTx:
    /** The eras whose `EraLocalTxMonitorTx` is the transaction in its submission form: Byron to
      * Conway (`Shelley/Eras.hs:297-314`, ouroboros-consensus ee9649b0).
      */
    enum SubmissionEra(val era: Era) derives CanEqual:
      case Byron extends SubmissionEra(Era.Byron)
      case Shelley extends SubmissionEra(Era.Shelley)
      case Allegra extends SubmissionEra(Era.Allegra)
      case Mary extends SubmissionEra(Era.Mary)
      case Alonzo extends SubmissionEra(Era.Alonzo)
      case Babbage extends SubmissionEra(Era.Babbage)
      case Conway extends SubmissionEra(Era.Conway)

    object SubmissionEra:
      /** The era of a transaction the pool holds in an era from Shelley to Babbage. */
      def of[E <: EraTag](era: LedgerMempoolEra[E]): SubmissionEra = era match
        case LedgerMempoolEra.SShelley => Shelley
        case LedgerMempoolEra.SAllegra => Allegra
        case LedgerMempoolEra.SMary    => Mary
        case LedgerMempoolEra.SAlonzo  => Alonzo
        case LedgerMempoolEra.SBabbage => Babbage

    /** The form `t`'s era lists it in (`EraLocalTxMonitorTx`). */
    def of(t: InEra): MonitorTx = t match
      case InEra.InEarlier(read)  => Submission(SubmissionEra.of(read.era), read.raw)
      case InEra.InConway(read)   => Submission(SubmissionEra.Conway, read.raw)
      case InEra.InDijkstra(read) => Block(read.tx)

  /** `[era, h'id']`: a transaction id of `era` as `LocalTxMonitor` takes it. */
  def wrapId(era: Era, id: Bytes): Bytes =
    CborOut.build { w =>
      w.array(2).uint(era.index).bytes(id); ()
    }

  /** `HasTx`: whether a held transaction has the id `item` names, read as the reference reads it
    * ([[GenTxId.decode]]). The reference answers with `Set.member` over the ids of its snapshot
    * (`snapshotHasTx`, lines 549 and 583-586 of
    * `ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/Mempool/Impl/Common.hs`,
    * ouroboros-consensus 82ecba32), whose order compares the hash alone ([[GenTxId.hash]]): a held
    * transaction is found under any era's tag, and under any of Byron's four ids with its hash,
    * though the pool holds transactions of its ledger's era only. An id the era's decoder refuses
    * fails the reference's codec (`decodeTxId` of `MsgHasTx`,
    * `ouroboros-network/protocols/lib/Ouroboros/Network/Protocol/LocalTxMonitor/Codec.hs:135-137`,
    * ouroboros-network c45735a5), which ends the connection: here a refusal of the decode, which
    * the server raises as one.
    */
  def has(
      held: Set[Bytes],
      build: ReferenceBuild = ReferenceBuild.Release11_1
  )(item: Bytes): Either[ProtocolError, Boolean] =
    GenTxId.decode(item, build).bimap(ProtocolError.UndecodableTxId(_), id => held(id.hash.bytes))

  /** The snapshot of a pool state. Pure. */
  def snapshot(
      state: MempoolState,
      build: ReferenceBuild = ReferenceBuild.Release11_1
  ): Snapshot =
    val tickets = state.entries.map(_.ticket)
    val held = state.entries.toSet.map((e: Entry) => e.id)
    Snapshot(
      state.tipSlot + 1,
      state.entries.map(e => Held(MonitorTx.of(e.held.in).encoded, e.measure)),
      has(held, build),
      state.capacity,
      (state.tipSlot + 1, tickets)
    )

  def source[F[_]: Async](
      mempool: Mempool[F],
      build: ReferenceBuild = ReferenceBuild.Release11_1
  ): LocalTxMonitorServer.Source[F] =
    new LocalTxMonitorServer.Source[F]:
      def acquire = mempool.snapshot.map(snapshot(_, build))
      def awaitChange(seen: Snapshot) =
        mempool
          .awaitChange(s => (s.tipSlot + 1, s.entries.map(_.ticket)) == seen.identity)
          .map(snapshot(_, build))
      def txIds = GenTxId.readerFor(build)
