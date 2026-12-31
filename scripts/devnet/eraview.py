# SPDX-License-Identifier: Apache-2.0
"""The reference ledger of a Shelley..Babbage chain, projected onto the Scala node's `/state` shape.

cardano-cli 11.2.3 cannot print the ledger state before Conway, so the reference side comes from
the node's own LocalStateQuery answers (`ntcquery`): DebugNewEpochState (the ledger without its
UTxO), the whole UTxO, DebugChainDepState (nonces and opcert counters) and the ledger tip.
Protocol parameters come from `cardano-cli query protocol-parameters`, which works in every era.
"""
from fractions import Fraction

from . import cborspan
from . import eratx
from . import ntcquery

ERA_INDEX = {"shelley": 1, "allegra": 2, "mary": 3, "alonzo": 4, "babbage": 5, "conway": 6}
ERA_NAMES = {i: e for e, i in ERA_INDEX.items()}

Q_LEDGER_TIP, Q_UTXO_WHOLE, Q_NEW_EPOCH_STATE, Q_CHAIN_DEP_STATE = 0, 7, 12, 13


def cred(c):
    """A CBOR credential `[0|1, hash]` (the first tuple form of decoded map keys) as the ledger's JSON key."""
    kind, h = c
    return f"{'keyHash' if kind == 0 else 'scriptHash'}-{h.hex()}"


def nonce(n):
    return n[1].hex() if n and n[0] == 1 else None


def ratio(f):
    f = Fraction(f)
    return f"{f.numerator}/{f.denominator}"


def tup(x):
    return ntcquery._hashable(x)


def untuple(x):
    return list(x) if isinstance(x, tuple) else x


def pool_state(p):
    """The pool state [vrf, pledge, cost, margin, [net, reward], owners, relays, metadata, deposit, delegators], from
    that record or from cardano-ledger 29a7d656's (cardano-node 11.2.4), which has the voting key after the VRF hash
    (`Cardano/Ledger/State/StakePool.hs:220-234`)."""
    return p[:1] + p[2:] if len(p) == 11 else p


def pool_params(p):
    """Those of a pool state (`pool_state`) or, for future parameters, of plain parameters
    [operator, vrf, pledge, cost, margin, reward account, ...]."""
    p = pool_state(p)
    if len(p) == 9:  # StakePoolParams: operator first, reward account as 29 raw bytes
        rw = p[5][1:] if isinstance(p[5], bytes) else p[5][1]
        p = [p[1], p[2], p[3], p[4], [0, rw], p[6]]
    return {"pledge": p[1], "cost": p[2], "margin": ratio(p[3]), "rewardAccount": p[4][1].hex(),
            "owners": sorted(o.hex() for o in p[5])}


def snapshot(s):
    """A stake snapshot `[active stake, pools]`. From cardano-ledger 29a7d656 (cardano-node 11.2.4) each of the three
    holds it as its first field, mark `[snapshot, epoch, committee size]`, set `[snapshot, committee]` and go
    `[snapshot]` (`Cardano/Ledger/State/SnapShots.hs:397-403, 439-447, 479-483`)."""
    if not isinstance(s[0], dict):
        s = s[0]
    stake, delegations = {}, {}
    for c, (coin, pool) in s[0].items():
        stake[cred(c)] = coin
        delegations[cred(c)] = pool.hex()
    return {"stake": stake, "delegations": delegations, "pools": sorted(p.hex() for p in s[1])}


def tx_out(o):
    """Output in either the legacy array form or the Babbage map form, as the Scala projection."""
    if isinstance(o, dict):
        address, v, datum, script = o.get(0), o.get(1), o.get(2), o.get(3)
    else:
        address, v, datum, script = o[0], o[1], o[2] if len(o) > 2 else None, None
        if datum is not None:
            datum = [0, datum]
    out = {"address": address.hex()}
    if isinstance(v, list):
        out["lovelace"] = v[0]
        assets = {p.hex(): {n.hex(): q for n, q in names.items() if q} for p, names in v[1].items()}
        assets = {p: n for p, n in assets.items() if n}
        if assets:
            out["assets"] = assets
    else:
        out["lovelace"] = v
    if datum is not None:
        if datum[0] == 0:
            out["datumHash"] = datum[1].hex()
        else:
            out["inlineDatum"] = datum[1].value.hex() if isinstance(datum[1], ntcquery.Tagged) else datum[1].hex()
    if script is not None:
        out["scriptRef"] = script_ref_hash(script.value if isinstance(script, ntcquery.Tagged) else script)
    return out


def script_ref_hash(raw):
    """The hash of a reference script `[language, script]` (the payload of its `#6.24`), over the script's
    original bytes as the ledger hashes it: `hashScript` (cardano-ledger f649f975
    libs/cardano-ledger-core/src/Cardano/Ledger/Core.hs:603-608) is `scriptPrefixTag <> originalBytes`. A native
    script is its CBOR span as received, never a re-encoding (an indefinite-length list and a definite one hash
    differently); a Plutus script is the content of its byte string."""
    spans = cborspan.children(raw, 0)
    if len(spans) != 2:
        raise ValueError(f"a reference script is a pair, not {len(spans)} items")
    kind, body = ntcquery.decode(raw)[0]
    payload = raw[spans[1][0]:spans[1][1]] if kind == 0 else body
    return eratx.blake2b(bytes([kind]) + payload, 28).hex()


