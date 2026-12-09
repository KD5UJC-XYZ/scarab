// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.network.egress

import xyz.kd5ujc.scarab.protocol.{Mux, Protocols}

/** W49 cardano-diffusion's `defaultEgressScheduling` (ouroboros-network 7732e7ec,
  * `Cardano/Network/Diffusion/Configuration.hs:64-74`).
  */
object W49EgressPolicy:
  def lane(protocol: Int, direction: Mux.Direction): EgressLane = direction match
    case Mux.Direction.Initiator =>
      if protocol == Protocols.TxSubmission2 then EgressLane.Slice else EgressLane.Direct
    case Mux.Direction.Responder =>
      if protocol == Protocols.TxSubmission2 then EgressLane.Direct else EgressLane.Scheduled

  /** Protocols whose scheduled bytes first consume the bearer's free quota (W49 cardano-node
    * 2d43d1c5, `Cardano/Node/Run.hs:1036-1045`). Their lane is still selected above.
    */
  def uncharged(protocol: Int): Boolean =
    protocol == Protocols.KeepAlive || protocol == Protocols.LeiosNotify
