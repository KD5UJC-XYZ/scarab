// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.protocol

import munit.ScalaCheckSuite
import org.scalacheck.{Gen, Prop}
import org.scalacheck.Prop.forAll
import org.scalacheck.rng.Seed
import xyz.kd5ujc.scarab.codec.Bytes

import TxSubmission2Fixtures.given
import ChainSync.{DecodeResult, Role}
import TxSubmission2.{Message, State}

/** The side that offers transactions ([[TxSubmissionPolicy.acknowledge]] and
  * [[TxSubmissionPolicy.bodies]]) against a transcription of the reference's, made here apart from
  * the code under test: `recvMsgRequestTxIds` and `recvMsgRequestTxs` of `txSubmissionOutbound`
  * (`ouroboros-network/lib/Ouroboros/Network/TxSubmission/Outbound.hs:106-209`, ouroboros-network
  * 4646039f, which cardano-node 11.2.1 links; the same at 2fb69829 and 2f1c154f; and `:131-273` at
  * 7732e7ec, the w49 build's, under `TxOutboundV_1` and `TxOutboundV_2`), and the body check of
  * c45735a5 (`:171-193`), which cardano-node 11.1.3 links. Over generated sequences of requests,
  * each accepted or refused for the same reason, with two named exceptions, both approved
  * deviations of ADR 0008: a body asked for again under the same advertisement
  * ([[TxSubmissionPolicy.Violation.AlreadyRequested]], amendment of 2026-11-14, requests for
  * transaction bodies) and, against c45735a5 alone, an id named twice in one request (D1).
  */
