// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger

import xyz.kd5ujc.scarab.ledger.state.Network
import munit.FunSuite
import xyz.kd5ujc.scarab.codec.{Bytes, Rational}
import xyz.kd5ujc.scarab.ledger.era.PreConwayPool
import xyz.kd5ujc.scarab.ledger.rules.{Convert, EraLedger, EraNes, Hfc, NativeRules, Translate}
import xyz.kd5ujc.scarab.ledger.state.{
  Alonzo,
  Babbage,
  FuturePParams,
  Genesis,
  KeyHash,
  Mary,
  NewEpochState,
  ShelleyBasedEra,
  SlotNo,
  Sorted
}
import xyz.kd5ujc.scarab.protocol.Era

/** A pending Alonzo update is translated with the state, even when the next epoch will adopt it
  * (`Babbage/Translation.hs:155-168`, cardano-ledger f649f975); and so is a pending Mary update
  * into Alonzo, which loses the minimum UTxO value (`Alonzo/Translation.hs:167-169`).
  */
class ProtocolParamProposalTranslationGapSuite extends FunSuite:
  import TestLedger.*

  private val constants = NativeRules.globals(
    LedgerGlobals(
      Supply,
      10000,
      Rational(1, 20),
      Network.Testnet,
      systemStart = xyz.kd5ujc.scarab.ledger.SystemStart(java.time.Instant.EPOCH),
      updateQuorum = xyz.kd5ujc.scarab.ledger.state.Word64.fromUnsigned(2L),
      alonzo = xyz.kd5ujc.scarab.ledger.TestLedger.alonzoUpgrade,
      kes = xyz.kd5ujc.scarab.ledger.KesParameters.Mainnet
    )
  )
  private val fee = BigInt(5000)
  private def hex(s: String): Bytes = Bytes.fromHex(s).fold(e => fail(e.message), identity)

  private def proposed(enterMajor: Int): NewEpochState[Alonzo] =
    val alice = key()
    val genesis = Vector(key(), key())
    val delegates = Vector(key(), key())
    val input = txIn(1)
    val funded = NativeRules.stateIn[Alonzo](6, Vector(input -> out(alice.address(), 100000000)))
    val ls = funded.es.ls
    val gs = Sorted.map(genesis.zip(delegates).map { (g, d) =>
      Convert.keyHash[Genesis](g.hash).fold(e => fail(e.toString), identity) ->
        GenDelegPair(d.hash, Bytes.empty)
    })
    val start = funded.copy(es = funded.es.copy(ls = EraLedger.withGenDelegs(ls, gs, Sorted.empty)))
    val epoch = start.epoch.toBigInt
    // the era's LEDGER as the pool judges a transaction, under the chain's constants, at `slot`
    def judged(s: NewEpochState[Alonzo], b: TxBody, slot: BigInt) =
      PreConwayPool
        .ledger[Alonzo](
          s,
          b,
          Vector(alice) ++ delegates,
          ctx = env.copy(slot = slot),
          globals = Some(constants)
        )
        .fold(e => fail(s"refused: $e"), identity)
    def update(fields: Map[Int, Bytes], target: BigInt): Update =
      Update(genesis.map(_.hash -> ParamUpdate(fields)).toMap, target)
    val fields = Map(17 -> hex("199c43")) ++
      Option.when(enterMajor == 7)(14 -> hex("820700"))
    // a fee above the minimum of the encoded transaction (1 per byte and 100)
    val early = body(
      "early",
      Vector(input),
      Vector(out(alice.address(), 100000000 - fee)),
      fee,
      update = Some(update(fields, epoch))
    )
    val afterEarly = judged(start, early, constants.firstSlot(epoch) + 1)
    val late = body(
      "late",
      Vector(TxIn(PreConwayPool.idOf[Alonzo](early), 0)),
      Vector(out(alice.address(), 100000000 - 2 * fee)),
      fee,
      update = Some(update(Map(17 -> hex("19bb83")), epoch + 1))
    )
    // the last slot of the epoch, past its point of no return: a proposal for the next
    val afterLate = judged(afterEarly, late, constants.firstSlot(epoch + 1) - 1)
    assert(afterLate.es.ls.utxo.gov.curProposals.nonEmpty)
    assert(afterLate.es.ls.utxo.gov.futureProposals.nonEmpty)
    afterLate

  for major <- Vector(6, 7) do
    test(s"Babbage entry at version $major translates both stored Alonzo proposal maps") {
      val entered = Translate.alonzoToBabbage(proposed(major))
      val gov = entered.es.ls.utxo.gov
      assertEquals(
        (
          gov.curProposals.values.toVector.map(ParamUpdate.typed(_)(17)),
          gov.futureProposals.values.toVector.map(ParamUpdate.typed(_)(17))
        ),
        (
          Vector.fill(2)(ParamUpdate.Typed.Count(5000)),
          Vector.fill(2)(ParamUpdate.Typed.Count(6000))
        )
      )
    }

    test(s"late Alonzo votes are 6000 per byte after Babbage entry at version $major") {
      val source = NativeRules.tick(
        EraNes.InEra(ShelleyBasedEra.SAlonzo, proposed(major)),
        constants.firstSlot(6) - 1,
        constants.ledger
      )
      val target = SlotNo.fromBigInt(constants.firstSlot(6)).fold(e => fail(e.toString), identity)
      val entered = Hfc
        .tick(constants, p => Option.when(p.era == Era.Alonzo)(BigInt(6)))(source, 1L, target)
        .fold(e => fail(e.toString), identity)
      val babbage = entered match
        case EraNes.InEra(ShelleyBasedEra.SBabbage, nes) => nes
        case other                                       => fail(s"not Babbage: $other")
      assertEquals(
        EraLedger.curPParams[Babbage](babbage.es.ls.utxo.gov).protocolMajor,
        BigInt(major)
      )
      assertEquals(
        babbage.es.ls.utxo.gov.futurePParams match
          case FuturePParams.PotentialPParamsUpdate(Some(pp)) => pp.coinsPerUTxOByte
          case other => fail(s"not a voted update: $other"),
        BigInt(6000)
      )
      val beforeAdoption = NativeRules.tick(entered, constants.firstSlot(7) - 1, constants.ledger)
      val adopted = NativeRules.boundary(beforeAdoption, constants.ledger) match
        case EraNes.InEra(ShelleyBasedEra.SBabbage, nes) => nes
        case other                                       => fail(s"not Babbage: $other")
      assertEquals(adopted.es.ls.utxo.gov.curPParams.coinsPerUTxOByte, BigInt(6000))
    }

  test("the translation removes obsolete fields, converts only key 17 and preserves other bytes") {
    val fee = hex("190001")
    val update = ParamUpdate(
      Map(
        0 -> fee,
        12 -> hex("d81e820102"),
        13 -> hex("8100"),
        15 -> hex("01"),
        17 -> hex("1b0000000000009c43")
      )
    )
    assertEquals(ParamUpdate.toBabbage(update).fields, Map(0 -> fee, 17 -> hex("191388")))
    assertEquals(ParamUpdate.toBabbage(ParamUpdate(Map(0 -> fee))), ParamUpdate(Map(0 -> fee)))
    assertEquals(update.fields(17), hex("1b0000000000009c43"))
  }

  test("an unread legacy per-word value remains unread and cannot be adopted in Babbage") {
    val unread = ParamUpdate(Map(0 -> hex("01"), 17 -> hex("6161")))
    val translated = ParamUpdate.toBabbage(unread)
    assertEquals(translated, unread)
    assertEquals(ParamUpdate.typed(translated)(17), ParamUpdate.Typed.Unread(hex("6161")))
    assertEquals(
      UpdateChecks.voted[Babbage](
        params(7),
        Map(Bytes.empty -> translated),
        xyz.kd5ujc.scarab.ledger.state.Word64.fromUnsigned(1L)
      ),
      None
    )
  }

  test("the largest decoded per-word cost converts exactly without narrowing") {
    val update = ParamUpdate(Map(17 -> hex("1bffffffffffffffff")))
    assertEquals(
      ParamUpdate.typed(ParamUpdate.toBabbage(update))(17),
      ParamUpdate.Typed.Count(((BigInt(1) << 64) - 1) / 8)
    )
  }

  test(
    "Babbage entry derives the cost per byte as the reference does, a negative cost per word wrapping"
  ) {
    // `coinsPerUTxOWordToCoinsPerUTxOByte` (`Babbage/PParams.hs:389-391`, cardano-ledger f649f975):
    // `div` 8, rounded down, then `fromIntegral` into a `Word64`
    val max = BigInt(2).pow(64) - 1
    Vector(
      BigInt(34482) -> BigInt(4310),
      BigInt(7) -> BigInt(0),
      BigInt(-1) -> max,
      BigInt(-8) -> max,
      BigInt(-9) -> (max - 1),
      BigInt(2).pow(67) + 8 -> BigInt(1)
    ).foreach { (perWord, perByte) =>
      val alonzo = NativeRules.stateUnder[Alonzo](
        TestLedger.params(6).copy(coinsPerUTxOWord = perWord),
        Vector.empty
      )
      val entered = Translate.alonzoToBabbage(alonzo).es.ls.utxo.gov
      val shelley = summon[
        xyz.kd5ujc.scarab.ledger.state.GovState[Babbage] =:=
          xyz.kd5ujc.scarab.ledger.state.ShelleyGovState
      ](entered)
      assertEquals(
        (shelley.curPParams.coinsPerUTxOByte, shelley.prevPParams.coinsPerUTxOByte),
        (perByte, perByte),
        perWord.toString
      )
    }
  }

  // ---- Mary to Alonzo: the minimum UTxO value is dropped (#85, item 7291627317)

  test(
    "the Alonzo translation drops the minimum UTxO value of a pending Mary proposal and keeps the rest"
  ) {
    val fee = hex("1b0000000000000007")
    val update = ParamUpdate(Map(0 -> fee, 12 -> hex("d81e820102"), 15 -> hex("01")))
    assertEquals(
      ParamUpdate.toAlonzo(update),
      ParamUpdate(Map(0 -> fee, 12 -> hex("d81e820102")))
    )
    // a proposal of the minimum UTxO value alone stays, an empty update, as the reference maps
    // each delegate's update and removes none
    assertEquals(ParamUpdate.toAlonzo(ParamUpdate(Map(15 -> hex("01")))), ParamUpdate(Map.empty))
  }

  test(
    "two Mary proposals that differ only in the minimum UTxO value count together in the Alonzo vote, as the reference counts them"
  ) {
    val quorum = xyz.kd5ujc.scarab.ledger.state.Word64.fromUnsigned(2L)
    val g = NativeRules.ledgerGlobals.copy(updateQuorum = quorum)
    val delegates = Vector(key(), key(), key(), key()).map(k =>
      Convert.keyHash[Genesis](k.hash).fold(e => fail(e.toString), identity)
    )
    val Vector(d1, d2, d3, d4) = delegates: @unchecked
    def update(fields: (Int, String)*) = ParamUpdate(fields.map((k, v) => k -> hex(v)).toMap)
    // this epoch's: a fee per byte of 7 from two delegates, with minimum UTxO values of 1 and 2,
    // and a third delegate's minimum UTxO value alone
    val current = Sorted.map(
      Vector(
        d1 -> update(0 -> "07", 15 -> "01"),
        d2 -> update(0 -> "07", 15 -> "02"),
        d3 -> update(15 -> "03")
      )
    )
    // the next epoch's, other delegates' updates: a fixed fee of 10 from two, with minimum UTxO
    // values of 5 and 6, and a fourth delegate's minimum UTxO value alone
    val future = Sorted.map(
      Vector(
        d1 -> update(1 -> "0a", 15 -> "05"),
        d2 -> update(1 -> "0a", 15 -> "06"),
        d4 -> update(15 -> "07")
      )
    )
    val start = NativeRules.stateIn[Mary](4, Vector.empty)
    val ls = start.es.ls
    val mary = start.copy(es =
      start.es.copy(ls =
        ls.copy[Mary](utxo =
          ls.utxo.copy(gov = ls.utxo.gov.copy(curProposals = current, futureProposals = future))
        )
      )
    )
    def votes(ps: Map[KeyHash[Genesis], ParamUpdate]) = ps.map((k, u) => k.bytes -> u)
    // in Mary the two are different updates, and neither has the quorum
    assertEquals(UpdateChecks.voted[Mary](params(4), votes(current), quorum), None)
    val alonzo =
      Translate.maryToAlonzo(NativeRules.globals(g), mary).fold(e => fail(s"$e"), identity)
    val gov = alonzo.es.ls.utxo.gov
    // each map translated in its place, each delegate's update without its minimum UTxO value, and
    // an update of it alone kept as the empty update (`fmap (upgradePParamsUpdate def)`,
    // `Alonzo/Translation.hs:167-169`, cardano-ledger f649f975)
    assertEquals(
      gov.curProposals.toMap,
      Map(d1 -> update(0 -> "07"), d2 -> update(0 -> "07"), d3 -> update())
    )
    assertEquals(
      gov.futureProposals.toMap,
      Map(d1 -> update(1 -> "0a"), d2 -> update(1 -> "0a"), d4 -> update())
    )
    // in Alonzo they are one update with the quorum
    val translated = EraLedger.curPParams[Alonzo](gov)
    assertEquals(
      UpdateChecks
        .voted[Alonzo](translated, votes(gov.curProposals), quorum)
        .map(p => (p.minFeeA, p.minUTxOValue)),
      Some((BigInt(7), BigInt(0)))
    )
    // and the first Alonzo epoch boundary rotates the pending ones and votes them in (`NEWPP`)
    val next = NativeRules.boundary(EraNes.InEra(ShelleyBasedEra.SAlonzo, alonzo), g) match
      case EraNes.InEra(ShelleyBasedEra.SAlonzo, nes) => nes
      case other                                      => fail(s"not Alonzo: $other")
    assertEquals(
      next.es.ls.utxo.gov.futurePParams.nextParams.map(p => (p.minFeeB, p.minUTxOValue)),
      Some((BigInt(10), BigInt(0)))
    )
  }
