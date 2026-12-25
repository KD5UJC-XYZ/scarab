<!-- SPDX-License-Identifier: Apache-2.0 -->
# Native genesis start (#488)

Part of the [compatibility matrix](../compatibility.md); the register entry is `native-genesis-start` in [compatibility.json](../data/compatibility.json).

## Status as recorded

`NodeSetup` constructs native state through `ByronMirror` or `GenesisStart.ledger` and `GenesisMirror`. A Shelley-based start translates the Byron genesis UTxO to its first era and applies that era's genesis injection. A Byron start applies no injection; its `FromByron` hand-over context uses `ProtocolParams.translatedFromGenesis`. Supplied Alonzo `extraConfig.costModels` are still parsed, so ignoring their application does not bypass existing validation. Base genesis models remain available to the later era translations. Alonzo's injection overrides only current parameters for a Shelley-based start. Initial-fund parsing retains ordered address/Coin pairs. An opaque `FundAddress` admits only the strict JSON address decoder and canonical native serialization, so public injection callers cannot supply an unchecked raw address envelope. Parsed legacy and extra sources remain distinct, including absent versus embedded-empty sources; every supplied source is parsed even for a Byron start. The guarded injection constructs each output with the reference's compact value bound, hashes the decoded address's serialization for its pseudo input, and subtracts the full signed Coin total from reserves. Repeated addresses replace the output but contribute every amount to that total.

Reference: ouroboros-consensus `82ecba32`, `Cardano/Node.hs:933-974` (`mkInitExtLedgerStateCardano`, `perEraInjections`, Byron identity); cardano-ledger `f649f975`, `Alonzo/Genesis.hs:222-242` (parse the optional extra configuration) and `Alonzo/Transition.hs:35-66` (`injectIntoTestState`, `alonzoInjectCostModels`, current parameters only). The `legacy` module and its flat-state conversion are removed.

## Evidence

`GenesisStartSuite` checks native genesis funds, accounts, stake snapshots, governance state, current-only cost-model injection and typed refusals. Its Byron regression constructs the real fixture's native Byron state, performs `Handover.toShelley` and the translations through Alonzo, and requires the base PlutusV1 model to survive without the injected PlutusV2 model. A separate malformed-model case requires the unused injection's existing typed validation to remain active. Output-construction tests cover zero and Word64 maximum, reject negative and over-Word64 amounts, and exercise a negative enterprise-address fund through `NodeSetup`. Byron controls refuse malformed unused Addr/Coin values while accepting an unused negative Coin, valid file metadata and conflicting sources without constructing outputs or selecting sources. Mainnet checks precede output compaction in the public injection operation. Two individually valid maximum outputs can debit reserves below zero without wrapping. Repeated-address and existing-UTxO collision controls exercise the ordered-list and map boundaries. Twelve [native API cases](../../fixtures/reference/genesis-initial-funds/README.md) compare JSON acceptance, canonical address bytes, pseudo-input CBOR and compact conversion without field exclusions; they include reserved header bits, pointer normalization and a non-shortest Byron envelope tag.

Source-derived regressions cover `InjectionData` JSON forms and required file metadata (`Shelley/Genesis.hs:833-848`), parsing invalid unselected entries, and source selection separately from consumption. Conway resolves DRep/delegation conflicts before the Shelley guard (`Conway/Transition.hs:166-171`). Shelley checks Mainnet before resolving pools/staking, then registers funds (`Shelley/Transition.hs:250-265`); the funds operation checks Mainnet before resolving its own source (`647-655`). Negative controls that retain a noncanonical Byron envelope or move funds conflict resolution before Mainnet fail the intended assertions; restored code passes the focused suite. Valid selected files retain a typed unsupported-file error until the approved reader is implemented. The `genesis-injections` fuzz target mutates complete injection documents, including signed Coin and a file/legacy conflict, and checks canonical address re-parsing for every accepted embedded fund.

The [Byron-origin cost-model oracle](../../fixtures/ntc-golden/byron-cost-models/README.md) executes the unchanged native parameter upgrades on the exact era-capture genesis. It establishes V1-only Alonzo/Babbage models and V1/V3 Conway models. The associated 265-row query-golden migration changes only 68 cost-model subtrees in 25 answers; an inverse byte comparison restores all original answers. It does not claim native equivalence of the complete synthetic query states.

