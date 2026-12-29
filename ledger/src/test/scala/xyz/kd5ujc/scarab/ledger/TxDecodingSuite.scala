// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger

import xyz.kd5ujc.scarab.ledger.EraDefaultReaders.*
import xyz.kd5ujc.scarab.codec.Rational
import xyz.kd5ujc.scarab.plutus.ExUnits
import java.nio.file.{Files, Path}
import xyz.kd5ujc.scarab.crypto.Blake2b
import xyz.kd5ujc.scarab.codec.{Bytes, Cbor}
import xyz.kd5ujc.scarab.ledger.era.*
import xyz.kd5ujc.scarab.ledger.era.allegra.AllegraTxCert
import xyz.kd5ujc.scarab.ledger.era.alonzo.{AlonzoTxBody, AlonzoTxCert, AlonzoTxWits}
import xyz.kd5ujc.scarab.ledger.era.babbage.{BabbageTx, BabbageTxBody, BabbageTxCert, BabbageTxWits}
import xyz.kd5ujc.scarab.ledger.era.conway.{ConwayTx, ConwayTxBody, ConwayTxCert, ConwayTxWits}
import xyz.kd5ujc.scarab.ledger.era.mary.MaryTxCert
import xyz.kd5ujc.scarab.ledger.era.shelley.ShelleyTxCert
import xyz.kd5ujc.scarab.ledger.Block as FlatBlock
import xyz.kd5ujc.scarab.protocol.{Era, StateLayout}
import munit.FunSuite
import scala.jdk.CollectionConverters.*

