// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.protocol

import xyz.kd5ujc.scarab.codec.DomainError

/** The build of `cardano-node` that Scarab mirrors (#826): the build the network runs. Its value
  * selects the layout of the reference's database that Scarab reads and writes and the ledger and
  * consensus rules it follows (so far each era's injection of Shelley's UTXO failures,
  * `injectShelleyFailure` in the era rules, `HardFork.populateVRFKeyHashes`, BBODY's gate of the
  * header's protocol version, `HeaderProtVerGate`, and the withdrawals' rule, `WithdrawalsRule`;
  * the rest is #826 step c). That is the reference's own model: one binary is one layout and one
  * rule set. A value other than the build the network runs is like running another binary: the node
  * would follow other rules than its peers. Operators are trusted to name the right one; a warning
  * is given where a mistake is visible, nothing more.
  *
  * The names are what `--reference-build` takes, beside the [[ReferenceBuild.aliases]] of a value.
  * A stable build is named by its release line, `<major>.<minor>`: the reference upgrades a patch
  * release of a line in place, without a replay, so the patches of a line share its value. A
  * patch-level value is added only when the reference's release notes require a replay or a
  * database conversion at that patch. The unstable Leios build is named by the release it is pinned
  * at, `leios-<release tag>` ([[Leios]]); it is meant for `ExperimentalHardForksEnabled` and can
  * change or go away at any time. Several values may share one layout: a value is not a codec.
  *
  * Each value's pins are registered in `docs/data/reference-pins.json`, which lists this file as a
  * dependent of each; `docs/playbooks/add-a-reference-build.md` lists every place a new value or a
  * promotion from unstable to stable touches.
  */
