// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node.log

import cats.data.NonEmptyVector
import io.circe.Json
import io.circe.syntax.*
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.node.mempool.{MempoolEvent, Rejection}

/** The mempool's lines as the reference's `forMachine` writes them at normal detail
  * (`TraceEventMempool`, cardano-node 11.1.3 `Tracers/Consensus.hs` 1077-1107; ouroboros-consensus
  * d6856cd1 `tracing/Ouroboros/Consensus/Tracing/Consensus.hs` 1194-1226): each with the pool's
  * size after it. They come beside the pool's own lines, which say more ([[Traced]]).
  */
private[log] object MempoolLines:
  /** The line that comes beside the pool's own line of `event`, built only where `wanted` asks for
    * its kind; none where the reference traces nothing, and for [[MempoolEvent.Invalidated]], which
    * has no other line.
    */
  def beside(event: MempoolEvent, wanted: EventKind => Boolean): Option[Line] = event match
    case MempoolEvent.Added(id, _, count, bytes) if wanted(EventKind.AddedTx) =>
      Some(EventKind.AddedTx.line("tx" -> tx(id), "mempoolSize" -> size(count, bytes)))
    case MempoolEvent.Rejected(Some(id), reason, count, bytes)
        if judged(reason) && wanted(EventKind.RejectedTx) =>
      Some(EventKind.RejectedTx.line("tx" -> tx(id), "mempoolSize" -> size(count, bytes)))
    case MempoolEvent.Added(_, _, _, _) | MempoolEvent.Rejected(_, _, _, _) |
        MempoolEvent.Waiting(_, _, _) | MempoolEvent.WaitingForTime(_, _, _) |
        MempoolEvent.Dropped(_, _, _) | MempoolEvent.Adopted(_) | MempoolEvent.Removed(_) |
        MempoolEvent.Synced(_, _, _) | MempoolEvent.Invalidated(_, _, _) |
        MempoolEvent.GetSnapshotFor(_, _, _, _, _) =>
      None

  /** `TraceMempoolRemoveTxs` of the held transactions `ids`, in the pool's order: the reference
    * lists them as its revalidation fold prepends each failure, the last first (`foldReapplyTxs`,
    * ouroboros-consensus 82ecba32 `Ledger/SupportsMempool.hs` 184-201). Within one era that is the
    * pool's order reversed; across an era's end the hard-fork combinator puts those of another era
    * first (`HardFork/Combinator/Mempool.hs` 156-169), which this does not (a gap of #1742).
    */
  def removed(ids: NonEmptyVector[Bytes], count: Int, bytes: Long): Line =
    EventKind.RemoveTxs.line(
      "txs" -> ids.reverse.toVector.map(id => Json.obj("tx" -> tx(id))).asJson,
      "mempoolSize" -> size(count, bytes)
    )

  /** Whether the reference traces a refusal for `reason`: one its rules gave, or its soft time
    * limit (`TraceMempoolRejectedTx`, ouroboros-consensus 82ecba32 `Mempool/Update.hs` 207-221,
    * 266-296). It writes nothing for a transaction its decoder refuses, which never reaches its
    * mempool; nor where the validation threw, had no verdict or was cut off at the hard limit,
    * which ends the connection's thread, nor met a defect of the node's own state
    * ([[Rejection.Ledger]], whose every failure is a [[xyz.kd5ujc.scarab.ledger.LedgerDefect]]: the
    * reference has no predicate failure for any); nor for one larger than the whole pool, for which
    * it waits (`NotEnoughSpaceLeft`, 226-234); nor where it has no ledger state, which it always
    * has. A transaction already held is refused here before the rules; the reference's rules refuse
    * it as its inputs are spent in the pool's state, and its TxSubmission2 inbound side does not
    * request one its mempool holds.
    */
  private def judged(reason: Rejection): Boolean = reason match
    case Rejection.AlreadyHeld(_) | Rejection.WrongEra(_, _) | Rejection.TooSlow(_, _, _) |
        Rejection.DijkstraRefused(_, _) | Rejection.ConwayRefused(_, _) |
        Rejection.EarlierRefused(_, _) =>
      true
    case Rejection.Malformed(_) | Rejection.TimedOut(_) | Rejection.InputDefect(_) |
        Rejection.Ledger(_) | Rejection.RulesDefect(_) | Rejection.Full(_, _) |
        Rejection.NoLedger(_) | Rejection.DijkstraUnjudged(_, _) | Rejection.ConwayUnjudged(_, _) |
        Rejection.EarlierUnjudged(_, _) =>
      false

  /** A `GenTx` at normal detail (cardano-node 11.1.3 `Cardano/Node/Tracing/Era/Shelley.hs`, the
    * `LogFormatting` of `GenTx`) with its whole id, the draft observability specification's `TxRef`
    * (its S8), where the reference cuts the id to its first 8 hex digits (#1742).
    */
  private def tx(id: Bytes): Json = Json.obj("txid" -> id.hex.asJson)

  private def size(count: Int, bytes: Long): Json =
    Json.obj("numTxs" -> count.asJson, "bytes" -> bytes.asJson)
