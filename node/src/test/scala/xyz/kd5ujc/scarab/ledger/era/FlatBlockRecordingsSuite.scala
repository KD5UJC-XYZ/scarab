// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.era

import org.scalacheck.Gen
import org.scalacheck.rng.Seed
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.ledger.{ParamUpdate, TestLedger, TxIn}
import xyz.kd5ujc.scarab.ledger.rules.PreConway
import xyz.kd5ujc.scarab.ledger.state.*

/** The digest of a ledger state the recordings of the flat block path hold
  * ([[FlatBlockRecordings.state]]) tells apart the states the whole-state equality it replaces told
  * apart, where the Haskell state's encoding alone does not: a change's block number, a stored
  * proposal's bytes, a pool's BLS key (which the 11.1 encoding drops), a field of the stored
  * parameters out of the era (`minUTxOValue` at Babbage, which the era's encoding omits), and an
  * output's reference script beside the same bytes. Each pair is unequal, and so are its digests;
  * an equal state has an equal digest.
  */
class FlatBlockRecordingsSuite extends munit.FunSuite:
  private val pre = summon[PreConway[Babbage]]
  private val in = TxIn(Bytes(Vector.fill(32)(1.toByte)), 0)
  private val out = TestLedger.out(TestLedger.key(0x11.toByte).address(), 5000000)
  private val ls: LedgerState[Babbage] =
    Build.funded[Babbage](Build.nes[Babbage](5, TestLedger.params(7)), Map(in -> out)).es.ls

  private def withUtxo(f: xyz.kd5ujc.scarab.ledger.Utxo => xyz.kd5ujc.scarab.ledger.Utxo) =
    ls.copy[Babbage](utxo = ls.utxo.copy[Babbage](utxo = UtxoTables(f(ls.utxo.utxo.utxo))))

  /** `a` and `b` unequal, and their digests too. */
  private def told(what: String)(a: LedgerState[Babbage], b: LedgerState[Babbage]): Unit =
    assert(!cats.Eq[LedgerState[Babbage]].eqv(a, b), s"$what: the states are equal")
    assertNotEquals(FlatBlockRecordings.state(a), FlatBlockRecordings.state(b), what)

  test("an equal state has an equal digest") {
    assertEquals(FlatBlockRecordings.state(ls), FlatBlockRecordings.state(ls.copy()))
  }

  test("a change's block number") {
    val in2 = TxIn(Bytes(Vector.fill(32)(2.toByte)), 0)
    told("stamp")(
      withUtxo(_.at(1).updated(in2, out).at(5)),
      withUtxo(_.at(2).updated(in2, out).at(5))
    )
  }

  test("a stored proposal's bytes") {
    val k =
      KeyHash.fromBytes[Genesis](Bytes(Vector.fill(28)(3.toByte))).fold(e => fail(s"$e"), identity)
    def proposing(h: String) = ls.copy[Babbage](utxo =
      pre.gov.modify(g =>
        g.copy(curProposals =
          g.curProposals + (k -> ParamUpdate(
            Map(17 -> Bytes.fromHex(h).fold(e => fail(e.message), identity))
          ))
        )
      )(ls.utxo)
    )
    told("proposal")(proposing("6161"), proposing("6162"))
  }

  test("a pool's BLS key, which the 11.1 encoding drops") {
    val pool = LedgerStateGen.given_Arbitrary_StakePoolState.arbitrary
      .apply(Gen.Parameters.default, Seed(7L))
      .getOrElse(fail("no pool"))
    val id = KeyHash
      .fromBytes[StakePool](Bytes(Vector.fill(28)(9.toByte)))
      .fold(e => fail(s"$e"), identity)
    def holding(key: PoolBlsKey) = pre.pState.modify(p =>
      p.copy(stakePools = p.stakePools.updated(id, pool.copy(blsKey = key)))
    )(ls)
    told("BLS key")(holding(PoolBlsKey.Node11_1), holding(PoolBlsKey.Leios(None)))
  }

  test("a stored parameter out of the era: minUTxOValue at Babbage") {
    def minimum(v: BigInt) = ls.copy[Babbage](utxo =
      pre.gov.modify(g => g.copy(curPParams = g.curPParams.copy(minUTxOValue = v)))(ls.utxo)
    )
    told("minUTxOValue")(minimum(1), minimum(2))
  }

  test("an output's reference script beside the same bytes") {
    val script = xyz.kd5ujc.scarab.ledger.PreparedBlockFixture.script
    told("reference script")(
      withUtxo(_.updated(in, out)),
      withUtxo(_.updated(in, out.copy(scriptRef = Some(script))))
    )
  }