`DuplicateWithdrawalsLedgerSuite`, carried from [#496](https://github.com/KD5UJC-XYZ/scarab/pull/496), keeps the value-conservation regression on native ledger state when the legacy test module is deleted. These are scoped unit/source checks; full scenario evidence belongs in a dated evidence-log entry.

The isolated `InjectionJson` pull reader follows json-stream 0.4.6.1's lexer and `objectItems value`,
used by pinned `Shelley/Genesis.hs:903-925`, and yields each entry's value as `JsonValue` (aeson's
`Value`, as json-stream builds it). Its [123 actual native traces](../../fixtures/reference/injection-json/README.md)
retain raw bytes and chunk sizes, all yielded pairs, remaining bytes and completion/refusal decisions.
Each refusal is a closed typed error for one reachable json-stream message, and its rendered text
equals the native diagnostic, including the Haskell `show` of the element the message prints.
Six traces still request data after three empty feeds; those are reference non-results, not completed
injections or native refusals. The Scala reader exposes the same state. Separate ordering and
20,000-layer small-stack tests exercise incremental delivery and explicit frames. These checks do
not implement hash checking, effectful file reads or genesis source integration, and the permissive
json-stream mechanism is separate from strict raw-genesis JSON admission ([below](#json-files-read-as-aeson-reads-them-497-1572)).

`InjectionJsonSuite` compares every recorded native trace, including the refusal text, and
checks entry ordering and 20,000-level small-stack parsing; the portable native replay compares
the same recorded outputs. On 2026-10-27 at 2f4994c03 the deterministic resource guards passed
and `fuzz 100000 2 1 injection-json` completed its 100,000 cases; an independent differential
run of 12,000 random inputs at random chunk sizes against the native parser matched every
trace, refusal messages included. These are bounded reader checks, not complete file-injection
or whole-genesis gates.

Native Value comparisons include ordered object traversal and unnormalized Scientific coefficient/exponent events. Four ordering assertions fail on the earlier insertion-order reader and pass after matching the installed ordered KeyMap. Serialized native pairs remain unchanged observations in the portable replay; reparsing the formatter's overflowed exponent is not a valid oracle for its in-memory Value. The earlier full fuzz run was stopped when this ordering defect was found; its partial progress is not a completed gate.

## Explicitly unchecked or unconfirmed

Genesis stake pools follow the reference `StakePoolParams` reader in every field ([#283](https://github.com/KD5UJC-XYZ/scarab/issues/283), [#763](https://github.com/KD5UJC-XYZ/scarab/issues/763); the native corpus `fixtures/reference/genesis-pool-fields` and `GenesisPoolFieldsSuite`, which compare every decision and accepted field); malformed UTF-8 in the raw file is refused before them, as the reference refuses it ([below](#json-files-read-as-aeson-reads-them-497-1572)). Hash-checked `InjectionFromFile` support remains [#499](https://github.com/KD5UJC-XYZ/scarab/issues/499), approved for a separate reference-alignment change. The genesis entries of staking, delegs, initialDReps and the injections are not yet compared with the reference's parsers ([#563](https://github.com/KD5UJC-XYZ/scarab/issues/563)), and of several faults in the one Shelley, Alonzo or Conway file the one reported can differ from the reference's ([#1233](https://github.com/KD5UJC-XYZ/scarab/issues/1233); [below](#order-of-the-start-files-1832-1845)). Preserving validation of the tested malformed extra cost model does not establish complete genesis-parser conformance. #496 is a required predecessor of the legacy deletion. Signed reserve arithmetic depends on [#492](https://github.com/KD5UJC-XYZ/scarab/issues/492). Focused boundary tests pass on the integrated arithmetic implementation; final predecessor integration, independent review and complete stage gates remain required. The twelve-case native API corpus covers Addr/Coin serialization and compaction; source-selection ordering is checked against the cited source with Scala regressions, not a claimed whole-transition native oracle. File loading is still unimplemented.

## JSON files read as aeson reads them (#497, #1572)

`NativeJson` mirrors installed Aeson 2.2.5.0's strict byte-to-Value boundary (the parser is the same in 2.2.5.1,
which cardano-node 11.2.4 and the Leios builds link; of their library sources only `src/Data/Aeson/Types/FromJSON.hs` differs):
`bsToTokens` (`Decoding/ByteString.hs:32-126,132-166,182-273`), read into a Value as
`Decoding/Conversion.hs:48-94` does, then `eitherDecodeStrict`'s trailing-input check
(`Decoding.hs:48-53`). `parse` returns the value and where it ends, and `onlySpace` is the separate
`bsSpace` check, so a later typed decoder can run between them as the reference's `ifromJSON` does.
Every original token is validated before first-wins duplicate collapse. Refusals are closed typed
cases that render the reference's message text, including its spelling and its quoting of the
bytes from the comma when an object key is missing after one.

It returns `JsonValue`, aeson's `Value` (`Data/Aeson/Types/Internal.hs:366-372`): objects are the
ordered KeyMap in UTF-8/Text key order. Keys and strings are `JsonKey` and `JsonText`, built as
text 2.1.3's `pack` builds `Text`: an unpaired surrogate in a hand-built string becomes U+FFFD,
and the reader refuses such input before it builds one. Numbers are `Scientific` with the parsed
coefficient and signed-64 exponent, not normalized. Equality, ordering and hashing normalize them, as scientific 0.3.8.1's `Eq`, `Ord` and
`Hashable` do; `JsonValue` ordering is the derived `Ord Value` and `toString` is `Show Value`, with
`Show Scientific`'s text. Explicit frames admit outside-data nesting without a configured depth
cutoff, and equality, ordering, hashing and showing a value walk an explicit stack.

[All 356 actual native cases](../../fixtures/reference/native-json/README.md) retain the 302
original upstream JSONTestSuite parsing inputs and 54 source-derived controls, with no filename
category used as an expected-failure exemption. Full flat Value events make every accepted
primitive/order observable without deep recursive equality, and every refused case's rendered
message equals the native error text. All 356 small-stack Scala checks pass; a combined temporary
last-wins/UTF-16-order/parse-normalization fault failed 22 of them on 2026-10-27, as the corpus
README details, and exact restoration passes.
`JsonValueSuite` compares `show` and `compare` against goldens that GHC 9.10.3 printed in the
pinned reference image. JVM hash values are consistent with equality but are not hashable's
values, an owner decision recorded in [#474](https://github.com/KD5UJC-XYZ/scarab/issues/474#issuecomment-6452723958)
(2026-10-27).

The JSON files the reference reads with aeson's `eitherDecodeStrict` or `eitherDecode` are read from
their bytes through `AesonFile` (ledger): `NativeJson`'s value, handed to the typed readers as a circe `Json`, then the
check for input after the value once the file's typed readers have read it, as the reference checks after
`ifromJSON` (for the genesis files, after the injections' entries and extra cost models too). Those files are the Shelley, Alonzo, Conway and Dijkstra genesis (`readGenesisAny`,
`Cardano/Node/Protocol/Shelley.hs:141` at cardano-node 11.1.3, `:137` at 11.2.4, `:139` at 2d43d1c5), the
checkpoints file (`Checkpoints.hs:73-75`), the topology (`TopologyP2P.hs:58-61`, `eitherDecode`, the same grammar
over a lazy `ByteString`) and the peer snapshot (`TopologyP2P.hs:153-156`), the last three at the same lines in the
three builds, and a Haskell snapshot's `meta` file (`loadSnapshotMetadata`, `LedgerDB/Snapshots.hs:361` at
ouroboros-consensus 82ecba32, `:367` at 88ae3dbc, `:365` at ee9649b0, `eitherDecode`; #1831). A refusal is
`ConfigProblem.AesonSyntax` (`PeerSnapshotError.NotJson` for the peer snapshot, `MetaError.JsonSyntax` for the
`meta` file) and keeps
`NativeJson`'s typed error, whose text is the reference's. The value handed to circe keeps each number's coefficient
and exponent (`AesonFile.numberText` writes a text that reads back to both), and its objects' keys are in the
`KeyMap`'s key order, so a reader that walks an object meets its keys in the reference's order. Such a value may nest
without a limit, so a diagnostic that shows one shows its first 80 characters, written with an explicit stack
(`JsonPreview`), never with circe's printers, which recurse once per level.

The forging key files are read the same way (#1830): the VRF and KES keys and the operational certificate as text
envelopes (`decodeTextEnvelopeJSON`, `cardano-keys/src/Cardano/Keys/Serialise/TextEnvelope.hs:268-270` at cardano-keys
112953f2 and 0250d360, and the same reader in cardano-api 11.6.0.0, which cardano-node 11.1.3 links), where input after
the envelope is refused once its fields are read and before its type is checked; and the BLS key file as a JSON value to
the end of the file first, and then as an envelope or an array of them, the first bad element refused for its own fault
(`readBlsSigningKeys` and `parseBlsJson`, `Cardano/Node/Protocol/Shelley.hs:326-338` at cardano-node 644be620). A VRF or
KES key file as the tools write it is still read in place, so no `String` or `Json` holds its key (`KeyText`): a flat
object whose values are all strings, with no escape in a name or a value, one `type` and one
`cborHex`, even hex whose CBOR is one byte string the codec accepts. Such an envelope of another type is refused there,
and any other text goes through `AesonFile`, as a `String`. A refusal (`ForgeKeyProblem`) holds none of the
file, since any of it can be a part of a key: it names the fault, its field or offset, a length, the envelope type
expected and, when it is one the tools write, the type found. aeson's own message quotes the file.

These differences remain ([#1233](https://github.com/KD5UJC-XYZ/scarab/issues/1233)): the reference requires an envelope's
`description` and that it is a string, which Scarab does not read, so an envelope with none, or with one of another
type, starts Scarab only; and a VRF, KES or certificate file with bytes that are not UTF-8 is refused as `NotUtf8` before
it is parsed, where the reference gives aeson's error.

circe's parser is not used for those files because it reads them otherwise. Its differences, each shown on
circe's parser by `AesonFileSuite` and found by running both over the [native JSON corpus](../../fixtures/reference/native-json/README.md):

| Input | aeson (the reference) | circe's parser |
|---|---|---|
| A repeated key, at any depth | the first value | the last value |
| Invalid UTF-8 in a string (overlong, truncated, a surrogate's bytes, ISO-8859-1) | refused: `Cannot decode input: Data.Text.Internal.Encoding.decodeUtf8: Invalid UTF-8 stream` | read after the bytes are decoded to a `String`, each bad sequence U+FFFD |
| An escaped unpaired surrogate (`"\ud800"`) | refused, as invalid UTF-8 | kept in the string |
| Nesting deeper than circe's limit (an array 4,097 deep fails) | read | refused (`max depth exceeded`) |
| `-0` | the number 0 (a `Scientific` has no negative zero) | kept as `-0` |
| An exponent beyond a machine `Int` (`1e18446744073709551616`) | read modulo 2^64 (`1`) | kept as written |
| An object's keys | in key order (`ordered-keymap`) | in the file's order |
| A byte-order mark | refused | refused, with circe's message |

`scripts/check_json_readers.py` fails on a use of circe's text parser in a main source outside its allowlist
`docs/data/json-readers.json`, and on an allowlisted count that changed ([REF-10](../design-rules.md#ref-10)). What
remains on the list: the node configuration, which the reference reads with the `yaml` package, not aeson's parser
(whether the two read it alike is [#1833](https://github.com/KD5UJC-XYZ/scarab/issues/1833)); and Mithril's
documents, which no reference node reads. The Byron genesis is canonical JSON, read by its own parser
(`CanonicalJson`). The separate permissive json-stream mechanism for injection files must not reuse this strict
grammar.

An `Unknown` cost-model key of the Alonzo genesis is read as aeson's `FromJSONKey Word8` reads it
(`parseBoundedIntegralText`: `scanScientific`, whose grammar allows a sign and leading zeros and wraps the exponent
as a machine `Int`, then `toBoundedInteger`), so `0e-3000000000` is the key 0; of two keys that read as one
`Word8`, the first in key order is kept, as the map instance's `M.insert` into the map of the later keys does.

## Order of the start files (#1832, #1845)

`StartFiles.read` opens the file of each role once and hashes and decodes that one content (`StartFile`), as
`readGenesisAny` and `readCheckpointsMap` do. It takes the files in the reference's order, Byron, Shelley, Alonzo,
Conway, Dijkstra and then the checkpoints, each finished before the next is opened: `mkSomeConsensusProtocolCardano`,
`Cardano/Node/Protocol/Cardano.hs:112-152` at cardano-node 11.1.3, 11.2.4, 2d43d1c5 and 644be620. A file is finished
when it exists, has the listed hash, is JSON, is read by its `FromJSON` instance (the injections' entries and extra cost
models included) and has no input after its value. The Byron genesis differs, in both nodes: it is decoded before its
hash is compared, and what follows its value is not looked at (`CanonicalJson`). The refusals that are Scarab's own,
of a slot length, epoch length or `slotsPerKESPeriod` the reference reads (`ShelleyGenesisFields.genesis`) and of a Byron k of zero
(`ChainStoreK`), are made after every file is read.
`StartFilesOrderSuite` checks each fault of a file against each of every later one; `StartFileSuite` replaces each
file after its first read.

Not aligned ([#1233](https://github.com/KD5UJC-XYZ/scarab/issues/1233)); in each case both nodes refuse the start or
Scarab alone does, and the file or field named can differ:

- Leader credentials: the reference reads the Byron ones after the Byron genesis and the Shelley ones between the
  Dijkstra genesis and the checkpoints (`Cardano.hs:118-120, 146-148` at the four revisions above). Scarab reads a
  pool's keys after all of these files, so of a malformed VRF key and a missing checkpoints file it names the
  checkpoints.
- A pool's `blsKey` under the 11.2 build: Scarab, whose 11.2 layout does not hold one, refuses any non-null `blsKey`
  while it reads the Shelley genesis. With a valid key and a missing Alonzo file it names the key, the reference
  the file.
- The Dijkstra genesis under the 11.1 build: Scarab requires `minPoolMargin` and a Plutus V4 cost model, which
  11.1.3 does not. With a file of only 11.1.3's four fields and a missing checkpoints file it names the Dijkstra
  field, the reference the checkpoints.
- `systemStart`: aeson reads spellings of a time that `Instant.parse` does not, such as `2015-01-03 12:13:00.125Z`.
  With that value and a missing Alonzo file Scarab names the time, the reference the file.
- Within a genesis file: `GenesisSchema` checks every field before the entries of `staking`, `delegs`, `initialDReps`,
  the injections and the cost models are read, and `updateQuorum` is read after `maxLovelaceSupply`. With a malformed
  `updateQuorum` and a malformed `maxLovelaceSupply` Scarab names the second, the reference the first.
- Within the checkpoints file: the reference requires every row to be an object before it reads one
  (`Checkpoints.hs:81-89` at cardano-node 11.2.4), Scarab reads row by row. For `{"checkpoints": [{}, 0]}` it names the
  first row's missing `blockNo`, the reference the second row.

## Shelley genesis numbers and validation (#399)

`Genesis.shelley` reads its fields in the order of `FromJSON ShelleyGenesis` (cardano-ledger
`f649f975`, `Shelley/Genesis.hs:494-512`). `securityParam` is a `NonZero Word64` (aeson's
`FromJSON Word64`: any whole-number notation, `0 .. 2^64 - 1`; zero refused by `nonZeroM`).
`activeSlotsCoeff` is a `PositiveUnitInterval` (`BaseTypes.hs:437-531`): a decimal with at most 19
decimal places once normalized, refused when negative or with an exponent above 19, or the
`{"numerator", "denominator"}` object form of aeson `Integer`s, reduced; both forms are bounded to
`Word64` components and to `[10^-19, 1]`. The failures are typed (`NumberError`), one case for each way the
reference refuses a value; the rendered text is not a conformance claim. The local `GetGenesisConfig` answer reads the coefficient the same way.
`stabilityWindow` and `randomnessStabilisationWindow` are `Word64`: the ceiling of the exact
`3k/f` and `4k/f`, low 64 bits kept (`StabilityWindow.hs:14-35`); callers convert them for their
own slot arithmetic.

`ShelleyGenesisValidation` mirrors `validateGenesis` and `describeValidationErr`
(`Shelley/Genesis.hs:673-762`): `ceiling (3k / f)` in `Double` with `3 * k` wrapping in `Word64`,
at most 64 KES evolutions (`Sum6KES`), and an update quorum above half the genesis nodes. The node
start does not call it, because the reference node does not: cardano-node 11.1.3 instantiates only
the Cardano protocol (`Cardano/Node/Protocol.hs:22-45`), which reads the Shelley genesis without
validating it (`Cardano/Node/Protocol/Cardano.hs:122-125`), and ouroboros-consensus `82ecba32`
(the release that node builds with) calls it only through `assertWithMsg`
(`Cardano/Node.hs:596-597`), a no-op unless the `asserts` flag is set (`Util/Assert.hs:9-13`, flag
default off); release builds leave it off. The node start matches the release node (decided in
#474): the former refusal of an epoch no longer than `4k/f` (`EpochTooShort`) is removed. The
deadlines that subtract a window from the next epoch's first slot are monus, as the reference's
`*-` (`Slot.hs:63-64`): the MIR certificate deadline (`checkSlotNotTooLate`,
`Shelley/Rules/Deleg.hs:396-404`) and the protocol-update point of no return
(`getTheSlotOfNoReturn`, `Slot.hs:106-114`), so a window past that slot gives slot 0, as
`PreConwayRulesSuite` checks for the MIR refusal. Two consensus consequences of short epochs follow
the reference too: a header forecast into an epoch two or more past the ledger keeps the current
distribution and parameters (TICKF, `Shelley/Rules/Tick.hs:185-242`, `Conway/Rules/Tickf.hs:34-66`;
`HeaderRulesSuite`), and the after-voting count uses the release `subSlots`, which wraps rather than
stopping at zero (consensus `82ecba32` `Shelley/Ledger/Ledger.hs:737-741`,
`HardFork/History/Util.hs:25-26`; `MirrorProvenanceSuite`).

Evidence: `PositiveUnitIntervalSuite` (19 against 20 decimal places, `1e-19`, negative before
precision, `0`, `1`, `1e19`, `1e20`, the object form's reduction and `Word64` limits, missing,
floating and over-exponent components, zero denominator, `Word64` and `NonZero` limits, `Show
Scientific`), `EpochGeometrySuite` (the Mainnet, Preprod and Preview windows unchanged, `Word64`
wrap of the windows, the genesis readers), `ShelleyGenesisValidationSuite` (each check at its
boundary, the `Double` case `21 / 0.7`, the `3 * k` wrap, the order of several failures, and the three network configurations passing).

Not the reference's and kept: `EpochGeometry.checked` refuses a slot length or epoch length that is
not positive (an approved deviation, recorded in #474); `ShelleyGenesisFields.genesis` refuses a `slotsPerKESPeriod` of
0 (`SlotsPerKesPeriodZero`), where the reference starts and fails on the first header it judges (an approved deviation,
recorded in #1480); slot lengths are whole
milliseconds (`FractionalSlotMilliseconds`) that a `Long` holds (`SlotMillisecondsOutOfRange`), not `Micro`; `networkMagic`, `epochLength`,
`slotsPerKESPeriod`, `maxKESEvolutions` and `maxLovelaceSupply` are not read with their `Word32` or
`Word64` instances; `NodeSetup` refuses a Byron security parameter above 2^31 - 1
(`SecurityParamBeyondStorage`), because the chain store and the volatile chain count blocks in an
`Int`: an approved deviation, recorded in #474.

## Which genesis's k (#1027)

The release node takes the hard-fork combinator's security parameter from Byron's genesis, whatever
era the chain starts in, and only asserts that Shelley's is equal: ouroboros-consensus `82ecba32`,
`Cardano/Node.hs:847-848` (`k = assert (kByron == kShelley) kByron`), a no-op in release builds as
above. That k configures chain selection, rollback depth, the volatile suffix and the ledger
snapshots (`hardForkConsensusConfigK`, `Cardano/Node.hs:869`) and the storage of every Shelley-based
era (`Cardano/Node.hs:920-929`); the ImmutableDB chunk size comes from the first era's
configuration, Byron's `10k` even when Byron is skipped (`HardFork/Combinator/Node/InitStorage.hs:21-29`,
`Byron/Node.hs:280-286`). Shelley's `sgSecurityParam` is used where the reference uses it: the
TPraos and Praos parameters and their windows, the ledger's `Globals` (cardano-ledger `f649f975`,
`Shelley/Genesis.hs:768-789`) and the Shelley era's forecast. `NodeSetup` follows the same split:
the chain store's k, the default snapshot policy, the header retention's chain term and the
Haskell and Mithril import chunk size take Byron's k; the Shelley geometry keeps Shelley's. On every
public network the two values are equal. A Byron k of zero, which the reference turns into a
`NonZero` with `error` and so stops at its start (`Byron/Ledger/Conversions.hs:44-45`), is refused
at setup (`SecurityParamZero`). Evidence: `GenesisSecurityParamSuite` (unequal values on chains
whose first era is Byron, Shelley or Conway, either one larger, a zero Byron k refused, and a
Shelley value beyond `Int` no longer refused).
