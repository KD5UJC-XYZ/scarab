<!-- SPDX-License-Identifier: Apache-2.0 -->
# Design rules

**Status: Current.** The rules Scarab's code follows: the single home of each rule, which
[AGENTS.md](../AGENTS.md) and [CONTRIBUTING.md](../CONTRIBUTING.md) link and the guards cite. Why a
rule exists is in its ADR or in the owner's decision, which links its row in the
[decisions register](decisions.md). How work is tracked is in [process.md](process.md),
and the gates of a change in [CONTRIBUTING.md](../CONTRIBUTING.md#gates-and-ceremony-by-level-of-change).

Three requirements of the owner underlie the rules (owner's decisions, 2026-10-15 and 2026-11-14,
[decisions register](decisions.md#code)):
- write functional, type-safe code that leans on the compiler to enforce correctness as far as it can;
- keep using `Ask`, `Stateful`, Reader and the other capabilities of cats-mtl, and lean on the compiler with
  syntax classes, implicit derivation, givens and `using` clauses: elegant Scala, with type parameters wherever
  they fit;
- make code correct by construction, not correct by the order of its operations.

## How to read a rule

Each rule has an ID (`ERR-3`) and an anchor of the same name in lower case (`#err-3`) that does not
change when its heading does. An ID is never renumbered or reused: a retired rule keeps its ID and its
heading, its text struck through (`~~…~~`), with a link to what replaced it. A rule states:

- **the rule**, precisely enough that a reviewer can say yes or no;
- **scope**, one or more of:
  - *main*: `src/main` of every module except `tools`, those under `tools/`, and `warts` (the design rules' own warts, which run
    in the compiler), including the commands the node ships in package `xyz.kd5ujc.scarab.node.tools`;
  - *tools*: `src/main` of the sbt module `tools` and of the modules under `tools/`, the programs run by hand
    ([TOOL-1](#tool-1));
  - *tests*: every other Scala source, the suites and their helpers;
- **exceptions**, and how a kept site is marked. Unless a rule says otherwise, a kept site that a wart
  refuses carries `@SuppressWarnings(Array("<the wart's full name>"))` on its smallest definition
  (`org.wartremover.warts.<Wart>`, or `xyz.kd5ujc.scarab.warts.<Wart>` for the design rules' own), with a
  comment giving the reason, and other kept sites carry the comment alone;
- **enforcement**: the compiler option, the wart, the guard script, or *review only*. *Review only; a
  guard is planned* means no tool checks the rule yet: a reviewer does;
- **why**: the ADR, or the owner's decision with its date and a link to its row in the
  [decisions register](decisions.md); never a quotation ([DOC-4](#doc-4)).

A new general rule, and a change to one, comes here, with a sweep of the tree for other occurrences
([owner review feedback](../CONTRIBUTING.md#owner-review-feedback)).

<a id="approval"></a>
## What approval is

Where a rule needs the owner's approval ([REF-4](#ref-4), [REF-5](#ref-5), [REF-6](#ref-6), [REF-8](#ref-8), [FMT-1](#fmt-1)), the
approval is the owner's explicit answer, given in the chat session doing the work, to an explicit question asked
there before the work is written. That is the chat session the work is being done in, not one persistent session:
sessions end, and each asks for the work it does. The owner is the owner of this repository: a role, not a GitHub
account, and not the person an agent works for unless that person holds the role (owner's decision, 2026-11-25,
[decisions register](decisions.md#process)).

- A subagent cannot obtain approval. It stops and reports to its lead, and the lead asks the owner in the chat
  session doing the work.
- An outside contributor's own session cannot obtain approval either: nothing said there is approval. The
  contributor's agent writes the question into its pull request and does not do that part of the work. The question
  is asked again, explicitly, in the chat session in which the owner reviews or lands the pull request, which becomes
  the chat session doing the work; that part waits for the owner's answer there.
- The work records the question as it was asked and the owner's decision in neutral words, never the owner's exact
  answer, with the UTC times the question was asked and the decision given (in the pull request, and where a rule
  says, in a register). That record is evidence of an approval given in the chat session doing the work, never an
  approval itself.
- No comment, label, review, commit, ADR, decisions row, document or memory is approval, whoever wrote it and through
  whichever account. No rule depends on a GitHub account: the owner's agents act through more than one.
- The decisions already recorded in the [decisions register](decisions.md) and in ADR amendments stand, and are not
  re-litigated. A new decision is recorded there as evidence of the answer that made it.

## What enforces the rules today

| Mechanism | Where it is set | Scope | What it refuses |
|---|---|---|---|
| Scala compiler | `build.sbt`, `ThisBuild / scalacOptions` | main, tools, tests | every warning, through `-Werror`; the warnings on are `-deprecation`, `-feature`, `-unchecked`, `-Wunused:imports`, `privates`, `locals`, `explicits`, `implicits`, `patvars` and `nowarn`, `-Wshadow:all`, `-Winfer-union` ([ERR-1](#err-1)), `-Wimplausible-patterns`, `-Wrecurse-with-default`, `-Wwrong-arrow` and `-Wenum-comment-discard`, plus Scala 3's own (a match that is not exhaustive among them). Generated sources are silent |
| `-Wsafe-init` | `build.sbt`, `scarab(...)` | main | a field read before it is initialised |
| WartRemover | `build.sbt`, `disallowedWarts` | main; not `tools`, not generated code | the 15 warts listed under [FUN-1](#fun-1); `Wart.LeakingSealed` ([ERR-1](#err-1)) and `Wart.Enumeration` ([TYP-6](#typ-6)); and `Wart.ArrayEquals`, `Wart.SynchronizedValueBasedClasses`, `Wart.StringPlusAny`, `Wart.Product`, `Wart.RedundantConversions` and `Wart.SizeIs`, which no rule names. `DisallowedWartsSuite` (tools tests) shows that each fires, except `Wart.ThreadSleep`, whose probe `scripts/check_test_sleeps.py` would count as a sleep |
| The design rules' own warts | `warts/` (a project of the build), `ruleWarts` in `build.sbt` | main; not `tools`, not generated code | `SystemTimeAndUnsafeRun` ([EFF-5](#eff-5), [EFF-6](#eff-6), [ERR-4](#err-4)), `FloatingPointInLedger` ([ARI-1](#ari-1)) and `BuildMatches` ([REF-9](#ref-9)), as errors; `StringControlFlow` ([STR-3](#str-3)), as a warning that `-Werror` makes an error, outside the parsers of `project/StringParsers.scala` ([STR-2](#str-2)), where `-Wconf` silences it. Each message names its rule. Each wart's Scaladoc says what it reports and what it does not see; its suite in `warts/src/test` shows each kind, and `DisallowedWartsSuite` that each fires in the build |
| `@tailrec` | at the definition | all | a call to itself that is not in tail position |
| scalafmt | `.scalafmt.conf`, `scalafmtCheckAll` in `check` | all | a file not formatted |
| scalafix | `.scalafix.conf`, `scalafixAll --check` in `check` | all | imports not laid out as `OrganizeImports` is configured: one group, the order as written, unused imports not removed. It is the only rule configured |
| Python guards | `scripts/check_*.py`, run by `scripts/preflight` and the CI `scripts` job | as each rule says | as each rule says; each script's docstring has its detail |
| Documentation check | `scripts/check_docs.py`, a guard like the others | `docs/**/*.md`, `README.md`, `AGENTS.md`, `CONTRIBUTING.md` and `changes/README.md`, outside fenced code; the other `changes/*.md` for relative links only | a new broken link or anchor, missing path or symbol, unregistered pin or stale "current" version. A finding listed in `docs/data/docs-check-baseline.json` passes, and one fixed must leave it; accepting a new one means rewriting the baseline, a diff a reviewer sees |
| Crypto guards | `.github/workflows/security.yml`: semgrep with `.semgrep/scarab-crypto.yaml`, and `scripts/check_crypto_guard.py` | semgrep: every Scala and Java source but `tools`, `target` and `fixtures`; the containment guard: every Scala and Java source but `target`, `.git`, `.cache` and `fixtures`, so that it sees a reference that escapes its package | [CRY-1](#cry-1) |
| Secret-path timing | `.github/workflows/secret-timing.yml`, nightly and on demand: `SecretPathTiming` (`tools`) run by `scripts/secret_timing.py` | the time of VRF proving, the VRF output and KES signing and evolution, and of the multiplications they make, against their secret, in a JVM on a GitHub-hosted runner | a leak of a secret path's time as the rule of [timing of the secret paths](running/secret-timing.md#the-nightly-check) confirms it ([CRY-1](#cry-1)); what it warns of, refuses and cannot see is there. It measures, it proves nothing |
| Java sources guard | `scripts/check_java_sources.py`, a guard like the others, against `docs/data/java-sources.json` and `docs/data/java-throw-baseline.json` | every tracked `.java` file under a `src/main/` directory, `tools` included | a Java main source that is not on the list or a listed one that is gone ([FUN-2](#fun-2) (f)); a Unicode escape in one, or a character javac ignores inside a token; and a count of `throw` in one, comments and literals aside, above the baseline ([ERR-4](#err-4)), which only shrinks, so a count cannot rise unless the change rewrites the baseline, a diff a reviewer sees |
| Secret scan | gitleaks with `.gitleaks.toml`, in CI and `scripts/preflight` | full history | committed secrets ([FMT-3](#fmt-3)) |
| SPDX step | `.github/workflows/ci.yml`, "SPDX header on every script and workflow" | `.py`, `.yml` and `sbtw` under `scripts/` and `.github/workflows/` | a file without the header ([CMT-4](#cmt-4)) |
| PR policy | `scripts/pr_policy.py`, on every pull request event | pull request title, body, changed paths, comments and reviews (for the independent review, [CONTRIBUTING.md](../CONTRIBUTING.md#independent-review)); when the storage format guard changes, its `ONE_OFF_PATHS` as the pull request leaves it and the states of the pull requests it names; the pull request's files, as data | a missing level, a level below its floor, or a missing or malformed "Deviations from the reference" or "Gaps" section ([REF-7](#ref-7)); a storage format change whose title, paths or "Storage format change" section do not follow [FMT-1](#fmt-1); a change of the guard whose one-off exceptions name a merged pull request ([FMT-1](#fmt-1)); a change of a control file that is not a `ci` pull request of its own ([CONTRIBUTING.md](../CONTRIBUTING.md#commits-and-pull-requests)); files the storage format guard of the default branch refuses, or a symbolic link among them ([FMT-1](#fmt-1)) |
| Storage format guard | `scripts/check_storage_format.py`, a guard like the others, against `docs/data/storage-format.json`; and as the default branch holds it, over the pull request's files, in the PR policy | the persisted-format surface its docstring lists | any change to that surface ([FMT-1](#fmt-1)) |
| Shard report check | `scripts/ci_test_shards.py verify`, in CI's "Scala tests and native guards", against `scripts/ci_test_skips.json` | the JUnit report of every suite of `check` | a suite without exactly one report from its shard; a report whose counts are not those of its test cases, or that holds a test case of another suite or one name twice; a failed or errored test case; a suite that reported no test case; a skipped test the allowlist does not list; and an allowlist entry whose test did not skip or whose suite the plan does not hold ([CNF-2](#cnf-2)). A suite whose every test case is a listed skip passes |

<a id="eff"></a>
## Effects and capabilities

<a id="eff-1"></a>
### EFF-1. Tagless final, with capabilities through cats-mtl

Code that performs effects is written against algebras over `F[_]`. It takes its environment, state,
typed errors and accumulation as cats-mtl capabilities (`Ask`/`Local`, `Stateful`, `Raise`/`Handle`,
`Tell`) in `using` clauses, not as concrete types. Interpreters are chosen in `Main`.

- **Scope:** main.
- **Exceptions:** none.
- **Enforcement:** review only.
- **Why:** [ADR 0002](adr/0002-tagless-final-and-cats-mtl.md); owner's decision, 2026-10-15
  ([decisions register](decisions.md#code)).

<a id="eff-2"></a>
### EFF-2. `IO` only at the edge

`cats.effect.IO` and `IOApp` appear only in `Main`, in the commands of package
`xyz.kd5ujc.scarab.node.tools`, in `tools` and in tests. Everything else is polymorphic in `F`. Running an
effect from outside `F` is [EFF-5](#eff-5)'s concern, not this rule's.

- **Scope:** main.
- **Exceptions:** none.
- **Enforcement:** review only; a guard is planned.
- **Why:** [ADR 0002](adr/0002-tagless-final-and-cats-mtl.md) and its amendment of 2026-10-25 (the log is
  not an exception).

<a id="eff-3"></a>
### EFF-3. Pure rules

Ledger, consensus, mempool and chain-selection rules are pure functions over values. Effects wrap them,
not the other way around.

- **Scope:** main.
- **Exceptions:** none.
- **Enforcement:** review only.
- **Why:** [ADR 0002](adr/0002-tagless-final-and-cats-mtl.md).

<a id="eff-4"></a>
### EFF-4. No hidden global state

No state lives outside the values and the effect interpreters that own it. A memoising cache is an
instance created in a `Resource` (`VerificationCache`) and handed to the pure rules through a read
interface (`Verdicts`).

- **Scope:** main.
- **Exceptions:** none.
- **Enforcement:** review only.
- **Why:** [ADR 0002](adr/0002-tagless-final-and-cats-mtl.md): effects must be swappable for tests and
  simulation.

<a id="eff-5"></a>
### EFF-5. No `unsafeRun*`

No `unsafeRunSync`, `unsafeRunAndForget`, `unsafeToFuture` or other `unsafeRun*` call, wherever it can be
avoided. A suite returns its effect to the test framework, or runs it under `TestControl`.

- **Scope:** main, tools, tests.
- **Exceptions:** the one bridge for a third-party callback that must run an effect from outside `F`, and
  may block for it (a JVM signal handler, a library's log hook), is a `Dispatcher` owned by a `Resource`.
  The site carries a comment that gives the callback's contract.
- **Enforcement:** in main, `SystemTimeAndUnsafeRun` refuses an `unsafeRun*` or `unsafeTo*` of an `IO`, a
  `SyncIO` or a `Dispatcher` (kind `unsafe-run`); the bridge carries
  `@SuppressWarnings(Array("xyz.kd5ujc.scarab.warts.SystemTimeAndUnsafeRun"))`. In tools and tests, review
  only.
- **Why:** owner's decision, 2026-11-14 ([decisions register](decisions.md#code)).

<a id="eff-6"></a>
### EFF-6. Time comes from `Clock[F]`

Code reads the time only through `Clock[F]` (`realTime`, `monotonic`, `timed`). It never calls
`System.currentTimeMillis`, `System.nanoTime`, `Instant.now` or any other reading of the system clock.

- **Scope:** main, tools, tests.
- **Exceptions:** the timed region of a measurement tool ([FUN-2](#fun-2) (e)), where `Clock[F]` would add
  allocation to what is timed. The site carries a comment that says so.
- **Enforcement:** in main, `SystemTimeAndUnsafeRun` refuses a reading of the system clock (kind
  `wall-clock`; its Scaladoc lists the methods); a timed region carries
  `@SuppressWarnings(Array("xyz.kd5ujc.scarab.warts.SystemTimeAndUnsafeRun"))`. In tools and tests, review
  only.
- **Why:** owner's decision, 2026-11-14 ([decisions register](decisions.md#code)); [ADR 0002](adr/0002-tagless-final-and-cats-mtl.md): time is
  an effect, swappable for tests (`TestControl`).

<a id="err"></a>
## Errors

<a id="err-1"></a>
### ERR-1. Closed, domain-specific error types

Every failure is a case of a closed (sealed or enum), domain- or service-specific error type. Pure code
returns `Either[DomainError, A]`. Effectful code raises through `Raise[F, E]` and handles through a
lexically scoped `Handle.allow` (`PeerError`, `ChainError`, `ValidationError`, `StorageError`, `ForgeError`,
`ConfigError`).

- **Scope:** main, pure functions included.
- **Exceptions:** tests and tools ([TST-1](#tst-1)).
- **Enforcement:** in part. `-Winfer-union` refuses a type argument inferred as a union, such as the error type
  of an `Either` built from two error types, so that a union of errors is declared where it is meant: an alias
  such as `Praos2.Failure`, or a union written in a signature or a type argument. `Wart.LeakingSealed` refuses a
  descendant of a sealed type that is neither final nor sealed, which would open the type. The rest is review
  only.
- **Why:** [ADR 0002](adr/0002-tagless-final-and-cats-mtl.md);
  [domain and service errors](design/domain-errors.md).

<a id="err-2"></a>
### ERR-2. Typed causes survive every layer

A layer that wraps an error keeps its typed cause. Text is rendered from an error only for logs, CLI
output or wire presentation, never to carry the error to another layer.

- **Scope:** main.
- **Exceptions:** tests and tools ([TST-1](#tst-1)).
- **Enforcement:** review only.
- **Why:** [ADR 0002](adr/0002-tagless-final-and-cats-mtl.md).

<a id="err-3"></a>
### ERR-3. No stringly typed errors

No `Either[String, …]`, declared or inferred. No generic `Failure(message: String)` wrapper, or other
case whose content is free text, stands in for domain cases: such a wrapper is not a migration to domain
error cases.

- **Scope:** main.
- **Exceptions:** tests and tools ([TST-1](#tst-1)), except that the guard scans every tracked Scala
  file, so it refuses a declared `Either[String, …]` there too.
- **Enforcement:** `scripts/check_error_channels.py` refuses a declared `Either[String, …]`. An inferred
  `Left("…")` and a free-text case are review only. The free-form strings left in error types are tracked
  in [#386](https://github.com/KD5UJC-XYZ/scarab/issues/386).
- **Why:** [ADR 0002](adr/0002-tagless-final-and-cats-mtl.md).

<a id="err-4"></a>
### ERR-4. No exceptions for domain errors

A domain error is never thrown (`throw`, or a call that throws, such as `sys.error` or `require`), and
never raised as an exception: neither a `Throwable` made to be raised nor a domain error goes to
`raiseError`, and a domain error is raised through cats-mtl `Raise`. A `Throwable` passed on as it came (a
caught exception, a defect's cause) may be raised again. An exception that is not ours (IO, a
library) is caught at the boundary only. There it becomes a typed case: `StorageError` or `PeerError`
where it is that layer's failure, and otherwise a case that says it is a defect. It is never "the peer is
unavailable".

- **Scope:** main.
- **Exceptions:** tests and tools ([TST-1](#tst-1)); a callback whose contract signals failure by
  exception ([FUN-2](#fun-2) (c)); the Java sources of [FUN-2](#fun-2) (f), a library in this rule's sense,
  whose decoders return a result (`Optional`) and whose `throw`s are left only where no input reaches them:
  checks of an argument their callers fix (an array's length, the range of a digit or an integer, an
  exponent), a constant that decodes, the decoding of the Elligator map's point, and a JDK without
  SHA-512. The Scala entry points of `crypto` that reach them (signature, VRF and KES verification, VRF
  proving, KES signing, evolution and key loading) take sized types or check sizes first, and are total over
  byte input: for bytes of any length and content they return a verdict, a refusal or a typed case (null is
  no input; no caller passes it). The verifiers and the VRF prover's hash to curve keep a catch at the
  boundary, typed as a defect, for what the JDK can throw there (no provider of SHA-512) and a null
  argument. The KES and VRF signing keys find the JDK's SHA-512 digest once, where they are made or read,
  and refuse with a typed case when none is supplied or it cannot be copied
  (`Sum6KesSigning.Failure.Sha512Unavailable`, `Draft03Prover.Failure.InternalFailure`); every hash of
  their secrets after that works on a copy of the digest found, made without asking the JDK again
  (`Sha512.Digests`), so a key that exists signs, proves and evolves with no failure of that kind, and with
  no catch. That holds for a digest whose copy depends on its class only, as the JDK's does; a provider
  whose copy could fail later would throw beneath them, and the node types that as a defect where it calls
  the key (`HotKeys`' `Fibers.scoped` when it signs, evolves or proves, `KeyGuard.loaded` when it starts).
  The VRF prover's hash to curve, of public inputs, asks the JDK for SHA-512 on each proof
  (`Draft03Math.hash`), and its catch types the JDK's refusal as `InternalFailure`. A start types what
  reading the key files throws (`ForgeError.KeyFilesDefect`).
- **Enforcement:** `Wart.Throw`, and `SystemTimeAndUnsafeRun` in main: `sys.error`, `require`, `assume`,
  `assert`, and `raiseError`, `raiseWhen`, `raiseUnless`, `fromOption` and `fromEither` of a `Throwable` made
  for it (by `new`, by a factory, in a `val` or in a `Left` made for `fromEither`) or of a value of one of
  our types (kinds `raise-constructed` and `raise-domain-error`); its Scaladoc lists what it does not see. The wart refuses a defect too (a
  precondition of the caller, the failure of one of our own constants), which is not a domain error: such
  a site is kept with `@SuppressWarnings(Array("xyz.kd5ujc.scarab.warts.SystemTimeAndUnsafeRun"))` and its
  reason. In the Java sources of [FUN-2](#fun-2) (f), `scripts/check_java_sources.py` refuses a source whose
  count of `throw` is above its baseline, `docs/data/java-throw-baseline.json`, which only shrinks, so a
  count cannot rise unless the change rewrites the baseline as well, a diff a reviewer sees; a `throw`
  replaced by another in the same file is not seen. It refuses a Unicode escape in them too, and a
  character javac ignores inside a token, either of which could hide one. `EntryPointTotalitySuite` (crypto tests) feeds every entry point that reaches them bytes of every
  length and content, one input past each size limit they check, and inputs one bit from accepted ones,
  and fails on an exception. That no remaining `throw` is reached from outside input is review only, and so
  is the rest.
- **Why:** [ADR 0002](adr/0002-tagless-final-and-cats-mtl.md);
  [ADR 0017](adr/0017-fibers-end-with-values.md); the owner's ruling of 2026-11-14 (a domain error goes
  through `Raise`, not `raiseError`); for the Java sources of [FUN-2](#fun-2) (f), the owner's decisions of
  2026-11-26 ([decisions register](decisions.md#code)).

<a id="err-5"></a>
### ERR-5. No partial accessors

No `.get`, `.toOption.get`, `.head`, `.last`, `Map` or indexed `apply`, or other partial accessor, on a
value that is not provably present. Use the total form instead: `fold`, `getOrElse`, a typed error or a
non-empty type ([TYP-5](#typ-5)).

- **Scope:** main.
- **Exceptions:** tests and tools ([TST-1](#tst-1)); a value whose presence a comment at the site proves,
  marked as a kept site.
- **Enforcement:** `Wart.OptionPartial`, `Wart.TryPartial`, `Wart.EitherProjectionPartial` and
  `Wart.IterableOps`. `Map` and indexed `apply` are review only.
- **Why:** [ADR 0002](adr/0002-tagless-final-and-cats-mtl.md).

<a id="str"></a>
## Strings are values

<a id="str-1"></a>
### STR-1. A String is output or parser input

A `String` is produced for output (a log line, CLI output, wire text, a rendered error), or read once by a
parser at a boundary ([STR-2](#str-2)). Between the two, text is a typed value.

- **Scope:** main.
- **Exceptions:** none.
- **Enforcement:** review only; a guard is planned. Leftovers are tracked under
  [#386](https://github.com/KD5UJC-XYZ/scarab/issues/386).
- **Why:** owner's decision, 2026-11-14 ([decisions register](decisions.md#code)); [ADR 0002](adr/0002-tagless-final-and-cats-mtl.md): no
  string-based control flow.

<a id="str-2"></a>
### STR-2. Parsers, and the tables they need

A parser is code whose input is text from outside the process (CLI arguments, the environment,
configuration, genesis or topology files, HTTP, text fields on the wire) and whose result is a typed value
or a typed error ([TYP-2](#typ-2)). A table a parser needs (for example the Plutus cost-model parameter
names) lives inside the parser. Its names become typed parameters when they are decoded, and nothing looks
them up by name later.

- **Scope:** main.
- **Exceptions:** none.
- **Enforcement:** review only, except one part: `scripts/check_text_policy.py` refuses, in `ledger` main, a
  read of a CBOR text field (`Value.Text`) outside its shared reader (`CborRead.text`) and the sites the
  guard allowlists with a reason.
- **Why:** owner's decision, 2026-11-14 ([decisions register](decisions.md#code)).

<a id="str-3"></a>
### STR-3. No decision depends on a String's contents

Outside a parser, no decision depends on the contents of a String:
- no `==` against a String;
- no `match` on a String literal;
- no `startsWith`, `contains`, `matches` or regular expression;
- no `Map[String, _]` or `Set[String]` in domain state;
- no identifier built by concatenation.

- **Scope:** main.
- **Exceptions:** none.
- **Enforcement:** `StringControlFlow` refuses, in main outside the parsers listed in
  `project/StringParsers.scala` ([STR-2](#str-2)), an equality of two Strings, a `startsWith`, `endsWith`,
  `contains` or `matches`, a regular expression, a `match` with String literal patterns, and a lookup in a
  `Map[String, _]` or a `Set[String]` by a key that is not a literal; its Scaladoc lists what it does not
  count as a decision. A site kept outside those files carries
  `@SuppressWarnings(Array("xyz.kd5ujc.scarab.warts.StringControlFlow"))` and its reason. A `Map[String, _]`
  held in domain state and an identifier built by concatenation are review only.
- **Why:** owner's decision, 2026-11-14 ([decisions register](decisions.md#code)); [ADR 0002](adr/0002-tagless-final-and-cats-mtl.md).

<a id="fun"></a>
## Functional style and the narrow imperative exceptions

<a id="fun-1"></a>
### FUN-1. Functional code by default

Code is functional. It has no `var`, `while`, `return`, `null`, cast or type test, mutable collection,
`try`/`catch`/`finally`, `???`, `Thread.sleep` or global execution context. Effects use `Resource`,
`bracket` and `attempt`. Java's mutable and atomic types, `synchronized` and `@volatile` are mutable state
too, and fall under the same rule.

- **Scope:** main.
- **Exceptions:** only those of [FUN-2](#fun-2), marked as [FUN-3](#fun-3) says. Neither the warts nor the
  `try` guard reach `tools` or tests.
- **Enforcement:** WartRemover refuses, in the main sources of every module but `tools`, with generated
  code excluded: `Wart.Var`, `Wart.While`, `Wart.Throw`, `Wart.Return`, `Wart.Null`, `Wart.AsInstanceOf`,
  `Wart.IsInstanceOf`, `Wart.MutableDataStructures`, `Wart.OptionPartial`, `Wart.TryPartial`,
  `Wart.EitherProjectionPartial`, `Wart.IterableOps`, `Wart.TripleQuestionMark`, `Wart.ThreadSleep` and
  `Wart.GlobalExecutionContext` (`disallowedWarts` in `build.sbt`). `scripts/check_imperative.py` refuses a
  new `try`, `catch` or `finally` in the same sources, against `docs/data/imperative-baseline.json`, which
  only shrinks. Java's mutable types, `synchronized` and `@volatile` are review only, and so is the style of
  a Java source: no wart and no guard of this rule reads Java; the guard of [FUN-2](#fun-2) (f) holds which
  Java sources there are, and [ERR-4](#err-4)'s their `throw`s.
- **Why:** owner's decision, 2026-10-15 ([decisions register](decisions.md#code));
  [#650](https://github.com/KD5UJC-XYZ/scarab/issues/650).

<a id="fun-2"></a>
### FUN-2. The narrow imperative exceptions

Imperative, side-effecting code is kept only for:
- (a) a performance-critical path, with profiling or benchmark evidence recorded in
  [performance.md](performance.md) and a written reason for that specific path;
- (b) a third-party interface that requires it;
- (c) a callback whose contract signals failure by exception or keeps its state by mutation, in the
  smallest definition that implements it;
- (d) secret key material that must be erased in place, so that no copy outlives its use (a KES signing key
  evolves by zeroing the periods it leaves, `Sum6KesSigning.SigningKey`);
- (e) the timed region of a measurement tool, where a wrapper would add allocation to what is timed
  (`TimingProbeMain`);
- (f) the Java main sources of `crypto`: the vendored curve arithmetic (`com.weavechain.curve25519` and
  `com.weavechain.subtle`), kept in its upstream's imperative form; `VartimeEd25519`, which reworks that
  arithmetic in place for (a)'s reason; and the variable-time VRF math adapted from CCL (`Draft03Math`,
  `Ed25519Point`). They are the whole of the Java in main, and another Java main source is a change to this
  list.

- **Scope:** main.
- **Exceptions:** this list is the whole of them.
- **Enforcement:** review only: a reviewer checks that a kept site names one of (a) to (f), except that for
  (f) `scripts/check_java_sources.py` refuses a Java main source (a tracked `.java` under any `src/main/`
  directory of the repository, `tools` included) that `docs/data/java-sources.json` does not list, and a
  listed one that is gone: the list changes, by hand, in the change that adds or removes the source.
- **Why:** owner's decision, 2026-10-15, and for (f) 2026-11-25 and 2026-11-26
  ([decisions register](decisions.md#code)); [performance.md](performance.md) holds the measurements.

<a id="fun-3"></a>
### FUN-3. A kept site is marked and contained

A kept imperative site carries `@SuppressWarnings(Array("<the wart's full name>"))` on its smallest
definition, with a comment that names its measurement, the library contract, or why it is erased in place
or timed. Its mutation stays local, behind a pure interface or an effect interpreter. An exception changes
the implementation style only: typed errors ([ERR](#err)), capability scope ([FIB](#fib)) and hashed bytes
([BYT-1](#byt-1)) still apply.

- **Scope:** main.
- **Exceptions:** a Java source of [FUN-2](#fun-2) (f) carries no annotation, since no wart reads it; the
  containment binds it all the same. `scripts/check_imperative.py` refuses a new `try`, `catch` or `finally`
  in Scala whatever its reason.
- **Enforcement:** the warts refuse an unmarked site. The comment and the containment are review only.
- **Why:** [#650](https://github.com/KD5UJC-XYZ/scarab/issues/650).

<a id="fib"></a>
## Fibers

<a id="fib-1"></a>
### FIB-1. A fiber never raises through a capability it did not create

A `Raise` from `Handle.allow` is valid in the fibers of its scope only. Raised in any other fiber, it is
an exception that nobody catches.

- **Scope:** main.
- **Exceptions:** none.
- **Enforcement:** review only. In tests, [TST-3](#tst-3) turns such an exception into a failure.
- **Why:** [ADR 0017](adr/0017-fibers-end-with-values.md).

<a id="fib-2"></a>
### FIB-2. A fiber that outlives the call ends with a value

A fiber that outlives the call (`background`, `supervise`, a kept `start`) runs its body in a scope of its
own, and returns `Either` at its boundary (`Fibers.scoped`, `Fault.fiber`). Its owner raises the value again
in its own fiber (`Fibers.land`, `Fault.land`). A channel or client takes the caller's `Raise` as a `using`
clause instead of holding one. [ADR 0017](adr/0017-fibers-end-with-values.md) has the worked example.

- **Scope:** main.
- **Exceptions:** none.
- **Enforcement:** review only.
- **Why:** [ADR 0017](adr/0017-fibers-end-with-values.md).

<a id="fib-3"></a>
### FIB-3. A fiber joined at once may use its owner's capabilities

A fiber that its owner joins at once (`race`, `parSequence`, `Compute.within`) may use the owner's
capabilities.

- **Scope:** main.
- **Exceptions:** none.
- **Enforcement:** review only.
- **Why:** [ADR 0017](adr/0017-fibers-end-with-values.md).

An exception that is not ours is wrapped where it enters, as [ERR-4](#err-4) says.

<a id="fib-4"></a>
### FIB-4. A critical component waits only through catalogued capabilities or locks

A component of the critical lane (forging, Leios voting, the selection of the chain they extend, the node-to-node
replies with protocol deadlines) takes its capabilities as nominal types certified not to wait on anything outside
the node's memory: a pipe, a disk, a socket, a client or a fiber of a lower lane (`NonWaiting`, such as
`CriticalLog` and `Handoff`; `Log.In[Lane.Critical, F]`). It never takes an open trait a waiting interpreter also
implements, nor a whole queue. Where it needs a lower lane's answer, it waits through the nominal capability of a
catalogued must-deliver edge (`MustDeliver`); a step's watch of a signal up to the step's own deadline is one such
edge. Its dispatch loop, and no step, may wait for its next work through a catalogued input, a capability with the
receiving end only.

- **Scope:** main.
- **Exceptions:** the waits that ADR 0029 admits, each listed in `docs/data/lane-edges.json` with its decision and
  its suites: must-deliver edges, inputs, computations off the pool that keep to the node's memory, and in-memory
  locks whose holders do bounded work. The catalogue has sections for must-deliver edges and locks; those for inputs
  and computations off the pool come with the first component that needs them.
- **Enforcement:** the compiler, wherever a type can express it: each capability's constructor is private to its
  certified interpreter's package, and `LaneSuite` shows that a critical component given a logger that can wait,
  or a queue's `offer`, does not compile. `scripts/check_lanes.py` checks what the types cannot: each non-waiting
  capability's law suite, each must-deliver edge's decision or Gap, and, in a critical component's sources, each
  call that can wait (`blocking`, a queue's `offer` or `take`, a lock, a `Deferred`), lexically, against the
  catalogue. Review covers what a lexical check misses.
- **Why:** [ADR 0029](adr/0029-lanes-the-critical-path-never-waits.md).

<a id="tst"></a>
## Tests

<a id="tst-1"></a>
### TST-1. What binds tests

Tests are exempt from the error-type, no-throw and no-partial-accessor rules ([ERR-1](#err-1) to
[ERR-5](#err-5)), because the suite contains the failure. Tests still follow the other rules that name
them in their scope. In particular:
- no sleeps ([TST-2](#tst-2));
- `FailsOnUncaught` on suites that start fibers ([TST-3](#tst-3));
- no `unsafeRun*` ([EFF-5](#eff-5)) and no system clock ([EFF-6](#eff-6));
- assertions on typed errors, not on message text ([TST-4](#tst-4)).

`tools` follows the rules of tests, except in its timed regions ([TOOL-2](#tool-2)).

- **Scope:** tests, tools.
- **Exceptions:** as stated.
- **Enforcement:** the warts and `-Wsafe-init` do not apply to tests or `tools` (`build.sbt`).
- **Why:** owner's decision, 2026-11-14 ([decisions register](decisions.md#code)).

<a id="tst-2"></a>
### TST-2. Tests do not sleep

No sleep, delay, timer or yield orders fibers, waits for a state or paces a poll loop. A test waits on a
`Deferred`, a latch, a change signal or a report of the code under test. It may instead run in `Settled`
(network test tree; its Scaladoc says what `settle` waits for). Time is driven with `TestControl` (`tick`,
`advanceAndTick`) or `Settled.timed`. A poll that the guard does not see (`ref.get.iterateUntil(p)`) is
forbidden all the same.

- **Scope:** tests, tools.
- **Exceptions:** none. A new sleep is refused even for a bounded negative observation.
- **Enforcement:** `scripts/check_test_sleeps.py` refuses a new sleep, delay, timer, yield or sleep-poll
  helper in a Scala source outside `src/main` (its docstring lists the calls), against
  `docs/data/test-sleep-baseline.json`, which only shrinks: the change that removes a site commits the
  smaller baseline. It cannot tell `TestControl`'s clock from the wall clock, so it refuses a new
  virtual-time sleep too. It does not read `tools/src/main`, where the rule is review only.
- **Why:** a sleep bets on scheduling and hides a race behind the same observable
  ([#870](https://github.com/KD5UJC-XYZ/scarab/issues/870)).

<a id="tst-3"></a>
### TST-3. Suites that start fibers extend `FailsOnUncaught`

A suite that starts a fiber extends `FailsOnUncaught`, so an exception that no one catches fails the
suite. The trait is in codec's test tree, which the tests of every module that has such a suite depend on. It
sees only the fibers of the suite's own runtime. A suite that must run on a runtime of its own (one that controls
its queues, say) checks that runtime's failure reporter itself, as `ParallelPlutusSuite` does.

- **Scope:** tests.
- **Exceptions:** the suites recorded in `docs/data/uncaught-fiber-baseline.json`, which only shrinks. A
  program run in `TestControl` has a runtime of its own, which the trait does not see: the test asserts the
  outcomes of the fibers it starts there.
- **Enforcement:** `scripts/check_uncaught_fibers.py` refuses a suite that starts a fiber, itself or in a test
  type it extends, without the trait. A fiber that a helper object starts for a suite is left to review.
- **Why:** [ADR 0017](adr/0017-fibers-end-with-values.md).

<a id="tst-4"></a>
### TST-4. Assertions on typed errors, not on message text

A test that expects a failure asserts its typed error case, or that case's fields. It does not assert on
rendered text (`getMessage`, `toString`, a substring of either).

- **Scope:** tests, tools.
- **Exceptions:** a test of the rendering itself (a log line, CLI output, wire text; [CNF-3](#cnf-3)).
- **Enforcement:** review only; a guard is planned.
- **Why:** owner's decision, 2026-11-14 ([decisions register](decisions.md#code)); [ERR-2](#err-2).

<a id="tst-5"></a>
### TST-5. Concurrency tests evaluate their waits first

A concurrency test evaluates a blocking latch wait or join before it passes the result to an MUnit
assertion. Clue capture holds the suite monitor while it evaluates an assertion, so a worker's assertion
can deadlock with a parent's asserted wait. Latches are released, and owned workers finished, in
guaranteed cleanup. Positive synchronization uses an observable condition or a controlled schedule.

- **Scope:** tests.
- **Exceptions:** none.
- **Enforcement:** review only. `scripts/flaky_tests.py` files an issue for a test that failed and then
  passed on the same commit.
- **Why:** MUnit's clue capture, as stated; [TST-2](#tst-2).

<a id="tst-6"></a>
### TST-6. Laws and properties

A new algebra or stateful structure gets cats-laws, monocle-law or ScalaCheck properties (round trips,
model equivalence, rollback), not only examples.

- **Scope:** tests.
- **Exceptions:** none.
- **Enforcement:** review only.
- **Why:** [ADR 0002](adr/0002-tagless-final-and-cats-mtl.md).

<a id="cnf"></a>
## Conformance

<a id="cnf-1"></a>
### CNF-1. Upstream cases run whole

Original upstream cases run without Scarab-specific expected-failure lists, masked fields or numeric or
rounding tolerances. Historical non-conformance, and ledger or transaction reachability, do not justify
omitting a case: they are reasons to fix the implementation, or to match the upstream harness profile.

- **Scope:** tests.
- **Exceptions:** a specific JVM limitation, with a minimal reproducer, evidence of the platform limitation,
  the exact affected cases and an issue with a removal condition.
- **Enforcement:** `scripts/check_test_coverage.py` validates fixture identities, provenance and each
  declared comparison scope. A skipped case fails CI unless `scripts/ci_test_skips.json` lists it
  ([CNF-2](#cnf-2)); that no upstream case is listed there is review only.
- **Why:** [ADR 0001](adr/0001-haskell-node-as-reference.md).

<a id="cnf-2"></a>
### CNF-2. Incomplete is not a pass

A missing implementation or a missing fixture makes its gate explicitly incomplete; it never counts as a
conformance pass. Environmental availability skips and intentionally partial projections are reported
with their scope, separately from conformance results. Neither establishes agreement for the cases or
fields not tested.

- **Scope:** tests, and every report of a conformance result.
- **Exceptions:** none.
- **Enforcement:** in CI, `scripts/ci_test_shards.py verify` refuses a suite that reported no test case and a
  skipped test that `scripts/ci_test_skips.json` does not list with the environment variables or data it waits
  on and the issue that owns running it; it prints the listed skips with what they wait on. A suite whose every
  test case is a listed skip passes, as an environmental skip reported with its scope. Reports of conformance
  results are review only.
- **Why:** [ADR 0001](adr/0001-haskell-node-as-reference.md).

<a id="cnf-3"></a>
### CNF-3. Diagnostics and refusals as the reference presents them

Diagnostic and refusal presentation follows
[ADR 0001's diagnostic-parity amendment](adr/0001-haskell-node-as-reference.md#amendment-2026-11-04-exact-diagnostic-and-refusal-parity),
which is the authoritative policy. A staged printer change identifies the categories it covers and links
the remaining inventory under [#796](https://github.com/KD5UJC-XYZ/scarab/issues/796).

- **Scope:** main, tests.
- **Exceptions:** those the amendment states, and no other.
- **Enforcement:** review only.
- **Why:** [ADR 0001](adr/0001-haskell-node-as-reference.md), amendment of 2026-11-04.

<a id="tool"></a>
## Hand-run programs

<a id="tool-1"></a>
### TOOL-1. A program run by hand lives under `tools/`

A program run by hand (a benchmark, a probe, the writer of a fixture or golden) lives in the `tools`
module by default (`tools/runMain <class>`), in the package of the code it exercises, never in a test tree. One that
needs a library the `tools` module does not depend on lives in a module of its own under `tools/`, as
`tools/scalus-ledger-eval` does. `tools` may use every module's test kits. Data the suites read stays in the test
tree. The `src/main` of `tools` and of such a module holds the entry points and the code they share with their own
suites. A command the node ships (package `xyz.kd5ujc.scarab.node.tools`) is not a program run by hand.

- **Scope:** main, tools, tests.
- **Exceptions:** none.
- **Enforcement:** review only; a guard is planned.
- **Why:** programs run by hand are never tests and never shipped (`build.sbt`, `tools`).

<a id="tool-2"></a>
### TOOL-2. `tools` follows the rules of tests

`tools` follows the rules of tests ([TST-1](#tst-1)), except in a timed region ([FUN-2](#fun-2) (e)), which
may read the system clock and mutate.

- **Scope:** tools.
- **Exceptions:** as stated.
- **Enforcement:** `build.sbt` drops `-Wsafe-init` and the wart errors for `tools`. The rest is review only.
- **Why:** owner's decision, 2026-11-14 ([decisions register](decisions.md#code)); `build.sbt`.

<a id="typ"></a>
## Types: correct by construction

Make code correct by construction, not correct by the order of its operations (owner's decision, 2026-11-14,
[decisions register](decisions.md#code)). Types carry as much of the correctness as the compiler can check.

<a id="typ-1"></a>
### TYP-1. Illegal states are unrepresentable

A value that can be constructed is valid. An invariant is carried by a type (an ADT, an opaque type, a
type parameter), not by the order in which code calls its checks.

- **Scope:** main.
- **Exceptions:** none.
- **Enforcement:** review only.
- **Why:** owner's decision, 2026-11-14 ([decisions register](decisions.md#code)); [ADR 0002](adr/0002-tagless-final-and-cats-mtl.md).

<a id="typ-2"></a>
### TYP-2. Parse, don't validate

A check of input returns the proof type (an opaque, refined or ADT value), not a `Boolean` or the input
unchanged.

- **Scope:** main.
- **Exceptions:** none.
- **Enforcement:** review only.
- **Why:** owner's decision, 2026-11-14 ([decisions register](decisions.md#code)).

<a id="typ-3"></a>
### TYP-3. Opaque types with smart constructors

A domain quantity or identifier is an opaque type or a wrapper with a smart constructor, not a bare
primitive. A constructor that can fail returns a typed error.

- **Scope:** main.
- **Exceptions:** none.
- **Enforcement:** review only.
- **Why:** owner's decision, 2026-11-14 ([decisions register](decisions.md#code)); [ADR 0002](adr/0002-tagless-final-and-cats-mtl.md).

<a id="typ-4"></a>
### TYP-4. ADTs, not Boolean or String flags

A choice between modes or outcomes is an enum or a sealed ADT, not a `Boolean` or a String.

- **Scope:** main.
- **Exceptions:** none.
- **Enforcement:** review only.
- **Why:** owner's decision, 2026-11-14 ([decisions register](decisions.md#code)); [STR-3](#str-3).

<a id="typ-5"></a>
### TYP-5. Non-empty collections where emptiness is invalid

A collection that must not be empty has a non-empty type (`NonEmptyList`, `NonEmptyVector`, `NonEmptyMap`
and the like).

- **Scope:** main.
- **Exceptions:** none.
- **Enforcement:** review only.
- **Why:** owner's decision, 2026-11-14 ([decisions register](decisions.md#code)).

<a id="typ-6"></a>
### TYP-6. Exhaustive matches

A match on a sealed or enum scrutinee names every case, with no wildcard `case _`, so that a new case
fails to compile until each match handles it.

- **Scope:** main.
- **Exceptions:** none.
- **Enforcement:** the compiler's exhaustivity warning, an error under `-Werror`, refuses a missing case, and
  `Wart.Enumeration` refuses `scala.Enumeration`, whose values a match does not check. The wildcard is review
  only; a guard is planned.
- **Why:** owner's decision, 2026-11-14 ([decisions register](decisions.md#code)).

<a id="typ-7"></a>
### TYP-7. Type-level sizes where lengths are fixed

A byte string or vector of fixed length carries its length in its type (Scala 3 literal types and
`scala.compiletime.ops`), so that a value of the wrong length does not compile.

- **Scope:** main.
- **Exceptions:** none.
- **Enforcement:** review only.
- **Why:** owner's decision, 2026-11-14 ([decisions register](decisions.md#code)).

<a id="typ-8"></a>
### TYP-8. Lean on the compiler

Use opaque types, type classes with extension syntax, instances in companions, `derives` where it works,
givens and `using` clauses, and Monocle optics for nested state. Use type parameters for roles and eras
(`KeyHash[StakePool]`, `LedgerState[Conway]`).

- **Scope:** main.
- **Exceptions:** none.
- **Enforcement:** review only.
- **Why:** owner's decision, 2026-10-15 ([decisions register](decisions.md#code));
  [ADR 0002](adr/0002-tagless-final-and-cats-mtl.md),
  [ADR 0007](adr/0007-era-indexed-state.md).

<a id="typ-9"></a>
### TYP-9. Free only where a program must be inspected

A program is written as a Free (or other initial) encoding only where it must be inspected, or interpreted
in more than one way. Effect boundaries stay tagless final ([EFF-1](#eff-1)).

- **Scope:** main.
- **Exceptions:** none.
- **Enforcement:** review only.
- **Why:** owner's decision, 2026-11-14 ([decisions register](decisions.md#code)).

<a id="stk"></a>
## Stack safety

<a id="stk-1"></a>
### STK-1. Recursion over outside data is stack safe by construction

A recursion whose depth or width comes from outside data (blocks, peers, files, queries) takes one of
these forms: a library fold or traversal, `@tailrec`, `tailRecM` over a typed state, or an explicit stack
machine. It is never a recursion inside an `Either` or `Option` for-comprehension or `flatMap`, a
`foldRight` on a strict collection, or a mutual recursion without one of those forms.

- **Scope:** main.
- **Exceptions:** as [ADR 0011](adr/0011-stack-safety.md) allows: a depth that is a constant of the
  format, or of our own schema, with its bound stated; and an effect loop (`flatMap` in tail position,
  `F.cede *> go(...)`), written for an `F` whose `flatMap` is stack safe and never run in `Id`.
- **Enforcement:** `@tailrec` makes the compiler refuse a call that is not in tail position. The rest is
  review only.
- **Why:** [ADR 0011](adr/0011-stack-safety.md).

<a id="stk-2"></a>
### STK-2. Recursion schemes over outside data

A recursion whose depth comes from outside data is written as a recursion scheme (a stack-safe fold or
unfold over the structure's base functor; a library fold over a collection is one) in preference to
recursion written by hand. On a hot path it is adopted only after a benchmark shows it is no slower. The
CEK machine of the Plutus evaluator stays an explicit machine.

- **Scope:** main.
- **Exceptions:** the CEK machine, as stated.
- **Enforcement:** review only.
- **Why:** owner's decision, 2026-11-14 ([decisions register](decisions.md#code)); [ADR 0011](adr/0011-stack-safety.md).

<a id="stk-3"></a>
### STK-3. Tested on a small stack

Every path covered by [STK-1](#stk-1) has a test on a thread with a small stack
(`PreprodDeepTx.onSmallStack`), and, where a real transaction caused it, the real transaction.

- **Scope:** tests.
- **Exceptions:** none.
- **Enforcement:** review only.
- **Why:** [ADR 0011](adr/0011-stack-safety.md).

<a id="ari"></a>
## Arithmetic

<a id="ari-1"></a>
### ARI-1. Exact arithmetic

Ledger and consensus calculations use exact arithmetic (`Rational`, integers), not floating point, except
where the reference itself computes in floating point. There Scarab mirrors it, citing the pinned
reference line at the site.

- **Scope:** main.
- **Exceptions:** the reference's own floating point, as stated.
- **Enforcement:** `FloatingPointInLedger` refuses, in the main sources of the ledger and consensus
  packages, a type written or inferred as `Double` or `Float` and a floating-point term. The reference's
  own floating point carries `@SuppressWarnings(Array("xyz.kd5ujc.scarab.warts.FloatingPointInLedger"))` on
  its smallest definition, with the pinned citation.
- **Why:** [ADR 0001](adr/0001-haskell-node-as-reference.md); results must equal the reference's
  ([REF-1](#ref-1), I1).

<a id="ari-2"></a>
### ARI-2. Overflow, underflow and narrowing

Use checked or exact arithmetic. For overflow, underflow and narrowing, follow
[ADR 0001's arithmetic procedure](adr/0001-haskell-node-as-reference.md#amendment-2026-11-09-checked-arithmetic-and-compatibility)
before choosing the boundary behaviour. A reference bug is not blanket permission to change it: the
difference is classified under [REF-4](#ref-4), as an Improvement under defect (c) only with I1 to I4
holding.

- **Scope:** main.
- **Exceptions:** none.
- **Enforcement:** review only.
- **Why:** [ADR 0001](adr/0001-haskell-node-as-reference.md), amendment of 2026-11-09.

<a id="byt"></a>
## Hashed bytes

<a id="byt-1"></a>
### BYT-1. Hash and sign exactly the bytes the reference hashes and signs

By default these are the bytes as received, kept beside the decoded value. Where the reference hashes or
signs a re-encoding, Scarab re-encodes as it does, citing the pinned upstream line at that site. An
exception to the default is established only by reading the reference at its pinned version.
[Hashed and signed bytes](design/hashed-bytes.md) lists the known re-encodings.

- **Scope:** main.
- **Exceptions:** the re-encodings the reference makes, as stated.
- **Enforcement:** review only. A type that separates received bytes from re-encodings is tracked in
  [#971](https://github.com/KD5UJC-XYZ/scarab/issues/971).
- **Why:** [ADR 0013](adr/0013-cbor-documents-are-an-index-over-the-input.md);
  [ADR 0001](adr/0001-haskell-node-as-reference.md).

<a id="byt-2"></a>
### BYT-2. Say what is derived from bytes, from which bytes, and who must agree

A change, a review or a finding that reasons about bytes at a boundary (a decoder, an encoder, a hash, a
signature) first answers three questions, in the pull request's description or in the finding:

1. **What is derived from them:** an identity or hash, a signature, a validity verdict (a decoder's
   refusal is one), or storage and relay only.
2. **From which bytes,** for each of those: the bytes as received, the decoded value encoded again
   ([BYT-1](#byt-1)), or an assembly of both, naming the slices and how they are joined, and the era or
   decoder version where the answer depends on it.
3. **Who must agree on the result:** every node (anything a block's validity reaches), the two peers of one
   connection, a client or tool that reads the same format ([REF-1](#ref-1), I3 and I4), or the node alone.

The answers are separate facts: that a signature covers a canonical encoding says nothing about the hash or
about which encodings are accepted. Where every node must agree, the set of encodings a decoder accepts is
part of the verdict ([REF-1](#ref-1), I1). A change to that set, whatever its reason and however closely it
follows the reference's structure, is a change of validity: it carries the changed cases run through the
reference's own decoder, at its pinned entry point and decoder version, with the same verdicts
([REF-6](#ref-6) has the methods).
[Hashed and signed bytes](design/hashed-bytes.md#three-questions-about-bytes-at-a-boundary) shows the
answers for a block header.

- **Scope:** main, tools and tests, and the pull request or finding that describes the change.
- **Exceptions:** none.
- **Enforcement:** review only.
- **Why:** owner's decision, 2026-12-02 ([decisions register](decisions.md#code)).

<a id="ref"></a>
## The reference

The Haskell node is the reference ([ADR 0001](adr/0001-haskell-node-as-reference.md)). REF-1 to REF-4 are
the owner's decision of 2026-11-14 ([decisions register](decisions.md#reference-fidelity),
[#474](https://github.com/KD5UJC-XYZ/scarab/issues/474#issuecomment-6880015076)), which restates
the standing rule on reference bugs
([#474](https://github.com/KD5UJC-XYZ/scarab/issues/474#issuecomment-6747536849)) with exact boundaries.
ADR 0001 is not amended by it.

<a id="ref-1"></a>
**Interoperability** means all four hold:
- **I1 verdicts:** every block, header and transaction gets the reference's validity verdict, and the
  resulting ledger state.
- **I2 what we send:** everything Scarab sends to a reference node decodes there with the same meaning.
  Where the reference's output is fixed, the bytes are identical.
- **I3 what we accept:** we accept everything an honest reference peer, client or operator sends, and
  refuse only what the specification forbids and no honest reference sends.
- **I4 what inputs mean:** configuration, topology, genesis, CLI arguments and queries mean what they
  mean to the reference, and queries get its answers.

<a id="ref-2"></a>
**A reference defect** is one of these, at the pinned version, shown by reading the pinned source or by
running the reference (and saying which):
- (a) it crashes, hangs or calls `error` on input it accepts;
- (b) it contradicts its own specification, cited;
- (c) arithmetic silently wraps, overflows or narrows (ADR 0001's procedure);
- (d) the outcome depends on a race between its own threads;
- (e) upstream has since fixed it, with the fix commit cited.

<a id="ref-3"></a>
**Which reference governs:** the pinned release. Where Scarab carries two reference builds, the selected
build governs whatever differs between them.

<a id="ref-4"></a>
**Every difference is exactly one of four classes:**
- **Mirror:** the same as the reference.
- **Improvement:** a defect from the list, with I1–I4 holding. Standing approval (#474).
- **Deviation:** any other difference: a policy choice, a performance trade, an extension. Needs the
  owner's approval first.
- **Gap:** an unintended difference. Gets an issue and a fix.

**The default:** anything not shown, with evidence, to be a Mirror or an Improvement is a Deviation.
Stop and ask.

For REF-1 to REF-4:
- **Scope:** main: the behaviour Scarab shows to peers, clients and operators.
- **Exceptions:** none.
- **Enforcement:** `scripts/pr_policy.py` requires the "Deviations from the reference" section
  ([REF-7](#ref-7)). Classification is review only.
- **Why:** [ADR 0001](adr/0001-haskell-node-as-reference.md); owner's decision, 2026-11-14
  ([decisions register](decisions.md#reference-fidelity)).

<a id="ref-5"></a>
### REF-5. No Deviation on an agent's own accord

**Agents may not deviate from the reference on their own accord.** A Deviation, even for a measured
performance benefit or another strong reason, needs the owner's explicit approval first, requested with
clearly defined trade-offs and reasoning, in the chat session doing the work ([what approval is](#approval)).
Only after that approval is it implemented, with a written reason that records the approval: the question, and
the owner's decision in neutral words, with their UTC times. Existing code, earlier PRs, review notes and design documents are not
approval. If exact fidelity seems impossible, stop and ask the owner. The Deviations already recorded in the
[decisions register](decisions.md) and in ADR amendments stand.

- **Scope:** main.
- **Exceptions:** an Improvement, which has standing approval once its defect is shown with the evidence
  [REF-2](#ref-2) asks for and I1 to I4 hold.
- **Enforcement:** review only; `scripts/pr_policy.py` requires each Deviation row to link its approval's record.
- **Why:** [ADR 0001](adr/0001-haskell-node-as-reference.md), amendment of 2026-10-25;
  [decisions register](decisions.md#reference-fidelity); approval in the chat session doing the work, the owner's
  ruling of 2026-11-14 ([decisions register](decisions.md#process)).

<a id="ref-6"></a>
### REF-6. Mirror the reference, and cite it at its pin

Mirror by default. In the network, consensus, ledger, Plutus and UPLC, storage and node code, structure follows the
reference at its pin: state machines, decision functions, data types and module boundaries. Each mirrored definition
cites its upstream file and line at the pinned version, a revision registered in `docs/data/reference-pins.json`.

- Make every difference visible. Each mirrored definition has an entry in the tracked correspondence map
  (docs/data/correspondence): its upstream counterpart at a pin and its class ([REF-4](#ref-4), as
  [REF-7](#ref-7) records it). Scarab-only code in those areas is listed as glue, with a reason. A change to a mapped
  definition updates its entry.
- Differ internally only with evidence. A definition whose structure differs from the reference's is allowed only
  where a differential test against the reference covers that behaviour: an exported reference corpus, an oracle,
  or a comparison with a running reference node. Its entry names that suite. Without such evidence, the structure
  mirrors. An approved Deviation that no such test covers yet keeps its class, and its entry links the issue of
  the missing comparison in `gap` ([decisions register](decisions.md#reference-fidelity), 2026-11-21).
- An Optimisation is an internal difference made only for speed, memory or disk use, with I1 to I4 holding: the
  same results, the same bytes on the wire and on disk, the same inputs accepted, and inputs that mean the same, so
  that nothing a peer, client or operator sees changes but how fast or how lightly the node runs. It is not a
  difference in [REF-4](#ref-4)'s four classes. Each one needs the owner's approval first, one at a time
  ([what approval is](#approval)). Its evidence has two parts: the differential evidence the path it stands beside
  already has against the reference (that path's suites, kept and still run), and an equivalence test showing that
  the same inputs applied with and without the Optimisation give the same results, so that the reference evidence
  carries over to it. Its Scarab-only code is glue whose reason names the Optimisation; a mapped definition it
  changes keeps its class, with structure `differs` and both the reference suites and the equivalence suite in its
  `evidence`. A change that alters anything observable is not an Optimisation: [REF-4](#ref-4) classifies it.
- Do not copy reference defects: each is an Improvement ([REF-2](#ref-2), [REF-4](#ref-4)), recorded in the map.
- Use the reference's on-disk and on-wire formats wherever a reference node or tool reads them, and keep observable
  behaviour within the invariants of [REF-1](#ref-1).

- **Scope:** main.
- **Exceptions:** none.
- **Enforcement:** in the documents `scripts/check_docs.py` reads, it refuses a new citation of an upstream
  version or revision that no registered pin covers (`UNREGISTERED_PIN`). In the mirrored areas (the areas of the map),
  `scripts/check_correspondence.py` refuses a definition that is neither mapped to its counterpart at a registered
  pin nor listed as glue, a mapped definition whose code changed while its entry did not, and an evidence suite of
  a `differs` entry that no comparison contract against the reference (a corpus, an oracle or a running node, which
  the suite's file names) binds in `docs/data/test-coverage-register.json`. A `differs` entry with no such suite is
  a Gap, or an approved Deviation whose `gap` links the issue of the missing comparison (the
  [correspondence map](design/correspondence-map.md)). The definitions that existed when the map began are in a
  baseline that only shrinks ([#1026](https://github.com/KD5UJC-XYZ/scarab/issues/1026)), and so are the evidence
  suites that had no contract when the contract rule began
  ([#1263](https://github.com/KD5UJC-XYZ/scarab/issues/1263)). A citation in a comment is review only.
  Moving a pin is checked too. `scripts/check_reference_inventory.py` refuses pins of a `ReferenceBuild` value (or of
  a slot `docs/data/reference-inventory/scope.json` pins, such as the Plutus the Leios build links) that no re-pin
  inventory reaches from the value's baseline, and pins that moved since the change's base, in `ReferenceBuild.scala`,
  the registry or the scope, unless an inventory on the value's chain starts at the base's pins; a movement back to
  pins that an established inventory moved away from (a rollback) is refused until rollbacks are supported
  ([#1664](https://github.com/KD5UJC-XYZ/scarab/issues/1664#issuecomment-7448513239)). An inventory compares the new pins with the old ones and
  with every earlier revision of the value's line that Scarab's main sources cite; a slot's revision is the one the
  node's `cabal.project` pins wherever it pins that repository. In an inventory the pins in force depend on, the guard
  refuses any item without a decision: a unit of a watched file added, changed or removed; a test case added, changed
  or removed, and the whole test file whenever its code beyond the cases' registrations changed (a test file whose
  registrations it cannot all follow to a literal name, and a non-Haskell test file, is one item); each
  decided `mirrored` (the Scarab files and the suites that test them), `covered` (a test, by the suites that cover
  it), `not-applicable` (a module rule of the scope with its reason class, or a reason for that item) or `gap` (its
  issue). It also refuses a registered pin the main sources cite that no value's pins, line or inventory names, nor
  the scope's other pins; a commit they cite by repository name that no registered pin starts with and the scope does
  not decide; a cited revision of a value's line that no inventory on the value's binding path compares from; a
  change to an earlier re-pin's list; and the removal of an inventory that was binding at the base. CI regenerates the latest and pending inventories from the pinned upstream
  commits, and any other whose list a change touches, whenever a change touches an inventory, the scope, the registry,
  the reader, the generator or `ReferenceBuild.scala`; a scheduled workflow keeps one issue listing the unclassified
  changes on the upstream branches each value tracks ([the playbook](playbooks/add-a-reference-build.md#the-re-pin-inventory),
  [#1664](https://github.com/KD5UJC-XYZ/scarab/issues/1664)).
- **Why:** owner's decisions, 2026-10-27, 2026-11-14 and 2026-11-27 ([decisions register](decisions.md#reference-fidelity));
  [ADR 0001, amendment of 2026-11-14](adr/0001-haskell-node-as-reference.md#amendment-2026-11-14-what-mirroring-means);
  [ADR 0008](adr/0008-networking-mirrors-ouroboros-network.md).

<a id="ref-7"></a>
### REF-7. How a pull request records each class

A pull request of level 1 or higher records every difference it adds, changes or removes in its
"Deviations from the reference" table: four cells per row (behaviour; the reference file and line at its
pin; what Scarab does; approval), and the class goes in the approval cell, with its link.

| Class | What the pull request records |
|---|---|
| Mirror | no row |
| Improvement | a row whose approval cell names the defect and links the standing approval, for example `Improvement (e): [#474](https://github.com/KD5UJC-XYZ/scarab/issues/474#issuecomment-6880015076)`. The reference cell cites the evidence: the pinned line, or the run that showed it, and for (e) the fix commit |
| Deviation | a row whose approval cell links the record of the owner's approval ([what approval is](#approval)), for example `Deviation: [decision](link)`, and a row in the [decisions register](decisions.md) |
| Gap | no row: a bullet under "Gaps" that starts with its issue (`- #N: …`) |

An Optimisation ([REF-6](#ref-6)) is not a class and has no row, since nothing observable differs. The pull request
records it in one paragraph for each: what it is, the pinned reference line its internal structure differs from, its
reference and equivalence suites, and the owner's approval with the UTC times of the question and the answer. When the
section has no row, it opens with `None` and the paragraphs follow; when it has rows, the paragraphs go under "What and
why" instead, since every line after the table must be a row.

- **Scope:** pull requests of level 1 and above.
- **Exceptions:** a bot's pull request and a promotion of `dev`, which `scripts/pr_policy.py` does not check.
- **Enforcement:** `scripts/pr_policy.py` refuses a row that does not have four nonempty cells, or whose
  approval cell has no link. The class itself is review only.
- **Why:** [CONTRIBUTING.md](../CONTRIBUTING.md#commits-and-pull-requests); [REF-4](#ref-4).

<a id="ref-8"></a>
### REF-8. Settled Deviations

Path names and their encoding are settled, as a Deviation, by the owner's rule in the
[decisions register](decisions.md#networking-and-local-clients)
([#953](https://github.com/KD5UJC-XYZ/scarab/issues/953)). Do not chase the reference's behaviour at other
bytes or locales; only the owner reopens the rule. It is not a precedent: any other Deviation still needs
the owner's approval first ([REF-5](#ref-5)). The other approved Deviations are rows of the
[decisions register](decisions.md).

- **Scope:** main.
- **Exceptions:** none.
- **Enforcement:** review only.
- **Why:** [#953](https://github.com/KD5UJC-XYZ/scarab/issues/953#issuecomment-6874230519).

<a id="ref-9"></a>
### REF-9. A decision between reference builds is an exhaustive match

Where Scarab behaves differently under different `--reference-build` values, the code matches on the
`ReferenceBuild` and names every case in its arms (`case ReferenceBuild.Release11_2 | ReferenceBuild.Leios =>`),
never tests it for equality (`build == ReferenceBuild.Release11_1`) and never takes a wildcard arm. A build
added is then a compile error at each place where it must choose ([TYP-6](#typ-6)). A re-pin moves no arm and
the compiler says nothing: the change that moves a build's pin reads every arm that names the build and decides,
arm by arm, whether the new release still behaves as the arm does. A change for one build adds or moves only that
build's arm: an arm it shares with another build is split first, in a change that changes nothing, so the other
builds' arms stay as they are.

- **Scope:** main.
- **Exceptions:** asking whether a value is `ReferenceBuild.Default`, which chooses no behaviour.
- **Enforcement:** the wart `BuildMatches` refuses, by type, an equality test with a build, a lookup of a build in a
  collection or an option, a build's `ordinal`, a wildcard arm in a match that names a build, and a match that names a
  build where the compiler does not check that it names them all (a partial function, an `@unchecked` scrutinee); its
  docstring lists what it does not see. An arm's split and a re-pin's reading of its build's arms are review only. A
  kept site carries `@SuppressWarnings(Array("xyz.kd5ujc.scarab.warts.BuildMatches"))` on its smallest definition.
- **Why:** a re-pin of one build must not move another's behaviour unseen (owner's decision, 2026-12-15,
  [#1002](https://github.com/KD5UJC-XYZ/scarab/issues/1002#issuecomment-7753945434); [decisions register](decisions.md#reference-fidelity)).

<a id="ref-10"></a>
### REF-10. A JSON file the reference reads with aeson is read with aeson's grammar

A JSON file the reference reads with aeson's `eitherDecodeStrict`, `eitherDecodeStrict'` or `eitherDecode` is
read from its bytes through `AesonFile` (ledger), which reads them with `NativeJson`, aeson's grammar, and checks
for input after the value once the typed reader has read it; the typed reader may then be written on circe's `Json`.
circe's text parser (`io.circe.parser`, `io.circe.jawn`) reads such a file otherwise: a repeated key's last value,
invalid UTF-8 read as U+FFFD, a refusal of deep nesting, among others
([the list](compatibility/native-genesis-start.md#json-files-read-as-aeson-reads-them-497-1572)).

- **Scope:** main, every module but `tools`.
- **Exceptions:** a file the reference reads with another parser (the node configuration, read with the `yaml`
  package), a document no reference node reads (Mithril's), and a file not moved yet, with the open issue that
  tracks it. Each is an entry of `docs/data/json-readers.json` with its count of uses and its reason.
- **Enforcement:** `scripts/check_json_readers.py` counts the uses of circe's text parser in each main source and
  fails on one outside the list or on a count that differs from its entry.
- **Why:** the node must read the files it starts from as the reference reads them, or refuse what the reference
  refuses (owner's decision, 2026-12-16, [#1572](https://github.com/KD5UJC-XYZ/scarab/issues/1572#issuecomment-7781416306);
  [decisions register](decisions.md#reference-fidelity)).

<a id="fmt"></a>
## Persisted formats and fixtures

<a id="fmt-1"></a>
### FMT-1. Persisted formats are frozen until Scarab leaves pre-release

Persisted formats are frozen until Scarab leaves pre-release. Deployed stores use V8 only; V9 and V10 are not
deployed. A persisted format is any of these:
- a format version or file kind (`PersistedFormat.scala`);
- the snapshot, sidecar or state schema, and the network identity file;
- a schema fingerprint or a magic;
- a migration step;
- a regenerated native snapshot fixture;
- a reference build added, renamed or removed (a value of `ReferenceBuild`): a V10 snapshot records the build's name,
  and the build decides the layout its state is read and written in (`StateLayout.of`);
- an in-place edit of an existing version, deployed or not (V9 and V10 included).

Nothing on the list changes without asking. A change needs the owner's explicit approval, given in the chat session
doing the work ([what approval is](#approval)), in answer to an explicit question asked before the change is
written. The question says plainly that it is a storage format change, and states:
- what changes;
- which deployed stores it affects (V8 today);
- the migration;
- the alternatives that avoid a format change.

A subagent cannot obtain approval: it stops and reports to its lead, and the lead asks the owner in the chat session
doing the work. An agent never makes a format change part of other work, and never leaves it to be found in a diff:
it says that it wants to change the format, and asks.

An approved change is a pull request of its own, never mixed with other work:
- its title is conventional, with the `storage` scope and the breaking-change marker, and its description names the
  storage format change (`fix(storage)!: storage format V10 drops the bootstrap sidecar fields`);
- it touches only the paths of `FORMAT_CHANGE_PATHS` in `scripts/check_storage_format.py`, beside a one-off
  exception the owner approved for that pull request only (`ONE_OFF_PATHS`). The policy check runs the guard as
  `main` holds it, so the exception lands first, as a storage format change of its own, and a follow-up pull request
  removes its entry once its pull request merges;
- its body has a "Storage format change" section with the question as it was asked, when it was asked (UTC), the
  owner's decision in neutral words (never the owner's exact answer) and when it was given (UTC);
- the same four, with the digest of the surface they admit, are the `approval` entry of
  `docs/data/storage-format.json`.

That record is evidence of an approval given in the chat session doing the work, never an approval itself. No
comment, label, review, commit, ADR, decisions row, document or memory, by any account, is approval. The V8 reader
and the migration path from V8 stay, and the reader retirement of the storage migration procedure does not apply to
them while the freeze holds. An approved change is level 3, and a new version follows the
[storage migration procedure](storage-migrations.md): its migration, and a test that reads the previous version.

- **Scope:** main, tools, tests and fixtures: the persisted-format surface.
- **Exceptions:** none. An in-place edit of a version no store has deployed is a change like any other.
- **Enforcement:** `scripts/check_storage_format.py`, a guard that `scripts/preflight` and CI run, computes the
  persisted-format surface its docstring lists and fails on any difference from `docs/data/storage-format.json`
  with a message that starts `STORAGE FORMAT CHANGE`. The surface is the format registry, the magics, the
  registered migration, the sources pinned as whole files (the snapshot readers and writers, the sidecar and
  frozen schemas, the checkpoint binding, the codec and its instances, the network identity, the layout of the
  endorser-block store, the codecs of the Haskell ledger state that a V10 snapshot holds, and the CBOR writer and
  codec base of the models runtime, `Writer.scala` and `Codec.scala`, which other encoders share), the format
  definitions in files that also hold other code (the stores' constants and codecs, and what other modules
  contribute to a V10 snapshot's bytes), the golden and previous-version suites, and the fixtures. The golden
  suites hold whole directories of the immutable and volatile stores, the rows of the UTxO and endorser-block
  stores, the names in a database directory and the names files record their reference build by. The guard refuses
  a surface without the V8 reader or a migration path from V8, and checks the form of the approval entry only. It
  runs no code: a change outside the surface that breaks a golden fails the golden's suite, not the guard. It does not see a
  persisted byte that none of these pins, and its docstring names those known: there a change is review only.
  `scripts/pr_policy.py` refuses a pull request that changes the manifest, the guard or its tests unless its title,
  its paths, its level and its "Storage format change" section are as above, and one that changes the guard while
  its `ONE_OFF_PATHS` names a pull request that merged; a pull request that leaves the guard alone is not checked
  for that, so a stale entry blocks no other work. A promotion of `dev` to `main` is not checked again, as each of its
  changes was checked in its own pull request. The policy also runs the guard as the default branch holds it over the
  pull request's files, read as data and never run, unless the pull request changes the guard: so a pull request
  that leaves the guard alone is judged by it whatever it changes in its own CI.
  That the owner gave the answer in the chat session doing the work is review only: no tool can see it.
- **Why:** owner's decision, 2026-11-14 ([decisions register](decisions.md#genesis-storage-and-keys));
  [ADR 0006](adr/0006-versioned-formats-migrate-on-open.md) and its
  [amendment of 2026-11-14](adr/0006-versioned-formats-migrate-on-open.md#amendment-2026-11-14-formats-are-frozen-until-scarab-leaves-pre-release).

<a id="fmt-2"></a>
### FMT-2. Native snapshot fixtures use the current format

Maintained native snapshot payload fixtures, and ordinary snapshot test builders, use the current native
format (`FileKind.SnapshotFile.current`; its fixtures are in `fixtures/snapshot-v<N>`). The files of
earlier versions are the previous-version inputs. Assertions read typed native state directly: a
flat-state completion adapter is not the fixture's expected state. Conversion provenance is pinned, and
original private captures are preserved outside the checkout. Regenerating or converting a native snapshot fixture is
a storage format change, which needs the owner's approval first ([FMT-1](#fmt-1)). Generic toy-format migration framework tests
keep testing version transitions independently of the native fixtures. Converting a fixture does not, on
its own, retire a production reader or authorise an operational writer upgrade.

- **Scope:** tests.
- **Exceptions:** none.
- **Enforcement:** review only.
- **Why:** [ADR 0006](adr/0006-versioned-formats-migrate-on-open.md); [FMT-1](#fmt-1).

<a id="fmt-3"></a>
### FMT-3. No secrets; fixtures with provenance and licence

Never commit `.skey` or `.key` files, KES, VRF or cold keys, or node sockets. Fixtures are public chain
data or throwaway keys, with their provenance and licence recorded in the fixture directory's README and
in `NOTICE`.

- **Scope:** the whole repository.
- **Exceptions:** none.
- **Enforcement:** the gitleaks secret scan of the full history (CI and `scripts/preflight`;
  `.gitleaks.toml`); `scripts/check_test_coverage.py` validates fixture identities and provenance.
- **Why:** [SECURITY.md](../SECURITY.md#keys-and-secrets).

<a id="cry"></a>
## Cryptography

<a id="cry-1"></a>
### CRY-1. Variable-time crypto stays contained

The variable-time ECVRF math (`Draft03Math`, `Ed25519Point`) takes public inputs only, and is referenced
only from package `xyz.kd5ujc.scarab.crypto.vrf`. Crypto code follows the rules of
`.semgrep/scarab-crypto.yaml` (its messages give each rule).

- **Scope:** main, tests; the containment part also `tools`.
- **Exceptions:** none.
- **Enforcement:** `scripts/check_crypto_guard.py` and semgrep, failing on a `WARNING` finding, both in
  `.github/workflows/security.yml`. The guard checks containment, and reads the names in the main sources of
  the packages `xyz.kd5ujc.scarab.crypto.vrf.secret` (VRF proving's secret steps),
  `xyz.kd5ujc.scarab.crypto.kes.secret` (KES signing's) and `xyz.kd5ujc.scarab.crypto.secret` (their working
  storage) and in `Draft03Prover`, outside comments and string literals: the packages name none of its list of
  variable-time routines, early-exit comparisons and array-sharing calls, nothing of Bouncy Castle, and rename
  nothing on import; `Draft03Prover` calls `Draft03Math.h2c` alone. It reads names, not calls: that secret
  scalars never reach the variable-time math through another package, by reflection or under an unlisted name
  is review only (the guard's docstring). That the secret steps take a time independent of the secret is
  measured, not enforced: the nightly `.github/workflows/secret-timing.yml` fails on a leak as the rule in
  [timing of the secret paths](running/secret-timing.md#the-nightly-check) confirms it, which also says what it
  cannot see.
- **Why:** [#219](https://github.com/KD5UJC-XYZ/scarab/issues/219).

<a id="cmt"></a>
## Comments, naming and source files

<a id="cmt-1"></a>
### CMT-1. Comments and names like the surrounding code

Comment density and naming follow the surrounding code.

- **Scope:** main, tools, tests.
- **Exceptions:** none.
- **Enforcement:** review only.
- **Why:** no ADR; a repository convention.

<a id="cmt-2"></a>
### CMT-2. No comments in parameter lists

Parameter lists carry no comments, including constructor fields and call arguments. A parameter's
contract goes in the declaration's Scaladoc (`@param` where useful), and a call is explained before the
expression.

- **Scope:** main, tools, tests.
- **Exceptions:** none.
- **Enforcement:** review only; a guard is planned.
- **Why:** no ADR; a repository convention: Scaladoc is where a reader looks for a parameter's contract.

<a id="cmt-3"></a>
### CMT-3. Comments that explain are kept, and cite what is maintained

Comments that explain intent, invariants, reference correspondence or a non-obvious trade-off are kept:
check their reason before rewriting or removing one. A comment refers to maintained symbols, ADRs and
pinned upstream sources, not to private notes, implementation-stage labels or unpinned line numbers.

- **Scope:** main, tools, tests.
- **Exceptions:** none.
- **Enforcement:** review only.
- **Why:** no ADR; a reader cannot check a private note or an unpinned line ([REF-6](#ref-6)).

<a id="cmt-4"></a>
### CMT-4. SPDX header on new files

Every new source file starts with the SPDX header (`// SPDX-License-Identifier: Apache-2.0` in Scala, the
comment form of its language elsewhere).

- **Scope:** main, tools, tests, scripts and workflows.
- **Exceptions:** none.
- **Enforcement:** the CI step "SPDX header on every script and workflow" checks `.py`, `.yml` and `sbtw`
  under `scripts/` and `.github/workflows/`. Other files are review only; a guard is planned.
- **Why:** the licence (Apache-2.0).

<a id="cmt-5"></a>
### CMT-5. Formatted by scalafmt, imports organised by scalafix

Scala is formatted with scalafmt (`scalafmtAll`), and imports are organised by scalafix (`scalafixAll`;
run `scalafmtAll` after it).

- **Scope:** main, tools, tests.
- **Exceptions:** none.
- **Enforcement:** `check` runs `scalafmtCheckAll` and ends with `scalafixAll --check`.
- **Why:** one format, so diffs show only changes.

<a id="doc"></a>
## Documents

<a id="doc-1"></a>
### DOC-1. An accepted ADR's decision is amended, not rewritten

An accepted ADR's decision text is not rewritten. A stale example or symbol name may be corrected in
place. Any other correction, and a supersession, goes in a dated "Amendment (YYYY-MM-DD)" section that
links what replaced it. The superseded words in the decision are struck through (`~~…~~`) with a link to
that amendment, so that a reader sees, where they read it, that the text is stale.

- **Scope:** `docs/adr/`.
- **Exceptions:** none.
- **Enforcement:** review only. `scripts/check_docs.py` refuses an ADR that the index does not link
  (`ADR_UNINDEXED`), against its baseline.
- **Why:** [the ADR index](adr/README.md): a decision is not edited away.

<a id="doc-2"></a>
### DOC-2. One home per policy or fact

Each policy or fact has one authoritative home: code rules in this document, gates in
[CONTRIBUTING.md](../CONTRIBUTING.md), decisions in ADRs and the [decisions register](decisions.md), and
process in [process.md](process.md). Other documents link to it rather than restating it.

- **Scope:** every document.
- **Exceptions:** none.
- **Enforcement:** review only. `scripts/check_docs.py` refuses a new broken link or anchor in the documents
  it reads.
- **Why:** [one place per question](process.md#one-place-per-question).

<a id="doc-3"></a>
### DOC-3. No volatile facts in static documents

Issue state, test counts and "current" versions come from GitHub, the registries
(`docs/data/reference-pins.json`, `PersistedFormat.scala`) or dated evidence rows, never from a static
document's text.

- **Scope:** every document.
- **Exceptions:** a dated evidence row, which records what was true when it was written.
- **Enforcement:** `scripts/check_docs.py` refuses, in the documents it reads, a watched version or
  snapshot magic called current that is not the current one (`STALE_CURRENT`). The rest is review only; a
  guard is planned.
- **Why:** a static document cannot stay current.

<a id="doc-4"></a>
### DOC-4. Instructions, not quotations

An agent-facing document states each rule as an instruction to follow. It never quotes the owner and never
excerpts a conversation. Where a rule's reason is a decision of the owner, the rule names it with its date and links
its row in the [decisions register](decisions.md), as "owner's decision, 2026-11-14" does; any other reason (an ADR,
a measurement, the reference, an issue) is cited as it is.

- **Scope:** [AGENTS.md](../AGENTS.md), [CONTRIBUTING.md](../CONTRIBUTING.md), this document, the
  [playbooks](playbooks/README.md), the pull request template and the issue templates.
- **Exceptions:** the historical records (rows of the decisions register as they were merged, the evidence logs,
  the findings).
- **Enforcement:** review only.
- **Why:** owner's decision, 2026-11-14 ([decisions register](decisions.md#process)).
