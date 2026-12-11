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
  /** The line that comes beside the pool's own line of `event`; none where the reference traces
    * nothing, and for [[MempoolEvent.Invalidated]], which has no other line.
    */
  def beside(event: MempoolEvent): Option[Line] = event match
    case MempoolEvent.Added(id, _, count, bytes) =>
      Some(EventKind.AddedTx.line("tx" -> tx(id), "mempoolSize" -> size(count, bytes)))
    case MempoolEvent.Rejected(Some(id), reason, count, bytes) if judged(reason) =>
      Some(EventKind.RejectedTx.line("tx" -> tx(id), "mempoolSize" -> size(count, bytes)))
    case MempoolEvent.Rejected(_, _, _, _) | MempoolEvent.Waiting(_, _, _) |
        MempoolEvent.WaitingForTime(_, _, _) | MempoolEvent.Dropped(_, _, _) |
        MempoolEvent.Adopted(_) | MempoolEvent.Removed(_) | MempoolEvent.Synced(_, _, _) |
        MempoolEvent.Invalidated(_, _, _) | MempoolEvent.GetSnapshotFor(_, _, _, _, _) =>
      None

  def removed(ids: NonEmptyVector[Bytes], count: Int, bytes: Long): Line =
    EventKind.RemoveTxs.line(
      "txs" -> ids.toVector.map(id => Json.obj("tx" -> tx(id))).asJson,
      "mempoolSize" -> size(count, bytes)
    )

  /** Whether the reference traces a refusal for `reason`: one its rules gave. It writes nothing for
    * a transaction its decoder refuses, which never reaches its mempool, nor where the validation
    * threw or was cut off at the hard limit, which ends the connection's thread with no verdict.
    */
  private def judged(reason: Rejection): Boolean = reason match
    case Rejection.AlreadyHeld(_) | Rejection.Ledger(_) | Rejection.Full(_, _) |
        Rejection.WrongEra(_, _) | Rejection.NoLedger(_) | Rejection.TooSlow(_, _, _) |
        Rejection.DijkstraRefused(_, _) | Rejection.ConwayRefused(_, _) |
        Rejection.EarlierRefused(_, _) =>
      true
    case Rejection.Malformed(_) | Rejection.TimedOut(_) | Rejection.InputDefect(_) |
        Rejection.RulesDefect(_) | Rejection.DijkstraUnjudged(_, _) |
        Rejection.ConwayUnjudged(_, _) | Rejection.EarlierUnjudged(_, _) =>
      false

  /** A `GenTx` at normal detail: the first 8 hex digits of its id (cardano-node 11.1.3
    * `Cardano/Node/Tracing/Era/Shelley.hs`, the `LogFormatting` of `GenTx`).
    */
  private def tx(id: Bytes): Json = Json.obj("txid" -> id.hex.take(8).asJson)

  private def size(count: Int, bytes: Long): Json =
    Json.obj("numTxs" -> count.asJson, "bytes" -> bytes.asJson)
