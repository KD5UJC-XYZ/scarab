"""The split guard's two validators, as textual UPLC (plutigo's parser), each a function of its core program:

  policy  λreg. λctx. ...   the registration (certificate) minting policy; reg = reg-core (λpkData. D)
  vault   λverify. λctx. ... the spending validator; verify = spend (λDData. λmsgData. λsigData. bool)

Registration policy P. Redeemer B pk. Under its own policy id the transaction must mint exactly one token name n:
  quantity 1 and n = blake2b_256(reg(B pk)), that is n = blake2b_256(tr ‖ pk ‖ K): the certificate; or
  a negative quantity (a burn), which needs no computation.
Anything else fails. P does not look at outputs: the certificate is the token's name, not where it sits.

Vault. Inline datum B n (32 bytes). Redeemer B sig over blake2b_256(serialiseData(List [ownRef, List outputs])),
the message of improve.blue's example wrapper. The spend must have a reference input whose value holds a token of P
named n and whose inline datum is B D with blake2b_256(D) = n; the first such reference input is used, and
verify(B D, B msg, B sig) must be True. Anything else fails.

Usage: python3 -B src/wrappers.py OUTDIR POLICY_ID_HEX     (writes OUTDIR/policy.uplc and OUTDIR/vault.uplc)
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
def let(name, value, body): return "[(lam %s %s) %s]" % (name, body, value)
def when(cond, ok): return "(case %s (error) %s)" % (cond, ok)         # bool: False -> error, True -> ok
def iff(cond, yes, no): return "(case %s %s %s)" % (cond, no, yes)
def nth(lst, n):
    for _ in range(n):
        lst = tail(lst)
    return head(lst)

UNIT = "(con unit ())"


def policy():
    # find own policy's token map in the mint (a Map of Data pairs); error if absent
    find = ("(lam go (lam ps %s))" %
            when("(case %s (con bool True) (con bool False))" % null("ps"),
                 iff(b2("equalsData", fst(head("ps")), "own"), b1("unMapData", snd(head("ps"))),
                     "[go go %s]" % tail("ps"))))
    body = (
        let("fields", snd(b1("unConstrData", "ctx")),
        let("si", b1("unConstrData", nth("fields", 2)),
        when(b2("equalsInteger", "(con integer 0)", fst("si")),
        let("own", head(snd("si")),
        let("txf", snd(b1("unConstrData", head("fields"))),
        let("mint", b1("unMapData", nth("txf", 4)),
        let("toks", "[%s %s %s]" % (find, find, "mint"),
        when(null(tail("toks")),
        let("qty", b1("unIData", snd(head("toks"))),
        iff(b2("lessThanInteger", "qty", "(con integer 0)"), UNIT,
            when(b2("equalsInteger", "qty", "(con integer 1)"),
                 when(b2("equalsByteString", b1("unBData", fst(head("toks"))),
                         b1("blake2b_256", "[reg %s]" % nth("fields", 1))),
                      UNIT)))))))))))))
    return "(program 1.1.0 (lam reg (lam ctx %s)))\n" % body


def vault(policy_id):
    pid = "(con data (B #%s))" % policy_id
    # has: does the token map list tm hold name n (any quantity)
    has_name = ("(lam go (lam tm %s))" %
                iff(null("tm"), "(con bool False)",
                    iff(b2("equalsData", fst(head("tm")), "n"), "(con bool True)", "[go go %s]" % tail("tm"))))
    # holds: does the value (list of (policy, token map) pairs) hold P's token n
    holds = ("(lam go (lam vs %s))" %
             iff(null("vs"), "(con bool False)",
                 iff(b2("equalsData", fst(head("vs")), pid),
                     "[hasn hasn %s]" % b1("unMapData", snd(head("vs"))),
                     "[go go %s]" % tail("vs"))))
    # findD: the first reference input holding P's token n; its inline datum's bytes (Constr 2 [B D]); error if none
    find_d = ("(lam go (lam rs %s))" %
              when("(case %s (con bool True) (con bool False))" % null("rs"),
                   let("out", snd(b1("unConstrData", nth(snd(b1("unConstrData", head("rs"))), 1))),
                       iff("[holdsP holdsP %s]" % b1("unMapData", nth("out", 1)),
                           let("od", b1("unConstrData", nth("out", 2)),
                               when(b2("equalsInteger", "(con integer 2)", fst("od")),
                                    b1("unBData", head(snd("od"))))),
                           "[go go %s]" % tail("rs")))))
    body = (
        let("fields", snd(b1("unConstrData", "ctx")),
        let("si", b1("unConstrData", nth("fields", 2)),
        when(b2("equalsInteger", "(con integer 1)", fst("si")),
        let("sif", snd("si"),
        let("ownRef", head("sif"),
        let("md", b1("unConstrData", nth("sif", 1)),
        when(b2("equalsInteger", "(con integer 0)", fst("md")),
        let("n", head(snd("md")),
        let("txf", snd(b1("unConstrData", head("fields"))),
        let("hasn", has_name,
        let("holdsP", holds,
        let("findD", find_d,
        let("D", "[findD findD %s]" % b1("unListData", nth("txf", 1)),
        when(b2("equalsByteString", b1("blake2b_256", "D"), b1("unBData", "n")),
        let("msg", b1("blake2b_256", b1("serialiseData", b1("listData",
                    "[(force (builtin mkCons)) ownRef [(force (builtin mkCons)) %s (con (list data) [])]]" % nth("txf", 2)))),
        when("[verify %s %s %s]" % (b1("bData", "D"), b1("bData", "msg"), nth("fields", 1)), UNIT)))))))))))))))))
    return "(program 1.1.0 (lam verify (lam ctx %s)))\n" % body


def main():
    out, pid = sys.argv[1], sys.argv[2]
    os.makedirs(out, exist_ok=True)
    open(os.path.join(out, "policy.uplc"), "w").write(policy())
    open(os.path.join(out, "vault.uplc"), "w").write(vault(pid))


if __name__ == "__main__":
    main()
