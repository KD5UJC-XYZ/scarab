// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node.ntc

import munit.FunSuite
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
  * [[LeiosQueryTableSuite]]'s.
  */
class LeiosQueryGoldenSuite extends FunSuite:
  import LedgerQuery.*

  private def hex(s: String): Bytes = Bytes.fromHex(s).fold(e => fail(e.toString), identity)

  private def leios(raw: Bytes) = NtcQuery.decode(raw, StateLayout.Leios, NtcVersion.V23)

  private val scriptHash = "e0a714319812c3f773ba04ec5d6b3ffcd5aad85006805b047b082541"
  private val keyHash = "a646474b8f5431261506b6c273d307c7569a4eb6c96b42dd4a29520a"

  /** The file's name, its bytes and the query they are. */
  private val dijkstra: Vector[(String, String, LedgerQuery)] = Vector(
    ("DebugChainDepState", "82008207810d", DebugChainDepState),
    ("DebugEpochState", "820082078108", DebugEpochState),
    ("DebugNewEpochState", "82008207810c", DebugNewEpochState),
    ("GetAccountState", "8200820781181d", GetAccountState),
    ("GetAllLedgerPeerSnapshot", "8200820782182200", GetLedgerPeerSnapshot(LedgerPeerKind.All)),
    ("GetBigLedgerPeerSnapshot", "8200820782182201", GetLedgerPeerSnapshot(LedgerPeerKind.Big)),
    ("GetCBOR", "8200820782098100", GetCBOR(GetLedgerTip)),
    (
      "GetCommitteeMembersState",
      "8200820784181bd9010280d9010280d9010280",
      GetCommitteeMembersState(Set.empty, Set.empty, Set.empty)
    ),
    ("GetConstitution", "820082078117", GetConstitution),
    ("GetCurrentPParams", "820082078103", GetCurrentPParams),
    ("GetDRepDelegations", "82008207821827d9010280", GetDRepDelegations(Set.empty)),
    ("GetDRepStakeDistr", "8200820782181ad9010280", GetDRepStakeDistr(Set.empty)),
    ("GetDRepState", "82008207821819d9010280", GetDRepState(Set.empty)),
    ("GetEpochNo", "820082078101", GetEpochNo),
    (
      "GetFilteredDelegationsAndRewardAccounts",
      "82008207820ad9010280",
      GetFilteredDelegationsAndRewardAccounts(Set.empty)
    ),
    ("GetFilteredVoteDelegatees", "8200820782181cd9010280", GetFilteredVoteDelegatees(Set.empty)),
    ("GetFuturePParams", "82008207811821", GetFuturePParams),
    ("GetGenesisConfig", "82008207810b", GetGenesisConfig),
    ("GetGovState", "82008207811818", GetGovState),
    ("GetLedgerTip", "820082078100", GetLedgerTip),
    ("GetMaxMajorProtocolVersion", "82008207811826", GetMaxMajorProtocolVersion),
    (
      "GetNonMyopicMemberRewards",
      "820082078202d901028382001864820182015" + "81c" + scriptHash + "82018200581c" + keyHash,
      GetNonMyopicMemberRewards(
        Vector(
          Left(BigInt(100)),
          Right(Credential.Script(hex(scriptHash))),
          Right(Credential.Key(hex(keyHash)))
        )
      )
    ),
    ("GetPoolDistr2", "8200820782182480", GetPoolDistr2(None)),
    ("GetPoolState", "82008207821380", GetPoolState(None)),
    ("GetProposals", "8200820782181fd9010280", GetProposals(Set.empty)),
    ("GetRatifyState", "82008207811820", GetRatifyState),
    ("GetRewardInfoPools", "820082078112", GetRewardInfoPools),
    ("GetRewardProvenance", "82008207810e", GetRewardProvenance),
    ("GetSPOStakeDistr", "8200820782181ed9010280", GetSPOStakeDistr(Set.empty)),
    ("GetStakeDelegDeposits", "820082078216d9010280", GetStakeDelegDeposits(Set.empty)),
    ("GetStakeDistribution2", "82008207811825", GetStakeDistribution2),
    ("GetStakePoolParams", "820082078211d9010280", GetStakePoolParams(Set.empty)),
    ("GetStakePools", "820082078110", GetStakePools),
    ("GetStakeSnapshots", "82008207821480", GetStakeSnapshots(None)),
    ("GetUTxOByAddress", "820082078206d9010280", GetUTxOByAddress(Set.empty)),
    ("GetUTxOByTxIn", "82008207820fd9010280", GetUTxOByTxIn(Set.empty)),
    ("GetUTxOWhole", "820082078107", GetUTxOWhole),
    (
      "QueryStakePoolDefaultVote",
      "82008207821823581c" + scriptHash,
      QueryStakePoolDefaultVote(hex(scriptHash))
    )
  )

  test("every Dijkstra block query file of the w48 node reads as its query") {
    assertEquals(dijkstra.size, 38)
    dijkstra.foreach { (file, bytes, query) =>
      assertEquals(
        leios(hex("8200" + bytes)),
        Right(NtcQuery.IfCurrent(QueryEra.Dijkstra, query)),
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
