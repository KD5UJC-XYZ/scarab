// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.storage

import java.nio.file.{Files, Path}
import munit.ScalaCheckSuite
import org.scalacheck.{Arbitrary, Gen}
import org.scalacheck.Prop.forAll
import xyz.kd5ujc.scarab.codec.{Bytes, Cbor, Node, Rational, Value as CborValue}
import xyz.kd5ujc.scarab.ledger.{
  Anchor,
  Block,
  Certificate,
  Credential,
  DRep,
  DecodeField,
  DecoderVersion,
  LedgerDecodeError,
  PoolParams,
  PoolRelay,
  PoolRelays,
  RelayPort,
  RewardAccount,
  Ipv4,
  Ipv6
}
import xyz.kd5ujc.scarab.ledger.era.{
  ConwayDelegCert,
  ConwayGovCert,
  Delegatee,
  EraTxError,
  PoolCert
}
import xyz.kd5ujc.scarab.ledger.era.conway.{ConwayTxBody, ConwayTxCert}
import xyz.kd5ujc.scarab.ledger.rules.Convert
import xyz.kd5ujc.scarab.ledger.state.{
  ColdCommittee,
  Coin,
  DRepRole,
  EpochNo,
  HotCommittee,
  PoolMetadata,
  PoolParamsBlsKey,
  ProtVer,
  StakePool,
  Staking,
  Word64
}
import xyz.kd5ujc.scarab.models.runtime.{Codec, ConstraintViolation}
import xyz.kd5ujc.scarab.protocol.{Era, StateLayout}
import xyz.kd5ujc.scarab.storage.haskell.state.{ConwayCodecs, Record}

/** Compatibility coverage for the frozen `ConwayCodecs.certificate` and `ConwayCodecs.certificates`
  * encoders, verifying them against native `ConwayTxCert` / `ConwayTxBody` decoding, reference
  * framing, and domain refusals. Lives outside `GOLDEN_SUITES` and `PREVIOUS_VERSION_SUITE` and
  * inside `FORMAT_CHANGE_PATHS` so a separate storage PR can drop those frozen certificate codecs
  * cleanly under FMT-1.
  */
