// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node.ntc

import cats.data.{NonEmptyChain, NonEmptyList, NonEmptySet}
import io.circe.parser.parse
import java.nio.file.{Files, Path}
import munit.FunSuite
import scala.collection.immutable.SortedSet
import scala.jdk.CollectionConverters.*
import xyz.kd5ujc.scarab.codec.{Bytes, Cbor, Node, Value as CborValue}
import xyz.kd5ujc.scarab.crypto.Blake2b
import xyz.kd5ujc.scarab.ledger.{TxIn, TxOutSource, Unsigned}
import xyz.kd5ujc.scarab.ledger.Unsigned.Width.W32
import xyz.kd5ujc.scarab.ledger.era.{
  AlonzoContextError,
  AlonzoPlutusPurpose,
  AsItem,
  AsIx,
  BabbageContextError,
  CollectError as EraCollect,
  EraTx,
  EraTxBody,
  Mismatch as EraMismatch,
  TxLevel
}
import xyz.kd5ujc.scarab.ledger.era.alonzo.{AlonzoTx, AlonzoTxCert}
import xyz.kd5ujc.scarab.ledger.era.babbage.{BabbageTx, BabbageTxCert}
import xyz.kd5ujc.scarab.ledger.era.conway.{
  ConwayContextError,
  ConwayPlutusPurpose,
  ConwayTx,
  ConwayTxCert
}
import xyz.kd5ujc.scarab.ledger.era.rules.{
  AlonzoUtxoPredFailure,
  AlonzoUtxosPredFailure,
  AlonzoUtxowPredFailure,
  BabbageUtxoPredFailure,
  BabbageUtxowPredFailure,
  ConwayLedgerPredFailure,
  ConwayUtxoPredFailure,
  ConwayUtxowPredFailure,
  LedgerMempoolEra,
  ShelleyLedgerPredFailure,
  ShelleyUtxowPredFailure
}
import xyz.kd5ujc.scarab.ledger.state.{
  Alonzo as AlonzoEra,
  Babbage as BabbageEra,
  Coin,
  Conway as ConwayEra
}
import xyz.kd5ujc.scarab.protocol.{Era, StateLayout}

/** The failures of the Plutus and witness rules in Alonzo, Babbage and Conway against what the
  * reference node (11.1.3) answered.
  *
  * `fixtures/devnet/refused-raw-plutus.jsonl` holds, for each transaction that the `e2e` scenario
  * (`scripts/devnet/erarefusal.py`) sent the node and the node refused, the raw `ApplyTxErr` over
  * LocalTxSubmission, the transaction, the rendering of the reason that `cardano-cli` printed and
  * the provenance of the run (commit, command, image, protocol version). The file is assembled from
  * the run directory by `devnet.py refused-fixture --raw-plutus`, line for line.
  *
  * Each expected failure list is built in its era's types from the recorded transaction (the
  * certificate, the inputs, the script integrity hash it carries) and from the `cardano-cli`
  * rendering for what only the ledger computes (the hash it expected, the minimum of a small
  * output, the key that did not sign); never from the recorded reason bytes. [[LedgerFailureCbor]]
  * (Alonzo and Babbage) and [[ConwayFailureCbor]] (Conway) must write exactly the recorded bytes,
  * in the recorded order.
  */
