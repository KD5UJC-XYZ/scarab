// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.rules

import cats.data.NonEmptySet
import munit.FunSuite
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.ledger.{Block, TestLedger, Tx as FlatTx, TxIn}
import xyz.kd5ujc.scarab.ledger.era.{
  EraTxWits,
  EraUTxO,
  PreConwayFailures,
  PreConwayPool,
  StoredTxOut,
  Tx,
  TxLevel,
  UTxOs
}
import xyz.kd5ujc.scarab.ledger.era.alonzo.AlonzoTx
import xyz.kd5ujc.scarab.ledger.era.babbage.BabbageTx
import xyz.kd5ujc.scarab.ledger.era.conway.{ConwayTestKit, ConwayTx}
import xyz.kd5ujc.scarab.ledger.era.rules.{
  ConwayUtxowPredFailure,
  LedgerPredFailure,
  ShelleyLedgerPredFailure,
  ShelleyUtxow
}
import xyz.kd5ujc.scarab.ledger.era.rules.ShelleyUtxowPredFailure.MissingVKeyWitnessesUTXOW
import xyz.kd5ujc.scarab.ledger.state.{
  Alonzo,
  Babbage,
  Build,
  Conway,
  Empty,
  EraTag,
  ShelleyBasedEra
}
import xyz.kd5ujc.scarab.protocol.StateLayout

/** The key witnesses a transaction needs include those of its collateral inputs, whether or not it
  * has redeemers, in every era that has collateral (Alonzo on): `getShelleyWitsVKeyNeededNoGov`
  * (cardano-ledger f649f975, `Shelley/UTxO.hs`) takes the payment key of every
  * `spendableInputsTxBodyF` input, which is the inputs and the collateral inputs
  * (`Alonzo/TxBody.hs` `allInputsTxBodyF`, `Babbage/TxBody.hs` `babbageSpendableInputsTxBodyF`,
  * `Conway/TxBody.hs` `spendableInputsTxBodyF`), and `getAlonzoWitsVKeyNeeded` /
  * `getConwayWitsVKeyNeeded` add only more keys. These tests call each era's UTXOW predicate
  * (`validateNeededWitnesses`, `Shelley/Rules/Utxow.hs:409-423`) on the transaction its decoder
  * read, and the era's LEDGER on it at its usual version (Alonzo's at 5, Babbage's at 7, Conway's
  * at 9), whose UTXOW must run the predicate on the collateral it reads itself.
  */
