"""Hybrid vault wrappers (ours), textual UPLC for plutigo's parser. Each is a function of a post-quantum verifier core
and adds an Ed25519 check (the verifyEd25519Signature builtin) over the same message the core checks:

  fn  λverify. λctx. ...  verify = the FN-DSA-512 verifier of the 2026-12-28 report (λpkData. λmsgData. λsigData. True,
                          any failed check an error), unchanged.
      Inline datum Constr 0 [B edpk, B pk]: an Ed25519 key (32 B) and an FN-DSA-512 key (897 B).
      Redeemer     Constr 0 [B edsig, B sig]: an Ed25519 signature (64 B) and an FN-DSA-512 signature (666 B).
  ml  λverify. λctx. ...  verify = the split ML-DSA-44 guard's spend core of the 2026-12-25 report
                          (λDData. λmsgData. λsigData. bool), unchanged.
      Inline datum Constr 0 [B edpk, B n]: an Ed25519 key and the certificate's token name n (32 B).
      Redeemer     Constr 0 [B edsig, B sig]: an Ed25519 signature and an ML-DSA-44 signature (2,420 B).
      As in the split vault, the first reference input holding the registration policy's token n must hold the inline
      datum B D with blake2b_256(D) = n, and verify(B D, B msg, B sig) must be True.

The message of both is improve.blue's example wrapper message, blake2b_256(serialiseData(List [ownRef, List outputs])):
the spent output's reference and all outputs. The Ed25519 key signs those 32 bytes, and so does the post-quantum key.
Both checks must pass (Ed25519 first); anything else fails. The tags of the datum and redeemer constructors are not
checked, as improve.blue's wrapper does not check the script context's tag.

Usage: python3 -B -I hybrid_wrappers.py OUTDIR POLICY_ID_HEX   (writes OUTDIR/fn_hybrid.uplc and OUTDIR/ml_hybrid.uplc)
"""
import os
import sys


def fst(x): return "[(force (force (builtin fstPair))) %s]" % x
def snd(x): return "[(force (force (builtin sndPair))) %s]" % x
def head(x): return "[(force (builtin headList)) %s]" % x
def tail(x): return "[(force (builtin tailList)) %s]" % x
def null(x): return "[(force (builtin nullList)) %s]" % x
def b1(name, x): return "[(builtin %s) %s]" % (name, x)
def b2(name, x, y): return "[(builtin %s) %s %s]" % (name, x, y)
def b3(name, x, y, z): return "[(builtin %s) %s %s %s]" % (name, x, y, z)
def let(name, value, body): return "[(lam %s %s) %s]" % (name, body, value)
def when(cond, ok): return "(case %s (error) %s)" % (cond, ok)         # bool: False -> error, True -> ok
def iff(cond, yes, no): return "(case %s %s %s)" % (cond, no, yes)
def nth(lst, n):
    for _ in range(n):
        lst = tail(lst)
    return head(lst)


UNIT = "(con unit ())"


def message(own_ref, outputs):
    return b1("blake2b_256", b1("serialiseData", b1("listData",
              "[(force (builtin mkCons)) %s [(force (builtin mkCons)) %s (con (list data) [])]]" % (own_ref, outputs))))


def prologue(inner):
    """Binds fields, ownRef, the inline datum's fields dfs, the redeemer's fields rfs and the tx info's fields txf, then
    inner. A spending script info (tag 1) with an inline datum (Some, tag 0) is required."""
    return (
        let("fields", snd(b1("unConstrData", "ctx")),
        let("si", b1("unConstrData", nth("fields", 2)),
        when(b2("equalsInteger", "(con integer 1)", fst("si")),
        let("sif", snd("si"),
        let("ownRef", head("sif"),
        let("md", b1("unConstrData", nth("sif", 1)),
        when(b2("equalsInteger", "(con integer 0)", fst("md")),
        let("dfs", snd(b1("unConstrData", head(snd("md")))),
        let("rfs", snd(b1("unConstrData", nth("fields", 1))),
        let("txf", snd(b1("unConstrData", head("fields"))),
        let("msg", message("ownRef", nth("txf", 2)),
        when(b3("verifyEd25519Signature", b1("unBData", head("dfs")), "msg", b1("unBData", head("rfs"))),
             inner)))))))))))))


def fn_hybrid():
    body = prologue(when("[verify %s %s %s]" % (nth("dfs", 1), b1("bData", "msg"), nth("rfs", 1)), UNIT))
    return "(program 1.1.0 (lam verify (lam ctx %s)))\n" % body


def ml_hybrid(policy_id):
    pid = "(con data (B #%s))" % policy_id
    has_name = ("(lam go (lam tm %s))" %
                iff(null("tm"), "(con bool False)",
                    iff(b2("equalsData", fst(head("tm")), "n"), "(con bool True)", "[go go %s]" % tail("tm"))))
    holds = ("(lam go (lam vs %s))" %
             iff(null("vs"), "(con bool False)",
                 iff(b2("equalsData", fst(head("vs")), pid),
                     "[hasn hasn %s]" % b1("unMapData", snd(head("vs"))),
                     "[go go %s]" % tail("vs"))))
    find_d = ("(lam go (lam rs %s))" %
              when("(case %s (con bool True) (con bool False))" % null("rs"),
                   let("out", snd(b1("unConstrData", nth(snd(b1("unConstrData", head("rs"))), 1))),
                       iff("[holdsP holdsP %s]" % b1("unMapData", nth("out", 1)),
                           let("od", b1("unConstrData", nth("out", 2)),
                               when(b2("equalsInteger", "(con integer 2)", fst("od")),
                                    b1("unBData", head(snd("od"))))),
                           "[go go %s]" % tail("rs")))))
    inner = (
        let("n", nth("dfs", 1),
        let("hasn", has_name,
        let("holdsP", holds,
        let("findD", find_d,
        let("D", "[findD findD %s]" % b1("unListData", nth("txf", 1)),
        when(b2("equalsByteString", b1("blake2b_256", "D"), b1("unBData", "n")),
        when("[verify %s %s %s]" % (b1("bData", "D"), b1("bData", "msg"), nth("rfs", 1)), UNIT))))))))
    return "(program 1.1.0 (lam verify (lam ctx %s)))\n" % prologue(inner)


def main():
    out, pid = sys.argv[1], sys.argv[2]
    os.makedirs(out, exist_ok=True)
    open(os.path.join(out, "fn_hybrid.uplc"), "w").write(fn_hybrid())
    open(os.path.join(out, "ml_hybrid.uplc"), "w").write(ml_hybrid(pid))


if __name__ == "__main__":
    main()
