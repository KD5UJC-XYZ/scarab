"""SHAKE256 on the try14 Keccak-f[1600] engine.

The engine is the sequential Keccak of maxalexweber1-try14-20261214 (improve.blue challenge
plutus-ml-dsa-44, Apache-2.0), read as 97 UPLC definitions from keccak_try14.defs as
extracted by cardanobikes-greedy-20261215 (plutus-falcon-512; ramosn-falcon-stride carries the
same file). Its interface is the one that entry documents: the state is kept in try14's raw 400-byte form P (zero state
0xff * 400); absorbing a 136-byte block is P' = m523(m481(double(phi(block)) xor P)), a
squeeze is P' = m523(m481(P)), and an output block is read from the compact form (the two
halves of m481(P) ORed), byte-reversed and complemented.
"""
import os
from uplcb import *

DEFS = os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", "keccak", "keccak_try14.defs")


def keccak_defs(path=DEFS):
    defs = []
    with open(path, encoding="ascii") as f:
        for line in f:
            name, term = line.rstrip("\n").split("\t", 1)
            defs.append((name, term))
    assert len(defs) == 97 and defs[-1][0] == "m619"
    names = {n for n, _ in defs}
    for need in ("m523", "m481", "m108", "m491", "m483", "m60", "m484", "m48"):
        assert need in names, need
    return defs


def sponge_defs():
    """Named helpers on top of the engine (all closed over the engine definitions)."""
    rv = "kRV"
    phi = lam("kBlk", let(rv, i2b(I(136), le2i("kBlk")),
                          cat(ap("m491", ap("m483", rv)),
                              cat(ap("m60", rot(sl(I(56), I(40), rv), I(64))),
                                  cat(ap("m484", rot(ap("m48", rv), I(64))),
                                      rot(sl(I(96), I(40), rv), I(64)))))))
    absorb1 = lam(["kSt", "kB"], ap("m523", ap("m481", xorp(ap("m108", ap("kPhi", "kB")), "kSt"))))
    squeeze = lam("kSt", ap("m523", ap("m481", "kSt")))

    def row(o):
        return cat(sl(I(o + 32), I(8), "kC"), sl(I(o), I(32), "kC"))
    # FIPS byte order of the 136 rate bytes of a state.
    # kOutM takes the m481 form of a state, so that a squeeze can share it
    outm = lam("kM", let("kC", orp(sl(I(0), I(200), "kM"), sl(I(200), I(200), "kM")),
                         i2b(I(136), le2i(comp(cat(cat(sl(I(16), I(16), "kC"), row(120)),
                                                   cat(row(40), row(160))))))))
    out = lam("kSt", ap("kOutM", ap("m481", "kSt")))
    # Absorb a whole message with SHAKE padding; returns the state ready for kOut.
    loop = lam(["kSelf", "kSt", "kOff"],
               iff(eqi("kOff", "kSize"), "kSt",
                   ap("kSelf", "kSelf", ap("kAbsorb1", "kSt", sl("kOff", I(136), "kPad")), add("kOff", I(136)))))
    absorb = lam("kMsg", lets([
        ("kR", sub(I(136), mod(ln("kMsg"), I(136)))),
        ("kPad", cat("kMsg", iff(eqi("kR", I(1)), BS("9f"),
                                 cat(BS("1f"), cat(rep(sub("kR", I(2)), I(0)), BS("80")))))),
        ("kSize", ln("kPad")),
        ("kLoop", loop)],
        ap("kLoop", "kLoop", rep(I(400), I(255)), I(0))))
    return [("kPhi", phi), ("kAbsorb1", absorb1), ("kSqueeze", squeeze), ("kOutM", outm), ("kOut", out),
            ("kAbsorb", absorb)]


def with_engine(body):
    return lets(keccak_defs() + sponge_defs(), body)