enum ReferenceBuild(
    val name: String,
    val stability: ReferenceBuild.Stability,
    val pins: ReferenceBuild.Pins,
    val egress: ReferenceBuild.Egress = ReferenceBuild.Egress.Ordinary
) derives CanEqual:
  /** The cardano-node 11.1 release line, behaving as its pinned release 11.1.3 behaves:
    * cardano-ledger f649f9751074d2ab3de033fc3912f29c9862c1f5 (cardano-ledger-binary at
    * 048b78d2807ce9644dbe483c605625824f6be88f) and ouroboros-consensus
    * 82ecba329d7d054340bf707d44fe6e9ac27cec40, as the 11.1.3 release notes list them. The known
    * differences inside the line are in the playbook.
    */
  case Release11_1
      extends ReferenceBuild(
        "11.1",
        ReferenceBuild.Stability.Stable,
        ReferenceBuild.Pins(
          "11.1.3",
          "f649f9751074d2ab3de033fc3912f29c9862c1f5",
          "048b78d2807ce9644dbe483c605625824f6be88f",
          "82ecba329d7d054340bf707d44fe6e9ac27cec40"
        )
      )

  /** The cardano-node 11.2 release line, pinned at its release 11.2.4, which upstream publishes as
    * a pre-release (the reference is the newest release, a pre-release included: the owner's
    * decision of 2026-11-14, ADR 0001; re-pinned from 11.2.1, #1002): cardano-ledger
    * 29a7d65663f476909981d2757da2b07f16d21040, where the library source of every ledger package
    * 11.2.4 links is the one it was released from, cardano-ledger-binary 1.10.1.0's among them,
    * except cardano-ledger-conway 1.24.0.2 (8af7a3a915a28ddfb091948dadc90b5609376a07) and
    * cardano-protocol 0.2.0.3 (526942ec923cff341ade0560740e5f2834e582ee), each released from a
    * branch of its own beside that commit; and ouroboros-consensus
    * 88ae3dbc203891130b77247d9efd0f5606da1533 (5.5.0.0). The re-pin inventory's scope pins those
    * two packages, the network layer and cardano-crypto-class. Its `state` layout is
    * [[StateLayout.Node11_2]]. Dijkstra is refused under it, as under 11.1.
    */
  case Release11_2
      extends ReferenceBuild(
        "11.2",
        ReferenceBuild.Stability.PreRelease,
        ReferenceBuild.Pins(
          "11.2.4",
          "29a7d65663f476909981d2757da2b07f16d21040",
          "29a7d65663f476909981d2757da2b07f16d21040",
          "88ae3dbc203891130b77247d9efd0f5606da1533"
        ),
        ReferenceBuild.Egress.Batched
      )

  /** The build of the public Leios testnet, named by the release it is pinned at,
    * `leios-<release tag>`: release rc-2026w51 of 2026-12-18: cardano-node
    * 644be6202a64dda12d2d622b90a712af0aeccc6d (11.3.0), with cardano-ledger
    * 8261c3ff482d0c081d332144a2f8d90ddda480d1 (its binary package included) and ouroboros-consensus
    * ee9649b0d1e10ad522f925ea2f7ec4150e454e88. Unstable. Its `state` layout is read and written in
    * every Shelley-based era, Dijkstra among them ([[StateLayout.Leios]]). The testnet releases
    * weekly: each re-pin gives this value the new release's name and pins, and moves the name it
    * had into [[renamed]] when the layout is the same (the owner's decision of 2026-11-23, #1365;
    * the playbook's re-pin steps). The re-pins from rc-2026w49 (#1799, approved 2026-12-16) and
    * from rc-2026w50 (#1865, approved 2026-12-18) kept the layout, so `leios-rc-2026w49` and
    * `leios-rc-2026w50` are read as this build; the re-pin from rc-2026w47 changed it (#1573,
    * approved 2026-12-03), so the names before that are refused.
    */
  case Leios
      extends ReferenceBuild(
        "leios-rc-2026w51",
        ReferenceBuild.Stability.Unstable,
        ReferenceBuild.Pins(
          "644be6202a64dda12d2d622b90a712af0aeccc6d",
          "8261c3ff482d0c081d332144a2f8d90ddda480d1",
          "8261c3ff482d0c081d332144a2f8d90ddda480d1",
          "ee9649b0d1e10ad522f925ea2f7ec4150e454e88"
        ),
        ReferenceBuild.Egress.W49
      )

  /** The cardano-node 12.0 release line, pinned at its release 12.0.0, which upstream publishes as
    * a pre-release (ADR 0001, amendment of 2026-12-25; #1979): cardano-ledger
    * 89d02d31f78cb8116866d10683f08e78c8d40e59 (cardano-ledger-binary among its packages; its core,
    * api, mary and allegra packages are released from the descendant
    * 48bf9494a983917c3c1a04209b8ba389013136e9) and ouroboros-consensus
    * ea09ca5b783e3a71c3d71a131235d0fa053ab900 (6.1.0.0). Its `state` layout is
    * [[StateLayout.Node12]]. Its rules are not followed yet ([[ReferenceBuildNotYet]]): no command
    * runs under it, and an arm that names it beside another build says only that the two agree as
    * far as they were compared, or that 12.0's own behaviour is still to come (#1979).
    */
  case Release12_0
      extends ReferenceBuild(
        "12.0",
        ReferenceBuild.Stability.PreRelease,
        ReferenceBuild.Pins(
          "12.0.0",
          "89d02d31f78cb8116866d10683f08e78c8d40e59",
          "89d02d31f78cb8116866d10683f08e78c8d40e59",
          "ea09ca5b783e3a71c3d71a131235d0fa053ab900"
        ),
        ReferenceBuild.Egress.Batched
      )

  /** An unstable build is meant for use with `ExperimentalHardForksEnabled`: without it, the node
    * is warned (#826).
    */
  def wantsExperimentalHardForks: Boolean = stability == ReferenceBuild.Stability.Unstable

  /** The name, the stability and the pinned node: `11.1 (stable, cardano-node 11.1.3)`. */
  def describe: String =
    s"$name (${stability.label}, cardano-node ${pins.nodeShort})"

