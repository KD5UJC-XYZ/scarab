// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.rules

import munit.FunSuite
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.crypto.Blake2b
import xyz.kd5ujc.scarab.ledger.{Block, Ptr, RewardAccount, TxIn, Utxo}
import xyz.kd5ujc.scarab.ledger.era.{AdaValue, Mismatch, MultiAssetValue, PreConwayPool}
import xyz.kd5ujc.scarab.ledger.era.Relation.RelEQ
import xyz.kd5ujc.scarab.ledger.era.babbage.BabbageTestKit
import xyz.kd5ujc.scarab.ledger.era.rules.{
  AllegraUtxoPredFailure,
  AlonzoUtxoPredFailure,
  AlonzoUtxowPredFailure,
  BabbageUtxoPredFailure,
  BabbageUtxowPredFailure,
  ShelleyLedgerPredFailure as L,
  ShelleyLedgerPredFailure,
  ShelleyUtxoPredFailure,
  ShelleyUtxowPredFailure
}
import xyz.kd5ujc.scarab.ledger.TestLedger.*
import xyz.kd5ujc.scarab.ledger.state.*
import xyz.kd5ujc.scarab.protocol.Era

/** Repeated withdrawals in a body's map, through each era's LEDGER from Shelley to Babbage as the
  * pool judges a submitted transaction: the decoder keeps the last amount of a repeated account
  * (`decodeMapByKey`, `Map.fromList` below version 9), so the account is drained once.
  */
