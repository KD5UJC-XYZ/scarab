# Correspondence map

**Status: Current.** The map of Scarab's mirrored definitions to their reference counterparts, and the guard that
keeps it complete and current. The rule it enforces is [REF-6](../design-rules.md#ref-6), with the classes of
[REF-4](../design-rules.md#ref-4) and [REF-7](../design-rules.md#ref-7) and the reasons in
[ADR 0001](../adr/0001-haskell-node-as-reference.md). This note says how the map and its guard work.

## The files

- `docs/data/correspondence/<area>/_area.json`, one per area: its `roots`, the source directories of the area, and
  a `_comment` that says what the area holds.
- `docs/data/correspondence/<area>/<path>.json`, one map file per Scala source of the area that holds a definition.
  `<path>` is the source's path under its root, without the package prefix `xyz/kd5ujc/scarab/` and with `.json`
  for `.scala`: `ledger/src/main/scala/xyz/kd5ujc/scarab/ledger/era/rules/Utxo.scala` has
  `docs/data/correspondence/ledger/ledger/era/rules/Utxo.json`. Each map file has:
  - `source`, the source's path in the repository;
  - `entries`, each mapped definition of the source and its counterpart;
  - `glue`, the source's Scarab-only definitions, in groups that share a reason;
  - `baseline`, the source's definitions not mapped yet.

  A section with nothing in it is left out, and a map file with nothing in it is removed.
- `docs/data/correspondence/_baseline.json` records that the baseline exists, and the areas of the map, so that an
  area whose directory is missing is refused. The baseline only shrinks.
- `docs/data/correspondence/_evidence-baseline.json`, the [evidence baseline](#the-evidence-baseline): the evidence
  suites of `differs` entries that no comparison contract binds yet. It only shrinks too.
- `scripts/check_correspondence.py`: the guard, registered in `scripts/guards.json`. Its docstring lists what it
  refuses.
- `scripts/scala_definitions.py`: the reader that finds the definitions.

A key is listed in the map file of the source that defines it, and the guard refuses a key listed anywhere else.
A key that names no current definition stays where it is, and the guard refuses it as before. Every file is in one
form, which the guard writes and checks: JSON with its keys sorted, one space of indentation and a final line
break, glue groups sorted by reason and their keys sorted. `--tidy` moves each key to its source's map file, renames
a map file whose source moved, removes an empty one and writes every file in that form, without changing the data.

### Why one file per source

The map is stored one file per source so that it conflicts only where the mapped source does (2026-11-27,
[#1515](https://github.com/KD5UJC-XYZ/scarab/issues/1515)). Until then it was one file per area and one baseline
for all of them. Pull requests whose sources merged cleanly conflicted there whenever they added entries at the same
place, updated the digests of neighbouring entries or removed neighbouring baseline keys. A change to a definition
changes its source, and its entry, glue line or baseline key is in that source's map file. Sorted keys and the one
form keep a merge of two changes to one file line by line.

The guard still reads the earlier layout (one `<area>.json` per area, and one baseline file beside the directory)
in a base, so that a pull request whose base still has it compares its baseline with the base's. A file of the
earlier layout in the working tree is refused. `scripts/migrate_correspondence.py` converted the map, checks that
the earlier layout at a revision and the working tree hold the same map, and carries a pull request's changes made
in the earlier layout over to this one (`--port BASE HEAD`). The script and the guard's reader of the earlier layout
go once no open pull request's base has the earlier layout.

| Area | Roots | Reference |
|---|---|---|
| `network` | `protocol/src/main/scala`, `network/src/main/scala` | ouroboros-network; ouroboros-consensus for the block and transaction types the protocols carry |
| `consensus` | `consensus/src/main/scala` | ouroboros-consensus; cardano-ledger's protocol packages |
| `ledger` | `ledger/src/main/scala` | cardano-ledger |
| `plutus` | `plutus/src/main/scala`, `uplc/src/main/scala` | plutus; cardano-ledger for script contexts and cost models |
| `storage` | `storage/src/main/scala` | ouroboros-consensus's storage layer; cardano-ledger's state encoders |
| `node` | `node/src/main/scala` | ouroboros-consensus's mempool, forging, node kernel and Leios prototype; cardano-node; ouroboros-network for the diffusion it runs; cardano-ledger for the queries it answers |

The areas are chosen by module source root, not by package. `tools` reuses these packages. The `node` module
joined the map on 2026-12-05 ([#1664](https://github.com/KD5UJC-XYZ/scarab/issues/1664)) with its whole root:
its forger, mempool and Leios servers are in packages beside its wiring, log, metrics and command-line tools, and
a root that is a package would name its map files without that package. Its Scarab-only code becomes glue as it
is reviewed.

## What a definition is

A definition is one of these, at the top level of a file or as a member of a class, trait, object or enum body:
- a `def`, `val`, `var` or `given`;
- a `class`, `trait`, `object` or `enum`;
- a `type`, opaque or not.

Methods in an `extension` block count as members of what holds the block.

Some code is part of the definition around it instead:
- a member that is `private` (or `private[this]`) in its owner;
- anything defined inside a `def`, `val`, `var`, `given` or `type`.

An enum's cases are part of the enum. Overloads share one key.

A key is the keyword and the qualified name, without `xyz.kd5ujc.scarab.`:
- `.` follows an object or a package;
- `#` follows a class, trait or enum.

For example `def protocol.KeepAlive.transition`, `def network.selection.Churn.Step#reached` and
`object protocol.KeepAlive`. An anonymous given is named from its type, as the compiler does (`given_Show_Coin`).
`--show KEY` prints a definition's file, lines, digest and map file.

### Why a lexer

The reader works on the code that `scala_comments.split` gives: comments and the text of literals are blanked, and
offsets and line breaks are kept. It finds headers by their keyword and extents by indentation and brackets. It
needs no build, so the guard runs in CI's scripts job, which compiles nothing.

SemanticDB is on in the build, but its output exists only after compiling, and reading it needs a protobuf
decoder. The reader fails closed instead, and the guard refuses these lines as unread:
- a line under a root that no definition holds and that is not a `package a.b`, `import`, `export` or `end`
  line;
- a clause line with a `;`, or a `package` with a body;
- a definition written after a `{` on a line of a class, object, trait, enum or extension body
  (`object A { def f = 1 }`);
- anywhere, a definition after a `;` that is outside the brackets its line opens (`val a = 1; def f = 2`,
  `}; def g = 2`), a method's body included: telling there whether it is a member would need the scope of every
  brace. Inside brackets the line opens, as in `def f = { val a = 1; a }`, it is the method's own code.

So a definition is written on a line of its own, where the reader keys it.

At bc0e4995a the reader found 7,609 definitions and no unread line. A looser scan for definition keywords at the
start of a statement found nothing the reader had missed.

### Granularity

The map works at the member level, so a decision function, a data type and a state machine are each one entry.

Measured over the 20 most recent first-parent commits of `main` at bc0e4995a that change a Scala file under the
roots. For each commit, the keys of its changed files (both paths of a rename, so a file moved out of the roots
counts) are compared between the commit and its first parent:
- at the member level, 240 keys were new, 54 removed and 136 changed;
- at the level of whole top-level definitions, 186 were new, removed or changed;
- the four commits whose changes under the roots were comments only changed no digest at either level.

The coarser level would mean fewer entries to update, but one entry for a whole object can name no counterpart
finer than a module. A private helper is part of its owner, which keeps the count down without hiding code:
a change to the helper changes its owner's digest.

## An entry

```json
"def protocol.KeepAlive.transition": {
  "upstream": [{"repository": "IntersectMBO/ouroboros-network",
                "revision": "c45735a56c567fa977969173d18943bac6bb3821",
                "file": "ouroboros-network/protocols/lib/Ouroboros/Network/Protocol/KeepAlive/Type.hs",
                "symbol": "Message", "lines": [85, 106]}],
  "class": "Mirror",
  "structure": "same",
  "note": "the reference's transitions and agency are in the message and StateAgency types; ...",
  "digest": "<16 hex>"
}
```

An entry may also have `evidence` (suite names), `record` (a link) and `gap` (an issue link).

- `upstream`: one or more counterparts. Each names a revision pinned in `docs/data/reference-pins.json`, and
  `lines` cover the counterpart at that revision.
- `class`: Mirror, Improvement, Deviation or Gap ([REF-4](../design-rules.md#ref-4)). An Improvement or a Deviation
  links its record. A Gap links its issue. An Optimisation ([REF-6](../design-rules.md#ref-6)) is not a class: the
  definition it changes keeps its class, with structure `differs`.
- `structure`: `same` when the definition has its counterpart's shape:
  - a data type has the same constructors and fields;
  - a state machine has the same states and transitions;
  - a function makes the same decisions in the same order.

  It is `differs` when the definition merges or splits counterparts, or uses another algorithm or representation.
  A `differs` entry names in `evidence` the suites that compare that behaviour with the reference: an exported
  reference corpus, an oracle, or a comparison with a running reference node. A suite that only restates what
  the source says is not such evidence, and nor is one that reads fixtures of unknown origin. Without it the
  entry is a Gap, which links its issue instead. An approved Deviation that no suite compares with the reference
  stays a Deviation, its `record` linking the decision, and links in `gap` the issue of the missing comparison.
  For an Optimisation, `evidence` names the reference suites of the path it stands beside and its equivalence
  suite, which carries that reference evidence over to it ([REF-6](../design-rules.md#ref-6)).

  Each suite a `differs` entry names, whatever the entry's class, is bound by its comparison contract in the
  [comparison register](../data/test-coverage-register.json), or listed in the
  [evidence baseline](#the-evidence-baseline). The contract is a register entry with all of these:
  - its `evidence` names the file that defines the suite;
  - its `evidence` also names where the reference's results come from: a file of a documented corpus (one that
    `scripts/check_test_coverage.py` finds, with its README), an oracle under `scripts/oracle/`, or a
    running-node harness under `scripts/devnet/` or an external acceptance receipt;
  - its `classification` is `native-parity`, `reference-non-result` or `known-divergence`;
  - its `status` is `covered` or `bounded`, so its assertion is enforced.

  It binds the suite only where the suite's file names that reference source: the corpus's directory (or, for a
  corpus under a module's `src/test/resources`, its path there, as the test loads it), or the oracle's,
  harness's or receipt's path. A suite that reaches its corpus through a helper binds where the contract also
  names the helper's file, the suite's file names the helper (by its file name, as it names the object it
  imports), and the helper names the source. Only one helper is followed. Where the suite's file defines other
  suites too, the contract binds only the suites its `scope`, `assertion` or `resolution` names.

  An Optimisation's equivalence suite compares the Optimisation with the path it stands beside, not with the
  reference. It is bound instead by an equivalence contract: a register entry classed `equivalence`, `covered` or
  `bounded`, whose `evidence` names the equivalence suite's file and, besides that suite's own files, the file
  through which a comparison contract binds a reference suite of that path, which the same entry names. As for a
  comparison contract, a file that defines several suites counts only for the suites the contract's text names.

  One contract may cover several suites that read the same reference source. Its `scope`, `assertion` and
  `resolution` say what the suites compare and on which cases; `scripts/check_test_coverage.py` validates the
  corpus itself (identities, README and provenance record).
- `digest`: the definition's code digest when the entry was last checked.

**Glue** is a group with a `reason` and its `definitions`. It holds the code that has no counterpart: Scala
plumbing, local policy, adapters. It is not a hiding place for code that mirrors.

### The digest

The digest covers a definition's own lines. These are its extent, without the extents of the keyed definitions it
holds, plus the header of the `extension` block it is in. Comments and empty lines are dropped, and outside
literals each run of white space after the indentation becomes one space, with none at a line's end. Indentation
under the header is kept, because Scala 3's indentation carries meaning, and the text of every literal is kept as
written. An `extension` block with only private methods belongs to its owner.

So:
- a comment edit, or a change of alignment, changes no digest;
- a change to a definition's code, its annotations or a private helper changes its own digest;
- a change to a member with its own key changes that member's digest only.

It is not insensitive to everything that leaves the meaning alone:
- a line break that scalafmt moves changes the digest;
- so does a comment between two tokens written with no space around it (`1/* c */+2` against `1+2`);
- so does a comment inside a string interpolation's `${...}`;
- so does a blank line between an annotation and its definition, which moves the annotation to the owner;
- an anonymous given's name is made from its first line only.

## The baseline

The baseline lists, per area, every definition that is neither mapped nor glue, by key, in the `baseline` of its
source's map file. A count per file would
let a change remove one unmapped definition and add another in the same file, so the list holds keys, not counts.

Each key holds either `null` or a hint. A hint is the counterpart the definition's own doc comment cites, checked
at the pin like an entry's `upstream`. It was seeded only where all of these held:
- the comment names a registered revision or release in the same comment;
- the cited file resolves at that revision;
- a symbol the comment names, or the declaration the cited line starts, is declared in the cited lines;
- that symbol shares the definition's name: one contains the other, ignoring case, or the owner's name where the
  definition's own is a verb such as `decode`.

A hint is where to start the review. It can point at a related declaration rather than the counterpart, such as
the universe tag of a type rather than the type itself. It does not say that the definition mirrors it. That claim
needs a reviewed entry.

The baseline shrinks:
- a key that is mapped or glue now fails the check until `--write-baseline` drops it;
- `--write-baseline` never adds a key, and writes only when the rest of the check passes;
- a key or hint that the base's baseline did not have is refused.

A [new area](#a-new-area) is the one exception: an area that the base does not have, over roots that no area of
the base held, takes its first baseline as the map took its own. `--write-baseline` records each of its
definitions, and the check admits their keys and hints. Two refusals keep that exception to new code:
- an area the base does not have over a root one of the base's areas held, so renaming an area or moving a root
  admits no key;
- a key of the new area's first baseline that the base maps or lists as glue in any area, so moving a module under
  a new area discards no reviewed entry or glue line.

A root is compared in its one form: relative, with no empty, `.` or `..` segment, no trailing slash and no symbolic
link, and the guard refuses a root written otherwise, so that another spelling of a directory is not another
directory. Once the area is on the target branch, its baseline only shrinks.

The base is the target branch on a pull request in CI: the merge commit's first parent, which the scripts job
checks out two commits deep for this. Without it the check fails. Elsewhere the base is the merge base with
`origin/main`, and without that history the check reports that it did not run. The base's baseline is read in
either layout. A base with no baseline admits the first one.

## The evidence baseline

When the contract rule began ([#1263](https://github.com/KD5UJC-XYZ/scarab/issues/1263)), most of the suites that
`differs` entries name had no contract: some compare with the reference and were never registered, others compare
nothing with it. `_evidence-baseline.json` lists them by suite name, in `suites`, and the guard admits a listed
suite wherever an entry names it. Any other suite with no contract is refused. The list is worked down area by area:
a suite that compares with the reference gets its contract, and one that does not leaves the entries' evidence,
which may leave an entry a Gap.

The evidence baseline shrinks as the baseline does:
- a listed suite that a contract binds now, or that no `differs` entry names, fails the check until
  `--write-baseline` drops it;
- `--write-baseline` never adds a suite, and writes only when the rest of the check passes;
- a suite that the base's evidence baseline did not list is refused, against the same base as the baseline's. A
  base with no evidence baseline admits the first one, which `--write-baseline` writes with every suite no contract
  binds.

## Upstream checks

The guard always checks that an upstream counterpart names a pinned revision and is well formed. Where clones are
given (`--sources DIR` or `SCARAB_REFERENCE_SOURCES`), it reads each file at the revision with `git show`, never
from a working tree. It then checks that the file exists, that `lines` lie within it, and that `symbol` occurs
in those lines. The directory holds one clone per repository, named as the repository is (`ouroboros-network`,
`cardano-ledger`, `plutus`, ...). Given clones must hold every repository and revision the map names, or the check
fails. Without clones, as in CI, the guard prints that the check did not run, and passes.

## How to update the map

- **A new definition** under a root needs one of these in the same change:
  - an entry in its source's map file: find its counterpart at the area's pin and fill in `upstream`, `class`,
    `structure` and `digest` (`--show` prints the digest and the map file);
  - a glue line with its reason, in the same file.

  Run the guard with `--sources` before you push.
- **A changed definition with an entry**: the guard names it and prints the new digest. Compare the definition
  with its counterpart again and correct the entry's class, structure and lines. Then record the digest. Copying
  the digest without the comparison defeats the check.
- **Mapping a baselined definition**: move it from its map file's baseline into an entry there, using its hint if it
  has one, and run `--write-baseline`. `--unmapped AREA` lists the baselined definitions by file.
- **A moved or renamed source**: run `--tidy`, which moves the map file with it.
- **A new area**: see [below](#a-new-area).
- **A conflict in a map file** on a rebase or merge: join the two sides as JSON, keeping both sides' keys, then run
  `--tidy` and the guard. Only changes to definitions of the same source meet in one file.
- **A real difference found while mapping**: a Gap entry with its issue, or an Improvement or Deviation with its
  record, as [REF-7](../design-rules.md#ref-7) says. It is fixed in a change of its own.
- **A `differs` entry**: name in `evidence` only suites that compare with the reference, and add or extend the
  register entry that is each one's comparison contract. A suite that compares nothing with the reference stays
  out of `evidence`. With no suite left, the entry is a Gap, or, for an approved Deviation, it links the issue of
  the missing comparison in `gap`. A suite the evidence baseline lists may be named meanwhile; when its contract is
  registered or no entry names it any more, run `--write-baseline`.

### A new area

An area covers whole module source roots that no other area holds, baseline first:

1. Write `docs/data/correspondence/<area>/_area.json` with its `area`, `roots` and `_comment`, add a row to the
   table above, and run `--tidy`, which records the area in `_baseline.json`.
2. Run `--write-baseline`. With the merge base with `origin/main` at hand, it records every definition of the area
   in the baseline, each with `null`.
3. Seed the hints. A key gets the counterpart its own doc comment cites only where every condition of
   [the baseline](#the-baseline) holds, and each hint is checked with `--sources`.
4. Map what the change is about, as for any baselined definition.

Commit steps 1 to 3 apart from step 4, so that a reviewer can tell the baseline from what was mapped. `node`'s
area, baseline and hints went in one commit, and its first mapping in the next. The script that seeded its hints
is not kept in the repository: it applied the four conditions above and then the guard's own upstream check.

## What the guard does not check

- Whether a class or a `same` structure is true. A reviewer checks that against the pinned source. `same` covers
  the whole definition: a definition that also does what its counterpart does not, or only part of it, is
  `differs`.
- Changes to a baselined or glue definition: neither has a digest.
- Whether an evidence suite compares what its contract says. The guard checks that the suite exists and, for a
  `differs` entry, that a contract names its file and a reference source that the file names. Whether the suite
  reads that source and asserts the reference's results is the reviewer's to check, as is whether it reads the
  very files of the corpus that the contract names rather than others of that corpus: the guard matches the corpus's
  directory. A suite in the evidence baseline is checked only for existence.
- Whether a glue reason is honest.
- Code outside the roots: the `codec`, `crypto`, `models`, `models-gen`, `tools` and `warts` modules.
- A persisted format: storage entries are data only, and the storage code is under [FMT-1](../design-rules.md#fmt-1).
