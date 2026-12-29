// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.era.dijkstra

import io.circe.{Json, parser}
import java.nio.file.{Files, Path}
import munit.ScalaCheckSuite
import org.scalacheck.{Gen, Prop}
import org.scalacheck.Prop.forAll
import scala.jdk.CollectionConverters.*
import xyz.kd5ujc.scarab.ledger.EraDefaultReaders.*
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.ledger.{
  Address,
  ByteStrings,
  CborRead,
  Credential,
  DecoderVersion,
  LedgerDecodeError,
  PreprodDeepTx,
  TxOut
}
import xyz.kd5ujc.scarab.ledger.dijkstra.{DijkstraScript as FlatDijkstraScript, V12}
import xyz.kd5ujc.scarab.ledger.era.{BothLevels, EraTxBody, EraTxError, TxLevel}
import xyz.kd5ujc.scarab.ledger.era.conway.{ConwayTimelock, ConwayTxOut}
import xyz.kd5ujc.scarab.protocol.Era

/** Dijkstra's native script ([[DijkstraNativeScript]]) against the Leios build:
  *   - every native script of every transaction the build accepted in
  *     `fixtures/reference/leios-testnet-blocks` (witness sets, auxiliary data, reference scripts,
  *     sub-transactions) reads, with its bytes and hash, and between them every constructor occurs;
  *   - the scripts the corpus names by their bytes read or are refused as the build did with the
  *     transaction that holds them;
  *   - the decoder agrees with the block decoder's ([[FlatDijkstraScript.native]]) on each of those
  *     and on malformed forms, verdict and refusal alike;
  *   - a Conway script carried into Dijkstra keeps its bytes and its hash, as w49's
  *     `upgradeNativeScript` does (#1691), on the native reference scripts of
  *     `fixtures/reference/dijkstra-translation` and on generated scripts in every form the
  *     reference's own property writes.
  */
