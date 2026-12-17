// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node.log

import io.circe.Json
import io.circe.syntax.*
import xyz.kd5ujc.scarab.network.{Mux, MuxCounters}
import xyz.kd5ujc.scarab.node.MuxSet

/** The reference's lines of its node-wide mux counters, as its `forMachine` writes them
  * (ouroboros-network f4bf3dd0 `tracing/Network/Mux/Tracing.hs` 667-692).
  */
private[log] object MuxLines:
  /** `Net.Mux.Counters.Remote` or `.Local`: each failure count under the last part of its metric's
    * name (`failureCounts`, 629-660), the mini-protocols' failures and the bytes each way, summed
    * and by mini-protocol.
    */
  def counters(set: MuxSet, counts: MuxCounters.Counts): Line =
    val failures = counts.failures
    val kind = set match
      case MuxSet.Remote => EventKind.MuxCountersRemote
      case MuxSet.Local  => EventKind.MuxCountersLocal
    kind.line(
      "writeTimeouts" -> failures.writeTimeouts.asJson,
      "writeErrors" -> failures.writeErrors.asJson,
      "readTimeouts" -> failures.readTimeouts.asJson,
      "overruns" -> failures.overruns.asJson,
      "protocolErrors" -> failures.protocolErrors.asJson,
      "readErrors" -> failures.readErrors.asJson,
      "peerClosed" -> failures.peerClosed.asJson,
      "otherErrors" -> failures.otherErrors.asJson,
      "miniProtocolFailures" -> failures.miniProtocolFailures.asJson,
      "miniProtocolFailuresByProtocol" -> byProtocol("failures", failures.miniProtocols),
      "bytesSent" -> counts.bytesSent.asJson,
      "bytesSentByProtocol" -> byProtocol("bytes", counts.sent),
      "bytesReceived" -> counts.bytesReceived.asJson,
      "bytesReceivedByProtocol" -> byProtocol("bytes", counts.received)
    )

  /** One object a mini-protocol, in the order of its number, then the initiator before the
    * responder, as the reference lists its map (`byProtocol`, 688-692): its number, our side of it
    * as the reference shows its `MiniProtocolDir`, and its count under `what`.
    */
  private def byProtocol(what: String, counts: Map[MuxCounters.Key, Long]): Json =
    counts.toList
      .sortBy { case ((protocol, role), _) => (protocol, direction(role)._1) }
      .map { case ((protocol, role), n) =>
        Json.obj(
          "protocol" -> protocol.asJson,
          "direction" -> direction(role)._2.asJson,
          what -> n.asJson
        )
      }
      .asJson

  /** Our side of a mini-protocol: its place in the reference's order of `MiniProtocolDir`, and its
    * `show`.
    */
  private def direction(role: Mux.Role): (Int, String) = role match
    case Mux.Role.Initiator => (0, "InitiatorDir")
    case Mux.Role.Responder => (1, "ResponderDir")
