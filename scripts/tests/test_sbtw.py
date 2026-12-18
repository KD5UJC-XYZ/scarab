# SPDX-License-Identifier: Apache-2.0
"""Where `scripts/sbtw` puts sbt's two sockets, the boot socket (`XDG_RUNTIME_DIR`) and the command server's
(`SBT_GLOBAL_SERVER_DIR`): each container gets a directory of its own, outside the shared cache, and the commands of
one container share theirs (#1094). Also that the build JVM it starts takes the JIT workaround of #1521."""
import hashlib
import os
from pathlib import Path
import re
import stat
import subprocess
import tempfile
import unittest


SBTW = Path(__file__).resolve().parents[1] / "sbtw"
JIT_OPTIONS = ["-XX:+UnlockDiagnosticVMOptions", "-XX:-ReduceAllocationMerges"]


class SbtwSocketTests(unittest.TestCase):
    """`sbtw` runs from a copy whose launcher pin names a stand-in jar, with a stand-in `java` that prints the two
    directories sbt would put its sockets under. A container is stood in for by its own temporary directory."""

    def setUp(self):
        # /tmp, not the caller's TMPDIR, which may itself be too long for a socket's path.
        self.scratch = tempfile.TemporaryDirectory(dir="/tmp")
        root = Path(self.scratch.name)
        self.cache = root / "shared-cache"
        version = re.search(r"^version=(\S+)$", SBTW.read_text(), re.M).group(1)
        jar = self.cache / "scarab" / f"sbt-launch-{version}.jar"
        jar.parent.mkdir(parents=True)
        jar.write_bytes(b"stand-in launcher")
        pin = hashlib.sha256(jar.read_bytes()).hexdigest()
        self.checkout = root / "work"
        (self.checkout / "scripts").mkdir(parents=True)
        script = self.checkout / "scripts" / "sbtw"
        script.write_text(re.sub(r"^sha=\S+$", f"sha={pin}", SBTW.read_text(), count=1, flags=re.M))
        script.chmod(0o755)
        bin_dir = root / "bin"
        bin_dir.mkdir()
        java = bin_dir / "java"
        java.write_text('#!/usr/bin/env bash\nprintf "%s\\n%s\\n" "$XDG_RUNTIME_DIR" "$SBT_GLOBAL_SERVER_DIR"\n')
        java.chmod(0o755)
        self.path = f"{bin_dir}:{os.environ['PATH']}"
        self.root = root

    def tearDown(self):
        self.scratch.cleanup()

    def temp(self, container: str) -> Path:
        temp = self.root / container
        temp.mkdir(parents=True, exist_ok=True)
        return temp

    def run_sbtw(self, temp: Path) -> subprocess.CompletedProcess:
        env = {k: v for k, v in os.environ.items()
               if k not in ("XDG_RUNTIME_DIR", "SBT_GLOBAL_SERVER_DIR", "SBT_GLOBAL_BASE",
                            "SCARAB_SCALUS_SNAPSHOT", "SCARAB_RELEASE_BUILD", "GITHUB_REF")}
        env.update(PATH=self.path, TMPDIR=str(temp), SCARAB_CACHE_DIR=str(self.cache))
        return subprocess.run(["bash", "scripts/sbtw", "compile"], cwd=self.checkout, env=env,
                              capture_output=True, text=True, timeout=60)

    def socket_dirs(self, container: str) -> tuple[Path, Path]:
        done = self.run_sbtw(self.temp(container))
        self.assertEqual(done.returncode, 0, done.stderr)
        boot, server = done.stdout.splitlines()
        return Path(boot), Path(server)

    def test_two_containers_on_one_cache_get_sockets_of_their_own(self):
        first, second = self.socket_dirs("a"), self.socket_dirs("b")
        self.assertNotEqual(first[0], second[0], "two containers sharing the cache got one boot-socket directory")
        self.assertNotEqual(first[1], second[1], "two containers sharing the cache got one server-socket directory")
        for directory in (*first, *second):
            self.assertFalse(directory.is_relative_to(self.cache),
                             f"the socket directory {directory} is inside the shared cache {self.cache}")

    def test_the_server_socket_lives_in_the_private_directory(self):
        boot, server = self.socket_dirs("a")
        self.assertTrue(server.is_relative_to(boot), f"the server's directory {server} is not under {boot}")

    def test_one_containers_commands_share_their_sockets(self):
        self.assertEqual(self.socket_dirs("a"), self.socket_dirs("a"),
                         "two commands in one container got different socket directories, so a client would not "
                         "reach its container's server")

    def test_the_directory_is_private_to_its_user_even_when_it_existed(self):
        boot, _ = self.socket_dirs("a")
        boot.chmod(0o755)
        again, _ = self.socket_dirs("a")
        mode = stat.S_IMODE(again.stat().st_mode)
        self.assertEqual(mode, 0o700, f"{again} has mode {oct(mode)}, not 0o700")

    def test_a_symbolic_link_in_its_place_is_refused(self):
        temp = self.temp("a")
        elsewhere = self.temp("elsewhere")
        (temp / f"scarab-sbt-{os.getuid()}").symlink_to(elsewhere, target_is_directory=True)
        done = self.run_sbtw(temp)
        self.assertNotEqual(done.returncode, 0, "sbtw ran sbt with its sockets behind a symbolic link")
        self.assertIn("symbolic link", done.stderr)
        self.assertEqual(done.stdout, "", "sbt was started although the directory was refused")

    def test_a_directory_too_long_for_a_socket_path_is_refused(self):
        done = self.run_sbtw(self.temp("t" * 60))
        self.assertNotEqual(done.returncode, 0, "sbtw ran sbt with socket paths over the 107-byte limit")
        self.assertIn("too long", done.stderr)
        self.assertEqual(done.stdout, "", "sbt was started although the directory was refused")


    def test_the_build_jvm_gets_the_jit_workaround(self):
        # The in-process test groups and `tools/runMain` run Scarab's code in the build JVM (#1521).
        (self.root / "bin" / "java").write_text('#!/usr/bin/env bash\nprintf "%s\\n" "$@"\n')
        done = self.run_sbtw(self.temp("a"))
        self.assertEqual(done.returncode, 0, done.stderr)
        arguments = done.stdout.splitlines()
        options = arguments[:arguments.index("-jar")]
        start = options.index(JIT_OPTIONS[0]) if JIT_OPTIONS[0] in options else -1
        self.assertEqual(options[start:start + len(JIT_OPTIONS)], JIT_OPTIONS,
                         f"the build JVM was started without the JIT workaround: {options}")

    def test_scalus_snapshot_opt_in_checks_remote_and_refuses_release_and_expiry(self):
        (self.root / "bin" / "java").write_text('#!/usr/bin/env bash\nprintf "%s\\n" "$@"\n')
        helper = self.checkout / "scripts" / "scalus_snapshot.py"
        helper.write_text(
            "import sys\n"
            "assert '--forbid-release' in sys.argv and '--check-remote' in sys.argv\n"
            "print('snapshot available: org.scalus:scalus_3:1.5.0+339-86b3bfa6-SNAPSHOT (stub)')\n"
        )
        env = {k: v for k, v in os.environ.items()
               if k not in ("XDG_RUNTIME_DIR", "SBT_GLOBAL_SERVER_DIR", "SBT_GLOBAL_BASE",
                            "SCARAB_RELEASE_BUILD", "GITHUB_REF")}
        env.update(PATH=self.path, TMPDIR=str(self.temp("a")), SCARAB_CACHE_DIR=str(self.cache),
                   SCARAB_SCALUS_SNAPSHOT="1")
        ok = subprocess.run(["bash", "scripts/sbtw", "compile"], cwd=self.checkout, env=env,
                            capture_output=True, text=True, timeout=60)
        self.assertEqual(ok.returncode, 0, ok.stderr)
        args = ok.stdout.splitlines()
        self.assertIn("-Dscarab.scalus.snapshot=true", args)
        self.assertIn("-Dsbt.repository.config=project/repositories.snapshots", args)

        # Remote expiry must propagate INCOMPLETE (exit 3) without launching java.
        helper.write_text("import sys\nprint('INCOMPLETE: purged', file=sys.stderr)\nsys.exit(3)\n")
        expired = subprocess.run(["bash", "scripts/sbtw", "compile"], cwd=self.checkout, env=env,
                                 capture_output=True, text=True, timeout=60)
        self.assertEqual(expired.returncode, 3, expired.stderr)
        self.assertIn("INCOMPLETE:", expired.stderr)
        self.assertEqual(expired.stdout, "", "sbt must not launch when snapshot metadata expired")

        # Real helper must refuse a frozen release build identity even without GitHub env vars.
        real_helper = SBTW.parent / "scalus_snapshot.py"
        helper.write_text(real_helper.read_text(encoding="utf-8"), encoding="utf-8")
        (self.checkout / ".scarab-build-identity.properties").write_text("schemaVersion=1\nmode=release\n")
        frozen = subprocess.run(["bash", "scripts/sbtw", "compile"], cwd=self.checkout, env=env,
                                capture_output=True, text=True, timeout=60)
        self.assertEqual(frozen.returncode, 1, frozen.stderr)
        self.assertIn("mode=release", frozen.stderr)
        self.assertEqual(frozen.stdout, "", "sbt must not launch on frozen release identity")
        (self.checkout / ".scarab-build-identity.properties").unlink()

        for extra in ({"SCARAB_RELEASE_BUILD": "1"}, {"GITHUB_REF": "refs/heads/release/alpha"},
                      {"GITHUB_REF": "refs/tags/v0.2.0"}):
            refused = subprocess.run(["bash", "scripts/sbtw", "compile"], cwd=self.checkout,
                                     env={**env, **extra}, capture_output=True, text=True, timeout=60)
            self.assertNotEqual(refused.returncode, 0, f"snapshot override was accepted under {extra}")
            self.assertIn("refused on release builds", refused.stderr)
            self.assertEqual(refused.stdout, "", f"sbt must not launch under {extra}")


if __name__ == "__main__":
    unittest.main()
