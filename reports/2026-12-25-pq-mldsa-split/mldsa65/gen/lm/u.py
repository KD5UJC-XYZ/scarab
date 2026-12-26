"""A small builder for untyped Plutus Core terms (program version 1.1.0) and a text printer.

Cost notes that shape this file (mainnet cost model, protocol version 11):
every evaluated term node costs 16,000 cpu + 100 mem, whatever its kind. So the
generator's job is mostly to keep the number of nodes evaluated at run time low:
  * a builtin with a constant first argument is bound once (`Pre.hoist`) and reused,
    which saves an apply and a constant per call;
  * values used once are inlined; values used more than once are let-bound;
  * constants that would be large in the script (masks) are built once at start-up.
"""
import itertools
import sys

sys.setrecursionlimit(200000)

_counter = itertools.count()


def fresh(prefix="v"):
    return f"{prefix}{next(_counter)}"


class Term:
    __slots__ = ()


class Var(Term):
    __slots__ = ("name",)

    def __init__(self, name):
        self.name = name


class Lam(Term):
    __slots__ = ("name", "body")

    def __init__(self, name, body):
        self.name, self.body = name, body


class App(Term):
    __slots__ = ("f", "x")

    def __init__(self, f, x):
        self.f, self.x = f, x


class Con(Term):
    __slots__ = ("ty", "val")

    def __init__(self, ty, val):
        self.ty, self.val = ty, val


class Bi(Term):
    __slots__ = ("name",)

    def __init__(self, name):
        self.name = name


class Force(Term):
    __slots__ = ("t",)

    def __init__(self, t):
        self.t = t


class Delay(Term):
    __slots__ = ("t",)

    def __init__(self, t):
        self.t = t


class Constr(Term):
    __slots__ = ("tag", "fields")

    def __init__(self, tag, fields):
        self.tag, self.fields = tag, list(fields)


class Case(Term):
    __slots__ = ("scrut", "branches")

    def __init__(self, scrut, branches):
        self.scrut, self.branches = scrut, list(branches)


class Err(Term):
    __slots__ = ()


# ---------------------------------------------------------------- constants

def I(n):
    return Con("integer", int(n))


def B(b):
    if isinstance(b, str):
        b = bytes.fromhex(b)
    return Con("bytestring", bytes(b))


NIL_INT = Con("list-integer", [])
TRUE = Con("bool", True)
FALSE = Con("bool", False)
UNIT = Con("unit", None)


def term(x):
    """Python ints and bytes are accepted where a term is expected."""
    if isinstance(x, Term):
        return x
    if isinstance(x, bool):
        return TRUE if x else FALSE
    if isinstance(x, int):
        return I(x)
    if isinstance(x, (bytes, bytearray)):
        return B(x)
    raise TypeError(f"not a term: {x!r}")


# ---------------------------------------------------------------- building

def ap(f, *xs):
    t = term(f)
    for x in xs:
        t = App(t, term(x))
    return t


def lam(names, body):
    if isinstance(names, str):
        names = [names]
    t = body
    for n in reversed(names):
        t = Lam(n, t)
    return t


def let(value, fn, prefix="v"):
    """Bind `value` to a fresh name; `fn` gets the variable and returns the body. 2 nodes."""
    n = fresh(prefix)
    return App(Lam(n, fn(Var(n))), term(value))


def lets(values, fn, prefix="v", names=None):
    """Bind several independent values at once: k + 2 nodes through constr/case (k >= 3),
    otherwise nested lets (2 nodes each). `names` fixes the variable names (the caller then
    makes sure they are unique where they are used)."""
    values = [term(v) for v in values]
    names = list(names) if names else [fresh(prefix) for _ in values]
    body = fn(*[Var(n) for n in names])
    if len(values) < 3:
        t = body
        for n, v in reversed(list(zip(names, values))):
            t = App(Lam(n, t), v)
        return t
    return Case(Constr(0, values), [lam(names, body)])


def bi(name, *xs):
    return ap(Bi(name), *xs)


