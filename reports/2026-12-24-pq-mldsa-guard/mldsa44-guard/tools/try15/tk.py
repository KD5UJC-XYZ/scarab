"""Helpers to take a decoded program apart, change pieces of it and put it together again.

Terms are the named tuples of show.named: ("var", id), ("lam", id, body), ("app", f, a), ...
"""
import os
import sys

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import reflat
import show
import unflat


def children(t):
    k = t[0]
    if k == "lam":
        return [t[2]]
    if k == "app":
        return [t[1], t[2]]
    if k in ("delay", "force"):
        return [t[1]]
    if k == "constr":
        return list(t[2])
    if k == "case":
        return [t[1]] + list(t[2])
    return []


def rebuild(t, kids):
    k = t[0]
    if k == "lam":
        return ("lam", t[1], kids[0])
    if k == "app":
        return ("app", kids[0], kids[1])
    if k in ("delay", "force"):
        return (k, kids[0])
    if k == "constr":
        return ("constr", t[1], tuple(kids))
    if k == "case":
        return ("case", kids[0], tuple(kids[1:]))
    return t


def walk(t):
    stack = [t]
    while stack:
        x = stack.pop()
        yield x
        stack += children(x)


def replace(t, swaps):
    """A copy of t with every node whose id() is a key of swaps replaced by its value."""
    if id(t) in swaps:
        return swaps[id(t)]
    kids = children(t)
    if not kids:
        return t
    new = [replace(x, swaps) for x in kids]
    if all(a is b for a, b in zip(kids, new)):
        return t
    return rebuild(t, new)


def defs_of(t):
    """Every let of the program: variable id -> the term bound to it."""
    out = {}
    for x in walk(t):
        if x[0] == "app" and x[1][0] == "lam":
            out[x[1][1]] = x[2]
        elif x[0] == "case" and x[1][0] == "constr" and len(x[2]) == 1:
            alt = x[2][0]
            for item in x[1][2]:
                if alt[0] != "lam":
                    break
                out[alt[1]] = item
                alt = alt[2]
    return out


def find_lam(t, vid):
    for x in walk(t):
        if x[0] == "lam" and x[1] == vid:
            return x
    raise KeyError(vid)


def spine(t, defs):
    """Head and arguments of an application, looking through variables bound to applications."""
    args = []
    while True:
        while t[0] == "app":
            args.append(t[2])
            t = t[1]
        if t[0] == "var" and t[1] in defs:
            t = defs[t[1]]
            continue
        return t, args[::-1]


def int_of(t, defs):
    while t[0] == "var":
        t = defs[t[1]]
    assert t[0] == "con" and t[1] == "integer", t
    return t[2]


def bytes_of(t, defs):
    while t[0] == "var":
        t = defs[t[1]]
    assert t[0] == "con" and t[1] == "bytestring", t
    return t[2]


# ---- building

def V(i):
    return ("var", i)


def I(n):
    return ("con", "integer", n)


def BS(b):
    return ("con", "bytestring", b)


def BI(name):
    return ("builtin", name)


def ap(f, *args):
    for a in args:
        f = ("app", f, a)
    return f


def bi(name, *args):
    return ap(BI(name), *args)


def let(value, body_fn):
    """let v = value in body_fn(V(v)), as an applied lambda."""
    v = show.fresh()
    return ("app", ("lam", v, body_fn(V(v))), value)


def lets(pairs, body):
    """pairs: [(id, value)] outermost first."""
    for v, value in reversed(pairs):
        body = ("app", ("lam", v, body), value)
    return body


def uses(t):
    out = {}
    for x in walk(t):
        if x[0] == "var":
            out[x[1]] = out.get(x[1], 0) + 1
    return out


TOTAL = {"appendByteString", "sliceByteString", "andByteString", "orByteString", "xorByteString",
         "complementByteString", "replicateByte", "addInteger", "subtractInteger", "multiplyInteger",
         "shiftByteString", "rotateByteString", "consByteString", "lengthOfByteString", "equalsByteString",
         "byteStringToInteger"}


def harmless(t):
    """True if evaluating t can neither fail nor matter when its result is unused."""
    for x in walk(t):
        k = x[0]
        if k in ("error", "case", "constr", "force", "delay"):
            return False
        if k == "builtin" and x[1] not in TOTAL:
            return False
    return True


def drop_unused(t):
    """Remove lets whose variable is never read, as long as that changes nothing. Both forms of
    let are handled: an applied lambda, and a case on a constr with one branch."""
    removed = 0
    while True:
        count = uses(t)
        swaps = {}
        for x in walk(t):
            if x[0] == "app" and x[1][0] == "lam" and count.get(x[1][1], 0) == 0 and harmless(x[2]):
                swaps[id(x)] = x[1][2]
            elif x[0] == "case" and x[1][0] == "constr" and len(x[2]) == 1:
                items, alt, vs = x[1][2], x[2][0], []
                while len(vs) < len(items) and alt[0] == "lam":
                    vs.append(alt[1])
                    alt = alt[2]
                if len(vs) != len(items):
                    continue
                keep = [i for i in range(len(items)) if count.get(vs[i], 0) or not harmless(items[i])]
                if len(keep) == len(items):
                    continue
                body = alt
                for i in reversed(keep):
                    body = ("lam", vs[i], body)
                swaps[id(x)] = ("case", ("constr", x[1][1], tuple(items[i] for i in keep)), (body,)) if keep else body
                removed += len(items) - len(keep) - 1
        if not swaps:
            return t, removed
        # nested candidates: replace the outermost only, the loop takes the rest
        t = replace(t, swaps)
        removed += len(swaps)


def group(pairs, body):
    """Several independent lets at once: case constr0[values] of [\\vars -> body]."""
    if not pairs:
        return body
    for v, _ in reversed(pairs):
        body = ("lam", v, body)
    return ("case", ("constr", 0, tuple(val for _, val in pairs)), (body,))


def load(path):
    version, term = unflat.decode(open(path).read())
    return version, show.named(term, [])


def save(path, version, named):
    text = reflat.encode(version, reflat.debruijn(named))
    with open(path, "w") as f:
        f.write(text + "\n")
    return len(text) // 2
