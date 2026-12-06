# How work moves

How Scarab's work is tracked, from an idea to a closed issue with evidence. It is written for the
owner, for contributors and for independent agent sessions working in parallel (see also
[AGENTS.md](../AGENTS.md)). The aim is a lean, flexible process: priorities can change at any time,
work can be parked and resumed, and nothing goes stale silently.

## One place per question

| Question | Source of truth | Kept current by |
|---|---|---|
| What work exists, and what state is it in? | [GitHub issues](https://github.com/KD5UJC-XYZ/scarab/issues), one per roadmap ID, with a `status:` label | whoever moves the work, when it moves |
| What is planned, grouped by area? | [roadmap.md](roadmap.md), generated from the register [roadmap.json](data/roadmap.json) by `scripts/render_roadmap.py`: one entry per item, ID, issue link and status; each status derived from its issues through a snapshot that a nightly pull request refreshes | the change that finishes or adds an item |
| What scope does an open issue belong to? | [Milestones](https://github.com/KD5UJC-XYZ/scarab/milestones), scope buckets ([labels and milestones](#labels-and-milestones); each described in [the roadmap](roadmap.md#milestones)) | triage |
| What rules does the code follow? | [design-rules.md](design-rules.md): one entry per rule, with its ID, scope, exceptions, enforcement and reason | the change that adds or changes a rule, with its sweep of the tree |
| Why is it built this way? | [Architecture decision records](adr/README.md) | a new ADR when a decision is made or reversed |
| What has the owner decided, and what would reopen it? | [decisions.md](decisions.md): one row per decision, linking its record (the ADR or the issue comment) | the change that first relies on the decision |
| How will a large piece of work be built? | [Design documents](design/README.md): approved plans, with their stages | the plan's owner, as stages land |
| What is verified, against what? | [compatibility.md](compatibility.md) (generated matrix; register in `data/compatibility.json`, pages and evidence log in `compatibility/`) | the change that adds evidence |
| What changed? | [CHANGELOG.md](../CHANGELOG.md), and the fragments in [changes/](../changes/README.md) until a release folds them in | every change a user could notice, as a fragment |
| Where is the code, and what covers it? | [codemap.md](codemap.md), generated from `docs/data/codemap.json` and `build.sbt` (CI checks it) | the change that moves a package, entry point or suite |
| How fast and how large? | [performance.md](performance.md) | runs that measure |

[questions.md](questions.md), [glossary.md](glossary.md) and the [playbooks](playbooks/README.md) are
navigation, not sources of truth: they point to the documents above and to the code, and the change
that moves what they point to updates them.

Working notes, run logs and scratch analysis stay out of the repository (contributors keep them
locally; the maintainer's sessions use the ignored `.workspace/` directory). The files a workflow tool
writes for its own use are working notes too: a spec, a plan, a task list or a validation log, for
example a `specs/` directory. What a reader needs later is distilled into one of the documents above:
an approved plan into a [design document](design/README.md), its tasks into issues, and its evidence
into the pull request and wherever the [definition of done](#definition-of-done) asks for it.
`scripts/check_top_level.py` refuses a tracked top-level directory that is not on its list; a real new
one is added to that list in the pull request that adds it (owner's decision, 2026-11-25,
[decisions register](decisions.md#process)).

## Lifecycle of an item

```mermaid
flowchart LR
  idea([idea]) -->|shaped: acceptance criteria| backlog([backlog])
  backlog -->|picked up| doing([in progress])
  doing -->|gates pass, evidence recorded| done([closed: done])
  doing -->|paused on purpose| parked([parked])
  parked -->|resumed| doing
  doing -->|waits on X| blocked([blocked])
  blocked --> doing
  idea -->|not worth it| dropped([closed: not planned])
  backlog --> dropped
```

| State | How it shows | Meaning |
|---|---|---|
| idea | open issue, `status:idea` | captured, not yet shaped; anyone may add one at any time |
| backlog | open issue, `status:backlog` | shaped: has scope and acceptance criteria, a priority (`priority:P0..P2`) and an area; not started |
| in progress | `status:in-progress` | someone (a person or an agent session) is on it now |
| blocked | `status:blocked` | waits on another issue or a decision, named in a comment |
| needs owner | `status:needs-owner` | waits on a decision or an action only the owner can take |
| parked | `status:parked` | paused on purpose: started and set aside (the latest comment says what is done, where the branch is and how to resume), or shaped but held back behind other work (for example the Leios items) |
| owner review | label `owner-review` | the owner's review feedback; triaged into a fix, a rule with a sweep, a design issue or an answer, each replied to with its commit ([CONTRIBUTING.md](../CONTRIBUTING.md#owner-review-feedback)) |
| done | closed as completed | the definition of done below holds; the closing comment carries the evidence |
| not planned | closed as not planned | decided against, with the reason in a comment (and an ADR if it was a design choice) |

**Keeping the open list short.** Open an issue for work that will start within about two weeks, or that
needs a decision or a tracked gap. Work further out is a roadmap line, not an issue. Sub-items of one
epic are a checklist in the epic's issue (the Leios items in #73, the performance work in #124), not
an issue each. A P2 item that follows up an open issue is a checklist line of that issue:
`python3 scripts/file_issue.py --priority P2 --parent N` posts its details as a comment on N and adds the line
to N's checklist. A P2 item that needs an issue of its own says why with `--own-issue`, and the reason is
kept in its body; P0 and P1 items are issues. Fold or close a shaped issue that has not moved for a quarter,
with a pointer to where the item now lives (a P0 or P1 issue only with the owner's approval,
[changing course](#changing-course)).

**Spikes** (`kind:spike`) are time-boxed explorations. A spike ends in one of three outcomes, recorded
in its closing comment and, when it shapes the design, in an ADR: *adopt* (follow-up issues opened),
*park* (what was learned, what would restart it) or *drop*. A document produced by a spike says
"spike" in its status line until the outcome is decided.

### Now, next, later

- **Now**: issues labelled `status:in-progress`, at most 20 at a time: work runs in parallel. An issue
  that is not moving goes back to the backlog or is parked, whatever the count (a P0 or P1 issue is parked only with
  the owner's approval, [changing course](#changing-course)).
- **Next**: the `status:backlog` issues of each milestone, in the [order of work](roadmap.md#order-of-work),
  then by priority.
- **Later**: ideas and parked issues, which carry no milestone.

### Changing course

Changing your mind is normal, not a failure of planning:

- **A new idea** becomes an issue with `status:idea` (or a line to the maintainer, who files it). It is
  shaped and placed at the next triage, not necessarily started.
- **A change of priority** is a label or milestone change, with one sentence on why. Lowering the priority of a P0
  or P1 issue, parking it, closing it as not planned, or folding it into an issue of lower priority needs the owner's
  approval first, asked in the chat session doing the work ([what approval is](design-rules.md#approval)); such an
  issue still closes as completed under the definition of done without it (owner decision, 2026-11-23).
- **An interruption** parks the current item (a P0 or P1 issue only with the owner's approval, above): push or
  record the branch, write the resume comment, label it `status:parked`. Parked work is resumed from the comment, not from memory.
- **A reversed decision** gets a new ADR that supersedes the old one; the old one is kept and marked.

### Labels and milestones

Every open issue carries one or more `area:` labels, one `priority:` and one `status:` label, and a milestone unless its
status is `status:idea` or `status:parked` (owner decision, 2026-10-29):

- areas: `area:<module>` for each sbt module of the [code map](codemap.md) (so a new module is an area at
  once), and for work in no module `area:build` (the build, CI and releases), `area:scripts` (devnet, tooling,
  guards) and `area:docs`; the work stream of an issue is its roadmap item, not a label (owner decision,
  2026-10-29);
- priorities: `priority:P0`, `priority:P1`, `priority:P2`, highest first;
- statuses: the states of the table above;
- milestones are scope buckets, not versions: `reference-parity`, `mainnet-evidence`, `leios-dijkstra`
  (owner decision, 2026-10-29).

`status:in-progress` means an open PR or an active worktree exists for the issue. One not updated for 7 days is
reported as stale (the nightly triage below flags it), and so is a
`status:needs-owner` issue not updated for 14 (triage rule of [#400](https://github.com/KD5UJC-XYZ/scarab/issues/400)).
File an issue through a form or through `python3 scripts/file_issue.py` (`--help` shows its options), which refuses
one without the three labels and a milestone, and a P2 item with neither a parent nor a reason for an issue of its
own ([keeping the open list short](#lifecycle-of-an-item)).

An issue that carries a decision of the owner's gets the `owner-decision` label, and the rows of
[the decisions register](decisions.md) cite the issues their decisions came from. The check below reports a labelled
issue that no row cites, open or closed: the labelling rules are about open issues, but a decision's issue is
usually closed by the time the decision is written down ([#612](https://github.com/KD5UJC-XYZ/scarab/issues/612)).

The nightly [triage workflow](../.github/workflows/triage.yml), which also runs when an issue is opened, fixes the
mechanical drift itself with `python3 scripts/triage_fix.py --apply` (owner decision, 2026-10-29; the script's
docstring lists the rules): a closed issue loses the statuses that claim work; a form's area and priority answers
become labels; an open pull request whose merge into `main` changes nothing gets a comment; a shaped issue without a
milestone gets the bucket its title names, or `reference-parity`; a `status:in-progress` issue quiet for 7 days,
with no open pull request or branch naming it and no recent comment, is flagged with a comment and keeps its labels.
A person always wins: `triage:hold` on an issue stops every fix, a fix a person undid is not made again, and each
issue gets at most one comment a run, listing every fix and how to undo it. The fixes are switched on one at a time
through the repository variable `SCARAB_TRIAGE_FIXES` (the mechanical ones first); until then each is only
reported. Run the script without `--apply` to see what it would do. What needs a person,
`python3 scripts/status.py --check` lists, and the workflow writes that list into the one issue titled "Triage
report".

Finished work does not stay on a branch out of sight: the nightly [branch watch](../.github/workflows/branch-watch.yml)
(`python3 scripts/branch_watch.py`, whose docstring has the rules) keeps one issue listing every remote branch with
commits in no base branch (`main`, `dev`, `release/*`, or a `land/*` integration branch that a pull request targets)
that no pull request carries, its tip older than a day, newest first. Such a branch is landed through a pull request,
named in one whose head carries it under other commits (a description line ``Carries: `<branch>` at <tip>``), held
on purpose by a line of `docs/data/branch-watch-held.txt` with its issue and reason (the issue lists it apart), or
deleted. A run that cannot read its evidence whole fails and leaves the issue as it is.

### Triage and health check

Nightly, the triage report; at each release, and whenever the list feels stale:

- the triage report is clean;
- the branch watch lists no branch;
- every `status:in-progress` issue really is moving, and every `status:parked` one has its resume comment;
- [roadmap.md](roadmap.md), the issue states and the milestones agree;
- every document's status line is still true (current, proposal, spike or historical);
- CI is green, including the nightly scenarios, and dependency updates (`dependencyUpdates`) are reviewed.

Which open issues are already done, and what to pick up next, is the
[audit playbook](playbooks/audit-the-open-issues.md).

## Definition of done

An item is closed as done when all of these hold:

1. The change is on `main`, the gates for its level passed
   ([CONTRIBUTING.md](../CONTRIBUTING.md#gates-and-ceremony-by-level-of-change)), and main CI is green.
   Nightly CI remains the continuing safety net, not an additional wait before closing each issue.
   A red nightly is fixed before new work lands, as CONTRIBUTING describes.
2. Evidence is recorded where its level asks: a test or fixture always; the compatibility matrix for
   consensus-critical work (level 3); the evidence log for stage-boundary runs (level 4);
   performance numbers in performance.md.
3. A changelog fragment in `changes/` if a user could notice. The roadmap item follows its issue: closing the
   issue marks it done at the next nightly refresh (items are never renumbered or deleted).
4. Every gap the work leaves is tracked: a new issue or roadmap item, linked from the closing comment.
   "Not yet" in a document always points at an item.
5. The closing comment states what was done, the commit, and the evidence.

## Documents have a status

Each design or reference document starts with a status line:

- **Current**: describes what the code does now.
- **Proposal**: a plan or estimate, not scheduled or not started.
- **Spike**: exploratory work whose outcome is not decided.
- **Historical**: a record of a run or a decision, kept as it was.

When the code changes what a current document describes, the same change updates the document.

## Findings from an independent audit

An audit or independent review of `main` produces tickets, not a side document. Each finding is one
issue with the label `audit`, a title that starts with its audit ID (`[AUD-01]`, `[AUD-02]`, ...), a
priority (`P0` consensus safety, `P1` the next stabilisation or audit-preparation work, `P2` a bounded
follow-up) and a milestone. A finding is checked against the source before its ticket is written, and the
ticket says which parts are confirmed from source, which come from an earlier reproduction and which are
consequences still to verify. Its priority rests on what is established: behaviour confirmed from the cited source
or by a recorded run (a verdict that differs from the reference's, a crash, a measured growth). A consequence
reasoned from that behaviour and not run, such as that nodes would then diverge, is listed as still to verify
and does not raise the priority; nor does it raise the severity [SECURITY.md](../SECURITY.md#reporting) judges
by impact. A finding about bytes answers the three questions of
[BYT-2](design-rules.md#byt-2).

Every audit ticket states the **boundary** it concerns, the **trusted assumptions**, the **invariant**
that must hold, the **acceptance criteria** and the **evidence** required (the
[audit finding template](../.github/ISSUE_TEMPLATE/audit.yml) has these fields; the registered upstream
revisions to cite are in `docs/data/reference-pins.json`). The fix keeps the
reproduction as a regression test, and the relevant row of [compatibility.md](compatibility.md)
is updated. [SECURITY.md](../SECURITY.md#reporting) decides whether a finding goes to a private security advisory
or to a public ticket; a public ticket describes the missing property and the reference's behaviour. Findings that strengthen an existing item go into
that item as a comment, not as a duplicate. Changes to repository settings (branch protection, reviews)
are the maintainer's, never an agent's.

## Parallel work

Large items are split into stages or jumps in a design document, each small enough for one session.
Independent sessions work in separate git worktrees and separate build containers
([AGENTS.md](../AGENTS.md)), and each opens its own PR when its level's gates pass
([CONTRIBUTING.md](../CONTRIBUTING.md#landing-in-parallel)); nightly CI runs the expensive scenarios
on what landed.

Work targets `main` for now. The planned cutover follows
[the release design](design/releases.md): normal integration targets `dev`, and only same-repository
`dev` can then be a PR source for `main`. Other targets accept any source. #161 tracks branch/check enforcement; implementation completion still requires the
main integration and evidence in the definition of done above. Preparing a prerelease or stable release plan
does not close the adopted-preprod-block gate.