class ConwayCertificateCodecCompatSuite extends ScalaCheckSuite:
  private given ProtVer = ProtVer(Word64.fromUnsigned(9), Word64.zero)
  private val version = DecoderVersion.of(Era.Conway)

  private def hex(s: String): Bytes =
    Bytes.fromHex(s.filterNot(_.isWhitespace)).fold(e => fail(e.toString), identity)

  private def node(b: Bytes): Node =
    Cbor.decode(b, Cbor.Limits.Unbounded).fold(e => fail(e.toString), identity)

  private def written[A](codec: Codec[A])(a: A): Bytes =
    codec.write(a).fold(v => fail(s"refused: $v"), identity)

  private def same(expected: String)(actual: Bytes): Unit =
    assertEquals(actual.hex, expected.filterNot(_.isWhitespace))

  private def body(key: String, item: Bytes): Either[LedgerDecodeError, ConwayTxBody] =
    ConwayTxBody
      .decode(hex(s"a4 00 80 01 80 02 00 $key") ++ item, StateLayout.Node11_1)
      .left
      .map {
        case EraTxError.Decode(cause) => cause
        case other                    => fail(s"unexpected era error: $other")
      }

  private def toConwayTxCert(cert: Certificate): ConwayTxCert =
    import ConwayDelegCert.{
      ConwayDelegCert as DelegCert,
      ConwayRegCert,
      ConwayRegDelegCert,
      ConwayUnRegCert
    }
    import ConwayGovCert.*
    import ConwayTxCert.*
    import Delegatee.*
    import PoolCert.*
    def cred[R <: xyz.kd5ujc.scarab.ledger.state.KeyRole](c: Credential) =
      Convert.credential[R](c).fold(e => fail(e.toString), identity)
    def key28[R <: xyz.kd5ujc.scarab.ledger.state.KeyRole](b: Bytes) =
      Convert.keyHash[R](b).fold(e => fail(e.toString), identity)
    def sdrep(d: DRep) = Convert.drep(d).fold(e => fail(e.toString), identity)
    cert match
      case Certificate.Register(c, None) =>
        ConwayTxCertDeleg(ConwayRegCert(cred[Staking](c), None))
      case Certificate.Register(c, Some(d)) =>
        ConwayTxCertDeleg(ConwayRegCert(cred[Staking](c), Some(Coin(d))))
      case Certificate.Unregister(c, None) =>
        ConwayTxCertDeleg(ConwayUnRegCert(cred[Staking](c), None))
      case Certificate.Unregister(c, Some(d)) =>
        ConwayTxCertDeleg(ConwayUnRegCert(cred[Staking](c), Some(Coin(d))))
      case Certificate.Delegate(c, Some(p), None, None) =>
        ConwayTxCertDeleg(DelegCert(cred[Staking](c), DelegStake(key28[StakePool](p))))
      case Certificate.Delegate(c, None, Some(d), None) =>
        ConwayTxCertDeleg(DelegCert(cred[Staking](c), DelegVote(sdrep(d))))
      case Certificate.Delegate(c, Some(p), Some(d), None) =>
        ConwayTxCertDeleg(
          DelegCert(cred[Staking](c), DelegStakeVote(key28[StakePool](p), sdrep(d)))
        )
      case Certificate.Delegate(c, Some(p), None, Some(d)) =>
        ConwayTxCertDeleg(
          ConwayRegDelegCert(cred[Staking](c), DelegStake(key28[StakePool](p)), Coin(d))
        )
      case Certificate.Delegate(c, None, Some(d), Some(dep)) =>
        ConwayTxCertDeleg(ConwayRegDelegCert(cred[Staking](c), DelegVote(sdrep(d)), Coin(dep)))
      case Certificate.Delegate(c, Some(p), Some(d), Some(dep)) =>
        ConwayTxCertDeleg(
          ConwayRegDelegCert(
            cred[Staking](c),
            DelegStakeVote(key28[StakePool](p), sdrep(d)),
            Coin(dep)
          )
        )
      case Certificate.Delegate(_, None, None, _) =>
        fail(s"unexpected delegatee-less certificate: $cert")
      case Certificate.RegisterPool(p) =>
        val md = p.metadata.map(b =>
          PoolMetadata.read(b, version, StateLayout.Node11_1).fold(e => fail(e.toString), identity)
        )
        val params = Convert
          .stakePoolParams(p, PoolParamsBlsKey.Node11_1, md)
          .fold(e => fail(e.toString), identity)
        ConwayTxCertPool(RegPool(params))
      case Certificate.RetirePool(p, epoch) =>
        ConwayTxCertPool(
          RetirePool(
            key28[StakePool](p),
            EpochNo.fromBigInt(epoch).fold(e => fail(e.toString), identity)
          )
        )
      case Certificate.CommitteeAuthorize(cold, hot) =>
        ConwayTxCertGov(
          ConwayAuthCommitteeHotKey(cred[ColdCommittee](cold), cred[HotCommittee](hot))
        )
      case Certificate.CommitteeResign(cold, a) =>
        ConwayTxCertGov(ConwayResignCommitteeColdKey(cred[ColdCommittee](cold), a))
      case Certificate.RegisterDRep(c, d, a) =>
        ConwayTxCertGov(ConwayRegDRep(cred[DRepRole](c), Coin(d), a))
      case Certificate.UnregisterDRep(c, r) =>
        ConwayTxCertGov(ConwayUnRegDRep(cred[DRepRole](c), Coin(r)))
      case Certificate.UpdateDRep(c, a) =>
        ConwayTxCertGov(ConwayUpdateDRep(cred[DRepRole](c), a))
      case other @ (Certificate.GenesisDelegate(_, _, _) | Certificate.MoveRewards(_, _)) =>
        fail(s"non-Conway certificate: $other")

  private def fromConwayTxCert(cert: ConwayTxCert): Certificate =
    import ConwayDelegCert.{
      ConwayDelegCert as DelegCert,
      ConwayRegCert,
      ConwayRegDelegCert,
      ConwayUnRegCert
    }
    import ConwayGovCert.*
    import ConwayTxCert.*
    import Delegatee.*
    import PoolCert.*
    cert match
      case ConwayTxCertDeleg(ConwayRegCert(c, d)) =>
        Certificate.Register(Convert.back(c), d.map(_.value))
      case ConwayTxCertDeleg(ConwayUnRegCert(c, r)) =>
        Certificate.Unregister(Convert.back(c), r.map(_.value))
      case ConwayTxCertDeleg(DelegCert(c, DelegStake(p))) =>
        Certificate.Delegate(Convert.back(c), Some(p.bytes), None, None)
      case ConwayTxCertDeleg(DelegCert(c, DelegVote(d))) =>
        Certificate.Delegate(Convert.back(c), None, Some(Convert.drepBack(d)), None)
      case ConwayTxCertDeleg(DelegCert(c, DelegStakeVote(p, d))) =>
        Certificate.Delegate(Convert.back(c), Some(p.bytes), Some(Convert.drepBack(d)), None)
      case ConwayTxCertDeleg(ConwayRegDelegCert(c, DelegStake(p), d)) =>
        Certificate.Delegate(Convert.back(c), Some(p.bytes), None, Some(d.value))
      case ConwayTxCertDeleg(ConwayRegDelegCert(c, DelegVote(v), d)) =>
        Certificate.Delegate(Convert.back(c), None, Some(Convert.drepBack(v)), Some(d.value))
      case ConwayTxCertDeleg(ConwayRegDelegCert(c, DelegStakeVote(p, v), d)) =>
        Certificate.Delegate(
          Convert.back(c),
          Some(p.bytes),
          Some(Convert.drepBack(v)),
          Some(d.value)
        )
      case ConwayTxCertPool(RegPool(p)) =>
        Certificate.RegisterPool(Convert.poolParamsBack(p))
      case ConwayTxCertPool(RetirePool(p, epoch)) =>
        Certificate.RetirePool(p.bytes, epoch.toBigInt)
      case ConwayTxCertGov(ConwayAuthCommitteeHotKey(cold, hot)) =>
        Certificate.CommitteeAuthorize(Convert.back(cold), Convert.back(hot))
      case ConwayTxCertGov(ConwayResignCommitteeColdKey(cold, a)) =>
        Certificate.CommitteeResign(Convert.back(cold), a)
      case ConwayTxCertGov(ConwayRegDRep(c, d, a)) =>
        Certificate.RegisterDRep(Convert.back(c), d.value, a)
      case ConwayTxCertGov(ConwayUnRegDRep(c, r)) =>
        Certificate.UnregisterDRep(Convert.back(c), r.value)
      case ConwayTxCertGov(ConwayUpdateDRep(c, a)) =>
        Certificate.UpdateDRep(Convert.back(c), a)

  // ---------------------------------------------------------------------- generators

  private def bytesOf(n: Int): Gen[Bytes] =
    Gen.listOfN(n, Arbitrary.arbitrary[Byte]).map(bs => Bytes.fromArray(bs.toArray))
  private val hash28 = bytesOf(28)
  private val hash32 = bytesOf(32)
  private val word64: Gen[BigInt] = Gen.choose(BigInt(0), (BigInt(1) << 64) - 1)
  private val credential: Gen[Credential] =
    Gen.oneOf(hash28.map(Credential.Key(_)), hash28.map(Credential.Script(_)))
  private val drep: Gen[DRep] = Gen.oneOf(
    credential.map(DRep.Registered(_)),
    Gen.const(DRep.AlwaysAbstain),
    Gen.const(DRep.AlwaysNoConfidence)
  )
  private val text: Gen[String] = Gen.choose(0, 64).flatMap(Gen.stringOfN(_, Gen.alphaNumChar))
  private val anchor: Gen[Anchor] = Gen.zip(text, hash32).map(Anchor(_, _))
  private val account: Gen[RewardAccount] =
    Gen.zip(Gen.oneOf(0, 1), credential).map(RewardAccount(_, _))
  private val unit: Gen[Rational] =
    Gen.choose(1L, 1000000L).flatMap(d => Gen.choose(0L, d).map(n => Rational(n, d)))

  private val relay: Gen[PoolRelay] =
    val port = Gen.option(Gen.choose(0, 65535)).map(_.flatMap(RelayPort.fromInt))
    val ipv4 = Arbitrary.arbitrary[Int].map(Ipv4(_))
    val ipv6 = Gen.zip(Arbitrary.arbitrary[Long], Arbitrary.arbitrary[Long]).map(Ipv6(_, _))
    Gen.oneOf(
      Gen.zip(port, Gen.option(ipv4), Gen.option(ipv6)).map(PoolRelay.SingleHostAddr(_, _, _)),
      Gen.zip(port, text.suchThat(_.nonEmpty)).map(PoolRelay.SingleHostName(_, _)),
      text.suchThat(_.nonEmpty).map(PoolRelay.MultiHostName(_))
    )

  private val metadataItem = Record.of[(String, Bytes)]((Codec.text, Codec.bytes))

  private def pool(relays: Gen[Vector[PoolRelay]]): Gen[PoolParams] =
    for
      operator <- hash28
      vrf <- hash32
      pledge <- word64
      cost <- word64
      margin <- unit
      reward <- account
      owners <- Gen.listOf(hash28).map(_.take(4).toSet)
      rs <- relays
      metadata <- Gen.option(Gen.zip(text, hash32).map(metadataItem.encodeUnchecked))
    yield PoolParams(
      operator,
      vrf,
      pledge,
      cost,
      margin,
      reward,
      owners,
      if rs.isEmpty then Bytes.empty else PoolRelays.encode(rs),
      metadata
    )

  private val certificate: Gen[Certificate] =
    import Certificate.*
    Gen.oneOf(
      credential.map(Register(_, None)),
      credential.map(Unregister(_, None)),
      Gen.zip(credential, hash28).map((c, p) => Delegate(c, Some(p), None, None)),
      pool(Gen.choose(0, 3).flatMap(Gen.listOfN(_, relay)).map(_.toVector)).map(RegisterPool(_)),
      Gen.zip(hash28, word64).map(RetirePool(_, _)),
      Gen.zip(credential, word64).map((c, d) => Register(c, Some(d))),
      Gen.zip(credential, word64).map((c, d) => Unregister(c, Some(d))),
      Gen.zip(credential, drep).map((c, d) => Delegate(c, None, Some(d), None)),
      Gen.zip(credential, hash28, drep).map((c, p, d) => Delegate(c, Some(p), Some(d), None)),
      Gen.zip(credential, hash28, word64).map((c, p, d) => Delegate(c, Some(p), None, Some(d))),
      Gen.zip(credential, drep, word64).map((c, v, d) => Delegate(c, None, Some(v), Some(d))),
      Gen
        .zip(credential, hash28, drep, word64)
        .map((c, p, v, d) => Delegate(c, Some(p), Some(v), Some(d))),
      Gen.zip(credential, credential).map(CommitteeAuthorize(_, _)),
      Gen.zip(credential, Gen.option(anchor)).map(CommitteeResign(_, _)),
      Gen.zip(credential, word64, Gen.option(anchor)).map(RegisterDRep(_, _, _)),
      Gen.zip(credential, word64).map(UnregisterDRep(_, _)),
      Gen.zip(credential, Gen.option(anchor)).map(UpdateDRep(_, _))
    )

  // ---------------------------------------------------------------------- read back by the ledger

  property("a certificate is read back by Conway's certificate decoder as itself") {
    forAll(certificate) { c =>
      ConwayTxCert.decode(node(written(ConwayCodecs.certificate)(c)), StateLayout.Node11_1) ==
        Right(toConwayTxCert(c))
    }
  }

  property("the certificates of a body are read back by the body decoder, in their order") {
    forAll(Gen.nonEmptyListOf(certificate).map(_.toVector.distinct)) { cs =>
      body("04", written(ConwayCodecs.certificates)(cs)).map(_.certs.toVector) ==
        Right(cs.map(toConwayTxCert))
    }
  }

  // ---------------------------------------------------------------------- framing, order, tags

  private val key = "11" * 28
  private val cred = s"8200581c$key"

  test("a certificate is its tag and fields in a definite array, as the reference writes each") {
    import Certificate.*
    val c = Credential.Key(hex(key))
    val pool = hex("22" * 28)
    val a = Anchor("u", hex("33" * 32))
    val cases = Vector(
      Register(c, None) -> s"8200 $cred",
      Unregister(c, None) -> s"8201 $cred",
      Delegate(c, Some(pool), None, None) -> s"8302 $cred 581c${"22" * 28}",
      RetirePool(pool, 300) -> s"8304 581c${"22" * 28} 19012c",
      Register(c, Some(2000000)) -> s"8307 $cred 1a001e8480",
      Unregister(c, Some(2000000)) -> s"8308 $cred 1a001e8480",
      Delegate(c, None, Some(DRep.AlwaysAbstain), None) -> s"8309 $cred 8102",
      Delegate(c, Some(pool), Some(DRep.AlwaysNoConfidence), None) ->
        s"840a $cred 581c${"22" * 28} 8103",
      Delegate(c, Some(pool), None, Some(5)) -> s"840b $cred 581c${"22" * 28} 05",
      Delegate(c, None, Some(DRep.Registered(c)), Some(5)) -> s"840c $cred $cred 05",
      Delegate(c, Some(pool), Some(DRep.AlwaysAbstain), Some(5)) ->
        s"850d $cred 581c${"22" * 28} 8102 05",
      CommitteeAuthorize(c, Credential.Script(hex(key))) -> s"830e $cred 8201581c$key",
      CommitteeResign(c, None) -> s"830f $cred f6",
      RegisterDRep(c, 7, Some(a)) -> s"8410 $cred 07 82 6175 5820${"33" * 32}",
      UnregisterDRep(c, 7) -> s"8311 $cred 07",
      UpdateDRep(c, None) -> s"8312 $cred f6"
    )
    cases.foreach((cert, bytes) => same(bytes)(written(ConwayCodecs.certificate)(cert)))
  }

  test("a certificate Conway has no constructor of is refused, never written") {
    val c = Credential.Key(hex(key))
    assert(ConwayCodecs.certificate.write(Certificate.Delegate(c, None, None, None)) match {
      case Left(ConstraintViolation(_, _, _, _)) => true
      case _                                     => false
    })
    assert(
      ConwayCodecs.certificate
        .write(Certificate.GenesisDelegate(hex(key), hex(key), hex("00" * 32))) match {
        case Left(ConstraintViolation(_, _, _, _)) => true
        case _                                     => false
      }
    )
  }

  test("a pool registration writes its owners as a tagged set and its relays as their values") {
    val relays = hex("9f 83 01 1a00000bb8 61 61 ff")
    val metadata = hex("82 7f 6161 ff 4100")
    val params = PoolParams(
      hex("01" * 28),
      hex("02" * 32),
      BigInt(1),
      BigInt(340000000),
      Rational(1, 4),
      RewardAccount(0, Credential.Key(hex("03" * 28))),
      Set(hex("05" * 28), hex("04" * 28)),
      relays,
      Some(metadata)
    )
    same(
      s"""8a 03 581c${"01" * 28} 5820${"02" * 32} 01 1a1443fd00 d81e 82 01 04
          581d e0${"03" * 28} d9 0102 82 581c${"04" * 28} 581c${"05" * 28}
          81 83 01 190bb8 6161 82 6161 4100"""
    )(written(ConwayCodecs.certificate)(Certificate.RegisterPool(params)))
  }

  property("a registration of 24 relays writes them indefinite and is read back as itself") {
    forAll(pool(Gen.listOfN(24, relay).map(_.toVector))) { p =>
      val cert = Certificate.RegisterPool(p)
      val bytes = written(ConwayCodecs.certificate)(cert)
      val relays = node(bytes).value match
        case CborValue.Arr(xs) => xs.lift(8).map(_.original.hex.take(2))
        case _                 => None
      relays == Some("9f") &&
      ConwayTxCert.decode(node(bytes), StateLayout.Node11_1) == Right(toConwayTxCert(cert))
    }
  }

  test(
    "an ordered set of certificates is tagged 258 and definite up to 23 elements, indefinite above"
  ) {
    val c = Credential.Key(hex(key))
    def certs(n: Int) = Vector.tabulate(n)(i => Certificate.RetirePool(hex(key), i))
    assert(written(ConwayCodecs.certificates)(certs(23)).hex.startsWith("d9010297"))
    val above = written(ConwayCodecs.certificates)(certs(24)).hex
    assert(above.startsWith("d901029f") && above.endsWith("ff"), above.take(12))
    assert(
      ConwayCodecs
        .certificates(using ProtVer(Word64.fromUnsigned(7), Word64.zero))
        .encodeUnchecked(Vector(Certificate.Register(c, None)))
        .hex
        .startsWith("d9010281")
    )
  }

  test("an ordered set refuses pool certificates equal after decoding relays and metadata") {
    val prefix = s"8a03 581c$key 5820${"22" * 32} 01 02 d81e820104 581de0$key d9010280"
    val relay = "818301190bb86161"
    val metadata = s"8261615820${"33" * 32}"
    val wideRelay = "9f 8301 1a00000bb8 6161 ff"
    val wideMetadata = s"82 780161 5820${"33" * 32}"
    val canonical = hex(prefix + relay + metadata)
    val variants = Vector(
      "relays" -> hex(prefix + wideRelay + metadata),
      "metadata" -> hex(prefix + relay + wideMetadata),
      "relays and metadata" -> hex(prefix + wideRelay + wideMetadata)
    )
    variants.foreach { (label, alternate) =>
      val raw = Vector(canonical, alternate)
      val decoded = raw.map(b =>
        ConwayTxCert.decode(node(b), StateLayout.Node11_1).fold(e => fail(e.toString), identity)
      )
      val certificates = decoded.map(fromConwayTxCert)
      assertNotEquals(certificates(0), certificates(1), s"$label: kept bytes differ")
      certificates.foreach { c =>
        val encoded = written(ConwayCodecs.certificate)(c)
        assertEquals(encoded, canonical, s"$label: reference certificate encoding")
        assertEquals(ConwayTxCert.decode(node(encoded), StateLayout.Node11_1), Right(decoded(0)))
        val singleton = written(ConwayCodecs.certificates)(Vector(c))
        assertEquals(singleton, hex("d9010281") ++ canonical, s"$label: reference OSet encoding")
        assertEquals(body("04", singleton).map(_.certs.toVector), Right(Vector(decoded(0))))
      }
      assertEquals(
        ConwayCodecs.certificates.write(certificates),
        Left(ConstraintViolation("certificates", "each element once", "1 repeated")),
        label
      )
      assertEquals(
        body("04", hex("d9010282") ++ canonical ++ alternate),
        Left(LedgerDecodeError.DuplicateElement(DecodeField.Certificates)),
        s"$label: the production decoder also refuses the repeated value"
      )
    }
  }

  test("by hand, after dataset samples: an indefinite delegation is written definite") {
    val read = ConwayTxCert
      .decode(node(hex(s"9f02 9f01581c${key}ff 581c${"77" * 28} ff")), StateLayout.Node11_1)
      .fold(e => fail(e.toString), identity)
    same(s"83 02 8201581c$key 581c${"77" * 28}")(
      written(ConwayCodecs.certificate)(fromConwayTxCert(read))
    )
  }

  test("a certificate outside the reference's type or duplicated is refused") {
    val short = Credential.Key(Bytes.empty)
    val c = Credential.Key(hex(key))
    val refused = Vector(
      ConwayCodecs.certificate.write(Certificate.Register(short, None)),
      ConwayCodecs.certificate.write(Certificate.Delegate(c, Some(Bytes.empty), None, None)),
      ConwayCodecs.certificate.write(Certificate.Register(c, Some(BigInt(-1)))),
      ConwayCodecs.certificates.write(Vector.fill(2)(Certificate.Register(c, None)))
    )
    refused.zipWithIndex.foreach((r, i) =>
      assert(
        r match {
          case Left(ConstraintViolation(_, _, _, _)) => true
          case _                                     => false
        },
        s"case $i was written: $r"
      )
    )
  }

  test(
    "golden: ConwayCodecs.certificate shares pool field writers and enforces AccountAddress network"
  ) {
    val relayInput = "9f 9f 1801 1a00000bb8 6161 ff ff"
    val relayOutput = "81 83 01 190bb8 6161"
    val metadataInput = s"9f 780175 590020${"33" * 32} ff"
    val metadataOutput = s"82 6175 5820${"33" * 32}"
    val vrf = "5820" + "02" * 32
    val common = "00 00 d81e820102"
    val owners = "d9010280"
    val expected = hex(s"89 581c$key $vrf $common 581de0$key $owners $relayOutput $metadataOutput")
    val params = PoolParams(
      hex(key),
      hex("02" * 32),
      BigInt(0),
      BigInt(0),
      Rational(1, 2),
      RewardAccount(0, Credential.Key(hex(key))),
      Set.empty,
      hex(relayInput),
      Some(hex(metadataInput))
    )
    assertEquals(
      ConwayCodecs.certificate.write(Certificate.RegisterPool(params)),
      Right(hex("8a03") ++ Bytes(expected.value.drop(1))),
      "the state and transaction paths share the same pool field writers"
    )
    val otherNetwork = params.copy(rewardAccount = params.rewardAccount.copy(network = 2))
    assertEquals(
      ConwayCodecs.certificate.write(Certificate.RegisterPool(otherNetwork)),
      Left(ConstraintViolation("AccountAddress", "network 0 or 1", "2"))
    )
  }

  test("the certificates of Preview are written as on chain") {
    val txs = Files
      .readString(Path.of("fixtures/preview/conway-governance.hex"))
      .linesIterator
      .filter(_.nonEmpty)
      .toVector
      .map(s => hex(s))
      .filter(raw => raw.lift(1).exists(_ >= 2))
      .flatMap(raw =>
        Block.decodeShelley(raw).fold(e => fail(e.message), identity) match
          case b: Block.Shelley => b.transactions
          case other            => fail(s"not a Shelley-based block: ${other.era}")
      )
    def fields(raw: Bytes): Map[CborValue, Node] = node(raw).value match
      case CborValue.Map(kvs) => kvs.map((k, v) => k.value -> v).toMap
      case _                  => fail("a map")
    val seen = txs.map { t =>
      val b =
        ConwayTxBody.decode(t.body, StateLayout.Node11_1).fold(e => fail(e.toString), identity)
      val certsField = fields(t.body).get(CborValue.UInt(4))
      certsField.foreach(n =>
        assertEquals(
          written(ConwayCodecs.certificates)(b.certs.toVector.map(fromConwayTxCert)),
          n.original
        )
      )
      certsField.isDefined
    }
    assert(seen.exists(identity), "expected Preview governance transactions with certificates")
  }
