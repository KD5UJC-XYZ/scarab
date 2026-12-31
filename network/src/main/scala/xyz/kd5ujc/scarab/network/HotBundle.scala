// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.network

import cats.effect.Resource
import cats.mtl.Raise
import xyz.kd5ujc.scarab.protocol.{Handshake, NtnVersion, NtnVersionTable, ReferenceBuild}

/** The hot mini-protocols a build adds to the node-to-node bundle. A release build adds none, so
  * its connections carry the protocols they always did and an SDU of another one ends them. The
  * Leios testnet's build adds LeiosNotify and LeiosFetch, hot only and started on demand, with
  * their own ingress limits (`initiator` and `initiatorAndResponder` 's `withHot`,
  * `Ouroboros/Consensus/Network/NodeToNode.hs` 2000-2020 and 2079-2100 of ouroboros-consensus
  * 2416493b). cardano-node 12.0.0 adds the same two, and has a version table of its own
  * (`Ouroboros/Consensus/Network/NodeToNode.hs:1670-1690` of ouroboros-consensus ea09ca5b).
  */
enum HotBundle derives CanEqual:
  case Release

  /** [[Release]] 's bundle and versions, with 11.2's words in a refused handshake. */
  case Release11_2
  case Leios
  case Node12

  /** The mini-protocols this build adds on a connection of some version, each in both directions:
    * what the multiplexer has channels for before the handshake agreed on a version. A connection
    * then installs and starts those of its version only ([[leiosAt]]).
    */
  def protocols: Set[Int] = this match
    case Release | Release11_2 => LeiosProtocols.Absent.numbers
    case Leios | Node12        => LeiosProtocols.NotifyAndFetch.numbers

  /** The Leios mini-protocols of a connection that agreed on version `version`: from version 16
    * under the Leios build and 12.0 (`versionHasLeios`, `leiosProtocols`,
    * `Ouroboros/Consensus/Network/NodeToNode.hs:1693-1714` of ouroboros-consensus ee9649b0 and
    * `:1669-1690` of ea09ca5b), so that a peer of an earlier version never gets a message of a
    * protocol it does not know.
    */
  def leiosAt(version: Int): LeiosProtocols = this match
    case Release | Release11_2 => LeiosProtocols.Absent
    case Leios | Node12 =>
      NtnVersion.known(version) match
        case Some(NtnVersion.V16 | NtnVersion.V17)        => LeiosProtocols.NotifyAndFetch
        case Some(NtnVersion.V14 | NtnVersion.V15) | None => LeiosProtocols.Absent

  /** The node-to-node versions this build's network knows ([[NtnVersionTable]]). */
  def versions: NtnVersionTable = this match
    case Release | Release11_2 => NtnVersionTable.Release
    case Leios                 => NtnVersionTable.Leios
    case Node12                => NtnVersionTable.Node12

  /** The handshake of this build's node-to-node connections: its version table's suite. */
  def suite: Handshake.Suite = this match
    case Release     => Handshake.Suite.NodeToNode
    case Release11_2 => Handshake.Suite.Release11_2NodeToNode
    case Leios       => Handshake.Suite.LeiosNodeToNode
    case Node12      => Handshake.Suite.Node12NodeToNode

object HotBundle:
  /** The bundle of the network layer of `build`. */
  def of(build: ReferenceBuild): HotBundle = build match
    case ReferenceBuild.Release11_1 => Release
    case ReferenceBuild.Release11_2 => Release11_2
    case ReferenceBuild.Leios       => Leios
    case ReferenceBuild.Release12_0 => Node12

  /** The bundle of `build` where the node has no endorser-block store to serve Leios from. */
  def withoutLeios(build: ReferenceBuild): HotBundle = build match
    case ReferenceBuild.Release11_2 => Release11_2
    case ReferenceBuild.Release11_1 | ReferenceBuild.Leios | ReferenceBuild.Release12_0 => Release

/** The Leios mini-protocols of one connection, which its bundle and the version it agreed on decide
  * ([[HotBundle.leiosAt]]): both or neither (`leiosProtocols`,
  * `Ouroboros/Consensus/Network/NodeToNode.hs:1697-1714` of ouroboros-consensus ee9649b0).
  */
enum LeiosProtocols derives CanEqual:
  case Absent
  case NotifyAndFetch

  /** Their numbers. */
  def numbers: Set[Int] = this match
    case Absent         => Set.empty
    case NotifyAndFetch => Set(Protocols.LeiosNotify, Protocols.LeiosFetch)

  /** What the node runs for them, where the connection has them. */
  def run[A](part: => Option[A]): Option[A] = this match
    case Absent         => None
    case NotifyAndFetch => part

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
