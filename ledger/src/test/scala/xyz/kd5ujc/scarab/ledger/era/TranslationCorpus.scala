// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.era

import java.nio.file.{Files, Path}
import scala.jdk.CollectionConverters.*
import io.circe.{Json, parser}
import xyz.kd5ujc.scarab.codec.{Bytes, Cbor, Node, Value}
import xyz.kd5ujc.scarab.ledger.Block
import xyz.kd5ujc.scarab.protocol.Era

/** The recorded transactions of an era that the suites of the translations through CBOR
  * (`AllegraTxTranslationSuite`, `MaryTxTranslationSuite`, `AlonzoTxTranslationSuite`,
  * `BabbageTxTranslationSuite`, `ConwayTxTranslationSuite`) carry into the next era: those of the
  * repository's blocks, as their parts, those of the reference's v1-context corpus, as their parts
  * with their flags, the whole transactions the reference accepts in its envelope corpus
  * (`fixtures/reference/tx-envelope`), definite and indefinite, with the flag and without, and the
  * whole transactions of its refusal corpora (`fixtures/reference/refusals`).
  */
object TranslationCorpus extends munit.Assertions:
  def hex(s: String): Bytes = Bytes.fromHex(s).fold(e => fail(e.toString), identity)

  private def str(j: Json, name: String): String =
    j.hcursor.get[String](name).fold(e => fail(s"$name: ${e.message}"), identity)

  /** The transactions of `era` in the blocks of `files`, named by file and index. */
  def blockTxs(era: Era, files: Vector[String]): Vector[(String, Block.Transaction)] =
    files.flatMap(f =>
      EraCorpus
        .shelleyBlocks(Vector(f))
        .filter(_.era == era)
        .flatMap(_.transactions)
        .zipWithIndex
        .map((t, i) => (s"$f transaction $i", t))
    )

  /** The transactions of the v1-context corpus files `names`, their parts with their flags. */
  def contextTxs(names: Vector[String]): Vector[(String, Block.Transaction)] =
    names.flatMap { f =>
      parser
        .parse(Files.readString(Path.of(s"fixtures/reference/v1-context/$f.json")))
        .fold(e => fail(e.message), identity)
        .asArray
        .getOrElse(fail(s"$f: not an array"))
        .zipWithIndex
        .map((j, i) =>
          s"$f row $i" -> Block.Transaction(
            hex(str(j, "body")),
            hex(str(j, "witnesses")),
            j.hcursor
              .get[Option[String]]("auxiliary")
              .fold(e => fail(e.message), identity)
              .map(hex),
            j.hcursor.get[Boolean]("isValid").fold(e => fail(e.message), identity)
          )
        )
    }

  /** The whole transactions of `era` (its name as the corpus writes it) that the reference accepts
    * in the envelope corpus, by name.
    */
  def envelopes(era: String): Vector[(String, Bytes)] =
    Files
      .readAllLines(Path.of("fixtures/reference/tx-envelope/cases.jsonl"))
      .asScala
      .toVector
      .filter(_.trim.nonEmpty)
      .map(l => parser.parse(l).fold(e => fail(e.message), identity))
      .filter(j => str(j, "era") == era && j.hcursor.get[Boolean]("accepted").contains(true))
      .map(j => str(j, "name") -> hex(str(j, "bytes")))

  /** The whole transactions of `era` that the reference accepts in the envelope corpus, by name,
    * each with what the reference recorded for it: the transaction as it relays it (`wire`, its
    * `encCBOR` at the era's version) and the id it hashes (`txid`).
    */
  def relayed(era: String): Vector[(String, Bytes, Bytes, Bytes)] =
    Files
      .readAllLines(Path.of("fixtures/reference/tx-envelope/cases.jsonl"))
      .asScala
      .toVector
      .filter(_.trim.nonEmpty)
      .map(l => parser.parse(l).fold(e => fail(e.message), identity))
      .filter(j => str(j, "era") == era && j.hcursor.get[Boolean]("accepted").contains(true))
      .map(j => (str(j, "name"), hex(str(j, "bytes")), hex(str(j, "wire")), hex(str(j, "txid"))))

  /** The transactions of the reference's refusal corpora of `era` (its name as the corpora write
    * it), `[era, #6.24(bytes .cbor tx)]`: refused by the rules, so each decodes.
    */
  def refusalTxs(era: String): Vector[(String, Bytes)] =
    Vector(s"$era-families", s"$era-bootstrap-attributes").flatMap(d =>
      Files
        .readAllLines(Path.of(s"fixtures/reference/refusals/$d/cases/cases.jsonl"))
        .asScala
        .toVector
        .filter(_.trim.nonEmpty)
        .map(l => parser.parse(l).fold(e => fail(e.message), identity))
        .zipWithIndex
        .map((j, i) =>
          Cbor.decode(hex(str(j, "item"))).toOption.map(_.value) match
            case Some(Value.Arr(Vector(_, tagged))) =>
              tagged.value match
                case Value.Tag(_, inner) =>
                  inner.value match
                    case Value.ByteString(b) => s"$d row $i" -> b
                    case other               => fail(s"$d row $i: not a byte string: $other")
                case other => fail(s"$d row $i: not tagged: $other")
            case other => fail(s"$d row $i: not a submitted transaction: $other")
        )
    )

  /** The items of a whole transaction's list, definite or indefinite. */
  def items(raw: Bytes): Vector[Node] =
    Cbor.decode(raw).toOption.map(_.value) match
      case Some(Value.Arr(xs)) => xs
      case other               => fail(s"not a list: $other")

  /** A body's bytes with one more entry, `key` and `value`, after its others: the definite map's
    * head of one byte (`a0` to `b7`) counted up by one.
    */
  def withEntry(body: Bytes, key: Int, value: Bytes): Bytes =
    val head = body.toArray(0) & 0xff
    assert(head >= 0xa0 && head < 0xb7, f"not a short definite map: $head%02x")
    Bytes.fromArray(Array((head + 1).toByte)) ++ body.drop(1) ++
      Bytes.fromArray(Array(key.toByte)) ++ value
