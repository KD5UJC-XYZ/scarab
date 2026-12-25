# SPDX-License-Identifier: Apache-2.0
"""`scripts/preflight` without Docker, and its `--doctor` mode (issue 560). Docker is replaced through
SCARAB_PREFLIGHT_DOCKER by a missing command or a stub, so the tests never need or touch a real daemon.

Run from the repository root:  python3 -m unittest discover -s scripts/tests -v
"""
import json
import os
import pathlib
import subprocess
import sys
import tempfile
import unittest

sys.path.insert(0, str(pathlib.Path(__file__).resolve().parents[1]))

import preflight_doctor as doctor  # noqa: E402
from devnet.util import dependency_cache  # noqa: E402

ROOT = pathlib.Path(__file__).resolve().parents[2]
PREFLIGHT = ROOT / "scripts" / "preflight"
INCOMPLETE = "INCOMPLETE: Docker unavailable, gates not run\n"
JAVA_PROPERTIES = ("Property settings:\n    java.runtime.version = 25.0.4.1+1-LTS\n"
                   "    java.vendor = Eclipse Adoptium\n    java.version = 25.0.4.1\n")


def preflight(*arguments, docker):
    env = dict(os.environ, SCARAB_PREFLIGHT_DOCKER=docker, PYTHONDONTWRITEBYTECODE="1")
    return subprocess.run(["bash", str(PREFLIGHT), *arguments], capture_output=True, text=True, env=env,
                          timeout=120, check=False)


def tree_state():
    return subprocess.run(["git", "-C", str(ROOT), "status", "--porcelain", "--ignored"], capture_output=True,
                          text=True, check=True).stdout


class StubDocker:
    """A `docker` whose `info` exits with `info_status`; every call is appended to a log file."""

    def __init__(self, directory, info_status):
        self.path = pathlib.Path(directory) / "docker"
        self.log = pathlib.Path(directory) / "calls"
        self.path.write_text(f'#!/bin/sh\necho "$*" >> "{self.log}"\n'
                             f'[ "$1" = info ] && {{ echo "Cannot connect to the Docker daemon" >&2; exit {info_status}; }}\n'
                             'exit 1\n')
        self.path.chmod(0o755)

    def calls(self):
        return self.log.read_text().splitlines() if self.log.exists() else []


class IncompleteTest(unittest.TestCase):
    def assert_incomplete(self, result):
        self.assertEqual(result.returncode, 3, f"distinct exit status expected, got {result.returncode}")
        self.assertEqual(result.stdout, INCOMPLETE, "exactly one INCOMPLETE line")
        self.assertEqual(result.stderr, "")
        for green in ("ok", "passed", "FAILED", "=="):
            self.assertNotIn(green, result.stdout)

    def test_no_docker_command_stops_at_once(self):
        with tempfile.TemporaryDirectory() as tmp:
            self.assert_incomplete(preflight(docker=str(pathlib.Path(tmp) / "absent")))

    def test_an_unreachable_daemon_stops_at_once_and_runs_no_step(self):
        with tempfile.TemporaryDirectory() as tmp:
            stub = StubDocker(tmp, info_status=1)
            self.assert_incomplete(preflight("--check", docker=str(stub.path)))
            self.assertEqual(stub.calls(), ["info"], "only the capability probe may reach Docker")


