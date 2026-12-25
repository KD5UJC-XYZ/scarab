// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.protocol

/** The node-to-node protocol versions the handshake knows, as the reference's `NodeToNodeVersion`
  * (ouroboros-network `cardano-diffusion/api/lib/Cardano/Network/NodeToNode/Version.hs` 85 to 95,
  * the same at `c5117705` that cardano-node 11.1.3 pins and at `4b3ab766` that the Leios testnet
  * release pins):
  *   - V14: the Plomin hard fork, mandatory on mainnet from 2025-01-29;
  *   - V15: SRV support in the topology (nothing changes on the wire);
  *   - V16: experimental; in the release builds it adds the Peras flag to the version data (the
  *     fifth element, `Version.hs` 187 to 189) and, if both sides set it, the Peras mini-protocols;
  *   - V17: known only to the Leios build's network (ouroboros-network 7732e7ec, rc-2026w49,
  *     `Version.hs:86-97`), where it, not V16, adds the Peras flag ([[NtnVersionTable]]).
  * Which versions a build knows, and which of them carry the Peras flag, is its
  * [[NtnVersionTable]]. [[Handshake]] keeps this domain in its generic wire types. Its Cardano
  * compatibility facade retains integer versions and unknown refusal numbers; a table's
  * `fromNumber` admits logical versions at that boundary.
  */
enum NtnVersion(val number: Int) derives CanEqual:
  case V14 extends NtnVersion(14)
  case V15 extends NtnVersion(15)
  case V16 extends NtnVersion(16)
  case V17 extends NtnVersion(17)

object NtnVersion:
  given Ordering[NtnVersion] = Ordering.by(_.ordinal)

  /** What cardano-node 11.1.3 offers by default: consensus 4.2.1.0 `Cardano/Node.hs` 437 to 456,
    * `latestReleasedNodeVersion = (Just NodeToNodeV_15, Just NodeToClientV_23)`; the versions above
    * it are offered only with `ExperimentalProtocolsEnabled` (`Node.hs` of the diffusion 1152 to
    * 1165, cardano-node `Run.hs` 555 to 565). The Leios build's is the same (ouroboros-consensus
    * a65b396b `Ouroboros/Consensus/Cardano/Node.hs:358`).
    */
  val LatestReleased: NtnVersion = V15

  /** The newest version the release builds implement, the last of [[All]]. */
  lazy val Latest: NtnVersion = NtnVersionTable.Release.latest

  /** Every version the release builds implement, in increasing order ([[NtnVersionTable.Release]]).
    */
  lazy val All: Vector[NtnVersion] = NtnVersionTable.Release.versions

  /** A version of the release builds ([[NtnVersionTable.Release]]). */
  def fromNumber(number: Int): Option[NtnVersion] = NtnVersionTable.Release.fromNumber(number)

  /** A version of any build's table: what a negotiated version number names. */
  def known(number: Int): Option[NtnVersion] = values.find(_.number == number)

  /** The versions up to and including `max`, in increasing order. */
  def upTo(max: NtnVersion): Vector[NtnVersion] =
    values.toVector.takeWhile(_.ordinal <= max.ordinal)

  /** The maximum the release builds offer: the latest release, or the latest version when
    * experimental protocols are enabled.
    */
  def maximum(experimentalProtocols: Boolean): NtnVersion =
    NtnVersionTable.Release.maximum(experimentalProtocols)

/** The node-to-node versions a build's network knows (`NodeToNodeVersion` at its pin, and the
  * consensus's `supportedNodeToNodeVersions`), and the first whose version data carries the Peras
  * flag (`minPerasVersion`, which `isValidNtnVersionDataForVersion` and the version data's codec
  * read). The table is the build's: one binary of the reference has one.
  */
