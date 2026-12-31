# SPDX-License-Identifier: Apache-2.0
"""The reference ledger state of a db-analyser snapshot, projected onto the Scala node's `/state` shape.

A snapshot directory holds `state` (the CBOR `ExtLedgerState` without the UTxO), `tables` (the UTxO,
see `mempack`) and `meta`. The ledger part follows the encodings of cardano-ledger (`EncCBOR` of
`NewEpochState` and below) as shipped in cardano-node 11.1.3, 11.2.4 and 12.0.0 (`Layout`); the pre-Conway
layouts are the ones `devnet/eraview.py` reads from LocalStateQuery, which this module reuses for the
pieces they share.
Large maps are reduced to digests (`digest.reduce`) by the caller, the UTxO is streamed.
"""
import concurrent.futures
import enum
import json
import pathlib
import sys
import zlib
from decimal import Context, Decimal, ROUND_HALF_EVEN
from fractions import Fraction

sys.path.insert(0, str(pathlib.Path(__file__).resolve().parents[1]))

from devnet import ntcquery  # noqa: E402
from . import digest, mempack  # noqa: E402

ERA_NAMES = ["byron", "shelley", "allegra", "mary", "alonzo", "babbage", "conway", "dijkstra"]
CONWAY, DIJKSTRA = 6, 7
VOTE = {0: "No", 1: "Yes", 2: "Abstain"}


# ---------------------------------------------------------------- small helpers

def cred(c):
    """A credential `[0|1, hash]` (decoded as a tuple key or a list) as the Scala `Credential.render`."""
    kind, h = c
    return f"{'keyHash' if kind == 0 else 'scriptHash'}-{h.hex()}"


def drep(d):
    d = tuple(d)
    if d[0] == 0:
        return f"drep-keyHash-{d[1].hex()}"
    if d[0] == 1:
        return f"drep-scriptHash-{d[1].hex()}"
    return "drep-alwaysAbstain" if d[0] == 2 else "drep-alwaysNoConfidence"


def nonce(n):
    return n[1].hex() if n and n[0] == 1 else None


def ratio(f):
    f = Fraction(f[0], f[1]) if isinstance(f, (list, tuple)) else Fraction(f)
    return f"{f.numerator}/{f.denominator}"


def double(f):
    """`Projection.double`: the numerator divided by the denominator in decimal64 (16 digits, half even), with the 34
    digits of decimal128, as a double."""
    f = Fraction(f[0], f[1]) if isinstance(f, (list, tuple)) else Fraction(f)
    denominator = Context(prec=16, rounding=ROUND_HALF_EVEN).create_decimal(f.denominator)
    return float(Context(prec=34, rounding=ROUND_HALF_EVEN).divide(Decimal(f.numerator), denominator))


def strict_maybe(x):
    """`StrictMaybe` encoded as a list of zero or one elements."""
    return x[0] if x else None


def hexs(b):
    return b.hex()


# ---------------------------------------------------------------- protocol parameters

SHELLEY_PP = ["txFeePerByte", "txFeeFixed", "maxBlockBodySize", "maxTxSize", "maxBlockHeaderSize",
              "stakeAddressDeposit", "stakePoolDeposit", "poolRetireMaxEpoch", "stakePoolTargetNum",
              "poolPledgeInfluence", "monetaryExpansion", "treasuryCut", "decentralization", "extraPraosEntropy",
              "protocolVersion", "minUTxOValue", "minPoolCost"]
ALONZO_PP = SHELLEY_PP[:15] + ["minPoolCost", "utxoCostPerWord", "costModels", "executionUnitPrices",
                               "maxTxExecutionUnits", "maxBlockExecutionUnits", "maxValueSize",
                               "collateralPercentage", "maxCollateralInputs"]
BABBAGE_PP = SHELLEY_PP[:12] + ["protocolVersion", "minPoolCost", "utxoCostPerByte", "costModels",
                                "executionUnitPrices", "maxTxExecutionUnits", "maxBlockExecutionUnits",
                                "maxValueSize", "collateralPercentage", "maxCollateralInputs"]
CONWAY_PP = BABBAGE_PP + ["poolVotingThresholds", "dRepVotingThresholds", "committeeMinSize",
                          "committeeMaxTermLength", "govActionLifetime", "govActionDeposit", "dRepDeposit",
                          "dRepActivity", "minFeeRefScriptCostPerByte"]
