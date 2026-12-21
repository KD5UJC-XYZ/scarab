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
    (1 to 128).toList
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
            // certifying blocks' checks of the stale claim, racing the collection: each first
            // reads whether the acquired set is pruned at the cutoff yet
            check = (
              pool.leios.snapshot.map(_.prunedSlot >= cutoff),
              claims.established(stale, announcement).map(_.isDefined)
            ).tupled
            // one waits for the acquired set's pruning to be reported
            late = pool.leios.immutableSlots.head.compile.drain *> check
            checks <- (
              pool.invalidBlocks.pruneBefore(cutoff),
              (late :: List.fill(6)(check)).parSequence
            ).parTupled
              .map(_._2)
          yield checks
        val seeded = java.util.Base64.getEncoder.encodeToString(seed.toString.getBytes)
        TestControl.executeEmbed(program, everyStep, Some(seeded)).map(seed -> _)
      }
      .map { results =>
        val established = results.collect {
          case (seed, checks) if checks.exists((pruned, established) => pruned && established) =>
            seed
        }
        assertEquals(established, Nil, "seeds where a stale claim was established after pruning")
        // the checks met the acquired set both before and after its pruning
        val seen = results.flatMap(_._2.map(_._1)).toSet
        assertEquals(seen, Set(false, true), "the checks did not straddle the pruning")
      }
  }
