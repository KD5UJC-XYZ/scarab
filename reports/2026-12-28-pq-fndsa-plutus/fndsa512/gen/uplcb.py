"""A small builder for textual UPLC (program 1.1.0), used by the FN-DSA-512 generator.

Terms are strings. Names bound here never have the form m<digits>, which the imported
Keccak definitions use.
"""


def bi(name):
    return f"(builtin {name})"


def ap(f, *args):
    for a in args:
        f = f"[{f} {a}]"
    return f


def I(n):
    return f"(con integer {n})"


def BS(data):
    if isinstance(data, (bytes, bytearray)):
        data = data.hex()
    return f"(con bytestring #{data})"


TRUE = "(con bool True)"
FALSE = "(con bool False)"
UNIT = "(con unit ())"


def lam(names, body):
    if isinstance(names, str):
        names = [names]
    for v in reversed(names):
        body = f"(lam {v} {body})"
    return body


def let(name, value, body):
    return f"[(lam {name} {body}) {value}]"


def lets(binds, body):
    for name, value in reversed(binds):
        body = let(name, value, body)
    return body


def iff(cond, then, other):
    """case on a Bool: the False branch comes first."""
    return f"(case {cond} {other} {then})"


def constr(tag, *fields):
    return f"(constr {tag} {' '.join(fields)})" if fields else f"(constr {tag})"


def case(scrut, *branches):
    return f"(case {scrut} {' '.join(branches)})"


def delay(t):
    return f"(delay {t})"


def force(t):
    return f"(force {t})"


ERROR = "(error)"

# integers
add = lambda a, b: ap(bi("addInteger"), a, b)
sub = lambda a, b: ap(bi("subtractInteger"), a, b)
mul = lambda a, b: ap(bi("multiplyInteger"), a, b)
div = lambda a, b: ap(bi("divideInteger"), a, b)
mod = lambda a, b: ap(bi("modInteger"), a, b)
quo = lambda a, b: ap(bi("quotientInteger"), a, b)
eqi = lambda a, b: ap(bi("equalsInteger"), a, b)
lti = lambda a, b: ap(bi("lessThanInteger"), a, b)
lei = lambda a, b: ap(bi("lessThanEqualsInteger"), a, b)
# byte strings
cat = lambda a, b: ap(bi("appendByteString"), a, b)
sl = lambda start, n, b: ap(bi("sliceByteString"), start, n, b)
ln = lambda b: ap(bi("lengthOfByteString"), b)
idx = lambda b, i: ap(bi("indexByteString"), b, i)
eqb = lambda a, b: ap(bi("equalsByteString"), a, b)
rep = lambda n, v: ap(bi("replicateByte"), n, v)
cons = lambda v, b: ap(bi("consByteString"), v, b)
# BE / LE conversions; width 0 means minimal width
b2i = lambda b: ap(bi("byteStringToInteger"), TRUE, b)
le2i = lambda b: ap(bi("byteStringToInteger"), FALSE, b)
i2b = lambda w, x: ap(bi("integerToByteString"), TRUE, w, x)
i2le = lambda w, x: ap(bi("integerToByteString"), FALSE, w, x)
# bitwise; t = truncating (result has the shorter length), p = padding semantics
andt = lambda a, b: ap(bi("andByteString"), FALSE, a, b)
ort = lambda a, b: ap(bi("orByteString"), FALSE, a, b)
xort = lambda a, b: ap(bi("xorByteString"), FALSE, a, b)
andp = lambda a, b: ap(bi("andByteString"), TRUE, a, b)
orp = lambda a, b: ap(bi("orByteString"), TRUE, a, b)
xorp = lambda a, b: ap(bi("xorByteString"), TRUE, a, b)
comp = lambda a: ap(bi("complementByteString"), a)
# shiftByteString b n: n > 0 moves bits towards index 0 (left), filling with zeros
shl = lambda b, n: ap(bi("shiftByteString"), b, n)
rot = lambda b, n: ap(bi("rotateByteString"), b, n)
popc = lambda b: ap(bi("countSetBits"), b)
ffs = lambda b: ap(bi("findFirstSetBit"), b)


def program(body):
    return f"(program 1.1.0 {body})"