DIJKSTRA_PP = CONWAY_PP + [None] * 23  # Dijkstra's own, which `Projection.params` has no names for
POOL_THRESHOLDS = ["motionNoConfidence", "committeeNormal", "committeeNoConfidence", "hardForkInitiation",
                   "ppSecurityGroup"]
DREP_THRESHOLDS = ["motionNoConfidence", "committeeNormal", "committeeNoConfidence", "updateToConstitution",
                   "hardForkInitiation", "ppNetworkGroup", "ppEconomicGroup", "ppTechnicalGroup", "ppGovGroup",
                   "treasuryWithdrawal"]
RATIONAL_PARAMS = {"poolPledgeInfluence", "monetaryExpansion", "treasuryCut", "decentralization",
                   "minFeeRefScriptCostPerByte"}


ERA_PP = {1: SHELLEY_PP, 2: SHELLEY_PP, 3: SHELLEY_PP, 4: ALONZO_PP, 5: BABBAGE_PP, 6: CONWAY_PP, 7: DIJKSTRA_PP}


def params(era, pp):
    """`Projection.params` names and values of the era's parameters (the keys the era has)."""
    names = ERA_PP[era]
    if len(pp) != len(names):
        raise ValueError(f"era {era} parameters have {len(pp)} fields, expected {len(names)}")
    out = {}
    for name, v in zip(names, pp):
        if name is None or name == "costModels":
            continue
        if name in RATIONAL_PARAMS:
            out[name] = double(v)
        elif name == "extraPraosEntropy":
            out[name] = nonce(v)
        elif name == "protocolVersion":
            out[name] = {"major": v[0], "minor": v[1]}
        elif name == "executionUnitPrices":
            out[name] = {"priceMemory": double(v[0]), "priceSteps": double(v[1])}
        elif name in ("maxTxExecutionUnits", "maxBlockExecutionUnits"):
            out[name] = {"memory": v[0], "steps": v[1]}
        elif name == "poolVotingThresholds":
            out[name] = {k: double(x) for k, x in zip(POOL_THRESHOLDS, v)}
        elif name == "dRepVotingThresholds":
            out[name] = {k: double(x) for k, x in zip(DREP_THRESHOLDS, v)}
        else:
            out[name] = v
    return out


def params_absent(era):
    """The names of `Projection.params` that an era's parameters do not have: the Scala record is one for every era."""
    ever = {*SHELLEY_PP, *ALONZO_PP, *BABBAGE_PP, *CONWAY_PP}
    return ever - set(ERA_PP[era]) - {"costModels"}


# ---------------------------------------------------------------- the version of the projection

PROJECTION = 2  # raised when a projection of the same state changes; 1, which no row names, had no `mir` or `gov` in some eras


class OldProjection(ValueError):
    """A kept projection is of another version than the one this program makes."""


def require_current(rows, where):
    """OldProjection when an index row of `where` is of another version of the projection (`PROJECTION`)."""
    old = [row["epoch"] for row in rows if row.get("projection") != PROJECTION]
    if old:
        raise OldProjection(f"{where}: {len(old)} projections (epoch {old[0]} first) are not of version {PROJECTION}, which this "
                            "program makes and compares: regenerate them into an empty directory (`oracle_compare.py reference`)")


# ---------------------------------------------------------------- what no comparison judges

