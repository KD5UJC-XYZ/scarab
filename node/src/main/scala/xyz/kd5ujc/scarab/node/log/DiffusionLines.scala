// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node.log

import io.circe.Json
import io.circe.syntax.*
import scala.concurrent.duration.FiniteDuration
import xyz.kd5ujc.scarab.consensus.ChainSelection.ReasonForSwitch
import xyz.kd5ujc.scarab.consensus.SelectView
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.crypto.Blake2b
import xyz.kd5ujc.scarab.network.{ConnectionId, DiffusionEvent, ServedChange}
import xyz.kd5ujc.scarab.protocol.{ChainSync, Era}

/** The lines of a block's way through the node, as the reference's `forMachine` writes them: the
  * header, the request and the body on a connection, our chain extended or switched, and the header
  * and the body sent on. cardano-node 11.1.3 (`cardano-node/src/Cardano/Node/Tracing/Tracers`) and
  * w49 (ouroboros-consensus d6856cd1 `tracing/Ouroboros/Consensus/Tracing`) write the same fields;
  * `scripts/devnet/observability.py` compares these lines with a Haskell pool's of the same run.
  */
private[log] object DiffusionLines:
  def line(connection: Option[ConnectionId], event: DiffusionEvent): Line =
    val peer = "peer" -> connection.fold(Json.Null)(GenesisLines.connection)
    event match
      case DiffusionEvent.DownloadedHeader(slot, blockNo, hash) =>
        EventKind.DownloadedHeader.line(
          peer,
          "block" -> hash.hex.asJson,
          "blockNo" -> blockNo.asJson,
          "slot" -> slot.asJson
        )
      case DiffusionEvent.SendFetchRequest(head, length) =>
        EventKind.SendFetchRequest
          .line(peer, "head" -> head.hex.asJson, "length" -> length.asJson)
      case DiffusionEvent.CompletedBlockFetch(hash, size, delay) =>
        EventKind.CompletedBlockFetch.line(
          peer,
          "delay" -> seconds(delay).asJson,
          "size" -> size.asJson,
          "block" -> hash.hex.asJson
        )
      case DiffusionEvent.ServerUpdate(tip, change, blocking) =>
        val moved = change match
          case ServedChange.AddBlock(point) => "addBlock" -> Traced.pointForDetails(point).asJson
          case ServedChange.RollBack(point) => "rollBackTo" -> Traced.pointForDetails(point).asJson
        EventKind.ServerHeaderUpdate.line(
          peer,
          "tip" -> served(tip),
          moved,
          "blockingRead" -> blocking.asJson,
          "risingEdge" -> true.asJson
        )
      case DiffusionEvent.SendBlock(hash) =>
        EventKind.SendBlock.line(peer, "block" -> hash.hex.asJson)
      case DiffusionEvent.TransactionsCollected(count) =>
        EventKind.TxSubmissionCollected.line(peer, "count" -> count.asJson)
      case DiffusionEvent.TransactionsProcessed(accepted, rejected) =>
        EventKind.TxSubmissionProcessed
          .line(peer, "accepted" -> accepted.asJson, "rejected" -> rejected.asJson)

  def added(tip: ChainSync.Point, view: SelectView): Line =
    EventKind.AddedToCurrentChain.line(
      "newtip" -> Traced.pointForDetails(tip).asJson,
      "newSuffixSelectView" -> selectView(view)
    )

  def switched(
      tip: ChainSync.Point,
      view: SelectView,
      ours: SelectView,
      reason: Option[ReasonForSwitch]
  ): Line =
    val fields = List(
      "newtip" -> Traced.pointForDetails(tip).asJson,
      "newSuffixSelectView" -> selectView(view),
      "oldSuffixSelectView" -> selectView(ours)
    )
    EventKind.SwitchedToAFork.line(
      fields ++ reason.map(r => "reason" -> reasonForSwitch(r, view.era))*
    )

  /** A duration as the reference writes a `NominalDiffTime`: its exact number of seconds. */
  private[log] def seconds(duration: FiniteDuration): BigDecimal =
    BigDecimal(
      java.math.BigDecimal.valueOf(duration.toNanos, 9).stripTrailingZeros.toPlainString
    )

  /** `Tip` as the ChainSync server's trace writes it: Origin is block number -1 in slot 0. */
  private def served(tip: ChainSync.Tip): Json = tip.point match
    case ChainSync.Point.Origin =>
      Json.obj("block" -> "genesis".asJson, "blockNo" -> (-1).asJson, "slot" -> 0.asJson)
    case ChainSync.Point.Block(slot, hash) =>
      Json.obj(
        "block" -> hash.hex.asJson,
        "blockNo" -> tip.blockNo.value.asJson,
        "slot" -> slot.value.asJson
      )

  /** `forMachine` of a `WeightedSelectView` (d6856cd1 `Era/HardFork.hs` 364-370) with its era's
    * tie-breaker (`Era/Shelley.hs` 2547-2562, `Era/Byron.hs` 227-232). No block has a Peras weight,
    * as Scarab has no Peras and the reference's is off.
    */
  private def selectView(view: SelectView): Json =
    val tiebreaker = (view.issuer, view.tieBreak) match
      case (Some(issuer), Some(vrf)) =>
        List(
          "kind" -> "PraosTiebreakerView".asJson,
          "slotNo" -> view.slot.asJson,
          "issuerHash" -> Blake2b.hash224.hash(issuer).hex.asJson,
          "issueNo" -> view.issueNo.asJson,
          "tieBreakVRF" -> vrf.hex.asJson
        )
      case _ => List("kind" -> "PBftSelectView".asJson, "isEBB" -> view.boundary.asJson)
    Json.obj(
      (List("blockNo" -> view.blockNo.asJson, "weightBoost" -> 0.asJson) ++ tiebreaker)*
    )

  /** `forMachine` of the reason for a switch (d6856cd1 `ChainDB.hs` 506-583): the two compared
    * values as Haskell shows them, and the era of a tie-breaker, whose Byron one gives no more.
    */
  private def reasonForSwitch(reason: ReasonForSwitch, era: Option[Era]): Json =
    def compared(name: String, ours: String, candidate: String, era: Option[Era]): Json =
      Json.obj(
        (List(
          "reason" -> name.asJson,
          "our" -> ours.asJson,
          "candidate" -> candidate.asJson
        ) ++ era.map(e => "era" -> e.toString.asJson))*
      )
    reason match
      case ReasonForSwitch.Longer(ours, candidate) =>
        compared("Longer", s"At (BlockNo $ours)", s"At (BlockNo $candidate)", None)
      case ReasonForSwitch.Boundary => Json.obj("era" -> Era.Byron.toString.asJson)
      case ReasonForSwitch.HigherOCert(ours, candidate) =>
        compared("HigherOCert", ours.toString, candidate.toString, era)
      case ReasonForSwitch.VRFTiebreak(ours, candidate) =>
        compared("VRFTiebreak", shownVrf(ours), shownVrf(candidate), era)

  /** `show` of an `OutputVRF`, whose bytes are a `ByteArray`. */
  private def shownVrf(output: Bytes): String =
    output.value.iterator
      .map(b => f"0x${b & 0xff}%02x")
      .mkString("OutputVRF {getOutputVRFByteArray = [", ", ", "]}")
