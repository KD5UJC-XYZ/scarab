// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.crypto.bls

import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.crypto.bls.BlsFixtures.{key, rbHash, right}
import xyz.kd5ujc.scarab.crypto.bls.DingoFnDsaVoteVectors as V
import xyz.kd5ujc.scarab.crypto.pq.{PqAlgorithm, PqKind, PqObject}
import xyz.kd5ujc.scarab.crypto.pq.jvm.FnDsaSign

/** FN-DSA-512 votes and certificates against the vectors Dingo's own code wrote
  * ([[DingoFnDsaVoteVectors]]): the keys, the signatures and the certificates are Dingo's bytes,
  * and each of its verdicts on an edited vote list or key registration is this node's.
  */
class FnDsaVotesSuite extends munit.FunSuite:
  private def signingKey(seed: Bytes): FnDsaVotes.SigningKey = right(
    FnDsaVotes.SigningKey.fromSeed(seed)
  )
  private def entropy(bytes: Bytes): FnDsaSign.Entropy =
    FnDsaSign.Entropy.fromBytes(bytes).getOrElse(fail(s"not 40 bytes of entropy: ${bytes.size}"))
  private def entropy(n: Int): FnDsaSign.Entropy = entropy(
    Bytes.wrap(Array.fill[Byte](40)(n.toByte))
  )
  private def seat(i: Int): SeatId = right(SeatId.fromInt(i))
  private def hashOf(b: Bytes): RbHash = RbHash.fromBytes(b).getOrElse(fail("not 32 bytes"))
  private def signature(b: Bytes): PqObject =
    PqObject.signature(b).getOrElse(fail("no signature object"))
  private val one: Weight = right(Weight.fromNatural(BigInt(1)).toRight("weight"))

  private lazy val seatKeys: Vector[FnDsaVotes.SigningKey] =
    Vector.tabulate(3)(i => signingKey(V.seatSeed(i)))

  /** The committee of the vote-list cases: three seats of weight one, seat `i` of `seatSeed(i)`. */
  private lazy val three: FnDsaCommittee =
    right(FnDsaCommittee.honoured(seatKeys.map(k => FnDsaSeat(one, Some(k.publicKey)))))

  /** The certificate of the two byte strings of a block body's `leios_certificate`. */
  private def certificate(signers: Bytes, list: Bytes): Either[BlsError, Certificate] =
    CertificateSignature
      .decoded(list)
      .map(Certificate(Signers.fromBytesUnbounded(signers), _))

  test("the domains are Dingo's") {
    assertEquals(FnDsaVotes.VoteDomain, V.voteDomain)
    assertEquals(FnDsaVotes.KeyProofDomain, V.keyProofDomain)
  }

  test("a voting key made from its seed has the public key object Dingo makes of it") {
    V.keys.foreach(k => assertEquals(signingKey(k.seed).publicKey.bytes, k.publicKey, k.name))
  }

  test("a signature of fixed entropy is the one Dingo's signing makes of it, and verifies") {
    assertEquals(V.fixed.map(_.domain).toSet, Set("vote", "keyProof"))
    V.fixed.foreach { f =>
      val domain = if f.domain == "vote" then FnDsaVotes.VoteDomain else FnDsaVotes.KeyProofDomain
      val key = signingKey(f.seed)
      val ours = right(FnDsaVotes.sign(key, domain, f.message, entropy(f.entropy)))
      assertEquals(ours.encoded, f.signature, f.name)
      assert(FnDsaVotes.verifies(key.publicKey, domain, f.message, f.signature), f.name)
    }
  }

  test("Dingo's registrations are honoured, and so are this node's proofs of the same keys") {
    V.registrations.foreach { r =>
      assertEquals(
        FnDsaVotes.verifiedKey(r.publicKey, r.proof).map(_.bytes),
        Right(r.publicKey),
        r.name
      )
      val key = signingKey(r.seed)
      val ours = right(FnDsaVotes.possessionProof(key, entropy(7)))
      assertEquals(
        FnDsaVotes.verifiedKey(r.publicKey, ours.encoded).map(_.bytes),
        Right(r.publicKey),
        r.name
      )
    }
  }

  test("each key registration Dingo refuses is refused, for the reason it gives") {
    val expected: Map[String, Either[FnDsaVotes.KeyRefusal, Unit]] = Map(
      "valid (seed 00..1f)" -> Right(()),
      "another key's own proof (seed ff x32's registration proof)" ->
        Left(FnDsaVotes.KeyRefusal.ProofInvalid),
      "proof by this key over another key's public key" -> Left(FnDsaVotes.KeyRefusal.ProofInvalid),
      "proof with the vote domain instead of the key-proof domain" ->
        Left(FnDsaVotes.KeyRefusal.ProofInvalid),
      "ML-DSA-44 public key object (alg 0x0001) with its own valid ML-DSA-44 key-proof-domain proof" ->
        Left(FnDsaVotes.KeyRefusal.OtherScheme(PqAlgorithm.MlDsa44)),
      "proof truncated by one byte" -> Left(FnDsaVotes.KeyRefusal.ProofInvalid),
      "proof is a vote-list object" -> Left(FnDsaVotes.KeyRefusal.ProofInvalid)
    )
    assertEquals(
      V.keyCases.map(_.name).toSet,
      expected.keySet + "48 bytes (not an object) as public key, valid proof of seed 00..1f"
    )
    V.keyCases.foreach { c =>
      val ours = FnDsaVotes.verifiedKey(c.publicKey, c.proof)
      assertEquals(ours.isRight, c.accepted, c.name)
      expected.get(c.name) match
        case Some(verdict) => assertEquals(ours.map(_ => ()), verdict, c.name)
        case None =>
          assert(
            ours match
              case Left(FnDsaVotes.KeyRefusal.NotAKey(_)) => true
              case _                                      => false
            ,
            s"${c.name}: $ours"
          )
    }
  }

  test("a vote of Dingo's verifies for its seat, over the bare hash only, and encodes as Dingo's") {
    V.votes.foreach { v =>
      val key = signingKey(v.seed)
      assertEquals(key.publicKey.bytes, v.publicKey)
      val committee = right(
        FnDsaCommittee.honoured(
          Vector.tabulate(v.voter + 1)(i =>
            FnDsaSeat(one, Option.when(i == v.voter)(key.publicKey))
          )
        )
      )
      val vote = Vote(hashOf(v.rbHash), seat(v.voter), VoteSignature.Pq(signature(v.signature)))
      assertEquals(Vote.verify(committee, vote), Right(one))
      assertEquals(vote.encode, v.voteCbor)
      val cborForm = Bytes.wrap(Array[Byte](0x58, 0x20)) ++ v.rbHash
      assert(!FnDsaVotes.verifiesVote(key.publicKey, cborForm, v.signature))
      val other = vote.copy(announcingRbHash = rbHash(99))
      assertEquals(Vote.verify(committee, other), Left(BlsError.SignatureInvalid))
    }
  }

  test("a vote this node signs verifies as Dingo's do, and not for another seat's key") {
    val hash = rbHash(5)
    val vote = right(FnDsaVotes.vote(seatKeys(1), seat(1), hash, entropy(3)))
    assertEquals(Vote.verify(three, vote), Right(one))
    assertEquals(Vote.verify(three, vote.copy(voter = seat(2))), Left(BlsError.SignatureInvalid))
    assertEquals(
      Vote.verify(three, vote.copy(voter = seat(3))),
      Left(BlsError.SignerNotInCommittee(seat(3)))
    )
  }

  test("a vote of one scheme does not verify in a committee of the other") {
    val (sk, vk) = key(11)
    val hash = rbHash(6)
    val bls = right(Vote.sign(sk, seat(0), hash))
    assertEquals(Vote.verify(three, bls), Left(BlsError.SignatureInvalid))
    val blsCommittee =
      right(Committee.fromSeats(Vector((one, Some((vk, right(MinSig.provePossession(sk))))))))
    val pq = right(FnDsaVotes.vote(seatKeys(0), seat(0), hash, entropy(4)))
    assertEquals(Vote.verify(blsCommittee, pq), Left(BlsError.SignatureInvalid))
    assertEquals(Vote.verify(blsCommittee, bls), Right(one))
  }

  test(
    "each certificate of Dingo's verifies for its committee, and this node lists its votes alike"
  ) {
    assertEquals(V.certificates.map(_.committeeSize), Vector(3, 9, 900))
    V.certificates.foreach { c =>
      val n = c.committeeSize
      assert(c.overHash && !c.overCbor, s"Dingo's certificate of $n seats is over the bare hash")
      val voters = c.voters.map(v => v.voter -> signingKey(v.seed)).toMap
      // the 900 seats but the signers' have no key here: only the signers' keys are read
      val committee = right(
        FnDsaCommittee.honoured(
          Vector.tabulate(n)(i =>
            FnDsaSeat(
              one,
              voters
                .get(i)
                .map(_.publicKey)
                .orElse(Option.when(n < 900)(signingKey(V.seatSeed(i)).publicKey))
            )
          )
        )
      )
      val ours = right(
        Certificate.ofVotes(
          committee,
          c.voters.map(v => seat(v.voter) -> VoteSignature.Pq(signature(v.signature))).toMap
        )
      )
      assertEquals(ours.signers.bytes, c.signers, s"$n seats")
      assertEquals(ours.signature.bytes, c.voteList, s"$n seats")
      assertEquals(ours.encode, c.cbor, s"$n seats")
      val theirs = right(certificate(c.signers, c.voteList))
      val weight = c.voters.foldLeft(Weight.zero)((a, _) => a + one)
      val hash = hashOf(c.rbHash)
      assertEquals(Certificate.verify(committee, weight, hash, theirs), Right(weight), s"$n seats")
      assertEquals(
        Certificate.verify(committee, weight, rbHash(1), theirs),
        Left(VerificationError.InvalidSignature),
        s"$n seats, another hash"
      )
      assertEquals(
        Certificate.verify(committee, weight + one, hash, theirs),
        Left(VerificationError.InsufficientWeight(weight)),
        s"$n seats, more weight required"
      )
    }
  }

  test(
    "a certificate whose votes are all over the hash's CBOR verifies; one of both messages does not"
  ) {
    val hash = rbHash(7)
    val cborForm = Bytes.wrap(Array[Byte](0x58, 0x20)) ++ hash.bytes
    def over(i: Int, message: Bytes): VoteSignature =
      VoteSignature.Pq(
        right(FnDsaVotes.sign(seatKeys(i), FnDsaVotes.VoteDomain, message, entropy(i)))
      )
    val cbor = right(
      Certificate.ofVotes(three, Map(seat(0) -> over(0, cborForm), seat(2) -> over(2, cborForm)))
    )
    assertEquals(Certificate.verify(three, one + one, hash, cbor), Right(one + one))
    val mixed = right(
      Certificate.ofVotes(three, Map(seat(0) -> over(0, cborForm), seat(2) -> over(2, hash.bytes)))
    )
    assertEquals(
      Certificate.verify(three, one, hash, mixed),
      Left(VerificationError.InvalidSignature)
    )
  }

  test("a signer of a keyless seat is refused before any signature is checked") {
    val hash = rbHash(8)
    val keyless = right(
      FnDsaCommittee.honoured(
        Vector(
          FnDsaSeat(one, Some(seatKeys(0).publicKey)),
          FnDsaSeat(one, None),
          FnDsaSeat(one, None)
        )
      )
    )
    val vote = right(FnDsaVotes.vote(seatKeys(1), seat(1), hash, entropy(1)))
    val cert = right(Certificate.ofVotes(three, Map(seat(1) -> vote.signature)))
    assertEquals(
      Certificate.verify(keyless, Weight.zero, hash, cert),
      Left(VerificationError.SignerWithoutKey(cats.data.NonEmptyVector.one(seat(1))))
    )
  }

  test("the certificate of one scheme does not verify for a committee of the other") {
    val (sk, vk) = key(12)
    val hash = rbHash(9)
    val blsCommittee =
      right(Committee.fromSeats(Vector((one, Some((vk, right(MinSig.provePossession(sk))))))))
    val bls = right(
      Certificate.aggregate(blsCommittee, Map(seat(0) -> right(MinSig.sign(sk, hash.signable))))
    )
    val oneSeat =
      right(FnDsaCommittee.honoured(Vector(FnDsaSeat(one, Some(seatKeys(0).publicKey)))))
    assertEquals(
      Certificate.verify(oneSeat, one, hash, bls),
      Left(VerificationError.MalformedVoteList(VoteListFault.NotAVoteList))
    )
    val pq = right(FnDsaVotes.vote(seatKeys(0), seat(0), hash, entropy(2)))
    val list = right(Certificate.ofVotes(oneSeat, Map(seat(0) -> pq.signature)))
    assertEquals(
      Certificate.verify(blsCommittee, one, hash, list),
      Left(VerificationError.InvalidSignature)
    )
    assertEquals(
      Certificate.ofVotes(oneSeat, Map(seat(0) -> VoteSignature.Bls(BlsOnly.signature(bls)))),
      Left(BlsError.SignatureInvalid)
    )
  }

  test(
    "a vote list is not made of no votes, of a seat outside the committee or of a KES signature"
  ) {
    val hash = rbHash(10)
    val vote = right(FnDsaVotes.vote(seatKeys(0), seat(0), hash, entropy(5)))
    val pq = vote.signature match
      case VoteSignature.Pq(o)  => o
      case VoteSignature.Bls(_) => fail("a BLS vote")
    assertEquals(FnDsaVotes.listed(three, Map.empty), Left(BlsError.NoSigners))
    assertEquals(
      FnDsaVotes.listed(three, Map(seat(3) -> pq)),
      Left(BlsError.SignerNotInCommittee(seat(3)))
    )
    val kes = right(
      PqObject.of(PqAlgorithm.Sum6KesFnDsa512, PqKind.Signature, Bytes.wrap(new Array[Byte](2780)))
    )
    assertEquals(FnDsaVotes.listed(three, Map(seat(0) -> kes)), Left(BlsError.SignatureInvalid))
  }

  /** What this node makes of a vote-list case: the voters it reads and whether they verify, or why
    * it refuses the list.
    */
  private enum Outcome derives CanEqual:
    case Verified(voters: Vector[Int])
    case Unverified(voters: Vector[Int])
    case Refused(fault: VoteListFault)
    case BadSigners
    case Undecodable

  /** Each vote-list case by name. The three objects that are no CIP-0206 signature object (kind
    * PublicKey, an empty body, version 0x02) are `Undecodable`: this node refuses them where the
    * block is read, Dingo where it validates the certificate.
    */
  private val listOutcomes: Map[String, Outcome] =
    import Outcome.*, VoteListFault.*
    Map(
      "valid: voters 0 and 2" -> Verified(Vector(0, 2)),
      "valid: voters 0, 1 and 2" -> Verified(Vector(0, 1, 2)),
      "truncated entry header: 1 trailing byte" -> Refused(TruncatedEntry),
      "truncated entry header: 2 trailing bytes" -> Refused(TruncatedEntry),
      "truncated entry header: 3 trailing bytes" -> Refused(TruncatedEntry),
      "zero signature length" -> Refused(SignatureLength(0, 0)),
      "signature length past end (671 claimed, 670 present)" -> Refused(SignatureLength(2, 671)),
      "signature length past end (header only, 670 claimed)" -> Refused(SignatureLength(2, 670)),
      "voter id >= committee size" -> Refused(VoterOutOfRange(3)),
      "not ascending" -> Refused(NotAscending(0)),
      "duplicate voter" -> Refused(NotAscending(0)),
      "bitfield sets more seats than listed" -> Refused(CountMismatch(3, 2)),
      "bitfield sets fewer seats than listed" -> Refused(CountMismatch(1, 2)),
      "listed voter whose bit is clear (equal counts)" -> Refused(NotSigned(2)),
      "list is a 48-byte BLS signature" -> Refused(NotAVoteList),
      "list is an FN-DSA-512 signature object (alg 0xf001)" -> Refused(NotAVoteList),
      "vote-list alg with kind PublicKey" -> Undecodable,
      "vote-list object with empty body" -> Undecodable,
      "vote-list object with version 0x02" -> Undecodable,
      "padding bit beyond committee size set (seat 7 of a 3-seat bitfield)" -> Verified(
        Vector(0, 2)
      ),
      "signer bitfield one byte too long" -> BadSigners,
      "entry that is 8 bytes, not a signature object" -> Unverified(Vector(0, 2)),
      "entry that is an ML-DSA-44 signature object" -> Unverified(Vector(0, 2)),
      "entry signed by another key (seat 1's key at seat 2)" -> Unverified(Vector(0, 2)),
      "entry with one bit flipped in the last byte" -> Unverified(Vector(0, 2))
    )

  private def outcome(c: V.ListCase): Outcome =
    certificate(c.signers, c.list) match
      case Left(_) => Outcome.Undecodable
      case Right(cert) =>
        val hash = hashOf(Bytes.wrap(Array.tabulate[Byte](32)(i => (0x10 + i).toByte)))
        val read = cert.signers
          .members(three.size)
          .map(members =>
            FnDsaVotes.entries(cert.signature, three.size, members).map(_.map(_._1.index))
          )
        (read, Certificate.verify(three, Weight.zero, hash, cert)) match
          case (None, Left(VerificationError.MalformedSigners)) => Outcome.BadSigners
          case (Some(Left(fault)), Left(VerificationError.MalformedVoteList(f))) if f == fault =>
            Outcome.Refused(fault)
          case (Some(Right(voters)), Right(_)) => Outcome.Verified(voters)
          case (Some(Right(voters)), Left(VerificationError.InvalidSignature)) =>
            Outcome.Unverified(voters)
          case other => fail(s"${c.name}: the list and its verdict disagree: $other")

  test("each vote-list case has Dingo's verdict, and each list Dingo reads has its voters here") {
    assertEquals(V.listCases.map(_.name).toSet, listOutcomes.keySet)
    V.listCases.foreach { c =>
      val ours = outcome(c)
      assertEquals(ours, listOutcomes(c.name), c.name)
      ours match
        case Outcome.Verified(voters) =>
          assert(c.accepted, s"${c.name}: Dingo refuses it")
          assertEquals(c.decoded, Some(voters), c.name)
        case Outcome.Unverified(voters) =>
          assertEquals(c.verifies, Some(false), c.name)
          assertEquals(c.decoded, Some(voters), c.name)
        case Outcome.Refused(_) | Outcome.Undecodable =>
          assertEquals(c.decoded, None, c.name)
        case Outcome.BadSigners =>
          assert(c.prefiltered, s"${c.name}: Dingo reads its bitfield")
      val verified = ours match
        case Outcome.Verified(_) => true
        case Outcome.Unverified(_) | Outcome.Refused(_) | Outcome.BadSigners |
            Outcome.Undecodable =>
          false
      assertEquals(verified, c.accepted, c.name)
    }
  }

  test("a certificate's CBOR is its bitfield and its vote list, a signature object of the list") {
    V.certificates.foreach { c =>
      val fields = right(Wire.array(c.cbor, 2))
      assertEquals(
        (right(Wire.bytes(fields, 0)), right(Wire.bytes(fields, 1))),
        (c.signers, c.voteList)
      )
      val read = right(CertificateSignature.decoded(c.voteList)) match
        case CertificateSignature.Pq(o)  => Some((o.algorithm, o.kind))
        case CertificateSignature.Bls(_) => None
      assertEquals(read, Some((PqAlgorithm.FnDsa512VoteList, PqKind.Signature)))
    }
  }
