#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Install the tested JDK on a GitHub-hosted runner, from Temurin's own release on GitHub.

    python3 scripts/ci_jdk.py

The workflows that run sbt on the runner itself call this; the others build in `docker/jdk.Dockerfile`'s image, which
has the same release (`scripts/tests/test_ci_jdk.py` compares the two). The archive is pinned by URL, size and
SHA-256, so nothing asks Adoptium's API where it is: that API, through which `actions/setup-java` finds a Temurin
JDK, can be offline while the release itself is there. A failed download is tried again, `ATTEMPTS` times in all; an
archive that is not the pinned one is refused at once and nothing is installed.

It is read once: the bytes whose digest is checked are the bytes extracted. They go to `HOME`, owned by root and
writable by nobody else, as in the release container and the Nix store: `ScalusNativeCrypto` refuses a
`sun.boot.library.path` with a directory the user could change (ADR 0020), and the positive start-up tests need one it
accepts. `JAVA_HOME` and the `bin` directory are then set for the job's later steps through `$GITHUB_ENV` and
`$GITHUB_PATH`. It needs `sudo` without a password, and replaces what `HOME` holds, so it runs only under GitHub Actions.
"""
from __future__ import annotations

from collections.abc import Callable
import hashlib
import http.client
import os
from pathlib import Path
import subprocess
import sys
import time
import urllib.error
import urllib.request

from sodium_oracle import HttpsRedirects

VERSION = "25.0.4.1"
BUILD = "1"
ARCHIVE_URL = (f"https://github.com/adoptium/temurin25-binaries/releases/download/jdk-{VERSION}%2B{BUILD}/"
               f"OpenJDK25U-jdk_x64_linux_hotspot_{VERSION}_{BUILD}.tar.gz")
ARCHIVE_SIZE = 141329719
ARCHIVE_SHA256 = "dbb698396d478e7fa2b1e50f4103324b2a99b90569ee27c33f2261f9215cf41e"
HOME = "/usr/lib/jvm/temurin-25"
ATTEMPTS = 3
PAUSE_SECONDS = 10


def verify(data: bytes) -> None:
    """Raise ValueError unless the archive's bytes have exactly the pinned size and SHA-256."""
    if len(data) != ARCHIVE_SIZE:
        raise ValueError(f"JDK archive has {len(data)} bytes, not {ARCHIVE_SIZE}")
    digest = hashlib.sha256(data).hexdigest()
    if digest != ARCHIVE_SHA256:
        raise ValueError(f"JDK archive has SHA-256 {digest}, not {ARCHIVE_SHA256}")


def fetch(opener: urllib.request.OpenerDirector) -> bytes:
    """The URL's body, at most one byte more than the pinned size; IncompleteRead when the connection ends early."""
    request = urllib.request.Request(ARCHIVE_URL, headers={"User-Agent": "scarab"})
    with opener.open(request, timeout=60) as response:
        data = response.read(ARCHIVE_SIZE + 1)
        length = response.headers.get("Content-Length")
    if length is not None and len(data) < min(int(length), ARCHIVE_SIZE + 1):
        raise http.client.IncompleteRead(data, int(length) - len(data))
    return data


def download(opener: urllib.request.OpenerDirector | None = None, pause: Callable[[float], None] = time.sleep) -> bytes:
    """The verified archive's bytes. Only a failure of the network or the server is tried again."""
    opener = opener or urllib.request.build_opener(HttpsRedirects())
    for attempt in range(1, ATTEMPTS + 1):
        try:
            data = fetch(opener)
            break
        except (OSError, http.client.HTTPException) as error:
            if attempt == ATTEMPTS:
                raise
            print(f"attempt {attempt} of {ATTEMPTS} failed: {error!r}", file=sys.stderr)
            pause(PAUSE_SECONDS)
    verify(data)
    return data


def install(data: bytes, run: Callable[..., object] = subprocess.run) -> None:
    """Extract the archive into an empty `HOME` as root: its files belong to root, and the umask takes the write
    permission of everyone else. The parent, which the runner's image leaves writable by all, becomes root's first, so
    that nobody else can put anything at `HOME` between its removal and its creation."""
    verify(data)
    directory = ["sudo", "install", "-d", "-o", "root", "-g", "root", "-m", "0755"]
    run([*directory, str(Path(HOME).parent)], check=True)
    run(["sudo", "rm", "-rf", HOME], check=True)
    run([*directory, HOME], check=True)
    run(["sudo", "sh", "-c", 'umask 022 && exec tar -xz --strip-components=1 --no-same-owner --no-same-permissions '
         '-f - -C "$1"', "sh", HOME], input=data, check=True)


def main() -> int:
    if os.environ.get("GITHUB_ACTIONS") != "true":
        print("ci_jdk.py installs into the system and runs only under GitHub Actions", file=sys.stderr)
        return 2
    install(download())
    subprocess.run([f"{HOME}/bin/java", "-version"], check=True)
    with open(os.environ["GITHUB_ENV"], "a", encoding="utf-8") as env:
        env.write(f"JAVA_HOME={HOME}\n")
    with open(os.environ["GITHUB_PATH"], "a", encoding="utf-8") as path:
        path.write(f"{HOME}/bin\n")
    return 0


if __name__ == "__main__":
    sys.exit(main())
