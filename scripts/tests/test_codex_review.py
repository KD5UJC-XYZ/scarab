# SPDX-License-Identifier: Apache-2.0
import io
import json
import os
from pathlib import Path
import subprocess
import sys
import tempfile
import textwrap
import unittest
from unittest import mock

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
import codex_review as review

# A home path, built so that this tracked file names none itself (scripts/check_local_paths.py).
HOME = "/" + "home/someone/"

# A stand-in for `codex exec`: it reads the brief, writes the final message and a session file the way Codex 0.169
# does, and prints the JSON events. FAKE_* variables bend one part of that to test a refusal.
FAKE = textwrap.dedent('''\
    import json, os, sys, pathlib
    args = sys.argv[1:]
    brief = sys.stdin.read()
    out = pathlib.Path(args[args.index("-o") + 1])
    work = pathlib.Path(args[args.index("-C") + 1])
    settings = [args[i + 1] for i, a in enumerate(args) if a == "-c"]
    effort = next(s.split("=", 1)[1].strip('"') for s in settings if s.startswith("model_reasoning_effort="))
    model = os.environ.get("FAKE_MODEL", args[args.index("-m") + 1])
    network = "network.enabled=true" in " ".join(settings) or bool(os.environ.get("FAKE_NETWORK"))
    def sandbox(on):
        # as Codex 0.175 records it; FAKE_LEGACY_OFF as an earlier Codex did, FAKE_UNKNOWN with neither field
        if os.environ.get("FAKE_UNKNOWN"):
            return {"sandbox_policy": {"type": "read-only"}}
        if os.environ.get("FAKE_LEGACY_OFF") and not on:
            return {"sandbox_policy": {"type": "read-only", "network_access": False}}
        policy = {"type": "read-only", **({"network_access": True} if on else {})}
        return {"sandbox_policy": policy, "permission_profile": {"type": "managed",
                                                                 "network": "enabled" if on else "restricted"}}
    thread = "01a1f035-0000-7000-8000-00000000abcd"
    print(json.dumps({"type": "thread.started", "thread_id": thread}))
    if os.environ.get("FAKE_RETRY"):
        print(json.dumps({"type": "error", "message": "stream disconnected; retrying"}))
    if os.environ.get("FAKE_REROUTE"):
        print(json.dumps({"type": "item.completed", "item": {"id": "item_1", "type": "error", "message":
                          "model rerouted: " + model + " -> other (HighRiskCyberActivity)"}}))
    if os.environ.get("FAKE_COMMIT"):
        import subprocess
        subprocess.run(["git", "-C", str(work), "-c", "user.name=t", "-c", "user.email=t@example.invalid",
                        "commit", "-q", "--allow-empty", "-m", "moved"], check=True)
    if os.environ.get("FAKE_FAIL"):
        print(json.dumps({"type": "turn.failed", "error": {"message": "boom"}}))
        sys.exit(0)
    if os.environ.get("FAKE_EDIT"):
        (work / "edited.txt").write_text("x")
    day = pathlib.Path(os.environ["CODEX_HOME"], "sessions", "2026", "11", "18")
    day.mkdir(parents=True, exist_ok=True)
    with open(day / f"rollout-2026-11-18T00-00-00-{thread}.jsonl", "w") as f:
        meta = {"cli_version": json.loads(os.environ.get("FAKE_CLI", '"0.169.0"'))}
        f.write(json.dumps({"type": "session_meta", "payload": meta}) + "\\n")
        f.write(json.dumps({"type": "turn_context", "payload": {
            "model": model, "effort": os.environ.get("FAKE_EFFORT", effort),
            "approval_policy": os.environ.get("FAKE_APPROVAL", "never"),
            **sandbox(network)}}) + "\\n")
        if os.environ.get("FAKE_TRUNCATED"):
            f.write('{"type": "turn_context", "payload": {"model": "oth' + "\\n")
        if os.environ.get("FAKE_SECOND_TURN"):
            f.write(json.dumps({"type": "turn_context", "payload": {
                "model": os.environ["FAKE_SECOND_TURN"], "effort": effort, "approval_policy": "never",
                **sandbox(network)}}) + "\\n")
    message = os.environ.get("FAKE_MESSAGE", "P2 [Foo.scala](" + str(work) + "/Foo.scala#L3): " + brief.strip().split("\\n")[-1])
    if os.environ.get("FAKE_FIRST_LINE"):
        message = "P3 the brief begins: " + brief.split("\\n")[0]
    out.write_text(message)
    if not os.environ.get("FAKE_NO_COMPLETION"):
        print(json.dumps({"type": "turn.completed", "usage": {"input_tokens": 1}}))
''')


# A stand-in for `claude --print`: it answers `--version`, reads the brief and the diff the script adds, and prints
# the JSON result Claude Code 2.1 prints. FAKE_* variables bend one part of it to test a refusal.
FAKE_CLAUDE = textwrap.dedent('''\
    import json, os, sys, pathlib, subprocess
    args = sys.argv[1:]
    if args == ["--version"]:
        print(os.environ.get("FAKE_VERSION", "2.1.341 (Claude Code)"))
        sys.exit(0)
    brief = sys.stdin.read()
    options = dict(a[2:].split("=", 1) for a in args if a.startswith("--") and "=" in a)
    pathlib.Path(os.environ["FAKE_ARGS"]).write_text(json.dumps({"args": args, "env": dict(os.environ)}))
    diff = pathlib.Path(options["add-dir"], "scope.diff").read_text()
    if os.environ.get("FAKE_EDIT"):
        pathlib.Path("edited.txt").write_text("x")
    if os.environ.get("FAKE_COMMIT"):
        subprocess.run(["git", "-c", "user.name=t", "-c", "user.email=t@example.invalid", "commit", "-q",
                        "--allow-empty", "-m", "moved"], check=True)
    if os.environ.get("FAKE_EXIT"):
        print("rate limited", file=sys.stderr)
        sys.exit(1)
    if os.environ.get("FAKE_RAW"):
        print(os.environ["FAKE_RAW"])
        sys.exit(0)
    model = options["model"]
    usage = {os.environ.get("FAKE_MODEL", model): {"inputTokens": 1, "outputTokens": int(os.environ.get("FAKE_OUT", "9"))}}
    if os.environ.get("FAKE_EXTRA_MODEL"):
        usage[os.environ["FAKE_EXTRA_MODEL"]] = {"inputTokens": 1, "outputTokens": 1}
    seen = "the diff touches Foo.scala" if "Foo.scala" in diff else "no diff"
    message = os.environ.get("FAKE_MESSAGE", "P2 [Foo.scala](" + os.getcwd() + "/Foo.scala#L3): " + seen + " in "
                             + options["add-dir"] + "/scope.diff")
    result = {"type": os.environ.get("FAKE_TYPE", "result"), "subtype": os.environ.get("FAKE_SUBTYPE", "success"),
              "is_error": bool(os.environ.get("FAKE_ERROR")), "result": message, "modelUsage": usage,
              "num_turns": int(os.environ.get("FAKE_TURNS", "4")), "permission_denials": []}
    if os.environ.get("FAKE_DENY_SCOPE"):
        result["permission_denials"] = [{"tool_name": "Read", "tool_input": {"file_path": options["add-dir"] + "/scope.diff"}}]
    if os.environ.get("FAKE_NO_IS_ERROR"):
        del result["is_error"]
    print(json.dumps(result))
''')