NO_FIELD = "the Scala digest has no field for it"
# (part of the state, reason): the parts known to be left out, in any era that has them. The comparison is of a projection,
# so the list does not claim to be complete. What of Dijkstra's own parts the reference held is named for the state that
# held it (`Snapshot.not_projected`). docs/running/oracle.md has the same list, which a test compares.
NEVER_COMPARED = (
    ("the block number of the tip", NO_FIELD),
    ("the tip in the header state", "only the ledger state's own tip is projected"),
    ("the slot, time, epoch and Peras round at which each era began and ended", NO_FIELD),
    ("the transition counter of the hard fork", NO_FIELD),
    ("the Peras state", NO_FIELD),
    ("the last slot of the protocol state", NO_FIELD),
    ("the nonce of the previous epoch", NO_FIELD),
    ("the slot of the last tick", NO_FIELD),
    ("the AVVM addresses set aside for Allegra", NO_FIELD),
    ("a reward update still in progress", "projected as null, as the Scala node projects its own"),
    ("the non-myopic likelihoods of the pools and their pot, in the epoch state and in a reward update", NO_FIELD),
    ("the pool and the kind of each part of a reward, and a reward of zero", "both sides write the amount a credential is paid, where there is one"),
    ("the instant stake", NO_FIELD),
    ("the cost models of the parameters", NO_FIELD),
    ("the encoding of the cost models proposed before Conway", "their values are compared"),
    ("the parameters of the previous epoch and those of the next", NO_FIELD),
    ("what a rational parameter has beyond a double", "both sides write a double"),
    ("the values a parameter change proposes, from Conway", "both sides write the keys it sets"),
    ("the parameters of the enact state but the protocol version, and its treasury", NO_FIELD),
    ("the actions the governance pulser enacts, but for their ids", "both sides write the ids"),
    ("the proposals, DRep states and pool distribution saved for the governance pulser", NO_FIELD),
    ("a pool's record in a stake snapshot: its stake and stake ratio, its owners and their stake, its VRF key, pledge, "
     "cost, margin, number of delegators and account", "the Scala digest has the pools' ids only; under 12.0 the set "
     "snapshot's pools with a delegator, and their stake, are compared as `stakeDistrib`"),
    ("the stake ratio and VRF key of a pool in the leaders' distribution, which 11.1 and 11.2 store", NO_FIELD),
    ("the epoch of the mark snapshot", NO_FIELD),
    ("the index of the pools' VRF keys", NO_FIELD),
    ("the operator and the VRF key in a pending re-registration", NO_FIELD),
    ("a pool's relays, metadata and delegators", NO_FIELD),
    ("the network of a reward account, and whether a pool's is a key's or a script's", NO_FIELD),
    ("the certificate pointers of the accounts before Conway", NO_FIELD),
    ("what the Scala node alone holds of Dijkstra's own parts: its parameters, the pools' BLS keys, the Leios committee and the "
     "endorser-block announcements", "the Scala digest has no field for them; `notProjected` names what the reference held"),
)


# ---------------------------------------------------------------- the releases' layouts

# what a Dijkstra state can hold that the Scala projection has no field for
BLS_KEY = "a pool's BLS key"
COMMITTEE = "the Leios committee, its size or the age limit of its keys"
ANNOUNCEMENT = "the last endorser-block announcement"
CERTIFIABLE = "the announcement a certificate can follow"
PARAMETERS = "Dijkstra's own protocol parameters"


