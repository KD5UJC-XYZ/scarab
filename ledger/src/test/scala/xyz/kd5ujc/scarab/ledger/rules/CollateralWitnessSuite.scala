// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.rules

import cats.data.NonEmptySet
import munit.FunSuite
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.ledger.{Block, TestLedger, Tx as FlatTx, TxIn}
import xyz.kd5ujc.scarab.ledger.era.{
  EraTxWits,
  EraUTxO,
  PreConwayPool,
  StoredTxOut,
  Tx,
  TxLevel,
  UTxOs
}
import xyz.kd5ujc.scarab.ledger.era.alonzo.AlonzoTx
import xyz.kd5ujc.scarab.ledger.era.babbage.BabbageTx
import xyz.kd5ujc.scarab.ledger.era.conway.ConwayTx
import xyz.kd5ujc.scarab.ledger.era.rules.ShelleyUtxow
import xyz.kd5ujc.scarab.ledger.era.rules.ShelleyUtxowPredFailure.MissingVKeyWitnessesUTXOW
import xyz.kd5ujc.scarab.ledger.state.{Alonzo, Babbage, Conway, Empty, EraTag, ShelleyBasedEra}
import xyz.kd5ujc.scarab.protocol.StateLayout

/** The key witnesses a transaction needs include those of its collateral inputs, whether or not it
  * has redeemers, in every era that has collateral (Alonzo on): `getShelleyWitsVKeyNeededNoGov`
  * (cardano-ledger f649f975, `Shelley/UTxO.hs`) takes the payment key of every
  * `spendableInputsTxBodyF` input, which is the inputs and the collateral inputs
  * (`Alonzo/TxBody.hs` `allInputsTxBodyF`, `Babbage/TxBody.hs` `babbageSpendableInputsTxBodyF`,
  * `Conway/TxBody.hs` `spendableInputsTxBodyF`), and `getAlonzoWitsVKeyNeeded` /
  * `getConwayWitsVKeyNeeded` add only more keys. These tests call each era's UTXOW predicate
  * (`validateNeededWitnesses`, `Shelley/Rules/Utxow.hs:409-423`) on the transaction its decoder
  * read.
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

  private def eraCases[E <: EraTag](
      name: String,
      decode: Block.Transaction => Either[?, Tx[TxLevel.Top, E]]
  )(using EraUTxO[E], ShelleyBasedEra[E], StoredTxOut[E]): Unit =
    test(s"$name: a collateral input's key must sign, with no redeemers") {
      assert(transaction(Vector(collateral)).witnesses.redeemers.isEmpty)
      assertEquals(check[E](decode, Vector(alice), Vector(collateral)), missing[E](bob.hash))
    }

    test(s"$name: signing the collateral input's key satisfies the witnesses") {
      assertEquals(check[E](decode, Vector(alice, bob), Vector(collateral)), None)
    }

    test(s"$name: a transaction without collateral needs only its inputs' keys") {
      assertEquals(check[E](decode, Vector(alice), Vector.empty), None)
    }

  eraCases[Alonzo]("Alonzo", AlonzoTx.decode(_, StateLayout.Node11_1))
  eraCases[Babbage]("Babbage", BabbageTx.decode(_, StateLayout.Node11_1))
  eraCases[Conway]("Conway", ConwayTx.decode(_, StateLayout.Node11_1))
