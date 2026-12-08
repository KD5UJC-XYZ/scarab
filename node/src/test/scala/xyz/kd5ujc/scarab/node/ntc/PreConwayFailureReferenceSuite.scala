// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node.ntc

import cats.data.{NonEmptyChain, NonEmptyList}
import io.circe.parser.parse
import java.nio.file.{Files, Path}
import munit.FunSuite
import scala.jdk.CollectionConverters.*
import xyz.kd5ujc.scarab.codec.{Bytes, Cbor, Node, Value as CborValue}
import xyz.kd5ujc.scarab.ledger.{Address, ScriptKind, TxIn, TxOut, testByteStrings}
import xyz.kd5ujc.scarab.ledger.era.{Mismatch, StoredTxOut, UTxOs}
import xyz.kd5ujc.scarab.ledger.era.rules.*
import xyz.kd5ujc.scarab.ledger.state.{Allegra, Alonzo, EraTag, Mary, Shelley, SlotNo}
import xyz.kd5ujc.scarab.protocol.Era

/** The failures of the eras before Conway against what the reference node (11.1.3) answered.
  *
  * `fixtures/devnet/refused-raw-eras.jsonl` holds the raw `ApplyTxErr` that the Haskell node sent
  * over LocalTxSubmission for each transaction of the `e2e` scenario that must be refused while the
  * chain is in an earlier era (`devnet.py e2e`, `eraload.keep_raw_reason`), with the transaction.
  * The cardano-cli of the reference submits in the era of the chain, so these exist for Shelley,
  * Allegra, Mary and Alonzo; the Plutus and witness refusals of Alonzo, Babbage and Conway are in
  * [[PlutusFailureReferenceSuite]] (`fixtures/devnet/refused-raw-plutus.jsonl`).
  *
  * Each failure is rebuilt in its era's types from the payload of the recorded reason (the outputs,
  * the slots) and written by [[LedgerFailureCbor]]; the bytes must be the recorded ones.
  */
