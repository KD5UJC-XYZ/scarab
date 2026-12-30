# SPDX-License-Identifier: Apache-2.0
"""The cases the load of `e2e` has to run in each era, and what became of each.

`CASES` is the one list: a case passes when a block of its era on the reference's final chain holds its transaction, or
when that era's ledger refused it with exactly the failures named here. Whatever else happened to it, and a case that
nothing was recorded of, keeps the run from passing (CNF-2). The load records what it sees (`Cases.record`,
`Cases.refused`), the blocks are looked up once at the end (`Cases.settle`), and the load decides nothing.

The legacy and auxiliary Plutus cases, the LocalTxMonitor checks and the extended governance stages have judges of
their own (`eraplutus`, `eraauxiliary`, `eramonitor`, `govextra`). No other judge covers the governance rounds of the
load itself, so Conway's list names them, the donation among them; the protocol walk waits for three of them (`gdeleg`,
`gdeleg2`, `gcommittee`) but judges the versions it reaches. No run owes the rounds after the second (`LATE`): one of
the default length ends before or while they start."""
import enum
import re
from typing import NamedTuple

from .refusaltext import collect_errors, failure_list, names_constructor


class Ending(enum.Enum):
    """What became of a case. The values are the names in the summary JSON."""
    ON_CHAIN = "onChain"  # in a block of its era on the reference's final chain
    REFUSED = "refused"  # by its era's ledger, with the failures the case is about and no other
    SEEN = "seen"  # its outputs were in the reference's ledger; its block has not been looked up
    ACCEPTED = "accepted"  # although the case is about its refusal
    OTHER_REFUSAL = "otherRefusal"  # refused, and not with the failures the case is about, or not to be refused at all
    OTHER_ERA = "otherEra"  # decided by another era's ledger than the case is about
    UNCONFIRMED = "unconfirmed"  # accepted, and in no block of the reference's chain
    NOT_BUILT = "notBuilt"  # an error while its transaction was built or sent
    LEFT_OUT = "leftOut"  # the load had not what the case needs


# how little an ending says of what the reference decided; the others are a decision
UNDECIDED = {Ending.NOT_BUILT: 0, Ending.LEFT_OUT: 0, Ending.UNCONFIRMED: 1}
WRONG = (Ending.ACCEPTED, Ending.OTHER_REFUSAL)  # the reference decided otherwise: a failure, not a gap


class Held(NamedTuple):
    """The block that holds a transaction."""
    era: str
    slot: int
    hash: str


class Case(NamedTuple):
    ending: Ending
    detail: str = ""
    accepted: tuple[str, ...] = ()  # the ids of the transactions the reference accepted for it, over every try
    block: Held | None = None


class Purpose(enum.Enum):
    """What a redeemer is for, as the constructors of `AlonzoPlutusPurpose` and `ConwayPlutusPurpose` end."""
    SPENDING = "Spending"
    MINTING = "Minting"
    CERTIFYING = "Certifying"
    WITHDRAWING = "Withdrawing"


INPUT = re.compile(r'TxIn \(TxId \{unTxId = SafeHash "([0-9a-f]{64})"\}\) \(TxIx \{unTxIx = (\d+)\}\)')
MISSING_INPUT = ("ab" * 32, 0)  # the one the case about a missing input spends


class Failure(NamedTuple):
    """One predicate failure of a refusal: the constructor that tells it from others, the purposes of the redeemers it
    names (each as often as it is named), and the index or the input it names, where the case is about it. The errors of
    a `CollectErrors` are all of this constructor, one for each purpose or a single one."""
    constructor: str
    purposes: tuple[Purpose, ...] = ()
    index: int | None = None
    input: tuple[str, int] | None = None

    def shown_by(self, text):
        errors = collect_errors(text)
        if errors is None or errors and (len(errors) != max(1, len(self.purposes))
                                         or not all(names_constructor(e, self.constructor) for e in errors)):
            return False
        named = sorted(re.findall(rf"\b(?:Alonzo|Conway)({'|'.join(p.value for p in Purpose)})\b", text))
        return (names_constructor(text, self.constructor)
                and (not self.purposes or named == sorted(p.value for p in self.purposes))
                and (self.index is None or re.findall(r"\bunAsIx = (\d+)", text) == [str(self.index)])
                and (self.input is None or INPUT.findall(text) == [(self.input[0], str(self.input[1]))]))


