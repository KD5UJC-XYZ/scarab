// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node.forge

import java.time.Instant
import munit.ScalaCheckSuite
import org.scalacheck.{Gen, Prop}
import scala.concurrent.duration.*
import xyz.kd5ujc.scarab.codec.Bytes

/** The state of the forged blocks' waits ([[AdoptionPending.State]]) under any order of its three
  * steps, on any of a few blocks: each wait begun is counted at most once, never after its end, and
  * the gauge shows a wait only while the one counted last is still waiting.
  */
class AdoptionPendingPropertySuite extends ScalaCheckSuite:
  import AdoptionPending.{Block, State, Wait}

  private enum Step:
    case Begin(block: Block, at: Long)
    case Cross(block: Block, at: Long)
    case End(block: Block)

  private val blocks: Vector[Block] =
    Vector.tabulate(3)(i => Block(BigInt(i), Bytes(Vector.fill(32)(i.toByte))))

  private val step: Gen[Step] =
    for
      block <- Gen.oneOf(blocks)
      at <- Gen.choose(0L, 10000L)
      s <- Gen.oneOf(Step.Begin(block, at), Step.Cross(block, at), Step.End(block))
    yield s

  private def instant(ms: Long): Instant = Instant.EPOCH.plusMillis(ms)

  /** What a run of `steps` did: the state after each, and for each crossing whether it was counted.
    */
  private def run(steps: List[Step]): List[(Step, State, Option[FiniteDuration])] =
    steps
      .scanLeft((Option.empty[Step], State.empty, Option.empty[FiniteDuration])) {
        case ((_, s, _), st) =>
          st match
            case Step.Begin(b, at) => (Some(st), State.begin(b, instant(at))(s), None)
            case Step.Cross(b, at) =>
              val (next, counted) = State.cross(b, instant(at))(s)
              (Some(st), next, counted)
            case Step.End(b) => (Some(st), State.end(b)(s), None)
      }
      .collect { case (Some(st), s, counted) => (st, s, counted) }

  property("a wait is counted at most once, never after its end, and only for its own block") {
    Prop.forAll(Gen.listOf(step)) { steps =>
      // between two begins, at most one crossing is counted, and none after the block's end
      val (_, ok) = run(steps).foldLeft((Option.empty[(Block, Boolean, Boolean)], true)) {
        case ((current, ok), (st, _, counted)) =>
          st match
            case Step.Begin(b, _) => (Some((b, false, false)), ok)
            case Step.End(b) =>
              (current.map((c, crossed, ended) => (c, crossed, ended || c == b)), ok)
            case Step.Cross(b, _) =>
              current match
                case Some((c, crossed, ended)) =>
                  val allowed = c == b && !crossed && !ended
                  (
                    Some((c, crossed || counted.isDefined, ended)),
                    ok && (counted.isEmpty || allowed)
                  )
                case None => (None, ok && counted.isEmpty)
      }
      ok
    }
  }

  property("the count is the number of crossings counted, and the gauge only a crossed wait's") {
    Prop.forAll(Gen.listOf(step), Gen.choose(0L, 20000L)) { (steps, now) =>
      val ran = run(steps)
      val last = ran.lastOption.fold(State.empty)(_._2)
      val counted = ran.count(_._3.isDefined).toLong
      val gauge = last.pendingAt(instant(now))
      val gaugeOk = last.current match
        case Some(Wait.Crossed(_, since)) =>
          gauge == (now - since.toEpochMilli).max(0L).millis
        case Some(Wait.Waiting(_, _)) | Some(Wait.Done(_)) | None => gauge == Duration.Zero
      last.crossings == counted && gaugeOk
    }
  }

  property("every outcome of the waiting block clears the gauge") {
    Prop.forAll(Gen.listOf(step), Gen.oneOf(blocks), Gen.choose(0L, 20000L)) { (steps, b, now) =>
      val begun = run(steps :+ Step.Begin(b, 0L)).last._2
      val crossed = State.cross(b, instant(now))(begun)._1
      State.end(b)(crossed).pendingAt(instant(now)) == Duration.Zero &&
      State.end(b)(begun).pendingAt(instant(now)) == Duration.Zero
    }
  }
