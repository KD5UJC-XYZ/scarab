#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""The top-level definitions of a Haskell module: each with its key, its lines and a digest of its code.

`reference_inventory.py` reads the reference's sources with this; the correspondence map can read an upstream
counterpart's digest with it too. The reading is lexical, so it needs no build: comments are removed (line comments
`--`, which an operator such as `-->` is not, and nested block comments `{- -}`), string and character literals are
kept whole (a `--` or a bracket inside one is text), and a `{-# ... #-}` pragma is code.

A **declaration** starts on a line whose code begins at column 0, and holds every line after it while a bracket it
opened is open, or while lines are blank or indented. A C preprocessor line belongs to the
declaration it sits inside; between declarations, `#else`, `#elif` and `#endif` belong to the one before, the others
(`#if`, `#define`, ...) to the next one. A **unit** is what a reviewer decides on, one or more
declarations under one key:

  * `module` - the pragmas at the head of the file, the module header with its export list, and the imports (with
    the C preprocessor lines around them);
  * `value NAME` - a type signature and the equations of NAME (a signature for several names belongs to each), with
    the `INLINE`, `SPECIALISE` and like pragmas, fixity declarations and `foreign import`s that name it;
  * `type NAME` - a `data`, `newtype`, `type` synonym, `type family`, `data family`, `class` or standalone kind
    signature of NAME, with its `type role` and fixity;
  * `instance HEAD` - an `instance` (or `deriving instance`, `type instance`, `data instance`) block, keyed by its
    head without its context, white space collapsed: `instance HasHeader (ShelleyBlock proto era)`;
  * `pattern NAME` - a pattern synonym's signature and definition;
  * `fixity OPS`, `pragma TEXT`, `default`, `splice TEXT` - what names nothing in the module: a fixity declaration
    of a name defined elsewhere, a `RULES`/`ANN`/`COMPLETE` pragma, a `default` declaration, a Template Haskell
    declaration splice (keyed by its collapsed text).

Its **digest** is of its code, line by line: comments and blank lines removed, each line's indentation kept (layout is
Haskell syntax: dedenting a statement out of a block changes what runs), and every other run of white space outside a
literal collapsed to one space. A comment edit or a change of spacing inside a line leaves it as it was; a change to
its code, its line breaks or its indentation changes it. Two declarations under one key (a CPP `#if`/`#else` pair) are one unit.

`test_cases` gives the test cases a test module registers (tasty's `testCase`, `testProperty`, ... and hspec's `it`,
`prop`, ..., qualified or not), each keyed by its name, with a digest of its registration (layout kept) and of every
top-level value of the module it reaches by name or operator; whether a registration could not be resolved (any
registering function not followed by a literal name, `it s test` or `(if c then it else skip) "name"` among them);
and the digest of the module's code without the registrations, so that a change no case accounts for shows.

A non-blank line that no declaration holds (code indented before the first declaration) is reported as **unread**,
so that a construct this reader does not know fails instead of passing unseen.

