// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.consensus.leios.fetch

import munit.FunSuite

/** The transitions of a queue of node-owned work (ouroboros-consensus ee9649b0
  * `MiniProtocol/LeiosFetch/OwnedWork.hs`). The reference's cases, which run the queue with its
  * workers, are in the node's `OwnershipSuite`; these check each transition alone.
  */
class OwnedWorkSuite extends FunSuite:
  import OwnedWorkSuite.*

  test("a capacity is at least one, as newOwnedWork requires") {
    assertEquals(WorkCapacity.from(0), None)
    assertEquals(WorkCapacity.from(-1), None)
    assertEquals(WorkCapacity.from(1).map(_.entries), Some(1))
    assertEquals(
      List(WorkCapacity.Metadata, WorkCapacity.Bodies, WorkCapacity.Forged).map(_.entries),
      List(128, 2, 4)
    )
  }

  test("a new key is owned, a queued key is joined, and a full queue asks to wait") {
    val (one, first) = admitted(empty(1).submit(0, "a", closing = false))
    val (joined, again) = admitted(one.submit(0, "b", closing = false))
    assert(first.newlyOwned)
    assert(!again.newlyOwned)
    assert(joined eq one, "joining changed the queue")
    assertEquals(one.submit(1, "c", closing = false), Right(None))
    assertEquals(one.canSubmit(1, closing = false), Right(false))
    assertEquals(
      one.canSubmit(0, closing = false),
      Right(false),
      "a key's entry is not room for it"
    )
  }

  test("closing, draining and failure refuse admission, and only failure refuses a waiter") {
    val (one, admission) = admitted(empty(2).submit(0, "a", closing = false))
    assertEquals(one.submit(1, "b", closing = true), Left(WorkClosed))
    assertEquals(one.canSubmit(1, closing = true), Left(WorkClosed))
    assertEquals(one.answered(admission), Right(false), "closing alone abandons a waiter")
    assertEquals(one.draining.submit(1, "b", closing = false), Left(WorkClosed))
    assertEquals(one.draining.answered(admission), Right(false))
    assertEquals(one.failed.answered(admission), Left(WorkClosed))
    assertEquals(one.failed.draining.status, WorkStatus.Failed, "a failed queue stays failed")
  }

  test("a worker takes entries in order and answers their waiters before they settle") {
    val (one, a) = admitted(empty(2).submit(0, "a", closing = false))
    val (two, _) = admitted(one.submit(1, "b", closing = false))
    val (taken, (key, payload, ticket)) = takeOne(two)
    assertEquals((key, payload), (0, "a"))
    assertEquals(taken.answered(a), Right(false))
    val running = taken.accepted(key, ticket)
    assertEquals(running.answered(a), Right(true))
    assertEquals(
      running.canSubmit(0, closing = false),
      Right(false),
      "a running entry keeps its key"
    )
    val (both, (next, _, _)) = takeOne(running)
    assertEquals(next, 1)
    assertEquals(both.take, Right(None), "a taken entry was taken again")
    val settled = both.settled(0, ticket, confirmed = false)
    assert(settled.drained == false)
    assertEquals(settled.answered(a), Right(true))
    assertEquals(
      settled.canSubmit(0, closing = false),
      Right(true),
      "an unconfirmed key is new again"
    )
  }

  // The invariant `withOwnedWorkN`'s dequeue relies on (`OwnedWork.hs:177-178` at ee9649b0): a
  // queued key has its queued entry. Only the entry a worker took, by its ticket, is accepted or
  // settled, so no order of the transitions leaves a queued key without its entry.
  test("only a taken entry is accepted or settled, so a queued key keeps its entry") {
    val (one, first) = admitted(empty(1).submit(0, "a", closing = false))
    val (_, (_, _, ticket)) = takeOne(one)
    val early = one.accepted(0, ticket).settled(0, ticket, confirmed = true)
    assert(early eq one, "a queued entry was accepted or settled")
    val (again, joined) = admitted(early.submit(0, "b", closing = false))
    assert(!joined.newlyOwned, "the queued entry was replaced")
    val (taken, (_, payload, _)) = takeOne(again)
    assertEquals(payload, "a")
    assertEquals(taken.take, Right(None), "the running entry was taken again")
    assertEquals(taken.answered(first), Right(false))
  }

  test("an admission is answered by its own entry, not a later one of the same key") {
    val (one, old) = admitted(empty(1).submit(0, "a", closing = false))
    val (taken, (_, _, ticket)) = takeOne(one)
    val gone = taken.accepted(0, ticket).settled(0, ticket, confirmed = false)
    val (again, fresh) = admitted(gone.submit(0, "b", closing = false))
    assertEquals(again.answered(old), Right(true), "the old waiter waits on the new entry")
    assertEquals(again.answered(fresh), Right(false))
  }

  test("a confirmed key is remembered within the frontier and forgotten when pruned") {
    val (one, _) = admitted(empty(1).submit(0, "a", closing = false))
    val (taken, (_, _, ticket)) = takeOne(one)
    val done = taken.accepted(0, ticket).settled(0, ticket, confirmed = true)
    val (same, repeat) = admitted(done.submit(0, "a", closing = false))
    assertEquals(repeat, WorkAdmission.Completed[Int]())
    assert(same eq done)
    assertEquals(done.answered(repeat), Right(true))
    assertEquals(done.failed.answered(repeat), Right(true), "a completed key needs no worker")
    assertEquals(done.canSubmit(1, closing = false), Right(true), "completion takes no capacity")
    val pruned = done.pruneCompleted(_ >= 1)
    assert(admitted(pruned.submit(0, "a", closing = false))._2.newlyOwned)
  }

  // `lateCompletion` (`Ownership.hs:630-658` at ee9649b0), the queue's part.
  test("queue retirement fences late positive completion") {
    val (one, _) = admitted(empty(1).submit(0, "x", closing = false))
    val (taken, (_, _, ticket)) = takeOne(one)
    val retired =
      taken.accepted(0, ticket).pruneCompleted(_ >= 1).settled(0, ticket, confirmed = true)
    val (afterOld, old) = admitted(retired.submit(0, "x", closing = false))
    assert(old.newlyOwned, "late completion recreated retired evidence")
    def settle(queue: OwnedWork[Int, String]): OwnedWork[Int, String] =
      val (rest, (key, _, t)) = takeOne(queue)
      rest.accepted(key, t).settled(key, t, confirmed = true)
    val cleared = settle(afterOld)
    val withOne = settle(admitted(cleared.submit(1, "x", closing = false))._1)
    val withTwo = settle(admitted(withOne.submit(2, "x", closing = false))._1)
    val (_, one2) = admitted(withTwo.submit(1, "x", closing = false))
    val (_, two2) = admitted(withTwo.submit(2, "x", closing = false))
    assert(!(one2.newlyOwned || two2.newlyOwned), "recent completion lost deduplication")
    val frontier = withTwo.pruneCompleted(_ >= 2)
    assert(admitted(frontier.submit(1, "x", closing = false))._2.newlyOwned)
    assert(!admitted(frontier.submit(2, "x", closing = false))._2.newlyOwned)
  }

  test("an abort returns every entry, queued or running, and refuses waiters") {
    val (one, a) = admitted(empty(2).submit(0, "a", closing = false))
    val (two, _) = admitted(one.submit(1, "b", closing = false))
    val (taken, _) = takeOne(two)
    val (aborted, abandoned) = taken.aborted
    assertEquals(abandoned.sortBy(_._1), List((0, "a"), (1, "b")))
    assert(aborted.drained)
    assertEquals(aborted.take, Right(None))
    assertEquals(aborted.answered(a), Left(WorkClosed))
    assertEquals(aborted.submit(2, "c", closing = false), Left(WorkClosed))
  }

object OwnedWorkSuite:
  /** The next entry of a queue that has one. */
  def takeOne(
      queue: OwnedWork[Int, String]
  ): (OwnedWork[Int, String], (Int, String, Ticket)) =
    queue.take.toOption.flatten.getOrElse(munit.Assertions.fail("nothing to take"))

  def empty(capacity: Int): OwnedWork[Int, String] =
    OwnedWork.empty(WorkCapacity.from(capacity).getOrElse(munit.Assertions.fail("capacity")))

  def admitted(
      result: Either[WorkClosed.type, Option[(OwnedWork[Int, String], WorkAdmission[Int])]]
  ): (OwnedWork[Int, String], WorkAdmission[Int]) =
    result match
      case Right(Some(done)) => done
      case other             => munit.Assertions.fail(s"not admitted: $other")