def updates(m):
    """{genesis hash: {param index: canonical CBOR hex}} (the Scala side keeps each field's original bytes)."""
    out = {}
    for g, fields in m.items():
        out[g.hex()] = {str(i): eratx.enc(_cbor_value(v)).hex() for i, v in sorted(fields.items())}
    return out


def cost_model_values(raw_hex):
    """Decode every language/parameter while ignoring only CBOR container length forms.

    Query.scala exposes original proposal field bytes; the reference state query exposes a
    decoded CostModels value. Validate the complete field and compare that value instead of
    contrasting its reference re-encoding with original signed-transaction bytes. Of a language named
    twice the last entry counts, as in the reference before Conway (`CostModels.hs:306-316` of cardano-ledger `f649f975`).
    """
    raw = bytes.fromhex(raw_hex)
    if not raw or raw[0] >> 5 != 5:
        raise ValueError("proposal cost models must be a CBOR map")
    info, pos = raw[0] & 31, 1
    if info < 24:
        count = info
    elif info in (24, 25, 26, 27):
        size = 1 << (info - 24)
        if pos + size > len(raw):
            raise ValueError("truncated proposal cost-model map header")
        count, pos = int.from_bytes(raw[pos:pos + size], "big"), pos + size
    elif info == 31:
        count = None
    else:
        raise ValueError("invalid proposal cost-model map header")
    values = {}
    while count is None or count:
        if pos >= len(raw):
            raise ValueError("truncated proposal cost-model map")
        if count is None and raw[pos] == 0xff:
            pos += 1
            break
        try:
            language, pos = ntcquery.decode(raw, pos)
            parameters, pos = ntcquery.decode(raw, pos)
        except (ntcquery.Incomplete, IndexError, TypeError) as error:
            raise ValueError("malformed proposal cost-model entry") from error
        if type(language) is not int or not 0 <= language <= 255:
            raise ValueError("proposal cost-model languages must be Word8 values")
        if not isinstance(parameters, list) or any(type(n) is not int or not -(2 ** 63) <= n < 2 ** 63
                                                   for n in parameters):
            raise ValueError("proposal cost-model parameters must be complete Int64 vectors")
        values[str(language)] = parameters
        if count is not None:
            count -= 1
    if pos != len(raw):
        raise ValueError("trailing bytes after proposal cost models")
    return values


def proposal_values(ppup):
    """Compare field 18 as complete CostModels values, retaining separate original encodings.

    Both current/future proposals and all proposers/fields remain present. Other parameter
    fields retain their existing comparison representation. No transaction or node state is
    rewritten; returned dictionaries are independent projections of the inputs.
    """
    semantic, encodings = {}, {}
    for phase, proposals in ppup.items():
        semantic[phase], encodings[phase] = {}, {}
        for genesis, fields in proposals.items():
            semantic[phase][genesis] = dict(fields)
            if "18" in fields:
                encodings[phase][genesis] = fields["18"]
                semantic[phase][genesis]["18"] = cost_model_values(fields["18"])
    return semantic, encodings


def _cbor_value(v):
    if isinstance(v, Fraction):
        return eratx.Tag(30, [v.numerator, v.denominator])
    if isinstance(v, list):
        return [_cbor_value(i) for i in v]
    if isinstance(v, dict):
        return {k: _cbor_value(x) for k, x in v.items()}
    return v


class EraLeft(RuntimeError):
    """The acquired state is of an era a pre-Conway view is not built for."""