/** Era-parametric transaction decoding over the committed Preview blocks and certificates. */
class TxDecodingSuite extends FunSuite:
  private def txs(path: String): Vector[(FlatBlock.Shelley, EraDecodeRef.Decoded)] =
    Files
      .readAllLines(Path.of(path))
      .asScala
      .toVector
      .filter(_.nonEmpty)
      .map(l => Bytes.fromHex(l).fold(e => fail(e.toString), identity))
      .map(FlatBlock.decodeShelley(_).fold(e => fail(e.message), identity))
      .collect { case b: FlatBlock.Shelley => b }
      .flatMap(b =>
        b.transactions
          .map(t =>
            b -> EraDecodeRef
              .fromBlock(t, b.era)
              .fold(e => fail(s"${b.era} tx: $e"), identity)
          )
      )

  test("Alonzo transactions decode: Byron inputs with bootstrap witnesses, fees, sizes") {
    val rawBlocks =
      (Files.readAllLines(Path.of("fixtures/preview/alonzo-first-20.hex")).asScala ++
        Files.readAllLines(Path.of("fixtures/preview/alonzo-txs.hex")).asScala).toVector
        .filter(_.nonEmpty)
        .map(l => Bytes.fromHex(l).fold(e => fail(e.toString), identity))
        .map(FlatBlock.decodeShelley(_).fold(e => fail(e.message), identity))
        .collect { case b: FlatBlock.Shelley => b }
    val all = rawBlocks.flatMap(b =>
      b.transactions.map(t =>
        era.alonzo.AlonzoTx
          .decode(t, StateLayout.Node11_1)
          .fold(e => fail(s"alonzo tx: $e"), identity)
      )
    )
    assert(all.nonEmpty)
    assert(all.exists(_.wits.bootstrap.nonEmpty))
    assert(all.forall(_.isValid == IsPhase2Valid.Phase2Valid))
    all.foreach { tx =>
      assert(tx.body.fee.value > 0 && tx.sizeTxForFeeCalculation > tx.body.raw.size)
      assertEquals(tx.body.id, Blake2b.hash256.hash(tx.body.raw))
    }
    val pools =
      all.flatMap(_.body.certs).collect {
        case c if c.rep match {
              case ShelleyTxCertRep.ShelleyTxCertPool(PoolCert.RegPool(_)) => true; case _ => false
            } =>
          c
      }
    assertEquals(pools.size, 3)
  }

  test("Babbage mint transaction: mint, auxiliary data hash and the fee size") {
    val blocks = Files
      .readAllLines(Path.of("fixtures/preview/babbage-mint.hex"))
      .asScala
      .toVector
      .filter(_.nonEmpty)
      .map(l => Bytes.fromHex(l).fold(e => fail(e.toString), identity))
      .map(FlatBlock.decodeShelley(_).fold(e => fail(e.message), identity))
      .collect { case b: FlatBlock.Shelley => b }
    assertEquals(blocks.size, 1)
    assertEquals(blocks.head.era.toString, "Babbage")
    val tx = BabbageTx
      .decode(blocks.head.transactions.head, StateLayout.Node11_1)
      .fold(e => fail(s"babbage tx: $e"), identity)
    assertEquals(tx.body.mint.size, 1)
    assertEquals(Some(Blake2b.hash256.hash(tx.auxData.get.raw)), tx.body.auxDataHash)
    assert(
      tx.body.outputs.forall(o =>
        xyz.kd5ujc.scarab.ledger.era.EraTxOut.babbage
          .address(o.value)
          .kind
          .isInstanceOf[Address.Kind.Shelley]
      )
    )
    // fee 185653 = 155381 + 44 * 688: the size excludes the is_valid byte
    assertEquals(tx.sizeTxForFeeCalculation, 688L)
    assertEquals(BigInt(155381) + 44 * tx.sizeTxForFeeCalculation, tx.body.fee.value)
  }

  test("Conway fixtures decode") {
    val all = txs("fixtures/preview/conway.hex")
    assert(all.nonEmpty)
    assert(all.forall(_._1.era.toString == "Conway"))
  }

  test("genesis delegation and instantaneous reward certificates decode") {
    def cert(hex: String) =
      ShelleyTxCert.decode(
        CborRead.decode(Bytes.fromHex(hex).toOption.get).toOption.get,
        StateLayout.Node11_1
      )
    val g = "a" * 56
    val d = "b" * 56
    val v = "c" * 64
    assert(
      cert(s"8405581c${g}581c${d}5820$v").map(_.rep) match
        case Right(ShelleyTxCertRep.ShelleyTxCertGenesisDeleg(gd)) =>
          gd.genesis.bytes == Bytes.fromHex(g).toOption.get &&
          gd.delegate.bytes == Bytes.fromHex(d).toOption.get &&
          gd.vrf.bytes == Bytes.fromHex(v).toOption.get
        case _ => false
    )
    // [6, [0, {[0, h]: 100}]] and [6, [1, 100]]
    val h = "d" * 56
    assert(
      cert(s"82068200a18200581c${h}1864").map(_.rep) match
        case Right(
              ShelleyTxCertRep.ShelleyTxCertMir(
                MIRCert(MIRPot.ReservesMIR, MIRTarget.StakeAddressesMIR(m))
              )
            ) =>
          m.values.map(_.value).toList == List(BigInt(100))
        case _ => false
    )
    assert(
      cert("820682011864").map(_.rep) match
        case Right(
              ShelleyTxCertRep.ShelleyTxCertMir(
                MIRCert(MIRPot.TreasuryMIR, MIRTarget.SendToOppositePotMIR(c))
              )
            ) =>
          c.value == BigInt(100)
        case _ => false
    )
  }

  test("Conway's decoder refuses genesis delegation and instantaneous reward certificates") {
    def cert(hex: String, era: Era): Either[LedgerDecodeError, Unit] =
      val n = CborRead.decode(Bytes.fromHex(hex).toOption.get).toOption.get
      (era match
        case Era.Shelley => ShelleyTxCert.decode(n, StateLayout.Node11_1).map(_ => ())
        case Era.Allegra => AllegraTxCert.decode(n, StateLayout.Node11_1).map(_ => ())
        case Era.Mary    => MaryTxCert.decode(n, StateLayout.Node11_1).map(_ => ())
        case Era.Alonzo  => AlonzoTxCert.decode(n, StateLayout.Node11_1).map(_ => ())
        case Era.Babbage => BabbageTxCert.decode(n, StateLayout.Node11_1).map(_ => ())
        case Era.Conway  => ConwayTxCert.decode(n, StateLayout.Node11_1).map(_ => ())
        case other       => fail(s"unexpected era $other")
      ).left.map {
        case EraTxError.Decode(cause) => cause
        case other                    => fail(s"unexpected error $other")
      }
    val delegation = s"8405581c${"a" * 56}581c${"b" * 56}5820${"c" * 64}"
    val rewards = "820682011864"
    for era <- Vector(Era.Shelley, Era.Allegra, Era.Mary, Era.Alonzo, Era.Babbage) do
      assert(cert(delegation, era).isRight, s"$era reads a genesis delegation")
      assert(cert(rewards, era).isRight, s"$era reads a MIR certificate")
    assertEquals(
      cert(delegation, Era.Conway),
      Left(LedgerDecodeError.RetiredCertificate(LedgerDecodeError.Retired.GenesisDelegation))
    )
    assertEquals(
      cert(rewards, Era.Conway),
      Left(LedgerDecodeError.RetiredCertificate(LedgerDecodeError.Retired.MoveInstantaneousRewards))
    )
  }

  test("Shelley to Babbage read certificate tags 0 to 6, Conway 7 to 18") {
    val cred = s"8200581c${"e" * 56}"
    val registration = s"8307${cred}1a001e8480"
    val delegation = s"840a${cred}581c${"f" * 56}8102"
    def cert(hex: String, era: Era): Either[LedgerDecodeError, Unit] =
      val n = CborRead.decode(Bytes.fromHex(hex).toOption.get).toOption.get
      (era match
        case Era.Shelley => ShelleyTxCert.decode(n, StateLayout.Node11_1).map(_ => ())
        case Era.Allegra => AllegraTxCert.decode(n, StateLayout.Node11_1).map(_ => ())
        case Era.Mary    => MaryTxCert.decode(n, StateLayout.Node11_1).map(_ => ())
        case Era.Alonzo  => AlonzoTxCert.decode(n, StateLayout.Node11_1).map(_ => ())
        case Era.Babbage => BabbageTxCert.decode(n, StateLayout.Node11_1).map(_ => ())
        case Era.Conway  => ConwayTxCert.decode(n, StateLayout.Node11_1).map(_ => ())
        case other       => fail(s"unexpected era $other")
      ).left.map {
        case EraTxError.Decode(cause) => cause
        case other                    => fail(s"unexpected error $other")
      }
    for era <- Vector(Era.Shelley, Era.Allegra, Era.Mary, Era.Alonzo, Era.Babbage) do
      assertEquals(cert(s"8200$cred", era), Right(()), s"$era: tag 0")
      assertEquals(
        cert(registration, era),
        Left(LedgerDecodeError.TaggedArity(DecodeField.Certificate, 7, 3)),
        s"$era: tag 7"
      )
      assertEquals(
        cert(delegation, era),
        Left(LedgerDecodeError.TaggedArity(DecodeField.Certificate, 10, 4)),
        s"$era: tag 10"
      )
    assert(cert(registration, Era.Conway).isRight, "Conway: tag 7")
    assert(cert(delegation, Era.Conway).isRight, "Conway: tag 10")
  }

  test("Shelley's native scripts have no time locks; Allegra's do") {
    def script(hex: String, form: NativeScript.Form) =
      NativeScript.decode(CborRead.decode(Bytes.fromHex(hex).toOption.get).toOption.get, form)
    def refused(tag: Int) =
      Left(
        NativeScript.DecodeError.Malformed(
          LedgerDecodeError.TaggedArity(DecodeField.NativeScript, tag, 2)
        )
      )
    assertEquals(NativeScript.Form.of(Era.Shelley), NativeScript.Form.MultiSig)
    for era <- Era.values.toVector.filter(_.ordinal > Era.Shelley.ordinal) do
      assertEquals(NativeScript.Form.of(era), NativeScript.Form.Timelock, era.toString)
    // [4, 100], [5, 100] and [1, [[5, 100]]]
    assertEquals(script("82041864", NativeScript.Form.MultiSig), refused(4))
    assertEquals(script("82051864", NativeScript.Form.MultiSig), refused(5))
    assertEquals(script("82018182051864", NativeScript.Form.MultiSig), refused(5))
    assertEquals(
      script("82041864", NativeScript.Form.Timelock),
      Right(NativeScript.InvalidBefore(100))
    )
    assertEquals(
      script("82018182051864", NativeScript.Form.Timelock),
      Right(NativeScript.AllOf(Vector(NativeScript.InvalidHereafter(100))))
    )
    assertEquals(
      script(s"8200581c${"e" * 56}", NativeScript.Form.MultiSig).map(_ => ()),
      Right(())
    )
  }

  test("script hashes: native scripts hash their encoding, Plutus scripts their bytes") {
    val key = "e" * 56
    val node = CborRead
      .decode(Bytes.fromHex(s"8200581c$key").toOption.get)
      .toOption
      .get
    val native = Script.native(node, NativeScript.Form.Timelock).toOption.get
    assertEquals(
      native.hash,
      Blake2b.hash224.hash(Bytes(0.toByte +: Bytes.fromHex(s"8200581c$key").toOption.get.value))
    )
    val plutus = Script.plutus(ScriptKind.PlutusV2, Bytes(Vector(1, 2, 3)))
    assertEquals(plutus.hash, Blake2b.hash224.hash(Bytes(Vector(2, 1, 2, 3))))
  }

  test("a witness native script keeps the bytes it was read from; an output's reference none") {
    val key = "e" * 56
    // an indefinite list, an encoding the reference reads and keeps as it is (`MemoBytes`)
    val native = s"9f00581c${key}ff"
    val raw = Bytes.fromHex(s"a10181$native").fold(e => fail(e.toString), identity)
    val conwayScript = ConwayTxWits
      .decode(raw)
      .fold(
        e => fail(e.toString),
        _.scripts.values.headOption.getOrElse(fail("no script was read"))
      )
    val script = conwayScript.rep match
      case AlonzoScriptRep.NativeScript(t) => Script.nativeOf(t.rep.raw, t.rep.script)
      case other                           => fail(s"expected native script, got $other")
    val kept = script.encoding.getOrElse(fail("no encoding was kept"))
    assertEquals(kept.hex, native)
    assertEquals(script.plutus, None)
    val nestedRaw = Bytes.fromHex(s"a10181820181$native").fold(e => fail(e.toString), identity)
    val nested = ConwayTxWits
      .decode(nestedRaw)
      .fold(e => fail(e.toString), _.scripts.values.headOption.getOrElse(fail("no nested script")))
    nested.rep match
      case AlonzoScriptRep.NativeScript(t) =>
        val child = t.rep.children.headOption.getOrElse(fail("no child script"))
        assertEquals(child.raw.hex, native)
        assert(
          child.raw.unsafeArray.eq(t.rep.raw.unsafeArray),
          "a window of the root script's copy, not an extra copy"
        )
      case other => fail(s"expected native script, got $other")
    val output = Bytes
      .fromHex(s"a3 00 581d 61${"1" * 56} 01 01 03 d818 5823 8200$native".filterNot(_ == ' '))
      .fold(e => fail(e.toString), identity)
    val reference =
      TxOut.fromBytes(output).fold(e => fail(e.message), _.scriptRef.getOrElse(fail("no script")))
    assertEquals(reference, script.withoutBytes, "the hash and the tree, without the bytes")
    assertEquals((reference.encoding, reference.plutus), (None, None))
  }

  test("pointer addresses decode their three variable-length naturals") {
    val hash = Vector.fill(28)(1.toByte)
    // slot 300 = 0x82 0x2c, tx index 5, cert index 0
    val raw = Bytes((0x40.toByte +: hash) ++ Vector(0x82, 0x2c, 0x05, 0x00).map(_.toByte))
    val a = Address.decode(raw).fold(e => fail(e.toString), identity)
    assertEquals(
      a.kind,
      Address.Kind.Shelley(0, Credential.Key(Bytes(hash)), None, Some(Ptr(300, 5, 0)))
    )
  }

  test("a block whose datum is nested beyond 64 levels (Preview slot 22680061) decodes") {
    val blocks = Files
      .readAllLines(Path.of("fixtures/preview/deeply-nested-datum.hex"))
      .asScala
      .toVector
      .filter(_.nonEmpty)
      .map(l => Bytes.fromHex(l).fold(e => fail(e.toString), identity))
      .map(FlatBlock.decodeShelley(_).fold(e => fail(e.message), identity))
      .collect { case b: FlatBlock.Shelley => b }
    assertEquals(blocks.map(_.era).distinct, Vector(Era.Babbage))
    val datums = blocks.flatMap(_.transactions).flatMap { parts =>
      val tx = BabbageTx.decode(parts, StateLayout.Node11_1).fold(e => fail(e.toString), identity)
      val inlineDatums = tx.body.outputs.flatMap(o =>
        EraTxOut.babbage.data(o.value).fold(e => fail(e.toString), identity).map(_.originalBytes)
      )
      inlineDatums ++ tx.wits.datums.datums.values.map(_.originalBytes)
    }
    assert(
      datums.exists(raw =>
        Cbor.decode(raw, Cbor.Limits(maxDepth = 64)) == Left(Cbor.Error.DepthLimitExceeded)
      )
    )
  }

  test("CBOR nesting decodes on an ordinary thread to the depth a block holds, or to a set limit") {
    def nested(levels: Int): Bytes = Bytes.wrap(Array.fill(levels)(0x81.toByte) :+ 0x00.toByte)
    val wide = Cbor.Limits(maxItems = 1 << 20)
    var results = Vector.empty[Boolean]
    val t = new Thread(() =>
      results = Vector(
        CborRead.decode(nested(90000), wide).isRight,
        CborRead.decode(nested(2049), wide.copy(maxDepth = 2048)).isLeft,
        CborRead.decode(nested(2048), wide.copy(maxDepth = 2048)).isRight
      )
    )
    t.start()
    t.join()
    assertEquals(results, Vector(true, true, true))
  }

  test(
    "a Conway witness set naming one redeemer purpose twice keeps it once (Preview slot 62567517)"
  ) {
    val blocks = Files
      .readAllLines(Path.of("fixtures/preview/duplicate-redeemer-conway.hex"))
      .asScala
      .toVector
      .filter(_.nonEmpty)
      .map(l => Bytes.fromHex(l).fold(e => fail(e.toString), identity))
      .map(FlatBlock.decodeShelley(_).fold(e => fail(e.message), identity))
      .collect { case b: FlatBlock.Shelley => b }
    val all = blocks.flatMap(b =>
      b.transactions.map(t =>
        ConwayTx.decode(t, StateLayout.Node11_1).fold(e => fail(s"conway tx: $e"), identity)
      )
    )
    val duplicated = all.collect { case tx if tx.body.id.hex.startsWith("c373f449") => tx }
    assertEquals(duplicated.size, 1)
    val entries = duplicated.head.wits.redeemers.entries
    assertEquals(entries.keys.toVector.map(p => (p.tag, p.ix.value)), Vector((1, BigInt(0))))
    val totalUnits = entries.values.foldLeft(ExUnits.zero)((acc, v) =>
      ExUnits(acc.mem + v._2.mem, acc.steps + v._2.steps)
    )
    assertEquals(totalUnits, ExUnits(2301, 428149))
    // The fee the transaction paid covers the minimum fee only with the units counted once.
    val minFee = BigInt(44) * duplicated.head.sizeTxForFeeCalculation + 155381 +
      (Rational(577, 10000) * Rational(2301) + Rational(721, 10000000) * Rational(428149)).ceil
    assert(duplicated.head.body.fee.value >= minFee, s"${duplicated.head.body.fee} < $minFee")
  }

  private def hex(s: String): Bytes = Bytes.fromHex(s).fold(e => fail(e.toString), identity)

  private val word32Max = (BigInt(1) << 32) - 1

  /** A witness set holding one redeemer `[tag, index, 0, [0, 0]]` in the list form. */
  private def listed(
      tag: String,
      index: String,
      era: Era
  ): Either[LedgerDecodeError, Vector[Redeemer]] =
    val raw = hex(s"a1058184${tag}${index}00820000")
    (era match
      case Era.Alonzo =>
        AlonzoTxWits
          .decode(raw)
          .map(w =>
            w.redeemers.entries.toVector
              .map((p, v) => Redeemer(p.tag, p.ix.value, v._1.originalBytes, v._2))
          )
      case Era.Babbage =>
        BabbageTxWits
          .decode(raw)
          .map(w =>
            w.redeemers.entries.toVector
              .map((p, v) => Redeemer(p.tag, p.ix.value, v._1.originalBytes, v._2))
          )
      case Era.Conway =>
        ConwayTxWits
          .decode(raw)
          .map(w =>
            w.redeemers.entries.toVector
              .map((p, v) => Redeemer(p.tag, p.ix.value, v._1.originalBytes, v._2))
          )
      case other => fail(s"unexpected era $other")
    ).left.map {
      case EraTxError.Decode(cause) => cause
      case other                    => fail(s"unexpected error $other")
    }

  /** A witness set holding one redeemer `{[tag, index] => [0, [0, 0]]}` in the map form. */
  private def mapped(tag: String, index: String): Either[LedgerDecodeError, Vector[Redeemer]] =
    ConwayTxWits
      .decode(hex(s"a105a182${tag}${index}8200820000"))
      .left
      .map {
        case EraTxError.Decode(cause) => cause
        case other                    => fail(s"unexpected error $other")
      }
      .map(w =>
        w.redeemers.entries.toVector
          .map((p, v) => Redeemer(p.tag, p.ix.value, v._1.originalBytes, v._2))
      )

  test(
    "a redeemer's tag is a Word8 naming one of its era's purposes: 0 to 3 before Conway, 0 to 5 in it"
  ) {
    def tags(rs: Either[LedgerDecodeError, Vector[Redeemer]]) = rs.map(_.map(_.tag))
    assertEquals(tags(listed("05", "00", Era.Conway)), Right(Vector(5)))
    assertEquals(tags(mapped("05", "00")), Right(Vector(5)))
    for tag <- Vector("06", "10", "18ff") do
      val value = BigInt(tag.takeRight(2), 16)
      val unknown = Left(LedgerDecodeError.UnknownTag(DecodeField.RedeemerTag, value))
      assertEquals(listed(tag, "00", Era.Conway), unknown, s"listed tag $value")
      assertEquals(mapped(tag, "00"), unknown, s"mapped tag $value")
    // a tag beyond a Word8 is refused, not read as its low bits (2^32 as spend, 2^32 + 1 as mint)
    for (tag, value) <- Vector(
        "190100" -> BigInt(256),
        "1b0000000100000000" -> (BigInt(1) << 32),
        "1b0000000100000001" -> ((BigInt(1) << 32) + 1)
      )
    do
      val wide = Left(LedgerDecodeError.NumberOutOfRange(DecodeField.RedeemerTag, value, 0, 255))
      assertEquals(listed(tag, "00", Era.Conway), wide, s"listed tag $value")
      assertEquals(mapped(tag, "00"), wide, s"mapped tag $value")
    for era <- Vector(Era.Alonzo, Era.Babbage) do
      assertEquals(tags(listed("03", "00", era)), Right(Vector(3)), s"$era: tag 3")
      for tag <- Vector("04", "05") do
        assertEquals(
          listed(tag, "00", era),
          Left(LedgerDecodeError.UnknownTag(DecodeField.RedeemerTag, BigInt(tag, 16))),
          s"$era: tag $tag"
        )
  }

  test("a redeemer's index is a Word32") {
    def indices(rs: Either[LedgerDecodeError, Vector[Redeemer]]) = rs.map(_.map(_.index))
    val tooWide = Left(
      LedgerDecodeError.NumberOutOfRange(DecodeField.RedeemerIndex, word32Max + 1, 0, word32Max)
    )
    for era <- Vector(Era.Alonzo, Era.Babbage, Era.Conway) do
      assertEquals(indices(listed("00", "1affffffff", era)), Right(Vector(word32Max)), s"$era")
      assertEquals(listed("00", "1b0000000100000000", era), tooWide, s"$era")
    assertEquals(indices(mapped("01", "1affffffff")), Right(Vector(word32Max)))
    assertEquals(mapped("01", "1b0000000100000000"), tooWide)
  }

  test(
    "a redeemer map's value is a definite list of two; its key and a listed redeemer need not be"
  ) {
    def read(witnesses: String) =
      ConwayTxWits
        .decode(hex(witnesses))
        .left
        .map {
          case EraTxError.Decode(cause) => cause
          case other                    => fail(s"unexpected error $other")
        }
        .map(_.redeemers.entries.toVector.map((p, _) => (p.tag, p.ix.value)))
    val one: Either[LedgerDecodeError, Vector[(Int, BigInt)]] = Right(Vector((0, BigInt(0))))
    assertEquals(read("a105a182000082" + "00820000"), one)
    assertEquals(
      read("a105a18200009f" + "00820000ff"),
      Left(LedgerDecodeError.IndefiniteLength(DecodeField.RedeemerValue))
    )
    // the key is a `CBORGroup` and a listed redeemer a `decodeRecordNamed` record: either length form
    assertEquals(read("a105a19f0000ff82" + "00820000"), one)
    assertEquals(read("a105819f000000820000ff"), one)
  }

  test("a body's network id is a Word8 of 0 or 1, from Alonzo") {
    def network(id: String, era: Era) =
      val raw = hex(s"a40081825820${"00" * 32}00018002000f$id")
      (era match
        case Era.Alonzo =>
          AlonzoTxBody
            .decode(raw, StateLayout.Node11_1)
            .map(_.networkId.map(n => BigInt(n.ordinal)))
        case Era.Babbage =>
          BabbageTxBody
            .decode(raw, StateLayout.Node11_1)
            .map(_.networkId.map(n => BigInt(n.ordinal)))
        case Era.Conway =>
          ConwayTxBody
            .decode(raw, StateLayout.Node11_1)
            .map(_.networkId.map(n => BigInt(n.ordinal)))
        case other => fail(s"unexpected era $other")
      ).left.map {
        case EraTxError.Decode(cause) => cause
        case other                    => fail(s"unexpected error $other")
      }
    for era <- Vector(Era.Alonzo, Era.Babbage, Era.Conway) do
      assertEquals(network("00", era), Right(Some(BigInt(0))), s"$era: 0")
      assertEquals(network("01", era), Right(Some(BigInt(1))), s"$era: 1")
      assertEquals(
        network("02", era),
        Left(LedgerDecodeError.NumberOutOfRange(DecodeField.NetworkId, 2, 0, 1)),
        s"$era: 2"
      )
      assertEquals(
        network("190100", era),
        Left(LedgerDecodeError.NumberOutOfRange(DecodeField.NetworkId, 256, 0, 255)),
        s"$era: 256"
      )
  }

  test("a hard fork proposal's version is read whole, then its major bounded to 12 in Conway") {
    def action(version: String) =
      val raw = hex(
        "8400581de0" + "22" * 28 + "8301f6" + version + "826161" + "5820" + "33" * 32
      )
      CborRead.decode(raw).flatMap(Proposal.decode(_, DecoderVersion.of(Era.Conway))).map(_.action)
    assertEquals(action("820c00"), Right(xyz.kd5ujc.scarab.ledger.GovAction.HardFork(None, 12, 0)))
    assertEquals(
      action("9f0c1affffffffff"),
      Right(xyz.kd5ujc.scarab.ledger.GovAction.HardFork(None, 12, word32Max))
    )
    // 13 is a `Version` (`MaxVersion`) above Conway's bound; 16 and 28 are not versions at all
    assertEquals(
      action("820d00"),
      Left(LedgerDecodeError.NumberOutOfRange(DecodeField.Major, 13, 0, 12))
    )
    for (head, major) <- Vector("10" -> 16, "181c" -> 28) do
      assertEquals(
        action(s"82${head}00"),
        Left(LedgerDecodeError.NumberOutOfRange(DecodeField.Major, major, 0, 13)),
        s"major $major"
      )
    assertEquals(
      action("821b000000010000000000"),
      Left(LedgerDecodeError.NumberOutOfRange(DecodeField.Major, word32Max + 1, 0, word32Max))
    )
    val bigMinor =
      Left(LedgerDecodeError.NumberOutOfRange(DecodeField.Minor, word32Max + 1, 0, word32Max))
    assertEquals(action("820a1b0000000100000000"), bigMinor)
    // the whole version is read before the era's bound: the minor fails first
    assertEquals(action("820d1b0000000100000000"), bigMinor)
    assertEquals(
      action("82101b0000000100000000"),
      Left(LedgerDecodeError.NumberOutOfRange(DecodeField.Major, 16, 0, 13))
    )
  }
