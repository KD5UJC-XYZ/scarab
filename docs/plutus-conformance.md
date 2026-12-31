# Plutus conformance: executed reference boundaries

**Status: Current.** All 1,009 upstream evaluation cases of plutus 1.70.0.0 pass on the node's
evaluator, its own ([ADR 0027, amendment of 2026-11-15](adr/0027-own-uplc-evaluator-as-a-correctness-backend.md#amendment-2026-11-15-the-own-evaluator-is-the-only-evaluator)), with exact recorded results and budgets,
without exclusions, and so do the 906 of them that upstream also gives in Flat form, run from their
`.flat` files. So do the 1,009 cases of plutus 1.71.0.0 and their 906 Flat forms, under that release's
executable's profile ([below](#the-own-evaluator-at-plutus-17100-1099-2026-11-16), #1099).
Ledger admission remains a separate tested boundary; recorded experiments remain tied to their source
revisions.

The original [#155](https://github.com/KD5UJC-XYZ/scarab/issues/155) (AUD-03) triage established
which dependency differences reached ledger validation. That historical classification is retained
below; it no longer excuses an upstream test failure.
The own evaluator runs the complete original corpus with the reference executable's execution profile
([`ConformanceSuite`](../uplc/src/test/scala/xyz/kd5ujc/scarab/uplc/text/ConformanceSuite.scala), [`CekConformanceSuite`](../uplc/src/test/scala/xyz/kd5ujc/scarab/uplc/cost/CekConformanceSuite.scala);
[below](#scarabs-own-evaluator)); until 2026-11-15 `PlutusConformanceSuite` ran it on the Scalus backend. Trigger
details are not written here (see [SECURITY.md](../SECURITY.md)). The corpus, the cost model data
and the parameter-name lists are kept once for every pinned plutus release, in
[`plutus-reference`](../plutus/src/test/resources/plutus-reference/README.md): the newest release
whole, and only the files that differ for an older one. `scripts/plutus_reference.py verify` compares
each release with its pinned upstream archive.

The profile follows `PlutusConformance/CekEvaluator.hs:46-61` at Plutus commit
`507cab8cf6192e5143f12be5b2d3005a2928dc6d`: check the whole term for free variables, then evaluate
the original term with variant E and saturating counting, on the evaluation context and machine
production builds (until 2026-11-15, those of the Scalus backend with its corrected builtin runtimes). Two
settings differ from the ledger's, both because the reference executable differs from the ledger
there. The budget is the counting one (`counting`) where the ledger restricts. `case` on `Data` is
allowed (the executable's default caser is `caseBuiltin`) where the ledger refuses it from protocol
11 until Dijkstra (`caseBuiltinNoData`, `PlutusLedgerApi/Common/Eval.hs:142-146`); the two
`term/constant-case/data` cases are the cases that rest on it, and the suite checks that they fail
with the ledger's setting. No Flat serialization or unit-return wrapper is
inserted before term evaluation. Existing original-byte sidecars still test malformed Value
constants before the dependency text parser can normalize their entries.

All 1,009 upstream cases retain their original expectations; the former six BLS constants, five
saturating `dropList` cases and two Data cases now execute and pass. Until 2026-11-15 a differential
regression ran those same thirteen cases through the previous ledger/Flat harness, reproduced its
mismatches, and required the exact original term result and budget from the corrected profile, and
`PlutusReachabilitySuite` tested the ledger's Flat admission, protocol gates and restricting budgets on
the Scalus backend; on the own evaluator the Flat-decoding corpus and the boundary corpora do
([below](#scarabs-own-evaluator)). A counting-profile success is not a claim that a transaction with that term is admissible.

**The Flat form.** Upstream gives 906 of the 1,009 cases a `.flat` program and a `.flat.expected`
result as well. The other 103 are the text parser's cases under `builtin/parser` and `term/parser`,
which have no Flat form (`dirsWithNoFlatFiles`, `PlutusConformance/Common.hs:149-153`). With
`--format flat` the upstream runner decodes the program as an `UnrestrictedProgram`: no bound on
builtins, constant types or `constr` fields, though `constr` and `case` still need version 1.1.0. It
refuses a variable that no `lam` binds anywhere in the term (`unDeBruijnProgram`, which, unlike the
ledger's scope check, looks inside `constr` and `case`), evaluates with the same profile, and compares
the result with the decoded `.flat.expected` program and the budget with the shared
`.budget.expected` (`Common.hs:347-417,550-575`, unchanged at 1.71.0.0). The own evaluator runs the 906
of 1.70.0.0 that way through its own Flat decoder and machine, all passing
with no exclusion ([below](#scarabs-own-evaluator), ADR 0027). Until 2026-11-15 `PlutusConformanceSuite`
and `PlutusConformance171Suite` ran the 906 of each release through the Scalus backend's Flat walker and
machine, all passing; the own evaluator runs the 906 of 1.71.0.0 the same way
([below](#the-own-evaluator-at-plutus-17100-1099-2026-11-16), #1099). Upstream's `conformance-consistency` check, that each Flat program and result decodes
to what its text form parses to, is mirrored with the own parser and decoder.

## 1. The reference evaluator

Node 11.1.3 (release source revision `938cba990357ae7c4b7f95c8f75dd9d31174bbeb`, archive pinned in
[reference-image.md](reference-image.md)) contains these Plutus packages. The pin is the package
identifiers inside the pinned `cardano-node` executable (SHA-256 `ee396604...a336c3`, the value
`scripts/prepare_reference_image.py` checks), not the cabal index state, which only fixes what the
solver could choose:

| Package | Version in the executable | Source |
|---|---|---|
| `plutus-core` | 1.70.0.0 | IntersectMBO/plutus tag `1.70.0.0`, commit `507cab8cf6192e5143f12be5b2d3005a2928dc6d` |
| `plutus-ledger-api` | 1.70.0.0 | same commit |
| `cardano-ledger-api` / `-core` / `-conway` | 1.14.0.0 / 1.21.0.0 / 1.23.0.0 | cardano-ledger `f649f975` |

The conformance suite we run is `plutus-conformance` of that same commit, so the suite and the node
evaluate with one evaluator. Cost model parameters are protocol parameters (the on-chain lists), not
part of the evaluator; the evaluator selects the *shape* by builtin semantics variant:

| Language | Protocol 5 to 8 | 9 and 10 | 11 |
|---|---|---|---|
| V1, V2 | A (`PlutusLedgerApi/V1/EvaluationContext.hs` 53-57, the same in V2) | B | D |
| V3 (from 9) | n/a | C (`V3/EvaluationContext.hs` 50-53) | E |

The parameter-name lists of 1.70.0.0 (the order of the on-chain list) have 343 names for V1 and for
V2 and 361 for V3 (`ledger-api/` in the 1.70.0.0 view of
[`plutus-reference`](../plutus/src/test/resources/plutus-reference/README.md)). Language and builtin
availability (`PlutusLedgerApi/Common/Versions.hs`, 109-110 and 320-356, transcribed in
[`Availability`](../uplc/src/main/scala/xyz/kd5ujc/scarab/uplc/Availability.scala) and
checked by `AvailabilitySuite`):

| Protocol | V1 gains | V2 gains | V3 gains |
|---|---|---|---|
| 5 (Alonzo) | batch 1 (the Alonzo builtins) | | |
| 7 (Vasil) | | batch 1 and 2 (`serialiseData`) | |
| 8 (Valentine) | | batch 3 (secp256k1) | |
| 9 (Chang) | | | batches 1 to 4 (BLS12-381, Keccak, Blake2b-224, integer/bytestring conversion) |
| 10 (Plomin) | | `integerToByteString`, `byteStringToInteger` | batch 5 (bitwise, Ripemd-160) |
| 11 (van Rossem) | batches 2 to 6 | the rest of batch 4 (BLS12-381, Keccak, Blake2b-224), batches 5 and 6 | batch 6 (`dropList`, arrays, `value` builtins, `expModInteger`, the BLS12-381 `multiScalarMul` of G1 and G2) |

`case` on a constant of a built-in type is refused before protocol 11, allowed from 11 except on
`Data`, and allowed on `Data` from 12 (`Common/Eval.hs` `defaultCaserBuiltinFor`, 142-146).
UPLC program version 1.1.0 (`constr`, `case`) is V3 from 9 and V1/V2 from 11.

Protocol 12 exists only in the Dijkstra of the Leios testnet build, whose node links plutus 1.71.0.0
(`261766ad`): there `case` on `Data` needs program version 1.2.0 as well, and the variants are F and
G. [Plutus at protocol 12](compatibility/plutus-v4-dijkstra.md) records that evaluator, PlutusV4 and
the evidence for them.

## 2. Where a script is decoded and checked

1. `deserialiseScript` (`Common/SerialisedScript.hs` 195-263) is called from the ledger in phase 1 from
   Babbage on, for every Plutus script of the witness set and of the outputs, the collateral return
   included (cardano-ledger `f649f975`, `eras/babbage/impl/.../Rules/Utxow.hs` 234-243,
   `MalformedScriptWitnesses`, `MalformedReferenceScripts`). In Alonzo an undecodable script that a
   transaction needs fails phase 2. It checks the language, the flat encoding with the builtin table,
   the constant type header (at most 32 tags from protocol 11) and the fields of `constr` (at most 1024
   from 11), and decodes `value` constants through `buildValueWith`.
2. `mkTermToEvaluate` (`Common/Eval.hs` 107-130) is phase 2: the UPLC version, then the scope check of
   the applied term (`UntypedPlutusCore/Check/Scope.hs` 28-45). A failure there is a failed script.
3. The machine runs under the cost model and the budget of the redeemer.

### Auxiliary-data admission (#286)

Auxiliary data is decoded structurally before ledger predicates. Its original bytes remain the
input to the auxiliary-data hash; decoding never replaces them with a normalized encoding.
Alonzo and later validate every contained Plutus script with the active language/protocol decoder,
even if the transaction has no phase-2 script or advertises the invalid validity flag. Auxiliary
scripts do not become witness scripts and are not evaluated. A deserializable script containing
`error` therefore differs from malformed Flat bytes.

The correspondence is `Shelley/Rules/Utxow.hs:427–443` (`validateMetadata`) and
`Alonzo/TxAuxData.hs:220–306,369–373` (`decodeAlonzoTxAuxData`, `validateAlonzoTxAuxData`) at ledger
`f649f975`. Structural auxiliary failures stay typed decoding failures. Once decoding succeeds,
hash/presence checks precede script well-formedness; malformed contained Plutus produces the existing
`InvalidMetadata` predicate. Backend unavailability supplies no script verdict and remains typed
unavailability. The same phase-1 check precedes validity-tag/UTXOS checks on serial and prepared
paths, so a refusal discards tentative state before any collateral effects can be published.

The [independent auxiliary corpus](../fixtures/reference/auxiliary-scripts/README.md) contains 490
observations: 324 decoding refusals, 136 valid auxiliary values and 30 invalid Plutus-script values.
It separates structural decoding from the unchanged reference validity predicate. Duplicate sparse
auxiliary fields are refused; top metadata labels become unique from protocol 9, while nested
metadata map keys retain their historical duplicate behavior. The metadata walk is stack safe. The normal era-load driver
also retains signed-reference auxiliary transactions and observed input/output effects separately
from the API corpus. Those comparisons do not measure diagnostic prose; the required remaining parity work is tracked in [#796](https://github.com/KD5UJC-XYZ/scarab/issues/796).

The [historical corpus](../fixtures/reference/auxiliary-historical/README.md) (#290) records
the same unchanged-reference observations for Shelley, Allegra and Mary at protocols 2-4 (504
rows): the 64-byte metadatum bound starts at protocol 3 (Shelley keeps accepting longer values),
only Allegra and Mary read the definite `[metadata, native scripts]` list, tag 259 and Plutus
fields are refused before Alonzo, structure precedes the hash check and the hash covers the
original bytes. Shelley reads the metadata with `ShelleyTxAuxData`; Allegra and Mary use
`AllegraTxAuxDataRep`. Their decoder versions 2, 3 and 4 follow `eraProtVerLow`
(`Core/Internal/Definition/Era.hs:95-109`). Each era's `validateMetadata` judges the decoded value.
`Block.auxiliaryEntries` uses `AuxiliaryScripts.read` for duplicate entries discarded from the block's
map. `HistoricalAuxiliarySuite` replays all 504 rows without exclusions.

## Independent costing and context matrix (2026-10-20)

The remaining admission/context work is at Scarab's ledger integration and verification boundary;
it is not a demonstrated missing Scalus language implementation. The VM dependency remains unchanged
by the expanded costing and context campaigns. Counting-term conformance, script deserialization,
context construction and signed transaction admission are distinct claims.

[#287](https://github.com/KD5UJC-XYZ/scarab/issues/287) adds an unchanged-Haskell
[costing corpus](../fixtures/reference/plutus-costing/README.md): 1,858 original-byte scripts across
all fifteen legal V1/V2/V3 language/protocol profiles from 5 through 11, each under the default
parameters and a second valid model with every parameter doubled. The 55,740 primary observations
agree on decoding, evaluation stage and 37,184 exact successful CPU/memory budgets. Each successful
case also agrees at its exact budget and with either CPU or memory reduced by one: 111,552 additional
restricting observations. Inputs mention all 101 released builtins and sample arithmetic sizing and
diagonal branches, byte-word boundaries, structured Data/list/array/Value sizes, and real crypto.
The cost-shape inventory explicitly identifies unreleased names. These finite grids establish neither
universal equality for all parameter vectors nor consumed-budget equality after failure; the reference
restricting API does not expose failure consumption. This dated comparison does not measure diagnostic prose; it does not satisfy the required remaining parity work in [#796](https://github.com/KD5UJC-XYZ/scarab/issues/796).

[#288](https://github.com/KD5UJC-XYZ/scarab/issues/288) adds an era-dispatched unchanged-Haskell
[context corpus](../fixtures/reference/context-matrix/README.md): 309 cases, including 98 original
signed transaction inputs and 211 clearly labelled API-only derivations. Every legal era/language/
protocol cell is represented: Alonzo 5/6, Babbage 7/8 and Conway 9/10/11. The four historical purposes
and Conway voting/proposing have accepted controls or explicit language refusals. All 214 complete
ordered requests from 174 successful collections match, including full context arguments, clocks,
cost models, scripts and declared budgets. The 135 collection refusals match their ordered typed
categories; Conway also matches complete error CBOR. Evaluation matches 189 successful budgets and
25 failures. Historical reference error bytes are retained without asserting historical wire parity; that separate contract remains [#123](https://github.com/KD5UJC-XYZ/scarab/issues/123).
The observer calls the actual era's API; it does not translate every input as Conway or compare a
Scalus-built context against another Scalus-built context.

Neither API campaign establishes signature checking, complete UTXOW/BBODY admission or collateral
effects for its derived probes. Original signed reference corpora retain those separate claims.
Routine era load [#44](https://github.com/KD5UJC-XYZ/scarab/issues/44) now requires twenty V1/V2
spending/minting controls across Alonzo, Babbage and Conway: successful execution, invalid-tag
collateral consumption and both opposite-validity rejections, with observed normal/collateral inputs
and complete resulting outputs/minted assets. This remains a bounded admission matrix rather than
a Cartesian enumeration of every transaction shape and protocol parameter.

The fixture manifests pin source, input, output, tool and image identities. Both campaigns use
Plutus `507cab8cf6192e5143f12be5b2d3005a2928dc6d` / ledger
`f649f9751074d2ab3de033fc3912f29c9862c1f5`, GHC 9.10.3 and complete Linux/amd64 crypto.
They are correctness measurements, not latency or throughput benchmarks.

### Integrated admission gates (2026-10-21)

Measured source `5b290879b8ca8fe12350696e8ad7cc102d4d61f8`, rebased onto main
`2fcd309047c7935de653fd6fd0f22ec95364c2dd`, passes Docker `check` (6,449 passed,17 optional skips),
331 Python tests and the complete private ledger e2e. All twenty legacy and twenty-four auxiliary
signed controls pass at individually acquired reference era/protocol/points. All 66 Shelley-through-
Conway ledger projections match across 1,691 block applications through epoch17, with zero comparison
mismatches/errors/skips or validation/fatal errors. The [compact admission fixture](../fixtures/reference/plutus-admission/README.md)
retains original signed bytes, effects, all comparison points, commands and full image identities.

The first era-load attempt exposed a bootstrap defect: an extra V2 model in Alonzo genesis was not
adopted at the hard fork. The PV6-to-7 update now installs V1 and V2 together, preserving V1; the pinned
CLI encodes the expected 166/175 parameters and the final live Babbage V2 cases verify adoption.
The first integrated scenario then passed all 44 transaction cases but failed three Alonzo comparisons:
reference JSON normalized pending cost-model CBOR to definite arrays, whereas Scarab's JSON retained
original indefinite arrays. Every one of the 341 parameters already agreed. The driver now strictly
compares complete language-to-ordered-Int64-vector values for only PPUP field18, preserving both raw
encodings as evidence. It refuses duplicate languages, malformed/trailing encodings and changed values,
order or length; other fields remain unchanged. Counterfactual tests fail against the old comparator
and pass the correction. Comparison errors now fail the scenario even when other points match.
The successful run retains all nine affected proposer/point observations, rather than avoiding them.

Extended fuzz passed 84 targets / 33,600,000 cases on `b991c9413`; the subsequent correction changed
only Python comparison/tests and a changelog fragment, leaving all Scala decoders/fuzz sources
identical. The frozen scenario runtime matched all 12,725 build files and 64 dependency jars before
and after check. Fixture manifests' earlier preparation source revisions identify their capture
bases; separately hashed observer/generator tools and this measured source identify the actual tests.
These results add no latency, allocation or throughput claim.

The scenario retained 45 handled rollbacks and seven KeepAlive reconnects. Source/timing evidence
identifies the responder's 97-second idle deadline; an eager reverse-direction responder versus
upstream demand-driven startup is a hypothesis tracked in [#292](https://github.com/KD5UJC-XYZ/scarab/issues/292),
not a newly proved transport root cause or a claim of continuous network health. Pre-Alonzo auxiliary
structure remains [#290](https://github.com/KD5UJC-XYZ/scarab/issues/290). This stage is ready for review;
issue completion still requires main landing and green main CI.

After main advanced with BlockFetch coordination (#289), source `0c94e76a4` was rebased onto
`0a6693fb0` and passed fresh Docker check (6,781 passed/17 optional skips), Python331/331, source-head
CI and the complete e2e:1,656 applications,66 matched projections,44 signed cases,36 handled rollbacks
and seven reconnects; zero comparison/validation/fatal errors. The [separate rebased receipts](../fixtures/reference/plutus-admission/README.md#rebased-integration-gate)
retain new signed bytes/points rather than relabeling the earlier run. All12,804 actual runtime files
and64 jars match the build. The unchanged auxiliary/transaction/fuzz decoder implementation retains
its historical extended-fuzz evidence; new upstream fetch lifecycle/configuration/sampling is covered
by the fresh integration gates, not by claiming an exact-head extended-fuzz rerun.

### Platform boundary

Platform support is separate from these semantic results. The JVM build already uses JNI;
a native executable is not required to support another operating system or CPU. Each target needs
the corrected portable blst library and raw-byte-DST JNI bridge built for its OS/architecture,
packaged with deterministic selection, and exercised on that target with startup known answers,
BLS/DST boundary cases and the reference corpus. An absent or incompatible library must retain the
typed unavailable outcome. Current Linux/amd64 evidence does not certify another target.

A future GraalVM Native Image experiment adds JNI reachability, library packaging/loading and
initialization constraints; it does not remove the native crypto dependency. It is outside this
correctness stage. See the official [JNI design](https://docs.oracle.com/en/java/javase/21/docs/specs/jni/design.html)
and [Native Image JNI requirements](https://www.graalvm.org/latest/reference-manual/native-image/dynamic-features/JNI/).
Exact diagnostic presentation is required by the [ADR 0001 amendment](adr/0001-haskell-node-as-reference.md#amendment-2026-11-04-exact-diagnostic-and-refusal-parity), with incomplete categories tracked in [#796](https://github.com/KD5UJC-XYZ/scarab/issues/796).

## 3. Historical classification of the original 22 cases

The original class labels were (ii), a dependency deviation, and (iii), a harness-profile difference.
They describe the earlier investigation, not exclusions from the current suite.

Original triage counts: **9 are reachable** by a transaction (6 `value` constants, 3 `hashToGroup`), **2 are not a
divergence** (`case` on `Data`), **11 are artefacts of the suite harness** (6 BLS12-381 constants,
5 `dropList`). This agrees with the second audit's split. "Reachable" means that the ledger-level
checks above admit a script that behaves differently from the reference; every reachable script fits
the transaction and block size limits (a few hundred bytes). The pinned Haskell ledger API has now executed every documented boundary at protocols 9, 10 and
11 in V1, V2 and V3: 53 original-byte probes, 477 decoder/evaluator verdicts. Its complete crypto
backend is enabled; no crypto stubs supply evidence. The retained
[oracle recipe and provenance](../scripts/oracle/plutus/README.md),
[original scripts and verdicts](../fixtures/reference/plutus-boundaries/README.md), and
`PlutusBoundaryOracleSuite` bind each row to its script bytes and cost model. All rows agree on
admission and evaluation stage. This API matrix is complemented by four actual reference-node Conway/protocol10 transactions
covering binary-DST success/failure against both validity flags. The same assertions are replayed
through phase2, LEDGER and BBODY. A separate
[complete boundary transaction corpus](../fixtures/reference/plutus-boundary-transactions/README.md)
adds actual reference submissions at observed protocols 10 and 11 for decode limits, applied scope
and wide indices, with both validity flags and both funding/collateral dispositions. Its 36 pinned
API observations apply the exact ignored-context wrapper before evaluation; they are distinct from
the original 477-row API matrix. Transaction-context evidence remains recorded separately.

| Case(s) | Class | Scalus 1.3.0 against the reference (as triaged) | Protocols where it exists | Reachable from a transaction? | Effect | Handling |
|---|---|---|---|---|---|---|
| `parser/value/` `currencyIDs-unordered`, `duplicate-currencyIDs`, `duplicate-tokenIDs`, `empty-tokens`, `tokenIDs-unordered`, `zero-asset` (6) | (ii), now (iii) in the suite | Scalus rebuilds a `value` constant as a normalised map when it decodes, so the malformed constant is accepted (and changed); the reference fails decoding (`PlutusCore/Value.hs` 637-694) | every protocol and language where a script exists: type tag 13 has no protocol gate, only the header size is checked (`SerialisedScript.hs` 199-215, `Versions.hs` 394-399) | yes: any Plutus script in a witness set or an output, whether or not it runs | decode: the reference makes the transaction invalid in phase 1 (Babbage on) or fails phase 2 (Alonzo); we accepted it | fixed on the ledger path by `FlatScan`, which validates the original flat bytes (also a key over 32 bytes and a quantity beyond 127 bits); tests `PlutusReachabilitySuite`, `PreConwayRulesSuite`; the suite now uses original Flat sidecars and removes these six exceptions |
| `semantics/bls12_381_G1_hashToGroup/hash-dst-len-255`, `..._G2_...`, `bls12_381-cardano-crypto-tests/signature/large-dst` (3) | (ii) | the domain separation tag reaches blst as a Latin-1 `String`; a tag with a byte of 0x80 or more (or 0) yields another point (the cases' tags are such bytes: the length 255 is not the cause) | batch 4 builtin: V3 from 9, V1 and V2 from 11 | yes, by a script that hashes with a tag it builds or is given; ASCII tags are right | result: a different point, so a different verdict if the script compares it | fixed in Scalus 1.4.0, whose scalus-crypto-jni passes the tag to blst as bytes on every platform; the earlier Linux/amd64 JNI backport and the other platforms' refusal are removed; the three exceptions remain removed |
| `term/constant-case/data/data-01`, `data-02` (2) | (ii), now (iii) | Scalus refuses `case` on `Data` below protocol 12 and applies the fields from 12, as the reference ledger does; the suite's executable uses `caseBuiltin` with `Data` | `Data` case from 12 only | no: the reference ledger uses `caseBuiltinNoData` at 11 and refuses too | none at protocols 5 to 11 | executes and passes under the upstream Data-case profile; separate regression tests retain the ledger protocol boundaries |
| `parser/bls12-381/{G1,G2}/{zero,on-curve-bit3-clear,on-curve-bit3-set}` (6) | (iii) | the previous Scarab harness round-tripped a BLS12-381 constant through flat; flat has no such constant, and Scalus's encoder writes an application of `uncompress`; a flat byte string that does carry the constant tag is refused by the reference (`Flat Element` instances) and by Scalus alike | batch 4 | no: the decode failure is the same | none | direct parsed-constant evaluation passes the original result and budget; Flat admission remains separately tested |
| `semantics/dropList/dropList-09`, `-10`, `-14`, `-15`, `-16` (5) | (iii) | the suite counts the budget with saturating arithmetic (the maximum); in restricting mode both run out of budget; only the units reported after the failure wrap negative in Scalus; the cost never wraps to a small value | batch 6: V3, V1, V2 at 11 | the script fails in both; phase 2 failure ignores the units spent | none on the verdict; the reported units on a failure | saturating counting now passes the original result and budget; separate restricting-budget tests retain ledger failure checks |

## 4. Ledger admission rules

[#166](https://github.com/KD5UJC-XYZ/scarab/issues/166) (protocol-11 decode limits) and
[#167](https://github.com/KD5UJC-XYZ/scarab/issues/167) (closedness of the applied term, variable
indices kept at 64 bits) are the same kind of difference. They are fixed by the same pass over the
flat bytes that handles the `value` constants:

- A constant whose type header exceeds 32 tags, or a `constr` with more than 1024 fields, does not
  decode from protocol 11 (below it there is no bound). A header is always odd, so the boundary is 31
  against 33.
- The scope check is phase 2 (`EvalFailure.OpenTerm`) and mirrors `checkScope`: it applies to
  variables, lambdas, applications, `force` and `delay`, and does not look inside `constr` fields or
  `case` terms. Original variable indices are checked as Word64 values: 65-bit naturals fail decoding. Wide
  indices under the checked syntax fail scope setup. Under skipped `constr`/`case` subterms, an
  internal open-variable view preserves deferred evaluation: ignored variables succeed, evaluated
  ones fail at runtime, exactly as measured in the reference. Original bytes still supply hashes
  and the scope check. The repair walks 20,000 levels on a 256 KiB stack.

## 5. Implementation and remaining scope

From 2026-11-15 until the opt-in `--plutus-vm scalus` CLI was wired on 2026-12-16 (per the 2026-12-14 ADR 0027 amendment), the node's only evaluator was its own, the `uplc` module
([ADR 0027, amendment of 2026-11-15](adr/0027-own-uplc-evaluator-as-a-correctness-backend.md#amendment-2026-11-15-the-own-evaluator-is-the-only-evaluator), [below](#scarabs-own-evaluator)); since 2026-12-16 it remains the default and forging evaluator while unmodified upstream Scalus `1.5.0` is available as an opt-in evaluation-only second VM behind `--plutus-vm scalus` ([ADR 0027, amendment of 2026-12-14](adr/0027-own-uplc-evaluator-as-a-correctness-backend.md#amendment-2026-12-14-re-adopting-scalus-as-an-opt-in-compatible-second-vm)). It evaluates Ed25519 and
secp256k1 on the JVM (the `crypto` module and Bouncy Castle) and BLS12-381 on jblst's portable libblst
([ADR 0025](adr/0025-jblst.md)), `hashToGroup` included, with the tag passed as bytes; its costing and budget arithmetic are the reference's (`SatInt`, the costing oracle;
IN-84, [#485](https://github.com/KD5UJC-XYZ/scarab/issues/485)). The complete upstream suite of
1.70.0.0 passes 1,009/1,009 cases from their text programs and 906/906 from their Flat programs on it,
with zero exceptions, under its own term/counting profile. Until 2026-11-15 the Scalus backend
evaluated the cryptographic builtins on `libscalus_crypto` of scalus-crypto-jni
([ADR 0020](adr/0020-plutus-native-crypto-through-scalus-crypto-jni.md)), whose start-up check computed
the `hashToGroup` known answers for a non-ASCII tag, and its wrapper brought the budget arithmetic to the
reference's (`ReferenceCosting`, `ReferenceBudget`); the same corpus passed on it.

An implementation limit is `Phase2.Outcome.Unavailable` and `LedgerFailure.Unavailable`, regardless
of the transaction validity flag. It supplies no script verdict and no consensus predicate failure.
Unavailable decoder attempts are not retained by the bounded program cache, and the evaluator keeps no
answer that is no verdict (`ScarabEvaluator`). The cache keeps the programs evaluations admit, not
refusals, within a number of entries and an estimate of the heap they hold (`ScarabEvaluator.Programs`,
`ProgramWeight`); phase-1 well-formedness reuses a kept program and keeps none of its own. The node's
supervision boundary handles unavailability as
unavailable validation. This remains distinct from
reference-proven setup, scope, budget and runtime script failures.

Whole-transaction context findings REF-01/02/03 have their own recorded reference transactions and
regressions. Four binary-DST validity-tag reference transactions additionally agree at phase2,
LEDGER and BBODY, using the same harness. `BoundaryTransactionsSuite` separately replays complete
V3 boundary submissions, including phase-1 decode refusals that cannot supply a collateral verdict.
The malformed Byron reference transactions are covered by the separate #171 oracle;
this Plutus API matrix does not replace it. IN-74 to IN-77 are decided in
[implementer-notes.md](implementer-notes.md); filing upstream remains the owner's decision.

## Spending-datum admission and arguments (#177)

Context construction preserves the reference's optional datum. An absent datum witness becomes
two V1/V2 arguments or V3 spending info with `Nothing`, matching `getAlonzoSpendingDatum`
(`Alonzo/UTxO.hs:229–240`), `toLegacyPlutusArgs` (`Alonzo/Plutus/TxInfo.hs:184–194`) and
`toPlutusArgs` (`Conway/TxInfo.hs:754–766`) at cardano-ledger `f649f975`.
The phase1 required-hash check remains independent of translation and of the validity flag.

The [retained actual reference corpus](../fixtures/reference/spending-datum/README.md) has18
complete Conway/protocol10 transactions: V1/V2/V3 missing/supplied/no-datum cases with both flags.
All six missing-witness cases are refused with `MissingRequiredDatums`; V1/V2 no-datum cases
are unspendable, while the valid V3 no-datum control enters a block. Four controls are included
with shared-chain confirmation and 14 cases are refused; original signed bytes, raw refusal
CBOR and funding/script/collateral effects are retained. `SpendingDatumSuite` checks standalone
context arguments separately from phase1 and complete LEDGER/BBODY verdicts. Translation-error
payload parity is covered by the context-collection corpus below (#176).

## Context collection and failure payloads (#176)

`CollectError` retains the reference's closed `NoRedeemer`, `NoWitness`, `NoCostModel` and
`BadTranslation` envelope. Translation errors retain input/output sources, the four distinct
Conway governance fields with full payloads, reference-input sets and invalid redeemer pointers.
Voting procedures retain the ballot and optional anchor; ledger governance projects only the ballot.
Original `TxBody.raw` remains the transaction-ID source, and the persisted vote/snapshot format is unchanged.

The collector mirrors `Alonzo/Plutus/Evaluate.hs:141–185` at `f649f975`: visit required scripts in
reference purpose order, prepend successes and missing-redeemer errors, and skip subsequent model/context
preparation after any error. Missing redeemers still prepend after a setup error. Cost-model lookup is
per prepared purpose, including multiple languages; there is no global model preflight. Missing script
witnesses are filtered by the reference resolver and rejected separately by phase1; `NoWitness` is not
reachable through this collector. Every context is prepared before evaluation. Implementation
unavailability remains a separate typed outcome and cannot become a script or predicate failure.

The [reference corpus](../fixtures/reference/context-errors/README.md) records 24 actual signed PV10
submissions (12 included/12 refused), plus 145 unchanged-source API cases including the original 24 and
42 retained Conway transactions. The 79 derived probes are API-only and explicitly do not claim signature
revalidation or ledger admission. All 91 measured collection failures and 14 direct certificate-purpose
constructor encodings agree byte-for-byte; ten actual full context refusals agree with LocalTxSubmission.
Noncanonical pool relay/metadata and proposal parameter-update controls establish typed diagnostic
normalization while preserving original signed bytes and body hashes. Reference lists keep the measured
nonempty-list framing. Small-stack regressions exercise 20,000 errors, distinct pointers and anchored votes.
Broader CEK aggregation/log behavior is separate from this context-collection boundary.

## Recorded transactions' contexts (#43, 2026-11-16)

The contexts of the recorded chain transactions had Scalus's ledger-to-Plutus translation as their
only second builder, and that went with the Scalus backend. The unchanged context-matrix observer now
collects them ([corpus](../fixtures/reference/recorded-contexts/README.md)): all 45 recorded Preview
transactions and all 4 recorded preprod ones, at each one's own era (Babbage 7 and 8, Conway 10 and
11), protocol version and network clock, 253 requests in PlutusV1, V2 and V3, the same requests the
own evaluator replays against the reference in `RecordedRequestOracleSuite`; and four
API-only variants of a recorded vote with five voters (script and key committee members, script and
key DReps, a pool) written out of `Ord Voter` order, whose voting redeemers sit at the indices of
`Ord Voter` (collected), of the transaction's order and of canonical CBOR key order (refused for the
script voters they miss), and at every index. `RecordedScriptContextsSuite` requires the node's
requests in the reference's order, every argument byte for byte, and its refusals for the same voters
in the same order. The 158 requests of one preprod transaction are kept as digests (the SHA-256 of
the script and of each argument) for the size of their answer; that and the clock each side reads are
on the corpus page.

## Original CBOR byte-string chunks

`PlutusData.decode` and `fromNode` enforce the original per-chunk 64-byte bound for byte strings
and tag 2/tag 3 bignum payloads. The joined value may be larger: chunks of 64 and 1 are valid;
a definite 65-byte value or an indefinite string containing one 65-byte chunk is refused.
`ByteStringChunks` examines retained original framing after generic CBOR syntax validation,
so it does not confuse the joined payload size with an individual chunk's length. Construction
of an in-memory `PlutusData.B` remains independent of wire admission, and `serialiseData`
writes longer payloads in bounded chunks.

This follows `PlutusCore/Data.hs:232-265` at the pinned Plutus `507cab8c` revision. The
[native CLI corpus](../fixtures/reference/plutus-data-chunks/README.md) retains twelve exact
parser/hash verdicts for bytes and positive/negative bignums. `PlutusDataChunkSuite` reproduces
six incorrect pre-fix admissions, checks the typed refusals and both public decoder entry points,
and preserves all six accepted native hashes. The same original inputs seed the existing
`plutus-data` fuzz target. These are parser/hash observations, not signed transaction verdicts.

Validation on the combined `edb5eef7` main baseline: Docker `check` passes 5,575 tests with
17 optional-data skips and no failures; the affected four-seed campaigns pass 3.6 million inputs
across whole transactions, block preparation, Leios blocks and Plutus Data. The private seven-era
e2e reaches Conway epoch 17 with 1,678 applied blocks and 65 equal ledger comparisons. One Conway
comparison has no stable sampling bracket; none differs. The run records 43 rollbacks and seven
reconnects, with no validation, fatal or CPU-starvation errors. These operational observations
are separate from the twelve exact parser/hash cases above.

## Scarab's own evaluator

The node evaluates and admits its scripts by default (and for all forging runs) with the `uplc`
module ([ADR 0027](adr/0027-own-uplc-evaluator-as-a-correctness-backend.md)), through
[`ScarabEvaluator`](../plutus/src/main/scala/xyz/kd5ujc/scarab/plutus/ScarabEvaluator.scala). It
maps the own evaluator's results onto the algebra of `ScriptEvaluator`: a refusal of `deserialiseScript` and the program-version check of `mkTermToEvaluate`
are decoding failures, the scope check `OpenTerm`, an overspent budget `OutOfBudget`, any other failure
of the machine a script failure; a defect of the implementation and any
`Throwable` that reaches the adapter are no verdict, never a failure of the script. The typed detail of
its failures names their cases only, never a constant or a term of the script; a failure's text also
carries the script's own `trace` output. The earlier patched Scalus backend and `--plutus-vm` flag
were removed on 2026-11-15; unmodified upstream Scalus `1.5.0` was re-adopted by the 2026-12-14 ADR
amendment and wired into the node behind opt-in `--plutus-vm scalus` as an evaluation-only second VM
on 2026-12-16 ([flags](running/flags.md), [Scalus evaluation](design/scalus-evaluation.md)).

The module's own evidence is against the reference: the 1,009 cases of
the conformance corpus with their results and budgets
([`ConformanceSuite`](../uplc/src/test/scala/xyz/kd5ujc/scarab/uplc/text/ConformanceSuite.scala),
[`CekConformanceSuite`](../uplc/src/test/scala/xyz/kd5ujc/scarab/uplc/cost/CekConformanceSuite.scala)),
the 906 of them in Flat form through its own Flat decoder, run as the upstream runner runs them with
`--format flat`
([`FlatConformanceSuite`](../uplc/src/test/scala/xyz/kd5ujc/scarab/uplc/flat/FlatConformanceSuite.scala),
which also mirrors upstream's `conformance-consistency` check: each Flat program and result decodes to
what the own text parser reads from the `.uplc` and `.uplc.expected` files),
the costing oracle
([`CostingOracleSuite`](../uplc/src/test/scala/xyz/kd5ujc/scarab/uplc/cost/CostingOracleSuite.scala)),
the Haskell verdicts of the boundary corpora through the ledger's evaluation
([`LedgerBoundaryOracleSuite`](../uplc/src/test/scala/xyz/kd5ujc/scarab/uplc/ledger/LedgerBoundaryOracleSuite.scala)),
and the Flat-decoding corpus's deserialisation and program-version admission
([`FlatReferenceCorporaSuite`](../uplc/src/test/scala/xyz/kd5ujc/scarab/uplc/flat/FlatReferenceCorporaSuite.scala)).
The integration adds:

- [`ScarabEvaluatorSuite`](../plutus/src/test/scala/xyz/kd5ujc/scarab/plutus/ScarabEvaluatorSuite.scala):
  each row of the mapping, and the own evaluator's protocol-12 and defect handling;
- [`RecordedRequestOracleSuite`](../ledger/src/test/scala/xyz/kd5ujc/scarab/ledger/RecordedRequestOracleSuite.scala):
  every script request the ledger collects for the recorded Preview and preprod transactions, judged by the
  pinned Haskell evaluator of plutus 1.70.0.0
  ([fixture](../fixtures/reference/plutus-recorded-requests/README.md)), collected again and evaluated through
  `ScarabEvaluator` with the same stage, error class and constructor, budget on success and on failure, and
  logs;
- [`PlutusBackendProbeSuite`](../node/src/test/scala/xyz/kd5ujc/scarab/node/mempool/PlutusBackendProbeSuite.scala)
  and [`PlutusBackendBlockProbeSuite`](../node/src/test/scala/xyz/kd5ujc/scarab/node/forge/PlutusBackendBlockProbeSuite.scala):
  a backend with no verdict on anything, put where the node puts its backend (the mempool's admission, a
  block's rules serial and prepared, and `MirrorRules` on a forged block with a Plutus reference script),
  must be asked and must leave the transaction or the block without a verdict. `Main` gives the
  mempool, the rules and the forger the one backend, `PlutusBackend.default`; that wiring has no runtime
  probe;
- the nightly devnet era walk, `devnet.py e2e` ([runbook](running/devnet.md)): the follower judges the
  Plutus transactions of the e2e load and is held to its gates against the reference (no validation error,
  every ledger comparison and same-point whole state matched). The load's Plutus cases are few, so this
  shows the evaluator wired into a following node, not coverage of the evaluator.

**What went with the Scalus backend (2026-11-15).** `PlutusBackendDifferentialSuite`, which ran both
backends on every script request the ledger collects from the recorded Preview and preprod transactions
and from the reference corpora the ledger and node suites judge, and compared verdicts, failure classes
and, on successes, execution units and logs; the switch that ran the suites of `ledger`, `consensus`,
`storage` and `node` on either backend (`PlutusBackends`, the system property `scarab.plutus.vm`); the
nightly e2e's second follower; and the suites that tested the Scalus backend itself: its machine and
hooks, the corrections of its builtins and budget arithmetic, its Flat walker, its native library, and
its agreement with the reference corpora, among them `PlutusConformanceSuite` and
`PlutusConformance171Suite`. Every suite that needs an evaluator runs the own evaluator, and the `uplc`
suites above are its evidence against the reference. `BlstCheckMain` evaluates its BLS12-381 scripts with
the node's evaluator. The differential's comparison of the recorded Preview and preprod requests is replaced by
`RecordedRequestOracleSuite` (above), against the reference rather than a second implementation; the
reference corpora it also covered keep their own oracle suites.

**Evidence (2026-11-12, at `860684ae2`, the integration's draft head on top of the WP8 oracles;
`scripts/preflight --check` passed again at `b736b7fa7` and, after the rebase onto `f1f553c1d`, at
`766324062`).** `check` passes on
the default backend. With `scarab.plutus.vm=scarab` the suites of `ledger` (9,093), `consensus` (477),
`storage` (709, 10 skipped for want of optional data) and `node` (3,656, 8 skipped: the recorded Preview
and preprod replays, the Mithril and preprod snapshot acceptances and the boundary digest, which need
external data, and two `ReferenceRefusalSuite` cases set aside on either backend for the text of a
`PlutusFailure`, #491) pass. Two `ledger` assertions had named the Scalus backend's cause of a decoding
failure; they now name each backend's exact typed cause. `PlutusBackendDifferentialSuite` compared 752
requests (V1 224, V2 289, V3 239; on the own evaluator 607 successes, 123 script failures, 12 scope, 8
decoding and 2 budget failures): no difference in verdict or failure class, the successes also agreed in
execution units and logs (the suite compares units and logs on successes only), and every request has a
verdict from both. A fatal-injection case of `FollowerStallSuite` fails intermittently on either
backend (it involves no script); it passed in these runs.

### The BLS12-381 builtins, three ways (#2056)

`BlsOracleSuite` (`uplc`) and `ScalusBlsThreeWaySuite` (`plutus-scalus`) hold the Scarab VM's BLS12-381 operations and
Scalus's to the answers of the pinned Haskell modules on 4,446 generated cases: the resulting point, boolean or refusal of
all 19 builtins ([corpus](../fixtures/reference/plutus-bls/README.md),
[oracle](../scripts/oracle/plutus/bls/README.md)). All three run blst, at v0.3.17 (Scarab) and v0.3.15 (the other two), so
3,296 of the named cases also carry the answer of plain integer arithmetic that uses no BLS library. A
library that is to replace blst in the Scarab VM implements `BlsBackend` in the test tree and replays the same corpus.

## The own evaluator at plutus 1.71.0.0 (#1099, 2026-11-16)

The own evaluator implements plutus 1.71.0.0 (`261766ad`) at every protocol version
([ADR 0027, amendment of 2026-11-15](adr/0027-own-uplc-evaluator-as-a-correctness-backend.md#amendment-2026-11-15-plutus-17100-and-protocol-12));
[Plutus at protocol 12](compatibility/plutus-v4-dijkstra.md) lists what 1.71.0.0 changes against
1.70.0.0, with the lines at both pins, and where each change reaches. Its conformance evidence, with
no exclusion and no tolerance:

| Corpus | Profile | Result |
|---|---|---|
| plutus 1.70.0.0, 1,009 cases (906 with a Flat form) | the 1.70.0.0 executable's: variant E with its defaults, `case` on `Data` in every program | every result and budget, text and Flat (`ConformanceSuite`, `CekConformanceSuite`, `FlatConformanceSuite`); 423 single applications costed as recorded (`ConformanceCostingSuite`) |
| plutus 1.71.0.0, 1,009 cases (906 with a Flat form) | the 1.71.0.0 executable's (`CekEvaluator.hs:47-62`): variant G with E's defaults, the caser of protocol 12 for each program's version | every result and budget, text and Flat (`Conformance171Suite`, `CekConformance171Suite`, `FlatConformance171Suite`); 423 single applications costed as recorded (`ConformanceCosting171Suite`) |
| [generated scripts](../fixtures/reference/uplc-generated-171/README.md), 3,800 | the ledger's: `deserialiseScript` and `evaluateScriptRestricting` of unchanged plutus 1.71.0.0, protocols 5 to 12, V1 to V4 | the same admission, stage, error, budget and logs for every script (`GeneratedOracle171Suite`); the 3,000 of protocols 5 to 11 get 1.70.0.0's verdicts |

The 1.70.0.0 oracles of the test tree (the costing oracle, the boundary corpora, the generated
scripts of [uplc-generated](../fixtures/reference/uplc-generated/README.md)) replay through the
1.71.0.0 evaluator with 1.70.0.0's default lists and agree, as they did before.
