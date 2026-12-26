"""Variant A1 of colll78-v8-20261218: tr = SHAKE256(pk, 64) is an argument instead of computed.

Input: improve.blue's colll78-v8 verifier (λpk. λmsg. λsig. bool). Output: λpk. λtr. λmsg. λsig. bool, where tr is
`B tr`, the 64-byte FIPS 204 tr of pk, which the vault's datum supplies. Changes, all inside v8's final
continuation (\\v616 -> ..., named as try15's show.py numbers them):
  - v618, the first μ block in plain byte order, was c̃ ‖ 0^32 ‖ 00 00 ‖ msg ‖ pad (tr's place held c̃ so that one
    conversion gave both); it is now tr ‖ 00 00 ‖ msg ‖ pad.
  - v619 converts three blocks at once; its third block was the pk hash's last block, it is now c̃ alone, in the
    same reversed, 200-byte form as the second.
  - The μ sponge's first permutation took v620 with the 64 digest positions replaced by the pk hash's state
    (computed from v563, v617 and four scalar permutations); it now takes v620 itself.
  - The final comparison took c̃ from v620's digest positions; it now takes it from v619's third block.
  - v617 (the pk hash's last four blocks) is dropped.
Everything else, including ExpandA (whose parallel run still absorbs pk's first six blocks, now unused), the
challenge, the arithmetic, the hint and norm checks and the final hash, is v8's, unchanged.

With -datum the entry takes the vault's datum instead: λd. λmsg. λsig. bool, d = Constr 0 [B pk, B tr], read by
headList/tailList of sndPair(unConstrData d) (any other shape of d fails), so the challenge's wrapper calls it
unchanged.

Uses maxalexweber1-try15-20261215's unflat/reflat/show/tk (Apache-2.0, ../tools/try15).
Copied from the 2026-12-24 report (mldsa44-guard/src/cut_tr.py); CHANGED here only by moving main's body into
transform(t, datum) so that other scripts can build on A1 with v8's binder numbers.
Usage: python3 -B cut_tr.py V8.flat.hex OUT.flat.hex [-datum] [-dump]
  -dump also writes OUT.flat.hex.v8.named.txt and OUT.flat.hex.named.txt, v8 and the result as text with v8's binder
  numbers, so that `diff` shows only the change.
"""
import os
import sys

