// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node

/** `--leios-wire`: whether a node of the Leios build runs the Leios mini-protocols, LeiosNotify and
  * LeiosFetch, with its peers. Nothing in the handshake says whether a peer runs them, and a node
  * that does not ends the connection on an SDU of either; the reference build runs them with every
  * peer, and Dingo by its own configuration (`experimentalLeiosNetworkingEnabled`, dingo 615343434b
  * `config.go:628-635`). A release build runs neither, whatever the value.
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

object LeiosWire:
  /** `--leios-wire`'s values. */
  val byName: Map[String, LeiosWire] = Map("all" -> All, "none" -> Absent)
