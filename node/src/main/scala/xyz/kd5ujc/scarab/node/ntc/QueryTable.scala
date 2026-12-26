// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node.ntc

import xyz.kd5ujc.scarab.protocol.{NtcVersion, ReferenceBuild, StateLayout}

/** The ledger queries a session reads, by the reference whose decoder of queries it follows
  * (`decodeShelleyQuery`). The build the node mirrors and the negotiated node-to-client version
  * select it ([[QueryTable.of]]).
  */
enum QueryTable:
  /** ouroboros-consensus 82ecba32 (`Shelley/Ledger/Query.hs:944-998`): tags 0 to 39, the
    * one-element `[34]` among them.
    */
  case Node11_1

  /** ouroboros-consensus 2416493b (`Shelley/Ledger/Query.hs:838-922`): tags 4, 5 and 21 and the
    * one-element `[34]` removed (`CHANGELOG.md:141-148`), `GetStakePoolState` (40) and
    * `GetLeiosCommittee` (41) added
    * (`changelog.d/20261015_142428_jasataco_query_get_stake_pool_state.md`,
    * `changelog.d/20261016_120000_sebastian.nagel_leios_queries.md`).
    */
  case Leios

  /** ouroboros-consensus 88ae3dbc (`Shelley/Ledger/Query.hs:810-889`), cardano-node 11.2.4's:
    * 11.1's table without tags 4, 5 and 21, and with `GetLedgerPeerSnapshot` only with its peer
    * kind (`:875-883`); every other leaf read as 11.1's decoder reads it. What a session of the
    * 11.2 build reads at version 23, the only version 11.2.4 defines (#924's decision of
    * 2026-11-15); [[of]] selects it for the 11.2 layout at that version.
    */
  case Node11_2

  /** ouroboros-consensus ea09ca5b, cardano-node 12.0.0's: its query module is the Leios build's,
    * byte for byte (`Shelley/Ledger/Query.hs`), so it reads what [[Leios]] reads. Three replies
    * differ (`GetLeiosCommittee`, `GetPoolDistr2` and `GetStakeDistribution2`), which are still
    * written as the Leios build writes them (#1979).
    */
  case Node12

  /** The reference build whose query table this is. */
  def build: ReferenceBuild = this match
    case Node11_1 => ReferenceBuild.Release11_1
    case Node11_2 => ReferenceBuild.Release11_2
    case Leios    => ReferenceBuild.Leios
    case Node12   => ReferenceBuild.Release12_0

object QueryTable:
  /** The table of a session of the build whose layout is `layout`, at `version`. The 11.1 build
    * reads its own at every version. The Leios build negotiates versions 23 and 24
    * (`supportedNodeToClientVersions`, ouroboros-consensus ee9649b0
    * `ouroboros-consensus-cardano/src/ouroboros-consensus-cardano/Ouroboros/Consensus/Cardano/Node.hs:352-355`),
    * whose decoder of queries is the same (`decodeShelleyQuery` takes no version); the node offers
    * 16 to 22 beside them under that build too, and a session at one of them reads as the 11.1
    * build reads it at that version, an approved Deviation (docs/decisions.md, #826, 2026-11-18)
    * like 11.2.1's (#1002). The 11.2 build reads [[Node11_2]] at version 23, the only version
    * 11.2.4 defines, and 16 to 22 as the Leios build does; it never negotiates 24
    * ([[xyz.kd5ujc.scarab.protocol.NtcVersionTable.Release]]), which reads as its 23.
    */
  def of(layout: StateLayout, version: NtcVersion): QueryTable = layout match
    case StateLayout.Node11_1 => Node11_1
    case StateLayout.Leios =>
      version match
        case NtcVersion.V23 | NtcVersion.V24 => Leios
        case NtcVersion.V16 | NtcVersion.V17 | NtcVersion.V18 | NtcVersion.V19 | NtcVersion.V20 |
            NtcVersion.V21 | NtcVersion.V22 =>
          Node11_1
    case StateLayout.Node12 =>
      version match
        case NtcVersion.V23 | NtcVersion.V24 => Node12
        case NtcVersion.V16 | NtcVersion.V17 | NtcVersion.V18 | NtcVersion.V19 | NtcVersion.V20 |
            NtcVersion.V21 | NtcVersion.V22 =>
          Node11_1
    case StateLayout.Node11_2 =>
      version match
        case NtcVersion.V23 | NtcVersion.V24 => Node11_2
        case NtcVersion.V16 | NtcVersion.V17 | NtcVersion.V18 | NtcVersion.V19 | NtcVersion.V20 |
            NtcVersion.V21 | NtcVersion.V22 =>
          Node11_1
