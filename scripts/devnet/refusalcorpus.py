# SPDX-License-Identifier: Apache-2.0
"""Refresh the reference-refusal corpus (#401) against the devnet's Haskell node.

    python3 scripts/devnet.py --name <yours> refusal-corpus [--corpus conway-devnet] [--out fixtures/reference/refusals]
    python3 scripts/devnet.py --name <yours> down

Every transaction of `refusalcases` is submitted over node-to-client LocalTxSubmission to reference node 1,
and its complete rejection (the hard-fork-combinator `ApplyTxErr`, every predicate failure in the order the
reference accumulated them) is kept as the expected bytes. Next to it the corpus keeps what an offline
replay needs to put the same transaction to Scarab's mempool: the reference's ledger state at the tip the
transaction was judged at (`GetCBOR DebugNewEpochState`; with UTxO-HD its UTxO is empty, so the whole UTxO
is kept beside it from `GetCBOR GetUTxOWhole`) and the genesis files of the cluster.

A batch counts only when, on one connection, the ledger tip and the mempool's snapshot slot (LocalTxMonitor,
the tip's successor, with no transaction held) are the same before the state is read and after the last
refusal: the reference then judged every transaction of the batch against that state. Otherwise the batch is
taken again. A case may name transactions the reference must admit first (`before`): they are submitted on the
same connection just before it, so that it is judged against the mempool they leave, and the batch's mempool must
then hold them. Nothing is written by hand: `families` is read from the reference's bytes and checked against the
names in its `cardano-cli` rendering, which is kept only as a diagnostic (it comes from a second submission).
"""
import datetime
import hashlib
import importlib
import json
import pathlib
import subprocess
import time

from . import ntclocal, ntcquery
from .cbor import Raw, Tag, enc
from . import eratx
from .refusalcases import babbage_corpus, corpus, preconway_families
from .dijkstra import GENESIS_FILES as LEIOS_GENESIS, LEIOS_NODE_REVISION
from .util import ENV, MAGIC, REPO, data_root, docker, in_ref, ref

# The hard-fork-combinator index of each era the corpus covers: the LocalTxSubmission item `[index, #6.24(tx)]`
# and the era of the LocalStateQuery queries
ERA_INDEX = {"shelley": 1, "allegra": 2, "mary": 3, "alonzo": 4, "babbage": 5, "conway": 6}
BATCH = 4
ATTEMPTS = 40
DEFAULT_OUT = REPO / "fixtures" / "reference" / "refusals"
GENESIS = ("byron-genesis.json", "shelley-genesis.json", "alonzo-genesis.json", "conway-genesis.json",
           "configuration.yaml")
# The reference builds a corpus is recorded from, by their `--reference-build` names (`ReferenceBuild.scala`): the
# node that must answer (the 11.1 release line by its version, the unstable Leios build by its commit) and the files
# its cluster runs on, and the relay to its socket (`ntcquery.RELAYS`). `up`/`up-eras` run the 11.1 reference;
# `up-dijkstra --conway-only` the Leios build, whose cluster also has a Dijkstra genesis and names its configuration
# `config.json`, and whose image has no `socat`.
DEFAULT_BUILD = "11.1"
LEIOS = "leios-rc-2026w51"
BUILDS = {
    "11.1": {"version": "cardano-node 11.1.", "files": GENESIS, "relay": "socat"},
    LEIOS: {"revision": LEIOS_NODE_REVISION, "files": (*LEIOS_GENESIS, "config.json"), "relay": "perl"},
}
# The Leios build's former names, which corpora recorded under them carry, with the node commit each stood for
# (`ReferenceBuild.renamed`; all of them name the current Leios build, `LEIOS`): `leios-rc-2026w49` and
# `leios-rc-2026w50`, whose layout rc-2026w50 and rc-2026w51 kept (#1799, #1865). Not `leios-b004fe0c` (rc-2026w44,
# the name until 2026-11-23, #1365) nor `leios-rc-2026w47` (until 2026-12-04), whose layout rc-2026w49 changed: a
# corpus recorded under either is refused (#1573).
RENAMED = {
    "leios-rc-2026w49": "2d43d1c55d653dcdea665f638d24bc5a5349391a",
    "leios-rc-2026w50": "abef1282d116c90edf22b16b859412eb19dc345d",
}


def current(build):
    """The build a recorded name names now: a current name itself, a former name the Leios build."""
    return LEIOS if build in RENAMED else build

