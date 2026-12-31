#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Run the independent review of a pull request's diff, with the model and effort its level requires.

This file is the one home of the reviewers' models and of the lowest reasoning effort each change allows. It runs one
of two engines: Codex (`--engine codex`, the default) or Claude (`--engine claude`). `CODEX_MODELS` and
`CLAUDE_MODELS` list each engine's accepted models, the pinned one first: the script runs the first, and
`scripts/pr_policy.py` accepts a stamp that names any model of `MODELS`, both lists together, so changing a pin does
not refuse the stamps already posted on open pull requests. CONTRIBUTING.md "Independent review" says which engine
reviews which change.
`LEVEL_FLOOR` holds the floors, and `DECISIVE_FLOOR` the floor of a change to a design document or an ADR, which
decides what later code does; CONTRIBUTING.md "Independent review" states the rule and `scripts/pr_policy.py` reads
both from here. `--effort` may raise the effort above the floor, never lower it.

The review runs with the file system read-only and no network for its commands: a permission profile that extends
Codex's `:read-only` profile with the network off, no approvals and no user or project exec-policy rules, which could
allow a command outside the sandbox. A read-only file system alone does not stop a command that reaches the network
from acting with credentials it can read (a `gh` sign-in posted a comment so), so the network stays off. Live web
search is requested, and runs on the model's side, not in the sandbox; whether Codex grants it is not checked. Codex's
app connectors and browser tools (`CODEX_DISABLED`), which act outside the sandbox, are turned off. Upstream sources
are read from the local clones of the reference repositories (`REFERENCES`, beside the main checkout, `git-<name>`
each): before the run the script fetches, outside the sandbox, with no prompt and within `FETCH_TIMEOUT`, any
revision of such a repository that the diff's added lines cite and its clone lacks, and the files of a cited revision
that its clone lacks, as the clones are partial and the sandbox cannot fetch one on demand (`fetch_cited`, with Git
2.29 or newer; with an older one every cited revision is named for web search). No credential helper is asked, and a
fetch that runs out of time is killed with every process it started. The brief names the clones, and a revision still
missing in part is named in the brief too, for web search. Clones in a directory that
holds files the reviewed tree tracks are not used (`outside`), so a change under review cannot supply one. Rules and requirements of the machine's system or managed configuration
still apply, as they do to every Codex run there. Every setting is passed on the command line, and the user's Codex
configuration is not loaded (`--ignore-user-config`): it cannot change the model, the effort or the sandbox, and a
permission profile of the same name there cannot add grants. The sign-in still comes from `CODEX_HOME`; when the
ignored user configuration was what chose the keyring to keep it, a sign-in kept only there is not found, and the run
fails. A worktree with a `.codex`
entry at its root is refused before Codex starts: a project trusted by any configuration layer, system or managed
ones included, would have Codex load that configuration, whose MCP servers and hooks run outside the sandbox, so the
change under review cannot supply any.

