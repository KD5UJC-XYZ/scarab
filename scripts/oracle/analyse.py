# SPDX-License-Identifier: Apache-2.0
"""Run `db-analyser --store-ledger` (reference image) to snapshot the ledger state at chosen slots.

`--store-ledger S` applies the blocks of the ImmutableDB until the first block with a slot at or after S and
stores the ledger state after that block as `ledger/<slot of that block>_db-analyser/`. Chaining runs with
`--analyse-from <previous snapshot slot>` makes each run replay only the blocks in between, so the states at
every epoch boundary of a long chain cost one snapshot load, one epoch of blocks and one snapshot write each.

A `db-analyser` applies the ledger rules of its own release and writes that release's `state` layout, so it judges
only a run of that release: `ANALYSERS` has the ones this comparison can use, by the build they judge.
"""
from dataclasses import dataclass
import hashlib
import pathlib
import re
import subprocess
import time

from devnet.nodebuilds import NodeBuild, NodeRelease
from .ledger import Layout

REFERENCE_IMAGE = "cardano-reference-11.1.3:local"
IN_IMAGE = "db-analyser"  # the one every prepared reference image has: the base image's, of 11.1.3
GIVEN = "/opt/db-analyser"  # where a container has the one given as a file
STORED = re.compile(r"Snapshot stored at SlotNo (\d+)")
TIP = re.compile(r"ImmutableDB tip: Point (?:Origin|\(At \(Block \{blockPointSlot = SlotNo (\d+))")
REJECTED = re.compile(r"Applying block at .* failed: .*", re.DOTALL)


@dataclass(frozen=True)
class Release:
    """The `db-analyser` of a cardano-node release, the one release whose runs it judges: its SHA-256, the layout of the `state` files it writes, and the
    program a container runs, `IN_IMAGE` or `GIVEN`. The latter is statically linked and is taken out of the pinned
    release archive by `prepare_reference_image.py --release <version> --analyser <directory>`."""
    node: NodeRelease
    sha256: str
    layout: Layout
    program: str

    @property
    def version(self):
        return self.node.version


ANALYSERS = {
    NodeBuild.RELEASE_11_1: Release(
        NodeRelease.V11_1_3, "c1b81d4fdaabe49db6b1fc95df54426ec97939649d075fd0b5d03db772737e3a", Layout.NODE_11_1, IN_IMAGE),
    NodeBuild.RELEASE_11_2: Release(
        NodeRelease.V11_2_4, "1b9d2446c4f0184d5a8d5bae8985d19a623f6eb48f642c35421e72aaaa045447", Layout.NODE_11_2, GIVEN),
    NodeBuild.RELEASE_12_0: Release(
        NodeRelease.V12_0_1, "c6b5927f3580b3f033b19ce4d7103dad77437438bb9cdc2908da3005c73f9612", Layout.NODE_12_0, GIVEN),
}


class AnalyserError(RuntimeError):
    pass


class NoAnalyser(ValueError):
    """No analyser judges the build, or the file given is not the one that does."""


def release_for(build, file):
    """The `Release` that judges the build named `build`, whose analyser is `file` (None: the image's own).
    Raises NoAnalyser for a build without one, a missing or unwanted file, and a file that is not the pinned one."""
    release = next((r for b, r in ANALYSERS.items() if b.value == build), None)
    if release is None:
        raise NoAnalyser(f"no db-analyser is known for {build}; there is one for "
                         f"{', '.join(b.value for b in ANALYSERS)}")
    if release.program == IN_IMAGE:
        if file is not None:
            raise NoAnalyser(f"{build} is judged by the reference image's own db-analyser: give no --analyser")
        return release
    if file is None:
        raise NoAnalyser(f"a reference image has only the db-analyser of {ANALYSERS[NodeBuild.RELEASE_11_1].version}: "
                         f"for {build} give --analyser, the one of {release.version} "
                         f"(prepare_reference_image.py --release {release.version} --analyser <directory>)")
    require_pinned(release, file)
    return release


def require_pinned(release, file):
    """NoAnalyser unless `file` is the pinned `db-analyser` of `release`."""
    try:
        found = hashlib.sha256(pathlib.Path(file).read_bytes()).hexdigest()
    except OSError as error:
        raise NoAnalyser(f"--analyser {file}: {error}") from error
    if found != release.sha256:
        raise NoAnalyser(f"--analyser {file} is not the db-analyser of {release.version}: its SHA-256 is {found}")


def require_node(release, node):
    """NoAnalyser unless `node`, the `NodeRelease` whose chain is read, is the one `release` applies the rules of:
    another release of the same build is not, as 11.2.1 and 11.2.4 differ in the hard fork's rule at version 11."""
    if release.node is not node:
        raise NoAnalyser(f"pool 1 runs cardano-node {node.version}, and the db-analyser is of {release.version}")


class Analyser:
    """db-analyser over one ChainDB directory, run through `launch(args) -> [argv]` (a `docker exec` into a
    running container, or a `docker run` with the directories mounted)."""

    def __init__(self, launch, db, config, threshold=None, validation="minimum-block-validation"):
        self.launch, self.db, self.config = launch, db, config
        self.extra = ["--threshold", str(threshold)] if threshold is not None else []
        self.validation = validation
        self.last_seconds = 0.0
        self.tip = None  # slot of the last block of the ImmutableDB, as the last run saw it
        self.chunk = None  # the newest chunk of the copy at that time

    def store(self, target_slot, analyse_from=None, timeout=3 * 3600):
        """Store the state at the first block at or after `target_slot`; returns that block's slot, or None
        when the ImmutableDB ends before `target_slot`. AnalyserError when the run ended otherwise: at a block the
        ledger rejects, db-analyser says so, stores the state before that block, if there is one, and exits 0
        (ouroboros-consensus 88ae3dbc, `DBAnalyser/Analysis.hs:470-473`)."""
        args = ["--db", self.db, "--config", self.config, "--in-mem", "--store-ledger", str(target_slot),
                "--db-validation", self.validation, *self.extra]
        if analyse_from is not None:
            args += ["--analyse-from", str(analyse_from)]
        started = time.monotonic()
        r = subprocess.run(self.launch(args), text=True, capture_output=True, timeout=timeout)
        self.last_seconds = time.monotonic() - started
        if r.returncode != 0:
            said = (r.stdout + r.stderr).split("CallStack")[0]  # the reason; the Haskell call stack after it is longer
            raise AnalyserError(f"db-analyser failed ({r.returncode}): {said[-1000:]}")
        text = r.stdout + r.stderr
        rejected = REJECTED.search(text)
        if rejected:
            raise AnalyserError(f"db-analyser stopped before slot {target_slot}: {rejected[0][:1000]}")
        tip = TIP.search(text)
        if tip and tip[1]:
            self.tip = int(tip[1])
        slots = STORED.findall(text)
        stored = int(slots[-1]) if slots else None
        if stored is not None and stored < target_slot:
            raise AnalyserError(f"db-analyser stored the state at slot {stored}, before slot {target_slot}")
        if stored is None and not (tip and (tip[1] is None or int(tip[1]) < target_slot)):
            raise AnalyserError(f"db-analyser stored no state for slot {target_slot}, and its chain does not end before: "
                                f"{tip[0] if tip else text[-1000:]}")
        return stored