# What the manifest requires per era. A family without a case is an incomplete gate in the Scala suite.
COVERAGE = {
    "conway": ["UTXO", "UTXOW", "UTXOS", "LEDGER", "CERTS", "DELEG", "POOL", "GOVCERT", "GOV", "MEMPOOL"],
    "babbage": ["UTXO", "UTXOW", "UTXOS", "PPUP", "LEDGER", "DELEG", "POOL"],
    "alonzo": ["UTXO", "UTXOW", "UTXOS", "PPUP", "LEDGER", "DELEG", "POOL"],
    "shelley": ["UTXO", "UTXOW", "PPUP", "LEDGER", "DELEG", "POOL"],
    "allegra": ["UTXO", "UTXOW", "PPUP", "LEDGER", "DELEG", "POOL"],
    "mary": ["UTXO", "UTXOW", "PPUP", "LEDGER", "DELEG", "POOL"],
}
# (DELEGS of the pinned ledger has no failure of its own: it wraps DELPL's, and the withdrawal failures are
# LEDGER's, `ShelleyWithdrawalsMissingAccounts` and `ShelleyIncompleteWithdrawals`.)

# The constructor of each family as `cardano-cli` renders it (the check that `family` reads the tags right).
RENDERED = {
    "conway": {"UTXOW": "ConwayUtxowFailure", "UTXO": "UtxoFailure", "UTXOS": "UtxosFailure",
               "CERTS": "ConwayCertsFailure", "DELEG": "DelegFailure", "POOL": "PoolFailure",
               "GOVCERT": "GovCertFailure", "GOV": "ConwayGovFailure", "MEMPOOL": "ConwayMempoolFailure",
               "LEDGER": "Conway"},
    "babbage": {"UTXOW": "UtxowFailure", "UTXO": "UtxoFailure", "UTXOS": "UtxosFailure",
                "DELEGS": "DelegsFailure", "DELEG": "DelegFailure", "POOL": "PoolFailure", "LEDGER": "Shelley",
                "PPUP": "UpdateFailure"},
}

for _era in ("shelley", "allegra", "mary", "alonzo"):
    RENDERED[_era] = RENDERED["babbage"]


class Unexpected(Exception):
    """The reference answered something a refusal corpus cannot hold (an acceptance, another era)."""


def conway_family(failure):
    """The rule of one `ConwayLedgerPredFailure` (`Conway/Rules/Ledger.hs`), from its constructor tags:
    1 UTXOW (its 0 is UTXO, whose 0 is UTXOS), 2 CERTS (its 1 is CERT: 1 DELEG, 2 POOL, 3 GOVCERT), 3 GOV,
    7 the mempool's text, the others LEDGER's own."""
    tag = failure[0]
    if tag == 1:
        utxow = failure[1]
        if utxow[0] == 0:
            return "UTXOS" if utxow[1][0] == 0 else "UTXO"
        return "UTXOW"
    if tag == 2:
        certs = failure[1]
        if certs[0] == 1:
            return {1: "DELEG", 2: "POOL", 3: "GOVCERT"}[certs[1][0]]
        return "CERTS"
    return {3: "GOV", 7: "MEMPOOL"}.get(tag, "LEDGER")


def babbage_family(failure):
    """The rule of one `ShelleyLedgerPredFailure` of Babbage (`Shelley/Rules/Ledger.hs`): 0 UTXOW (Babbage's
    2 is UTXO, whose 1, Alonzo's UTXO, has UTXOS at 7), 1 DELEGS (its DELPL failure: 0 POOL, 1 DELEG), the others
    LEDGER's own."""
    tag = failure[0]
    if tag == 0:
        utxow = failure[1]
        if utxow[0] == 2:
            utxo = utxow[1]
            if utxo[0] == 1 and utxo[1][0] == 7:
                return "PPUP" if utxo[1][1][0] == 2 else "UTXOS"
            return "UTXO"
        return "UTXOW"
    if tag == 1:
        delegs = failure[1]
        if delegs[0] == 1 and isinstance(delegs[1], list):
            return {0: "POOL", 1: "DELEG"}.get(delegs[1][0], "DELEGS")
        return "DELEGS"
    return "LEDGER"


def shelley_family(failure):
    """f649f975 Shelley UTXOW:176-207 wraps UTXO at4; Shelley/Allegra UTXO wraps PPUP at7."""
    if failure[0] != 0:
        return babbage_family(failure)
    utxow = failure[1]
    if utxow[0] == 4:
        return "PPUP" if utxow[1][0] == 7 else "UTXO"
    return "UTXOW"