enum NtnVersionTable(val latest: NtnVersion, val perasFrom: NtnVersion) derives CanEqual:
  /** The release builds (11.1, 11.2): versions 14 to 16, the Peras flag from 16 (ouroboros-network
    * c5117705 `Version.hs` 85 to 95, 187 to 189). The Leios build ran this table until rc-2026w48,
    * whose network read version 16 as the 2.0.0.0 release does (ouroboros-network a89cba684).
    */
  case Release extends NtnVersionTable(NtnVersion.V16, NtnVersion.V16)

  /** The Leios build at rc-2026w49: versions 14 to 17 (ouroboros-network 7732e7ec
    * `cardano-diffusion/api/lib/Cardano/Network/NodeToNode/Version.hs:86-111`; ouroboros-consensus
    * a65b396b `Ouroboros/Consensus/Cardano/Node.hs:328-334`), the Peras flag from 17
    * (`minPerasVersion = NodeToNodeV_17`, `Version.hs:158-167`, its codec `:184-234`), so that
    * version 16's data is the four fields of version 14's
    * (`cardano-diffusion/protocols/cddl/specs/handshake-node-to-node-v14.cddl:18-22`). The Leios
    * mini-protocols run from version 16 (`versionHasLeios`, ouroboros-consensus a65b396b
    * `Ouroboros/Consensus/Network/NodeToNode.hs:1670-1672`).
    */
  case Leios extends NtnVersionTable(NtnVersion.V17, NtnVersion.V17)

  /** The versions of this table, every one up to its latest, in increasing order. */
  def versions: Vector[NtnVersion] = NtnVersion.upTo(latest)

  /** The version of this table whose number is `number`. */
  def fromNumber(number: Int): Option[NtnVersion] = versions.find(_.number == number)

  /** Whether version data of `version` carries the Peras flag. */
  def carriesPeras(version: NtnVersion): Boolean = version.ordinal >= perasFrom.ordinal

  /** How this build's side that offers transactions answers a request for more ids than its window
    * holds on a connection of `version` (`txOutboundVersion`): the release builds' network has no
    * other rule than the shared window (ouroboros-network c5117705
    * `ouroboros-network/lib/Ouroboros/Network/TxSubmission/Outbound.hs`, `RequestedTooManyTxids`);
    * the Leios build's answers with what fits its own window from version 16
    * (`cardano-diffusion/lib/Cardano/Network/NodeToNode.hs:389-391`, ouroboros-network 7732e7ec,
    * where rc-2026w48's a89cba684 started it at 17).
    */
  def txOutbound(version: NtnVersion): TxSubmissionPolicy.OutboundVersion = this match
    case Release => TxSubmissionPolicy.OutboundVersion.V1
    case Leios =>
      if version.ordinal >= NtnVersion.V16.ordinal then TxSubmissionPolicy.OutboundVersion.V2
      else TxSubmissionPolicy.OutboundVersion.V1

  /** The maximum this table's build offers: the latest release, or the latest version when
    * experimental protocols are enabled (`limitToLatestReleasedVersion`).
    */
  def maximum(experimentalProtocols: Boolean): NtnVersion =
    if experimentalProtocols then latest else NtnVersion.LatestReleased

/** The node-to-client protocol versions, as the reference's `NodeToClientVersion` as consensus
  * 4.2.1.0 supports them (`supportedNodeToClientVersions`, `Cardano/Node.hs` 444 to 454): 16 to 23,
  * on the wire with bit 15 set, and 24, known only to the Leios build's network from rc-2026w50
  * ([[NtcVersionTable]]). The version data is the same for all (magic and the query flag).
  * LocalStateQuery retains the selected version for the encoding of its results, the one thing the
  * version selects there; `GetCBOR` alone intentionally uses the latest internal result encoding of
  * the build (see docs/compatibility.md).
  */
enum NtcVersion(val number: Int):
  case V16 extends NtcVersion(16)
  case V17 extends NtcVersion(17)
  case V18 extends NtcVersion(18)
  case V19 extends NtcVersion(19)
  case V20 extends NtcVersion(20)
  case V21 extends NtcVersion(21)
  case V22 extends NtcVersion(22)
  case V23 extends NtcVersion(23)
  case V24 extends NtcVersion(24)

object NtcVersion:
  given Ordering[NtcVersion] = Ordering.by(_.ordinal)

  /** `latestReleasedNodeVersion`: node-to-client 23 is the highest released version in every build
    * (the Leios build's too: ouroboros-consensus ee9649b0
    * `ouroboros-consensus-cardano/src/ouroboros-consensus-cardano/Ouroboros/Consensus/Cardano/Node.hs:357`);
    * the versions above it are offered only with `ExperimentalProtocolsEnabled` (cardano-node
    * 644be620 `cardano-node/src/Cardano/Node/Run.hs:592-602`).
    */
  val LatestReleased: NtcVersion = V23

  /** Every version the release builds implement, in increasing order ([[NtcVersionTable.Release]]).
    */
  lazy val All: Vector[NtcVersion] = NtcVersionTable.Release.versions

  /** A version of the release builds ([[NtcVersionTable.Release]]). */
  def fromNumber(number: Int): Option[NtcVersion] = NtcVersionTable.Release.fromNumber(number)

  /** A version of any build's table: what a negotiated version number names. */
  def known(number: Int): Option[NtcVersion] = values.find(_.number == number)

  /** The versions up to and including `max`, in increasing order. */
  def upTo(max: NtcVersion): Vector[NtcVersion] =
    values.toVector.takeWhile(_.ordinal <= max.ordinal)

