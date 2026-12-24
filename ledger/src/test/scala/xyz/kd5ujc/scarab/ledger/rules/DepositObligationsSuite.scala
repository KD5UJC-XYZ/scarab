// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.rules

import munit.FunSuite
import xyz.kd5ujc.scarab.ledger.TestLedger
import xyz.kd5ujc.scarab.ledger.TestLedger.{body, key, out, txIn, Cert}
import xyz.kd5ujc.scarab.ledger.era.{
  Mismatch,
  MultiAssetValue,
  PreConwayFailures,
  PreConwayPool,
  Value as EraValue
}
import xyz.kd5ujc.scarab.ledger.era.conway.ConwayTestKit.Fails
import xyz.kd5ujc.scarab.ledger.era.rules.{ConwayUtxoPredFailure, ShelleyUtxoPredFailure}
import xyz.kd5ujc.scarab.ledger.rules.ObligationFixture.*
import xyz.kd5ujc.scarab.ledger.state.*
import xyz.kd5ujc.scarab.ledger.Value

/** Obligations of pools and stake credentials about their deposits (#937), as POOL, POOLREAP and
  * the deposits and refunds of UTXO keep them in the reference (cardano-ledger f649f975).
  */
class DepositObligationsSuite extends FunSuite:
  private val alice = key()

  // `RetirePool sppId e`: `ps & psRetiringL %~ Map.insert sppId e` (`Shelley/Rules/Pool.hs:307-324`,
  // cardano-ledger f649f975), whichever of the two epochs is the later; POOLREAP retires the pools
  // whose entry is the new epoch (`Shelley/Rules/PoolReap.hs:170-175`).
  for (first, second) <- Vector((6, 8), (8, 6)) do
    test(
      s"a second retirement at epoch $second replaces the first at $first: one reap, one refund"
    ) {
      val op = key()
      val s = state(
        funds(alice, 2),
        accounts = Vector(cred[Staking](op) -> account()),
        pools = Vector(poolParams(op) -> 500 * Ada)
      )
      def retire(in: Int, epoch: Int) =
        pay(alice, in, certificates = Vector(Cert.RetirePool(op.hash, epoch)), signers = Vector(op))
      val twice = accepted(accepted(s, retire(1, first)), retire(2, second))
      assertEquals(pools(twice).retiring.toMap, Map(poolId(op) -> epochNo(second)))
      // each boundary up to the later of the two: whether the pool is there, and its account's money
      val after = Iterator.iterate(twice)(boundary).slice(1, 4).toVector
      assertEquals(
        after.map(n =>
          (
            n.epoch.toBigInt.toInt,
            pools(n).stakePools.contains(poolId(op)),
            accountOf(n, op).map(_.balance.toBigInt),
            deposited(n)
          )
        ),
        Vector(6, 7, 8).map(e =>
          if e < second then (e, true, Some(BigInt(0)), 502 * Ada)
          else (e, false, Some(500 * Ada), 2 * Ada)
        )
      )
    }

  // A reaped pool is in none of POOL's maps (`Shelley/Rules/PoolReap.hs:222-223`), so its
  // registration is a new one, with the deposit of the parameters in force
  // (`Shelley/Rules/Pool.hs:264-276`), which UTXO takes (`Shelley/TxCert.hs:624-630`,
  // cardano-ledger f649f975).
  test("registering a reaped pool again takes the deposit again, the one now in force") {
    val op = key()
    // registered when the deposit was 400 ada; the parameters now ask 500
    val s = state(
      funds(alice, 2),
      accounts = Vector(cred[Staking](op) -> account()),
      pools = Vector(poolParams(op) -> 400 * Ada)
    )
    val retiring = accepted(
      s,
      pay(alice, 1, certificates = Vector(Cert.RetirePool(op.hash, 6)), signers = Vector(op))
    )
    val reaped = boundary(retiring)
    assertEquals(pools(reaped).stakePools.size, 0)
    assertEquals(accountOf(reaped, op).map(_.balance.toBigInt), Some(400 * Ada))
    assertEquals(deposited(reaped), 2 * Ada)
    def register(net: BigInt) =
      pay(
        alice,
        2,
        net,
        certificates = Vector(Cert.RegisterPool(poolParams(op))),
        signers = Vector(op)
      )
    val again = accepted(reaped, register(500 * Ada))
    assertEquals(
      pools(again).stakePools.get(poolId(op)).map(_.deposit.toBigInt),
      Some(500 * Ada)
    )
    assertEquals(pools(again).future.size, 0)
    assertEquals(deposited(again), 502 * Ada)
    // as a re-registration, which pays nothing, it does not balance
    assertEquals(
      judge(reaped, register(0)),
      Left(Vector(notConserved(consumed = Funds, produced = Funds + 500 * Ada)))
    )
  }

  /** Conway's failure of a transaction of ada alone that does not balance. */
  private def notConserved(consumed: BigInt, produced: BigInt) =
    def value(n: BigInt): EraValue[Conway] = MultiAssetValue.of(Value.coin(n))
    Fails.utxo(
      ConwayUtxoPredFailure.ValueNotConservedUTxO[Conway](
        Mismatch(value(consumed), value(produced))
      )
    )

  // `shelleyTotalRefundsTxCerts` keeps the credentials the transaction itself registers and refunds
  // the parameters' deposit for them, the account's own for one registered before
  // (`Shelley/TxCert.hs:640-660`, cardano-ledger f649f975); Conway adds only the DReps' refunds
  // (`Conway/TxCert.hs:839-848`).
  //
  // Registered in the same transaction, the deposit it pays is the refund; registered before with 3
  // ada, it leaves with those and the 2 of its new registration, which it paid.
  private val registerAndLeave = Vector(
    (false, "registered and unregistered", BigInt(0)),
    (true, "unregistered, registered and unregistered", -3 * Ada)
  )

  // the refund of 3 ada is named in the certificate: Conway's certificates are a set, which holds no
  // certificate twice
  private def certificates(k: TestLedger.Key, registeredBefore: Boolean) =
    val leave = Option.when(registeredBefore)(Cert.Unregister(k.credential, Some(3 * Ada))).toVector
    leave ++ Vector(Cert.Register(k.credential, None), Cert.Unregister(k.credential, None))

  for (before, what, net) <- registerAndLeave do
    test(s"a credential $what in one transaction is refunded in it (Conway)") {
      val staker = key()
      val s = state(
        funds(alice, 1),
        accounts = Vector(cred[Staking](staker) -> account(3 * Ada)).filter(_ => before)
      )
      def leave(net: BigInt) =
        pay(alice, 1, net, certificates(staker, before), signers = Vector(staker))
      val next = accepted(s, leave(net))
      assertEquals(accountOf(next, staker), None)
      assertEquals(deposited(next), BigInt(0))
      // the refund of the credential it registered itself is not left out
      val refunds = if before then 5 * Ada else 2 * Ada
      assertEquals(
        judge(s, leave(net + 2 * Ada)),
        Left(
          Vector(notConserved(Funds + refunds, Funds + refunds - 2 * Ada))
        )
      )
    }

  private def preConway[E <: EraTag](name: String, major: Int)(using
      f: PreConwayFailures[E]
  )(using
      PreConwayPool.Of[E],
      ShelleyBasedEra[E]
  ): Unit =
    test(s"a credential registered and unregistered in one transaction is refunded in it ($name)") {
      val staker = key()
      // no cost models: the eras' decoders ask for whole ones
      val s =
        NativeRules.stateUnder[E](pparams(major).copy(costModels = Map.empty), funds(alice, 1))
      def leave(net: BigInt) =
        PreConwayPool.ledger[E](
          s,
          body(
            "leave",
            Vector(txIn(1)),
            Vector(out(alice.address(), Funds - Fee - net)),
            Fee,
            certificates = certificates(staker, registeredBefore = false),
            ttl = Some(2000)
          ),
          Vector(alice, staker),
          ctx = envAt(s.epoch)
        )
      val next = leave(0).fold(f => fail(s"expected the transaction to be accepted: $f"), identity)
      assertEquals(next.es.ls.utxo.deposited.value, BigInt(0))
      assertEquals(EraLedger.accounts(next.es.ls).iterator.size, 0)
      assertEquals(
        leave(2 * Ada),
        Left(
          Vector(
            f.shelleyUtxo(
              ShelleyUtxoPredFailure.ValueNotConservedUTxO(
                Mismatch(f.ada(Funds + 2 * Ada), f.ada(Funds))
              )
            )
          )
        )
      )
    }

  preConway[Shelley]("Shelley", 2)
  preConway[Babbage]("Babbage", 8)
