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
    "the script integrity hash's mismatch of Alonzo and Babbage, which the flat encoder could not write"
  ) {
    // `Sum ScriptIntegrityHashMismatch 8 !> To x !> To y` (`Alonzo/Rules/Utxow.hs:176`) and `5`
    // (`Babbage/Rules/Utxow.hs:157`), cardano-ledger f649f975: the mismatch of strict maybes as a
    // record, then the bytes it is over as a strict maybe
    val supplied = Bytes(Vector.fill(32)(0x11.toByte))
    val m: Mismatch[xyz.kd5ujc.scarab.ledger.era.Relation.RelEQ, Option[Bytes]] =
      Mismatch(Some(supplied), None)
    val over = Some(hex("aabb"))
    val alonzo: ShelleyLedgerPredFailure[Alonzo] = ShelleyLedgerPredFailure.UtxowFailure(
      AlonzoUtxowPredFailure.ScriptIntegrityHashMismatch[Alonzo](m, over)
    )
    val babbage: ShelleyLedgerPredFailure[Babbage] = ShelleyLedgerPredFailure.UtxowFailure(
      BabbageUtxowPredFailure.ScriptIntegrityHashMismatch[Babbage](m, over)
    )
    val tail = "8281" + "5820" + "11" * 32 + "80" + "8142aabb"
    assertEquals(era(LedgerMempoolEra.SAlonzo, alonzo), "81820481820083" + "08" + tail)
    assertEquals(era(LedgerMempoolEra.SBabbage, babbage), "81820581820083" + "05" + tail)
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