def reference_pre_conway(era, session, protocol_params):
    """The comparable view of the acquired state. `session` is an acquired LocalStateQuery. Its queries ask the era
    of the state that was acquired, as the era battery does (`ntcquery.acquired_shelley_era`), so that a round across
    an era boundary compares one era on both nodes; `era` is the caller's era and is not asked."""
    index = ntcquery.acquired_shelley_era(session)
    if index >= ERA_INDEX["conway"]:
        raise EraLeft(f"the acquired state is of era {ERA_NAMES[index]}, not a pre-Conway one")
    tip = session.ledger_query(index, [Q_LEDGER_TIP])
    nes = session.ledger_query(index, [Q_NEW_EPOCH_STATE])
    utxo = session.ledger_query(index, [Q_UTXO_WHOLE])
    dep = session.ledger_query(index, [Q_CHAIN_DEP_STATE])
    epoch, before, current, es, ru, distr = nes[0], nes[1], nes[2], nes[3], nes[4], nes[5]
    (treasury, reserves), ls, snaps = es[0], es[1], es[2]
    cert, ust = ls[0], ls[1]
    pstate, dstate = cert[0], cert[1]
    accounts = {cred(c): {"balance": a[1], "deposit": a[2], "spool": a[3].hex() if a[3] else None, "drep": None}
                for c, a in dstate[0][0].items()}
    mir = dstate[3]
    govs = ust[3]
    future_gen = [{"slot": k[0], "genesisKey": k[1].hex(), "delegate": v[0].hex(), "vrf": v[1].hex()}
                  for k, v in dstate[1].items()]
    rewards, evidence = None, None
    if ru and len(ru) == 1:
        body = ru[0]
        r = body[1] if isinstance(body, list) and len(body) == 2 else body
        if isinstance(r, list) and len(r) >= 4:
            rs = {}
            pre_allegra = previous_major(govs, index) in (0, 1, 2)
            several, ignored = 0, 0
            for c, entries in r[2].items():
                kept = aggregated_pre_allegra(entries) if pre_allegra else sum(e[2] for e in entries)
                rs[cred(c)] = rs.get(cred(c), 0) + kept
                if len(entries) > 1:
                    several += 1
                    ignored += sum(e[2] for e in entries) - kept
            evidence = {"previousMajor": previous_major(govs, index), "accounts": len(r[2]),
                        "withSeveralRewards": several, "ignoredByAggregation": ignored}
            rewards = {"deltaT": r[0], "deltaR": -r[1], "deltaF": -r[3], "rs": {k: v for k, v in rs.items() if v}}
    view = {
        "epoch": epoch,
        "utxo": {f"{k[0].hex()}#{k[1]}": tx_out(v) for k, v in utxo.items()},
        "fees": ust[2], "deposited": ust[1], "treasury": treasury, "reserves": reserves,
        "accounts": accounts,
        "pools": {p.hex(): {"deposit": pool_state(v)[8], "vrf": v[0].hex()} for p, v in pstate[1].items()},
        "poolParams": {p.hex(): pool_params(v) for p, v in pstate[1].items()},
        "futurePools": {p.hex(): pool_params(v) for p, v in pstate[2].items()},
        "retiring": {p.hex(): e for p, e in pstate[3].items()},
        "dreps": {}, "numDormantEpochs": 0,
        "blocksCurrent": {p.hex(): n for p, n in current.items()},
        "blocksBefore": {p.hex(): n for p, n in before.items()},
        "snapshots": {"mark": snapshot(snaps[0]), "set": snapshot(snaps[1]), "go": snapshot(snaps[2]),
                      "fee": snaps[3]},
        "rewardUpdate": rewards,
        "stakeDistrib": {"total": distr[1], "pools": {p.hex(): v[1] for p, v in distr[0].items()}},
        "genDelegs": {g.hex(): {"delegate": v[0].hex(), "vrf": v[1].hex()} for g, v in dstate[2].items()},
        "futureGenDelegs": sorted(future_gen, key=lambda f: (f["slot"], f["genesisKey"])),
        "ppup": {"current": updates(govs[0]), "future": updates(govs[1])},
        "mir": {"reserves": {cred(c): v for c, v in mir[0].items() if v},
                "treasury": {cred(c): v for c, v in mir[1].items() if v},
                "deltaReserves": mir[2], "deltaTreasury": mir[3]},
        "params": params_view(protocol_params, index),
        "protocolState": chain_dep_state(dep, index),
    }
    view["_era"] = ERA_NAMES[index]
    if evidence:
        view["_evidence"] = {"rewardUpdate": evidence}
    return {"slot": tip[0], "hash": tip[1].hex()}, view


def previous_major(govs, index):
    """Protocol major version of the previous epoch's parameters (`sgsPrevPParams`), which decide how
    the reward update is applied; None when the layout is not the expected one."""
    try:
        pp = govs[3]
        return pp[14][0] if index < ERA_INDEX["babbage"] else pp[12][0]
    except (IndexError, TypeError, KeyError):
        return None


def aggregated_pre_allegra(entries):
    """Before Allegra an account keeps one reward of its set: `Set.deleteFindMin` under `Ord Reward`, where a
    leader reward (type 1) sorts before a member reward (type 0), then pools compare by id."""
    return min(entries, key=lambda e: (0 if e[0] == 1 else 1, e[1]))[2]


def params_view(pp, index):
    """cardano-cli's JSON, minus the cost models, with the Alonzo per-word cost under the Scala name."""
    out = {k: v for k, v in pp.items() if k != "costModels"}
    if index < ERA_INDEX["babbage"] and "utxoCostPerByte" in out:
        out["utxoCostPerWord"] = out.pop("utxoCostPerByte")
    return out


def chain_dep_state(dep, index):
    """TPraos (Shelley..Alonzo) or Praos (Babbage) chain-dependent state."""
    state = dep[1]
    if index < ERA_INDEX["babbage"]:
        state = state[1]
        counters = state[0][0]
        evolving, candidate = state[0][1], state[0][2]
        epoch_nonce, last_block = state[1][0], state[1][1]
        lab = state[2]
    else:
        counters, evolving, candidate, epoch_nonce, lab, last_block = state[1], state[2], state[3], state[4], state[6], state[7]
    return {"epochNonce": nonce(epoch_nonce), "evolvingNonce": nonce(evolving), "candidateNonce": nonce(candidate),
            "labNonce": nonce(lab), "lastEpochBlockNonce": nonce(last_block),
            "oCertCounters": {p.hex(): n for p, n in counters.items()}}
