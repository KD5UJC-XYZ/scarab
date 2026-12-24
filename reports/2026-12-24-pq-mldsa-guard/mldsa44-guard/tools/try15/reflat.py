"""Encode a term tree as a flat UPLC program (hex text): the inverse of unflat.decode."""
import os
import sys

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import unflat

INDEX = {name: i for i, name in enumerate(unflat.BUILTINS)}


class Out:
    def __init__(self):
        self.acc, self.n, self.buf = 0, 0, bytearray()

    def bits(self, value, count):
        self.acc = (self.acc << count) | (value & ((1 << count) - 1))
        self.n += count
        while self.n >= 8:
            self.n -= 8
            self.buf.append((self.acc >> self.n) & 255)
        self.acc &= (1 << self.n) - 1

    def word(self, v):
        while True:
            x = v & 127
            v >>= 7
            if v:
                self.bits(x | 128, 8)
            else:
                self.bits(x, 8)
                return

    def pad(self):
        self.bits(1, 8 - self.n)

    def bytestring(self, b):
        self.pad()
        for i in range(0, len(b), 255):
            chunk = b[i:i + 255]
            self.buf.append(len(chunk))
            self.buf += chunk
        self.buf.append(0)


def type_tags(ty):
    if isinstance(ty, str):
        return [{"integer": 0, "bytestring": 1, "string": 2, "unit": 3, "bool": 4, "data": 8}[ty]]
    if ty[0] == "list":
        return [7, 5] + type_tags(ty[1])
    return [7, 7, 6] + type_tags(ty[1]) + type_tags(ty[2])


def write_value(o, ty, v):
    if ty == "integer":
        o.word(v << 1 if v >= 0 else ((-v) << 1) - 1)
    elif ty in ("bytestring", "data"):
        o.bytestring(v)
    elif ty == "string":
        o.bytestring(v.encode())
    elif ty == "unit":
        pass
    elif ty == "bool":
        o.bits(1 if v else 0, 1)
    elif ty[0] == "list":
        for x in v:
            o.bits(1, 1)
            write_value(o, ty[1], x)
        o.bits(0, 1)
    else:
        write_value(o, ty[1], v[0])
        write_value(o, ty[2], v[1])


def write_term(o, t):
    k = t[0]
    if k == "var":
        o.bits(0, 4)
        o.word(t[1])
    elif k == "delay":
        o.bits(1, 4)
        write_term(o, t[1])
    elif k == "lam":
        o.bits(2, 4)
        write_term(o, t[1])
    elif k == "app":
        o.bits(3, 4)
        write_term(o, t[1])
        write_term(o, t[2])
    elif k == "con":
        o.bits(4, 4)
        for tag in type_tags(t[1]):
            o.bits(1, 1)
            o.bits(tag, 4)
        o.bits(0, 1)
        write_value(o, t[1], t[2])
    elif k == "force":
        o.bits(5, 4)
        write_term(o, t[1])
    elif k == "error":
        o.bits(6, 4)
    elif k == "builtin":
        o.bits(7, 4)
        o.bits(INDEX[t[1]], 7)
    elif k == "constr":
        o.bits(8, 4)
        o.word(t[1])
        for x in t[2]:
            o.bits(1, 1)
            write_term(o, x)
        o.bits(0, 1)
    else:
        assert k == "case", k
        o.bits(9, 4)
        write_term(o, t[1])
        for x in t[2]:
            o.bits(1, 1)
            write_term(o, x)
        o.bits(0, 1)


def encode(version, term):
    o = Out()
    for v in version:
        o.word(v)
    write_term(o, term)
    o.pad()
    return bytes(o.buf).hex()


def debruijn(t, env=None, depth=0):
    """Named term (show.named) -> indexed term."""
    env = env or {}
    k = t[0]
    if k == "var":
        return ("var", depth - env[t[1]] + 1)
    if k == "lam":
        env2 = dict(env)
        env2[t[1]] = depth + 1
        return ("lam", debruijn(t[2], env2, depth + 1))
    if k == "app":
        return ("app", debruijn(t[1], env, depth), debruijn(t[2], env, depth))
    if k in ("delay", "force"):
        return (k, debruijn(t[1], env, depth))
    if k == "constr":
        return ("constr", t[1], tuple(debruijn(x, env, depth) for x in t[2]))
    if k == "case":
        return ("case", debruijn(t[1], env, depth), tuple(debruijn(x, env, depth) for x in t[2]))
    return t


def main():
    import show
    text = "".join(open(sys.argv[1]).read().split())
    version, term = unflat.decode(text)
    again = encode(version, term)
    print("plain round trip equal:", again == text, len(again) // 2, len(text) // 2)
    named = show.named(term, [])
    again2 = encode(version, debruijn(named))
    print("named round trip equal:", again2 == text)


if __name__ == "__main__":
    unflat.run_deep(main)
