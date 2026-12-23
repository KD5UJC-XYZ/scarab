// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.consensus.leios.fetch

import cats.data.State
import cats.syntax.all.*
import scala.collection.immutable.SortedMap
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.consensus.leios.{
  BytesSize,
  EbBounds,
  ElId,
  ElectionFocus,
  JobCommitment,
  LeiosJobPool,
  LeiosVotingHorizon,
  OfferedHalves,
  PeerOffer,
  StdGen
}
import xyz.kd5ujc.scarab.crypto.Blake2b
import xyz.kd5ujc.scarab.protocol.{EbHash, EbPoint, LeiosTxHash}
import xyz.kd5ujc.scarab.protocol.LeiosWord.Word64

import FetchRuntimeSuite.*

/** The decision over the scripts of [[FetchRuntimeSuite]], and what the suites of its cases build
  * their states from.
  */
object FetchDecisionFixture:
  type Outstanding = FetchOutstanding[Int]
  type Offers = Map[Int, Map[EbPoint, PeerOffer]]
  type Times = Map[Int, Map[EbPoint, MonotonicTime]]
  type Observations = Vector[FetchObservation[Int]]

  private val transactions = new FetchTransactions[Script, Reader, Int]:
    def atomically[A](transaction: FetchRuntime.Step[Reader, Int, A]): Script[A] =
      State(world =>
        val (notice, state, value) =
          transaction.run(env(world.admission, world.settings), world.state).value
        (
          world.copy(state = state, ready = world.ready || notice == RuntimeNotice.Notify),
          value
        )
      )
    def withRoundTrip[A](client: ClientRef[Int])(
        transaction: Option[RttObservation] => Tx[A]
    ): Script[A] = sampleOf(client).flatMap(rtt => need(transaction(rtt)))

  private val decision = FetchDecision[Reader, Int]

  val maxBound: EbBounds =
    EbBounds(BytesSize.wrap(0xffffffffL), BytesSize.wrap(0xffffffffL), Word64.fromUnsigned(-1L))

  /** A forecast that reaches every slot. */
  val everywhere: Word64 => Either[Unit, EbBounds] = _ => Right(maxBound)

  /** `assignRequestsObserved`. */
  def observed(
      now: MonotonicTime,
      offers: collection.Map[Int, collection.Map[EbPoint, PeerOffer]],
      out: Outstanding,
      times: FetchDecision.ClosureOfferTimes[Int] = Map.empty,
      forecast: Word64 => Either[Unit, EbBounds] = everywhere,
      horizon: Option[LeiosVotingHorizon] = None
  ): Script[(Outstanding, Observations)] =
    decision.assignRequests(transactions, now, forecast, horizon, times, offers, out)

  /** `assignRequests`: the reports left out. */
  def assign(
      now: MonotonicTime,
      offers: Offers,
      out: Outstanding,
      times: Times = Map.empty,
      forecast: Word64 => Either[Unit, EbBounds] = everywhere,
      horizon: Option[LeiosVotingHorizon] = None
  ): Script[Outstanding] = observed(now, offers, out, times, forecast, horizon).map(_._1)

  /** `modifyTVar (R.runtimeFacts rt) (expireHeads now out)`. */
  def expire(now: MonotonicTime, out: Outstanding): Script[Unit] =
    facts.map(expireHeads(now, out.stillNeeds)).flatMap(put)

  /** The leases live now. */
  val count: Script[Int] = facts.map(_.ledger.leases.size)
  def usage(peer: Int): Script[Usage] = facts.map(_.ledger.usage(peer))
  def ownersOf(work: Work[EbPoint]): Script[List[Key]] = facts.map(_.workOwners(work))

  def word(n: Long): Word64 = Word64.fromUnsigned(n)

  /** The one pool that announced everything, so an election is its slot. */
  val electee: Bytes = Bytes(Vector.fill(28)(0.toByte))
  def election(p: EbPoint): ElId = ElId(p.slot, electee)
  def eb(tag: Char): EbHash = EbHash.fromBytes(Bytes(Vector.fill(32)(tag.toByte)))
  def pointOf(slot: Long, tag: Char): EbPoint = EbPoint(word(slot), eb(tag))
  def movedTo(p: EbPoint, slot: Long): EbPoint = p.copy(slot = word(slot))

  /** `hashLeiosTx` of a transaction of these bytes. */
  def hashOf(content: Vector[Byte]): LeiosTxHash =
    LeiosTxHash.fromBytes(Blake2b.hash256.hash(Bytes(content)))
  def txHash(n: Int): LeiosTxHash = hashOf(Vector(n.toByte))

  /** An endorser block's references. Its hash here is that of the same hashes and sizes, in another
    * encoding: the decision reads it as a name only.
    */
  type References = Vector[(LeiosTxHash, BytesSize)]
  def nameOf(refs: References): EbHash = EbHash.fromBytes(JobCommitment.of(refs).bytes)
  def byOffset(refs: References): SortedMap[Int, (LeiosTxHash, BytesSize)] =
    SortedMap.from(refs.zipWithIndex.map(_.swap))

  val nothing: Outstanding = FetchOutstanding.empty[Int](StdGen.mk(0), word(0))

  def announced(p: EbPoint)(out: Outstanding): Outstanding =
    out.recordReferencedPoint(p, None).focusElectionIfUnfocused(election(p), p.hash)

  /** `addPoint`: the point in this progress, whatever it was in, and in its election's focus. */
  def addPoint(p: EbPoint, progress: EbProgress)(out: Outstanding): Outstanding =
    out
      .copy(ebState = out.ebState.updated(p, TrackedEb(None, progress)))
      .focusElection(election(p), ElectionFocus.Announced(p.hash))

  def poolAt(p: EbPoint, out: Outstanding): LeiosJobPool = out.ebState.get(p) match
    case Some(TrackedEb(_, EbProgress.BodyAcquired(jobs))) => jobs
    case other => munit.Assertions.fail(s"no body held at $p: $other")

  /** `jobMultiplicities`. */
  def multiplicities(p: EbPoint, out: Outstanding): Map[Int, Int] =
    poolAt(p, out).jobs.map((id, job) => id -> job.multiplicity).toMap

  /** `hasExactReverseIndex`. */
  def exactIndex(pool: LeiosJobPool): Boolean =
    val index = pool.jobs.toVector.groupMap((_, job) => job.multiplicity)(_._1)
    pool.byMultiplicity.toMap.map((n, ids) => n -> ids.toSortedSet.toVector) == index

  /** What is offered, by peer and point. */
  def offering(offers: ((Int, EbPoint), PeerOffer)*): Offers =
    offers.toVector.groupMap(_._1._1)(o => o._1._2 -> o._2).map((peer, os) => peer -> os.toMap)
  def closures(p: EbPoint, peers: Int*): Offers =
    offering(peers.map(peer => (peer, p) -> PeerOffer(Some(maxBound), OfferedHalves.Closure))*)
  def bodies(p: EbPoint, peers: Int*): Offers =
    offering(peers.map(peer => (peer, p) -> bodyOffer)*)
  val bodyOffer: PeerOffer = PeerOffer(Some(maxBound), OfferedHalves.Body(BytesSize.wrap(1000)))

  extension (offers: Offers)
    def and(others: Offers): Offers = others.foldLeft(offers) { case (all, (peer, more)) =>
      all.updated(peer, all.getOrElse(peer, Map.empty) ++ more)
    }

  /** A script with peers 0 to 3 connected, under this configuration (`withStateConfig`). */
  def connected[A](settings: FetchConfig)(script: Script[A]): A =
    (0 to 3).toList
      .traverse(open(_))
      .flatMap(_ => script)
      .runA(World.initial.copy(settings = settings))
      .value