def alonzo_family(failure):
    """f649f975 Alonzo UTXOW:169 wraps Shelley at0; UTXO:662 wraps UTXOS at7, its PPUP at2."""
    if failure[0] != 0:
        return babbage_family(failure)
    utxow = failure[1]
    if utxow[0] == 0 and utxow[1][0] == 4:
        utxo = utxow[1][1]
        if utxo[0] == 7:
            return "PPUP" if utxo[1][0] == 2 else "UTXOS"
        return "UTXO"
    return "UTXOW"


FAMILY = {"conway": conway_family, "babbage": babbage_family, "alonzo": alonzo_family,
          "shelley": shelley_family, "allegra": shelley_family, "mary": shelley_family}


def families(era, reason):
    """The family of each failure of an `ApplyTxErr` `[[era index, [failure, ...]]]` of `era`, in order."""
    value, end = ntcquery.decode(reason)
    if end != len(reason) or not isinstance(value, list) or len(value) != 1 or value[0][0] != ERA_INDEX[era]:
        raise Unexpected(f"not a {era} ApplyTxErr: {reason.hex()[:120]}")
    return [FAMILY[era](f) for f in value[0][1]]


def unnamed(era, fams, rendered):
    """The families whose constructor the reference's rendering does not name."""
    return sorted({f for f in fams if RENDERED[era][f] not in rendered})


def sha256(data):
    return hashlib.sha256(data).hexdigest()


def item(era, tx):
    """What LocalTxSubmission carries for a transaction of `era`: `[index, #6.24(tx)]`."""
    return enc([ERA_INDEX[era], Tag(24, bytes(tx))])


class Session(ntclocal.Session):
    def point(self, era):
        """The ledger tip (GetLedgerTip) of the acquired state."""
        return self.query_raw([0, [0, [ERA_INDEX[era], [0]]]])

    def tip(self, era):
        self.acquire()
        point = self.point(era)
        self.release()
        return point

    def cbor(self, era, query):
        """`GetCBOR query` in `era`, at the acquired state: the bytes of the answer."""
        answer = self.query_raw([0, [0, [ERA_INDEX[era], [9, query]]]])
        if not isinstance(answer, list) or len(answer) != 1 or not isinstance(answer[0], ntcquery.Tagged):
            raise Unexpected(f"era mismatch: {str(answer)[:200]}")
        return bytes(answer[0].value)

    def mempool(self):
        """(snapshot slot, transactions held) from LocalTxMonitor."""
        slot = self.acquire_snapshot()
        sizes, _ = ntcquery.decode(self.sizes())
        self.release_snapshot()
        return slot, sizes[1][2]

    def submit_item(self, payload):
        self._send(6, enc([0, Raw(payload)]))
        reply = self._recv(6)
        if reply[0] == 1:
            return None
        return self._reason(self.last_raw)


def judged(name, era, batch, build=DEFAULT_BUILD):
    """The refusals of `batch` and the state they were judged against, or None when the tip moved. Raises Unexpected
    when the reference admits a case, or refuses an item it must admit first."""
    with Session(ref(name), f"{ENV}/socket/node1/sock", MAGIC, relay=BUILDS[build]["relay"]) as s:
        s.acquire()
        point = s.point(era)
        state = s.cbor(era, [12])
        utxo = s.cbor(era, [7])
        s.release()
        slot, held = s.mempool()
        if held or slot != point[0][0] + 1:
            return None
        reasons = []
        for case in batch:
            for tx in case.before:
                if s.submit_item(item(era, tx)) is not None:
                    raise Unexpected(f"the reference refused a transaction it must admit before {case.label}")
            reasons.append(s.submit_item(item(era, case.tx)))
        # an admitted case is wrong whether or not the tip held still: taking the batch again (with a case's retry,
        # under the same label) must not hide it
        accepted = [case.label for case, reason in zip(batch, reasons) if reason is None]
        if accepted:
            raise Unexpected(f"the reference accepted {accepted}: the cases are wrong")
        if s.tip(era) != point or s.mempool() != (slot, sum(len(case.before) for case in batch)):
            return None
    return {"point": point[0], "mempoolSlot": slot, "state": state, "utxo": utxo, "reasons": reasons}


