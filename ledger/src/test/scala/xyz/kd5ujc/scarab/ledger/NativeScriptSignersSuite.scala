// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger

import cats.data.NonEmptySet
import munit.FunSuite
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.ledger.era.{PreConwayFailures, PreConwayPool}
import xyz.kd5ujc.scarab.ledger.era.conway.ConwayTestKit
import xyz.kd5ujc.scarab.ledger.era.rules.{
  ConwayUtxowPredFailure,
  LedgerPredFailure,
  ShelleyLedgerPredFailure,
  ShelleyUtxowPredFailure
}
import xyz.kd5ujc.scarab.ledger.state.{Alonzo, Build, Conway}

/** Native scripts are evaluated over the key hashes of the vkey witnesses only (`validateTimelock`,
  * `Allegra/Tx.hs`; `validateMultiSig`, `Shelley/Scripts.hs`; `validateFailedNativeScripts`,
  * `Shelley/Rules/Utxow.hs`; cardano-ledger f649f975, all over `addrTxWitsL`). The address root of
  * a bootstrap witness satisfies a needed key hash (`MissingVKeyWitnesses`) but is no signer of a
  * script. Each case is judged by Alonzo's LEDGER at version 5 and Conway's at version 9, on a
  * transaction with genuine witnesses over the id of the body each era's decoder reads.
  */
class NativeScriptSignersSuite extends FunSuite:
  private given cats.Order[Bytes] = cats.Order.fromOrdering
  private val signer = TestLedger.key()
  private val bootKey = TestLedger.key()

  private def bytes(b: Int): Bytes = Bytes(Vector.fill(32)(b.toByte))

  private val locked = TestLedger.txIn(0)
  private val funds = BigInt(10000000)

  private def bootstrap(id: Bytes): BootstrapWitness =
    BootstrapWitness(
      bootKey.vkey,
      bootKey.sign(id),
      chainCode = bytes(7),
      attributes = Bytes(Vector(0xa0.toByte))
    )

  private val root: Bytes = bootstrap(Bytes.empty).addressRoot

  /** The parameters of protocol version `major` asking no fee. */
  private def free(major: Int) = TestLedger.params(major).copy(minFeeA = 0, minFeeB = 0)

  /** The verdicts of Alonzo's LEDGER (at version 5) and Conway's (at 9) on a transaction that
    * spends an input locked by `native` (one that holds with no signer where there is none), with
    * the script, the body's required signers `required`, the key witnesses of `vkeys` and, when
    * `boot`, a bootstrap witness, all over the id of the body the era reads: each era's failures.
    */
  private def run(
      required: Vector[Bytes],
      native: Option[NativeScript],
      vkeys: Vector[TestLedger.Key],
      boot: Boolean
  ): (Vector[ShelleyLedgerPredFailure[Alonzo]], Vector[LedgerPredFailure[Conway]]) =
    val script = ConwayTestKit.native(native.getOrElse(NativeScript.AllOf(Vector.empty)))
    val scriptAddress =
      Address.decode(Bytes(0x70.toByte +: script.hash.value)).fold(e => fail(e.toString), identity)
    val body = TestLedger.body(
      "native-signers",
      Vector(locked),
      Vector(TestLedger.out(signer.address(), funds)),
      0,
      requiredSigners = required
    )
    val unsigned =
      TestLedger.tx(body, Vector.empty, TestLedger.Witnesses.empty.copy(scripts = Vector(script)))
    val stored = Map(locked -> TestLedger.out(scriptAddress, funds))
    val boots: Bytes => Vector[BootstrapWitness] =
      id => if boot then Vector(bootstrap(id)) else Vector.empty
    val alonzo = PreConwayPool
      .judge[Alonzo](
        Build.funded(Build.nes[Alonzo](5, free(5)), stored),
        free(5),
        PreConwayPool.parts(unsigned, vkeys, legacyOutputs = true, bootstrap = boots)
      )
      .fold(identity, _ => Vector.empty)
    val conway = ConwayTestKit
      .ledger(
        Build.funded(Build.nes[Conway](5, free(9)), stored),
        ConwayTestKit.read(PreConwayPool.parts(unsigned, vkeys, bootstrap = boots)),
        TestLedger.env
      )
      .fold(identity, _ => Vector.empty)
    (alonzo, conway)

  test("RequireSignature(root) with only a bootstrap witness is refused") {
    val (alonzo, conway) =
      run(Vector.empty, Some(NativeScript.Sig(root)), Vector.empty, boot = true)
    val hash = ConwayTestKit.native(NativeScript.Sig(root)).hash
    assertEquals(
      alonzo,
      Vector(
        PreConwayFailures[Alonzo].utxow(
          ShelleyUtxowPredFailure.ScriptWitnessNotValidatingUTXOW(NonEmptySet.one(hash))
        )
      )
    )
    assertEquals(
      conway,
      Vector(
        ConwayTestKit.Fails.utxow(
          ConwayUtxowPredFailure.ScriptWitnessNotValidatingUTXOW(NonEmptySet.one(hash))
        )
      )
    )
  }

  test("RequireSignature of a vkey witness's hash holds, with or without a bootstrap witness") {
    List(false, true).foreach { boot =>
      assertEquals(
        run(Vector.empty, Some(NativeScript.Sig(signer.hash)), Vector(signer), boot),
        (Vector.empty, Vector.empty),
        s"bootstrap witness: $boot"
      )
    }
  }

  test("the bootstrap root still satisfies a needed key hash, and is needed") {
    assertEquals(run(Vector(root), None, Vector.empty, boot = true), (Vector.empty, Vector.empty))
    assertEquals(
      run(Vector(root), None, Vector.empty, boot = false),
      (
        Vector(
          PreConwayFailures[Alonzo].utxow(
            ShelleyUtxowPredFailure.MissingVKeyWitnessesUTXOW(NonEmptySet.one(root))
          )
        ),
        Vector(
          ConwayTestKit.Fails.utxow(
            ConwayUtxowPredFailure.MissingVKeyWitnessesUTXOW(NonEmptySet.one(root))
          )
        )
      )
    )
  }
