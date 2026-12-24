// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.network

import cats.effect.Resource
import cats.mtl.Raise
import xyz.kd5ujc.scarab.protocol.{Handshake, NtnVersionTable}

/** The hot mini-protocols a build adds to the node-to-node bundle. A release build adds none, so
  * its connections carry the protocols they always did and an SDU of another one ends them. The
  * Leios testnet's build adds LeiosNotify and LeiosFetch, hot only and started on demand, with
  * their own ingress limits (`initiator` and `initiatorAndResponder` 's `withHot`,
  * `Ouroboros/Consensus/Network/NodeToNode.hs` 2000-2020 and 2079-2100 of ouroboros-consensus
  * 2416493b).
  */
enum HotBundle derives CanEqual:
  case Release
  case Leios

  /** The mini-protocols this build adds, each in both directions. */
  def protocols: Set[Int] = this match
    case Release => Set.empty
    case Leios   => Set(Protocols.LeiosNotify, Protocols.LeiosFetch)

  /** The node-to-node versions this build's network knows ([[NtnVersionTable]]). */
  def versions: NtnVersionTable = this match
    case Release => NtnVersionTable.Release
    case Leios   => NtnVersionTable.Leios

  /** The handshake of this build's node-to-node connections: its version table's suite. */
  def suite: Handshake.Suite = this match
    case Release => Handshake.Suite.NodeToNode
    case Leios   => Handshake.Suite.LeiosNodeToNode

/** A Leios client of the connections' hot activations, the peer's side of whose state it holds
  * while it runs: made for one activation, run in it, and released once how it ended is recorded.
  */
trait LeiosInitiator[F[_]]:
  /** The client of one activation, with what the node keeps for it. The release may end the
    * connection's other Leios clients, which share that; so where this client failed, the
    * connection is told of the failure before the release.
    */
  def client(using Raise[F, NetworkError]): Resource[F, LeiosInitiator.Client[F]]

object LeiosInitiator:
  /** @param run
    *   runs the client over its channel until it is told to stop, and its answers are in
    * @param stop
    *   tells it to stop; run before the governor's control message says so anywhere else
    *   ([[ProtocolResults.onHotStop]])
    */
  final case class Client[F[_]](
      run: MuxChannel[F] => Raise[F, NetworkError] ?=> F[Unit],
      stop: F[Unit]
  )

/** The LeiosFetch client of one hot activation (`aLeiosFetchClient`,
  * `ouroboros-consensus-diffusion/src/ouroboros-consensus-diffusion/Ouroboros/Consensus/Network/NodeToNode.hs:1508-1548`
  * of ouroboros-consensus ee9649b0): told to stop, it ends with `MsgDone` once its answers are in.
  */
trait LeiosFetchInitiator[F[_]] extends LeiosInitiator[F]

/** The LeiosNotify client of one hot activation (`aLeiosNotifyClient`,
  * `ouroboros-consensus-diffusion/src/ouroboros-consensus-diffusion/Ouroboros/Consensus/Network/NodeToNode.hs:1463-1488`
  * of ouroboros-consensus ee9649b0): told to stop, it quits, collects the replies outstanding and
  * ends with the server's `MsgDone`.
  */
trait LeiosNotifyInitiator[F[_]] extends LeiosInitiator[F]

/** The Leios clients of a hot activation, each with its mini-protocol, in the order they are told
  * to stop, one after the other. The reference tells all the hot protocols at once
  * (`PeerStateActions.hs:994-1005` at ouroboros-network b658ab88), and an idle LeiosFetch client
  * takes the stop before anything else (`MiniProtocol/LeiosFetch/Client.hs:97-103` at
  * ouroboros-consensus ee9649b0). Here LeiosNotify, told first, could end and release the peer's
  * registration the two share before LeiosFetch is told, which would end for want of it, and the
  * bearer with it.
  */
enum LeiosClient(val protocol: Int, val site: String) derives CanEqual:
  case Fetch extends LeiosClient(Protocols.LeiosFetch, "leios-fetch")
  case Notify extends LeiosClient(Protocols.LeiosNotify, "leios-notify")

/** What is held of each Leios client of an activation. */
final case class LeiosClients[+A](leiosFetch: A, leiosNotify: A):
  def apply(client: LeiosClient): A = client match
    case LeiosClient.Fetch  => leiosFetch
    case LeiosClient.Notify => leiosNotify

  def updated[B >: A](client: LeiosClient)(f: A => B): LeiosClients[B] = client match
    case LeiosClient.Fetch  => copy(leiosFetch = f(leiosFetch))
    case LeiosClient.Notify => copy(leiosNotify = f(leiosNotify))

  /** In the order of [[LeiosClient]]. */
  def inStopOrder: Vector[A] = LeiosClient.values.toVector.map(apply)