class PlutusFailureReferenceSuite extends FunSuite:
  private final case class Record(label: String, era: Era, tx: Node, reason: Bytes, cli: String):
    /** The case, without the era the label starts with. */
    def kind: String = label.stripPrefix(era.toString.toLowerCase + "-")

  private def bytes(hex: String): Bytes = Bytes.fromHex(hex).fold(e => fail(e.message), identity)
  private def decode(b: Bytes): Node = Cbor.decode(b).fold(e => fail(s"$e"), identity)

  private lazy val records: Vector[Record] =
    Files
      .readAllLines(Path.of("fixtures/devnet/refused-raw-plutus.jsonl"))
      .asScala
      .toVector
      .map { line =>
        val json = parse(line).fold(e => fail(e.message), identity).hcursor
        def text(key: String) = json.get[String](key).fold(e => fail(e.message), identity)
        val era = text("era") match
          case "alonzo"  => Era.Alonzo
          case "babbage" => Era.Babbage
          case "conway"  => Era.Conway
          case other     => fail(s"era $other")
        Record(text("label"), era, decode(bytes(text("tx"))), bytes(text("reason")), text("cli"))
      }

  // ---- reading the recorded transaction

  private def items(n: Node): Vector[Node] = n.value match
    case CborValue.Arr(xs) => xs
    case other             => fail(s"not an array: $other")

  private def field(map: Node, key: Int): Option[Node] = map.value match
    case CborValue.Map(entries) =>
      entries.collectFirst { case (k, v) if k.value == CborValue.UInt(key) => v }
    case other => fail(s"not a map: $other")

  private def byteString(n: Node): Bytes = n.value match
    case CborValue.ByteString(b) => b
    case other                   => fail(s"not bytes: $other")

  private def uint(n: Node): BigInt = n.value match
    case CborValue.UInt(v) => v
    case other             => fail(s"not an unsigned integer: $other")

  private def body(r: Record): Node = items(r.tx)(0)

  private def txIn(n: Node): TxIn = TxIn(byteString(items(n)(0)), uint(items(n)(1)))

  private def inputs(r: Record): Vector[TxIn] =
    items(field(body(r), 0).getOrElse(fail("no inputs"))).map(txIn)

  /** The script integrity hash the transaction carries. */
  private def suppliedHash(r: Record): Option[Bytes] = field(body(r), 11).map(byteString)

  // ---- reading what only the ledger computes, from the cardano-cli rendering

  private def captured(r: Record, pattern: String): String =
    pattern.r
      .findFirstMatchIn(r.cli)
      .map(_.group(1))
      .getOrElse(fail(s"${r.label}: no $pattern in ${r.cli}"))

  private def expectedHash(r: Record): Bytes =
    bytes(captured(r, """expected: SJust \(SafeHash "([0-9a-f]{64})"\)"""))

  private def minimum(r: Record): BigInt = BigInt(captured(r, """,Coin (\d+)\) :\|"""))

  private def missingKey(r: Record): Bytes = bytes(captured(r, "unKeyHash = \"([0-9a-f]{56})\""))

  /** The input of the setup transaction that holds the script: output 0. */
  private def scriptInput(r: Record): TxIn =
    inputs(r).find(_.index == 0).getOrElse(fail(s"${r.label}: no script input"))

  /** The input of the setup transaction at output `index`. */
  private def inputAt(r: Record, index: Int): TxIn =
    inputs(r).find(_.index == index).getOrElse(fail(s"${r.label}: no input $index"))

  /** The script of the cases. */
  private val scriptHash =
    Blake2b.hash224.hash(Bytes(Vector(1.toByte) ++ bytes("46010000222499").value))

  private val datumHash = Blake2b.hash256.hash(bytes("182a"))

  private val zeroIx: Unsigned[W32] = Unsigned.from[W32](0).getOrElse(fail("index 0"))

  private given cats.Order[Bytes] = cats.Order.fromOrdering
  private given cats.Order[TxIn] = cats.Order.fromOrdering

  private def set[A: cats.Order](as: A*): NonEmptySet[A] =
    NonEmptySet.fromSetUnsafe(SortedSet.from(as)(using cats.Order[A].toOrdering))

  // ---- Alonzo's failures, in its era's types

  private object Alonzo:
    type Failure = ShelleyLedgerPredFailure[AlonzoEra]

    private def utxow(f: AlonzoUtxowPredFailure[AlonzoEra]): Failure =
      ShelleyLedgerPredFailure.UtxowFailure[AlonzoEra](f)
    private def shelleyUtxow(f: ShelleyUtxowPredFailure[AlonzoEra]): Failure =
      utxow(AlonzoUtxowPredFailure.ShelleyInAlonzoUtxowPredFailure(f))
    private def utxo(f: AlonzoUtxoPredFailure[AlonzoEra]): Failure =
      shelleyUtxow(ShelleyUtxowPredFailure.UtxoFailure(f))
    private def collect(es: EraCollect[AlonzoEra]*): Failure =
      utxo(
        AlonzoUtxoPredFailure.UtxosFailure(
          AlonzoUtxosPredFailure.CollectErrors(NonEmptyList.fromListUnsafe(es.toList))
        )
      )

    private def tx(r: Record): AlonzoTx =
      AlonzoTx.fromEnvelope(r.tx.original, StateLayout.Node11_1).fold(e => fail(s"$e"), identity)

    private def body(r: Record) =
      val t = EraTx.alonzo
      t.body[TxLevel.Top](tx(r))(using t.bodyOf.top)

    private def certificate(r: Record): AlonzoTxCert =
      val b = EraTxBody.alonzo
      b.certs[TxLevel.Top](body(r))(using b.top) match
        case Vector(c) => c
        case other     => fail(s"${r.label}: certificates $other")

    private def integrity(r: Record): Failure =
      utxow(
        AlonzoUtxowPredFailure.PPViewHashesDontMatch[AlonzoEra](
          EraMismatch(suppliedHash(r), Some(expectedHash(r)))
        )
      )

    private def noRedeemer(
        r: Record,
        purpose: AlonzoPlutusPurpose[AsItem, AlonzoEra],
        script: Bytes,
        withHash: Boolean
    ): Vector[Failure] =
      val missing = utxow(
        AlonzoUtxowPredFailure.MissingRedeemers[AlonzoEra](NonEmptyList.one(purpose -> script))
      )
      val collected = collect(EraCollect.NoRedeemer[AlonzoEra](purpose))
      Vector(missing) ++ Option.when(withHash)(integrity(r)) :+ collected

    def expected(r: Record): Vector[Failure] =
      val variant = r.kind.substring(r.kind.lastIndexOf('-') + 1)
      r.kind match
        case k if k.startsWith("missing-redeemer-") =>
          val cert = certificate(r)
          assertEquals(
            xyz.kd5ujc.scarab.ledger.era.EraTxCert.alonzo.getScriptWitnessTxCert(cert),
            Some(scriptHash),
            s"${r.label}: the certificate names the script"
          )
          noRedeemer(
            r,
            AlonzoPlutusPurpose.AlonzoCertifying[AsItem, AlonzoEra](AsItem(cert)),
            scriptHash,
            variant != "hash"
          )
        case k if k.startsWith("no-redeemer-spend-") =>
          noRedeemer(
            r,
            AlonzoPlutusPurpose.AlonzoSpending[AsItem, AlonzoEra](AsItem(scriptInput(r))),
            scriptHash,
            variant != "hash"
          )
        case "no-witness-spend-language" | "no-witness-spend-plain" =>
          val missing = shelleyUtxow(
            ShelleyUtxowPredFailure.MissingScriptWitnessesUTXOW[AlonzoEra](set(scriptHash))
          )
          val datums = utxow(
            AlonzoUtxowPredFailure.NotAllowedSupplementalDatums[AlonzoEra](
              set(datumHash),
              Set.empty
            )
          )
          val extra = utxow(
            AlonzoUtxowPredFailure.ExtraRedeemers[AlonzoEra](
              NonEmptyList.one(AlonzoPlutusPurpose.AlonzoSpending[AsIx, AlonzoEra](AsIx(zeroIx)))
            )
          )
          Vector(missing, datums, extra) ++ Option.when(variant == "language")(integrity(r))
        case "bad-translation-missing-input" =>
          val fake =
            inputs(r).find(_.id == bytes("ab" * 32)).getOrElse(fail(s"${r.label}: no fake input"))
          Vector(utxo(AlonzoUtxoPredFailure.BadInputsUTxO[AlonzoEra](set(fake))))
        case "missing-vkey-witness" =>
          Vector(
            shelleyUtxow(
              ShelleyUtxowPredFailure.MissingVKeyWitnessesUTXOW[AlonzoEra](set(missingKey(r)))
            )
          )
        case "output-too-small" =>
          val b = EraTxBody.alonzo
          val first = b
            .outputs[TxLevel.Top](body(r))(using b.top)
            .headOption
            .getOrElse(fail(s"${r.label}: no outputs"))
          Vector(utxo(AlonzoUtxoPredFailure.OutputTooSmallUTxO[AlonzoEra](NonEmptyList.one(first))))
        case other => fail(s"${r.label}: no failures built for $other")

    def refusal(r: Record): Bytes =
      NonEmptyChain
        .fromSeq(expected(r))
        .fold(fail(s"${r.label}: no failures"))(fs =>
          LedgerFailureCbor
            .applyTxError(LedgerMempoolEra.SAlonzo, fs)
            .fold(e => fail(s"${r.label}: $e"), identity)
        )

  // ---- Babbage's failures, in its era's types

  private object Babbage:
    type Failure = ShelleyLedgerPredFailure[BabbageEra]

    private def utxow(f: BabbageUtxowPredFailure[BabbageEra]): Failure =
      ShelleyLedgerPredFailure.UtxowFailure[BabbageEra](f)
    private def alonzoUtxow(f: AlonzoUtxowPredFailure[BabbageEra]): Failure =
      utxow(BabbageUtxowPredFailure.AlonzoInBabbageUtxowPredFailure(f))
    private def shelleyUtxow(f: ShelleyUtxowPredFailure[BabbageEra]): Failure =
      alonzoUtxow(AlonzoUtxowPredFailure.ShelleyInAlonzoUtxowPredFailure(f))
    private def utxo(f: BabbageUtxoPredFailure[BabbageEra]): Failure =
      utxow(BabbageUtxowPredFailure.UtxoFailure(f))
    private def alonzoUtxo(f: AlonzoUtxoPredFailure[BabbageEra]): Failure =
      utxo(BabbageUtxoPredFailure.AlonzoInBabbageUtxoPredFailure(f))
    private def collect(es: EraCollect[BabbageEra]*): Failure =
      alonzoUtxo(
        AlonzoUtxoPredFailure.UtxosFailure(
          AlonzoUtxosPredFailure.CollectErrors(NonEmptyList.fromListUnsafe(es.toList))
        )
      )
    private def translation(e: BabbageContextError[BabbageEra]): Failure =
      collect(EraCollect.BadTranslation[BabbageEra](e))

    private def tx(r: Record): BabbageTx =
      BabbageTx.fromEnvelope(r.tx.original, StateLayout.Node11_1).fold(e => fail(s"$e"), identity)

    private def body(r: Record) =
      val t = EraTx.babbage
      t.body[TxLevel.Top](tx(r))(using t.bodyOf.top)

    private def certificate(r: Record): BabbageTxCert =
      val b = EraTxBody.babbage
      b.certs[TxLevel.Top](body(r))(using b.top) match
        case Vector(c) => c
        case other     => fail(s"${r.label}: certificates $other")

    private def integrity(r: Record): Failure =
      alonzoUtxow(
        AlonzoUtxowPredFailure.PPViewHashesDontMatch[BabbageEra](
          EraMismatch(suppliedHash(r), Some(expectedHash(r)))
        )
      )

    private def noRedeemer(
        r: Record,
        purpose: AlonzoPlutusPurpose[AsItem, BabbageEra],
        script: Bytes,
        withHash: Boolean
    ): Vector[Failure] =
      val missing = alonzoUtxow(
        AlonzoUtxowPredFailure.MissingRedeemers[BabbageEra](NonEmptyList.one(purpose -> script))
      )
      val collected = collect(EraCollect.NoRedeemer[BabbageEra](purpose))
      Vector(missing) ++ Option.when(withHash)(integrity(r)) :+ collected

    def expected(r: Record): Vector[Failure] =
      val variant = r.kind.substring(r.kind.lastIndexOf('-') + 1)
      r.kind match
        case k if k.startsWith("missing-redeemer-") =>
          val cert = certificate(r)
          assertEquals(
            xyz.kd5ujc.scarab.ledger.era.EraTxCert.babbage.getScriptWitnessTxCert(cert),
            Some(scriptHash),
            s"${r.label}: the certificate names the script"
          )
          noRedeemer(
            r,
            AlonzoPlutusPurpose.AlonzoCertifying[AsItem, BabbageEra](AsItem(cert)),
            scriptHash,
            variant != "hash"
          )
        case k if k.startsWith("no-redeemer-spend-") =>
          noRedeemer(
            r,
            AlonzoPlutusPurpose.AlonzoSpending[AsItem, BabbageEra](AsItem(scriptInput(r))),
            scriptHash,
            variant != "hash"
          )
        case "no-witness-spend-language" | "no-witness-spend-plain" =>
          val missing = shelleyUtxow(
            ShelleyUtxowPredFailure.MissingScriptWitnessesUTXOW[BabbageEra](set(scriptHash))
          )
          val datums = alonzoUtxow(
            AlonzoUtxowPredFailure.NotAllowedSupplementalDatums[BabbageEra](
              set(datumHash),
              Set.empty
            )
          )
          val extra = alonzoUtxow(
            AlonzoUtxowPredFailure.ExtraRedeemers[BabbageEra](
              NonEmptyList.one(AlonzoPlutusPurpose.AlonzoSpending[AsIx, BabbageEra](AsIx(zeroIx)))
            )
          )
          Vector(missing, datums, extra) ++ Option.when(variant == "language")(integrity(r))
        case "bad-translation-missing-input" =>
          val fake =
            inputs(r).find(_.id == bytes("ab" * 32)).getOrElse(fail(s"${r.label}: no fake input"))
          Vector(
            translation(
              BabbageContextError.AlonzoContextError[BabbageEra](
                AlonzoContextError.TranslationLogicMissingInput[BabbageEra](fake)
              )
            ),
            alonzoUtxo(AlonzoUtxoPredFailure.BadInputsUTxO[BabbageEra](set(fake)))
          )
        case "bad-translation-inline-datum" =>
          Vector(
            translation(
              BabbageContextError.InlineDatumsNotSupported[BabbageEra](
                TxOutSource.TxOutFromInput(inputAt(r, 4))
              )
            )
          )
        case "bad-translation-reference-script" =>
          Vector(
            translation(
              BabbageContextError.ReferenceScriptsNotSupported[BabbageEra](
                TxOutSource.TxOutFromInput(inputAt(r, 5))
              )
            )
          )
        case "bad-translation-reference-input" =>
          val refs = items(
            field(PlutusFailureReferenceSuite.this.body(r), 18)
              .getOrElse(fail("no reference inputs"))
          ).map(txIn)
          Vector(
            translation(
              BabbageContextError.ReferenceInputsNotSupported[BabbageEra](refs.toSet)
            )
          )
        case "missing-vkey-witness" =>
          Vector(
            shelleyUtxow(
              ShelleyUtxowPredFailure.MissingVKeyWitnessesUTXOW[BabbageEra](set(missingKey(r)))
            )
          )
        case "output-too-small" =>
          val b = EraTxBody.babbage
          val first = b
            .outputs[TxLevel.Top](body(r))(using b.top)
            .headOption
            .getOrElse(fail(s"${r.label}: no outputs"))
          Vector(
            utxo(
              BabbageUtxoPredFailure.BabbageOutputTooSmallUTxO[BabbageEra](
                NonEmptyList.one(first -> Coin(minimum(r)))
              )
            )
          )
        case other => fail(s"${r.label}: no failures built for $other")

    def refusal(r: Record): Bytes =
      NonEmptyChain
        .fromSeq(expected(r))
        .fold(fail(s"${r.label}: no failures"))(fs =>
          LedgerFailureCbor
            .applyTxError(LedgerMempoolEra.SBabbage, fs)
            .fold(e => fail(s"${r.label}: $e"), identity)
        )

  // ---- Conway's failures, in its era's types

  private object Conway:
    import ConwayLedgerPredFailure as L
    import ConwayUtxoPredFailure as U
    import xyz.kd5ujc.scarab.ledger.era.rules.ConwayUtxosPredFailure as S
    import ConwayUtxowPredFailure as W

    type Failure = L[ConwayEra]

    private def utxow(f: W[ConwayEra]): Failure = L.ConwayUtxowFailure[ConwayEra](f)
    private def utxo(f: U[ConwayEra]): Failure = utxow(W.UtxoFailure[ConwayEra](f))
    private def collect(es: EraCollect[ConwayEra]*): Failure =
      utxo(
        U.UtxosFailure[ConwayEra](
          S.CollectErrors[ConwayEra](NonEmptyList.fromListUnsafe(es.toList))
        )
      )

    /** The transaction as Conway's decoder reads it. */
    private def tx(r: Record): ConwayTx =
      ConwayTx.fromEnvelope(r.tx.original, StateLayout.Node11_1).fold(e => fail(s"$e"), identity)

    private def body(r: Record) =
      val t = EraTx.conway
      t.body[TxLevel.Top](tx(r))(using t.bodyOf.top)

    /** The one certificate of the transaction, as Conway's decoder reads it. */
    private def certificate(r: Record): ConwayTxCert =
      val b = EraTxBody.conway
      b.certs[TxLevel.Top](body(r))(using b.top) match
        case Vector(c) => c
        case other     => fail(s"${r.label}: certificates $other")

    private def integrity(r: Record): Failure =
      utxow(W.PPViewHashesDontMatch[ConwayEra](EraMismatch(suppliedHash(r), Some(expectedHash(r)))))

    /** `MissingRedeemers` and the collection's `NoRedeemer` of a purpose, with the integrity
      * mismatch when the transaction's hash is not the ledger's, in the order Conway's rules run
      * (UTXO before the witness checks).
      */
    private def noRedeemer(
        r: Record,
        purpose: ConwayPlutusPurpose[AsItem],
        script: Bytes,
        withHash: Boolean
    ): Vector[Failure] =
      val missing = utxow(W.MissingRedeemers[ConwayEra](NonEmptyList.one(purpose -> script)))
      val collected = collect(EraCollect.NoRedeemer[ConwayEra](purpose))
      Vector(collected) ++ Option.when(withHash)(integrity(r)) :+ missing

    private def translation(e: BabbageContextError[ConwayEra]): Failure =
      collect(
        EraCollect.BadTranslation[ConwayEra](ConwayContextError.BabbageContextError[ConwayEra](e))
      )

    def expected(r: Record): Vector[Failure] =
      val variant = r.kind.substring(r.kind.lastIndexOf('-') + 1)
      r.kind match
        case k if k.startsWith("missing-redeemer-") =>
          val cert = certificate(r)
          assertEquals(
            xyz.kd5ujc.scarab.ledger.era.EraTxCert.conway.getScriptWitnessTxCert(cert),
            Some(scriptHash),
            s"${r.label}: the certificate names the script"
          )
          noRedeemer(
            r,
            ConwayPlutusPurpose.ConwayCertifying[AsItem](AsItem(cert)),
            scriptHash,
            variant != "hash"
          )
        case k if k.startsWith("no-redeemer-spend-") =>
          noRedeemer(
            r,
            ConwayPlutusPurpose.ConwaySpending[AsItem](AsItem(scriptInput(r))),
            scriptHash,
            variant != "hash"
          )
        case "no-witness-spend-language" | "no-witness-spend-plain" =>
          val missing = utxow(W.MissingScriptWitnessesUTXOW[ConwayEra](set(scriptHash)))
          val datums = utxow(W.NotAllowedSupplementalDatums[ConwayEra](set(datumHash), Set.empty))
          val extra = utxow(
            W.ExtraRedeemers[ConwayEra](
              NonEmptyList.one(ConwayPlutusPurpose.ConwaySpending[AsIx](AsIx(zeroIx)))
            )
          )
          Option.when(variant == "language")(integrity(r)).toVector ++ Vector(
            extra,
            datums,
            missing
          )
        case "bad-translation-missing-input" =>
          val fake =
            inputs(r).find(_.id == bytes("ab" * 32)).getOrElse(fail(s"${r.label}: no fake input"))
          Vector(
            utxo(U.BadInputsUTxO[ConwayEra](set(fake))),
            translation(
              BabbageContextError.AlonzoContextError[ConwayEra](
                AlonzoContextError.TranslationLogicMissingInput[ConwayEra](fake)
              )
            )
          )
        case "bad-translation-inline-datum" =>
          Vector(
            translation(
              BabbageContextError.InlineDatumsNotSupported[ConwayEra](
                TxOutSource.TxOutFromInput(inputAt(r, 4))
              )
            )
          )
        case "missing-vkey-witness" =>
          Vector(utxow(W.MissingVKeyWitnessesUTXOW[ConwayEra](set(missingKey(r)))))
        case "output-too-small" =>
          val b = EraTxBody.conway
          val first = b
            .outputs[TxLevel.Top](body(r))(using b.top)
            .headOption
            .getOrElse(fail(s"${r.label}: no outputs"))
          Vector(
            utxo(
              U.BabbageOutputTooSmallUTxO[ConwayEra](NonEmptyList.one(first -> Coin(minimum(r))))
            )
          )
        case other => fail(s"${r.label}: no failures built for $other")

    /** The failures' refusal as [[ConwayFailureCbor]] writes it. */
    def refusal(r: Record): Bytes =
      NonEmptyList
        .fromList(expected(r).toList)
        .fold(fail(s"${r.label}: no failures"))(fs =>
          ConwayFailureCbor.applyTxError(fs).fold(e => fail(s"${r.label}: $e"), identity)
        )

  test("the recording has the cases of every era") {
    val kinds = records.groupMap(_.era)(_.kind).view.mapValues(_.toSet).toMap
    val common = Set(
      "missing-redeemer-delegation-hash",
      "missing-redeemer-deregistration-hash",
      "no-redeemer-spend-hash",
      "no-witness-spend-plain",
      "missing-vkey-witness",
      "output-too-small"
    )
    Vector(Era.Alonzo, Era.Babbage, Era.Conway).foreach { era =>
      val missing = common.diff(kinds.getOrElse(era, Set.empty))
      assert(missing.isEmpty, s"$era: not recorded: $missing")
    }
  }

  records.foreach { r =>
    test(s"${r.era} ${r.kind}: the bytes are the reference's") {
      val encoded = r.era match
        case Era.Alonzo  => Alonzo.refusal(r)
        case Era.Babbage => Babbage.refusal(r)
        case Era.Conway  => Conway.refusal(r)
        case other       => fail(s"unexpected era $other")
      assertEquals(encoded.hex, r.reason.hex)
    }
  }
