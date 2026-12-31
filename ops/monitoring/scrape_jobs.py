#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""The first-upgrade guard of `deploy.sh server` (README.md, "Deploy"): would replacing the server's prometheus.yml
lose a scrape job of the operator's own?

    scrape_jobs.py [--drop-jobs] <ops/monitoring of the checkout> <directory holding the server's prometheus.yml and
        scrape.d/*.yml>

Every document is parsed whole, and the exact `scrape_configs[].job_name` values are compared: those of the server's
prometheus.yml against those of every version of the repository's prometheus.yml (the checkout's file and each
committed one) and of the server's scrape.d/ files. The reader is the repository's YAML subset reader
(scripts/check_ci_parity.py: block collections, quoted and plain scalars, one-line flow collections of scalars); a
document outside that subset, or a scrape config that is not a mapping with a string job_name, is not guessed at.

It also refuses a job of the server's scrape.d/ that has the name of one in the checkout's prometheus.yml (as the
repository adds a job, such as `alertmanager`): Prometheus refuses a configuration with a job name twice, and the
deploy would restart it into that refusal. That check runs first, also when the server has no prometheus.yml yet
and with `--drop-jobs` (DEPLOY_DROP_JOBS=1), which skips only the check of lost jobs: dropping a job of the server's
prometheus.yml removes nothing from scrape.d/.

Exit 0: nothing would be lost (or the server has no prometheus.yml, or `--drop-jobs`). 3: the server's prometheus.yml
has jobs that neither the repository nor scrape.d/ holds, named on stderr. 4: a document could not be read: fail
closed. 5: a job of scrape.d/ has the name of one in the checkout's prometheus.yml, named on stderr.
"""
import pathlib
import subprocess
import sys

LOST, UNREADABLE, CLASH = 3, 4, 5


class Unreadable(Exception):
    pass


def git(checkout: pathlib.Path, *args: str) -> str:
    return subprocess.run(["git", "-C", str(checkout), *args], capture_output=True, text=True, check=True).stdout


def job_names(text: str, what: str, read_yaml, read_error) -> set[str]:
    try:
        document = read_yaml(text)
    except read_error as e:
        raise Unreadable(f"{what}: {e}") from e
    if document is None:
        return set()
    if not isinstance(document, dict):
        raise Unreadable(f"{what}: the document is not a mapping")
    configs = document.get("scrape_configs")
    if configs is None:
        return set()
    if not isinstance(configs, list):
        raise Unreadable(f"{what}: scrape_configs is not a list")
    names = set()
    for config in configs:
        if not isinstance(config, dict) or not isinstance(config.get("job_name"), str):
            raise Unreadable(f"{what}: a scrape config that is not a mapping with a string job_name")
        names.add(config["job_name"])
    return names


def main(checkout: pathlib.Path, live: pathlib.Path, drop: bool = False) -> int:
    server_config = live / "prometheus.yml"
    if not server_config.exists() and not (live / "scrape.d").exists():
        return 0
    top = pathlib.Path(git(checkout, "rev-parse", "--show-toplevel").strip())
    sys.path.insert(0, str(top / "scripts"))
    from check_ci_parity import ReadError, read_yaml

    def names(text: str, what: str) -> set[str]:
        return job_names(text, what, read_yaml, ReadError)

    checkout_config = names((checkout / "server" / "prometheus" / "prometheus.yml").read_text(),
                            "the checkout's prometheus.yml")
    fragments = set()
    for fragment in sorted((live / "scrape.d").glob("*.yml")):
        fragments |= names(fragment.read_text(), f"the server's scrape.d/{fragment.name}")
    clash = fragments & checkout_config
    if clash:
        print("deploy.sh: prometheus/scrape.d/ on the server has scrape jobs whose names the repository's "
              f"prometheus.yml now uses: {', '.join(sorted(clash))}. Prometheus refuses a job name twice: remove or "
              "rename them in scrape.d/ and deploy again.", file=sys.stderr)
        return CLASH
    if drop or not server_config.exists():
        return 0
    path = git(checkout, "rev-parse", "--show-prefix").strip() + "server/prometheus/prometheus.yml"
    repository = set(checkout_config)
    for commit in git(top, "log", "--format=%H", "--", path).split():
        if subprocess.run(["git", "-C", str(top), "cat-file", "-e", f"{commit}:{path}"]).returncode == 0:
            repository |= names(git(top, "show", f"{commit}:{path}"), f"prometheus.yml at {commit[:9]}")
    lost = names(server_config.read_text(), "the server's prometheus.yml") - repository - fragments
    if lost:
        print("deploy.sh: the server's prometheus.yml has scrape jobs that no version of the repository's has and "
              f"prometheus/scrape.d/ does not hold: {', '.join(sorted(lost))}. Move them into a file of "
              "prometheus/scrape.d/ on the server (a top-level scrape_configs: list; README.md, \"The operator's own "
              "files\") and deploy again; DEPLOY_DROP_JOBS=1 drops them.", file=sys.stderr)
        return LOST
    return 0


if __name__ == "__main__":
    try:
        drop = sys.argv[1:2] == ["--drop-jobs"]
        sys.exit(main(pathlib.Path(sys.argv[1 + drop]), pathlib.Path(sys.argv[2 + drop]), drop))
    except (Unreadable, OSError, UnicodeDecodeError, subprocess.CalledProcessError, ImportError) as e:
        print(f"deploy.sh: could not read a document the upgrade check needs ({e}); stopping before any copy. "
              "Write it in the block style README.md shows; DEPLOY_DROP_JOBS=1 skips the reading of the server's "
              "prometheus.yml, not of scrape.d/.", file=sys.stderr)
        sys.exit(UNREADABLE)
