# SPDX-License-Identifier: Apache-2.0
"""The builds of `cardano-node` that the reference images hold, as a closed type, and what `e2e` asks of each.

An image's build is the one its own binary reports: the git revision of `cardano-node --version`, never the image's
name or its version text."""
import dataclasses
import enum
import re

from cleanup import container_labels
from .cluster import OWN_NODE
from .util import docker


class NodeBuild(enum.Enum):
    """A build, by the `--reference-build` name with which the Scala node mirrors it (`ReferenceBuild.scala`)."""
    RELEASE_11_1 = "11.1"
    RELEASE_11_2 = "11.2"
    RELEASE_12_0 = "12.0"


DEFAULT = NodeBuild.RELEASE_11_1  # the Scala node's build without `--reference-build` (`ReferenceBuild.Default`)

class NodeRelease(enum.Enum):
    """A release `scripts/prepare_reference_image.py` prepares: its version, the revision its binary reports, and its
    build. Two releases of one build may still differ in their ledger rules."""
    V11_1_3 = ("11.1.3", "938cba990357ae7c4b7f95c8f75dd9d31174bbeb", NodeBuild.RELEASE_11_1)
    V11_2_1 = ("11.2.1", "90bc1cd9380a78a63091ff673f8c5693152c8f60", NodeBuild.RELEASE_11_2)
    V11_2_4 = ("11.2.4", "206291115de9cc2c6661827e60748468062f421b", NodeBuild.RELEASE_11_2)
    V12_0_0 = ("12.0.0", "d9ee5c7aae585c611c1f16111da100955451b998", NodeBuild.RELEASE_12_0)
    V12_0_1 = ("12.0.1", "3d11801b2dbec354dfcd66943981f553a6b0093b", NodeBuild.RELEASE_12_0)

    def __init__(self, version, revision, build):
        self.version, self.revision, self.build = version, revision, build


REFERENCE_RELEASE = NodeRelease.V11_1_3  # of the reference image's own node (`util.REFERENCE_IMAGE`)


@dataclasses.dataclass(frozen=True)
class EraQueries:
    """How `e2e` (`ntceras`, `eramonitor`) asks a build. `drops_retired`: its decoder no longer reads the retired
    queries (`ntcqueries.RETIRED_TAGS`), which are still asked: both nodes have to refuse them. `offers_legacy`: it
    offers `ntcqueries.LEGACY_VERSION`, so the forms whose encoding that version changes are asked there too.
    `rereads_later`: its mempool reads a transaction of an era after the ledger's again in the ledger's (`matchTx`,
    ouroboros-consensus 88ae3dbc `HardFork/Combinator/InjectTxs.hs:215-247`), where 11.1.3's answers the era
    mismatch."""
    drops_retired: bool
    offers_legacy: bool
    rereads_later: bool


# The builds `e2e` runs. 12.0 is not among them: its nodes need a genesis file and a configuration that `e2e`'s
# environment does not write (`cluster.for_node_images` does it for the scenarios that start in Conway).
ERA_QUERIES = {
    NodeBuild.RELEASE_11_1: EraQueries(drops_retired=False, offers_legacy=True, rereads_later=False),
    NodeBuild.RELEASE_11_2: EraQueries(drops_retired=True, offers_legacy=False, rereads_later=True),
}


class UnknownBuild(ValueError):
    """An image whose node's revision is no prepared release's."""


def release_of(version_output):
    """The `NodeRelease` of a `cardano-node --version` output, by its `git rev` line."""
    revision = re.search(r"^git rev ([0-9a-f]{40})$", version_output, re.MULTILINE)
    release = next((r for r in NodeRelease if revision is not None and r.revision == revision[1]), None)
    if release is None:
        raise UnknownBuild(f"not a release of scripts/prepare_reference_image.py: {version_output.strip()[:200]!r}")
    return release


def image_build(name, image):
    """The `NodeBuild` of the reference image `image` (`image_release`)."""
    return image_release(name, image).build


def image_release(name, image):
    """The `NodeRelease` of the reference image `image`, asked of its own node, in a container of devnet `name`."""
    out = docker("run", "--rm", "--pull=never", "--network=none", *container_labels("devnet", name),
                 "--entrypoint", OWN_NODE, image, "--version").stdout
    try:
        return release_of(out)
    except UnknownBuild as error:
        raise UnknownBuild(f"{image}: {error}") from error


def e2e_builds(images, own, reference_build, pools=(1, 2, 3)):
    """{pool: NodeBuild} of an `e2e` whose pools in `images` ({pool: NodeBuild}) run another image's node and the
    others the reference image's, `own`. SystemExit for a build `e2e` does not run, and when pool 1, the node the
    Scala node follows and is compared with, is not the build it mirrors (`reference_build`, None: the default)."""
    builds = {pool: images.get(pool, own) for pool in pools}
    unsupported = sorted({b.value for b in builds.values() if b not in ERA_QUERIES})
    if unsupported:
        raise SystemExit(f"e2e does not run a cardano-node of {', '.join(unsupported)}: its cluster from Byron does "
                         f"not write the genesis file and configuration that release needs; use up, soak, ntc or pool")
    mirrored = DEFAULT.value if reference_build is None else reference_build
    if builds[1].value != mirrored:
        raise SystemExit(f"pool 1 runs a cardano-node of {builds[1].value} and the Scala node mirrors {mirrored}: e2e "
                         f"compares the two, so give --reference-build {builds[1].value} or another --node-image 1=")
    return builds


def refuse_split(images, build):
    """SystemExit when pools of one cluster that starts in Conway with stake in its genesis run both 11.1 and 11.2.
    `images` is {pool: image} for every Haskell pool, and `build(image)` gives an image's `NodeBuild`; it is asked only
    when there is more than one image.

    11.2's consensus copies the genesis stake into the set and go snapshots of an era that starts at epoch 0
    (`seedInitialStakeSnapshots`, ouroboros-consensus 88ae3dbc `Cardano/Node.hs:398-411`) and 11.1's does not. So
    11.2 pays rewards an epoch earlier, the reserves and the balances of the two differ from then on, and 11.1 refuses a
    block that withdraws an account's whole balance as 11.2 has it.
    An image of no prepared release is not judged."""
    distinct = sorted(set(images.values()))
    if len(distinct) < 2:
        return
    builds = set()
    for image in distinct:
        try:
            builds.add(build(image))
        except UnknownBuild:
            continue
    if {NodeBuild.RELEASE_11_1, NodeBuild.RELEASE_11_2} <= builds:
        raise SystemExit("the Haskell pools run both cardano-node 11.1 and 11.2, and these two releases disagree on "
                         "this cluster's genesis stake: 11.2 pays rewards on it an epoch earlier, so account "
                         "balances differ, and the pools split when a whole balance is withdrawn; give every pool one release "
                         "(--node-image IMAGE), or mix the releases in e2e, whose chain starts in Byron")
