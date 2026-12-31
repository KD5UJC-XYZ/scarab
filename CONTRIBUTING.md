# Contributing

Thanks for looking. This is pre-release software (see [SECURITY.md](SECURITY.md)); the bar for changes
is that they are checked against the reference node or real chain data wherever the behaviour is
consensus-relevant. By participating you agree to the [Code of Conduct](CODE_OF_CONDUCT.md).
Work items are tracked in [docs/roadmap.md](docs/roadmap.md) by stable ID (A1, B3, ...); reference
the ID in issues and pull requests. How an item moves from idea to done, and the definition of done, are
in [docs/process.md](docs/process.md); design decisions are recorded as [ADRs](docs/adr/README.md). The
rules the code follows are in [docs/design-rules.md](docs/design-rules.md). Automated agent sessions also
follow [AGENTS.md](AGENTS.md).

<a id="build-docker-only"></a>
## Build: Docker, or the Nix shell

No host JDK or sbt is needed. `scripts/sbtw` runs a sha256-pinned sbt launcher and needs a JDK, so
run it in the JDK image:

```sh
docker build -f docker/jdk.Dockerfile -t scarab-jdk:local .
scarab_git_metadata="$(git rev-parse --path-format=absolute --git-common-dir)"
scarab_cache="$(python3 -I -c 'import sys; sys.path.insert(0, "scripts")
from devnet.util import cache_dir; print(cache_dir())')" &&
  mkdir -p "$scarab_cache" &&
  docker run --rm -v "$PWD":/work -v "$scarab_cache":/work/.cache \
  -v "$scarab_git_metadata:$scarab_git_metadata:ro" \
  -w /work --user "$(id -u):$(id -g)" -e HOME=/work/.cache/home \
  scarab-jdk:local bash scripts/sbtw check
```

On x86_64 Linux the Nix shell ([docs/nix.md](docs/nix.md)) can stand in for the JDK image to build and
test: `nix develop`, then `bash scripts/sbtw check`. `scripts/preflight --check` and the reference scenarios
still need Docker; for a change built without it, a maintainer runs them before it is marked ready.

