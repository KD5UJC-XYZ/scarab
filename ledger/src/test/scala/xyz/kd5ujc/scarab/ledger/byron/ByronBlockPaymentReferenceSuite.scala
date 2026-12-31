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
  private enum Verdict:
    case Accepted, Unread, UTxOMissingInput

  private given Decoder[Verdict] =
    Decoder.decodeString.emap(s => Verdict.values.find(_.toString == s).toRight(s))

  private final case class Row(
      name: String,
      tx: Bytes,
      verdict: Verdict,
      byReceived: Option[Verdict],
      byCanonical: Option[Verdict]
  )

  private given Decoder[Bytes] = Decoder.decodeString.emap(Bytes.fromHex(_).left.map(_.toString))

  private given Decoder[Row] =
    Decoder.forProduct5("name", "tx", "verdict", "spentByReceived", "spentByCanonical")(Row.apply)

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

  test("a payment's outputs are the reference's, whatever form the block has it in") {
    assertEquals(rows.size, 47)
    assertEquals(rows.count(_.verdict == Verdict.Accepted), 45)
    rows.foreach { row =>
      val read = ByronTransport
        .mempoolPayload(ByronCbor.of(0x82, 0x00) ++ row.tx)
        .flatMap(_ => CborRead.decode(row.tx))
        .flatMap(ByronTx.decodeAux)
      row.verdict match
        case Verdict.Unread => assert(read.isLeft, row.name)
        case Verdict.Accepted =>
          val aux = read.fold(e => fail(s"${row.name}: $e"), identity)
          val after = ByronLedger.applyTx(config, params, around.funds, aux)
          assertEquals(after, Right(around.after), row.name)
          // which the hash of the bytes received finds only where they are canonical
          assertEquals(
            row.byReceived,
            Some(
              if around.after.contains(TxIn(aux.tx.id, 0)) then Verdict.Accepted
              else Verdict.UTxOMissingInput
            ),
            row.name
          )
          assertEquals(row.byCanonical, Some(Verdict.Accepted), row.name)
        case Verdict.UTxOMissingInput => fail(row.name)
    }
  }
