// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node

import xyz.kd5ujc.scarab.codec.{Bytes, Cbor, Node, Value}
import xyz.kd5ujc.scarab.protocol.LeiosTxHash

/** The references of a closure as an endorser block announces them: a map, in the closure's order,
  * of each stored transaction's hash to the size of its bytes (`eb_references`, cardano-ledger
  * cf400247 `eras/dijkstra/impl/cddl/data/dijkstra.cddl:56-59`).
  */
object EbReferencesOf:
  private def leaf(v: Value): Node = Node(v, Bytes.empty)

  def apply(closure: Vector[(LeiosTxHash, Bytes)]): Bytes =
    Cbor
      .encode(
        Value.Map(
          closure.map((h, bytes) =>
            leaf(Value.ByteString(h.bytes)) -> leaf(Value.UInt(BigInt(bytes.size)))
          )
        )
      )
      .fold(e => throw new AssertionError(e.toString), identity)