def call(f, *xs):
    """f applied to xs, for code that runs many times. With three or more arguments the
    arguments are handed over through constr/case: `(case (constr 0 a b c) f)` is f a b c for
    one step less per argument beyond the second (k + 3 steps instead of 2k + 1), at the price
    of about a byte of script. (The landed entry lodl-try1-20261211 calls builtins and
    recursive functions this way.)"""
    xs = [term(x) for x in xs]
    if len(xs) < 3:
        return ap(f, *xs)
    return Case(Constr(0, xs), [term(f)])


def bih(name, *xs):
    """A builtin applied in hot code (see `call`)."""
    return call(Bi(name), *xs)


def force(t):
    return Force(t)


def delay(t):
    return Delay(t)


def if_(cond, then, other):
    """Strict in the condition, lazy in the branches: case on a bool (False branch first)."""
    return Case(cond, [other, then])



# ---------------------------------------------------------------- analysis used by Pre.wrap

def _occurrences(t, names):
    """name -> [count, all occurrences strict]. An occurrence is strict when it is evaluated
    exactly once whenever `t` is: not under a function value, a delay or a case branch. The body
    of an immediately applied lambda (a let) and of a case over a constr (a multi-let) is strict."""
    out = {}
    stack = [(t, True)]
    while stack:
        x, strict = stack.pop()
        if isinstance(x, Var):
            if x.name in names:
                e = out.setdefault(x.name, [0, True])
                e[0] += 1
                e[1] = e[1] and strict
        elif isinstance(x, Lam):
            stack.append((x.body, False))
        elif isinstance(x, App):
            f = x.f
            if isinstance(f, Lam):                       # let
                stack.append((f.body, strict))
            else:
                stack.append((f, strict))
            stack.append((x.x, strict))
        elif isinstance(x, Force):
            stack.append((x.t, strict))
        elif isinstance(x, Delay):
            stack.append((x.t, False))
        elif isinstance(x, Constr):
            for f in x.fields:
                stack.append((f, strict))
        elif isinstance(x, Case):
            stack.append((x.scrut, strict))
            multi_let = isinstance(x.scrut, Constr) and len(x.branches) == 1
            for b_ in x.branches:
                if multi_let:
                    while isinstance(b_, Lam):
                        b_ = b_.body
                    stack.append((b_, strict))
                else:
                    stack.append((b_, False))
    return out


def _subst(t, mapping):
    """Replace variables by terms (only names in `mapping`, which are never rebound)."""
    if isinstance(t, Var):
        return mapping.get(t.name, t)
    if isinstance(t, Lam):
        b_ = _subst(t.body, mapping)
        return t if b_ is t.body else Lam(t.name, b_)
    if isinstance(t, App):
        f, x = _subst(t.f, mapping), _subst(t.x, mapping)
        return t if (f is t.f and x is t.x) else App(f, x)
    if isinstance(t, Force):
        u_ = _subst(t.t, mapping)
        return t if u_ is t.t else Force(u_)
    if isinstance(t, Delay):
        u_ = _subst(t.t, mapping)
        return t if u_ is t.t else Delay(u_)
    if isinstance(t, Constr):
        fs = [_subst(f, mapping) for f in t.fields]
        return t if all(a is b_ for a, b_ in zip(fs, t.fields)) else Constr(t.tag, fs)
    if isinstance(t, Case):
        sc = _subst(t.scrut, mapping)
        bs = [_subst(b_, mapping) for b_ in t.branches]
        return t if (sc is t.scrut and all(a is b_ for a, b_ in zip(bs, t.branches))) else Case(sc, bs)
    return t


# ---------------------------------------------------------------- prelude (hoisted values)

