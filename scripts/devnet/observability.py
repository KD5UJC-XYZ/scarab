# SPDX-License-Identifier: Apache-2.0
"""A node's log held against the performance observability specification and against a Haskell node's log (#1742).

The specification is the benchmarking team's, for every node implementation: the events a node writes so that
`locli` can analyse its performance, each with its payload and the moment it marks (cardano-node branch
`mkarg/observability-spec` at f96cc4d3, `bench/perf-observables-spec/`, draft 0.1). Its schemas and its example
events are vendored in `fixtures/reference/observability-spec`. Where the specification and the Haskell node differ
(its section 8), a line can hold both forms, as unknown fields are ignored: `check` reads the specification's form and
`locli_problems` the form `locli` reads (cardano-node 2d43d1c5 `bench/locli/src/Cardano/Unlog/LogObject.hs` 159-330).

The specification is a draft proposal, given little weight for now, and Scarab writes cardano-node's forms where the
two differ (#1742, the decision of 2026-12-14): a line's differences from the schemas are reported and fail nothing.
What fails a run is a difference from the Haskell nodes' lines, a key `locli` needs, an ordering rule and an absent
observable.

Three judgements, each over the parsed lines of a log:

- `check`: each line against the schemas, the observables of each tier that are absent, the ordering rules of the
  specification's section 6 that one log can show, less its rule that a leadership check comes no earlier than its
  slot, and the rule that nothing leaves the node before its slot (#1742, the decision of 2026-12-14);
- `locli_problems`: each line of a namespace `locli` reads holds what its parser requires;
- `compare`: each namespace a log shares with a Haskell node's log of the same run has the reference's `kind`,
  severities and fields, and the lines of one block agree on it.
"""
import datetime
import json
import pathlib
import re

from .util import REPO, spread

SPECIFICATION = pathlib.Path(REPO) / "fixtures" / "reference" / "observability-spec"

# The observables an implementation claims a tier with (section 1). `SwitchedToAFork` marks an action a short run may
# not hold, and so does a rejected transaction: their absence says nothing, and neither does a conditional one's.
TIERS = {
    1: ("Resources", "Forge.Loop.StartLeadershipCheck", "Forge.Loop.NodeIsLeader", "Forge.Loop.NodeNotLeader",
        "Forge.Loop.ForgedBlock", "Forge.Loop.AdoptedBlock", "ChainSync.Client.DownloadedHeader",
        "BlockFetch.Client.SendFetchRequest", "BlockFetch.Client.CompletedBlockFetch", "ChainSync.ServerHeader.Update",
        "BlockFetch.Server.SendBlock", "ChainDB.AddBlockEvent.AddedToCurrentChain",
        "ChainDB.AddBlockEvent.SwitchedToAFork"),
    2: ("Forge.Loop.BlockContext", "Forge.Loop.LedgerState", "Forge.Loop.LedgerView",
        "Forge.Loop.ForgeTickedLedgerState", "Forge.Loop.ForgingMempoolSnapshot"),
    3: ("TxSubmission.TxInbound.Collected", "TxSubmission.TxInbound.Processed", "Mempool.AddedTx", "Mempool.RemoveTxs",
        "Mempool.RejectedTx", "ChainDB.LedgerEvent.Snapshot.TookSnapshot", "LedgerMetrics"),
}
CIRCUMSTANTIAL = frozenset({"ChainDB.AddBlockEvent.SwitchedToAFork", "Mempool.RejectedTx",
                            "ChainDB.LedgerEvent.Snapshot.TookSnapshot", "LedgerMetrics"})