class CollateralWitnessSuite extends FunSuite:
  private val alice = TestLedger.key()
  private val bob = TestLedger.key()
  private val funds = BigInt(10000000)
  private val fee = BigInt(200)
  private val input = TestLedger.txIn(0)
  private val collateral = TestLedger.txIn(1)
  private val stored = Map(
    input -> TestLedger.out(alice.address(), funds),
    collateral -> TestLedger.out(bob.address(), funds)
  )

  private def transaction(coll: Vector[TxIn]): FlatTx =
    TestLedger.tx(
      TestLedger.body(
        "collateral-witness",
        Vector(input),
        Vector(TestLedger.out(alice.address(), funds - fee)),
        fee,
        collateral = coll
      ),
      Vector.empty
    )

  /** `validateNeededWitnesses` of the era `E` on the transaction spending `input` with the
    * collateral `coll`, signed by `signers`, read by the era's decoder: the failure, if any.
    */
  private def check[E <: EraTag](
      decode: Block.Transaction => Either[?, Tx[TxLevel.Top, E]],
      signers: Vector[TestLedger.Key],
      coll: Vector[TxIn]
  )(using
      u: EraUTxO[E],
      era: ShelleyBasedEra[E],
      s: StoredTxOut[E]
  ): Option[List[MissingVKeyWitnessesUTXOW[E]]] =
    val tx = decode(PreConwayPool.parts(transaction(coll), signers))
      .fold(e => fail(s"the era's decoder: $e"), identity)
    val utxo = UTxOs.fromStored[E](stored).fold(e => fail(s"$e"), identity)
    Test
      .failures(
        ShelleyUtxow.validateNeededWitnesses[E, TxLevel.Top](
          EraTxWits
            .keyHashWitnessesTxWits[E](u.txOf.wits[TxLevel.Top](tx)(using u.txOf.bodyOf.top))(using
              u.txOf.witsOf
            ),
          Empty.certState[E],
          utxo,
          u.txOf.body[TxLevel.Top](tx)(using u.txOf.bodyOf.top)
        )(using u, u.txOf.bodyOf.top)
      )
      .map(_.toNonEmptyList.toList)

  private def missing[E <: EraTag](key: Bytes): Option[List[MissingVKeyWitnessesUTXOW[E]]] =
    Some(List(MissingVKeyWitnessesUTXOW[E](NonEmptySet.one(key)(using cats.Order.fromOrdering))))

  /** The parameters of protocol version `major` asking no fee. */
  private def free(major: Int) = TestLedger.params(major).copy(minFeeA = 0, minFeeB = 0)

  /** The LEDGER of an era from Alonzo to Babbage, as the pool judges it, on the transaction of
    * [[check]] from a chain holding [[stored]], at the version `major`: its failures.
    */
  private def preConway[E <: EraTag](
      major: Int
  )(signers: Vector[TestLedger.Key], coll: Vector[TxIn])(using
      o: PreConwayPool.Of[E],
      era: ShelleyBasedEra[E]
  ): Vector[ShelleyLedgerPredFailure[E]] =
    PreConwayPool
      .judge[E](
        Build.funded(Build.nes[E](5, free(major)), stored),
        free(major),
        PreConwayPool.parts(transaction(coll), signers, o.legacyOutputs)
      )
      .fold(identity, _ => Vector.empty)

  /** Conway's LEDGER on the transaction of [[check]] from a chain holding [[stored]], at version 9:
    * its failures.
    */
  private def conway(signers: Vector[TestLedger.Key], coll: Vector[TxIn]) =
    ConwayTestKit
      .ledger(
        Build.funded(Build.nes[Conway](5, free(9)), stored),
        ConwayTestKit.read(PreConwayPool.parts(transaction(coll), signers)),
        TestLedger.env
      )
      .fold(identity, _ => Vector.empty)

  private def eraCases[E <: EraTag, L](
      name: String,
      decode: Block.Transaction => Either[?, Tx[TxLevel.Top, E]],
      ledger: (Vector[TestLedger.Key], Vector[TxIn]) => Vector[L],
      inLedger: MissingVKeyWitnessesUTXOW[E] => L
  )(using EraUTxO[E], ShelleyBasedEra[E], StoredTxOut[E]): Unit =
    test(s"$name: a collateral input's key must sign, with no redeemers") {
      assert(transaction(Vector(collateral)).witnesses.redeemers.isEmpty)
      assertEquals(check[E](decode, Vector(alice), Vector(collateral)), missing[E](bob.hash))
      assertEquals(
        ledger(Vector(alice), Vector(collateral)),
        missing[E](bob.hash).toVector.flatten.map(inLedger)
      )
    }

    test(s"$name: signing the collateral input's key satisfies the witnesses") {
      assertEquals(check[E](decode, Vector(alice, bob), Vector(collateral)), None)
      assertEquals(ledger(Vector(alice, bob), Vector(collateral)), Vector.empty)
    }

    test(s"$name: a transaction without collateral needs only its inputs' keys") {
      assertEquals(check[E](decode, Vector(alice), Vector.empty), None)
      assertEquals(ledger(Vector(alice), Vector.empty), Vector.empty)
    }

  eraCases[Alonzo, ShelleyLedgerPredFailure[Alonzo]](
    "Alonzo",
    AlonzoTx.decode(_, StateLayout.Node11_1),
    preConway[Alonzo](5),
    PreConwayFailures[Alonzo].utxow(_)
  )
  eraCases[Babbage, ShelleyLedgerPredFailure[Babbage]](
    "Babbage",
    BabbageTx.decode(_, StateLayout.Node11_1),
    preConway[Babbage](7),
    PreConwayFailures[Babbage].utxow(_)
  )
  eraCases[Conway, LedgerPredFailure[Conway]](
    "Conway",
    ConwayTx.decode(_, StateLayout.Node11_1),
    conway,
    f =>
      ConwayTestKit.Fails.utxow(
        ConwayUtxowPredFailure.MissingVKeyWitnessesUTXOW(f.hashes)
      )
  )
