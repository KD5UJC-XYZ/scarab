<!-- SPDX-License-Identifier: Apache-2.0 -->
# Add a reference build, or promote a Leios build to stable

**Status: Current.** The value of `--reference-build` names the build of `cardano-node` that the
network runs and that Scarab mirrors ([#826](https://github.com/KD5UJC-XYZ/scarab/issues/826)): the
layout of the reference's database that Scarab reads and writes, which snapshot V10 records with the
state bytes, and the ledger and consensus rules (each era's `injectShelleyFailure` in
`era/rules/Utxo.scala`, #832, among them; the rest from #826 step c).
One binary of the reference is
one layout and one rule set, and the value is the binary. A value other than the network's build is
like running another binary: the node would follow other rules than its peers. Operators are trusted
to name the right build; the node logs it at start and warns where a mistake is visible.

The level is 3 ([CONTRIBUTING](../../CONTRIBUTING.md#levels)): a build selects a persisted layout
and, later, rules.

**Ask the owner before you add, rename or remove a build.** Each is a storage format change
([FMT-1](../design-rules.md#fmt-1)), also when the build shares an existing layout. Record the question and
the decision in `docs/data/storage-format.json`. The change touches paths outside `FORMAT_CHANGE_PATHS`
(`ReferenceBuild.scala`, for one), so it needs a one-off path exception for its pull request, landed first,
as step 5 of [a re-pin](#re-pin-a-concurrent-build) describes.

## How a build is named

- **One value per minor release line, `<major>.<minor>`.** The patches of a line share its value,
  because the reference upgrades them in place without a replay. The value behaves as Scarab's
  pinned release of that line behaves; the pin is in
  [`docs/data/reference-pins.json`](../data/reference-pins.json), and the node logs the exact
  pinned release at start (`referenceBuild`).
- **A patch-level value only when the reference's release notes require a replay or a database
  conversion at that patch.** A major line is too broad: cardano-node 10.7.0's release notes require
  a full chain replay inside 10.x, because `TablesCodecVersion1` changed the on-disk serialisation
  of `LedgerState` and `ExtLedgerState`.
- **The Leios testnet's build is one value, `ReferenceBuild.Leios`, named by the release it is pinned
  at: `leios-<release tag>`, `leios-rc-2026w51` since 2026-12-18** (the owner's decision of 2026-11-23, #1365; #1573, #1799, #1865). It
  is unstable: a prototype that can change or go away at any time, meant for use with
  `ExperimentalHardForksEnabled`; the node warns when it runs without it. Its docs say it is
  unstable. The testnet releases weekly, so it is re-pinned often; see "Re-pin the Leios build"
  below. Its former names are in `ReferenceBuild.renamed`.
- **An alias is a flag value for a value, never a name a file records** (`ReferenceBuild.aliases`).
  `leios` is the Leios build, so an operator's `--reference-build leios` needs no edit when it is
  re-pinned. An alias names a value, not a release: a re-pin moves it with the value. It is never a
  value's name or a former name, and never a release line's form (`11.3`) for another build: an
  operator naming a release line gets that line's rules.
- **Several values may share one layout.** A value is what the operator runs; a layout
  (`StateLayout`) is what the bytes are. A snapshot is read when its recorded build's layout is the
  configured build's; there is no conversion between layouts.
- **A value is never added, renamed or removed without the owner's approval** (FMT-1, above). The name is what V10
  snapshots record: a renamed or removed name makes those files unknown, and a database holding one
  is refused at start (#1969) unless `ReferenceBuild.renamed` reads the former name as the value it
  became. A re-pin that changes the layout therefore asks each operator to sync again under the new
  build (remove `<db>/snapshots` and `<db>/utxo` and replay): say so in its changelog fragment.

### Known differences inside 11.1

The `11.1` value behaves as the pinned release, 11.1.3. Read from the release notes of 11.1.0 to
11.1.3 (their dependency tables) and the sources they name:

- **IPv4 byte order.** 11.1.0 to 11.1.2 use cardano-ledger-binary 1.9.0.0 (cardano-ledger
  f649f9751074d2ab3de033fc3912f29c9862c1f5), which writes and reads an IPv4 address as a
  little-endian 32-bit word (`putWord32le` and `getWord32le` in `Binary/Encoding/Encoder.hs` and
  `Binary/Decoding/Decoder.hs`). 11.1.3 uses the cardano-ledger-binary of cardano-ledger
  048b78d2807ce9644dbe483c605625824f6be88f (released as 1.9.1.0; the release notes call it
  1.9.0.1), which uses network order (`putWord32be`, `getWord32be`). The two swaps cancel for an
  address that came from chain bytes. Only a value built from outside CBOR, such as a
  genesis-staked pool's relay read from JSON, gets different stored bytes, and every IPv4 relay of
  such a database is read as a different address. Scarab reads IPv4 in network order
  (`PoolRelays.scala`), so it reads an 11.1.2 database as 11.1.3 would.
- **`GetGenesisConfig`.** 11.1.0 uses ouroboros-consensus 4.1.0.0; 11.1.1 and later use 4.2.1.0
  (82ecba329d7d054340bf707d44fe6e9ac27cec40), whose node-to-client reply to `GetGenesisConfig`
  went back from 16 fields to 15 (its `CHANGELOG.md`, 4.2.1.0). Scarab answers with the 15 fields,
as 4.2.1.0 does (`ntc/GenesisConfig.scala`).

## Every place to update

1. **The value.** A case of `ReferenceBuild` in
   [`ReferenceBuild.scala`](../../protocol/src/main/scala/xyz/kd5ujc/scarab/protocol/ReferenceBuild.scala):
   its name, its stability (`Stable`, `PreRelease` for a line whose pinned release upstream publishes as a
   pre-release, or `Unstable`) and its pins (node release tag or commit,
   cardano-ledger, cardano-ledger-binary and ouroboros-consensus commits), with a Scaladoc that cites
   them. `ReferenceBuild.Default` moves only with the owner's decision.
2. **The pins.** Each revision in `docs/data/reference-pins.json`, with `ReferenceBuild.scala` among
   its dependents; `ReferenceBuildSuite` checks that every pin of every value is registered there.
3. **The codecs.** `StateLayout.of` in
   [`StateLayout.scala`](../../protocol/src/main/scala/xyz/kd5ujc/scarab/protocol/StateLayout.scala)
   maps the value to a layout: an existing one if the build writes the same bytes (diff the encoders
   and decoders of every type of the `state` file at the build's pins against the existing layout's,
   era by era, not only the release notes, and check them on a `state` file the build wrote), or a
   new `StateLayout` case. A new layout needs:
   - for each record it writes differently, a case in that record's layout part (the closed enums
     that extend `LayoutPart`: `Bound.Layout`, `ShelleyLedgerState.Layout`, `ExtLedgerState.Layout`,
     `NewEpochState.Layout`, `SnapShots.Layout`, `PoolBlsKey`), with the record's codecs in
     `storage/.../haskell/state` branching on `stateLayout` and refusing to write another layout's
     part;
   - an object of the codecs (`LedgerFileCodecs` with its `stateLayout`, as `HaskellStateCodecs` and
     `LeiosStateCodecs` in `HaskellStateCodecs.scala`) and its case in `HaskellLedgerFile.codecs`;
   - round trips on `state` files of that build, and the refusal of them by every other layout.

   `StateLayout.of` is total, an exhaustive match over the builds, so a new value does not compile
   until it names its layout: a new layout case, or an existing one the build writes unchanged.
   (`11.2` was named before its layout landed, refused through a typed error that
   was removed once every build had a layout, #1002; to name a build first again, bring such a
   refusal back.) A layout may land before the build's rules, as `11.2`'s did: give the build a refusal
   of its own, typed, that `run` and `follow` raise at start, and remove it with the rules (#1002).

   The snapshot format's version does not change: V10 records the name as text. A new value is a storage
   format change all the same (FMT-1), and `scripts/check_storage_format.py` reports it, because it pins
   `StateLayout.of`.
4. **The rules.** The value also selects the ledger and consensus rules. `NodeSetup` sets it on
   `LedgerGlobals.referenceBuild`, the ledger hands it to each transaction's rules as
   `TxEnv.referenceBuild`, the Conway epoch boundary reads it from `LedgerGlobals` for HARDFORK, and a
   rule that differs between builds matches on it exhaustively (each era's `injectShelleyFailure`,
   #832; `HardFork.populateVRFKeyHashes`), as does the admission of a restored or imported ledger
   state (`StateAdmission.admit`, whose arm says whether that build's rules would carry a state no
   chain of it reaches to another state than the reference's): give the new value its arm in each.
   The rest of the rules follow the build from #826 step c. A rule that builds a record of the state
   builds it in the build's layout (`StateLayout.of`).
5. **The help text.** `ReferenceBuildFlag.Help` lists the values from the enum; check the usage lines
   of `follow`, `import-ledger-snapshot` and `export-ledger-snapshot` read correctly.
6. **The docs and the register.** The `--reference-build` row of
   [flags.md](../running/flags.md); [snapshots.md](../running/snapshots.md) where it names the
   values; [leios.md](../leios.md) for a Leios build; the "as built" section of
   [haskell-snapshots.md](../design/haskell-snapshots.md); a row in `docs/data/compatibility.json` and
   its page under `docs/compatibility/`, rendered with `python3 scripts/render_compatibility.py`; a
   changelog fragment in `changes/`.
7. **The inventory scope.** A build in
   [`docs/data/reference-inventory/scope.json`](../data/reference-inventory/scope.json) named as the case: its slots
   (the repository of each pin, and whether its revision is `ReferenceBuild`'s or the node's `cabal.project`'s), its
   `baseline` (the pins it starts with), its `lineage` (per slot, the earlier revisions of its line that its code
   may still cite), the repositories the node pins that are not inventoried (`unwatched`, each with why), and the
   upstream branches the watch tracks. The
   `reference-inventory` guard refuses a case without one ([the re-pin inventory](#the-re-pin-inventory)).
8. **The tests.** `ReferenceBuildSuite` (the list of names, the pins, the stability and the warning);
   the header golden of `CodecSuite` for the new name's bytes; `SnapshotV10MigrationSuite` for a
   snapshot recorded under another layout; the log golden (`fixtures/log/golden.jsonl`, one
   `referenceBuild` line per value, `LogGoldenSuite`); and, for a new layout, round trips on
   reference bytes of that build.

## Promote a Leios build to stable

When a Leios build becomes a release of `cardano-node`:

1. Add the release line's value (`<major>.<minor>`) with the release tag and its pinned revisions,
   as above. Check its layout against the Leios value's at the release's pins: the same layout maps
   to the same `StateLayout`, so snapshots recorded under the Leios value stay readable.
2. Keep the Leios value while databases recorded under it may exist (a value is never renamed or
   removed without the owner's decision, above), or ask the owner to retire it.
3. Update every doc that calls the build unstable, and move `ReferenceBuild.Default` only with the
   owner's decision.

## Re-pin a concurrent build

A build other than the default follows its upstream as upstream releases: the Leios build each
`rc-<year>w<week>` of ouroboros-leios (about weekly), a pre-release line such as `11.2` each new release
of that line (11.2.1, then 11.2.4). The steps are the same for both; where they differ, the step says
which. The Leios build takes the release's name (`leios-<tag>`); a release line keeps its name (`11.2`)
and its `describe` names the release.

1. **Read what changed.** Read the release notes and the release's pins: the image's
   `cardano-node --version` revision, and that commit's `cabal.project` (ouroboros-consensus,
   cardano-ledger, ouroboros-network). For a release, also the versions its binary links
   (`strings` on `cardano-node` names each package with its version) against the previous release's,
   and each moved package's commit from its CHaP metadata. Note "No resync, no respin" or "no replay" or
   their absence.
2. **Give each package its slot.** A package whose release is not at the commit of the others of its
   repository (11.2.4's cardano-ledger-conway 1.24.0.2 and cardano-protocol 0.2.0.3, each from a release
   branch of its own) gets a slot of its own in `docs/data/reference-inventory/scope.json`: `from`
   `scope`, its `paths`, and the same `paths` in the `excludePaths` of the slot it leaves. A repository the
   build did not watch yet (ouroboros-network, cardano-base) gets a slot the same way. Give each new slot
   the revision in force, in the build's `baseline` and in its `pins` both, never the release's yet: a slot
   that takes over another's paths starts at that slot's revision in force, and with the old revision in
   `pins` the generator of step 3 still reaches the pins in force. The new revision goes in `--to` (step 3)
   and into `pins` in step 6. A baseline may gain slots, and none of its slots ever moves.
   `check_reference_inventory.py` does not check a new slot's starting revision: check by hand that it is
   the revision of the slot whose paths it takes over, or for paths no slot watched, the commit the pinned
   release links. A build with a binding inventory cannot gain a slot yet: the chain compares whole pin
   maps, so its earlier inventories would leave it; a pending inventory is regenerated under the new scope
   (both tracked on [#1664](https://github.com/KD5UJC-XYZ/scarab/issues/1664)).
3. **List every upstream change** between the pins in force and the release's, while the pins in force
   are still the old ones, so the generator reaches them from the baseline:
   `python3 scripts/reference_inventory.py generate <Build> --to node=<rev>,ledger=<rev>,...` with every
   slot's new revision (for Leios, `plutus` is the commit of the Plutus release the node links, at or
   above the bound the ledger's `cardano-ledger-core.cabal` puts on `plutus-ledger-api`). It writes the
   inventory ([below](#the-re-pin-inventory)); the open watch issue of the `reference-watch` workflow
   already lists most of it. Each item gets its decision in steps 8 and 9.
4. **Decide the layout.** If cardano-ledger or the state codecs changed, the `state` layout may have
   changed: compare the release's ledger state against the build's `StateLayout` codecs.
5. **Ask the owner first where a snapshot's name or layout changes.** The Leios build's name changes at
   each re-pin, and the name is what a snapshot records, so a Leios re-pin is a storage format change
   (FMT-1): ask before editing. Record the question and the decision in `docs/data/storage-format.json`.
   The re-pin touches paths outside `FORMAT_CHANGE_PATHS`, so it needs a one-off path exception for its
   pull request, approved with the re-pin. Open the pull request first, as a draft, for its number. Then land the
   exception under that number in both maps of `scripts/check_storage_format.py`, `ONE_OFF_PATHS` (the paths)
   and `ONE_OFF_REFS` (the repository and the two branches), and remove both entries after the pull request
   merges. A release line keeps its name; its re-pin is a format change if the layout of step 4 changes, or if
   the re-pin changes anything else the check pins, such as the shared CBOR writer: the check reports it.
6. **Rename and re-pin.** Give the `ReferenceBuild` case the release's pins, and its slots of
   `scope.json` their new `pins` (the Leios build's `pins.plutus` among them): the inventory binds when
   both name its new pins.
   - **Leios, same layout:** give it the release's name, add the old name to `ReferenceBuild.renamed`,
     and its full node commit to `refusalcorpus.RENAMED` and `ReferenceRefusalSuite.formerCommits`. Every
     entry of those maps names the current Leios build (`Leios`, `LEIOS`), so all compatible former
     names follow it with no other edit.
   - **Leios, changed layout:** add a layout (`StateLayout`), and remove every entry of those maps, not
     only the predecessor's, or map them to a value of the old layout. Their files are then refused, never
     read in the new layout.
   - **A release line:** the name stays; `ReferenceBuildSuite`'s `describe` and the log goldens'
     `referenceBuild` line (`fixtures/log/golden.jsonl`, `golden-cardano.jsonl`) take the new release and
     pins. Unless the release notes require a replay or a database conversion at that patch: then the
     release is a patch-level value of its own ([how a build is named](#how-a-build-is-named)), added as a
     new build, never under the line's name, and a storage format change (step 5).
7. **Pins and image.**
   - Add the release's revisions to `docs/data/reference-pins.json`, keeping the old ones while
     citations name them, each with the files that cite it among its dependents.
   - Leios: set `scripts/devnet/dijkstra.py`'s `LEIOS_TAG`, `LEIOS_DIGEST` and `LEIOS_NODE_REVISION`,
     and `refusalcorpus.LEIOS` and the pool-distribution oracle's `BUILDS` key with its `RENAMED`; update
     the log golden's `referenceBuild` line, `CodecSuite`'s V10 header golden, and `docs/leios.md`'s pins
     list.
   - A release: add it to `RELEASES` in `scripts/prepare_reference_image.py` (archive size and SHA-256,
     checked against the release's checksum manifest, and each binary's SHA-256), build its image, and
     give it its section of [the reference images](../reference-image.md); amend ADR 0001 with the moved
     packages and their revisions (a dated amendment, DOC-1), and name the release in
     [`flags.md`](../running/flags.md)'s `--reference-build`.
8. **Mirror the behaviour that changed,** each change with its citation at the new pin, selected on
   the build so no other build regresses.
   Grep the build's own arms (`case ReferenceBuild.<Build>`) for behaviour the release took back: 11.2.4
   returned to 11.1's `HARDFORK` and header decoding, so the `11.2` arms of 11.2.1 went. List what is
   left as gaps on the re-pin's issue.
9. **Decide every item of the inventory.** In `<Build>-<old node>-<new node>.json`, each item that no
   module rule of the scope decides gets `mirrored`, `covered`, `not-applicable` or `gap`
   ([below](#the-re-pin-inventory)). Once `ReferenceBuild.scala` names the new pins, the inventory binds:
   `bash scripts/preflight` and CI fail on any item left open, and on new pins with no inventory at all.
   Another build's inventory of the same upstream change is a lead, never a decision: check that what it
   cites is selected under this build, and link this build's gaps to this build's issue.
10. **Run it.** Run a scenario against pools of the release's image (`--node-image`,
    [the devnet](../running/devnet.md)), and, where the build runs, the node under it.
11. **Deploy.**
    - Same layout: restart the node on the new build; its snapshots load under the former name.
    - Changed layout: import the reference's ledger snapshot under the new name
      (`import-ledger-snapshot --reference-build <name>`).
12. **Release the old trees.** Once the re-pin is in `main`, `python3 scripts/cleanup.py --references --apply` removes
    the local copies of upstream trees, kept beside the reference clones the reviews read, that no pin in force or
    pending needs, no tracked file names and those clones hold whole; its docstring says what it keeps.

## The re-pin inventory

A pin of a build moves only with a decision on every upstream change between the old and the new
revision ([REF-6](../design-rules.md#ref-6), #1664). The checks hold this, not this section.

- **What is listed.** `scripts/reference_inventory.py generate` reads each slot of the build from
  GitHub's archive of its commit (a release name is first resolved to the commit the registry records;
  one without a recorded commit is refused) and lists, per watched file, the units
  (`scripts/haskell_definitions.py`: a signature with its equations, a type or class declaration, an
  instance block by its head, the module header with its imports) that were added, removed, or whose
  code changed between a start revision and the new pin. Comment edits and spacing inside a line do not
  count; line breaks and indentation do, since layout is Haskell syntax. A slot's start revisions are its
  old pin and every revision of the build's `lineage` that Scarab's main sources cite: code that cites an
  older revision mirrors it, so what changed since then is listed too. (On 2026-12-05 the Leios build was
  pinned at rc-2026w47 while its code cited rc-2026w44's consensus, which lacks `leiosQuorumPossible`: the
  rule was missed at that re-pin, #1664.) A slot of a repository the node's `cabal.project` pins must be
  at that revision. A watched file that is not Haskell (a `.cabal` or CDDL file, `cabal.project`, a
  literate `.lhs` module, a golden, a cost model) is one unit of its bytes.
- **Tests.** Test files form a second list, `tests`. Each registered test case (`testCase`,
  `testProperty`, `it`, `prop`, ..., qualified or not, with a literal name) is an item keyed by its name.
  Its digest covers its registration, layout kept, and the top-level values of its module it reaches by
  name or operator; it does not reach through an instance or into another module, so it is not the
  guarantee that a change of what the case runs shows on that case. What makes the list sound is the file:
  whenever the file's code beyond the registrations changes, the whole file is an item too, so no change
  hides behind a changed or added case. A test file in which a registering function is not followed by a
  literal name (`it s test`, a registration chosen by a condition, `it` used as a variable) and a test file
  that is not Haskell (a golden, a Plutus conformance case) stand as one item. A test module added or
  removed is an item of its whole text, and one for each case it registers when every registration is
  followed (otherwise the whole text alone, as above).
- **The scope** is [`docs/data/reference-inventory/scope.json`](../data/reference-inventory/scope.json):
  per repository the watched globs, the test globs, the module rules, `otherPins` (registered pins the
  code cites that are no build's, such as a corpus's source, each with why) and `citedCommits` (commits
  the code cites by repository name that are no registered pin, each with why); per build its slots
  (from `ReferenceBuild`, from the node's `cabal.project`, or pinned in the scope's `pins`, with the
  lower bound another slot's `.cabal` file puts on it, as the ledger does on Plutus), baseline, lineage,
  unwatched repositories and tracked branches. A module rule decides `not-applicable` for every unit of
  the files its globs match and its `except` globs (if any) do not, with a reason class (`tracing`,
  `test-only`, `tooling`, `other-build`, `not-run`, `other`) and why; a rule is no broader than its class,
  so code a reviewer must read stays out of the rules (an `except` takes such a file back out).
- **The two files** of a re-pin, `<Build>-<old node>-<new node>` (with the digest of every slot's old and
  new pins after it when the node does not move): `.units.jsonl`, the generated list
  (never edited: its header holds the digest of its items, the scope's and the reader's version), and
  `.json`, the decisions, one a line, each keyed by its item's id: `mirrored` with `scarab` (the Scarab
  files, `path` or `path#symbol`) and `tests` (the suites that test them), `covered` with `tests` for an
  upstream test, `not-applicable` with `reason` and `why` for one item, or `gap` with `issue`, the Scarab
  issue that tracks it; `note` is optional. A decision states what the tree does now, pending or not: its
  files and suites must exist. Regenerating keeps the decisions of items still listed with the same change
  and new digest, never replaces the inventory of a re-pin from other pins, and `--carry FILE` copies the
  decisions of another inventory whose item has the same new digest (a re-cut release). A public build
  name keeps its Scala case: a case renamed under it, or a new case taking it, is refused.
- **Binding and pending.** The guard follows the inventories from the build's `baseline` over its pinned
  slots, as commits. Those on the path to the pins in force bind: every item needs a decision or a rule,
  and every cited lineage revision must be a start of one of them. One that starts at the pins in force
  and leads elsewhere is pending, a re-pin prepared before it lands: only its form and its decisions'
  evidence are checked, and it
  binds the moment the pins move to its new ones. Pins in force that no inventory reaches fail, as do pins
  that moved since the change's base unless an inventory on the chain starts at the base's pins (a release's
  commit changed in the registry is a re-pin), an inventory on no path, an edit of an earlier re-pin's list,
  and the removal of an inventory that was binding at the base. A rollback, back to pins an established
  inventory moved away from, is refused: rollbacks are not supported yet (#1664). A build's baseline is a full commit the registry records, and never moves.
- **Where it runs.** The `reference-inventory` guard (`scripts/guards.json`, so `scripts/preflight` and
  CI's scripts job) reads the checked-in files and the change's base: no network, so it runs on every
  change. CI's scripts job also regenerates lists from upstream (`verify --changed-since HEAD^1`): the
  latest binding and the pending inventories, and any other whose list the change touches, when the
  change touches an inventory, the scope, the registry, the reader, the generator or
  `ReferenceBuild.scala`.
- **The watch.** The `reference-watch` workflow runs daily: from the newest pins of each build (a pending
  inventory's, or those in force) to the head of each branch the build's slots `track` (`leios-main` for
  the Leios build), it lists the changes no module rule decides and keeps them in one issue, updated in
  place, reopened when changes appear and closed when none are left; the full list is the run's
  artifact. It needs only the workflow's own token with `issues: write`.
- **Limits.** A revision before a build's baseline is compared only when the code cites it and it is in
  the lineage; a revision off the line (not an ancestor of the pins) is compared as a whole tree, so its
  own differences from the line are listed too. The repositories in `unwatched` are not inventoried, and
  the stable builds have only the four `ReferenceBuild` slots. A test case's digest reaches only the
  values of its own module: a change to a helper in another test module is its own `file` item, not a
  change of the case.
