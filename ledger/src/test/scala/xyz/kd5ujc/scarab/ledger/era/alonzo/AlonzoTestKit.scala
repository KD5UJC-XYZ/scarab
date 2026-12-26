// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.era.alonzo

import java.nio.file.{Files, Path}
import scala.jdk.CollectionConverters.*
import xyz.kd5ujc.scarab.ledger.EraDefaultReaders.*
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.ledger.{
  Block,
  ProtocolParams,
  TestLedger,
  TranslationError,
  TxIn,
  TxOut,
  Value as FlatValue
}
import xyz.kd5ujc.scarab.ledger.era.{AlonzoContextError, EraUTxO, PParams, TxLevel}
import xyz.kd5ujc.scarab.ledger.era.babbage.BabbageTestKit
import xyz.kd5ujc.scarab.ledger.rules.ShelleyCertLens
import xyz.kd5ujc.scarab.ledger.state.{Alonzo, ShelleyCertState}
import xyz.kd5ujc.scarab.protocol.{Era, StateLayout}

/** Builders and checks for Alonzo transactions whose bytes are true: a body and its witnesses are
  * written in the forms of Alonzo's CDDL by Babbage's builders ([[BabbageTestKit.body]],
  * [[BabbageTestKit.witnessSet]]), then read by Alonzo's decoder ([[AlonzoTx.decode]]) at every
  * layout.
  */
object AlonzoTestKit extends munit.Assertions:
  private val layouts: Vector[StateLayout] = StateLayout.values.toVector

  /** A transaction's parts read by Alonzo's decoder at every layout. */
  final case class Built(parts: Block.Transaction, alonzo: Map[StateLayout, AlonzoTx]):
    /** The transaction Alonzo's decoder read at the 11.1 build's layout. */
    def tx: AlonzoTx = alonzo(StateLayout.Node11_1)

  def read(parts: Block.Transaction): Built =
    val alonzo = layouts.map { l =>
      val tx = AlonzoTx.decode(parts, l).fold(e => fail(s"Alonzo's decoder at $l: $e"), identity)
      l -> tx
    }.toMap
    Built(parts, alonzo)

  /** The transaction of the body `b`, its keys in the order `order` gives them, and the witness set
    * `wits`, valid, without auxiliary data.
    */
  def encode(
      b: TestLedger.Body,
      wits: Bytes = BabbageTestKit.witnessSet(Vector.empty),
      order: Vector[Int] => Vector[Int] = identity
  ): Built =
    read(
      Block.Transaction(BabbageTestKit.body(b, order, legacy = true), wits, None, isValid = true)
    )

  // ---- the projection onto the flat values

  /** The flat failure a typed context failure of Alonzo is, case by case. */
  def flatContextError(e: AlonzoContextError[Alonzo]): TranslationError = e match
    case AlonzoContextError.TranslationLogicMissingInput(in) => TranslationError.UnresolvedInput(in)
    case AlonzoContextError.TimeTranslationPastHorizon(cause) => cause
    case AlonzoContextError.Undecodable(site, _)              => TranslationError.Undecodable(site)
    case AlonzoContextError.CertificateNotSupported(_) |
        AlonzoContextError.PlutusPurposeNotSupported(_) |
        AlonzoContextError.ImpossibleContextError(_) =>
      fail(s"no Alonzo translation fails with $e")

  /** Alonzo's consumed and produced values and minimum fee of `era` (`getConsumedValue`,
    * `getProducedValue`, `getMinFeeTxUtxo`), each credential's deposit and each pool read from
    * `cert`, in their stored forms, which the suites hold to what the flat UTXO computed
    * (`fixtures/pre-conway-flat-rules`, recorded once the two agreed).
    */
  def sameBalance(
      era: AlonzoTx,
      known: Map[TxIn, TxOut],
      pp: ProtocolParams,
      cert: ShelleyCertState,
      what: String
  ): (FlatValue, FlatValue, BigInt) =
    val u = EraUTxO.alonzo
    given u.txOf.bodyOf.Level[TxLevel.Top] = u.txOf.bodyOf.top
    val eraPp =
      PParams[Alonzo](AlonzoPParams.fromStored(pp).fold(e => fail(s"$what: $e"), identity))
    val utxo = AlonzoEraUTxO.fromStored(known).fold(e => fail(s"$what: $e"), identity)
    val body = u.txOf.body[TxLevel.Top](era)
    val accounts = ShelleyCertLens.states.get(cert)
    val pools = ShelleyCertLens.pools.get(cert)
    val consumed = u.getConsumedValue[TxLevel.Top](
      eraPp,
      c => accounts.get(c).map(_.deposit.toCoin),
      utxo,
      body
    )
    val produced = u.getProducedValue(eraPp, pools.contains, body)
    val minFee = u.getMinFeeTxUtxo[TxLevel.Top](eraPp, era, utxo)
    (consumed.stored, produced.stored, minFee.value)

  /** The transactions of the Preview ImmutableDB chunks (`fixtures/haskell-immutable/preview`), cut
    * by the lengths `expected-blocks.tsv` lists, in order: each block a `[era tag, block]`, all of
    * them Alonzo's.
    */
  def immutablePreviewTxs: Vector[Block.Transaction] =
    val dir = "fixtures/haskell-immutable/preview"
    val lengths = Files
      .readAllLines(Path.of(s"$dir/expected-blocks.tsv"))
      .asScala
      .toVector
      .filter(_.trim.nonEmpty)
      .map(_.split("\t").last.toInt)
    val chunks = Bytes.fromArray(
      Vector("00000", "00001", "00002")
        .flatMap(c => Files.readAllBytes(Path.of(s"$dir/immutable/$c.chunk")).toVector)
        .toArray
    )
    val (blocks, rest) = lengths.foldLeft((Vector.empty[Bytes], chunks)) { case ((acc, r), n) =>
      (acc :+ r.take(n), r.drop(n))
    }
    assertEquals(rest.size, 0)
    blocks.flatMap { raw =>
      Block.decodeShelley(raw) match
        case Right(b: Block.Shelley) =>
          assertEquals(b.era, Era.Alonzo)
          b.transactions
        case other => fail(s"not a Shelley-based block: $other")
    }
