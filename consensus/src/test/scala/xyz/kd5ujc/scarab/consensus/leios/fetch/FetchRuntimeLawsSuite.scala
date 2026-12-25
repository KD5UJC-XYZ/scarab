// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.consensus.leios.fetch

import munit.ScalaCheckSuite
import org.scalacheck.{Gen, Prop}
import xyz.kd5ujc.scarab.consensus.leios.{IsBigLedgerPeer, LeiosJobId}
import xyz.kd5ujc.scarab.protocol.EbPoint

import FetchRuntime.given
import FetchRuntimeSuite.{at, bodyRequest, bytes, env, jobRequest, point, Key, Reader, Tx}

/** What every sequence of transitions keeps: the credit in use is the sum of the live requests a
  * model counts from the commands and their answers alone, and every lease has its request and its
  * live session. Stale clients, repeated releases, closing and reopening, faults, refused requests,
  * local forges and local owners are all among the commands.
  */
class FetchRuntimeLawsSuite extends ScalaCheckSuite:
  import FetchRuntimeLawsSuite.*

  override def scalaCheckTestParameters =
    super.scalaCheckTestParameters.withMinSuccessfulTests(400)

  property("the credit in use is the sum of the live requests after any transitions") {
    Prop.forAllNoShrink(commandsGen)(commands => run(commands))
  }

  // #1968, an approved deviation: Scarab refuses no copy for its eligibility that the reference's
  // rule admits, and admits one the reference refuses only for a body, a candidate without a body
  // score, and live copies each blocked or held by a peer with one.
  property("a copy refused as ineligible is one the reference's rule refuses too, after any") {
    Prop.forAllNoShrink(commandsGen)(commands =>
      commands.zipWithIndex.foldLeft(Trace.initial) { case (trace, (command, step)) =>
        command match
          case Command.Enqueue(i, request, _) =>
            trace.clientAt(i).foreach(c => assertCopyRule(trace, c, request, s"step $step"))
          case _ => ()
        trace.step(command)
      }: Unit
    )
  }

  private def assertCopyRule(
      trace: Trace,
      client: ClientRef[Int],
      request: FetchRequest,
      clue: String
  ): Unit =
    val before = trace.state
    val now = at(trace.now)
    val work = RuntimeState.workOf(request)
    val reference = before.workEligible(work)
    rt.enqueueRequest[Tx](client, now, _ => None, request).run(env(trace.admission), before) match
      case Right((_, _, Left(AdmissionRejection.WorkIneligible))) =>
        assert(!reference, s"$clue: refused a copy the reference's rule admits")
      case Right((_, _, Right(_))) if !reference =>
        val standing = before.sessions.get(client.peer).map(_.bodyStanding(now))
        val body = work match
          case Work.Body(_)   => true
          case Work.Job(_, _) => false
        assert(body, s"$clue: widened for $work")
        assertEquals(standing, Some(BodyStanding.Clear), s"$clue: candidate standing")
        before
          .workOwners(work)
          .foreach(key =>
            assert(
              before.blocked(key.peer) ||
                before.sessions.get(key.peer).exists(_.bodyStanding(now) == BodyStanding.Charged),
              s"$clue: a copy beside $key, neither blocked nor charged"
            )
          )
      case _ => ()

  /** Runs the commands, checking after each; the failure names the step. */
  private def run(commands: List[Command]): Unit =
    commands.zipWithIndex.foldLeft(Trace.initial) { case (trace, (command, step)) =>
      val next = trace.step(command)
      assertConsistent(next, s"step $step: $command")
      next
    }: Unit

  private def assertConsistent(trace: Trace, clue: String): Unit =
    val st = trace.state
    val model = trace.model
    assertEquals(st.ledger.leases.keySet.toSet, model.leases.keySet, clue)
    (0 until Peers).foreach(peer =>
      assertEquals(st.ledger.usage(peer), model.usage(peer), s"$clue, peer $peer")
    )
    st.ledger.leases.keys.foreach(key =>
      assert(st.attempts.contains(key), s"$clue: lease without its request $key")
      assert(
        st.sessions.get(key.peer).exists(_.invocation == key.invocation),
        s"$clue: lease of a gone session $key"
      )
    )

