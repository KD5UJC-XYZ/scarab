// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.storage

import xyz.kd5ujc.scarab.ledger.EraDefaultReaders.*
import xyz.kd5ujc.scarab.ledger.testByteStrings
import java.nio.file.{Files, Path}
import xyz.kd5ujc.scarab.codec.{Bytes, Cbor, Node, Tree, Value as C}
import xyz.kd5ujc.scarab.ledger.Block
import xyz.kd5ujc.scarab.plutus.PlutusData
import xyz.kd5ujc.scarab.uplc.builtin.core.DataSerialisation
import munit.FunSuite
import xyz.kd5ujc.scarab.ledger.*
import xyz.kd5ujc.scarab.ledger.TestLedger.*
import xyz.kd5ujc.scarab.ledger.era.{EraScript, EraTx, TxLevel}
import xyz.kd5ujc.scarab.ledger.era.conway.ConwayTx

/** Preprod transaction f90dce57 (block 5,183,974, slot 133,883,340, epoch 313) carries a native
  * script nested 5,383 levels deep (CBOR depth 10,772). The first preprod sync of the Scala node
  * stopped there (`decode block: depth limit exceeded`); the Haskell nodes accepted the block,
  * having no nesting limit but the size of the block. These tests run on a 256 KiB stack, which a
  * recursive function over that depth overflows, with items nested as deeply as a 90 KB block (the
  * mainnet and preprod maximum block body size) can hold them.
  */
