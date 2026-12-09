// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.storage.haskell.state

import munit.Assertions.fail
import xyz.kd5ujc.scarab.codec.{Node, Value}

/** Locate the original NewEpochState bytes in either of the reference snapshot envelopes. */
object CapturedNewEpochState:
  private def items(n: Node): Vector[Node] = n.value match
    case Value.Arr(xs) => xs
    case other         => fail(s"expected a reference array, got $other")

  def current(root: Node): (Int, Node) =
    val envelope = items(root)
    val telescope = items(items(envelope(1))(0))
    val current = items(telescope.last)(1)
    val fields = envelope.head.value match
      case Value.UInt(v) if v == 1 => items(items(current)(1))
      case Value.UInt(v) if v == 2 => items(current)
      case other                   => fail(s"unsupported reference snapshot version $other")
    (telescope.size - 1, fields(1))