class WorkflowLintTest(unittest.TestCase):
    MIRROR = "mirror.gcr.io/"

    def lint(self, tmp, pull_status=0, cached=False):
        """Preflight in a private linked worktree with a `docker` whose `pull` exits `pull_status` and whose `image
        inspect` finds the image only when `cached`: the repository, the worktree, the result and every Docker call
        that names actionlint."""
        root = pathlib.Path(tmp) / "repo"
        root.mkdir(mode=0o700)
        subprocess.run(["git", "init", "-q", str(root)], check=True)
        subprocess.run(["git", "-C", str(root), "-c", "user.name=Test", "-c", "user.email=test@example.com",
                        "commit", "--allow-empty", "-qm", "initial"], check=True)
        work = pathlib.Path(tmp) / "work"
        subprocess.run(["git", "-C", str(root), "worktree", "add", "-qb", "test", str(work)], check=True)
        (work / "scripts").mkdir()
        (work / "scripts/preflight").write_text(PREFLIGHT.read_text())
        binaries = pathlib.Path(tmp) / "bin"
        binaries.mkdir()
        log = pathlib.Path(tmp) / "calls.jsonl"
        docker = binaries / "docker"
        docker.write_text(f"#!{sys.executable}\nimport json, sys\nwith open({str(log)!r}, 'a') as f: "
                          "f.write(json.dumps(sys.argv[1:])+'\\n')\n"
                          f"sys.exit({pull_status} if sys.argv[1:2] == ['pull'] "
                          f"else {0 if cached else 1} if sys.argv[1:2] == ['image'] else 0)\n")
        docker.chmod(0o755)
        for name, code in (("python3", 0), ("gh", 1)):
            path = binaries / name
            path.write_text(f"#!/bin/sh\nexit {code}\n")
            path.chmod(0o755)
        env = dict(os.environ, PATH=str(binaries)+os.pathsep+os.environ["PATH"],
                   SCARAB_PREFLIGHT_DOCKER=str(docker))
        result = subprocess.run(["bash", str(work / "scripts/preflight")], env=env,
                                text=True, capture_output=True, timeout=30)
        calls = [json.loads(line) for line in log.read_text().splitlines()]
        return root, work, result, [args for args in calls if any("rhysd/actionlint" in arg for arg in args)]

    def image(self, args):
        return next(arg for arg in args if "rhysd/actionlint" in arg)

    def test_private_linked_worktree_uses_owner_and_shared_metadata(self):
        with tempfile.TemporaryDirectory() as tmp:
            root, work, result, calls = self.lint(tmp)
            self.assertEqual(result.returncode, 0, result.stdout+result.stderr)
            lint = next(args for args in calls if args[0] == "run")
            self.assertEqual(lint[lint.index("--user")+1], f"{os.getuid()}:{os.getgid()}")
            self.assertIn(f"{root / '.git'}:{root / '.git'}:ro", lint)
            self.assertIn(f"{work}:/repo:ro", lint)

    def test_the_mirror_serves_the_image_when_its_pull_succeeds(self):
        with tempfile.TemporaryDirectory() as tmp:
            _, _, result, calls = self.lint(tmp)
            self.assertEqual(result.returncode, 0, result.stdout+result.stderr)
            self.assertEqual([args[0] for args in calls], ["image", "pull", "run"],
                             "a look for a local copy, one pull of the mirror, then one run")
            self.assertTrue(self.image(calls[1]).startswith(self.MIRROR), calls[1])
            self.assertEqual(calls[0], ["image", "inspect", self.image(calls[1])], "the look is for the mirror's copy")
            self.assertEqual(self.image(calls[2]), self.image(calls[1]), "the run uses the image the mirror served")
            self.assertIn("@sha256:", self.image(calls[2]), "the image stays pinned by digest")

    def test_docker_hub_serves_the_same_digest_when_the_mirror_pull_fails(self):
        with tempfile.TemporaryDirectory() as tmp:
            _, _, result, calls = self.lint(tmp, pull_status=1)
            self.assertEqual(result.returncode, 0, result.stdout+result.stderr)
            self.assertEqual([args[0] for args in calls], ["image", "pull", "run"],
                             "a failed pull falls back once, to a run")
            self.assertEqual(self.image(calls[2]), self.image(calls[1]).removeprefix(self.MIRROR),
                             "the run names Docker Hub's reference at the mirror's digest")
            self.assertTrue(self.image(calls[2]).startswith("rhysd/actionlint:"),
                            f"Docker Hub's own reference, no other registry: {calls[2]}")

    def test_a_local_copy_of_the_mirror_image_is_used_without_a_pull(self):
        with tempfile.TemporaryDirectory() as tmp:
            _, _, result, calls = self.lint(tmp, pull_status=1, cached=True)
            self.assertEqual(result.returncode, 0, result.stdout+result.stderr)
            self.assertEqual([args[0] for args in calls], ["image", "run"], "no pull when the image is here")
            self.assertTrue(self.image(calls[1]).startswith(self.MIRROR), calls[1])
            self.assertEqual(calls[0], ["image", "inspect", self.image(calls[1])],
                             "the copy found is the mirror's, the one the run names")


