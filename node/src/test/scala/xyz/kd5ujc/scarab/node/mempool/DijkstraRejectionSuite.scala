// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node.mempool

import cats.data.{NonEmptyChain, NonEmptyList, NonEmptyMap, NonEmptySet, NonEmptyVector}
import munit.FunSuite
import scala.collection.immutable.SortedSet
import xyz.kd5ujc.scarab.ledger.EraDefaultReaders.*
import xyz.kd5ujc.scarab.codec.{Bytes, Cbor, Rational}
import xyz.kd5ujc.scarab.ledger.{
  Address,
  Anchor,
  Credential as FlatCredential,
  DataSite,
  DecoderVersion,
  Horizon,
  MempoolProblem,
  PoolRelayError,
  PreprodDeepTx,
  RewardAccount,
  TranslationError,
  TxIn,
  TxOutSource,
  Unsigned,
  Voter
}
import xyz.kd5ujc.scarab.ledger.era.{
  AlonzoContextError,
  AsItem,
  AsIx,
  BabbageContextError,
  CollectError,
  ConwayGovCert,
  Delegatee,
  Exclusive,
  ImpossibleContext,
  Inclusive,
  Mismatch,
  MultiAssetValue,
  OSet,
  PoolCert,
  ProposalProcedure,
  UnitInterval,
  ValidityInterval,
  VotingProcedures
}
import xyz.kd5ujc.scarab.ledger.era.conway.ConwayContextError
import xyz.kd5ujc.scarab.ledger.era.dijkstra.{
  AccountBalanceInterval,
  DijkstraContextError,
  DijkstraCorpus,
  DijkstraDelegCert,
  DijkstraPlutusPurpose,
  DijkstraTxCert,
  DijkstraTxOut
}
import xyz.kd5ujc.scarab.ledger.era.rules.*
import xyz.kd5ujc.scarab.ledger.state.{
  AccountAddress,
  AccountId,
  BlsKey,
  Coin,
  ColdCommittee,
  Credential,
  DRep,
  DRepRole,
  Dijkstra,
  EpochNo,
  Guard,
  HotCommittee,
  KeyHash,
  Network,
  PoolMetadata,
  PoolParamsBlsKey,
  ScriptHash,
  StakePool,
  StakePoolParams,
  Staking,
  VRFVerKeyHash
}
import xyz.kd5ujc.scarab.network.LocalTxSubmissionServer
import xyz.kd5ujc.scarab.node.ntc.{ContextErrorTags, DijkstraFailureCbor}
import xyz.kd5ujc.scarab.plutus.{PlutusData, PlutusLanguage}
import xyz.kd5ujc.scarab.protocol.{Era, ReferenceBuild, StateLayout}
import xyz.kd5ujc.scarab.storage.haskell.state.NodeOrders.given

/** A Dijkstra transaction its MEMPOOL refused is answered with `MsgRejectTx` and the reason, the
  * hard-fork combinator's `ApplyTxErr` of Dijkstra's `ApplyTxError` (#1597): the reasons below are
  * the three refusals of the Musashi stress run of 2026-12-01 the Leios relay answered, each in the
  * shape the reference's `Show` of the relay's answer gives, written by hand from the `EncCBOR`
  * instances at the pins (`[[7, [mempool failures]]]`, the era's index 7; MEMPOOL's `LedgerFailure`
  * `[1, _]`, `Dijkstra/Rules/Mempool.hs:118-122`, LEDGER's UTXOW `[1, _]`, `Ledger.hs:254-261`,
  * UTXOW's UTXO `[0, _]`, `Utxow.hs:392-414`, cardano-ledger 8261c3ff; the hard-fork wrapper,
  * `encodeEitherMismatch`, `HardFork/Combinator/Serialisation/Common.hs`, ouroboros-consensus
  * ee9649b0). The Leios build's own bytes of such refusals are compared on a devnet by the
  * `leios-traffic --follow` scenario.
  */
