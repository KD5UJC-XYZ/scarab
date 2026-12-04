// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.era

import java.nio.file.{Files, Path}
import scala.jdk.CollectionConverters.*
import munit.FunSuite
import xyz.kd5ujc.scarab.codec.{Bytes, Cbor, Node, Value}
import xyz.kd5ujc.scarab.ledger.{
  ByteStrings,
  DecoderVersion,
  NativeScript as FlatNativeScript,
  ParamUpdate,
  TxBody as FlatTxBody
}
import xyz.kd5ujc.scarab.ledger.era.allegra.{AllegraTimelock, AllegraTxBody}
import xyz.kd5ujc.scarab.ledger.state.Allegra
import xyz.kd5ujc.scarab.protocol.{Era as ProtocolEra, StateLayout}

/** The checks of [[EarlyEraTestKit]] that the fuzz targets and the early eras' differential suites
  * lean on, each shown to report what it checks: a value the era's update sets that the flat
  * interpretation reads otherwise, a native script node whose tree does not hold its children's, a
  * node whose head is not its bytes', and the windows the walk compares at once.
  */
class EarlyEraTestKitSuite extends FunSuite:
  private def hex(s: String): Bytes = Bytes.fromHex(s).fold(e => fail(e.toString), identity)

  /** A native script node made by hand, whose parts the era's decoder could not make disagree. */
  private final case class Fake(raw: Bytes, script: FlatNativeScript, children: Vector[Fake])

  private given EarlyEraTestKit.ScriptNode[Fake] with
    def raw(n: Fake): Bytes = n.raw
    def script(n: Fake): FlatNativeScript = n.script
    def children(n: Fake): Vector[Fake] = n.children

  private val keyHash = hex("22" * 28)
  private val other = hex("33" * 28)
  // all of one signature, `[1, [[0, h]]]`, its one child's bytes after the three bytes of the head
  private val allOf = hex("820181" + "8200581c" + "22" * 28)
  private val child = Fake(allOf.drop(3), FlatNativeScript.Sig(keyHash), Vector.empty)
  private val tree = FlatNativeScript.AllOf(Vector(FlatNativeScript.Sig(keyHash)))

  test("a native script whose parts agree has no difference") {
    assertEquals(
      EarlyEraTestKit.childrenDifferences(Fake(allOf, tree, Vector(child)), tree),
      Vector.empty
    )
  }

  test("a node whose own tree does not hold its children's trees is a difference") {
    val node =
      Fake(allOf, FlatNativeScript.AllOf(Vector(FlatNativeScript.Sig(other))), Vector(child))
    assertNotEquals(EarlyEraTestKit.childrenDifferences(node, tree), Vector.empty)
  }

  test("a node whose head is not the one its bytes hold is a difference, era and flat agreeing") {
    // `[4, 1]`, a start at slot 1, read by both sides as slot 2
    val start = FlatNativeScript.InvalidBefore(BigInt(2))
    assertNotEquals(
      EarlyEraTestKit.childrenDifferences(Fake(hex("820401"), start, Vector.empty), start),
      Vector.empty
    )
  }

  test("a node's own number is read as written, a negative count of at-least among them") {
    // `[3, -2, []]`: at least -2 of no script, which `int64` allows
    val atLeast = FlatNativeScript.NOfK(BigInt(-2), Vector.empty)
    assertEquals(
      EarlyEraTestKit.childrenDifferences(Fake(hex("83032180"), atLeast, Vector.empty), atLeast),
      Vector.empty
    )
  }

  test("the era's levels of a decoded script and the items of its root's bytes are one window") {
    // all of: any of a signature and a start, and at least one of a signature
    val sig = "8200581c" + "22" * 28
    val raw = hex(s"8201 82 8202 82 $sig 820401 830301 81 $sig".replace(" ", ""))
    given ByteStrings = ByteStrings.of(DecoderVersion.of(ProtocolEra.Allegra))
    val rep = Cbor
      .decode(raw)
      .left
      .map(_.toString)
      .flatMap(n => AllegraTimelock.decode(n).left.map(_.toString))
      .fold(fail(_), _.rep)
    def items(n: Node): Vector[Node] = n.value match
      case Value.Arr(xs) =>
        xs.lift(if xs.headOption.map(_.value).contains(Value.UInt(3)) then 2 else 1)
          .map(_.value)
          .collect { case Value.Arr(cs) => cs }
          .getOrElse(Vector.empty)
      case _ => Vector.empty
    val root = Cbor.decode(rep.raw, Cbor.Limits.Unbounded).fold(e => fail(e.toString), identity)
    // the walk's pairs, level by level
    val pairs = Iterator
      .iterate(Vector(rep -> root))(_.flatMap((r, n) => r.children.zip(items(n))))
      .takeWhile(_.nonEmpty)
      .toVector
      .flatten
    assertEquals(pairs.size, 6)
    pairs.foreach((r, n) =>
      assert(
        (r.raw.unsafeArray eq n.original.unsafeArray) &&
          r.raw.unsafeOffset == n.original.unsafeOffset && r.raw.size == n.original.size,
        r.raw.hex
      )
    )
    assertEquals(EarlyEraTestKit.childrenDifferences(rep, rep.script), Vector.empty)
  }

  test(
    "a value the era's update sets that the flat interpretation reads otherwise is a difference"
  ) {
    val row = Files
      .readAllLines(Path.of("fixtures/reference/recd-detached/cases.jsonl"))
      .asScala
      .find(_.contains("\"id\":\"allegra-body-update\""))
      .getOrElse(fail("no allegra-body-update row"))
    val raw = hex(
      io.circe.parser
        .parse(row)
        .flatMap(_.hcursor.get[String]("bytes"))
        .fold(e => fail(e.getMessage), identity)
    )
    val era = AllegraTxBody
      .decode(raw, StateLayout.Node11_1)
      .fold(e => fail(e.toString), _.rep.update)
    val flat = FlatTxBody.decode(raw, ProtocolEra.Allegra).fold(e => fail(e.toString), _.update)
    // the fixture's key 0, the fee per byte, is 44
    assertEquals(
      flat.toVector.flatMap(_.proposals.values.map(ParamUpdate.typed(_).get(0))),
      Vector(Some(ParamUpdate.Typed.Count(44)))
    )
    assertEquals(EarlyEraTestKit.proposalValueDifferences[Allegra](era, flat), Vector.empty)
    val otherFee = flat.map(u =>
      u.copy(proposals =
        u.proposals.map((k, f) => k -> ParamUpdate(f.fields.updated(0, hex("182d"))))
      )
    )
    assertNotEquals(EarlyEraTestKit.proposalValueDifferences[Allegra](era, otherFee), Vector.empty)
  }