class Layout(enum.Enum):
    """The release whose `state` files are read. 11.2.4 adds the Peras state as a third part of `ExtLedgerState`
    (ouroboros-consensus `88ae3dbc`, `Ouroboros/Consensus/Ledger/Extended.hs:411-433`). Its ledger records are
    cardano-ledger `95b36905`'s, in `libs/cardano-ledger-core/src/Cardano/Ledger/State/`.

    12.0.0 gives the file version 3 (ouroboros-consensus `ea09ca5b`, `Ouroboros/Consensus/Storage/LedgerDB/Snapshots.hs:455-464`),
    and the states of an era and of its protocol no version of their own (`Ouroboros/Consensus/Shelley/Ledger/Ledger.hs:841-856`,
    `Ouroboros/Consensus/Protocol/PolyPraos.hs:385-441`). Its ledger records are cardano-ledger `89d02d31`'s, those of
    the core package `48bf9494`'s. It is read in Conway and Dijkstra, the eras a 12.0.0 devnet has shown it in.

    What the Scala projection has no field for is not compared, and only Dijkstra has any of it: such a part in a
    state before Dijkstra stops the reading, and in a Dijkstra state it is named (`Snapshot.not_projected`)."""
    NODE_11_1 = "11.1.3"
    NODE_11_2 = "11.2.4"
    NODE_12_0 = "12.0.0"

    @property
    def packed(self):
        """Whether the multi-assets in `tables` are packed (`mempack.packed_assets`)."""
        return self is Layout.NODE_12_0

    def states(self, decoded):
        """(era index, header tip, the era's ledger state, its protocol's state) of a decoded `state` file."""
        version = 3 if self is Layout.NODE_12_0 else 1
        if decoded[0] != version:
            raise ValueError(f"ExtLedgerState version {decoded[0]}, and {self.name} writes {version}")
        parts = 2 if self is Layout.NODE_11_1 else 3
        ledger, header = fields(decoded[1], parts, f"ExtLedgerState of {self.name}")[:2]
        era = len(ledger) - 1  # telescope: the past eras, then the current one
        state, protocol = ledger[-1][1], header[1][-1][1]
        if self is not Layout.NODE_12_0:
            if era > CONWAY:
                raise ValueError(f"{self.name} is not read in {ERA_NAMES[era]}")
            return era, header[0], state[1], protocol[1]
        if era not in (CONWAY, DIJKSTRA):
            raise ValueError(f"{self.name} is not read in {ERA_NAMES[era]}")
        return era, header[0], fields(state, 3, "a ledger state"), protocol

    def new_epoch(self, nes):
        """[epoch, blocks of the previous epoch, of this one, epoch state, reward update] of a `NewEpochState`. 12.0.0's
        has the slot of the last tick first (`Cardano/Ledger/Shelley/LedgerState/Types.hs:396-406` of `89d02d31`)."""
        return fields(nes, 7, "NewEpochState")[1:6] if self is Layout.NODE_12_0 else nes[:5]

    def stake_distribution(self, nes, set_):
        """The pool distribution leaders are elected with, and what it holds that is not projected: 11.2.4 writes a
        pool's BLS key as a fourth field (`PoolDistr.hs:86-98` of `95b36905`). 12.0.0 stores none and derives it from the set snapshot: the
        stake of each pool that has a delegator, and the sum of the active stake, or 1 when there is none
        (`SnapShots.hs:689-704` and `Stake.hs:157-160` of `48bf9494`)."""
        if self is not Layout.NODE_12_0:
            keyed = self is Layout.NODE_11_2 and any(len(v) == 4 and v[3] for v in nes[5][0].values())
            for v in nes[5][0].values():
                fields(v, 4 if self is Layout.NODE_11_2 and len(v) == 4 else 3, "a pool of the leaders' distribution")
            return ({"total": nes[5][1], "pools": {p.hex(): v[1] for p, v in nes[5][0].items()}},
                    {BLS_KEY} if keyed else set())
        return {"total": sum(coin for coin, _ in set_[0].values()) or 1,
                "pools": {p.hex(): v[0] for p, v in set_[1].items() if v[9] > 0}}, set()

    def ledger_state(self, ls):
        """[certificate state, UTxO state] of a `LedgerState`, and what it holds that is not projected: 12.0.0's last
        endorser-block announcement (`Cardano/Ledger/Shelley/LedgerState/Types.hs:507-513` of `89d02d31`)."""
        if self is not Layout.NODE_12_0:
            return ls[:2], set()
        return fields(ls, 3, "LedgerState")[:2], {ANNOUNCEMENT} if ls[2] else set()

    def snapshots(self, snaps):
        """The plain mark, set and go snapshots of a `SnapShots`, and what they hold that is not projected. 11.2.4 wraps
        each: `[mark, epoch, committee size]`, `[set, committee]` and `[go]` (`SnapShots.hs`, `EncCBOR` of
        `MarkSnapShot`, `SetSnapShot`, `GoSnapShot`); 12.0.0's mark has the age limit of a voting key too."""
        fields(snaps, 4, "SnapShots")
        if self is Layout.NODE_11_1:
            for part in snaps[:3]:
                fields(part, 2, "a stake snapshot")
            return snaps[:3], set()
        for part, size in zip(snaps, (4 if self is Layout.NODE_12_0 else 3, 2, 1)):
            fields(part, size, "a stake snapshot's record")
        lost = {COMMITTEE} if any(size != 0 for size in snaps[0][2:]) or len(snaps[1][1]) != 0 else set()
        for part in snaps[:3]:
            for pool in part[0][1].values():
                if len(fields(pool, 11, "a pool of a stake snapshot")[5]) != 0:  # `EncCBOR StakePoolSnapShot`
                    lost.add(BLS_KEY)
        return [part[0] for part in snaps[:3]], lost

    def pool_state(self, p):
        """A `StakePoolState` in 11.1.3's fields, and what it holds that is not projected. Since 11.2.4 it has the pool's
        BLS key second (`StakePool.hs`, `EncCBOR StakePoolState`), which only a registration at protocol version 12
        sets."""
        if self is Layout.NODE_11_1:
            return fields(p, 10, "a pool state"), set()
        fields(p, 11, "a pool state")
        return [p[0], *p[2:]], {BLS_KEY} if len(p[1]) != 0 else set()

    def future_pool(self, p):
        """The `StakePoolParams` of a re-registration in the fields without a BLS key, and what they hold that is not
        projected: from version 12 of the encoding, Dijkstra's, a key is third where the pool has one (`StakePool.hs:789-813`
        of `48bf9494`, `withStakePoolParamsFlatEncoding`)."""
        if self is Layout.NODE_12_0 and len(p) == 10:
            return [*p[:2], *p[3:]], {BLS_KEY}
        return fields(p, 9, "future pool parameters"), set()

    def pool_states(self, pstate):
        """(pools, future parameters, retiring) of a `PState`, and what it holds that is not projected. 12.0.0's has the
        hashes of the BLS keys last (`Cardano/Ledger/State/CertState.hs:272-274` of `48bf9494`)."""
        lost = set()
        if self is Layout.NODE_12_0 and len(fields(pstate, 5, "PState")[4]) != 0:
            lost.add(BLS_KEY)
        read = []
        for of, records in ((self.pool_state, pstate[1]), (self.future_pool, pstate[2])):
            rows = {pool: of(record) for pool, record in records.items()}
            lost = lost.union(*(more for _, more in rows.values()))
            read.append({pool: row for pool, (row, _) in rows.items()})
        return (*read, pstate[3]), lost


