// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node

import cats.effect.IO
import cats.effect.testkit.TestControl
import java.nio.file.Path
import scala.concurrent.duration.*
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.consensus.{Anchor, BlockRef, VolatileChain}
import xyz.kd5ujc.scarab.network.FailsOnUncaught

/** The figures of the ledger the node writes once a slot ([[LedgerMetrics]]). */
class LedgerMetricsSuite extends FailsOnUncaught:
  private def chain(blocks: (Int, Int)*): VolatileChain[Int] =
    VolatileChain(
      2160,
      Anchor(None, 0),
      blocks.toVector.map((slot, number) =>
        BlockRef(
          BigInt(slot),
          Bytes.fromArray(Array.fill[Byte](32)(slot.toByte)),
          BigInt(number)
        ) ->
          0
      )
    )

  test("the density is the blocks after the oldest volatile one per slot since it") {
    assertEquals(LedgerMetrics.density(chain()), 0.0)
    assertEquals(LedgerMetrics.density(chain(40 -> 3)), 0.0)
    assertEquals(LedgerMetrics.density(chain(40 -> 3, 50 -> 4, 80 -> 5)), 2.0 / 40.0)
    // the genesis boundary block, number 0, is not counted
    assertEquals(LedgerMetrics.density(chain(0 -> 0, 10 -> 1, 20 -> 2)), 1.0 / 20.0)
  }

  test("a figure of each slot of a second is taken 0.7 s after the slot begins") {
    val geometry = RecordedLeiosSetup
      .fromConfigFile(Path.of("fixtures", "dijkstra-devnet", "genesis", "config.json"))
      .fold(e => fail(e.message), identity)
      .geometry
      .copy(systemStart = java.time.Instant.EPOCH, slotLengthMillis = 1000L)
    TestControl
      .executeEmbed(
        BlockchainTime
          .resource[IO, Int](
            SlotClock.system[IO](IO.pure(geometry)),
            IO.pure(VolatileChain.genesis[Int](2160, 0)),
            (_, _) => true,
            _ => IO.unit,
            IO.raiseError
          )
          .use(time =>
            LedgerMetrics
              .perSlot(time)(slot => IO.monotonic.map(slot -> _))
              .take(3)
              .compile
              .toVector
          )
      )
      .map(taken =>
        assertEquals(
          taken,
          Vector(
            BigInt(0) -> 700.millis,
            BigInt(1) -> 1700.millis,
            BigInt(2) -> 2700.millis
          )
        )
      )
  }