class DijkstraRejectionSuite extends FunSuite:
  private def hex(s: String): Bytes = Bytes.fromHex(s).fold(e => fail(e.message), identity)

  private def utxo(f: DijkstraUtxoPredFailure[Dijkstra]): DijkstraMempoolPredFailure[Dijkstra] =
    utxow(DijkstraUtxowPredFailure.UtxoFailure[Dijkstra](f))

  private def utxow(f: DijkstraUtxowPredFailure[Dijkstra]): DijkstraMempoolPredFailure[Dijkstra] =
    DijkstraMempoolPredFailure.LedgerFailure[Dijkstra](
      DijkstraLedgerPredFailure.DijkstraUtxowFailure[Dijkstra](f)
    )

  private def answer(
      failures: DijkstraMempoolPredFailure[Dijkstra]*
  ): LocalTxSubmissionServer.Response = answerUnder(ReferenceBuild.Leios)(failures*)

  private def answerUnder(build: ReferenceBuild)(
      failures: DijkstraMempoolPredFailure[Dijkstra]*
  ): LocalTxSubmissionServer.Response =
    LocalSubmission.response(
      Refused(
        Rejection
          .DijkstraRefused(
            Bytes.empty,
            NonEmptyChain.fromSeq(failures).getOrElse(fail("none")),
            build
          ),
        Some(Era.Dijkstra)
      )
    )

  private val input =
    hex("3e43259d4be932b67496172eb0e4e58d9dea060e8229f5200a325a130d8e659e")

  private val script = hex("00" * 28)

  test("a fee too small is answered with the reason (tx 1e0054e6998e39b4)") {
    // [[7, [[1, [1, [0, [5, [1000, 165149]]]]]]]]
    assertEquals(
      answer(utxo(DijkstraUtxoPredFailure.FeeTooSmallUTxO(Mismatch(Coin(1000), Coin(165149))))),
      LocalTxSubmissionServer.Response.Rejected(
        hex("8182078182018201820082058219" + "03e8" + "1a0002851d")
      )
    )
  }

  test("a fee too small is answered with the reference's own bytes of it") {
    // the reason rc-2026w51's node 1 answered on the leios-traffic --follow devnet of 2026-12-21
    // (cardano-node 644be620), the follower's equal to it: [[7, [[1, [1, [0, [5, [1000, 164137]]]]]]]]
    assertEquals(
      answer(utxo(DijkstraUtxoPredFailure.FeeTooSmallUTxO(Mismatch(Coin(1000), Coin(164137))))),
      LocalTxSubmissionServer.Response.Rejected(
        hex("818207818201820182008205821903e81a00028129")
      )
    )
  }

  test("a value not conserved writes a total past 2^64 - 1 as a bignum, not the stored word") {
    // [[7, [[1, [1, [0, [6, [supplied, expected]]]]]]]], `ValueNotConservedUTxO`'s 6 (`Utxo.hs:510-542`),
    // each side `EncCBOR MaryValue` (`Mary/Value.hs:369-377`), its coin `encodeInteger`
    // (`Coin.hs:93-106`), cardano-ledger 8261c3ff: 2^64 is tag 2 around its nine bytes
    val big = BigInt(2).pow(64)
    val policy = hex("01" * 28)
    def value(coin: BigInt, assets: Map[Bytes, Map[Bytes, BigInt]]): MultiAssetValue =
      MultiAssetValue.of(xyz.kd5ujc.scarab.ledger.Value(coin, assets))
    assertEquals(
      answer(
        utxo(
          DijkstraUtxoPredFailure.ValueNotConservedUTxO(
            Mismatch(value(big, Map.empty), value(5, Map(policy -> Map(Bytes.empty -> BigInt(1)))))
          )
        )
      ),
      LocalTxSubmissionServer.Response.Rejected(
        hex(
          "818207818201820182008206" + "82" + "c249" + "01" + "00" * 8 +
            "82" + "05" + "a1" + "581c" + policy.hex + "a1" + "40" + "01"
        )
      )
    )
  }

  test("an input not in the UTxO is answered with the reason (tx 605fa3656dff9a8a)") {
    // [[7, [[1, [1, [0, [1, 258([[id, 10]])]]]]]]]
    assertEquals(
      answer(utxo(DijkstraUtxoPredFailure.BadInputsUTxO(NonEmptySet.one(TxIn(input, 10))))),
      LocalTxSubmissionServer.Response.Rejected(
        hex("818207818201820182008201" + "d90102" + "81" + "825820" + input.hex + "0a")
      )
    )
  }

  test("an extraneous script witness is answered with the reason (tx a770b5bbbe8409b7)") {
    // [[7, [[1, [1, [9, 258([hash])]]]]]]
    assertEquals(
      answer(
        utxow(DijkstraUtxowPredFailure.ExtraneousScriptWitnessesUTXOW(NonEmptySet.one(script)))
      ),
      LocalTxSubmissionServer.Response.Rejected(
        hex("81820781820182018209" + "d90102" + "81" + "581c" + script.hex)
      )
    )
  }

  test("MEMPOOL's own failures: all inputs spent is [3], a mempool failure its text [2, text]") {
    assertEquals(
      answer(DijkstraMempoolPredFailure.AllInputsAreSpent[Dijkstra]()),
      LocalTxSubmissionServer.Response.Rejected(hex("81820781" + "8103"))
    )
    val problem = MempoolProblem.AllInputsSpent
    val text = Bytes(problem.message.getBytes(java.nio.charset.StandardCharsets.UTF_8).toVector)
    val failure = DijkstraMempoolPredFailure.MempoolFailure[Dijkstra](problem)
    answer(failure) match
      case LocalTxSubmissionServer.Response.Rejected(reason) =>
        assertEquals(reason.take(7), hex("81820781" + "820278"))
        assertEquals(reason.drop(8), text)
      case other => fail(s"not a rejection: $other")
  }

  test("each failure of a refusal is written, in its order") {
    val fee = utxo(DijkstraUtxoPredFailure.FeeTooSmallUTxO(Mismatch(Coin(1), Coin(2))))
    assertEquals(
      answer(DijkstraMempoolPredFailure.AllInputsAreSpent[Dijkstra](), fee),
      LocalTxSubmissionServer.Response.Rejected(
        hex("81820782" + "8103" + "82018201820082058201" + "02")
      )
    )
  }

  private def subLedger(
      f: DijkstraSubLedgerPredFailure[Dijkstra]
  ): DijkstraMempoolPredFailure[Dijkstra] =
    DijkstraMempoolPredFailure.LedgerFailure[Dijkstra](
      DijkstraLedgerPredFailure.DijkstraSubLedgersFailure[Dijkstra](
        DijkstraSubLedgersPredFailure.SubLedgerFailure[Dijkstra](f)
      )
    )

  test("a sub-transaction's failure is LEDGER's 6 around SUBLEDGER's, SUBLEDGERS adding no tag") {
    // [[7, [[1, [6, [1, [0, [0, 258([[id, 10]])]]]]]]]]: SUBUTXOW 1, SUBUTXO 0, SubBadInputsUTxO 0
    assertEquals(
      answer(
        subLedger(
          DijkstraSubLedgerPredFailure.SubUtxowFailure[Dijkstra](
            DijkstraSubUtxowPredFailure.SubUtxoFailure[Dijkstra](
              DijkstraSubUtxoPredFailure.SubBadInputsUTxO(NonEmptySet.one(TxIn(input, 10)))
            )
          )
        )
      ),
      LocalTxSubmissionServer.Response.Rejected(
        hex("818207818201820682018200820" + "0" + "d90102" + "81" + "825820" + input.hex + "0a")
      )
    )
    // [[7, [[1, [6, [5, [1, 2]]]]]]]: the treasury's mismatch, `To mm`, under SUBLEDGER's tag 5
    assertEquals(
      answer(
        subLedger(
          DijkstraSubLedgerPredFailure.SubTreasuryValueMismatch[Dijkstra](
            Mismatch(Coin(1), Coin(2))
          )
        )
      ),
      LocalTxSubmissionServer.Response.Rejected(hex("81820781" + "8201820682058201" + "02"))
    )
    // [[7, [[1, [6, [1, [5, h]]]]]]]: SUBUTXOW's own numbering, SubMissingTxMetadata 5
    assertEquals(
      answer(
        subLedger(
          DijkstraSubLedgerPredFailure.SubUtxowFailure[Dijkstra](
            DijkstraSubUtxowPredFailure.SubMissingTxMetadata[Dijkstra](input)
          )
        )
      ),
      LocalTxSubmissionServer.Response.Rejected(
        hex("81820781" + "820182068201820558" + "20" + input.hex)
      )
    )
  }

  private def subEntities(
      f: SubEntitiesPredFailure[Dijkstra]
  ): DijkstraMempoolPredFailure[Dijkstra] =
    subLedger(DijkstraSubLedgerPredFailure.SubEntitiesFailure[Dijkstra](f))

  test("a SUBENTITIES failure is SUBLEDGER's 2 around ENTITIES' tag") {
    // [[7, [[1, [6, [2, [2, {}]]]]]]]: SUBENTITIES' withdrawal accounts missing, tag 2
    // (`SubEntities.hs:143-159`, cardano-ledger 8261c3ff)
    assertEquals(
      answer(subEntities(SubEntitiesPredFailure.SubWithdrawalAccountsMissing[Dijkstra](Map.empty))),
      LocalTxSubmissionServer.Response.Rejected(hex("818207818201820682028202a0"))
    )
  }

  test("an undrained withdrawal in the legacy mode is ENTITIES' 4, named as each build names it") {
    // `WithdrawalAmountsInexactInLegacyMode` before 12.0 and, there, the name and the tag of
    // `Dijkstra/Rules/Entities.hs:116,160`, cardano-ledger 89d02d31
    val held = NonEmptyMap.one(
      accountAddr,
      Mismatch[xyz.kd5ujc.scarab.ledger.era.Relation.RelEQ, Coin](Coin(1), Coin(2))
    )
    def refused(f: EntitiesPredFailure[Dijkstra], build: ReferenceBuild) =
      Rejection.DijkstraRefused(
        Bytes.empty,
        NonEmptyChain.one(
          DijkstraMempoolPredFailure.LedgerFailure[Dijkstra](
            DijkstraLedgerPredFailure.DijkstraEntitiesFailure[Dijkstra](f)
          )
        ),
        build
      )
    val before =
      refused(EntitiesPredFailure.WithdrawalAmountsInexactInLegacyMode(held), ReferenceBuild.Leios)
    val node12 = refused(
      EntitiesPredFailure.WithdrawalPositiveNonDrainingAmountsInLegacyMode(held),
      ReferenceBuild.Release12_0
    )
    assert(before.message.contains("WithdrawalAmountsInexactInLegacyMode"), before.message)
    assert(
      node12.message.contains("WithdrawalPositiveNonDrainingAmountsInLegacyMode"),
      node12.message
    )
    val written =
      Vector(before, node12).map(r => LocalSubmission.response(Refused(r, Some(Era.Dijkstra))))
    assertEquals(written(0), written(1))
    written(0) match
      case LocalTxSubmissionServer.Response.Rejected(reason) =>
        assert(reason.hex.contains("8204a1581d"), reason.hex)
      case other => fail(s"$other")
  }

  test("a SUBCERTS failure adds no tag, SUBCERT's 1 around DELEG's") {
    // [[7, [[1, [6, [2, [0, [1, [1, 5]]]]]]]]]: SUBENTITIES' 0, SUBCERTS' newtype, SUBCERT's DELEG 1
    // (`SubCert.hs:95-107`, `SubCerts.hs:71-75`), DELEG's incorrect deposit 1 (`Deleg.hs:128-146`),
    // cardano-ledger 8261c3ff
    assertEquals(
      answer(
        subEntities(
          SubEntitiesPredFailure.SubCertsFailure[Dijkstra](
            DijkstraSubCertsPredFailure[Dijkstra](
              DijkstraSubCertPredFailure.SubDelegFailure[Dijkstra](
                DijkstraSubDelegPredFailure[Dijkstra](
                  ConwayDelegPredFailure.IncorrectDepositDELEG[Dijkstra](Coin(5))
                )
              )
            )
          )
        )
      ),
      LocalTxSubmissionServer.Response.Rejected(hex("8182078182018206820282008201820105"))
    )
  }

  // ---- Part 1: MissingRedeemers / SubMissingRedeemers (DijkstraPlutusPurpose & DijkstraTxCert)

  private val kh28 = hex("11" * 28)
  private val kh28b = hex("22" * 28)
  private val sh28 = hex("33" * 28)
  private val h32 = hex("44" * 32)
  private val h32b = hex("55" * 32)
  private val txIn0 = TxIn(input, 2)
  private val txIn0Hex = "825820" + input.hex + "02"
  private val stakingKeyHash =
    KeyHash.fromBytes[Staking](kh28).fold(e => fail(e.toString), identity)
  private val stakingCred: Credential[Staking] = Credential.KeyHashObj(stakingKeyHash)
  private val stakingCredHex = "8200581c" + kh28.hex
  private val poolKeyHash =
    KeyHash.fromBytes[StakePool](kh28b).fold(e => fail(e.toString), identity)
  private val drepKeyHash = KeyHash.fromBytes[DRepRole](kh28).fold(e => fail(e.toString), identity)
  private val drepCred: Credential[DRepRole] = Credential.KeyHashObj(drepKeyHash)
  private val coldCred: Credential[ColdCommittee] =
    Credential.KeyHashObj(
      KeyHash.fromBytes[ColdCommittee](kh28).fold(e => fail(e.toString), identity)
    )
  private val hotCred: Credential[HotCommittee] =
    Credential.KeyHashObj(
      KeyHash.fromBytes[HotCommittee](kh28b).fold(e => fail(e.toString), identity)
    )
  private val guardCred: Credential[Guard] =
    Credential.KeyHashObj(KeyHash.fromBytes[Guard](kh28).fold(e => fail(e.toString), identity))
  private val scriptHashObj = ScriptHash.fromBytes(sh28).fold(e => fail(e.toString), identity)
  private val vrfHash = VRFVerKeyHash.fromBytes(h32).fold(e => fail(e.toString), identity)
  private val accountAddr = AccountAddress(Network.Testnet, AccountId(stakingCred))
  private val rewardAccountFlat = RewardAccount(0, FlatCredential.Key(kh28))
  // testnet key reward account: header byte 0xe0 ++ 28-byte hash (29 bytes -> 581d...)
  private val rewardAccountHex = "581de0" + kh28.hex
  private val anchorVal = Anchor("https://example.org", h32)
  // ["https://example.org", h32] (19-byte text -> 73...)
  private val anchorHex = "827368747470733a2f2f6578616d706c652e6f72675820" + h32.hex
  // [100, rewardAccount, [6], anchor]
  private val sampleProposalHex = "841864" + rewardAccountHex + "8106" + anchorHex
  private val sampleProposals: OSet[ProposalProcedure[Dijkstra]] =
    DijkstraCorpus.eraProposals(hex("d9010281" + sampleProposalHex))
  private val sampleProposal: ProposalProcedure[Dijkstra] = sampleProposals.toVector.head
  private val sampleAddr =
    Address.decode(hex("60" + kh28.hex)).fold(e => fail(e.toString), identity)
  private val sampleAddrHex = "581d60" + kh28.hex
  // [sampleAddr, 1000000]
  private val sampleTxOutHex = "82" + sampleAddrHex + "1a000f4240"
  private val sampleTxOut = {
    val n = Cbor.decode(hex(sampleTxOutHex)).fold(e => fail(e.toString), identity)
    DijkstraTxOut.decode(n).fold(e => fail(e.toString), identity)
  }

  private def w32(n: Long): Unsigned[Unsigned.Width.W32] =
    Unsigned.wrapping[Unsigned.Width.W32](BigInt(n))

  private def subUtxow(f: DijkstraSubUtxowPredFailure[Dijkstra]) =
    subLedger(DijkstraSubLedgerPredFailure.SubUtxowFailure[Dijkstra](f))

  private def subUtxo(f: DijkstraSubUtxoPredFailure[Dijkstra]) =
    subUtxow(DijkstraSubUtxowPredFailure.SubUtxoFailure[Dijkstra](f))

  private def utxos(f: ConwayUtxosPredFailure[Dijkstra]) =
    utxo(DijkstraUtxoPredFailure.UtxosFailure[Dijkstra](f))

  private def basePoolParams(
      bls: PoolParamsBlsKey,
      relays: Bytes,
      metadata: Option[PoolMetadata] = None
  ): StakePoolParams =
    StakePoolParams(
      id = poolKeyHash,
      vrf = vrfHash,
      blsKey = bls,
      pledge = Coin(10),
      cost = Coin(20),
      margin = UnitInterval.boundRational(Rational(1, 2)).getOrElse(fail("margin")),
      accountAddress = accountAddr,
      owners = SortedSet(stakingKeyHash)(using cats.Order[KeyHash[Staking]].toOrdering),
      relays = relays,
      metadata = metadata
    )

  test(
    "MissingRedeemers sends MsgRejectTx for all seven DijkstraPlutusPurpose constructors (tags 0..6)"
  ) {
    val delegCert = DijkstraTxCert.DijkstraTxCertDeleg(
      DijkstraDelegCert.DijkstraRegCert(stakingCred, Coin(50))
    )
    val purposes: Vector[(String, DijkstraPlutusPurpose[AsItem], String)] = Vector(
      ("spending", DijkstraPlutusPurpose.DijkstraSpending(AsItem(txIn0)), "8200" + txIn0Hex),
      ("minting", DijkstraPlutusPurpose.DijkstraMinting(AsItem(sh28)), "8201581c" + sh28.hex),
      (
        "certifying",
        DijkstraPlutusPurpose.DijkstraCertifying(AsItem(delegCert)),
        "82028307" + stakingCredHex + "1832"
      ),
      (
        "withdrawing",
        DijkstraPlutusPurpose.DijkstraWithdrawing(AsItem(accountAddr)),
        "8203" + rewardAccountHex
      ),
      (
        "voting",
        DijkstraPlutusPurpose.DijkstraVoting(AsItem(Voter.Pool(kh28b))),
        "82048204581c" + kh28b.hex
      ),
      (
        "proposing",
        DijkstraPlutusPurpose.DijkstraProposing(AsItem(sampleProposal)),
        "8205" + sampleProposalHex
      ),
      (
        "guarding",
        DijkstraPlutusPurpose.DijkstraGuarding(AsItem(scriptHashObj)),
        "8206581c" + sh28.hex
      )
    )
    purposes.foreach { (label, p, pHex) =>
      // [[7, [[1, [1, [10, [[purpose, scriptHash]]]]]]]]
      assertEquals(
        answer(utxow(DijkstraUtxowPredFailure.MissingRedeemers(NonEmptyList.one(p -> script)))),
        LocalTxSubmissionServer.Response.Rejected(
          hex("8182078182018201820a8182" + pHex + "581c" + script.hex)
        ),
        label
      )
    }
  }

  test(
    "MissingRedeemers encodes every DijkstraTxCert variant including v12 10/11-field RegPool with BlsKey"
  ) {
    // Delegation certificates (`Dijkstra/TxCert.hs:98-137`, cardano-ledger 8261c3ff)
    val drepAbstain = DRep.DRepAlwaysAbstain
    val drepAbstainHex = "8102"
    val drepKey = DRep.DRepKeyHash(drepKeyHash)
    val drepKeyHex = "8200581c" + kh28.hex
    val certs: Vector[(String, DijkstraTxCert, String)] = Vector(
      (
        "RegCert (7)",
        DijkstraTxCert.DijkstraTxCertDeleg(
          DijkstraDelegCert.DijkstraRegCert(stakingCred, Coin(5))
        ),
        "8307" + stakingCredHex + "05"
      ),
      (
        "UnRegCert (8)",
        DijkstraTxCert.DijkstraTxCertDeleg(
          DijkstraDelegCert.DijkstraUnRegCert(stakingCred, Coin(6))
        ),
        "8308" + stakingCredHex + "06"
      ),
      (
        "DelegStake (2)",
        DijkstraTxCert.DijkstraTxCertDeleg(
          DijkstraDelegCert.DijkstraDelegCert(stakingCred, Delegatee.DelegStake(poolKeyHash))
        ),
        "8302" + stakingCredHex + "581c" + kh28b.hex
      ),
      (
        "DelegVote (9)",
        DijkstraTxCert.DijkstraTxCertDeleg(
          DijkstraDelegCert.DijkstraDelegCert(stakingCred, Delegatee.DelegVote(drepAbstain))
        ),
        "8309" + stakingCredHex + drepAbstainHex
      ),
      (
        "DelegStakeVote (10)",
        DijkstraTxCert.DijkstraTxCertDeleg(
          DijkstraDelegCert.DijkstraDelegCert(
            stakingCred,
            Delegatee.DelegStakeVote(poolKeyHash, drepKey)
          )
        ),
        "840a" + stakingCredHex + "581c" + kh28b.hex + drepKeyHex
      ),
      (
        "RegDelegStake (11)",
        DijkstraTxCert.DijkstraTxCertDeleg(
          DijkstraDelegCert.DijkstraRegDelegCert(
            stakingCred,
            Delegatee.DelegStake(poolKeyHash),
            Coin(7)
          )
        ),
        "840b" + stakingCredHex + "581c" + kh28b.hex + "07"
      ),
      (
        "RegDelegVote (12)",
        DijkstraTxCert.DijkstraTxCertDeleg(
          DijkstraDelegCert.DijkstraRegDelegCert(
            stakingCred,
            Delegatee.DelegVote(drepAbstain),
            Coin(8)
          )
        ),
        "840c" + stakingCredHex + drepAbstainHex + "08"
      ),
      (
        "RegDelegStakeVote (13)",
        DijkstraTxCert.DijkstraTxCertDeleg(
          DijkstraDelegCert.DijkstraRegDelegCert(
            stakingCred,
            Delegatee.DelegStakeVote(poolKeyHash, drepKey),
            Coin(9)
          )
        ),
        "850d" + stakingCredHex + "581c" + kh28b.hex + drepKeyHex + "09"
      ),
      (
        "RetirePool (4)",
        DijkstraTxCert.DijkstraTxCertPool(
          PoolCert.RetirePool(poolKeyHash, EpochNo.fromUnsigned(12L))
        ),
        "8304581c" + kh28b.hex + "0c"
      ),
      (
        "AuthCommitteeHotKey (14)",
        DijkstraTxCert.DijkstraTxCertGov(
          ConwayGovCert.ConwayAuthCommitteeHotKey(coldCred, hotCred)
        ),
        "830e" + stakingCredHex + "8200581c" + kh28b.hex
      ),
      (
        "ResignCommitteeColdKey (15)",
        DijkstraTxCert.DijkstraTxCertGov(
          ConwayGovCert.ConwayResignCommitteeColdKey(coldCred, Some(anchorVal))
        ),
        "830f" + stakingCredHex + anchorHex
      ),
      (
        "RegDRep (16)",
        DijkstraTxCert.DijkstraTxCertGov(ConwayGovCert.ConwayRegDRep(drepCred, Coin(10), None)),
        "8410" + stakingCredHex + "0a" + "f6"
      ),
      (
        "UnRegDRep (17)",
        DijkstraTxCert.DijkstraTxCertGov(ConwayGovCert.ConwayUnRegDRep(drepCred, Coin(11))),
        "8311" + stakingCredHex + "0b"
      ),
      (
        "UpdateDRep (18)",
        DijkstraTxCert.DijkstraTxCertGov(ConwayGovCert.ConwayUpdateDRep(drepCred, None)),
        "8312" + stakingCredHex + "f6"
      )
    )
    certs.foreach { (label, cert, certHex) =>
      val p = DijkstraPlutusPurpose.DijkstraCertifying(AsItem(cert))
      assertEquals(
        answer(utxow(DijkstraUtxowPredFailure.MissingRedeemers(NonEmptyList.one(p -> script)))),
        LocalTxSubmissionServer.Response.Rejected(
          hex("8182078182018201820a81828202" + certHex + "581c" + script.hex)
        ),
        label
      )
    }

    // RegPool without BlsKey: 10 fields (`withStakePoolParamsFlatEncoding`,
    // `State/StakePool.hs:785-805`, cardano-ledger 8261c3ff), with definite DNS text in relays as a
    // Dijkstra transaction carries (`BaseTypes.hs:692-698`, `Decoder.hs:1551-1556`, cardano-ledger
    // 8261c3ff) and PoolMetadata (`["https://a.io", h32]`).
    val canonicalRelayHex = "818202626162" // [[2, "ab"]]
    val metaRaw = hex("826c68747470733a2f2f612e696f5820" + h32.hex)
    val meta = PoolMetadata
      .read(metaRaw, DecoderVersion.Dijkstra, StateLayout.Leios)
      .fold(e => fail(e.toString), identity)
    val poolNoBls = basePoolParams(PoolParamsBlsKey.Leios(None), hex(canonicalRelayHex), Some(meta))
    val commonTailHex =
      "0a14" + // pledge 10, cost 20
        "d81e820102" + // margin 1/2
        rewardAccountHex +
        "d9010281581c" + kh28.hex + // owners set (tag 258 at v12)
        canonicalRelayHex +
        metaRaw.hex
    val noBlsCert = DijkstraTxCert.DijkstraTxCertPool(PoolCert.RegPool(poolNoBls))
    val expectedNoBls = LocalTxSubmissionServer.Response.Rejected(
      hex(
        "8182078182018201820a81828202" +
          "8a03581c" + kh28b.hex + "5820" + h32.hex + commonTailHex +
          "581c" + script.hex
      )
    )
    assertEquals(
      answer(
        utxow(
          DijkstraUtxowPredFailure.MissingRedeemers(
            NonEmptyList.one(DijkstraPlutusPurpose.DijkstraCertifying(AsItem(noBlsCert)) -> script)
          )
        )
      ),
      expectedNoBls
    )

    // Normalization of an already-held StakePoolParams whose stored relay bytes contain chunked
    // DNS text (`7f 61 61 61 62 ff` -> `"ab"`): PoolRelays.encode writes canonical definite text.
    val chunkedRelay = hex("8182027f61616162ff") // [[2, (_ "a", "b")]]
    val heldChunkedCert = DijkstraTxCert.DijkstraTxCertPool(
      PoolCert.RegPool(basePoolParams(PoolParamsBlsKey.Leios(None), chunkedRelay, Some(meta)))
    )
    assertEquals(
      answer(
        utxow(
          DijkstraUtxowPredFailure.MissingRedeemers(
            NonEmptyList.one(
              DijkstraPlutusPurpose.DijkstraCertifying(AsItem(heldChunkedCert)) -> script
            )
          )
        )
      ),
      expectedNoBls
    )

    // RegPool with BlsKey: 11 fields, `[key, proof]` inserted right after `vrf`
    val bls = BlsKey(hex("ab" * 192), hex("cd" * 96))
    val poolWithBls = basePoolParams(PoolParamsBlsKey.Leios(Some(bls)), Bytes.empty, None)
    val withBlsCert = DijkstraTxCert.DijkstraTxCertPool(PoolCert.RegPool(poolWithBls))
    val blsHex = "8258c0" + ("ab" * 192) + "5860" + ("cd" * 96)
    val emptyTailHex =
      "0a14" + "d81e820102" + rewardAccountHex + "d9010281581c" + kh28.hex + "80f6"
    assertEquals(
      answer(
        utxow(
          DijkstraUtxowPredFailure.MissingRedeemers(
            NonEmptyList.one(
              DijkstraPlutusPurpose.DijkstraCertifying(AsItem(withBlsCert)) -> script
            )
          )
        )
      ),
      LocalTxSubmissionServer.Response.Rejected(
        hex(
          "8182078182018201820a81828202" +
            "8b03581c" + kh28b.hex + "5820" + h32.hex + blsHex + emptyTailHex +
            "581c" + script.hex
        )
      )
    )

    // Unreadable relays keep the typed NoReferenceEncoding.PoolParameters path and its PoolRelayError cause
    val badPool = basePoolParams(PoolParamsBlsKey.Leios(None), relays = hex("ff"))
    val badCert = DijkstraTxCert.DijkstraTxCertPool(PoolCert.RegPool(badPool))
    answer(
      utxow(
        DijkstraUtxowPredFailure.MissingRedeemers(
          NonEmptyList.one(DijkstraPlutusPurpose.DijkstraCertifying(AsItem(badCert)) -> script)
        )
      )
    ) match
      case LocalTxSubmissionServer.Response.ServiceUnavailable(
            LocalTxSubmissionServer.Unavailable.Presentation(
              DijkstraFailureCbor.NoReferenceEncoding.PoolParameters(
                p,
                DijkstraFailureCbor.PoolParametersCause.Relays(PoolRelayError.NotCbor(_))
              )
            )
          ) =>
        assertEquals(p, badPool)
      case other =>
        fail(s"expected PoolParameters(Relays(NotCbor)) presentation error, got: $other")
  }

  // ---- Part 2: UTXOS CollectErrors (CollectError & DijkstraContextError at v12)

  test(
    "CollectErrors sends MsgRejectTx for CollectError tags 0..3 and all DijkstraContextError tags 16..24"
  ) {
    val guardPurpose = DijkstraPlutusPurpose.DijkstraGuarding(AsItem(scriptHashObj))
    val guardPurposeHex = "8206581c" + sh28.hex
    // [[7, [[1, [1, [0, [0, [1, [errors]]]]]]]]]
    val collectPrefix = "8182078182018201820082008201"

    // CollectError tags 0, 1, 2 (including PlutusV4 -> 3)
    val directErrors = NonEmptyList.of(
      CollectError.NoRedeemer[Dijkstra](guardPurpose),
      CollectError.NoWitness[Dijkstra](script),
      CollectError.NoCostModel[Dijkstra](PlutusLanguage.V4)
    )
    assertEquals(
      answer(utxos(ConwayUtxosPredFailure.CollectErrors(directErrors))),
      LocalTxSubmissionServer.Response.Rejected(
        hex(
          collectPrefix + "83" +
            "8200" + guardPurposeHex +
            "8201581c" + script.hex +
            "820203"
        )
      )
    )

    // DijkstraContextError tags 17..24
    val abiLower = AccountBalanceInterval.AccountBalanceLowerBound(Inclusive(Coin(1)))
    val abiUpper = AccountBalanceInterval.AccountBalanceUpperBound(Exclusive(Coin(2)))
    val abiBoth =
      AccountBalanceInterval.AccountBalanceBothBounds(Inclusive(Coin(3)), Exclusive(Coin(4)))
    val abiExact = AccountBalanceInterval.AccountBalanceExact(Coin(5))
    val ra2 = RewardAccount(0, FlatCredential.Key(kh28b))
    val ra2Hex = "581de0" + kh28b.hex
    val contextCases: Vector[(String, DijkstraContextError[Dijkstra], String)] = Vector(
      (
        "SubTxContextError (17)",
        DijkstraContextError.SubTxContextError(
          h32,
          DijkstraContextError.PointerPresentInOutput(TxOutSource.TxOutFromOutput(3))
        ),
        "83115820" + h32.hex + "8212820103"
      ),
      (
        "nested SubTxContextError preserves outermost-first txIds (17 -> 17)",
        DijkstraContextError.SubTxContextError(
          h32,
          DijkstraContextError.SubTxContextError(
            hex("77" * 32),
            DijkstraContextError.PointerPresentInOutput(TxOutSource.TxOutFromOutput(3))
          )
        ),
        "83115820" + h32.hex + "83115820" + ("77" * 32) + "8212820103"
      ),
      (
        "PointerPresentInOutput input (18)",
        DijkstraContextError.PointerPresentInOutput(TxOutSource.TxOutFromInput(txIn0)),
        "82128200" + txIn0Hex
      ),
      (
        "UnsupportedScriptInSubTx (19)",
        DijkstraContextError.UnsupportedScriptInSubTx(PlutusLanguage.V3, h32),
        "8313025820" + h32.hex
      ),
      (
        "DirectDepositsNotSupported (20)",
        DijkstraContextError.DirectDepositsNotSupported(Map(rewardAccountFlat -> Coin(100))),
        "8214a1" + rewardAccountHex + "1864"
      ),
      (
        "AccountBalanceIntervalsNotSupported lower/upper (21)",
        DijkstraContextError.AccountBalanceIntervalsNotSupported(
          Map(rewardAccountFlat -> abiLower, ra2 -> abiUpper)
        ),
        "8215a2" + rewardAccountHex + "8201f6" + ra2Hex + "82f602"
      ),
      (
        "AccountBalanceIntervalsNotSupported both/exact (21)",
        DijkstraContextError.AccountBalanceIntervalsNotSupported(
          Map(rewardAccountFlat -> abiBoth, ra2 -> abiExact)
        ),
        "8215a2" + rewardAccountHex + "820304" + ra2Hex + "05"
      ),
      (
        "GuardScriptHashesNotSupported (22)",
        DijkstraContextError.GuardScriptHashesNotSupported(NonEmptyList.one(scriptHashObj)),
        "821681581c" + sh28.hex
      ),
      (
        "RequiredTopLevelGuardsNotSupported (23)",
        DijkstraContextError.RequiredTopLevelGuardsNotSupported(NonEmptySet.one(guardCred)),
        "8217d9010281" + stakingCredHex
      ),
      (
        "ScriptHashNotFoundForPurpose (24)",
        DijkstraContextError.ScriptHashNotFoundForPurpose(
          DijkstraPlutusPurpose.DijkstraGuarding(AsIx(w32(4)))
        ),
        "821818820604"
      )
    )
    contextCases.foreach { (label, ctx, ctxHex) =>
      assertEquals(
        answer(
          utxos(
            ConwayUtxosPredFailure.CollectErrors(
              NonEmptyList.one(CollectError.BadTranslation[Dijkstra](ctx))
            )
          )
        ),
        LocalTxSubmissionServer.Response.Rejected(hex(collectPrefix + "818203" + ctxHex)),
        label
      )
    }
    // 12.0's refusal of starting account balance intervals, 22, moves the last three to 23 to 25
    // (`Dijkstra/TxInfo.hs:273-289`, cardano-ledger 89d02d31), under a sub-transaction's too
    val starting = DijkstraContextError
      .StartingAccountBalanceIntervalsNotSupported[Dijkstra](Map(rewardAccountFlat -> abiExact))
    def moved(ctxHex: String): String = ctxHex match
      case s"8216$rest"   => s"8217$rest"
      case s"8217$rest"   => s"821818$rest"
      case s"821818$rest" => s"821819$rest"
      case same           => same
    val node12 = contextCases.map((label, ctx, ctxHex) => (label, ctx, moved(ctxHex))) ++ Vector(
      (
        "StartingAccountBalanceIntervalsNotSupported (22)",
        starting,
        "8216a1" + rewardAccountHex + "05"
      ),
      (
        "SubTxContextError of a script not found (17 -> 25)",
        DijkstraContextError.SubTxContextError[Dijkstra](
          h32,
          DijkstraContextError.ScriptHashNotFoundForPurpose[Dijkstra](
            DijkstraPlutusPurpose.DijkstraGuarding(AsIx(w32(4)))
          )
        ),
        "83115820" + h32.hex + "821819820604"
      )
    )
    node12.foreach { (label, ctx, ctxHex) =>
      assertEquals(
        answerUnder(ReferenceBuild.Release12_0)(
          utxos(
            ConwayUtxosPredFailure.CollectErrors(
              NonEmptyList.one(CollectError.BadTranslation[Dijkstra](ctx))
            )
          )
        ),
        LocalTxSubmissionServer.Response.Rejected(hex(collectPrefix + "818203" + ctxHex)),
        label
      )
    }
    // the Leios build has no such failure, nor bytes for it
    answer(
      utxos(
        ConwayUtxosPredFailure.CollectErrors(
          NonEmptyList.one(CollectError.BadTranslation[Dijkstra](starting))
        )
      )
    ) match
      case LocalTxSubmissionServer.Response.ServiceUnavailable(
            LocalTxSubmissionServer.Unavailable.Presentation(
              DijkstraFailureCbor.NoReferenceEncoding.StartingIntervals(_)
            )
          ) =>
        ()
      case other => fail(s"expected no encoding, got: $other")
  }

  test(
    "CollectErrors encodes Conway/Babbage/Alonzo context errors at v12 (Alonzo always under tag 8)"
  ) {
    val collectPrefix = "8182078182018201820082008201818203"
    val govCert = DijkstraTxCert.DijkstraTxCertGov(
      ConwayGovCert.ConwayUnRegDRep(drepCred, Coin(11))
    )
    val govCertHex = "8311" + stakingCredHex + "0b"
    val guardPurpose = DijkstraPlutusPurpose.DijkstraGuarding(AsItem(scriptHashObj))
    val guardPurposeHex = "8206581c" + sh28.hex
    // {[4, kh28b]: {[h32, 0]: [1, null]}}
    val voteMapHex = "a18204581c" + kh28b.hex + "a1825820" + h32.hex + "008201f6"
    val voteMap: VotingProcedures[Dijkstra] = DijkstraCorpus.eraVotes(hex(voteMapHex))
    val horizon = Horizon
      .History(
        StateLayout.Leios,
        Vector.empty,
        Horizon.Edge(0, 0, 0),
        Horizon.Params(100, 1000, 30, 30),
        Some(Horizon.Params(100, 1000, 30, 30))
      )
      .at(Horizon.Transition.Unknown(Some(BigInt(10))))
    val pastSlot = BigInt(500)
    // Literal expected PastHorizonException text for StateLayout.Leios (rc-2026w51:
    // ouroboros-consensus ee9649b0, cardano-ledger 8261c3ff), not computed via horizon.pastHorizonText.
    val expectedPastText =
      """PastHorizon {pastHorizonCallStack = [""" +
        """("tryEra",SrcLoc {srcLocPackage = "ouroboros-consensus-5.5.0.0-KbTGTUwyQLT7WgjfQ3yhCn", srcLocModule = "Ouroboros.Consensus.HardFork.History.Qry", srcLocFile = "ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/HardFork/History/Qry.hs", srcLocStartLine = 505, srcLocStartCol = 36, srcLocEndLine = 505, srcLocEndCol = 42}),""" +
        """("runQueryEraIndexed",SrcLoc {srcLocPackage = "ouroboros-consensus-5.5.0.0-KbTGTUwyQLT7WgjfQ3yhCn", srcLocModule = "Ouroboros.Consensus.HardFork.History.Qry", srcLocFile = "ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/HardFork/History/Qry.hs", srcLocStartLine = 539, srcLocStartCol = 22, srcLocEndLine = 539, srcLocEndCol = 40}),""" +
        """("runQuery",SrcLoc {srcLocPackage = "ouroboros-consensus-5.5.0.0-KbTGTUwyQLT7WgjfQ3yhCn", srcLocModule = "Ouroboros.Consensus.HardFork.History.Qry", srcLocFile = "ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/HardFork/History/Qry.hs", srcLocStartLine = 571, srcLocStartCol = 44, srcLocEndLine = 571, srcLocEndCol = 52}),""" +
        """("interpretQuery",SrcLoc {srcLocPackage = "ouroboros-consensus-5.5.0.0-KbTGTUwyQLT7WgjfQ3yhCn", srcLocModule = "Ouroboros.Consensus.HardFork.History.EpochInfo", srcLocFile = "ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/HardFork/History/EpochInfo.hs", srcLocStartLine = 40, srcLocStartCol = 48, srcLocEndLine = 40, srcLocEndCol = 62}),""" +
        """("interpretQuery'",SrcLoc {srcLocPackage = "ouroboros-consensus-5.5.0.0-KbTGTUwyQLT7WgjfQ3yhCn", srcLocModule = "Ouroboros.Consensus.HardFork.History.EpochInfo", srcLocFile = "ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/HardFork/History/EpochInfo.hs", srcLocStartLine = 35, srcLocStartCol = 9, srcLocEndLine = 35, srcLocEndCol = 24}),""" +
        """("epochInfoSlotToRelativeTime_",SrcLoc {srcLocPackage = "cardano-slotting-0.2.2.0-FKtJIZ4pQDoB3T1Dvh5UrJ", srcLocModule = "Cardano.Slotting.EpochInfo.API", srcLocFile = "src/Cardano/Slotting/EpochInfo/API.hs", srcLocStartLine = 55, srcLocStartCol = 5, srcLocEndLine = 55, srcLocEndCol = 33}),""" +
        """("a use of `epochInfoSlotToRelativeTime_'",SrcLoc {srcLocPackage = "cardano-slotting-0.2.2.0-FKtJIZ4pQDoB3T1Dvh5UrJ", srcLocModule = "Cardano.Slotting.EpochInfo.API", srcLocFile = "src/Cardano/Slotting/EpochInfo/API.hs", srcLocStartLine = 114, srcLocStartCol = 31, srcLocEndLine = 114, srcLocEndCol = 59}),""" +
        """("epochInfoSlotToRelativeTime",SrcLoc {srcLocPackage = "cardano-slotting-0.2.2.0-FKtJIZ4pQDoB3T1Dvh5UrJ", srcLocModule = "Cardano.Slotting.EpochInfo.API", srcLocFile = "src/Cardano/Slotting/EpochInfo/API.hs", srcLocStartLine = 130, srcLocStartCol = 42, srcLocEndLine = 130, srcLocEndCol = 69}),""" +
        """("epochInfoSlotToRelativeTime_",SrcLoc {srcLocPackage = "cardano-slotting-0.2.2.0-FKtJIZ4pQDoB3T1Dvh5UrJ", srcLocModule = "Cardano.Slotting.EpochInfo.API", srcLocFile = "src/Cardano/Slotting/EpochInfo/API.hs", srcLocStartLine = 55, srcLocStartCol = 5, srcLocEndLine = 55, srcLocEndCol = 33}),""" +
        """("a use of `epochInfoSlotToRelativeTime_'",SrcLoc {srcLocPackage = "cardano-slotting-0.2.2.0-FKtJIZ4pQDoB3T1Dvh5UrJ", srcLocModule = "Cardano.Slotting.EpochInfo.API", srcLocFile = "src/Cardano/Slotting/EpochInfo/API.hs", srcLocStartLine = 114, srcLocStartCol = 31, srcLocEndLine = 114, srcLocEndCol = 59}),""" +
        """("epochInfoSlotToRelativeTime",SrcLoc {srcLocPackage = "cardano-slotting-0.2.2.0-FKtJIZ4pQDoB3T1Dvh5UrJ", srcLocModule = "Cardano.Slotting.EpochInfo.API", srcLocFile = "src/Cardano/Slotting/EpochInfo/API.hs", srcLocStartLine = 95, srcLocStartCol = 30, srcLocEndLine = 95, srcLocEndCol = 57}),""" +
        """("epochInfoSlotToUTCTime",SrcLoc {srcLocPackage = "cardano-ledger-core-1.24.0.0-A3rJPweZE7YHoaUtsq0PCO", srcLocModule = "Cardano.Ledger.Plutus.TxInfo", srcLocFile = "src/Cardano/Ledger/Plutus/TxInfo.hs", srcLocStartLine = 172, srcLocStartCol = 9, srcLocEndLine = 172, srcLocEndCol = 31})], """ +
        """pastHorizonExpression = Some (EPair (ERelToAbsTime (ERelSlotToTime (EAbsToRelSlot (ELit (SlotNo 500))))) (ESlotLength (ELit (SlotNo 500)))), """ +
        """pastHorizonSummary = [EraSummary {eraStart = Bound {boundTime = RelativeTime 0s, boundSlot = SlotNo 0, boundEpoch = EpochNo 0, boundNextPerasRound = PerasRoundNo 0}, """ +
        """eraEnd = EraEnd (Bound {boundTime = RelativeTime 100s, boundSlot = SlotNo 100, boundEpoch = EpochNo 1, boundNextPerasRound = PerasRoundNo 0}), """ +
        """eraParams = EraParams {eraEpochSize = EpochSize 100, eraSlotLength = SlotLength 1s, eraSafeZone = StandardSafeZone 30, eraGenesisWin = GenesisWindow {unGenesisWindow = 30}, eraPerasRoundLength = MkPerasEnabled Nothing}}]}"""
    val pastTextBytes =
      Bytes(expectedPastText.getBytes(java.nio.charset.StandardCharsets.UTF_8).toVector)
    val pastTextHex = f"79${pastTextBytes.size}%04x" + pastTextBytes.hex
    val impossibleText = s"Missing TxInfoResult for ${h32.hex}"
    val impossibleBytes =
      Bytes(impossibleText.getBytes(java.nio.charset.StandardCharsets.UTF_8).toVector)
    val impossibleHex = f"78${impossibleBytes.size}%02x" + impossibleBytes.hex

    def conway(c: ConwayContextError[Dijkstra]) = DijkstraContextError.ConwayContextError(c)
    def babbage(b: BabbageContextError[Dijkstra]) =
      conway(ConwayContextError.BabbageContextError(b))
    def alonzo(a: AlonzoContextError[Dijkstra]) =
      babbage(BabbageContextError.AlonzoContextError(a))

    // ConwayContextError tags 9..15 under Dijkstra tag 16 (`10`), BabbageContextError tags
    // 0, 2, 4, 5, 6 under Conway tag 8, and AlonzoContextError at version 12 ALWAYS wrapped in
    // Babbage tag 8 (`Babbage/TxInfo.hs:292-316`, cardano-ledger 8261c3ff).
    val cases: Vector[(String, DijkstraContextError[Dijkstra], String)] = Vector(
      (
        "Conway CertificateNotSupported (9)",
        conway(ConwayContextError.CertificateNotSupported(govCert)),
        "82108209" + govCertHex
      ),
      (
        "Conway PlutusPurposeNotSupported (10)",
        conway(ConwayContextError.PlutusPurposeNotSupported(guardPurpose)),
        "8210820a" + guardPurposeHex
      ),
      (
        "Conway CurrentTreasuryFieldNotSupported (11)",
        conway(ConwayContextError.CurrentTreasuryFieldNotSupported(Coin(42))),
        "8210820b182a"
      ),
      (
        "Conway VotingProceduresFieldNotSupported (12)",
        conway(ConwayContextError.VotingProceduresFieldNotSupported(voteMap)),
        "8210820c" + voteMapHex
      ),
      (
        "Conway ProposalProceduresFieldNotSupported (13)",
        conway(ConwayContextError.ProposalProceduresFieldNotSupported(sampleProposals)),
        "8210820dd9010281" + sampleProposalHex
      ),
      (
        "Conway TreasuryDonationFieldNotSupported (14)",
        conway(ConwayContextError.TreasuryDonationFieldNotSupported(Coin(7))),
        "8210820e07"
      ),
      (
        "Conway ReferenceInputsNotDisjointFromInputs (15)",
        conway(ConwayContextError.ReferenceInputsNotDisjointFromInputs(NonEmptyVector.one(txIn0))),
        "8210820f81" + txIn0Hex
      ),
      (
        "Babbage ByronTxOutInContext (0)",
        babbage(BabbageContextError.ByronTxOutInContext(TxOutSource.TxOutFromOutput(1))),
        "821082088200820101"
      ),
      (
        "Babbage RedeemerPointerPointsToNothing (2)",
        babbage(
          BabbageContextError.RedeemerPointerPointsToNothing(
            DijkstraPlutusPurpose.DijkstraSpending(AsIx(w32(2)))
          )
        ),
        "821082088202820002"
      ),
      (
        "Babbage InlineDatumsNotSupported (4)",
        babbage(BabbageContextError.InlineDatumsNotSupported(TxOutSource.TxOutFromInput(txIn0))),
        "8210820882048200" + txIn0Hex
      ),
      (
        "Babbage ReferenceScriptsNotSupported (5)",
        babbage(
          BabbageContextError.ReferenceScriptsNotSupported(TxOutSource.TxOutFromOutput(0))
        ),
        "821082088205820100"
      ),
      (
        "Babbage ReferenceInputsNotSupported (6)",
        babbage(BabbageContextError.ReferenceInputsNotSupported(Set(txIn0))),
        "821082088206d9010281" + txIn0Hex
      ),
      (
        "Alonzo TranslationLogicMissingInput (8 -> 1)",
        alonzo(AlonzoContextError.TranslationLogicMissingInput(txIn0)),
        "8210820882088201" + txIn0Hex
      ),
      (
        "Alonzo TimeTranslationPastHorizon (8 -> 7)",
        alonzo(
          AlonzoContextError.TimeTranslationPastHorizon(
            TranslationError.PastHorizon(pastSlot, horizon)
          )
        ),
        "8210820882088207" + pastTextHex
      ),
      (
        "Alonzo CertificateNotSupported (8 -> 9)",
        alonzo(AlonzoContextError.CertificateNotSupported(govCert)),
        "8210820882088209" + govCertHex
      ),
      (
        "Alonzo PlutusPurposeNotSupported (8 -> 10)",
        alonzo(AlonzoContextError.PlutusPurposeNotSupported(guardPurpose)),
        "821082088208820a" + guardPurposeHex
      ),
      (
        "Alonzo ImpossibleContextError (8 -> 11)",
        alonzo(
          AlonzoContextError.ImpossibleContextError(ImpossibleContext.MissingTxInfoResult(h32))
        ),
        "821082088208820b" + impossibleHex
      )
    )
    cases.foreach { (label, ctx, ctxHex) =>
      assertEquals(
        answer(
          utxos(
            ConwayUtxosPredFailure.CollectErrors(
              NonEmptyList.one(CollectError.BadTranslation[Dijkstra](ctx))
            )
          )
        ),
        LocalTxSubmissionServer.Response.Rejected(hex(collectPrefix + ctxHex)),
        label
      )
    }

    // Internal Scarab-only context errors keep the typed NoReferenceEncoding.ContextError path
    val undecodable =
      AlonzoContextError.Undecodable[Dijkstra](
        DataSite.InlineDatum,
        PlutusData.DecodeError.ByteStringChunkLimit
      )
    answer(
      utxos(
        ConwayUtxosPredFailure.CollectErrors(
          NonEmptyList.one(CollectError.BadTranslation[Dijkstra](alonzo(undecodable)))
        )
      )
    ) match
      case LocalTxSubmissionServer.Response.ServiceUnavailable(
            LocalTxSubmissionServer.Unavailable.Presentation(
              DijkstraFailureCbor.NoReferenceEncoding.ContextError(e)
            )
          ) =>
        assertEquals(e, undecodable)
      case other => fail(s"expected ContextError presentation error, got: $other")
  }

  test("deeply nested SubTxContextError encodes stack-safely on a 256 KiB stack") {
    val leaf: DijkstraContextError[Dijkstra] =
      DijkstraContextError.PointerPresentInOutput(TxOutSource.TxOutFromOutput(0))
    val depth = 2000
    val deep =
      (0 until depth).foldLeft(leaf)((acc, _) => DijkstraContextError.SubTxContextError(h32, acc))
    val encoded = PreprodDeepTx.onSmallStack {
      DijkstraFailureCbor.utxos(
        ConwayUtxosPredFailure.CollectErrors(
          NonEmptyList.one(CollectError.BadTranslation[Dijkstra](deep))
        )
      )(using ContextErrorTags.Leios)
    }
    assert(encoded.isRight, s"expected Right, got $encoded")
    val bytes = encoded.fold(e => fail(e.toString), identity)
    // 5-byte outer CollectErrors/BadTranslation header + 2000 * 36-byte SubTx frames + 5-byte leaf
    assertEquals(bytes.size, 5 + depth * 36 + 5)
    val expectedPrefix = hex("8201818203" + "83115820" + h32.hex)
    assertEquals(bytes.take(expectedPrefix.size), expectedPrefix)
    assertEquals(bytes.drop(bytes.size - 5), hex("8212820100"))
  }

  // ---- Part 3a: SUBUTXOW tags 1..17 and SUBUTXO tags 1..10 goldens

  test("SUBUTXOW tags 1..17 match Dijkstra/Rules/SubUtxow.hs (cardano-ledger 8261c3ff)") {
    // [[7, [[1, [6, [1, <subUtxow>]]]]]]
    val prefix = "81820781820182068201"
    val guardPurpose = DijkstraPlutusPurpose.DijkstraGuarding(AsItem(scriptHashObj))
    val guardPurposeHex = "8206581c" + sh28.hex
    val subUtxowCases: Vector[(Int, DijkstraSubUtxowPredFailure[Dijkstra], String)] = Vector(
      (
        1,
        DijkstraSubUtxowPredFailure.SubInvalidWitnessesUTXOW(NonEmptyList.one(h32)),
        "8201815820" + h32.hex
      ),
      (
        2,
        DijkstraSubUtxowPredFailure.SubMissingVKeyWitnessesUTXOW(NonEmptySet.one(kh28)),
        "8202d9010281581c" + kh28.hex
      ),
      (
        3,
        DijkstraSubUtxowPredFailure.SubScriptWitnessNotValidatingUTXOW(NonEmptySet.one(sh28)),
        "8203d9010281581c" + sh28.hex
      ),
      (
        4,
        DijkstraSubUtxowPredFailure.SubMissingTxBodyMetadataHash(h32),
        "82045820" + h32.hex
      ),
      (
        5,
        DijkstraSubUtxowPredFailure.SubMissingTxMetadata(h32),
        "82055820" + h32.hex
      ),
      (
        6,
        DijkstraSubUtxowPredFailure.SubConflictingMetadataHash(Mismatch(h32, h32b)),
        "8206825820" + h32.hex + "5820" + h32b.hex
      ),
      (
        7,
        DijkstraSubUtxowPredFailure.SubInvalidMetadata(),
        "8107"
      ),
      (
        8,
        DijkstraSubUtxowPredFailure.SubMissingRedeemers(NonEmptyList.one(guardPurpose -> script)),
        "82088182" + guardPurposeHex + "581c" + script.hex
      ),
      (
        9,
        DijkstraSubUtxowPredFailure.SubMissingRequiredDatums(NonEmptySet.one(h32), Set(h32b)),
        "8309d90102815820" + h32.hex + "d90102815820" + h32b.hex
      ),
      (
        10,
        DijkstraSubUtxowPredFailure.SubNotAllowedSupplementalDatums(
          NonEmptySet.one(h32),
          Set(h32b)
        ),
        "830ad90102815820" + h32.hex + "d90102815820" + h32b.hex
      ),
      (
        11,
        DijkstraSubUtxowPredFailure.SubPPViewHashesDontMatch(Mismatch(Some(h32), None)),
        "820b82815820" + h32.hex + "80"
      ),
      (
        12,
        DijkstraSubUtxowPredFailure.SubUnspendableUTxONoDatumHash(NonEmptySet.one(txIn0)),
        "820cd9010281" + txIn0Hex
      ),
      (
        13,
        DijkstraSubUtxowPredFailure.SubExtraRedeemers(
          NonEmptyList.one(DijkstraPlutusPurpose.DijkstraGuarding(AsIx(w32(0))))
        ),
        "820d81820600"
      ),
      (
        14,
        DijkstraSubUtxowPredFailure.SubMalformedScriptWitnesses(NonEmptySet.one(sh28)),
        "820ed9010281581c" + sh28.hex
      ),
      (
        15,
        DijkstraSubUtxowPredFailure.SubMalformedReferenceScripts(NonEmptySet.one(sh28)),
        "820fd9010281581c" + sh28.hex
      ),
      (
        16,
        DijkstraSubUtxowPredFailure.SubScriptIntegrityHashMismatch(
          Mismatch(Some(h32), Some(h32b)),
          Some(hex("a0"))
        ),
        "831082815820" + h32.hex + "815820" + h32b.hex + "8141a0"
      ),
      (
        17,
        DijkstraSubUtxowPredFailure.SubMalformedGuardDatums(NonEmptySet.one(guardCred)),
        "8211d9010281" + stakingCredHex
      )
    )
    subUtxowCases.foreach { (tag, failure, expectedHex) =>
      assertEquals(
        answer(subUtxow(failure)),
        LocalTxSubmissionServer.Response.Rejected(hex(prefix + expectedHex)),
        s"SUBUTXOW tag $tag"
      )
    }
  }

  test("SUBUTXO tags 1..10 (5 unused) match Dijkstra/Rules/SubUtxo.hs (cardano-ledger 8261c3ff)") {
    // [[7, [[1, [6, [1, [0, <subUtxo>]]]]]]]
    val prefix = "818207818201820682018200"
    given cats.Order[Address] = cats.Order.by(_.raw)
    val subUtxoCases: Vector[(Int, DijkstraSubUtxoPredFailure[Dijkstra], String)] = Vector(
      (
        1,
        DijkstraSubUtxoPredFailure.SubOutsideValidityIntervalUTxO(
          ValidityInterval(Some(BigInt(10)), Some(BigInt(20))),
          BigInt(25)
        ),
        "830182810a81141819"
      ),
      (
        2,
        DijkstraSubUtxoPredFailure.SubMaxTxSizeUTxO(Mismatch(BigInt(20000), BigInt(16384))),
        "820282194e20194000"
      ),
      (
        3,
        DijkstraSubUtxoPredFailure.SubInputSetEmptyUTxO(),
        "8103"
      ),
      (
        4,
        DijkstraSubUtxoPredFailure.SubWrongNetwork(Network.Testnet, NonEmptySet.one(sampleAddr)),
        "830400d9010281" + sampleAddrHex
      ),
      (
        6,
        DijkstraSubUtxoPredFailure.SubOutputBootAddrAttrsTooBig(NonEmptyList.one(sampleTxOut)),
        "820681" + sampleTxOutHex
      ),
      (
        7,
        DijkstraSubUtxoPredFailure.SubOutputTooBigUTxO(
          NonEmptyList.one((5001, 5000, sampleTxOut))
        ),
        "82078183191389191388" + sampleTxOutHex
      ),
      (
        8,
        DijkstraSubUtxoPredFailure.SubWrongNetworkInTxBody(
          Mismatch(Network.Mainnet, Network.Testnet)
        ),
        "8208820100"
      ),
      (
        9,
        DijkstraSubUtxoPredFailure.SubOutsideForecast(BigInt(1000)),
        "82091903e8"
      ),
      (
        10,
        DijkstraSubUtxoPredFailure.SubBabbageOutputTooSmallUTxO(
          NonEmptyList.one((sampleTxOut, Coin(1000000)))
        ),
        "820a8182" + sampleTxOutHex + "1a000f4240"
      )
    )
    subUtxoCases.foreach { (tag, failure, expectedHex) =>
      assertEquals(
        answer(subUtxo(failure)),
        LocalTxSubmissionServer.Response.Rejected(hex(prefix + expectedHex)),
        s"SUBUTXO tag $tag"
      )
    }
  }