# What `locli`'s parser requires of each namespace's `data`: the keys it reads with `.:` (a path for a nested one).
LOCLI = {
    "Resources": ("CentiCpu", "RSS", "Threads"),
    "Forge.Loop.StartLeadershipCheck": ("slot",),
    "Forge.Loop.BlockContext": ("current slot", "tipBlockNo"),
    "Forge.Loop.LedgerState": ("slot",),
    "Forge.Loop.LedgerView": ("slot",),
    "Forge.Loop.NodeIsLeader": ("slot",),
    "Forge.Loop.NodeNotLeader": ("slot",),
    "Forge.Loop.ForgeTickedLedgerState": ("slot",),
    "Forge.Loop.ForgingMempoolSnapshot": ("slot",),
    "Forge.Loop.ForgedBlock": ("slot", "blockNo", "block", "blockPrev"),
    "Forge.Loop.AdoptedBlock": ("blockHash", "blockSize"),
    "ChainSync.Client.DownloadedHeader": ("slot", "blockNo", "block"),
    "BlockFetch.Client.SendFetchRequest": ("head", "length"),
    "BlockFetch.Client.CompletedBlockFetch": ("block",),
    "ChainSync.ServerHeader.Update": (),
    "BlockFetch.Server.SendBlock": ("block",),
    "ChainDB.AddBlockEvent.AddedToCurrentChain": ("newtip",),
    "ChainDB.LedgerEvent.Snapshot.TookSnapshot": ("enclosedTime",),
    "LedgerMetrics": ("slot", "utxoSize", "chainDensity"),
    "TxSubmission.TxInbound.Collected": ("count",),
    "TxSubmission.TxInbound.Processed": ("accepted", "rejected"),
    "Mempool.AddedTx": ("mempoolSize.numTxs",),
    "Mempool.RemoveTxs": ("mempoolSize.numTxs",),
    "Mempool.RejectedTx": (),
}

# Scarab's own lines in the reference's format (`Scarab.<Area>.<Kind>`), which no reader of the reference's takes.
OWN = "Scarab."


# ---------------------------------------------------------------- the schemas

# The JSON Schema keywords the vendored schemas use. The others are refused when the schemas are read, so that a later
# version of the specification is never checked by a reader that passes over a rule.
ANNOTATIONS = frozenset({"$schema", "$id", "$defs", "title", "description"})
KEYWORDS = frozenset({"$ref", "type", "required", "properties", "additionalProperties", "items", "pattern", "enum",
                      "const", "minimum", "minLength", "allOf", "oneOf", "not", "if", "then"})
JSON_TYPES = {"object": dict, "array": list, "string": str, "boolean": bool}


def has_type(value, name):
    if name in ("integer", "number"):
        number = isinstance(value, (int, float)) and not isinstance(value, bool)
        return number and (name == "number" or isinstance(value, int) or value.is_integer())
    return isinstance(value, JSON_TYPES[name])


class Schemas:
    """The specification's schemas, read with the standard library: the devnet scripts depend on nothing else."""

    def __init__(self, directory=SPECIFICATION):
        self.documents = {f"{name}.schema.json": json.loads((pathlib.Path(directory) / f"{name}.schema.json").read_text())
                          for name in ("envelope", "types", "observables")}
        for document in self.documents.values():
            self._known(document)
        self.catalogue = frozenset(self.documents["observables.schema.json"]["$defs"])

    def _known(self, schema):
        if not isinstance(schema, dict):
            return
        unknown = set(schema) - KEYWORDS - ANNOTATIONS
        if unknown:
            raise ValueError(f"the schemas use keywords this reader does not check: {sorted(unknown)}")
        nested = [*schema.get("$defs", {}).values(), *schema.get("properties", {}).values(),
                  *schema.get("allOf", []), *schema.get("oneOf", []),
                  *(schema[k] for k in ("items", "not", "if", "then", "additionalProperties") if k in schema)]
        for inner in nested:
            self._known(inner)

    def _resolve(self, reference, base):
        document, _, pointer = reference.partition("#")
        document = document or base
        found = self.documents[document]
        for part in [p for p in pointer.split("/") if p]:
            found = found[part]
        return found, document

    def problems(self, value, schema=None, base="observables.schema.json", path=""):
        """What `value` breaks of `schema` (a whole line of a log by default): (path, why) pairs."""
        schema = self.documents[base] if schema is None else schema
        if isinstance(schema, bool):
            return [] if schema else [(path, "not allowed")]

        def inner(v, s, where=path):
            return self.problems(v, s, base, where)
        found = []
        if "$ref" in schema:
            target, document = self._resolve(schema["$ref"], base)
            found += self.problems(value, target, document, path)
        if "type" in schema and not has_type(value, schema["type"]):
            return found + [(path, f"not of type {schema['type']}")]
        if "enum" in schema and value not in schema["enum"]:
            found.append((path, f"not one of {schema['enum']}"))
        if "const" in schema and not (type(value) is type(schema["const"]) and value == schema["const"]):
            found.append((path, f"not {schema['const']!r}"))
        if "pattern" in schema and isinstance(value, str) and not re.search(schema["pattern"], value):
            found.append((path, f"does not match {schema['pattern']}"))
        if "minLength" in schema and isinstance(value, str) and len(value) < schema["minLength"]:
            found.append((path, "too short"))
        if "minimum" in schema and has_type(value, "number") and value < schema["minimum"]:
            found.append((path, f"below {schema['minimum']}"))
        if isinstance(value, dict):
            properties = schema.get("properties", {})
            found += [(f"{path}/{key}", "missing") for key in schema.get("required", []) if key not in value]
            for key, v in value.items():
                if key in properties:
                    found += inner(v, properties[key], f"{path}/{key}")
                elif "additionalProperties" in schema:
                    found += inner(v, schema["additionalProperties"], f"{path}/{key}")
        if isinstance(value, list) and "items" in schema:
            for v in value:
                found += inner(v, schema["items"], f"{path}/*")
        for each in schema.get("allOf", []):
            found += inner(value, each)
        if "oneOf" in schema and sum(not inner(value, s) for s in schema["oneOf"]) != 1:
            found.append((path, "not exactly one of the alternatives"))
        if "not" in schema and not inner(value, schema["not"]):
            found.append((path, "holds what it must not"))
        if "if" in schema and "then" in schema and not inner(value, schema["if"]):
            found += inner(value, schema["then"])
        return found


