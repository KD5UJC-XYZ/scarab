"""A fixed permutation of 256 cells, applied to every block of a batched string.

    perm_fn(p, k, bits, name, src, cell, copies) -> Var (a function string -> string)

The string is `copies` blocks (a power of two) of N = 256 cells of `cell` bytes; output cell d
of a block is input cell src[d] (cells counted from the start of a block). `name` prefixes the
definitions of the instance; any number of instances can live in one program.

The permutation runs as a network of delta swaps: a stage is (delta, hi) and exchanges cell c
with cell c - delta for every c in `hi`; the mask of a stage covers the cells in `hi` (the
partner nearer the end of the string). `route` finds the network: one pass over the index
bits where the permutation allows it, else a Benes network whose bit order and loop colourings
are searched for stages that come out empty.

Masks. The script holds one control bit per (stage, cell) and nothing else. At start-up:
  bits -> bytes   the control string s, then s << 1, .., s << 7 appended (three doublings of
                  a short string) give one byte per bit with the bit on top; three more shifts
                  fill the byte.
  bytes -> cells  `cell` byte-shifted copies of that string, each masked to one byte in every
                  `cell` and appended, give one cell per bit; byte-aligned ORs fill the cell.
Appending shifted copies puts the bits in a transposed order, which costs nothing: the control
string is simply written in the order that makes the result come out right (`_layout`).
When the function runs, each stage slices its block mask out, doubles it up to the `copies`
blocks and swaps (one call per stage).
"""
import hashlib

from u import *

N = 256
BIG = 1 << 30                           # "to the end" for slices (the value bits.py uses)
NB = 8                                  # index bits


# ---------------------------------------------------------------- routing (plain Python)

def apply_stages(stages, data):
    """Reference semantics on a list of N items."""
    data = list(data)
    for delta, hi in stages:
        for c in hi:
            data[c], data[c - delta] = data[c - delta], data[c]
    return data


def check(stages, src):
    assert apply_stages(stages, list(range(N))) == list(src), "routing is wrong"
    for delta, hi in stages:
        s = set(hi)
        assert all(c - delta >= 0 and (c - delta) not in s for c in hi), "overlapping pairs"
    return stages


def _inverse(perm):
    inv = [0] * len(perm)
    for i, v in enumerate(perm):
        inv[v] = i
    return inv


def butterfly(src):
    """One pass over the index bits in some order (found by search), or None. In stage `b`
    every item moves to the cell whose bit b is the one of its destination; that works for the
    order b1, b2, .. exactly when replacing the bits {b1..bk} of the cell number by those of the
    destination is a bijection for every k, which depends on the SET only."""
    dest = _inverse(src)
    full = N - 1
    good = {0: True}

    def ok(s):
        if s not in good:
            seen = set((i & ~s) | (dest[i] & s) for i in range(N))
            good[s] = len(seen) == N
        return good[s]

    dead = set()

    def search(s):
        if s == full:
            return []
        if s in dead:
            return None
        for b in range(NB):
            if not s >> b & 1 and ok(s | 1 << b):
                r = search(s | 1 << b)
                if r is not None:
                    return [b] + r
        dead.add(s)
        return None

    order = search(0)
    if order is None:
        return None
    stages, s = [], 0
    for b in order:
        at = [(i & ~s) | (dest[i] & s) for i in range(N)]          # cell of item i before this stage
        hi = [at[i] for i in range(N) if at[i] >> b & 1 and not dest[i] >> b & 1]
        stages.append((1 << b, sorted(hi)))
        s |= 1 << b
    return stages


