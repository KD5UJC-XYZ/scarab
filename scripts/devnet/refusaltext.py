# SPDX-License-Identifier: Apache-2.0
"""The refusal `cardano-cli transaction submit` prints, read as the ledger's list of predicate failures. Pure."""
import re


def _spans(text, start=0):
    """Yield (index, character, depth) of `text` outside Haskell string literals, with the bracket depth
    before the character; brackets are (), [] and {}."""
    depth, quoted, escaped = 0, False, False
    for i in range(start, len(text)):
        c = text[i]
        if quoted:
            if escaped:
                escaped = False
            elif c == "\\":
                escaped = True
            elif c == '"':
                quoted = False
            continue
        if c == '"':
            quoted = True
            continue
        if c in ")]}":
            depth -= 1
        yield i, c, depth
        if c in "([{":
            depth += 1


def split_top(text, separator):
    """`text` split at every `separator` outside brackets and strings."""
    parts, last = [], 0
    for i, _, depth in _spans(text):
        if depth == 0 and i >= last and text.startswith(separator, i):
            parts.append(text[last:i])
            last = i + len(separator)
    return parts + [text[last:]]


def _non_empty(text, constructor):
    """The items of the first `<constructor> (f :| [g,h])` in `text`, as their Haskell texts in order, or None."""
    at = text.find(f"{constructor} (")
    if at < 0:
        return None
    start = at + len(f"{constructor} (")
    # the parenthesis that closes the one after the constructor takes the depth below zero
    end = next((i for i, c, depth in _spans(text, start) if c == ")" and depth < 0), None)
    if end is None:
        return None
    parts = split_top(text[start:end], " :| ")
    if len(parts) != 2 or not parts[1].startswith("[") or not parts[1].endswith("]"):
        return None
    rest = parts[1][1:-1]
    return [parts[0].strip()] + ([p.strip() for p in split_top(rest, ",")] if rest.strip() else [])


def failure_list(text):
    """The predicate failures of the `ApplyTxError (f :| [g,h])` that `cardano-cli transaction submit` prints
    (the `Show` of the ledger's `NonEmpty` failure list), as their Haskell texts in order. Pure. None when the
    text holds no complete such list."""
    return _non_empty(text, "ApplyTxError")


def collect_errors(failure):
    """The errors of a `CollectErrors (e :| [f,g])` predicate failure, what kept the ledger from running the
    transaction's scripts; none for another failure, and None for a list that is not complete."""
    return _non_empty(failure, "CollectErrors") if names_constructor(failure, "CollectErrors") else []


# Constructors the cases name as cardano-node 11.1.3 does (cardano-ledger f649f975) and 11.2.4 prints under another
# name (29a7d656, `Conway/Rules/Deleg.hs:108`, for `:107` at f649f975): the same failure at the same tag.
RENAMED = {"StakeKeyRegisteredDELEG": "DelegAccountAlreadyRegistered"}


def names_constructor(text, name):
    """`name`, or what a later release renamed it to (`RENAMED`), occurs in `text` as a whole Haskell identifier (not
    as part of a longer constructor)."""
    names = "|".join(re.escape(n) for n in (name, RENAMED.get(name)) if n is not None)
    return re.search(rf"(?<![A-Za-z0-9_'])(?:{names})(?![A-Za-z0-9_'])", text) is not None
