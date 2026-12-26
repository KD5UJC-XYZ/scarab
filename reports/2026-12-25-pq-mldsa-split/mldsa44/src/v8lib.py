"""Helpers on colll78-v8's named term tree (v8's binder numbers, as try15's show.named gives them), shared by the
split-prototype scripts. A1 (tr from the datum) is src/cut_tr.py's transform."""
import os
import sys

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, os.path.join(HERE, "..", "tools", "try15"))
sys.path.insert(0, HERE)
import show  # noqa: E402
import tk  # noqa: E402
import unflat  # noqa: E402
import cut_tr  # noqa: E402

V, I, BS, ap, bi = tk.V, tk.I, tk.BS, tk.ap, tk.bi
ROOT = os.path.join(HERE, "..")
V8 = os.path.join(ROOT, "record", "colll78-v8-20261218.verifier.flat.hex")


def load_v8():
    return tk.load(V8)


def load_a1(datum=True):
    version, t = tk.load(V8)
    t, _ = cut_tr.transform(t, datum)
    return version, t


def save(path, version, t):
    return tk.save(path, version, t)


def text(t):
    out = []
    show.expr(t, out, 0)
    return "".join(out)


def let_node(t, vid):
    """The applied-lambda node ("app", ("lam", vid, body), value) binding vid."""
    for x in tk.walk(t):
        if x[0] == "app" and x[1][0] == "lam" and x[1][1] == vid:
            return x
    raise KeyError(vid)


def group_node(t, vid):
    """The case-constr group (case constr0[items] of [\\vs -> body]) binding vid, and vid's index in it."""
    for x in tk.walk(t):
        if x[0] == "case" and x[1][0] == "constr" and len(x[2]) == 1:
            alt, vs = x[2][0], []
            while len(vs) < len(x[1][2]) and alt[0] == "lam":
                vs.append(alt[1])
                alt = alt[2]
            if vid in vs and len(vs) == len(x[1][2]):
                return x, vs.index(vid)
    raise KeyError(vid)


def defined(t, vid):
    for x in tk.walk(t):
        if x[0] == "lam" and x[1] == vid:
            return True
    return False


def let_chain_node(t, vid):
    """The outermost applied lambda chain app(...app(lam v1 ... vn. body, a1)..., an) whose first n binders hold vid:
    (node, binders, args, body)."""
    for x in tk.walk(t):
        if x[0] != "app":
            continue
        f, a = x, []
        while f[0] == "app":
            a.append(f[2])
            f = f[1]
        if f[0] != "lam":
            continue
        vs, b = [], f
        while len(vs) < len(a) and b[0] == "lam":
            vs.append(b[1])
            b = b[2]
        if len(vs) == len(a) and vid in vs:
            return x, vs, a[::-1], b
    raise KeyError(vid)


def truncate_after_let(t, vid, result=None):
    """t with the body of the let (or let chain, or let group) binding vid replaced by result (default: vid
    itself), so the program returns it once the whole chain is evaluated."""
    res = result if result is not None else V(vid)
    try:
        node, vs, a, _ = let_chain_node(t, vid)
        body = res
        for v in reversed(vs):
            body = ("lam", v, body)
        for x in a:
            body = ("app", body, x)
        return tk.replace(t, {id(node): body})
    except KeyError:
        node, _ = group_node(t, vid)
        alt, vs = node[2][0], []
        while len(vs) < len(node[1][2]):
            vs.append(alt[1])
            alt = alt[2]
        body = res
        for v in reversed(vs):
            body = ("lam", v, body)
        return tk.replace(t, {id(node): ("case", node[1], (body,))})


def let_value(t, vid):
    """The term bound to vid by a let, a let chain or a let group."""
    try:
        node, vs, a, _ = let_chain_node(t, vid)
        return a[vs.index(vid)]
    except KeyError:
        node, i = group_node(t, vid)
        return node[1][2][i]


def lam_chain(t, first, n):
    """The node ("lam", first, ("lam", ..., body)) with n binders, and its innermost body."""
    lam = tk.find_lam(t, first)
    x = lam
    for _ in range(n - 1):
        x = x[2]
        assert x[0] == "lam"
    return lam, x


def truncate_in_lams(t, first, n, result):
    """Replace the innermost body of the n-binder lambda starting at `first` by result."""
    lam, inner = lam_chain(t, first, n)
    vs = []
    x = lam
    for _ in range(n):
        vs.append(x[1])
        x = x[2]
    body = result
    for v in reversed(vs):
        body = ("lam", v, body)
    return tk.replace(t, {id(lam): body})