def _level(pos, tgt, b, rule):
    """One outer level of a Benes network on index bit b, for all sub-networks at once.
    pos[i], tgt[i]: where item i is / where the inner network has to bring it. Returns
    (colour, pre, post): colour[i] is bit b of the cell item i takes inside; pre / post say
    whether the stage before / after the inner network has any crossed switch.
    Every loop of switches has two colourings. A stage is dropped whenever all loops allow it;
    otherwise `rule` picks: 0 keeps the input switch of the first item of a loop straight,
    1 the output switch."""
    bit = 1 << b
    at, want = [0] * N, [0] * N
    for i in range(N):
        at[pos[i]] = i
        want[tgt[i]] = i
    colour = [None] * N
    loops = []                              # (members, all inputs straight, all outputs straight as coloured / flipped)
    all_p = all_q = True
    for start in range(N):
        if colour[start] is not None:
            continue
        c = pos[start] >> b & 1
        i, mem, p, qa, qb = start, [], True, True, True
        while colour[i] is None:
            j = at[pos[i] ^ bit]            # shares the input switch with i
            colour[i], colour[j] = c, 1 - c
            mem += (i, j)
            if (pos[i] >> b & 1) != c:
                p = False
            ti, tj = tgt[i] >> b & 1, tgt[j] >> b & 1
            if ti != c or tj == c:
                qa = False
            if ti == c or tj != c:
                qb = False
            i = want[tgt[j] ^ bit]          # shares the output switch with j
        loops.append((mem, p, qa, qb))
        all_p = all_p and p
        all_q = all_q and (qa or qb)
    if all_p and all_q:
        mode = 0 if all(qa for _, _, qa, _ in loops) else rule
    elif all_p:
        mode = 0
    elif all_q:
        mode = 1
    else:
        mode = 2 * rule
    if mode == 1:                           # every output switch straight
        for mem, p, qa, qb in loops:
            if not qa:
                for i in mem:
                    colour[i] = 1 - colour[i]
    elif mode == 2:                         # the output switch of the first item straight
        for mem, p, qa, qb in loops:
            if (tgt[mem[0]] >> b & 1) != colour[mem[0]]:
                for i in mem:
                    colour[i] = 1 - colour[i]
    pre = any((pos[i] >> b & 1) != colour[i] for i in range(N))
    post = any((tgt[i] >> b & 1) != colour[i] for i in range(N))
    return colour, pre, post


def benes(src, order=None, rules=None, flip=0):
    """A Benes network for any permutation: stages on the index bits order[0], order[1], ..,
    order[-1], .., order[1], order[0] (empty ones are left in; drop them afterwards).
    rules[k] is the tie-break of level k (see _level). `flip` complements those index bits
    first (cell c is treated as c xor flip): the same family of networks, but the tie-breaks
    fall differently, which sometimes leaves a stage empty."""
    order = list(order) if order is not None else list(range(NB - 1, -1, -1))
    rules = list(rules) if rules is not None else [0] * NB
    if flip:
        src = [src[d ^ flip] ^ flip for d in range(N)]
    dest = _inverse(src)                    # item i (input cell i) must end in cell dest[i]
    pos = list(range(N))                    # current cell of item i
    tgt = list(dest)                        # where the inner network must bring item i
    pre, post = [], []
    for b, rule in zip(order[:-1], rules):
        bit = 1 << b
        colour, _, _ = _level(pos, tgt, b, rule)
        pre.append((bit, [pos[i] for i in range(N) if pos[i] >> b & 1 and colour[i] == 0]))
        post.append((bit, [tgt[i] for i in range(N) if tgt[i] >> b & 1 and colour[i] == 0]))
        for i in range(N):
            pos[i] = (pos[i] & ~bit) | (colour[i] << b)
            tgt[i] = (tgt[i] & ~bit) | (colour[i] << b)
    b = order[-1]
    bit = 1 << b
    assert all((pos[i] ^ tgt[i]) in (0, bit) for i in range(N))
    hi = [pos[i] for i in range(N) if pos[i] != tgt[i] and pos[i] >> b & 1]
    stages = pre + [(bit, hi)] + post[::-1]
    # back to the real cell numbers: the pair {c, c - bit} becomes {c ^ flip, (c ^ flip) ^ bit}
    return [(bit, sorted((c ^ flip) | bit for c in hi)) for bit, hi in stages]


