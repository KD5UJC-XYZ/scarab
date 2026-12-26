"""The split ML-DSA-65 guard's validators (2026-12-25, split65), as textual UPLC (plutigo's parser), each a function of
its core program (gen/split65.py). Adapted from ../../mldsa44/src/wrappers.py (the ML-DSA-44 split).

  policyA         lam coreA. lam ctx.   stage A minting policy (hash PA)
  policyB         lam coreB. lam ctx.   stage B minting policy (hash PB)
  policyC(PA,PB)  lam coreC. lam ctx.   certificate minting policy (hash PC)
  vault(PC)       lam spend. lam ctx.   spending validator

Every policy: under its own policy id the transaction mints exactly one token name; a negative quantity (a burn) is
accepted without computing anything; a quantity of 1 needs the name below; anything else fails. No policy looks at
outputs: a token's name is what it certifies, not where it sits.

  A  redeemer B pk.                     out = coreA pk = smp ++ trs5;   name = H(TAG_A ++ H(pk) ++ H(smp) ++ trs5)
  B  redeemer B smp.                    A = coreB smp;                  name = H(TAG_B ++ H(smp) ++ H(A))
  C  redeemer Constr 0 [B pk, B trs5, B hs, B hA], hs and hA 32 bytes each. A reference input must hold PA's token
     H(TAG_A ++ H(pk) ++ hs ++ trs5) and one PB's token H(TAG_B ++ hs ++ hA); tr = coreC trs5 pk (which fails unless
     trs5 is 200 bytes and pk 1,952); name = H(TAG_C ++ tr ++ pk ++ hA).
  H = blake2b_256.

Vault. Inline datum B n. Redeemer Constr 0 [B sig, I c, List [I i0, I i1, ...]]: reference input c must hold PC's token
n; D is the concatenation of the inline datums (each B bytes) of reference inputs i0, i1, ... in that order; D must be
DLEN bytes and n = H(TAG_C ++ D[0:2016] ++ H(D[2016:])); then spend(D, msg, sig) must be True, msg =
H(serialiseData(List [ownRef, List outputs])), the message of improve.blue's example wrapper.

Usage: python3 -B src/wrappers65.py OUTDIR FORM [PA PB [PC]]   (FORM slots64|slots32; ids as hex; zeros if absent)
"""
import os
import sys

TAG_A, TAG_B, TAG_C = b"s65A".hex(), b"s65B".hex(), b"s65C".hex()
SMP_LEN, TRS_LEN, PK_LEN = 23040, 200, 1952
A_LEN = {"slots64": 61440, "slots32": 30720}
ZERO = "00" * 28


def fst(x): return "[(force (force (builtin fstPair))) %s]" % x
def snd(x): return "[(force (force (builtin sndPair))) %s]" % x
def head(x): return "[(force (builtin headList)) %s]" % x
def tail(x): return "[(force (builtin tailList)) %s]" % x
def null(x): return "[(force (builtin nullList)) %s]" % x
def b1(name, x): return "[(builtin %s) %s]" % (name, x)
def b2(name, x, y): return "[(builtin %s) %s %s]" % (name, x, y)
def b3(name, x, y, z): return "[(builtin %s) %s %s %s]" % (name, x, y, z)
def let(name, value, body): return "[(lam %s %s) %s]" % (name, body, value)
def when(cond, ok): return "(case %s (error) %s)" % (cond, ok)          # bool: False -> error, True -> ok
def iff(cond, yes, no): return "(case %s %s %s)" % (cond, no, yes)
def nth(lst, n):
    for _ in range(n):
        lst = tail(lst)
    return head(lst)
def bs(h): return "(con bytestring #%s)" % h
def i(n): return "(con integer %d)" % n
def cat(*xs):
    t = xs[-1]
    for x in reversed(xs[:-1]):
        t = b2("appendByteString", x, t)
    return t
def h256(x): return b1("blake2b_256", x)
def eqi(x, n): return b2("equalsInteger", x, i(n))
def blen(x): return b1("lengthOfByteString", x)

