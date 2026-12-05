// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node.ntc

import cats.Order
import cats.data.{NonEmptyChain, NonEmptySet}
import munit.FunSuite
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.ledger.{Address, Mismatch as FlatMismatch, PredicateFailure, UtxoFailure}
import xyz.kd5ujc.scarab.ledger.era.Mismatch
import xyz.kd5ujc.scarab.ledger.era.rules.*
import xyz.kd5ujc.scarab.ledger.state.{Alonzo, Babbage, Network, Shelley}
import xyz.kd5ujc.scarab.plutus.ExUnits
import xyz.kd5ujc.scarab.protocol.Era

/** The refusal encoder of the eras from Shelley to Babbage on the era rules' failures
  * ([[LedgerFailureCbor]]) where it writes other bytes than the flat encoder
  * ([[PreConwayFailureCbor]]) did, each held to the bytes the reference's instances write
  * (cardano-ledger f649f975, ouroboros-consensus 82ecba32), derived here by hand, as no recording
  * holds them. The corpora's refusals, which both encoders write alike, are held to the reference's
  * recorded bytes elsewhere ([[ReferenceRefusalSuite]], [[EarlierMempoolDifferentialSuite]], the
  * LEDGER suites of the five eras).
  */
class LedgerFailureCborSuite extends FunSuite:
  private def hex(s: String): Bytes = Bytes.fromHex(s).fold(e => fail(e.message), identity)

  private def era[E <: xyz.kd5ujc.scarab.ledger.state.EraTag](
      e: LedgerMempoolEra[E],
      f: ShelleyLedgerPredFailure[E]
  ): String =
    LedgerFailureCbor.applyTxError(e, NonEmptyChain.one(f)).fold(x => fail(s"$x"), _.hex)

  private def flat(e: Era, f: PredicateFailure): Option[String] =
    PreConwayFailureCbor.applyTxError(e, Vector(f)).fold(x => fail(s"$x"), _.map(_.hex))

  test("Babbage's measure over its execution units: the reference's nesting, not the flat one's") {
    // `ExUnitsTooBigUTxO BabbageEra` (`Shelley/Ledger/Mempool.hs`, ouroboros-consensus 82ecba32):
    // LEDGER's UTXOW 0, Babbage's UTXOW's Alonzo's 1, Alonzo's UTXOW's Shelley's 0, Shelley's
    // UTXOW's UTXO 4, Babbage's UTXO's Alonzo's 1, Alonzo's UTXO 15 with `[supplied, expected]`
    val failure: ShelleyLedgerPredFailure[Babbage] = ShelleyLedgerPredFailure.UtxowFailure(
      BabbageUtxowPredFailure.AlonzoInBabbageUtxowPredFailure(
        AlonzoUtxowPredFailure.ShelleyInAlonzoUtxowPredFailure(
          ShelleyUtxowPredFailure.UtxoFailure[Babbage](
            BabbageUtxoPredFailure.AlonzoInBabbageUtxoPredFailure(
              AlonzoUtxoPredFailure.ExUnitsTooBigUTxO(Mismatch(ExUnits(10, 20), ExUnits(5, 6)))
            )
          )
        )
      )
    )
    assertEquals(
      era(LedgerMempoolEra.SBabbage, failure),
      "8182058182008201820082048201820f82820a14820506"
    )
    // the flat encoder wrote it under Babbage's UTXOW's own UTXO failure, 2
    assertEquals(
      flat(
        Era.Babbage,
        PredicateFailure.utxo(
          UtxoFailure.ExUnitsTooBig(FlatMismatch(ExUnits(10, 20), ExUnits(5, 6)))
        )
      ),
      Some("81820581820082028201820f82820a14820506")
    )
  }

  test(
    "Babbage's integrity hash mismatch is Alonzo's under Babbage's UTXOW: tag 4 below version 11, 8 from it"
  ) {
    // Babbage's UTXOW checks the integrity hash by Alonzo's `checkScriptIntegrityHash`, its failure
    // in `AlonzoInBabbageUtxowPredFailure`, 1 (`Babbage/Rules/Utxow.hs:385-391`, cardano-ledger
    // f649f975); below major 11 it is `PPViewHashesDontMatch`, 4, from 11
    // `ScriptIntegrityHashMismatch`, 8, with the bytes the computed hash is over
    // (`Alonzo/Rules/Utxow.hs:275-286`); no Babbage ledger is at version 11, so its submissions get
    // the first, which the flat encoder wrote too. The bytes are those of a script integrity
    // `mkScriptIntegrity` makes (`Alonzo/Tx.hs:388-418`): a transaction with one spending redeemer
    // and no datum or Plutus script, its redeemers as written, no datum bytes (empty, so left out),
    // and the empty map of language views
    val over = hex("81" + "840000" + "00" + "820000" + "a0")
    val computed = xyz.kd5ujc.scarab.crypto.Blake2b.hash256.hash(over)
    val supplied = Bytes(Vector.fill(32)(0x11.toByte))
    val m: Mismatch[xyz.kd5ujc.scarab.ledger.era.Relation.RelEQ, Option[Bytes]] =
      Mismatch(Some(supplied), Some(computed))
    def inBabbage(a: AlonzoUtxowPredFailure[Babbage]): ShelleyLedgerPredFailure[Babbage] =
      ShelleyLedgerPredFailure.UtxowFailure(
        BabbageUtxowPredFailure.AlonzoInBabbageUtxowPredFailure(a)
      )
    val record = "82" + "815820" + "11" * 32 + "815820" + computed.hex
    assertEquals(
      era(LedgerMempoolEra.SBabbage, inBabbage(AlonzoUtxowPredFailure.PPViewHashesDontMatch(m))),
      "818205818200820182" + "04" + record
    )
    assertEquals(
      flat(
        Era.Babbage,
        PredicateFailure.utxow(
          xyz.kd5ujc.scarab.ledger.UtxowFailure.PPViewHashesDontMatch(
            FlatMismatch(Some(supplied), Some(computed))
          )
        )
      ),
      Some("818205818200820182" + "04" + record)
    )
    assertEquals(
      era(
        LedgerMempoolEra.SBabbage,
        inBabbage(AlonzoUtxowPredFailure.ScriptIntegrityHashMismatch(m, Some(over)))
      ),
      "818205818200820183" + "08" + record + "8149" + over.hex
    )
  }

  test("a wrong network's addresses in the reference's order of addresses, not their bytes'") {
    // the derived `Ord Addr` (`Address.hs:167-170`, cardano-ledger f649f975): by network, then the
    // payment credential, `ScriptHashObj` before `KeyHashObj`, so an enterprise script address
    // (header 0x70) comes before a base address of a key (header 0x00), whose bytes sort first
    def address(header: Int): Address =
      Address
        .decode(
          Bytes(Vector(header.toByte) ++ Vector.fill(if header == 0 then 56 else 28)(0x22.toByte))
        )
        .fold(e => fail(e.message), identity)
    val base = address(0x00)
    val script = address(0x70)
    given Order[Address] = Order.by(_.raw.hex)
    val failure: ShelleyLedgerPredFailure[Shelley] = ShelleyLedgerPredFailure.UtxowFailure(
      ShelleyUtxowPredFailure.UtxoFailure(
        ShelleyUtxoPredFailure.WrongNetwork[Shelley](Network.Mainnet, NonEmptySet.of(base, script))
      )
    )
    val head = "81820181820082048308" + "01" + "82"
    val scriptBytes = "581d" + script.raw.hex
    val baseBytes = "5839" + base.raw.hex
    assertEquals(era(LedgerMempoolEra.SShelley, failure), head + scriptBytes + baseBytes)
    assertEquals(
      flat(
        Era.Shelley,
        PredicateFailure.utxo(UtxoFailure.WrongNetwork(1, Set(base.raw, script.raw)))
      ),
      Some(head + baseBytes + scriptBytes)
    )
  }

  test(
    "a value not conserved past 2^64 - 1 written whole, where the flat writer kept its low 64 bits"
  ) {
    // `ValueNotConservedUTxO`, 5, `Rec Mismatch` `[supplied, expected]` (`Shelley/Rules/Utxo.hs:235`,
    // `BaseTypes.hs:854-859`, cardano-ledger f649f975), each coin `encodeInteger`'s: two outputs of
    // 2^63 lovelace produce 2^64, a bignum (tag 2, nine bytes)
    val produced = BigInt(2).pow(64)
    val failure: ShelleyLedgerPredFailure[Shelley] = ShelleyLedgerPredFailure.UtxowFailure(
      ShelleyUtxowPredFailure.UtxoFailure(
        ShelleyUtxoPredFailure.ValueNotConservedUTxO[Shelley](
          Mismatch(
            xyz.kd5ujc.scarab.ledger.era.AdaValue(BigInt(1)),
            xyz.kd5ujc.scarab.ledger.era.AdaValue(produced)
          )
        )
      )
    )
    val head = "8182018182008204" + "8205" + "82" + "01"
    assertEquals(era(LedgerMempoolEra.SShelley, failure), head + "c249" + "01" + "00" * 8)
    // the flat writer: the low 64 bits of 2^64, zero, in eight bytes
    assertEquals(
      flat(
        Era.Shelley,
        PredicateFailure.utxo(
          UtxoFailure.ValueNotConserved(
            FlatMismatch(
              xyz.kd5ujc.scarab.ledger.Value(BigInt(1), Map.empty),
              xyz.kd5ujc.scarab.ledger.Value(produced, Map.empty)
            )
          )
        )
      ),
      Some(head + "1b" + "00" * 8)
    )
  }

  /** A bootstrap address of a 64-byte key on network magic 42, as the reference writes it, and the
    * same address with its checksum widened from four bytes to eight, which the readers take.
    */
  private val bootstrap: (Bytes, Bytes) =
    val canonical = xyz.kd5ujc.scarab.ledger.byron.ByronAddress
      .make(0, Bytes(Vector.fill(64)(0x33.toByte)), Some(42L))
    val head = canonical.take(canonical.size - 5)
    val crc = canonical.drop(canonical.size - 4)
    (canonical, head ++ hex("1b00000000") ++ crc)

  private def address(raw: Bytes): Address =
    Address.decode(raw).fold(e => fail(e.message), identity)

  test(
    "a wrong network's bootstrap address written as the reference writes it, its two encodings one"
  ) {
    // `Set Addr`: a bootstrap address equal by root, attributes and type, written again
    // (`putAddr`, `Address.hs:278-281`, cardano-ledger f649f975)
    val (canonical, widened) = bootstrap
    val script = address(hex("70" + "44" * 28))
    given Order[Address] = Order.by(_.raw.hex)
    val one = NonEmptySet.of(address(widened), address(canonical), script)
    val failure: ShelleyLedgerPredFailure[Shelley] = ShelleyLedgerPredFailure.UtxowFailure(
      ShelleyUtxowPredFailure.UtxoFailure(
        ShelleyUtxoPredFailure.WrongNetwork[Shelley](Network.Mainnet, one)
      )
    )
    val set = "82" + "581d" + script.raw.hex + "58" + f"${canonical.size}%02x" + canonical.hex
    assertEquals(era(LedgerMempoolEra.SShelley, failure), "81820181820082048308" + "01" + set)
    // Conway's encoder, which the node runs, writes the same set, tagged as a set from version 9
    val conway = xyz.kd5ujc.scarab.ledger.era.rules.ConwayLedgerPredFailure
      .ConwayUtxowFailure[xyz.kd5ujc.scarab.ledger.state.Conway](
        ConwayUtxowPredFailure.UtxoFailure(
          ConwayUtxoPredFailure.WrongNetwork[xyz.kd5ujc.scarab.ledger.state.Conway](
            Network.Mainnet,
            one
          )
        )
      )
    assertEquals(
      ConwayFailureCbor.applyTxError(cats.data.NonEmptyList.one(conway)).map(_.hex),
      Right("81820681820182008307" + "01" + "d90102" + set)
    )
  }

  test(
    "an Alonzo output of lovelace only holds its bootstrap address written again, one with assets as read"
  ) {
    // `mkTxOutCompact` (`Alonzo/TxOut.hs:471-481`, cardano-ledger f649f975): the output of a body
    // of lovelace only is built again from the address read; of a value with assets the bytes read
    val (canonical, widened) = bootstrap
    def bstr(b: Bytes) = "58" + f"${b.size}%02x" + b.hex
    val coin = "1a0016e360"
    val assets = "821a0016e360a1581c" + "01" * 28 + "a1410101"
    def output(value: String): xyz.kd5ujc.scarab.ledger.era.TxOut[Alonzo] =
      val body = hex(
        "a3" + "00" + "81" + "825820" + "55" * 32 + "00" + "01" + "81" + "82" + bstr(widened) +
          value + "02" + "1a000f4240"
      )
      val tx = xyz.kd5ujc.scarab.ledger.era.alonzo.AlonzoTx
        .decode(
          xyz.kd5ujc.scarab.ledger.Block.Transaction(body, hex("a0"), None, true),
          xyz.kd5ujc.scarab.protocol.StateLayout.Node11_1
        )
        .fold(e => fail(s"$e"), identity)
      val t = xyz.kd5ujc.scarab.ledger.era.EraTx.alonzo
      t.bodyOf
        .outputs[xyz.kd5ujc.scarab.ledger.era.TxLevel.Top](
          t.body[xyz.kd5ujc.scarab.ledger.era.TxLevel.Top](tx)(using t.bodyOf.top)
        )(using
          t.bodyOf.top
        )
        .head
    def tooSmall(o: xyz.kd5ujc.scarab.ledger.era.TxOut[Alonzo]): String =
      era(
        LedgerMempoolEra.SAlonzo,
        ShelleyLedgerPredFailure.UtxowFailure(
          AlonzoUtxowPredFailure.ShelleyInAlonzoUtxowPredFailure(
            ShelleyUtxowPredFailure.UtxoFailure[Alonzo](
              AlonzoUtxoPredFailure.OutputTooSmallUTxO(cats.data.NonEmptyList.one(o))
            )
          )
        )
      )
    val prefix = "818204818200820082048206" + "81"
    assertEquals(tooSmall(output(coin)), prefix + "82" + bstr(canonical) + coin)
    assertEquals(tooSmall(output(assets)), prefix + "82" + bstr(widened) + assets)
  }
