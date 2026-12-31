# SPDX-License-Identifier: Apache-2.0
"""`ops/monitoring/deploy.sh server` keeps the operator's own files on a redeploy (ops/monitoring/README.md, "The
operator's own files"): it never ships `.env`, `data/`, the receivers or `prometheus/scrape.d/`, creates that
directory empty, leaves privately named rules, tests and dashboards alone, and tells Prometheus of what it copied.

deploy.sh runs from a git checkout of `ops/monitoring`'s tracked files that also holds untracked operator files of its
own, against a directory standing in for the server: `ssh` runs the command here, and `docker`, `chown` and `curl` are stand-ins
(no container, no network). Run from the repository root:  python3 -m unittest discover -s scripts/tests -v
"""
import os
import pathlib
import re
import shutil
import subprocess
import tempfile
import unittest

ROOT = pathlib.Path(__file__).resolve().parents[2]
MONITORING = ROOT / "ops" / "monitoring"
SERVER = MONITORING / "server"

SSH = """#!/usr/bin/env bash
# drops ssh's options and the destination, and runs the remote command here
printf '%s\\n' "$*" >> "$STUB_SSH_LOG"
while [ $# -gt 0 ]; do case "$1" in -o|-i|-p|-l|-F) shift 2 ;; -*) shift ;; *) break ;; esac; done
shift
exec bash -c "$*"
"""
# `compose exec ... cat` answers with the prometheus.yml the running container reads; `compose exec` passes its stdin to
# the container, as the real one does, which would swallow the rest of a script that bash reads from stdin
DOCKER = """#!/usr/bin/env bash
printf '%s\\n' "$*" >> "$STUB_DOCKER_LOG"
case "$*" in "compose exec "*) cat > /dev/null ;; esac
case "$*" in "compose exec -T prometheus cat /etc/prometheus/prometheus.yml") cat "$STUB_CONTAINER_CONFIG" ;; esac
"""
CURL = "#!/usr/bin/env bash\nexit 22\n"
CHOWN = "#!/usr/bin/env bash\nexit 0\n"

# what the operator has on the server, which a redeploy must leave byte for byte
OPERATOR_FILES = {
    ".env": "BIND_ADDR=192.0.2.1\nGRAFANA_ADMIN_PASSWORD=operator\n",
    "alertmanager/alertmanager.yml": "route: {receiver: operator}\nreceivers: [{name: operator}]\n",
    "prometheus/scrape.d/private.yml": "scrape_configs:\n  - job_name: private\n    static_configs:\n"
                                       "      - targets: ['192.0.2.2:9100']\n",
    "prometheus/rules/private-parity.yml": "groups: []\n",
    "prometheus/tests/private-parity.test.yml": "rule_files: [../rules/private-parity.yml]\ntests: []\n",
    "grafana/dashboards/private-side-by-side.json": '{"uid": "private-side-by-side"}\n',
    "data/prometheus/wal-marker": "kept\n",
    # a log alert rule of the operator's, which Loki's ruler loads (README.md, "The operator's own files")
    "data/loki/rules/fake/private-logs.yml": "groups: []\n",
}
# what the checkout deploy.sh runs from holds beside the repository's files, none of which may reach the server
LOCAL_FILES = {
    "server/.env": "BIND_ADDR=127.0.0.1\n",
    "server/alertmanager/alertmanager.yml": "route: {receiver: local}\n",
    "server/prometheus/scrape.d/local.yml": "scrape_configs: [{job_name: local}]\n",
    "server/data/prometheus/local-marker": "local\n",
    # an untracked file of the checkout at the path of the operator's own rule on the server
    "server/prometheus/rules/private-parity.yml": "groups: [{name: local, rules: []}]\n",
    "server/grafana/dashboards/imported/local.json": "{}\n",
}


def tracked() -> list[str]:
    """ops/monitoring's tracked files, relative to it."""
    out = subprocess.run(["git", "-C", str(ROOT), "ls-files", "-z", "--", "ops/monitoring"], capture_output=True,
                         check=True).stdout
    return [p[len("ops/monitoring/"):] for p in out.decode().split("\0") if p]


# the repository's files deploy.sh reads besides ops/monitoring: the YAML reader of its upgrade check
READER = "scripts/check_ci_parity.py"


def checkout_of_tracked_files(top: pathlib.Path) -> pathlib.Path:
    """A git checkout holding ops/monitoring's tracked files and the reader, committed, as deploy.sh is run from;
    its ops/monitoring."""
    files = ["ops/monitoring/" + rel for rel in tracked()] + [READER]
    for rel in files:
        (top / rel).parent.mkdir(parents=True, exist_ok=True)
        shutil.copy2(ROOT / rel, top / rel)
    git = ["git", "-C", str(top), "-c", "user.name=test", "-c", "user.email=test@example.invalid"]
    subprocess.run(git + ["init", "-q"], check=True)
    subprocess.run(git + ["add", "--", *files], check=True)
    subprocess.run(git + ["commit", "-q", "-m", "tracked files"], check=True)
    return top / "ops" / "monitoring"


