// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node

import xyz.kd5ujc.scarab.consensus.leios.LeiosView
import xyz.kd5ujc.scarab.consensus.leios.{BytesSize, EbBounds}
import cats.effect.{IO, Ref}
import cats.effect.std.AtomicCell
import fs2.Stream
import org.scalacheck.Gen
import org.scalacheck.rng.Seed
import scala.collection.immutable.SortedMap
import xyz.kd5ujc.scarab.codec.{Bytes, Rational}
import xyz.kd5ujc.scarab.consensus.{Anchor, BlockRef, Praos2, VolatileChain}
import xyz.kd5ujc.scarab.consensus.leios.{
  AnnouncementFields,
  ElId,
  ElectionFocus,
  LeiosCertification,
  LeiosOutstanding,
  LeiosRollForward,
  LeiosValidClaims,
  StdGen,
  TipCommittee
}
import xyz.kd5ujc.scarab.consensus.state.StateGen
import xyz.kd5ujc.scarab.crypto.bls.{Certificate, MinSig, RbHash, SeatId, VerificationError}
import xyz.kd5ujc.scarab.crypto.bls.BlsFixtures.{key, right}
import xyz.kd5ujc.scarab.ledger.{
  BlockFailure,
  LeiosCertRejection,
  LeiosCertificationDefect,
  ValidationError
}
import xyz.kd5ujc.scarab.ledger.state.{LeiosCommittee, LeiosSeat}
import xyz.kd5ujc.scarab.network.FailsOnUncaught
import xyz.kd5ujc.scarab.node.forge.ForgedChain
import xyz.kd5ujc.scarab.protocol.ChainSync
import xyz.kd5ujc.scarab.protocol.LeiosWord.Word64

/** The certificate precheck's claim recording ([[LeiosClaimCheck]], `precheckLeiosCert` at
  * ouroboros-consensus 2416493b) on a selection of announcing blocks, and the Recovery Path that
  * lists a certified endorser block to fetch ([[LeiosFocus]], `NodeKernel.leiosFocus`).
  */
