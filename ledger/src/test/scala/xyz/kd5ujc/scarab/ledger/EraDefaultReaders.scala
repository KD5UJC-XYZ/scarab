// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger

import xyz.kd5ujc.scarab.codec.{Bytes, Cbor, Value}
import xyz.kd5ujc.scarab.protocol.{Era, ReferenceBuild}

/** The readers of blocks, headers and Dijkstra's parts for the tests that are of no build: each
  * reads as the build that fixed its era's recorded data, the Leios build for Dijkstra and release
  * 11.1 before. In main sources every reader takes the build it reads as; a test of what a build
  * reads names it too.
  */
object EraDefaultReaders:
  /** The build the recorded data of `era` is read as. */
  def buildOf(era: Era): ReferenceBuild =
    if era == Era.Dijkstra then ReferenceBuild.Leios else ReferenceBuild.Release11_1

  /** [[buildOf]] of the era the tag of the block `raw` names, any other bytes' release 11.1. */
  def buildOfBlock(raw: Bytes): ReferenceBuild =
    val head = raw.headOption.fold(0)(_ & 31) match
      case 24 => 2
      case 25 => 3
      case 26 => 5
      case 27 => 9
      case _  => 1
    Cbor.decodePrefix(raw.drop(head), Cbor.Limits.Unbounded).toOption.map(_.value) match
      case Some(Value.UInt(tag)) => Era.fromBlockTag(tag).fold(ReferenceBuild.Release11_1)(buildOf)
      case _                     => ReferenceBuild.Release11_1
