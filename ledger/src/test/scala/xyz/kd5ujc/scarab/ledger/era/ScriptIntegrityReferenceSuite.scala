// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.era

import io.circe.parser.parse
import java.nio.file.{Files, Path}
import munit.FunSuite
import scala.jdk.CollectionConverters.*
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.crypto.Blake2b
import xyz.kd5ujc.scarab.ledger.{TestLedger, TxIn, TxOut as FlatTxOut, testByteStrings}
import xyz.kd5ujc.scarab.ledger.era.alonzo.{AlonzoPParams, AlonzoTx}
import xyz.kd5ujc.scarab.ledger.era.babbage.{BabbagePParams, BabbageTx}
import xyz.kd5ujc.scarab.ledger.era.conway.{ConwayPParams, ConwayTx}
import xyz.kd5ujc.scarab.ledger.era.rules.{AlonzoUtxow, AlonzoUtxowPredFailure}
import xyz.kd5ujc.scarab.ledger.rules.Test
import xyz.kd5ujc.scarab.ledger.state.{Alonzo, Babbage, Conway, EraTag}
import xyz.kd5ujc.scarab.protocol.{Era as ProtocolEra, StateLayout}

/** The script integrity hash UTXOW computes, against the hash the reference node (11.1.3) computed
  * for the same transaction.
  *
  * `fixtures/devnet/refused-raw-plutus.jsonl` holds the transactions the `e2e` scenario
  * (`scripts/devnet/erarefusal.py`) sent the reference and the reference refused, each with the
  * rendering of the reason that `cardano-cli` printed (`PlutusFailureReferenceSuite`, node, holds
  * the raw reasons to the encoders). Twenty of those renderings carry `PPViewHashesDontMatch`, the
  * hash the transaction supplied and the one the reference computed: Plutus V1 certifying and
  * spending scripts without redeemers (an absent redeemer field, with and without datums), and a
  * spent script whose script is not provided (no language, with redeemers and datums), at protocol
  * versions 5 (Alonzo), 7 (Babbage) and 9 (Conway).
  *
  * Each transaction is read by its era's decoder and annotated as UTXOW annotates it
  * (`mkAlonzoStAnnTx`), which gives the languages its scripts use; then UTXOW's integrity
  * (`mkScriptIntegrityWith`, with the views as the mempool and as a block's run take them) and its
  * check (`checkScriptIntegrityHash`) must give the reference's hash and the reference's mismatch.
  * The parameters are the rule tests' at the recorded protocol version, with Plutus V1's cost model
  * of the Alonzo genesis the reference's cluster starts from (named by every corpus under
  * `fixtures/reference/refusals` but the Leios build's); `exercise` in `erarefusal.py` reads the
  * model in force from the node to build the supplied hashes. The outputs the transactions spend
  * are not recorded: the one a script locks is output 0 of the era's setup transaction
  * (`exercise`), at the script's enterprise address with the hash of the datum 42, and the others
  * are the wallet's, which need no script and are left out.
  */