def refused_with(text, expected):
    """Whether the refusal the CLI printed as `text` is the list of the failures `expected`, in any order: each shown by
    one of its own, and no other."""
    listed = failure_list(text)
    if listed is None or len(listed) != len(expected):
        return False
    shown = [[i for i, failure in enumerate(listed) if e.shown_by(failure)] for e in expected]
    return all(len(at) == 1 for at in shown) and len({at[0] for at in shown}) == len(listed)


ON_CHAIN = None  # in the tables: the case has to be accepted and reach the ledger; otherwise the failures

TOO_SMALL, TOO_BIG = (Failure("OutputTooSmallUTxO"),), (Failure("OutputTooBigUTxO"),)

LOAD = {
    "shelley": {**dict.fromkeys(("fund", "register", "delegate", "min-ok", "newpool", "repool", "mir0", "gendeleg",
                                 "mir-mid", "mir-before", "mir-unregistered"), ON_CHAIN),
                "min-low": TOO_SMALL, "mir-after": (Failure("MIRCertificateTooLateinEpochDELEG"),)},
    "allegra": {**dict.fromkeys(("dereg-early", "min-ok", "interval", "metadata", "timelock-fund", "timelock-spend",
                                 "retire", "dereg-late"), ON_CHAIN),
                "min-low": TOO_SMALL},
    "mary": {**dict.fromkeys(("mint", "assets-transfer", "burn", "mir1", "min-ok", "min-assets-ok", "min-assets-below",
                              "min-assets-one", "value-4000", "timelock-mint", "dereg"), ON_CHAIN),
             "min-low": TOO_SMALL, "value-4001": TOO_BIG, "mir-transfer": (Failure("MIRTransferNotCurrentlyAllowed"),),
             "mir-negative": (Failure("MIRNegativesNotCurrentlyAllowed"),)},
    "alonzo": {**dict.fromkeys(("mir-transfer", "mir-cancel", "value-5000", "collateral", "datum-hash"), ON_CHAIN),
               "value-5001": TOO_BIG},
    "babbage": dict.fromkeys(("inline-datum", "ref-script", "ref-input", "collateral-return"), ON_CHAIN),
    "conway": dict.fromkeys(("gfund", "greg", "plutus-lock", "plutus-spend", "plutus-ref", "gproposals9", "gvotes9",
                             "gdeleg", "gproposals10", "gvotes10", "gdonate", "gdeleg2", "gcommittee", "gproposals2",
                             "gproposals2-votes", "gmore"), ON_CHAIN),
}


def no_redeemer(*purposes):
    """The failures of scripts without a redeemer: the witness rule's and the script context's, each naming them all.
    The two come in another order before Conway."""
    return Failure("MissingRedeemers", purposes), Failure("NoRedeemer", purposes)