def rendering(name, era, tx):
    """What `cardano-cli transaction submit` prints for the transaction (a second submission)."""
    envelope = eratx.envelope(era, tx)
    subprocess.run(["docker", "exec", "-i", ref(name), "/bin/sh", "-c", "cat > /work/refusal.tx"],
                   input=envelope, text=True, check=True)
    r = docker("exec", ref(name), "/bin/sh", "-c",
               f"cardano-cli conway transaction submit --testnet-magic {MAGIC} "
               f"--socket-path {ENV}/socket/node1/sock --tx-file /work/refusal.tx", check=False)
    text = (r.stdout + r.stderr).strip()
    return next((line for line in text.splitlines() if line.startswith("Error:")), text)[:4000]


def is_build(build, node, revision):
    """Whether the node that printed `node` (the first line of `cardano-node --version`) at `revision` is `build`,
    or, for a former name (`RENAMED`), the node of the commit it stood for."""
    if build in RENAMED:
        return revision == RENAMED[build]
    want = BUILDS[build]
    return node.startswith(want["version"]) if "version" in want else revision == want["revision"]


def reference_node(name, build):
    """The reference node's version line and revision, refused unless it is `build`'s."""
    lines = in_ref(name, "cardano-node --version").stdout.strip().splitlines()
    node, revision = lines[0], lines[1].removeprefix("git rev ").strip()
    if not is_build(build, node, revision):
        raise SystemExit(f"the reference node is {node} at {revision}, not the {build} build")
    return node, revision


