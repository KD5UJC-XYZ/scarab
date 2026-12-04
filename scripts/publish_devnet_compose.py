#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Publish the newcomer devnet's Compose files (#1630) as a release's OCI artifacts, check them as published, and only
then move the channel aliases (docs/design/releases.md, "The devnet Compose package").

    python3 scripts/publish_devnet_compose.py publish --version 0.2.0-alpha.5 \\
        --scarab-image ghcr.io/kd5ujc-xyz/scarab@sha256:<digest> --record <directory>
    python3 scripts/publish_devnet_compose.py check --record <directory>
    python3 scripts/publish_devnet_compose.py alias --record <directory> --channel alpha

`publish`, for each file (`docker/devnet/compose.yaml` as the tag `<version>`, `docker/devnet/cluster.yaml` as
`<version>-cluster`):
- writes `<record>/<file>/scarab-image.yaml`, a second Compose file that sets `services.scarab.image` to
  `--scarab-image`, the release's staged image by digest;
- refuses, before anything is published, a version tag that already holds other content (one that holds the same
  content is left as it is), and a second run publishing the same version on this machine;
- runs `docker compose -f <file> -f <record>/<file>/scarab-image.yaml publish --with-env -y <repository>:<tag>`,
  which needs Docker Compose 2.40.1 or later: before it, `publish` closed each upload without committing it
  (docker/compose 157617480, "fix race-condition bug in publish command"), so the registry often refused a truncated
  manifest while Compose said "published"; an earlier Compose is refused when a tag is to be published;
- reads the tag back (`docker buildx imagetools inspect`): an OCI manifest of artifact type
  `application/vnd.docker.compose.project` whose two layers are the file and the pin, byte for byte (a layer's
  digest is its file's SHA-256), since `docker compose publish` has said "published" for a manifest the registry
  refused;
- resolves the artifact by digest (`docker compose -f oci://<repository>@<digest> config`): its model must equal the
  local files' and pin the Scarab image given and the official cardano-node image, both by digest;
- writes the release asset for Docker Compose before 2.34, `<record>/scarab-devnet-<version>[-cluster].yaml`: the file
  with its Scarab pin replaced, whose model must equal the artifact's;
- and records it all in `<record>/record.json`.

It then prints the cosign commands for the owner, with the digests filled in: keyless signing of each artifact by
digest, in the owner's own terminal, and the verification (`--certificate-identity` and `--certificate-oidc-issuer`
fill those flags; without the identity a placeholder stands in).

`check` reads the version tags again and requires the recorded digests, then runs the retrieval check of both
artifacts by digest: `scripts/devnet_compose_check.py --oci <file>=oci://<repository>@<digest>` pulls each as a
newcomer does, with the images it pins, starts it, waits for forged blocks (and, in the cluster, blocks exchanged
with the cardano-node pools), pays the faucet's transfer and tears it down. Its logs go to `<record>/check/`, and its
verdict, per artifact and digest, to `record.json`.

`alias` moves `<channel>` and `<channel>-cluster`, and nothing else: only when `record.json` holds a passed check of
both artifacts at the digests their version tags hold now (a check that is running or ended otherwise leaves none),
when an alias that holds another release's artifact is named with `--expect <file>=<the digest it holds>` (so a
rerun with an old record does not roll a channel back), and when `--channel` is the version's (`alpha` for `-alpha.N`,
`beta` for `-beta.N`, `preprod` for `-rc.N`, `prod` for a version without a suffix). Each alias is copied from its
artifact by digest (`docker buildx imagetools create --prefer-index=false`, a copy of the manifest, not an index
around it), read back and recorded; when one alias moved and the other did not, or a copy failed, the record and
the message say which, and it exits 1.

