// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node

import xyz.kd5ujc.scarab.crypto.bls.BlsOnly
import xyz.kd5ujc.scarab.ledger.state.LeiosVoteKeys

import cats.data.NonEmptyVector
import cats.effect.{IO, Ref}
import java.nio.file.{Files, Path}
import scala.jdk.CollectionConverters.*
import xyz.kd5ujc.scarab.codec.{Bytes, Rational}
import xyz.kd5ujc.scarab.consensus.{Anchor, BlockRef, Praos2, VolatileChain}
import xyz.kd5ujc.scarab.consensus.HeaderRules.Outcome
import xyz.kd5ujc.scarab.consensus.leios.{
  Certified,
  EbBounds,
  LeiosCertification,
  LeiosExtValidationError,
  LeiosValidClaims,
  TipCommittee
}
import xyz.kd5ujc.scarab.consensus.state.{ChainDepState, MirrorState}
import xyz.kd5ujc.scarab.crypto.bls.{Certificate, RbHash, Signers, VerificationError, Weight}
import cats.mtl.Raise
import xyz.kd5ujc.scarab.consensus.leios.CertifyDecision
import xyz.kd5ujc.scarab.ledger.{
  BlockFailure,
  Header,
  LeiosBlock,
  LeiosCertRejection,
  LeiosHeader,
  NodeError,
  StorageError,
  ValidationError
}
import xyz.kd5ujc.scarab.node.forge.{BlockBuilder, DijkstraForge, DijkstraParent, LeiosCertifying}
import xyz.kd5ujc.scarab.ledger.state.{Dijkstra, NewEpochState, ShelleyBasedEra, SlotNo, WithOrigin}
import xyz.kd5ujc.scarab.network.FailsOnUncaught
import xyz.kd5ujc.scarab.node.read.InEra
import xyz.kd5ujc.scarab.node.read.ChainRead.given
import xyz.kd5ujc.scarab.protocol.{EbPoint, NtNHeader, ReferenceBuild, StateLayout}
import xyz.kd5ujc.scarab.protocol.LeiosWord.Word64
import xyz.kd5ujc.scarab.storage.haskell.state.HaskellLedgerFile

/** Certifying block 24,193 was adopted by the W49 Musashi reference node. Replay three signed
  * headers from the snapshot of block 24,189 to its parent. All five blocks are in epoch 23, so the
  * parent's committee and threshold can be read from that snapshot.
  */
