// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.era.shelley

import munit.ScalaCheckSuite
import org.scalacheck.{Gen, Prop}
import org.scalacheck.Prop.*
import xyz.kd5ujc.scarab.codec.{Bytes, Cbor, Node, Value}
import xyz.kd5ujc.scarab.ledger.{
  CborRead,
  Datum,
  NativeScript as FlatNativeScript,
  PreprodDeepTx,
  TxBody as FlatTxBody,
  TxOut as FlatTxOut,
  Value as FlatValue,
  testByteStrings
}
import xyz.kd5ujc.scarab.ledger.dijkstra.DijkstraScript
import xyz.kd5ujc.scarab.ledger.rules.Translate
import xyz.kd5ujc.scarab.ledger.era.{
  AdaValue,
  AllegraScripts,
  EraCorpus,
  EraField,
  EraScript,
  EraTxError,
  EraTxOut,
  NativeScript as EraNativeScript,
  Script as EraScriptOf,
  ShelleyScripts,
  StoredTxOut,
  Timelock,
  TxOut as EraTxOutOf,
  Value as EraValue
}
import xyz.kd5ujc.scarab.ledger.era.allegra.{AllegraTimelock, AllegraTxOut}
import xyz.kd5ujc.scarab.ledger.era.alonzo.AlonzoTxOut
import xyz.kd5ujc.scarab.ledger.era.babbage.BabbageTxOut
import xyz.kd5ujc.scarab.ledger.era.conway.ConwayTxOut
import xyz.kd5ujc.scarab.ledger.era.dijkstra.DijkstraTxOut
import xyz.kd5ujc.scarab.ledger.era.mary.MaryTxOut
import xyz.kd5ujc.scarab.ledger.state.{
  Allegra,
  Alonzo,
  Babbage,
  Conway,
  Dijkstra,
  Mary,
  Shelley,
  VocabError
}
import xyz.kd5ujc.scarab.protocol.Era

/** Shelley's era types (cardano-ledger f649f975): its output (`Shelley/TxOut.hs:79-94`), its native
  * script and its evaluation (`evalMultiSig`, `validateMultiSig`, `Shelley/Scripts.hs:294-323`),
  * stopping where the reference stops and giving the flat evaluation's verdicts; the stored outputs
  * of Shelley, Allegra and Mary read and written back unchanged; Allegra's output and script
  * upgraded from Shelley's (`Allegra/TxOut.hs:23`, `upgradeMultiSig`,
  * `Allegra/Scripts.hs:319-334`), the script through a fresh encoding (`EncCBOR (TimelockRaw era)`,
  * `:223-231`); and an output read in its era and carried to the tip, through Babbage, Conway and
  * Dijkstra, equal at each era to the output read there (design §3.6).
  */