class Pre:
    """Closed terms evaluated once, before the program's arguments are applied.

    `Pre.hoist(name, thunk)` returns a variable; the definition is built on first use and
    may itself use earlier hoisted values. `Pre.wrap(body)` puts the used ones around the body.
    """

    def __init__(self):
        self.defs = {}      # name -> term, in creation order (dependencies first)
        self.building = []

    def hoist(self, name, thunk):
        if name not in self.defs:
            t = term(thunk() if callable(thunk) else thunk)
            self.defs[name] = t
        return Var(name)

    def wrap(self, body):
        """Put the definitions that `body` needs around it. Each definition is bound in the
        innermost place that still covers all its users (its immediate dominator in the use
        graph): a constant used by one function only becomes a private binding of that
        function's definition. That keeps variable references short (a de Bruijn index below
        128 is one byte) and drops definitions nothing uses. Sibling definitions that do not
        depend on each other are bound together through constr/case (k + 2 steps for k values)."""
        defs = self.defs
        names = set(defs)
        ROOT = "<root>"
        terms = dict(defs)
        terms[ROOT] = body

        def uses_of(t):
            seen, out, stack = set(), [], [t]
            while stack:
                x = stack.pop()
                if isinstance(x, Var):
                    if x.name in names and x.name not in seen:
                        seen.add(x.name); out.append(x.name)
                elif isinstance(x, Lam):
                    assert x.name not in names, f"local variable shadows a definition: {x.name}"
                    stack.append(x.body)
                elif isinstance(x, App):
                    stack += [x.x, x.f]
                elif isinstance(x, (Force, Delay)):
                    stack.append(x.t)
                elif isinstance(x, Constr):
                    stack += reversed(x.fields)
                elif isinstance(x, Case):
                    stack += list(reversed(x.branches)) + [x.scrut]
            return out

        uses = {}
        order, state = [], {}
        stack = [(ROOT, iter(()))]
        uses[ROOT] = uses_of(terms[ROOT])
        stack = [(ROOT, iter(uses[ROOT]))]
        state[ROOT] = 1
        while stack:                                   # depth-first, post-order
            node, it = stack[-1]
            nxt = next(it, None)
            if nxt is None:
                order.append(node); stack.pop()
            elif nxt not in state:
                state[nxt] = 1
                uses[nxt] = uses_of(terms[nxt])
                stack.append((nxt, iter(uses[nxt])))
        rpo = list(reversed(order))                    # users before what they use
        num = {n: i for i, n in enumerate(rpo)}
        users = {n: [] for n in rpo}
        for n in rpo:
            for d in uses[n]:
                users[d].append(n)
        idom = {ROOT: ROOT}
        def meet(a, b):
            while a != b:
                while num[a] > num[b]:
                    a = idom[a]
                while num[b] > num[a]:
                    b = idom[b]
            return a
        for n in rpo[1:]:
            ps = users[n]
            d = ps[0]
            for q in ps[1:]:
                d = meet(d, q)
            idom[n] = d
        kids = {n: [] for n in rpo}
        for n in rpo[1:]:
            kids[idom[n]].append(n)

        # a definition used exactly once, in a place evaluated once, needs no binding
        occ = {n: _occurrences(terms[n], names) for n in rpo}
        total = {}
        for n in rpo:
            for d, (cnt, strict) in occ[n].items():
                e = total.setdefault(d, [0, True])
                e[0] += cnt
                e[1] = e[1] and strict
        inline = {d for d, (cnt, strict) in total.items() if cnt == 1 and strict and d in idom}

        # how often each definition is referred to inside a node: in its own term, and in
        # all of it including the definitions nested under it
        own_refs = {n: {d: c for d, (c, _) in occ[n].items()} for n in rpo}
        all_refs = {}
        def refs_in(n, own=False):
            if own:
                return own_refs[n]
            if n not in all_refs:
                acc = dict(own_refs[n])
                for c in kids[n]:
                    for d, v in refs_in(c).items():
                        acc[d] = acc.get(d, 0) + v
                all_refs[n] = acc
            return all_refs[n]

        built = {}
        def build(node):
            t = terms[node]
            ch = kids[node]
            if not ch:
                return t
            sub = {c: build(c) for c in ch if c in inline and c in occ[node]}
            if sub:
                t = _subst(t, sub)
            ch = [c for c in ch if c not in sub]
            if not ch:
                return t
            chset = set(ch)
            first = {c: i for i, c in enumerate(order)}          # post-order index: dependencies come earlier
            # everything a child needs among its siblings (through any chain of nested definitions)
            need = {}
            def needs(c):
                if c not in need:
                    acc, stack2, seen2 = set(), list(uses[c]), set()
                    while stack2:
                        u_ = stack2.pop()
                        if u_ in seen2:
                            continue
                        seen2.add(u_)
                        if u_ in chset:
                            acc.add(u_)
                        else:
                            stack2 += uses[u_]
                    need[c] = acc
                return need[c]
            # Order the children as late as their users allow, the most used last: a reference
            # to a binding 128 or more binders away takes two bytes, one that is close takes
            # one. Built from the end: among the children whose users are all placed already,
            # take the one that the placed ones (and this node's own term) refer to most.
            users_sib = {c: set() for c in ch}
            for c in ch:
                for d in needs(c):
                    users_sib[d].add(c)
            weight = {c: refs_in(node, own=True).get(c, 0) for c in ch}
            left, back = set(ch), []
            while left:
                ready = [c for c in left if not (users_sib[c] & left)]
                pick = max(ready, key=lambda c: (weight[c], first[c]))
                back.append(pick)
                left.discard(pick)
                for d, n_ in refs_in(pick).items():
                    if d in weight:
                        weight[d] += n_
            ordered = back[::-1]
            groups, cur = [], []
            for c in ordered:
                if any(d in cur for d in needs(c)):
                    groups.append(cur); cur = []
                cur.append(c)
            if cur:
                groups.append(cur)
            for g in reversed(groups):
                vals = [build(c) for c in g]
                if len(g) >= 3:
                    t = Case(Constr(0, vals), [lam(g, t)])
                else:
                    for c, v in reversed(list(zip(g, vals))):
                        t = App(Lam(c, t), v)
            return t

        import sys as _sys
        _sys.setrecursionlimit(max(_sys.getrecursionlimit(), 100000))
        return build(ROOT)

    def wrap_flat(self, body):
        """The plain form: every definition around the body, in creation order."""
        t = body
        for name, d in reversed(list(self.defs.items())):
            t = App(Lam(name, t), d)
        return t