UNIT = "(con unit ())"
NOTNULL = lambda x: "(case %s (con bool True) (con bool False))" % null(x)


def mint_frame(check):
    """The common policy frame: own token map, exactly one name, burn or quantity 1 with check(fields, txf, name)."""
    find = ("(lam go (lam ps %s))" %
            when(NOTNULL("ps"),
                 iff(b2("equalsData", fst(head("ps")), "own"), b1("unMapData", snd(head("ps"))),
                     "[go go %s]" % tail("ps"))))
    return (
        let("fields", snd(b1("unConstrData", "ctx")),
        let("si", b1("unConstrData", nth("fields", 2)),
        when(b2("equalsInteger", i(0), fst("si")),
        let("own", head(snd("si")),
        let("txf", snd(b1("unConstrData", head("fields"))),
        let("mint", b1("unMapData", nth("txf", 4)),
        let("toks", "[%s %s %s]" % (find, find, "mint"),
        when(null(tail("toks")),
        let("qty", b1("unIData", snd(head("toks"))),
        iff(b2("lessThanInteger", "qty", i(0)), UNIT,
            when(eqi("qty", 1),
                 let("name", b1("unBData", fst(head("toks"))), check)))))))))))))


def policy_a():
    check = let("pk", b1("unBData", nth("fields", 1)),
            let("out", "[core pk]",
            when(b2("equalsByteString", "name", h256(cat(
                bs(TAG_A), h256("pk"), h256(b3("sliceByteString", i(0), i(SMP_LEN), "out")),
                b3("sliceByteString", i(SMP_LEN), i(TRS_LEN), "out")))), UNIT)))
    return "(program 1.1.0 (lam core (lam ctx %s)))\n" % mint_frame(check)


def policy_b():
    check = let("smp", b1("unBData", nth("fields", 1)),
            when(b2("equalsByteString", "name", h256(cat(bs(TAG_B), h256("smp"), h256("[core smp]")))), UNIT))
    return "(program 1.1.0 (lam core (lam ctx %s)))\n" % mint_frame(check)


def holds_fn(pid_term, name_term):
    """lam go. lam vs. does the value (list of (policy, token map) pairs) hold pid's token name (any quantity)."""
    has_name = ("(lam g2 (lam tm %s))" %
                iff(null("tm"), "(con bool False)",
                    iff(b2("equalsByteString", b1("unBData", fst(head("tm"))), name_term), "(con bool True)",
                        "[g2 g2 %s]" % tail("tm"))))
    return ("(lam go (lam vs %s))" %
            iff(null("vs"), "(con bool False)",
                iff(b2("equalsData", fst(head("vs")), pid_term),
                    "[%s %s %s]" % (has_name, has_name, b1("unMapData", snd(head("vs")))),
                    "[go go %s]" % tail("vs"))))


def value_of(txininfo):
    """TxInInfo -> its output's value as a list of pairs."""
    return b1("unMapData", nth(snd(b1("unConstrData", nth(snd(b1("unConstrData", txininfo)), 1))), 1))


def any_ref_fn(pid, name):
    """lam go. lam rs. does some reference input hold pid's token name."""
    h = holds_fn("(con data (B #%s))" % pid, name)
    return ("(lam go (lam rs %s))" %
            iff(null("rs"), "(con bool False)",
                iff("[%s %s %s]" % (h, h, value_of(head("rs"))), "(con bool True)", "[go go %s]" % tail("rs"))))


def policy_c(pa, pb):
    ra, rb = any_ref_fn(pa, "nA"), any_ref_fn(pb, "nB")
    check = (
        let("rf", snd(b1("unConstrData", nth("fields", 1))),
        let("pk", b1("unBData", nth("rf", 0)),
        let("trs", b1("unBData", nth("rf", 1)),
        let("hs", b1("unBData", nth("rf", 2)),
        let("hA", b1("unBData", nth("rf", 3)),
        when(eqi(blen("hs"), 32),
        when(eqi(blen("hA"), 32),
        let("nA", h256(cat(bs(TAG_A), h256("pk"), "hs", "trs")),
        let("nB", h256(cat(bs(TAG_B), "hs", "hA")),
        let("refs", b1("unListData", nth("txf", 1)),
        when("[%s %s refs]" % (ra, ra),
        when("[%s %s refs]" % (rb, rb),
        when(b2("equalsByteString", "name", h256(cat(bs(TAG_C), "[core trs pk]", "pk", "hA"))), UNIT))))))))))))))
    return "(program 1.1.0 (lam core (lam ctx %s)))\n" % mint_frame(check)


