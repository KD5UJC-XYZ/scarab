// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.rules

import cats.Order
import cats.data.NonEmptySet
import munit.FunSuite
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.crypto.Blake2b
import xyz.kd5ujc.scarab.ledger.*
import xyz.kd5ujc.scarab.ledger.era.PreConwayPool
import xyz.kd5ujc.scarab.ledger.era.rules.{
  AlonzoUtxowPredFailure,
  BabbageUtxowPredFailure,
  ShelleyLedgerPredFailure as L,
  ShelleyUtxowPredFailure
}
import xyz.kd5ujc.scarab.ledger.state.*

/** Each era's UTXOW runs its own checks whatever the protocol version (cardano-ledger f649f975):
  * Shelley's `transitionRulesUTXOW` (`Shelley/Rules/Utxow.hs:270-326`), Alonzo's
  * `alonzoStyleWitness` (`Alonzo/Rules/Utxow.hs:294-374`) and Babbage's `babbageUtxowTransition`
  * (`Babbage/Rules/Utxow.hs:308-391`, Conway's too), with each era's supplemental datums
  * (`Alonzo/UTxO.hs:216-225`, `Babbage/UTxO.hs:74-83`), the empty redeemers of its own
  * `eraProtVerLow` in the script integrity hash (`Alonzo/TxWits.hs:157-162,203-211,227-230`) and
  * its auxiliary data as its decoder reads them (`Alonzo/TxAuxData.hs:213-222`). A chain that
  * starts an era by epoch (`Test<Era>HardForkAtEpoch`) keeps the version of the era before it, so
  * each era is checked here at a version it does not usually run at, through the era's LEDGER. No
  * transaction here has a Plutus script, so nothing reaches phase 2.
  */