object ReferenceBuild:
  /** The writer of a build's node-to-node connections. */
  enum Egress derives CanEqual:
    /** One SDU a write. */
    case Ordinary

    /** The queued SDUs in batches, with the wait after the queue empties that the configuration
      * states, none by default (`muxer`, `network-mux/src/Network/Mux/Egress.hs:178-229` at
      * ouroboros-network e1d9cb90, `:182-229` at f4bf3dd0).
      */
    case Batched

    /** Batches too, scheduled within an egress budget unless the configuration turns it off. */
    case W49

  /** What the node runs without `--reference-build`. */
  val Default: ReferenceBuild = Release11_1

  /** Whether the reference publishes the build as a release. */
  enum Stability derives CanEqual:
    /** A release line of `cardano-node`. */
    case Stable

    /** A release line whose pinned release upstream publishes as a pre-release, not yet recommended
      * for mainnet. It becomes [[Stable]] when the line's stable release is pinned; the name, which
      * snapshots record, stays.
      */
    case PreRelease

    /** A prototype build that can change or go away at any time. */
    case Unstable

    def label: String = this match
      case Stable     => "stable"
      case PreRelease => "pre-release"
      case Unstable   => "unstable"

  /** The pinned revisions of a build. `node` is a release tag for a stable build and the full
    * commit for an unstable one; `ledger`, `binary` (cardano-ledger-binary, which can come from
    * another cardano-ledger revision than the rest) and `consensus` are full commits.
    */
  final case class Pins(node: String, ledger: String, binary: String, consensus: String):
    /** The node's tag, or the first eight digits of its commit. */
    def nodeShort: String = if node.contains('.') then node else node.take(8)

  /** The build named `text`, as `--reference-build` takes it: a value's name, or an alias in
    * [[aliases]]. Total: any other text is [[UnknownReferenceBuild]].
    */
  def parse(text: String): Either[UnknownReferenceBuild, ReferenceBuild] =
    named(text).orElse(aliases.get(text)).toRight(UnknownReferenceBuild(text))

  /** The value whose own name is `text`. */
  private def named(text: String): Option[ReferenceBuild] = values.find(_.name == text)

  /** Other names `--reference-build` takes, each for a value rather than for a release, so that an
    * operator's flag need not change when the value is re-pinned (#826): `leios` is the Leios
    * build, whichever release it is pinned at. An alias is never recorded: what the node writes and
    * logs is the value's own name, so files do not depend on which name the operator gave, and
    * [[recorded]] does not read an alias. No alias is a value's name or a former name
    * (`ReferenceBuildSuite` checks it). A release line's form, `<major>.<minor>`, is not used as an
    * alias for an unstable build: an operator naming a release line must get that line's rules.
    */
  val aliases: Map[String, ReferenceBuild] = Map("leios" -> Leios)

  /** The former names of a value, which files recorded under them carry, read as the value they
    * became and never accepted as `--reference-build` (the owner's decision of 2026-11-23, #1365).
    * A former name is listed only while its layout is the value's (`ReferenceBuildSuite` checks
    * it): a release that changes the layout leaves its predecessor's name out, so files of that
    * name are unknown: the node refuses to start on them (#1969), and the operator imports or
    * replays rather than the node reading them in another layout (#1369 records the layout in the
    * file instead). The Leios build's former names: `leios-rc-2026w49` (until 2026-12-16, #1799)
    * and `leios-rc-2026w50` (until 2026-12-18, #1865) have its layout and are listed;
    * `leios-b004fe0c` (rc-2026w44, until 2026-11-23) and `leios-rc-2026w47` (until 2026-12-04) are
    * of the layout before rc-2026w49's, so they are not.
    */
  val renamed: Map[String, ReferenceBuild] =
    Map("leios-rc-2026w49" -> Leios, "leios-rc-2026w50" -> Leios)

  /** The build a file records by `text`: a current name, or one in [[renamed]]. */
  def recorded(text: String): Either[UnknownReferenceBuild, ReferenceBuild] =
    named(text).orElse(renamed.get(text)).toRight(UnknownReferenceBuild(text))

/** A `--reference-build` value, or a recorded one, that names no build this build knows. */
final case class UnknownReferenceBuild(text: String) extends DomainError:
  def message: String =
    s"unknown reference build '$text' (known: ${ReferenceBuild.values.map(_.name).mkString(", ")})"

/** A reference build that this build names but does not run yet, and so refuses wherever an
  * operator selects it (#1979), as [[DijkstraNotYet]] refuses the parts of Dijkstra not read yet.
  * It is removed with the rules it waits for.
  */
enum ReferenceBuildNotYet extends DomainError:
  /** The ledger and consensus rules of `build` are not all followed; its `state` layout is read and
    * written ([[StateLayout.of]]).
    */
  case Rules(build: ReferenceBuild)

  def message: String = this match
    case Rules(build) =>
      s"the reference build ${build.describe} is not implemented yet: this build knows its ledger state layout, but does not follow its rules"

object ReferenceBuildNotYet:
  /** `build`, or why no command runs under it. */
  def admitted(build: ReferenceBuild): Either[ReferenceBuildNotYet, ReferenceBuild] = build match
    case ReferenceBuild.Release11_1 | ReferenceBuild.Release11_2 | ReferenceBuild.Leios =>
      Right(build)
    case ReferenceBuild.Release12_0 => Left(Rules(build))