class PreConwayFailureReferenceSuite extends FunSuite:
  private final case class Record(label: String, era: Era, mustReject: String, reason: Bytes)

  private def records: Vector[Record] =
    Files
      .readAllLines(Path.of("fixtures/devnet/refused-raw-eras.jsonl"))
      .asScala
      .toVector
      .map { line =>
        val json = parse(line).fold(e => fail(e.message), identity).hcursor
        def text(key: String) = json.get[String](key).fold(e => fail(e.message), identity)
        val era = text("era") match
          case "shelley" => Era.Shelley
          case "allegra" => Era.Allegra
          case "mary"    => Era.Mary
          case "alonzo"  => Era.Alonzo
          case "babbage" => Era.Babbage
          case other     => fail(s"era $other")
        Record(
          text("label"),
          era,
          text("mustReject"),
          Bytes.fromHex(text("reason")).fold(e => fail(e.message), identity)
        )
      }

  /** The item at the path of array indices. */
  private def at(n: Node, path: Int*): Node = path.foldLeft(n) { (node, i) =>
    node.value match
      case CborValue.Arr(xs) if xs.isDefinedAt(i) => xs(i)
      case other                                  => fail(s"no item $i in $other")
  }

  private def items(n: Node): Vector[Node] = n.value match
    case CborValue.Arr(xs) => xs
    case other             => fail(s"not an array: $other")

  private def uint(n: Node): BigInt = n.value match
    case CborValue.UInt(v) => v
    case other             => fail(s"not an unsigned integer: $other")

  private def slotNo(n: BigInt): SlotNo =
    SlotNo.fromBigInt(n).fold(e => fail(s"slot $n: $e"), identity)

  private def txOut(n: Node): TxOut =
    TxOut
      .decode(n, Address.Mode.Rigorous, TxOut.Forms.Stored, ScriptKind.newestKnown)
      .fold(e => fail(e.message), identity)

  private def nel[A](xs: Vector[A]): NonEmptyList[A] =
    NonEmptyList.fromList(xs.toList).getOrElse(fail("empty failure payload"))

  private val dummyIn = TxIn(Bytes(Vector.fill(32)(0.toByte)), 0)

  private def eraOut[E <: EraTag](n: Node)(using
      StoredTxOut[E]
  ): xyz.kd5ujc.scarab.ledger.era.TxOut[E] =
    UTxOs
      .fromStored[E](Map(dummyIn -> txOut(n)))
      .fold(e => fail(s"output: $e"), _.unUTxO.getOrElse(dummyIn, fail("no output")))

  private def encode[E <: EraTag](
      era: LedgerMempoolEra[E],
      failure: ShelleyLedgerPredFailure[E]
  ): Bytes =
    LedgerFailureCbor
      .applyTxError(era, NonEmptyChain.one(failure))
      .fold(error => fail(s"$error"), identity)

  private def delegInShelley(
      f: ShelleyDelegPredFailure[Shelley]
  ): ShelleyLedgerPredFailure[Shelley] =
    ShelleyLedgerPredFailure.DelegsFailure(
      ShelleyDelegsPredFailure.DelplFailure(ShelleyDelplPredFailure.DelegFailure(f))
    )

  private def delegInMary(f: ShelleyDelegPredFailure[Mary]): ShelleyLedgerPredFailure[Mary] =
    ShelleyLedgerPredFailure.DelegsFailure(
      ShelleyDelegsPredFailure.DelplFailure(ShelleyDelplPredFailure.DelegFailure(f))
    )

  /** Rebuilds and encodes the recorded reason's failure in its era's types. */
  private def encodedOf(r: Record, reason: Node): Bytes =
    // [[era, [failure]]]: the LEDGER failure is the first of the list
    val ledger = at(reason, 0, 1, 0)
    (r.era, r.mustReject) match
      case (Era.Shelley, "OutputTooSmallUTxO") =>
        val outs = nel(items(at(ledger, 1, 1, 1)).map(eraOut[Shelley]))
        encode(
          LedgerMempoolEra.SShelley,
          ShelleyLedgerPredFailure.UtxowFailure[Shelley](
            ShelleyUtxowPredFailure.UtxoFailure(ShelleyUtxoPredFailure.OutputTooSmallUTxO(outs))
          )
        )
      case (Era.Shelley, "MIRCertificateTooLate") =>
        val m = at(ledger, 1, 1, 1, 1)
        encode(
          LedgerMempoolEra.SShelley,
          delegInShelley(
            ShelleyDelegPredFailure.MIRCertificateTooLateinEpochDELEG(
              Mismatch(slotNo(uint(at(m, 0))), slotNo(uint(at(m, 1))))
            )
          )
        )
      case (Era.Allegra, "OutputTooSmallUTxO") =>
        val outs = nel(items(at(ledger, 1, 1, 1)).map(eraOut[Allegra]))
        encode(
          LedgerMempoolEra.SAllegra,
          ShelleyLedgerPredFailure.UtxowFailure[Allegra](
            ShelleyUtxowPredFailure.UtxoFailure(AllegraUtxoPredFailure.OutputTooSmallUTxO(outs))
          )
        )
      case (Era.Mary, "OutputTooSmallUTxO") =>
        val outs = nel(items(at(ledger, 1, 1, 1)).map(eraOut[Mary]))
        encode(
          LedgerMempoolEra.SMary,
          ShelleyLedgerPredFailure.UtxowFailure[Mary](
            ShelleyUtxowPredFailure.UtxoFailure(AllegraUtxoPredFailure.OutputTooSmallUTxO(outs))
          )
        )
      case (Era.Mary, "OutputTooBigUTxO") =>
        val outs = nel(items(at(ledger, 1, 1, 1)).map(eraOut[Mary]))
        encode(
          LedgerMempoolEra.SMary,
          ShelleyLedgerPredFailure.UtxowFailure[Mary](
            ShelleyUtxowPredFailure.UtxoFailure(AllegraUtxoPredFailure.OutputTooBigUTxO(outs))
          )
        )
      case (Era.Mary, "MIRTransferNotCurrentlyAllowed") =>
        encode(
          LedgerMempoolEra.SMary,
          delegInMary(ShelleyDelegPredFailure.MIRTransferNotCurrentlyAllowed())
        )
      case (Era.Mary, "MIRNegativesNotCurrentlyAllowed") =>
        encode(
          LedgerMempoolEra.SMary,
          delegInMary(ShelleyDelegPredFailure.MIRNegativesNotCurrentlyAllowed())
        )
      case (Era.Alonzo, "OutputTooBigUTxO") =>
        val outs = nel(
          items(at(ledger, 1, 1, 1, 1)).map { t =>
            (uint(at(t, 0)).toInt, uint(at(t, 1)).toInt, eraOut[Alonzo](at(t, 2)))
          }
        )
        encode(
          LedgerMempoolEra.SAlonzo,
          ShelleyLedgerPredFailure.UtxowFailure[Alonzo](
            AlonzoUtxowPredFailure.ShelleyInAlonzoUtxowPredFailure(
              ShelleyUtxowPredFailure.UtxoFailure(AlonzoUtxoPredFailure.OutputTooBigUTxO(outs))
            )
          )
        )
      case other => fail(s"${r.label}: no rebuilding for $other")

  test("the recorded reasons are Shelley to Alonzo, one per kind of refusal of the e2e load") {
    assertEquals(
      records.map(r => (r.era, r.mustReject)),
      Vector(
        (Era.Shelley, "OutputTooSmallUTxO"),
        (Era.Shelley, "MIRCertificateTooLate"),
        (Era.Allegra, "OutputTooSmallUTxO"),
        (Era.Mary, "OutputTooSmallUTxO"),
        (Era.Mary, "OutputTooBigUTxO"),
        (Era.Mary, "MIRTransferNotCurrentlyAllowed"),
        (Era.Mary, "MIRNegativesNotCurrentlyAllowed"),
        (Era.Alonzo, "OutputTooBigUTxO")
      )
    )
  }

  records.foreach { r =>
    test(s"${r.era} ${r.mustReject} (${r.label}): the bytes are the reference's") {
      val reason = Cbor.decode(r.reason).fold(e => fail(s"$e"), identity)
      assertEquals(encodedOf(r, reason).hex, r.reason.hex)
    }
  }
