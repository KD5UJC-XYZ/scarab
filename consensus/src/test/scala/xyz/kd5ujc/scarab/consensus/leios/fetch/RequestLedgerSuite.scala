// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.consensus.leios.fetch

import cats.kernel.laws.discipline.OrderTests
import cats.syntax.all.*
import munit.{DisciplineSuite, ScalaCheckSuite}
import org.scalacheck.{Arbitrary, Cogen, Gen, Prop}
import org.scalacheck.rng.Seed
import scala.collection.immutable.{SortedMap, SortedSet}
import xyz.kd5ujc.scarab.consensus.leios.{BytesSize, IsBigLedgerPeer, LeiosJobId}
import xyz.kd5ujc.scarab.protocol.LeiosWord.{Word32, Word64}

import FetchConfigSuite.{bytes, candidate, checked, small}

/** `Test/Consensus/Leios/LeiosFetch/RequestState.hs` of ouroboros-consensus ee9649b0, its
  * configuration cases but for a reservation in [[FetchConfigSuite]], and what the ledger's numbers
  * do at their limits.
  */
class RequestLedgerSuite extends ScalaCheckSuite with DisciplineSuite:
  import RequestLedgerSuite.{given, *}

  private val config = checked(candidate)
  private val ordinary = IsBigLedgerPeer.NotBigLedgerPeer
  private val bigLedger = IsBigLedgerPeer.BigLedgerPeer

  private def right[A](result: Either[AdmissionError, A]): A =
    result.fold(e => fail(e.toString), identity)

  private def assertUsage(ledger: Ledger, peer: Int)(
      transactionBytes: Long,
      bodyRequests: Int,
      requestCount: Int
  )(using munit.Location): Unit =
    assertEquals(ledger.usage(peer), usageOf(transactionBytes, bodyRequests, requestCount))

  test("legal indivisible transaction and conservative framing") {
    val ledger =
      right(none.reserve(checked(small), ordinary, key(0, 0, 0), Lease(job(0, 0), bytes(32768))))
    assertUsage(ledger, 0)(32768, 0, 1)
  }

  test("whole-job credit fits exactly and cannot overshoot") {
    val full = right(
      (0 to 3).toList.foldM(none)((ledger, i) =>
        ledger.reserve(config, ordinary, key(0, 0, i), Lease(job(0, i), bytes(65536)))
      )
    )
    assertUsage(full, 0)(262144, 0, 4)
    assertEquals(
      full.reserve(config, ordinary, key(0, 0, 4), Lease(job(0, 4), bytes(1))),
      Left(AdmissionError.TransactionCreditLimit)
    )
  }

  test("ordinary and BLP credit are independent across EBs") {
    val config = checked(candidate.copy(peerCredit = bytes(65536)))
    val one =
      right(none.reserve(config, ordinary, key(0, 0, 0), Lease(job(0, 0), bytes(65536))))
    assertEquals(
      one.reserve(config, ordinary, key(0, 0, 1), Lease(job(1, 0), bytes(1))),
      Left(AdmissionError.TransactionCreditLimit)
    )
    val both = right(
      (0 to 3).toList.foldM(one)((ledger, i) =>
        ledger.reserve(config, bigLedger, key(1, 0, i), Lease(job(100 + i, 0), bytes(65536)))
      )
    )
    assertUsage(both, 0)(65536, 0, 1)
    assertUsage(both, 1)(262144, 0, 4)
    assertEquals(
      both.reserve(config, bigLedger, key(1, 0, 4), Lease(job(4, 0), bytes(1))),
      Left(AdmissionError.TransactionCreditLimit)
    )
  }

  test("four bodies independent of TX credit and exactly-once cleanup") {
    val full =
      right(none.reserve(config, ordinary, key(0, 0, 10), Lease(job(10, 0), bytes(262144))))
    val bodies = right(
      (0 to 3).toList.foldM(full)((ledger, i) =>
        ledger.reserve(config, ordinary, key(0, 0, i), Lease(Work.Body(i), bytes(600000)))
      )
    )
    assertUsage(bodies, 0)(262144, 4, 5)
    assertEquals(
      bodies.reserve(config, ordinary, key(0, 0, 4), Lease(Work.Body(4), bytes(10))),
      Left(AdmissionError.BodyCountLimit)
    )
    assertEquals(bodies.removePeer(0), none)
    assertEquals(bodies.removePeer(0).release(key(0, 0, 0)), None)
  }

  test("ledger permits cross-peer copies but rejects duplicate peer work") {
    val lease = Lease(job(0, 0), bytes(20000))
    val a = right(none.reserve(config, ordinary, key(0, 0, 0), lease))
    assertEquals(
      a.reserve(config, ordinary, key(0, 0, 1), lease),
      Left(AdmissionError.SamePeerCopy)
    )
    val b = right(a.reserve(config, ordinary, key(1, 0, 0), lease))
    val c = right(b.reserve(config, ordinary, key(2, 0, 0), lease))
    assertEquals(c.copies(job(0, 0)), 3)
    assertUsage(c, 2)(20000, 0, 1)
  }

  test("shared count binds bodies and zero-byte jobs at exactly 150") {
    val bodies = (0 to 2).map(i => key(0, 0, i) -> Lease(Work.Body(i), bytes(0)))
    val jobs = (3 to 149).map(i => key(0, 0, i) -> Lease(job(i, 0), bytes(0)))
    val full = right((bodies ++ jobs).toList.foldM(none) { case (ledger, (k, lease)) =>
      ledger.reserve(config, ordinary, k, lease)
    })
    assertUsage(full, 0)(0, 3, 150)
    assertEquals(
      full.reserve(config, ordinary, key(0, 0, 150), Lease(Work.Body(150), bytes(1))),
      Left(AdmissionError.RequestCountLimit)
    )
    assertEquals(
      full.reserve(config, ordinary, key(0, 0, 150), Lease(job(150, 0), bytes(0))),
      Left(AdmissionError.RequestCountLimit)
    )
    // Beyond the reference's case: what never fits is refused as that, whatever else is full.
    assertEquals(
      full.reserve(config, ordinary, key(0, 0, 150), Lease(job(150, 0), bytes(262145))),
      Left(AdmissionError.RequestExceedsCredit)
    )
    val space = full.release(key(0, 0, 3)).getOrElse(fail("the lease was not held"))
    assertUsage(space, 0)(0, 3, 149)
    assertEquals(space.release(key(0, 0, 3)), None)
    val refilled = right(
      space.reserve(config, ordinary, key(0, 0, 150), Lease(Work.Body(150), bytes(1)))
    )
    assertUsage(refilled, 0)(0, 4, 150)
    val fresh = right(
      refilled.removePeer(0).reserve(config, ordinary, key(0, 1, 0), Lease(job(0, 0), bytes(0)))
    )
    assertEquals(fresh.release(key(0, 0, 0)), None)
    assertUsage(fresh, 0)(0, 0, 1)
  }

  test("permanently unfit jobs differ from temporary byte pressure") {
    val config = checked(candidate.copy(peerCredit = bytes(32768)))
    val k = key(0, 0, 0)
    assertEquals(
      none.reserve(config, ordinary, k, Lease(job(0, 0), bytes(32769))),
      Left(AdmissionError.RequestExceedsCredit)
    )
    val full = right(none.reserve(config, ordinary, k, Lease(job(0, 0), bytes(32768))))
    assertEquals(
      full.reserve(config, ordinary, key(0, 0, 1), Lease(job(1, 0), bytes(1))),
      Left(AdmissionError.TransactionCreditLimit)
    )
    assertEquals(
      full.reserve(config, ordinary, k, Lease(job(2, 0), bytes(1))),
      Left(AdmissionError.DuplicateAttempt)
    )
  }

  test("owners retain other peers and delete the last work bucket") {
    val body = Work.Body(7)
    val (a, b, c) = (key(0, 0, 0), key(1, 2, 0), key(0, 1, 1))
    val first = right(none.reserve(config, ordinary, a, Lease(body, bytes(0))))
    val both = right(first.reserve(config, ordinary, b, Lease(body, bytes(0))))
    val mixed = right(both.reserve(config, ordinary, c, Lease(job(7, 0), bytes(0))))
    assertEquals(
      ownersOf(mixed),
      Map(body -> Map(0 -> a, 1 -> b), job(7, 0) -> Map(0 -> c))
    )
    assertEquals(mixed.copies(body), 2)
    val retained = mixed.removePeer(0)
    assertEquals(ownersOf(retained), Map[Work[Int], Map[Int, Key]](body -> Map(1 -> b)))
    assertEquals(retained.copies(job(7, 0)), 0)
    assertEquals(retained.release(b), Some(none))
    assertEquals(retained.removePeer(1), none)
  }

  test("late release preserves a replacement of the same body or job") {
    List(Work.Body(9), job(9, 0)).foreach { work =>
      val lease = Lease(work, bytes(0))
      val (old, fresh) = (key(0, 0, 0), key(0, 1, 0))
      val first = right(none.reserve(config, ordinary, old, lease))
      assertEquals(
        first.reserve(config, ordinary, fresh, lease),
        Left(AdmissionError.SamePeerCopy)
      )
      assertEquals(first.release(old), Some(none))
      val replacement = right(none.reserve(config, ordinary, fresh, lease))
      assertEquals(replacement.release(old), None)
      assertEquals(ownersOf(replacement), Map(work -> Map(0 -> fresh)))
      assertEquals(replacement.copies(work), 1)
      assertEquals(replacement.removePeer(0), none)
      assertEquals(replacement.removePeer(0).release(fresh), None)
    }
  }

  property(
    "executed reserve/release/remove scripts agree with independent leases, totals and owners"
  )(Prop.forAllNoShrink(commandsGen)(commands => run(config, commands).check()))

  // `checkCoverage` of the reference's property: what share of its scripts does each thing.
  test("the scripts reach every outcome the property is about") {
    val runs = (1L to 300L).toVector.map(seed =>
      run(config, commandsGen.pureApply(Gen.Parameters.default, Seed(seed))).events
    )
    Event.values.foreach { event =>
      val share = runs.count(_.contains(event)) * 100 / runs.size
      val expected = if event == Event.Reserve then 50 else 10
      assert(share >= expected, s"$event in $share% of the scripts, not $expected%")
    }
  }

  // The sum is taken in `Word64` in the reference, so a request cannot wrap its way in.
  test("a job that would pass 2^32 bytes in use is refused, not wrapped") {
    val greatest = bytes(Word32.Max.toLong)
    val config = FetchConfig
      .from(
        Word64.fromUnsigned(1L << 40),
        candidate.copy(peerCredit = greatest, bigLedgerPeerCredit = greatest)
      )
      .fold(e => fail(e.message), identity)
    val full = right(none.reserve(config, ordinary, key(0, 0, 0), Lease(job(0, 0), greatest)))
    assertUsage(full, 0)(Word32.Max.toLong, 0, 1)
    List(1L, Word32.Max.toLong).foreach(more =>
      assertEquals(
        full.reserve(config, ordinary, key(0, 0, 1), Lease(job(0, 1), bytes(more))),
        Left(AdmissionError.TransactionCreditLimit)
      )
    )
    assertEquals(full.release(key(0, 0, 0)), Some(none))
  }

  test("a request's number ends at the largest Word64, an invocation's does not") {
    val last = Ordinal(Word64.fromUnsigned(-1L))
    assertEquals(last.next, None)
    assertEquals(Ordinal(Word64.fromUnsigned(-2L)).next, Some(last))
    assertEquals(Ordinal.first.next, Some(Ordinal(Word64.fromUnsigned(1L))))
    assert(Iterator.iterate(Invocation.first)(_.next).take(10).sliding(2).forall(p => p(0) < p(1)))
  }

  test("bodies come before jobs, then the point and the job's number decide") {
    val ascending = Vector(Work.Body(1), Work.Body(2), job(0, 2), job(0, 10), job(1, 0))
    assertEquals(ascending.reverse.sorted(using cats.Order[Work[Int]].toOrdering), ascending)
  }

  checkAll("Work[Int]", OrderTests[Work[Int]].order)
  checkAll("AttemptKey[Int]", OrderTests[AttemptKey[Int]].order)
  checkAll("CommandKey", OrderTests[CommandKey].order)