def fields(record, size, what):
    if len(record) != size:
        raise ValueError(f"{what} has {len(record)} fields, expected {size}")
    return record


# ---------------------------------------------------------------- pieces shared by all eras

def pool_params(p):
    """Pool state [vrf, pledge, cost, margin, [net, reward], owners, relays, metadata, deposit, delegators]
    or, for future parameters, plain `StakePoolParams` [operator, vrf, pledge, cost, margin, reward account, ...]."""
    if len(p) == 9:
        rw = p[5][1:] if isinstance(p[5], bytes) else p[5][1]
        p = [p[1], p[2], p[3], p[4], [0, rw], p[6]]
    return {"pledge": p[1], "cost": p[2], "margin": ratio(p[3]), "rewardAccount": p[4][1].hex(),
            "owners": sorted(o.hex() for o in p[5])}


def snapshot(s):
    """Stake snapshot [stake {cred: [coin, pool]}, pools {pool: ...}] (Conway: pool snapshots, same shape)."""
    stake, delegations = {}, {}
    for c, (coin, pool) in s[0].items():
        stake[cred(c)] = coin
        delegations[cred(c)] = pool.hex()
    return {"stake": stake, "delegations": delegations, "pools": sorted(p.hex() for p in s[1])}


def previous_major(govs, index):
    try:
        pp = govs[3]
        return pp[14][0] if index < 5 else pp[12][0]
    except (IndexError, TypeError, KeyError):
        return None


def aggregated_pre_allegra(entries):
    return min(entries, key=lambda e: (0 if e[0] == 1 else 1, e[1]))[2]


def reward_update(ru, govs, index):
    """The pending reward update (`possibleRewardUpdate`); None while there is none or it still pulses."""
    if not (ru and len(ru) == 1):
        return None
    body = ru[0]
    r = body[1] if isinstance(body, list) and len(body) == 2 else body
    if not (isinstance(r, list) and len(r) >= 4):
        return None
    pre_allegra = previous_major(govs, index) in (0, 1, 2)
    rs = {}
    for c, entries in r[2].items():
        kept = aggregated_pre_allegra(entries) if pre_allegra else sum(e[2] for e in entries)
        rs[cred(c)] = rs.get(cred(c), 0) + kept
    return {"deltaT": r[0], "deltaR": -r[1], "deltaF": -r[3], "rs": {k: v for k, v in rs.items() if v}}


def chain_dep_state(dep, index):
    """Nonces and opcert counters of the TPraos (Shelley..Alonzo) or Praos (since Babbage) state, and what it holds that
    is not projected: Dijkstra's has the announcement a certificate can follow last."""
    state, lost = dep, set()
    if index < 5:
        state = state[1]
        counters = state[0][0]
        evolving, candidate = state[0][1], state[0][2]
        epoch_nonce, last_block = state[1][0], state[1][1]
        lab = state[2]
    else:
        fields(state, 9 if index == DIJKSTRA else 8, "PraosState")
        if index == DIJKSTRA and state[8] != [0]:
            lost = {CERTIFIABLE}
        counters, evolving, candidate, epoch_nonce, lab, last_block = state[1], state[2], state[3], state[4], state[6], state[7]
    return {"epochNonce": nonce(epoch_nonce), "evolvingNonce": nonce(evolving), "candidateNonce": nonce(candidate),
            "labNonce": nonce(lab), "lastEpochBlockNonce": nonce(last_block),
            "oCertCounters": {p.hex(): n for p, n in counters.items()}}, lost


# ---------------------------------------------------------------- Conway governance

def anchor(a):
    return {"url": a[0], "hash": a[1].hex()}