def refusals(era):
    """{label: expected} of `erarefusal.exercise`'s cases in `era`, its setup included. The ledger collects the failures
    of its rules, so most lists hold more than the one the case is named for; cardano-node 11.1.3 and 11.2.4 gave the
    same lists."""
    conway = era == "conway"
    certifying, spending = Purpose.CERTIFYING, Purpose.SPENDING
    # the script integrity hash is not the one the ledger computes: of the other empty redeemers (`alt`), none at all
    # (`none`), or of a cost model for a language no script has (`language`)
    integrity = Failure("PPViewHashesDontMatch")
    kinds = ("delegation", "deregistration", *(("deregistration-refund",) if conway else ()))
    cases = {f"missing-redeemer-{kind}-{how}": no_redeemer(certifying) + extra for kind in kinds
             for how, extra in (("hash", ()), ("alt", (integrity,)), ("none", (integrity,)))}
    cases |= {f"no-redeemer-spend-{how}": no_redeemer(spending) + extra
              for how, extra in (("hash", ()), ("alt", (integrity,)))}
    # without the script nothing needs the datum or the redeemer
    no_script = (Failure("MissingScriptWitnessesUTXOW"), Failure("NotAllowedSupplementalDatums"),
                 Failure("ExtraRedeemers", (spending,)))
    # Alonzo's ledger names the missing input alone; from Babbage the script context's failure to resolve it is there too
    unresolved = () if era == "alonzo" else (Failure("TranslationLogicMissingInput", input=MISSING_INPUT),)
    cases |= {"no-witness-spend-language": (*no_script, integrity), "no-witness-spend-plain": no_script,
              "bad-translation-missing-input": (Failure("BadInputsUTxO", input=MISSING_INPUT), *unresolved),
              "missing-vkey-witness": (Failure("MissingVKeyWitnessesUTXOW"),),
              "output-too-small": TOO_SMALL if era == "alonzo" else (Failure("BabbageOutputTooSmallUTxO"),),
              "missing-redeemers-every-purpose": no_redeemer(*Purpose),
              "distinct-certificates-redeemer-0": no_redeemer(certifying)}
    if era != "alonzo":
        cases["bad-translation-inline-datum"] = (Failure("InlineDatumsNotSupported"),)
    if era == "babbage":
        cases |= {"bad-translation-reference-script": (Failure("ReferenceScriptsNotSupported"),),
                  "bad-translation-reference-input": (Failure("ReferenceInputsNotSupported"),)}
    if conway:
        # Conway's own `transTxOutV1` refuses an inline datum and no longer a reference script, as Babbage's does
        # (cardano-ledger 29a7d656 `Conway/TxInfo.hs:327-341`, `Babbage/TxInfo.hs:112-128`; f649f975 the same)
        cases |= {REFERENCE_SCRIPT_SHOWN: ON_CHAIN, "distinct-certificates-redeemers-0-1": ON_CHAIN}
    else:  # a certificate that occurs again takes the index of its first occurrence (`erarefusal.redeemer_index`)
        cases |= {"repeated-certificate-redeemers-0-1": (Failure("ExtraRedeemers", (certifying,), 1),),
                  "repeated-certificate-no-redeemer": no_redeemer(certifying, certifying),
                  "repeated-certificate-redeemer-0": ON_CHAIN}
    return {f"refusal-setup-{era}": ON_CHAIN, **{f"{era}-{label}": expected for label, expected in cases.items()}}


REFERENCE_SCRIPT_SHOWN = "v1-spend-beside-reference-script"  # Conway's name for what Babbage refuses

CASES = {era: {**load, **(refusals(era) if era in ("alonzo", "babbage", "conway") else {})}
         for era, load in LOAD.items()}
# the rounds a run of the default length may end before or during: kept, and a failure when the reference decides one
# otherwise, but owed by no run
LATE = {"conway": dict.fromkeys(("gproposals3", "gproposals3-votes", "gproposals4", "gproposals4-votes"), ON_CHAIN)}
KEPT = {era: {**cases, **LATE.get(era, {})} for era, cases in CASES.items()}