/** The node-to-client versions a build's network knows (`NodeToClientVersion` at its pin) and its
  * consensus supports (`supportedNodeToClientVersions`). The table is the build's: one binary of
  * the reference has one.
  */
enum NtcVersionTable(val latest: NtcVersion) derives CanEqual:
  /** The release builds (11.1, 11.2): versions 16 to 23 (consensus 4.2.1.0 `Cardano/Node.hs` 444 to
    * 454; ouroboros-consensus 88ae3dbc for 11.2.4). The Leios build ran this table until
    * rc-2026w49.
    */
  case Release extends NtcVersionTable(NtcVersion.V23)

  /** The Leios build from rc-2026w50: version 24 beside 23, mapped to
    * `CardanoNodeToClientVersion20` (ouroboros-network b658ab88
    * `cardano-diffusion/api/lib/Cardano/Network/NodeToClient/Version.hs:74, 91, 99`;
    * ouroboros-consensus ee9649b0
    * `ouroboros-consensus-cardano/src/ouroboros-consensus-cardano/Ouroboros/Consensus/Cardano/Node.hs:352-355`,
    * the same at rc-2026w50's e77b540d). The node offers 16 to 22 beside them under this build as
    * under the release builds (an approved Deviation, docs/decisions.md, #826, 2026-11-18).
    */
  case Leios extends NtcVersionTable(NtcVersion.V24)

  /** The versions of this table, every one up to its latest, in increasing order. */
  def versions: Vector[NtcVersion] = NtcVersion.upTo(latest)

  /** The version whose result encoding `GetCBOR` writes its inner result at in a session at
    * `session`: the newest the session's build has (`encodeShelleyResult maxBound`). In the release
    * builds that is 23's, whatever the session. In the Leios build `maxBound` is
    * `ShelleyNodeToClientVersion16`, which version 24 maps to (ouroboros-consensus ee9649b0
    * `ouroboros-consensus-cardano/src/shelley/Ouroboros/Consensus/Shelley/Ledger/Query.hs:370-375`;
    * `Shelley/Ledger/NetworkProtocolVersion.hs:17-21, 37-41`), for its sessions at 23 and 24; its
    * sessions at 16 to 22, which only the approved Deviation of #826 keeps, answer as the 11.1
    * build does, whose `maxBound` is 23's encoding (ouroboros-consensus 82ecba32
    * `Shelley/Ledger/NetworkProtocolVersion.hs:18-38`, `Shelley/Ledger/Query.hs:423-429`).
    */
  def cborEncoding(session: NtcVersion): NtcVersion = this match
    case Release => NtcVersion.V23
    case Leios =>
      session match
        case NtcVersion.V23 | NtcVersion.V24 => NtcVersion.V24
        case NtcVersion.V16 | NtcVersion.V17 | NtcVersion.V18 | NtcVersion.V19 | NtcVersion.V20 |
            NtcVersion.V21 | NtcVersion.V22 =>
          NtcVersion.V23

  /** The version of this table whose number is `number`. */
  def fromNumber(number: Int): Option[NtcVersion] = versions.find(_.number == number)

  /** The maximum this table's build offers: the latest release, or the latest version when
    * experimental protocols are enabled (`limitToLatestReleasedVersion`, cardano-node 644be620
    * `cardano-node/src/Cardano/Node/Run.hs:592-602`).
    */
  def maximum(experimentalProtocols: Boolean): NtcVersion =
    if experimentalProtocols then latest else NtcVersion.LatestReleased

/** What a node's node-to-client handshake recognises and accepts: its build's version table, and
  * the versions of it up to `max` ([[NtcVersionTable.maximum]]), never beyond the table.
  */
final case class NtcVersionOffer private (table: NtcVersionTable, max: NtcVersion):
  /** The versions offered, in increasing order. */
  def versions: Vector[NtcVersion] = NtcVersion.upTo(max)

object NtcVersionTable:
  /** The table of `build`: the Leios build's from rc-2026w50, the release builds' otherwise. */
  def of(build: ReferenceBuild): NtcVersionTable = build match
    case ReferenceBuild.Release11_1 | ReferenceBuild.Release11_2 => Release
    case ReferenceBuild.Leios | ReferenceBuild.Release12_0       => Leios

object NtcVersionOffer:
  /** The offer of a node of the build whose table is `table`. */
  def of(table: NtcVersionTable, experimentalProtocols: Boolean): NtcVersionOffer =
    NtcVersionOffer(table, table.maximum(experimentalProtocols))

  /** The release builds' default: 16 to 23. */
  val Release: NtcVersionOffer = of(NtcVersionTable.Release, experimentalProtocols = false)