class ShelleyTypesSuite extends ScalaCheckSuite:
  private def right[E, A](what: String)(e: Either[E, A]): A =
    e.fold(x => fail(s"$what: $x"), identity)

  private def leaf(v: Value): Node = Node(v, Bytes.empty)
  private def uint(n: BigInt): Node = leaf(Value.UInt(n))
  private def arr(xs: Node*): Node = leaf(Value.Arr(xs.toVector))
  private def key(b: Int): Bytes = Bytes(Vector.fill(28)(b.toByte))

  private def sig(b: Int): Node = arr(uint(0), leaf(Value.ByteString(key(b))))
  private def allOf(xs: Node*): Node = arr(uint(1), arr(xs*))
  private def anyOf(xs: Node*): Node = arr(uint(2), arr(xs*))
  private def mOf(m: Int, xs: Node*): Node =
    arr(uint(3), if m < 0 then leaf(Value.NInt(BigInt(m))) else uint(m), arr(xs*))
  private def start(s: Int): Node = arr(uint(4), uint(s))
  private def expire(s: Int): Node = arr(uint(5), uint(s))

  private def bytesOf(n: Node): Bytes = right("encode")(Cbor.encode(n.value))
  private def read(bytes: Bytes): Node = right("read")(CborRead.decode(bytes))

  /** The script read as Shelley reads it, from its encoding. */
  private def multiSig(n: Node): ShelleyMultiSig =
    right("decode")(ShelleyMultiSig.decode(read(bytesOf(n))))

  private def multiSigOfHex(hex: String): ShelleyMultiSig =
    right("decode")(ShelleyMultiSig.decode(read(right("hex")(Bytes.fromHex(hex)))))

  private def hex(b: Bytes): String = b.toArray.map(x => f"${x & 0xff}%02x").mkString

  // ---- the families and the instances -------------------------------------------------------

  test("Shelley's families reduce to its own types, and its classes have instances") {
    summon[EraValue[Shelley] =:= AdaValue]
    summon[EraTxOutOf[Shelley] =:= ShelleyTxOut]
    summon[EraNativeScript[Shelley] =:= ShelleyMultiSig]
    summon[EraScriptOf[Shelley] =:= ShelleyMultiSig]
    assertEquals(EraTxOut.shelley, ShelleyTxOut.instance)
    assertEquals(EraScript.shelley, ShelleyMultiSig.instance)
    assertEquals(summon[StoredTxOut[Shelley]], StoredTxOut.shelley)
    assertEquals(summon[StoredTxOut[Allegra]], StoredTxOut.allegra)
    assertEquals(summon[StoredTxOut[Mary]], StoredTxOut.mary)
  }

  test(
    "the compiler refuses a Shelley output as an Allegra one, and one made from its representation"
  ) {
    val wrongEra = compileErrors(
      "def f(s: xyz.kd5ujc.scarab.ledger.era.shelley.ShelleyTxOut): xyz.kd5ujc.scarab.ledger.era.allegra.AllegraTxOut = s"
    )
    assert(wrongEra.contains("AllegraTxOut"), wrongEra)
    val fromRep = compileErrors(
      "def f(r: xyz.kd5ujc.scarab.ledger.era.ShelleyTxOutRep[xyz.kd5ujc.scarab.ledger.era.AdaValue]): xyz.kd5ujc.scarab.ledger.era.shelley.ShelleyTxOut = r"
    )
    assert(fromRep.contains("ShelleyTxOut"), fromRep)
    val script = compileErrors(
      "def f(m: xyz.kd5ujc.scarab.ledger.era.shelley.ShelleyMultiSig): xyz.kd5ujc.scarab.ledger.era.allegra.AllegraTimelock = m"
    )
    assert(script.contains("AllegraTimelock"), script)
  }

  test("Shelley's decoder reads the tags 0 to 3 and refuses the time locks Allegra adds") {
    // `DecCBOR (Annotator (MultiSigRaw era))` (`Shelley/Scripts.hs:264-278`, cardano-ledger
    // f649f975) calls `invalidKey` for any tag past 3
    Vector(start(10), expire(10), allOf(sig(1), start(10)), mOf(1, expire(3))).foreach { n =>
      assert(ShelleyMultiSig.decode(read(bytesOf(n))).isLeft, n.toString)
      assert(AllegraTimelock.decode(read(bytesOf(n))).isRight, n.toString)
    }
  }

  test("the readers give each form's fields, none for another, and the hash is over tag 0") {
    val s = EraScript.shelley
    val m = multiSig(mOf(2, sig(1), allOf(sig(2)), anyOf()))
    assertEquals(s.getRequireMOf(m).map((n, ss) => (n, ss.size)), Some((BigInt(2), 3)))
    assertEquals(s.getRequireAllOf(m), None)
    assertEquals(s.getRequireAnyOf(m), None)
    assertEquals(s.getRequireSignature(m), None)
    val subs = s.getRequireMOf(m).fold(Vector.empty[ShelleyMultiSig])(_._2)
    assertEquals(s.getRequireSignature(subs(0)), Some(key(1)))
    assertEquals(s.getRequireAllOf(subs(1)).map(_.size), Some(1))
    assertEquals(s.getRequireAnyOf(subs(2)).map(_.size), Some(0))
    // each sub-script keeps the bytes it was read from
    assertEquals(subs.map(_.rep.raw), Vector(sig(1), allOf(sig(2)), anyOf()).map(bytesOf))
    assertEquals(s.hashScript(m), m.rep.hash)
    assertEquals(s.getNativeScript(m), Some(m))
    assertEquals(s.fromNativeScript(m), m)
  }

  // ---- evalMultiSig --------------------------------------------------------------------------

  private val scripts: Vector[Node] = Vector(
    sig(1),
    sig(9),
    allOf(),
    anyOf(),
    allOf(sig(1), sig(2)),
    allOf(sig(1), sig(9)),
    anyOf(sig(9), sig(2)),
    anyOf(sig(9), sig(8)),
    mOf(0),
    mOf(0, sig(9)),
    mOf(-1),
    mOf(-1, sig(9)),
    mOf(-3, sig(9), sig(1)),
    mOf(1),
    mOf(1, sig(9), sig(1)),
    mOf(2, sig(9), sig(1)),
    mOf(2, sig(1), sig(2), sig(9)),
    mOf(3, sig(1), sig(2), sig(9)),
    allOf(anyOf(sig(9), mOf(1, sig(8), sig(2))), sig(2))
  )

  test("evalMultiSig gives the hand-worked verdicts, which are the flat evaluation's") {
    // keys 1 and 2 sign. `m` of a list holds for a non-positive `m`, and otherwise once `m` of its
    // scripts hold (`isValidMOf`, `Shelley/Scripts.hs:305-307`, cardano-ledger f649f975)
    val expected = Vector(true, false, true, false, true, false, true, false, true, true, true,
      true, true, false, true, false, true, false, true)
    val signers = Set(key(1), key(2))
    val verdicts = scripts.map { n =>
      val m = multiSig(n)
      val ours = ShelleyScripts.evalMultiSig(signers, m)
      assertEquals(ours, m.rep.script.eval(signers, None, None), m.rep.script.toString)
      ours
    }
    assertEquals(verdicts, expected)
  }

  /** The key hashes `evalMultiSig` asks about, in the order it asks, evaluating `n` for the signers
    * `1`, `2` and `3`, and its verdict.
    */
  private def asked(n: Node): (Vector[Int], Boolean) =
    val signers = Set(1, 2, 3).map(key)
    val seen = scala.collection.mutable.ArrayBuffer.empty[Bytes]
    val probe = new scala.collection.immutable.AbstractSet[Bytes]:
      def contains(h: Bytes): Boolean =
        seen += h
        signers.contains(h)
      def iterator: Iterator[Bytes] = signers.iterator
      def incl(h: Bytes): Set[Bytes] = signers.incl(h)
      def excl(h: Bytes): Set[Bytes] = signers.excl(h)
    val holds = ShelleyScripts.evalMultiSig(probe, multiSig(n))
    (seen.toVector.map(_.headOption.fold(-1)(_.toInt)), holds)

  test("evalMultiSig evaluates the scripts the reference evaluates, in order, and stops with it") {
    // `all go msigs` stops at the first script that fails, `any go msigs` at the first that holds,
    // and `isValidMOf` once `m` hold, evaluating none for a non-positive `m` and every one while
    // fewer than `m` have held (`Shelley/Scripts.hs:305-312`, cardano-ledger f649f975); keys 1 to
    // 3 sign, 7 to 9 do not
    val cases = Vector(
      allOf(sig(7), sig(1)) -> (Vector(7), false),
      allOf(sig(1), sig(7), sig(2)) -> (Vector(1, 7), false),
      allOf(sig(1), sig(2), anyOf(sig(7), sig(3))) -> (Vector(1, 2, 7, 3), true),
      anyOf(sig(7), sig(1), sig(8)) -> (Vector(7, 1), true),
      anyOf(sig(7), sig(8)) -> (Vector(7, 8), false),
      mOf(1, sig(1), sig(2)) -> (Vector(1), true),
      mOf(2, sig(7), sig(1), sig(8), sig(2), sig(3)) -> (Vector(7, 1, 8, 2), true),
      mOf(2, sig(7), sig(8), sig(1)) -> (Vector(7, 8, 1), false),
      mOf(0, sig(1), sig(7)) -> (Vector(), true),
      mOf(-1, sig(1), sig(7)) -> (Vector(), true),
      mOf(-1) -> (Vector(), true),
      mOf(1) -> (Vector(), false),
      allOf(sig(7), anyOf(sig(1))) -> (Vector(7), false),
      anyOf(allOf(sig(7), sig(8)), sig(1), sig(2)) -> (Vector(7, 1), true),
      mOf(1, allOf(sig(1), sig(7)), anyOf(sig(8), sig(2)), sig(3)) -> (Vector(1, 7, 8, 2), true)
    )
    cases.foreach((n, expected) =>
      assertEquals(asked(n), expected, multiSig(n).rep.script.toString)
    )
  }

  /** Shelley's scripts of at most `depth` levels, lists of up to 4, `m` from -2 to 5. */
  private def genMultiSig(depth: Int): Gen[Node] =
    val sigs = Gen.choose(1, 9).map(sig)
    if depth <= 0 then sigs
    else
      val subs = Gen.choose(0, 4).flatMap(Gen.listOfN(_, genMultiSig(depth - 1)))
      Gen.frequency(
        3 -> sigs,
        1 -> subs.map(ss => allOf(ss*)),
        1 -> subs.map(ss => anyOf(ss*)),
        1 -> Gen.choose(-2, 5).flatMap(m => subs.map(ss => mOf(m, ss*)))
      )

  property("evalMultiSig gives the flat evaluation's verdict, for any signers") {
    forAll(genMultiSig(3), Gen.containerOf[Set, Int](Gen.choose(1, 9))) { (n, signing) =>
      val m = multiSig(n)
      val signers = signing.map(key)
      ShelleyScripts.evalMultiSig(signers, m) == m.rep.script.eval(signers, None, None)
    }
  }

  private def nested(inner: Node, levels: Int): Node =
    (0 until levels).foldLeft(inner)((n, i) =>
      i % 3 match
        case 0 => allOf(n)
        case 1 => anyOf(n)
        case _ => mOf(1, n)
    )

  test("evalMultiSig and the upgrade into Allegra on a script of 6,000 levels, on a small stack") {
    Vector(sig(1) -> true, sig(7) -> false).foreach { (inner, holds) =>
      val m = PreprodDeepTx.onSmallStack(multiSig(nested(inner, 6000)))
      assertEquals(
        PreprodDeepTx.onSmallStack(ShelleyScripts.evalMultiSig(Set(key(1)), m)),
        holds
      )
      val upgraded = right("upgrade")(PreprodDeepTx.onSmallStack(AllegraTimelock.translate(m)))
      assertEquals(upgraded.rep.raw, m.rep.raw)
      assertEquals(
        PreprodDeepTx.onSmallStack(
          AllegraScripts.evalTimelock(
            Set(key(1)),
            xyz.kd5ujc.scarab.ledger.era.ValidityInterval(None, None),
            upgraded.rep
          )
        ),
        holds
      )
    }
  }

  test("validateMultiSig takes only an era whose native script is Shelley's") {
    // `NativeScript era ~ MultiSig era` (`Shelley/Scripts.hs:317`, cardano-ledger f649f975). No
    // era has an `EraTx` instance whose native script is Shelley's until Shelley's transactions are
    // on the era types (#85 stage 5, slice 3a), so the evaluation over a transaction's key
    // witnesses, bootstrap ones left out, is tested there; here, the constraint
    summon[EraNativeScript[Shelley] =:= ShelleyMultiSig]
    val conway = compileErrors(
      """def f(tx: xyz.kd5ujc.scarab.ledger.era.Tx[xyz.kd5ujc.scarab.ledger.era.TxLevel.Top, xyz.kd5ujc.scarab.ledger.state.Conway], n: xyz.kd5ujc.scarab.ledger.era.NativeScript[xyz.kd5ujc.scarab.ledger.state.Conway]) =
        xyz.kd5ujc.scarab.ledger.era.ShelleyTx.validateMultiSig[xyz.kd5ujc.scarab.ledger.state.Conway, xyz.kd5ujc.scarab.ledger.era.TxLevel.Top](tx, n)"""
    )
    assert(conway.contains("ShelleyMultiSig"), conway)
    val allegra = compileErrors(
      "summon[xyz.kd5ujc.scarab.ledger.era.NativeScript[xyz.kd5ujc.scarab.ledger.state.Allegra] =:= xyz.kd5ujc.scarab.ledger.era.shelley.ShelleyMultiSig]"
    )
    assert(allegra.nonEmpty, allegra)
  }

  test("only Shelley's decoder makes a Shelley script: a form of the language is not supplied") {
    // the sealed `NativeForm.Of` has the two instances of its file, so no caller reads a time lock
    // as a script of Shelley's language
    val supplied = compileErrors(
      """given xyz.kd5ujc.scarab.ledger.era.NativeForm.Of[xyz.kd5ujc.scarab.ledger.era.NativeForm.MultiSig] with
        def form = xyz.kd5ujc.scarab.ledger.NativeScript.Form.Timelock"""
    )
    assert(supplied.nonEmpty, supplied)
    val fromRep = compileErrors(
      "def f(m: xyz.kd5ujc.scarab.ledger.era.MultiSig) = xyz.kd5ujc.scarab.ledger.era.ShelleyScripts.evalMultiSig(Set.empty, m)"
    )
    assert(fromRep.contains("ShelleyMultiSig"), fromRep)
  }

  // ---- Allegra's script upgraded from Shelley's ------------------------------------------------

  private def sigHex(b: Int): String = "8200581c" + f"$b%02x" * 28

  test("a script in the encoding Allegra's constructors write keeps its bytes and its hash") {
    Vector(
      sigHex(1),
      "8201" + "82" + sigHex(1) + sigHex(2),
      "8202" + "80",
      "830302" + "83" + sigHex(1) + sigHex(2) + sigHex(3),
      "830320" + "80",
      "8202" + "97" + sigHex(4) * 23
    ).foreach { h =>
      val m = multiSigOfHex(h)
      val upgraded = right("upgrade")(AllegraTimelock.translate(m))
      assertEquals(hex(upgraded.rep.raw), h)
      assertEquals(upgraded.rep.hash, m.rep.hash)
      assertEquals(upgraded, right("Allegra's read")(AllegraTimelock.decode(read(m.rep.raw))))
    }
  }

  test("a script in another encoding is written anew: new bytes, a new hash, the same script") {
    // hand-worked (`EncCBOR (TimelockRaw era)`, `Allegra/Scripts.hs:223-231`, cardano-ledger
    // f649f975): a list of up to 23 sub-scripts is definite and one of 24 indefinite
    // (`encodeStrictSeq`), and `m` and each head take their shortest form
    val indefiniteListOfOne = ("8201" + "9f" + sigHex(1) + "ff") -> ("8201" + "81" + sigHex(1))
    val mInTwoBytes = ("8303" + "1801" + "81" + sigHex(1)) -> ("8303" + "01" + "81" + sigHex(1))
    val keyHashLengthInTwoBytes = ("8200" + "59001c" + "01" * 28) -> sigHex(1)
    val definiteListOf24 =
      ("8202" + "9818" + sigHex(5) * 24) -> ("8202" + "9f" + sigHex(5) * 24 + "ff")
    // the form's own list in a one-byte length, nested under an indefinite list
    val nestedLongHead =
      ("8201" + "9f" + "9802" + "00581c" + "02" * 28 + "ff") -> ("8201" + "81" + sigHex(2))
    val cases =
      Vector(
        indefiniteListOfOne,
        mInTwoBytes,
        keyHashLengthInTwoBytes,
        definiteListOf24,
        nestedLongHead
      )
    cases.foreach { (input, expected) =>
      val m = multiSigOfHex(input)
      val upgraded = right("upgrade")(AllegraTimelock.translate(m))
      assertEquals(hex(upgraded.rep.raw), expected, input)
      assertNotEquals(upgraded.rep.hash, m.rep.hash, input)
      assertEquals(upgraded.rep.script, m.rep.script, input)
      // every level's bytes are its own encoding
      def levels(t: Timelock): Vector[Timelock] = t +: t.children.flatMap(levels)
      levels(upgraded.rep).foreach(l =>
        assertEquals(l.raw, AllegraScripts.encodeTimelock(l.script).bytes, input)
      )
    }
  }

  /** Allegra's scripts of at most `depth` levels, lists of up to 30 so that both list lengths
    * occur.
    */
  private def genTimelock(depth: Int): Gen[FlatNativeScript] =
    val leaves = Gen.oneOf(
      Gen.choose(1, 9).map(b => FlatNativeScript.Sig(key(b))),
      Gen.choose(BigInt(0), (BigInt(1) << 64) - 1).map(FlatNativeScript.InvalidBefore(_)),
      Gen.choose(BigInt(0), (BigInt(1) << 64) - 1).map(FlatNativeScript.InvalidHereafter(_))
    )
    if depth <= 0 then leaves
    else
      val subs = Gen
        .frequency(4 -> Gen.choose(0, 4), 1 -> Gen.choose(22, 30))
        .flatMap(Gen.listOfN(_, genTimelock(depth - 1)))
        .map(_.toVector)
      Gen.frequency(
        3 -> leaves,
        1 -> subs.map(FlatNativeScript.AllOf(_)),
        1 -> subs.map(FlatNativeScript.AnyOf(_)),
        1 -> Gen
          .choose(-(BigInt(1) << 63), (BigInt(1) << 63) - 1)
          .flatMap(m => subs.map(FlatNativeScript.NOfK(m, _)))
      )

  property("Allegra's encoding is the one the Dijkstra translation writes, and reads back") {
    // the two encoders were written apart, each from its own era's `EncCBOR` (Dijkstra's at
    // cardano-ledger 9df9f98c `Dijkstra/Scripts.hs:284-293`), which agree on the forms they share
    forAll(genTimelock(2)) { s =>
      val ours = AllegraScripts.encodeTimelock(s).bytes
      val back = AllegraTimelock.decode(read(ours)).map(_.rep.script)
      Prop(ours == DijkstraScript.upgradeTimelock(s)) && Prop(back == Right(s))
    }
  }

  // ---- outputs -------------------------------------------------------------------------------

  // the preview blocks give the outputs of the eras after Mary, for the carrying to the tip below
  private lazy val blocks =
    EraCorpus.shelleyBlocks(
      Vector(
        "fixtures/eras/blocks.hex",
        "fixtures/mainnet/shelley-pool-network-block.hex",
        "fixtures/mainnet/mary-garbage-address-block.hex",
        "fixtures/preview/alonzo-first-20.hex",
        "fixtures/preview/alonzo-txs.hex",
        "fixtures/preview/babbage-mint.hex",
        "fixtures/preview/conway.hex"
      )
    )

  private def outputsOf(era: Era): Vector[FlatTxOut] =
    val fromBlocks = blocks
      .filter(_.era == era)
      .flatMap(_.transactions.map(_.body))
      .flatMap(b => right("body")(FlatTxBody.decode(b, era)).outputs)
    val pointerTx = era match
      case Era.Mary =>
        val raw = right("hex")(
          Bytes.fromHex(
            java.nio.file.Files
              .readString(java.nio.file.Path.of("fixtures/mainnet/mary-pointer-tx-9a47e091.hex"))
              .trim
          )
        )
        read(raw).value match
          case Value.Arr(xs) => right("body")(FlatTxBody.decode(xs(0).original, era)).outputs
          case other         => fail(s"not a transaction: $other")
      case _ => Vector.empty
    fromBlocks ++ pointerTx

  private lazy val shelleyOuts = outputsOf(Era.Shelley)
  private lazy val allegraOuts = outputsOf(Era.Allegra)
  private lazy val maryOuts = outputsOf(Era.Mary)
  private lazy val alonzoOuts = outputsOf(Era.Alonzo)
  private lazy val babbageOuts = outputsOf(Era.Babbage)
  private lazy val conwayOuts = outputsOf(Era.Conway)

  private def roundTrip[E <: xyz.kd5ujc.scarab.ledger.state.EraTag](out: FlatTxOut)(using
      s: StoredTxOut[E]
  ): FlatTxOut = s.toStored(right("read")(s.fromStored(out)))

  test("the recorded outputs of Shelley, Allegra and Mary are read and written back unchanged") {
    assert(
      shelleyOuts.nonEmpty && allegraOuts.nonEmpty && maryOuts.nonEmpty,
      (shelleyOuts.size, allegraOuts.size, maryOuts.size)
    )
    // the flat output compares every field: its bytes, address, value, datum, script and size
    shelleyOuts.foreach(o =>
      assertEquals(roundTrip[Shelley](o), o)
      assertEquals(roundTrip[Allegra](o), o)
      assertEquals(roundTrip[Mary](o), o)
    )
    allegraOuts.foreach(o =>
      assertEquals(roundTrip[Allegra](o), o)
      assertEquals(roundTrip[Mary](o), o)
    )
    maryOuts.foreach(o => assertEquals(roundTrip[Mary](o), o))
    assert(maryOuts.exists(_.value.assets.nonEmpty), "no Mary output holds an asset")
    // the generated outputs below take these addresses: bootstrap ones are among them
    assert(
      (shelleyOuts ++ allegraOuts ++ maryOuts).exists(_.address.kind match
        case xyz.kd5ujc.scarab.ledger.Address.Kind.Byron(_) => true
        case _                                              => false),
      "no recorded output has a bootstrap address"
    )
    assertEquals(
      StoredTxOut.shelley.storedValue(
        EraTxOut.shelley.value(
          right("read")(
            ShelleyTxOut.fromStored(shelleyOuts.head)
          )
        )
      ),
      shelleyOuts.head.value
    )
  }

  test("the store's read into Shelley refuses what Shelley's outputs cannot hold") {
    val out = shelleyOuts.head
    val policy = Bytes(Vector.fill(28)(1.toByte))
    assertEquals(
      ShelleyTxOut.fromStored(
        out.copy(value = out.value.copy(assets = Map(policy -> Map(Bytes(Vector(2)) -> BigInt(1)))))
      ),
      Left(EraTxError.NotInEra(EraField.MultiAsset))
    )
    assertEquals(
      ShelleyTxOut.fromStored(out.copy(datum = Datum.Hash(Bytes(Vector.fill(32)(3.toByte))))),
      Left(EraTxError.NotInEra(EraField.Datum))
    )
    // a coin outside `Word64`, negative or too large, as an output's compact coin cannot be
    // (`Shelley/TxOut.hs:56-59`, `Coin.hs:147-154`, `Mary/Value.hs:420-426`, cardano-ledger f649f975)
    val word64 = BigInt(1) << 64
    def withCoin(c: BigInt) = out.copy(value = out.value.copy(coin = c))
    val negative = Left(EraTxError.Vocab(VocabError.Negative(VocabError.Kind.CompactCoin, -1)))
    val tooLarge =
      Left(EraTxError.Vocab(VocabError.OutOfRange(VocabError.Kind.CompactCoin, word64)))
    assertEquals(ShelleyTxOut.fromStored(withCoin(-1)), negative)
    assertEquals(AllegraTxOut.fromStored(withCoin(-1)), negative)
    assertEquals(MaryTxOut.fromStored(withCoin(-1)), negative)
    assertEquals(ShelleyTxOut.fromStored(withCoin(word64)), tooLarge)
    assertEquals(AllegraTxOut.fromStored(withCoin(word64)), tooLarge)
    assertEquals(MaryTxOut.fromStored(withCoin(word64)), tooLarge)
    assertEquals(roundTrip[Shelley](withCoin(word64 - 1)), withCoin(word64 - 1))
    assertEquals(roundTrip[Allegra](withCoin(word64 - 1)), withCoin(word64 - 1))
    assertEquals(roundTrip[Mary](withCoin(word64 - 1)), withCoin(word64 - 1))
    assertEquals(
      MaryTxOut.fromStored(out.copy(datum = Datum.Hash(Bytes(Vector.fill(32)(3.toByte))))),
      Left(EraTxError.NotInEra(EraField.Datum))
    )
  }

  test("the store's reads into Alonzo to Dijkstra refuse a coin outside Word64, as Mary's does") {
    // Their outputs hold the value compact too (`Alonzo/TxOut.hs:144-160`, `Babbage/TxOut.hs:133-158`,
    // `Coin.hs:147-154`, cardano-ledger f649f975); of lovelace alone and with assets
    val word64 = BigInt(1) << 64
    val negative = Left(EraTxError.Vocab(VocabError.Negative(VocabError.Kind.CompactCoin, -1)))
    val tooLarge =
      Left(EraTxError.Vocab(VocabError.OutOfRange(VocabError.Kind.CompactCoin, word64)))
    val outs = Vector(shelleyOuts.head) ++ maryOuts.find(_.value.assets.nonEmpty)
    assertEquals(outs.size, 2)
    outs.foreach { out =>
      def withCoin(c: BigInt) = out.copy(value = out.value.copy(coin = c))
      assertEquals(AlonzoTxOut.fromStored(withCoin(-1)), negative)
      assertEquals(BabbageTxOut.fromStored(withCoin(-1)), negative)
      assertEquals(ConwayTxOut.fromStored(withCoin(-1)), negative)
      assertEquals(DijkstraTxOut.fromStored(withCoin(-1)), negative)
      assertEquals(AlonzoTxOut.fromStored(withCoin(word64)), tooLarge)
      assertEquals(BabbageTxOut.fromStored(withCoin(word64)), tooLarge)
      assertEquals(ConwayTxOut.fromStored(withCoin(word64)), tooLarge)
      assertEquals(DijkstraTxOut.fromStored(withCoin(word64)), tooLarge)
      assertEquals(roundTrip[Alonzo](withCoin(word64 - 1)), withCoin(word64 - 1))
      assertEquals(roundTrip[Babbage](withCoin(word64 - 1)), withCoin(word64 - 1))
      assertEquals(roundTrip[Conway](withCoin(word64 - 1)), withCoin(word64 - 1))
      assertEquals(roundTrip[Dijkstra](withCoin(word64 - 1)), withCoin(word64 - 1))
    }
  }

  /** Stored outputs of lovelace only, on the recorded addresses (bootstrap addresses among them).
    */
  private def genAdaOut: Gen[FlatTxOut] =
    for
      o <- Gen.oneOf(shelleyOuts ++ allegraOuts ++ maryOuts)
      coin <- Gen.choose(BigInt(0), (BigInt(1) << 64) - 1)
      raw <- Gen.listOf(Gen.choose(0, 255).map(_.toByte)).map(xs => Bytes(xs.toVector))
      size <- Gen.choose(1, 9)
    yield FlatTxOut(raw, o.address, FlatValue(coin, Map.empty), Datum.NoDatum, None, size)

  private def genBytes(n: Int): Gen[Bytes] =
    Gen.listOfN(n, Gen.choose(0, 255).map(_.toByte)).map(xs => Bytes(xs.toVector))

  /** Stored outputs of Mary, assets among them, each quantity positive as an output's is. */
  private def genMaryOut: Gen[FlatTxOut] =
    val names =
      Gen.nonEmptyMap(
        Gen.zip(Gen.choose(0, 8).flatMap(genBytes), Gen.choose(BigInt(1), BigInt(1) << 63))
      )
    for
      ada <- genAdaOut
      assets <- Gen.mapOf(Gen.zip(genBytes(28), names))
    yield ada.copy(value = ada.value.copy(assets = assets))

  /** Stored outputs of Alonzo: Mary's, some with a datum hash. */
  private def genAlonzoOut: Gen[FlatTxOut] =
    for
      mary <- genMaryOut
      hash <- Gen.option(genBytes(32))
    yield mary.copy(datum = hash.fold(Datum.NoDatum)(Datum.Hash(_)))

  /** An output of `era`, from Shelley to Alonzo, read in its era and carried up to Alonzo. */
  private def toAlonzo(era: Era, out: FlatTxOut): AlonzoTxOut = era match
    case Era.Shelley =>
      AlonzoTxOut.translate(
        MaryTxOut.translate(AllegraTxOut.translate(right("Shelley")(ShelleyTxOut.fromStored(out))))
      )
    case Era.Allegra =>
      AlonzoTxOut.translate(MaryTxOut.translate(right("Allegra")(AllegraTxOut.fromStored(out))))
    case Era.Mary   => AlonzoTxOut.translate(right("Mary")(MaryTxOut.fromStored(out)))
    case Era.Alonzo => right("Alonzo")(AlonzoTxOut.fromStored(out))
    case other      => fail(s"not an era from Shelley to Alonzo: $other")

  /** An output at Alonzo and at each era after it to the tip, in the form the store keeps. */
  private final case class AtEach(
      alonzo: FlatTxOut,
      babbage: FlatTxOut,
      conway: FlatTxOut,
      dijkstra: FlatTxOut
  ):
    def all: Vector[FlatTxOut] = Vector(alonzo, babbage, conway, dijkstra)

  /** An output of `era` read in its era and carried to the tip: into Babbage
    * ([[BabbageTxOut.translate]]), Conway and Dijkstra.
    */
  private def carried(era: Era, out: FlatTxOut): AtEach =
    val alonzo = toAlonzo(era, out)
    val babbage = BabbageTxOut.translate(alonzo)
    val conway = ConwayTxOut.translate(babbage)
    val dijkstra = right("Dijkstra")(DijkstraTxOut.translate(conway))
    AtEach(
      AlonzoTxOut.toStored(alonzo),
      BabbageTxOut.toStored(babbage),
      ConwayTxOut.toStored(conway),
      DijkstraTxOut.toStored(dijkstra)
    )

  /** The output read at Alonzo and at each era after it. None of these outputs holds a reference
    * script, which alone the crossing into Dijkstra writes anew (`Translate.upgradeTxOut`).
    */
  private def readAtEach(out: FlatTxOut): AtEach =
    AtEach(
      AlonzoTxOut.toStored(right("Alonzo")(AlonzoTxOut.fromStored(out))),
      BabbageTxOut.toStored(right("Babbage")(BabbageTxOut.fromStored(out))),
      ConwayTxOut.toStored(right("Conway")(ConwayTxOut.fromStored(out))),
      DijkstraTxOut.toStored(right("Dijkstra")(DijkstraTxOut.fromStored(out)))
    )

  test("a recorded output read in its era and carried to the tip is the output read at each era") {
    // design §3.6, from each era before Babbage through Babbage, Conway and Dijkstra
    assert(alonzoOuts.nonEmpty, "no recorded Alonzo output")
    // no recorded Alonzo output names a datum by its hash: the property below generates such outputs
    for
      (era, outs) <- Vector(
        Era.Shelley -> shelleyOuts,
        Era.Allegra -> allegraOuts,
        Era.Mary -> maryOuts,
        Era.Alonzo -> alonzoOuts
      )
      o <- outs
    do
      assertEquals(carried(era, o), readAtEach(o), s"$era ${hex(o.raw)}")
      carried(era, o).all.foreach(c => assertEquals(c, o, s"$era ${hex(o.raw)}"))
  }

  /** A Conway output carried into Dijkstra is the stored output read there once the crossing has
    * rewritten it (`Translate.upgradeTxOut`, which writes a native reference script anew and keeps
    * every other output), in the form the store keeps.
    */
  private def carriedToDijkstra(conway: ConwayTxOut, out: FlatTxOut, what: String): Unit =
    assertEquals(
      DijkstraTxOut.toStored(right("Dijkstra")(DijkstraTxOut.translate(conway))),
      DijkstraTxOut.toStored(
        right("read at Dijkstra")(DijkstraTxOut.fromStored(Translate.upgradeTxOut(out)))
      ),
      what
    )

  /** A stored Babbage output in the map form holding the script of `scriptHex` as its reference
    * script.
    */
  private def withReferenceScript(scriptHex: String): FlatTxOut =
    val size = right("hex")(Bytes.fromHex(scriptHex)).size
    val wrapped =
      if size < 24 then f"d818${0x40 + size}%02x$scriptHex" else f"d81858$size%02x$scriptHex"
    right("output")(
      FlatTxOut.decode(
        read(right("hex")(Bytes.fromHex(s"a300581d61${"ab" * 28}011a000f424003$wrapped"))),
        xyz.kd5ujc.scarab.ledger.Address.Mode.Rigorous,
        FlatTxOut.Forms.PairDatumHashOrMap,
        xyz.kd5ujc.scarab.ledger.ScriptKind.newestKnown
      )
    )

  // a native reference script in the encoding Allegra's constructors write, one whose list is of
  // indefinite length, which the crossing into Dijkstra writes anew, and a Plutus V2 script
  private lazy val referenceScripts = Vector(
    s"82008201818200581c${"44" * 28}",
    s"820082019f8200581c${"44" * 28}ff",
    "8202420102"
  ).map(withReferenceScript)

  test("a recorded Babbage or Conway output carried to the tip is the output read at each era") {
    // design §3.6, from Babbage and Conway: the crossing into Dijkstra rewrites an output whose
    // encoding changes there, so the output read at Dijkstra is the rewritten one; outputs holding
    // a reference script of each kind are added to the recorded ones
    assert(babbageOuts.nonEmpty && conwayOuts.nonEmpty, (babbageOuts.size, conwayOuts.size))
    assert(
      referenceScripts.exists(o => Translate.upgradeTxOut(o).raw != o.raw),
      "no output's native reference script is written anew at the crossing"
    )
    (babbageOuts ++ referenceScripts).foreach { o =>
      val babbage = right("Babbage")(BabbageTxOut.fromStored(o))
      val conway = ConwayTxOut.translate(babbage)
      assertEquals(BabbageTxOut.toStored(babbage), o)
      assertEquals(ConwayTxOut.toStored(conway), o)
      assertEquals(conway, right("Conway")(ConwayTxOut.fromStored(o)), s"Babbage ${hex(o.raw)}")
      carriedToDijkstra(conway, o, s"Babbage ${hex(o.raw)}")
    }
    (conwayOuts ++ referenceScripts).foreach(o =>
      carriedToDijkstra(right("Conway")(ConwayTxOut.fromStored(o)), o, s"Conway ${hex(o.raw)}")
    )
  }

  property(
    "an output read in Shelley, Allegra, Mary or Alonzo and carried to the tip is the one read there"
  ) {
    forAll(
      Gen.oneOf(Era.Shelley, Era.Allegra, Era.Mary, Era.Alonzo),
      genAdaOut,
      genMaryOut,
      genAlonzoOut
    ) { (era, ada, multi, alonzo) =>
      val out = era match
        case Era.Mary   => multi
        case Era.Alonzo => alonzo
        case _          => ada
      val each = carried(era, out)
      val readInMary = era match
        case Era.Alonzo => Prop.passed
        case _          => Prop(roundTrip[Mary](out) == out)
      Prop(each == readAtEach(out)) && Prop(each.all.forall(_ == out)) && readInMary
    }
  }

  test("a stored Mary value with a zero quantity or an empty policy is not read back unchanged") {
    // Mary's value is canonical (`canonicalMap`, `Data/CanonicalMaps.hs`, cardano-ledger f649f975):
    // its read of the store drops what is zero, so such a stored value is not written back as it was
    val out = maryOuts.head
    val policy = Bytes(Vector.fill(28)(1.toByte))
    Vector(
      Map(policy -> Map(Bytes(Vector(2)) -> BigInt(0))),
      Map(policy -> Map.empty[Bytes, BigInt])
    ).foreach { assets =>
      val stored = out.copy(value = FlatValue(out.value.coin, assets))
      assertEquals(roundTrip[Mary](stored), out.copy(value = FlatValue(out.value.coin, Map.empty)))
    }
  }