Pure standard library.
"""
from __future__ import annotations

from dataclasses import dataclass
import hashlib
import re

DIGEST_LENGTH = 16
SYMBOL = frozenset('!#$%&*+./<=>?@\\^|-~:')
IDENT = re.compile(r"[A-Za-z_][\w']*")
TOKEN = re.compile(r"""
    (?P<string>"x*")
  | (?P<char>'x+')
  | (?P<pragma>\{-\#.*?\#-\})
  | (?P<qname>(?:[A-Z][\w']*\.)+(?:[A-Za-z_][\w']*|[!#$%&*+./<=>?@\\^|\-~:]+))
  | (?P<name>[A-Za-z_][\w']*)
  | (?P<tick>'+)
  | (?P<backtick>`[^`]*`)
  | (?P<op>[!#$%&*+./<=>?@\\^|\-~:]+)
  | (?P<number>\d[\w.]*)
  | (?P<bracket>[()\[\]{}])
  | (?P<comma>,)
  | (?P<semi>;)
  | (?P<other>\S)
""", re.VERBOSE | re.DOTALL)
RESERVED_OPS = frozenset(('=', '|', '::', '=>', '->', '<-', '@', '~', '\\', '..', '!'))
NAMED_PRAGMAS = frozenset(('INLINE', 'NOINLINE', 'INLINABLE', 'INLINEABLE', 'SPECIALIZE', 'SPECIALISE', 'OPAQUE',
                           'SCC', 'DEPRECATED', 'WARNING', 'MINIMAL'))
MODULE_PRAGMAS = frozenset(('LANGUAGE', 'OPTIONS_GHC', 'OPTIONS_HADDOCK', 'OPTIONS', 'OPTIONS_CABAL'))
TYPE_KEYWORDS = frozenset(('data', 'newtype', 'type', 'class'))
WHERE = re.compile(r'where\b')
CPP_CLOSE = re.compile(r'#\s*(?:else|elif|endif)\b')
UNNAMED = '<unnamed>'


@dataclass(frozen=True)
class Unit:
    """`key` is `namespace name` (`value leiosQuorumPossible`, `instance Eq (Foo a)`); `kind` what declared it
    (`value`, `data`, `newtype`, `type`, `family`, `class`, `instance`, `pattern`, ...); `lines` its declarations as
    1-based inclusive (first, last) pairs."""
    key: str
    kind: str
    lines: tuple[tuple[int, int], ...]
    digest: str
    code: str

    @property
    def line(self) -> int:
        return self.lines[0][0]


@dataclass(frozen=True)
class Read:
    """The units of a module in the order they start, and the 1-based lines that no declaration holds."""
    units: tuple[Unit, ...]
    unread: tuple[int, ...]


@dataclass(frozen=True)
class Lexed:
    """`code` is the source with comments blanked (line breaks kept); `skeleton` is `code` with the inside of every
    literal replaced by `x`, so that brackets and keywords in it are not seen; `literal` marks literal characters."""
    code: str
    skeleton: str
    literal: bytes


def lex(source: str) -> Lexed:
    """Blank the comments of `source` and mark its literals. Every offset and line break is kept."""
    n = len(source)
    code = list(source)
    skeleton = list(source)
    literal = bytearray(n)
    quasi = re.search(r'\{-#\s*LANGUAGE[^#]*\bQuasiQuotes\b', source) is not None

    def blank(start: int, end: int) -> None:
        for k in range(start, end):
            if source[k] != '\n':
                code[k] = ' '
                skeleton[k] = ' '

    def mark(start: int, end: int) -> None:
        for k in range(start, end):
            literal[k] = 1
            if start < k < end - 1 and source[k] != '\n':
                skeleton[k] = 'x'

    i = 0
    while i < n:
        c = source[i]
        if c == '{' and source.startswith('{-#', i):
            end = source.find('#-}', i + 3)
            i = n if end < 0 else end + 3
        elif c == '{' and source.startswith('{-', i):
            depth, j = 1, i + 2
            while j < n and depth:
                if source.startswith('{-', j):
                    depth, j = depth + 1, j + 2
                elif source.startswith('-}', j):
                    depth, j = depth - 1, j + 2
                else:
                    j += 1
            blank(i, j)
            i = j
        elif c == '-' and source.startswith('--', i) and (i == 0 or source[i - 1] not in SYMBOL):
            j = i
            while j < n and source[j] == '-':
                j += 1
            if j < n and source[j] in SYMBOL:
                i = j
                continue
            end = source.find('\n', j)
            end = n if end < 0 else end
            blank(i, end)
            i = end
        elif c == '"':
            j = i + 1
            while j < n and source[j] != '"':
                if source[j] == '\\' and j + 1 < n:
                    if source[j + 1].isspace():
                        k = j + 1
                        while k < n and source[k].isspace():
                            k += 1
                        j = k + 1 if k < n and source[k] == '\\' else k
                        continue
                    j += 2
                    continue
                if source[j] == '\n':
                    break
                j += 1
            end = j + 1 if j < n and source[j] == '"' else j
            mark(i, end)
            i = end
        elif c == "'":
            if i > 0 and (source[i - 1].isalnum() or source[i - 1] in "_'"):
                i += 1
            elif i + 1 < n and source[i + 1] == '\\':
                end = source.find("'", i + 3)
                newline = source.find('\n', i)
                if end < 0 or (0 <= newline < end):
                    i += 1
                else:
                    mark(i, end + 1)
                    i = end + 1
            elif i + 2 < n and source[i + 2] == "'" and source[i + 1] not in '\n\'':
                mark(i, i + 3)
                i += 3
            else:
                i += 1
        elif quasi and c == '[' and (match := re.match(r"\[[A-Za-z_][\w'.]*\|", source[i:i + 80])) is not None:
            end = source.find('|]', i + match.end())
            end = n if end < 0 else end + 2
            mark(i, end)
            i = end
        else:
            i += 1
    return Lexed(''.join(code), ''.join(skeleton), bytes(literal))


def normalized(lexed: Lexed, start: int, end: int) -> str:
    """The code between two offsets, one line per line of code: its indentation kept (layout is syntax), every other
    run of white space outside a literal collapsed to one space, and blank or comment-only lines dropped. A line that
    starts inside a literal is kept as written."""
    out: list[str] = []
    k = start
    while k < end:
        newline = lexed.code.find('\n', k, end)
        stop = end if newline < 0 else newline
        line = lexed.code[k:stop]
        inside = lexed.literal[k] and k > 0 and lexed.literal[k - 1]
        if inside:
            out.append(line)
        elif line.strip():
            indent = len(line) - len(line.lstrip())
            parts: list[str] = []
            space = False
            for offset in range(k + indent, stop):
                c = lexed.code[offset]
                if not lexed.literal[offset] and c.isspace():
                    space = True
                    continue
                if space and parts:
                    parts.append(' ')
                space = False
                parts.append(c)
            out.append(' ' * indent + ''.join(parts))
        k = stop + 1
    return '\n'.join(out)


def digest(text: str) -> str:
    return hashlib.sha256(text.encode('utf-8')).hexdigest()[:DIGEST_LENGTH]


def tokens(skeleton: str, code: str | None = None) -> list[tuple[str, str]]:
    """The tokens of `skeleton`; a literal's text is taken from `code` (the same offsets), so that a key holds it."""
    return [(m.lastgroup or 'other',
             code[m.start():m.end()] if code is not None and m.lastgroup in ('string', 'char') else m.group())
            for m in TOKEN.finditer(skeleton)]


def depth_change(text: str) -> int:
    return sum({'(': 1, '[': 1, '{': 1, ')': -1, ']': -1, '}': -1}.get(c, 0) for c in text)


@dataclass
class Declaration:
    first: int
    last: int
    start: int
    end: int
    head: str


def declarations(source: str, lexed: Lexed) -> tuple[list[Declaration], list[int]]:
    """Split a module into declarations (0-based line spans and offsets) and the 1-based unread lines."""
    lines = lexed.skeleton.split('\n')
    offsets = [0]
    for line in lines:
        offsets.append(offsets[-1] + len(line) + 1)
    found: list[Declaration] = []
    unread: list[int] = []
    pending_cpp: list[int] = []
    depth = 0
    current: Declaration | None = None

    def close() -> None:
        nonlocal current
        if current is not None:
            found.append(current)
        current = None

    for index, line in enumerate(lines):
        stripped = line.strip()
        if not stripped:
            continue
        cpp = line.startswith('#') and depth == 0
        if cpp:
            if CPP_CLOSE.match(line) and current is not None and not pending_cpp:
                current.last = index
                current.end = offsets[index + 1] - 1
            else:
                pending_cpp.append(index)
            continue
        inside = lexed.literal[offsets[index]] and offsets[index] > 0 and lexed.literal[offsets[index] - 1]
        starts = depth == 0 and not line[0].isspace() and not inside and not WHERE.match(line)
        if starts:
            close()
            first = pending_cpp[0] if pending_cpp else index
            current = Declaration(first, index, offsets[first], offsets[index + 1] - 1, stripped)
        elif current is None:
            unread.extend(k + 1 for k in pending_cpp)
            unread.append(index + 1)
            pending_cpp = []
            depth = max(0, depth + depth_change(line))
            continue
        else:
            current.last = index
            current.end = offsets[index + 1] - 1
        pending_cpp = []
        depth = max(0, depth + depth_change(line))
    if pending_cpp:
        if current is not None:
            current.last = pending_cpp[-1]
            current.end = offsets[pending_cpp[-1] + 1] - 1
        else:
            unread.extend(k + 1 for k in pending_cpp)
    close()
    for declaration in found:
        declaration.end = min(declaration.end, len(source))
    return found, unread


def strip_context(toks: list[tuple[str, str]]) -> list[tuple[str, str]]:
    """The tokens after a context (`(Eq a, Show a) =>` or `Eq a =>`), when there is one outside brackets."""
    depth = 0
    for i, (kind, text) in enumerate(toks):
        if kind == 'bracket':
            depth += 1 if text in '([{' else -1
        elif depth == 0 and kind == 'op' and text == '=>':
            return toks[i + 1:]
        elif depth == 0 and ((kind == 'op' and text in ('=', '::')) or (kind == 'name' and text == 'where')):
            break
    return toks


def until_body(toks: list[tuple[str, str]]) -> list[tuple[str, str]]:
    """The tokens before `where`, `=` or `::` outside brackets (an instance head, a type's name and parameters)."""
    depth = 0
    for i, (kind, text) in enumerate(toks):
        if kind == 'bracket':
            depth += 1 if text in '([{' else -1
        elif depth == 0 and ((kind == 'name' and text == 'where') or (kind == 'op' and text in ('=', '::', '|'))):
            return toks[:i]
    return toks


def join(toks: list[tuple[str, str]]) -> str:
    out = ''
    for kind, text in toks:
        if out and not (out.endswith(('(', '[')) or text in (')', ']', ',') or kind == 'pragma'):
            out += ' '
        out += text
    return out.replace(' ,', ',').strip()


def operator_name(toks: list[tuple[str, str]], i: int) -> str | None:
    """`(op)` at `i` as the operator's name."""
    if (i + 2 < len(toks) and toks[i] == ('bracket', '(') and toks[i + 1][0] == 'op'
            and toks[i + 2] == ('bracket', ')')):
        return toks[i + 1][1]
    return None


def type_name(toks: list[tuple[str, str]]) -> str:
    """The name a type-level declaration defines, from the tokens after its keywords."""
    toks = strip_context(toks)
    head = until_body(toks)
    if not head:
        return UNNAMED
    named = operator_name(head, 0)
    if named is not None:
        return named
    depth = 0
    for kind, text in head[1:]:
        if kind == 'bracket':
            depth += 1 if text in '([{' else -1
        elif depth == 0 and kind == 'backtick':
            return text.strip('`')
        elif depth == 0 and kind == 'op' and text not in RESERVED_OPS:
            return text
    if head[0][0] == 'bracket':
        return join(head)
    return head[0][1]


def binding_names(toks: list[tuple[str, str]]) -> tuple[str, list[str]]:
    """('signature', names) for `a, b :: T` or ('equation', [name]) for an equation or pattern binding."""
    depth = 0
    stop = None
    for i, (kind, text) in enumerate(toks):
        if kind == 'bracket':
            depth += 1 if text in '([{' else -1
        elif depth == 0 and kind == 'op' and text in ('::', '=', '|'):
            stop = i
            break
    if stop is not None and toks[stop][1] == '::':
        names = []
        i = 0
        while i < stop:
            named = operator_name(toks, i)
            if named is not None:
                names.append(named)
                i += 3
                continue
            if toks[i][0] == 'name':
                names.append(toks[i][1])
            i += 1
        return 'signature', names or [UNNAMED]
    lhs = toks if stop is None else toks[:stop]
    depth = 0
    for i, (kind, text) in enumerate(lhs):
        if kind == 'bracket':
            depth += 1 if text in '([{' else -1
        elif depth == 0 and i > 0 and kind == 'backtick':
            return 'equation', [text.strip('`')]
        elif depth == 0 and i > 0 and kind == 'op' and text not in RESERVED_OPS:
            return 'equation', [text]
    if not lhs:
        return 'equation', [UNNAMED]
    named = operator_name(lhs, 0)
    if named is not None:
        return 'equation', [named]
    if lhs[0] == ('bracket', '('):
        depth = 0
        for kind, text in lhs:
            if kind == 'bracket':
                depth += 1 if text in '([{' else -1
                if depth == 0:
                    break
            elif depth == 1 and kind == 'backtick':
                return 'equation', [text.strip('`')]
            elif depth == 1 and kind == 'op' and text not in RESERVED_OPS:
                return 'equation', [text]
    if lhs[0][0] == 'name':
        return 'equation', [lhs[0][1]]
    names = [text for kind, text in until_body(lhs) if kind == 'name']
    return 'equation', [','.join(names) or UNNAMED]


@dataclass
class Building:
    key: str
    kind: str
    spans: list[tuple[int, int, int, int]]


def classify(head_tokens: list[tuple[str, str]], text: str) -> list[tuple[str, str]]:
    """The (key, kind) pairs a declaration belongs to, from its tokens; empty for an import."""
    toks = head_tokens
    if not toks:
        return [('splice ' + text, 'splice')]
    kind, word = toks[0]
    rest = toks[1:]
    if kind == 'pragma':
        body = word[3:-3].split()
        name = body[0].upper() if body else ''
        if name in MODULE_PRAGMAS:
            return [('module', 'module')]
        if name in NAMED_PRAGMAS and len(body) > 1:
            target = body[1]
            if target.startswith('[') and len(body) > 2:
                target = body[2]
            target = target.strip('()')
            return [('@pragma ' + target, 'pragma')]
        return [('pragma ' + ' '.join(word.split()), 'pragma')]
    if kind != 'name':
        if kind == 'bracket' and operator_name(toks, 0) is not None:
            role, names = binding_names(toks)
            return [('value ' + n, 'value') for n in names]
        if kind == 'op' and word.startswith('$'):
            return [('splice ' + text, 'splice')]
        role, names = binding_names(toks)
        return [('value ' + n, 'value') for n in names]
    if word == 'module':
        return [('module', 'module')]
    if word == 'import':
        return [('module', 'module')]
    if word in ('infixl', 'infixr', 'infix'):
        ops = []
        for k, t in rest:
            if k == 'number':
                continue
            if k in ('op', 'backtick'):
                ops.append(t.strip('`'))
        return [('@fixity ' + op, 'fixity') for op in ops]
    if word == 'default':
        return [('default', 'default')]
    if word == 'foreign':
        conventions = ('import', 'export', 'ccall', 'capi', 'prim', 'javascript', 'stdcall', 'unsafe', 'safe',
                       'interruptible')
        after = list(rest)
        while after and (after[0][0] == 'string' or after[0][1] in conventions):
            after = after[1:]
        role, bound = binding_names(after)
        if rest and rest[0][1] == 'export':
            return [('foreign export ' + bound[0], 'foreign')]
        return [('value ' + n, 'foreign') for n in bound]
    if word == 'pattern':
        role, names = binding_names(rest)
        return [('pattern ' + n, 'pattern') for n in names]
    if word == 'deriving':
        after = rest
        while after and not (after[0] == ('name', 'instance')):
            after = after[1:]
        head = until_body(strip_context(after[1:]))
        return [('instance ' + join([t for t in head if t[0] != 'pragma']), 'deriving')]
    if word == 'instance':
        head = until_body(strip_context([t for t in rest if t[0] != 'pragma']))
        return [('instance ' + join(head), 'instance')]
    if word in TYPE_KEYWORDS:
        if rest and rest[0] == ('name', 'family'):
            return [('type ' + type_name(rest[1:]), 'family')]
        if rest and rest[0] == ('name', 'instance'):
            head = until_body(rest[1:])
            return [('instance ' + word + ' ' + join(head), 'instance')]
        if word == 'type' and rest and rest[0] == ('name', 'role'):
            return [('@type ' + (rest[1][1] if len(rest) > 1 else UNNAMED), 'role')]
        if word == 'type' and rest and rest[0] == ('name', 'data'):
            return [('type ' + type_name(rest[1:]), 'data')]
        name = type_name(rest)
        if word == 'type':
            head = until_body(strip_context(rest))
            body = rest[len(head):]
            if body and body[0] == ('op', '::') and '=' not in [t for k, t in body if k == 'op']:
                return [('type ' + name, 'kind')]
        return [('type ' + name, word)]
    if word in ('where',):
        return [('splice ' + text, 'splice')]
    role, names = binding_names(toks)
    if role == 'equation' and len(toks) > 1 and toks[0][0] == 'name' and toks[0][1][0].islower():
        lhs_ops = [t for k, t in toks if k == 'op']
        if not any(op in ('=', '|') for op in lhs_ops):
            return [('splice ' + text, 'splice')]
    return [('value ' + n, 'value') for n in names]


def blank_cpp(text: str) -> str:
    """`text` with its C preprocessor lines blanked, every offset kept."""
    return '\n'.join(' ' * len(line) if line.startswith('#') else line for line in text.split('\n'))


def read(source: str) -> Read:
    lexed = lex(source)
    found, unread = declarations(source, lexed)
    building: dict[str, Building] = {}
    order: list[str] = []
    attached: list[tuple[str, str, tuple[int, int, int, int]]] = []
    for declaration in found:
        skeleton = blank_cpp(lexed.skeleton[declaration.start:declaration.end])
        toks = tokens(skeleton, lexed.code[declaration.start:declaration.end])
        pairs = classify(toks, normalized(lexed, declaration.start, declaration.end)[:120])
        span = (declaration.first, declaration.last, declaration.start, declaration.end)
        for key, kind in pairs:
            if key.startswith('@'):
                attached.append((key, kind, span))
                continue
            if key not in building:
                building[key] = Building(key, kind, [])
                order.append(key)
            elif kind != 'value' and building[key].kind in ('value', 'kind'):
                building[key].kind = kind
            building[key].spans.append(span)
    for key, kind, span in attached:
        target_name = key.split(' ', 1)[1]
        candidates = (['value ' + target_name, 'type ' + target_name, 'pattern ' + target_name]
                      if kind != 'role' else ['type ' + target_name])
        target = next((c for c in candidates if c in building), None)
        if target is None:
            target = {'fixity': 'fixity ', 'role': 'type ', 'pragma': 'pragma '}[kind] + target_name
            if target not in building:
                building[target] = Building(target, kind, [])
                order.append(target)
        building[target].spans.append(span)
    units = []
    for key in sorted(order, key=lambda k: min(s[0] for s in building[k].spans)):
        unit = building[key]
        spans = sorted(set(unit.spans))
        code = '\n'.join(normalized(lexed, start, end) for _, _, start, end in spans)
        units.append(Unit(key, unit.kind, tuple((first + 1, last + 1) for first, last, _, _ in spans),
                          digest(code), code))
    return Read(tuple(units), tuple(sorted(set(unread))))


CASE_FUNCTIONS = frozenset(('testCase', 'testCaseSteps', 'testCaseInfo', 'testProperty', 'testPropertyNamed',
                            'goldenVsString', 'goldenVsFile', 'goldenVsStringDiff', 'it', 'xit', 'specify', 'prop'))
GROUP_FUNCTIONS = frozenset(('testGroup', 'describe', 'xdescribe', 'context'))
CODE_TOKEN = re.compile(r"""
    (?P<string>"(?:[^"\\\n]|\\.)*")
  | (?P<char>'(?:[^'\\\n]|\\.)')
  | (?P<name>(?:[A-Z][\w']*\.)*[A-Za-z_][\w']*)
  | (?P<op>[!#$%&*+./<=>?@\\^|\-~:]+)
  | (?P<bracket>[()\[\]{}])
  | (?P<comma>,)
  | (?P<other>\S)
""", re.VERBOSE)


@dataclass(frozen=True)
class TestCase:
    """A test case a module registers: `test <name>` (with ` (n)` for the n-th of one name), the first line of the
    definition that registers it, and the digest of its registration with the code of every top-level value of the
    module it reaches, so that a change to the property or assertion it runs changes it."""
    key: str
    line: int
    digest: str


@dataclass(frozen=True)
class TestCases:
    """The test cases of a module; whether a registration could not be resolved (a registering function whose name
    is not followed by a literal: a name built at run time, the function passed on or chosen by a condition), and
    then only the module as a whole stands for its tests; and `rest`, the digest of the module's code without the
    cases' registrations, so that a change no case accounts for is seen as a change of the module."""
    cases: tuple[TestCase, ...]
    unresolved: bool
    rest: str


def code_tokens(code: str) -> list[tuple[str, str, int, bool, int, int]]:
    """(kind, text, indentation of its line, whether it starts its line, start, end) of each token of a unit's code,
    the offsets into `code`."""
    out = []
    offset = 0
    for line in code.split('\n'):
        indent = len(line) - len(line.lstrip())
        first = True
        for m in CODE_TOKEN.finditer(line):
            out.append((m.lastgroup or 'other', m.group(), indent, first, offset + m.start(), offset + m.end()))
            first = False
        offset += len(line) + 1
    return out


def test_cases(read: Read) -> TestCases:
    """The test cases the units of a module register, each with the code it reaches (by name or by operator)."""
    values = {u.key.split(' ', 1)[1]: u for u in read.units if u.key.startswith('value ')}
    cases: list[TestCase] = []
    seen: dict[str, int] = {}
    unresolved = False
    rest: list[str] = []
    for unit in read.units:
        if unit.key == 'module':
            rest.append(unit.code)
            continue
        toks = code_tokens(unit.code)
        cut: list[tuple[int, int]] = []
        for i, (kind, text, indent, *_) in enumerate(toks):
            function = text.rsplit('.', 1)[-1] if kind == 'name' else ''
            if function not in CASE_FUNCTIONS and function not in GROUP_FUNCTIONS:
                continue
            literal = i + 1 < len(toks) and toks[i + 1][0] == 'string'
            if not literal:
                unresolved = True
                continue
            if function in GROUP_FUNCTIONS:
                continue
            name = toks[i + 1][1][1:-1]
            depth, k = 0, i + 2
            while k < len(toks):
                t_kind, t_text, t_indent, t_first, *_ = toks[k]
                if t_kind == 'bracket' and t_text in '([{':
                    depth += 1
                elif t_kind == 'bracket':
                    if depth == 0:
                        break
                    depth -= 1
                elif depth == 0 and (t_kind == 'comma' or (t_first and t_indent <= indent)):
                    break
                k += 1
            first, last = toks[i][4], toks[k - 1][5]
            registration = unit.code[first:last]
            cut.append((first, last))
            reached: dict[str, Unit] = {}
            pending = [t[1] for t in toks[i:k] if t[0] in ('name', 'op')]
            while pending:
                word = pending.pop()
                target = values.get(word)
                if target is None or target.key == unit.key or word in reached:
                    continue
                reached[word] = target
                pending.extend(t[1] for t in code_tokens(target.code) if t[0] in ('name', 'op'))
            seen[name] = seen.get(name, 0) + 1
            key = f'test {name}' if seen[name] == 1 else f'test {name} ({seen[name]})'
            body = '\n'.join([registration] + [reached[w].code for w in sorted(reached)])
            cases.append(TestCase(key, unit.line, digest(body)))
        kept, at = [], 0
        for first, last in cut:
            kept.append(unit.code[at:first])
            at = last
        kept.append(unit.code[at:])
        rest.append(unit.key + '\n' + ''.join(kept))
    return TestCases(tuple(cases), unresolved, digest('\n'.join(rest)))


def main(argv: list[str]) -> int:
    """`haskell_definitions.py FILE...`: print each unit's first line, digest and key, and the unread lines."""
    status = 0
    for path in argv:
        with open(path, encoding='utf-8') as handle:
            result = read(handle.read())
        for unit in result.units:
            print(f'{path}:{unit.line}\t{unit.digest}\t{unit.kind}\t{unit.key}')
        for line in result.unread:
            print(f'{path}:{line}\tunread', flush=True)
            status = 1
    return status


if __name__ == '__main__':
    import sys
    raise SystemExit(main(sys.argv[1:]))
