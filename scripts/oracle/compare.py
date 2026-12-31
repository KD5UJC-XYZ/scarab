# SPDX-License-Identifier: Apache-2.0
"""Compare the reference projection of a snapshot with a digest written by `follow --dump-state`."""
import json
import pathlib

from . import digest, ledger
from devnet import eraview

DIGEST_KEYS = {"count", "digest", "buckets"}


def is_digest(x):
    return isinstance(x, dict) and set(x) == DIGEST_KEYS


def as_digest(x):
    """The digest of a plain object (so a digest can be compared with an unreduced object)."""
    return x if is_digest(x) else digest.digest_of(x.items())


ABSENT = "<absent>"
ANY = object()
NO_PPUP = {"current": {}, "future": {}}
NO_GOV = {"proposals": [], "committee": None, "constitution": {"anchor": {"url": "", "hash": "00" * 32}, "script": None},
          "committeeState": {}, "prevGovActionIds": dict.fromkeys(("ParamUpdate", "HardFork", "Committee", "Constitution")),
          "ratify": None, "drepDistr": None}


def scala_only(era):
    """{path of a record: {field: its value}} of the fields only the Scala projection has there, for a state of the era
    named `era`; the value is `ANY`, or the empty one the Scala side can only write. They are of other eras: `Projection.node`
    writes one form for all (`Query.scala`), and `format` is the digest's own (`StateDump.scala`). Every other object, and
    every ledger map, has the same keys on both sides."""
    index = ledger.ERA_NAMES.index(era)
    other_eras = {"": {"format": ANY, "ppup": NO_PPUP}} if index >= ledger.CONWAY else {"": {"format": ANY}, "/gov": NO_GOV}
    return {**other_eras, "/params": dict.fromkeys(ledger.params_absent(index), ANY)}


def diff(reference, scala, extra=None, path=""):
    """[(path, reference, scala)] where the two projections differ; a key that one side lacks is a difference, but for
    the fields `extra` (`scala_only`) allows the Scala side. Digests narrow a difference to buckets."""
    out, extra = [], extra or {}
    if isinstance(reference, dict) and isinstance(scala, dict):
        if is_digest(reference) or is_digest(scala):
            r, s = as_digest(reference), as_digest(scala)
            if r != s:
                bad = [i for i, (a, b) in enumerate(zip(r["buckets"], s["buckets"])) if a != b]
                out.append((path, f"{r['count']} entries, buckets {bad} differ",
                            f"{s['count']} entries, digest {s['digest'][:16]}"))
            return out
        allowed = extra.get(path, {})
        for k in sorted(set(reference) | set(scala)):
            if k not in reference and k in allowed and (allowed[k] is ANY or allowed[k] == scala[k]):
                continue
            if k not in scala or k not in reference:
                out.append((f"{path}/{k}", reference.get(k, ABSENT), scala.get(k, ABSENT)))
            else:
                out += diff(reference[k], scala[k], extra, f"{path}/{k}")
    elif isinstance(reference, list) and isinstance(scala, list) and len(reference) == len(scala):
        for i, (a, b) in enumerate(zip(reference, scala)):
            out += diff(a, b, extra, f"{path}[{i}]")
    elif reference != scala:
        out.append((path, reference, scala))
    return out


def load_dumps(directory):
    """{slot: (hash, path)} of the digests under `directory` (names `<slot>-<hash>.json`)."""
    out = {}
    for f in sorted(pathlib.Path(directory).glob("*.json")):
        slot, _, rest = f.stem.partition("-")
        out.setdefault(int(slot), []).append((rest, f))
    return out


def not_projected(reference):
    """`{"notProjected": …}` with what the state of a reference projection holds that is not compared, or nothing."""
    return {k: v for k, v in reference.items() if k == "notProjected"}


def never_compared():
    """What a match does not say, with the known omissions (`ledger.NEVER_COMPARED`), for a summary."""
    return {"scope": "a projection of the state is compared: a match is not equality of the whole state",
            "knownOmissions": [{"part": part, "reason": reason} for part, reason in ledger.NEVER_COMPARED]}


def compare_files(reference, scala_path):
    scala = json.loads(pathlib.Path(scala_path).read_text())
    ref = dict(reference)
    for said in ("era", "notProjected"):  # of the reading, not of the state
        ref.pop(said, None)
    for side in (ref, scala):  # cost models by their values: Scala keeps the bytes that were signed
        if "ppup" in side and not any(map(is_digest, side["ppup"].values())):
            side["ppup"] = eraview.proposal_values(side["ppup"])[0]
    return diff(ref, scala, scala_only(reference["era"]))


def compare_dirs(ref_dir, dump_dir, results, expected_epochs=None):
    """Pair the reference projections of `ref_dir` (see `reference.py`) with the Scala digests of `dump_dir`
    by block, compare them and write `results` (JSON: a summary and one row per epoch). Returns the summary."""
    ref_dir = pathlib.Path(ref_dir)
    index = [json.loads(line) for line in (ref_dir / "index.jsonl").read_text().splitlines()]
    ledger.require_current(index, ref_dir / "index.jsonl")
    dumps = load_dumps(dump_dir)
    rows, waiting = [], []
    for r in sorted({r["epoch"]: r for r in index}.values(), key=lambda r: r["epoch"]):
        paired = [p for h, p in dumps.get(r["slot"], []) if h == r["hash"]]
        row = {k: r[k] for k in ("epoch", "slot", "hash", "era", "utxoSize")}
        if not paired:
            waiting.append(r["epoch"])
            if r["slot"] in dumps:
                row.update(matched=False, error="the Scala digest is for another block: " +
                           ", ".join(h for h, _ in dumps[r["slot"]]))
                rows.append(row)
            continue
        reference = json.loads((ref_dir / f"{r['slot']:012d}-{r['hash']}.json").read_text())
        differences = compare_files(reference, paired[0])
        row.update(matched=not differences, differenceCount=len(differences),
                   differences=[{"path": p, "reference": str(a)[:300], "scala": str(b)[:300]}
                                for p, a, b in differences[:25]], **not_projected(reference))
        rows.append(row)
    mismatched = [r for r in rows if not r["matched"]]
    summary = {"referenceEpochs": len(index), "compared": len(rows), "matched": len(rows) - len(mismatched),
               "mismatched": len(mismatched), "waitingForScala": len(waiting),
               "firstMismatch": mismatched[0] if mismatched else None,
               "notProjected": sorted({part for r in rows for part in r.get("notProjected", ())}),
               "neverCompared": never_compared()}
    # A live comparison may still be waiting for the follower. Acceptance must also establish
    # coverage: an empty reference or duplicate epoch must never make a partial replay pass.
    summary["duplicateEpochs"] = len(index) - len({r["epoch"] for r in index})
    summary["complete"] = bool(index) and not summary["duplicateEpochs"] and not waiting and not mismatched
    if expected_epochs is not None:
        summary["expectedEpochs"] = expected_epochs
        summary["complete"] = summary["complete"] and len(index) == expected_epochs
    pathlib.Path(results).write_text(json.dumps({"summary": summary, "rows": rows}, indent=1))
    return summary
