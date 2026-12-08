// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node.ntc

import xyz.kd5ujc.scarab.node.RecordedLeiosSetup
import cats.data.NonEmptyVector
import java.nio.file.{Files, Path}
import munit.FunSuite
import scala.jdk.CollectionConverters.*
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.consensus.{BlockRef, ConsensusExtras}
import xyz.kd5ujc.scarab.consensus.state.{
  EraSummary,
  MirrorClock,
  MirrorProvenance,
  MirrorState,
  Placement,
  ProtocolState
}
import xyz.kd5ujc.scarab.ledger.{Block, Credential, PlutusStats, Utxo}
import xyz.kd5ujc.scarab.ledger.rules.{Globals, Translate}
import xyz.kd5ujc.scarab.ledger.state.{
  Conway,
  Dijkstra,
  EraTag,
  NewEpochState,
  PoolBlsKey,
  ShelleyBasedEra,
  SlotNo,
  WithOrigin
}
import xyz.kd5ujc.scarab.node.MirrorSteps
import xyz.kd5ujc.scarab.node.read.{ChainRead, EraRead, InEra, MirrorEraRead, Read}
import xyz.kd5ujc.scarab.node.read.ChainRead.given
import xyz.kd5ujc.scarab.protocol.{Era, NtcVersion, ReferenceBuild}
import xyz.kd5ujc.scarab.protocol.ChainSync.Point
import xyz.kd5ujc.scarab.storage.haskell.state.ReferenceLayout

/** The pool, stake and distribution queries of a Dijkstra state, asked through the node's answer
  * path ([[QueryAnswers.answerOrWhy]]) of the state the Leios build's devnet chain
  * (`fixtures/dijkstra-devnet`) reaches after its 33 Conway blocks, translated into Dijkstra as the
  * crossing translates it (`Translate.conwayToDijkstra`).
  *
  * A session that reads queries as the Leios build does (version 23, [[QueryTable.Leios]]) gets
  * them in Dijkstra's forms; a session at 16 to 22 under that build, which reads and answers a
  * query as the 11.1 build does (#826), and any session under the 11.1 build get none of them, as
  * that build answers none in Dijkstra. The devnet's pools registered no voting key, so their
  * parameters are the nine items Conway's answer of the state before the crossing has, the
  * reference's own there (the `ntc` and `e2e` comparisons), and the pools and their snapshots are
  * those of that state. The two wallet queries stay unanswered in Dijkstra: there rc-2026w48 ranks
  * pools with their cost and margin raised to the parameters' minima
  * (`Shelley/PoolRank.hs:436-444`, cardano-ledger 2db03976), which the answers do not mirror yet;
  * so do the ledger peer snapshots, as a Dijkstra pool's relays may hold DNS names as chunked text,
  * which the reader of the peers refuses.
  */