class DijkstraNativeScriptSuite extends ScalaCheckSuite:
  private given xyz.kd5ujc.scarab.ledger.ByteStrings =
    xyz.kd5ujc.scarab.ledger.dijkstra.V12.byteStrings(
      xyz.kd5ujc.scarab.protocol.ReferenceBuild.Leios
    )
  private def hex(s: String): Bytes = Bytes.fromHex(s).fold(e => fail(e.toString), identity)

  private def lines(path: String): Vector[Json] =
    Files
      .readAllLines(Path.of(path))
      .asScala
      .toVector
      .filter(_.nonEmpty)
      .map(l => parser.parse(l).fold(e => fail(e.message), identity))

  private def field(j: Json, path: String*): Option[Json] =
    path.foldLeft(j.hcursor: io.circe.ACursor)(_.downField(_)).focus

  private def string(j: Json, path: String*): String =
    field(j, path*).flatMap(_.asString).getOrElse(fail(s"${path.mkString(".")} missing"))

  // Both decoders on the encoding `raw`: this type's and the block decoder's.
  private def ours(raw: Bytes): Either[LedgerDecodeError, DijkstraNativeScript] =
    CborRead.decode(raw).flatMap(DijkstraNativeScript.read)
  private def theirs(raw: Bytes): Either[LedgerDecodeError, FlatDijkstraScript] =
    CborRead.decode(raw).flatMap(FlatDijkstraScript.native)

  // less the cases whose verdict the build's new pin changed ([[LeiosPinChanges]])
  private val blocks = lines("fixtures/reference/leios-testnet-blocks/cases.jsonl")
    .filter(r => xyz.kd5ujc.scarab.ledger.LeiosPinChanges.unchanged(string(r, "name")))
  private val txs = blocks.filter(r => string(r, "kind") == "tx")

  private def accepted(r: Json): Boolean = field(r, "accepted").flatMap(_.asBoolean).contains(true)

  /** The native scripts of a transaction the build read: its witness set's, its auxiliary data's,
    * its outputs' reference scripts, and those of each sub-transaction.
    */
  private def natives(tx: DijkstraTx[TxLevel.Top]): Vector[Bytes] =
    val b = EraTxBody.dijkstra
    def ofWits(w: DijkstraTxWits, aux: Option[DijkstraTxAuxData]) =
      w.scriptArrival
        .flatMap(h => w.scripts.get(h))
        .flatMap(DijkstraScript.instance.getNativeScript)
        .map(_.raw) ++
        aux.toVector.flatMap(_.nativeScripts).map(_.raw)
    // the outputs' reference scripts, each output read again by the output decoder
    def ofOutputs(outputs: Vector[DijkstraTxOut]) = outputs
      .map(o =>
        xyz.kd5ujc.scarab.ledger.dijkstra.DijkstraTxOut
          .decode(DijkstraCorpus.node(o.rep.raw))
          .fold(e => fail(e.toString), identity)
      )
      .flatMap(_.referenceScript)
      .collect { case FlatDijkstraScript.Native(raw) => raw }
    val top = ofWits(tx.wits, tx.auxData) ++
      ofOutputs(b.allSizedOutputs[TxLevel.Top](tx.body)(using BothLevels.Top).map(_.value))
    top ++ b
      .subTransactions(tx.body)
      .toVector
      .flatMap(s =>
        ofWits(s.wits, s.auxData) ++
          ofOutputs(b.outputs[TxLevel.Sub](s.body)(using BothLevels.Sub))
      )

  private val readScripts: Vector[(String, Bytes)] = txs.filter(accepted).flatMap { r =>
    val raw = hex(string(r, "bytes"))
    CborRead
      .decode(raw, V12.nestedLimits)
      .fold(e => fail(s"${string(r, "name")}: not CBOR: $e"), DijkstraTx.inBlock)
      .fold(e => fail(s"${string(r, "name")}: the build accepted it: $e"), natives)
      .map(string(r, "name") -> _)
  }

  test("every native script the build read reads, with its bytes and its hash") {
    assert(readScripts.nonEmpty)
    readScripts.foreach { (name, raw) =>
      val script = ours(raw).fold(e => fail(s"$name: $e"), identity)
      assertEquals(script.raw, raw, name)
      assertEquals(script.hash, FlatDijkstraScript.Native(raw).hash, name)
    }
  }

  test("the scripts the build read hold every constructor, the guard among them") {
    import DijkstraNativeScript.Form
    // the constructors of every level of every script, walked on the heap
    def forms(s: DijkstraNativeScript): Vector[Form] =
      Iterator
        .iterate((Vector(s), Vector.empty[Form])) { (todo, seen) =>
          (todo.tail ++ subs(todo.head), seen :+ todo.head.form)
        }
        .dropWhile(_._1.nonEmpty)
        .next()
        ._2
    def subs(s: DijkstraNativeScript): Vector[DijkstraNativeScript] =
      s.getRequireAllOf
        .orElse(s.getRequireAnyOf)
        .orElse(s.getRequireMOf.map(_._2))
        .getOrElse(
          Vector.empty
        )
    // one per constructor, by an exhaustive match: a new constructor fails to compile here
    enum Kind:
      case Signature, AllOf, AnyOf, MOf, Start, Expire, Guard
    def kind(f: Form): Kind = f match
      case Form.RequireSignature(_) => Kind.Signature
      case Form.RequireAllOf(_)     => Kind.AllOf
      case Form.RequireAnyOf(_)     => Kind.AnyOf
      case Form.RequireMOf(_, _)    => Kind.MOf
      case Form.TimeStart(_)        => Kind.Start
      case Form.TimeExpire(_)       => Kind.Expire
      case Form.RequireGuard(_)     => Kind.Guard
    val seen = readScripts.flatMap((_, raw) => ours(raw).toOption.toVector.flatMap(forms))
    assertEquals(seen.map(kind).toSet, Kind.values.toSet)
  }

  /** The scripts the corpus names by their encoding (`tx witnesses native script <hex>`), with the
    * build's verdict on the transaction holding one.
    */
  private val named: Vector[(Bytes, Boolean)] = txs.flatMap { r =>
    val prefix = "tx witnesses native script "
    val name = string(r, "name")
    // the names that end in an encoding, not those that describe one ("nested 1000 deep")
    val encoding = name.drop(prefix.length)
    Option
      .when(name.startsWith(prefix) && encoding.forall(c => "0123456789abcdef".contains(c)))(
        (hex(encoding), accepted(r))
      )
      .toVector
  }

  test("a script the corpus names reads as the build read the transaction holding it") {
    assertEquals(named.size, 10)
    named.foreach((raw, verdict) => assertEquals(ours(raw).isRight, verdict, raw.hex))
  }

  /** Malformed forms at each of the decoder's checks: an unknown tag, a tag in a wider head, each
    * constructor with an item too few or too many, a key hash of 27 bytes, `m` past a signed 64-bit
    * integer, a slot past `Word64`, a guard whose credential has an unknown tag, a sub-script that
    * is malformed, an empty and a non-list script, and lists in each form.
    */
  private val forms: Vector[String] = Vector(
    "8200581c" + "11" * 28,
    "8201" + "80",
    "82019f" + "8200581c" + "11" * 28 + "ff",
    "8202" + "81" + "8200581c" + "11" * 28,
    "8303" + "01" + "82" + "8200581c" + "11" * 28 + "8204" + "00",
    "8303" + "3b7fffffffffffffff" + "80",
    "8303" + "1b7fffffffffffffff" + "80",
    "8303" + "1b8000000000000000" + "80",
    "8303" + "3b8000000000000000" + "80",
    "8204" + "1bffffffffffffffff",
    "8205" + "c249010000000000000000",
    "8206" + "8200581c" + "22" * 28,
    "8206" + "8201581c" + "22" * 28,
    "8206" + "8202581c" + "22" * 28,
    "8206" + "8201581b" + "22" * 27,
    "8207" + "00",
    "8218" + "00",
    "820600",
    "83060000",
    "8100",
    "80",
    "00",
    "8200581b" + "11" * 27,
    "8201" + "81" + "8207" + "00",
    "8201" + "a0",
    "9f00581c" + "11" * 28 + "ff"
  )

  test("the decoder agrees with the block decoder's, verdict and refusal") {
    (forms ++ named.map(_._1.hex) ++ readScripts.map(_._2.hex)).foreach { h =>
      val raw = hex(h)
      assertEquals(ours(raw).map(_.raw), theirs(raw).map(_ => raw), h)
    }
    // the malformed forms are refused, so the comparison covers refusals too
    assert(forms.count(h => ours(hex(h)).isLeft) >= 12)
  }

  test("each constructor answers its own reader and no other") {
    val guard = ours(hex("8206" + "8201581c" + "22" * 28)).fold(e => fail(e.toString), identity)
    assertEquals(guard.getRequireGuard, Some(Credential.Script(hex("22" * 28))))
    assertEquals(guard.getRequireSignature, None)
    val mOf = ours(hex("8303" + "3b7fffffffffffffff" + "80")).fold(e => fail(e.toString), identity)
    assertEquals(mOf.getRequireMOf, Some((BigInt(Long.MinValue), Vector.empty)))
    assertEquals(mOf.getRequireGuard, None)
    val expire = ours(hex("8205" + "1bffffffffffffffff")).fold(e => fail(e.toString), identity)
    assertEquals(expire.getTimeExpire, Some(BigInt("18446744073709551615")))
    assertEquals(expire.getTimeStart, None)
  }

  // What the Leios build's ledger gives for `[1, [[4, 0], [5, 0]]]` read at version 12, as a probe
  // of the pinned image printed it on 2026-11-15 (`originalBytes`, `hashScript`, `==`).
  private val decodedNoBytesHash = "0d94e174732ef9aae73f395ab44507bfa983d65023c11a951f0c32e4"

  test("a decoded sub-script has no bytes, as the reference reads it, and equals any other") {
    val script = ours(hex("820182820400820500")).fold(e => fail(e.toString), identity)
    val subs = script.getRequireAllOf.getOrElse(fail("not all-of"))
    assertEquals(script.raw, hex("820182820400820500"))
    assertEquals(subs.map(_.raw), Vector(Bytes.empty, Bytes.empty))
    assertEquals(subs.map(_.hash.hex), Vector(decodedNoBytesHash, decodedNoBytesHash))
    // `[4, 0]` and `[5, 0]` compare equal: their memoized hashes are both the default
    assertEquals(subs(0), subs(1))
    assertEquals(subs.map(_.getTimeStart), Vector(Some(BigInt(0)), None))
    // a script with bytes is unequal to a decoded sub-script
    assertNotEquals(ours(hex("820400")).fold(e => fail(e.toString), identity), subs(0))
  }

  // A Conway script read at Conway's version, as a stored output's reference script is.
  private def conwayScript(raw: Bytes): Either[EraTxError, ConwayTimelock] =
    given ByteStrings = ByteStrings.of(DecoderVersion.of(Era.Conway))
    CborRead.decode(raw).left.map(EraTxError.Decode(_)).flatMap(ConwayTimelock.decode)

  test("a translated script keeps its bytes, and its sub-scripts the empty bytes Conway's hold") {
    // `upgradeNativeScript` (cardano-ledger fa5547e6 `Dijkstra/Scripts.hs:437-446`) rewraps each
    // level with the bytes it memoizes: the root its own, an indefinite list here, and each
    // sub-script the empty bytes Conway's decoder gives it (`decodeNoBytesTimelock`,
    // `Allegra/Scripts.hs:289-291`), memoized afresh (`pattern Memo`, `MemoBytes/Internal.hs:123-127`)
    val raw = hex("82019f820400820500ff")
    val conway = conwayScript(raw).fold(e => fail(e.toString), identity)
    val translated = DijkstraNativeScript.translate(conway).fold(e => fail(e.toString), identity)
    assertEquals(translated.raw, raw)
    assertEquals(translated.hash, conway.rep.hash)
    // equal to the script Dijkstra's decoder reads from the same bytes, as the reference's
    // `nativeScriptUpgradeSpec` asserts (`libs/cardano-ledger-api/testlib/Test/Cardano/Ledger/Api/
    // Upgrade.hs:155-179` at fa5547e6)
    assertEquals(Right(translated), ours(raw))
    val subs = translated.getRequireAllOf.getOrElse(fail("not all-of"))
    assertEquals(subs.map(_.raw), Vector(Bytes.empty, Bytes.empty))
    assertEquals(subs.map(_.hash.hex), Vector(decodedNoBytesHash, decodedNoBytesHash))
    assertEquals(subs.map(_.getTimeStart), Vector(Some(BigInt(0)), None))
    // memoized afresh, their hash is that of no bytes, not the default a decoded sub-script has
    assertEquals(subs(0), subs(1))
    val decodedSub = ours(raw).toOption.flatMap(_.getRequireAllOf).flatMap(_.headOption)
    assertNotEquals(Some(subs(0)), decodedSub)
  }

  test("a script as deep as a block reads on a small stack") {
    // `[1, [[1, [ … [0, keyhash] … ]]]]`, 20,000 levels
    val raw = hex(("8201" + "81").repeat(20000) + "8200581c" + "11" * 28)
    assertEquals(PreprodDeepTx.onSmallStack(ours(raw)).map(_.raw), Right(raw))
  }

  test(
    "a guard-free script's time-lock tree is the one the time-lock reader reads; a guard has none"
  ) {
    given xyz.kd5ujc.scarab.ledger.ByteStrings = xyz.kd5ujc.scarab.ledger.ByteStrings.Chunked
    val key = "8200581c" + "22" * 28
    // all of: a signature, any of a validity start, 2 of an end and the signature
    val guardFree =
      hex("8201" + "83" + key + "820281820401" + "8303" + "02" + "82" + "820505" + key)
    val flatTree = CborRead
      .decode(guardFree)
      .flatMap(
        xyz.kd5ujc.scarab.ledger.Script
          .native(_, xyz.kd5ujc.scarab.ledger.NativeScript.Form.Timelock)
      )
      .fold(e => fail(e.toString), _.native)
    assertEquals(ours(guardFree).map(_.timelock), Right(flatTree))
    assert(flatTree.isDefined)
    // the same, with a guard nested two levels down
    val guarded = hex("8201" + "82" + key + "820281" + "8206" + "8200581c" + "33" * 28)
    assertEquals(ours(guarded).map(_.timelock), Right(None))
  }

  test("a script as deep as a block has its time-lock tree on a small stack") {
    val raw = hex(("8201" + "81").repeat(20000) + "8200581c" + "11" * 28)
    val script = ours(raw).fold(e => fail(e.toString), identity)
    val tree = PreprodDeepTx.onSmallStack(Right(script.timelock)).fold(identity, identity)
    assert(tree.isDefined)
    val guarded = hex(("8201" + "81").repeat(20000) + "8206" + "8200581c" + "11" * 28)
    val deepGuard = ours(guarded).fold(e => fail(e.toString), identity)
    assertEquals(PreprodDeepTx.onSmallStack(Right(deepGuard.timelock)), Right(None))
  }

  // ---- the translation from Conway

  private val translations = lines("fixtures/reference/dijkstra-translation/cases.jsonl")

  private def conwayOutput(raw: Bytes): ConwayTxOut =
    given ByteStrings = ByteStrings.of(DecoderVersion.of(Era.Conway))
    TxOut
      .fromBytes(raw, Address.Mode.of(Era.Conway))
      .left
      .map(_.toString)
      .flatMap(ConwayTxOut.fromStored(_).left.map(_.toString))
      .fold(e => fail(e), identity)

  private val nativeTranslations = translations.flatMap { row =>
    val name = string(row, "name")
    val out = conwayOutput(hex(string(row, "txOut")))
    out.rep.scriptRef
      .flatMap(s => xyz.kd5ujc.scarab.ledger.era.conway.ConwayScript.instance.getNativeScript(s))
      .map(native => (name, native, row))
  }

  test("the translation corpus holds native reference scripts of each form") {
    assert(nativeTranslations.sizeIs >= 10, nativeTranslations.size.toString)
  }

  // The fixture's `dijkstraScript` column is w47's (cardano-ledger 9df9f98c `upgradeTimelock`, a
  // fresh encoding). w49 keeps the Conway script's bytes and hash, which its oracle run gave on
  // every case: its `conwayScript` column, unchanged between the builds, is the expectation until
  // the fixture is measured again at w49 (#1691).
  nativeTranslations.foreach { (name, native, row) =>
    test(s"$name: a Conway script carried into Dijkstra keeps its bytes and hash, as w49's") {
      val translated = DijkstraNativeScript.translate(native).fold(e => fail(e.toString), identity)
      assertEquals(translated.raw, hex(string(row, "reference", "conwayScript", "bytes")))
      assertEquals(translated.hash, hex(string(row, "reference", "conwayScript", "hash")))
    }
  }

  test("the corpus holds native scripts w47 encoded anew, which w49 keeps") {
    val changedAtW47 = nativeTranslations.count((_, _, row) =>
      string(row, "reference", "conwayScript", "bytes") !=
        string(row, "reference", "dijkstraScript", "bytes")
    )
    assert(changedAtW47 >= 10, changedAtW47.toString)
  }

  // ---- `nativeScriptUpgradeSpec @DijkstraEra` (cardano-ledger fa5547e6
  // `libs/cardano-ledger-api/testlib/Test/Cardano/Ledger/Api/Upgrade.hs:155-179`, run by
  // `libs/cardano-ledger-api/test/Tests.hs:68`): a Conway native script with each list written
  // definite or indefinite at random, read at Conway's version and at Dijkstra's, has one hash,
  // and its upgrade is the script Dijkstra reads. The integers and the key hash's length are
  // also written in longer heads than needed at random, the other forms a Conway output may hold.

  private def cborHead(major: Int, n: BigInt, longer: Int): String =
    val widths = Vector(0, 1, 2, 4, 8)
    val shortest = widths.indexWhere(w => if w == 0 then n < 24 else n < (BigInt(1) << (8 * w)))
    val w = widths(math.min(widths.size - 1, shortest + longer))
    val code = if w == 0 then n.toInt else Map(1 -> 24, 2 -> 25, 4 -> 26, 8 -> 27)(w)
    val argument = if w == 0 then "" else n.toString(16).reverse.padTo(2 * w, '0').reverse
    f"${(major << 5) | code}%02x" + argument

  private val longer: Gen[Int] = Gen.frequency(3 -> Gen.const(0), 1 -> Gen.choose(1, 4))

  private def uint(n: BigInt): Gen[String] = longer.map(cborHead(0, n, _))

  private def int(n: BigInt): Gen[String] =
    if n >= 0 then uint(n) else longer.map(cborHead(1, -1 - n, _))

  private def list(items: Vector[String]): Gen[String] =
    Gen.oneOf(true, false).map {
      case true  => "9f" + items.mkString + "ff"
      case false => cborHead(4, items.size, 0) + items.mkString
    }

  private def constructor(tag: Int, fields: String*): Gen[String] =
    uint(tag).flatMap(t => list((t +: fields).toVector))

  private def genScript(depth: Int): Gen[String] =
    val key = for
      fill <- Gen.choose(0, 255)
      length <- longer.map(cborHead(2, 28, _))
      s <- constructor(0, length + f"$fill%02x" * 28)
    yield s
    val slot = Gen.oneOf(
      Gen.choose(0L, Long.MaxValue).map(BigInt(_)),
      Gen.const(BigInt("18446744073709551615"))
    )
    val leaves = Gen.oneOf(
      key,
      slot.flatMap(uint).flatMap(constructor(4, _)),
      slot.flatMap(uint).flatMap(constructor(5, _))
    )
    if depth == 0 then leaves
    else
      val subs = Gen
        .frequency(4 -> Gen.choose(0, 3), 1 -> Gen.choose(23, 25))
        .flatMap(Gen.listOfN(_, genScript(depth - 1)))
        .flatMap(ss => list(ss.toVector))
      Gen.frequency(
        3 -> leaves,
        1 -> subs.flatMap(constructor(1, _)),
        1 -> subs.flatMap(constructor(2, _)),
        1 -> (for
          m <- Gen.choose(Long.MinValue, Long.MaxValue).map(BigInt(_))
          mHead <- int(m)
          ss <- subs
          s <- constructor(3, mHead, ss)
        yield s)
      )

  property("a Conway script in any form carries into Dijkstra as the script Dijkstra reads") {
    forAll(genScript(2)) { encoded =>
      val raw = hex(encoded)
      val outcome = for
        conway <- conwayScript(raw)
        dijkstra <- ours(raw).left.map(EraTxError.Decode(_))
        translated <- DijkstraNativeScript.translate(conway)
        flat <- theirs(raw).left.map(EraTxError.Decode(_))
      yield Prop(translated == dijkstra) && Prop(translated.raw == raw) &&
        Prop(translated.hash == conway.rep.hash) && Prop(flat == FlatDijkstraScript.Native(raw))
      outcome.fold(e => Prop(false) :| s"${raw.hex}: $e", identity)
    }
  }

  // `hashScript` of Dijkstra, the hash each native script memoizes (an Optimisation approved for
  // #1380 on 2026-12-10, REF-6), against the hash of every era: Blake2b-224 of the prefix `0` and
  // the original bytes, a decoded sub-script's the empty bytes
  private def hashesAsEveryEra(script: DijkstraNativeScript): Boolean =
    val s = DijkstraScript.instance
    def one(level: DijkstraNativeScript): Boolean =
      val wrapped = s.fromNativeScript(level)
      val fresh = xyz.kd5ujc.scarab.crypto.Blake2b.hash224
        .hash(Bytes(Vector(s.scriptPrefixTag(wrapped))) ++ s.originalBytes(wrapped))
      s.hashScript(wrapped) == fresh && s.hashScript(wrapped) == fresh
    // every level, a tail-recursive walk: a script may be as deep as a block
    @scala.annotation.tailrec
    def walk(todo: List[DijkstraNativeScript]): Boolean = todo match
      case Nil => true
      case level :: rest =>
        one(level) && walk(
          level.getRequireAllOf
            .orElse(level.getRequireAnyOf)
            .orElse(level.getRequireMOf.map(_._2))
            .fold(rest)(_.toList ++ rest)
        )
    walk(List(script))

  property("a native script's memoized hash is the hash of its prefix and bytes, its subs' too") {
    forAll(genScript(2)) { encoded =>
      ours(hex(encoded)).fold(e => Prop(false) :| s"$encoded: $e", s => Prop(hashesAsEveryEra(s)))
    }
  }

  test("every native script the build read hashes as every era hashes a script") {
    readScripts.foreach { (name, raw) =>
      assert(hashesAsEveryEra(ours(raw).fold(e => fail(s"$name: $e"), identity)), name)
    }
  }

  test("a deep Conway script carries into Dijkstra on a small stack, its bytes kept") {
    val depth = 1000
    // each level an indefinite list of one, a form w47's translation wrote anew
    val raw = hex(("82019f").repeat(depth) + "8200581c" + "11" * 28 + "ff".repeat(depth))
    val conway = conwayScript(raw).fold(e => fail(e.toString), identity)
    val translated: Either[EraTxError, DijkstraNativeScript] =
      PreprodDeepTx.onSmallStack(DijkstraNativeScript.translate(conway))
    assertEquals(translated.map(_.raw), Right(raw))
  }
