"""Keccak-f[1600] on w states at once.

Layout. A "lane string" holds one lane of all w states, bit-interleaved: reading the string as
one big-endian number, bit z (63 = most significant) of state i sits at bit (z*w + (w-1-i)).
So rotating every state's lane left by r is ONE call: rotateByteString laneString (w*r).
A lane string is LW = 8*w bytes. With w = 1 this is the plain big-endian lane.

The state is 5 rows. Two row forms are supported:
  plain    row = lanes x=0..4                      (5*LW bytes, state 25*LW)
  extended row = lanes x=0..4 then x=0,1 again     (7*LW bytes, rows 7*LW apart)
In the extended form chi needs no masks: the x+1 and x+2 neighbours are two slices of the
state. That costs ~24 more nodes per round but saves six whole-state and/or calls, which
pays off when the strings are long (w large) and does not for w = 1.

One round is ~380 nodes (plain) or ~405 (extended), independent of w: the per-state cost of
a wide permutation is almost all in the byte work, about 2.4k lovelace per state per
permutation, against 77k for a permutation run on its own.
"""
from u import *
from keccak1 import RC, PI, model_f


# ---------------------------------------------------------------- plain model (for tests)

def interleave(lanes_by_state, w):
    """lanes_by_state[i] = 64-bit lane of state i  ->  LW-byte lane string."""
    v = 0
    for i, lane in enumerate(lanes_by_state):
        for z in range(64):
            if (lane >> z) & 1:
                v |= 1 << (z * w + (w - 1 - i))
    return v.to_bytes(8 * w, "big")


def deinterleave(lane_string, w):
    v = int.from_bytes(lane_string, "big")
    return [sum(((v >> (z * w + (w - 1 - i))) & 1) << z for z in range(64)) for i in range(w)]


def pack_state(states, w, ext):
    """states[i] = 25 lanes (ints)  ->  the state string."""
    out = b""
    for y in range(5):
        xs = list(range(5)) + ([0, 1] if ext else [])
        for x in xs:
            out += interleave([s[5 * y + x] for s in states], w)
    return out


def unpack_state(blob, w, ext):
    lw, per_row = 8 * w, (7 if ext else 5)
    states = [[0] * 25 for _ in range(w)]
    for y in range(5):
        for x in range(5):
            off = lw * (per_row * y + x)
            for i, lane in enumerate(deinterleave(blob[off:off + lw], w)):
                states[i][5 * y + x] = lane
    return states


# ---------------------------------------------------------------- generator

