// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger

import munit.FunSuite
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.crypto.Blake2b
import xyz.kd5ujc.scarab.ledger.era.{
  EraPlutusTxInfo,
  EraTxBody,
  LedgerLevelTxInfo,
  LedgerTxInfo,
  PV1,
  PV2,
  PV3,
  ProtVer,
  ToData,
  TxLevel,
  UTxOs,
  Version
}
import xyz.kd5ujc.scarab.ledger.era.alonzo.AlonzoTestKit
import xyz.kd5ujc.scarab.ledger.era.babbage.BabbageTestKit
import xyz.kd5ujc.scarab.ledger.era.conway.ConwayTestKit
import xyz.kd5ujc.scarab.ledger.state.{
  AccountAddress,
  AccountId,
  Alonzo,
  Babbage,
  Coin,
  Conway,
  Credential as TypedCredential,
  KeyHash,
  Network,
  ScriptHash,
  Staking,
  Withdrawals
}
import xyz.kd5ujc.scarab.plutus.{PlutusData, PlutusLanguage}

/** Direct withdrawal-field translation checks, derived from cardano-ledger f649f975:
  * Alonzo/Plutus/TxInfo.hs:301-309 collapses by staking credential in V1/V2, into a map in the
  * order of plutus-ledger-api's `Credential` (plutus 507cab8c
  * PlutusLedgerApi/V1/Credential.hs:30-37: a public key before a script); Conway/TxInfo.hs:549-551,
  * 697-699 retains every account-map entry in V3, in the ledger's order (Address.hs:182-187,
  * Credential.hs:98-101: the network, then a script before a key). Mixed networks are intentional
  * inputs to this translation API; these tests do not claim that a ledger accepts the resulting
  * transaction.
  */