The Claude engine runs `claude --print --restricted` on the pinned Sonnet model at the effort, in the worktree.
Restricted mode removes every tool that runs a command, loads no user, project or local settings (so neither the
change under review nor the user's configuration can add hooks, plugins or permissions; managed settings still apply) and confines the file tools to
the worktree and the directory the script adds. The script also loads no MCP servers, sets permission mode `dontAsk`,
names the tools `CLAUDE_TOOLS` (reading, searching and the web, as the Codex engine has web search) and allows the
two web tools without asking, passes no setting sources either, turns off
CLAUDE.md files and auto memory, and drops the variables that would override the model or the effort
(`CLAUDE_ENV_DROP`). The reviewer cannot run git, so the script writes the scope's diff and commit list into a private
directory it adds (`--add-dir`) and names them in the brief. Its run is accepted only when it ends within
`CLAUDE_TIMEOUT`, the JSON result reports success, a final message, output from the pinned model (with at most a
Haiku model beside it, which Claude Code uses to read fetched pages), more than one turn and no refused access to the
scope, and the review names no e-mail address that is
neither in the diff nor an example or no-reply address (Claude Code shows the reviewer the user's). The effort is the
one passed on the command line, which the result does not report.

The floor comes from the pull request's whole diff (`--pr-base`); `--base` sets the review's scope, which a second
review narrows to the fix commits. The scope is resolved before the run, added to the brief as a `git diff` range,
and recorded in the stamp for the reader as `from=<the commit it starts at>`, with `scope=full` when that is where
the pull request's diff starts (its merge base) or `scope=fixes`; `pr_policy.py` judges the stamp's model and effort
and follows `head=`, `from=` and `scope=` from the pull request's head down to a review of the whole diff.
With either engine the worktree must be clean before the run and its HEAD and status unchanged after it. A Codex run
is accepted only when Codex exits successfully with a completed turn and a final message and reports no reroute to
another model, and the session file Codex wrote records the model and effort in every turn, the read-only sandbox and
the commands' network off (`network_of`: positive evidence, not the absence of a grant). The output file, outside the worktree, starts with a stamp line (`<!-- codex-review model=... effort=... level=...
head=... from=... scope=... -->`), then a line for the reader and the review; it is posted as it is, as a comment or
as the body of a pull request review, never in the description, and `pr_policy.py` reads the stamp from the first line
of either. Links to files in the worktree become `path:line`,
other absolute links plain text, and a review that still names a home directory is refused, since the review is
public. The stamp records what the session file shows; it is evidence against a mistaken run, not a signature.

To review someone else's change, run the base branch's copy in Python's isolated mode, so no code of the change runs
before the sandbox does: `git show origin/main:scripts/codex_review.py > <scratch>/codex_review.py`, then
`python3 -I <scratch>/codex_review.py --cd <worktree> ...`.

Usage: python3 scripts/codex_review.py --level N --brief BRIEF.md --out REVIEW.md [--effort E] [--base REVISION]
"""
from __future__ import annotations

import argparse
import json
import os
from pathlib import Path
import re
import signal
import subprocess
import sys
import tempfile
import time

CODEX_MODELS = ("gpt-6.2-astra",)
CLAUDE_MODELS = ("claude-sonnet-5-5",)
MODELS = CODEX_MODELS + CLAUDE_MODELS
MODEL = CODEX_MODELS[0]
CLAUDE_MODEL = CLAUDE_MODELS[0]
ENGINES = ("codex", "claude")
CLAUDE_EFFORTS = ("low", "medium", "high", "xhigh", "max")
CLAUDE_TOOLS = ("Read", "Grep", "Glob", "WebFetch", "WebSearch")
CLAUDE_ENV_DROP = ("CLAUDE_CODE_EFFORT_LEVEL", "ANTHROPIC_MODEL", "ANTHROPIC_DEFAULT_OPUS_MODEL",
                   "ANTHROPIC_DEFAULT_SONNET_MODEL", "ANTHROPIC_DEFAULT_HAIKU_MODEL", "ANTHROPIC_SMALL_FAST_MODEL",
                   "CLAUDE_CODE_SUBAGENT_MODEL", "MAX_THINKING_TOKENS")
CLAUDE_ENV_SET = {"CLAUDE_CODE_DISABLE_CLAUDE_MDS": "1", "CLAUDE_CODE_DISABLE_AUTO_MEMORY": "1"}
CLAUDE_TIMEOUT = 3 * 3600
EMAIL = re.compile(r"[A-Za-z0-9._%+-]+@[A-Za-z0-9-]+(?:\.[A-Za-z0-9-]+)+")
PUBLIC_EMAIL = re.compile(r"[^@]+@(?:example\.(?:com|org|net)|[A-Za-z0-9.-]*\.invalid|users\.noreply\.github\.com)"
                          r"|noreply@[A-Za-z0-9.-]+")
AUXILIARY = re.compile(r"claude-haiku-[0-9a-z.-]{1,40}")
CLI_VERSION = re.compile(r"[0-9][0-9A-Za-z.+-]{0,39}")
EFFORTS = ("low", "medium", "high", "xhigh", "max", "ultra")
LEVEL_FLOOR = {0: "medium", 1: "high", 2: "high", 3: "xhigh", 4: "xhigh"}
DECISIVE = ("docs/adr/", "docs/design/")
DECISIVE_FLOOR = "high"
PROFILE = "scarab_review"
CODEX_DISABLED = ("apps", "browser_use", "browser_use_external", "in_app_browser")
REFERENCES = Path(".workspace") / "reference"
CITED = re.compile(r"(?<![\w.-])([a-z][a-z0-9-]*[a-z0-9])(?:/(?:blob|tree|commit)/| @ ?| )`?"
                   r"((?=[a-f]*[0-9])[0-9a-f]{7,40})(?![\w-])")
FETCH_TIMEOUT = 300
GIT_QUIET = {"GIT_TERMINAL_PROMPT": "0", "GIT_ASKPASS": "", "SSH_ASKPASS": "", "GIT_SSH_COMMAND": "ssh -o BatchMode=yes",
             "GCM_INTERACTIVE": "never"}
# The reference repositories are public: a fetch consults no credential helper, so none can ask for a sign-in.
GIT_NO_CREDENTIALS = ["-c", "credential.helper="]
# The oldest Git with every option the reference check uses (`fetch --no-write-fetch-head`, 2.29).
GIT_OLDEST = (2, 29)
STAMP = re.compile(r"<!-- codex-review ([a-z]+=[^\s>]+(?: [a-z]+=[^\s>]+){0,15}) -->")
REQUIRED = ("model", "effort")
LINK = re.compile(r"\[([^\]\n]{1,300})\]\((/[^)\s]{1,500})\)")
LINE = re.compile(r"(?:#L|:)(\d+)(?:-L?\d+)?$")
ATTRIBUTION = "Independent review by Codex "
ATTRIBUTIONS = (ATTRIBUTION, "Independent review by Claude ")
HOME_PATH = re.compile(r"(?:/home|/Users)/[^\s/`'\"<>()\[\]]+")
COMMENT = re.compile(r"<!--.*?(?:-->|\Z)", re.DOTALL)


class ReviewError(Exception):
    """The review did not run as required, so it is no review."""


def rank(effort):
    if effort not in EFFORTS:
        raise ReviewError(f"unknown effort {effort!r}; one of {', '.join(EFFORTS)}")
    return EFFORTS.index(effort)


def floor(level, files=()):
    """The lowest effort a review of a change of `level` touching `files` may run at."""
    if level not in LEVEL_FLOOR:
        raise ReviewError(f"unknown level {level!r}")
    base = LEVEL_FLOOR[level]
    if any(f.startswith(DECISIVE) for f in files) and rank(DECISIVE_FLOOR) > rank(base):
        return DECISIVE_FLOOR
    return base


def stamp(fields):
    return "<!-- codex-review " + " ".join(f"{k}={v}" for k, v in fields.items()) + " -->"


def stamp_line(line):
    """The fields of `line` when it is a stamp (trailing spaces aside), or None. A stamp with a repeated field, or
    without the model or the effort the policy judges, is refused."""
    match = STAMP.fullmatch(line.rstrip("\r "))
    if not match:
        return None
    pairs = [pair.split("=", 1) for pair in match.group(1).split(" ")]
    fields = dict(pairs)
    if len(fields) != len(pairs):
        raise ReviewError("the stamp repeats a field")
    missing = [k for k in REQUIRED if k not in fields]
    if missing:
        raise ReviewError(f"the stamp lacks {', '.join(missing)}")
    return fields


def stamp_of(text):
    """The fields of the stamp on the first line of `text` (a posted comment or review), or None when the first line
    is not a stamp. A stamp refused by `stamp_line`, or with no review after it besides its attribution line and
    HTML comments (one left open runs to the end, as GitHub renders it), is refused."""
    first, _, rest = (text or "").partition("\n")
    fields = stamp_line(first)
    if fields is None:
        return None
    body = [line for line in COMMENT.sub("", rest).split("\n")
            if line.strip() and not line.strip().startswith(ATTRIBUTIONS)]
    if not body:
        raise ReviewError("the stamp has no review after it")
    return fields


def stamp_problem(fields, level, files=()):
    """Why a stamp does not meet the requirement for a change of `level`, or None when it does: a model `MODELS`
    accepts, at an effort no lower than the floor."""
    if fields.get("model") not in MODELS:
        return f"the review ran on {fields.get('model')!r}, not on an accepted model ({', '.join(MODELS)})"
    effort = fields.get("effort")
    if effort not in EFFORTS:
        return f"the review's effort {effort!r} is unknown"
    need = floor(level, files)
    if rank(effort) < rank(need):
        return f"the review ran at effort {effort}, below {need} for a level {level} change"
    return None


def command(effort, workdir, last_message, codex="codex"):
    """The Codex command line; the brief goes on standard input."""
    return [codex, "exec", "-m", MODEL, "-c", f'model_reasoning_effort="{effort}"',
            "-c", f'default_permissions="{PROFILE}"', "-c", f'permissions.{PROFILE}.extends=":read-only"',
            "-c", f"permissions.{PROFILE}.network.enabled=false", "-c", 'approval_policy="never"',
            "-c", 'web_search="live"', *(a for f in CODEX_DISABLED for a in ("--disable", f)),
            "--ignore-user-config", "--ignore-rules", "--json", "-o", str(last_message), "-C", str(workdir), "-"]


def references(workdir):
    """The directory of the reference clones: `REFERENCES` in the main checkout of `workdir`'s repository. Git prints
    the common directory relative to `workdir` or absolute (`--path-format` is Git 2.31's, newer than `GIT_OLDEST`)."""
    common = (Path(workdir) / git(workdir, "rev-parse", "--git-common-dir").strip()).resolve()
    return common.parent / REFERENCES


def lacking(clone, revision):
    """What `clone` lacks of `revision`: None when it lacks the commit itself, else the names of the objects of its
    tree (files and directories) that it lacks, as a partial clone (`blob:none`) does until a file is read. `rev-list
    --missing=print` lists a missing object instead of fetching it, so this never reads the network, on any Git; the
    revision is peeled to a commit, so a file or directory that it abbreviates is not taken for one."""
    run = subprocess.run(["git", "-C", str(clone), "rev-list", "--objects", "--no-object-names", "--no-walk",
                          "--missing=print", f"{revision}^{{commit}}", "--"], capture_output=True, text=True,
                         env={**os.environ, **GIT_QUIET})
    lines = run.stdout.splitlines()
    if run.returncode != 0 or not lines or lines[0].startswith("?"):
        return None
    return [line[1:] for line in lines if line.startswith("?")]


def fetch(clone, *args, deadline, objects=()):
    """`git fetch` into `clone`, with no prompt, no credential helper and within what is left of `deadline` (a
    time.monotonic() value); False when it failed or the time ran out, when the fetch and every process it started
    (it runs in a process group of its own) are killed. With `objects`, fetch those objects by name instead, as Git
    fetches what a partial clone lacks: without negotiation, which would let the server leave out an object
    reachable from a commit the clone holds."""
    left = deadline - time.monotonic()
    if left <= 0:
        return False
    command = ["git", "-C", str(clone), *GIT_NO_CREDENTIALS, "fetch", "--quiet", *args]
    if objects:
        command = ["git", "-C", str(clone), *GIT_NO_CREDENTIALS, "-c", "fetch.negotiationAlgorithm=noop", "fetch",
                   "--quiet", "--no-tags", "--no-write-fetch-head", "--recurse-submodules=no", "--filter=blob:none",
                   "--stdin", "origin"]
    try:
        process = subprocess.Popen(command, stdin=subprocess.PIPE, stdout=subprocess.DEVNULL,
                                   stderr=subprocess.DEVNULL, env={**os.environ, **GIT_QUIET}, start_new_session=True)
    except OSError:
        return False
    try:
        process.communicate("".join(f"{name}\n" for name in objects).encode(), timeout=left)
        return process.returncode == 0
    except subprocess.TimeoutExpired:
        os.killpg(process.pid, signal.SIGKILL)
        process.wait()
        return False


def git_version():
    """This Git's version as a tuple of numbers, or () when it cannot be read."""
    found = re.search(r"(\d+)\.(\d+)", subprocess.run(["git", "version"], capture_output=True, text=True).stdout)
    return tuple(int(part) for part in found.groups()) if found else ()


def outside(refs, workdir):
    """`refs` holds nothing of the reviewed tree, so a change under review cannot supply a clone, or a clone's Git
    configuration, that the fetch would run outside the sandbox: where `refs` (as given, and resolved) lies in the
    reviewed tree, the tree tracks nothing under its top directory there, neither a file nor a symbolic link nor a
    submodule's gitlink."""
    top = Path(git(workdir, "rev-parse", "--show-toplevel").strip()).resolve()
    for path in (refs.absolute(), refs.resolve()):
        try:
            inner = path.relative_to(top)
        except ValueError:
            continue
        if not inner.parts or git(workdir, "ls-files", "--", inner.parts[0]).strip():
            return False
    return True


def fetch_cited(diff, refs):
    """Fetch into each clone `refs/git-<name>` the revisions of `<name>` that the added lines of `diff` cite
    (`<name> <revision>`, `<name> @ <revision>` or `<name>/blob/<revision>/`) and that it lacks, then the files of
    each such revision that it lacks; return the clones' names and the citations still unresolved, as `<name>
    <revision>`, a revision whose files the clone still lacks in part among them. A failed fetch is not an error: the
    reviewer is told the revision is missing."""
    added = "\n".join(line[1:] for line in diff.split("\n") if line.startswith("+") and not line.startswith("+++"))
    clones = sorted(d.name.removeprefix("git-") for d in refs.glob("git-*") if d.is_dir()) if refs.is_dir() else []
    cited = sorted(set(CITED.findall(added)))
    if git_version() < GIT_OLDEST:
        # An option this Git lacks would read as a missing revision: check nothing, and name every citation.
        return clones, [f"{name} {revision}" for name, revision in cited if name in clones]
    missing = {}
    for name, revision in cited:
        if name in clones and lacking(refs / f"git-{name}", revision) != []:
            missing.setdefault(name, set()).add(revision)
    unresolved, deadline = [], time.monotonic() + FETCH_TIMEOUT
    for name, revisions in sorted(missing.items()):
        clone = refs / f"git-{name}"
        if any(lacking(clone, revision) is None for revision in revisions):
            fetch(clone, "--tags", "origin", deadline=deadline)
        for revision in sorted(revisions):
            if len(revision) == 40 and lacking(clone, revision) is None:
                fetch(clone, "origin", revision, deadline=deadline)
            files = lacking(clone, revision)
            if files:
                fetch(clone, deadline=deadline, objects=files)
            if lacking(clone, revision) != []:
                unresolved.append(f"{name} {revision}")
    return clones, unresolved


def sources_note(refs, clones, unresolved):
    """What the brief tells a reviewer whose commands have no network about where upstream sources are."""
    note = "Commands you run have no network; live web search works. "
    if clones:
        note += (f"Upstream repositories are cloned at `{refs}/git-<name>` for {', '.join(clones)}: read a file at a "
                 f"revision with `git -C {refs}/git-<name> show <revision>:<path>`. Cite upstream code by repository, "
                 "revision, path and line, never by a local path. ")
    if unresolved:
        note += f"Not in those clones, so read them on the web: {', '.join(unresolved)}. "
    return note.rstrip() + "\n"



def claude_command(effort, scope_dir, claude="claude"):
    """The Claude command line; the brief goes on standard input and the run's working directory is the worktree.
    Every option takes its value in one argument, so none of the variadic ones can swallow another."""
    return [claude, "--print", "--restricted", f"--model={CLAUDE_MODEL}", f"--effort={effort}", "--setting-sources=",
            "--strict-mcp-config", "--permission-mode=dontAsk", "--disable-slash-commands", "--no-session-persistence",
            "--output-format=json", f"--tools={','.join(CLAUDE_TOOLS)}", "--allowedTools=WebFetch,WebSearch",
            f"--add-dir={scope_dir}"]


def claude_env(environ):
    """The environment of a Claude run: CLAUDE.md files and auto memory off, no model or effort override."""
    return {**{k: v for k, v in environ.items() if k not in CLAUDE_ENV_DROP}, **CLAUDE_ENV_SET}


def private_emails(text, diff):
    """The e-mail addresses in `text` that are neither in the reviewed diff nor example or no-reply addresses."""
    return sorted({e for e in EMAIL.findall(text) if not PUBLIC_EMAIL.fullmatch(e) and e not in diff})


def claude_message(stdout, scope_dir):
    """The final message of a Claude run from its JSON result, refused unless the run succeeded on the pinned model
    (a Haiku model beside it reads fetched pages) with some output, took a turn beyond its answer (a review reads the
    scope first), and was denied nothing in `scope_dir`, where the script wrote the scope."""
    try:
        result = json.loads(stdout, parse_constant=no_constant)
    except ValueError as error:
        raise ReviewError(f"Claude printed no JSON result: {error}") from error
    if not isinstance(result, dict) or result.get("type") != "result":
        raise ReviewError("Claude printed no result object")
    if result.get("is_error") is not False or result.get("subtype") != "success":
        raise ReviewError(f"the run did not succeed ({result.get('subtype')}): {str(result.get('result'))[:300]}")
    usage = result.get("modelUsage")
    models = set(usage) if isinstance(usage, dict) else set()
    entry = usage.get(CLAUDE_MODEL) if isinstance(usage, dict) else None
    if not isinstance(entry, dict) or not entry.get("outputTokens"):
        raise ReviewError(f"the result reports no turn on {CLAUDE_MODEL}: {sorted(models)}")
    other = sorted(model for model in models if model != CLAUDE_MODEL and not AUXILIARY.fullmatch(model))
    if other:
        raise ReviewError(f"the run used {', '.join(other)} besides {CLAUDE_MODEL}")
    turns = result.get("num_turns")
    if not isinstance(turns, int) or turns < 2:
        raise ReviewError(f"the run took {turns} turn(s), so it read nothing before answering")
    denials = result.get("permission_denials") or []
    if not isinstance(denials, list) or any(str(scope_dir) in json.dumps(denial, ensure_ascii=False)
                                             for denial in denials):
        raise ReviewError("the reviewer was refused the scope the script wrote for it")
    message = result.get("result")
    if not isinstance(message, str) or not message.strip():
        raise ReviewError("the run ended without a final message")
    return message.strip()


def claude_version(claude="claude"):
    run = subprocess.run([claude, "--version"], capture_output=True, text=True)
    version = (run.stdout.split() or [""])[0]
    if run.returncode != 0 or not CLI_VERSION.fullmatch(version):
        raise ReviewError(f"claude --version printed no version: {run.stdout.strip()[:80]!r}")
    return version


def no_constant(name):
    raise ValueError(f"{name} is not JSON")


def records(text, strict=True):
    """The JSON objects of a JSON-lines text, split on newlines only: a JSON string may hold other line breaks. A
    line that is not a JSON object is refused, or skipped when not `strict` (Codex's standard output)."""
    out = []
    for number, line in enumerate(text.split("\n"), 1):
        if line.strip():
            try:
                value = json.loads(line, parse_constant=no_constant)
                if not isinstance(value, dict):
                    raise ValueError("not a JSON object")
                out.append(value)
            except ValueError as error:
                if strict:
                    raise ReviewError(f"line {number} is not a JSON object: {error}") from error
    return out


def thread_of(events):
    """The thread id of a run from its JSON events. The run must end with a completed turn and no failed one, and
    must not have been rerouted to another model (Codex reports a reroute only here, as an error item); an error
    event alone is not a failure, since Codex reports retried errors too."""
    thread, completed = None, False
    for event in records(events, strict=False):
        kind = event.get("type")
        item = event.get("item") or {}
        if kind == "thread.started":
            thread = event.get("thread_id")
        elif kind == "item.completed" and item.get("type") == "error" \
                and str(item.get("message", "")).startswith("model rerouted"):
            raise ReviewError(f"Codex rerouted the run to another model: {item.get('message')}")
        elif kind == "turn.failed":
            raise ReviewError(f"the turn failed: {json.dumps(event)[:400]}")
        elif kind == "turn.completed":
            completed = True
    if not thread:
        raise ReviewError("the run reported no thread")
    if not completed:
        raise ReviewError("the run reported no completed turn")
    return thread


def session_file(thread, home):
    found = sorted(Path(home, "sessions").rglob(f"rollout-*-{thread}.jsonl"))
    if len(found) != 1:
        raise ReviewError(f"expected one session file for thread {thread}, found {len(found)}")
    return found[0]


def session_settings(path):
    """Each turn's model, effort, sandbox and network, and the CLI version, from a session file; a recorded reroute
    to another model is refused too."""
    meta, turns = None, []
    try:
        entries = records(Path(path).read_text(encoding="utf-8"))
    except ReviewError as error:
        raise ReviewError(f"the session file {Path(path).name}: {error}") from error
    for entry in entries:
        payload = entry.get("payload") or {}
        if entry.get("type") == "session_meta" and meta is None:
            meta = payload
        elif entry.get("type") == "turn_context":
            sandbox = payload.get("sandbox_policy") or {}
            turns.append({"model": payload.get("model"), "effort": payload.get("effort"),
                          "approval": payload.get("approval_policy"), "sandbox": sandbox.get("type"),
                          "network": network_of(sandbox, payload.get("permission_profile"))})
        elif payload.get("type") == "model_reroute":
            raise ReviewError(f"Codex rerouted the run to another model: {json.dumps(payload)[:300]}")
    cli = (meta or {}).get("cli_version")
    if not isinstance(cli, str) or not re.fullmatch(r"[0-9A-Za-z.+-]{1,40}", cli) or not turns:
        raise ReviewError(f"the session file {Path(path).name} has no CLI version or no turn context")
    return turns, meta.get("cli_version")


def network_of(sandbox, profile):
    """The commands' network as a turn records it: `on`, `off`, or `unknown` when the record says neither. Codex 0.175
    records the profile's network (`enabled` or `restricted`) and, when it is on, `network_access: true` in the
    sandbox policy; an earlier Codex only the sandbox policy's boolean."""
    access = sandbox.get("network_access")
    network = profile.get("network") if isinstance(profile, dict) else None
    if access is True or network == "enabled":
        return "on"
    if network == "restricted" or (network is None and access is False):
        return "off"
    return "unknown"


def check_session(turns, effort):
    expected = {"model": MODEL, "effort": effort, "approval": "never", "sandbox": "read-only", "network": "off"}
    for turn in turns:
        if turn != expected:
            wrong = {k: turn.get(k) for k, v in expected.items() if turn.get(k) != v}
            raise ReviewError(f"a turn ran with {wrong}, not {expected}")


def scrub(text, workdir):
    """The review without absolute paths: a link into the worktree becomes `path:line`, another absolute link its
    label; refused if a home path is left."""
    roots = sorted({str(Path(workdir).resolve()), str(workdir).rstrip("/")}, key=len, reverse=True)

    def relative(match):
        label, target = match.groups()
        for root in roots:
            if target.startswith(root + "/"):
                path = target[len(root) + 1:]
                line = LINE.search(path)
                where = LINE.sub("", path) + (f":{line.group(1)}" if line else "")
                return label if label in (where, path) else f"{label} (`{where}`)"
        return label

    text = LINK.sub(relative, text)
    for root in roots:
        text = text.replace(root + "/", "")
    left = HOME_PATH.search(text)
    if left:
        raise ReviewError(f"the review still names a home directory ({left.group(0)}...); edit it before posting")
    return text


def git(workdir, *args):
    return subprocess.run(["git", "-C", str(workdir), *args], check=True, capture_output=True, text=True).stdout


def resolve(workdir, revision):
    """The commit `revision` names in the worktree, refused before the run when it names none."""
    return git(workdir, "rev-parse", "--verify", "--end-of-options", f"{revision}^{{commit}}").strip()


def change_base(workdir):
    """Where the change left `main` or `dev`, whichever is newer: the rule of `change_base.py`, held here as this file
    runs alone."""
    known = git(workdir, "for-each-ref", "--format=%(refname)", "refs/remotes/origin/main",
                "refs/remotes/origin/dev").split()
    if not known:
        raise ReviewError("this checkout has no origin/main or origin/dev: name the base with --pr-base")
    return git(workdir, "merge-base", "HEAD", *known).strip()


def changed_files(workdir, base):
    """The paths the diff touches, both sides of a rename, as Git stores them (no quoting); a path that is not UTF-8
    keeps its bytes as surrogates, as `pr_policy.changed_paths` reads them."""
    out = subprocess.run(["git", "-C", str(workdir), "diff", "-z", "--no-renames", "--name-only", f"{base}...HEAD"],
                         check=True, capture_output=True).stdout
    return [path.decode("utf-8", "surrogateescape") for path in out.split(b"\0") if path]


def unchanged(workdir, head):
    if git(workdir, "status", "--porcelain", "--untracked-files=normal") or git(workdir, "rev-parse", "HEAD").strip() != head:
        raise ReviewError("the worktree changed during the review; a review makes no edits")


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--level", type=int, required=True, help="the level the pull request body states (0-4)")
    parser.add_argument("--brief", type=Path, required=True,
                        help="the review brief (docs/playbooks/review-a-change.md)")
    parser.add_argument("--out", type=Path, required=True,
                        help="where to write the review, outside the worktree, to post as a comment")
    parser.add_argument("--effort", help="an effort at or above the change's floor (default: the floor)")
    parser.add_argument("--base", help="where the review's scope starts: the commit before the fixes for a second "
                                       "review (default: the pull request's base)")
    parser.add_argument("--pr-base", help="the pull request's base, whose diff sets the effort floor (default: where "
                                          "the change left origin/main or origin/dev, whichever is newer)")
    parser.add_argument("--cd", type=Path, default=Path.cwd(), help="the worktree to review (default: here)")
    parser.add_argument("--engine", choices=ENGINES, default="codex",
                        help="the reviewer: codex (default) or claude (CONTRIBUTING.md, \"Independent review\")")
    parser.add_argument("--codex", default=os.environ.get("CODEX", "codex"), help=argparse.SUPPRESS)
    parser.add_argument("--claude", default=os.environ.get("CLAUDE", "claude"), help=argparse.SUPPRESS)
    args = parser.parse_args(argv)
    try:
        workdir = Path(git(args.cd.resolve(), "rev-parse", "--show-toplevel").strip())
        if args.out.resolve().is_relative_to(workdir):
            raise ReviewError("write the review outside the worktree under review")
        args.pr_base = args.pr_base or change_base(workdir)
        need = floor(args.level, changed_files(workdir, args.pr_base))
        effort = args.effort or need
        if rank(effort) < rank(need):
            raise ReviewError(f"effort {effort} is below {need}, the floor for this change")
        if args.engine == "claude" and effort not in CLAUDE_EFFORTS:
            raise ReviewError(f"Claude has no effort {effort}; one of {', '.join(CLAUDE_EFFORTS)}")
        if git(workdir, "status", "--porcelain", "--untracked-files=normal"):
            raise ReviewError("the worktree has uncommitted changes; the review covers committed work only")
        if os.path.lexists(workdir / ".codex"):
            raise ReviewError("the worktree has a .codex entry at its root, whose configuration Codex would load in a "
                              "trusted project, MCP servers and hooks outside the sandbox included; review it without")
        head = git(workdir, "rev-parse", "HEAD").strip()
        base = args.base or args.pr_base
        start = git(workdir, "merge-base", "--end-of-options", resolve(workdir, base), head).strip()
        if not changed_files(workdir, start):
            raise ReviewError(f"nothing to review: {head[:9]} changes nothing since {start[:9]}. For a pull request into another "
                              "branch, as a release's, name its base with --pr-base")
        whole = git(workdir, "merge-base", "--end-of-options", resolve(workdir, args.pr_base), head).strip()
        brief = (args.brief.read_text(encoding="utf-8").rstrip("\n")
                 + f"\n\nThe review's scope is `git diff {start}...{head}`.\n")
        scope = "full" if start == whole else "fixes"
        if args.engine == "claude":
            cli = claude_version(args.claude)
            diff = git(workdir, "diff", f"{start}...{head}")
            with tempfile.TemporaryDirectory() as scratch:
                scope_dir = Path(scratch).resolve()
                (scope_dir / "scope.diff").write_text(diff, encoding="utf-8")
                (scope_dir / "commits.txt").write_text(git(workdir, "log", "--format=%H %s", f"{start}..{head}"),
                                                       encoding="utf-8")
                prompt = (brief + f"You cannot run commands. The diff of that scope is in `{scope_dir}/scope.diff` and "
                          f"its commits are in `{scope_dir}/commits.txt`; read them with the Read tool, and read the "
                          f"worktree's files at the head directly.\n")
                try:
                    run = subprocess.run(claude_command(effort, scope_dir, args.claude), input=prompt,
                                         capture_output=True, text=True, cwd=workdir, env=claude_env(os.environ),
                                         timeout=CLAUDE_TIMEOUT)
                except subprocess.TimeoutExpired as error:
                    raise ReviewError(f"claude did not finish within {CLAUDE_TIMEOUT} seconds") from error
            if run.returncode != 0:
                raise ReviewError(f"claude exited with {run.returncode}: {(run.stderr or run.stdout).strip()[-400:]}")
            message = claude_message(run.stdout, scope_dir).replace(f"{scope_dir}/", "")
            unchanged(workdir, head)
            private = private_emails(message, diff)
            if private:
                raise ReviewError(f"the review names {len(private)} e-mail address(es) that are not in the diff; "
                                  "edit it before posting")
            model = CLAUDE_MODEL
            fields = {"model": model, "effort": effort, "level": args.level, "head": head, "from": start,
                      "scope": scope, "engine": "claude", "cli": cli, "tools": "read-only", "network": "on"}
            header = (f"{ATTRIBUTIONS[1]}`{model}` at effort `{effort}` (floor `{need}` for level "
                      f"{args.level}), read-only tools with network, of `{start[:12]}...{head[:12]}`.")
        else:
            refs = references(workdir)
            if outside(refs, workdir):
                diff = subprocess.run(["git", "-C", str(workdir), "diff", "--no-ext-diff", "--no-textconv",
                                       f"{start}...{head}"], check=True, capture_output=True).stdout
                clones, unresolved = fetch_cited(diff.decode("utf-8", errors="replace"), refs)
            else:
                print(f"codex_review: {refs} holds files of the reviewed tree; its clones are not used",
                      file=sys.stderr)
                clones, unresolved = [], []
            if unresolved:
                print(f"codex_review: cited revisions not fetched: {', '.join(unresolved)}", file=sys.stderr)
            prompt = sources_note(refs, clones, unresolved) + brief
            with tempfile.TemporaryDirectory() as scratch:
                last = Path(scratch, "last-message.md")
                run = subprocess.run(command(effort, workdir, last, args.codex), input=prompt, capture_output=True,
                                     text=True)
                if run.returncode != 0:
                    raise ReviewError(f"codex exited with {run.returncode}: {run.stderr.strip()[-400:]}")
                thread = thread_of(run.stdout)
                message = last.read_text(encoding="utf-8").strip() if last.exists() else ""
            if not message:
                raise ReviewError("the run ended without a final message")
            unchanged(workdir, head)
            turns, cli = session_settings(session_file(thread, os.environ.get("CODEX_HOME") or Path.home() / ".codex"))
            check_session(turns, effort)
            model = MODEL
            fields = {"model": model, "effort": effort, "level": args.level, "head": head, "from": start,
                      "scope": scope, "cli": cli, "sandbox": "read-only", "network": "off"}
            header = (f"{ATTRIBUTION}`{model}` at effort `{effort}` (floor `{need}` for level "
                      f"{args.level}), read-only with no network but web search, of `{start[:12]}...{head[:12]}`.")
        args.out.write_text(f"{stamp(fields)}\n{header}\n\n{scrub(message, workdir)}\n", encoding="utf-8")
    except (ReviewError, OSError, subprocess.CalledProcessError) as error:
        print(f"codex_review: no review: {error}", file=sys.stderr)
        return 1
    print(f"codex_review: {args.out} ({model}, effort {effort}, head {head[:12]})")
    return 0


if __name__ == "__main__":
    sys.exit(main())