class Cases:
    """What became of the cases of `KEPT` in one run. Other labels (transfers) are no cases and are not kept."""

    def __init__(self):
        self.seen = {}  # {(era, label): Case}

    def record(self, era, label, ending, detail="", tx=None):
        """Keep `ending`, and the id `tx` of an accepted transaction. A case that is tried again (Conway's stages) keeps
        the ending it needed once it had it, a decision of the reference until it takes another one, and every accepted
        transaction: a later one may be the one on the final chain."""
        if label in KEPT.get(era, {}):
            had = self.seen.get((era, label), Case(Ending.LEFT_OUT))
            keep = had.ending in (Ending.SEEN, Ending.REFUSED) or UNDECIDED.get(ending, 2) < UNDECIDED.get(had.ending, 2)
            now = had if keep else Case(ending, str(detail)[:300])
            self.seen[era, label] = now._replace(accepted=had.accepted + ((tx,) if tx else ()))

    def refused(self, era, label, text):
        """Record the refusal the CLI printed as `text`. It names the era whose ledger decided."""
        expected = KEPT.get(era, {}).get(label)
        decided = re.search(r"\bShelleyBasedEra([A-Z][a-z]+)\b", text)
        if not text:
            self.record(era, label, Ending.LEFT_OUT, "refused, and the refusal's text could not be read")
        elif expected is not ON_CHAIN and decided is not None and decided[1].lower() != era:
            self.record(era, label, Ending.OTHER_ERA, text)
        else:
            named = expected is not ON_CHAIN and decided is not None and refused_with(text, expected)
            self.record(era, label, Ending.REFUSED if named else Ending.OTHER_REFUSAL, text)

    def settle(self, held):
        """Judge every accepted transaction by the block that holds it: `held` is {transaction id: `Held`} of the
        reference's final chain. One whose block was rolled back and that no later block took is on none. A case whose
        first try was not seen in time and whose next was refused, as its inputs were spent, is judged by the first."""
        for (era, label), case in self.seen.items():
            if case.accepted and KEPT[era][label] is ON_CHAIN:
                blocks = [held[tx] for tx in case.accepted if tx in held]
                block = next((b for b in blocks if b.era == era), blocks[0] if blocks else None)
                if block is None and case.ending not in (Ending.SEEN, Ending.UNCONFIRMED):
                    continue
                ending = (Ending.UNCONFIRMED if block is None else Ending.ON_CHAIN if block.era == era
                          else Ending.OTHER_ERA)
                where = "" if block is None else f"in {block.era} at slot {block.slot}, block {block.hash}"
                self.seen[era, label] = case._replace(ending=ending, block=block, detail=where)

    def as_expected(self, era, label):
        wanted = Ending.ON_CHAIN if KEPT[era][label] is ON_CHAIN else Ending.REFUSED
        case = self.seen.get((era, label))
        return case is not None and case.ending is wanted

    def judge(self, eras):
        """(left out, wrong): the cases of `eras`, the ones the run went through, that did not end as expected, and the
        cases of any era the reference decided otherwise than expected."""
        left_out, wrong = [], []
        for era, cases in KEPT.items():
            for label, expected in cases.items():
                if self.as_expected(era, label):
                    continue
                case = self.seen.get((era, label))
                wanted = ("to reach the ledger" if expected is ON_CHAIN
                          else f"to be refused with {' and '.join(f.constructor for f in expected)} alone")
                if case is not None and case.ending in WRONG:
                    wrong.append(f"{label} in {era} had {wanted}: {case.ending.value} {case.detail}".rstrip())
                elif era in eras and label in CASES[era]:
                    what = "never sent" if case is None else f"{case.ending.value} {case.detail}".rstrip()
                    left_out.append(f"{label} in {era}: {what}")
        return left_out, wrong

    def not_judged(self):
        """The later rounds (`LATE`) that did not end as they would have to: no run owes them."""
        return [f"{label} in {era}" for era, late in LATE.items() for label in late if not self.as_expected(era, label)]

    def report(self):
        return [{"era": era, "label": label, "ending": case.ending.value,
                 **({"detail": case.detail} if case.detail else {}), **({"accepted": list(case.accepted)} if case.accepted else {}),
                 **({"block": case.block._asdict()} if case.block else {})}
                for (era, label), case in self.seen.items()]