# ---------------------------------------------------------------- printing

def _show_con(c):
    if c.ty == "integer":
        return f"(con integer {c.val})"
    if c.ty == "bytestring":
        return f"(con bytestring #{c.val.hex()})"
    if c.ty == "bool":
        return f"(con bool {'True' if c.val else 'False'})"
    if c.ty == "unit":
        return "(con unit ())"
    if c.ty == "list-integer":
        return f"(con (list integer) [{', '.join(str(int(v)) for v in c.val)}])"
    raise ValueError(c.ty)


def show(t, out=None):
    """Text of a term. Iterative, so very deep terms are fine."""
    out = [] if out is None else out
    stack = [t]
    while stack:
        x = stack.pop()
        if isinstance(x, str):
            out.append(x)
        elif isinstance(x, Var):
            out.append(x.name)
        elif isinstance(x, Lam):
            out.append(f"(lam {x.name} ")
            stack.append(")")
            stack.append(x.body)
        elif isinstance(x, App):
            out.append("[")
            stack.append("]")
            stack.append(x.x)
            stack.append(" ")
            stack.append(x.f)
        elif isinstance(x, Con):
            out.append(_show_con(x))
        elif isinstance(x, Bi):
            out.append(f"(builtin {x.name})")
        elif isinstance(x, Force):
            out.append("(force ")
            stack.append(")")
            stack.append(x.t)
        elif isinstance(x, Delay):
            out.append("(delay ")
            stack.append(")")
            stack.append(x.t)
        elif isinstance(x, Constr):
            out.append(f"(constr {x.tag}")
            stack.append(")")
            for f in reversed(x.fields):
                stack.append(f)
                stack.append(" ")
        elif isinstance(x, Case):
            out.append("(case ")
            stack.append(")")
            for b in reversed(x.branches):
                stack.append(b)
                stack.append(" ")
            stack.append(x.scrut)
        elif isinstance(x, Err):
            out.append("(error)")
        else:
            raise TypeError(type(x))
    return "".join(out)


def program(t):
    return f"(program 1.1.0 {show(t)})\n"


def count_nodes(t):
    """Static size of a term in nodes (a guide to script bytes, not to run-time steps)."""
    n, stack = 0, [t]
    while stack:
        x = stack.pop()
        n += 1
        if isinstance(x, Lam):
            stack.append(x.body)
        elif isinstance(x, App):
            stack += [x.f, x.x]
        elif isinstance(x, (Force, Delay)):
            stack.append(x.t)
        elif isinstance(x, Constr):
            stack += x.fields
        elif isinstance(x, Case):
            stack += [x.scrut] + x.branches
    return n