object RequestLedgerSuite:
  type Key = AttemptKey[Int]
  type Ledger = RequestLedger[Int, Int]

  val none: Ledger = RequestLedger.empty[Int, Int]

  def key(peer: Int, invocation: Int, ordinal: Int): Key =
    AttemptKey(
      peer,
      (1 to invocation).foldLeft(Invocation.first)((i, _) => i.next),
      Ordinal(Word64.fromUnsigned(ordinal.toLong))
    )

  def job(point: Int, id: Int): Work[Int] = Work.Job(point, LeiosJobId(id))

  def usageOf(transactionBytes: Long, bodyRequests: Int, requestCount: Int): Usage =
    Usage(PayloadBytes.of(bytes(transactionBytes)), bodyRequests, requestCount)

  def ownersOf(ledger: Ledger): Map[Work[Int], Map[Int, Key]] =
    ledger.owners.view.mapValues(_.toSortedMap.toMap).toMap

  given Arbitrary[Work[Int]] = Arbitrary(
    Gen.zip(Gen.choose(0, 3), Gen.option(Gen.choose(0, 3))).map {
      case (point, None)     => Work.Body(point)
      case (point, Some(id)) => job(point, id)
    }
  )
  given Cogen[Work[Int]] = Cogen[(Int, Option[Int])].contramap {
    case Work.Body(point)    => (point, None)
    case Work.Job(point, id) => (point, Some(id.toInt))
  }
  private val fewValues = Gen.choose(0, 2)
  given Arbitrary[Key] = Arbitrary(Gen.zip(fewValues, fewValues, fewValues).map(key.tupled))
  given Cogen[Key] = Cogen[String].contramap(_.toString)
  given Arbitrary[CommandKey] = Arbitrary(Arbitrary.arbitrary[Key].map(_.command))
  given Cogen[CommandKey] = Cogen[String].contramap(_.toString)

  /** One command of `propLedger`: two numbers it is read from, and whether it is for a body. */
  type Command = (Int, Int, Boolean)

  val commandsGen: Gen[List[Command]] =
    val number = Gen.choose(0, 400)
    Gen
      .choose(0, 100)
      .flatMap(Gen.listOfN(_, Gen.zip(number, number, Gen.oneOf(true, false))))

  /** What a script did, as the reference labels it. */
  enum Event:
    case Reserve, Copy, Release, LastOwner, Remove, Rejection, SamePeer, Duplicate, StaleRelease,
      Zero, Body

  /** The live leases alone, the property's model: no cached total and no index of owners. */
  private type Model = SortedMap[Key, Lease[Int]]

  final case class Run(ledger: Ledger, model: Model, checks: Vector[Prop], events: Set[Event]):
    def check(): Prop =
      val emptied = (0 to 3).foldRight(ledger)((peer, l) => l.removePeer(peer))
      Prop.all((checks :+ Prop(emptied == none).label("every peer removed"))*)

  def run(config: FetchConfig, commands: List[Command]): Run =
    given Ordering[Key] = cats.Order[Key].toOrdering
    commands.foldLeft(Run(none, SortedMap.empty, Vector.empty, Set.empty))(step(config))

  /** The invalid commands stay as drawn; others aim at a live entry, for the duplicates, the copies
    * and the releases.
    */
  private def step(config: FetchConfig)(state: Run, command: Command): Run =
    val (a, b, body) = command
    val model = state.model
    val peer = (a / 8) % 4
    val literalKey = key(peer, a % 3, b % 200)
    val size = b % 4 match
      case 0 => bytes(0)
      case 1 => bytes(20000)
      case 2 => bytes(65536)
      case _ => bytes(300000)
    val literal =
      literalKey -> Lease(if body then Work.Body(b % 211) else job(b % 211, b % 5), size)
    val selected = Option.when(model.nonEmpty)(model.toVector(b % model.size))
    val (attempt, lease) = (a % 8, selected) match
      case (3, Some(entry))      => entry
      case (4, Some((k, entry))) => (k.copy(invocation = k.invocation.next), entry)
      case (5, Some((k, entry))) => (key((k.peer + 1) % 4, a % 3, b % 200), entry)
      case _                     => literal
    a % 8 match
      case 0 =>
        val owned = model.keysIterator.exists(_.peer == peer)
        next(state, command)(
          state.ledger.removePeer(peer),
          model.filterNot((k, _) => k.peer == peer),
          Prop.passed,
          Option.when(owned)(Event.Remove).toSet
        )
      case op @ (1 | 2) =>
        val releasing = if op == 2 then selected.fold(attempt)(_._1) else attempt
        val held = model.get(releasing)
        val released = state.ledger.release(releasing)
        val last = held.exists(entry => model.valuesIterator.count(_.work == entry.work) == 1)
        next(state, command)(
          released.getOrElse(state.ledger),
          model - releasing,
          Prop(released.isDefined == held.isDefined).label("the release of a live lease, once"),
          if held.isEmpty then Set(Event.StaleRelease)
          else Set(Event.Release) ++ Option.when(last)(Event.LastOwner)
        )
      case _ =>
        val expected = reserveModel(attempt, lease, model)
        val actual = state.ledger.reserve(config, IsBigLedgerPeer.NotBigLedgerPeer, attempt, lease)
        next(state, command)(
          actual.getOrElse(state.ledger),
          expected.getOrElse(model),
          Prop(actual.void == expected.void).label(s"${actual.void}, expected ${expected.void}"),
          expected match
            case Right(_) =>
              Set(Event.Reserve) ++
                Option.when(model.valuesIterator.exists(_.work == lease.work))(Event.Copy) ++
                Option.when(lease.bytes == BytesSize.zero)(Event.Zero) ++
                (lease.work match
                  case Work.Body(_)   => Some(Event.Body)
                  case Work.Job(_, _) => None)
            case Left(AdmissionError.SamePeerCopy)     => Set(Event.Rejection, Event.SamePeer)
            case Left(AdmissionError.DuplicateAttempt) => Set(Event.Rejection, Event.Duplicate)
            case Left(_)                               => Set(Event.Rejection)
        )

  private def next(state: Run, command: Command)(
      ledger: Ledger,
      model: Model,
      outcome: Prop,
      events: Set[Event]
  ): Run =
    val owners = model.toVector
      .groupBy((_, lease) => lease.work)
      .view
      .mapValues(_.map((k, _) => k.peer -> k).toMap)
      .toMap
    val perPeer = (0 to 3).map { peer =>
      val works = model.toVector.collect { case (k, lease) if k.peer == peer => lease.work }
      Prop(ledger.usage(peer) == sums(peer, model)).label(s"the totals of peer $peer") &&
      Prop(ledger.usage(peer).requestCount <= FetchConfig.MaxOutstandingRequests) &&
      Prop(works.distinct.size == works.size).label(s"peer $peer asked once for each work")
    }
    val checks = Prop.all(
      (Vector(
        outcome,
        Prop(ledger.leases == model).label("the leases"),
        Prop(ownersOf(ledger) == owners).label("the owners"),
        Prop(ledger.totals.keySet == SortedSet.from(model.keysIterator.map(_.peer)))
          .label("no total of a peer without a lease"),
        Prop(owners.forall((work, asked) => ledger.copies(work) == asked.size)).label("the copies")
      ) ++ perPeer)*
    )
    Run(ledger, model, state.checks :+ (checks :| command.toString), state.events ++ events)

  private def owned(peer: Int, model: Model): Vector[Lease[Int]] =
    model.toVector.collect { case (k, lease) if k.peer == peer => lease }

  private def jobBytes(leases: Vector[Lease[Int]]): Long = leases.map {
    case Lease(Work.Job(_, _), size) => size.toLong
    case Lease(Work.Body(_), _)      => 0L
  }.sum

  private def bodies(leases: Vector[Lease[Int]]): Int = leases.count(_.work match
    case Work.Body(_)   => true
    case Work.Job(_, _) => false)

  private def sums(peer: Int, model: Model): Usage =
    val leases = owned(peer, model)
    usageOf(jobBytes(leases), bodies(leases), leases.size)

  /** `reserveModel`, which calls nothing of the implementation's. */
  private def reserveModel(
      attempt: Key,
      lease: Lease[Int],
      model: Model
  ): Either[AdmissionError, Model] =
    val leases = owned(attempt.peer, model)
    val credit = 262144L
    val size = lease.bytes.toLong
    val isBody = bodies(Vector(lease)) == 1
    if model.contains(attempt) then Left(AdmissionError.DuplicateAttempt)
    else if leases.exists(_.work == lease.work) then Left(AdmissionError.SamePeerCopy)
    else if !isBody && size > credit then Left(AdmissionError.RequestExceedsCredit)
    else if leases.size >= 150 then Left(AdmissionError.RequestCountLimit)
    else if isBody && bodies(leases) >= 4 then Left(AdmissionError.BodyCountLimit)
    else if !isBody && jobBytes(leases) + size > credit then
      Left(AdmissionError.TransactionCreditLimit)
    else Right(model.updated(attempt, lease))