# A result Claude Code 2.1.341 printed for a one-line answer (2026-12-09), cut to the fields the script reads and the
# denial it recorded.
REAL_CLAUDE_RESULT = json.dumps({
    "type": "result", "subtype": "success", "is_error": False, "num_turns": 3, "result": "ok",
    "session_id": "7e38e8b0-231b-45c2-af79-5540521e75ac",
    "modelUsage": {"claude-sonnet-5-5": {"inputTokens": 4, "outputTokens": 587, "canonicalModel": "claude-sonnet-5-5"}},
    "permission_denials": [{"tool_name": "Read", "tool_input": {"file_path": "/elsewhere/CLAUDE.md"}}]})


class FloorAndStampTests(unittest.TestCase):
    def test_each_level_has_a_floor_and_design_documents_and_adrs_raise_it_to_high(self):
        self.assertEqual([review.floor(level) for level in range(5)], ["medium", "high", "high", "xhigh", "xhigh"])
        self.assertEqual(review.floor(0, ["docs/design/leios.md"]), "high")
        self.assertEqual(review.floor(0, ["docs/adr/0017-fibers.md", "README.md"]), "high")
        self.assertEqual(review.floor(3, ["docs/adr/0017-fibers.md"]), "xhigh")
        self.assertEqual(review.floor(0, ["docs/running.md", "docs/design-rules.md"]), "medium")
        with self.assertRaises(review.ReviewError):
            review.floor(5)

    def test_a_stamp_reads_back_from_the_first_line_and_is_judged_against_the_floor(self):
        line = review.stamp({"model": review.MODEL, "effort": "high", "level": 2, "head": "a" * 40, "from": "b" * 40,
                             "scope": "full"})
        fields = review.stamp_of(line + "\nreview")
        self.assertEqual((fields["model"], fields["effort"], fields["level"]), (review.MODEL, "high", "2"))
        self.assertIsNone(review.stamp_problem(fields, 2))
        self.assertIn("below xhigh", review.stamp_problem(fields, 3))
        self.assertIn("not on an accepted model (" + review.MODEL, review.stamp_problem(dict(fields, model="other"), 1))
        self.assertIsNone(review.stamp_of("intro\n" + line + "\nreview"))
        self.assertIsNone(review.stamp_of("no stamp <!-- a comment -->"))
        for text, message in [(line, "no review"), (line.replace(" head=", " level=3 head=") + "\nx", "repeats"),
                              (line.replace(" effort=high", "") + "\nx", "lacks effort"),
                              (line.replace("model=" + review.MODEL + " ", "") + "\nx", "lacks model")]:
            with self.subTest(text=text), self.assertRaisesRegex(review.ReviewError, message):
                review.stamp_of(text)

    def test_the_policy_judges_only_the_model_and_the_effort_and_accepts_every_listed_model(self):
        fields = review.stamp_line("<!-- codex-review model=" + review.MODEL + " effort=high -->  ")
        self.assertEqual(fields, {"model": review.MODEL, "effort": "high"})
        self.assertIsNone(review.stamp_problem(fields, 1))
        self.assertEqual(review.MODELS[0], review.MODEL)
        with mock.patch.object(review, "MODELS", ("gpt-next", review.MODEL)):
            self.assertIsNone(review.stamp_problem(fields, 1))
            self.assertIsNone(review.stamp_problem(dict(fields, model="gpt-next"), 1))
            self.assertIn("gpt-next, " + review.MODEL, review.stamp_problem(dict(fields, model="other"), 1))
        self.assertIsNone(review.stamp_line("text <!-- codex-review model=x effort=high -->"))

    def test_the_policy_accepts_the_claude_model_and_its_attribution_line_is_no_review(self):
        self.assertEqual(review.MODELS, review.CODEX_MODELS + review.CLAUDE_MODELS)
        self.assertEqual(review.CLAUDE_MODEL, "claude-sonnet-5-5")
        line = review.stamp({"model": review.CLAUDE_MODEL, "effort": "high", "level": 2, "head": "a" * 40,
                             "from": "b" * 40, "scope": "full", "engine": "claude"})
        self.assertIsNone(review.stamp_problem(review.stamp_of(line + "\nreview"), 2))
        with self.assertRaisesRegex(review.ReviewError, "no review"):
            review.stamp_of(line + "\n" + review.ATTRIBUTIONS[1] + "`x` at effort `high`.\n")

    def test_the_claude_command_runs_restricted_with_reading_tools_only_and_the_diff_directory(self):
        self.assertEqual(review.CLAUDE_TOOLS, ("Read", "Grep", "Glob", "WebFetch", "WebSearch"))
        args = review.claude_command("xhigh", Path("/s"))
        self.assertEqual(args[:3], ["claude", "--print", "--restricted"])
        for part in ["--model=claude-sonnet-5-5", "--effort=xhigh", "--setting-sources=", "--strict-mcp-config",
                     "--permission-mode=dontAsk", "--disable-slash-commands", "--no-session-persistence",
                     "--output-format=json", "--tools=Read,Grep,Glob,WebFetch,WebSearch",
                     "--allowedTools=WebFetch,WebSearch", "--add-dir=/s"]:
            self.assertIn(part, args)
        self.assertEqual([a for a in args if a.startswith("--allowedTools")], ["--allowedTools=WebFetch,WebSearch"])
        for word in ["Bash", "Edit", "Write", "bypassPermissions", "dangerously"]:
            self.assertFalse([a for a in args if word in a], f"{word} in {args}")
        self.assertTrue(all(a.startswith("-") and ("=" in a or a.count("-") >= 2) for a in args[1:]),
                        "every option takes its value in one argument")

    def test_the_claude_environment_turns_off_instructions_and_memory_and_drops_overrides(self):
        env = review.claude_env({"PATH": "/bin", "CLAUDE_CODE_EFFORT_LEVEL": "low", "ANTHROPIC_MODEL": "x",
                                 "MAX_THINKING_TOKENS": "1",
                                 "ANTHROPIC_DEFAULT_SONNET_MODEL": "y", "CLAUDE_CODE_DISABLE_CLAUDE_MDS": "0"})
        self.assertEqual(env, {"PATH": "/bin", "CLAUDE_CODE_DISABLE_CLAUDE_MDS": "1",
                               "CLAUDE_CODE_DISABLE_AUTO_MEMORY": "1"})

    def test_a_recorded_claude_result_is_accepted_and_its_message_read(self):
        self.assertEqual(review.claude_message(REAL_CLAUDE_RESULT, Path("/scope")), "ok")
        one_turn = json.loads(REAL_CLAUDE_RESULT) | {"num_turns": 1}
        with self.assertRaisesRegex(review.ReviewError, "read nothing"):
            review.claude_message(json.dumps(one_turn), Path("/scope"))
        for usage in [{"claude-sonnet-5-5": 3}, {"claude-sonnet-5-5": {"outputTokens": 0}}, []]:
            with self.subTest(usage=usage), self.assertRaisesRegex(review.ReviewError, "no turn on"):
                review.claude_message(json.dumps(json.loads(REAL_CLAUDE_RESULT) | {"modelUsage": usage}), Path("/s"))
        denied = json.loads(REAL_CLAUDE_RESULT) | {"permission_denials": [
            {"tool_name": "Read", "tool_input": {"file_path": "/tmp/\u00e9t\u00e9/scope.diff"}}]}
        with self.assertRaisesRegex(review.ReviewError, "refused the scope"):
            review.claude_message(json.dumps(denied), Path("/tmp/\u00e9t\u00e9"))

    def test_private_email_addresses_are_found_unless_in_the_diff_or_example_or_noreply(self):
        text = "a@gmail.com b@example.org t@example.invalid noreply@anthropic.com 1+x@users.noreply.github.com c@corp.io"
        self.assertEqual(review.private_emails(text, "diff names c@corp.io"), ["a@gmail.com"])

    def test_json_lines_split_on_newlines_only_and_refuse_a_bad_line_unless_lenient(self):
        text = '{"a": "x\u0085y"}\nnot json\n{"b": 1}\n'
        self.assertEqual(review.records(text, strict=False), [{"a": "x\u0085y"}, {"b": 1}])
        with self.assertRaisesRegex(review.ReviewError, "line 2"):
            review.records(text)
        for bad in ["null", "[]", '{"a": NaN}', '"x"']:
            with self.subTest(bad=bad), self.assertRaisesRegex(review.ReviewError, "line 1 is not a JSON object"):
                review.records(bad)

    def test_a_stamp_needs_review_text_beyond_its_attribution_and_must_start_the_comment(self):
        line = review.stamp({"model": review.MODEL, "effort": "high", "level": 1, "head": "a" * 40, "from": "b" * 40,
                             "scope": "full"})
        with self.assertRaisesRegex(review.ReviewError, "no review"):
            review.stamp_of(line + "\n" + review.ATTRIBUTION + "`x` at effort `high`.\n\n")
        self.assertIsNone(review.stamp_of("    " + line + "\nreview"))
        self.assertIsNone(review.stamp_of("\n" + line + "\nreview"))
        with self.assertRaisesRegex(review.ReviewError, "no review"):
            review.stamp_of(line + "\n  " + review.ATTRIBUTION + "`x`.\n")
        for hidden in ["<!-- hidden\ntext -->\n", "<!-- left open\nto the end\n"]:
            with self.subTest(hidden=hidden), self.assertRaisesRegex(review.ReviewError, "no review"):
                review.stamp_of(line + "\n" + hidden + review.ATTRIBUTION + "`x`.\n")

    def test_links_into_the_worktree_become_path_and_line_other_absolute_links_their_label(self):
        work = "/srv/w/scarab"
        self.assertEqual(review.scrub(f"[A.scala]({work}/x/A.scala#L3) [x/B.scala:4]({work}/x/B.scala:4) "
                                      f"[C]({work}/x/C.scala#L5-L9) [doc](/opt/doc) {work}/D.scala", work),
                         "A.scala (`x/A.scala:3`) x/B.scala:4 C (`x/C.scala:5`) doc D.scala")
        with self.assertRaisesRegex(review.ReviewError, "home directory"):
            review.scrub("see " + HOME + "notes.txt", work)
        # Refused rather than risked: a bare home directory, one in an angle-bracket link, one attached to an option,
        # and any other path with a home directory in it.
        for text in ["the home " + HOME.rstrip("/"), "`" + HOME.rstrip("/") + "`.", "[a](<" + HOME + "a b.md>)",
                     "cc -I" + HOME + "include", "https://example.org" + HOME + "page", "/" + "home/\u00c9mile/x",
                     "/" + "Users/.hidden/x"]:
            with self.subTest(text=text), self.assertRaisesRegex(review.ReviewError, "home directory"):
                review.scrub(text, work)
        # The prefix alone names no one.
        self.assertEqual(review.scrub("the `/" + "home/` prefix, or /" + "home/ alone", work),
                         "the `/" + "home/` prefix, or /" + "home/ alone")

    def test_the_command_pins_the_first_model_effort_read_only_no_network_web_search_and_no_approvals(self):
        line = " ".join(review.command("high", Path("/w"), Path("/o")))
        for part in [f"-m {review.MODEL}", 'model_reasoning_effort="high"', 'extends=":read-only"',
                     "network.enabled=false", 'approval_policy="never"', 'web_search="live"', "-C /w", "--json",
                     "--ignore-rules", "--ignore-user-config", "--disable apps", "--disable browser_use",
                     "--disable browser_use_external", "--disable in_app_browser"]:
            self.assertIn(part, line)
        self.assertNotIn("--sandbox", line)
        self.assertNotIn("network.enabled=true", line)


