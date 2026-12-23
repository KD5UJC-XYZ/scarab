// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.consensus.leios

import munit.ScalaCheckSuite
import org.scalacheck.{Gen, Prop}
import scala.collection.immutable.SortedSet
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.consensus.leios.fetch.Work
import xyz.kd5ujc.scarab.protocol.{EbHash, EbPoint}
import xyz.kd5ujc.scarab.protocol.LeiosWord.Word64

import LocalWrites.works

/** What the node is writing itself ([[LocalWrites]]): each work has one owner, and a forge owns all
  * of its point.
  */
class LocalWritesSuite extends ScalaCheckSuite:
  private def point(i: Int): EbPoint =
    EbPoint(Word64.fromUnsigned(i.toLong), EbHash.fromBytes(Bytes(Vector.fill(32)(i.toByte))))
  private def job(p: Int, i: Int): Work[EbPoint] = Work.Job(point(p), LeiosJobId(i))
  private def body(p: Int): Work[EbPoint] = Work.Body(point(p))

  private val work: Gen[Work[EbPoint]] =
    Gen.choose(1, 3).flatMap(p => Gen.oneOf(Gen.const(body(p)), Gen.choose(0, 3).map(job(p, _))))
  private val claims: Gen[SortedSet[Work[EbPoint]]] = Gen.listOf(work).map(works)

  property("a work claimed is nobody else's until it is released") {
    Prop.forAll(claims, claims) { (first, second) =>
      val (one, taken) = LocalWrites.none.claimed(first)
      val (both, more) = one.claimed(second)
      assertEquals(taken, first)
      assertEquals(more, works(second.toVector.filterNot(first)))
      assert((first ++ second).forall(both.owns))
      assertEquals(both.released(more), one)
      assertEquals(both.released(more).released(taken), LocalWrites.none)
    }
  }

  property("the jobs being written at a point are that point's alone") {
    Prop.forAll(claims, Gen.choose(1, 3)) { (claimed, p) =>
      val (writes, _) = LocalWrites.none.claimed(claimed)
      assertEquals(
        writes.jobsAt(point(p)),
        SortedSet.from(claimed.toVector.collect {
          case Work.Job(at, id) if at == point(p) => id.toInt
        })
      )
    }
  }

  test("a forge owns the body and every job of its point, and of no other, until it is released") {
    val writes = LocalWrites.none.forged(point(1))
    assert(writes.owns(body(1)) && writes.owns(job(1, 7)))
    assert(!writes.owns(body(2)) && !writes.owns(job(2, 0)))
    assertEquals(
      writes.claimed(works(Vector(body(1), job(1, 0), body(2))))._2,
      works(Vector(body(2)))
    )
    assertEquals(writes.forgeReleased(point(1)), LocalWrites.none)
  }
