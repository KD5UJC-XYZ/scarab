// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.byron

import io.circe.{Decoder, parser}
import java.nio.file.{Files, Path}
import munit.FunSuite
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.ledger.{CborRead, TxIn}

/** A Byron block's payment creates its outputs under the hash of the transaction encoded again, at
  * addresses encoded again, while its witnesses sign the bytes of the block (#966).
  *
  * `fixtures/reference/byron-block-payment/cases.jsonl` (oracle
  * `scripts/oracle/byron-block-payment`) holds one payment written with each of its CBOR heads one
  * size longer, signed over those bytes, and what the released `updateUTxO` does with it.
  */
class ByronBlockPaymentReferenceSuite extends FunSuite:
  private given Decoder[Bytes] = Decoder.decodeString.emap(Bytes.fromHex(_).left.map(_.toString))

  private enum Verdict:
    case Accepted, Unread, UTxOMissingInput

  private given Decoder[Verdict] =
    Decoder.decodeString.emap(s => Verdict.values.find(_.toString == s).toRight(s))

  /** The outputs after an accepted payment, as the row has them. */
  private enum Outputs:
    case AsCanonical
    case Other

  private given Decoder[Outputs] = Decoder.instance(c =>
    Right(if c.value.asString.contains("canonical") then Outputs.AsCanonical else Outputs.Other)
  )

  /** A payment of the first output, and what the reference answers on it. */
  private final case class Spend(tx: Bytes, verdict: Verdict)

  private given Decoder[Spend] = Decoder.forProduct2("tx", "verdict")(Spend.apply)

  private final case class Row(
      name: String,
      tx: Bytes,
      verdict: Verdict,
      utxo: Option[Outputs],
      byReceived: Option[Spend],
      byCanonical: Option[Spend]
  )

  private given Decoder[Row] =
    Decoder.forProduct6("name", "tx", "verdict", "utxo", "spentByReceived", "spentByCanonical")(
      Row.apply
    )

  private given Decoder[(TxIn, ByronOut)] =
    Decoder.forProduct4[(TxIn, ByronOut), Bytes, BigInt, Bytes, BigInt](
      "id",
      "index",
      "address",
      "value"
    )((id, index, address, value) => TxIn(id, index) -> ByronOut(address, value))

  private final case class Around(funds: Map[TxIn, ByronOut], after: Map[TxIn, ByronOut])

  private given Decoder[Around] =
    Decoder.forProduct2[Around, Vector[(TxIn, ByronOut)], Vector[(TxIn, ByronOut)]](
      "funds",
      "after"
    )((funds, after) => Around(funds.toMap, after.toMap))

  private def read[A: Decoder](line: String): A =
    parser.decode[A](line).fold(e => fail(e.getMessage), identity)

  private val (around, rows) =
    Files
      .readString(Path.of("fixtures/reference/byron-block-payment/cases.jsonl"))
      .linesIterator
      .toVector match
      case first +: rest => (read[Around](first), rest.map(read[Row]))
      case _             => fail("an empty fixture")

  private val config =
    ByronLedger.Config(ByronTestKit.genesis(Nil, Nil), requiresNetworkMagic = true)

  // the oracle's
  private val params = ByronTestKit.params.copy(
    maxTxSize = 1024,
    txFeePolicy = TxFeePolicy(BigInt("1000000000000"), BigInt("43946000000"))
  )

  private def payment(raw: Bytes) =
    ByronTransport
      .mempoolPayload(ByronCbor.of(0x82, 0x00) ++ raw)
      .flatMap(_ => CborRead.decode(raw))
      .flatMap(ByronTx.decodeAux)

  private def aux(raw: Bytes): ByronTxAux =
    payment(raw).fold(e => fail(e.toString), identity)

  test("a payment's outputs are the reference's, whatever form the block has it in") {
    assertEquals(rows.size, 47)
    assertEquals(rows.count(_.verdict == Verdict.Accepted), 45)
    rows.foreach { row =>
      row.verdict match
        case Verdict.Unread => assert(payment(row.tx).isLeft, row.name)
        case Verdict.Accepted =>
          assertEquals(row.utxo, Some(Outputs.AsCanonical), row.name)
          val after = ByronLedger.applyTx(config, params, around.funds, aux(row.tx))
          assertEquals(after, Right(around.after), row.name)
        case Verdict.UTxOMissingInput => fail(row.name)
    }
  }

  test("a later payment finds the outputs under the canonical hash alone") {
    val spends = rows.flatMap(row => (row.byReceived ++ row.byCanonical).map(row.name -> _))
    assertEquals(spends.map(_._2.verdict).count(_ == Verdict.UTxOMissingInput), 44)
    assertEquals(spends.size, 90)
    spends.foreach { (name, spend) =>
      val verdict = ByronLedger.applyTx(config, params, around.after, aux(spend.tx)) match
        case Right(_)                         => Verdict.Accepted
        case Left(ByronError.MissingInput(_)) => Verdict.UTxOMissingInput
        case other                            => fail(s"$name: $other")
      assertEquals(verdict, spend.verdict, name)
    }
  }

  test("outputs under a key that is there already are refused, and nothing is named") {
    val taken = TxIn(aux(rows.head.tx).tx.id, 0)
    rows.filter(_.verdict == Verdict.Accepted).foreach { row =>
      val utxo = around.funds + (taken -> ByronOut(around.funds.head._2.address, 1))
      assertEquals(
        ByronLedger.applyTx(config, params, utxo, aux(row.tx)),
        Left(ByronError.OverlappingOutputs),
        row.name
      )
    }
  }