`check` (an alias in `build.sbt`, built from its `modules` list; CI runs the same commands, built once by `checkBuild`, which is `check` without its tests, and the tests fanned out over parallel shards by `scripts/ci_test_shards.py`) runs `scalafmtCheckAll`, compiles all test sources, runs the
tests of all modules (`crypto`'s `BlstSuite` among them: the pinned jblst library, start-up checks, the export list of the JNI glue), the fuzz suite among them, and ends with `scalafixAll --check`; the compiler runs with `-Werror` and the warnings that [the design rules](docs/design-rules.md#what-enforces-the-rules-today) list, and WartRemover refuses the disallowed patterns in the main sources of every module except `tools` (`build.sbt`, issue 650; [FUN-1](docs/design-rules.md#fun-1)); a module may only depend on the modules before it in the graph of [docs/architecture.md](docs/architecture/modules.md#modules), and sbt refuses a cycle. Dependencies and the sbt launcher are
cached under `.cache/` (gitignored). `bash scripts/sbtw node/runtimeClasspathFile` writes
`node/target/runtime-classpath.txt`, which the scenarios use.

Every JVM that runs Scarab's code starts with `-XX:+UnlockDiagnosticVMOptions -XX:-ReduceAllocationMerges`, the
JIT workaround of #1521: `scripts/sbtw`, `build.sbt`, the devnet and the launchers set it, and a JVM you start by hand
needs it on its command line ([launcher.md](docs/running/launcher.md#the-jit-workaround-1521) says why, where and how
to check; `scripts/check_jit_workaround.py` fails on a launcher without it).

A linked worktree's `.git` file points outside the mounted checkout. The read-only common Git
metadata mount above keeps its `worktrees/` metadata and shared refs visible at their original
absolute paths; use it for every Docker sbt invocation, including a persistent server. The build
reads HEAD without needing a Git executable in the JDK image. Missing Git identity is refused,
not labeled `unknown`; an immutable export instead supplies the verified identity described below.

The classpath file names jars as `/work/.cache/...`, so sbt and the scenarios must mount the same
dependency cache there. The command above asks `scripts/devnet.py`'s own choice (`cache_dir` in
`scripts/devnet/util.py`, run from the checkout's root): `SCARAB_CACHE_DIR` if set (made absolute),
else the checkout's own `.cache` if it holds anything, else (in a linked git worktree, whose `.cache`
is only an empty mount point) the populated `.cache` of the main checkout. A linked worktree is refused while
neither cache is populated, and so is any cache you cannot write, with the reason and the fix; the `&&` then stops
the command. A main checkout's first build fills its own `.cache`, which the command says, and a build fills an empty
cache that `SCARAB_CACHE_DIR` names; a devnet, which only reads the cache, refuses an empty one however it was
chosen. The `mkdir` is there because a directory that Docker creates for the mount would be root's. Never copy jars
into a worktree.

### Reproducible runtime artifacts

`node/assembly` packages a standalone node fat JAR runnable with `java -jar`.
The first-class sbt task `reproducibleCheck`, invoked through the host wrapper, builds an immutable
source export twice in isolated output trees inside one JDK image and compares complete bytes.
See [the artifact contract and verification commands](docs/reproducible-builds.md).

### Fast iteration: a persistent sbt server (optional)

Starting sbt costs 40 to 60 seconds of JVM start and compile. For many small edits keep one
container alive and talk to its sbt server:

1. Start a long-lived container from `scarab-jdk:local` with the checkout, cache, read-only Git
   metadata and `HOME` mounts/settings above, labelled with its kind and owner so `scripts/cleanup.py` can
   find it (for example `docker run -d --name scarab-sbt --label xyz.kd5ujc.scarab.kind=sbt
   --label xyz.kd5ujc.scarab.owner=<issue> ... tail -f /dev/null`).
2. Run sbt once inside it with the server enabled (a copy of `scripts/sbtw` without
   `-Dsbt.server.autostart=false`, kept outside the repository).
3. Send commands with `docker exec scarab-sbt <that launcher> --client "ledger/testOnly xyz.kd5ujc.scarab.ledger.*"`.
4. The server's sockets are private to their container. sbt names its boot socket (under `XDG_RUNTIME_DIR`) and its
   command server's (under `SBT_GLOBAL_SERVER_DIR`) from a hash of the build's path, and `scripts/sbtw` puts both in
   the container's own temporary directory, so containers that share the dependency cache and mount their checkouts
   at the same path still get sockets of their own, while every `docker exec` in one container reaches that
   container's server. The launcher copy of step 2 keeps those lines of `scripts/sbtw`. Start the container with
   `-e SBT_GLOBAL_BASE=/tmp/sbt-global` too (`scripts/sbtw` passes it as `sbt.global.base`), so that sbt's global
   directory is private as well.
   Remove your container when you are done; `scripts/cleanup.py --owner <issue> --apply` removes it once stopped.

Two traps: a running JVM loads classes lazily from `target/`, so never recompile under a live
devnet run (`devnet.py` copies the classes it runs from for this reason), and do not `pkill -f`
with a pattern that matches your own shell command line.

### Build tooling

- **Versions live in `project/Dependencies.scala`**: `V` (versions), `Libraries` (every module id)
  and an empty `CompilerPlugin` (better-monadic-for and kind-projector do not apply on Scala 3).
  `build.sbt` only picks from `Libraries`; change a version there, then `reload; update`. The Scala
  version and the compiler options stay in `build.sbt`. Plugins are pinned in `project/plugins.sbt`.
- **Binary formats: scodec for layouts that are read once, our codec for CBOR, hand-rolled code on
  the per-block paths.** The fixed-layout files of a Haskell ImmutableDB (primary and secondary
  index) are `scodec.Codec`s in the companions of their types (`org.scodec::scodec-core`, version in
  `Dependencies.V`, compatible with the `scodec-bits` that fs2 brings; shared pieces and the typed
  `Binary.Failure` in `storage/Binary.scala`). A failed field is a typed `Err` that the parser maps
  to the closed `ChunkFault`, never text. CBOR keeps its own codec: it preserves the original bytes
  of what it decodes, is stack-safe at 10k+ nesting, and the CDDL generator targets it. The file
  store's index entry, the volatile log record, the UTxO key and the mux SDU header stay hand-rolled
  because they run per block, per lookup or per SDU and scodec was slower there. The harness is
  `FormatBench` (`tools/runMain xyz.kd5ujc.scarab.storage.FormatBench <Preview haskell db>`;
  the scodec form of each is kept beside it, checked byte for byte): median ns per record,
  hand-rolled / scodec, Linux x86-64, JDK 21, warmed, three interleaved rounds: file store entry
  decode 36 / 560, encode 37 / 415; volatile record encode 150 / 1980 (300 B), 14,900 / 22,600
  (64 KiB), decode 297 / 1170 (300 B), 20,500 / 18,000 (64 KiB); mux header decode 16 / 160;
  UTxO key encode 13 / 310, decode 10 / 89; Haskell secondary entry 24 / 380 and primary offset
  18 / 61 (read once per chunk at import: 4.76 M entries of the Preview database in 1.8 s against
  0.11 s, small next to hashing the 15 GB). Re-measure before moving a format.
- **scalafix** (`.scalafix.conf`, OrganizeImports; semanticdb is on): `scalafixAll --check` reports
  what would change, `scalafixAll` applies it; run `scalafmtAll` afterwards. `check` ends with it, so CI runs it too.
- **Coverage** is off by default: `coverage; test; coverageReport` (reports under
  `target/scala-3.9.0/scoverage-report`), then `coverageOff`.
- **`dependencyUpdates`** lists newer versions of the dependencies and plugins (it only reads).
  **`dependencyTree`** (also `node/dependencyTree`) prints the
  resolved graph, to see where a transitive version comes from.
- **sbt-buildinfo** generates `xyz.kd5ujc.scarab.node.BuildInfo` (version, Scala and sbt versions,
  Git commit, build mode, release channel and selected tag). `project/GitHead.scala` reads visible
  Git metadata without a Git executable; the version configuration refuses a missing identity.
  Workspace versions are explicitly unreleased. The [immutable export wrapper](docs/reproducible-builds.md#version-identity)
  verifies and freezes release identity before building without Git history. The `started` log line
  carries the compiled version and commit as `build`.
- **sbt-tpolecat** is on the classpath but disabled per project: its option set would replace
  the one in `build.sbt`. `show node/scalacOptions` before and after a build change shows whether
  the effective options moved (`-Xsemanticdb` and its target are added for scalafix).
- **Orientation**: [docs/codemap.md](docs/codemap.md) is generated from `docs/data/codemap.json` by
  `python3 scripts/render_codemap.py`; a package, entry point or suite that moves needs the entry updated.
  `python3 scripts/status.py [--area A] [--priority P1]` prints a one-line digest of the open issues
  (needs `gh`; `--from file.json` works offline); its output is never committed.
  [docs/questions.md](docs/questions.md), [docs/glossary.md](docs/glossary.md) and
  [docs/playbooks/](docs/playbooks/README.md) point to where things are and how recurring tasks
  run; they set no rules of their own.

## Design rules

The rules the code follows are in [docs/design-rules.md](docs/design-rules.md), each with its scope,
exceptions, enforcement and reason; that document is their one home. A new rule, or a change to one, goes
there ([owner review feedback](#owner-review-feedback)).

## Gates and ceremony by level of change

Thoroughness lives in two places: the gates a change passes before it lands, and the nightly CI,
which runs every expensive scenario. A change runs only what can catch a fault in what it touched;
everything else is caught within a day by CI. Land in minutes, not hours.

### Levels

| Level | Examples | Before landing | Paperwork |
|---|---|---|---|
| **0. Docs, notes, comments** | wording, a typo, a new section of a design doc | relative links resolve and `scripts/preflight` (non-sbt checks) passes; a design document or ADR also has its reference claims checked (below) | none |
| **1. Small code change** | refactor, test-only change, tooling, a local fix with no change in behaviour visible outside the module | `scripts/sbtw check` (formatting, `-Werror`, every module's tests, the fuzz suite and scalafix) | commit message; a changelog fragment only if a user could notice |
| **2. Behaviour change in one area** | a bug fix, a new query, a new flag or event, a performance change | `check` plus **one** scenario for the area (table below) | changelog fragment; a test that fails without the change; `docs/running.md` if a flag, event or metric changed; a `docs/findings.md` row if it was found on real data |
| **3. Consensus-critical or cross-cutting** | ledger rules, chain selection, a persisted format, the rules switch, anything forging | `check` plus the area scenarios, run in parallel | as level 2, plus the compatibility matrix row and the design document "as built" |
| **4. Stage boundary** | the jump gates of a design (all Preview epochs, preprod from genesis), a release | the long runs the design names, once per stage, not per commit | an evidence-log entry under `docs/compatibility/` with commit, date and command |

For documentation-only changes (level 0), run `scripts/preflight` without `--check`: it runs the
repository-wide non-sbt checks, the unit tests of the scripts among them; `NOT_RUN` in
`scripts/tests/test_preflight_parity.py` lists the CI steps and jobs it leaves out, with the reasons. The unit tests
install wheels pinned for Linux on x86_64 with CPython 3.12 or 3.14 as `python3`; elsewhere that step ends INCOMPLETE.
Do not build or run the Scala test suite for those changes. For level 1
and above, run `scripts/preflight --check`, which includes `scripts/sbtw check` in the JDK image.
Mixed changes use the highest applicable level. Design documents and ADRs still require the reference
claim review described below.

CI uses `scripts/ci_changes.py` to recognise changes limited to named root documents or Markdown
under `docs/` and `changes/`. Those changes keep the required check names but skip Scala builds/tests,
CDDL cross-checks and fuzz runs. Script tests, workflow lint and secret scans still run. Mixed changes,
unknown paths or unavailable comparison history retain full Scala/CDDL checks. Fuzz keeps its existing
decoder-path selection and refuses an unreadable diff. Manual and nightly execution is unchanged.

Persisted formats are frozen until Scarab leaves pre-release ([FMT-1](docs/design-rules.md#fmt-1)): a storage
format change needs the owner's explicit approval first, asked for and given in the chat session doing the work,
and is a pull request of its own. An approved change is level 3; a new version also needs its migration and a test
that reads the previous version ([ADR 0006](docs/adr/0006-versioned-formats-migrate-on-open.md)).

A design document or ADR is level 0 by its files, but it decides what later code will do. Before it is
approved, every claim it makes about the reference (what the pinned source defines, sends, checks or
ignores) is checked against that source at its pinned version, by someone other than its author, citing
the file and symbol that shows it. A claim the source does not show is corrected or marked as
unverified; it is not approved on the design's own reasoning. A section derived from source rather than
from a capture says so.

### Independent review

Every pull request gets an independent review of its final diff before it is marked ready, whatever its level: by
someone other than its author, and for agent work by a read-only review through `scripts/codex_review.py`. For a
change a Claude agent wrote, the reviewer is Codex, then Gemini, then Claude Sonnet, each only when those before it
are unavailable (a usage limit reached, or no quota); the script runs Codex (`--engine codex`, the default) and Claude
Sonnet (`--engine claude`), and the Gemini engine is tracked in #1878. The reviewer makes no edits; the
review is posted on the pull request, as a comment or a pull request review, with the disposition of each finding
(fixed in which commit, or rejected and why) in it or in a comment beside it. The description holds no review: no
"Independent review" section, no summary and no link (a pull request created before the cutoff below recorded it in
that section, linked or written there). A review by the agent that wrote
the change does not replace it, and a failed, cancelled or empty run is no review. Fixes that change more than wording get a second review, scoped to the fix
commits (`--base <prior reviewed head>`). Review stops on the Round 2 reviewed head when Round 2 reports no in-scope
critical (`P1`) findings (only `P2`/`P3` or clean): record the dispositions and do not add further commits for
rejected or deferred `P2`/`P3` items (if a fix commit is added after Round 2, review that commit so the final head
stays covered). Genuine in-scope `P1` findings are never left unreviewed to satisfy a round cap — fix and re-review
them, escalating to the owner if critical findings fail to converge past Round 3. Before fixing any finding, triage
it against scope and threat model: fix reachable in-scope correctness, consensus/wire parity, security, crash or
test-validity defects; reject out-of-scope pre-existing code, speculative local-adversary/harness races or stylistic
`P3` nits with a one-line rationale in the review disposition (no gap issue required). Keep `scripts/devnet/` and
tooling hardening in Level 1/2 pull requests rather than bundling them into Level 3 consensus/storage changes (owner
decision, 2026-12-19 — [process decisions](docs/decisions/process.md)).
The recipe is [Get an independent review](docs/playbooks/review-a-change.md). `scripts/pr_policy.py`
refuses a pull request that is not a draft unless a review posted on it covers its final head, and refuses one whose
description has an "Independent review" section; a draft passes, so a pull request stays a draft until its review is
posted. (Before the cutoff, the check read the section instead: a link to a comment or a review of that pull request,
or the review written there, at least 25 words of visible prose.)

An agent's review runs through `scripts/codex_review.py`, which pins each engine's model. Codex runs with a read-only
file system and no network for its commands, with live web search requested and its app connectors and browser tools
off; it reads upstream sources from local clones, which the script fetches the diff's cited revisions, with
their files, into beforehand. Claude runs in Claude Code's restricted mode: it can read
and search the worktree and the diff the script writes, and use the web, as Codex can search it, but can run no command; it
loads no settings, CLAUDE.md files, memory, hooks or MCP servers, from the user's configuration or from the change
under review (managed settings, the machine's own, still apply). The review's reasoning effort follows the risk of the
change; the script holds the model and these floors, and refuses an effort below them:

| Change | Lowest effort |
|---|---|
| Level 0: wording, notes, comments | `medium` |
| Level 0 that touches a design document or an ADR (`docs/design/`, `docs/adr/`) | `high` |
| Levels 1 and 2 | `high` |
| Levels 3 and 4: consensus-critical, a persisted format, a stage boundary | `xhigh` |

A higher effort is always allowed; use it where a change could split the chain from the reference. The script writes
the review with a stamp on its first line: the model and the effort Codex's session file records, or for Claude the
model its result reports and the effort the script requested. Post it as it is
written, stamp first, as a comment or as the body of a pull request review (a workspace fork of a security advisory
takes no comments, so there the author's own pull request review carries it). Nothing about it goes in the
description.

For a pull request created at or after the cutoff that `scripts/pr_policy.py` sets (`STAMP_CUTOFF`), the check reads
the review from the pull request's comments and reviews, never from its description, and requires that it covers the
final head: a GitHub review submitted by a person other than the author, or the stamps of `scripts/codex_review.py`
forming a chain, among the stamps the author posted. One stamp names the pull request's head (`head=`, the full
commit); each review of fix commits (`scope=fixes`) starts at a head another stamp names (`from=`), down to a review of
the whole diff (`scope=full`) whose `from=` is the pull request's merge base; any chain that gets there passes, and a
GitHub review counts only for the commit it names. A commit after the last reviewed head leaves the head uncovered
until a review of the commits since that head (`scripts/codex_review.py --base <that head>`) is posted, which holds
while that head is still an ancestor of the new one and the merge base is unchanged; otherwise (an amended or
force-pushed commit, a rebase, the target merged into the branch, a retarget) the whole diff is reviewed again. One
exception: a rebase past changes of the target that touch none of the pull request's files carries the review of the
earlier head over. The check compares the commits from the new merge base to the head with those from the reviewed
chain's merge base to the reviewed head, in order, by what each changes: every touched path with its mode and blob
before and after (`scripts/patch_series.py`). So each commit must turn the same files into the same files; a rebase
onto a target that changed one of those files, even far from the pull request's hunks, a changed hunk, a resolved
conflict, a commit added, dropped or reordered, or a merge commit needs a review again, of the commits since the
reviewed head or of the whole diff. The check cannot see which base a person's review saw: after a retarget, ask for that review again. Every
stamp of the chain names a model the script accepts
(`MODELS`, the pinned one first, so that a change of the pin does not refuse the stamps already posted) at an effort no
lower than the floor for the stated level and the changed files. The stamp guards against a mistaken run, such as a forgotten effort or a
default model; it is not a signature. An older pull request keeps the rule of the paragraph before the table. The
check runs on a push or a body edit, so after posting or correcting a review, edit the body or run the check again.
The model, the floors and the stamp are the owner's decision of 2026-11-18; the stamp, the list of accepted models
and the cutoff are the owner's decision of 2026-12-02; reading the review from the pull request, never its
description, and requiring that it covers the final head is the owner's decision of 2026-12-06
([decisions register](docs/decisions.md#process)).

### The one scenario per area

| Area touched | Scenario (`python3 scripts/devnet.py --name <yours> ...`) |
|---|---|
| Ledger rules, rewards, governance, Plutus, nonces, headers | `e2e` |
| Network: mini-protocols, mux, peers, chain selection, fetch | `relay --seconds 300` |
| Leios fetch: decision, client, endorser-block and transaction arrival | `leios-traffic --follow --follow-forge 2 --certificates 6` |
| Storage: stores, snapshots, the UTxO set | `restart` |
| Forging, mempool | `pool` |
| KES key, certificates, SIGHUP reload, `scripts/pool` | `kes-rotate` |
| Node-to-client: queries, submission, rejections | `ntc` |
| A decoder | none beyond `check`; a new entry point gets a fuzz target; a decoder change also runs `scripts/sbtw "fuzz 100000 1 4"`, which `fuzz-gate.yml` now runs in CI on a pull request that touches a decoder, the fuzz project, the CDDL schemas or the fixtures (running it locally first saves a round trip) |
| `scripts/devnet/**` | `python3 scripts/script_tests.py` and the scenario the change touches |
| `docker/devnet/**`, the release image's recipe or launcher | `python3 scripts/devnet_compose_check.py --build` ([the devnet Compose file](docs/running/devnet-compose.md#the-check)) |

Two areas, two scenarios: run them at the same time (distinct `--name`s), at most two devnets at
once on a shared machine. Repeats (three relays, two ntc runs) and `soak` are flakiness checks and
belong to nightly CI, not to a change.

### Nightly CI is the safety net

`.github/workflows/e2e.yml` runs every scenario `SCENARIOS` lists in `scripts/ci_e2e_matrix.py` every night, each scenario in its own job (a matrix), and on demand and on
version tags; `fuzz.yml` runs the longer fuzzing (rotating daily seeds); `cuddle-crosscheck.yml` runs the CDDL cross-check on every pull request, every push to `main` and nightly; `fuzz-gate.yml` runs the fixed-seed `fuzz 100000 1 4` gate on pull requests that change decoder or fuzz inputs, each seed a job of its own with the differential floors judged over their four logs together, and passes without fuzzing on any other. `.github/workflows/ci.yml` runs `check` (built once, its tests in parallel shards), the script tests, actionlint, a gitleaks
scan of the checked-out commit's full history, including merge parents (unrelated fetched branches
are scanned in their own runs; `.gitleaks.toml`; a new false positive is allowlisted there by path or
commit, scoped to its rule, with a reason) and, on pull requests, a dependency review.

A schedule starts from `main`, whose workflow text it runs. The scheduled runs that test Scarab's code (E2E, fuzzing,
faults, conformance, secret timing, the devnet Compose files, the weekly candidate) test the tip of `dev`, or `main`
while `dev` has no commit that `main` lacks; `.github/workflows/nightly-source.yml` resolves that commit once per run
and names it in a notice, since the run itself is recorded on `main`'s commit. A promotion of `dev` runs all but
the weekly candidate on its own commit (`promotion-tests.yml`). The nightly cross-check
stays on `main`: the merge queue runs it on every change that enters `dev`.

A red nightly is fixed first, before new work lands: it is the cheapest point at which to find what the
per-change gates did not cover. Run the E2E scenarios on a branch with `python3 scripts/dispatch_e2e.py --ref
<branch>`, which waits until no E2E run is waiting before it dispatches: the workflow's concurrency group keeps one
run going and one waiting, and a plain `gh workflow run` replaces, and so cancels, the waiting one. Add
`--scenario <name>`, once per scenario, to run only those (the names are `SCENARIOS` in `scripts/ci_e2e_matrix.py`),
and `--repeat <n>` to run each of them n times (at most `MAX_REPEAT` there), each on a devnet of its own; a run started from the
Actions page takes the same in its `scenarios` and `repeat` inputs.
`.github/workflows/flaky-tests.yml` reads the last day's CI runs every night: a test that failed and then passed on
the same commit gets an issue of its own, or a comment on its existing one (`scripts/flaky_tests.py`).

A push to `main` runs nothing its pull request did not: every job a push to `main` can start also runs on pull
requests to `main`, under a condition no narrower, and only a pull request's newer push cancels a run; each push to
`main` runs to the end. `scripts/check_ci_parity.py` refuses a workflow that breaks this (its docstring has the
rules); a job with side effects only, which cannot run on a pull request, goes in its allowlist with the reason.
Publishing that checks nothing runs on a schedule instead: `dependency-graph.yml` submits the sbt dependency graph
daily and on demand.

The scenarios need the reference image (see [docs/reference-image.md](docs/reference-image.md))
and are described in [docs/running.md](docs/running.md). `prepare_reference_image.py --download`
fetches and verifies the official release itself. Every scenario exits non-zero on any mismatch or
error.

### Landing in parallel

Each piece of work lives in its own git worktree (`git worktree add`) with its own build container,
devnet name and sbt server socket. Work branches from and targets `main` for now; run the
change-level gates on the substantive change before first reporting it ready. If the target advances,
follow [rebase validation](#rebase-validation). The owner will activate
`feat/*` -> `dev` -> `main` promotion separately. After that cutover, `main` takes only
[promotions](docs/promotion-cutover.md): snapshots of `dev` whose tests passed, opened with
`scripts/open_promotion.py`; all other PR targets accept any source branch.
`release/alpha`, `release/beta`, `release/preprod` and `release/prod` also require reviewed PRs
after cutover. Their planned tag suffixes are `-alpha.N`, `-beta.N`, `-rc.N` and no suffix,
respectively; environment creation and protection setup remain deferred.

The owner-directed [release and hardening design](docs/design/releases.md) supersedes the research
phase landing and `main` hotfix-line plans at cutover. #161 tracks enforcement: required checks, branch/tag
protection and the two-party [review model](docs/design/releases.md#review-model): an agent opens a promotion
or starts a release run and the owner approves it.
These documents state the intended policy, not proof settings are enabled. Repository settings
remain the maintainer's responsibility. The owner authorized aligning `dev` to `main` on
2026-10-21; preserve its prior history before a lease-protected alignment. Any later destructive
alignment needs its own owner authorization.

The adopted preprod block remains the final v0.2 gate (not available before October 23 per the
2026-10-21 owner update). Release preparation proceeds without asserting that gate passed.
Dedicated public genesis-sync and observation campaigns remain v0.3 work; per-change and nightly
gates remain required.

<a id="rebase-validation"></a>
**Rebase validation.** Run local preflight and the [level's gates](#levels) on each substantive change.
If only the target moves, compare the incoming changes with the inputs to the gates already run.
In the PR, identify the tested head and base, the results being reused, and how the incoming changes
affect them. Recheck factual claims against the new base. Apply the rule for the **target** branch:

- **`feat/*`.** A clean merge can proceed on the earlier pass if the incoming changes are demonstrably
  unrelated. An independent changelog fragment is one example. Check dependencies, shared codecs,
  fixtures and build inputs as well as files edited directly. If impact is uncertain or code conflicts
  need resolution, validate the combined tree using the change-level gates.
- **`dev`, `main` and the release branches.** Before merging, verify that required checks passed on the
  combination of the current PR head and target tip. Compare both commits with the CI run. Reuse each
  passing check for what it actually exercised. Run affected scenarios or local-only checks that CI
  did not cover. When the combination is already green and the remaining gates are covered, report
  ready without pushing a rebase. A target advance calls for fresh integration evidence.
  For a PR workflow that checks out the GitHub test merge, verify its parents from the passing run
  against the current head and base. A check attached only to the source commit cannot establish that pair.
  Where the merge queue is on for the target, its run on the queue's commit is that evidence
  (below).
- **Promotion.** After cutover, a [promotion](docs/promotion-cutover.md) is a snapshot that never moves, tested as it
  is and merged by the queue of `main`; when `dev` moves on, it needs nothing. Until cutover, PRs into
  `main` use the same integration rule above. For other targets use the ordinary change-level gates.

<a id="merge-queue"></a>
**The merge queue.** Turning GitHub's merge queue on for a branch is a repository setting, the owner's; this
section says how a pull request lands where it is on. A pull request whose required checks passed on its head and
whose review covers that head is added to the queue (its merge button, or `gh pr merge`) instead of being merged.
The queue builds a commit of it on top of the target and of the pull requests ahead of it and runs the required
checks there (the `merge_group` event); it merges only when they pass, so two pull requests that pass apart but fail
together do not both land. One whose group fails leaves the queue: fix or rebase it, and add it again. Every
workflow that reports a required check (`CHECKS` in `scripts/promotion_rules.py`) runs on `merge_group`, compares
a group with its `base_sha` where it reads a diff, and always reports; `scripts/tests/test_required_checks.py`
refuses a required name that no job reports, or that a merge group leaves out. On a merge group, the PR policy check
(`scripts/merge_group_policy.py`) finds the pull requests the group's commit holds from the queue's entries (their
order must be the chain of the queue's commits), checks that each entry's commit holds its pull request's head as it
stands, squashed, and runs the policy again on each of them as it stands. The check binds the merged content, not
the head's name: a head reworded with the same content passes, one whose content changed after queuing fails. A
review deleted before the check reads it fails the group too, and so does anything it cannot read.
The queue of `dev` needs two settings for that: the squash merge method, one commit for each pull request (the policy binds
each entry to its head through it, and the scripts job, which may not read the event, compares the commit with its
first parent); and "Only merge non-failing pull requests", so that every entry of a group passes its own checks: with
the other setting, a group merges when its last entry passes, and a later entry that changes only documentation can
pass where an earlier one fails the checks its own change selects. The queue of `main` takes promotions, one at a
time, and merges them ([how](docs/promotion-cutover.md#what-is-checked)).

Only the owner can waive an outstanding local gate, by explicitly confirming the particular case in
the chat doing the work. A waiver ends with its stated scope and cannot waive a required GitHub check,
review or promotion approval. Record it in the PR under `## Preflight waiver` with `Scope: PR #N`,
`Question:` (the gate and requested scope), `Asked at:`, `Decision:` (the approved scope and any
replacement evidence) and `Decided at:` (UTC timestamps). The metadata check reads the record from
GitHub’s rendering of the event body. The owner's answer supplies the authority. Ordinary reuse above needs only the gate evidence.
See the [2026-12-03 owner decision for #1575](docs/decisions.md#process).

### Changelog fragments

Each change that needs a changelog entry adds a file `changes/<issue-or-branch>.md` with its entry
(a `### Added|Changed|Fixed|Removed (...)` heading and the bullets). Nobody edits `CHANGELOG.md`
between releases, so branches do not conflict there; a stable release renders the fragments into its
per-area changelog pages, links them from `CHANGELOG.md`, and deletes only its selected inputs in the same
reviewed PR. Prerelease notes retain pending
fragments. See [changes/README.md](changes/README.md) and the
[consolidation contract](docs/design/releases.md#changelog-fragments-and-consolidation).

## Owner review feedback

The owner reviews landed work by leaving inline comments on commits and by filing issues labelled
`owner-review`. Whoever picks them up triages each one into exactly one of these, and always replies on
the comment or issue with the commit that fixes it (or the answer):

| The feedback is | What to do |
|---|---|
| A specific defect or preference in one place | Fix it in that area, in a small commit that names the comment. |
| A general rule ("never X", "always Y") | Write the rule into [docs/design-rules.md](docs/design-rules.md) with its ID, scope, exceptions, enforcement and reason, then sweep the tree for other occurrences and fix them in separate commits per area. A rule with no sweep is only half applied. |
| A change of design | Open an issue (and an ADR or a design-document stage if it reverses a decision); do not fold it into a fix. |
| A question | Answer it in the thread. If the answer shows a document is wrong or missing, fix the document too. |

Close the `owner-review` issue only when every point in it has a reply with its commit or answer.

Feedback is work to triage, not approval: a storage format change or a Deviation that a comment or an issue asks
for still needs the owner's answer in the chat session doing the work
([what approval is](docs/design-rules.md#approval)).

## How evidence is recorded

A claim of compatibility needs evidence a reader can check:

- A bug found against real data gets a regression test or fixture (the failing transaction recorded
  with `--plutus-cases`, or captured blocks via `CaptureMain`), a commit message that names the
  slot or epoch, and a row in [docs/findings.md](docs/findings.md).
- A scenario result is recorded with the **commit, date, command and image versions** in
  [docs/compatibility.md](docs/compatibility.md#evidence-log) (the `evidence-log-N.md` pages under
  `docs/compatibility/`); numbers without a commit are not recorded.
- A change in what is verified updates the matching component of the compatibility register
  (`docs/data/compatibility.json` and its page `docs/compatibility/<id>.md`), including the "explicitly
  unchecked" section, then regenerates the matrix with `python3 scripts/render_compatibility.py`
  (`docs/compatibility.md` is generated; CI runs the script with `--check`). A roadmap item's status comes from
  its issues: closing the issue is what marks it done, and the nightly triage workflow refreshes the
  issue-state snapshot (`docs/data/issue-states.json`) and renders `docs/roadmap.md` again in a pull request of
  its own, which the next run merges once every check has passed if it changes only those two files
  (`scripts/roadmap_sync.py`; the only pull request merged without a person). A change that adds an item, or an issue to one, runs `python3 scripts/render_roadmap.py
  --refresh-states` (adds the issues the snapshot lacks); IDs are never renumbered.
- Performance numbers go in [docs/performance.md](docs/performance.md) with the setup: an entry in
  `docs/data/performance-log.json`, then `python3 scripts/render_performance.py --write`.

## Commits and pull requests

- Give the PR a conventional title such as `docs(readme): shorten the navigation labels`. The scope in
  parentheses is optional. Use `!` before the colon for a breaking change. Open the Actions run summary to see which PR policy rule failed.
  If the workflow fails while fetching inputs, open the failed step’s log.
- Small, logical commits. The subject says what changed in the imperative or as a statement, and
  names the evidence when the change was driven by data (for example "... (Preview slot 65493476)").
- Describe the why in the body when it is not obvious; reference roadmap IDs.
- Do not rewrite shared history. Do not commit generated run data (`/tmp/scarab`
  is outside the checkout on purpose; set `SCARAB_DATA_DIR` to move it; the old name `CSL_DATA_DIR` still works, and an existing `/tmp/cardano-scala-lab` is used while `/tmp/scarab` is absent).
- Fill in the pull request template; it asks for the level of the change and the gates you ran. At level 1 and
  above, the body also has a "Deviations from the reference" section (`None`, or a table of the behaviour, the
  reference file and line at its pin, what Scarab does, and the difference's class with the link to its approval,
  as [REF-7](docs/design-rules.md#ref-7) says) and a "Gaps" section
  (`None`, or bullets that each start with the issue tracking the gap); a section that opens with `None` may go on
  in prose. Scarab references the Haskell cardano-node in every respect for production behaviour, so a deviation
  is the owner's decision, never a silent choice. `scripts/pr_policy.py` checks, on every pull request event, the
  title, paths, level and "Storage format change" section of a storage format change
  ([FMT-1](docs/design-rules.md#fmt-1)), a bot's pull request included; and, except for a bot's pull request and a
  promotion of `dev`, the level, its floor from the changed files (a file other than documentation makes it at
  least 1, the persisted-format register, the storage format manifest or its guard at least 3), both sections, and
  the independent review of a pull request that is not a draft (from the cutoff, read from the pull request's
  comments and reviews)
  (decided 2026-10-29, [#400](https://github.com/KD5UJC-XYZ/scarab/issues/400#issuecomment-6506671003); both
  sections required from level 1, owner decision 2026-11-04 — [decisions register](docs/decisions.md#process),
  [#778](https://github.com/KD5UJC-XYZ/scarab/pull/778)).
- A pull request that changes a control file is a pull request of its own, titled with the type `ci`
  (`ci(policy): ...`), that touches nothing but control files, documentation and the rest of `scripts/` and
  `.github/` other than what Scarab ships. The control files decide which checks a pull request's CI runs and how
  they pass, how its review is judged, and what agents are told: the workflows, the guard registry and its runner,
  the change classifier, the test shards' planner and the other scripts and inputs the required jobs rest on, this
  policy and the review script, the parameters of a promotion and of a publication
  (`release/promotion-policy.json`, `release/publication-policy.json`), and `AGENTS.md` (`CONTROL_PATHS` in
  `scripts/pr_policy.py`). Every module under `scripts/` that one of them imports is a control file too, and so is a file Python would load in place of such a
  module. A pull request's other checks run its own workflows and scripts, so this keeps any other pull request from
  changing those files in the checks that judge it. Guard data are not control files, and neither are a guard's own
  rules or the build definition: they change with the code they check. The guard registry may gain guards with the
  code they check; leaving one out or changing one is a control change. The policy also runs the storage format
  guard of the default branch over the pull request's files, read as data, unless the pull request changes the
  guard, which makes it a storage format change ([FMT-1](docs/design-rules.md#fmt-1)), or is a promotion of `dev`;
  a symbolic link in the pull request's tree fails the policy, since a checkout would follow it to other bytes. A
  promotion of `dev` and a storage format change are not held to the control rule; a bot's pull request is
  ([#2073](https://github.com/KD5UJC-XYZ/scarab/issues/2073)).

A persisted-format change starts by asking the owner ([FMT-1](docs/design-rules.md#fmt-1)); only with the owner's
approval, given in the chat session doing the work, does it follow the
[storage migration procedure](docs/storage-migrations.md), in a pull request of its own, alongside the applicable
gates above.