# ---------------------------------------------------------------- reading a log

def parse(lines):
    """(the lines that are events in the envelope, the number of other lines): a log may start with lines that are
    not, and a reader skips them."""
    events, others = [], 0
    for line in lines:
        try:
            event = json.loads(line) if line.startswith("{") else None
        except json.JSONDecodeError:
            event = None
        if isinstance(event, dict) and isinstance(event.get("ns"), str) and isinstance(event.get("data"), dict):
            events.append(event)
        elif line.strip():
            others += 1
    return events, others


STAMP = re.compile(r"^(\d{4}-\d\d-\d\dT\d\d:\d\d:\d\d)(?:\.(\d{1,9}))?Z$")


def at(event):
    """The time of an event in seconds since 1970, to the nanosecond the log gives (a float holds about 0.2 µs)."""
    seconds, fraction = STAMP.match(event["at"]).groups()
    whole = datetime.datetime.fromisoformat(seconds + "+00:00").timestamp()
    return whole + int((fraction or "0").ljust(9, "0")) / 1e9


def by_namespace(events):
    found = {}
    for event in events:
        found.setdefault(event["ns"], []).append(event)
    return found


def counted(problems, example):
    """Equal problems once, with their count and the first line that has each."""
    found = {}
    for key in problems:
        entry = found.setdefault(key, {"count": 0, "example": example(key)})
        entry["count"] += 1
    return found


# ---------------------------------------------------------------- against the specification

def schema_problems(events, schemas):
    """{namespace: {"valid": n, "problems": {problem: {"count": n, "example": line}}}} of the catalogue's events, and
    of any event whose envelope is not the specification's."""
    found = {}
    for event in events:
        problems = schemas.problems(event)
        ns = event["ns"]
        if ns not in schemas.catalogue and not problems:
            continue
        entry = found.setdefault(ns, {"valid": 0, "problems": {}})
        entry["valid"] += not problems
        for path, why in problems:
            seen = entry["problems"].setdefault(f"{path}: {why}", {"count": 0, "example": event})
            seen["count"] += 1
    return found


def absent(events):
    """The observables of each tier no event is of, but those a run need not hold."""
    present = {event["ns"] for event in events}
    return {tier: [ns for ns in names if ns not in present and ns not in CIRCUMSTANTIAL]
            for tier, names in TIERS.items()}


LEADER = "Forge.Loop.NodeIsLeader"
BEFORE_CHECK = ("Forge.Loop.StartLeadershipCheck", "Forge.Loop.BlockContext", "Forge.Loop.LedgerState",
                "Forge.Loop.LedgerView")