class ArgumentsTest(unittest.TestCase):
    def test_help_prints_the_description_and_runs_no_step(self):
        before = tree_state()
        with tempfile.TemporaryDirectory() as tmp:
            for flag in ("--help", "-h"):
                result = preflight(flag, docker=str(pathlib.Path(tmp) / "absent"))
                self.assertEqual(result.returncode, 0, result.stderr)
                self.assertTrue(result.stdout.startswith("The repository-wide checks CI runs"), result.stdout)
                self.assertIn("`--check` also runs", result.stdout)
                self.assertNotIn("INCOMPLETE:", result.stdout, "no gate is attempted")
        self.assertEqual(tree_state(), before, "--help must not write into the repository")

    def test_help_works_when_the_script_is_named_from_another_directory(self):
        env = dict(os.environ, SCARAB_PREFLIGHT_DOCKER="absent-docker", PYTHONDONTWRITEBYTECODE="1")
        for cwd, path in ((ROOT / "scripts", "./preflight"), (ROOT / "docs", "../scripts/preflight")):
            result = subprocess.run(["bash", path, "--help"], cwd=cwd, capture_output=True, text=True, env=env,
                                    timeout=120, check=False)
            self.assertEqual(result.returncode, 0, result.stderr)
            self.assertEqual(result.stderr, "", path)
            self.assertTrue(result.stdout.startswith("The repository-wide checks CI runs"), path)

    def test_an_unknown_argument_is_refused_before_any_step(self):
        with tempfile.TemporaryDirectory() as tmp:
            for arguments in (("--chek",), ("--check", "--doctor"), ("check",)):
                result = preflight(*arguments, docker=str(pathlib.Path(tmp) / "absent"))
                self.assertEqual(result.returncode, 2, arguments)
                self.assertIn("preflight: unknown arguments", result.stderr)
                self.assertEqual(result.stdout, "", "nothing runs")


class DoctorTest(unittest.TestCase):
    def test_doctor_without_docker_exits_zero_and_writes_nothing(self):
        before = tree_state()
        with tempfile.TemporaryDirectory() as tmp:
            result = preflight("--doctor", docker=str(pathlib.Path(tmp) / "absent"))
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertIn("docker: not found or not answering", result.stdout)
        self.assertIn("not checked (Docker unavailable)", result.stdout)
        self.assertNotIn("dependency repository", result.stdout)
        self.assertIn("cache:", result.stdout)
        # a gate result starts its line; the cache's warning may quote the one preflight would print
        self.assertNotRegex(result.stdout, r"(?m)^\s*INCOMPLETE:")
        self.assertEqual(tree_state(), before, "--doctor must not write into the repository")

    def test_doctor_asks_the_jdk_image_never_a_host_java(self):
        calls = []

        def runner(command, timeout=120):
            calls.append(command)
            if command[1] == "info":
                return subprocess.CompletedProcess(command, 0, "29.0.0\n", "")
            return subprocess.CompletedProcess(command, 0, "", JAVA_PROPERTIES)

        lines = doctor.report(ROOT, "stub-docker", {}, runner)
        self.assertTrue(all(c[0] == "stub-docker" for c in calls), f"every command goes through Docker: {calls}")
        self.assertIn(doctor.JDK_IMAGE, calls[1])
        jdk = next(line for line in lines if line.topic == "jdk")
        self.assertTrue(jdk.good, jdk.text)

    def test_a_different_jdk_in_the_image_is_a_warning(self):
        pin = doctor.jdk_pin((ROOT / doctor.DOCKERFILE).read_text())
        for properties, shown in ((JAVA_PROPERTIES.replace("25.0.4.1+1-LTS", "21.0.1+12"), "21.0.1+12"),
                                  (JAVA_PROPERTIES.replace("25.0.4.1+1-LTS", "25.0.4.1+10-LTS"), "25.0.4.1+10-LTS"),
                                  (JAVA_PROPERTIES.replace("Eclipse Adoptium", "Oracle Corporation"), "Oracle")):
            with self.subTest(shown=shown):
                line = doctor.jdk_line(pin, True, subprocess.CompletedProcess([], 0, "", properties))
                self.assertFalse(line.good, line.text)
                self.assertIn(shown, line.text)
        missing = doctor.jdk_line(pin, True, subprocess.CompletedProcess([], 125, "", "No such image"))
        self.assertFalse(missing.good)
        self.assertIn("not available", missing.text)

    def test_the_pin_is_the_temurin_release_the_dockerfile_names(self):
        pin = doctor.jdk_pin((ROOT / doctor.DOCKERFILE).read_text())
        self.assertIsNotNone(pin, "docker/jdk.Dockerfile names the eclipse-temurin tag of its pinned digest")
        self.assertEqual(pin.vendor, "Eclipse Adoptium")
        self.assertRegex(pin.release, r"^\d+(\.\d+)*\+\d+$")
        self.assertEqual(doctor.jdk_pin("# tag eclipse-temurin:25.0.4.1_1-jdk-resolute, index\nFROM x\n"),
                         doctor.JdkPin("Eclipse Adoptium", "25.0.4.1+1"))
        self.assertTrue(doctor.JdkPin("Eclipse Adoptium", "25.0.4.1+1").matches("Eclipse Adoptium", "25.0.4.1+1-LTS"))
        unread = doctor.jdk_line(doctor.jdk_pin("FROM eclipse-temurin@sha256:00\n"), True, None)
        self.assertFalse(unread.good)
        self.assertIn("names no eclipse-temurin tag", unread.text)


