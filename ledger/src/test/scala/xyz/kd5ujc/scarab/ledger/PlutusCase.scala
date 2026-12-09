// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger

import io.circe.Json
import io.circe.parser.parse
import java.nio.file.{Files, Path}
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.crypto.Blake2b
import xyz.kd5ujc.scarab.ledger.era.alonzo.AlonzoTx
import xyz.kd5ujc.scarab.ledger.era.babbage.BabbageTx
import xyz.kd5ujc.scarab.ledger.era.conway.ConwayTx
import xyz.kd5ujc.scarab.protocol.StateLayout
import scala.jdk.CollectionConverters.*

/** A recorded phase-2 evaluation (`follow --plutus-cases`): a Preview transaction with the outputs
  * it spends and references, the cost models in force and the slot clock, with the block's
  * `is_valid` flag.
  * @param collateral
  *   The collateral outputs, when the case file has them (cases built from an explorer do).
  */
final case class PlutusCase(
    name: String,
    kind: String,
    slot: BigInt,
    protocolMajor: Int,
    parts: Block.Transaction,
    spent: Map[TxIn, TxOut],
    references: Map[TxIn, TxOut],
    costModels: Map[Int, Vector[BigInt]],
    clock: Map[BigInt, BigInt],
    collateral: Map[TxIn, TxOut] = Map.empty
):
  lazy val txId: Bytes = Blake2b.hash256.hash(parts.body)

  lazy val alonzoTx: AlonzoTx =
    AlonzoTx
      .decode(parts, StateLayout.Node11_1)
      .fold(e => munit.Assertions.fail(s"$name Alonzo decode: $e"), identity)

  lazy val babbageTx: BabbageTx =
    BabbageTx
      .decode(parts, StateLayout.Node11_1)
      .fold(e => munit.Assertions.fail(s"$name Babbage decode: $e"), identity)

  lazy val conwayTx: ConwayTx =
    ConwayTx
      .decode(parts, StateLayout.Node11_1)
      .fold(e => munit.Assertions.fail(s"$name Conway decode: $e"), identity)

  def params: ProtocolParams =
    TestLedger.params(protocolMajor).copy(costModels = costModels)

  def posix(slot: BigInt): Either[TranslationError, BigInt] =
    clock.get(slot).toRight(TranslationError.NoClockSample(slot))

object PlutusCase:
  val directory: Path = Path.of("fixtures/preview/plutus")

  def all: Vector[PlutusCase] =
    // committed fixtures: a missing directory fails rather than leaving no cases to run
    if !Files.isDirectory(directory) then
      munit.Assertions.fail(s"missing committed fixture directory $directory")
    else
      Files
        .list(directory)
        .iterator
        .asScala
        .filter(_.toString.endsWith(".json"))
        .toVector
        .sortBy(_.getFileName.toString)
        .map(load)

  private def hex(j: Json): Bytes = Bytes.fromHex(j.asString.get).toOption.get

  def load(path: Path): PlutusCase = fromJson(parse(Files.readString(path)).toOption.get)

  /** The case a JSON object describes (the file of a recorded case, or one element of the arrays
    * `devnet.py v1-context` writes).
    */
  def fromJson(j: Json): PlutusCase =
    val c = j.hcursor
    def text(f: String) = c.get[String](f).toOption.get
    def utxo(f: String) =
      c.downField(f)
        .focus
        .flatMap(_.asArray)
        .getOrElse(Vector.empty)
        .map { e =>
          val in = e.hcursor.get[String]("in").toOption.get.split('#')
          TxIn(hex(Json.fromString(in(0))), BigInt(in(1))) ->
            TxOut.fromBytes(hex(e.hcursor.get[Json]("out").toOption.get)).toOption.get
        }
        .toMap
    val block = Block.Transaction(
      hex(c.get[Json]("body").toOption.get),
      hex(c.get[Json]("witnesses").toOption.get),
      c.get[Option[String]]("auxiliary").toOption.flatten.map(h => Bytes.fromHex(h).toOption.get),
      c.get[Boolean]("isValid").toOption.get
    )
    val pv = c.get[Int]("protocolMajor").toOption.get
    PlutusCase(
      text("name"),
      text("kind"),
      BigInt(text("slot")),
      pv,
      block,
      utxo("spent"),
      utxo("references"),
      c.downField("costModels").focus.get.asObject.get.toMap.map { case (k, v) =>
        k.toInt -> v.asArray.get.map(x => BigInt(x.asString.get))
      },
      c.downField("clock")
        .focus
        .flatMap(_.asObject)
        .fold(Map.empty[BigInt, BigInt])(
          _.toMap.map { case (k, v) => BigInt(k) -> BigInt(v.asString.get) }
        ),
      utxo("collateral")
    )