FORGING = (LEADER, "Forge.Loop.ForgeTickedLedgerState", "Forge.Loop.ForgingMempoolSnapshot", "Forge.Loop.ForgedBlock",
           "Forge.Loop.AdoptedBlock")


def slot_of(event):
    data = event["data"]
    return data.get("slot", data.get("current slot"))


def point_hash(point):
    return point.partition("@")[0]


# How long before a led slot's onset a release build of Scarab starts forging it (`Forger.WakeMargin`, #1101 Q6). The
# reference forges at the onset, so its lines never come earlier; a line stamped to the microsecond may come 1 µs early.
LEAD = 0.05
MICROSECOND = 1e-6


def forge_order_problems(events, slot_start):
    """The forge loop's order in each slot (section 6, 1 to 3): each event no earlier than the one before it. Where a
    slot's start is known (`slot_start`: None, or a function giving the time a slot starts, or None for a slot whose
    start it does not know), nothing leaves the node before it: its `AdoptedBlock` comes no earlier than the slot's
    start, and its work no earlier than `LEAD` before it, which holds while the wall clock runs forward (a clock set
    back between the wake and the onset can start a retry earlier; a devnet's clock is not set back). The
    specification's rule that the leadership check comes no earlier than the slot is not applied: a node may build a
    block ahead, and its lines say when the work was done (#1742, the decision of 2026-12-14)."""
    slots = {}
    for event in events:
        if event["ns"] in BEFORE_CHECK + FORGING + ("Forge.Loop.NodeNotLeader",):
            slots.setdefault(slot_of(event), {}).setdefault(event["ns"], event)
    problems = []
    for slot, seen in sorted(slots.items()):
        end = FORGING if LEADER in seen else ("Forge.Loop.NodeNotLeader",)
        order = [seen[ns] for ns in BEFORE_CHECK + end if ns in seen]
        problems += [{"rule": f"{a['ns']} before {b['ns']}", "slot": slot, "seconds": round(at(a) - at(b), 6)}
                     for a, b in zip(order, order[1:]) if at(a) > at(b)]
        if not slot_start:
            continue
        start, first, adopted = slot_start(slot), seen.get(BEFORE_CHECK[0]), seen.get("Forge.Loop.AdoptedBlock")
        if start is None:
            continue
        if first and at(first) < start - LEAD - MICROSECOND:
            problems.append({"rule": f"StartLeadershipCheck no more than {round(LEAD * 1000)} ms before its slot",
                             "slot": slot, "seconds": round(start - at(first), 6)})
        if adopted and at(adopted) < start - MICROSECOND:
            problems.append({"rule": "AdoptedBlock no earlier than its slot", "slot": slot,
                             "seconds": round(start - at(adopted), 6)})
    return problems


def served(data):
    """The block a `ServerHeader.Update` rolls a peer forward to, whether the server waited for it or not."""
    return point_hash(data["addBlock"]) if "addBlock" in data else None


def leaving_problems(events, times, slot_start):
    """Nothing leaves the node before its slot: a block it forged, or forged and then discarded at the onset
    (`Scarab.Forge.ForgeDiscarded`, when the log holds it), is adopted, offered to a peer by ChainSync (any roll
    forward, not only the announcement `locli` reads) and sent no earlier than the start of its slot (`times`:
    `block_times(events)`; `slot_start` as in `forge_order_problems`, a slot whose start it does not know skipped)."""
    if not slot_start:
        return []
    slots = {e["data"]["hash"]: e["data"]["slot"] for e in events
             if e["ns"] == "Scarab.Forge.ForgeDiscarded" and e["data"].get("hash")}
    slots |= {e["data"]["block"]: slot_of(e) for e in events if e["ns"] == "Forge.Loop.ForgedBlock"}
    steps = {"adopted": times["adopted"], "announced": first_per_block(events, "ChainSync.ServerHeader.Update", served),
             "sent": times["sent"]}
    problems = []
    for block, slot in sorted(slots.items()):
        start = slot_start(slot)
        if start is None:
            continue
        problems += [{"rule": f"{step} no earlier than its slot", "block": block, "slot": slot,
                      "seconds": round(start - when[block], 6)}
                     for step, when in steps.items() if block in when and when[block] < start - MICROSECOND]
    return problems