class WithdrawalContextsSuite extends FunSuite:
  import PlutusData.{B, I}

  private val keyHash = Bytes.fromHex("11" * 28).fold(e => fail(e.message), identity)
  private val scriptHash = Bytes.fromHex("22" * 28).fold(e => fail(e.message), identity)
  private val key = Credential.Key(keyHash)
  private val script = Credential.Script(scriptHash)
  private val accounts = Map(
    RewardAccount(1, key) -> BigInt(21),
    RewardAccount(0, key) -> BigInt(11),
    RewardAccount(1, script) -> BigInt(22),
    RewardAccount(0, script) -> BigInt(12)
  )

  private def constr(n: Int, fields: PlutusData*): PlutusData =
    PlutusData.Constr(n, fields.toVector)

  private val keyData = constr(0, B(keyHash))
  private val scriptData = constr(1, B(scriptHash))
  private val stakingKey = constr(0, keyData)
  private val stakingScript = constr(0, scriptData)
  private val translated = Vector(stakingKey -> I(21), stakingScript -> I(22))

  private val cases =
    Vector(5, 7, 9, 10, 11).map(_ -> PlutusLanguage.V1) ++
      Vector(7, 9, 10, 11).map(_ -> PlutusLanguage.V2) ++
      Vector(9, 10, 11).map(_ -> PlutusLanguage.V3)

  private def pvOf(major: Int): ProtVer =
    ProtVer(
      Version.mkVersion(BigInt(major)).getOrElse(fail(s"major $major")),
      Unsigned.lit[Unsigned.Width.W32](0)
    )

  private def txInfo(
      body: TestLedger.Body,
      protocol: Int,
      language: PlutusLanguage
  ): (PlutusData, Bytes, Bytes) =
    val pv = pvOf(protocol)
    val clock: BigInt => Either[TranslationError, BigInt] = n => Right(n)
    TestLedger.usualEra(protocol) match
      case state.ShelleyBasedEra.SAlonzo =>
        val built = AlonzoTestKit.encode(body)
        val tx = built.tx
        val lti = LedgerTxInfo[TxLevel.Top, Alonzo](
          pv,
          clock,
          UTxOs.fromStored[Alonzo](Map.empty).fold(e => fail(s"$e"), identity),
          tx,
          Nil,
          LedgerLevelTxInfo.LedgerTopTxInfo(Map.empty)
        )
        val info = language match
          case PlutusLanguage.V1 =>
            ToData[PV1.TxInfo].toBuiltinData(
              EraPlutusTxInfo.alonzoPlutusV1
                .toPlutusTxInfo(lti)
                .unPlutusTxInfoResult
                .fold(e => fail(e.toString), identity)
            )
          case other => fail(s"unexpected $other at $protocol")
        (
          info,
          EraTxBody.alonzo.id[TxLevel.Top](tx.body)(using EraTxBody.alonzo.top),
          Blake2b.hash256.hash(built.parts.body)
        )
      case state.ShelleyBasedEra.SBabbage =>
        val built = BabbageTestKit.encode(body)
        val tx = built.tx
        val lti = LedgerTxInfo[TxLevel.Top, Babbage](
          pv,
          clock,
          UTxOs.fromStored[Babbage](Map.empty).fold(e => fail(s"$e"), identity),
          tx,
          Nil,
          LedgerLevelTxInfo.LedgerTopTxInfo(Map.empty)
        )
        val info = language match
          case PlutusLanguage.V1 =>
            ToData[PV1.TxInfo].toBuiltinData(
              EraPlutusTxInfo.babbagePlutusV1
                .toPlutusTxInfo(lti)
                .unPlutusTxInfoResult
                .fold(e => fail(e.toString), identity)
            )
          case PlutusLanguage.V2 =>
            ToData[PV2.TxInfo].toBuiltinData(
              EraPlutusTxInfo.babbagePlutusV2
                .toPlutusTxInfo(lti)
                .unPlutusTxInfoResult
                .fold(e => fail(e.toString), identity)
            )
          case other => fail(s"unexpected $other at $protocol")
        (
          info,
          EraTxBody.babbage.id[TxLevel.Top](tx.body)(using EraTxBody.babbage.top),
          Blake2b.hash256.hash(built.parts.body)
        )
      case state.ShelleyBasedEra.SConway =>
        val built = ConwayTestKit.encode(TestLedger.tx(body, Vector.empty), Vector.empty)
        val tx = built.typed
        val lti = LedgerTxInfo[TxLevel.Top, Conway](
          pv,
          clock,
          UTxOs.fromStored[Conway](Map.empty).fold(e => fail(s"$e"), identity),
          tx,
          Nil,
          LedgerLevelTxInfo.LedgerTopTxInfo(Map.empty)
        )
        val info = language match
          case PlutusLanguage.V1 =>
            ToData[PV1.TxInfo].toBuiltinData(
              EraPlutusTxInfo.conwayPlutusV1
                .toPlutusTxInfo(lti)
                .unPlutusTxInfoResult
                .fold(e => fail(e.toString), identity)
            )
          case PlutusLanguage.V2 =>
            ToData[PV2.TxInfo].toBuiltinData(
              EraPlutusTxInfo.conwayPlutusV2
                .toPlutusTxInfo(lti)
                .unPlutusTxInfoResult
                .fold(e => fail(e.toString), identity)
            )
          case PlutusLanguage.V3 =>
            ToData[PV3.TxInfo].toBuiltinData(
              EraPlutusTxInfo.conwayPlutusV3
                .toPlutusTxInfo(lti)
                .unPlutusTxInfoResult
                .fold(e => fail(e.toString), identity)
            )
          case PlutusLanguage.V4 => fail("no PlutusV4 context before Dijkstra")
        (
          info,
          EraTxBody.conway.id[TxLevel.Top](tx.body)(using EraTxBody.conway.top),
          Blake2b.hash256.hash(built.parts.body)
        )
      case other => fail(s"unexpected era: $other")

  cases.foreach { (protocol, language) =>
    test(s"$language at protocol $protocol: credential collision follows the native translation") {
      val body =
        TestLedger.body("withdrawal context", Vector.empty, Vector.empty, 0, withdrawals = accounts)
      val (info, txId, expectedId) = txInfo(body, protocol, language)
      val at = if language == PlutusLanguage.V1 then 5 else 6
      val obtained = info match
        case PlutusData.Constr(_, fields) => fields.lift(at).getOrElse(fail("missing withdrawals"))
        case other                        => fail(s"not TxInfo: $other")
      val expected = language match
        case PlutusLanguage.V4 => fail("no PlutusV4 context before Dijkstra")
        case PlutusLanguage.V1 =>
          PlutusData.List(translated.map((credential, amount) => constr(0, credential, amount)))
        case PlutusLanguage.V2 => PlutusData.Map(translated)
        case PlutusLanguage.V3 =>
          PlutusData.Map(
            Vector(
              scriptData -> I(12),
              keyData -> I(11),
              scriptData -> I(22),
              keyData -> I(21)
            )
          )
      assertEquals(obtained, expected)
      assertEquals(txId, expectedId)
    }
  }

  // A key hash on each side of the script hash, so that the kind, not the hash, decides.
  private val lowKeyHash = Bytes.fromHex("00" * 28).fold(e => fail(e.message), identity)
  private val highKeyHash = Bytes.fromHex("ff" * 28).fold(e => fail(e.message), identity)
  private val lowKey = Credential.Key(lowKeyHash)
  private val highKey = Credential.Key(highKeyHash)
  private val lowKeyData = constr(0, B(lowKeyHash))
  private val highKeyData = constr(0, B(highKeyHash))

  private def field(info: PlutusData, at: Int): PlutusData = info match
    case PlutusData.Constr(_, fields) => fields.lift(at).getOrElse(fail(s"no field $at"))
    case other                        => fail(s"not TxInfo: $other")

  test("credentials order as the ledger's derived Ord: a script before a key, then the hash") {
    val unsigned = Credential.Key(Bytes.fromHex("80" * 28).fold(e => fail(e.message), identity))
    val below = Credential.Key(Bytes.fromHex("7f" * 28).fold(e => fail(e.message), identity))
    assertEquals(
      Vector(highKey, unsigned, lowKey, script, below).sorted,
      Vector(script, lowKey, below, unsigned, highKey)
    )
  }

  test("a rewarding redeemer indexes the withdrawals with the script before both keys") {
    val tScript: TypedCredential[Staking] =
      TypedCredential.ScriptHashObj[Staking](ScriptHash.fromBytes(scriptHash).toOption.get)
    val tLow: TypedCredential[Staking] =
      TypedCredential.KeyHashObj[Staking](KeyHash.fromBytes[Staking](lowKeyHash).toOption.get)
    val tHigh: TypedCredential[Staking] =
      TypedCredential.KeyHashObj[Staking](KeyHash.fromBytes[Staking](highKeyHash).toOption.get)
    val withdrawals = Withdrawals(
      scala.collection.immutable.SortedMap(
        AccountAddress(Network.Testnet, AccountId(tHigh)) -> Coin(6),
        AccountAddress(Network.Testnet, AccountId(tScript)) -> Coin(123456),
        AccountAddress(Network.Testnet, AccountId(tLow)) -> Coin(5)
      )(using AccountAddress.ordering)
    )
    assertEquals(
      withdrawals.unWithdrawals.keys.toVector.map(_.id.credential),
      Vector(tScript, tLow, tHigh)
    )
  }

  Vector(PlutusLanguage.V1, PlutusLanguage.V2, PlutusLanguage.V3).foreach { language =>
    test(s"$language: keys on each side of a script hash order by the credential's kind") {
      val mixed = Map(
        RewardAccount(0, highKey) -> BigInt(6),
        RewardAccount(0, script) -> BigInt(123456),
        RewardAccount(0, lowKey) -> BigInt(5)
      )
      val body = TestLedger.body("mixed kinds", Vector.empty, Vector.empty, 0, withdrawals = mixed)
      val (info, _, _) = txInfo(body, 10, language)
      val plutusOrder =
        Vector(lowKeyData -> I(5), highKeyData -> I(6), scriptData -> I(123456))
      val expected = language match
        case PlutusLanguage.V4 => fail("no PlutusV4 context before Dijkstra")
        case PlutusLanguage.V1 =>
          PlutusData.List(plutusOrder.map((c, amount) => constr(0, constr(0, c), amount)))
        case PlutusLanguage.V2 =>
          PlutusData.Map(plutusOrder.map((c, amount) => (constr(0, c): PlutusData) -> amount))
        case PlutusLanguage.V3 =>
          PlutusData.Map(Vector(scriptData -> I(123456), lowKeyData -> I(5), highKeyData -> I(6)))
      assertEquals(field(info, if language == PlutusLanguage.V1 then 5 else 6), expected)
    }
  }

  test("V3: treasury withdrawals of a proposal are in the order of their accounts, network first") {
    val withdrawals = Vector(
      RewardAccount(1, script) -> BigInt(7),
      RewardAccount(0, lowKey) -> BigInt(8),
      RewardAccount(0, script) -> BigInt(9),
      RewardAccount(1, highKey) -> BigInt(10)
    )
    val proposal = Proposal(
      BigInt(100000000000L),
      RewardAccount(0, key),
      GovAction.TreasuryWithdrawals(withdrawals, Some(scriptHash))
    )
    val body =
      TestLedger.body("treasury", Vector.empty, Vector.empty, 0, proposals = Vector(proposal))
    val (info, _, _) = txInfo(body, 10, PlutusLanguage.V3)
    val entries = field(info, 13) match
      case PlutusData.List(Vector(PlutusData.Constr(_, Vector(_, _, action)))) =>
        action match
          case PlutusData.Constr(tag, Vector(map, _)) if tag == 2 => map
          case other => fail(s"not TreasuryWithdrawals: $other")
      case other => fail(s"not one proposal procedure: $other")
    assertEquals(
      entries,
      PlutusData.Map(
        Vector(scriptData -> I(9), lowKeyData -> I(8), scriptData -> I(7), highKeyData -> I(10))
      )
    )
  }
