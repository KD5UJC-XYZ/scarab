// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.consensus.leios.peerbudget

import cats.data.NonEmptySet
import munit.ScalaCheckSuite
import org.scalacheck.{Gen, Prop}
import scala.collection.immutable.{SortedMap, SortedSet}
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.consensus.leios.{
  BytesSize,
  EbBounds,
  ElId,
  IsBigLedgerPeer,
  LeiosJobPool,
  OfferedHalves,
  PeerOffer,
  StdGen
}
import xyz.kd5ujc.scarab.consensus.leios.LeiosOrders.given
import xyz.kd5ujc.scarab.consensus.leios.fetch.{FetchRequest, LeiosVotingHorizon}
import xyz.kd5ujc.scarab.protocol.{EbHash, EbPoint, LeiosTxHash}
import xyz.kd5ujc.scarab.protocol.LeiosWord.Word64

/** `prop_bookkeeping` of
  * `ouroboros-consensus-diffusion/test/consensus-test/Test/Consensus/Leios/LeiosFetch/Decision.hs`
  * of ouroboros-consensus ea09ca5b: decide, and settle what was decided, in any order; after every
  * step, the outstanding state's accounting of each peer's requests agrees with the requests
  * actually in flight.
  */
class BudgetBookkeepingSuite extends ScalaCheckSuite:
  private type Pid = Int

  private def slot(n: Long): Word64 = Word64.fromUnsigned(n)
  private def size(n: Long): BytesSize = BytesSize.wrap(n)

  /** `propEnv`: small enough that the per-peer budgets and the job and request sizes bind. */
  private val limits = FetchLimits.default.copy(
    maxRequestedPerPeer = size(3000),
    maxRequestedPerBigLedgerPeer = size(6000),
    maxRequest = size(1000),
    maxJob = size(500),
    maxJobTxCount = 4
  )

  private val peers: Vector[Pid] = Vector(0, 1, 2)
  private val bigLedgerPeers: Map[Pid, IsBigLedgerPeer] = Map(2 -> IsBigLedgerPeer.BigLedgerPeer)

  /** `propPoints`: each in its own slot, so each is its own election's. */
  private val points: Vector[EbPoint] = "abcdef".zipWithIndex.toVector.map((c, i) =>
    EbPoint(slot(i + 1L), EbHash.fromBytes(Bytes(Vector.fill(32)(c.toByte))))
  )

  private type Misses = SortedMap[Int, (LeiosTxHash, BytesSize)]

  private final case class Setup(
      seed: Long,
      offers: SortedMap[Pid, SortedMap[EbPoint, PeerOffer]],
      misses: Map[EbPoint, Misses]
  )

  /** One step of the decision loop or of what settles its requests. */
  private enum Step:
    case Decide
    case BodyReply(i: Int)
    case TxsReply(i: Int)
    case Disconnect(i: Int)
    case LateReply(i: Int)
    case Prune(to: Word64)

  private final case class Sim(
      outstanding: BudgetOutstanding[Pid],
      offers: SortedMap[Pid, SortedMap[EbPoint, PeerOffer]],
      inFlight: SortedMap[Pid, Vector[FetchRequest]],
      late: Vector[(Pid, FetchRequest)],
      settled: Vector[FetchRequest]
  )

  private val genSetup: Gen[Setup] =
    val halves = Gen.choose(100L, 2000L).flatMap { n =>
      Gen.frequency(
        1 -> Gen.const(OfferedHalves.Body(size(n))),
        1 -> Gen.const(OfferedHalves.Closure),
        3 -> Gen.const(OfferedHalves.BodyAndClosure(size(n)))
      )
    }
    val offers = Gen
      .someOf(points)
      .flatMap(ps =>
        Gen.sequence[Vector[(EbPoint, PeerOffer)], (EbPoint, PeerOffer)](
          ps.map(p => halves.map(h => p -> PeerOffer(None, h)))
        )
      )
    val misses = Gen.choose(1, 12).flatMap(Gen.listOfN(_, Gen.choose(50L, 400L))).map { sizes =>
      SortedMap.from(
        sizes.zipWithIndex.map((n, off) =>
          off -> (LeiosTxHash.fromBytes(Bytes(Vector.fill(32)(off.toByte))), size(n))
        )
      )
    }
    for
      seed <- Gen.long
      offered <- Gen.listOfN(peers.size, offers)
      missed <- Gen.listOfN(points.size, misses)
    yield Setup(
      seed,
      SortedMap.from(peers.zip(offered.map(o => SortedMap.from(o)))),
      points.zip(missed).toMap
    )

  /** `genStep`: a prune never goes past the last two points. */
  private val genStep: Gen[Step] =
    val index = Gen.choose(0, Int.MaxValue)
    Gen.frequency(
      10 -> Gen.const(Step.Decide),
      8 -> index.map(Step.BodyReply(_)),
      8 -> index.map(Step.TxsReply(_)),
      1 -> index.map(Step.Disconnect(_)),
      1 -> index.map(Step.LateReply(_)),
      1 -> Gen.choose(0L, 5L).map(n => Step.Prune(slot(n)))
    )

  private def initial(setup: Setup): Sim =
    val electee = Bytes(Vector.fill[Byte](28)(0))
    Sim(
      points.foldLeft(BudgetOutstanding.empty[Pid](StdGen.mk(setup.seed), slot(0)))((o, p) =>
        o.recordReferencedPoint(p, None).focusElectionIfUnfocused(ElId(p.slot, electee), p.hash)
      ),
      setup.offers,
      SortedMap.empty,
      Vector.empty,
      Vector.empty
    )

  private def isBody(request: FetchRequest): Boolean = request match
    case FetchRequest.Body(_, _, _)      => true
    case FetchRequest.Transactions(_, _) => false

  /** `requestBytes`: the bytes a request was charged to its peer's budget. */
  private def requestBytes(request: FetchRequest): BytesSize = request match
    case FetchRequest.Body(_, offered, _) => offered
    case FetchRequest.Transactions(_, jobs) =>
      jobs.toSortedMap.values.foldLeft(BytesSize.zero)(_ + _.bytes)

  /** `pickIndex`: the element at this index, modulo the size, and the others. */
  private def pickIndex[A](i: Int, xs: Vector[A]): Option[(A, Vector[A])] =
    xs.lift(i % math.max(1, xs.size)).map(x => (x, xs.patch(i % xs.size, Nil, 1)))

  private def simulate(setup: Setup)(before: Sim, step: Step): Sim =
    val sim = before.copy(settled = Vector.empty)

    // as the reply handlers do: refund on arrival, then record what the write settled
    def settle(peer: Pid, request: FetchRequest, s: Sim): Sim =
      val outstanding = request match
        case FetchRequest.Body(p, offered, _) =>
          BudgetDecision
            .refundEbRequest(peer, p, offered, s.outstanding)
            .acquireEbBody(
              p,
              LeiosJobPool.of(
                limits.maxJob,
                limits.maxJobTxCount,
                setup.misses.getOrElse(p, SortedMap.empty)
              )
            )
        case r: FetchRequest.Transactions =>
          BudgetDecision.completeTxRequest(
            peer,
            r,
            BudgetDecision.refundTxRequest(peer, requestBytes(r), s.outstanding)
          )
      s.copy(outstanding = outstanding, settled = s.settled :+ request)

    def reply(i: Int, isKind: FetchRequest => Boolean): Sim =
      val candidates = sim.inFlight.toVector.flatMap((peer, reqs) =>
        reqs.zipWithIndex.collect { case (r, k) if isKind(r) => (peer, r, k) }
      )
      pickIndex(i, candidates).fold(sim) { case ((peer, r, k), _) =>
        settle(
          peer,
          r,
          sim.copy(inFlight = sim.inFlight.updatedWith(peer)(_.map(_.patch(k, Nil, 1))))
        )
      }

    step match
      case Step.Decide =>
        val d = BudgetDecision.iteration[Pid, Unit](
          limits,
          _ =>
            Right(
              EbBounds(
                size(0xffffffffL),
                size(0xffffffffL),
                Word64.fromUnsigned(-1L)
              )
            ),
          Some(LeiosVotingHorizon(slot(0), slot(10))),
          sim.offers,
          bigLedgerPeers,
          sim.outstanding
        )
        sim.copy(
          outstanding = d.outstanding,
          inFlight = d.requests.foldLeft(sim.inFlight) { case (m, (peer, reqs)) =>
            m.updated(peer, m.getOrElse(peer, Vector.empty) ++ reqs.toVector)
          },
          offers = sim.offers.map((peer, offers) =>
            peer -> d.prunes.get(peer).fold(offers)(p => OfferPrune.prune(p.toSortedMap, offers))
          )
        )
      case Step.BodyReply(i) => reply(i, isBody)
      case Step.TxsReply(i)  => reply(i, !isBody(_))
      case Step.Disconnect(i) =>
        pickIndex(i, sim.offers.keys.toVector).fold(sim) { (peer, _) =>
          sim.copy(
            outstanding = BudgetDecision.removePeer(peer, sim.outstanding),
            offers = sim.offers - peer,
            inFlight = sim.inFlight - peer,
            late = sim.inFlight.getOrElse(peer, Vector.empty).map(peer -> _) ++ sim.late
          )
        }
      case Step.LateReply(i) =>
        pickIndex(i, sim.late).fold(sim) { case ((peer, r), rest) =>
          settle(peer, r, sim.copy(late = rest))
        }
      case Step.Prune(to) => sim.copy(outstanding = sim.outstanding.prunedToImmTip(to))

  /** `violations`: how the outstanding state disagrees with the requests in flight. */
  private def violations(sim: Sim): Vector[String] =
    val o = sim.outstanding
    def jobsHeld(peer: Pid): SortedMap[EbPoint, NonEmptySet[Int]] =
      o.requestedJobsPerPeer.getOrElse(peer, SortedMap.empty[EbPoint, NonEmptySet[Int]])
    def check(ok: Boolean, what: => String): Vector[String] =
      if ok then Vector.empty else Vector(what)
    val ofPeers = peers.flatMap { peer =>
      val flying = sim.inFlight.getOrElse(peer, Vector.empty)
      val charged = o.requestedBytesSizePerPeer.getOrElse(peer, BytesSize.zero)
      val owed = flying.foldLeft(BytesSize.zero)((n, r) => n + requestBytes(r))
      val isBig = bigLedgerPeers.getOrElse(peer, IsBigLedgerPeer.NotBigLedgerPeer)
      val bodies = flying.collect { case FetchRequest.Body(p, _, _) => p }.toSet
      val tracked = o.requestedEbsPerPeer.get(peer).fold(Set.empty[EbPoint])(_.toSortedSet.toSet)
      val jobs = flying
        .collect { case FetchRequest.Transactions(p, js) => (p, js.keys) }
        .groupMapReduce(_._1)(_._2)(_ | _)
      check(charged == owed, s"peer $peer is charged ${charged.toLong} for ${owed.toLong}") ++
        check(
          BudgetDecision.peerBudget(limits, isBig, o, peer) >= 0,
          s"peer $peer is charged past its cap"
        ) ++
        check(tracked == bodies, s"peer $peer is tracked with $tracked for $bodies in flight") ++
        check(jobsHeld(peer).toMap == jobs, s"peer $peer's jobs ${jobsHeld(peer)} for $jobs")
    }
    val inverse = o.requestedEbsPerPeer.toVector
      .flatMap((peer, ps) => ps.toSortedSet.toVector.map(_ -> NonEmptySet.one(peer)))
      .groupMapReduce(_._1)(_._2)(_ | _)
    val ofPools = o.ebState.toVector.flatMap {
      case (_, EbState(_, EbFetchState.NoBody)) => Vector.empty
      case (p, EbState(_, EbFetchState.BodyAcquired(pool))) =>
        val index = pool.jobs.toVector
          .map((id, st) => st.multiplicity -> SortedSet(id))
          .groupMapReduce(_._1)(_._2)(_ ++ _)
        check(
          pool.byMultiplicity.view.mapValues(_.toSortedSet).toMap == index,
          s"$p's job pool has an inexact reverse index"
        ) ++ pool.jobs.toVector.flatMap { (id, st) =>
          val n = peers.count(jobsHeld(_).get(p).exists(_.contains(id)))
          check(st.multiplicity == n, s"$p's job $id counts ${st.multiplicity} for $n in flight")
        }
    }
    check(o.requestedEbPeers.toMap == inverse, "requestedEbPeers is not the inverse") ++
      ofPeers ++ ofPools

  property("every peer's accounting agrees with its requests in flight, whatever settles when") {
    Prop.forAllNoShrink(genSetup, Gen.listOfN(100, genStep)) { (setup, steps) =>
      val sims = steps.scanLeft(initial(setup))(simulate(setup))
      val settled = sims.flatMap(_.settled)
      val found = sims.zipWithIndex.collectFirst {
        case (sim, n) if violations(sim).nonEmpty => (n, violations(sim))
      }
      Prop.collect(
        (settled.exists(isBody), settled.exists(!isBody(_)))
      )(
        found.fold(Prop.passed)((n, vs) =>
          Prop.falsified :| s"after $n steps: ${vs.mkString("; ")}"
        )
      )
    }
  }

  test("the property's steps settle both kinds of request") {
    // the property is empty if nothing is ever settled: these steps settle both kinds
    val p = points(0)
    val hash = LeiosTxHash.fromBytes(Bytes(Vector.fill(32)(0.toByte)))
    val both = SortedMap(p -> PeerOffer(None, OfferedHalves.BodyAndClosure(size(100))))
    val setup = Setup(0L, SortedMap(0 -> both), Map(p -> SortedMap(0 -> (hash, size(50)))))
    val steps = Vector(Step.Decide, Step.BodyReply(0), Step.Decide, Step.TxsReply(0))
    val sims = steps.scanLeft(initial(setup))(simulate(setup))
    assertEquals(sims.flatMap(_.settled).map(isBody), Vector(true, false))
    assertEquals(sims.flatMap(violations), Vector.empty)
  }