class DeepNestingSuite extends FunSuite:
  private val dir = Path.of("fixtures/preprod")
  private def hex(s: String): Bytes = Bytes.fromHex(s).fold(e => fail(e.toString), identity)
  private def raw(xs: Int*): Bytes = Bytes.fromArray(xs.map(_.toByte).toArray)
  private def repeat(unit: Bytes, n: Int): Bytes =
    val a = unit.toArray
    val out = new Array[Byte](a.length * n)
    var i = 0
    while i < n do
      System.arraycopy(a, 0, out, i * a.length, a.length)
      i += 1
    Bytes.fromArray(out)

  /** The depth of a 90,112-byte block body, the most a block can nest items. */
  private val MaxLevels = 90000

  private def onSmallStack[A](body: => A): A = PreprodDeepTx.onSmallStack(body)

  // --- the recorded transaction ------------------------------------------------------------------

  private def parsed: ConwayTx = PreprodDeepTx.parsed

  private def nativeDepth(s: NativeScript): Int =
    var depth = 0
    var cur = s
    var more = true
    while more do
      cur match
        case NativeScript.AllOf(Vector(next)) =>
          depth += 1
          cur = next
        case _ => more = false
    depth

  test("the recorded transaction decodes on a small stack, its script 5,383 levels deep") {
    val tx = onSmallStack(parsed)
    val t = EraTx.conway
    assertEquals(
      t.bodyOf.id[TxLevel.Top](tx.body)(using t.bodyOf.top).hex,
      "f90dce5765108da976abdbb9fc618f9a6ffd9fa4d93b2f288eed1808545424c9"
    )
    assertEquals(tx.wits.scripts.size, 1)
    val eraScript = tx.wits.scripts.head._2
    val script = EraScript.conway.getNativeScript(eraScript).get.rep.script
    assertEquals(nativeDepth(script), 5383)
    assertEquals(
      EraScript.conway.hashScript(eraScript).hex,
      "ff3efca65569f6b0b868a3d34abdb1ad8eccf745e0da71fa94fb4f18"
    )
    // the one vkey witness is the signature the innermost script asks for
    assertEquals(tx.wits.vkeys.size, 1)
    assert(
      script.eval(
        Set(tx.wits.vkeys.head.keyHash),
        None,
        None
      )
    )
    assert(!onSmallStack(script.eval(Set.empty, None, None)))
  }

  test("the recorded transaction passes the ledger rules") {
    val world = PreprodDeepTx.ledger
    val e = env.copy(slot = PreprodDeepTx.Slot, epoch = PreprodDeepTx.Epoch)
    // ADR 0011: Conway's decoder reads the script, and Conway's LEDGER evaluates it through a fold,
    // on the small stack
    val outcome = onSmallStack {
      val tx = xyz.kd5ujc.scarab.ledger.era.conway.ConwayTx
        .fromEnvelope(PreprodDeepTx.bytes, xyz.kd5ujc.scarab.protocol.StateLayout.Node11_1)
        .fold(err => fail(s"Conway's decoder: $err"), identity)
      xyz.kd5ujc.scarab.ledger.era.conway.ConwayTestKit.eraLedger(world, tx, e)
    }
    outcome match
      case Right(Right(_)) => ()
      case other           => fail(s"refused or not judged: $other")
  }

  // --- native scripts ------------------------------------------------------------------------------

  private def nested(levels: Int): Bytes =
    // all [ all [ ... sig ]]: `82 01 81` per level, then `82 00 581c <hash>`
    repeat(raw(0x82, 0x01, 0x81), levels) ++ raw(0x82, 0x00, 0x58, 0x1c) ++ repeat(raw(0xab), 28)

  test("a native script as deep as a block holds decodes, evaluates, and persists") {
    val n = 30000 // 3 bytes a level
    onSmallStack {
      val root = Cbor.decode(nested(n)).fold(e => fail(e.toString), identity)
      val script =
        NativeScript.decode(root, NativeScript.Form.Timelock).fold(e => fail(e.message), identity)
      assertEquals(nativeDepth(script), n)
      assert(script.eval(Set(repeat(raw(0xab), 28)), None, None))
      assert(!script.eval(Set.empty, None, None))
      assertEquals(Script.native(root, NativeScript.Form.Timelock).map(_.hash.size), Right(28))
      // compared through their encodings: `==` on the case classes recurses
      val out = Codec.encode(script)
      val back = Codec.decode[NativeScript](out).fold(e => fail(e.toString), identity)
      assertEquals(nativeDepth(back), n)
      assert(java.util.Arrays.equals(Codec.encode(back), out))
      // the recorded bytes come back out of the value, level for level
      assertEquals(Cbor.encode(root.value).map(_.size.toLong), Right(root.original.size.toLong))
    }
  }

  test("a native script as deep as a block holds is written back as read, on a small stack") {
    val writer = haskell.state.ConwayCodecs.script
    val n = 30000
    onSmallStack {
      val script = Cbor
        .decode(nested(n))
        .flatMap(Script.native(_, NativeScript.Form.Timelock))
        .fold(e => fail(e.toString), identity)
      assertEquals(writer.write(script), Right(raw(0x82, 0x00) ++ nested(n)))
      // the writer reads the kept bytes again and compares them with the tree, level for level
      val otherTree = Cbor
        .decode(
          repeat(raw(0x82, 0x01, 0x81), n) ++ raw(0x82, 0x00, 0x58, 0x1c) ++ repeat(raw(1), 28)
        )
        .fold(e => fail(e.toString), identity)
      val other =
        NativeScript
          .decode(otherTree, NativeScript.Form.Timelock)
          .fold(e => fail(e.message), identity)
      assertEquals(
        writer.write(script.copy(native = Some(other))).left.map(v => (v.typeName, v.constraint)),
        Left(("native script", "its tree"))
      )
      // the recorded preprod script, 5,383 levels
      val eraScript = parsed.wits.scripts.values.headOption.getOrElse(fail("no script"))
      val tl = EraScript.conway.getNativeScript(eraScript).getOrElse(fail("not native"))
      val recorded = Script.nativeOf(tl.rep.raw, tl.rep.script)
      val kept = recorded.encoding.getOrElse(fail("no encoding was kept"))
      assertEquals(writer.write(recorded), Right(raw(0x82, 0x00) ++ kept))
    }
  }

  test("native scripts of every shape nest alike, a malformed one is an error not a crash") {
    // any [ n_of_k 1 [ invalid_before 5, ... ] ] nested 10000 times
    val unit = raw(0x82, 0x02, 0x81, 0x83, 0x03, 0x01, 0x81)
    val leaf = raw(0x82, 0x04, 0x05)
    onSmallStack {
      val n = 10000
      val ok = Cbor.decode(repeat(unit, n) ++ leaf).fold(e => fail(e.toString), identity)
      val script =
        NativeScript.decode(ok, NativeScript.Form.Timelock).fold(e => fail(e.message), identity)
      assert(script.eval(Set.empty, Some(BigInt(5)), None))
      assert(!script.eval(Set.empty, Some(BigInt(4)), None))
      val bad =
        Cbor.decode(repeat(unit, n) ++ raw(0x82, 0x09, 0x00)).fold(e => fail(e.toString), identity)
      assert(NativeScript.decode(bad, NativeScript.Form.Timelock) match {
        case Left(
              xyz.kd5ujc.scarab.ledger.NativeScript.DecodeError
                .Malformed(LedgerDecodeError.TaggedArity(DecodeField.NativeScript, _, _))
            ) =>
          true
        case _ => false
      })
    }
  }

  // --- Plutus data ------------------------------------------------------------------------------------

  private def decodeData(b: Bytes): PlutusData =
    PlutusData.decode(b).fold(e => fail(e.toString), identity)

  private def depthOf(d: PlutusData): Int =
    var depth = 0
    var cur = d
    var more = true
    while more do
      cur match
        case PlutusData.Constr(_, Vector(next)) => depth += 1; cur = next
        case PlutusData.List(Vector(next))      => depth += 1; cur = next
        case PlutusData.Map(Vector((_, next)))  => depth += 1; cur = next
        case _                                  => more = false
    depth

  // Each shape gives its name, one nesting level, innermost item and bytes per level.
  private val shapes: Vector[(String, Bytes, Bytes, Int)] = Vector(
    ("lists", raw(0x81), raw(0x00), 1),
    ("indefinite lists", raw(0x9f), raw(0x00), 1),
    ("maps", raw(0xa1, 0x00), raw(0x00), 2),
    ("constructors", raw(0xd8, 0x79, 0x81), raw(0x00), 3),
    ("long constructors", raw(0xd9, 0x05, 0x00, 0x81), raw(0x00), 4),
    ("tag 102 constructors", raw(0xd8, 0x66, 0x82, 0x01, 0x81), raw(0x00), 5)
  )

  shapes.foreach { (name, unit, inner, width) =>
    test(s"Plutus data of nested $name, as deep as a block, decodes and re-encodes") {
      val levels = MaxLevels / width
      val closing = if name == "indefinite lists" then repeat(raw(0xff), levels) else Bytes.empty
      val wire = repeat(unit, levels) ++ inner ++ closing
      onSmallStack {
        val data = decodeData(wire)
        assertEquals(depthOf(data), levels)
        // through the reference's serialiseData, and back
        val serialised = DataSerialisation.serialise(data)
        // compared through their encodings: `==` on the case classes recurses
        val back = decodeData(serialised)
        assertEquals(depthOf(back), levels)
        assertEquals(DataSerialisation.serialise(back), serialised)
      }
    }
  }

  test("Plutus data too deep for the stack still hashes by its original bytes") {
    val wire = repeat(raw(0x81), MaxLevels) ++ raw(0x00)
    val root = onSmallStack(Cbor.decode(wire).fold(e => fail(e.toString), identity))
    assertEquals(root.original, wire)
    assertEquals(
      xyz.kd5ujc.scarab.crypto.Blake2b.hash256.hash(root.original),
      xyz.kd5ujc.scarab.crypto.Blake2b.hash256.hash(wire)
    )
  }

  // --- ==, hashCode, toString ---------------------------------------------------------------------

  /** Two values equal in structure, one that differs only at the innermost level, and the rendering
    * of the first: all computed on a small stack.
    */
  private def structural[A <: AnyRef](copy: Bytes => A, wire: Bytes, other: Bytes): Unit =
    onSmallStack {
      val (a, b, c) = (copy(wire), copy(wire), copy(other))
      assertEquals(a, b)
      assertNotEquals(a, c)
      assertEquals(a.hashCode, b.hashCode)
      assert(a.toString.length <= Tree.DefaultRenderLimit + 3, "a rendering is truncated")
      assert(a.toString.endsWith("..."))
    }

  test("== hashCode and toString of a value nested 10,000 levels are stack-safe: CBOR nodes") {
    val deep = (leaf: Int) => repeat(raw(0x81), 10000) ++ raw(leaf)
    val decode = (b: Bytes) => Cbor.decode(b).fold(e => fail(e.toString), identity)
    structural(decode, deep(0x00), deep(0x01))
    assert(decode(deep(0x00)).toString.startsWith("Arr[Arr[Arr["))
    // the values alone, without the bytes they were read from
    structural(b => decode(b).value, deep(0x00), deep(0x01))
    // the bytes a node came from matter to the node: an indefinite array is not a definite one
    assertNotEquals(decode(raw(0x9f, 0x00, 0xff)), decode(raw(0x81, 0x00)))
    assertEquals(decode(raw(0x9f, 0x00, 0xff)).value, decode(raw(0x81, 0x00)).value)
    assertEquals(decode(raw(0x81, 0xf6)), decode(raw(0x81, 0xf6)))
    assertNotEquals(decode(raw(0x81, 0xf6)), decode(raw(0x81, 0xf4)))
  }

  test("== hashCode and toString of a value nested 10,000 levels are stack-safe: Plutus data") {
    // constructors, 3 bytes a level
    val deep = (leaf: Int) => repeat(raw(0xd8, 0x79, 0x81), 10000) ++ raw(leaf)
    structural(decodeData, deep(0x00), deep(0x01))
    structural(
      decodeData,
      repeat(raw(0xa1, 0x00), 10000) ++ raw(0x00),
      repeat(raw(0xa1, 0x00), 10000) ++ raw(0x01)
    )
    assertNotEquals(decodeData(raw(0x81, 0x00)), decodeData(raw(0x9f, 0x00, 0x01, 0xff)))
    assertEquals(decodeData(raw(0x9f, 0x00, 0xff)), decodeData(raw(0x81, 0x00)))
  }

  test("== hashCode and toString of a value nested 10,000 levels are stack-safe: native scripts") {
    val script = (b: Bytes) =>
      NativeScript
        .decode(Cbor.decode(b).fold(e => fail(e.toString), identity), NativeScript.Form.Timelock)
        .fold(e => fail(e.message), identity)
    structural(script, nested(10000), repeat(raw(0x82, 0x01, 0x81), 10000) ++ raw(0x82, 0x04, 0x05))
    assertNotEquals(script(nested(2)), script(nested(3)))
    assert(script(nested(2)).toString.startsWith("AllOf[AllOf[Sig("))
    assertEquals(script(nested(2)).toString, "AllOf[AllOf[Sig(" + "ab" * 28 + ")]]")
  }

  // --- metadata ----------------------------------------------------------------------------------------

  test("auxiliary data nested as deep as a block is carried by its bytes and hashed") {
    // a Shelley block (preprod, from Origin) with the auxiliary data of its one transaction
    // replaced by metadata `{0: {0: {0: ... 0}}}`, 44,000 levels
    val blocks =
      Files.readAllLines(dir.resolve("blocks.hex")).toArray.toVector.map(l => hex(l.toString))
    val shelley = blocks
      .map(b => Cbor.decode(b).fold(e => fail(e.toString), identity))
      .find { n =>
        n.value match
          case C.Arr(Vector(tag, _)) => tag.value == C.UInt(2)
          case _                     => false
      }
      .get
    val parts = shelley.value match
      case C.Arr(Vector(_, body)) =>
        body.value match
          case C.Arr(xs) => xs
          case other     => fail(s"$other")
      case other => fail(s"$other")
    val metadata = repeat(raw(0xa1, 0x00), 44000) ++ raw(0x00)
    val deep = Cbor.decode(metadata).fold(e => fail(e.toString), identity)
    val aux = C.Map(Vector(Node(C.UInt(0), Bytes.empty) -> deep))
    val block = Cbor
      .encode(
        C.Arr(
          Vector(
            Node(C.UInt(2), Bytes.empty),
            Node(
              C.Arr(
                Vector(
                  parts(0),
                  Node(C.Arr(Vector(Node(C.Map(Vector.empty), Bytes.empty))), Bytes.empty),
                  Node(C.Arr(Vector(Node(C.Map(Vector.empty), Bytes.empty))), Bytes.empty),
                  Node(aux, Bytes.empty)
                )
              ),
              Bytes.empty
            )
          )
        )
      )
      .fold(e => fail(e.toString), identity)
    val decoded = onSmallStack(Block.decodeShelley(block))
    decoded match
      case Right(b: Block.Shelley) =>
        assertEquals(b.transactions.size, 1)
        assertEquals(b.transactions.head.auxiliaryData, Some(metadata))
      case other => fail(other.toString)
  }
end DeepNestingSuite