object FetchRuntimeLawsSuite:
  val Peers = 3
  private val rt = FetchRuntime[Reader, Int]

  /** What a command may do; indices pick among the clients and requests seen so far, and a
    * request's callback without one is its own client's.
    */
  enum Command derives CanEqual:
    case Open(peer: Int)
    case ClosePeer(peer: Int)
    case CloseClient(client: Int)

    /** The lease an admission takes, written from what the request was made of. */
    case Enqueue(client: Int, request: FetchRequest, lease: Lease[EbPoint])
    case Take(client: Int)
    case Commit(client: Option[Int], key: Int)
    case ObserveSend(client: Int)
    case Install(client: Option[Int], key: Int)
    case CompleteWire(client: Option[Int], key: Int)
    case Finish(client: Option[Int], key: Int)
    case Release(key: Int)
    case Accept(key: Int)
    case Discard(key: Int)
    case Claim(key: Int)
    case Clear(key: Int)
    case Settle(key: Int)
    case Expire
    case Toggle
    case Forge(slot: Long)
    case Unforge(slot: Long)
    case Transfer(key: Int)
    case SettleLocal(slot: Long, token: Int)
    case Publish(client: Int, input: InputPublication)

  /** The leases the commands and their answers imply, and which requests were committed. */
  final case class Model(
      sessions: Map[Int, Invocation],
      leases: Map[Key, Lease[EbPoint]],
      committed: Set[Key]
  ):
    def usage(peer: Int): Usage =
      val own = leases.filter((key, _) => key.peer == peer).values.toList
      val transactions = own.collect { case Lease(Work.Job(_, _), bytes) => bytes.toLong }.sum
      val bodies = own.count(_.work match
        case Work.Body(_) => true
        case _            => false)
      FetchRuntimeSuite.usageOf(transactions, bodies, own.size)

    def released(key: Key): Model = copy(leases = leases - key)

    def closed(peer: Int): Model =
      copy(sessions = sessions - peer, leases = leases.filterNot((key, _) => key.peer == peer))

    def live(client: ClientRef[Int]): Boolean =
      sessions.get(client.peer).contains(client.invocation)

  final case class Trace(
      state: RuntimeState[Reader, Int],
      admission: Admission,
      model: Model,
      clients: Vector[ClientRef[Int]],
      keys: Vector[Key],
      tokens: Vector[LocalToken],
      now: Long
  ):
    private def client(i: Int): Option[ClientRef[Int]] = recent(clients, i)

    /** The client an `Enqueue` of this index runs on. */
    def clientAt(i: Int): Option[ClientRef[Int]] = client(i)

    private def clientOf(i: Option[Int], k: Key): ClientRef[Int] =
      i.flatMap(client).getOrElse(ClientRef(k.peer, k.invocation))
    private def key(i: Int): Option[Key] = recent(keys, i)

    /** The `i`th from the last, wrapping: a small index picks a recent one. */
    private def recent[A](seen: Vector[A], i: Int): Option[A] =
      Option.when(seen.nonEmpty)(seen(seen.size - 1 - i % seen.size))

    /** One transition; a fault must leave the state as it was. */
    private def run[A](tx: Tx[A]): (Trace, Option[A]) =
      tx.run(env(admission), state) match
        case Left(_)                  => (this, None)
        case Right((_, after, value)) => (copy(state = after), Some(value))

    def step(command: Command): Trace =
      val later = copy(now = now + 700)
      import Command.*
      command match
        case Open(peer) =>
          val (next, opened) =
            later.run(rt.openClient[Tx](peer, IsBigLedgerPeer.NotBigLedgerPeer, 0))
          opened.fold(next)(c =>
            next.copy(
              clients = next.clients :+ c,
              model = next.model.copy(sessions = next.model.sessions.updated(peer, c.invocation))
            )
          )
        case ClosePeer(peer) =>
          val (next, _) = later.run(rt.closePeer[Tx](peer))
          next.copy(model = next.model.closed(peer))
        case CloseClient(i) =>
          client(i).fold(later)(c =>
            val (next, _) = later.run(rt.closeClient[Tx](c))
            if model.live(c) then next.copy(model = next.model.closed(c.peer)) else next
          )
        case Enqueue(i, request, lease) =>
          client(i).fold(later)(c =>
            val (next, result) = later.run(rt.enqueueRequest[Tx](c, at(now), _ => None, request))
            result
              .flatMap(_.toOption)
              .fold(next)(k =>
                next.copy(
                  keys = next.keys :+ k,
                  model = next.model.copy(leases = next.model.leases.updated(k, lease))
                )
              )
          )
        case Take(i) => client(i).fold(later)(c => later.run(rt.takeRequest[Tx](c))._1)
        case ObserveSend(i) =>
          client(i).fold(later)(c => later.run(rt.observeSend[Tx](c, at(now)))._1)
        case Commit(i, j) =>
          key(j).fold(later)(k =>
            val c = clientOf(i, k)
            val (next, committed) = later.run(rt.commitRequest[Tx](c, k))
            if committed.contains(true) then
              next.copy(model = next.model.copy(committed = next.model.committed + k))
            else next
          )
        case Install(i, j) =>
          key(j).fold(later)(k =>
            val c = clientOf(i, k)
            later.run(rt.installReceiver[Tx](c, k))._1
          )
        case CompleteWire(i, j) =>
          key(j).fold(later)(k =>
            val c = clientOf(i, k)
            later.run(rt.completeWire[Tx](c, k, at(now)))._1
          )
        case Finish(i, j) =>
          key(j).fold(later)(k =>
            val c = clientOf(i, k)
            val work = workOf(k)
            val (next, _) = later.run(rt.finishHandler[Tx](c, k, work, at(now)))
            next.copy(model = next.model.released(k))
          )
        case Release(j) =>
          key(j).fold(later)(k =>
            val (next, _) = later.run(rt.releaseAttempt[Tx](k))
            next.copy(model = next.model.released(k))
          )
        case Accept(j) =>
          key(j).fold(later)(k =>
            val (next, _) = later.run(rt.acceptReply[Tx](k, workOf(k)))
            next.copy(model = next.model.released(k))
          )
        case Discard(j) =>
          key(j).fold(later)(k =>
            val (next, _) = later.run(rt.discardAttempt[Tx](k))
            if model.committed.contains(k) then next else next.copy(model = next.model.released(k))
          )
        case Claim(j) => key(j).fold(later)(k => later.run(rt.claimUseful[Tx](k))._1)
        case Clear(j) =>
          key(j).fold(later)(k => later.run(rt.clearUnsubmitted[Tx](k, workOf(k)))._1)
        case Settle(j) => key(j).fold(later)(k => later.run(rt.settleReceipt[Tx](k, workOf(k)))._1)
        case Expire    => later.run(rt.expireHeads[Tx](at(now), _ => true))._1
        case Toggle =>
          later.copy(admission = admission match
            case Admission.Open    => Admission.Closing
            case Admission.Closing => Admission.Open)
        case Forge(slot)   => later.run(rt.claimLocalForge[Tx](point(slot)))._1
        case Unforge(slot) => later.run(rt.releaseLocalForge[Tx](point(slot)))._1
        case Transfer(j) =>
          key(j).fold(later)(k =>
            val (next, token) = later.run(rt.transferBodyClaim[Tx](k))
            token.flatten.fold(next)(t => next.copy(tokens = next.tokens :+ t))
          )
        case SettleLocal(slot, i) =>
          recent(tokens, i).fold(later)(t => later.run(rt.settleLocalBody[Tx](point(slot), t))._1)
        case Publish(i, input) =>
          client(i).fold(later)(c => later.run(rt.publishInput[Tx](c, input))._1)

    /** The work of an admitted request, from the request the model saw; a key not leased any more
      * names a body, as a late callback may.
      */
    private def workOf(k: Key): Work[EbPoint] =
      model.leases.get(k).map(_.work).getOrElse(Work.Body(point(0)))

  object Trace:
    val initial: Trace = Trace(
      RuntimeState.empty,
      Admission.Open,
      Model(Map.empty, Map.empty, Set.empty),
      Vector.empty,
      Vector.empty,
      Vector.empty,
      0
    )

  private val index = Gen.frequency(4 -> Gen.choose(0, 7), 1 -> Gen.choose(0, 1000))
  private val clientIndex = Gen.frequency(3 -> Gen.const(None), 1 -> index.map(Some(_)))

  /** A request, and the lease its admission takes: a body's offered size, or its one job's. */
  private val requestGen: Gen[(FetchRequest, Lease[EbPoint])] = Gen.oneOf(
    Gen.choose(0L, 5L).map(slot => (bodyRequest(slot), Lease(Work.Body(point(slot)), bytes(1000)))),
    for
      slot <- Gen.choose(0L, 2L)
      id <- Gen.choose(0, 3)
      size <- Gen.oneOf(0L, 1000L, 20000L, 131072L, 262144L, 262145L, 500001L)
    yield (
      jobRequest(point(slot), id, size),
      Lease(Work.Job(point(slot), LeiosJobId(id)), bytes(size))
    )
  )
  private val commandGen: Gen[Command] = Gen.frequency(
    3 -> Gen.choose(0, Peers - 1).map(Command.Open(_)),
    1 -> Gen.choose(0, Peers - 1).map(Command.ClosePeer(_)),
    1 -> index.map(Command.CloseClient(_)),
    8 -> Gen.zip(index, requestGen).map((i, made) => Command.Enqueue(i, made._1, made._2)),
    2 -> index.map(Command.Take(_)),
    4 -> Gen.zip(clientIndex, index).map(Command.Commit(_, _)),
    3 -> index.map(Command.ObserveSend(_)),
    1 -> Gen.zip(clientIndex, index).map(Command.Install(_, _)),
    2 -> Gen.zip(clientIndex, index).map(Command.CompleteWire(_, _)),
    3 -> Gen.zip(clientIndex, index).map(Command.Finish(_, _)),
    2 -> index.map(Command.Release(_)),
    2 -> index.map(Command.Accept(_)),
    2 -> index.map(Command.Discard(_)),
    2 -> index.map(Command.Claim(_)),
    1 -> index.map(Command.Clear(_)),
    1 -> index.map(Command.Settle(_)),
    2 -> Gen.const(Command.Expire),
    1 -> Gen.const(Command.Toggle),
    1 -> Gen.choose(0L, 5L).map(Command.Forge(_)),
    1 -> Gen.choose(0L, 5L).map(Command.Unforge(_)),
    1 -> index.map(Command.Transfer(_)),
    1 -> Gen.zip(Gen.choose(0L, 5L), index).map(Command.SettleLocal(_, _)),
    1 -> Gen.zip(index, Gen.oneOf(InputPublication.values.toList)).map(Command.Publish(_, _))
  )
  val commandsGen: Gen[List[Command]] =
    Gen.choose(0, 120).flatMap(Gen.listOfN(_, commandGen))
