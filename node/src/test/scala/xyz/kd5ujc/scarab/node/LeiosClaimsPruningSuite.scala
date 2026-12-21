// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node

import cats.effect.IO
import cats.effect.testkit.TestControl
import cats.effect.unsafe.IORuntimeConfig
import cats.syntax.all.*
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.consensus.leios.{AnnouncementFields, BytesSize, ElId, LeiosClaim}
import xyz.kd5ujc.scarab.crypto.bls.RbHash
import xyz.kd5ujc.scarab.network.FailsOnUncaught
import xyz.kd5ujc.scarab.protocol.{EbHash, ReferenceBuild}
import xyz.kd5ujc.scarab.protocol.LeiosWord.Word64

/** The certified claims are pruned in the step that prunes the acquired endorser blocks, as the
  * reference prunes both in one transaction when it schedules the collection (`scheduleGC'`,
  * ouroboros-consensus ee9649b0 `Storage/ChainDB/Impl/Background.hs` 379-385): once the acquired
  * set is pruned at the immutable tip, no claim older than it is established (#1688).
  */
class LeiosClaimsPruningSuite extends FailsOnUncaught:
  private val cutoff = BigInt(500)
  private val stale = LeiosClaim(
    Word64.clamped(cutoff - 1),
    RbHash.fromBytes(Bytes(Vector.fill(32)(9.toByte))).getOrElse(fail("not 32 bytes"))
  )
  private val announcement = AnnouncementFields(
    ElId(Word64.clamped(cutoff - 1), Bytes(Vector.fill(28)(1.toByte))),
    EbHash.fromBytes(Bytes(Vector.fill(32)(2.toByte))),
    BytesSize.wrap(1000)
  )

  test(
    "under any interleaving, a claim older than the immutable tip the acquired set is pruned at is not established"
  ) {
    // each step a point where another fiber may run
    val everyStep = IORuntimeConfig(1, 2)
    (1 to 32).toList
      .traverse { seed =>
        val program =
          for
            claims <- LeiosClaims.empty[IO]
            pool <- BlockPool.create[IO](
              BlockPool.FetchPolicy(),
              BlockPool.AttributionPolicy(),
              ReferenceBuild.Leios,
              claims = Some(claims)
            )
            // a certifying block's check, once the acquired set is pruned at the cutoff, racing
            // the collection that prunes it
            late = pool.leios.immutableSlots.head.compile.drain *>
              claims.established(stale, announcement)
            established <- (pool.invalidBlocks.pruneBefore(cutoff), late).parTupled.map(_._2)
          yield established
        val seeded = java.util.Base64.getEncoder.encodeToString(seed.toString.getBytes)
        TestControl.executeEmbed(program, everyStep, Some(seeded)).map(seed -> _)
      }
      .map { results =>
        val established = results.collect { case (seed, Some(_)) => seed }
        assertEquals(established, Nil, "seeds whose stale claim was established")
      }
  }