def benes_search(src, budget=3000, flips=(0, N - 1)):
    """(stages, flip, order, rules) of the Benes-shaped network with the fewest non-empty
    stages found by a depth-first search over the bit order and the tie-break rules, cheapest
    level first, within `budget` level evaluations per value of `flip`."""
    best = [2 * NB, 0, None, None]

    def run(flip):
        dest = _inverse([src[d ^ flip] ^ flip for d in range(N)])
        left = [budget]
        found = [False]

        def go(pos, tgt, used, cost, order, rules):
            mism = 0
            for i in range(N):
                mism |= pos[i] ^ tgt[i]
            mism &= ~used
            lb = bin(mism).count("1")           # every bit that still differs needs a stage
            if len(order) == NB - 1:
                found[0] = True
                b = [x for x in range(NB) if not used >> x & 1][0]
                if cost + lb < best[0]:
                    best[:] = [cost + lb, flip, order + [b], rules + [0]]
                return
            if cost + lb >= best[0]:
                return
            cands = []
            for b in range(NB):
                if used >> b & 1:
                    continue
                seen = None
                for rule in (0, 1):
                    left[0] -= 1
                    colour, pre, post = _level(pos, tgt, b, rule)
                    if colour == seen:
                        continue
                    seen = colour
                    cands.append((pre + post, b, rule, colour))
                    if pre + post == 0:
                        break
            cands.sort(key=lambda c: c[0])
            for c, b, rule, colour in cands:
                if left[0] < 0 and (found[0] or best[2] is not None):
                    return
                if cost + c + lb - (mism >> b & 1) >= best[0]:
                    continue
                bit = 1 << b
                npos = [(pos[i] & ~bit) | (colour[i] << b) for i in range(N)]
                ntgt = [(tgt[i] & ~bit) | (colour[i] << b) for i in range(N)]
                go(npos, ntgt, used | bit, cost + c, order + [b], rules + [rule])

        go(list(range(N)), list(dest), 0, 0, [], [])

    for flip in flips:
        run(flip)
    return tuple(best)


def bit_swap_stage(a, b):
    """The stage that exchanges index bits a < b of every cell number."""
    return ((1 << b) - (1 << a), [c for c in range(N) if c >> b & 1 and not c >> a & 1])


# Networks found earlier by this file's own search are stored here, so that a build does not
# have to search again: HINTS maps key(src) to (flip, order, rules) for benes(), which is what
# find_hint prints. ROUTES maps key(src) to a whole network [(delta, mask)], bit c of mask set
# for every cell c that is exchanged with cell c - delta (none stored). A stored network is
# checked like any other before use.
# The one entry is the output permutation of the inverse transform (az.out_perm). It comes
# from `python3 -B perm.py` in this folder: find_hint with 20,000 level evaluations for each of
# the 256 values of flip, about five minutes, 13 stages. Without it the build's own short
# search (BUDGET below) gives 14.
HINTS = {
    "2b99842dd5ea6976": (16, [7, 0, 3, 4, 2, 5, 1, 6], [0, 0, 1, 1, 0, 1, 0, 0]),
}
ROUTES = {}
BUDGET = 700                            # level evaluations of the search, per value of flip
_routes = {}


def key(src):
    return hashlib.sha1(bytes(src)).hexdigest()[:16]


def find_hint(src, budget=700, flips=range(N)):
    """A longer search for a permutation (half a minute with these defaults): prints and
    returns the HINTS entry. Paste it into HINTS, or pass the result to add_hint()."""
    n, flip, order, rules = benes_search(src, budget, flips)
    print(f'    "{key(src)}": ({flip}, {order}, {rules}),    # {n} stages')
    return flip, order, rules


def add_hint(src, hint):
    HINTS[key(src)] = hint
    _routes.clear()


def route(src, budget=None):
    """The shortest network known or found: nothing; a stored network (ROUTES); one pass over
    the index bits (directly, or after / before reversing the low 7 or all 8 index bits); else
    the best Benes-shaped network of the hint or of a bounded search."""
    src = list(src)
    assert sorted(src) == list(range(N))
    memo = (tuple(src), budget)
    if memo in _routes:
        return _routes[memo]
    cands = []
    if src != list(range(N)):
        for pre in ([], [(0, 6), (1, 5), (2, 4)], [(0, 7), (1, 6), (2, 5), (3, 4)]):
            head = [bit_swap_stage(a, b) for a, b in pre]
            after = apply_stages(head, list(range(N)))          # after[cell] = original cell there
            where = _inverse(after)
            st = butterfly([where[s] for s in src])             # head, then a pass
            if st is not None:
                cands.append(head + st)
            st = butterfly([src[where[d]] for d in range(N)])   # a pass, then head
            if st is not None:
                cands.append(st + head)
        if key(src) in ROUTES:
            cands.append([(delta, [c for c in range(N) if mask >> c & 1]) for delta, mask in ROUTES[key(src)]])
        elif key(src) in HINTS:
            flip, order, rules = HINTS[key(src)]
            cands.append(benes(src, order, rules, flip))
        else:
            _, flip, order, rules = benes_search(src, budget or BUDGET)
            cands.append(benes(src, order, rules, flip))
    best = []
    for i, c in enumerate(cands):
        c = [s for s in c if s[1]]
        if i == 0 or len(c) < len(best):
            best = c
    _routes[memo] = check(best, src)
    return best


