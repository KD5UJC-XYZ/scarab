// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node

import cats.effect.IO
import cats.effect.testkit.TestControl
import cats.syntax.all.*
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.consensus.leios.{AnnouncementFields, BytesSize, ElId, LeiosClaim}
import xyz.kd5ujc.scarab.crypto.bls.BlsFixtures.rbHash
import xyz.kd5ujc.scarab.network.FailsOnUncaught
import xyz.kd5ujc.scarab.protocol.EbHash
import xyz.kd5ujc.scarab.protocol.LeiosWord.Word64

/** The claims chain selection newly establishes and their queue ([[LeiosClaims]], `checkLeiosCert`
  * with `NewLeiosValidClaims` at ouroboros-consensus ee9649b0). What the Recovery Path does with
  * them is in [[leiosfetch.FetchKernelSuite]].
  */
class LeiosClaimsSuite extends FailsOnUncaught:
  private def slot(n: Long): Word64 = Word64.fromUnsigned(n)
  private val pool = Bytes(Vector.fill(28)(5.toByte))
  private def eb(n: Int): EbHash = EbHash.fromBytes(Bytes(Vector.fill(32)(n.toByte)))

  // a claim at `at` of the endorser block `ebHash` that the block at `at` announced
  // (`claimEvent`, `Ownership.hs` 952-958)
  private def claimEvent(at: Long, ebHash: Int, rb: Int = 1): (LeiosClaim, AnnouncementFields) =
    LeiosClaim(slot(at), rbHash(rb)) ->
      AnnouncementFields(ElId(slot(at), pool), eb(ebHash), BytesSize.wrap(1000))
  private def establish(claims: LeiosClaims[IO], event: (LeiosClaim, AnnouncementFields)) =
    claims.established(event._1, event._2)
  private def record(claims: LeiosClaims[IO], event: (LeiosClaim, AnnouncementFields)) =
    establish(claims, event).void

  test("a claim is queued once, only when it is inserted, and consumed in the order queued"):
    for
      claims <- LeiosClaims.empty[IO]
      first <- establish(claims, claimEvent(10, 1, rb = 1))
      repeated <- establish(claims, claimEvent(10, 1, rb = 1))
      _ <- record(claims, claimEvent(12, 2, rb = 2))
      _ <- claims.pruned(slot(11))
      // below the fence: not inserted, and so not queued
      fenced <- establish(claims, claimEvent(10, 3, rb = 3))
      batch <- claims.consume
      after <- claims.queued
    yield
      assert(first.isDefined)
      assertEquals(repeated, None)
      assertEquals(fenced, None)
      assertEquals(batch.toVector, Vector(claimEvent(10, 1, rb = 1), claimEvent(12, 2, rb = 2)))
      assertEquals(after, Vector.empty)

  test("the consumer waits for a claim and takes what is queued then"):
    for
      claims <- LeiosClaims.empty[IO]
      control <- TestControl.execute(claims.consume)
      _ <- control.tickAll
      waiting <- control.results
      _ <- record(claims, claimEvent(10, 1))
      _ <- control.tickAll
      taken <- control.results
    yield
      assertEquals(waiting, None)
      assertEquals(
        taken.map(_.fold(none, _ => none, batch => Some(batch.toVector))),
        Some(Some(Vector(claimEvent(10, 1))))
      )