sys.path.insert(0, os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", "tools", "try15"))
import show  # noqa: E402
import tk  # noqa: E402
import unflat  # noqa: E402

V, I, ap, bi = tk.V, tk.I, tk.ap, tk.bi
TR = 990001  # the new binders, above every id show.named hands out
D = 990002
FS = 990003


def let_chain(t):
    """[(id, value, node)] of the applied-lambda lets at the head of t, and the body."""
    out = []
    while t[0] == "app" and t[1][0] == "lam":
        out.append((t[1][1], t[2], t))
        t = t[1][2]
    return out, t


def find(t, pred):
    hits = [x for x in tk.walk(t) if pred(x)]
    assert len(hits) == 1, len(hits)
    return hits[0]


def is_app(x, head, nargs):
    """x is head applied to nargs arguments (head a var id or a builtin name)."""
    for _ in range(nargs):
        if x[0] != "app":
            return False
        x = x[1]
    while x[0] == "force":
        x = x[1]
    return (x[0] == "var" and x[1] == head) or (x[0] == "builtin" and x[1] == head)


def args(x, n):
    out = []
    for _ in range(n):
        out.append(x[2])
        x = x[1]
    return out[::-1]


def dump(path, t):
    """t as show.py's text, with v8's own binder numbers kept (show.py renumbers a decoded program)."""
    out = []
    show.expr(t, out, 0)
    with open(path, "w") as f:
        f.write("".join(out) + "\n")


def transform(t, datum=True):
    """A1 on v8's named tree (v8's binder numbers kept): split-prototype refactoring of main, logic unchanged."""
    entry = tk.find_lam(t, 533)
    assert entry[2][0] == "lam" and entry[2][1] == 534 and entry[2][2][0] == "lam" and entry[2][2][1] == 535
    k = tk.find_lam(t, 616)
    lets, body = let_chain(k[2])
    assert [v for v, _, _ in lets] == [617, 618, 619, 620], [v for v, _, _ in lets]
    val = {v: x for v, x, _ in lets}
    swaps = {}

    # v618: tr ‖ 00 00 ‖ msg in place of c̃ ‖ 0^34 ‖ msg
    v629 = find(val[618], lambda x: x[0] == "app" and x[1][0] == "lam" and x[1][1] == 629)[2]
    assert is_app(v629, "appendByteString", 2)
    a, b = args(v629, 2)
    assert is_app(a, 101, 2) and args(a, 2)[0] == I(32) and args(a, 2)[1] == V(537), a
    assert is_app(b, 103, 2) and args(b, 2)[0] == I(34), b
    swaps[id(a)] = bi("unBData", V(TR))
    swaps[id(args(b, 2)[0])] = I(2)

    # v619: the third converted block is c̃ in v618's form (reversed, 200 bytes), doubled
    assert is_app(val[619], 336, 1)
    outer = args(val[619], 1)[0]
    assert is_app(outer, "appendByteString", 2)
    inner = args(outer, 2)[1]
    assert is_app(inner, "appendByteString", 2)
    blk_b, blk_c = args(inner, 2)
    assert blk_b == ap(V(89), ap(V(96), V(85), ap(V(110), ap(V(464), V(618))))), blk_b
    assert blk_c == ap(V(89), ap(V(466), ap(V(464), V(617)))), blk_c
    swaps[id(blk_c)] = ap(V(89), ap(V(96), V(85), ap(V(110), ap(V(101), I(32), V(537)))))

    # μ's first permutation: v335(v109(v620, v506(v109(v620, trState)))) -> v335(v620)
    mu0 = find(body, lambda x: is_app(x, 335, 1) and is_app(args(x, 1)[0], 109, 2)
               and args(args(x, 1)[0], 2)[0] == V(620))
    swaps[id(mu0)] = ap(V(335), V(620))

    # final comparison: c̃ from the third converted block
    assert is_app(body, "equalsByteString", 2)
    rhs = args(body, 2)[1]
    assert rhs == ap(V(506), V(620)), rhs
    swaps[id(rhs)] = ap(V(506), ap(V(458), V(619)))

    new_k_body = tk.replace(k[2], swaps)
    # drop the v617 let
    lets2, _ = let_chain(new_k_body)
    assert lets2[0][0] == 617
    new_k_body = lets2[0][2][1][2]
    t = tk.replace(t, {id(k): ("lam", 616, new_k_body)})
    entry = tk.find_lam(t, 533)
    if datum:
        msg_sig = entry[2]  # λ534. λ535. body
        f = lambda name, n: ("force", ("force", tk.BI(name))) if n == 2 else ("force", tk.BI(name))
        fs = ap(f("sndPair", 2), bi("unConstrData", V(D)))
        body = tk.lets([(FS, fs), (533, ap(f("headList", 1), V(FS))), (TR, ap(f("headList", 1), ap(f("tailList", 1), V(FS))))],
                       msg_sig[2][2])
        new_entry = ("lam", D, ("lam", 534, ("lam", 535, body)))
    else:
        new_entry = ("lam", 533, ("lam", TR, entry[2]))
    t = tk.replace(t, {id(entry): new_entry})
    used = tk.uses(t)
    assert used.get(617, 0) == 0 and used.get(TR, 0) == 1
    t, removed = tk.drop_unused(t)
    return t, removed


def main():
    src, dst = sys.argv[1], sys.argv[2]
    version, t = tk.load(src)
    if "-dump" in sys.argv[3:]:
        dump(dst + ".v8.named.txt", t)
    t, removed = transform(t, "-datum" in sys.argv[3:])
    if "-dump" in sys.argv[3:]:
        dump(dst + ".named.txt", t)
    n = tk.save(dst, version, t)
    print("wrote %s: %d B flat, version %s, %d unused lets dropped" % (dst, n, ".".join(map(str, version)), removed))


if __name__ == "__main__":
    unflat.run_deep(main)
