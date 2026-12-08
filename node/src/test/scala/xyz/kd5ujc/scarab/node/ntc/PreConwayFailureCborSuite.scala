// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node.ntc

import cats.Order
import cats.data.{NonEmptyChain, NonEmptyList, NonEmptyMap, NonEmptySet}
import munit.FunSuite
import scala.collection.immutable.SortedMap
import xyz.kd5ujc.scarab.codec.{Bytes, Cbor, Value as CborValue}
import xyz.kd5ujc.scarab.ledger.{
  Address,
  Credential as FlatCredential,
  PlutusFailure,
  RewardAccount,
  TranslationError,
  TxIn,
  Unsigned,
  VotingPeriod
}
import xyz.kd5ujc.scarab.ledger.TestLedger.out
import xyz.kd5ujc.scarab.ledger.Unsigned.Width.W32
import xyz.kd5ujc.scarab.ledger.era.{
  AlonzoContextError,
  AlonzoPlutusPurpose,
  AlonzoRecorded,
  AlonzoStAnnTx,
  AsItem,
  AsIx,
  CollectError,
  EraTx,
  EraTxCert,
  EraUTxO,
  IsPhase2Valid,
  MIRPot,
  Mismatch,
  PoolCert,
  ProtVer,
  Relation,
  ShelleyTxCertRep,
  StoredTxOut,
  TxLevel,
  UTxOs,
  ValidityInterval,
  Version
}
import xyz.kd5ujc.scarab.ledger.era.rules.*
import xyz.kd5ujc.scarab.ledger.rules.Convert
import xyz.kd5ujc.scarab.ledger.state.{
  AccountAddress,
  Allegra,
  Alonzo,
  Babbage,
  Coin,
  Credential,
  DeltaCoin,
  EpochNo,
  EraTag,
  Genesis,
  KeyHash,
  Mary,
  Network,
  ScriptHash,
  Shelley,
  StakePool,
  Staking
}
import xyz.kd5ujc.scarab.plutus.{EvalFailure, EvalRequest, ExUnits, PlutusLanguage, ScriptFailure}
import xyz.kd5ujc.scarab.protocol.Era
import xyz.kd5ujc.scarab.storage.haskell.state.NodeOrders.given
import xyz.kd5ujc.scarab.uplc.cek.{CekError, CekFailure}
import xyz.kd5ujc.scarab.uplc.ledger.EvaluationError

/** The predicate-failure CBOR of the eras before Conway (`LedgerFailureCbor`).
  *
  * These goldens are written out from the `EncCBOR` instances of the pinned cardano-ledger (the
  * tags and the nesting, cited on [[LedgerFailureCbor]]); each expected value is derived by hand
  * from the instance, field by field, in the comment above it. The ones that the reference node
  * itself answered (Shelley to Alonzo, eight refusals of the `e2e` load) are in
  * [[PreConwayFailureReferenceSuite]], byte for byte; the Plutus and witness refusals of Alonzo,
  * Babbage and Conway are in [[PlutusFailureReferenceSuite]].
  */