def provenance(name, command, node, revision):
    def git(*args):
        return subprocess.run(["git", "-C", str(REPO), *args], capture_output=True, text=True).stdout.strip()
    # the image the reference container runs, as it was started (a tag, or the Leios build's pinned digest)
    image = docker("inspect", ref(name), "--format", "{{.Config.Image}}").stdout.strip()
    image_id = docker("inspect", ref(name), "--format", "{{.Image}}").stdout.strip()
    return {"reference": {"node": node, "revision": revision, "image": image, "imageId": image_id},
            "command": command, "scarabCommit": git("rev-parse", "HEAD"),
            "scarabDirty": bool(git("status", "--porcelain", "--", "scripts")),
            "recorded": datetime.datetime.now(datetime.timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")}


def write(path, data):
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_bytes(data)


def drained(name, era, build):
    """Wait until the reference's mempool holds nothing: the transactions a case admitted before it reached a block."""
    for _ in range(120):
        with Session(ref(name), f"{ENV}/socket/node1/sock", MAGIC, relay=BUILDS[build]["relay"]) as s:
            if s.mempool()[1] == 0:
                return
        time.sleep(1)
    raise Unexpected("the reference's mempool did not empty")


def capture(name, era, cases, build=DEFAULT_BUILD):
    """Every case judged, in batches whose state held still. A case with transactions before it (`Case.before`) is
    a batch of its own; when its batch must be taken again, it is replaced by its `retry`, since its prefix is
    admitted already, once the mempool is empty again."""
    out, pending, attempts = [], list(cases), 0
    while pending:
        if pending[0].before:
            size = 1
        else:
            size = next((n for n, c in enumerate(pending[:BATCH]) if c.before), len(pending[:BATCH]))
        batch = pending[:size]
        result = judged(name, era, batch, build)
        if result is None:
            attempts += 1
            if attempts > ATTEMPTS:
                raise Unexpected("the reference's tip did not hold still for a batch")
            if batch[0].before:
                if batch[0].retry is None:
                    raise Unexpected(f"{batch[0].label} must be taken again and has no retry")
                pending[0] = batch[0].retry()
                drained(name, era, build)
            continue
        accepted = [c.label for c, r in zip(batch, result["reasons"]) if r is None]
        if accepted:
            raise Unexpected(f"the reference accepted {accepted}: the cases are wrong")
        out += [(c, result, r) for c, r in zip(batch, result["reasons"])]
        pending = pending[size:]
        if batch[0].before:
            drained(name, era, build)
        print(json.dumps({"judged": [c.label for c in batch], "slot": result["point"][0]}), flush=True)
    return out


def refusal_corpus(args):
    root = data_root(args.name)
    if not (root / "genesis").is_dir():
        raise SystemExit(f"no devnet `{args.name}`: run `devnet.py --name {args.name} up` "
                         f"(or `up-eras --final-era babbage`) first")
    era = args.era
    build = args.reference_build
    node, revision = reference_node(args.name, build)
    corpus_name = args.corpus or f"{era}-devnet"
    out = pathlib.Path(args.out)
    directory = out / corpus_name
    if directory.exists():
        raise SystemExit(f"{directory} exists: remove it to refresh the corpus")
    command = f"python3 scripts/devnet.py --name <devnet> refusal-corpus --era {era} --corpus {corpus_name}"
    if build != DEFAULT_BUILD:
        command += f" --reference-build {build}"
    if args.cases:
        module, _, function = args.cases.partition(":")
        cases = getattr(importlib.import_module(f".{module}", __package__), function)(args.name)
        command += f" --cases {args.cases}"
    else:
        if era == "conway":
            cases = corpus(args.name, f"{ENV}/socket/node1/sock")
        elif era == "babbage":
            cases = babbage_corpus(args.name)
            cases += [case for case in preconway_families(args.name, era) if case.label.startswith("ppup-")]
        else:
            cases = preconway_families(args.name, era)
    labels = [c.label for c in cases]
    if len(set(labels)) != len(labels):
        raise SystemExit("duplicate case labels")
    judged_cases = capture(args.name, era, cases, build)
    records, problems = [], []
    # Each genesis file is stored once for all corpora, under the hash its corpus pins.
    genesis = {name: (root / "genesis" / name).read_bytes() for name in BUILDS[build]["files"]}
    for name, data in genesis.items():
        write(out / "genesis" / f"{sha256(data)}-{name}", data)
    for case, result, reason in judged_cases:
        state_file = f"states/{sha256(result['state'])}.cbor"
        utxo_file = f"utxo/{sha256(result['utxo'])}.cbor"
        write(directory / state_file, result["state"])
        write(directory / utxo_file, result["utxo"])
        fams = families(era, reason)
        rendered = rendering(args.name, era, case.tx)
        missing = [e for e in case.expect if e not in rendered]
        if missing or unnamed(era, fams, rendered):
            problems.append({"case": case.label, "notRendered": missing,
                             "familiesNotNamed": unnamed(era, fams, rendered), "rendered": rendered[:600]})
        record = {"label": case.label, "era": era, "families": fams, "expect": list(case.expect),
                  "item": item(era, case.tx).hex(),
                  **({"before": [item(era, tx).hex() for tx in case.before]} if case.before else {}),
                  "tip": {"slot": result["point"][0], "hash": result["point"][1].hex()},
                  "mempoolSlot": result["mempoolSlot"], "state": state_file, "utxo": utxo_file,
                  "reason": reason.hex(), "reasonSha256": sha256(reason), "rendered": rendered}
        records.append(record)
    data = "".join(json.dumps(record, separators=(",", ":")) + "\n" for record in records).encode()
    write(directory / "cases" / "cases.jsonl", data)
    files = [{"file": "cases/cases.jsonl", "sha256": sha256(data)}]
    pv = json.loads(in_ref(args.name, f"cardano-cli query protocol-parameters --testnet-magic {MAGIC} "
                                      f"--socket-path {ENV}/socket/node1/sock").stdout)["protocolVersion"]
    meta = {"format": 2, "era": era, "referenceBuild": build, "protocolVersion": [pv["major"], pv["minor"]],
            "provenance": provenance(args.name, command, node, revision),
            "genesis": {n: sha256(data) for n, data in genesis.items()},
            "cases": files}
    meta_bytes = (json.dumps(meta, indent=2) + "\n").encode()
    write(directory / "corpus.json", meta_bytes)
    manifest_path = out / "manifest.json"
    manifest = (json.loads(manifest_path.read_text()) if manifest_path.exists()
                else {"format": 1, "coverage": COVERAGE, "corpora": []})
    manifest["coverage"] = COVERAGE
    manifest["corpora"] = sorted([c for c in manifest["corpora"] if c["path"] != corpus_name] +
                                 [{"path": corpus_name, "sha256": sha256(meta_bytes)}], key=lambda c: c["path"])
    manifest_path.write_text(json.dumps(manifest, indent=2) + "\n")
    all_families = [families(era, r) for _, _, r in judged_cases]
    summary = {"corpus": corpus_name, "era": era, "cases": len(records),
               "families": sorted({f for fs in all_families for f in fs}),
               "multiFailure": sum(len(fs) > 1 for fs in all_families), "problems": problems}
    print(json.dumps(summary, indent=2))
    if problems:
        raise SystemExit("cases the reference refused for another reason than the one they were built for")