class DoctorCacheTest(unittest.TestCase):
    def setUp(self):
        scratch = tempfile.TemporaryDirectory()
        self.addCleanup(scratch.cleanup)
        self.cache = pathlib.Path(scratch.name) / ".cache"
        (self.cache / "scarab").mkdir(parents=True)

    def given(self):
        return dependency_cache(ROOT, {"SCARAB_CACHE_DIR": str(self.cache)})

    def test_a_populated_writable_cache_is_ok(self):
        (self.cache / "scarab" / "sbt-launch.jar").write_bytes(b"jar")
        self.assertIs(doctor.cache_line(self.given()).good, True)

    def test_a_tree_of_empty_directories_is_empty_as_the_resolver_reads_it(self):
        line = doctor.cache_line(self.given())
        self.assertIs(line.good, False)
        self.assertIn("empty or absent", line.text)

    def test_an_empty_an_unwritable_and_a_refused_cache_are_warnings_that_name_the_fix(self):
        def denied(path, mode):
            return False

        shared = self.cache.parent / "main"
        for name, line in (
                ("empty", doctor.cache_line(doctor.DependencyCache(self.cache, False, False))),
                ("unwritable", doctor.cache_line(doctor.DependencyCache(self.cache, False, True), denied)),
                ("unwritable, by the variable",
                 doctor.cache_line(doctor.DependencyCache(self.cache, True, True), denied)),
                ("a worktree with none", doctor.cache_line(doctor.DependencyCache(self.cache, False, False, shared)))):
            with self.subTest(name):
                self.assertIs(line.good, False)
                self.assertIn("SCARAB_CACHE_DIR", line.text)
                self.assertIn(str(self.cache), line.text)

    @unittest.skipIf(os.geteuid() == 0, "root may look into any directory")
    def test_a_cache_this_user_may_not_look_into_keeps_the_report(self):
        for closed in (self.cache, self.cache.parent):  # the cache itself, then a directory above it
            with self.subTest(closed=closed.name):
                closed.chmod(0)
                self.addCleanup(closed.chmod, 0o755)
                try:
                    lines = doctor.report(ROOT, "stub-docker", {"SCARAB_CACHE_DIR": str(self.cache)},
                                          lambda command, timeout=120: None)
                finally:
                    closed.chmod(0o755)
                self.assertEqual([line.topic for line in lines], ["docker", "jdk", "cache"])
                self.assertIs(lines[-1].good, False)


