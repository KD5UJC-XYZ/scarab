// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.consensus.leios.fetch

import cats.syntax.all.*
import munit.ScalaCheckSuite
import org.scalacheck.{Gen, Prop}
import org.scalacheck.rng.Seed
import scala.collection.immutable.{SortedMap, SortedSet}
import xyz.kd5ujc.scarab.consensus.leios.{
  BytesSize,
  IsBigLedgerPeer,
  LeiosVotingHorizon,
  OfferedHalves,
  PeerOffer,
  StdGen
}
import xyz.kd5ujc.scarab.protocol.{EbPoint, LeiosTxHash}
import xyz.kd5ujc.scarab.protocol.LeiosWord.{Word32, Word64}

import FetchDecisionFixture.*
import FetchRuntime.given
import FetchRuntimeSuite.{at as _, *}
import FetchTimes.at

/** `Test/Consensus/Leios/LeiosFetch/Bookkeeping.hs` of ouroboros-consensus ee9649b0: scripts of
  * decisions, replies in each peer's order, disconnections and prunings against the decision and
  * the runtime's transitions. After every step the leases and the multiplicities are those of the
  * requests in flight, which the script counts for itself.
  */
class FetchBookkeepingSuite extends ScalaCheckSuite:
  private def size(n: Long): BytesSize = BytesSize.wrap(n)

  private val peers = Vector(0, 1, 2)
  private def sizeOf(peer: Int): IsBigLedgerPeer =
    if peer == 2 then IsBigLedgerPeer.BigLedgerPeer else IsBigLedgerPeer.NotBigLedgerPeer

  /** `propPoints`: each in its own slot, so each is its own election's. */
  private val points = "abcdef".toVector.zipWithIndex.map((tag, i) => pointOf(i + 1L, tag))

  /** `propEnv`: small enough that the budgets and the sizes bind. */
  private val settings: FetchConfig = FetchConfig
    .from(
      FetchConfig.MaxIngressBytes,
      FetchSettings(
        peerCredit = size(32768),
        bigLedgerPeerCredit = size(65536),
        jobTarget = size(1024),
        bodies = Word32.wrap(4),
        serviceRate = Word32.wrap(300000),
        jobTransactions = 4
      )
    )
    .fold(invalid => fail(invalid.message), identity)

  private type Misses = SortedMap[Int, (LeiosTxHash, BytesSize)]

  /** `Setup`, with the transactions each point lacks once its body is held. */
  private final case class Setup(seed: Int, offers: Offers, misses: Map[EbPoint, Misses])

  /** One step of the decision loop or of what settles its requests. */
  private enum Step:
    case Decide
    case BodyReply(index: Int)
    case TxsReply(index: Int)
    case Disconnect(index: Int)

    /** A request of a disconnected peer settles. */
    case LateReply(index: Int)
    case Prune(to: Word64)

  private final case class Exchange(key: Key, request: FetchRequest):
    def isBody: Boolean = request match
      case FetchRequest.Body(_, _, _)      => true
      case FetchRequest.Transactions(_, _) => false

  /** `Sim`: `late` were in flight when their peer disconnected, `settled` is what the last step
    * settled.
    */
  private final case class Sim(
      outstanding: Outstanding,
      offers: Offers,
      inFlight: SortedMap[Int, Vector[Exchange]],
      late: Vector[Exchange],
      settled: Option[Exchange]
  )

  private val genSetup: Gen[Setup] =
    val halves = Gen.frequency(
      1 -> Gen.choose(100L, 2000L).map(n => OfferedHalves.Body(size(n))),
      1 -> Gen.const(OfferedHalves.Closure),
      3 -> Gen.choose(100L, 2000L).map(n => OfferedHalves.BodyAndClosure(size(n)))
    )
    def each[A, B](as: Vector[A])(gen: Gen[B]): Gen[Map[A, B]] =
      Gen.listOfN(as.size, gen).map(as.zip(_).toMap)
    val offered = Gen
      .someOf(points)
      .flatMap(some => each(some.toVector)(halves.map(PeerOffer(None, _))))
    val misses = Gen
      .choose(1, 12)
      .flatMap(Gen.listOfN(_, Gen.choose(2000L, 20000L)))
      .map(sizes => byOffset(sizes.toVector.zipWithIndex.map((n, off) => txHash(off) -> size(n))))
    for
      seed <- Gen.choose(Int.MinValue, Int.MaxValue)
      offers <- each(peers)(offered)
      missing <- each(points)(misses)
    yield Setup(seed, offers, missing)

  /** `genStep`: a pruning never goes past the last two points. */
  private val genStep: Gen[Step] =
    val index = Gen.choose(0, Int.MaxValue)
    Gen.frequency(
      10 -> Gen.const(Step.Decide),
      8 -> index.map(Step.BodyReply(_)),
      8 -> index.map(Step.TxsReply(_)),
      1 -> index.map(Step.Disconnect(_)),
      1 -> index.map(Step.LateReply(_)),
      1 -> Gen.choose(0L, 5L).map(n => Step.Prune(word(n)))
    )
  private val genScript: Gen[(Setup, List[Step])] =
    genSetup.flatMap(setup => Gen.listOfN(100, genStep).map((setup, _)))

  private def initial(setup: Setup): Sim =
    val seeded = FetchOutstanding.empty[Int](StdGen.mk(setup.seed), word(0))
    Sim(
      points.foldLeft(seeded)((out, p) => announced(p)(out)),
      setup.offers,
      SortedMap.empty,
      Vector.empty,
      None
    )

  /** `pickIndex`: the element at this index, modulo the size, and the others. */
  private def pickIndex[A](i: Int, xs: Vector[A]): Option[(A, Vector[A])] =
    xs.lift(i % math.max(1, xs.size)).map(x => (x, xs.patch(i % xs.size, Nil, 1)))

  /** The client's queued requests, sent. */
  private def flush(client: ClientRef[Int], now: MonotonicTime): Script[Vector[Exchange]] =
    Vector
      .empty[Exchange]
      .tailRecM[Script, Vector[Exchange]](sent =>
        need(rt.takeRequest[Tx](client)).flatMap {
          case None => sent.asRight[Vector[Exchange]].pure[Script]
          case Some((key, request)) =>
            commit(client, key) >> need(rt.observeSend[Tx](client, now))
              .as((sent :+ Exchange(key, request)).asLeft[Vector[Exchange]])
        }
      )

  private def settle(setup: Setup, exchange: Exchange, sim: Sim): Sim =
    sim.copy(
      outstanding = exchange.request match
        case FetchRequest.Body(p, _, _) =>
          sim.outstanding.acquireEbBody(p, FetchOutstanding.jobPool(settings, setup.misses(p)))
        case request @ FetchRequest.Transactions(_, jobs) =>
          sim.outstanding.settleTxRequest(
            exchange.key.peer,
            request,
            jobs.toSortedMap.values
              .foldLeft(SortedSet.empty[Int])((all, job) => all ++ job.offsets.toSortedSet)
          )
      ,
      settled = Some(exchange)
    )

  private def simulate(setup: Setup, now: MonotonicTime)(before: Sim, step: Step): Script[Sim] =
    val sim = before.copy(settled = None)
    def reply(index: Int, body: Boolean): Script[Sim] =
      val heads = sim.inFlight.toVector.flatMap((peer, sent) =>
        sent.headOption.filter(_.isBody == body).map(head => (peer, head, sent.tail))
      )
      pickIndex(index, heads).fold(sim.pure[Script]) { case ((peer, head, rest), _) =>
        val client = ClientRef(peer, head.key.invocation)
        val work = RuntimeState.workOf(head.request)
        need(
          for
            _ <- rt.installReceiver[Tx](client, head.key)
            _ <- rt.completeWire[Tx](client, head.key, now)
            useful <- rt.claimUseful[Tx](head.key)
            _ <- rt.acceptReply[Tx](head.key, work).whenA(useful)
            _ <- rt.finishHandler[Tx](client, head.key, work, now)
            _ <- rt.settleReceipt[Tx](head.key, work)
          yield ()
        ).as(settle(setup, head, sim.copy(inFlight = sim.inFlight.updated(peer, rest))))
      }
    step match
      case Step.Decide =>
        for
          _ <- expire(now, sim.outstanding)
          updated <- assign(
            now,
            sim.offers,
            sim.outstanding,
            horizon = Some(LeiosVotingHorizon(word(0), word(10)))
          )
          sessions <- facts.map(_.sessions.toVector)
          sent <- sessions.traverse((peer, s) =>
            flush(ClientRef(peer, s.invocation), now).tupleLeft(peer)
          )
        yield sim.copy(
          outstanding = updated,
          inFlight = sent.foldLeft(sim.inFlight) { case (all, (peer, more)) =>
            all.updated(peer, all.getOrElse(peer, Vector.empty) ++ more)
          }
        )
      case Step.BodyReply(index) => reply(index, body = true)
      case Step.TxsReply(index)  => reply(index, body = false)
      case Step.Disconnect(index) =>
        pickIndex(index, sim.offers.keys.toVector.sorted).fold(sim.pure[Script])((peer, _) =>
          need(rt.closePeer[Tx](peer)).as(
            sim.copy(
              outstanding = sim.outstanding.removePeer(peer),
              offers = sim.offers - peer,
              inFlight = sim.inFlight - peer,
              late = sim.inFlight.getOrElse(peer, Vector.empty) ++ sim.late
            )
          )
        )
      case Step.LateReply(index) =>
        pickIndex(index, sim.late)
          .fold(sim)((exchange, rest) => settle(setup, exchange, sim.copy(late = rest)))
          .pure[Script]
      case Step.Prune(to) =>
        sim.copy(outstanding = sim.outstanding.prunedToImmTip(to)).pure[Script]

  /** `violations`: how the leases and the pools disagree with the requests in flight. */
  private def violations(sim: Sim, st: RuntimeState[Reader, Int]): Vector[String] =
    val out = sim.outstanding
    def check(ok: Boolean, what: => String): Vector[String] =
      if ok then Vector.empty else Vector(what)
    def jobsHeld(peer: Int): Map[EbPoint, Set[Int]] =
      out.requestedJobs
        .get(peer)
        .fold(Map.empty[EbPoint, Set[Int]])(_.toMap.map((p, ids) => p -> ids.toSortedSet.toSet))
    val ofPeers = peers.flatMap { peer =>
      val flying = sim.inFlight.getOrElse(peer, Vector.empty)
      val (ofBodies, ofJobs) = flying.partition(_.isBody)
      val expected = usageOf(
        ofJobs.map(e => RuntimeState.bytesOf(e.request).toLong).sum,
        ofBodies.size,
        flying.size
      )
      val used = st.ledger.usage(peer)
      val jobs = ofJobs
        .map(_.request)
        .collect { case FetchRequest.Transactions(p, js) => p -> js.keys.toSortedSet.toSet }
        .groupMapReduce(_._1)(_._2)(_ ++ _)
      check(used == expected, s"physical debt of $peer is $used, not $expected") ++
        check(
          used.transactionBytes.toLong <= settings.creditOf(sizeOf(peer)).toLong &&
            used.bodyRequests <= settings.bodies,
          s"credit overshoot at $peer"
        ) ++
        check(jobsHeld(peer) == jobs, s"logical jobs of $peer are ${jobsHeld(peer)}, not $jobs") ++
        check(
          flying.forall(e => st.ledger.leases.contains(e.key)),
          s"a request in flight from $peer has no lease"
        )
    }
    val ofPools = out.ebState.toVector.flatMap {
      case (p, TrackedEb(_, EbProgress.BodyAcquired(pool))) =>
        check(exactIndex(pool), s"$p has an inexact job reverse index") ++
          pool.jobs.toVector.flatMap { (id, job) =>
            val holders = peers.count(jobsHeld(_).get(p).exists(_.contains(id)))
            check(
              job.multiplicity == holders,
              s"$p's job $id counts ${job.multiplicity} for $holders"
            )
          }
      case (_, TrackedEb(_, EbProgress.NoBody | EbProgress.ReceivingFromForge(_))) => Vector.empty
    }
    ofPeers ++ ofPools

  /** What a script did: its first violations, with the step, and what it settled. */
  private final case class Outcome(
      failure: Option[(Int, Vector[String])],
      bodies: Int,
      transactions: Int,
      late: Int
  )

  private def run(setup: Setup, steps: List[Step]): Outcome =
    val script = steps.zipWithIndex.foldM((initial(setup), Outcome(None, 0, 0, 0))) {
      case ((sim, seen), (step, index)) =>
        for
          next <- simulate(setup, at(index))(sim, step)
          st <- facts
        yield
          val found = violations(next, st)
          val isLate = step match
            case Step.LateReply(_) => next.settled.isDefined
            case _                 => false
          (
            next,
            Outcome(
              seen.failure.orElse(Option.when(found.nonEmpty)(index -> found)),
              seen.bodies + next.settled.toList.count(_.isBody),
              seen.transactions + next.settled.toList.count(!_.isBody),
              seen.late + (if isLate then 1 else 0)
            )
          )
    }
    peers
      .traverse_(peer => need(rt.openClient[Tx](peer, sizeOf(peer), 0)))
      .flatMap(_ => script)
      .runA(World.initial.copy(settings = settings))
      .value
      ._2

  property("generated FIFO/receipt/disconnect/prune scripts preserve independent accounting") {
    Prop.forAllNoShrink(genScript)((setup, steps) =>
      run(setup, steps).failure.fold(Prop.passed)((index, found) =>
        Prop.falsified :| s"after step $index: ${found.mkString("; ")}"
      )
    )
  }

  test("the scripts settle bodies, transactions and late receipts as often as the reference asks") {
    // `cover 95`, `cover 80` and `cover 50`, over scripts of fixed seeds that must also account
    val outcomes = (0 until 200).toVector.map { seed =>
      val (setup, steps) = genScript.pureApply(Gen.Parameters.default, Seed(seed.toLong))
      run(setup, steps)
    }
    assertEquals(
      outcomes.zipWithIndex.flatMap((o, seed) => o.failure.tupleLeft(seed)),
      Vector.empty
    )
    def percent(settled: Outcome => Int): Int = outcomes.count(settled(_) > 0) * 100 / outcomes.size
    val (withBodies, withJobs, withLate) =
      (percent(_.bodies), percent(_.transactions), percent(_.late))
    assert(withBodies >= 95, s"body service in $withBodies%")
    assert(withJobs >= 80, s"TX service in $withJobs%")
    assert(withLate >= 50, s"late receipts in $withLate%")
  }
