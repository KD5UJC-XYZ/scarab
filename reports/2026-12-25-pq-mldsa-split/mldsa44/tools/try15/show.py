"""Print an encoded program as readable code: lets instead of applied lambdas, names instead of indices."""
import os
import sys

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import unflat

counter = [0]


def fresh():
    counter[0] += 1
    return counter[0]


def named(t, env):
    k = t[0]
    if k == "var":
        return ("var", env[-t[1]])
    if k == "lam":
        v = fresh()
        return ("lam", v, named(t[1], env + [v]))
    if k == "app":
        return ("app", named(t[1], env), named(t[2], env))
    if k in ("delay", "force"):
        return (k, named(t[1], env))
    if k == "constr":
        return ("constr", t[1], tuple(named(x, env) for x in t[2]))
    if k == "case":
        return ("case", named(t[1], env), tuple(named(x, env) for x in t[2]))
    return t


def peel(t):
    """Split a term into the bindings it makes first and the rest."""
    binds = []
    while True:
        if t[0] == "app":
            inner, rest = peel(t[1])
            if rest[0] == "lam":
                binds += inner
                binds.append((rest[1], t[2]))
                t = rest[2]
                continue
            return binds, t
        if t[0] == "case" and t[1][0] == "constr" and len(t[2]) == 1:
            items, alt, vs = t[1][2], t[2][0], []
            while len(vs) < len(items) and alt[0] == "lam":
                vs.append(alt[1])
                alt = alt[2]
            if len(vs) == len(items):
                binds += list(zip(vs, items))
                t = alt
                continue
        return binds, t


def size(t):
    n, stack = 0, [t]
    while stack:
        x = stack.pop()
        n += 1
        k = x[0]
        if k == "lam":
            stack.append(x[2])
        elif k == "app":
            stack += [x[1], x[2]]
        elif k in ("delay", "force"):
            stack.append(x[1])
        elif k == "constr":
            stack += list(x[2])
        elif k == "case":
            stack += [x[1]] + list(x[2])
    return n


def free(t):
    out, bound, stack = set(), set(), [t]
    while stack:
        x = stack.pop()
        k = x[0]
        if k == "var":
            out.add(x[1])
        elif k == "lam":
            bound.add(x[1])
            stack.append(x[2])
        elif k == "app":
            stack += [x[1], x[2]]
        elif k in ("delay", "force"):
            stack.append(x[1])
        elif k == "constr":
            stack += list(x[2])
        elif k == "case":
            stack += [x[1]] + list(x[2])
    return out - bound


def uses(t, counts):
    stack = [t]
    while stack:
        x = stack.pop()
        k = x[0]
        if k == "var":
            counts[x[1]] = counts.get(x[1], 0) + 1
        elif k == "lam":
            stack.append(x[2])
        elif k == "app":
            stack += [x[1], x[2]]
        elif k in ("delay", "force"):
            stack.append(x[1])
        elif k == "constr":
            stack += list(x[2])
        elif k == "case":
            stack += [x[1]] + list(x[2])


def con(t):
    ty, v = t[1], t[2]
    if ty == "integer":
        return str(v) if abs(v) < 1 << 64 else "int[%d bits]" % v.bit_length()
    if ty == "bytestring":
        return "#" + (v.hex() if len(v) <= 24 else v[:12].hex() + "..[%d bytes]" % len(v))
    return "%s:%r" % (ty if isinstance(ty, str) else "list", v if not isinstance(v, list) or len(v) < 12 else "[%d items]" % len(v))


def expr(t, out, ind, prec=0):
    """Append the text of a term to out; lets open a block."""
    pad = "  " * ind
    binds, rest = peel(t)
    if binds:
        out.append("{\n")
        for v, val in binds:
            out.append(pad + "  let v%d = " % v)
            expr(val, out, ind + 1)
            out.append("\n")
        out.append(pad + "  ")
        expr(rest, out, ind + 1)
        out.append("\n" + pad + "}")
        return
    k = t[0]
    if k == "var":
        out.append("v%d" % t[1])
    elif k == "con":
        out.append(con(t))
    elif k == "builtin":
        out.append(t[1])
    elif k == "error":
        out.append("ERROR")
    elif k == "lam":
        vs = []
        while t[0] == "lam":
            vs.append("v%d" % t[1])
            t = t[2]
        out.append("\\" + " ".join(vs) + " -> ")
        expr(t, out, ind)
    elif k == "app":
        args = []
        while t[0] == "app":
            args.append(t[2])
            t = t[1]
        while t[0] == "force":
            t = t[1]
        if t[0] in ("var", "builtin"):
            expr(t, out, ind)
        else:
            out.append("(")
            expr(t, out, ind)
            out.append(")")
        out.append("(")
        for i, a in enumerate(reversed(args)):
            if i:
                out.append(", ")
            expr(a, out, ind)
        out.append(")")
    elif k == "force":
        out.append("!")
        expr(t[1], out, ind)
    elif k == "delay":
        out.append("delay(")
        expr(t[1], out, ind)
        out.append(")")
    elif k == "constr":
        out.append("constr%d[" % t[1])
        for i, a in enumerate(t[2]):
            if i:
                out.append(", ")
            expr(a, out, ind)
        out.append("]")
    elif k == "case":
        out.append("case ")
        expr(t[1], out, ind)
        out.append(" of [")
        for i, a in enumerate(t[2]):
            out.append("\n" + pad + "  | ")
            expr(a, out, ind + 1)
        out.append("]")


def main():
    version, term = unflat.decode(open(sys.argv[1]).read())
    t = named(term, [])
    mode = sys.argv[2] if len(sys.argv) > 2 else "outline"
    if mode == "full":
        out = []
        expr(t, out, 0)
        sys.stdout.write("".join(out) + "\n")
        return
    # outline: walk down the main spine and list every binding on it
    depth = 0
    while True:
        binds, rest = peel(t)
        counts = {}
        uses(t, counts)
        for v, val in binds:
            arity, b = 0, val
            while b[0] == "lam":
                arity, b = arity + 1, b[2]
            out = []
            expr(val, out, 0)
            text = "".join(out).replace("\n", " ")
            print("%sv%d: %s nodes %d, used %d, free %s | %s" % ("  " * depth, v, "fun/%d" % arity if arity else "value",
                  size(val), counts.get(v, 0) , sorted(free(val))[:12], text[:150]))
        if rest[0] == "lam":
            vs = []
            while rest[0] == "lam":
                vs.append(rest[1])
                rest = rest[2]
            print("%slambda %s" % ("  " * depth, vs))
            depth += 1
            t = rest
            continue
        out = []
        expr(rest, out, 0)
        print("%sbody: nodes %d | %s" % ("  " * depth, size(rest), "".join(out).replace("\n", " ")[:300]))
        break


if __name__ == "__main__":
    unflat.run_deep(main)