def maybe_anchor(x):
    """An anchor, or none: `null`, or a `StrictMaybe` list of zero or one anchors, or the anchor itself."""
    if x is None or x == []:
        return None
    if len(x) == 1 and isinstance(x[0], list):
        return anchor(x[0])
    return anchor(x)


def reward_account_cred(raw):
    """The credential of a reward account (header byte 0xe0/0xe1 key hash, 0xf0/0xf1 script hash)."""
    return f"{'scriptHash' if raw[0] & 0x10 else 'keyHash'}-{raw[1:].hex()}"


def action_id(a):
    return f"{a[0].hex()}#{a[1]}"


def opt_id(a):
    return None if a is None else action_id(a)


def purpose_id(x):
    """A `StrictMaybe GovPurposeId` (list of zero or one ids)."""
    return None if not x else action_id(x[0])


def gov_action(g):
    tag = g[0]
    if tag == 6:
        return {"tag": "InfoAction"}
    if tag == 0:
        return {"tag": "ParameterChange", "prev": opt_id(g[1]), "keys": sorted(g[2]),
                "policy": g[3].hex() if g[3] else None}
    if tag == 1:
        return {"tag": "HardForkInitiation", "prev": opt_id(g[1]), "version": [g[2][0], g[2][1]]}
    if tag == 2:
        withdrawals = {}
        for account, amount in g[1].items():
            key = reward_account_cred(account)
            withdrawals[key] = withdrawals.get(key, 0) + amount
        return {"tag": "TreasuryWithdrawals", "withdrawals": withdrawals, "policy": g[2].hex() if g[2] else None}
    if tag == 3:
        return {"tag": "NoConfidence", "prev": opt_id(g[1])}
    if tag == 4:
        return {"tag": "UpdateCommittee", "prev": opt_id(g[1]), "removed": sorted(cred(c) for c in g[2]),
                "added": {cred(c): e for c, e in g[3].items()}, "threshold": ratio(g[4])}
    if tag == 5:
        return {"tag": "NewConstitution", "prev": opt_id(g[1]), "anchor": anchor(g[2][0]),
                "script": g[2][1].hex() if g[2][1] else None}
    raise ValueError(f"unknown governance action {tag}")


def votes(m, key):
    return {key(k): VOTE[v] for k, v in m.items()}


def proposal(g):
    """GovActionState [id, committeeVotes, drepVotes, poolVotes, proposalProcedure, proposedIn, expiresAfter]."""
    pp = g[4]
    return {"id": action_id(g[0]), "deposit": pp[0], "returnAccount": reward_account_cred(pp[1]),
            "anchor": anchor(pp[3]), "action": gov_action(pp[2]),
            "committeeVotes": votes(g[1], cred), "drepVotes": votes(g[2], cred),
            "poolVotes": votes(g[3], lambda k: k.hex()), "proposedIn": g[5], "expiresAfter": g[6]}


def committee(c):
    """`StrictMaybe Committee`: a list of zero or one [members {cred: epoch}, threshold]."""
    c = strict_maybe(c)
    if c is None:
        return None
    return {"members": {cred(k): v for k, v in c[0].items()}, "threshold": ratio(c[1])}


def constitution(c):
    return {"anchor": anchor(c[0]), "script": c[1].hex() if c[1] else None}


def prev_ids(p):
    return {"ParamUpdate": purpose_id(p[0]), "HardFork": purpose_id(p[1]),
            "Committee": purpose_id(p[2]), "Constitution": purpose_id(p[3])}


def committee_state(cs):
    out = {}
    for k, v in cs.items():
        if v[0] == 0:
            out[cred(k)] = {"hot": cred(v[1])}
        else:
            out[cred(k)] = {"resigned": True, "anchor": maybe_anchor(v[1])}
    return out


def gov(govs, vstate, donation):
    """The Scala `gov` projection from ConwayGovState [proposals, committee, constitution, cur, prev, future, pulser]."""
    proposals, comm, const, pulser = govs[0], govs[1], govs[2], govs[6]
    snapshot_part, ratify = pulser[0], pulser[1]
    enact = ratify[0]
    return {
        "proposals": [proposal(g) for g in proposals[1]],
        "committee": committee(comm),
        "constitution": constitution(const),
        "committeeState": committee_state(vstate[1]),
        "prevGovActionIds": prev_ids(proposals[0]),
        "ratify": {
            "enacted": [action_id(g[0]) for g in ratify[1]],
            "expired": sorted(action_id(a) for a in ratify[2]),
            "delayed": ratify[3],
            "committee": committee(enact[0]),
            "constitution": constitution(enact[1]),
            "prevGovActionIds": prev_ids(enact[6]),
            "withdrawals": {cred(c): v for c, v in enact[5].items()},
            "protocolVersion": [enact[2][12][0], enact[2][12][1]],
        },
        "drepDistr": {drep(k): v for k, v in snapshot_part[1].items()},
        "donation": donation,
    }