class DijkstraPoolSessionSuite extends FunSuite:
  private val devnet = Path.of("fixtures", "dijkstra-devnet")
  private val setup = RecordedLeiosSetup
    .fromConfigFile(devnet.resolve("genesis/config.json"))
    .fold(e => fail(e.message), identity)
  private val praos = setup.praos.copy(forks = setup.praos.forks.copy(maxMajorProtVer = 12))
  private val globals = Globals(setup.globals, praos.geometry)

  private def hex(s: String): Bytes = Bytes.fromHex(s).fold(e => fail(e.message), identity)

  private lazy val conway: NewEpochState[Conway] =
    val blocks = Files
      .readAllLines(devnet.resolve("blocks.tsv"))
      .asScala
      .toVector
      .filter(_.nonEmpty)
      .map(_.split('\t'))
      .filter(_(0) == "7")
      .map { r =>
        val raw = hex(r(4))
        (
          Block.decode(raw, setup.geometry.byron.epochSlots).fold(e => fail(e.message), identity),
          raw
        )
      }
    val crossing: MirrorState = blocks.foldLeft(setup.mirrorStart) { case (state, (block, raw)) =>
      MirrorSteps
        .block(setup, state, block.header, raw, Some(praos))
        .fold(f => fail(s"block ${block.header.blockNo} refused: ${f.reason}"), identity)
    }
    MirrorSteps.ledger(crossing) match
      case Some(i: InEra.Of[e]) =>
        i.era match
          case ShelleyBasedEra.SConway => i.read.nes.fold(e => fail(e.toString), identity)
          case other                   => fail(s"not in Conway: $other")
      case None => fail("no Shelley-based ledger")

  private lazy val dijkstra: NewEpochState[Dijkstra] =
    Translate.conwayToDijkstra(globals, conway).fold(e => fail(e.toString), identity)

  private final case class Native(era: Era, in: InEra)
  private given ChainRead[Native] with
    extension (native: Native)
      def provenance: MirrorProvenance = MirrorProvenance.complete
      def era: Era = native.era
      def ledgerEpoch: BigInt = BigInt(0)
      def tipSlot: WithOrigin[SlotNo] = WithOrigin.Origin
      // These queries read the ledger state only; the genesis state's stands in for the rest.
      def protocol: ProtocolState = setup.mirrorStart.protocol
      def afterVoting: Long = 0L
      def consensus: ConsensusExtras = setup.mirrorStart.consensus
      def plutus: PlutusStats = PlutusStats.zero
      def utxo: Utxo = Utxo.empty
      def summary(placement: Placement): NonEmptyVector[EraSummary] =
        MirrorClock.interpreter(setup.mirrorStart, placement)
      def ledger(at: Option[BlockRef]): Read[Option[InEra]] = Right(Some(native.in))

  private lazy val inDijkstra =
    Native(
      Era.Dijkstra,
      InEra.Of(
        ShelleyBasedEra.SDijkstra,
        new MirrorEraRead(dijkstra)(using ShelleyBasedEra.SDijkstra)
      )
    )
  private lazy val inConway =
    Native(
      Era.Conway,
      InEra.Of(ShelleyBasedEra.SConway, new MirrorEraRead(conway)(using ShelleyBasedEra.SConway))
    )

  private val leios = NtcGolden.queryEnv.copy(reference =
    ReferenceLayout.of(ReferenceBuild.Leios).fold(e => fail(e.message), identity)
  )
  private val eleven = NtcGolden.queryEnv.copy(reference = ReferenceLayout.Release11_1)

  private def asked[E <: EraTag](
      env: QueryEnv,
      state: Native,
      era: ShelleyBasedEra[E],
      q: BlockQuery[E, ?],
      v: NtcVersion
  ) =
    QueryAnswers.answerOrWhy(
      env,
      QueryView(Point.Origin, None, state),
      Map.empty,
      NtcQuery.IfCurrent(era, q),
      v
    )

  private lazy val pools: Set[Bytes] =
    dijkstra.es.ls.cert.pState.stakePools.keysIterator.map(_.bytes).toSet
  private lazy val owner: Credential =
    EraRead.credential(dijkstra.es.ls.cert.pState.stakePools.head._2.accountId)

  private def poolQueries[E <: EraTag]: Vector[BlockQuery[E, ?]] = Vector(
    BlockQuery.GetStakePools[E](),
    BlockQuery.GetStakePoolParams[E](pools),
    BlockQuery.GetPoolState[E](None),
    BlockQuery.GetStakeSnapshots[E](None),
    BlockQuery.GetFilteredDelegationsAndRewardAccounts[E](Set(owner))
  )

  private lazy val answered: Vector[BlockQuery[Dijkstra, ?]] = poolQueries[Dijkstra] ++ Vector(
    BlockQuery.GetStakeDelegDeposits[Dijkstra](Set.empty),
    BlockQuery.GetFilteredVoteDelegatees[Dijkstra](Set(owner)),
    BlockQuery.GetPoolDistr2[Dijkstra](None),
    BlockQuery.GetStakeDistribution2[Dijkstra]()
  )

  test("the devnet's state crosses with its pools, none with a voting key") {
    assert(pools.nonEmpty)
    assert(dijkstra.es.ls.cert.pState.stakePools.values.forall(_.blsKey match
      case PoolBlsKey.Leios(key) => key.isEmpty
      case PoolBlsKey.Node11_1   => false))
    assertEquals(
      conway.es.ls.cert.pState.stakePools.keySet,
      dijkstra.es.ls.cert.pState.stakePools.keySet
    )
  }

  test("a session of the Leios build at version 23 gets each in Dijkstra") {
    answered.foreach { q =>
      assert(
        asked(leios, inDijkstra, ShelleyBasedEra.SDijkstra, q, NtcVersion.V23).isRight,
        q.toString
      )
      assert(
        asked(
          leios,
          inDijkstra,
          ShelleyBasedEra.SDijkstra,
          BlockQuery.GetCBOR(q),
          NtcVersion.V23
        ).isRight,
        q.toString
      )
    }
  }

  test(
    "at 16 to 22 under the Leios build, and under the 11.1 build, none is answered in Dijkstra"
  ) {
    for
      q <- answered
      v <- NtcVersion.All
    do
      if v != NtcVersion.V23 then
        assertEquals(
          asked(leios, inDijkstra, ShelleyBasedEra.SDijkstra, q, v),
          Left(Unanswered.Unsupported),
          s"$q $v"
        )
        assertEquals(
          asked(leios, inDijkstra, ShelleyBasedEra.SDijkstra, BlockQuery.GetCBOR(q), v),
          Left(Unanswered.Unsupported),
          s"GetCBOR($q) $v"
        )
      assertEquals(
        asked(eleven, inDijkstra, ShelleyBasedEra.SDijkstra, q, v),
        Left(Unanswered.Unsupported),
        s"$q $v"
      )
  }

  test("keyless pools, their ids and their snapshots are Conway's answers of the state before") {
    poolQueries[Dijkstra].zip(poolQueries[Conway]).foreach { (dijkstraQuery, conwayQuery) =>
      assertEquals(
        asked(leios, inDijkstra, ShelleyBasedEra.SDijkstra, dijkstraQuery, NtcVersion.V23),
        asked(leios, inConway, ShelleyBasedEra.SConway, conwayQuery, NtcVersion.V23),
        dijkstraQuery.toString
      )
    }
  }

  test("the wallet queries and the ledger peer snapshots stay unanswered in Dijkstra") {
    Vector[BlockQuery[Dijkstra, ?]](
      BlockQuery.GetRewardInfoPools[Dijkstra](),
      BlockQuery.GetNonMyopicMemberRewards[Dijkstra](Vector(Left(BigInt(100)))),
      BlockQuery.GetLedgerPeerSnapshot[Dijkstra](LedgerPeerKind.All),
      BlockQuery.GetLedgerPeerSnapshot[Dijkstra](LedgerPeerKind.Big)
    ).foreach { q =>
      assertEquals(
        asked(leios, inDijkstra, ShelleyBasedEra.SDijkstra, q, NtcVersion.V23),
        Left(Unanswered.Unsupported),
        q.toString
      )
    }
  }