# ---------------------------------------------------------------- mask layout (plain Python)

def _layout(nstages, cell):
    """(n0, nu, where): the control string has n0 bytes; `where(q)` gives (byte, bit from the
    top) of the control bit that ends up as cell q of the expanded string (stage s, cell c of a
    block is q = N s + c)."""
    n0 = (nstages * N + 7) // 8
    while (8 * n0) % cell:
        n0 += 1
    nu = 8 * n0 // cell
    def where(q):
        m, u = divmod(q, nu)            # plane of the byte -> cell step, unit in it
        e = cell * u + m                # index of the byte it comes from
        mp, g = divmod(e, n0)           # plane of the bit -> byte step, byte of the control string
        return g, mp
    return n0, nu, where


def _model_cells(ctl, cell):
    """What the start-up code computes from the control string: one cell per control bit."""
    n0 = len(ctl)
    e80 = bytearray()
    for m in range(8):
        v = (int.from_bytes(ctl, "big") << m) & ((1 << (8 * n0)) - 1)
        e80 += bytes(x & 0x80 for x in v.to_bytes(n0, "big"))
    e1 = bytes(0xFF if x else 0 for x in e80)
    nu = len(e1) // cell
    out = bytearray()
    for m in range(cell):
        out += b"".join(bytes([e1[cell * u + m]]) * cell for u in range(nu))
    return bytes(out)


# ---------------------------------------------------------------- generator