class DuplicateWithdrawalsLedgerSuite extends FunSuite:
  private val alice = key()
  private val bob = key()
  private val input = txIn(1)
  private val funds = BigInt(100000000)
  private val reward = BigInt(7000000)
  private val deposit = BigInt(2000000)
  // a fee above the minimum of the encoded transaction (`TestLedger.params`: 1 per byte and 100)
  private val fee = BigInt(1000)
  private val account = RewardAccount(0, bob.credential)
  private val stake =
    Convert.credential[Staking](bob.credential).fold(e => fail(e.toString), identity)

  private def state[E <: EraTag](major: Int)(using
      era: ShelleyBasedEra[E],
      cert: CertState[E] =:= ShelleyCertState
  ): LedgerState[E] =
    val empty = xyz.kd5ujc.scarab.ledger.state.Build.ledgerState[E](params(major))
    val registered = ShelleyCertOps.register(
      cert(empty.cert),
      stake,
      Ptr(0, 0, 0),
      CompactCoin.fromUnsigned(deposit.toLong)
    )
    val rewarded = ShelleyCertLens.states.modify(
      _.updatedWith(stake)(_.map(_.copy(balance = CompactCoin.fromUnsigned(reward.toLong))))
    )(registered)
    empty.copy[E](
      cert = cert.flip(rewarded),
      utxo = empty.utxo.copy[E](
        utxo = UtxoTables(Utxo.empty ++ Vector(input -> out(alice.address(), funds))),
        deposited = Coin(deposit)
      )
    )

  /** Definite CBOR, retaining every map pair, including the repeated account. */
  private object Hex:
    private def head(major: Int, n: BigInt): String =
      val m = major << 5
      if n < 24 then f"${m + n.toInt}%02x"
      else if n < 256 then f"${m + 24}%02x${n.toInt}%02x"
      else if n < 65536 then f"${m + 25}%02x${n.toInt}%04x"
      else if n < BigInt(1L << 32) then f"${m + 26}%02x${n.toLong}%08x"
      else f"${m + 27}%02x${n.toLong}%016x"
    def uint(n: BigInt): String = head(0, n)
    def bytes(b: Bytes): String = head(2, b.size) + b.hex
    def array(items: String*): String = head(4, items.size) + items.mkString
    def map(pairs: (String, String)*): String =
      head(5, pairs.size) + pairs.map(_ + _).mkString

  private case class DecodedBody(
      raw: Bytes,
      id: Bytes,
      outputs: Vector[xyz.kd5ujc.scarab.ledger.TxOut],
      withdrawals: Map[RewardAccount, Coin]
  )

  private def decoded(wire: Era, first: BigInt, payout: BigInt): DecodedBody =
    val accountBytes = Bytes(0xe0.toByte +: bob.hash.value)
    val raw = Hex.map(
      Hex.uint(0) -> Hex.array(Hex.array(Hex.bytes(input.id), Hex.uint(input.index))),
      Hex.uint(1) -> Hex.array(
        Hex.array(Hex.bytes(alice.address().raw), Hex.uint(funds - fee + payout))
      ),
      Hex.uint(2) -> Hex.uint(fee),
      Hex.uint(3) -> Hex.uint(100000),
      Hex.uint(5) -> Hex.map(
        Hex.bytes(accountBytes) -> Hex.uint(first),
        Hex.bytes(accountBytes) -> Hex.uint(reward)
      )
    )
    val bytes = Bytes.fromHex(raw).fold(e => fail(e.toString), identity)
    val (bodyRaw, id, outs) =
      xyz.kd5ujc.scarab.ledger.EraDecodeRef
        .bodyOutputs(bytes, wire)
        .fold(e => fail(s"$wire: $e"), identity)
    val wdrls =
      xyz.kd5ujc.scarab.ledger.EraDecodeRef
        .bodyWithdrawals(bytes, wire)
        .fold(e => fail(s"$wire: $e"), identity)
    assertEquals(bodyRaw, bytes)
    assertEquals(id, Blake2b.hash256.hash(bytes))
    DecodedBody(bodyRaw, id, outs, wdrls)

  /** The era LEDGER as the pool judges a submitted transaction ([[PreConwayPool.judgeIn]]) on the
    * body `body` signed by alice and bob, from [[state]]; `notConserved` is the era's refusal of a
    * consumed and a produced lovelace that differ.
    */
  private def cases[E <: EraTag](
      name: String,
      major: Int,
      wire: Era,
      notConserved: (BigInt, BigInt) => ShelleyLedgerPredFailure[E]
  )(using
      era: ShelleyBasedEra[E],
      cert: CertState[E] =:= ShelleyCertState,
      pool: PreConwayPool.Of[E]
  ): Unit =
    def run(body: DecodedBody): Either[Vector[ShelleyLedgerPredFailure[E]], LedgerState[E]] =
      val wits = BabbageTestKit.witnessSet(Vector(alice, bob).map(_.witness(body.id)))
      PreConwayPool
        .judgeIn[E](
          state[E](major),
          ChainAccountState(Coin.zero, Coin.zero),
          params(major),
          Block.Transaction(body.raw, wits, None, isValid = true)
        )
        .map(_._1)

    test(s"$name: paying a repeated account's full balance twice is not conserved") {
      // `decodeMapByKey` uses Map.fromList below version 9, so consumed value counts the
      // account once (cardano-ledger f649f975, Binary/Decoding/Decoder.hs:815-823).
      val body = decoded(wire, reward, 2 * reward)
      assertEquals(
        run(body),
        Left(Vector(notConserved(funds + reward, funds + 2 * reward)))
      )
    }

    test(s"$name: the last amount drains the account once and preserves value") {
      val body = decoded(wire, reward + 1, reward)
      val after = run(body).fold(e => fail(e.toString), identity)
      assertEquals(body.withdrawals, Map(account -> Coin(reward)))
      assertEquals(
        ShelleyCertLens.states.get(cert(after.cert)).get(stake).map(_.balance.toBigInt),
        Some(BigInt(0))
      )
      assertEquals(after.utxo.deposited.value, deposit)
      assertEquals(after.utxo.fees.value, fee)
      assertEquals(after.utxo.utxo.utxo.coin, funds + reward - fee)
      assertEquals(after.utxo.utxo.utxo.count, 1L)
      assertEquals(after.utxo.utxo.utxo.get(TxIn(body.id, 0)), body.outputs.headOption)
    }

  private def ada(c: BigInt, p: BigInt): Mismatch[RelEQ, AdaValue] =
    Mismatch(AdaValue(c), AdaValue(p))
  private def multi(c: BigInt, p: BigInt): Mismatch[RelEQ, MultiAssetValue] =
    Mismatch(MultiAssetValue.ofAda(c), MultiAssetValue.ofAda(p))

  cases[Shelley](
    "Shelley",
    2,
    Era.Shelley,
    (c, p) =>
      L.UtxowFailure(
        ShelleyUtxowPredFailure.UtxoFailure(ShelleyUtxoPredFailure.ValueNotConservedUTxO(ada(c, p)))
      )
  )
  cases[Allegra](
    "Allegra",
    3,
    Era.Allegra,
    (c, p) =>
      L.UtxowFailure(
        ShelleyUtxowPredFailure.UtxoFailure(AllegraUtxoPredFailure.ValueNotConservedUTxO(ada(c, p)))
      )
  )
  cases[Mary](
    "Mary",
    4,
    Era.Mary,
    (c, p) =>
      L.UtxowFailure(
        ShelleyUtxowPredFailure.UtxoFailure(
          AllegraUtxoPredFailure.ValueNotConservedUTxO(multi(c, p))
        )
      )
  )
  cases[Alonzo](
    "Alonzo",
    5,
    Era.Alonzo,
    (c, p) =>
      L.UtxowFailure(
        AlonzoUtxowPredFailure.ShelleyInAlonzoUtxowPredFailure(
          ShelleyUtxowPredFailure.UtxoFailure(
            AlonzoUtxoPredFailure.ValueNotConservedUTxO(multi(c, p))
          )
        )
      )
  )
  cases[Babbage](
    "Babbage",
    7,
    Era.Babbage,
    (c, p) =>
      L.UtxowFailure(
        BabbageUtxowPredFailure.UtxoFailure(
          BabbageUtxoPredFailure.AlonzoInBabbageUtxoPredFailure(
            AlonzoUtxoPredFailure.ValueNotConservedUTxO(multi(c, p))
          )
        )
      )
  )
