// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node

import xyz.kd5ujc.scarab.crypto.pq.PqCrypto
import xyz.kd5ujc.scarab.node.forge.{BlockBuilder, Forger}

/** How this node's forger writes Dijkstra headers ([[Forger.DijkstraHeaders]]), from the network's
  * post-quantum setting and the node's Leios wire. A network without the setting is the
  * reference's. On a network of Dingo's prototype the certificate stands as the setting says, and a
  * node that opens no Leios mini-protocol ([[LeiosWire.Absent]], [[LeiosWire.Answer]]) writes the
  * two Leios fields only into a header that has Leios data, as a Dingo node outside its Leios run
  * mode does (`leiosForgingEnabled`, dingo 615343434b `config.go:644-650`, `node_forging.go:713`,
  * `ledger/forging/builder.go:413-420`).
  */
object DijkstraHeadersOf:
  def apply(setting: PqCrypto, wire: LeiosWire): Forger.DijkstraHeaders = setting match
    case PqCrypto.Disabled => Forger.DijkstraHeaders.Reference
    case PqCrypto.Enabled(_, _, certificates, _) =>
      Forger.DijkstraHeaders(
        certificates,
        wire match
          case LeiosWire.All                       => BlockBuilder.LeiosFields.Always
          case LeiosWire.Absent | LeiosWire.Answer => BlockBuilder.LeiosFields.WithLeiosData
        ,
        Forger.CounterRule.BeforeSigning
      )
