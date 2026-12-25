// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node.log

import io.circe.Json
import io.circe.syntax.*
import xyz.kd5ujc.scarab.consensus.leios.{InsertBodySummary, LeiosTxCacheIndex}
import xyz.kd5ujc.scarab.consensus.leios.fetch.{
  ArrivalBytes,
  ClosureCompletion,
  ClosureSummary,
  FetchEvent,
  FetchRoutine,
  HedgeCause,
  MonotonicTime,
  PenaltySnapshot,
  RequestSummary,
  Work
}
import xyz.kd5ujc.scarab.node.{LeiosPeer, LeiosPeerLifetimeId}
import xyz.kd5ujc.scarab.protocol.EbPoint

/** The lines of the Leios build's LeiosFetch clients, as the reference's `forMachine` writes them
  * (ouroboros-consensus ee9649b0 `tracing/Ouroboros/Consensus/Tracing/LeiosFetch.hs:41-91, 215-217,
  * 443-497`), under the names cardano-node 644be620 gives them
  * (`cardano-node/src/Cardano/Node/Tracing/Tracers.hs:402`).
  */
private[log] object LeiosFetchLines:
  private type Fields = List[(String, Json)]

  def line(event: FetchEvent[LeiosPeerLifetimeId[LeiosPeer]]): Line = event match
    case FetchEvent.BlockArrived(peer, at, bytes) =>
      EventKind.LeiosBlockArrived.line((named(peer) :: point(at) ++ arrival(bytes))*)
    case FetchEvent.TxSources(at, sources, cached) =>
      EventKind.LeiosBlockTxSources.line(
        (point(at) ++ List(
          "localFills" -> sources.localFills.asJson,
          "mempool" -> sources.mempool.asJson,
          "remaining" -> sources.remaining.asJson
        ) ++ cached.map("txCache" -> txCache(_)))*
      )
    case FetchEvent.TxsArrived(peer, at, bytes) =>
      EventKind.LeiosTxsArrived.line((named(peer) :: point(at) ++ arrival(bytes))*)
    case FetchEvent.BlockAcquired(at, age) =>
      EventKind.LeiosBlockAcquired
        .line((point(at) :+ ("age" -> age.map(DiffusionLines.seconds).asJson))*)
    case FetchEvent.BlockTxsAcquired(at, age) =>
      EventKind.LeiosBlockTxsAcquired
        .line((point(at) :+ ("age" -> age.map(DiffusionLines.seconds).asJson))*)
    case FetchEvent.ClosureCompleted(at, summary) =>
      EventKind.LeiosClosureSummary.line((point(at) ++ closure(summary))*)
    case FetchEvent.Policy(peer, invocation, routine) =>
      val client = List(named(peer), "invocation" -> invocation.toBigInt.asJson)
      routine match
        case FetchRoutine.HedgeOpened(request, cause) =>
          EventKind.LeiosHedgeOpened
            .line((client ++ requested(request) :+ ("cause" -> shown(cause).asJson))*)
        case FetchRoutine.PenaltyCharged(request, at, before, effective, after) =>
          EventKind.LeiosPenaltyCharged.line(
            (client ++ requested(request) ++ List(
              "eventAt" -> seconds(at),
              "savedBefore" -> saved(before),
              "effectiveBefore" -> effective.toDouble.asJson,
              "savedAfter" -> saved(after)
            ))*
          )

  private def named(peer: LeiosPeerLifetimeId[LeiosPeer]): (String, Json) =
    "peer" -> peer.peer.identity.fold(Json.Null)(GenesisLines.connection)

  /** `pointFields`. */
  private def point(at: EbPoint): Fields =
    List("slot" -> at.slot.toBigInt.asJson, "ebHash" -> at.hash.bytes.hex.asJson)

  /** `arrivalFields`. */
  private def arrival(bytes: ArrivalBytes): Fields = List(
    "invalidBytes" -> bytes.invalid.toLong.asJson,
    "evictedBytes" -> bytes.evicted.toLong.asJson,
    "goodBytes" -> bytes.good.toLong.asJson,
    "extraBytes" -> bytes.extra.toLong.asJson
  )

  /** `cacheSummaryFields`, the load of the capacity the reference's index with no table reports
    * ([[LeiosTxCacheIndex.ReportedCapacity]]).
    */
  private def txCache(held: InsertBodySummary): Json = Json.obj(
    "txsInEb" -> held.txsInEb.asJson,
    "acquired" -> held.acquired.asJson,
    "validated" -> held.validated.asJson,
    "txCount" -> held.cacheTxCount.asJson,
    "load" -> (held.cacheTxCount.toDouble / LeiosTxCacheIndex.ReportedCapacity).asJson
  )

  /** `summaryFields`. */
  private def closure(summary: ClosureSummary): Fields = List(
    "closureBytes" -> summary.total.toBigInt.asJson,
    "localBytes" -> summary.local.toBigInt.asJson,
    "uniqueNetworkBytes" -> summary.network.toBigInt.asJson,
    "uniqueNetworkTransactions" -> summary.networkTransactions.asJson,
    "missingAtBodyBytes" -> summary.missingAtBody.map(_.toBigInt).asJson,
    "completedByForge" -> (summary.completion match
      case ClosureCompletion.Fetched => false
      case ClosureCompletion.Forged  => true
    ).asJson
  )

  /** `requestFields`. */
  private def requested(request: RequestSummary): Fields =
    point(request.work.point) ++ List(
      "ordinal" -> request.ordinal.toBigInt.asJson,
      "job" -> (request.work match
        case Work.Body(_)     => Json.Null
        case Work.Job(_, job) => job.toInt.asJson),
      "payloadBytes" -> request.bytes.toLong.asJson
    )

  /** `showT` of a `FetchHedgeCause`; `ChargedBodySource` is Scarab's own (approved deviation,
    * decisions register, 2026-12-25, #1968).
    */
  private def shown(cause: HedgeCause): String = cause match
    case HedgeCause.OwnHeadExpiry     => "FetchOwnHeadExpiry"
    case HedgeCause.BlockedFollower   => "FetchBlockedFollower"
    case HedgeCause.ChargedBodySource => "ChargedBodySource"

  /** `penaltyFields`. */
  private def saved(score: PenaltySnapshot): Json = Json.obj(
    "score" -> score.savedScore.toDouble.asJson,
    "at" -> score.savedAt.map(seconds).asJson
  )

  /** `seconds` of an instant of the monotonic clock: the `Double` nearest to it. */
  private def seconds(at: MonotonicTime): Json =
    new java.math.BigDecimal(at.toPicoseconds.bigInteger, 12).doubleValue.asJson