class ScriptIntegrityReferenceSuite extends FunSuite:
  private final case class Record(
      label: String,
      era: ProtocolEra,
      major: Int,
      tx: Bytes,
      supplied: Option[Bytes],
      expected: Bytes
  ):
    /** The case, without the era the label starts with. */
    def kind: String = label.stripPrefix(era.toString.toLowerCase + "-")

  private def bytes(hex: String): Bytes = Bytes.fromHex(hex).fold(e => fail(e.message), identity)

  /** `cardano-cli`'s rendering of the reference's `PPViewHashesDontMatch`. */
  private val mismatch =
    ("""PPViewHashesDontMatch Mismatch \(RelEQ\) """ +
      """\{supplied: (?:SNothing|SJust \(SafeHash "([0-9a-f]{64})"\)), """ +
      """expected: SJust \(SafeHash "([0-9a-f]{64})"\)\}""").r

  private val records: Vector[Record] =
    Files
      .readAllLines(Path.of("fixtures/devnet/refused-raw-plutus.jsonl"))
      .asScala
      .toVector
      .map(line => parse(line).fold(e => fail(e.message), identity).hcursor)
      .flatMap { json =>
        def text(key: String) = json.get[String](key).fold(e => fail(e.message), identity)
        val label = text("label")
        val cli = text("cli")
        Option.when(cli.contains("expected: SJust (SafeHash \"")) {
          val m = mismatch.findFirstMatchIn(cli).getOrElse(fail(s"$label: no mismatch in $cli"))
          val era = text("era") match
            case "alonzo"  => ProtocolEra.Alonzo
            case "babbage" => ProtocolEra.Babbage
            case "conway"  => ProtocolEra.Conway
            case other     => fail(s"$label: era $other")
          Record(
            label,
            era,
            json
              .downField("protocol")
              .downField("protocolVersion")
              .get[Int]("major")
              .fold(e => fail(e.message), identity),
            bytes(text("tx")),
            Option(m.group(1)).map(bytes),
            bytes(m.group(2))
          )
        }
      }

  /** Plutus V1's cost model in the Alonzo genesis of the reference's cluster. */
  private val plutusV1: Vector[BigInt] =
    parse(
      Files.readString(
        Path.of(
          "fixtures/reference/refusals/genesis/" +
            "4291b3e5fbcdd1f1daed9ab8f78e4d0181eb7eac4506e34c8aa0fecab6051f3b-alonzo-genesis.json"
        )
      )
    ).fold(e => fail(e.message), identity)
      .hcursor
      .downField("costModels")
      .get[Vector[BigInt]]("PlutusV1")
      .fold(e => fail(e.message), identity)

  private def params(r: Record) =
    TestLedger.params(r.major).copy(costModels = Map(0 -> plutusV1))

  /** The output the cases' script locks: at the script's enterprise address (network 0), ten ada,
    * the hash of the datum 42 (`[address, coin, datum hash]`).
    */
  private val locked: FlatTxOut =
    val script = Blake2b.hash224.hash(Bytes(Vector(1.toByte)) ++ bytes("46010000222499"))
    val datum = Blake2b.hash256.hash(bytes("182a"))
    FlatTxOut
      .fromBytes(bytes(s"83581d70${script.hex}1a009896805820${datum.hex}"))
      .fold(e => fail(e.message), identity)

  /** The outputs `tx` spends that a script locks: the input at index 0 of the cases that spend the
    * script.
    */
  private def spent[E <: EraTag](r: Record, tx: Tx[TxLevel.Top, E])(using
      t: EraTx[E]
  ): Map[TxIn, FlatTxOut] =
    val spends = r.kind.startsWith("no-redeemer-spend-") || r.kind.startsWith("no-witness-spend-")
    if !spends then Map.empty
    else
      val top = t.bodyOf.top
      t.bodyOf
        .inputs[TxLevel.Top](t.body[TxLevel.Top](tx)(using top))(using top)
        .find(_.index == 0)
        .fold(fail(s"${r.label}: no input at index 0"))(in => Map(in -> locked))

  /** UTXOW's script integrity of `tx` under `pp` against the reference's: its hash, and
    * `checkScriptIntegrityHash` 's failure, with each language's view as the mempool takes it
    * (`LanguageViews.direct`) and as a block's run does (`LanguageViews.of`).
    */
  private def check[E <: EraTag](r: Record, tx: Tx[TxLevel.Top, E], pp: PParams[E])(using
      p: AlonzoEraPParams[E],
      t: AlonzoEraTx[E],
      u: AlonzoEraUTxO[E],
      w: AlonzoEraTxWits[E],
      era: Era[E],
      s: AlonzoEraScript[E],
      c: EraPlutusContext[E],
      needed: ScriptsNeeded[E] =:= AlonzoScriptsNeeded[E],
      stored: StoredTxOut[E],
      annotated: AlonzoStAnnTx[E] =:= StAnnTx[TxLevel.Top, E]
  ): Unit =
    val top = t.bodyOf.top
    val utxo = UTxOs.fromStored[E](spent[E](r, tx)).fold(e => fail(s"${r.label}: $e"), identity)
    val stAnnTx = annotated(
      AlonzoStAnnTx.mkAlonzoStAnnTx[E](_ => Right(BigInt(0)), pp, utxo, Map.empty, tx)
    )
    val langs = u.plutusLanguagesUsedStAnnTx[TxLevel.Top](stAnnTx)(using u.txOf.bodyOf.top)
    Vector("the mempool's" -> LanguageViews.direct[E], "a block's" -> LanguageViews.of[E](pp))
      .foreach { (whose, views) =>
        val si = ScriptIntegrity.mkScriptIntegrityWith[E, TxLevel.Top](views)(pp, tx, langs)(using
          t,
          p,
          w,
          top
        )
        val clue = s"${r.label}, $whose views, languages $langs, preimage " +
          si.fold("none")(ScriptIntegrity.originalBytes(_).hex)
        assertEquals(si.map(ScriptIntegrity.hashScriptIntegrity(_)), Some(r.expected), clue)
        val failures: Vector[AlonzoUtxowPredFailure[E]] = Test
          .failures(
            AlonzoUtxow.checkScriptIntegrityHash[E, TxLevel.Top](tx, pp, si)(using
              t,
              p,
              era,
              top
            )
          )
          .fold(Vector.empty[AlonzoUtxowPredFailure[E]])(_.toNonEmptyVector.toVector)
        assertEquals(
          failures,
          Vector(
            AlonzoUtxowPredFailure.PPViewHashesDontMatch[E](Mismatch(r.supplied, Some(r.expected)))
          ),
          clue
        )
      }

  test(
    "twenty refusals carry the hash the reference computed: six Alonzo, six Babbage, eight Conway"
  ) {
    assertEquals(records.size, 20)
    assertEquals(
      records.groupMapReduce(_.era)(_ => 1)(_ + _),
      Map(ProtocolEra.Alonzo -> 6, ProtocolEra.Babbage -> 6, ProtocolEra.Conway -> 8)
    )
  }

  records.foreach { r =>
    test(s"${r.label}: UTXOW's script integrity hash is the reference's") {
      r.era match
        case ProtocolEra.Alonzo =>
          val tx =
            AlonzoTx.fromEnvelope(r.tx, StateLayout.Node11_1).fold(e => fail(s"$e"), identity)
          val pp =
            PParams[Alonzo](AlonzoPParams.fromStored(params(r)).fold(e => fail(s"$e"), identity))
          check[Alonzo](r, tx, pp)
        case ProtocolEra.Babbage =>
          val tx =
            BabbageTx.fromEnvelope(r.tx, StateLayout.Node11_1).fold(e => fail(s"$e"), identity)
          val pp =
            PParams[Babbage](BabbagePParams.fromStored(params(r)).fold(e => fail(s"$e"), identity))
          check[Babbage](r, tx, pp)
        case ProtocolEra.Conway =>
          val tx =
            ConwayTx.fromEnvelope(r.tx, StateLayout.Node11_1).fold(e => fail(s"$e"), identity)
          val pp =
            PParams[Conway](ConwayPParams.fromStored(params(r)).fold(e => fail(s"$e"), identity))
          check[Conway](r, tx, pp)
        case other => fail(s"${r.label}: unexpected era $other")
    }
  }