def find_one(t, pred):
    hits = [x for x in tk.walk(t) if pred(x)]
    assert len(hits) == 1, len(hits)
    return hits[0]


def is_app(x, head, nargs):
    return cut_tr.is_app(x, head, nargs)


def args(x, n):
    return cut_tr.args(x, n)


_TK_HARMLESS = tk.harmless

ARITY = {"addInteger": 2, "subtractInteger": 2, "multiplyInteger": 2, "divideInteger": 2, "quotientInteger": 2,
         "remainderInteger": 2, "modInteger": 2, "equalsInteger": 2, "lessThanInteger": 2,
         "lessThanEqualsInteger": 2, "appendByteString": 2, "consByteString": 2, "sliceByteString": 3,
         "lengthOfByteString": 1, "indexByteString": 2, "equalsByteString": 2, "integerToByteString": 3,
         "byteStringToInteger": 2, "andByteString": 3, "orByteString": 3, "xorByteString": 3,
         "complementByteString": 1, "readBit": 2, "writeBits": 3, "replicateByte": 2, "shiftByteString": 2,
         "rotateByteString": 2, "countSetBits": 1, "findFirstSetBit": 1, "blake2b_256": 1}


_HM = {}


def harmless2(t):
    key = id(t)
    hit = _HM.get(key)
    if hit is not None and hit[0] is t:
        return hit[1]
    r = _harmless2(t)
    _HM[key] = (t, r)
    return r


def _harmless2(t):
    """True if evaluating t can neither fail nor matter when its result is unused. As tk.harmless, and also: a lambda
    or a delay is a value (evaluating it runs nothing); an unsaturated builtin application runs nothing; a let is
    harmless when its value and its body are."""
    k = t[0]
    if k in ("lam", "delay", "var", "con", "builtin"):
        return True
    if k == "constr":
        return all(harmless2(x) for x in t[2])
    if k == "force":
        x = t[1]
        while x[0] == "force":
            x = x[1]
        return x[0] == "builtin"
    if k == "app":
        f, a = t, []
        while f[0] == "app":
            a.append(f[2])
            f = f[1]
        if not all(harmless2(x) for x in a):
            return False
        if f[0] == "lam":
            body, n = f, 0
            while body[0] == "lam" and n < len(a):
                body, n = body[2], n + 1
            return n == len(a) and harmless2(body)
        while f[0] == "force":
            f = f[1]
        if f[0] == "builtin":
            if len(a) < ARITY.get(f[1], 0):
                return True
            return f[1] in tk.TOTAL
        if f[0] == "var":
            return _TK_HARMLESS(t)  # the try15 rule: a call of a bound function counts as harmless
        return False
    if k == "case" and t[1][0] == "constr" and len(t[2]) == 1:
        alt, n = t[2][0], 0
        while alt[0] == "lam" and n < len(t[1][2]):
            alt, n = alt[2], n + 1
        return n == len(t[1][2]) and all(harmless2(x) for x in t[1][2]) and harmless2(alt)
    return False


def drop_unused2(t):
    """tk.drop_unused with harmless2, and lambda chains applied to several arguments handled too."""
    old = tk.harmless
    tk.harmless = harmless2
    try:
        t, removed = tk.drop_unused(t)
    finally:
        tk.harmless = old
    # chains app(app(lam a. lam b. body, x), y) with an unused binder: tk.drop_unused sees only the inner pair
    total = removed
    while True:
        count = tk.uses(t)
        swaps = {}
        for x in tk.walk(t):
            if x[0] != "app" or x[1][0] != "app":
                continue
            f, a = x, []
            while f[0] == "app":
                a.append(f[2])
                f = f[1]
            a = a[::-1]
            if f[0] != "lam":
                continue
            vs, body = [], f
            while len(vs) < len(a) and body[0] == "lam":
                vs.append(body[1])
                body = body[2]
            if len(vs) != len(a):
                continue
            keep = [i for i in range(len(a)) if count.get(vs[i], 0) or not harmless2(a[i])]
            if len(keep) == len(a):
                continue
            nb = body
            for i in reversed(keep):
                nb = ("lam", vs[i], nb)
            for i in keep:
                nb = ("app", nb, a[i])
            swaps[id(x)] = nb
        if not swaps:
            return t, total
        t = tk.replace(t, swaps)
        total += len(swaps)