class EraNotVersionUtxowSuite extends FunSuite:
  private val alice = TestLedger.key()
  private val funds = BigInt(1000000000000L)
  // a fee above the minimum of the encoded transaction (`TestLedger.params`: 1 per byte and 100)
  private val fee = BigInt(1000)
  private val input = TestLedger.txIn(0)
  private val referenced = TestLedger.txIn(1)

  /** A datum (the integer 1) and its witness-set list `[1]`. */
  private val datum = Bytes(Vector(0x01.toByte))
  private val datumHash = Blake2b.hash256.hash(datum)
  private val datums = Bytes(Vector(0x81.toByte, 0x01.toByte))

  /** `blake2b-256(redeemers ‖ datums ‖ language views)` of a witness set with the datum, no
    * redeemers field and no language: the redeemers are `emptyList` (`0x80`) or the empty map
    * (`0xa0`).
    */
  private def integrity(emptyRedeemers: Int): Bytes =
    Blake2b.hash256.hash(
      Bytes(Vector(emptyRedeemers.toByte)) ++ datums ++ Bytes(Vector(0xa0.toByte))
    )
  private val beforeConway = integrity(0x80)
  private val fromConway = integrity(0xa0)

  private def out(coin: BigInt): TxOut = TestLedger.out(alice.address(), coin)

  /** A transaction spending the one input to one output, with the datum in its witness set and the
    * given script integrity hash.
    */
  private def withDatum(
      outputs: Vector[TxOut],
      hash: Bytes,
      referenceInputs: Vector[TxIn] = Vector.empty,
      collateralReturn: Option[TxOut] = None
  ): TestLedger.BuiltTx =
    val body = TestLedger.body(
      "era-not-version-utxow",
      Vector(input),
      outputs,
      fee,
      scriptDataHash = Some(hash),
      referenceInputs = referenceInputs,
      collateralReturn = collateralReturn
    )
    TestLedger.tx(
      body,
      Vector(alice),
      TestLedger.Witnesses.empty.copy(datums = Vector(datum), datumsRaw = Some(datums))
    )

  /** The verdict of the era's LEDGER at protocol version `major` on `tx` signed by alice, as the
    * pool judges a submitted transaction ([[PreConwayPool]]), with `held` the UTxO set beside the
    * input.
    */
  private def ledger[E <: EraTag](
      major: Int,
      tx: TestLedger.BuiltTx,
      held: Vector[(TxIn, TxOut)] = Vector.empty
  )(using ShelleyBasedEra[E], PreConwayPool.Of[E]): Either[Vector[L[E]], Unit] =
    val pp = TestLedger.params(major)
    PreConwayPool
      .judge[E](
        Build.funded(Build.nes[E](5, pp), ((input -> out(funds)) +: held).toMap),
        pp,
        PreConwayPool.partsOf[E](tx, Vector(alice))
      )
      .map(_ => ())

  private def one(hash: Bytes): NonEmptySet[Bytes] = NonEmptySet.one(hash)(using Order.fromOrdering)

  /** An output that carries the datum's hash: the datum is a supplemental one in every era. */
  private val locked = out(funds - fee).copy(datum = Datum.Hash(datumHash))

  test("Alonzo at version 4 runs Alonzo's UTXOW on its datums (Alonzo/Rules/Utxow.hs:294-374)") {
    val tx = withDatum(Vector(locked), beforeConway)
    assertEquals(ledger[Alonzo](4, tx), Right(()))
    // the script integrity hash is checked, not refused as a field the era cannot hold
    val wrong = withDatum(Vector(locked), fromConway)
    assertEquals(
      ledger[Alonzo](4, wrong),
      Left(
        Vector(
          L.UtxowFailure[Alonzo](
            AlonzoUtxowPredFailure.PPViewHashesDontMatch(
              era.Mismatch(Some(fromConway), Some(beforeConway))
            )
          )
        )
      )
    )
  }

  test("Alonzo at version 4 reads its auxiliary data as Alonzo's decoder (TxAuxData.hs:219-222)") {
    // tag 259 with an empty metadata map: the keyed form, Alonzo's from its decoder version 5
    val aux = Bytes(Vector(0xd9, 0x01, 0x03, 0xa1, 0x00, 0xa0).map(_.toByte))
    val plain = TestLedger.body("era-not-version-aux", Vector(input), Vector(out(funds - fee)), fee)
    val tx = TestLedger
      .tx(plain.copy(auxDataHash = Some(Blake2b.hash256.hash(aux))), Vector(alice))
      .copy(auxiliary = Some(aux))
    assertEquals(ledger[Alonzo](4, tx), Right(()))
  }

  test("Babbage at version 6 allows the datums of reference inputs and the collateral return") {
    // `getBabbageSupplementalDataHashes` (`Babbage/UTxO.hs:74-83`, cardano-ledger f649f975),
    // whatever the version
    val plain = Vector(out(funds - fee))
    val viaReference = withDatum(plain, beforeConway, referenceInputs = Vector(referenced))
    assertEquals(
      ledger[Babbage](
        6,
        viaReference,
        Vector(referenced -> out(1000000).copy(datum = Datum.Hash(datumHash)))
      ),
      Right(())
    )
    val viaReturn =
      withDatum(
        plain,
        beforeConway,
        collateralReturn = Some(out(1000000).copy(datum = locked.datum))
      )
    assertEquals(ledger[Babbage](6, viaReturn), Right(()))
  }

  test("Alonzo at version 7 runs every native script it is given (Alonzo/Rules/Utxow.hs:326)") {
    // Alonzo's `validateFailedNativeScripts` runs every native script provided, first; Babbage's
    // `validateFailedBabbageScripts` only the needed ones (`Babbage/Rules/Utxow.hs:210-228`,
    // cardano-ledger f649f975)
    val bob = TestLedger.key()
    val unneeded = Script.nativeOf(
      Bytes(Vector(0x82, 0x00, 0x58, 0x1c).map(_.toByte)) ++ bob.hash,
      NativeScript.Sig(bob.hash)
    )
    val tx = TestLedger.tx(
      TestLedger.body("era-not-version-native", Vector(input), Vector(out(funds - fee)), fee),
      Vector(alice),
      TestLedger.Witnesses.empty.copy(scripts = Vector(unneeded))
    )
    // the second failure: the script not being needed, an extraneous witness
    // (`validateMissingScripts`, `Alonzo/Rules/Utxow.hs:331-336`, cardano-ledger f649f975)
    assertEquals(
      ledger[Alonzo](7, tx),
      Left(
        Vector(
          L.UtxowFailure[Alonzo](
            AlonzoUtxowPredFailure.ShelleyInAlonzoUtxowPredFailure(
              ShelleyUtxowPredFailure.ScriptWitnessNotValidatingUTXOW(one(unneeded.hash))
            )
          ),
          L.UtxowFailure[Alonzo](
            AlonzoUtxowPredFailure.ShelleyInAlonzoUtxowPredFailure(
              ShelleyUtxowPredFailure.ExtraneousScriptWitnessesUTXOW(one(unneeded.hash))
            )
          )
        )
      )
    )
  }

  test("Babbage at version 6 refuses a malformed reference script (Babbage/Rules/Utxow.hs:379)") {
    val script = Script.plutus(ScriptKind.PlutusV1, Bytes(Vector(0x01.toByte)))
    val tx = TestLedger.tx(
      TestLedger.body(
        "era-not-version-script",
        Vector(input),
        Vector(out(funds - fee).copy(scriptRef = Some(script))),
        fee
      ),
      Vector(alice)
    )
    assertEquals(
      ledger[Babbage](6, tx),
      Left(
        Vector(
          L.UtxowFailure[Babbage](
            BabbageUtxowPredFailure.MalformedReferenceScripts(one(script.hash))
          )
        )
      )
    )
  }

  test("Babbage at version 9 hashes absent redeemers as Babbage's empty list (TxWits.hs:157-162)") {
    val tx = withDatum(Vector(locked), beforeConway)
    assertEquals(ledger[Babbage](9, tx), Right(()))
  }

  test("Conway at version 8 hashes absent redeemers as Conway's empty map (TxWits.hs:157-162)") {
    // Conway's LEDGER on the era types, to its first failure, on the transaction's true bytes
    // ([[era.conway.ConwayTestKit.encode]]), which pay the fee of the largest transaction
    import xyz.kd5ujc.scarab.ledger.era.conway.ConwayTestKit
    val pp = TestLedger.params(8)
    val paid = ConwayTestKit.maxFee(pp)
    val state = NativeRules.stateIn[Conway](8, Vector(input -> ConwayTestKit.stored(out(funds))))
    def conway(hash: Bytes) =
      val body = TestLedger.body(
        "era-not-version-utxow",
        Vector(input),
        Vector(ConwayTestKit.stored(locked.copy(value = Value.coin(funds - paid)))),
        paid,
        scriptDataHash = Some(hash)
      )
      val t = TestLedger.tx(
        body,
        Vector.empty,
        TestLedger.Witnesses.empty.copy(datums = Vector(datum), datumsRaw = Some(datums))
      )
      ConwayTestKit.ledger(
        state,
        ConwayTestKit.encode(t, Vector(alice)),
        TestLedger.env,
        RuleT.Policy.FirstFailure
      )
    assert(conway(fromConway).isRight, s"${conway(fromConway)}")
    assertEquals(
      conway(beforeConway),
      Left(
        Vector(
          ConwayTestKit.Fails.utxow(
            era.rules.ConwayUtxowPredFailure.PPViewHashesDontMatch(
              era.Mismatch(Some(beforeConway), Some(fromConway))
            )
          )
        )
      )
    )
  }