def vault(pc, form):
    alen = A_LEN[form]
    dlen = 64 + PK_LEN + alen
    holds = holds_fn("(con data (B #%s))" % pc, "n")
    nth_fn = ("(lam go (lam l (lam k %s)))" %
              iff(b2("equalsInteger", "k", i(0)), head("l"),
                  "[go go %s %s]" % (tail("l"), b2("subtractInteger", "k", i(1)))))
    # the inline datum (Constr 2 [B d]) of a TxInInfo, as bytes; error if it has none
    datum_b = ("(lam ti %s)" %
               let("od", b1("unConstrData", nth(snd(b1("unConstrData", nth(snd(b1("unConstrData", "ti")), 1))), 2)),
                   when(b2("equalsInteger", i(2), fst("od")), b1("unBData", head(snd("od"))))))
    cat_fn = ("(lam go (lam ix %s))" %
              iff(null("ix"), bs(""),
                  b2("appendByteString", "[datumB [nthF nthF refs %s]]" % b1("unIData", head("ix")),
                     "[go go %s]" % tail("ix"))))
    body = (
        let("fields", snd(b1("unConstrData", "ctx")),
        let("si", b1("unConstrData", nth("fields", 2)),
        when(b2("equalsInteger", i(1), fst("si")),
        let("sif", snd("si"),
        let("ownRef", head("sif"),
        let("md", b1("unConstrData", nth("sif", 1)),
        when(b2("equalsInteger", i(0), fst("md")),
        let("n", b1("unBData", head(snd("md"))),
        let("txf", snd(b1("unConstrData", head("fields"))),
        let("rd", snd(b1("unConstrData", nth("fields", 1))),
        let("refs", b1("unListData", nth("txf", 1)),
        let("nthF", nth_fn,
        let("datumB", datum_b,
        let("hl", holds,
        when("[hl hl %s]" % value_of("[nthF nthF refs %s]" % b1("unIData", nth("rd", 1))),
        let("catF", cat_fn,
        let("D", "[catF catF %s]" % b1("unListData", nth("rd", 2)),
        when(eqi(blen("D"), dlen),
        when(b2("equalsByteString", h256(cat(bs(TAG_C), b3("sliceByteString", i(0), i(64 + PK_LEN), "D"),
                                              h256(b3("sliceByteString", i(64 + PK_LEN), i(alen), "D")))), "n"),
        let("msg", h256(b1("serialiseData", b1("listData",
                    "[(force (builtin mkCons)) ownRef [(force (builtin mkCons)) %s (con (list data) [])]]" % nth("txf", 2)))),
        when("[spend D msg %s]" % b1("unBData", nth("rd", 0)), UNIT))))))))))))))))))))))
    return "(program 1.1.0 (lam spend (lam ctx %s)))\n" % body


def main():
    out, form = sys.argv[1], sys.argv[2]
    pa = sys.argv[3] if len(sys.argv) > 3 else ZERO
    pb = sys.argv[4] if len(sys.argv) > 4 else ZERO
    pc = sys.argv[5] if len(sys.argv) > 5 else ZERO
    os.makedirs(out, exist_ok=True)
    open(os.path.join(out, "policyA-wrapper.uplc"), "w").write(policy_a())
    open(os.path.join(out, "policyB-wrapper.uplc"), "w").write(policy_b())
    open(os.path.join(out, "policyC-wrapper.uplc"), "w").write(policy_c(pa, pb))
    open(os.path.join(out, "vault-%s-wrapper.uplc" % form), "w").write(vault(pc, form))


if __name__ == "__main__":
    main()