def first_per_block(events, ns, block):
    """{block hash: the time of the first event of `ns` that names it}; `block` gives an event's hash or None."""
    found = {}
    for event in events:
        if event["ns"] == ns and (name := block(event["data"])) is not None:
            found.setdefault(name, at(event))
            found[name] = min(found[name], at(event))
    return found


def announced(data):
    """The block a `ServerHeader.Update` announces: a roll forward a waiting peer is about to be sent."""
    if data.get("blockingRead") is True and data.get("risingEdge") is True and "addBlock" in data:
        return point_hash(data["addBlock"])
    return None


def block_times(events):
    """The first time of each step of a block's way through one node, per block hash."""
    return {
        "forged": first_per_block(events, "Forge.Loop.ForgedBlock", lambda d: d["block"]),
        "noticed": first_per_block(events, "ChainSync.Client.DownloadedHeader", lambda d: d["block"]),
        "requested": first_per_block(events, "BlockFetch.Client.SendFetchRequest", lambda d: d["head"]),
        "fetched": first_per_block(events, "BlockFetch.Client.CompletedBlockFetch", lambda d: d["block"]),
        "announced": first_per_block(events, "ChainSync.ServerHeader.Update", announced),
        "sent": first_per_block(events, "BlockFetch.Server.SendBlock", lambda d: d["block"]),
        "adopted": {**first_per_block(events, "ChainDB.AddBlockEvent.SwitchedToAFork", lambda d: point_hash(d["newtip"])),
                    **first_per_block(events, "ChainDB.AddBlockEvent.AddedToCurrentChain",
                                      lambda d: point_hash(d["newtip"]))},
    }


# Section 6, "Per block": the steps in the order they must come. A request names only the newest block of its range,
# so a block fetched inside a longer range has no `requested` of its own.
BLOCK_ORDER = (("noticed", "requested"), ("requested", "fetched"), ("fetched", "adopted"), ("fetched", "announced"),
               ("fetched", "sent"))
FORGED_ORDER = (("forged", "announced"), ("forged", "sent"))


def block_order_problems(times):
    problems = []
    for block in sorted(set().union(*times.values())):
        for before, after in FORGED_ORDER if block in times["forged"] else BLOCK_ORDER:
            a, b = times[before].get(block), times[after].get(block)
            if a is not None and b is not None and a > b:
                problems.append({"rule": f"{before} before {after}", "block": block, "seconds": round(a - b, 6)})
    return problems


def alternation_problems(events):
    """`Collected` and `Processed` alternate on each connection, `Collected` first (section 6)."""
    expected, problems = {}, []
    names = ("TxSubmission.TxInbound.Collected", "TxSubmission.TxInbound.Processed")
    for event in events:
        if event["ns"] in names:
            peer = event["data"].get("peer", {}).get("connectionId")
            if event["ns"] != expected.get(peer, names[0]):
                problems.append({"rule": "Collected and Processed alternate", "peer": peer, "at": event["at"]})
            expected[peer] = names[1] if event["ns"] == names[0] else names[0]
    return problems