class LeiosCertificateFixtureSuite extends FailsOnUncaught:
  private def hex(s: String): Bytes = Bytes.fromHex(s).fold(e => fail(e.message), identity)
  private val leios = Path.of("fixtures/leios")
  private def rows(file: String): Vector[Array[String]] =
    Files
      .readAllLines(leios.resolve("testnet-w49").resolve(file))
      .asScala
      .toVector
      .filter(l => l.nonEmpty && !l.startsWith("#"))
      .map(_.split('\t'))

  private lazy val setup = RecordedLeiosSetup
    .fromConfigFile(leios.resolve("testnet-w49/config/config.json"))
    .fold(e => fail(e.message), identity)
  private lazy val anchor: MirrorState =
    val raw = Bytes.wrap(Files.readAllBytes(leios.resolve("state-w49/testnet-505431/state")))
    val file =
      HaskellLedgerFile.decode(raw, StateLayout.Leios).fold(e => fail(e.render), identity)
    setup.mirrorStart.copy(ext = file.ext.getOrElse(fail("no Shelley-based ledger")))
  private val anchorTip = BlockRef(
    BigInt(505431),
    hex("f84c073be19118a95d48bd7a9997e1f1b65fc68b144c7bf29eca510388cc5176"),
    BigInt(24189)
  )
  private lazy val rules = NodeHeaderRules[MirrorState](
    setup.praos,
    setup.globals.copy(referenceBuild = ReferenceBuild.Leios),
    setup.byronRules,
    setup.handOver
  )

  /** The headers of 24,190 through 24,193, read from their ChainSync envelopes. */
  private lazy val headers: Vector[Header] = rows("headers-after-505431.tsv").take(4).map { r =>
    NtNHeader.codec
      .decode(hex(r(4)))
      .left
      .map(_.toString)
      .flatMap(Header.fromNtN(_, setup.geometry.byron.epochSlots).left.map(_.message))
      .fold(e => fail(e), identity)
  }
  private lazy val toParent: Vector[Header] = headers.take(3)

  /** The chain-dependent state after 24,192: the parent of the certifying block. */
  private lazy val parent: Praos2.State =
    val start = rules.at(anchor) match
      case s: NodeHeaderState.Shelley => s.copy(previous = Some(anchorTip))
      case other                      => fail(s"not a Shelley header state: $other")
    val end = toParent.foldLeft(start) { (state, h) =>
      rules.validate(anchor, Some(anchorTip), state, h) match
        case Outcome.Valid(next) => next
        case other               => fail(s"block ${h.blockNo}: $other")
    }
    end.protocol.map(_.dep) match
      case Some(ChainDepState.Praos2(p)) => p
      case other                         => fail(s"not a Praos2 state: $other")

  private lazy val certifyingBytes: Bytes =
    rows("blocks.tsv").find(_(0) == "block-24193").map(r => hex(r(5))).getOrElse(fail("24193"))
  private lazy val certifying: LeiosBlock =
    LeiosBlock.decode(certifyingBytes).fold(e => fail(e.message), identity)
  private lazy val cert: Certificate =
    certifying.leiosCertificate.map(_.certificate).getOrElse(fail("no certificate"))

  private lazy val anchorNes: NewEpochState[Dijkstra] = anchor.ledger(None).toOption.flatten match
    case Some(i: InEra.Of[e]) =>
      i.era match
        case ShelleyBasedEra.SDijkstra => i.read.nes.fold(e => fail(e.toString), identity)
        case other                     => fail(s"not in Dijkstra: $other")
    case other => fail(s"no Shelley-based ledger: $other")
  private lazy val tip: TipCommittee =
    LeiosCertification
      .leiosCommitteeOfTip(anchorNes, LeiosVoteKeys.Bls)(using ShelleyBasedEra.SDijkstra)
      .fold(e => fail(e.toString), _.getOrElse(fail("no committee in Dijkstra")))

  private def rbHash(b: Bytes): RbHash = RbHash.fromBytes(b).getOrElse(fail("not 32 bytes"))

  private def check(c: Certificate, committee: TipCommittee = tip) =
    LeiosCertification.check(
      ChainDepState.Praos2(parent),
      certifying.header.prevHash,
      Some(committee),
      c
    )

  private def refusal(c: Certificate, committee: TipCommittee = tip): VerificationError =
    check(c, committee) match
      case Right(Left(LeiosExtValidationError.LeiosInvalidCertificate(_, _, _, error))) => error
      case other => fail(s"not refused as an invalid certificate: $other")

  test("the block is the certifying child of the announcing block, in the state's epoch") {
    assertEquals(certifying.header.blockNo, BigInt(24193))
    assertEquals(certifying.header.slot, BigInt(505483))
    assertEquals(
      certifying.header.hash,
      hex("bacd14836cab3006b2a525291661cedaf88a6cd19194256b92467fb4b6ec2059")
    )
    assert(certifying.header.leios.blockBodyContainsLeiosCert)
    assertEquals(certifying.transactions.size, 0)
    assertEquals(certifying.header.prevHash, Some(toParent.last.hash))
    assertEquals(parent.praos.lastSlot, WithOrigin.At(SlotNo.fromUnsigned(505468L)))
    // epochs of 21,600 slots: 505,431 to 505,483 are all of epoch 23
    assertEquals(
      Vector(anchorTip.slot, certifying.header.slot).map(_ / 21600),
      Vector.fill(2)(BigInt(23))
    )
    assertEquals(tip.committee.size, 140)
    assertEquals(tip.threshold, Weight(Rational(3, 4)))
  }

  test("the certificate the reference adopted passes, certifying the parent's announcement") {
    val announced = parent.announcement.getOrElse(fail("the parent announced nothing"))
    val point = EbPoint(Word64.fromUnsigned(505468L), announced.announcement.hash)
    check(cert) match
      case Right(Right(Certified(p, h, weight))) =>
        assertEquals(p, point)
        assertEquals(Some(h.bytes), certifying.header.prevHash)
        assert(Ordering[Weight].gteq(weight, tip.threshold), s"$weight")
      case other => fail(s"not certified: $other")
  }

  test("tampered, the certificate is refused as verifyLeiosCert refuses it") {
    val members = cert.signers.members(tip.committee.size).getOrElse(fail("malformed signers"))
    // a single signer: below the quorum, and with none required the signature no longer matches
    val fewer =
      Signers.of(tip.committee.size, Set(members.head)).fold(e => fail(e.toString), identity)
    assert(refusal(cert.copy(signers = fewer)) match
      case VerificationError.InsufficientWeight(_) => true
      case _                                       => false)
    assertEquals(
      refusal(cert.copy(signers = fewer), tip.copy(threshold = Weight.zero)),
      VerificationError.InvalidSignature
    )
    // the signature of another certificate
    val other = rows("blocks.tsv").find(_(0) == "block-24194").getOrElse(fail("24194"))
    val foreign = LeiosBlock
      .decode(hex(other(5)))
      .toOption
      .flatMap(_.leiosCertificate)
      .getOrElse(fail("no certificate in 24,194"))
      .certificate
    assertEquals(
      refusal(cert.copy(signature = foreign.signature)),
      VerificationError.InvalidSignature
    )
    // a bitfield one byte short
    val short = Signers
      .fromBytes(cert.signers.bytes.take(cert.signers.bytes.size - 1))
      .getOrElse(fail("signers"))
    assertEquals(refusal(cert.copy(signers = short)), VerificationError.MalformedSigners)
    // over another block's hash: an earlier block, 24,190
    assertEquals(
      LeiosCertification.check(
        ChainDepState.Praos2(parent),
        Some(toParent(0).hash),
        Some(tip),
        cert
      ) match
        case Right(Left(LeiosExtValidationError.LeiosInvalidCertificate(_, _, h, e))) =>
          (h.bytes, e)
        case unexpected => fail(s"$unexpected")
      ,
      (rbHash(toParent(0).hash).bytes, VerificationError.InvalidSignature)
    )
    // a threshold above the signers' weight
    val weight = check(cert).toOption.flatMap(_.toOption).map(_.weight).getOrElse(fail("weight"))
    val above = tip.copy(threshold = Weight(weight.value + Rational(1, BigInt(10).pow(30))))
    assertEquals(refusal(cert, above), VerificationError.InsufficientWeight(weight))
    // a bit on a seat made keyless
    val first = members.head
    val keyless = TipCommittee(
      xyz.kd5ujc.scarab.crypto.bls.Committee
        .honoured(
          BlsOnly
            .committee(tip.committee)
            .seats
            .updated(
              first.index,
              BlsOnly.committee(tip.committee).seats(first.index).copy(key = None)
            )
        )
        .fold(e => fail(e.toString), identity),
      tip.threshold
    )
    assertEquals(
      refusal(cert, keyless),
      VerificationError.SignerWithoutKey(NonEmptyVector.one(first))
    )
  }

  test("without the parent's announcement, without a parent, or without a committee: refused so") {
    assertEquals(
      LeiosCertification.check(
        ChainDepState.Praos2(Praos2.State(parent.praos, None)),
        certifying.header.prevHash,
        Some(tip),
        cert
      ),
      Right(Left(LeiosExtValidationError.LeiosCertificateWithoutAnnouncement(cert)))
    )
    val point =
      LeiosCertification.announcement(ChainDepState.Praos2(parent)).getOrElse(fail("none"))
    assertEquals(
      LeiosCertification.check(ChainDepState.Praos2(parent), None, Some(tip), cert),
      Right(Left(LeiosExtValidationError.LeiosCertificateAfterGenesis(cert, point)))
    )
    assertEquals(
      LeiosCertification
        .check(ChainDepState.Praos2(parent), certifying.header.prevHash, None, cert),
      Right(Left(LeiosExtValidationError.LeiosMissingCommittee(point, cert)))
    )
  }
  // the node's arrival check as `Main` builds it (`LeiosClaimCheck.precheck` through `arrival`),
  // on the block as delivered: its certificate read from its bytes and decided on the committee
  // the parent's view seats, epoch 23's. At the epoch's quorum the claim the reference adopted is
  // recorded and the block goes on; at a quorum above the signers' weight the claim is rejected
  // and the block is invalid (`checkLeiosCert`, ouroboros-consensus d6856cd1
  // `Storage/ChainDB/Impl/ChainSel.hs:518-540`)
  test(
    "on arrival, the block's certificate is read from its bytes, recorded at the quorum and refused above it"
  ):
    val header = headers(3)
    val (seats, quorum) = LeiosCertification
      .committeeBasis(anchorNes, LeiosVoteKeys.Bls)(using ShelleyBasedEra.SDijkstra)
      .fold(e => fail(e.toString), _.getOrElse(fail("no committee in Dijkstra")))
    val weight = check(cert).toOption.flatMap(_.toOption).map(_.weight).getOrElse(fail("weight"))
    val above = weight.value + Rational(1, BigInt(10).pow(30))
    val parentRef = toParent.last
    def parentAt(q: Rational) = BlockPool.Predecessor.Validated(
      parentRef.slot,
      LeiosView.Of(EbBounds.zero, Praos2.CommitteeSeats.Seated(seats), q)
    )
    for
      claims <- Ref.of[IO, LeiosValidClaims](LeiosValidClaims.empty)
      traced <- Ref.of[IO, Vector[log.NodeEvent]](Vector.empty)
      arrival = LeiosClaimCheck.arrival[IO](
        LeiosClaimCheck.precheck[IO, Option[Unit]](
          claims,
          IO.pure(VolatileChain(2160, Anchor(None, None), Vector.empty)),
          _ => IO.pure(None),
          (c, q) => IO.pure(LeiosCertification.tipCommittee(c, q)),
          IO.pure(_ => None)
        ),
        event => traced.update(_ :+ event)
      )
      refused <- arrival(header, certifyingBytes, parentAt(above))
      admitted <- arrival(header, certifyingBytes, parentAt(quorum))
      events <- traced.get
    yield
      assertEquals(header.hash, certifying.header.hash)
      assertEquals(
        refused,
        Some(
          ValidationError(
            header.point,
            BlockFailure.LeiosCert(
              LeiosCertRejection.Invalid(VerificationError.InsufficientWeight(weight))
            )
          )
        )
      )
      assertEquals(admitted, None)
      assertEquals(
        events,
        Vector(
          log.NodeEvent.LeiosClaimNotRecorded(
            header.slot,
            header.hash,
            LeiosClaimCheck.Outcome.Decided(
              LeiosValidClaims.Verdict.Rejected(
                LeiosValidClaims.Rejection.InvalidCertificate(
                  rbHash(parentRef.hash),
                  VerificationError.InsufficientWeight(weight)
                )
              )
            )
          ),
          log.NodeEvent.LeiosValidClaim(header.slot, header.hash, parentRef.slot, parentRef.hash, 1)
        )
      )

  // the forger's decision on the parent and the block it assembles of it (`decideLeiosCertify`,
  // `mkBody`, `mkHeader`: ouroboros-consensus d6856cd1 `NodeKernel/Forge.hs`,
  // `Shelley/Ledger/Forge.hs`): what the fixtures hold of 24,193 is reproduced; its KES
  // signature, the leader proof and the endorser block it announces (whose transactions the
  // fixtures do not hold) are the recorded ones, not made here
  test("the forger's decision on the parent and its body reproduce block 24,193, byte for byte") {
    type F[A] = Either[Fatal, A]
    given Raise[F, StorageError] = new Raise[F, StorageError]:
      def functor = cats.Functor[F]
      def raise[E <: StorageError, A](e: E): F[A] = Left(Fatal.Storage(e))
    val raw = certifyingBytes
    val header = certifying.header
    val parentRef = BlockRef(BigInt(505468), toParent.last.hash, BigInt(24192))
    val nes: NewEpochState[Dijkstra] = anchor.ledger(None).toOption.flatten match
      case Some(i: InEra.Of[e]) =>
        i.era match
          case ShelleyBasedEra.SDijkstra => i.read.nes.fold(e => fail(e.toString), identity)
          case other                     => fail(s"not in Dijkstra: $other")
      case other => fail(s"no Shelley-based ledger: $other")
    // the vote state holds the recorded certificate for the parent, the store the closure
    val certifyingSource = new LeiosCertifying[F, MirrorState]:
      def closureHeld(point: EbPoint)(using Raise[F, StorageError]): F[Boolean] = Right(true)
      def certificate(rb: RbHash): F[Option[Certificate]] =
        Right(Option.when(Some(rb.bytes) == header.prevHash)(cert))
      def closed(
          chain: MirrorState,
          t: Option[BlockRef],
          p: NewEpochState[Dijkstra],
          point: EbPoint,
          slot: BigInt
      )(using Raise[F, StorageError]): F[Either[NodeError, NewEpochState[Dijkstra]]] =
        Right(Right(p))
    // the parent's ledger state is 24,189's within its epoch for what the decision reads of it:
    // the parameters, and so the certification gap
    val parentOf = DijkstraParent(
      anchor,
      Some(parentRef),
      nes,
      nes,
      LeiosCertification.announcement(ChainDepState.Praos2(parent))
    )
    val point = parentOf.announced.getOrElse(fail("the parent announced nothing"))
    assertEquals(
      DijkstraForge.decide[F, MirrorState](
        header.slot,
        BigInt(setup.geometry.slotLengthMillis),
        parentOf,
        certifyingSource
      ),
      Right(CertifyDecision.Certify(cert, point))
    )
    // a slot short of the testnet's gap of 14 slots, too early
    assertEquals(
      DijkstraForge.decide[F, MirrorState](
        point.slot.toBigInt + 13,
        BigInt(setup.geometry.slotLengthMillis),
        parentOf,
        certifyingSource
      ),
      Right(
        CertifyDecision.TooEarly(
          point,
          xyz.kd5ujc.scarab.protocol.LeiosWord.Word64.fromUnsigned(point.slot.toBigInt.toLong + 14)
        )
      )
    )
    val body = BlockBuilder.Assembly.dijkstra(Vector.empty, Some(cert), None) match
      case BlockBuilder.Assembly.InDijkstra(b, _) => b
      case other                                  => fail(s"not a Dijkstra body: $other")
    assertEquals(body.size, certifying.bodySize)
    assertEquals(body.hash, header.bodyHash)
    val headerBody = BlockBuilder.leiosHeaderBody(
      header.blockNo,
      header.slot,
      header.prevHash,
      header.issuerVkey,
      header.vrfVkey,
      header.vrf,
      body,
      header.leios.announcement,
      header.opCert,
      (header.leios.versionInfo.highestSupportedMajor, header.leios.versionInfo.softwareTag)
    )
    assertEquals(headerBody.encode, header.signable)
    assertEquals(
      LeiosBlock.encode(LeiosHeader.signed(headerBody.encode, header.kesSignature), body.encode),
      raw
    )
  }
end LeiosCertificateFixtureSuite