class PreConwayFailureCborSuite extends FunSuite:
  private def hex(h: String): Bytes = Bytes.fromHex(h).fold(e => fail(e.message), identity)
  private def right[E, A](what: String)(e: Either[E, A]): A =
    e.fold(x => fail(s"$what: $x"), identity)

  private val keyHash = hex("683acdaa374d6ef02de93bea119185477b17c8298d59967b06528a2d")
  private val h = keyHash.hex
  private val stakingKeyHash = right("staking")(KeyHash.fromBytes[Staking](keyHash))
  private val genesisKeyHash = right("genesis")(KeyHash.fromBytes[Genesis](keyHash))
  private val poolKeyHash = right("pool")(KeyHash.fromBytes[StakePool](keyHash))

  private def epoch(n: BigInt): EpochNo = right(s"epoch $n")(EpochNo.fromBigInt(n))
  private def protVer(major: Int, minor: Long): ProtVer =
    ProtVer(
      Version.mkVersion(major).getOrElse(fail(s"version $major")),
      Unsigned.wrapping[W32](BigInt(minor))
    )
  private def u32(n: Long): Unsigned[W32] = Unsigned.wrapping[W32](BigInt(n))

  private given Order[Bytes] = Order.fromOrdering
  private given Order[TxIn] = Order.fromOrdering
  private given Order[Address] = Order.by(_.raw)
  private given Order[AccountAddress] = Order.by(Convert.rewardAccountBack)
  private given Ordering[AccountAddress] = summon[Order[AccountAddress]].toOrdering

  private val dummyIn = TxIn(Bytes(Vector.fill(32)(0.toByte)), 0)

  private def eraOut[E <: EraTag](o: xyz.kd5ujc.scarab.ledger.TxOut)(using
      StoredTxOut[E]
  ): xyz.kd5ujc.scarab.ledger.era.TxOut[E] =
    UTxOs
      .fromStored[E](Map(dummyIn -> o))
      .fold(e => fail(s"output: $e"), _.unUTxO.getOrElse(dummyIn, fail("no output")))

  private def reason[E <: EraTag](
      era: LedgerMempoolEra[E],
      failures: ShelleyLedgerPredFailure[E]*
  ): String =
    LedgerFailureCbor
      .applyTxError(era, NonEmptyChain.fromSeq(failures).getOrElse(fail("no failures")))
      .fold(error => fail(s"$error"), _.hex)

  private def unencodable[E <: EraTag](
      era: LedgerMempoolEra[E],
      failure: ShelleyLedgerPredFailure[E]
  ): LedgerFailureCbor.NoReferenceEncoding =
    LedgerFailureCbor
      .applyTxError(era, NonEmptyChain.one(failure)) match
      case Left(e: LedgerFailureCbor.NoReferenceEncoding) => e
      case other => fail(s"expected NoReferenceEncoding, got: $other")

  private def shelleyUtxow[E <: EraTag](f: ShelleyUtxowPredFailure[E])(using
      ev: UtxowPredFailure[E] =:= ShelleyUtxowPredFailure[E]
  ): ShelleyLedgerPredFailure[E] =
    ShelleyLedgerPredFailure.UtxowFailure[E](ev.flip(f))

  private def shelleyUtxo[E <: EraTag](f: UtxoPredFailure[E])(using
      ev: UtxowPredFailure[E] =:= ShelleyUtxowPredFailure[E]
  ): ShelleyLedgerPredFailure[E] =
    shelleyUtxow[E](ShelleyUtxowPredFailure.UtxoFailure[E](f))

  private def delegOf[E <: EraTag](f: ShelleyDelegPredFailure[E])(using
      d: DelegsPredFailure[E] =:= ShelleyDelegsPredFailure[E],
      dp: DelplPredFailure[E] =:= ShelleyDelplPredFailure[E],
      dg: DelegPredFailure[E] =:= ShelleyDelegPredFailure[E]
  ): ShelleyLedgerPredFailure[E] =
    ShelleyLedgerPredFailure.DelegsFailure[E](
      d.flip(
        ShelleyDelegsPredFailure.DelplFailure(
          dp.flip(ShelleyDelplPredFailure.DelegFailure(dg.flip(f)))
        )
      )
    )

  private def poolOf[E <: EraTag](f: ShelleyPoolPredFailure[E])(using
      d: DelegsPredFailure[E] =:= ShelleyDelegsPredFailure[E],
      dp: DelplPredFailure[E] =:= ShelleyDelplPredFailure[E],
      p: PoolPredFailure[E] =:= ShelleyPoolPredFailure[E]
  ): ShelleyLedgerPredFailure[E] =
    ShelleyLedgerPredFailure.DelegsFailure[E](
      d.flip(
        ShelleyDelegsPredFailure.DelplFailure(
          dp.flip(ShelleyDelplPredFailure.PoolFailure(p.flip(f)))
        )
      )
    )

  private def alonzoUtxow(f: AlonzoUtxowPredFailure[Alonzo]): ShelleyLedgerPredFailure[Alonzo] =
    ShelleyLedgerPredFailure.UtxowFailure[Alonzo](f)

  private def alonzoShelleyUtxow(
      f: ShelleyUtxowPredFailure[Alonzo]
  ): ShelleyLedgerPredFailure[Alonzo] =
    alonzoUtxow(AlonzoUtxowPredFailure.ShelleyInAlonzoUtxowPredFailure(f))

  private def alonzoUtxo(f: AlonzoUtxoPredFailure[Alonzo]): ShelleyLedgerPredFailure[Alonzo] =
    alonzoShelleyUtxow(ShelleyUtxowPredFailure.UtxoFailure(f))

  private def alonzoUtxos(f: AlonzoUtxosPredFailure[Alonzo]): ShelleyLedgerPredFailure[Alonzo] =
    alonzoUtxo(AlonzoUtxoPredFailure.UtxosFailure(f))

  private def babbageUtxow(f: BabbageUtxowPredFailure[Babbage]): ShelleyLedgerPredFailure[Babbage] =
    ShelleyLedgerPredFailure.UtxowFailure[Babbage](f)

  private def babbageAlonzoUtxow(
      f: AlonzoUtxowPredFailure[Babbage]
  ): ShelleyLedgerPredFailure[Babbage] =
    babbageUtxow(BabbageUtxowPredFailure.AlonzoInBabbageUtxowPredFailure(f))

  private def babbageShelleyUtxow(
      f: ShelleyUtxowPredFailure[Babbage]
  ): ShelleyLedgerPredFailure[Babbage] =
    babbageAlonzoUtxow(AlonzoUtxowPredFailure.ShelleyInAlonzoUtxowPredFailure(f))

  private def babbageUtxo(f: BabbageUtxoPredFailure[Babbage]): ShelleyLedgerPredFailure[Babbage] =
    babbageUtxow(BabbageUtxowPredFailure.UtxoFailure(f))

  private def babbageAlonzoUtxo(
      f: AlonzoUtxoPredFailure[Babbage]
  ): ShelleyLedgerPredFailure[Babbage] =
    babbageUtxo(BabbageUtxoPredFailure.AlonzoInBabbageUtxoPredFailure(f))

  private def babbageUtxos(f: AlonzoUtxosPredFailure[Babbage]): ShelleyLedgerPredFailure[Babbage] =
    babbageAlonzoUtxo(AlonzoUtxoPredFailure.UtxosFailure(f))

  // ---- Shelley

  test("Shelley: an expired transaction is UTXO tag 1 with [time to live, slot]") {
    // [[1, [0 UTXOW, [4 UtxoFailure, [1 ExpiredUTxO, [100, 120]]]]]]
    assertEquals(
      reason(
        LedgerMempoolEra.SShelley,
        shelleyUtxo[Shelley](ShelleyUtxoPredFailure.ExpiredUTxO(Mismatch(BigInt(100), BigInt(120))))
      ),
      "81" + "8201" + "81" + "8200" + "8204" + "8201" + "82" + "1864" + "1878"
    )
  }

  test("Shelley: the genesis signatures of a MIR certificate are a plain array of key hashes") {
    // sets are tag 258 from protocol version 9 only: [5 MIRInsufficientGenesisSigsUTXOW, [hash]]
    assertEquals(
      reason(
        LedgerMempoolEra.SShelley,
        shelleyUtxow[Shelley](ShelleyUtxowPredFailure.MIRInsufficientGenesisSigsUTXOW(Set(keyHash)))
      ),
      "81" + "8201" + "81" + "8200" + "8205" + "81" + "581c" + h
    )
  }

  test("Shelley: DELEG failures nest DELEGS (1), DELPL (1 for DELEG) and the rule's tag") {
    // [1 DelegsFailure, [1 DelplFailure, [1 DelegFailure, [0 StakeKeyAlreadyRegistered, cred]]]]
    assertEquals(
      reason(
        LedgerMempoolEra.SShelley,
        delegOf[Shelley](
          ShelleyDelegPredFailure.StakeKeyAlreadyRegisteredDELEG(
            Credential.KeyHashObj(stakingKeyHash)
          )
        )
      ),
      "81" + "8201" + "81" + "8201" + "8201" + "8201" + "8200" + "82" + "00" + "581c" + h
    )
    // a MIR transfer before protocol version 5 is a bare constructor: [11]
    assertEquals(
      reason(
        LedgerMempoolEra.SShelley,
        delegOf[Shelley](ShelleyDelegPredFailure.MIRTransferNotCurrentlyAllowed())
      ),
      "81" + "8201" + "81" + "8201" + "8201" + "8201" + "81" + "0b"
    )
    // [7 InsufficientForInstantaneousRewards, pot (reserves 0), [supplied 10, expected 5]]
    assertEquals(
      reason(
        LedgerMempoolEra.SShelley,
        delegOf[Shelley](
          ShelleyDelegPredFailure.InsufficientForInstantaneousRewardsDELEG(
            MIRPot.ReservesMIR,
            Mismatch(Coin(10), Coin(5))
          )
        )
      ),
      "81" + "8201" + "81" + "8201" + "8201" + "8201" + "83" + "07" + "00" + "82" + "0a" + "05"
    )
  }

  test("Shelley: POOL failures sit at DELPL tag 0, with the encoding Conway shares") {
    // [1 DelegsFailure, [1 DelplFailure, [0 PoolFailure, [0 StakePoolNotRegisteredOnKey, hash]]]]
    assertEquals(
      reason(
        LedgerMempoolEra.SShelley,
        poolOf[Shelley](ShelleyPoolPredFailure.StakePoolNotRegisteredOnKeyPOOL(poolKeyHash))
      ),
      "81" + "8201" + "81" + "8201" + "8201" + "8200" + "8200" + "581c" + h
    )
  }

  test("Shelley: the update proposals are UTXO tag 7; the wrong epoch carries its period") {
    // [7 UpdateFailure, [1 PPUpdateWrongEpoch, current 5, proposed 7, 1 VoteForNextEpoch]]
    assertEquals(
      reason(
        LedgerMempoolEra.SShelley,
        shelleyUtxo[Shelley](
          ShelleyUtxoPredFailure.UpdateFailure(
            ShelleyPpupPredFailure.PPUpdateWrongEpoch(
              epoch(5),
              epoch(7),
              VotingPeriod.VoteForNextEpoch
            )
          )
        )
      ),
      "81" + "8201" + "81" + "8200" + "8204" + "8207" + "84" + "01" + "05" + "07" + "01"
    )
    // [2 PVCannotFollowPPUP, [major, minor]]
    assertEquals(
      reason(
        LedgerMempoolEra.SShelley,
        shelleyUtxo[Shelley](
          ShelleyUtxoPredFailure.UpdateFailure(
            ShelleyPpupPredFailure.PVCannotFollowPPUP(protVer(3, 1))
          )
        )
      ),
      "81" + "8201" + "81" + "8200" + "8204" + "8207" + "8202" + "82" + "03" + "01"
    )
    // [0 NonGenesisUpdatePPUP, [proposers, genesis keys]]
    assertEquals(
      reason(
        LedgerMempoolEra.SShelley,
        shelleyUtxo[Shelley](
          ShelleyUtxoPredFailure.UpdateFailure(
            ShelleyPpupPredFailure.NonGenesisUpdatePPUP(Mismatch(Set(genesisKeyHash), Set.empty))
          )
        )
      ),
      "81" + "8201" + "81" + "8200" + "8204" + "8207" + "8200" + "82" + "81" + "581c" + h + "80"
    )
  }

  test("Shelley: the withdrawals LEDGER checks are tags 2 and 3 of the LEDGER rule") {
    val account =
      right("account")(Convert.accountAddress(RewardAccount(0, FlatCredential.Key(keyHash))))
    // [2 ShelleyWithdrawalsMissingAccounts, {account: 5}]
    assertEquals(
      reason(
        LedgerMempoolEra.SShelley,
        ShelleyLedgerPredFailure.ShelleyWithdrawalsMissingAccounts[Shelley](Map(account -> Coin(5)))
      ),
      "81" + "8201" + "81" + "8202" + "a1" + "581de0" + h + "05"
    )
    // [3 ShelleyIncompleteWithdrawals, {account: [supplied 3, expected 7]}]
    assertEquals(
      reason(
        LedgerMempoolEra.SShelley,
        ShelleyLedgerPredFailure.ShelleyIncompleteWithdrawals[Shelley](
          NonEmptyMap.fromMapUnsafe(
            SortedMap(account -> Mismatch[Relation.RelEQ, Coin](Coin(3), Coin(7)))
          )
        )
      ),
      "81" + "8201" + "81" + "8203" + "a1" + "581de0" + h + "82" + "03" + "07"
    )
  }

  // ---- Allegra and Mary

  test("Allegra and Mary: the validity interval is UTXO tag 1, the size of a value tag 12") {
    // [1 OutsideValidityInterval, [[], [1]], 18204]
    val interval = ValidityInterval(None, Some(BigInt(1)))
    assertEquals(
      reason(
        LedgerMempoolEra.SAllegra,
        shelleyUtxo[Allegra](
          AllegraUtxoPredFailure.OutsideValidityIntervalUTxO(interval, BigInt(18204))
        )
      ),
      "81" + "8202" + "81" + "8200" + "8204" + "83" + "01" + "82" + "80" + "81" + "01" + "19471c"
    )
    assertEquals(
      reason(
        LedgerMempoolEra.SMary,
        shelleyUtxo[Mary](
          AllegraUtxoPredFailure.OutsideValidityIntervalUTxO(interval, BigInt(18204))
        )
      ),
      "81" + "8203" + "81" + "8200" + "8204" + "83" + "01" + "82" + "80" + "81" + "01" + "19471c"
    )
    // an output too big has no size in Allegra: [12 OutputTooBigUTxO, [output]]
    val address =
      Address
        .decode(Bytes(Vector(0x60.toByte) ++ keyHash.value))
        .fold(e => fail(e.message), identity)
    val maryOut = eraOut[Mary](out(address, 1))
    assertEquals(
      reason(
        LedgerMempoolEra.SMary,
        shelleyUtxo[Mary](AllegraUtxoPredFailure.OutputTooBigUTxO(NonEmptyList.one(maryOut)))
      ),
      "81" + "8203" + "81" + "8200" + "8204" + "820c" + "81" + "82" + "581d60" + h + "01"
    )
  }

  // ---- Alonzo

  test("Alonzo: the Shelley constructors sit at UTXOW tag 0, the failures of UTXO under tag 4") {
    // [0 ShelleyInAlonzo, [4 UtxoFailure, [4 FeeTooSmallUTxO, [supplied 1, expected 196]]]]
    assertEquals(
      reason(
        LedgerMempoolEra.SAlonzo,
        alonzoUtxo(AlonzoUtxoPredFailure.FeeTooSmallUTxO(Mismatch(Coin(1), Coin(196))))
      ),
      "81" + "8204" + "81" + "8200" + "8200" + "8204" + "8204" + "82" + "01" + "18c4"
    )
    // [0 ShelleyInAlonzo, [2 MissingScriptWitnessesUTXOW, [hash]]]
    assertEquals(
      reason(
        LedgerMempoolEra.SAlonzo,
        alonzoShelleyUtxow(
          ShelleyUtxowPredFailure.MissingScriptWitnessesUTXOW(NonEmptySet.one(keyHash))
        )
      ),
      "81" + "8204" + "81" + "8200" + "8200" + "8202" + "81" + "581c" + h
    )
  }

  test("Alonzo: the update proposals move under UTXOS (7), at tag 2") {
    // [7 UtxosFailure, [2 UpdateFailure, [1 PPUpdateWrongEpoch, 5, 7, 1]]]
    assertEquals(
      reason(
        LedgerMempoolEra.SAlonzo,
        alonzoUtxos(
          AlonzoUtxosPredFailure.UpdateFailure(
            ShelleyPpupPredFailure.PPUpdateWrongEpoch(
              epoch(5),
              epoch(7),
              VotingPeriod.VoteForNextEpoch
            )
          )
        )
      ),
      "81" + "8204" + "81" + "8200" + "8200" + "8204" + "8207" + "8202" + "84" + "01" + "05" +
        "07" + "01"
    )
  }

  test("Alonzo: the failures of the collateral and the script data") {
    // [13 InsufficientCollateral, balance (a DeltaCoin, signed), required]
    assertEquals(
      reason(
        LedgerMempoolEra.SAlonzo,
        alonzoUtxo(AlonzoUtxoPredFailure.InsufficientCollateral(DeltaCoin(-1), Coin(20)))
      ),
      "81" + "8204" + "81" + "8200" + "8200" + "8204" + "83" + "0d" + "20" + "14"
    )
    // [4 PPViewHashesDontMatch, [supplied none, expected 32-byte ScriptIntegrityHash]]
    // Alonzo/TxBody.hs:125 & Hashes.hs:122 (f649f975): ScriptIntegrityHash is Blake2b-256.
    val scriptDataHash = Bytes(Vector.fill(32)(0x55.toByte))
    assertEquals(
      reason(
        LedgerMempoolEra.SAlonzo,
        alonzoUtxow(
          AlonzoUtxowPredFailure.PPViewHashesDontMatch(Mismatch(None, Some(scriptDataHash)))
        )
      ),
      "81" + "8204" + "81" + "8200" + "8204" + "82" + "80" + "81" + "5820" + scriptDataHash.hex
    )
    // [7 ExtraRedeemers, [[tag, index]]] at the UTXOW level
    assertEquals(
      reason(
        LedgerMempoolEra.SAlonzo,
        alonzoUtxow(
          AlonzoUtxowPredFailure.ExtraRedeemers(
            NonEmptyList.one(AlonzoPlutusPurpose.AlonzoMinting[AsIx, Alonzo](AsIx(u32(2))))
          )
        )
      ),
      "81" + "8204" + "81" + "8200" + "8207" + "81" + "82" + "01" + "02"
    )
  }

  test("Alonzo: a setup fault with no reference constructor has no encoding here") {
    val err = AlonzoContextError.TimeTranslationPastHorizon[Alonzo](TranslationError.NoEraHistory)
    assertEquals(
      unencodable(
        LedgerMempoolEra.SAlonzo,
        alonzoUtxos(
          AlonzoUtxosPredFailure.CollectErrors(NonEmptyList.one(CollectError.BadTranslation(err)))
        )
      ),
      LedgerFailureCbor.NoReferenceEncoding.AlonzoContext(err)
    )
  }

  // ---- Babbage

  test("Babbage: UTXO is UTXOW tag 2, Alonzo's constructors are held at 1 and 0") {
    val address =
      Address
        .decode(Bytes(Vector(0x60.toByte) ++ keyHash.value))
        .fold(e => fail(e.message), identity)
    val babbageOut = eraOut[Babbage](out(address, 1))
    // [2 UtxoFailure, [3 BabbageOutputTooSmallUTxO, [[output, minimum 831830]]]]
    assertEquals(
      reason(
        LedgerMempoolEra.SBabbage,
        babbageUtxo(
          BabbageUtxoPredFailure.BabbageOutputTooSmallUTxO(
            NonEmptyList.one(babbageOut -> Coin(831830))
          )
        )
      ),
      "81" + "8205" + "81" + "8200" + "8202" + "8203" + "81" + "82" + "82" + "581d60" + h +
        "01" + "1a000cb156"
    )
    // [2 UtxoFailure, [1 AlonzoInBabbage, [4 FeeTooSmallUTxO, [1, 196]]]]
    assertEquals(
      reason(
        LedgerMempoolEra.SBabbage,
        babbageAlonzoUtxo(AlonzoUtxoPredFailure.FeeTooSmallUTxO(Mismatch(Coin(1), Coin(196))))
      ),
      "81" + "8205" + "81" + "8200" + "8202" + "8201" + "8204" + "82" + "01" + "18c4"
    )
    // [1 AlonzoInBabbage, [0 ShelleyInAlonzo, [2 MissingScriptWitnessesUTXOW, [hash]]]]
    assertEquals(
      reason(
        LedgerMempoolEra.SBabbage,
        babbageShelleyUtxow(
          ShelleyUtxowPredFailure.MissingScriptWitnessesUTXOW(NonEmptySet.one(keyHash))
        )
      ),
      "81" + "8205" + "81" + "8200" + "8201" + "8200" + "8202" + "81" + "581c" + h
    )
    // [3 MalformedScriptWitnesses, [hash]]
    assertEquals(
      reason(
        LedgerMempoolEra.SBabbage,
        babbageUtxow(BabbageUtxowPredFailure.MalformedScriptWitnesses(NonEmptySet.one(keyHash)))
      ),
      "81" + "8205" + "81" + "8200" + "8203" + "81" + "581c" + h
    )
  }

  // ---- shared failures across every pre-Conway era

  test("the failures every pre-Conway era shares encode to well-formed CBOR in each") {
    val address =
      Address
        .decode(Bytes(Vector(0x60.toByte) ++ keyHash.value))
        .fold(e => fail(e.message), identity)
    val txIn = TxIn(Bytes(keyHash.value ++ keyHash.value.take(4)), 0)
    val scriptCred: Credential[Staking] =
      Credential.ScriptHashObj(right("script")(ScriptHash.fromBytes(keyHash)))

    def check[E <: EraTag](
        era: LedgerMempoolEra[E],
        protocolEra: Era,
        fs: Vector[ShelleyLedgerPredFailure[E]]
    ): Unit =
      fs.foreach { f =>
        val bytes = LedgerFailureCbor
          .applyTxError(era, NonEmptyChain.one(f))
          .fold(error => fail(s"$protocolEra $f: $error"), identity)
        val decoded = Cbor.decode(bytes).fold(e => fail(s"$protocolEra $f: $e"), identity)
        decoded.value match
          case CborValue.Arr(Vector(wrapper)) =>
            wrapper.value match
              case CborValue.Arr(Vector(index, _)) =>
                assertEquals(
                  index.value,
                  CborValue.UInt(BigInt(protocolEra.index)),
                  s"$protocolEra $f"
                )
              case other => fail(s"$protocolEra $f: $other")
          case other => fail(s"$protocolEra $f: $other")
      }

    def commonDelegPool[E <: EraTag](using
        d: DelegsPredFailure[E] =:= ShelleyDelegsPredFailure[E],
        dp: DelplPredFailure[E] =:= ShelleyDelplPredFailure[E],
        dg: DelegPredFailure[E] =:= ShelleyDelegPredFailure[E],
        p: PoolPredFailure[E] =:= ShelleyPoolPredFailure[E]
    ): Vector[ShelleyLedgerPredFailure[E]] = Vector(
      delegOf[E](ShelleyDelegPredFailure.StakeKeyNotRegisteredDELEG(scriptCred)),
      poolOf[E](ShelleyPoolPredFailure.StakePoolCostTooLowPOOL(Mismatch(Coin(1), Coin(2))))
    )

    check(
      LedgerMempoolEra.SShelley,
      Era.Shelley,
      Vector(
        shelleyUtxo[Shelley](ShelleyUtxoPredFailure.InputSetEmptyUTxO()),
        shelleyUtxo[Shelley](ShelleyUtxoPredFailure.MaxTxSizeUTxO(Mismatch(17000, 16384))),
        shelleyUtxo[Shelley](
          ShelleyUtxoPredFailure.WrongNetwork(Network.Testnet, NonEmptySet.one(address))
        ),
        shelleyUtxo[Shelley](ShelleyUtxoPredFailure.BadInputsUTxO(NonEmptySet.one(txIn))),
        shelleyUtxow[Shelley](
          ShelleyUtxowPredFailure.ExtraneousScriptWitnessesUTXOW(NonEmptySet.one(keyHash))
        ),
        shelleyUtxow[Shelley](ShelleyUtxowPredFailure.InvalidMetadata())
      ) ++ commonDelegPool[Shelley]
    )

    def allegraLike[E <: EraTag](era: LedgerMempoolEra[E], protocolEra: Era)(using
        u: UtxoPredFailure[E] =:= AllegraUtxoPredFailure[E],
        w: UtxowPredFailure[E] =:= ShelleyUtxowPredFailure[E],
        d: DelegsPredFailure[E] =:= ShelleyDelegsPredFailure[E],
        dp: DelplPredFailure[E] =:= ShelleyDelplPredFailure[E],
        dg: DelegPredFailure[E] =:= ShelleyDelegPredFailure[E],
        p: PoolPredFailure[E] =:= ShelleyPoolPredFailure[E]
    ): Unit =
      check(
        era,
        protocolEra,
        Vector(
          shelleyUtxo[E](u.flip(AllegraUtxoPredFailure.InputSetEmptyUTxO())),
          shelleyUtxo[E](u.flip(AllegraUtxoPredFailure.MaxTxSizeUTxO(Mismatch(17000, 16384)))),
          shelleyUtxo[E](
            u.flip(AllegraUtxoPredFailure.WrongNetwork(Network.Testnet, NonEmptySet.one(address)))
          ),
          shelleyUtxo[E](u.flip(AllegraUtxoPredFailure.BadInputsUTxO(NonEmptySet.one(txIn)))),
          shelleyUtxow[E](
            ShelleyUtxowPredFailure.ExtraneousScriptWitnessesUTXOW(NonEmptySet.one(keyHash))
          ),
          shelleyUtxow[E](ShelleyUtxowPredFailure.InvalidMetadata())
        ) ++ commonDelegPool[E]
      )

    allegraLike(LedgerMempoolEra.SAllegra, Era.Allegra)
    allegraLike(LedgerMempoolEra.SMary, Era.Mary)

    check(
      LedgerMempoolEra.SAlonzo,
      Era.Alonzo,
      Vector(
        alonzoUtxo(AlonzoUtxoPredFailure.InputSetEmptyUTxO()),
        alonzoUtxo(AlonzoUtxoPredFailure.MaxTxSizeUTxO(Mismatch(17000, 16384))),
        alonzoUtxo(AlonzoUtxoPredFailure.WrongNetwork(Network.Testnet, NonEmptySet.one(address))),
        alonzoUtxo(AlonzoUtxoPredFailure.BadInputsUTxO(NonEmptySet.one(txIn))),
        alonzoShelleyUtxow(
          ShelleyUtxowPredFailure.ExtraneousScriptWitnessesUTXOW(NonEmptySet.one(keyHash))
        ),
        alonzoShelleyUtxow(ShelleyUtxowPredFailure.InvalidMetadata())
      ) ++ commonDelegPool[Alonzo]
    )

    check(
      LedgerMempoolEra.SBabbage,
      Era.Babbage,
      Vector(
        babbageAlonzoUtxo(AlonzoUtxoPredFailure.InputSetEmptyUTxO()),
        babbageAlonzoUtxo(AlonzoUtxoPredFailure.MaxTxSizeUTxO(Mismatch(17000, 16384))),
        babbageAlonzoUtxo(
          AlonzoUtxoPredFailure.WrongNetwork(Network.Testnet, NonEmptySet.one(address))
        ),
        babbageAlonzoUtxo(AlonzoUtxoPredFailure.BadInputsUTxO(NonEmptySet.one(txIn))),
        babbageShelleyUtxow(
          ShelleyUtxowPredFailure.ExtraneousScriptWitnessesUTXOW(NonEmptySet.one(keyHash))
        ),
        babbageShelleyUtxow(ShelleyUtxowPredFailure.InvalidMetadata())
      ) ++ commonDelegPool[Babbage]
    )
  }

  // ---- Collect errors and missing redeemers with certifying purposes (Alonzo, Babbage)

  private val scriptHash = hex("cc" * 28)
  private val s = scriptHash.hex
  private val pool = hex("dd" * 28)
  private val scriptCred: Credential[Staking] =
    Credential.ScriptHashObj(right("script")(ScriptHash.fromBytes(scriptHash)))
  private val alonzoUnreg = EraTxCert.alonzo.mkUnRegTxCert(scriptCred)
  private val babbageUnreg = EraTxCert.babbage.mkUnRegTxCert(scriptCred)
  private val script = "581c" + s
  // a script credential as the reference writes it: [1, hash]
  private val scriptCredential = "8201" + script
  // the certificate [1 UnRegCert, credential] and the purpose [2 Certifying, certificate]
  private val unregisteredCert = "8201" + scriptCredential
  private val certifyingPurpose = "8202" + unregisteredCert
  // a missing redeemer entry: [purpose, script hash]
  private val missingEntry = "82" + certifyingPurpose + script

  test("Alonzo: a missing redeemer of a script-required unregistration carries the certificate") {
    // [4 era, [[0 LEDGER UTXOW, [1 MissingRedeemers, [[purpose, script]]]]]] in the failure list
    val purpose = AlonzoPlutusPurpose.AlonzoCertifying[AsItem, Alonzo](AsItem(alonzoUnreg))
    assertEquals(
      reason(
        LedgerMempoolEra.SAlonzo,
        alonzoUtxow(
          AlonzoUtxowPredFailure.MissingRedeemers(NonEmptyList.one(purpose -> scriptHash))
        )
      ),
      "81" + "8204" + "81" + "8200" + "8201" + "81" + missingEntry
    )
  }

  test("Babbage: the missing redeemer is Alonzo's, held at UTXOW tag 1") {
    // [5 era, [[0 LEDGER UTXOW, [1 Babbage: Alonzo's, [1 MissingRedeemers, [[purpose, script]]]]]]]
    val purpose = AlonzoPlutusPurpose.AlonzoCertifying[AsItem, Babbage](AsItem(babbageUnreg))
    assertEquals(
      reason(
        LedgerMempoolEra.SBabbage,
        babbageAlonzoUtxow(
          AlonzoUtxowPredFailure.MissingRedeemers(NonEmptyList.one(purpose -> scriptHash))
        )
      ),
      "81" + "8205" + "81" + "8200" + "8201" + "8201" + "81" + missingEntry
    )
  }

  test("Alonzo: a delegation by a script credential is [2, credential, pool]") {
    val delegation =
      EraTxCert.alonzo.mkDelegStakeTxCert(
        scriptCred,
        right("pool")(KeyHash.fromBytes[StakePool](pool))
      )
    val purpose = AlonzoPlutusPurpose.AlonzoCertifying[AsItem, Alonzo](AsItem(delegation))
    // the purpose [2, [2 DelegCert (a 3-element list), credential, pool]]
    val expectedPurpose = "8202" + "83" + "02" + scriptCredential + "581c" + pool.hex
    assertEquals(
      reason(
        LedgerMempoolEra.SAlonzo,
        alonzoUtxow(
          AlonzoUtxowPredFailure.MissingRedeemers(NonEmptyList.one(purpose -> scriptHash))
        )
      ),
      "81" + "8204" + "81" + "8200" + "8201" + "81" + "82" + expectedPurpose + script
    )
  }

  test("Alonzo: a certificate no script can name in a purpose has no encoding") {
    // a pool certificate needs no script witness (`LedgerFailureCbor.certOf`,
    // `Shelley/TxCert.hs:577-586`, cardano-ledger f649f975)
    val retire = EraTxCert.alonzo.mkRetirePoolTxCert(poolKeyHash, epoch(10))
    val purpose = AlonzoPlutusPurpose.AlonzoCertifying[AsItem, Alonzo](AsItem(retire))
    assertEquals(
      unencodable(
        LedgerMempoolEra.SAlonzo,
        alonzoUtxow(
          AlonzoUtxowPredFailure.MissingRedeemers(NonEmptyList.one(purpose -> scriptHash))
        )
      ),
      LedgerFailureCbor.NoReferenceEncoding.Certificate(
        ShelleyTxCertRep.ShelleyTxCertPool(PoolCert.RetirePool(poolKeyHash, epoch(10)))
      )
    )
    // a key-credential unregistration is excluded at purpose selection
    // (`getScriptWitnessShelleyTxCert`, `Shelley/TxCert.hs:580`, cardano-ledger f649f975),
    // while `LedgerFailureCbor.certOf` encodes any `ShelleyDelegCert` constructed manually
    // (`encodeShelleyDelegCert`, `:428-435`)
    val keyUnreg = EraTxCert.alonzo.mkUnRegTxCert(Credential.KeyHashObj[Staking](stakingKeyHash))
    assertEquals(EraTxCert.alonzo.getScriptWitnessTxCert(keyUnreg), None)
    val manualPurpose = AlonzoPlutusPurpose.AlonzoCertifying[AsItem, Alonzo](AsItem(keyUnreg))
    assertEquals(
      reason(
        LedgerMempoolEra.SAlonzo,
        alonzoUtxow(
          AlonzoUtxowPredFailure.MissingRedeemers(NonEmptyList.one(manualPurpose -> scriptHash))
        )
      ),
      "81" + "8204" + "81" + "8200" + "8201" + "81" + "82" +
        ("8202" + "8201" + "8200" + "581c" + h) + script
    )
  }

  test("Alonzo: NoRedeemer names the certifying purpose: UTXOS 1 under UTXO 7, under UTXOW 4") {
    // [0 LEDGER UTXOW, [0 Shelley UTXOW, [4 UTXO, [7 UTXOS, [1, [[0 NoRedeemer, purpose]]]]]]]
    val utxo = "8207" + "8201" + "81" + "8200" + certifyingPurpose
    val purpose = AlonzoPlutusPurpose.AlonzoCertifying[AsItem, Alonzo](AsItem(alonzoUnreg))
    assertEquals(
      reason(
        LedgerMempoolEra.SAlonzo,
        alonzoUtxos(
          AlonzoUtxosPredFailure.CollectErrors(NonEmptyList.one(CollectError.NoRedeemer(purpose)))
        )
      ),
      "81" + "8204" + "81" + "8200" + "8200" + "8204" + utxo
    )
  }

  test("Alonzo: NoWitness is tag 1 with the script hash; NoCostModel is tag 2 with the language") {
    assertEquals(
      reason(
        LedgerMempoolEra.SAlonzo,
        alonzoUtxos(
          AlonzoUtxosPredFailure.CollectErrors(NonEmptyList.one(CollectError.NoWitness(scriptHash)))
        )
      ),
      "81" + "8204" + "81" + "8200" + "8200" + "8204" + "8207" + "8201" + "81" + "8201" + script
    )
    // NoCostModel: [2, language], the language as its enum index (PlutusV1 = 0, encodeEnum)
    assertEquals(
      reason(
        LedgerMempoolEra.SAlonzo,
        alonzoUtxos(
          AlonzoUtxosPredFailure.CollectErrors(
            NonEmptyList.one(CollectError.NoCostModel(PlutusLanguage.V1))
          )
        )
      ),
      "81" + "8204" + "81" + "8200" + "8200" + "8204" + "8207" + "8201" + "81" + "8202" + "00"
    )
  }

  test("Alonzo: a translation that misses an input is ContextError 1 under BadTranslation 3") {
    val input = TxIn(Bytes(keyHash.value ++ keyHash.value.take(4)), 0)
    // TxIn is the list [transaction id, index]: 82, 5820 id, 00
    val txIn = "82" + "5820" + input.id.hex + "00"
    // Expected encoding: [3 BadTranslation, [1 TranslationLogicMissingInput, txIn]]
    assertEquals(
      reason(
        LedgerMempoolEra.SAlonzo,
        alonzoUtxos(
          AlonzoUtxosPredFailure.CollectErrors(
            NonEmptyList.one(
              CollectError.BadTranslation(AlonzoContextError.TranslationLogicMissingInput(input))
            )
          )
        )
      ),
      "81" + "8204" + "81" + "8200" + "8200" + "8204" + "8207" + "8201" + "81" + "8203" + "8201" + txIn
    )
  }

  test("Babbage: the collect errors are UTXO 1 (Alonzo's) under UTXO 7 (UTXOS)") {
    // [5 era, [[0 LEDGER UTXOW, [2 Babbage UTXO, [1 Alonzo's, [7 UTXOS, [1, [[0, purpose]]]]]]]]]
    val utxo = "8202" + "8201" + "8207" + "8201" + "81" + "8200" + certifyingPurpose
    val purpose = AlonzoPlutusPurpose.AlonzoCertifying[AsItem, Babbage](AsItem(babbageUnreg))
    assertEquals(
      reason(
        LedgerMempoolEra.SBabbage,
        babbageUtxos(
          AlonzoUtxosPredFailure.CollectErrors(NonEmptyList.one(CollectError.NoRedeemer(purpose)))
        )
      ),
      "81" + "8205" + "81" + "8200" + utxo
    )
  }

  // ---- Plutus failures at the wire boundary (Alonzo, Babbage)

  test("typed script failures render only at the wire boundary, the evaluator's cause kept") {
    val evaluation =
      EvalFailure.Script(ScriptFailure.Uplc(EvaluationError.InvalidReturnValue, Vector("trace")))
    val j = AlonzoRecorded.v1Judged(AlonzoRecorded.caseNamed("alonzo-pv6-v1-plain"))
    val pp = AlonzoRecorded.paramsOf(j)
    val stAnnTx = AlonzoStAnnTx.mkAlonzoStAnnTx[Alonzo](
      j.clock.posix,
      pp,
      AlonzoRecorded.eraUtxo(j),
      Map.empty,
      j.typed
    )
    val pwc = right("scripts")(
      EraUTxO.alonzo.plutusScriptsWithContextStAnnTx[TxLevel.Top](stAnnTx)(using
        EraTx.alonzo.bodyOf.top
      )
    ).head
    val desc = TagMismatchDescription.FailedUnexpectedly(
      NonEmptyList.one(FailureDescription.PlutusFailure(evaluation, pwc))
    )
    // Independent reconstruction bytes from the pinned Haskell context-matrix oracle for
    // `original-alonzo-pv6-v1-plain` (not computed through `PlutusFailureCbor.reconstruction`).
    val matrix = io.circe.parser
      .parse(
        java.nio.file.Files.readString(
          java.nio.file.Path.of("fixtures/reference/context-matrix/matrix.json")
        )
      )
      .fold(e => fail(e.message), identity)
      .asArray
      .getOrElse(fail("not an array"))
    val oracleRow = matrix
      .find(_.hcursor.get[String]("name").contains("original-alonzo-pv6-v1-plain"))
      .getOrElse(fail("missing original-alonzo-pv6-v1-plain in context matrix"))
    val oracleContext = hex(
      oracleRow.hcursor
        .downField("oracle")
        .downField("scripts")
        .downArray
        .get[String]("contextCbor")
        .fold(e => fail(e.message), identity)
    )
    assertEquals(oracleContext.size, 896)
    val expectedBase64 = Bytes.fromArray(java.util.Base64.getEncoder.encode(oracleContext.toArray))
    assertEquals(expectedBase64.size, 1196)
    // Alonzo/Rules/Utxos.hs:259-309 (f649f975): PlutusFailure keeps constructor tag 1,
    // its rendered text ("InvalidReturnValue; trace: trace") and Base64 reconstruction bytes
    // (1,196 bytes -> major type 2, 2-byte length 0x04ac: literal header 5904ac).
    val utxos =
      "8300f582018183017820496e76616c696452657475726e56616c75653b2074726163653a207472616365" +
        "5904ac" + expectedBase64.hex
    assertEquals(
      reason(
        LedgerMempoolEra.SAlonzo,
        alonzoUtxos(AlonzoUtxosPredFailure.ValidationTagMismatch(IsPhase2Valid.Phase2Valid, desc))
      ),
      "81" + "8204" + "81" + "8200" + "8200" + "8204" + "8207" + utxos
    )
    assertEquals(
      reason(
        LedgerMempoolEra.SBabbage,
        babbageUtxos(AlonzoUtxosPredFailure.ValidationTagMismatch(IsPhase2Valid.Phase2Valid, desc))
      ),
      "81" + "8205" + "81" + "8200" + "8202" + "8201" + "8207" + utxos
    )
    evaluation match
      case EvalFailure.Script(ScriptFailure.Uplc(original, logs)) =>
        assertEquals(original, EvaluationError.InvalidReturnValue)
        assertEquals(logs, Vector("trace"))
      case other => fail(s"changed evaluator cause: $other")
  }

  test(
    "malformed contexts retain their typed defect and original evaluator cause in the shared presenter"
  ) {
    val original = EvaluationError.Cek(CekFailure(CekError.ErrorTerm, None))
    val request = EvalRequest(
      PlutusLanguage.V1,
      10,
      hex("0102"),
      Vector.empty,
      Vector.empty,
      ExUnits.zero
    )
    val failure = PlutusFailure(
      EvalFailure.Script(ScriptFailure.Uplc(original, Vector("trace"))),
      hex("0304"),
      Some(request)
    )
    // Both `LedgerFailureCbor` (Alonzo, Babbage) and `ConwayFailureCbor` (Conway) delegate
    // `FailureDescription.PlutusFailure` rendering to `FailureCbor.described`.
    FailureCbor.described(failure) match
      case Left(RefusalPresentationError.InvalidPlutusContext(retained, cause)) =>
        assertEquals(cause, PlutusContextText.Error.Arguments(request.language, 0))
        assert(retained eq failure)
        retained.cause match
          case EvalFailure.Script(ScriptFailure.Uplc(error, logs)) =>
            assertEquals(error, original)
            assertEquals(logs, Vector("trace"))
          case other => fail(s"changed evaluator cause: $other")
      case other => fail(s"silently encoded malformed context: $other")
  }

  // A malformed context makes the explicit-error description observable: it is a presentation
  // defect only on that path, and every other path keeps the provider's description.
  test("the evaluator's explicit error is described; its other errors are not") {
    def request(language: PlutusLanguage) =
      EvalRequest(
        language,
        10,
        hex("0102"),
        Vector.empty,
        Vector.empty,
        ExUnits.zero
      )
    def uplc(error: CekError, language: PlutusLanguage) =
      PlutusFailure(
        EvalFailure.Script(
          ScriptFailure.Uplc(EvaluationError.Cek(CekFailure(error, None)), Vector("trace"))
        ),
        hex("0304"),
        Some(request(language))
      )
    val v1 = PlutusLanguage.V1
    assertEquals(
      PlutusFailureCbor.description(uplc(CekError.ErrorTerm, v1)),
      Left(PlutusContextText.Error.Arguments(v1, 0))
    )
    assertEquals(
      PlutusFailureCbor.description(uplc(CekError.NonFunctionalApplication, v1)),
      Right(None)
    )
    val v4 = PlutusLanguage.V4
    assertEquals(
      PlutusContextText.arguments(request(v4)),
      Left(PlutusContextText.Error.Unported(v4))
    )
    assertEquals(PlutusFailureCbor.description(uplc(CekError.ErrorTerm, v4)), Right(None))
  }