# ---------------------------------------------------------------- the snapshot

def file_crc(path):
    """The CRC-32 of a file, read in parts."""
    crc = 0
    with path.open("rb") as stream:
        while part := stream.read(1 << 20):
            crc = zlib.crc32(part, crc)
    return crc


def snapshot_checksum(directory):
    """The checksum `meta` has: the CRC-32 of the decimal CRC-32 of `state` followed by that of `tables`. The three
    pinned releases compute it alike (ouroboros-consensus 82ecba32, 88ae3dbc and ea09ca5b, `Ouroboros/Consensus/Util/CRC.hs:20-26`,
    `crcOfConcat`) and refuse a snapshot that has another (ea09ca5b, `Storage/LedgerDB/V2/InMemory.hs:264-268`)."""
    return zlib.crc32("".join(str(file_crc(directory / part)) for part in ("state", "tables")).encode())


class Snapshot:
    """A db-analyser snapshot directory, decoded; ValueError for one whose files are not whole."""

    def __init__(self, path, layout=Layout.NODE_11_1):
        self.layout = layout
        self.path = pathlib.Path(path)
        self.meta = json.loads((self.path / "meta").read_text())
        checksum = snapshot_checksum(self.path)
        if self.meta.get("checksum") != checksum:
            raise ValueError(f"{self.path} is damaged: its files have the checksum {checksum}, and meta says "
                             f"{self.meta.get('checksum')}")
        raw = (self.path / "state").read_bytes()
        decoded, end = ntcquery.decode(raw)
        if end != len(raw):
            raise ValueError(f"{self.path / 'state'} has {len(raw) - end} bytes after the state")
        # state: [tip, NewEpochState, transition, ...]
        self.era, self.header_tip, self.state, self.dep = layout.states(decoded)
        self.not_projected = []  # what the state holds that `projection` left out, in words

    def left_out(self, *parts):
        """Name what a projection leaves out; ValueError in an era before Dijkstra, which has none of it."""
        lost = set().union(*parts)
        if lost and self.era < DIJKSTRA:
            raise ValueError(f"{', '.join(sorted(lost))}: no era before Dijkstra has it")
        self.not_projected = sorted(lost)

    def utxo_map(self):
        """The whole UTxO as {txin: output} (drill-down on small states)."""
        buf = (self.path / "tables").read_bytes()
        return {key: mempack.tx_out(self.era, value, self.layout.packed) for key, value in mempack.read_tables(buf)}

    def table_entries(self):
        """(bytes, offsets of the entries, their end) of `tables`; ValueError unless the file is whole."""
        buf = (self.path / "tables").read_bytes()
        return buf, *mempack.table_entries(buf)

    def utxo_digest(self, workers=1):
        """The digest of the UTxO; `workers` > 1 splits the file into byte ranges digested in processes."""
        buf, offsets, end = self.table_entries()
        if workers <= 1 or len(offsets) < 20000:
            d = digest.Digest()
            for key, value in mempack.read_entries(buf, offsets[0] if offsets else end, end):
                d.add(key, digest.canon(mempack.tx_out(self.era, value, self.layout.packed)))
            return d.json()
        cuts = [offsets[i * len(offsets) // (workers * 4)] for i in range(workers * 4)] + [end]
        total = digest.Digest()
        with concurrent.futures.ProcessPoolExecutor(max_workers=workers) as pool:
            jobs = [pool.submit(_digest_range, str(self.path / "tables"), self.era, self.layout.packed, a, b)
                    for a, b in zip(cuts, cuts[1:]) if a < b]
            for job in jobs:
                total.merge(job.result())
        return total.json()

    def projection(self, with_utxo=True, workers=1):
        """The comparable projection (large maps are not reduced yet)."""
        era = self.era
        tip, nes = self.state[0], self.state[1]
        epoch, before, current, es, ru = self.layout.new_epoch(nes)
        (treasury, reserves), ls, snaps = es[0], es[1], es[2]
        (cert, ust), announced = self.layout.ledger_state(ls)
        if ust[0]:
            raise ValueError("a state file with outputs in it: the UTxO is read from tables")
        govs = ust[3]
        (mark, set_, go), seated = self.layout.snapshots(snaps)
        (pools, future, retiring), keyed = self.layout.pool_states(cert[1] if era >= CONWAY else cert[0])
        protocol, certifiable = chain_dep_state(self.dep, era)
        leaders, leader_keys = self.layout.stake_distribution(nes, set_)
        self.left_out(announced, seated, keyed, leader_keys, certifiable, {PARAMETERS} if era == DIJKSTRA else set())
        view = {
            "point": {"slot": tip[0][0], "hash": tip[0][2].hex()},
            "epoch": epoch,
            "fees": ust[2], "deposited": ust[1], "treasury": treasury, "reserves": reserves,
            "blocksCurrent": {p.hex(): n for p, n in current.items()},
            "blocksBefore": {p.hex(): n for p, n in before.items()},
            "snapshots": {"mark": snapshot(mark), "set": snapshot(set_), "go": snapshot(go),
                          "fee": snaps[3]},
            "rewardUpdate": reward_update(ru, govs, era),
            "stakeDistrib": leaders,
            "protocolState": protocol,
        }
        if era >= 6:
            vstate, _, dstate = cert
            accounts = {cred(c): {"balance": a[0], "deposit": a[1], "spool": a[2].hex() if a[2] else None,
                                  "drep": drep(a[3]) if a[3] else None} for c, a in dstate[0].items()}
            view["accounts"] = accounts
            view["dreps"] = {cred(c): {"deposit": d[2], "expiry": d[0],
                                       "anchor": None if not d[1] else anchor(d[1][0]),
                                       "delegators": sorted(cred(x) for x in d[3])} for c, d in vstate[0].items()}
            view["numDormantEpochs"] = vstate[2]
            view["params"] = params(era, govs[3])
            view["gov"] = gov(govs, vstate, ust[5])
        else:
            _, dstate = cert
            view["accounts"] = {cred(c): {"balance": a[1], "deposit": a[2], "spool": a[3].hex() if a[3] else None,
                                          "drep": None} for c, a in dstate[0][0].items()}
            view["dreps"] = {}
            view["numDormantEpochs"] = 0
            view["params"] = params(era, govs[2])
            view["gov"] = {"donation": ust[5]}
            view["ppup"] = {"current": self.updates(govs[0]), "future": self.updates(govs[1])}
        fgen, gen, mir = dstate[1:]
        view["mir"] = {"reserves": {cred(c): v for c, v in mir[0].items()},
                       "treasury": {cred(c): v for c, v in mir[1].items()},
                       "deltaReserves": mir[2], "deltaTreasury": mir[3]}
        view["genDelegs"] = {g.hex(): {"delegate": v[0].hex(), "vrf": v[1].hex()} for g, v in gen.items()}
        view["futureGenDelegs"] = sorted(
            ({"slot": k[0], "genesisKey": k[1].hex(), "delegate": v[0].hex(), "vrf": v[1].hex()} for k, v in fgen.items()),
            key=lambda f: (f["slot"], f["genesisKey"]))
        view["pools"] = {p.hex(): {"deposit": v[8], "vrf": v[0].hex()} for p, v in pools.items()}
        view["poolParams"] = {p.hex(): pool_params(v) for p, v in pools.items()}
        view["futurePools"] = {p.hex(): pool_params(v) for p, v in future.items()}
        view["retiring"] = {p.hex(): e for p, e in retiring.items()}
        if with_utxo:
            view["utxo"] = self.utxo_digest(workers)
        return view

    @staticmethod
    def updates(m):
        from devnet import eraview
        return eraview.updates(m)


def _digest_range(path, era, packed, start, end):
    """Worker: the digest state of the UTxO entries in a byte range of a tables file."""
    buf = pathlib.Path(path).read_bytes()
    d = digest.Digest()
    for key, value in mempack.read_entries(buf, start, end):
        d.add(key, digest.canon(mempack.tx_out(era, value, packed)))
    return d.state()


def reduced(snapshot_dir, workers=1, layout=Layout.NODE_11_1):
    """The projection of a snapshot with its large maps reduced to digests (the UTxO already is one)."""
    s = Snapshot(snapshot_dir, layout)
    view = s.projection(workers=workers)
    utxo = view.pop("utxo")
    out = digest.reduce(view)
    out["utxo"] = utxo
    out["era"] = ERA_NAMES[s.era]
    if s.not_projected:
        out["notProjected"] = s.not_projected
    return out