Exit 0 when the step did all it says, 1 when it stopped (the reason printed), 2 on a usage error. Every registry
call goes through Docker's own tools with the credentials Docker already has; the script reads, prints and stores
none. `--dry-run` prints the commands that change a registry instead of running them. `--repository` names another
registry (a local one stands in for GHCR in a test): Compose's `publish` and buildx's `imagetools` refuse plain HTTP,
so it serves HTTPS, with its CA in `SSL_CERT_FILE`.
"""
from __future__ import annotations

import argparse
import base64
from collections.abc import Callable
import fcntl
import hashlib
import json
from pathlib import Path
import re
import secrets
import signal
import subprocess
import sys
import tempfile
from typing import NamedTuple

sys.path.insert(0, str(Path(__file__).resolve().parent))
import devnet_compose_check  # noqa: E402 (the retrieval check's removal of a project by its label)
import release_identity  # noqa: E402 (the release version's own rule)

ROOT = Path(__file__).resolve().parents[1]
REPOSITORY = "ghcr.io/kd5ujc-xyz/scarab-devnet"
ARTIFACT_TYPE = "application/vnd.docker.compose.project"
LAYER_TYPE = "application/vnd.docker.compose.file+yaml"
PIN = "scarab-image.yaml"  # the second Compose file of each artifact
ISSUER = "https://github.com/login/oauth"  # the OIDC issuer of a keyless signature made with a GitHub account
BY_DIGEST = re.compile(r"[a-z0-9][a-z0-9.:_/-]*@sha256:[0-9a-f]{64}")
OFFICIAL = re.compile(r"ghcr\.io/intersectmbo/cardano-node@sha256:[0-9a-f]{64}")
SCARAB_LINE = re.compile(r"^(    image: )ghcr\.io/kd5ujc-xyz/scarab@sha256:[0-9a-f]{64}$", re.MULTILINE)
# the publication locks: one place for every shell of the machine, whatever TMPDIR it sets
LOCKS = Path("/tmp") if Path("/tmp").is_dir() else Path(tempfile.gettempdir())
CHECK_TIMEOUT = 3600  # seconds for the retrieval check of both artifacts
CHECK_GRACE = 300  # seconds for its teardown after a SIGTERM
PUBLISH_FIXED = (2, 40, 1)  # the first Docker Compose whose `publish` commits its uploads
SCARAB_COMMENT = re.compile(r"^    # ghcr\.io/kd5ujc-xyz/scarab:\S+ \(linux/amd64\);.*$", re.MULTILINE)


class Variant(NamedTuple):
    """A Compose file of the devnet and the suffix of its tags."""
    name: str
    file: Path
    suffix: str


VARIANTS = (Variant("single", ROOT / "docker" / "devnet" / "compose.yaml", ""),
            Variant("cluster", ROOT / "docker" / "devnet" / "cluster.yaml", "-cluster"))


class Stop(Exception):
    """A step that cannot go on, with the reason."""


# ---------------------------------------------------------------- what the steps decide (pure)

def channel_of(version: str) -> str:
    """The channel of a release version (`0.2.0-alpha.5` is alpha's), by the release identity's own rule; ValueError
    for a string that is not a canonical one, such as a tag with its leading `v` or `0.2.0-alpha.05`."""
    try:
        return release_identity.channel_for_version(version)
    except ValueError as e:
        raise ValueError(f"{version!r} is not a release version such as 0.2.0-alpha.5 (no leading v): {e}") from e


def pin(image: str) -> str:
    """The second Compose file of an artifact: the Scarab service's image, by digest."""
    if not BY_DIGEST.fullmatch(image):
        raise ValueError(f"{image!r} is not an image by digest, <repository>@sha256:<64 hex digits>")
    return f"services:\n  scarab:\n    image: {image}\n"


def compose_version(text: str) -> tuple[int, int, int]:
    """A Docker Compose version as numbers, in any form Compose prints it: `--short`'s (`2.40.0-desktop.1`,
    `v5.8.1`) or the full line (`Docker Compose version v5.8.1`); ValueError for another text."""
    match = re.fullmatch(r"(?:Docker Compose version )?v?([0-9]+)\.([0-9]+)\.([0-9]+)(?:[-+]\S*)?", text.strip())
    if match is None:
        raise ValueError(f"{text.strip()!r} is not a Docker Compose version")
    return int(match.group(1)), int(match.group(2)), int(match.group(3))


def sha256(data: bytes) -> str:
    return "sha256:" + hashlib.sha256(data).hexdigest()


def manifest_problems(raw: bytes, digest: str, layers: list[tuple[str, bytes]]) -> list[str]:
    """Why a manifest read back is not the artifact of `layers` (file name, bytes, in order): its bytes must hash to
    `digest`, it must be an OCI manifest of the Compose project type, and its layers must be those files, by name and
    by digest, and nothing else."""
    problems = []
    if sha256(raw) != digest:
        problems.append(f"the manifest's bytes hash to {sha256(raw)}, not {digest}")
    try:
        manifest = json.loads(raw)
    except json.JSONDecodeError as e:
        return problems + [f"the manifest is not JSON: {e}"]
    if manifest.get("artifactType") != ARTIFACT_TYPE:
        problems.append(f"artifact type {manifest.get('artifactType')!r}, not {ARTIFACT_TYPE}")
    found = [(layer.get("annotations", {}).get("com.docker.compose.file"), layer.get("digest"), layer.get("mediaType"))
             for layer in manifest.get("layers", [])]
    wanted = [(name, sha256(data), LAYER_TYPE) for name, data in layers]
    if found != wanted:
        problems.append(f"layers {found}, not {wanted}")
    for layer, (name, data) in zip(manifest.get("layers", []), layers):
        inline = layer.get("data")
        if inline is not None and base64.b64decode(inline) != data:
            problems.append(f"the layer {name} carries other bytes inline than its file")
    return problems


def model_problems(model: dict, scarab: str) -> list[str]:
    """Why a resolved Compose model does not pin the release: Scarab's service must run `scarab`, and every other
    service the official cardano-node image, by digest."""
    problems = []
    services = model.get("services", {})
    if services.get("scarab", {}).get("image") != scarab:
        problems.append(f"the scarab service runs {services.get('scarab', {}).get('image')!r}, not {scarab}")
    for name, service in services.items():
        if name != "scarab" and not OFFICIAL.fullmatch(service.get("image", "")):
            problems.append(f"the {name} service runs {service.get('image')!r}, not the official image by digest")
    return problems


def asset(text: str, version: str, image: str) -> str:
    """A Compose file with its Scarab pin replaced by `image`, as one file for a Docker Compose without OCI
    artifacts: the one image line, and the comment above it, which named the checkout's release."""
    pinned, lines = SCARAB_LINE.subn(lambda m: m.group(1) + image, text)
    if lines != 1:
        raise ValueError(f"expected one Scarab image line, found {lines}")
    noted, comments = SCARAB_COMMENT.subn(f"    # the Scarab image of release {version}, by digest", pinned)
    if comments != 1:
        raise ValueError(f"expected one comment naming the Scarab image, found {comments}")
    return noted


def alias_problems(record: dict, current: dict[str, str | None]) -> list[str]:
    """Why the aliases may not move: every artifact needs a passed check at its recorded digest, and its version
    tag must hold that digest now (`current`, by variant; None for a tag that could not be read)."""
    problems = []
    check = record.get("check", {})
    if check.get("passed") is not True:
        problems.append("the record holds no passed retrieval check")
    for variant in VARIANTS:
        artifact = record.get("artifacts", {}).get(variant.name)
        if artifact is None:
            problems.append(f"no {variant.name} artifact was recorded")
            continue
        verdict = check.get(variant.name, {})
        if not (verdict.get("passed") is True and verdict.get("digest") == artifact["digest"]):
            problems.append(f"no passed check of the {variant.name} artifact at {artifact['digest']}")
        if current.get(variant.name) != artifact["digest"]:
            problems.append(f"the tag {artifact['tag']} holds {current.get(variant.name)}, not {artifact['digest']}")
    return problems


def expected(values: list[str] | None) -> dict[str, str]:
    """`--expect` values (`<file>=sha256:<digest>`, or `<file>=none` for an alias not there yet) as {file: digest
    or "none"}; ValueError for another form, file or a repeat."""
    found: dict[str, str] = {}
    for value in values or ():
        name, sep, digest = value.partition("=")
        if (not sep or name not in {v.name for v in VARIANTS} or name in found
                or not (digest == "none" or re.fullmatch(r"sha256:[0-9a-f]{64}", digest))):
            raise ValueError(f"--expect {value!r}: expected <file>=sha256:<digest> or <file>=none, each file once")
        found[name] = digest
    return found


def expectation_problems(held: dict[str, str | None], expect: dict[str, str], record: dict) -> list[str]:
    """Why an alias may not move from what it holds now (`held`, None when absent): it may move from nothing, from
    the release's own artifact (a repeated run), or from the digest `--expect` names for it, which says that the
    one moving it knows what it replaces; so a rerun with an old release's record does not roll a channel back."""
    problems = []
    for variant in VARIANTS:
        now = held.get(variant.name)
        own = record.get("artifacts", {}).get(variant.name, {}).get("digest")
        wanted = expect.get(variant.name)
        if wanted is not None and wanted != (now or "none"):
            problems.append(f"the {variant.name} alias holds {now or 'nothing'}, not {wanted} as --expect says")
        elif wanted is None and now is not None and now != own:
            problems.append(f"the {variant.name} alias holds {now}: name it with --expect {variant.name}={now} to "
                            f"replace it")
    return problems


def cosign_commands(repository: str, digests: dict[str, str], identity: str | None, issuer: str) -> list[str]:
    """The owner's commands: keyless signing of each artifact by digest, then its verification."""
    who = identity or "<the signer's identity>"
    refs = [f"{repository}@{digests[v.name]}" for v in VARIANTS if v.name in digests]
    return ([f"cosign sign {ref}" for ref in refs]
            + [f"cosign verify {ref} --certificate-identity {who} --certificate-oidc-issuer {issuer}" for ref in refs])


# ---------------------------------------------------------------- Docker

class Docker:
    """Docker's tools, with the credentials Docker has; `dry` prints what would change a registry instead."""

    def __init__(self, dry: bool, cache: Path, run: Callable[..., subprocess.CompletedProcess] = subprocess.run):
        self.dry = dry
        self.cache = cache
        self.run_ = run

    def prefix(self) -> list[str]:
        """What every command runs under: no SCARAB_DEVNET_KEEP of the caller's shell (it would change a model), and
        the run's own cache for the artifacts Compose fetches. `env` sets them in the child, so the script itself
        copies nothing of the environment, credentials included."""
        return ["env", "-u", "SCARAB_DEVNET_KEEP", f"XDG_CACHE_HOME={self.cache}"]

    def run(self, command: list[str], changes: bool = False, check: bool = True, timeout: float = 600):
        if changes and self.dry:
            print("would run: " + " ".join(command))
            return subprocess.CompletedProcess(command, 0, b"", b"")
        result = self.run_([*self.prefix(), *command], capture_output=True, timeout=timeout, stdin=subprocess.DEVNULL)
        if check and result.returncode != 0:
            raise Stop(f"{' '.join(command[:5])} ... exited with {result.returncode}: "
                       f"{result.stderr.decode(errors='replace').strip()[-500:]}")
        return result

    def digest(self, ref: str) -> str | None:
        """The digest a tag holds (the SHA-256 of the manifest's own bytes, which `--raw` fetches alone), or None
        only when buildx says that this very reference is not found; Stop on any other failure."""
        got = self.run(["docker", "buildx", "imagetools", "inspect", ref, "--raw"], check=False)
        if got.returncode != 0:
            said = got.stderr.decode(errors="replace").strip()
            if said == f"ERROR: {ref}: not found":
                return None
            raise Stop(f"the registry did not say what {ref} holds: {said[-300:]}")
        return sha256(got.stdout)

    def manifest(self, ref: str) -> bytes:
        return self.run(["docker", "buildx", "imagetools", "inspect", ref, "--raw"]).stdout

    def model(self, *files: str) -> dict:
        command = ["docker", "compose"]
        for f in files:
            command += ["-f", f]
        return json.loads(self.run([*command, "config", "--format", "json"]).stdout)


# ---------------------------------------------------------------- the steps

def layers_of(variant: Variant, directory: Path) -> list[tuple[str, bytes]]:
    return [(variant.file.name, variant.file.read_bytes()), (PIN, (directory / variant.name / PIN).read_bytes())]


def publish(args: argparse.Namespace, docker: Docker) -> int:
    """`published` under a lock of the repository and version in /tmp, whatever TMPDIR a shell sets: a second
    publication of them on this machine waits for none, it stops."""
    name = hashlib.sha256(f"{args.repository}:{args.version}".encode()).hexdigest()[:16]
    with (LOCKS / f"publish-devnet-compose-{name}.lock").open("w") as held:
        try:
            fcntl.flock(held, fcntl.LOCK_EX | fcntl.LOCK_NB)
        except OSError:
            raise Stop(f"another run publishes {args.repository} {args.version} on this machine") from None
        return published(args, docker)


def published(args: argparse.Namespace, docker: Docker) -> int:
    channel_of(args.version)
    record_dir: Path = args.record
    record: dict = {"version": args.version, "repository": args.repository, "scarabImage": args.scarab_image,
                    "compose": docker.run(["docker", "compose", "version", "--short"]).stdout.decode().strip(),
                    "artifacts": {}}
    for variant in VARIANTS:
        (record_dir / variant.name).mkdir(parents=True, exist_ok=True)
        (record_dir / variant.name / PIN).write_text(pin(args.scarab_image))
    # every version tag first: one that holds other content stops the run before anything is published
    present = {}
    for variant in VARIANTS:
        ref = f"{args.repository}:{args.version}{variant.suffix}"
        held = docker.digest(ref)
        if held is not None:
            problems = manifest_problems(docker.manifest(f"{args.repository}@{held}"), held,
                                         layers_of(variant, record_dir))
            if problems:
                raise Stop(f"{ref} exists with other content, and is never replaced: {problems}")
        present[variant.name] = held
    if None in present.values() and compose_version(record["compose"]) < PUBLISH_FIXED:
        old = (f"Docker Compose {record['compose']} is older than 2.40.1, whose publish commits its uploads: before it "
               f"the registry often refused the manifest while Compose said it published it")
        if not docker.dry:
            raise Stop(old)
        print(f"a run would stop here: {old}")
    for variant in VARIANTS:
        tag = f"{args.version}{variant.suffix}"
        ref = f"{args.repository}:{tag}"
        files = [str(variant.file), str(record_dir / variant.name / PIN)]
        if present[variant.name] is None:
            # OCI 1.1 only: Compose would otherwise fall back to an OCI 1.0 manifest without the artifact type
            docker.run(["docker", "compose", "-f", files[0], "-f", files[1], "publish", "--oci-version", "1.1",
                        "--with-env", "-y", ref], changes=True)
        else:
            print(f"{ref} already holds this artifact ({present[variant.name]}): left as it is")
        if docker.dry:
            continue
        digest = docker.digest(ref)
        if digest is None:
            raise Stop(f"{ref} is not in the registry after docker compose publish said it published it")
        problems = manifest_problems(docker.manifest(f"{args.repository}@{digest}"), digest,
                                     layers_of(variant, record_dir))
        published = docker.model(f"oci://{args.repository}@{digest}")
        problems += model_problems(published, args.scarab_image)
        if published != docker.model(*files):
            problems.append("the artifact's model differs from the local files' model")
        name = f"scarab-devnet-{tag}.yaml"
        (record_dir / name).write_text(asset(variant.file.read_text(), args.version, args.scarab_image))
        if docker.model(str(record_dir / name)) != published:
            problems.append(f"the release asset {name} resolves to another model than the artifact")
        if problems:
            raise Stop(f"{ref} ({digest}) is not the artifact it should be: {problems}")
        record["artifacts"][variant.name] = {
            "file": variant.file.relative_to(ROOT).as_posix(), "tag": tag, "digest": digest,
            "layers": {n: sha256(data) for n, data in layers_of(variant, record_dir)},
            "asset": name, "assetSha256": sha256((record_dir / name).read_bytes())}
        print(f"{ref}: {digest}, read back and resolved")
    if docker.dry:
        return 0
    write(record_dir, record)
    digests = {name: a["digest"] for name, a in record["artifacts"].items()}
    print("\nThe owner signs both artifacts in his own terminal (keyless), then verifies them:")
    for line in cosign_commands(args.repository, digests, args.certificate_identity, args.certificate_oidc_issuer):
        print("  " + line)
    print(f"\nNext: python3 scripts/publish_devnet_compose.py check --record {record_dir}")
    return 0


def current_digests(record: dict, docker: Docker) -> dict[str, str | None]:
    return {name: docker.digest(f"{record['repository']}:{a['tag']}") for name, a in record["artifacts"].items()}


def checker(command: list[str], prefix: list[str], projects: list[str], timeout: float = CHECK_TIMEOUT) -> int:
    """The retrieval check's exit status. When it takes too long it gets SIGTERM, on which it tears its devnets down,
    and `CHECK_GRACE` seconds for that before it is killed; after a kill its `projects` are removed by their Compose
    label here. Such a run's status is not 0."""
    child = subprocess.Popen([*prefix, *command])
    try:
        return child.wait(timeout=timeout)
    except subprocess.TimeoutExpired:
        child.send_signal(signal.SIGTERM)
        try:
            child.wait(timeout=CHECK_GRACE)
        except subprocess.TimeoutExpired:
            child.kill()
            child.wait()
            for project in projects:
                devnet_compose_check.forget(project)
        return 124


def verdicts(record: dict, status: int, summary: dict) -> dict:
    """The check's verdict as recorded: overall (its exit status was 0), and per artifact at its digest: passed when
    the summary holds the artifact's last phase and none of its failures is the artifact's."""
    failed = summary.get("failures", [])
    return {"passed": status == 0, "status": status, "failures": failed,
            **{name: {"digest": a["digest"],
                      "passed": "renew" in summary.get(name, {}) and not any(f.startswith(f"{name}:") for f in failed)}
               for name, a in record["artifacts"].items()}}


def check(args: argparse.Namespace, docker: Docker) -> int:
    record = read(args.record)
    if not docker.dry:
        # an earlier pass stands no longer: until this run's verdict is written, the record holds none
        record["check"] = {"passed": False, "pending": True}
        write(args.record, record)
    current = current_digests(record, docker)
    moved = {n: d for n, d in current.items() if d != record["artifacts"][n]["digest"]}
    if moved:
        raise Stop(f"version tags no longer hold the recorded digests: {moved}")
    project = f"scarab-devnet-retrieval-{secrets.token_hex(4)}"
    command = [sys.executable, str(ROOT / "scripts" / "devnet_compose_check.py"), "--project", project,
               "--logs", str(args.record / "check")]
    for name, artifact in record["artifacts"].items():
        command += ["--oci", f"{name}=oci://{record['repository']}@{artifact['digest']}"]
    if docker.dry:
        print("would run: " + " ".join(command))
        return 0
    summary_path = args.record / "check" / "summary.json"
    summary_path.unlink(missing_ok=True)  # a summary of an earlier run is not this run's
    status = checker(command, docker.prefix(), [f"{project}-{name}" for name in record["artifacts"]])
    try:
        summary = json.loads(summary_path.read_text())
    except (OSError, ValueError):
        summary = {"failures": ["the check wrote no summary"]}
    record["check"] = verdicts(record, status, summary)
    write(args.record, record)
    if status != 0:
        raise Stop(f"the retrieval check failed ({status}): {record['check']['failures']}")
    print("the retrieval check passed for " + ", ".join(f"{n} at {a['digest']}" for n, a in
                                                        record["artifacts"].items()))
    return 0


def alias(args: argparse.Namespace, docker: Docker) -> int:
    record = read(args.record)
    channel = channel_of(record["version"])
    if args.channel != channel:
        raise Stop(f"the channel of {record['version']} is {channel}, not {args.channel}")
    problems = alias_problems(record, current_digests(record, docker))
    targets = {v.name: f"{record['repository']}:{channel}{v.suffix}" for v in VARIANTS}
    held = {name: docker.digest(target) for name, target in targets.items()}
    problems += expectation_problems(held, expected(args.expect), record)
    if problems:
        raise Stop("the aliases stay where they are: " + "; ".join(problems))
    aliases: dict = {}
    try:
        for variant in VARIANTS:
            artifact = record["artifacts"][variant.name]
            target = targets[variant.name]
            state = aliases[variant.name] = {"tag": f"{channel}{variant.suffix}", "state": "unknown"}
            try:
                docker.run(["docker", "buildx", "imagetools", "create", "--prefer-index=false", "-t", target,
                            f"{record['repository']}@{artifact['digest']}"], changes=True)
                state["copied"] = True
                if docker.dry:
                    continue
                state["digest"] = docker.digest(target)
                state["state"] = "moved" if state["digest"] == artifact["digest"] else "holds another artifact"
            except (Stop, OSError, subprocess.SubprocessError) as e:
                # a copy that failed, or one whose result could not be read back: what the alias holds is unknown
                state["error"] = str(e)[-300:]
    finally:
        if not docker.dry:
            record["aliases"] = aliases
            write(args.record, record)
    if docker.dry:
        return 0
    stuck = {targets[n]: a["state"] for n, a in aliases.items() if a["state"] != "moved"}
    if stuck:
        raise Stop(f"incomplete: {stuck}; the aliases: {aliases}")
    print(f"{' and '.join(targets.values())} hold the release's artifacts")
    return 0


def read(directory: Path) -> dict:
    return json.loads((directory / "record.json").read_text())


def write(directory: Path, record: dict) -> None:
    (directory / "record.json").write_text(json.dumps(record, indent=2) + "\n")


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__.split("\n\n")[0],
                                     formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--dry-run", action="store_true", help="print the commands that change a registry, run none")
    steps = parser.add_subparsers(dest="step", required=True)
    first = steps.add_parser("publish", help="publish both artifacts, read them back, write the assets")
    first.add_argument("--version", required=True, help="the release version, such as 0.2.0-alpha.5")
    first.add_argument("--scarab-image", required=True, help="the release's Scarab image, <repository>@sha256:<digest>")
    first.add_argument("--repository", default=REPOSITORY, help=f"where to publish (default {REPOSITORY})")
    first.add_argument("--certificate-identity", help="the signer's identity in the printed cosign verify commands")
    first.add_argument("--certificate-oidc-issuer", default=ISSUER, help=f"its OIDC issuer (default {ISSUER})")
    for name, text in (("check", "the retrieval check of both artifacts, by digest"),
                       ("alias", "move the channel aliases, after a passed check")):
        step = steps.add_parser(name, help=text)
        if name == "alias":
            step.add_argument("--channel", required=True, help="the release's channel: alpha, beta, preprod or prod")
            step.add_argument("--expect", action="append", metavar="FILE=sha256:DIGEST|none",
                              help="what an alias holds now, for a move that replaces another release's artifact")
    for step in steps.choices.values():
        step.add_argument("--record", type=Path, required=True, help="the directory of the release's record")
    args = parser.parse_args(argv)
    try:
        if args.step == "publish":
            channel_of(args.version)
            pin(args.scarab_image)
        if args.step == "alias":
            expected(args.expect)
    except ValueError as e:
        parser.error(str(e))
    with tempfile.TemporaryDirectory(prefix="publish-devnet-compose-") as cache:
        docker = Docker(args.dry_run, Path(cache))
        try:
            return {"publish": publish, "check": check, "alias": alias}[args.step](args, docker)
        except (Stop, ValueError, KeyError, OSError, subprocess.SubprocessError) as e:
            print(f"stopped: {type(e).__name__}: {e}", file=sys.stderr)
            return 1


if __name__ == "__main__":
    sys.exit(main())
