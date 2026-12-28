"""The FN-DSA-512 verifier (go-fn-dsa v0.3.0, the variant quantum-dingo's native witnesses
use) as one UPLC term, from its parts. Every failed check is a script error.

Variants of the core (all without the vault wrapper):
  full  (pk, msg, sig): pure FN-DSA, empty context: mu = SHAKE256(SHAKE256(pk)[64] || 00 00 || msg)[64]
  pfx   (pk, pfx, msg, sig): mu = SHAKE256(SHAKE256(pk)[64] || pfx || msg)[64] (for vectors with a
        context or a pre-hash identifier: pfx is the bytes ComputeMu puts between the two)
  mu    (pk, mu, sig): from the message representative on
  probe (pk, msg, sig, mask): full, but each 136-byte block HashToPoint squeezes is XORed with the
        next 136 bytes of mask (2,040 bytes, 15 blocks). A test build: with a chosen mask the
        hash output is any chosen stream, so the cost of signatures needing 10 to 15 blocks, which
        no search can produce, can be measured. A zero mask gives the verifier's verdict.
  probe-nozero (pk, msg, sig, mask): probe without the s2 != 0 check, to show that the check is what
        refuses an all-zero s2 whose other checks pass. A test build only.
"""
import decode
import h2p
import intt
import lattice
import shake
from prog import Prog, Cells
from uplcb import *

KEY = 897
SIG = 666


def core(p, pk, sig, mu_term, out=None, zero_check=True):
    """Bindings and checks on p for one verification; pk, sig: names; mu_term(hpk) builds
    the term of mu from the name of the hashed key (or ignores it); out: h2p.build's test hook;
    zero_check: lattice.build's."""
    p.check(eqi(ln(pk), I(KEY)))
    p.check(eqi(ln(sig), I(SIG)))
    p.check(eqi(idx(pk, I(0)), I(0x09)))
    p.check(eqi(idx(sig, I(0)), I(0x39)))
    hx, hI, hn = intt.build(p, sl(I(1), I(896), pk))
    m1640, cl = intt.build.masks1640, intt.build.cells
    c16 = Cells(p, "c16", 512, 2)
    s2v, _ = decode.build(p, sl(I(41), I(625), sig), c16)
    mu = p.bind("vmu", mu_term())
    c16b = h2p.build(p, cat(sl(I(1), I(40), sig), mu), out=out)
    ci, cb = h2p.finish(p, c16b, m1640, cl)
    lattice.build(p, cl, m1640, hI, s2v, ci, zero_check=zero_check)


def hashed_key(pk):
    return sl(I(0), I(64), ap("kOut", ap("kAbsorb", pk)))


def mu_of(pk, pfx, msg):
    return sl(I(0), I(64), ap("kOut", ap("kAbsorb", cat(hashed_key(pk), cat(pfx, msg)))))


def program_core(variant):
    """A closed program taking the variant's arguments as Data bytestrings; returns unit (the
    vault form: True, the example wrapper's interface lam pk. lam msg. lam sig. bool). Every
    failed check is an evaluation error."""
    p = Prog()
    un = lambda v: ap(bi("unBData"), v)
    result = UNIT
    if variant == "vault":
        variant, result = "full", TRUE
    if variant == "full":
        args = ["aPk", "aMsg", "aSig"]
        mu_t = lambda: mu_of("vpk", BS("0000"), "vmsg")
        p.bind("vpk", un("aPk")); p.bind("vmsg", un("aMsg")); p.bind("vsig", un("aSig"))
    elif variant == "pfx":
        args = ["aPk", "aPfx", "aMsg", "aSig"]
        mu_t = lambda: mu_of("vpk", "vpfx", "vmsg")
        p.bind("vpk", un("aPk")); p.bind("vpfx", un("aPfx")); p.bind("vmsg", un("aMsg")); p.bind("vsig", un("aSig"))
    elif variant == "mu":
        args = ["aPk", "aMu", "aSig"]
        mu_t = lambda: "vmu0"
        p.bind("vpk", un("aPk")); p.bind("vmu0", un("aMu")); p.bind("vsig", un("aSig"))
    elif variant in ("probe", "probe-nozero"):
        args = ["aPk", "aMsg", "aSig", "aMask"]
        mu_t = lambda: mu_of("vpk", BS("0000"), "vmsg")
        p.bind("vpk", un("aPk")); p.bind("vmsg", un("aMsg")); p.bind("vsig", un("aSig")); p.bind("vmask", un("aMask"))
        out = lambda m, a: xort(ap("kOutM", m), sl(I(0) if a is None else ln(a), I(136), "vmask"))
    else:
        raise ValueError(variant)
    probe = variant.startswith("probe")
    core(p, "vpk", "vsig", mu_t, out if probe else None, zero_check=variant != "probe-nozero")
    return program(lam(args, shake.with_engine(p.build(result))))
