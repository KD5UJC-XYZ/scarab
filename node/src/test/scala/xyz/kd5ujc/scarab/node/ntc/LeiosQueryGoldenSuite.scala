// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node.ntc

import xyz.kd5ujc.scarab.ledger.state.{Dijkstra, ShelleyBasedEra}
import munit.FunSuite
import java.nio.file.{Files, Path}
import scala.jdk.CollectionConverters.*
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.ledger.Credential
import xyz.kd5ujc.scarab.protocol.{NtcVersion, StateLayout}

/** The reference's own query encodings at the rc-2026w48 consensus pin: every `Query_Dijkstra_*`
  * and `TopLevelQuery_*` file of `ouroboros-consensus-cardano/golden/cardano/QueryVersion3/
  * CardanoNodeToClientVersion19` (ouroboros-consensus e22007791db8, the only version the w48 node
  * negotiates, `NodeToClientV_23`), read by a session of the Leios build at version 23. A
  * `Query_<era>_*` file holds the hard-fork block query (`[0, [era, q]]`, `QueryIfCurrent`); the
  * session reads it inside the top-level `BlockQuery`, `[0, _]`. The w48 node has no file for
  * `GetStakePoolState` and `GetLeiosCommittee`: its `blockQueryIsSupportedOnVersion` holds both to
  * a version above `ShelleyNodeToClientVersion16` (`Shelley/Ledger/Query.hs:514-515`), which no
  * version reaches, while its `decodeShelleyQuery` reads them still (`:901-905`); their reading is
  * [[LeiosQueryTableSuite]]'s. W49a removes that version guard for both queries
  * (ouroboros-consensus 9a86feebb6e95625f5f0acf8d60a82a989ead3a4,
  * `Shelley/Ledger/Query.hs:514-515`). This comparison is from source. The fixtures below come from
  * W48. The separate W49 corpus at d6856cd1 includes standalone and hard-fork requests across eras.
  * The W49a client comparison is recorded in docs/compatibility/node-to-client.md.
  */