class ScalusSnapshotForwardingTest(unittest.TestCase):
    def _setup_stub_worktree(self, tmp: str, snapshot_stub: str, docker_exit_rules: str = ""):
        root = pathlib.Path(tmp) / "repo"
        root.mkdir(mode=0o700)
        subprocess.run(["git", "init", "-q", str(root)], check=True)
        subprocess.run(["git", "-C", str(root), "-c", "user.name=Test", "-c", "user.email=test@example.com",
                        "commit", "--allow-empty", "-qm", "initial"], check=True)
        (root / "scripts").mkdir()
        (root / "scripts" / "preflight").write_text(PREFLIGHT.read_text())
        (root / "scripts" / "scalus_snapshot.py").write_text(snapshot_stub)
        (root / "project").mkdir()
        (root / "project" / "Dependencies.scala").write_text('  val scalus = "1.5.0"\n')
        binaries = pathlib.Path(tmp) / "bin"
        binaries.mkdir()
        log = pathlib.Path(tmp) / "calls.jsonl"
        docker = binaries / "docker"
        docker.write_text(
            f"#!{sys.executable}\nimport json, sys\n"
            f"with open({str(log)!r}, 'a') as f: f.write(json.dumps(sys.argv[1:])+'\\n')\n"
            f"{docker_exit_rules}\n"
        )
        docker.chmod(0o755)
        py_stub = binaries / "python3"
        py_stub.write_text(
            f"#!{sys.executable}\nimport os, subprocess, sys\n"
            "if len(sys.argv) >= 2 and sys.argv[1] == 'scripts/scalus_snapshot.py':\n"
            f"    raise SystemExit(subprocess.run([{sys.executable!r}, *sys.argv[1:]]).returncode)\n"
            "if len(sys.argv) >= 2 and sys.argv[1] == '-c':\n"
            f"    print({str(root / '.cache')!r})\n"
            "    raise SystemExit(0)\n"
            "raise SystemExit(0)\n"
        )
        py_stub.chmod(0o755)
        gh = binaries / "gh"
        gh.write_text("#!/bin/sh\nexit 1\n")
        gh.chmod(0o755)
        return root, binaries, docker, log

    def test_snapshot_opt_in_and_release_controls_are_forwarded_to_sbt_container(self):
        with tempfile.TemporaryDirectory() as tmp:
            root, binaries, docker, log = self._setup_stub_worktree(
                tmp,
                "print('snapshot available: org.scalus:scalus_3:1.5.0+339-86b3bfa6-SNAPSHOT (stub)')\n",
            )
            env = dict(
                os.environ,
                PATH=str(binaries) + os.pathsep + os.environ["PATH"],
                SCARAB_PREFLIGHT_DOCKER=str(docker),
                SCARAB_SCALUS_SNAPSHOT="1",
                GITHUB_REF="refs/heads/main",
            )
            env.pop("SCARAB_RELEASE_BUILD", None)
            result = subprocess.run(["bash", str(root / "scripts" / "preflight"), "--check"],
                                    env=env, text=True, capture_output=True, timeout=30)
            self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
            self.assertIn("scalus coordinate:", result.stdout)
            self.assertIn("1.5.0+339-86b3bfa6-SNAPSHOT", result.stdout)
            calls = [json.loads(line) for line in log.read_text().splitlines()]
            sbt_call = next(args for args in calls if "scarab-jdk:local" in args)
            self.assertIn("SCARAB_SCALUS_SNAPSHOT=1", sbt_call)
            self.assertIn("GITHUB_REF", sbt_call)

    def test_expired_snapshot_propagates_incomplete_before_launching_sbt(self):
        with tempfile.TemporaryDirectory() as tmp:
            root, binaries, docker, log = self._setup_stub_worktree(
                tmp,
                "import sys\nprint('INCOMPLETE: purged', file=sys.stderr)\nsys.exit(3)\n",
            )
            env = dict(
                os.environ,
                PATH=str(binaries) + os.pathsep + os.environ["PATH"],
                SCARAB_PREFLIGHT_DOCKER=str(docker),
                SCARAB_SCALUS_SNAPSHOT="1",
            )
            env.pop("SCARAB_RELEASE_BUILD", None)
            result = subprocess.run(["bash", str(root / "scripts" / "preflight"), "--check"],
                                    env=env, text=True, capture_output=True, timeout=30)
            self.assertEqual(result.returncode, 3, result.stdout + result.stderr)
            self.assertIn("INCOMPLETE: purged", result.stderr)
            self.assertIn("preflight INCOMPLETE: scalus snapshot availability", result.stdout)
            calls = [json.loads(line) for line in log.read_text().splitlines()]
            self.assertFalse(any("scarab-jdk:local" in args for args in calls),
                             "sbt container must not run when snapshot check returned INCOMPLETE")

    def test_container_incomplete_exit_3_is_preserved_as_exit_3(self):
        with tempfile.TemporaryDirectory() as tmp:
            root, binaries, docker, _log = self._setup_stub_worktree(
                tmp,
                "print('snapshot available: org.scalus:scalus_3:1.5.0+339-86b3bfa6-SNAPSHOT (stub)')\n",
                docker_exit_rules="if 'scarab-jdk:local' in sys.argv: raise SystemExit(3)",
            )
            env = dict(
                os.environ,
                PATH=str(binaries) + os.pathsep + os.environ["PATH"],
                SCARAB_PREFLIGHT_DOCKER=str(docker),
                SCARAB_SCALUS_SNAPSHOT="1",
            )
            env.pop("SCARAB_RELEASE_BUILD", None)
            result = subprocess.run(["bash", str(root / "scripts" / "preflight"), "--check"],
                                    env=env, text=True, capture_output=True, timeout=30)
            self.assertEqual(result.returncode, 3, result.stdout + result.stderr)
            self.assertIn("preflight INCOMPLETE: sbt check (JDK image)", result.stdout)

    def test_a_refused_dependency_cache_is_incomplete_and_starts_no_sbt(self):
        with tempfile.TemporaryDirectory() as tmp:
            root, binaries, docker, log = self._setup_stub_worktree(tmp, "raise SystemExit(0)\n")
            python = binaries / "python3"
            python.write_text("#!/bin/sh\n[ \"$1\" = -c ] && { echo 'no dependency cache' >&2; exit 1; }\nexit 0\n")
            env = dict(os.environ, PATH=str(binaries) + os.pathsep + os.environ["PATH"],
                       SCARAB_PREFLIGHT_DOCKER=str(docker), SCARAB_SCALUS_SNAPSHOT="0")
            result = subprocess.run(["bash", str(root / "scripts" / "preflight"), "--check"],
                                    env=env, text=True, capture_output=True, timeout=30)
            self.assertEqual(result.returncode, 3, result.stdout + result.stderr)
            self.assertIn("no dependency cache", result.stderr)
            self.assertIn("preflight INCOMPLETE: sbt check (JDK image)", result.stdout)
            calls = [json.loads(line) for line in log.read_text().splitlines()]
            self.assertFalse(any("scarab-jdk:local" in args for args in calls), "sbt must not run without a cache")

    def test_earlier_gate_failure_takes_precedence_over_incomplete_snapshot(self):
        with tempfile.TemporaryDirectory() as tmp:
            root, binaries, docker, _log = self._setup_stub_worktree(
                tmp,
                "import sys\nprint('INCOMPLETE: purged', file=sys.stderr)\nsys.exit(3)\n",
                docker_exit_rules="if any('gitleaks' in a for a in sys.argv): raise SystemExit(1)",
            )
            env = dict(
                os.environ,
                PATH=str(binaries) + os.pathsep + os.environ["PATH"],
                SCARAB_PREFLIGHT_DOCKER=str(docker),
                SCARAB_SCALUS_SNAPSHOT="1",
            )
            env.pop("SCARAB_RELEASE_BUILD", None)
            result = subprocess.run(["bash", str(root / "scripts" / "preflight"), "--check"],
                                    env=env, text=True, capture_output=True, timeout=30)
            self.assertEqual(result.returncode, 1, result.stdout + result.stderr)
            self.assertIn("preflight FAILED: secret scan (gitleaks, full history)", result.stdout)
            self.assertIn("preflight INCOMPLETE: scalus snapshot availability", result.stdout)


if __name__ == "__main__":
    unittest.main()
