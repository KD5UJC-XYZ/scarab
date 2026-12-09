// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.network.egress

import scala.concurrent.duration.FiniteDuration

/** The three independently serviced queues of a scheduled bearer (network-mux,
  * Network/Mux/Egress.hs).
  */
enum EgressLane:
  case Direct, Slice, Scheduled

/** A handle registered with the node's outbound budget for the lifetime of one bearer. Wire byte
  * counts include each SDU's eight-byte header. A successful direct write takes credit on
  * completion. The other lanes acquire their allowance before writing.
  */
trait EgressGrants[F[_]]:
  def beforeWrite(
      lane: EgressLane,
      wireBytes: Int,
      bytesByProtocol: Map[Int, Int],
      waitWritable: FiniteDuration,
      previousWrite: FiniteDuration
  ): F[Unit]

  def afterWrite(lane: EgressLane, wireBytes: Int, completed: FiniteDuration): F[Unit]
