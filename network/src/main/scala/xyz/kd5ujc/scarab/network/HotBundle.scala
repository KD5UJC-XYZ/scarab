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

  /** The Leios build's versions and handshake with no mini-protocol added: for a network of that
    * build's eras whose nodes do not run LeiosNotify and LeiosFetch, where an SDU of either ends
    * the connection. Dingo outside its Leios networking is such a node (`EnableLeios`, dingo
    * 615343434b `node.go:778, 1263`, `experimentalLeiosNetworkingEnabled`, `config.go:628-635`).
    */
  case LeiosUnwired

  /** The Leios build's versions and handshake with LeiosNotify and LeiosFetch answered and never
    * opened: for a network of that build's eras on which this node starts no Leios conversation,
    * while a peer that starts one is served as a node with nothing to notify and no endorser block
    * serves it. The reference registers both protocols, each with its responder, on every
    * connection of a version that has them (`leiosProtocols`, ouroboros-consensus e77b540d
    * `Ouroboros/Consensus/Network/NodeToNode.hs:1693-1713`); Dingo answers them whether or not it
    * initiates them (dingo 2bb38d9 `ouroboros/ouroboros.go`, `leiosConnOpts`).
    */
  case LeiosAnswering

  /** The mini-protocols this build adds to a connection: those its multiplexer carries and its
    * responders answer.
    */
  def protocols: Set[Int] = this match
    case Release | LeiosUnwired => Set.empty
    case Leios | LeiosAnswering => Set(Protocols.LeiosNotify, Protocols.LeiosFetch)

  /** Those of [[protocols]] this side opens as initiator. */
  def initiated: Set[Int] = this match
    case Leios                                   => protocols
    case Release | LeiosUnwired | LeiosAnswering => Set.empty

  /** The node-to-node versions this build's network knows ([[NtnVersionTable]]). */
  def versions: NtnVersionTable = this match
    case Release                               => NtnVersionTable.Release
    case Leios | LeiosUnwired | LeiosAnswering => NtnVersionTable.Leios

  /** The handshake of this build's node-to-node connections: its version table's suite. */
  def suite: Handshake.Suite = this match
    case Release                               => Handshake.Suite.NodeToNode
    case Leios | LeiosUnwired | LeiosAnswering => Handshake.Suite.LeiosNodeToNode

/** The LeiosFetch client of one hot activation (`aLeiosFetchClient`, `NodeToNode.hs` 1911-1935 at
  * 2416493b): it runs over its channel until the governor tells the hot protocols to stop, which it
  * learns through the stop it registers with `onStop` ([[ProtocolResults.onHotStop]]), run before
  * the control message says so; it ends with `MsgDone` once its answers are in.
  */
trait LeiosFetchInitiator[F[_]]:
  def run(channel: MuxChannel[F], onStop: F[Unit] => Resource[F, Unit])(using
      Raise[F, NetworkError]
  ): F[Unit]

/** The LeiosNotify client of one hot activation (`aLeiosNotifyClient`, `NodeToNode.hs` 1866-1889 at
  * 2416493b): it runs over its channel until the governor tells the hot protocols to stop, which it
  * learns through the stop it registers with `onStop`, as [[LeiosFetchInitiator]] does; it then
  * quits, collects the replies outstanding and ends with the server's `MsgDone`.
  */
trait LeiosNotifyInitiator[F[_]]:
  def run(channel: MuxChannel[F], onStop: F[Unit] => Resource[F, Unit])(using
      Raise[F, NetworkError]
  ): F[Unit]