class KeccakW:
    def __init__(self, p, base, w, ext):
        """`base` is a keccak1.Keccak1 on the same prelude (shared hoisted helpers)."""
        self.p, self.k, self.w, self.ext = p, base, w, ext
        self.lw = 8 * w
        self.per_row = 7 if ext else 5
        self.tag = f"W{w}{'e' if ext else 'p'}"

    def lane_off(self, x, y):
        return self.lw * (self.per_row * y + x)

    def state_len(self):
        """Length the round returns (and accepts): the last row carries no extension."""
        return self.lw * (self.per_row * 4 + 5)

    # -- constants built at start-up ----------------------------------------

    def low_mask(self):
        """One lane string with the w least significant bits set (bit z = 0 of every state)."""
        w, lw = self.w, self.lw
        def build():
            nbytes = (w + 7) // 8
            lowbytes = ((1 << w) - 1).to_bytes(nbytes, "big")
            if nbytes == lw:
                return B(lowbytes)
            return bi("appendByteString", self.k.zeros(lw - nbytes), B(lowbytes))
        return self.p.hoist(f"k{self.tag}low", build)

    def rc_strings(self):
        """The 24 round constants with every bit repeated for all w states."""
        if self.w == 1:
            return [B(rc.to_bytes(8, "big")) for rc in RC]
        low = self.low_mask()
        pos = {0: low}
        for z in (1, 3, 7, 15, 31, 63):
            pos[z] = self.p.hoist(f"k{self.tag}bit{z}", lambda z=z: bi("shiftByteString", low, self.w * z))
        out = []
        for n, rc in enumerate(RC):
            bits = [z for z in range(64) if (rc >> z) & 1]
            assert all(z in pos for z in bits)
            def build(bits=bits):
                t = pos[bits[0]]
                for z in bits[1:]:
                    t = ap(self.k.orF, t, pos[z])
                return t
            out.append(self.p.hoist(f"k{self.tag}rc{n}", build) if len(bits) > 1 else pos[bits[0]])
        return out

    # -- the round ------------------------------------------------------------

    def round_fn(self):
        k, w, lw, per_row, ext = self.k, self.w, self.lw, self.per_row, self.ext
        def build():
            andF, orF, orT, xorF, xorT = k.andF, k.orF, k.orT, k.xorF, k.xorT
            rot = lambda x, n: bi("rotateByteString", x, n)
            app = lambda a, b: bi("appendByteString", a, b)
            low1 = self.low_mask()
            low = k.rep(f"k{self.tag}low5", low1, 5)
            # masks bound together with their `and`: one application less per use
            a_low = self.p.hoist(f"k{self.tag}alow5", lambda: ap(andF, low))
            a_not_low = self.p.hoist(f"k{self.tag}anlow5", lambda: ap(andF, bi("complementByteString", low)))
            lane_bits = 8 * lw

            def body(rc, s):
                row = lambda y: ap(k.sl(lw * per_row * y, 5 * lw), s)
                # For long strings slice row 0 too (a bitwise call is charged on both operand sizes);
                # for w = 1 the two saved nodes are worth more than the bytes.
                first = s if (w == 1 and not ext) else row(0)
                c = ap(xorF, ap(xorF, ap(xorF, ap(xorF, first, row(1)), row(2)), row(3)), row(4))

                def with_c(c):
                    # D[x] = C[x-1] xor rotl(C[x+1], 1). R: C turned one lane and one bit of every
                    # state (w bits) has rotl(C[x+1], 1) in lane x except for its lowest w bits,
                    # which sit one lane further on. So those bits are added to C first and move
                    # down one lane together with it (the fifth lane, then the rest): one rotation.
                    def with_r(r):
                        y = ap(xorF, c, ap(a_low, r))
                        return let(y, lambda y: ap(xorF, ap(a_not_low, r), app(ap(k.sl(4 * lw, lw), y), y)), "y")
                    d = let(rot(c, 8 * lw + w), with_r, "r")
                    if ext:
                        return let(d, lambda d: let(app(d, ap(k.sl(0, 2 * lw), d)), lambda d7: let(
                            app(d7, d7), lambda dd: let(ap(xorF, s, app(app(dd, dd), d7)), with_x0, "x"))), "d")
                    return let(d, lambda d: let(app(d, d), lambda dd: let(
                        ap(xorF, s, app(app(dd, dd), d)), with_x0, "x")), "d")

                def with_x0(x0):
                    lanes = []
                    for src, r in PI:
                        off = self.lane_off(src % 5, src // 5)
                        if r and (w * r) % 8 == 0 and w > 1:
                            # a turn by whole bytes: the two parts of the lane swapped
                            cut = w * r // 8
                            lane = app(ap(k.sl(off + cut, lw - cut), x0), ap(k.sl(off, cut), x0))
                        else:
                            lane = ap(k.sl(off, lw), x0)
                            if r:
                                lane = rot(lane, w * (r if r <= 32 else r - 64))
                        lanes.append(lane)
                    rows = [k.cat(*lanes[5 * y:5 * y + 5]) for y in range(5)]
                    if ext:
                        # iota here, on the first row only: chi reads lane (0, 0) as a neighbour
                        # from the copy behind the row, never from its own place, so the round
                        # constant can go into the own place before chi (five lanes instead of
                        # the whole state; the landed entries of maxalexweber1 and lodl put iota
                        # into the assembly of this plane too)
                        own = lambda y, r: ap(xorT, rc, r) if y == 0 else r
                        rows = [let(r, lambda r, y=y: app(own(y, r), ap(k.sl(0, 2 * lw), r)), "r")
                                for y, r in enumerate(rows)]
                    return let(k.cat(*rows), with_b, "b")

                def with_b(b):
                    if ext:
                        n = lw * per_row * 5
                        nb1 = ap(k.sl(lw, n - lw), b)
                        nb2 = ap(k.sl(2 * lw, n - 2 * lw), b)
                        return ap(xorF, b, ap(andF, bi("complementByteString", nb1), nb2))
                    z4, z3 = k.zeros(4 * lw), k.zeros(3 * lw)
                    f4 = k.rep(f"k{self.tag}F4", self.p.hoist(f"k{self.tag}F4u", lambda: app(k.ones(4 * lw), k.zeros(lw))), 5)
                    l1 = k.rep(f"k{self.tag}L1", self.p.hoist(f"k{self.tag}L1u", lambda: app(z4, k.ones(lw))), 5)
                    f3 = k.rep(f"k{self.tag}F3", self.p.hoist(f"k{self.tag}F3u", lambda: app(k.ones(3 * lw), k.zeros(2 * lw))), 5)
                    l2 = k.rep(f"k{self.tag}L2", self.p.hoist(f"k{self.tag}L2u", lambda: app(z3, k.ones(2 * lw))), 5)
                    chi1 = ap(orT, ap(andF, f4, ap(k.sl(lw, 24 * lw), b)), ap(andF, l1, app(z4, b)))
                    chi2 = ap(orT, ap(andF, f3, ap(k.sl(2 * lw, 23 * lw), b)), ap(andF, l2, app(z3, b)))
                    return ap(xorT, rc, ap(xorF, b, ap(andF, bi("complementByteString", chi1), chi2)))

                return let(c, with_c, "c")

            return lam(["rc", "s"], body(Var("rc"), Var("s")))
        return self.p.hoist(f"k{self.tag}Round", build)

    def permute_fn(self):
        def build():
            rnd = self.round_fn()
            t = Var("s")
            for rc in self.rc_strings():
                t = ap(rnd, rc, t)
            return lam("s", t)
        return self.p.hoist(f"k{self.tag}Perm", build)

    def permute(self, state):
        return ap(self.permute_fn(), state)
