# SPDX-License-Identifier: Apache-2.0
"""The cases the load of `e2e` has to run in each era, and what became of each.

`CASES` is the one list: a case passes when its transaction was seen in the reference's ledger, or when the reference
refused it with the failure named here. Whatever else happened to it, and a case that nothing was recorded of, keeps
the run from passing (CNF-2). The load records what it sees (`Cases.record`) and decides nothing.

The legacy and auxiliary Plutus cases, the LocalTxMonitor checks and the governance stages after Conway's first have
judges of their own (`eraplutus`, `eraauxiliary`, `eramonitor`, `govextra`)."""
import enum
from typing import NamedTuple


class Ending(enum.Enum):
    """What became of a case. The values are the names in the summary JSON."""
    ON_CHAIN = "onChain"  # its outputs were in the reference's ledger
    REFUSED = "refused"  # with the failure the case is about
    ACCEPTED = "accepted"  # although the case is about its refusal
    OTHER_REFUSAL = "otherRefusal"  # refused, and not with the failure the case is about, or not to be refused at all
    UNCONFIRMED = "unconfirmed"  # accepted, and not seen in the ledger in time
    NOT_BUILT = "notBuilt"  # an error while its transaction was built or sent
    LEFT_OUT = "leftOut"  # the load had not what the case needs


WRONG = (Ending.ACCEPTED, Ending.OTHER_REFUSAL)  # the reference decided otherwise: a failure, not a gap


class Case(NamedTuple):
    ending: Ending
    detail: str = ""


ON_CHAIN = None  # in the tables: the case has to be accepted and reach the ledger; otherwise the failure's name

TOO_SMALL, TOO_BIG = "OutputTooSmallUTxO", "OutputTooBigUTxO"

LOAD = {
    "shelley": {**dict.fromkeys(("fund", "register", "delegate", "min-ok", "newpool", "repool", "mir0", "gendeleg",
                                 "mir-mid", "mir-before", "mir-unregistered"), ON_CHAIN),
                "min-low": TOO_SMALL, "mir-after": "MIRCertificateTooLateinEpochDELEG"},
    "allegra": {**dict.fromkeys(("dereg-early", "min-ok", "interval", "metadata", "timelock-fund", "timelock-spend",
                                 "retire", "dereg-late"), ON_CHAIN),
                "min-low": TOO_SMALL},
    "mary": {**dict.fromkeys(("mint", "assets-transfer", "burn", "mir1", "min-ok", "min-assets-ok", "min-assets-below",
                              "min-assets-one", "value-4000", "timelock-mint", "dereg"), ON_CHAIN),
             "min-low": TOO_SMALL, "value-4001": TOO_BIG, "mir-transfer": "MIRTransferNotCurrentlyAllowed",
             "mir-negative": "MIRNegativesNotCurrentlyAllowed"},
    "alonzo": {**dict.fromkeys(("mir-transfer", "mir-cancel", "value-5000", "collateral", "datum-hash"), ON_CHAIN),
               "value-5001": TOO_BIG},
    "babbage": dict.fromkeys(("inline-datum", "ref-script", "ref-input", "collateral-return"), ON_CHAIN),
    "conway": dict.fromkeys(("gfund", "greg", "plutus-lock", "plutus-spend", "plutus-ref"), ON_CHAIN),
}


def refusals(era):
    """{label: expected} of `erarefusal.exercise`'s cases in `era`, its setup included.

    A redeemer the script needs is missing: before Conway the witness rule names it, Conway's first failure is the
    script context's (`NoRedeemer`), which an earlier era's list may lack."""
    conway = era == "conway"
    redeemer = "NoRedeemer" if conway else "MissingRedeemers"
    kinds = ("delegation", "deregistration", *(("deregistration-refund",) if conway else ()))
    cases = {f"missing-redeemer-{kind}-{how}": redeemer for kind in kinds for how in ("hash", "alt", "none")}
    cases |= {f"no-redeemer-spend-{how}": redeemer for how in ("hash", "alt")}
    cases |= {f"no-witness-spend-{how}": "MissingScriptWitnessesUTXOW" for how in ("language", "plain")}
    cases |= {"bad-translation-missing-input": "BadInputsUTxO", "missing-vkey-witness": "MissingVKeyWitnessesUTXOW",
              "output-too-small": TOO_SMALL if era == "alonzo" else "BabbageOutputTooSmallUTxO",
              "missing-redeemers-every-purpose": redeemer, "distinct-certificates-redeemer-0": redeemer}
    if era != "alonzo":
        cases["bad-translation-inline-datum"] = "InlineDatumsNotSupported"
    if era == "babbage":
        cases |= {"bad-translation-reference-script": "ReferenceScriptsNotSupported",
                  "bad-translation-reference-input": "ReferenceInputsNotSupported"}
    if conway:
        # Conway's own `transTxOutV1` refuses an inline datum and no longer a reference script, as Babbage's does
        # (cardano-ledger 29a7d656 `Conway/TxInfo.hs:327-341`, `Babbage/TxInfo.hs:112-128`; f649f975 the same)
        cases |= {REFERENCE_SCRIPT_SHOWN: ON_CHAIN, "distinct-certificates-redeemers-0-1": ON_CHAIN}
    else:  # a certificate that occurs again takes the index of its first occurrence (`erarefusal.redeemer_index`)
        cases |= {"repeated-certificate-redeemers-0-1": "ExtraRedeemers",
                  "repeated-certificate-no-redeemer": redeemer, "repeated-certificate-redeemer-0": ON_CHAIN}
    return {f"refusal-setup-{era}": ON_CHAIN, **{f"{era}-{label}": expected for label, expected in cases.items()}}


REFERENCE_SCRIPT_SHOWN = "v1-spend-beside-reference-script"  # Conway's name for what Babbage refuses

CASES = {era: {**load, **(refusals(era) if era in ("alonzo", "babbage", "conway") else {})}
         for era, load in LOAD.items()}


class Cases:
    """What became of the cases of `CASES` in one run. Other labels (transfers, later governance stages) are no
    cases and are not kept."""

    def __init__(self):
        self.seen = {}  # {(era, label): Case}

    def record(self, era, label, ending, detail=""):
        """Keep `ending`. A case that is tried again (Conway's stages) keeps the ending it needed once it had it."""
        if label in CASES.get(era, {}) and not self.as_expected(era, label):
            self.seen[era, label] = Case(ending, str(detail)[:300])

    def as_expected(self, era, label):
        wanted = Ending.ON_CHAIN if CASES[era][label] is ON_CHAIN else Ending.REFUSED
        case = self.seen.get((era, label))
        return case is not None and case.ending is wanted

    def judge(self, eras):
        """(left out, wrong): the cases of `eras`, the ones the run went through, that did not end as expected, and the
        cases of any era the reference decided otherwise than expected."""
        left_out, wrong = [], []
        for era, cases in CASES.items():
            for label, expected in cases.items():
                if self.as_expected(era, label):
                    continue
                case = self.seen.get((era, label))
                wanted = "to reach the ledger" if expected is ON_CHAIN else f"to be refused with {expected}"
                if case is not None and case.ending in WRONG:
                    wrong.append(f"{label} in {era} had {wanted}: {case.ending.value} {case.detail}".rstrip())
                elif era in eras:
                    what = "never sent" if case is None else f"{case.ending.value} {case.detail}".rstrip()
                    left_out.append(f"{label} in {era}: {what}")
        return left_out, wrong

    def report(self):
        return [{"era": era, "label": label, "ending": case.ending.value, **({"detail": case.detail} if case.detail else {})}
                for (era, label), case in self.seen.items()]
