// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.rules

import cats.data.NonEmptyChain
import java.time.Instant
import munit.FunSuite
import xyz.kd5ujc.scarab.codec.{Bytes, Rational}
import xyz.kd5ujc.scarab.ledger.{
  Certificate,
  DecodeField,
  EpochGeometry,
  LedgerDecodeError,
  LedgerDefect,
  LedgerGlobals,
  Ptr,
  TestGeometry,
  TestLedger
}
import xyz.kd5ujc.scarab.ledger.era.EraDelegsRun
import xyz.kd5ujc.scarab.ledger.era.EraDelegsRun.{DelegsEra, Rec}
import xyz.kd5ujc.scarab.ledger.era.rules.DelegsEnv
import xyz.kd5ujc.scarab.ledger.state.*

/** The pointer Shelley's DELEGS on the era types gives a certificate (cardano-ledger f649f975
  * `Shelley/Rules/Delegs.hs:192-194`): `Ptr (SlotNo32 (fromIntegral slot64)) txIx certIx`, so the
  * slot is its low 32 bits (`Credential.hs:233`), and the transaction index is the bounded `TxIx`
  * LEDGERS enumerates (`Shelley/Rules/Ledgers.hs:201-211`, `BaseTypes.hs:918-921`).
  */
class ShelleyDelegsPointerSuite extends FunSuite:
  private val geometry =
    EpochGeometry(
      Instant.EPOCH,
      1000,
      TestGeometry.slots(10000),
      TestGeometry.k(5),
      TestGeometry.f("0.05")
    )

  private val globals = Globals(
    LedgerGlobals(
      TestLedger.Supply,
      100,
      Rational(1, 2),
      network = Network.Testnet,
      systemStart = xyz.kd5ujc.scarab.ledger.SystemStart(java.time.Instant.EPOCH),
      updateQuorum = Word64.fromUnsigned(2L),
      alonzo = xyz.kd5ujc.scarab.ledger.TestLedger.alonzoUpgrade,
      kes = xyz.kd5ujc.scarab.ledger.KesParameters.Mainnet
    ),
    geometry
  )

  /** Shelley's DELEGS on the registration of the key hash `key`, the transaction at `txIx` in
    * `slot`, from an empty state ([[xyz.kd5ujc.scarab.ledger.era.EraDelegsRun.era]]): a defect, its
    * failures, or the state after.
    */
  private def delegs(
      slot: BigInt,
      txIx: Int,
      params: xyz.kd5ujc.scarab.ledger.ProtocolParams = TestLedger.params(2)
  ): Either[LedgerDefect, Either[NonEmptyChain[Rec[Shelley]], ShelleyCertState]] =
    val d = summon[DelegsEra[Shelley]]
    val key = Credential.KeyHashObj[Staking](
      KeyHash
        .fromBytes[Staking](Bytes.fromArray(Array.fill(28)(1.toByte)))
        .fold(e => fail(e.toString), identity)
    )
    val env = DelegsEnv[Shelley](
      SlotNo.fromBigInt(slot).fold(e => fail(e.toString), identity),
      EpochNo.fromBigInt(5).fold(e => fail(e.toString), identity),
      TxIx.txIxFromIntegral(txIx).getOrElse(fail(s"index $txIx")),
      d.pparams(params),
      d.tx(),
      ChainAccountState(Coin.zero, Coin.zero)
    )
    EraDelegsRun
      .era[Shelley](
        globals,
        env,
        d.certState.flip(Empty.certState[Shelley]),
        Vector(d.t.mkRegTxCert(key)),
        RuleT.Policy.Accumulate
      )
      .map(_.map((after, _) => d.certState(after)))

  private def pointers(slot: BigInt, txIx: Int): Set[Ptr] =
    delegs(slot, txIx) match
      case Right(Right(state)) => state.dState.accounts.ptrs.keySet.toSet
      case other               => fail(s"refused: $other")

  // `ppKeyDeposit` is a `CompactForm Coin` (`Shelley/PParams.hs`, cardano-ledger f649f975): a key
  // deposit outside it is no parameter of the era, refused where the parameters are read, before
  // any rule
  test("a key deposit of the parameters outside a CompactForm Coin is not the era's parameter") {
    val deposit = BigInt(1) << 64
    assertEquals(
      xyz.kd5ujc.scarab.ledger.era.shelley.ShelleyPParams
        .fromStored(TestLedger.params(2).copy(keyDeposit = deposit))
        .map(_ => ()),
      Left(
        xyz.kd5ujc.scarab.ledger.era.PParamsError
          .OutOfRange(xyz.kd5ujc.scarab.ledger.DecodeField.KeyDeposit, deposit)
      )
    )
  }

  test("a registration's credential of 3 bytes is the decoder's typed refusal") {
    // a key hash is 28 bytes: Shelley's decoder reads none shorter, so no rule meets it
    val k = TestLedger.key()
    val registration = TestLedger.tx(
      TestLedger.body(
        "short",
        Vector(TestLedger.txIn(1)),
        Vector(TestLedger.out(k.address(), 5)),
        1,
        ttl = Some(9),
        certificates = Vector(
          Certificate.Register(
            xyz.kd5ujc.scarab.ledger.Credential.Key(Bytes.fromArray(Array.fill(3)(1.toByte))),
            None
          )
        )
      ),
      Vector.empty
    )
    val o = summon[xyz.kd5ujc.scarab.ledger.era.PreConwayPool.Of[Shelley]]
    assertEquals(
      o.decode(
        xyz.kd5ujc.scarab.ledger.era.PreConwayPool.partsOf[Shelley](registration, Vector.empty)
      ).map(_ => ()),
      Left(
        xyz.kd5ujc.scarab.ledger.era.EraTxError
          .Decode(LedgerDecodeError.ByteLength(DecodeField.CertificateCredential, 28, 3))
      )
    )
  }

  test("the slot of a pointer is the low 32 bits of the slot of the transaction") {
    val slot = (BigInt(1) << 32) + 7
    assertEquals(pointers(slot, 3), Set(Ptr(7, 3, 0)))
  }

  test("a slot that fits 32 bits is kept") {
    assertEquals(pointers(BigInt(0xffffffffL), 0), Set(Ptr(BigInt(0xffffffffL), 0, 0)))
  }

  test("the certificate index is cut to 16 bits") {
    assertEquals(Ptr.ofCertificate(10, 1, 0x10002), Ptr(10, 1, 2))
  }

  // `zip [minBound ..] txs`: `[minBound ..] :: [TxIx]` ends at 65,535 and `zip` stops there
  test("LEDGERS enumerates positions 0 to 65,535 and gives no position to a later transaction") {
    val txs = Vector.tabulate(TxIx.count + 2)(identity)
    val positions = TxIx.enumerate(txs)
    assertEquals(positions.size, 65536)
    assertEquals(positions.map(_._2.index), Vector.range(0, 65536))
    assertEquals(positions.last._1, 65535)
    assertEquals(
      TxIx.enumerate(Vector("a", "b")).map((a, ix) => (a, ix.index)),
      Vector("a" -> 0, "b" -> 1)
    )
  }

  test("the pointer of a certificate of the last position fits the persisted Word16") {
    val last = pointers(BigInt(12), TxIx.count - 1)
    assertEquals(last, Set(Ptr(12, 65535, 0)))
    assert(last.forall(_.fits))
    assert(!Ptr(12, 65536, 0).fits)
  }
