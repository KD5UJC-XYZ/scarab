// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node

/** `--leios-wire`: whether a node of the Leios build runs the Leios mini-protocols, LeiosNotify and
  * LeiosFetch, with its peers. Nothing in the handshake says whether a peer runs them, and a node
  * that does not ends the connection on an SDU of either; the reference build runs them with every
  * peer (`leiosProtocols`, ouroboros-consensus e77b540d
  * `Ouroboros/Consensus/Network/NodeToNode.hs:1693-1713`), and Dingo opens them by its own
  * configuration (`experimentalLeiosNetworkingEnabled`, dingo 615343434b `config.go:628-635`) and
  * answers them always (dingo 2bb38d9, `leiosConnOpts`). A release build runs neither, whatever the
  * value.
  */
enum LeiosWire:
  /** Both protocols on every connection, as the reference build: the default. */
  case All

  /** Neither protocol, as initiator or as responder: no announcement, vote or endorser block is
    * received or sent, so the node follows the ranking blocks of a chain that certifies none. A
    * ranking block that certifies an endorser block this node does not hold is not adopted. A
    * producer casts no vote and forges no endorser block, which nobody could fetch.
    */
  case Absent

  /** Both protocols answered, neither opened: a peer that opens LeiosNotify has its requests held
    * as a node with nothing to notify holds them, within the protocol's bound on them, and one that
    * opens LeiosFetch is served from this node's endorser-block store, which refuses a request for
    * what it does not hold as it does under [[All]]. The node itself is as under [[Absent]]: it
    * opens neither protocol, so it receives no announcement, offer or vote, casts no vote, forges
    * no endorser block, and does not adopt a ranking block that certifies one.
    */
  case Answer

object LeiosWire:
  /** `--leios-wire`'s values. */
  val byName: Map[String, LeiosWire] = Map("all" -> All, "none" -> Absent, "answer" -> Answer)
