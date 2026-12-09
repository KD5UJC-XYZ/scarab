// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node.ntc

import cats.data.{NonEmptyChain, NonEmptyList}
import io.circe.{Decoder, parser}
import java.nio.file.{Files, Path}
import munit.FunSuite
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.ledger.{ByteStrings, TxIn, TxOut}
import xyz.kd5ujc.scarab.ledger.era.{StoredTxOut, UTxOs}
import xyz.kd5ujc.scarab.ledger.era.rules.*
import xyz.kd5ujc.scarab.ledger.state.{Alonzo, Babbage, EraTag, Mary}
import xyz.kd5ujc.scarab.protocol.Era

/** A refusal's answer that holds an output writes it as the reference writes it, the output as
  * decoded, not its original bytes (#700): an output whose value was written as a `RecD` record
  * detached from its fields (`9f ff coin multiasset`) is written `[coin, multiasset]`, or the bare
  * coin when it holds no asset (`EncCBOR MaryValue`, `Mary/Value.hs:342-350`, cardano-ledger
  * f649f975), as every encoding of an output is.
  *
  * The expected output is the reference's own, `toCBOR` of a UTxO holding it, from the `detached`
  * cases of `fixtures/reference/utxo-answers/answers.jsonl` (the answer is `{input: output}`).
  */
class DetachedOutputFailureSuite extends FunSuite:
  private final case class Row(
      name: String,
      era: String,
      entries: Vector[(String, String)],
      answer: Option[String]
  )

  private given Decoder[Row] = Decoder.forProduct4("name", "era", "entries", "answer")(Row.apply)

  private def bytes(hex: String): Bytes = Bytes.fromHex(hex).fold(e => fail(e.message), identity)

  private val eras: Map[String, Era] =
    Map(
      "mary" -> Era.Mary,
      "alonzo" -> Era.Alonzo,
      "babbage" -> Era.Babbage,
      "conway" -> Era.Conway
    )

  private val rows: Vector[Row] =
    Files
      .readString(Path.of("fixtures/reference/utxo-answers/answers.jsonl"))
      .linesIterator
      .filter(_.nonEmpty)
      .map(l => parser.decode[Row](l).fold(e => fail(e.getMessage), identity))
      .filter(r => r.name.contains("detached") && r.answer.isDefined)
      .toVector

  /** The output of a one-entry answer: after the map's head and the input. */
  private def written(row: Row): Bytes =
    val (input, _) = row.entries.headOption.getOrElse(fail(s"${row.name}: no entry"))
    bytes(row.answer.getOrElse("")).drop(1 + input.length / 2)

  private def output(row: Row): (Bytes, TxOut) =
    val (_, raw) = row.entries.headOption.getOrElse(fail(s"${row.name}: no entry"))
    val original = bytes(raw)
    (
      original,
      TxOut.fromBytes(original)(using ByteStrings.Chunked).fold(e => fail(e.message), identity)
    )

  /** UTXO's `OutputTooSmallUTxO` of the output as Conway's era reads it, written by
    * [[ConwayFailureCbor]].
    */
  private def conwayRefusal(out: TxOut): Bytes =
    import xyz.kd5ujc.scarab.ledger.era.conway.ConwayUTxO
    import xyz.kd5ujc.scarab.ledger.era.rules.{
      ConwayLedgerPredFailure,
      ConwayUtxoPredFailure,
      ConwayUtxowPredFailure
    }
    import xyz.kd5ujc.scarab.ledger.state.Conway
    val input = xyz.kd5ujc.scarab.ledger.TxIn(Bytes(Vector.fill(32)(0.toByte)), 0)
    val eraOut = ConwayUTxO
      .fromStored(Map(input -> out))
      .fold(e => fail(s"the era's output: $e"), _.unUTxO.getOrElse(input, fail("no output")))
    ConwayFailureCborCheck.direct(
      Vector(
        ConwayLedgerPredFailure.ConwayUtxowFailure[Conway](
          ConwayUtxowPredFailure.UtxoFailure[Conway](
            ConwayUtxoPredFailure.OutputTooSmallUTxO[Conway](cats.data.NonEmptyList.one(eraOut))
          )
        )
      )
    )

  private val dummyIn = TxIn(Bytes(Vector.fill(32)(0.toByte)), 0)

  private def eraOut[E <: EraTag](
      out: TxOut
  )(using StoredTxOut[E]): xyz.kd5ujc.scarab.ledger.era.TxOut[E] =
    UTxOs
      .fromStored[E](Map(dummyIn -> out))
      .fold(e => fail(s"output: $e"), _.unUTxO.getOrElse(dummyIn, fail("no output")))

  private def refusal(era: Era, out: TxOut): Bytes = era match
    case Era.Mary =>
      val o = eraOut[Mary](out)
      LedgerFailureCbor
        .applyTxError(
          LedgerMempoolEra.SMary,
          NonEmptyChain.one(
            ShelleyLedgerPredFailure.UtxowFailure[Mary](
              ShelleyUtxowPredFailure.UtxoFailure(
                AllegraUtxoPredFailure.OutputTooSmallUTxO(NonEmptyList.one(o))
              )
            )
          )
        )
        .fold(e => fail(s"$e"), identity)
    case Era.Alonzo =>
      val o = eraOut[Alonzo](out)
      LedgerFailureCbor
        .applyTxError(
          LedgerMempoolEra.SAlonzo,
          NonEmptyChain.one(
            ShelleyLedgerPredFailure.UtxowFailure[Alonzo](
              AlonzoUtxowPredFailure.ShelleyInAlonzoUtxowPredFailure(
                ShelleyUtxowPredFailure.UtxoFailure(
                  AlonzoUtxoPredFailure.OutputTooSmallUTxO(NonEmptyList.one(o))
                )
              )
            )
          )
        )
        .fold(e => fail(s"$e"), identity)
    case Era.Babbage =>
      val o = eraOut[Babbage](out)
      LedgerFailureCbor
        .applyTxError(
          LedgerMempoolEra.SBabbage,
          NonEmptyChain.one(
            ShelleyLedgerPredFailure.UtxowFailure[Babbage](
              BabbageUtxowPredFailure.UtxoFailure(
                BabbageUtxoPredFailure.AlonzoInBabbageUtxoPredFailure(
                  AlonzoUtxoPredFailure.OutputTooSmallUTxO(NonEmptyList.one(o))
                )
              )
            )
          )
        )
        .fold(e => fail(s"$e"), identity)
    case Era.Conway => conwayRefusal(out)
    case other      => fail(s"unexpected era $other")

  test("the corpus has detached values from Mary to Conway") {
    assertEquals(rows.map(_.era).toSet, eras.keySet)
  }

  for row <- rows do
    test(s"${row.name}: a small output's refusal writes the output as the reference does") {
      val (original, out) = output(row)
      val expected = written(row)
      assertNotEquals(expected, original)
      val era = eras.getOrElse(row.era, fail(row.era))
      val hex = refusal(era, out).hex
      assert(hex.contains(expected.hex), hex)
      assert(!hex.contains(original.hex), hex)
    }