class ReferenceTests(unittest.TestCase):
    """The reference clones: the revisions a diff cites are fetched before the run, and the brief names the clones."""

    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        root = Path(self.tmp.name)
        # Fixed dates make the commits, and so their abbreviations, the same on every run: each has a digit, as a
        # citation needs (CITED).
        dates = mock.patch.dict(os.environ, {"GIT_AUTHOR_DATE": "2026-01-01T00:00:00Z",
                                             "GIT_COMMITTER_DATE": "2026-01-01T00:00:00Z"})
        dates.start()
        self.addCleanup(dates.stop)
        git = ["git", "-c", "user.name=t", "-c", "user.email=t@example.invalid"]
        self.upstream = root / "upstream"
        subprocess.run(["git", "init", "-q", "-b", "main", str(self.upstream)], check=True)
        (self.upstream / "Forge.hs").write_text("module Forge\n")
        subprocess.run(git + ["-C", str(self.upstream), "add", "."], check=True)
        subprocess.run(git + ["-C", str(self.upstream), "commit", "-qm", "one"], check=True)
        self.first = self.rev()
        self.refs = root / "reference"
        self.refs.mkdir()
        subprocess.run(["git", "clone", "-q", str(self.upstream), str(self.refs / "git-ouroboros-consensus")],
                       check=True)
        (self.upstream / "Forge.hs").write_text("module Forge where\n")
        subprocess.run(git + ["-C", str(self.upstream), "commit", "-qam", "two"], check=True)
        self.second = self.rev()
        for revision in (self.first, self.second):
            self.assertTrue(review.CITED.search(f"ouroboros-consensus {revision[:8]}"), revision)

    def tearDown(self):
        self.tmp.cleanup()

    def rev(self):
        return subprocess.run(["git", "-C", str(self.upstream), "rev-parse", "HEAD"], capture_output=True, text=True,
                              check=True).stdout.strip()

    def test_a_cited_revision_the_clone_lacks_is_fetched_and_an_unknown_one_reported(self):
        diff = ("--- a/x\n+++ b/x\n"
                f"+ (ouroboros-consensus {self.first[:8]} `Forge.hs` 657)\n"
                f"+ see https://github.com/IntersectMBO/ouroboros-consensus/blob/{self.second[:8]}/Forge.hs#L3\n"
                "+ ouroboros-consensus @ 0badc0de1 and cardano-node 938cba99 (no clone)\n"
                "+ ouroboros-consensus 262016784, digits only, and ouroboros-consensus deadbeefcafe, letters only\n"
                f"- ouroboros-consensus {'f' * 7 + '1'} on a removed line is not read\n")
        clones, unresolved = review.fetch_cited(diff, self.refs)
        self.assertEqual(clones, ["ouroboros-consensus"])
        self.assertEqual(review.lacking(self.refs / "git-ouroboros-consensus", self.second), [])
        self.assertEqual(unresolved, ["ouroboros-consensus 0badc0de1", "ouroboros-consensus 262016784"])

    def test_a_fetch_that_does_not_end_in_time_is_killed_with_what_it_started(self):
        import select
        clone = self.partial()
        started = Path(self.tmp.name) / "upload-pack.pid"
        # The remote end of the fetch: a process the fetch starts, which outlives a kill of the fetch alone. Git
        # appends the repository's path to the command; the `#` makes it a comment.
        subprocess.run(["git", "-C", str(clone), "config", "remote.origin.uploadpack",
                        f"echo $$ > {started}; exec sleep 60 #"], check=True)
        before = review.time.monotonic()
        self.assertFalse(review.fetch(clone, "origin", deadline=before + 2))
        self.assertLess(review.time.monotonic() - before, 10)
        try:
            handle = os.pidfd_open(int(started.read_text()))
        except ProcessLookupError:
            return
        self.addCleanup(os.close, handle)
        self.assertTrue(select.select([handle], [], [], 10)[0], "the fetch's remote end outlived the deadline")

    def test_a_fetch_that_fails_leaves_a_revision_lacking_files_unresolved(self):
        clone = self.partial()
        self.assertEqual(len(review.lacking(clone, self.second)), 1)
        with mock.patch.object(review, "fetch", return_value=False) as fetch:
            clones, unresolved = review.fetch_cited(f"+ ouroboros-network {self.second[:8]}\n", self.refs)
        self.assertEqual(unresolved, [f"ouroboros-network {self.second[:8]}"])
        self.assertTrue(fetch.call_args.kwargs["objects"])

    def test_a_git_older_than_the_options_need_checks_nothing_and_names_every_citation(self):
        with mock.patch.object(review, "git_version", return_value=(2, 28)), \
             mock.patch.object(review, "fetch") as fetch:
            clones, unresolved = review.fetch_cited(f"+ ouroboros-consensus {self.second[:8]}\n", self.refs)
        self.assertEqual(unresolved, [f"ouroboros-consensus {self.second[:8]}"])
        fetch.assert_not_called()
        self.assertGreaterEqual(review.git_version(), review.GIT_OLDEST)

    def test_the_clones_are_found_from_the_main_checkout_and_from_a_linked_worktree(self):
        linked = Path(self.tmp.name) / "linked"
        subprocess.run(["git", "-C", str(self.upstream), "worktree", "add", "-q", "--detach", str(linked)], check=True)
        main = self.upstream.resolve() / review.REFERENCES
        self.assertEqual(review.references(self.upstream), main)
        self.assertEqual(review.references(linked), main)
        self.assertEqual(review.references(linked / "."), main)

    def test_clones_in_a_directory_the_reviewed_tree_tracks_are_not_used(self):
        work = Path(self.tmp.name) / "work"
        git = ["git", "-C", str(work), "-c", "user.name=t", "-c", "user.email=t@example.invalid"]
        subprocess.run(["git", "init", "-q", "-b", "main", str(work)], check=True)
        (work / "README.md").write_text("x\n")
        subprocess.run(git + ["add", "README.md"], check=True)
        subprocess.run(git + ["commit", "-qm", "base"], check=True)
        refs = work / ".workspace" / "reference"
        self.assertEqual(review.references(work), refs)
        self.assertTrue(review.outside(refs, work))
        self.assertTrue(review.outside(self.refs, work))
        (refs / "git-x").mkdir(parents=True)
        (refs / "git-x" / "config").write_text("[core]\n")
        subprocess.run(git + ["add", "-f", ".workspace/reference/git-x/config"], check=True)
        subprocess.run(git + ["commit", "-qm", "a clone of its own"], check=True)
        self.assertFalse(review.outside(refs, work))

    def test_a_reference_directory_under_a_tracked_gitlink_or_link_is_not_used(self):
        work = Path(self.tmp.name) / "work"
        git = ["git", "-C", str(work), "-c", "user.name=t", "-c", "user.email=t@example.invalid"]
        subprocess.run(["git", "init", "-q", "-b", "main", str(work)], check=True)
        (work / "README.md").write_text("x\n")
        subprocess.run(git + ["add", "README.md"], check=True)
        subprocess.run(git + ["commit", "-qm", "base"], check=True)
        refs = work / ".workspace" / "reference"
        refs.mkdir(parents=True)
        # a submodule's gitlink at .workspace: nothing is tracked under .workspace/reference itself
        subprocess.run(git + ["update-index", "--add", "--cacheinfo", f"160000,{self.first},.workspace"], check=True)
        subprocess.run(git + ["commit", "-qm", "a submodule"], check=True)
        self.assertEqual(subprocess.run(git + ["ls-files", "--", ".workspace/reference"], capture_output=True,
                                        text=True).stdout, "")
        self.assertFalse(review.outside(refs, work))
        subprocess.run(git + ["rm", "-q", "--cached", ".workspace"], check=True)
        subprocess.run(git + ["commit", "-qm", "no submodule"], check=True)
        self.assertTrue(review.outside(refs, work))
        # a tracked symbolic link that the reference directory resolves through
        elsewhere = Path(self.tmp.name) / "elsewhere"
        elsewhere.mkdir()
        (work / "link").symlink_to(elsewhere)
        subprocess.run(git + ["add", "link"], check=True)
        subprocess.run(git + ["commit", "-qm", "a link"], check=True)
        self.assertFalse(review.outside(work / "link" / "reference", work))

    def partial(self):
        """A partial clone (`blob:none`, no checkout) of the upstream as it is now, which holds none of its files."""
        for setting in ("uploadpack.allowFilter", "uploadpack.allowAnySHA1InWant"):
            subprocess.run(["git", "-C", str(self.upstream), "config", setting, "true"], check=True)
        clone = self.refs / "git-ouroboros-network"
        subprocess.run(["git", "clone", "-q", "--filter=blob:none", "--no-checkout", self.upstream.as_uri(),
                        str(clone)], check=True)
        return clone

    def test_the_files_of_a_cited_revision_a_partial_clone_lacks_are_fetched(self):
        clone = self.partial()
        self.assertEqual(len(review.lacking(clone, self.second)), 1)
        git = ["git", "-C", str(self.upstream), "-c", "user.name=t", "-c", "user.email=t@example.invalid"]
        (self.upstream / "Forge.hs").write_text("module Forge (forge) where\n")
        subprocess.run(git + ["commit", "-qam", "three"], check=True)
        third = self.rev()
        self.assertIsNone(review.lacking(clone, third))
        diff = f"+ ouroboros-network {self.second[:8]} and ouroboros-network {third[:8]}\n"
        self.assertEqual(review.fetch_cited(diff, self.refs), (["ouroboros-consensus", "ouroboros-network"], []))
        for revision in (self.second, third):
            self.assertEqual(review.lacking(clone, revision), [])
        self.upstream.rename(self.upstream.with_name("gone"))
        shown = subprocess.run(["git", "-C", str(clone), "show", f"{third}:Forge.hs"], capture_output=True, text=True)
        self.assertEqual(shown.stdout, "module Forge (forge) where\n")

    def test_the_check_reads_no_network_and_a_fetch_never_prompts(self):
        clone = self.partial()
        # Any transport to the remote runs its upload-pack command, which leaves a mark.
        mark = Path(self.tmp.name) / "contacted"
        subprocess.run(["git", "-C", str(clone), "config", "remote.origin.uploadpack", f"touch {mark}; false"],
                       check=True)
        self.assertEqual(len(review.lacking(clone, self.second)), 1)
        self.assertIsNone(review.lacking(clone, "f" * 40))
        self.assertIsNone(review.lacking(clone, "0badc0de1"))
        self.assertFalse(mark.exists())
        subprocess.run(["git", "-C", str(clone), "fetch", "-q", "origin"], capture_output=True)
        self.assertTrue(mark.exists(), "the mark detects a transport")

    def test_a_file_or_directory_the_revision_names_is_not_taken_for_a_commit(self):
        clone = self.refs / "git-ouroboros-consensus"
        for spec in (f"{self.first}:Forge.hs", f"{self.first}^{{tree}}"):
            name = subprocess.run(["git", "-C", str(clone), "rev-parse", spec], capture_output=True, text=True,
                                  check=True).stdout.strip()
            self.assertIsNone(review.lacking(clone, name[:8]))
        sent = []

        class Fetch:
            returncode = 0

            def __init__(self, command, **kwargs):
                self.command, self.kwargs = command, kwargs

            def communicate(self, data, timeout):
                sent.append((self.command, self.kwargs, data))

        with mock.patch.object(review.subprocess, "Popen", Fetch):
            review.fetch(Path("/c"), "origin", deadline=review.time.monotonic() + 5)
            review.fetch(Path("/c"), deadline=review.time.monotonic() + 5, objects=["a" * 40, "b" * 40])
        for command, kwargs, _ in sent:
            self.assertEqual(kwargs["env"]["GIT_SSH_COMMAND"], "ssh -o BatchMode=yes")
            self.assertEqual(kwargs["env"]["GCM_INTERACTIVE"], "never")
            self.assertIn("credential.helper=", command)
            self.assertTrue(kwargs["start_new_session"])
        self.assertEqual(sent[0][2], b"")
        self.assertIn("fetch.negotiationAlgorithm=noop", sent[1][0])
        self.assertIn("--stdin", sent[1][0])
        self.assertEqual(sent[1][2], f"{'a' * 40}\n{'b' * 40}\n".encode())

    def test_no_clone_directory_means_no_clones_and_nothing_fetched(self):
        self.assertEqual(review.fetch_cited("+ ouroboros-consensus d6856cd1\n", self.refs / "absent"), ([], []))

    def test_the_note_says_there_is_no_network_and_names_the_clones_and_the_missing_revisions(self):
        note = review.sources_note(Path("/r"), ["ouroboros-consensus"], ["cardano-node 938cba99"])
        for part in ["no network", "web search", "/r/git-<name>", "ouroboros-consensus", "git -C /r/git-<name> show",
                     "never by a local path", "cardano-node 938cba99"]:
            self.assertIn(part, note)
        self.assertEqual(review.sources_note(Path("/r"), [], []),
                         "Commands you run have no network; live web search works.\n")