def write(root: pathlib.Path, files: dict[str, str]) -> None:
    for name, text in files.items():
        (root / name).parent.mkdir(parents=True, exist_ok=True)
        (root / name).write_text(text)


class DeployServerTest(unittest.TestCase):

    def setUp(self):
        self.scratch = tempfile.TemporaryDirectory(dir="/tmp")
        root = pathlib.Path(self.scratch.name)
        self.checkout = checkout_of_tracked_files(root / "checkout")
        write(self.checkout, LOCAL_FILES)
        self.remote = root / "server"
        bin_dir = root / "bin"
        bin_dir.mkdir()
        for name, text in (("ssh", SSH), ("docker", DOCKER), ("curl", CURL), ("chown", CHOWN)):
            (bin_dir / name).write_text(text)
            (bin_dir / name).chmod(0o755)
        self.docker_log = root / "docker.log"
        self.ssh_log = root / "ssh.log"
        self.container_config = root / "container-prometheus.yml"
        self.env = dict(os.environ, PATH=f"{bin_dir}:{os.environ['PATH']}", SSH_OPTS="-i key -o IdentitiesOnly=yes",
                        STUB_DOCKER_LOG=str(self.docker_log), STUB_CONTAINER_CONFIG=str(self.container_config),
                        STUB_SSH_LOG=str(self.ssh_log))

    def tearDown(self):
        self.scratch.cleanup()

    def run_deploy(self, container_config: str = "", **env: str) -> subprocess.CompletedProcess:
        self.container_config.write_text(container_config)
        self.docker_log.write_text("")
        return subprocess.run(["bash", str(self.checkout / "deploy.sh"), "server", "root@monitor-host",
                               str(self.remote), "192.0.2.1"],
                              env=dict(self.env, **env), capture_output=True, text=True, timeout=120)

    def deploy(self, container_config: str) -> list[str]:
        done = self.run_deploy(container_config)
        self.assertEqual(done.returncode, 0, done.stdout + done.stderr)
        return self.docker_log.read_text().splitlines()

    def test_a_redeploy_keeps_the_operators_files(self):
        write(self.remote, OPERATOR_FILES)
        self.deploy(container_config="")
        for name, text in OPERATOR_FILES.items():
            self.assertEqual((self.remote / name).read_text(), text, f"the redeploy changed the operator's {name}")
        self.assertEqual(sorted(p.name for p in (self.remote / "prometheus" / "scrape.d").iterdir()), ["private.yml"])
        self.assertFalse((self.remote / "data" / "prometheus" / "local-marker").exists())
        self.assertFalse((self.remote / "grafana" / "dashboards" / "imported" / "local.json").exists())
        # and the repository's own files did arrive: among them Loki's ruler settings and the ntfy templates, which a
        # deploy of a checkout without them would undo
        for name in ("prometheus/prometheus.yml", "loki/loki.yaml", "alertmanager/ntfy_webhook.py",
                     "alertmanager/ntfy/title.tpl", "alertmanager/ntfy/message.tpl"):
            self.assertEqual((self.remote / name).read_bytes(), (SERVER / name).read_bytes(), f"{name} was not shipped")

    def test_a_first_deploy_creates_the_scrape_directory_empty(self):
        self.deploy(container_config="")
        scrape_d = self.remote / "prometheus" / "scrape.d"
        self.assertTrue(scrape_d.is_dir(), "deploy.sh did not create prometheus/scrape.d")
        self.assertEqual(list(scrape_d.iterdir()), [], "deploy.sh shipped files into prometheus/scrape.d")
        self.assertEqual((self.remote / "alertmanager" / "alertmanager.yml").read_bytes(),
                         (SERVER / "alertmanager" / "alertmanager.example.yml").read_bytes())
        self.assertNotEqual((self.remote / ".env").read_text(), LOCAL_FILES["server/.env"])

    def test_prometheus_is_reloaded_or_restarted_for_what_was_copied(self):
        """The whole docker sequence of each branch: a reload sent from inside the container (`docker kill --signal`
        would cancel the restart policy for the container's next exit) or a restart, and the script run to its last
        line on both (an exec that read its stdin would have swallowed the rest of the script)."""
        up = "compose up -d --remove-orphans"
        read = "compose exec -T prometheus cat /etc/prometheus/prometheus.yml"
        status = "compose ps --format {{.Name}} {{.Status}}"
        current = (SERVER / "prometheus" / "prometheus.yml").read_text()
        self.assertEqual(self.deploy(container_config=current),
                         [up, read, "compose exec -T prometheus kill -HUP 1", status])
        self.assertEqual(self.deploy(container_config="# the prometheus.yml of an earlier deploy\n"),
                         [up, read, "compose restart prometheus", status])

    def test_a_first_upgrade_refuses_to_drop_scrape_jobs_added_by_hand(self):
        """The server's prometheus.yml with a job of the operator's own: replacing it would lose the job, until the
        job is in scrape.d/ (or DEPLOY_DROP_JOBS=1 says to drop it)."""
        repository = (SERVER / "prometheus" / "prometheus.yml").read_text()
        live = repository + "  - job_name: 'private'\n    static_configs:\n      - targets: ['192.0.2.2:9100']\n"
        write(self.remote, {"prometheus/prometheus.yml": live})
        refused = self.run_deploy()
        self.assertEqual(refused.returncode, 3, refused.stdout + refused.stderr)
        self.assertIn("private", refused.stderr)
        self.assertEqual((self.remote / "prometheus" / "prometheus.yml").read_text(), live)
        self.assertFalse((self.remote / "compose.yaml").exists(), "a refused deploy copied files")
        write(self.remote, {"prometheus/scrape.d/private.yml": OPERATOR_FILES["prometheus/scrape.d/private.yml"]})
        self.deploy(container_config="")
        self.assertEqual((self.remote / "prometheus" / "prometheus.yml").read_text(), repository)

    def assert_refused(self, live: dict[str, str], code: int, named: str = "", **env: str) -> None:
        """deploy.sh stops with that code before copying anything, and the server's files are as they were."""
        write(self.remote, live)
        done = self.run_deploy(**env)
        self.assertEqual(done.returncode, code, done.stdout + done.stderr)
        self.assertIn(named, done.stderr)
        self.assertFalse((self.remote / "compose.yaml").exists(), "a refused deploy copied files")
        for name, text in live.items():
            self.assertEqual((self.remote / name).read_text(), text)

    def test_the_upgrade_check_compares_parsed_job_names_not_text(self):
        """Each case was let through by a check that matched `job_name:` text: the job names are read from the parsed
        documents and compared exactly."""
        repository = (SERVER / "prometheus" / "prometheus.yml").read_text()
        with self.subTest("a quoted key"):
            self.assert_refused({"prometheus/prometheus.yml": repository + '  - "job_name": private\n'}, 3, "private")
        with self.subTest("a quoted value that begins with a repository job's name"):
            self.assert_refused({"prometheus/prometheus.yml": repository + '  - job_name: "loki external"\n'}, 3,
                                "loki external")
        with self.subTest("a comment in a fragment naming the job"):
            self.assert_refused({"prometheus/prometheus.yml": repository + "  - job_name: private\n",
                                 "prometheus/scrape.d/other.yml":
                                     "scrape_configs:\n  - job_name: other # formerly job_name: private\n"}, 3, "private")

    def test_a_scrape_job_of_the_operators_that_the_repository_now_names_stops_the_deploy(self):
        """A job of scrape.d/ under a name the repository's prometheus.yml has taken (#2072 added `alertmanager`):
        Prometheus would refuse the configuration the deploy restarts it with. DEPLOY_DROP_JOBS=1 drops jobs of the
        server's prometheus.yml, not this one, and a first install, with no prometheus.yml yet, is checked too."""
        repository = (SERVER / "prometheus" / "prometheus.yml").read_text()
        clash = "scrape_configs:\n  - job_name: alertmanager\n    static_configs:\n      - targets: ['192.0.2.3:9093']\n"
        with self.subTest("an upgrade"):
            self.assert_refused({"prometheus/prometheus.yml": repository, "prometheus/scrape.d/old.yml": clash}, 5,
                                "alertmanager")
        with self.subTest("an upgrade that drops jobs"):
            self.assert_refused({"prometheus/prometheus.yml": repository, "prometheus/scrape.d/old.yml": clash}, 5,
                                "alertmanager", DEPLOY_DROP_JOBS="1")
        (self.remote / "prometheus" / "prometheus.yml").unlink()
        with self.subTest("a first install"):
            self.assert_refused({"prometheus/scrape.d/old.yml": clash}, 5, "alertmanager")

    def test_a_document_the_check_cannot_read_stops_the_deploy(self):
        """Fail closed: a server file outside the reader's YAML subset is not guessed at."""
        repository = (SERVER / "prometheus" / "prometheus.yml").read_text()
        self.assert_refused({"prometheus/prometheus.yml": repository + "  - &private\n    job_name: private\n"}, 4)
        (self.remote / "prometheus" / "prometheus.yml").unlink()
        self.assert_refused({"prometheus/prometheus.yml": repository,
                             "prometheus/scrape.d/private.yml":
                                 "scrape_configs: [{job_name: private, static_configs: [{targets: [x]}]}]\n"}, 4)

    @unittest.skipIf(os.geteuid() == 0, "root reads a file whatever its mode")
    def test_a_server_file_that_cannot_be_read_stops_the_deploy(self):
        """An existing prometheus.yml that cannot be read is not taken for an absent one (a fresh install)."""
        write(self.remote, {"prometheus/prometheus.yml": (SERVER / "prometheus" / "prometheus.yml").read_text()})
        (self.remote / "prometheus" / "prometheus.yml").chmod(0)
        try:
            done = self.run_deploy()
        finally:
            (self.remote / "prometheus" / "prometheus.yml").chmod(0o644)
        self.assertEqual(done.returncode, 4, done.stdout + done.stderr)
        self.assertFalse((self.remote / "compose.yaml").exists(), "a refused deploy copied files")

    def test_dropping_a_hand_added_job_takes_its_say_so(self):
        write(self.remote, {"prometheus/prometheus.yml": "scrape_configs:\n  - job_name: private\n"})
        done = self.run_deploy(DEPLOY_DROP_JOBS="1")
        self.assertEqual(done.returncode, 0, done.stdout + done.stderr)

    def test_a_job_an_earlier_version_of_the_repository_had_is_not_hand_added(self):
        """A job the repository itself removed is replaced without a refusal: its name is in prometheus.yml's history."""
        config = self.checkout / "server" / "prometheus" / "prometheus.yml"
        current = config.read_text()
        git = ["git", "-C", str(self.checkout), "-c", "user.name=test", "-c", "user.email=test@example.invalid"]
        config.write_text(current + "  - job_name: retired\n")
        subprocess.run(git + ["commit", "-q", "-m", "a job", "--", "server/prometheus/prometheus.yml"], check=True)
        config.write_text(current)
        subprocess.run(git + ["commit", "-q", "-m", "its removal", "--", "server/prometheus/prometheus.yml"], check=True)
        write(self.remote, {"prometheus/prometheus.yml": current + "  - job_name: retired\n"})
        self.deploy(container_config="")

    def test_an_argument_the_remote_shell_would_parse_is_refused_before_any_ssh(self):
        """deploy.sh's arguments reach a root shell on the server: each must be one plain word there."""
        script = str(self.checkout / "deploy.sh")
        here = str(self.remote)   # under the test's directory, should a regression let ssh run
        for argv in (["server", "root@monitor-host", f"{here} monitoring", "192.0.2.1"],
                     ["server", "root@monitor-host", f"{here}/it's", "192.0.2.1"],
                     ["server", "root@monitor-host", here, "192.0.2.1;id"],
                     ["server", "-oProxyCommand=id", here, "192.0.2.1"],
                     ["agent", "user@worker", f"{here}/agent", "worker$(id)", "192.0.2.1"],
                     ["agent", "user@worker", "-rf", "worker-a", "192.0.2.1"]):
            done = subprocess.run(["bash", script, *argv], env=self.env, capture_output=True, text=True, timeout=60)
            self.assertEqual(done.returncode, 2, (argv, done.stdout, done.stderr))
            self.assertFalse(self.ssh_log.exists() and self.ssh_log.read_text(), (argv, "ssh ran"))
        done = subprocess.run(["bash", script, "agent", "user@worker", f"{here}/agent", "worker-a", "192.0.2.1"],
                              env=dict(self.env, UNIX_DISABLED_COLLECTORS="arp;id"), capture_output=True, text=True,
                              timeout=60)
        self.assertEqual(done.returncode, 2, done.stderr)

    def test_prometheus_reads_the_scrape_directory(self):
        compose = (SERVER / "compose.yaml").read_text()
        self.assertRegex(compose, r"(?m)^\s*- \./prometheus/scrape\.d:/etc/prometheus/scrape\.d:ro$")
        config = (SERVER / "prometheus" / "prometheus.yml").read_text()
        self.assertRegex(config, r"(?m)^scrape_config_files:\n  - /etc/prometheus/scrape\.d/\*\.yml$")
        self.assertIn("server/prometheus/scrape.d/", (MONITORING / ".gitignore").read_text().splitlines())


class NamesTest(unittest.TestCase):
    """The repository's own file names, which a private file on the server must not take (README naming rule)."""

    def test_the_committed_files_take_no_name_the_operator_examples_use(self):
        committed = set(tracked())   # tracked, not present: a local server/.env of the operator's is not committed
        for name in OPERATOR_FILES:
            self.assertNotIn(f"server/{name}", committed)
        self.assertFalse(re.search(r"job_name: private\b", (SERVER / "prometheus" / "prometheus.yml").read_text()))


if __name__ == "__main__":
    unittest.main()