def sampling_problems(events):
    """`Resources` every 1000 ms, within 10% (section 4), by the median interval: one late sample on a loaded host
    is not a wrong period."""
    times = [at(e) for e in events if e["ns"] == "Resources"]
    steps = sorted(b - a for a, b in zip(times, times[1:]))
    median = steps[len(steps) // 2] if steps else None
    return [] if median is None or 0.9 <= median <= 1.1 else [{"rule": "Resources every 1000 ms", "seconds": median}]


def stopped_sampling(events):
    """In the whole log of a run, not an excerpt: samples that stop early. From the first sample to the log's last
    line there are 90% of one a second at least."""
    times = [at(e) for e in events if e["ns"] == "Resources"]
    if not times:
        return []
    expected = 0.9 * (max(at(e) for e in events) - times[0])
    return [] if len(times) >= expected - 1 else [
        {"rule": "Resources until the end", "samples": len(times), "expected": round(expected)}]


def check(events, schemas, slot_start=None):
    """A log against the specification."""
    times = block_times(events)
    return {"schema": schema_problems(events, schemas), "absent": absent(events),
            "order": forge_order_problems(events, slot_start) + leaving_problems(events, times, slot_start)
            + block_order_problems(times) + alternation_problems(events) + sampling_problems(events)}


def locli_problems(events):
    """{namespace: {"parsed": n, "missing": {key: count}}} of the namespaces `locli` reads."""
    found = {}
    for event in events:
        if event["ns"] in LOCLI:
            entry = found.setdefault(event["ns"], {"parsed": 0, "missing": {}})
            missing = [path for path in LOCLI[event["ns"]] if at_path(event["data"], path) is None]
            entry["parsed"] += not missing
            for path in missing:
                entry["missing"][path] = entry["missing"].get(path, 0) + 1
    return found


def at_path(data, path):
    for key in path.split("."):
        data = data.get(key) if isinstance(data, dict) else None
    return data


# ---------------------------------------------------------------- against a Haskell node

def json_type(value):
    for name in ("boolean", "number", "string", "array", "object"):
        if has_type(value, name):
            return name
    return "null"


def fields(data, prefix=""):
    """{path: JSON type} of an object's fields, those of its objects included."""
    found = {}
    for key, value in data.items():
        path = f"{prefix}{key}"
        found[path] = json_type(value)
        if isinstance(value, dict):
            found.update(fields(value, f"{path}."))
    return found


def shape(events):
    """What the lines of one namespace have in common: the kinds, the severities, the fields every line holds and
    each field's types."""
    shapes = [fields(e["data"]) for e in events]
    types = {}
    for each in shapes:
        for path, name in each.items():
            types.setdefault(path, set()).add(name)
    return {"kinds": {e["data"].get("kind") for e in events}, "severities": {e["sev"] for e in events},
            "always": set.intersection(*(set(s) for s in shapes)), "types": types}


# A field whose value says which other fields the line has: lines are compared with the reference's of the same value.
VARIANT = {"ChainDB.AddBlockEvent.SwitchedToAFork": "reason.reason"}


def by_variant(ns, events):
    found = {}
    for event in events:
        found.setdefault(at_path(event["data"], VARIANT[ns]) if ns in VARIANT else None, []).append(event)
    return found


def namespace_entry(ns, ours, reference):
    """The counts of a namespace's lines, what differs, and the variants of ours that the reference never wrote."""
    mine, theirs = by_variant(ns, ours), by_variant(ns, reference)
    return {"ours": len(ours), "reference": len(reference),
            "problems": [p for v in mine if v in theirs for p in shape_problems(mine[v], theirs[v])],
            "unwitnessedVariants": sorted(str(v) for v in mine if v not in theirs) if reference else []}


def shape_problems(ours, reference):
    """What keeps the lines `ours` from being read as the `reference`'s of the same namespace."""
    a, b = shape(ours), shape(reference)
    return ([f"kind {sorted(map(str, a['kinds'] - b['kinds']))}, the reference's {sorted(map(str, b['kinds']))}"]
            if a["kinds"] - b["kinds"] else []) + (
        [f"severity {sorted(a['severities'] - b['severities'])}, the reference's {sorted(b['severities'])}"]
            if a["severities"] - b["severities"] else []) + [
        f"field {path} is missing" for path in sorted(b["always"] - a["always"])] + [
        f"field {path} is {sorted(a['types'][path])}, the reference's {sorted(b['types'][path])}"
        for path in sorted(set(a["types"]) & set(b["types"])) if a["types"][path] - b["types"][path]]


# The payload two nodes must agree on for one block, per namespace: what names the block, and its facts.
BLOCK_FACTS = {
    "ChainSync.Client.DownloadedHeader": ("block", ("blockNo", "slot")),
    "BlockFetch.Client.CompletedBlockFetch": ("block", ("size",)),
}


def fact_problems(ours, reference):
    problems = []
    for ns, (key, facts) in BLOCK_FACTS.items():
        known = {e["data"][key]: e["data"] for e in reference.get(ns, [])}
        for event in ours.get(ns, []):
            other = known.get(event["data"].get(key))
            problems += [f"{ns} {fact} of {event['data'][key]}: {event['data'].get(fact)}, the reference's {other[fact]}"
                         for fact in facts if other and event["data"].get(fact) != other.get(fact)]
    return problems


STEPS = (("slot start", "noticed"), ("noticed", "requested"), ("requested", "fetched"), ("fetched", "announced"),
         ("fetched", "sent"), ("fetched", "adopted"), ("forged", "announced"), ("forged", "sent"))


def propagation(events, slot_start=None):
    """`locli`'s intervals of a block's way through one node, in milliseconds: what the specification's section 7
    computes from the first event of each step."""
    times = block_times(events)
    if slot_start:
        slots = {e["data"]["block"]: e["data"]["slot"] for e in events if e["ns"] == "ChainSync.Client.DownloadedHeader"}
        times["slot start"] = {block: start for block, slot in slots.items() if (start := slot_start(slot)) is not None}
    return {f"{a} to {b}": spread([(times[b][h] - t) * 1000 for h, t in times.get(a, {}).items() if h in times[b]], 2)
            for a, b in STEPS}


def compare(ours, references, slot_start=None):
    """`ours`, a log's events, against `references`, {node: events} of the Haskell nodes of the same run. A namespace
    the references never wrote is `unwitnessed`: nothing here shows whether its lines are the reference's."""
    mine, theirs = by_namespace(ours), by_namespace([e for events in references.values() for e in events])
    mirrored = sorted(ns for ns in mine if not ns.startswith(OWN))
    return {
        "namespaces": {ns: namespace_entry(ns, mine[ns], theirs.get(ns, [])) for ns in mirrored},
        "unwitnessed": [ns for ns in mirrored if ns not in theirs],
        "facts": fact_problems(mine, theirs),
        "propagationMs": {"ours": propagation(ours, slot_start),
                          **{node: propagation(events, slot_start) for node, events in references.items()}},
    }


def failures(report):
    """Why a `judge` report is not a pass, as text."""
    # the schemas' problems, report["specification"]["schema"], are reported and fail nothing
    found = []
    found += [f"tier {tier}: no {ns}" for tier, names in report["specification"]["absent"].items()
              for ns in names if tier in report["tiers"]]
    rules = {}
    for problem in report["specification"]["order"]:
        rules.setdefault(problem["rule"], []).append(problem)
    found += [f"order: {rule} broken {len(each)} times, first {each[0]}" for rule, each in rules.items()]
    found += [f"locli cannot read {ns}: no {key} ({count} lines)" for ns, entry in report["locli"].items()
              for key, count in entry["missing"].items()]
    found += [f"{ns}: {problem}" for ns, entry in report["comparison"]["namespaces"].items()
              for problem in entry["problems"]]
    found += [f"{ns}: no reference line to compare with" for ns in report["comparison"]["unwitnessed"]
              if ns not in CIRCUMSTANTIAL]
    found += [f"no log of {node}" for node in report["unreadable"]]
    # a log of the node's own is envelope lines only; the last may be cut off by the end of the run
    found += [f"{report['otherLines']} lines are not events"] if report["otherLines"] > 1 else []
    return found + report["comparison"]["facts"][:5]


def judge(ours, references, slot_start=None, tiers=(1, 2, 3), schemas=None, whole=False):
    """The report of one run: `ours` a node's log lines, `references` {node: log lines} of its Haskell nodes, None
    for one whose log could not be read. A run with no reference log, or one unreadable or empty, is no pass. `whole`
    says the log is a run's from its start to its end, not an excerpt."""
    events, others = parse(ours)
    reference_events = {node: parse(lines)[0] for node, lines in references.items() if lines}
    unreadable = [node for node, lines in references.items() if not lines] or ([] if references else ["any pool"])
    schemas = schemas or Schemas()
    specification = check(events, schemas, slot_start)
    report = {"lines": len(events), "otherLines": others, "unreadable": unreadable, "tiers": list(tiers),
              "specification": specification, "locli": locli_problems(events),
              "comparison": compare(events, reference_events, slot_start)}
    if whole:
        report["specification"]["order"] += stopped_sampling(events)
    return {**report, "failures": failures(report)}