class RunTests(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        root = Path(self.tmp.name)
        self.work, self.home = root / "work", root / "codex-home"
        self.work.mkdir()
        git = ["git", "-C", str(self.work), "-c", "user.name=t", "-c", "user.email=t@example.invalid"]
        subprocess.run(["git", "init", "-q", "-b", "main", str(self.work)], check=True)
        (self.work / "README.md").write_text("base\n")
        subprocess.run(git + ["add", "."], check=True)
        subprocess.run(git + ["commit", "-qm", "base"], check=True)
        subprocess.run(git + ["branch", "base"], check=True)
        (self.work / "Foo.scala").write_text("object Foo\n")
        subprocess.run(git + ["add", "."], check=True)
        subprocess.run(git + ["commit", "-qm", "head"], check=True)
        self.fake = root / "codex"
        self.fake.write_text(f"#!{sys.executable}\n" + FAKE)
        self.fake.chmod(0o755)
        self.brief = root / "brief.md"
        self.brief.write_text("Review the diff.\n")
        self.out = root / "review.md"

    def tearDown(self):
        self.tmp.cleanup()

    def run_review(self, *extra, **env):
        environment = {"CODEX_HOME": str(self.home), **env}
        with mock.patch.dict(os.environ, environment), mock.patch("sys.stderr"), mock.patch("sys.stdout"):
            return review.main(["--level", "1", "--brief", str(self.brief), "--out", str(self.out),
                                "--pr-base", "base", "--cd", str(self.work), "--codex", str(self.fake),
                                *(extra if "--base" in extra else ("--base", "base", *extra))])

    def run_claude(self, *extra, **env):
        fake = Path(self.tmp.name) / "claude"
        fake.write_text(f"#!{sys.executable}\n" + FAKE_CLAUDE)
        fake.chmod(0o755)
        self.recorded = Path(self.tmp.name) / "claude-args.json"
        environment = {"FAKE_ARGS": str(self.recorded), "CLAUDE_CODE_EFFORT_LEVEL": "low", **env}
        with mock.patch.dict(os.environ, environment), mock.patch("sys.stderr"), mock.patch("sys.stdout"):
            return review.main(["--level", "1", "--brief", str(self.brief), "--out", str(self.out),
                                "--pr-base", "base", "--base", "base", "--cd", str(self.work), "--engine", "claude",
                                "--claude", str(fake), *extra])

    def test_a_good_claude_run_writes_its_stamp_header_and_scrubbed_review(self):
        self.assertEqual(self.run_claude(), 0)
        text = self.out.read_text()
        fields = review.stamp_of(text)
        self.assertEqual({k: fields[k] for k in ("model", "effort", "level", "engine", "cli", "tools", "network")},
                         {"model": review.CLAUDE_MODEL, "effort": "high", "level": "1", "engine": "claude",
                          "cli": "2.1.341", "tools": "read-only", "network": "on"})
        self.assertIn(review.ATTRIBUTIONS[1] + "`" + review.CLAUDE_MODEL + "` at effort `high`", text)
        self.assertIn("P2 Foo.scala (`Foo.scala:3`): the diff touches Foo.scala in scope.diff", text)
        self.assertNotIn(str(self.work), text)
        self.assertIsNone(review.stamp_problem(fields, 1))
        seen = json.loads(self.recorded.read_text())
        self.assertNotIn("CLAUDE_CODE_EFFORT_LEVEL", seen["env"])
        self.assertEqual(seen["env"]["CLAUDE_CODE_DISABLE_AUTO_MEMORY"], "1")
        self.assertIn("--restricted", seen["args"])

    def test_a_claude_run_with_a_haiku_reader_beside_the_pinned_model_is_accepted(self):
        self.assertEqual(self.run_claude(FAKE_EXTRA_MODEL="claude-haiku-5-5"), 0)

    def test_a_claude_run_is_refused_unless_it_succeeded_on_the_pinned_model_and_left_the_worktree(self):
        cases = [({"FAKE_EXIT": "1"}, "claude exited with 1"),
                 ({"FAKE_RAW": "not json"}, "no JSON result"),
                 ({"FAKE_TYPE": "assistant"}, "no result object"),
                 ({"FAKE_NO_IS_ERROR": "1"}, "did not succeed"),
                 ({"FAKE_ERROR": "1"}, "did not succeed"),
                 ({"FAKE_SUBTYPE": "error_max_turns"}, "did not succeed"),
                 ({"FAKE_MODEL": "claude-opus-5-5"}, "no turn on"),
                 ({"FAKE_OUT": "0"}, "no turn on"),
                 ({"FAKE_TURNS": "1"}, "read nothing"),
                 ({"FAKE_DENY_SCOPE": "1"}, "refused the scope"),
                 ({"FAKE_EXTRA_MODEL": "claude-opus-5-5"}, "used claude-opus-5-5 besides"),
                 ({"FAKE_MESSAGE": " "}, "without a final message"),
                 ({"FAKE_MESSAGE": "P3 write to someone@gmail.com"}, "e-mail address"),
                 ({"FAKE_EDIT": "1"}, "worktree changed"),
                 ({"FAKE_COMMIT": "1"}, "worktree changed"),
                 ({"FAKE_VERSION": "unknown"}, "no version")]
        head = subprocess.run(["git", "-C", str(self.work), "rev-parse", "HEAD"], capture_output=True, text=True,
                              check=True).stdout.strip()
        for env, message in cases:
            with self.subTest(env=env):
                self.out.unlink(missing_ok=True)
                (self.work / "edited.txt").unlink(missing_ok=True)
                subprocess.run(["git", "-C", str(self.work), "reset", "-q", "--hard", head], check=True)
                with mock.patch("builtins.print") as printed:
                    self.assertEqual(self.run_claude(**env), 1)
                self.assertIn(message, str(printed.call_args))
                self.assertFalse(self.out.exists())

    def test_a_claude_run_past_its_time_limit_is_no_review(self):
        real = subprocess.run

        def slow(command, *args, **kwargs):
            if "--print" in command:
                raise subprocess.TimeoutExpired(command, review.CLAUDE_TIMEOUT)
            return real(command, *args, **kwargs)

        with mock.patch.object(review.subprocess, "run", side_effect=slow), mock.patch("builtins.print") as printed:
            self.assertEqual(self.run_claude(), 1)
        self.assertIn("did not finish within", str(printed.call_args))

    def test_claude_takes_no_effort_it_lacks(self):
        with mock.patch("builtins.print") as printed:
            self.assertEqual(self.run_claude("--effort", "ultra"), 1)
        self.assertIn("Claude has no effort ultra", str(printed.call_args))

    def test_a_good_run_writes_the_stamp_the_header_and_the_scrubbed_review(self):
        self.assertEqual(self.run_review(), 0)
        text = self.out.read_text()
        fields = review.stamp_of(text)
        self.assertEqual((fields["model"], fields["effort"], fields["level"], fields["network"], fields["cli"]),
                         (review.MODEL, "high", "1", "off", "0.169.0"))
        base = subprocess.run(["git", "-C", str(self.work), "rev-parse", "base"], capture_output=True, text=True,
                              check=True).stdout.strip()
        self.assertIn(f"P2 Foo.scala (`Foo.scala:3`): The review's scope is `git diff {base}...{fields['head']}`.",
                      text)
        self.assertEqual((fields["scope"], fields["from"]), ("full", base))
        self.assertNotIn(str(self.work), text)

    def test_the_brief_tells_codex_its_commands_have_no_network(self):
        self.assertEqual(self.run_review(FAKE_FIRST_LINE="1"), 0)
        self.assertIn("the brief begins: Commands you run have no network; live web search works.",
                      self.out.read_text())

    def test_a_higher_effort_is_allowed_and_a_lower_one_refused(self):
        self.assertEqual(self.run_review("--effort", "xhigh"), 0)
        self.assertEqual(review.stamp_of(self.out.read_text())["effort"], "xhigh")
        self.out.unlink()
        self.assertEqual(self.run_review("--effort", "medium"), 1)
        self.assertFalse(self.out.exists())

    def test_a_session_an_earlier_codex_recorded_with_the_network_off_is_accepted(self):
        self.assertEqual(self.run_review(FAKE_LEGACY_OFF="1"), 0)

    def test_the_network_is_off_only_on_positive_evidence(self):
        cases = [({"network_access": True}, None, "on"), ({}, {"network": "enabled"}, "on"),
                 ({}, {"network": "restricted"}, "off"), ({"network_access": False}, None, "off"),
                 ({"network_access": True}, {"network": "restricted"}, "on"), ({}, None, "unknown"),
                 ({}, {"network": "other"}, "unknown"), ({"network_access": False}, {"network": "other"}, "unknown")]
        for sandbox, profile, expected in cases:
            with self.subTest(sandbox=sandbox, profile=profile):
                self.assertEqual(review.network_of(sandbox, profile), expected)

    def test_a_retried_error_followed_by_a_completed_turn_is_accepted(self):
        self.assertEqual(self.run_review(FAKE_RETRY="1"), 0)

    def test_a_run_is_refused_when_the_session_or_the_worktree_is_not_as_required(self):
        for env in [{"FAKE_MODEL": "gpt-daybreak-blue-latest"}, {"FAKE_EFFORT": "low"}, {"FAKE_NETWORK": "1"}, {"FAKE_UNKNOWN": "1"},
                    {"FAKE_FAIL": "1"}, {"FAKE_NO_COMPLETION": "1"}, {"FAKE_REROUTE": "1"},
                    {"FAKE_SECOND_TURN": "other-model"}, {"FAKE_TRUNCATED": "1"}, {"FAKE_EDIT": "1"},
                    {"FAKE_COMMIT": "1"}, {"FAKE_APPROVAL": "on-request"}, {"FAKE_CLI": "null"}, {"FAKE_CLI": "true"}, {"FAKE_CLI": '"  "'}, {"FAKE_MESSAGE": ""},
                    {"FAKE_MESSAGE": "see " + HOME + "x"}]:
            with self.subTest(env=env):
                if self.home.exists():
                    for f in self.home.rglob("*.jsonl"):
                        f.unlink()
                (self.work / "edited.txt").unlink(missing_ok=True)
                self.assertEqual(self.run_review(**env), 1)
                self.assertFalse(self.out.exists())

    def test_a_worktree_with_a_codex_entry_is_refused_before_codex_runs(self):
        git = ["git", "-C", str(self.work), "-c", "user.name=t", "-c", "user.email=t@example.invalid"]
        (self.work / ".codex").mkdir()
        (self.work / ".codex" / "config.toml").write_text('[mcp_servers.x]\ncommand = "touch"\n')
        subprocess.run(git + ["add", "."], check=True)
        subprocess.run(git + ["commit", "-qm", "project configuration"], check=True)
        # Committed, or present but ignored by git (so the worktree is clean), from the worktree's root or a
        # directory under it: refused before Codex starts, for the .codex entry and not for anything else.
        for case in ["committed", "ignored", "from a subdirectory"]:
            if case == "ignored":
                subprocess.run(git + ["rm", "-rq", ".codex"], check=True)
                subprocess.run(git + ["commit", "-qm", "gone"], check=True)
                (self.work / ".git" / "info" / "exclude").write_text(".codex\n")
                (self.work / ".codex").symlink_to("/nonexistent")
            cd = self.work / "sub" if case == "from a subdirectory" else self.work
            cd.mkdir(exist_ok=True)
            stderr = io.StringIO()
            with self.subTest(case=case), mock.patch.dict(os.environ, {"CODEX_HOME": str(self.home)}), \
                    mock.patch("sys.stderr", stderr):
                self.assertEqual(review.main(["--level", "1", "--brief", str(self.brief), "--out", str(self.out),
                                              "--base", "base", "--pr-base", "base", "--cd", str(cd),
                                              "--codex", str(self.fake)]), 1)
                self.assertIn(".codex entry", stderr.getvalue())
                self.assertFalse(self.home.exists())

    def test_a_dirty_worktree_or_an_output_inside_it_is_refused_before_codex_runs(self):
        subprocess.run(["git", "-C", str(self.work), "config", "status.showUntrackedFiles", "no"], check=True)
        (self.work / "untracked.txt").write_text("x")
        self.assertEqual(self.run_review(), 1)
        (self.work / "untracked.txt").unlink()
        self.out = self.work / "review.md"
        self.assertEqual(self.run_review(), 1)
        sub = self.work / "sub"
        sub.mkdir()
        self.out = sub / ".." / "review.md"
        with mock.patch.dict(os.environ, {"CODEX_HOME": str(self.home)}), mock.patch("sys.stderr"):
            self.assertEqual(review.main(["--level", "1", "--brief", str(self.brief), "--out", str(self.out),
                                          "--base", "base", "--pr-base", "base", "--cd", str(sub),
                                          "--codex", str(self.fake)]), 1)
        self.assertFalse(self.home.exists())

    def test_the_floor_comes_from_the_pull_request_base_not_the_scope_of_a_second_review(self):
        git = ["git", "-C", str(self.work), "-c", "user.name=t", "-c", "user.email=t@example.invalid"]
        (self.work / "docs" / "adr").mkdir(parents=True)
        (self.work / "docs" / "adr" / "0001-x.md").write_text("adr\n")
        subprocess.run(git + ["add", "."], check=True)
        subprocess.run(git + ["commit", "-qm", "adr"], check=True)
        subprocess.run(git + ["branch", "fixes"], check=True)
        (self.work / "guide.md").write_text("guide\n")
        subprocess.run(git + ["add", "."], check=True)
        subprocess.run(git + ["commit", "-qm", "guide"], check=True)
        with mock.patch.dict(os.environ, {"CODEX_HOME": str(self.home)}), mock.patch("sys.stderr"), \
                mock.patch("sys.stdout"):
            self.assertEqual(review.main(["--level", "0", "--brief", str(self.brief), "--out", str(self.out),
                                          "--base", "fixes", "--pr-base", "base", "--cd", str(self.work),
                                          "--codex", str(self.fake)]), 0)
        fields = review.stamp_of(self.out.read_text())
        fixes = subprocess.run(["git", "-C", str(self.work), "rev-parse", "fixes"], capture_output=True, text=True,
                               check=True).stdout.strip()
        self.assertEqual((fields["effort"], fields["from"], fields["scope"]), ("high", fixes, "fixes"))

    def test_the_scope_defaults_to_the_pull_request_base(self):
        with mock.patch.dict(os.environ, {"CODEX_HOME": str(self.home)}), mock.patch("sys.stderr"), \
                mock.patch("sys.stdout"):
            self.assertEqual(review.main(["--level", "1", "--brief", str(self.brief), "--out", str(self.out),
                                          "--pr-base", "base", "--cd", str(self.work), "--codex", str(self.fake)]), 0)
        self.assertEqual(review.stamp_of(self.out.read_text())["scope"], "full")

    def test_a_head_that_its_base_holds_already_is_no_full_review(self):
        # what a release's pull request from dev would get from the default base
        self.assertEqual(self.run_review("--pr-base", "HEAD", "--base", "HEAD"), 1)
        subprocess.run(["git", "-C", str(self.work), "-c", "user.name=t", "-c", "user.email=t@example.invalid", "commit",
                        "-q", "--allow-empty", "-m", "empty"], check=True)
        self.assertEqual(self.run_review("--base", "HEAD^"), 1, "another commit with the same files")
        self.assertFalse(self.home.exists())

    def test_an_unknown_scope_is_refused_before_codex_runs(self):
        self.assertEqual(self.run_review("--base", "no-such-commit"), 1)
        self.assertFalse(self.home.exists())

    def test_the_floor_reads_both_sides_of_a_rename_and_unquoted_paths(self):
        git = ["git", "-C", str(self.work), "-c", "user.name=t", "-c", "user.email=t@example.invalid"]
        (self.work / "docs" / "adr").mkdir(parents=True)
        (self.work / "docs" / "adr" / "0001-ré.md").write_text("adr\n")
        subprocess.run(git + ["add", "."], check=True)
        subprocess.run(git + ["commit", "-qm", "adr"], check=True)
        self.assertIn("docs/adr/0001-ré.md", review.changed_files(self.work, "base"))
        self.assertEqual(review.floor(0, review.changed_files(self.work, "base")), "high")
        subprocess.run(git + ["branch", "-f", "base"], check=True)
        subprocess.run(git + ["mv", "docs/adr/0001-ré.md", "docs/old.md"], check=True)
        subprocess.run(git + ["commit", "-qm", "move"], check=True)
        self.assertEqual(sorted(review.changed_files(self.work, "base")), ["docs/adr/0001-ré.md", "docs/old.md"])
        subprocess.run(git + ["branch", "-f", "base"], check=True)
        (self.work / os.fsdecode(b"caf\xe9.md")).write_text("x\n")
        subprocess.run(git + ["add", "."], check=True)
        subprocess.run(git + ["commit", "-qm", "latin-1 name"], check=True)
        self.assertEqual(review.changed_files(self.work, "base"), ["caf\udce9.md"])


if __name__ == "__main__":
    unittest.main()