class LeiosClaimCheckSuite extends FailsOnUncaught:
  private val seats = 5
  private lazy val keys = Vector.tabulate(seats)(i => key(400 + i))
  // the committee the announcing block's slot seats, as a ledger holds it and as its committee
  private lazy val ledgerCommittee: LeiosCommittee =
    LeiosCommittee(keys.zipWithIndex.map { case ((_, vk), i) =>
      LeiosSeat(Rational(i + 1, 10), Some(vk.bytes))
    })
  private val quorum = Rational(1, 2)
  private lazy val committee: TipCommittee =
    right(LeiosCertification.tipCommittee(ledgerCommittee, quorum))
  private def certify(over: RbHash, signers: Set[Int]): Certificate =
    right(
      Certificate.aggregate(
        committee.committee,
        signers
          .map(i => right(SeatId.fromInt(i)) -> right(MinSig.sign(keys(i)._1, over.signable)))
          .toMap
      )
    )

  // the announcing block's state: a Praos2 state that announced an endorser block
  private lazy val announcing: Praos2.State =
    (for
      praos <- StateGen.praosState
      by <- StateGen.announcedBy
    yield Praos2.State(praos, Some(by)))(Gen.Parameters.default, Seed(1566L))
      .getOrElse(fail("no Praos2 state generated"))
  private lazy val fields: AnnouncementFields =
    LeiosRollForward.stateAnnouncement(announcing).getOrElse(fail("the state announces nothing"))

  private val announcer = Bytes(Vector.fill(32)(7.toByte))
  private val offSelection = Bytes(Vector.fill(32)(9.toByte))
  private lazy val rb: RbHash = RbHash.fromBytes(announcer).getOrElse(fail("not 32 bytes"))
  private lazy val rbOff: RbHash = RbHash.fromBytes(offSelection).getOrElse(fail("not 32 bytes"))
  private lazy val elsewhere: RbHash =
    RbHash.fromBytes(Bytes(Vector.fill(32)(8.toByte))).getOrElse(fail("not 32 bytes"))
  private val chain: VolatileChain[Option[Praos2.State]] =
    VolatileChain(
      108,
      Anchor(None, None),
      Vector(BlockRef(BigInt(99), Bytes(Vector.fill(32)(6.toByte)), BigInt(9)) -> None) :+
        (BlockRef(BigInt(100), announcer, BigInt(10)) -> Some(announcing)),
      None
    )
  private def stateCommittee(
      found: Option[Either[LeiosCertificationDefect, Option[TipCommittee]]]
  ) =
    (_: Option[Praos2.State]) => IO.pure(found)
  // the selection's state seats no committee, so a claim decided on it would not be established
  private val tipCommittee = stateCommittee(Some(Right(None)))
  private val seatedOf = (c: LeiosCommittee, q: Rational) =>
    IO.pure(LeiosCertification.tipCommittee(c, q))
  // the received log's index: both announcing blocks held, with what they announced
  private lazy val held =
    IO.pure((h: Bytes) => Option.when(h == announcer || h == offSelection)(fields))
  private def view(seats: LeiosCommittee): LeiosView =
    LeiosView.Of(
      EbBounds(
        BytesSize.wrap(40000),
        BytesSize.wrap(260000),
        xyz.kd5ujc.scarab.protocol.LeiosWord.Word64.fromUnsigned(16547L)
      ),
      Praos2.CommitteeSeats.Seated(seats),
      quorum
    )
  private def validated(seats: LeiosCommittee = ledgerCommittee) =
    BlockPool.Predecessor.Validated(BigInt(100), view(seats))

  private def recorded(
      claims: Ref[IO, LeiosValidClaims],
      cert: Certificate,
      previous: Option[Bytes],
      predecessor: BlockPool.Predecessor,
      committeeOf: Option[Praos2.State] => IO[
        Option[Either[LeiosCertificationDefect, Option[TipCommittee]]]
      ] = tipCommittee,
      seated: (LeiosCommittee, Rational) => IO[Either[LeiosCertificationDefect, TipCommittee]] =
        seatedOf
  ) =
    LeiosClaimCheck
      .recorded[IO, Option[Praos2.State]](claims, IO.pure(chain), committeeOf, seated, held)(
        cert,
        previous,
        predecessor
      )

  test("a claim is decided on the committee of the view its predecessor was validated against"):
    // `precheckLeiosCert` (ouroboros-consensus 2416493b `ChainSel.hs:762-835`): the committee is
    // the predecessor's view's (`getLeiosCommitteeFromView`), whatever the selection holds, and
    // the announcing block need not be on the selection
    for
      claims <- Ref.of[IO, LeiosValidClaims](LeiosValidClaims.empty)
      off <- recorded(claims, certify(rbOff, Set(1, 3, 4)), Some(offSelection), validated())
      again <- recorded(claims, certify(rbOff, Set(1, 3, 4)), Some(offSelection), validated())
      now <- claims.get
    yield
      assertEquals(off, LeiosClaimCheck.Outcome.Recorded(Word64.clamped(BigInt(100)), rbOff, 1))
      assertEquals(
        again,
        LeiosClaimCheck.Outcome.Decided(LeiosValidClaims.Verdict.AlreadyEstablished)
      )
      assert(now.contains(rbOff))
      // with what the announcing block announced, as the received log's index has it
      assert(now.isCertifiedEb(fields.election, fields.ebHash))

  test("a block forged here is decided on the state of the block it extends, on the selection"):
    for
      claims <- Ref.of[IO, LeiosValidClaims](LeiosValidClaims.empty)
      forged <- recorded(
        claims,
        certify(rb, Set(1, 3, 4)),
        Some(announcer),
        BlockPool.Predecessor.Selected,
        stateCommittee(Some(Right(Some(committee))))
      )
      gone <- recorded(
        claims,
        certify(rbOff, Set(1, 3, 4)),
        Some(offSelection),
        BlockPool.Predecessor.Selected,
        stateCommittee(Some(Right(Some(committee))))
      )
    yield
      assertEquals(forged, LeiosClaimCheck.Outcome.Recorded(Word64.clamped(BigInt(100)), rb, 1))
      assertEquals(gone, LeiosClaimCheck.Outcome.PredecessorUnknown)

  test("nothing is recorded without the predecessor's view, at genesis, or on a bad certificate"):
    for
      claims <- Ref.of[IO, LeiosValidClaims](LeiosValidClaims.empty)
      unknown <- recorded(
        claims,
        certify(rb, Set(1, 3, 4)),
        Some(announcer),
        BlockPool.Predecessor.Unknown
      )
      unmade <- recorded(
        claims,
        certify(rb, Set(1, 3, 4)),
        Some(announcer),
        BlockPool.Predecessor.Validated(BigInt(100), LeiosView.Unknown)
      )
      genesis <- recorded(
        claims,
        certify(rb, Set(1, 3, 4)),
        None,
        BlockPool.Predecessor.NoPredecessor
      )
      // a view of an era without Leios seats no committee
      noLeios <- recorded(
        claims,
        certify(rb, Set(1, 3, 4)),
        Some(announcer),
        BlockPool.Predecessor.Validated(BigInt(100), LeiosView.WithoutLeios)
      )
      // signed over another block's hash: rejected, which makes the block invalid on its arrival
      bad <- recorded(claims, certify(elsewhere, Set(1, 3, 4)), Some(announcer), validated())
      defect <- recorded(
        claims,
        certify(rb, Set(1, 3, 4)),
        Some(announcer),
        validated(),
        seated = (_, _) => IO.pure(Left(LeiosCertificationDefect.PreviousHashWidth(31)))
      )
      now <- claims.get
    yield
      assertEquals(unknown, LeiosClaimCheck.Outcome.PredecessorUnknown)
      assertEquals(unmade, LeiosClaimCheck.Outcome.PredecessorUnknown)
      assertEquals(
        genesis,
        LeiosClaimCheck.Outcome.Decided(
          LeiosValidClaims.Verdict.Rejected(LeiosValidClaims.Rejection.AfterGenesis)
        )
      )
      assertEquals(
        noLeios,
        LeiosClaimCheck.Outcome.Decided(
          LeiosValidClaims.Verdict.Rejected(LeiosValidClaims.Rejection.MissingCommittee(rb))
        )
      )
      bad match
        case LeiosClaimCheck.Outcome.Decided(
              LeiosValidClaims.Verdict.Rejected(LeiosValidClaims.Rejection.InvalidCertificate(r, _))
            ) =>
          assertEquals(r, rb)
        case other => fail(s"a certificate over another block: $other")
      assertEquals(
        defect,
        LeiosClaimCheck.Outcome.Undecided(Left(LeiosCertificationDefect.PreviousHashWidth(31)))
      )
      assertEquals(now, LeiosValidClaims.empty)

  // `chainSelSync` (ouroboros-consensus d6856cd1 `Storage/ChainDB/Impl/ChainSel.hs:518-540`): a
  // rejected claim is the block's invalidity, `ExtValidationErrorLeiosCert` of its
  // `LeiosCertRejection`; any other outcome goes on to chain selection
  test("a rejected claim is the block's invalidity, of the rejection's kind; no other outcome is"):
    val point = ChainSync.Point.Block(ChainSync.UInt64.saturating(101), announcer)
    val invalid = xyz.kd5ujc.scarab.crypto.bls.VerificationError.InvalidSignature
    Vector(
      LeiosValidClaims.Rejection.AfterGenesis -> LeiosCertRejection.AtGenesis,
      LeiosValidClaims.Rejection.MissingCommittee(rb) -> LeiosCertRejection.WithoutCommittee,
      LeiosValidClaims.Rejection.InvalidCertificate(rb, invalid) ->
        LeiosCertRejection.Invalid(invalid)
    ).foreach((rejection, kind) =>
      assertEquals(
        LeiosClaimCheck.refusal(
          point,
          LeiosClaimCheck.Outcome.Decided(LeiosValidClaims.Verdict.Rejected(rejection))
        ),
        Some(ValidationError(point, BlockFailure.LeiosCert(kind)))
      )
    )
    Vector(
      LeiosClaimCheck.Outcome.NotCertifying,
      LeiosClaimCheck.Outcome.PredecessorUnknown,
      LeiosClaimCheck.Outcome.Recorded(Word64.clamped(BigInt(100)), rb, 1),
      LeiosClaimCheck.Outcome.Decided(LeiosValidClaims.Verdict.AlreadyEstablished),
      LeiosClaimCheck.Outcome.Decided(
        LeiosValidClaims.Verdict.Established(Word64.clamped(BigInt(100)), rb)
      ),
      LeiosClaimCheck.Outcome.Undecided(Left(LeiosCertificationDefect.PreviousHashWidth(31)))
    ).foreach(outcome =>
      assertEquals(LeiosClaimCheck.refusal(point, outcome), None, outcome.toString)
    )

  // `chainSelSync` (ouroboros-consensus d6856cd1 `Storage/ChainDB/Impl/ChainSel.hs:518-540`) as the
  // node wires its precheck ([[LeiosClaimCheck.arrival]]): a certificate a minority made is the
  // block's invalidity (W49's `ChainSel rejects a block whose certificate a minority made`, with
  // `InsufficientWeight`), and its outcome traced; a quorum's claim is recorded and traced, and
  // the block goes on to chain selection
  test("on arrival, a certificate a minority made is the block's invalidity, and is traced"):
    for
      forged <- ForgedChain.forge(5000 until 5060)
      header = forged.headers(1)
      claims <- Ref.of[IO, LeiosValidClaims](LeiosValidClaims.empty)
      traced <- Ref.of[IO, Vector[log.NodeEvent]](Vector.empty)
      arrived = (cert: Certificate) =>
        LeiosClaimCheck.arrival[IO](
          (_, _, _) => recorded(claims, cert, Some(announcer), validated()),
          event => traced.update(_ :+ event)
        )(header, forged.raws(1), BlockPool.Predecessor.Unknown)
      minority <- arrived(certify(rb, Set(0, 1)))
      quorum <- arrived(certify(rb, Set(1, 3, 4)))
      events <- traced.get
    yield
      minority match
        case Some(
              ValidationError(
                point,
                BlockFailure.LeiosCert(
                  LeiosCertRejection.Invalid(VerificationError.InsufficientWeight(_))
                )
              )
            ) =>
          assertEquals(point, header.point)
        case other => fail(s"a minority's certificate: $other")
      assertEquals(quorum, None)
      events match
        case Vector(
              log.NodeEvent.LeiosClaimNotRecorded(
                slot,
                hash,
                LeiosClaimCheck.Outcome.Decided(
                  LeiosValidClaims.Verdict.Rejected(
                    LeiosValidClaims.Rejection.InvalidCertificate(r, _)
                  )
                )
              ),
              recordedClaim
            ) =>
          assertEquals((slot, hash, r), (header.slot, header.hash, rb))
          assertEquals(
            recordedClaim,
            log.NodeEvent.LeiosValidClaim(header.slot, header.hash, BigInt(100), announcer, 1)
          )
        case other => fail(s"the arrival's traces: $other")

  // `checkLeiosCert` (ouroboros-consensus d6856cd1 `Storage/ChainDB/Impl/ChainSel.hs:1503-1545`),
  // judged again before the endorser block is applied for a block whose claim chain selection
  // does not hold: on the predecessor's committee, a held claim not judged again (`:1534-1536`),
  // and nothing recorded
  test("a certificate is judged before its endorser block as on arrival, and nothing recorded"):
    val slot = Some(Word64.clamped(BigInt(100)))
    val seated = Some(Right(Some(committee)))
    val good = certify(rb, Set(1, 3, 4))
    val bad = certify(elsewhere, Set(1, 3, 4))
    val held = LeiosValidClaims.empty.inserted(Word64.clamped(BigInt(100)), None, rb)
    def judged(
        claims: LeiosValidClaims,
        cert: Certificate,
        previous: Option[Bytes] = Some(announcer),
        predecessorSlot: Option[Word64] = slot,
        seats: Option[Either[LeiosCertificationDefect, Option[TipCommittee]]] = seated
    ) = LeiosClaimCheck.backstop(claims, cert, previous, predecessorSlot, seats)
    // a certificate of the committee's quorum over the announcing block holds
    assertEquals(judged(LeiosValidClaims.empty, good), None)
    // one over another block's hash does not, as the arrival's check finds
    judged(LeiosValidClaims.empty, bad) match
      case Some(LeiosCertRejection.Invalid(_)) => ()
      case other                               => fail(s"not an invalid certificate: $other")
    // a claim held established is not judged again
    assertEquals(judged(held, bad), None)
    // on genesis, by the predecessor's hash or its slot
    assertEquals(
      judged(LeiosValidClaims.empty, good, previous = None),
      Some(LeiosCertRejection.AtGenesis)
    )
    assertEquals(
      judged(LeiosValidClaims.empty, good, predecessorSlot = None),
      Some(LeiosCertRejection.AtGenesis)
    )
    // a state that seats no committee, or of an era that has none
    assertEquals(
      judged(LeiosValidClaims.empty, good, seats = Some(Right(None))),
      Some(LeiosCertRejection.WithoutCommittee)
    )
    assertEquals(
      judged(LeiosValidClaims.empty, good, seats = None),
      Some(LeiosCertRejection.WithoutCommittee)
    )
    // undecided: a committee defect, or a predecessor's hash that is no header hash
    assertEquals(
      judged(
        LeiosValidClaims.empty,
        bad,
        seats = Some(Left(LeiosCertificationDefect.PreviousHashWidth(31)))
      ),
      None
    )
    assertEquals(
      judged(LeiosValidClaims.empty, bad, previous = Some(Bytes(Vector.fill(31)(7.toByte)))),
      None
    )

  test(
    "a fetched block is matched with its predecessor's slot and view, from the session's headers"
  ):
    // `MatchedBlock` (ouroboros-consensus 2416493b `BlockFetch/ClientInterface.hs:135-189`): the
    // predecessor's slot and the view its header was validated against, which the header state
    // after it holds (`hswtLedgerView`); none where the session's history does not hold it
    import xyz.kd5ujc.scarab.node.read.ChainRead.given
    xyz.kd5ujc.scarab.node.forge.ForgedChain.forge(0 until 10, epoch = 0).map { forged =>
      val h = forged.headers
      def ref(i: Int) = BlockRef(h(i).slot, h(i).hash, h(i).blockNo)
      def state(i: Int, seen: LeiosView) =
        NodeHeaderState.Shelley(forged.states(i).protocol, Some(ref(i)), None, None, seen)
      val atBase = view(ledgerCommittee)
      val atFirst = view(LeiosCommittee.empty)
      // the base as the gate's start seeds it (`HeaderGate.startAt`, `NodeHeaderRules.at`): its
      // view and no previous block, the slot coming from the history's point
      val base = NodeHeaderState.Shelley(forged.states(0).protocol, None, None, None, atBase)
      val history = xyz.kd5ujc.scarab.consensus.HeaderChain[NodeHeaderState](
        h(0).point,
        Some(base),
        Vector(
          xyz.kd5ujc.scarab.consensus.HeaderChain.Entry(h(1), Some(state(1, atFirst))),
          xyz.kd5ujc.scarab.consensus.HeaderChain.Entry(h(2), Some(state(2, atFirst)))
        ),
        Vector.empty,
        None
      )
      assertEquals(
        BlockPool.Predecessor.matched(Some(history), h(2)),
        BlockPool.Predecessor.Validated(h(1).slot, atFirst)
      )
      assertEquals(
        BlockPool.Predecessor.matched(Some(history), h(1)),
        BlockPool.Predecessor.Validated(h(0).slot, atBase),
        "the base's state, for the first header"
      )
      assertEquals(BlockPool.Predecessor.matched(None, h(1)), BlockPool.Predecessor.Unknown)
      assertEquals(
        BlockPool.Predecessor.matched(Some(history), h(4)),
        BlockPool.Predecessor.Unknown,
        "a predecessor the history does not hold"
      )
    }

  test("the Recovery Path lists each newly certified endorser block, and wakes the decision"):
    val el = fields.election
    val other = AnnouncementFields(ElId(el.slot, el.pool), fields.ebHash, fields.ebBodySize)
    assertEquals(
      LeiosFocus.arrived(SortedMap(el -> fields), SortedMap(el -> fields)),
      Vector.empty
    )
    assertEquals(LeiosFocus.arrived(SortedMap.empty, SortedMap(el -> other)), Vector(other))
    val claims = LeiosValidClaims.empty.inserted(Word64.clamped(BigInt(100)), Some(fields), rb)
    for
      outstanding <- AtomicCell[IO].of(
        LeiosOutstanding.empty[Long](StdGen.mk(0), Word64.clamped(0))
      )
      woken <- Ref.of[IO, Int](0)
      _ <- LeiosFocus.run(
        Stream(LeiosValidClaims.empty, claims, claims, claims.pruned(Word64.clamped(BigInt(101)))),
        outstanding,
        woken.update(_ + 1)
      )
      after <- outstanding.get
      wakes <- woken.get
    yield
      assertEquals(after.elFocus.get(el), Some(ElectionFocus.Certified(fields.ebHash)))
      assert(after.ebState.contains(fields.point))
      // the start's empty claims, the repeated claims and a pruning are no pass: one
      assertEquals(wakes, 1)

  test("the certificate of the endorser block its election fetches already marks it certified"):
    val (announced, _) = LeiosOutstanding
      .empty[Long](StdGen.mk(0), Word64.clamped(0))
      .announced(fields, None)
    val claims = LeiosValidClaims.empty.inserted(Word64.clamped(BigInt(100)), Some(fields), rb)
    for
      outstanding <- AtomicCell[IO].of(announced)
      _ <- LeiosFocus.run(Stream(claims), outstanding, IO.unit)
      after <- outstanding.get
    yield
      assertEquals(announced.pointFocus(fields.point), Some(ElectionFocus.Announced(fields.ebHash)))
      assertEquals(after.pointFocus(fields.point), Some(ElectionFocus.Certified(fields.ebHash)))
      assertEquals(after.ebState, announced.ebState)
