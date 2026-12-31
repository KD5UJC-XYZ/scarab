// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node.ntc

import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.ledger.{Credential, DRep, TxIn}
import munit.FunSuite

/** The query envelope the way `cardano-cli` (Haskell `encodeNodeToClient`) writes it. */
class NtcQuerySuite extends FunSuite:
  private val hash28 = Bytes(Vector.fill(28)(0xab.toByte))
  private val key = Credential.Key(hash28)

  /** `[0, [0, [6, <ledger query>]]]`: BlockQuery, QueryIfCurrent, Conway. */
  private def conway(query: CborOut => Unit): Bytes =
    CborOut.build { w =>
      w.array(2).uint(0).array(2).uint(0).array(2).uint(6)
      query(w)
    }

  private def credential(w: CborOut): CborOut = w.array(2).uint(0).bytes(hash28)

  private def decode(b: Bytes) = NtcQuery.decode(b)

  test("top-level queries: system start, block number, chain point, debug ledger config") {
    def top(tag: Int) = CborOut.build(_.array(1).uint(tag))
    assertEquals(decode(top(1)), Right(NtcQuery.SystemStart))
    assertEquals(decode(top(2)), Right(NtcQuery.ChainBlockNo))
    assertEquals(decode(top(3)), Right(NtcQuery.ChainPoint))
    assertEquals(decode(top(4)), Right(NtcQuery.DebugLedgerConfig))
  }

  test("hard-fork queries: the interpreter and the current era") {
    def hardFork(tag: Int) = CborOut.build(_.array(2).uint(0).array(2).uint(2).array(1).uint(tag))
    assertEquals(decode(hardFork(0)), Right(NtcQuery.HardFork(HardForkQuery.GetInterpreter)))
    assertEquals(decode(hardFork(1)), Right(NtcQuery.HardFork(HardForkQuery.GetCurrentEra)))
  }

  test("Conway queries without arguments, in the QueryIfCurrent envelope") {
    val cases = Vector[(Int, BlockQuery[xyz.kd5ujc.scarab.ledger.state.Conway, ?])](
      0 -> BlockQuery.GetLedgerTip(),
      1 -> BlockQuery.GetEpochNo(),
      3 -> BlockQuery.GetCurrentPParams(),
      7 -> BlockQuery.GetUTxOWhole(),
      16 -> BlockQuery.GetStakePools(),
      23 -> BlockQuery.GetConstitution(),
      24 -> BlockQuery.GetGovState(),
      29 -> BlockQuery.GetAccountState(),
      32 -> BlockQuery.GetRatifyState(),
      37 -> BlockQuery.GetStakeDistribution2(),
      38 -> BlockQuery.GetMaxMajorProtocolVersion()
    )
    cases.foreach { (tag, query) =>
      assertEquals(
        decode(conway(_.array(1).uint(tag))),
        Right(
          NtcQuery.IfCurrent(xyz.kd5ujc.scarab.ledger.state.ShelleyBasedEra.SConway, query)
        ),
        tag.toString
      )
    }
  }

  test("a plain set is a tag 258 array; a ledger set may be a plain array (#709)") {
    // GetStakeDelegDeposits reads its set with `fromCBOR`, GetFilteredDelegationsAndRewardAccounts
    // with the ledger's decoder (`fixtures/reference/ntc-query-arguments`)
    val expected =
      Right(
        NtcQuery.IfCurrent(
          xyz.kd5ujc.scarab.ledger.state.ShelleyBasedEra.SConway,
          BlockQuery.GetStakeDelegDeposits(Set(key))
        )
      )
    assertEquals(
      decode(conway { w =>
        w.array(2).uint(22).set(1); credential(w)
      }),
      expected
    )
    assertEquals(
      decode(conway { w =>
        w.array(2).uint(22).array(1); credential(w)
      }),
      Left(NtcQuery.Error.ExpectedSetTag("credentials"))
    )
    assertEquals(
      decode(conway { w =>
        w.array(2).uint(10).array(1); credential(w)
      }),
      Right(
        NtcQuery.IfCurrent(
          xyz.kd5ujc.scarab.ledger.state.ShelleyBasedEra.SConway,
          BlockQuery.GetFilteredDelegationsAndRewardAccounts(Set(key))
        )
      )
    )
    assertEquals(
      decode(conway { w => w.array(2).uint(22).set(0) }),
      Right(
        NtcQuery.IfCurrent(
          xyz.kd5ujc.scarab.ledger.state.ShelleyBasedEra.SConway,
          BlockQuery.GetStakeDelegDeposits(Set.empty)
        )
      )
    )
  }

  test("inputs, DReps, maybe-sets of pools and the committee query's three sets") {
    val txid = Bytes(Vector.fill(32)(0x11.toByte))
    assertEquals(
      decode(conway { w => w.array(2).uint(15).set(1).array(2).bytes(txid).uint(2) }),
      Right(
        NtcQuery.IfCurrent(
          xyz.kd5ujc.scarab.ledger.state.ShelleyBasedEra.SConway,
          BlockQuery.GetUTxOByTxIn(Set(TxIn(txid, 2)))
        )
      )
    )
    assertEquals(
      decode(conway { w =>
        w.array(2).uint(39).set(3).array(1).uint(2); w.array(1).uint(3);
        w.array(2).uint(0).bytes(hash28)
      }),
      Right(
        NtcQuery.IfCurrent(
          xyz.kd5ujc.scarab.ledger.state.ShelleyBasedEra.SConway,
          BlockQuery.GetDRepDelegations(
            Set(DRep.AlwaysAbstain, DRep.AlwaysNoConfidence, DRep.Registered(key))
          )
        )
      )
    )
    assertEquals(
      decode(conway(_.array(2).uint(19).array(0))),
      Right(
        NtcQuery.IfCurrent(
          xyz.kd5ujc.scarab.ledger.state.ShelleyBasedEra.SConway,
          BlockQuery.GetPoolState(None)
        )
      )
    )
    assertEquals(
      decode(conway { w => w.array(2).uint(19).array(1).set(1).bytes(hash28) }),
      Right(
        NtcQuery.IfCurrent(
          xyz.kd5ujc.scarab.ledger.state.ShelleyBasedEra.SConway,
          BlockQuery.GetPoolState(Some(Set(hash28)))
        )
      )
    )
    assertEquals(
      decode(conway { w =>
        w.array(4).uint(27).set(0); w.set(0); w.set(1).uint(0)
      }),
      Right(
        NtcQuery.IfCurrent(
          xyz.kd5ujc.scarab.ledger.state.ShelleyBasedEra.SConway,
          BlockQuery.GetCommitteeMembersState(Set.empty, Set.empty, Set(0))
        )
      )
    )
  }

  test("GetCBOR wraps another query; unknown tags and bad arguments are errors") {
    assertEquals(
      decode(conway(_.array(2).uint(9).array(1).uint(37))),
      Right(
        NtcQuery.IfCurrent(
          xyz.kd5ujc.scarab.ledger.state.ShelleyBasedEra.SConway,
          BlockQuery.GetCBOR(BlockQuery.GetStakeDistribution2())
        )
      )
    )
    assert(decode(CborOut.build(_.array(1).uint(9))) match {
      case Left(NtcQuery.Error.Constructor(_, _, _)) => true
      case _                                         => false
    })
    assert(decode(conway(_.array(1).uint(99))) match {
      case Left(NtcQuery.Error.UnknownTag(_, _)) => true
      case _                                     => false
    })
    assert(decode(conway { w => w.array(2).uint(22).set(1).uint(5) }) match {
      case Left(NtcQuery.Error.ExpectedArray(_)) => true
      case _                                     => false
    })
    assert(decode(conway { w => w.array(2).uint(22).set(1).array(2).uint(7).bytes(hash28) }) match {
      case Left(NtcQuery.Error.InvalidCredential) => true
      case _                                      => false
    })
    assert(decode(CborOut.build(_.map(0))) match {
      case Left(NtcQuery.Error.ExpectedArray(_)) => true
      case _                                     => false
    })
  }

  // ouroboros-consensus 82ecba3, HardFork/Combinator/Ledger/Query.hs:536-551 and
  // Serialisation/SerialiseNodeToClient.hs:410-417,460-481: singleton inner constructors.
  test("GetEraStart is exactly [0], with the same valid outer query envelope") {
    def anytime(inner: CborOut => Unit): Bytes = CborOut.build { w =>
      w.array(2).uint(0).array(3).uint(1)
      inner(w)
      w.uint(6)
    }
    assertEquals(decode(anytime(_.array(1).uint(0))), Right(NtcQuery.EraStart(QueryEra.Conway)))
    Vector[CborOut => Unit](
      _.array(0),
      _.array(1).uint(1),
      _.array(2).uint(0).uint(0),
      _.uint(0)
    ).foreach(inner =>
      assert(decode(anytime(inner)) match {
        case Left(NtcQuery.Error.Arity(_, _, _)) | Left(NtcQuery.Error.ExpectedArray(_)) |
            Left(NtcQuery.Error.UnknownTag(_, _)) =>
          true
        case _ => false
      })
    )
  }

  // `decodeNS` and `EraIndex`: a `decodeWord8` index of one of the eight eras of `CardanoEras`;
  // index 0 is Byron's query, `decodeByronQuery`, a bare tag (#720).
  test("an era index is one of the eight eras; Byron's query is its bare tag 0 (#720)") {
    def inEra(era: Int)(q: CborOut => Unit): Bytes = CborOut.build { w =>
      w.array(2).uint(0).array(2).uint(0).array(2).uint(era)
      q(w)
    }
    def anytime(era: Int): Bytes = CborOut.build { w =>
      w.array(2).uint(0).array(3).uint(1).array(1).uint(0).uint(era)
    }
    assertEquals(decode(inEra(0)(_.uint(0))), Right(NtcQuery.ByronUpdateInterfaceState))
    assertEquals(decode(inEra(0)(_.uint(1))), Left(NtcQuery.Error.UnknownTag("byron query", 1)))
    assertEquals(
      decode(inEra(0)(_.array(1).uint(0))),
      Left(NtcQuery.Error.ExpectedUnsigned("byron query tag"))
    )
    assertEquals(
      decode(inEra(7)(_.array(1).uint(1))),
      Right(
        NtcQuery.IfCurrent(
          xyz.kd5ujc.scarab.ledger.state.ShelleyBasedEra.SDijkstra,
          BlockQuery.GetEpochNo()
        )
      )
    )
    assertEquals(decode(inEra(8)(_.array(1).uint(1))), Left(NtcQuery.Error.UnknownEra(8)))
    assertEquals(
      decode(inEra(256)(_.array(1).uint(1))),
      Left(NtcQuery.Error.Word8Range("era index"))
    )
    assertEquals(decode(anytime(7)), Right(NtcQuery.EraStart(QueryEra.Dijkstra)))
    assertEquals(decode(anytime(8)), Left(NtcQuery.Error.UnknownEra(8)))
    assertEquals(decode(anytime(0)), Right(NtcQuery.EraStart(QueryEra.Byron)))
  }

  test("Conway governance BlockQuery cases cannot be constructed for pre-Conway eras") {
    val shelleyConstitution = compileErrors(
      """
      NtcQuery.IfCurrent(
        xyz.kd5ujc.scarab.ledger.state.ShelleyBasedEra.SShelley,
        BlockQuery.GetConstitution()
      )
      """
    )
    val babbageRatify = compileErrors(
      """
      NtcQuery.IfCurrent(
        xyz.kd5ujc.scarab.ledger.state.ShelleyBasedEra.SBabbage,
        BlockQuery.GetRatifyState()
      )
      """
    )
    assert(shelleyConstitution.contains("No given instance"), shelleyConstitution)
    assert(babbageRatify.contains("No given instance"), babbageRatify)
  }

  test("hard-fork queries reject empty, unknown, extra and missing constructor fields") {
    def query(inner: CborOut => Unit): Bytes = CborOut.build { w =>
      w.array(2).uint(0).array(2).uint(2)
      inner(w)
    }
    Vector[CborOut => Unit](
      _.array(0),
      _.array(1).uint(2),
      _.array(2).uint(0).uint(0),
      _.array(2).uint(1).uint(0),
      _.uint(0)
    ).foreach(inner =>
      assert(decode(query(inner)) match {
        case Left(NtcQuery.Error.Arity(_, _, _)) | Left(NtcQuery.Error.ExpectedArray(_)) |
            Left(NtcQuery.Error.UnknownTag(_, _)) =>
          true
        case _ => false
      })
    )
    // The outer constructor arities are exact, too (including QueryIfCurrent).
    Vector(
      "82008100",
      "820082018100",
      "8200840181000600",
      "82008102",
      "82008302810000",
      "82008100",
      "820083008206810000"
    ).foreach { raw =>
      assert(
        decode(Bytes.fromHex(raw).fold(e => fail(e.message), identity)) match {
          case Left(NtcQuery.Error.Constructor(_, _, _)) => true
          case _                                         => false
        },
        raw
      )
    }
  }

  test("semantic result types prevent cross-query answer mixing at compile time") {
    val wrongCommittee = compileErrors(
      """
      import xyz.kd5ujc.scarab.node.ntc.{BlockQuery, LeiosCommitteeResult, PoolDelegators}
      import xyz.kd5ujc.scarab.ledger.state.Conway
      def wrong: BlockQuery[Conway, LeiosCommitteeResult] =
        BlockQuery.GetStakePoolState[Conway](None, PoolDelegators.Omitted)
      """
    )
    val wrongPeerKind = compileErrors(
      """
      import xyz.kd5ujc.scarab.node.ntc.{BlockQuery, LedgerPeerKind, PeerSnapshotQueries}
      import xyz.kd5ujc.scarab.ledger.state.Conway
      def wrong: BlockQuery[Conway, PeerSnapshotQueries.LegacyPeerSnapshot] =
        BlockQuery.GetLedgerPeerSnapshot[Conway](LedgerPeerKind.All)
      """
    )
    val wrongReward = compileErrors(
      """
      import xyz.kd5ujc.scarab.node.ntc.{BlockQuery, RewardQueries}
      import xyz.kd5ujc.scarab.ledger.state.Conway
      def wrong: BlockQuery[Conway, RewardQueries.NonMyopicMemberRewardsResult] =
        BlockQuery.GetRewardInfoPools[Conway]()
      """
    )
    val wrongEraPParams = compileErrors(
      """
      import xyz.kd5ujc.scarab.node.ntc.BlockQuery
      import xyz.kd5ujc.scarab.ledger.era.PParams
      import xyz.kd5ujc.scarab.ledger.state.{Babbage, Conway}
      def wrong: BlockQuery[Conway, PParams[Babbage]] =
        BlockQuery.GetCurrentPParams[Conway]()
      """
    )
    val wrongProposed = compileErrors(
      """
      import xyz.kd5ujc.scarab.node.ntc.BlockQuery
      import xyz.kd5ujc.scarab.ledger.state.Conway
      def wrong: BlockQuery[Conway, Unit] =
        BlockQuery.GetProposedPParamsUpdates[Conway]()
      """
    )
    val wrongLegacyPoolDistr = compileErrors(
      """
      import xyz.kd5ujc.scarab.node.ntc.{BlockQuery, QueryAnswers}
      import xyz.kd5ujc.scarab.ledger.state.Conway
      def wrong: BlockQuery[Conway, QueryAnswers.PoolShares] =
        BlockQuery.GetPoolDistr[Conway](None)
      """
    )
    val wrongLegacyStakeDistr = compileErrors(
      """
      import xyz.kd5ujc.scarab.node.ntc.{BlockQuery, QueryAnswers}
      import xyz.kd5ujc.scarab.ledger.state.Conway
      def wrong: BlockQuery[Conway, QueryAnswers.PoolShares] =
        BlockQuery.GetStakeDistribution[Conway]()
      """
    )
    val wrongCurrentPoolDistr = compileErrors(
      """
      import xyz.kd5ujc.scarab.node.ntc.{BlockQuery, QueryAnswers}
      import xyz.kd5ujc.scarab.ledger.state.Conway
      def wrong: BlockQuery[Conway, QueryAnswers.LegacyPoolDistribution] =
        BlockQuery.GetPoolDistr2[Conway](None)
      """
    )
    val wrongChainDepTPraos = compileErrors(
      """
      import xyz.kd5ujc.scarab.node.ntc.BlockQuery
      import xyz.kd5ujc.scarab.consensus.state.TPraosState
      import xyz.kd5ujc.scarab.ledger.state.Conway
      def wrong: BlockQuery[Conway, TPraosState] =
        BlockQuery.DebugChainDepState[Conway]()
      """
    )
    val wrongChainDepPraos = compileErrors(
      """
      import xyz.kd5ujc.scarab.node.ntc.BlockQuery
      import xyz.kd5ujc.scarab.consensus.state.PraosState
      import xyz.kd5ujc.scarab.ledger.state.Alonzo
      def wrong: BlockQuery[Alonzo, PraosState] =
        BlockQuery.DebugChainDepState[Alonzo]()
      """
    )
    val wrongChainDepPraos2 = compileErrors(
      """
      import xyz.kd5ujc.scarab.node.ntc.BlockQuery
      import xyz.kd5ujc.scarab.consensus.Praos2
      import xyz.kd5ujc.scarab.ledger.state.Conway
      def wrong: BlockQuery[Conway, Praos2.State] =
        BlockQuery.DebugChainDepState[Conway]()
      """
    )
    val wrongStakePools = compileErrors(
      """
      import xyz.kd5ujc.scarab.codec.Bytes
      import xyz.kd5ujc.scarab.node.ntc.BlockQuery
      import xyz.kd5ujc.scarab.ledger.state.Conway
      def wrong: BlockQuery[Conway, Vector[Bytes]] =
        BlockQuery.GetStakePools[Conway]()
      """
    )
    assert(wrongCommittee.contains("Found:"), wrongCommittee)
    assert(wrongPeerKind.contains("Found:"), wrongPeerKind)
    assert(wrongReward.contains("Found:"), wrongReward)
    assert(wrongEraPParams.contains("Found:"), wrongEraPParams)
    assert(wrongProposed.contains("Found:"), wrongProposed)
    assert(wrongLegacyPoolDistr.contains("Found:"), wrongLegacyPoolDistr)
    assert(wrongLegacyStakeDistr.contains("Found:"), wrongLegacyStakeDistr)
    assert(wrongCurrentPoolDistr.contains("Found:"), wrongCurrentPoolDistr)
    assert(wrongChainDepTPraos.contains("Found:"), wrongChainDepTPraos)
    assert(wrongChainDepPraos.contains("Found:"), wrongChainDepPraos)
    assert(wrongChainDepPraos2.contains("Found:"), wrongChainDepPraos2)
    assert(wrongStakePools.contains("Found:"), wrongStakePools)
  }

  test("repeated local-state queries on one QueryView reuse cached EraFacts derivations") {
    import java.util.concurrent.atomic.AtomicInteger
    import cats.data.NonEmptyVector
    import xyz.kd5ujc.scarab.consensus.{BlockRef, ConsensusExtras}
    import xyz.kd5ujc.scarab.consensus.state.{
      EraSummary,
      MirrorProvenance,
      Placement,
      ProtocolState
    }
    import xyz.kd5ujc.scarab.ledger.{PlutusStats, Utxo}
    import xyz.kd5ujc.scarab.ledger.state.{
      Conway,
      ConwayCertState,
      ConwayGovState,
      LedgerScalars,
      NewEpochState,
      PoolDistr,
      ShelleyBasedEra,
      SlotNo,
      SnapShots,
      WithOrigin
    }
    import xyz.kd5ujc.scarab.node.read.{ChainRead, EraRead, InEra, Read}
    import xyz.kd5ujc.scarab.protocol.{Era, NtcVersion}

    val (_, baseState, point, blockNo) =
      NtcGolden.subjects.find(_._1 == "rich").getOrElse(fail("no rich subject"))
    val baseRead = ChainRead[xyz.kd5ujc.scarab.consensus.state.MirrorState]
    val innerInEra = baseRead
      .ledger(baseState)(None)
      .toOption
      .flatten
      .getOrElse(fail("expected Shelley ledger state"))
    val innerConway: EraRead[Conway] = innerInEra match
      case InEra.Of(ShelleyBasedEra.SConway, l) => l
      case other                                => fail(s"expected Conway ledger state, got $other")

    val certReads = new AtomicInteger(0)
    val nesReads = new AtomicInteger(0)
    val pdReads = new AtomicInteger(0)
    val govReads = new AtomicInteger(0)
    val countingEraRead = new EraRead[Conway]:
      def era: ShelleyBasedEra[Conway] = innerConway.era
      def epoch = innerConway.epoch
      def scalars: Read[LedgerScalars] = innerConway.scalars
      def params = innerConway.params
      def utxo = innerConway.utxo
      def accountCount = innerConway.accountCount
      def poolCount = innerConway.poolCount
      def delegationCount = innerConway.delegationCount
      def leaderPools(nextEpoch: Boolean) = innerConway.leaderPools(nextEpoch)
      def forecastParams(globals: xyz.kd5ujc.scarab.ledger.rules.Globals, slot: BigInt) =
        innerConway.forecastParams(globals, slot)
      def definiteUpdateMajor = innerConway.definiteUpdateMajor
      def genDelegsAt(slot: BigInt) = innerConway.genDelegsAt(slot)
      def cert: Read[ConwayCertState] =
        certReads.incrementAndGet()
        innerConway.cert
      def gov: Read[ConwayGovState] =
        govReads.incrementAndGet()
        innerConway.gov
      def instantStake = innerConway.instantStake
      def ppup = innerConway.ppup
      def pulsed = innerConway.pulsed
      def rewardsDue = innerConway.rewardsDue
      def nes: Read[NewEpochState[Conway]] =
        nesReads.incrementAndGet()
        innerConway.nes
      def snapshots: Read[SnapShots] = innerConway.snapshots
      def pd: Read[PoolDistr] =
        pdReads.incrementAndGet()
        innerConway.pd

    final case class CountingState(underlying: xyz.kd5ujc.scarab.consensus.state.MirrorState)
    given ChainRead[CountingState] with
      extension (s: CountingState)
        def era: Era = baseRead.era(s.underlying)
        def provenance: MirrorProvenance = baseRead.provenance(s.underlying)
        def ledgerEpoch: BigInt = baseRead.ledgerEpoch(s.underlying)
        def tipSlot: WithOrigin[SlotNo] = baseRead.tipSlot(s.underlying)
        def tipBlock: Option[BlockRef] = baseRead.tipBlock(s.underlying)
        def protocol: ProtocolState = baseRead.protocol(s.underlying)
        def afterVoting: Long = baseRead.afterVoting(s.underlying)
        def consensus: ConsensusExtras = baseRead.consensus(s.underlying)
        def plutus: PlutusStats = baseRead.plutus(s.underlying)
        def utxo: Utxo = baseRead.utxo(s.underlying)
        def ledger(at: Option[BlockRef]): Read[Option[InEra]] =
          Right(Some(InEra.Of(ShelleyBasedEra.SConway, countingEraRead)))
        def summary(placement: Placement): NonEmptyVector[EraSummary] =
          baseRead.summary(s.underlying)(placement)

    val view = QueryView(point, blockNo, CountingState(baseState))
    val qDeleg = NtcQuery.IfCurrent(
      ShelleyBasedEra.SConway,
      BlockQuery.GetFilteredDelegationsAndRewardAccounts(Set.empty)
    )
    val qDeposits = NtcQuery.IfCurrent(
      ShelleyBasedEra.SConway,
      BlockQuery.GetStakeDelegDeposits(Set.empty)
    )
    assert(
      QueryAnswers.answerOrWhy(NtcGolden.queryEnv, view, Map.empty, qDeleg, NtcVersion.V23).isRight
    )
    assert(
      QueryAnswers
        .answerOrWhy(NtcGolden.queryEnv, view, Map.empty, qDeposits, NtcVersion.V23)
        .isRight
    )
    assertEquals(certReads.get(), 1)

    val qDist = NtcQuery.IfCurrent(ShelleyBasedEra.SConway, BlockQuery.GetStakeDistribution2())
    val qInfo = NtcQuery.IfCurrent(ShelleyBasedEra.SConway, BlockQuery.GetRewardInfoPools())
    assert(
      QueryAnswers.answerOrWhy(NtcGolden.queryEnv, view, Map.empty, qDist, NtcVersion.V23).isRight
    )
    assert(
      QueryAnswers.answerOrWhy(NtcGolden.queryEnv, view, Map.empty, qInfo, NtcVersion.V23).isRight
    )
    assertEquals(nesReads.get(), 1)

    val qPeerLegacy =
      NtcQuery.IfCurrent(ShelleyBasedEra.SConway, BlockQuery.GetLedgerPeerSnapshotLegacy())
    val qPeerSnapshot = NtcQuery.IfCurrent(
      ShelleyBasedEra.SConway,
      BlockQuery.GetLedgerPeerSnapshot(LedgerPeerKind.All)
    )
    assert(
      QueryAnswers
        .answerOrWhy(NtcGolden.queryEnv, view, Map.empty, qPeerLegacy, NtcVersion.V23)
        .isRight
    )
    assert(
      QueryAnswers
        .answerOrWhy(NtcGolden.queryEnv, view, Map.empty, qPeerSnapshot, NtcVersion.V23)
        .isRight
    )
    assertEquals(pdReads.get(), 1)
    assertEquals(certReads.get(), 1)

    val qCurrentPParams =
      NtcQuery.IfCurrent(ShelleyBasedEra.SConway, BlockQuery.GetCurrentPParams())
    val qGov = NtcQuery.IfCurrent(ShelleyBasedEra.SConway, BlockQuery.GetGovState())
    val qConst = NtcQuery.IfCurrent(ShelleyBasedEra.SConway, BlockQuery.GetConstitution())
    assert(
      QueryAnswers
        .answerOrWhy(NtcGolden.queryEnv, view, Map.empty, qCurrentPParams, NtcVersion.V23)
        .isRight
    )
    assert(
      QueryAnswers.answerOrWhy(NtcGolden.queryEnv, view, Map.empty, qGov, NtcVersion.V23).isRight
    )
    assert(
      QueryAnswers.answerOrWhy(NtcGolden.queryEnv, view, Map.empty, qConst, NtcVersion.V23).isRight
    )
    assertEquals(govReads.get(), 1)
  }

  test("GetCurrentPParams retains typed PParamsError cause when stored parameters are invalid") {
    import cats.data.NonEmptyVector
    import xyz.kd5ujc.scarab.consensus.{BlockRef, ConsensusExtras}
    import xyz.kd5ujc.scarab.consensus.state.{
      EraSummary,
      MirrorProvenance,
      Placement,
      ProtocolState
    }
    import xyz.kd5ujc.scarab.ledger.{DecodeField, PlutusStats, Utxo}
    import xyz.kd5ujc.scarab.ledger.era.PParamsError
    import xyz.kd5ujc.scarab.ledger.state.{
      Conway,
      ConwayCertState,
      ConwayGovState,
      LedgerScalars,
      NewEpochState,
      PoolDistr,
      ShelleyBasedEra,
      SlotNo,
      SnapShots,
      WithOrigin
    }
    import xyz.kd5ujc.scarab.node.read.{ChainRead, EraRead, InEra, Read}
    import xyz.kd5ujc.scarab.protocol.{Era, NtcVersion}

    val (_, baseState, point, blockNo) =
      NtcGolden.subjects.find(_._1 == "rich").getOrElse(fail("no rich subject"))
    val baseRead = ChainRead[xyz.kd5ujc.scarab.consensus.state.MirrorState]
    val innerConway: EraRead[Conway] = baseRead
      .ledger(baseState)(None)
      .toOption
      .flatten
      .getOrElse(fail("expected Shelley ledger state")) match
      case InEra.Of(ShelleyBasedEra.SConway, l) => l
      case other                                => fail(s"expected Conway ledger state, got $other")

    val invalidEraRead = new EraRead[Conway]:
      def era: ShelleyBasedEra[Conway] = innerConway.era
      def epoch = innerConway.epoch
      def scalars: Read[LedgerScalars] = innerConway.scalars
      def params = innerConway.params.copy(minFeeA = BigInt(-1))
      def utxo = innerConway.utxo
      def accountCount = innerConway.accountCount
      def poolCount = innerConway.poolCount
      def delegationCount = innerConway.delegationCount
      def leaderPools(nextEpoch: Boolean) = innerConway.leaderPools(nextEpoch)
      def forecastParams(globals: xyz.kd5ujc.scarab.ledger.rules.Globals, slot: BigInt) =
        innerConway.forecastParams(globals, slot)
      def definiteUpdateMajor = innerConway.definiteUpdateMajor
      def genDelegsAt(slot: BigInt) = innerConway.genDelegsAt(slot)
      def cert: Read[ConwayCertState] = innerConway.cert
      def gov: Read[ConwayGovState] =
        innerConway.gov.map(g => g.copy(curPParams = g.curPParams.copy(minFeeA = BigInt(-1))))
      def instantStake = innerConway.instantStake
      def ppup = innerConway.ppup
      def pulsed = innerConway.pulsed
      def rewardsDue = innerConway.rewardsDue
      def nes: Read[NewEpochState[Conway]] = innerConway.nes
      def snapshots: Read[SnapShots] = innerConway.snapshots
      def pd: Read[PoolDistr] = innerConway.pd

    final case class InvalidState(underlying: xyz.kd5ujc.scarab.consensus.state.MirrorState)
    given ChainRead[InvalidState] with
      extension (s: InvalidState)
        def era: Era = baseRead.era(s.underlying)
        def provenance: MirrorProvenance = baseRead.provenance(s.underlying)
        def ledgerEpoch: BigInt = baseRead.ledgerEpoch(s.underlying)
        def tipSlot: WithOrigin[SlotNo] = baseRead.tipSlot(s.underlying)
        def tipBlock: Option[BlockRef] = baseRead.tipBlock(s.underlying)
        def protocol: ProtocolState = baseRead.protocol(s.underlying)
        def afterVoting: Long = baseRead.afterVoting(s.underlying)
        def consensus: ConsensusExtras = baseRead.consensus(s.underlying)
        def plutus: PlutusStats = baseRead.plutus(s.underlying)
        def utxo: Utxo = baseRead.utxo(s.underlying)
        def ledger(at: Option[BlockRef]): Read[Option[InEra]] =
          Right(Some(InEra.Of(ShelleyBasedEra.SConway, invalidEraRead)))
        def summary(placement: Placement): NonEmptyVector[EraSummary] =
          baseRead.summary(s.underlying)(placement)

    val view = QueryView(point, blockNo, InvalidState(baseState))
    val q = NtcQuery.IfCurrent(ShelleyBasedEra.SConway, BlockQuery.GetCurrentPParams())
    assertEquals(
      QueryAnswers.answerOrWhy(NtcGolden.queryEnv, view, Map.empty, q, NtcVersion.V23),
      Left(Unanswered.InvalidPParams(PParamsError.OutOfRange(DecodeField.MinFeeA, BigInt(-1))))
    )
  }