class LeiosQueryGoldenSuite extends FunSuite:
  import BlockQuery.*

  private def hex(s: String): Bytes = Bytes.fromHex(s).fold(e => fail(e.toString), identity)

  private def leios(raw: Bytes) = NtcQuery.decode(raw, StateLayout.Leios, NtcVersion.V23)

  /** A session of the Leios build at version 24 (`CardanoNodeToClientVersion20`), whose query files
    * at rc-2026w50 and rc-2026w51 (ouroboros-consensus e77b540d, ee9649b0) are byte for byte those
    * of `CardanoNodeToClientVersion19` and `ShelleyNodeToClientVersion15` at d6856cd1, the corpus
    * below.
    */
  private def leios24(raw: Bytes) = NtcQuery.decode(raw, StateLayout.Leios, NtcVersion.V24)

  private val scriptHash = "e0a714319812c3f773ba04ec5d6b3ffcd5aad85006805b047b082541"
  private val member = "a646474b8f5431261506b6c273d307c7569a4eb6c96b42dd4a29520a"

  /** The file's name, its bytes and the query they are. */
  private val dijkstra: Vector[(String, String, BlockQuery[Dijkstra, ?])] = Vector(
    ("DebugChainDepState", "82008207810d", DebugChainDepState[Dijkstra]()),
    ("DebugEpochState", "820082078108", DebugEpochState[Dijkstra]()),
    ("DebugNewEpochState", "82008207810c", DebugNewEpochState[Dijkstra]()),
    ("GetAccountState", "8200820781181d", GetAccountState[Dijkstra]()),
    (
      "GetAllLedgerPeerSnapshot",
      "8200820782182200",
      GetLedgerPeerSnapshot[Dijkstra](LedgerPeerKind.All)
    ),
    (
      "GetBigLedgerPeerSnapshot",
      "8200820782182201",
      GetLedgerPeerSnapshot[Dijkstra](LedgerPeerKind.Big)
    ),
    ("GetCBOR", "8200820782098100", GetCBOR(GetLedgerTip[Dijkstra]())),
    (
      "GetCommitteeMembersState",
      "8200820784181bd9010280d9010280d9010280",
      GetCommitteeMembersState[Dijkstra](Set.empty, Set.empty, Set.empty)
    ),
    ("GetConstitution", "820082078117", GetConstitution[Dijkstra]()),
    ("GetCurrentPParams", "820082078103", GetCurrentPParams[Dijkstra]()),
    ("GetDRepDelegations", "82008207821827d9010280", GetDRepDelegations[Dijkstra](Set.empty)),
    ("GetDRepStakeDistr", "8200820782181ad9010280", GetDRepStakeDistr[Dijkstra](Set.empty)),
    ("GetDRepState", "82008207821819d9010280", GetDRepState[Dijkstra](Set.empty)),
    ("GetEpochNo", "820082078101", GetEpochNo[Dijkstra]()),
    (
      "GetFilteredDelegationsAndRewardAccounts",
      "82008207820ad9010280",
      GetFilteredDelegationsAndRewardAccounts[Dijkstra](Set.empty)
    ),
    (
      "GetFilteredVoteDelegatees",
      "8200820782181cd9010280",
      GetFilteredVoteDelegatees[Dijkstra](Set.empty)
    ),
    ("GetFuturePParams", "82008207811821", GetFuturePParams[Dijkstra]()),
    ("GetGenesisConfig", "82008207810b", GetGenesisConfig[Dijkstra]()),
    ("GetGovState", "82008207811818", GetGovState[Dijkstra]()),
    ("GetLedgerTip", "820082078100", GetLedgerTip[Dijkstra]()),
    ("GetMaxMajorProtocolVersion", "82008207811826", GetMaxMajorProtocolVersion[Dijkstra]()),
    (
      "GetNonMyopicMemberRewards",
      "820082078202d901028382001864820182015" + "81c" + scriptHash + "82018200581c" + member,
      GetNonMyopicMemberRewards[Dijkstra](
        Vector(
          Left(BigInt(100)),
          Right(Credential.Script(hex(scriptHash))),
          Right(Credential.Key(hex(member)))
        )
      )
    ),
    ("GetPoolDistr2", "8200820782182480", GetPoolDistr2[Dijkstra](None)),
    ("GetPoolState", "82008207821380", GetPoolState[Dijkstra](None)),
    ("GetProposals", "8200820782181fd9010280", GetProposals[Dijkstra](Set.empty)),
    ("GetRatifyState", "82008207811820", GetRatifyState[Dijkstra]()),
    ("GetRewardInfoPools", "820082078112", GetRewardInfoPools[Dijkstra]()),
    ("GetRewardProvenance", "82008207810e", GetRewardProvenance[Dijkstra]()),
    ("GetSPOStakeDistr", "8200820782181ed9010280", GetSPOStakeDistr[Dijkstra](Set.empty)),
    ("GetStakeDelegDeposits", "820082078216d9010280", GetStakeDelegDeposits[Dijkstra](Set.empty)),
    ("GetStakeDistribution2", "82008207811825", GetStakeDistribution2[Dijkstra]()),
    ("GetStakePoolParams", "820082078211d9010280", GetStakePoolParams[Dijkstra](Set.empty)),
    ("GetStakePools", "820082078110", GetStakePools[Dijkstra]()),
    ("GetStakeSnapshots", "82008207821480", GetStakeSnapshots[Dijkstra](None)),
    ("GetUTxOByAddress", "820082078206d9010280", GetUTxOByAddress[Dijkstra](Set.empty)),
    ("GetUTxOByTxIn", "82008207820fd9010280", GetUTxOByTxIn[Dijkstra](Set.empty)),
    ("GetUTxOWhole", "820082078107", GetUTxOWhole[Dijkstra]()),
    (
      "QueryStakePoolDefaultVote",
      "82008207821823581c" + scriptHash,
      QueryStakePoolDefaultVote[Dijkstra](hex(scriptHash))
    )
  )

  test("every Dijkstra block query file of the w48 node reads as its query") {
    assertEquals(dijkstra.size, 38)
    dijkstra.foreach { (file, bytes, query) =>
      assertEquals(
        leios(hex("8200" + bytes)),
        Right(NtcQuery.IfCurrent(ShelleyBasedEra.SDijkstra, query)),
        s"Query_Dijkstra_$file"
      )
    }
  }

  test("the top-level query files of the w48 node read as their queries") {
    Vector(
      ("GetSystemStart", "8101", NtcQuery.SystemStart),
      ("GetChainBlockNo", "8102", NtcQuery.ChainBlockNo),
      ("GetChainPoint", "8103", NtcQuery.ChainPoint)
    ).foreach { (file, bytes, query) =>
      assertEquals(leios(hex(bytes)), Right(query), s"TopLevelQuery_$file")
    }
  }

  test("W49 QueryVersion3 requests decode under the negotiated Cardano19 era bindings") {
    corpus(leios)
  }

  test("the same requests, the w51 Cardano20 files, decode alike at version 24") {
    corpus(leios24)
  }

  private def corpus(leios: Bytes => Either[NtcQuery.Error, NtcQuery]): Unit = {
    val directory = Path.of("fixtures", "reference", "consensus-w49-goldens")
    val cases = Files.readAllLines(directory.resolve("queries.tsv")).asScala.toVector.drop(1)
    val blockQueries = dijkstra.map((name, _, query) => name -> query).toMap
    val topLevel = Map(
      "GetSystemStart" -> NtcQuery.SystemStart,
      "GetChainBlockNo" -> NtcQuery.ChainBlockNo,
      "GetChainPoint" -> NtcQuery.ChainPoint
    )
    assertEquals(cases.size, 253)
    cases.foreach { row =>
      val columns = row.split('\t')
      val path = Path.of(columns(0))
      val file = path.getFileName.toString
      val raw = hex(columns(1))
      if file.startsWith("TopLevelQuery_") then
        assertEquals(leios(raw), Right(topLevel(file.stripPrefix("TopLevelQuery_"))), path.toString)
      else
        val parts = file.split('_')
        val wrapped = parts.length == 3
        val era = if wrapped then parts(1) else "Shelley"
        val query = blockQueries(parts.last)
        // A standalone Shelley golden contains only the ledger query. On the Cardano wire its
        // EraNodeToClientEnabled binding wraps it in QueryIfCurrent Shelley and BlockQuery.
        val full = if wrapped then hex("8200") ++ raw else hex("820082008201") ++ raw
        val predatesConway = Set("Shelley", "Allegra", "Mary", "Alonzo", "Babbage").contains(era)
        // W49 publishes these pre-Conway encodings, but the server requires the Conway
        // dictionary for tag 33 (ouroboros-consensus d6856cd1 Shelley/Ledger/Query.hs:845-848,886).
        if parts.last == "GetFuturePParams" && predatesConway then
          assertEquals(leios(full), Left(NtcQuery.Error.ConwayOnly(33)), path.toString)
        else
          leios(full) match
            case Right(NtcQuery.IfCurrent(witness, decoded)) =>
              assertEquals(QueryEra.ofShelley(witness).name, era, path.toString)
              assertEquals[BlockQuery[?, ?], BlockQuery[?, ?]](decoded, query, path.toString)
            case other => fail(s"$path: $other")
    }
  }