class Perm:
    def __init__(self, p, k, bits):
        self.p, self.k, self.b = p, k, bits

    def cells(self, name, ctl, cell):
        """A hoisted string with `cell` bytes of ff for every 1 bit of the control string
        `ctl` (bytes) and 00 for every 0 bit, in the transposed order of `_layout`."""
        k, b, p = self.k, self.b, self.p
        n0 = len(ctl)
        n1 = 8 * n0
        assert n1 % cell == 0
        nu, pad = n1 // cell, cell - 1

        # v -> v ++ (v << sh bits), and v -> v | (v >> sh bits): shared by all instances
        twice = p.hoist("pmTw", lambda: lam(["h", "v"], bi("appendByteString", Var("v"), b.shift_bits(Var("v"), Var("h")))))
        smear = p.hoist("pmSm", lambda: lam(["h", "v"], ap(k.orF, Var("v"), b.shift_bits(Var("v"), Var("h")))))

        def build():
            # bits -> bytes. s, s << 1, .., s << 7 one after the other (three doublings; what a
            # shift drags across a joint lands in low bits, which are masked away): byte
            # m * n0 + g then has bit m of byte g of the control string on top. `pad` zero bytes
            # go in front, so that every byte can be moved to the END of a cell by a slice.
            t = B(ctl)
            for sh in (1, 2, 4):
                t = ap(twice, sh, t)
            if pad:
                t = bi("appendByteString", k.zeros(pad), t)
            t = ap(k.andF, k.fill(n1 + pad, 0x80), t)
            for sh in (1, 2, 4):                    # the top bit of a byte -> the whole byte
                t = ap(smear, -sh, t)
            # bytes -> cells. Plane m: the bytes cell * u + m, each as the last byte of cell u.
            last = b.const((bytes(pad) + b"\xff") * nu) if cell > 1 else None
            def planes(v):
                if cell == 1:
                    return v
                if cell < 4:
                    return k.cat(*[ap(k.andF, last, v if m == 0 else bi("sliceByteString", m, n1 + pad, v))
                                   for m in range(cell)])
                plane = lam("h", ap(k.andF, last, bi("sliceByteString", Var("h"), n1 + pad, v)))
                return let(plane, lambda f: k.cat(*[ap(f, m) for m in range(cell)]), "p_f")
            t = let(t, planes, "p_e")
            filled = 1
            while filled < cell:                    # the last byte of a cell -> the whole cell
                d = min(filled, cell - filled)
                t = ap(b.or_up_fn(), d, t)
                filled += d
            return t
        return p.hoist(f"{name}C", build)

    def perm_fn(self, name, src, cell, copies, hoist_masks=False, flags=None):
        """A function: string of copies * 256 * cell bytes -> the same with every block permuted.
        The expansion of the control bits into cells happens once, at start-up. The tiling of a
        stage's mask over the copies happens when the function runs (so a second application
        pays for it again); with hoist_masks=True the tiled masks are start-up values too, for
        a function that is applied more than once.

        `flags` (256 truth values, optional) rides along as one more block of control bits
        that no stage uses: afterwards `self.flag_cells` is a term for one block with `cell`
        bytes of ff for every flagged cell. It lets a caller that needs a mask of its own with
        no structure get it for 32 bytes of script."""
        k, b, p = self.k, self.b, self.p
        stages = route(src)
        self.flag_cells = None
        if not stages and flags is None:
            return p.hoist(name, lambda: lam("x", Var("x")))
        reps = copies.bit_length() - 1
        assert 1 << reps == copies
        sets = [set(hi) for delta, hi in stages]
        if flags is not None:
            assert len(flags) == N
            sets.append({c for c in range(N) if flags[c]})
        n0, nu, where = _layout(len(sets), cell)
        ctl = bytearray(n0)
        for s, hi in enumerate(sets):
            for c in hi:
                g, bit = where(s * N + c)
                ctl[g] |= 0x80 >> bit
        ctl = bytes(ctl)
        block = N * cell
        model = _model_cells(ctl, cell)
        for s, hi in enumerate(sets):                   # the layout is right, or nothing is emitted
            want = b"".join((b"\xff" if c in hi else b"\x00") * cell for c in range(N))
            assert model[s * block:(s + 1) * block] == want
        cells = self.cells(name, ctl, cell)
        if flags is not None:
            self.flag_cells = bi("sliceByteString", len(stages) * block, block, cells)
        if not stages:
            return p.hoist(name, lambda: lam("x", Var("x")))
        def tiled(off):
            return k.doubles(bi("sliceByteString", off, block, cells), reps)

        if hoist_masks:
            tile = p.hoist(f"{name}T", lambda: lam("o", tiled(Var("o"))))
            def build():
                t = Var("x")
                for s, (delta, hi) in enumerate(stages):
                    mask = p.hoist(f"{name}m{s}", lambda s=s: ap(tile, s * block))
                    t = b.delta_swap(t, mask, 8 * cell * delta)
                return lam("x", t)
            return p.hoist(name, build)

        # One stage, shared by all instances with the same number of copies:
        # cells -> block length -> offset of the block mask -> distance in bytes -> string -> string.
        # It is the delta swap of bits.py with the mask tiled in place (one call less per stage).
        def stage_fn():
            c, l, o, d, x = (Var(n) for n in ("c", "l", "o", "d", "x"))
            m = k.doubles(bih("sliceByteString", o, l, c), reps)
            def swap(m):
                t = ap(k.andF, m, ap(k.xorF, x, bi("appendByteString", bi("replicateByte", d, 0), x)))
                return let(t, lambda t: ap(k.xorT, ap(k.xorF, x, t), bih("sliceByteString", d, BIG, t)), "p_t")
            return lam(["c", "l", "o", "d", "x"], let(m, swap, "p_m"))
        shared = p.hoist(f"pmSt{reps}", stage_fn)
        stage = p.hoist(f"{name}S", lambda: ap(shared, cells, block))
        def build():
            t = Var("x")
            for s, (delta, hi) in enumerate(stages):
                t = call(stage, s * block, cell * delta, t)
            return lam("x", t)
        return p.hoist(name, build)


def perm_fn(p, k, bits, name, src, cell, copies, hoist_masks=False):
    """name: prefix of the hoisted definitions (one per instance). Returns the function (a Var)."""
    return Perm(p, k, bits).perm_fn(name, src, cell, copies, hoist_masks)


def perm_and_flags(p, k, bits, name, src, cell, copies, flags):
    """As perm_fn, with a block of flag cells: returns (function, term for the flag cells)."""
    pm = Perm(p, k, bits)
    fn = pm.perm_fn(name, src, cell, copies, False, flags)
    return fn, pm.flag_cells


def factory(p, k, bits):
    """The `permute` argument of az.Az: permute(src, cell, copies) -> function, and
    permute(src, cell, copies, flags) -> (function, term for the flag cells)."""
    def permute(src, cell, copies, flags=None):
        name = f"pm{cell}"
        if flags is None:
            return perm_fn(p, k, bits, name, src, cell, copies)
        return perm_and_flags(p, k, bits, name, src, cell, copies, flags)
    return permute


if __name__ == "__main__":
    # the search behind HINTS (pure Python, about five minutes)
    import az
    find_hint(az.out_perm()[0], budget=20000)