class TxSubmissionOutboundReferenceSuite extends ScalaCheckSuite:
  import TxSubmissionPolicy.{Advertised, Violation}

  /** `TxSubmissionProtocolError` (`Outbound.hs:46-55` at ouroboros-network 4646039f). */
  private enum Refusal derives CanEqual:
    case AckedTooManyTxids
    case RequestedNothing
    case RequestedTooManyTxids(reqNo: Int, unackedNo: Int, maxUnacked: Int)
    case RequestBlocking
    case RequestNonBlocking
    case RequestedUnavailableTx
    case DuplicateTxIds(txid: Bytes)

  /** The reference's side that offers transactions, its state the ids of `unackedSeq`, oldest
    * first.
    */
  private object Reference:
    val maxUnacked = 10

    /** `recvMsgRequestTxIds` (`Outbound.hs:131-228` at 7732e7ec; `:106-172` at 4646039f, which has
      * `TxOutboundV_1` 's rule alone): the ids left unacknowledged, and how many the reply takes.
      */
    def requestTxIds(
        unackedSeq: Vector[Bytes],
        blocking: Boolean,
        ackNo: Int,
        reqNo0: Int,
        version: TxSubmissionPolicy.OutboundVersion
    ): Either[Refusal, (Vector[Bytes], Int)] =
      val unackedNo = unackedSeq.size
      if ackNo > unackedNo then Left(Refusal.AckedTooManyTxids)
      else
        val reqNo = version match
          case TxSubmissionPolicy.OutboundVersion.V1 => reqNo0
          case TxSubmissionPolicy.OutboundVersion.V2 => reqNo0.min(maxUnacked - (unackedNo - ackNo))
        if unackedNo - ackNo + reqNo > maxUnacked then
          Left(Refusal.RequestedTooManyTxids(reqNo, unackedNo, maxUnacked))
        else
          val unackedSeq1 = unackedSeq.drop(ackNo)
          if blocking then
            if reqNo0 == 0 then Left(Refusal.RequestedNothing)
            else if unackedSeq1.nonEmpty then Left(Refusal.RequestBlocking)
            else if reqNo == 0 then
              Left(Refusal.RequestedTooManyTxids(reqNo0, unackedNo, maxUnacked))
            else Right((unackedSeq1, reqNo))
          else if reqNo0 == 0 && ackNo == 0 then Left(Refusal.RequestedNothing)
          else if unackedSeq1.isEmpty then Left(Refusal.RequestNonBlocking)
          else Right((unackedSeq1, reqNo))

    /** `recvMsgRequestTxs` (`Outbound.hs:179-209` at 4646039f): `foldr lookupTxIds`, from the last
      * id to the first, the first failure from the end the refusal.
      */
    def requestTxs(unackedSeq: Vector[Bytes], txids: List[Bytes]): Option[Refusal] =
      txids
        .foldRight[Either[Refusal, Set[Bytes]]](Right(Set.empty)) {
          case (_, failed @ Left(_)) => failed
          case (txid, Right(seen)) =>
            val seen1 = seen + txid
            if seen1.size == seen.size then Left(Refusal.DuplicateTxIds(txid))
            else if !unackedSeq.contains(txid) then Left(Refusal.RequestedUnavailableTx)
            else Right(seen1)
        }
        .left
        .toOption

    /** `recvMsgRequestTxs` at f4bf3dd0, which cardano-node 11.2.4 links (`Outbound.hs:196-250`,
      * `requestedIdxs`), and the same at b658ab88, the rc-2026w51 build's (`:249-308`): the
      * window's entries `(txid, idx)`, the indices of those asked for (`requestedIdxs`), and
      * `foldr lookupTxIds` taking each id's first entry not yet asked for; the indices asked for
      * after the request.
      */
    def requestTxsEntries(
        unackedSeq: Vector[(Bytes, Int)],
        requestedIdxs: Set[Int],
        txids: List[Bytes]
    ): Either[Refusal, Set[Int]] =
      txids
        .foldRight[Either[Refusal, (List[Int], Set[Bytes])]](Right((Nil, Set.empty))) {
          case (_, failed @ Left(_)) => failed
          case (txid, Right((idxs, seen))) =>
            val r = unackedSeq.find((t, i) => t == txid && !requestedIdxs(i))
            if seen(txid) then Left(Refusal.DuplicateTxIds(txid))
            else
              r match
                case Some((_, idx))                          => Right((idx :: idxs, seen + txid))
                case None if unackedSeq.exists(_._1 == txid) => Left(Refusal.DuplicateTxIds(txid))
                case None                                    => Left(Refusal.RequestedUnavailableTx)
        }
        .map((idxs, _) => requestedIdxs ++ idxs)

    /** The body check of c45735a5 (`Outbound.hs:171-193`): any id outside the window, whatever its
      * place; a duplicate is served twice.
      */
    def requestTxsLinked(unackedSeq: Vector[Bytes], txids: List[Bytes]): Option[Refusal] =
      Option.when(txids.exists(!unackedSeq.contains(_)))(Refusal.RequestedUnavailableTx)

  /** The approved rule over the reference's check: an advertisement asked for is marked, and an id
    * whose advertisements are all marked is refused where the reference would look it up.
    */
  private def approved(
      marks: Vector[(Bytes, Boolean)],
      txids: List[Bytes]
  ): Either[Violation, Vector[(Bytes, Boolean)]] =
    // the reference's verdict on the whole request first; the approved rule only on one it accepts
    txids
      .foldRight[Either[Violation, Set[Bytes]]](Right(Set.empty)) {
        case (_, failed @ Left(_)) => failed
        case (txid, Right(seen)) =>
          if seen(txid) then Left(Violation.DuplicateTxIds(txid))
          else if !marks.exists(_._1 == txid) then Left(Violation.RequestedUnavailableTx)
          else Right(seen + txid)
      }
      .flatMap(_ =>
        txids.foldRight[Either[Violation, Vector[(Bytes, Boolean)]]](Right(marks)) {
          case (_, failed @ Left(_)) => failed
          case (txid, Right(window)) =>
            window.indexWhere((t, asked) => t == txid && !asked) match
              case -1 => Left(Violation.AlreadyRequested(txid))
              case at => Right(window.updated(at, (txid, true)))
        }
      )

  /** The reference's constructor of a refusal of Scarab's, where it has one. */
  private def asReference(violation: Violation): Option[Refusal] = violation match
    case Violation.AckedTooManyTxids              => Some(Refusal.AckedTooManyTxids)
    case Violation.RequestedNothing               => Some(Refusal.RequestedNothing)
    case Violation.RequestedTooManyTxids(r, n, m) => Some(Refusal.RequestedTooManyTxids(r, n, m))
    case Violation.RequestBlocking                => Some(Refusal.RequestBlocking)
    case Violation.RequestNonBlocking             => Some(Refusal.RequestNonBlocking)
    case Violation.RequestedUnavailableTx         => Some(Refusal.RequestedUnavailableTx)
    case Violation.DuplicateTxIds(id)             => Some(Refusal.DuplicateTxIds(id))
    case Violation.AlreadyRequested(_) | Violation.Counts(_, _) | Violation.ExcessOffers(_, _) |
        Violation.DuplicateOffer =>
      None

  private def id(n: Int): Bytes = Bytes(Vector.fill(31)(0.toByte) :+ n.toByte)

  /** A request of the peer. The ids a reply offers come from a small alphabet, so that a
    * transaction is offered again (a mempool that took it back); a request for bodies names ids of
    * the window, ids never offered, and the same id twice.
    */
  private enum Step:
    case Ids(
        blocking: Boolean,
        ack: Int,
        request: Int,
        offered: List[Int],
        version: TxSubmissionPolicy.OutboundVersion
    )
    case Txs(picks: List[Either[Int, Int]])

  // mostly the requests of an honest peer, so that sequences go on, and the counts of a hostile one
  private val acknowledged: Gen[Int] =
    Gen.frequency(
      6 -> Gen.const(0),
      4 -> Gen.choose(1, 4),
      2 -> Gen.choose(0, 12),
      1 -> Gen.const(65535)
    )
  private val requested: Gen[Int] =
    Gen.frequency(
      6 -> Gen.choose(1, 4),
      2 -> Gen.const(0),
      2 -> Gen.choose(0, 12),
      1 -> Gen.const(65535)
    )
  private val step: Gen[Step] = Gen.frequency(
    3 -> (for
      blocking <- Gen.oneOf(true, false)
      ack <- acknowledged
      request <- requested
      offered <- Gen.listOfN(12, Gen.choose(0, 5))
      version <- Gen.oneOf(TxSubmissionPolicy.OutboundVersion.values.toSeq)
    yield Step.Ids(blocking, ack, request, offered, version)),
    2 -> Gen
      .choose(0, 6)
      .flatMap(
        Gen.listOfN(
          _,
          Gen.frequency(
            12 -> Gen.choose(0, 3).map(Left(_)),
            2 -> Gen.choose(4, 9).map(Left(_)),
            1 -> Gen.const(Right(9))
          )
        )
      )
      .map(Step.Txs(_))
  )

  /** What one sequence came to: each step's reference verdict, the reason Scarab gave, and whether
    * every check held.
    */
  private final case class Run(
      reasons: Vector[Option[Refusal]],
      approvedOnly: Int,
      linkedOnly: Int,
      held: Boolean,
      failures: Vector[String]
  )

  private final case class Window(
      reference: Vector[Bytes],
      scarab: Vector[Advertised[Bytes]],
      marks: Vector[(Bytes, Boolean)]
  )

  /** The steps until the first refusal, which ends the connection on both sides. */
  private def run(steps: List[Step]): Run =
    @scala.annotation.tailrec
    def go(rest: List[Step], window: Window, acc: Run): Run = rest match
      case Nil => acc
      case Step.Ids(blocking, ack, request, alphabet, version) :: tail =>
        val reference = Reference.requestTxIds(window.reference, blocking, ack, request, version)
        val scarab = TxSubmissionPolicy.acknowledge(window.scarab, blocking, ack, request, version)
        val answered =
          scarab.toOption.map(r => TxSubmissionPolicy.answered(version, r.size, request))
        val same = reference.left.toOption == scarab.left.toOption.flatMap(asReference) &&
          reference.isRight == scarab.isRight &&
          scarab.toOption.forall(_.map(_.id) == reference.fold(_ => Vector.empty, _._1)) &&
          answered == reference.toOption.map(_._2)
        val checked = acc.copy(
          reasons = acc.reasons :+ reference.left.toOption,
          held = acc.held && same,
          failures = if same then acc.failures
          else
            acc.failures :+ s"ids($blocking, $ack, $request, $version): $reference against $scarab"
        )
        (reference, scarab) match
          case (Right((kept, reqNo)), Right(retained)) =>
            // the reply holds at most the ids it answers with, never fewer than one when blocking
            val offered =
              alphabet.distinct.take(reqNo.max(if blocking then 1 else 0)).map(id).toVector
            go(
              tail,
              Window(
                kept ++ offered,
                retained ++ offered.map(Advertised(_)),
                window.marks.drop(ack) ++ offered.map((_, false))
              ),
              checked
            )
          case _ => checked
      case Step.Txs(picks) :: tail =>
        val txids = picks.map(_.fold(n => window.reference.lift(n).getOrElse(id(200 + n)), id))
        val reference = Reference.requestTxs(window.reference, txids)
        val linked = Reference.requestTxsLinked(window.reference, txids)
        val expected = approved(window.marks, txids)
        val scarab = TxSubmissionPolicy
          .bodies(TxSubmissionPolicy.BodiesRule.Advertisement)(window.scarab, txids.toVector)
        // Scarab gives the reference's verdict and reason, but under the approved rule
        val exact = scarab.left.toOption == expected.left.toOption &&
          scarab.toOption.map(_.map(a => (a.id, a.requested))) == expected.toOption
        // and differs from the reference only by a body asked for again, on a request the reference
        // accepts: a refusal of the reference's is Scarab's, with its reason
        val narrow =
          if reference.nonEmpty then scarab.left.toOption.flatMap(asReference) == reference
          else
            scarab.isRight || scarab.left.toOption.exists {
              case Violation.AlreadyRequested(_) => true
              case _                             => false
            }
        // against c45735a5, also by D1: a refusal there is one here, and a refusal here that
        // c45735a5 does not make names an id twice or one asked for again
        val againstLinked = linked.isEmpty || scarab.isLeft
        val linkedDiffers = linked.isEmpty && scarab.isLeft && reference.isEmpty
        val d1 = !linkedDiffers || scarab.left.toOption.exists {
          case Violation.AlreadyRequested(_) | Violation.DuplicateTxIds(_) => true
          case _                                                           => false
        }
        val held = exact && narrow && againstLinked && d1
        val checked = acc.copy(
          reasons = acc.reasons :+ reference,
          approvedOnly = acc.approvedOnly + (if reference.isEmpty && scarab.isLeft then 1 else 0),
          linkedOnly =
            acc.linkedOnly + (if linked.isEmpty && scarab.isLeft && reference.nonEmpty then 1
                              else 0),
          held = acc.held && held,
          failures =
            if held then acc.failures
            else
              acc.failures :+ s"txs($txids): reference $reference, c45735a5 $linked, " +
                s"approved $expected, Scarab $scarab"
        )
        scarab match
          case Right(marked) =>
            go(
              tail,
              window.copy(scarab = marked, marks = expected.getOrElse(window.marks)),
              checked
            )
          case Left(_) => checked
    go(
      steps,
      Window(Vector.empty, Vector.empty, Vector.empty),
      Run(Vector.empty, 0, 0, true, Vector.empty)
    )

  private val sequences: Gen[List[Step]] = Gen.choose(1, 40).flatMap(Gen.listOfN(_, step))

  /** The steps until the first refusal under [[TxSubmissionPolicy.BodiesRule.Entries]], against the
    * reference's outbound of f4bf3dd0: each verdict and reason the same, with no exception, and the
    * entries asked for the same. The failures, if any.
    */
  private def runEntries(steps: List[Step]): Vector[String] =
    final case class Entries(seq: Vector[(Bytes, Int)], requested: Set[Int], next: Int)
    @scala.annotation.tailrec
    def go(
        rest: List[Step],
        reference: Entries,
        scarab: Vector[Advertised[Bytes]],
        failures: Vector[String]
    ): Vector[String] = rest match
      case Nil => failures
      case Step.Ids(blocking, ack, request, alphabet, version) :: tail =>
        val ids = reference.seq.map(_._1)
        (
          Reference.requestTxIds(ids, blocking, ack, request, version),
          TxSubmissionPolicy.acknowledge(scarab, blocking, ack, request, version)
        ) match
          case (Right((_, reqNo)), Right(retained)) =>
            val offered =
              alphabet.distinct.take(reqNo.max(if blocking then 1 else 0)).map(id).toVector
            val (dropped, kept) = reference.seq.splitAt(ack)
            val fresh = offered.zipWithIndex.map((t, n) => (t, reference.next + n))
            go(
              tail,
              Entries(
                kept ++ fresh,
                reference.requested -- dropped.map(_._2),
                reference.next + fresh.size
              ),
              retained ++ offered.map(Advertised(_)),
              failures
            )
          case (Left(r), Left(s)) if asReference(s).contains(r) => failures
          case (r, s) => failures :+ s"ids($blocking, $ack, $request, $version): $r against $s"
      case Step.Txs(picks) :: tail =>
        val txids = picks.map(_.fold(n => reference.seq.lift(n).fold(id(200 + n))(_._1), id))
        val expected = Reference.requestTxsEntries(reference.seq, reference.requested, txids)
        val got = TxSubmissionPolicy.bodies(TxSubmissionPolicy.BodiesRule.Entries)(
          scarab,
          txids.toVector
        )
        val marks = (requested: Set[Int]) => reference.seq.map((_, i) => requested(i))
        val same = got.left.toOption.map(asReference) == expected.left.toOption.map(Some(_)) &&
          got.toOption.map(_.map(_.requested)) == expected.toOption.map(marks)
        val checked =
          if same then failures
          else failures :+ s"txs($txids): reference $expected, Scarab $got"
        (expected, got) match
          case (Right(requested), Right(marked)) =>
            go(tail, reference.copy(requested = requested), marked, checked)
          case _ => checked
    go(steps, Entries(Vector.empty, Set.empty, 0), Vector.empty, Vector.empty)

  property("under 11.2 each request for bodies is taken as the reference's outbound of f4bf3dd0"):
    // the outbound of 11.2.4 knows only the shared window (`OutboundVersion.V1`)
    val released = sequences.map(_.map {
      case ids: Step.Ids => ids.copy(version = TxSubmissionPolicy.OutboundVersion.V1)
      case other         => other
    })
    forAll(released) { steps =>
      val failures = runEntries(steps)
      Prop(failures.isEmpty) :| failures.mkString("\n")
    }

  test("under the Leios build each request is taken as the reference's outbound of b658ab88"):
    // `txSubmissionOutbound` of rc-2026w51 (`Outbound.hs:108-308`, ouroboros-network b658ab88) under
    // both its versions. Most sequences end at an early refusal, so few hold an id twice with an
    // entry asked for: over the 3000 below some do, where a property's hundred seldom has one
    val parameters = Gen.Parameters.default
    val failures = (0 until 3000).toVector
      .flatMap(n => runEntries(sequences.pureApply(parameters, Seed(n.toLong))))
    assert(failures.isEmpty, failures.take(5).mkString("\n"))

  property("a peer sees no request accepted or refused by one rule and not by the other"):
    // the two rules differ in the refusal reported, never in whether a request is served or which
    // advertisements it takes, so a build that changes from one to the other refuses no peer it served
    val window = Gen
      .choose(0, 10)
      .flatMap(
        Gen.listOfN(_, Gen.zip(Gen.choose(0, 4).map(id), Gen.oneOf(true, false)))
      )
      .map(_.toVector.map((t, asked) => Advertised(t, asked)))
    val request = Gen.choose(0, 5).flatMap(Gen.listOfN(_, Gen.choose(0, 5).map(id))).map(_.toVector)
    forAll(window, request) { (unacked, txids) =>
      val byRule = TxSubmissionPolicy.BodiesRule.values.toList
        .map(rule => TxSubmissionPolicy.bodies(rule)(unacked, txids).toOption)
      Prop(byRule.distinct.sizeIs == 1) :| byRule.mkString("\n")
    }

  test("under 11.2 an id whose entries have all been asked for is the reference's duplicate"):
    val a = Bytes(Vector.fill(32)(1.toByte))
    val b = Bytes(Vector.fill(32)(2.toByte))
    val c = Bytes(Vector.fill(32)(3.toByte))
    val entries = TxSubmissionPolicy.bodies(TxSubmissionPolicy.BodiesRule.Entries)
    val served = Vector(Advertised(a, requested = true), Advertised(b))
    assertEquals(entries(served, Vector(a)), Left(Violation.DuplicateTxIds(a)))
    // the right fold reaches the served `a` before the unknown `c`: the duplicate is the refusal,
    // where the rule of 11.1 checks the whole request for an unknown id first
    assertEquals(entries(served, Vector(c, a)), Left(Violation.DuplicateTxIds(a)))
    assertEquals(
      TxSubmissionPolicy.bodies(TxSubmissionPolicy.BodiesRule.Advertisement)(served, Vector(c, a)),
      Left(Violation.RequestedUnavailableTx)
    )
    assertEquals(entries(served, Vector(a, c)), Left(Violation.RequestedUnavailableTx))
    // an id offered again takes its older entry first, then the newer
    val twice = Vector(Advertised(a), Advertised(b), Advertised(a))
    assertEquals(
      entries(twice, Vector(a)).map(_.map(_.requested)),
      Right(Vector(true, false, false))
    )
    assertEquals(
      entries(twice, Vector(a)).flatMap(entries(_, Vector(a))).map(_.map(_.requested)),
      Right(Vector(true, false, true))
    )

  test(
    "the 11.2, Leios and 12.0 builds check requests for bodies by entry, as their ouroboros-network does"
  ):
    assertEquals(
      ReferenceBuild.values.toList.map(b => b -> TxSubmissionPolicy.BodiesRule.of(b)),
      List(
        ReferenceBuild.Release11_1 -> TxSubmissionPolicy.BodiesRule.Advertisement,
        ReferenceBuild.Release11_2 -> TxSubmissionPolicy.BodiesRule.Entries,
        ReferenceBuild.Leios -> TxSubmissionPolicy.BodiesRule.Entries,
        ReferenceBuild.Release12_0 -> TxSubmissionPolicy.BodiesRule.Entries
      )
    )

  property("each request is accepted or refused as the reference's outbound side does it"):
    forAll(sequences) { steps =>
      val result = run(steps)
      Prop(result.held) :| result.failures.mkString("\n")
    }

  test(
    "a refusal of the reference's is never the approved rule's: an id asked twice, once already served"
  ):
    // after `a` was served once and stays unacknowledged, `[a, a]` is the reference's duplicate (`lookupTxIds`,
    // `TxSubmission/Outbound.hs:242-261`, ouroboros-network 7732e7ec), never `AlreadyRequested`
    val a = Bytes(Vector.fill(32)(1.toByte))
    val b = Bytes(Vector.fill(32)(2.toByte))
    val served = Vector(Advertised(a, requested = true), Advertised(b))
    assertEquals(
      TxSubmissionPolicy.bodies(TxSubmissionPolicy.BodiesRule.Advertisement)(served, Vector(a, a)),
      Left(Violation.DuplicateTxIds(a))
    )
    assertEquals(
      TxSubmissionPolicy
        .bodies(TxSubmissionPolicy.BodiesRule.Advertisement)(served, Vector(a, b, a)),
      Left(Violation.DuplicateTxIds(a))
    )
    assertEquals(
      TxSubmissionPolicy.bodies(TxSubmissionPolicy.BodiesRule.Advertisement)(
        served,
        Vector(a, Bytes(Vector.fill(32)(3.toByte)))
      ),
      Left(Violation.RequestedUnavailableTx)
    )
    // the unknown id first: the right fold reaches the served `a` first, which must not stand in for it
    assertEquals(
      TxSubmissionPolicy.bodies(TxSubmissionPolicy.BodiesRule.Advertisement)(
        served,
        Vector(Bytes(Vector.fill(32)(3.toByte)), a)
      ),
      Left(Violation.RequestedUnavailableTx)
    )
    // a request the reference accepts: the approved rule refuses the body asked for again
    assertEquals(
      TxSubmissionPolicy.bodies(TxSubmissionPolicy.BodiesRule.Advertisement)(served, Vector(a)),
      Left(Violation.AlreadyRequested(a))
    )
    assertEquals(
      TxSubmissionPolicy
        .bodies(TxSubmissionPolicy.BodiesRule.Advertisement)(served, Vector(b))
        .map(_.map(_.requested)),
      Right(Vector(true, true))
    )

  test("the generated requests reach every refusal of the reference, and both exceptions"):
    val parameters = Gen.Parameters.default
    val runs = (0 until 3000).map(n => run(sequences.pureApply(parameters, Seed(n.toLong))))
    assert(runs.forall(_.held), runs.flatMap(_.failures).take(5).mkString("\n"))
    assertEquals(
      runs.flatMap(_.reasons.flatten).map(_.productPrefix).toSet,
      Set(
        "AckedTooManyTxids",
        "RequestedNothing",
        "RequestedTooManyTxids",
        "RequestBlocking",
        "RequestNonBlocking",
        "RequestedUnavailableTx",
        "DuplicateTxIds"
      )
    )
    assert(runs.map(_.approvedOnly).sum > 0, "no body asked for again under its advertisement")
    assert(runs.map(_.linkedOnly).sum > 0, "no request that only c45735a5 serves")

  property("a request of any counts a Word16 holds is read and written"):
    // `decodeWord16` (`TxSubmission2/Codec.hs:398-405`, ouroboros-network c45735a5 and 4646039f)
    forAll(Gen.oneOf(true, false), Gen.choose(0, 65535), Gen.choose(0, 65535)) {
      (blocking, ack, request) =>
        TxSubmission2
          .encode(State.Idle, Role.Server, Message.RequestIds(blocking, ack, request))
          .flatMap(TxSubmission2.decode(State.Idle, Role.Server, _)) ==
          Right(Message.RequestIds(blocking, ack, request))
    }

  property("MsgRequestTxs of any number of ids is read while it fits StIdle's byte limit"):
    val one = "82065820" + id(1).hex
    forAll(Gen.frequency(3 -> Gen.choose(0, 20), 1 -> Gen.choose(1800, 1840))) { n =>
      val wire = Bytes.fromHex("82029f" + one * n + "ff").fold(e => fail(e.toString), identity)
      val read = TxSubmission2.decodePrefix(State.Idle, Role.Server, wire)
      if wire.size <= 65535 then
        read == DecodeResult.Decoded(Message.RequestTxs(Vector.fill(n)(id(1))), wire.size)
      else read == DecodeResult.Failed(ProtocolError.MessageByteLimitExceeded)
    }
