#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Build a reference image from a checksum-pinned official cardano-node release archive.

    prepare_reference_image.py /abs/path/cardano-node-11.1.3-linux-amd64.tar.gz
    prepare_reference_image.py --download [--download-dir DIR] [--pull-base]
    prepare_reference_image.py --release 11.2.1 /abs/path/cardano-node-11.2.1-linux-amd64.tar.gz
    prepare_reference_image.py --release 11.2.4 --download --analyser DIR
    prepare_reference_image.py --release 12.0.1 --download --analyser DIR

--release picks one of the pinned releases (RELEASES): 11.1.3 by default, the release of the default
reference build, 11.2.1, 11.2.4, the pinned release of the `11.2` build, 12.0.0, or 12.0.1, the pinned release
of the `12.0` build. The image is `cardano-reference-<release>:local` unless --tag says otherwise.
Without --download nothing is fetched: the archive must already exist locally. With --download the
exact release URL is fetched (HTTPS only, to DIR/<file>.part), the size and SHA-256 are verified
before the file is renamed into place or used, and an already present verified file is reused.
The archive's three executables are checked against pinned SHA-256 values again before they are
copied into an image built FROM the digest-pinned official base image with no network access.
--analyser builds no image: it writes the release's own db-analyser to DIR/db-analyser, checked against
its pinned SHA-256 (`oracle.analyse.ANALYSERS`), for `--analyser` of the ledger state comparison. An image
keeps the base image's db-analyser, 11.1.3's, whatever its release.
"""
import argparse
from dataclasses import dataclass
import hashlib
import json
import os
from pathlib import Path, PurePosixPath
import shutil
import subprocess
import tarfile
import tempfile
import urllib.request

from devnet.util import data_dir
from oracle.analyse import ANALYSERS, GIVEN

BINARY_HASHES = {
    "cardano-node": "ee396604345cc07c7169391ef3f5364886d4b7fe0d539aff6919b470e7a336c3",
    "cardano-cli": "0ac45e874599fac4ee6ca4fd9602c0ddb9854a62be5f365dfa425eff9f4bd0ed",
    "cardano-testnet": "124e10b604f2653ce8e736f46da2b104aa17325e0f23034cb7dbb5f96f95b149",
}

BASE = "ghcr.io/intersectmbo/cardano-node@sha256:b863d5751bf691588995a8e12509057076e207270db65e88bb16bd543aaa9347"
ARCHIVE_SHA256 = "530fb99986fbdccc46f9ee0dd86cabb1393b015feac9173cb731d89fa748365f"
ARCHIVE_SIZE = 233694227
ARCHIVE_NAME = "cardano-node-11.1.3-linux-amd64.tar.gz"
ARCHIVE_URL = "https://github.com/IntersectMBO/cardano-node/releases/download/11.1.3/" + ARCHIVE_NAME


@dataclass(frozen=True)
class Release:
    """A pinned official release: the size and SHA-256 of its linux-amd64 archive (as its
    `cardano-node-<version>-sha256sums.txt` lists them) and of the three executables taken from it."""
    version: str
    archive_sha256: str
    archive_size: int
    binary_hashes: dict

    @property
    def archive_name(self):
        return f"cardano-node-{self.version}-linux-amd64.tar.gz"

    @property
    def archive_url(self):
        return f"https://github.com/IntersectMBO/cardano-node/releases/download/{self.version}/{self.archive_name}"

    @property
    def tag(self):
        return f"cardano-reference-{self.version}:local"


# BINARY_HASHES, BASE and the ARCHIVE_* constants are 11.1.3's, the release of the default reference build,
# which the nightly workflows build and the evidence packet records.
DEFAULT_RELEASE = "11.1.3"
RELEASES = {
    "11.1.3": Release("11.1.3", ARCHIVE_SHA256, ARCHIVE_SIZE, BINARY_HASHES),
    "11.2.1": Release(
        "11.2.1", "88276ed753f460ee876c03c305ad68de9e4a16945f7c741e08130bf296791174", 249149875, {
            "cardano-node": "e8e0e37c55b123f0b6a4487da64de60a46158d229dfa1a93f6e20ae04a49ac0b",
            "cardano-cli": "834e9f85dc239025e7d6f753ae41e30c032594fda05934d7bdba43ef52b0f253",
            "cardano-testnet": "929101ff9ba78582646b6d9b36e03a62b454a4ddbcc774ac14e4875d89f60b6f",
        }),
    "11.2.4": Release(
        "11.2.4", "fb69ec27ecf7ccaa9b44cdc0d4b3cc1e1a97898947b649a451faa9cd48ed5540", 249626569, {
            "cardano-node": "811e12bbc9bb035fa8f840d3fdab205abd53a2a46031a4eb05f434451f189ceb",
            "cardano-cli": "0771f329071435929266996d774da21c085e58cdbd24c0da43aaae047e0a81fb",
            "cardano-testnet": "aa5870fb8e50fc470ab941c68fb7871f087405fd1572be3aa0751a1969b30ce6",
        }),
    "12.0.0": Release(
        "12.0.0", "09d1824f97604147b648f9d5f846e66c3b6bb063fd5d12c9dd3e26ef8ed28830", 266462815, {
            "cardano-node": "c47f8679677e4b11ced2c0d7b5e16701ada6bb8952983e56aebd73b55a00edb3",
            "cardano-cli": "e894e97c8bedacbef73d8d1bd8fc4dc9563a1f783abf9824d63b8ffcac6527cf",
            "cardano-testnet": "75b5027c3e00212bd6c2d4ffd13e6b0ff2efbfe8519f38c1b780ddefd5c9a0d6",
        }),
    "12.0.1": Release(
        "12.0.1", "8002969e54f19a620c94f31ae55d3d8d11a2de7c708500fdbb5dbd8d0ba2cce6", 266467673, {
            "cardano-node": "2a904da99c987fd2ac4f95b6979f3bca71083a5c99812b6e3414eb19bf1e8f79",
            "cardano-cli": "737678ff4dd2fa866a89c13f251d728e4fe6483f97c8d68bf7170a5a96e955ed",
            "cardano-testnet": "d4cfc5a2ccf685834d459536922dc5aa98e84593d6c012a87f721f10d7d09042",
        }),
}


def verify_archive(path, release=RELEASES[DEFAULT_RELEASE]):
    """Raise ValueError unless `path` has exactly the pinned size and SHA-256 of `release`."""
    if path.stat().st_size != release.archive_size:
        raise ValueError("official archive size mismatch")
    with path.open("rb") as stream:
        if hashlib.file_digest(stream, "sha256").hexdigest() != release.archive_sha256:
            raise ValueError("official archive checksum mismatch")


def analyser_hashes(release):
    """{file name: SHA-256} of the db-analyser that the archive of `release` supplies, for `extract_binaries`."""
    for analyser in ANALYSERS.values():
        if analyser.version == release.version and analyser.program == GIVEN:
            return {"db-analyser": analyser.sha256}
    raise ValueError(f"no db-analyser is pinned for the archive of {release.version}")


def extract_binaries(archive_path, hashes, directory):
    """Write the executables named in `hashes` from the archive into `directory`, each checked against its SHA-256.
    Raise ValueError on an unsafe member path, a missing or duplicated executable, or an unexpected one."""
    with tarfile.open(archive_path) as archive:
        members = archive.getmembers()
        if any(PurePosixPath(m.name).is_absolute() or ".." in PurePosixPath(m.name).parts
               or "\\" in m.name for m in members):
            raise ValueError("unsafe archive path")
        for name, expected in hashes.items():
            selected = [m for m in members if PurePosixPath(m.name).name == name and m.isfile()]
            if len(selected) != 1:
                raise ValueError("missing/duplicate binary: " + name)
            data = archive.extractfile(selected[0]).read()
            if hashlib.sha256(data).hexdigest() != expected:
                raise ValueError("unexpected official binary: " + name)
            # beside the target and then in its place: a link there is replaced, not followed, and no part is seen
            with tempfile.NamedTemporaryFile(dir=directory, prefix=f".{name}.", delete=False) as partial:
                written = Path(partial.name)
                try:
                    partial.write(data)
                    partial.close()
                    written.chmod(0o755)
                    written.replace(directory / name)
                except BaseException:
                    written.unlink(missing_ok=True)
                    raise


def download_archive(directory, release=RELEASES[DEFAULT_RELEASE]):
    """Fetch the pinned URL of `release` into `directory` and return the verified archive path (reused when
    present)."""
    target = directory / release.archive_name
    directory.mkdir(parents=True, exist_ok=True)
    if target.exists():
        try:
            verify_archive(target, release)
            return target
        except ValueError:
            target.unlink()
    partial = directory / (release.archive_name + ".part")
    request = urllib.request.Request(release.archive_url, headers={"User-Agent": "scarab"})
    with urllib.request.urlopen(request, timeout=60) as response, partial.open("wb") as out:
        if not response.geturl().startswith("https://"):
            raise ValueError("download left HTTPS: " + response.geturl())
        shutil.copyfileobj(response, out, 1 << 20)
    try:
        verify_archive(partial, release)
    except ValueError:
        partial.unlink()
        raise
    partial.rename(target)
    return target


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("archive", type=Path, nargs="?", help="already downloaded official archive")
    parser.add_argument("--release", choices=sorted(RELEASES), default=DEFAULT_RELEASE,
                        help=f"the pinned release to build (default {DEFAULT_RELEASE})")
    parser.add_argument("--tag", help="the image name (default cardano-reference-<release>:local)")
    parser.add_argument("--download", action="store_true",
                        help="fetch the pinned official URL and verify size and SHA-256 before use")
    parser.add_argument("--download-dir", type=Path,
                        default=data_dir() / "release",
                        help="where --download stores the archive (default ${SCARAB_DATA_DIR:-/tmp/scarab}/release)")
    parser.add_argument("--pull-base", action="store_true", help="docker pull the digest-pinned base image first")
    parser.add_argument("--analyser", type=Path, metavar="DIR",
                        help="write the release's db-analyser to DIR and build no image")
    args = parser.parse_args()
    if args.download == (args.archive is not None):
        parser.error("give either an archive path or --download")
    release = RELEASES[args.release]
    if args.analyser is not None:
        hashes = analyser_hashes(release)
        archive_path = download_archive(args.download_dir, release) if args.download else args.archive
        verify_archive(archive_path, release)
        args.analyser.mkdir(parents=True, exist_ok=True)
        extract_binaries(archive_path, hashes, args.analyser)
        print(args.analyser / "db-analyser")
        return
    tag = args.tag or release.tag
    context = json.loads(subprocess.check_output(["docker", "context", "inspect"], text=True))[0]
    if os.environ.get("DOCKER_HOST") or os.environ.get("DOCKER_CONTEXT") or context["Endpoints"]["docker"]["Host"] not in (
            "unix:///var/run/docker.sock", "npipe:////./pipe/dockerDesktopLinuxEngine"):
        raise ValueError("explicit local Docker context without overrides required")
    if subprocess.check_output(["docker", "info", "--format", "{{.OSType}}"], text=True).strip() != "linux":
        raise ValueError("Linux containers required")
    if args.pull_base:
        subprocess.run(["docker", "pull", BASE], check=True)
    subprocess.run(["docker", "image", "inspect", BASE], check=True, stdout=subprocess.DEVNULL)
    archive_path = download_archive(args.download_dir, release) if args.download else args.archive
    verify_archive(archive_path, release)
    with tempfile.TemporaryDirectory(prefix="cardano-reference-build-") as work:
        root = Path(work)
        (root / "bin").mkdir()
        extract_binaries(archive_path, release.binary_hashes, root / "bin")
        (root / "Dockerfile").write_text("FROM " + BASE +
            '\nCOPY bin/ /opt/reference/bin/\nENV PATH="/opt/reference/bin:${PATH}"\nENTRYPOINT []\n')
        subprocess.run(["docker", "build", "--pull=false", "--network=none", "-t", tag, work], check=True)
    subprocess.run(["docker", "image", "inspect", tag, "--format", "{{.Id}}"], check=True)


if __name__ == "__main__":
    main()
