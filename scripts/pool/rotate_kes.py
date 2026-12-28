#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Rotate the KES key and operational certificate of a Scarab block producer, unattended (H2a, #116).

Run on a timer (see `rotate-kes.service` and `rotate-kes.timer`). Each run asks the node, through its
local socket, where the chain is and which issue counter the pool has on the chain; when the
operational certificate in use has `--threshold` KES periods or fewer left it

  1. generates a KES key pair and issues a certificate for it with the cold key (`cardano-cli`, in the
     `--cli-image` container; the cold key is mounted into that container only and never into the
     node's),
  2. checks the certificate (it names the new key, the counter and the start period are the ones meant),
  3. puts the pair in a new generation directory and switches the `current` link to it with one atomic
     rename, so a restart at any moment sees either the old pair or the new pair, never a mixture,
  4. sends SIGHUP to the node (`docker kill -s HUP`, or `--signal-command`) and waits for the log event that
     shows it took the new credentials (`kesReloaded` with the new counter and start period, and no later event
     that puts it in doubt),
  5. overwrites the old generation's key files and removes them.

The key directory (`--key-dir`, the directory the node mounts) looks like

    current -> gen-000003-00000120        a relative link; the node reads kes.skey and node.cert through it
    gen-000003-00000120/{kes.skey,node.cert}
    rotation.json                         the one rotation that is not confirmed, while there is one

and the node runs with `--kes-skey <dir>/current/kes.skey --opcert <dir>/current/node.cert`. The node
writes its evolved KES key back into the generation it read.

Safe to run again after a crash at any step. A rotation is recorded in `rotation.json` before its generation is moved
into place, and only the node's confirmation ends it: the previous generation is erased then, and no generation is
before, nor one that no record names. Until then every run offers the same pair again, after moving it into place if the
run that recorded it did not, and none issues another. A refused reload puts the link back to the previous pair and keeps
the new one, which the node may have taken after an earlier signal and forged with. What the driver cannot tell it leaves
to the operator (docs/running/forging.md, "Settling a rotation by hand").

Exit status: 0 nothing to do or rotated; 1 the node refused the new credentials (link restored, new pair kept and
offered again by the next run); 2 not confirmed in time, or not to be decided here (both pairs kept; the message says
what to do); 3 the node's socket does not answer
(nothing changed); 4 the configuration or the key directory is wrong (the link was not moved; a pair that was already
recorded is kept for the next run).

Options are command-line flags or `ROTATE_KES_<FLAG>` variables (`--key-dir` is `ROTATE_KES_KEY_DIR`); an
`--env-file` of `NAME=value` lines (systemd's `EnvironmentFile` format) supplies them too. Python 3
standard library only.
"""
import argparse
import contextlib
import dataclasses
import datetime
import errno
import fcntl
import hashlib
import json
import os
import pathlib
import re
import secrets
import shlex
import stat
import subprocess
import sys
import time

# The image that is given the cold key. The digest is what runs, the tag is for the reader; the tag had this digest at
# the registry on 2026-12-28, and docker/devnet pins the same one.
CLI_IMAGE = ("ghcr.io/intersectmbo/cardano-node:11.1.3"
             "@sha256:c526d01a6d5c866a05109f0e79cca6a4c0e90fd359f846cc983a788f320bf570")

EXIT_OK, EXIT_REFUSED, EXIT_UNCONFIRMED, EXIT_NODE_DOWN, EXIT_CONFIG = 0, 1, 2, 3, 4


class RotationError(Exception):
    """A failure with the exit status it ends the run with."""

    def __init__(self, status, message):
        super().__init__(message)
        self.status = status


class Unusable(RotationError):
    """What stands under a file's name is not a file to read: a fact about it, unlike an error in reading it."""


# what a missing, unreadable or malformed file, a missing `docker` or a full disk raises
EXPECTED = (OSError, ValueError, LookupError, TypeError, RecursionError)


@contextlib.contextmanager
def failing_as(status):
    """Ends the run with `status` for an expected failure. Python's own status for one is 1, which says that the node
    refused the new pair and the previous one is back."""
    try:
        yield
    except EXPECTED as error:
        raise RotationError(status, f"{type(error).__name__}: {error}") from error


# ---------------------------------------------------------------- reading what cardano-cli writes

def envelope_bytes(text):
    """The CBOR bytes of a `cardano-cli` text envelope."""
    return bytes.fromhex(json.loads(text)["cborHex"])


def _head(b, i):
    """(major type, argument, next index) of the CBOR item head at `i`."""
    major, info = b[i] >> 5, b[i] & 31
    if info < 24:
        return major, info, i + 1
    width = {24: 1, 25: 2, 26: 4, 27: 8}[info]
    return major, int.from_bytes(b[i + 1:i + 1 + width], "big"), i + 1 + width


def _bytes_item(b, i):
    major, n, i = _head(b, i)
    if major != 2:
        raise ValueError("expected a byte string")
    return b[i:i + n], i + n


def _uint_item(b, i):
    major, n, i = _head(b, i)
    if major != 0:
        raise ValueError("expected an unsigned integer")
    return n, i


@dataclasses.dataclass(frozen=True)
class OpCert:
    hot_vkey: bytes
    counter: int
    start_period: int
    cold_vkey: bytes


def parse_opcert(text):
    """`[[hot vkey, counter, start period, signature], cold vkey]`, the `NodeOperationalCertificate` envelope."""
    b = envelope_bytes(text)
    major, n, i = _head(b, 0)
    if (major, n) != (4, 2):
        raise ValueError("expected [certificate, cold verification key]")
    major, n, i = _head(b, i)
    if (major, n) != (4, 4):
        raise ValueError("expected [hot vkey, counter, KES period, signature]")
    hot, i = _bytes_item(b, i)
    counter, i = _uint_item(b, i)
    start, i = _uint_item(b, i)
    _, i = _bytes_item(b, i)
    cold, i = _bytes_item(b, i)
    return OpCert(hot, counter, start, cold)


def parse_vkey(text):
    """The 32 bytes of a verification key envelope (`5820` and the key)."""
    return _bytes_item(envelope_bytes(text), 0)[0]


KES_KEY_BYTES = 608  # a signing key of Sum6KES, at any period


def skey_vkey(text):
    """The verification key of a KES signing key envelope; ValueError for one that is torn or overwritten. A Sum6KES key
    ends with the verification keys of its two halves, at every period, and its own is their hash (Sum6Key.scala)."""
    b = envelope_bytes(text)
    key, end = _bytes_item(b, 0)
    if len(key) != KES_KEY_BYTES or end != len(b):
        raise ValueError("expected a KES signing key")
    return hashlib.blake2b(key[-64:], digest_size=32).digest()


def json_in(text):
    """The JSON object in a command's output, which may start with check marks or other lines; None if there is none."""
    start = text.find("{")
    if start < 0:
        return None
    try:
        return json.JSONDecoder().raw_decode(text[start:])[0]
    except ValueError:
        return None


# ---------------------------------------------------------------- the decisions

def kes_period(slot, slots_per_kes_period):
    return slot // slots_per_kes_period


def periods_left(cert, period, max_evolutions):
    """KES periods the certificate is still good for, this one included (the node's `remainingKESPeriods`)."""
    return cert.start_period + max_evolutions - period


def next_counter(on_chain, local):
    """The counter of the new certificate. The chain accepts the pool's counter on the chain or one above; the
    node reloads the same. `on_chain` is None when the pool has no counter there yet (or the node could not say),
    then the last counter issued here (`local`, None for a pool never rotated here) stands in for it."""
    last = on_chain if on_chain is not None else (local if local is not None else 0)
    return last + 1


# ---------------------------------------------------------------- files

def fsync_dir(path):
    fd = os.open(path, os.O_RDONLY)
    try:
        os.fsync(fd)
    finally:
        os.close(fd)


def write_atomic(path, text, mode=0o600):
    """Write `text` to `path` through a temporary file in the same directory: all or nothing, on disk. Others write
    in these directories (the node in the key directory, other tools in the textfile collector's), so the temporary
    file has a name they cannot foresee and is made new, never opened through a link; a failed write removes it."""
    tmp = path.with_name(f".{path.name}.{secrets.token_hex(8)}.tmp")
    fd = os.open(tmp, os.O_WRONLY | os.O_CREAT | os.O_EXCL | os.O_NOFOLLOW, mode)
    try:
        try:
            write_all(fd, text.encode())
            os.fsync(fd)
        finally:
            os.close(fd)
        os.replace(tmp, path)
    except BaseException:
        tmp.unlink(missing_ok=True)
        raise
    fsync_dir(path.parent)


def write_all(fd, data):
    """Write all of `data` to `fd`: one `os.write` may take only a part of what it is given."""
    view = memoryview(data)
    while view:
        view = view[os.write(fd, view):]


# far above any file the driver reads here (a certificate is some 500 bytes, `rotation.json` some 100)
MAX_READ = 1 << 20


def read_regular(path, dir_fd=None, follow=False, limit=MAX_READ):
    """The text of a small regular file where the node, or another tool, can write; FileNotFoundError if there is none.
    A FIFO would hold the run for ever and a device has no end, so what was opened must be a regular file, of at most
    `limit` bytes (None: any size, for a log). `follow` is for a file the operator may have put behind a link."""
    try:
        fd = os.open(path, os.O_RDONLY | os.O_NONBLOCK | (0 if follow else os.O_NOFOLLOW), dir_fd=dir_fd)
    except FileNotFoundError:
        raise
    except OSError as error:
        kind = Unusable if error.errno in (errno.ELOOP, errno.ENXIO, errno.ENOTDIR) else RotationError
        raise kind(EXIT_CONFIG, f"{path} cannot be opened as a file: {error}") from error
    try:
        if not stat.S_ISREG(os.fstat(fd).st_mode):
            raise Unusable(EXIT_CONFIG, f"{path} is not a regular file")
        with os.fdopen(fd, "rb", closefd=False) as file:
            data = file.read(-1 if limit is None else limit + 1)
    finally:
        os.close(fd)
    if limit is not None and len(data) > limit:
        raise Unusable(EXIT_CONFIG, f"{path} is larger than {limit} bytes")
    return data.decode(errors="replace")


@contextlib.contextmanager
def directory(path, dir_fd=None, flags=0):
    """A descriptor of the directory `path`: what is named from it stays in it, whatever is renamed meanwhile."""
    fd = os.open(path, os.O_RDONLY | os.O_DIRECTORY | flags, dir_fd=dir_fd)
    try:
        yield fd
    finally:
        os.close(fd)


def is_entry(dir_fd, name, fd):
    """Whether the entry `name` of the directory `dir_fd` is the file or directory open as `fd`."""
    try:
        found = os.stat(name, dir_fd=dir_fd, follow_symlinks=False)
    except FileNotFoundError:
        return False
    return os.path.samestat(found, os.fstat(fd))


def is_there(path):
    """Whether there is an entry `path`, a link that leads nowhere included. An error in looking is raised:
    `os.path.lexists` would answer that nothing is there."""
    try:
        os.lstat(path)
    except FileNotFoundError:
        return False
    return True


def set_aside(dir_fd, name, key_fd=None):
    """Move an entry that is not as the driver made it, or stands where one of the driver's own was, to a name in the key
    directory `key_fd` (default: `dir_fd` is that) which no cleanup touches: neither erased nor followed. For the
    operator to look at."""
    aside = f".exchanged-{secrets.token_hex(8)}"
    try:
        os.rename(name, aside, src_dir_fd=dir_fd, dst_dir_fd=dir_fd if key_fd is None else key_fd)
    except FileNotFoundError:
        return
    say(step="warning", message=f"{name} is not as the driver made it: kept as {aside}. Look for a KES key in it, and "
                                f"remove it by hand")


def seal(dir_fd, name, mode):
    """Set the mode of the regular file `name` of the open directory `dir_fd`, never of a link's target, and force the
    file to disk: a generation is offered to the node, and the pair before it erased, only when it survives a power cut.

    `Path.chmod` follows a symbolic link, and the node can write where the driver stages a generation: a link put
    in a staged file's place would have the mode set on its target, the cold signing key included. The file is
    opened without following a link, from the descriptor of the directory, and must be a regular file with no other
    name: a hard link in its place is its target. A file cardano-cli has just written has one name.
    """
    try:
        fd = os.open(name, os.O_RDONLY | os.O_NOFOLLOW | os.O_NONBLOCK, dir_fd=dir_fd)
    except OSError as error:
        raise RotationError(EXIT_CONFIG, f"the staged {name} cannot be opened as a file: {error}") from error
    try:
        opened = os.fstat(fd)
        if not stat.S_ISREG(opened.st_mode):
            raise RotationError(EXIT_CONFIG, f"the staged {name} is not a regular file")
        if opened.st_nlink != 1:
            raise RotationError(EXIT_CONFIG, f"the staged {name} has another name (a hard link)")
        os.fchmod(fd, mode)
        os.fsync(fd)
    finally:
        os.close(fd)


def scrub(path):
    """Overwrite a file with zeros and remove it (best effort on a file system that keeps old blocks); a directory
    with all that is in it. The node writes in these directories, so nothing found there is followed: a symbolic
    link is removed, never written through, and only a regular file is overwritten. One that has another name (a hard
    link) is removed with a warning and not overwritten: the zeros would reach the file under its other name too. One
    larger than any key file is moved beside `path` instead: overwriting it could hold every run up."""
    try:
        parent = os.open(path.parent, os.O_RDONLY | os.O_DIRECTORY)
    except FileNotFoundError:
        return
    try:
        _scrub_at(parent, path.name, parent)
    finally:
        os.close(parent)


def _scrub_at(parent, name, key_fd):
    """`scrub` of the entry `name` of the open directory `parent`. Every step names its entry from a descriptor of
    the directory that holds it and refuses a link, so that an entry exchanged for a link meanwhile is not followed
    either (the open fails, and the run with it)."""
    try:
        found = os.stat(name, dir_fd=parent, follow_symlinks=False)
    except FileNotFoundError:
        return
    if stat.S_ISDIR(found.st_mode):
        fd = os.open(name, os.O_RDONLY | os.O_DIRECTORY | os.O_NOFOLLOW, dir_fd=parent)
        try:
            # the stage of a key first, and its removal forced: beside a key that is zeroed in part, the node would take
            # it for the key's successor, and it may be of an earlier period
            for child in sorted(os.listdir(fd), key=lambda name: (not name.endswith(".next"), name)):
                _scrub_at(fd, child, key_fd)
                if child.endswith(".next"):
                    os.fsync(fd)
        finally:
            os.close(fd)
        os.rmdir(name, dir_fd=parent)
        return
    _erase_file_at(parent, name, found, key_fd)


def _erase_file_at(parent, name, found, key_fd):
    """`_scrub_at` of an entry that is no directory; `found` is what a look at it found."""
    if stat.S_ISREG(found.st_mode) and found.st_nlink > 1:
        # looked at before the open: the file may be one this user cannot write, and its name is removed all the same
        say(step="warning", message=f"{name} has {found.st_nlink} names (hard links): this one is removed, and the "
                                    f"content, which the others still show, is not overwritten")
    elif stat.S_ISREG(found.st_mode) and found.st_size > MAX_READ:
        set_aside(parent, name, key_fd)
        return
    elif stat.S_ISREG(found.st_mode):
        try:
            # O_NONBLOCK: a FIFO put there since the look above fails the open instead of holding it for ever
            fd = os.open(name, os.O_WRONLY | os.O_NOFOLLOW | os.O_NONBLOCK, dir_fd=parent)
        except FileNotFoundError:
            return
        try:
            opened = os.fstat(fd)
            if stat.S_ISREG(opened.st_mode) and opened.st_nlink == 1:
                write_all(fd, bytes(min(opened.st_size, MAX_READ)))
                os.fsync(fd)
        finally:
            os.close(fd)
    os.unlink(name, dir_fd=parent)


# what cardano-cli, this driver and the node (the stage of a key it writes back) put in a generation or its staging
GENERATION_FILES = {"kes.skey", "kes.skey.next", "kes.vkey", "node.cert", "issue.counter", "READY"}


def erase_leftover(key_fd, name):
    """Erase the staging directory `name` that a stopped run left in the key directory `key_fd`. Its name alone does not
    make it the driver's: the node may have put another directory there while no run held the first. One that holds
    anything but the files of a generation, or a larger one than any of them, is kept whole, under another name, and so
    is a link or a file."""
    try:
        fd = os.open(name, os.O_RDONLY | os.O_DIRECTORY | os.O_NOFOLLOW, dir_fd=key_fd)
    except FileNotFoundError:
        return
    except OSError:
        set_aside(key_fd, name)
        return
    try:
        found = {child: os.stat(child, dir_fd=fd, follow_symlinks=False) for child in sorted(os.listdir(fd))}
        if found.keys() - GENERATION_FILES or any(
                stat.S_ISDIR(f.st_mode) or f.st_size > MAX_READ for f in found.values()):
            set_aside(key_fd, name)
            return
        for child, seen in found.items():
            _erase_file_at(fd, child, seen, key_fd)
    finally:
        os.close(fd)
    os.rmdir(name, dir_fd=key_fd)
    say(step="removed", path=name)


def generation_name(counter, period):
    return f"gen-{counter:06d}-{period:08d}"


def switch_link(key_dir, target):
    """Point `current` at the generation `target` (a name, so the link is the same inside the node's container) with
    one rename: the link is never missing and never points anywhere else."""
    tmp = key_dir / f".current.{secrets.token_hex(8)}.tmp"  # a new name: nothing has to be removed to make room for it
    os.symlink(target, tmp)
    try:
        os.replace(tmp, key_dir / "current")
    except BaseException:
        tmp.unlink(missing_ok=True)
        raise
    fsync_dir(key_dir)


# the driver's own entries of the key directory, none of them a generation
RESERVED = ("current", "rotation.json", "last-counter", ".lock")
RESERVED_PREFIXES = (".staging-", ".exchanged-", ".current.", ".node.cert.")


def is_generation_entry(name):
    """Whether `name` can be a generation of the key directory: one path component, not `.` or `..`, and none of the
    driver's own entries (the first generation has a name of the operator's choice). The node can write `current` and
    `rotation.json`, and the generations they name are overwritten and removed."""
    return isinstance(name, str) and name not in ("", ".", "..") and "/" not in name and "\0" not in name \
        and name not in RESERVED and not name.startswith(RESERVED_PREFIXES)


def current_generation(key_dir):
    link = key_dir / "current"
    if not link.is_symlink():
        raise RotationError(EXIT_CONFIG, f"{link} is not a symbolic link to a generation directory")
    target = os.readlink(link)
    if not is_generation_entry(target):
        raise RotationError(EXIT_CONFIG, f"{link} must point at a generation directory beside it by name, not at {target}")
    return target


def is_count(value):
    return isinstance(value, int) and not isinstance(value, bool) and value >= 0


def read_rotation(key_dir):
    """The recorded rotation, checked whole before anything is done with it; None if none is recorded."""
    path = key_dir / "rotation.json"
    try:
        rotation = json.loads(read_regular(path))
    except FileNotFoundError:
        return None
    except (ValueError, RecursionError) as error:
        raise RotationError(EXIT_CONFIG, f"{path} is not JSON: {error}") from error
    if not (isinstance(rotation, dict) and is_generation_entry(rotation.get("old"))
            and is_generation_entry(rotation.get("new"))):
        raise RotationError(EXIT_CONFIG, f"{path} does not name two generation directories beside it")
    counter, start = rotation.get("counter"), rotation.get("startPeriod")
    if not (is_count(counter) and is_count(start) and rotation["new"] == generation_name(counter, start)):
        raise RotationError(EXIT_CONFIG, f"{path} does not give the counter and the start period of {rotation['new']}")
    old = key_dir / rotation["old"]
    if is_there(old) and not old.is_dir():  # it is erased at the end; a stopped run may have done so already
        raise RotationError(EXIT_CONFIG, f"{path} names {rotation['old']}, which is not a directory")
    return rotation


def loadable(generation):
    """Whether the node can start with the pair in `generation`, as far as the driver looks: both files can be parsed, the
    key has its length, and its last 64 bytes, the verification keys of its halves, are those of the certificate's key.
    It does not check the rest of the key against them, nor the certificate's signature, window, counter or cold key (not
    even that one's length), nor the modes. So the node may refuse a pair this accepts, for example one whose key is
    damaged within (#2003).

    A stage (`.next`, beside the file that `kes.skey` leads to) counts only as the successor of a key file the node was
    erasing, by the rule of its recovery in KesFiles.scala: the key file is there, holds no key and has a zero byte,
    which the erasure writes and no envelope has. Beside any other damage the stage may be of an earlier period. An error
    in reading a file says nothing about the pair, and ends the run."""
    key_file = os.path.realpath(generation / "kes.skey")

    def read(path):
        return read_regular(path, follow=True)

    def held(text, parse):
        try:
            return parse(text)
        except (ValueError, LookupError, TypeError, RecursionError):
            return None

    try:
        cert, key = held(read(generation / "node.cert"), parse_opcert), read(key_file)
        hot = held(key, skey_vkey)
        if hot is None and "\0" in key:
            hot = held(read(key_file + ".next"), skey_vkey)
    except (FileNotFoundError, Unusable):
        return False
    return cert is not None and hot == cert.hot_vkey


# ---------------------------------------------------------------- the outside world

@dataclasses.dataclass
class Settings:
    key_dir: pathlib.Path
    cold_skey: pathlib.Path
    cold_vkey: pathlib.Path
    socket: pathlib.Path
    shelley_genesis: pathlib.Path
    testnet_magic: int | None
    container: str | None
    log_file: pathlib.Path | None
    signal_command: list
    cli_image: str
    user: str
    threshold: int
    confirm_timeout: float
    poll: float
    state_file: pathlib.Path
    metrics_file: pathlib.Path | None = None
    observed: dict = dataclasses.field(default_factory=dict)  # what this run saw: remaining, rotated, busy


class Cli:
    """`cardano-cli` in a container, with the mounts its caller names and no network. A query has the socket's
    directory and the key directory, both read-only; the commands of `generate` have the staging directory to write
    in, and of the cold key only the one file each reads, read-only: `new-counter` the verification key and
    `issue-op-cert`, the command that signs, the signing key. The cold key's directory is never mounted.
    `--pull=never` runs the image the local store has under `--cli-image`: a digest (the default) says which one that
    is, a tag does not."""

    def __init__(self, settings, runner=subprocess.run):
        self.s = settings
        self.runner = runner

    def run(self, args, mounts=(), check=True):
        command = ["docker", "run", "--rm", "--pull=never", "--network", "none", "--user", self.s.user,
                   "--entrypoint", "cardano-cli"]
        for host, inside, mode in mounts:
            command += ["-v", f"{host}:{inside}:{mode}"]
        command += [self.s.cli_image, "latest", *args]
        done = self.runner(command, capture_output=True, text=True)
        if check and done.returncode != 0:
            raise RotationError(EXIT_CONFIG, f"cardano-cli {' '.join(args[:2])} failed: {done.stderr.strip()[:300]}")
        return done

    def network(self):
        return ["--mainnet"] if self.s.testnet_magic is None else ["--testnet-magic", str(self.s.testnet_magic)]

    def query(self, args):
        """A `query` command against the node's socket; the finished process, whatever its status."""
        return self.run(["query", *args, *self.network(), "--socket-path", "/ipc/" + self.s.socket.name],
                        mounts=[(self.s.socket.parent, "/ipc", "ro"), (self.s.key_dir, "/keys", "ro")], check=False)


class Node:
    """The running node: its tip, its pool's counter, and the signal and the log that carry a reload."""

    def __init__(self, settings, cli, runner=subprocess.run):
        self.s = settings
        self.cli = cli
        self.runner = runner
        self.last = ""

    def last_error(self):
        """The first words of the last query's stderr (a missing image or a refused connection is told there)."""
        err = (self.last or "").strip()
        return f": {err[:200]}" if err else ""

    def tip(self):
        done = self.cli.query(["tip"])
        self.last = done.stderr
        return json_in(done.stdout) if done.returncode == 0 else None

    def on_chain_counter(self, cert_text):
        """The issue counter of the pool on the chain, as the node reports it; None if the node cannot say (the query is
        not served, or the pool has not made a block yet). `cert_text` is the certificate in use, as the driver read
        it. The query is given a copy in the key directory: the certificate of a first generation may be a link of the
        operator's to a file the container does not see, and the counter would then silently be a guess."""
        copy = self.s.key_dir / f".node.cert.{secrets.token_hex(8)}.tmp"
        try:
            write_atomic(copy, cert_text, mode=0o644)
            done = self.cli.query(["kes-period-info", "--op-cert-file", f"/keys/{copy.name}", "--output-json"])
        finally:
            copy.unlink(missing_ok=True)
        info = json_in(done.stdout)
        return info.get("qKesNodeStateOperationalCertificateNumber") if isinstance(info, dict) else None

    def hangup(self):
        if self.s.signal_command:
            command = self.s.signal_command
        elif self.s.container:
            command = ["docker", "kill", "-s", "HUP", self.s.container]
        else:
            raise RotationError(EXIT_CONFIG, "neither --container nor --signal-command says how to signal the node")
        done = self.runner(command, capture_output=True, text=True)
        if done.returncode != 0:
            raise RotationError(EXIT_NODE_DOWN, f"signalling the node failed: {done.stderr.strip()[:200]}")

    def log_lines(self, since):
        """The node's JSON log lines from `since` (an ISO-8601 UTC time) on, in the order of their times: `docker logs`
        gives two streams. A log that cannot be read is an error, not a log without lines."""
        if self.s.log_file:
            text = read_regular(self.s.log_file, follow=True, limit=None)
        else:
            done = self.runner(["docker", "logs", "--since", since, self.s.container],
                               capture_output=True, text=True)
            if done.returncode != 0:
                raise RotationError(EXIT_UNCONFIRMED, f"`docker logs` failed: {done.stderr.strip()[-200:]}")
            text = done.stdout + "\n" + done.stderr
        lines = []
        for raw in text.splitlines():
            try:
                event = json.loads(raw)
            except ValueError:
                continue
            if isinstance(event, dict) and instant(event.get("at")) >= instant(since):
                lines.append(event)
        return sorted(lines, key=lambda event: instant(event["at"]))


def utc_now():
    """The time as the node writes it, with all the decimals the clock has: a cutoff cut short would let earlier lines
    in."""
    seconds, nanos = divmod(time.time_ns(), 10**9)
    return f"{datetime.datetime.fromtimestamp(seconds, datetime.timezone.utc):%Y-%m-%dT%H:%M:%S}.{nanos:09d}Z"


def instant(at):
    """An ISO-8601 UTC time in a form that compares as text: the node writes as many decimals as a time needs, so that
    `12:00:00Z` sorts after `12:00:00.5Z`. Empty, which is before any time, for anything else."""
    parts = re.fullmatch(r"(\d{4}-\d\d-\d\dT\d\d:\d\d:\d\d)(?:\.(\d{1,9}))?Z", at) if isinstance(at, str) else None
    return f"{parts[1]}.{parts[2] or '':0<9}" if parts else ""


def is_credential_event(event):
    """Whether `event` tells which credentials the node has: a reload that ended, a start, forging switched off."""
    return event.get("event") in ("kesReloaded", "kesReloadRefused", "forgeStarted") \
        or (event.get("event") == "blockForgingUpdate" and event.get("enabled") != "EnabledBlockForging")


def confirmation(events, counter, start):
    """What the last credential event says about the new pair: 'taken', 'refused' or None (nothing yet). A node that
    started again (`forgeStarted`) or stopped forging after it took the pair has yet to answer a signal: a start names
    credentials read before it, and does not check their counter. A line names a counter and a start period, not a key
    or a signal, so an answer to an earlier signal that is logged after this one passes for the answer to it (#2003)."""
    last = next(filter(is_credential_event, reversed(events)), {})
    if last.get("event") == "kesReloadRefused":
        return "refused"
    if last.get("event") == "kesReloaded" and (last.get("opCertCounter"), last.get("kesStart")) == (counter, start):
        return "taken"
    return None


# ---------------------------------------------------------------- the rotation

def say(**fields):
    print(json.dumps(fields, sort_keys=True), flush=True)


def read_local_counter(s):
    """The last counter issued here, None if none is noted. Only for a run the node did not tell the chain's: a file
    that cannot be read then ends the run, with the file named, and is no obstacle to any other."""
    try:
        return int(read_regular(s.state_file, follow=True).split()[0])
    except FileNotFoundError:
        return None
    except (ValueError, IndexError):
        raise RotationError(EXIT_CONFIG, f"{s.state_file} does not hold a counter, and the node did not report the "
                                         f"pool's: write the last counter issued in it, or remove it") from None


def generate(s, cli, key_dir, old, counter, period):
    """Build the generation of `counter` and `period` in a staging directory, record its rotation from `old`, and move it
    into place; returns the record."""
    name = generation_name(counter, period)
    with directory(key_dir) as key_fd:
        if is_there(key_dir / name):
            raise RotationError(EXIT_CONFIG, f"{name} is there and no recorded rotation names it. See first whether a "
                                             f"credential path in use leads into it (`realpath` of the files in "
                                             f"{key_dir / 'current'}). If one does, leave it: a run in the next KES period "
                                             f"issues under another name. If none does, move it out of {key_dir} and run "
                                             f"again")
        for key in (s.cold_skey, s.cold_vkey):
            if not key.is_file():  # `docker run -v` would make a directory of a path that is not there
                raise RotationError(EXIT_CONFIG, f"the cold key file {key} is not there (or is not a file)")
        staging = key_dir / f".staging-{name}"
        try:
            erase_leftover(key_fd, staging.name)
            staging.mkdir(mode=0o700)
            with directory(staging.name, key_fd, os.O_NOFOLLOW) as staging_fd:
                if os.listdir(staging_fd):  # not the one just made
                    set_aside(key_fd, staging.name)
                    raise RotationError(EXIT_CONFIG, f"{staging} was exchanged for something else as it was made")
                try:
                    cert = stage(s, cli, staging, key_fd, staging_fd, counter, period)
                except BaseException:
                    # wherever the node may have moved the directory: a new key, and perhaps its certificate, are in it
                    for child in sorted(os.listdir(staging_fd)):
                        _scrub_at(staging_fd, child, key_fd)
                    if is_entry(key_fd, staging.name, staging_fd):
                        os.rmdir(staging.name, dir_fd=key_fd)  # empty now, and never more than an empty directory
                    else:
                        set_aside(key_fd, staging.name)
                    raise
                # Recorded before it is moved into place: a generation without a record is then never one this driver put
                # there. From here on nothing erases the pair, whatever fails: the next run goes on with it.
                rotation = {"old": old, "new": name, "counter": cert.counter, "startPeriod": cert.start_period}
                write_atomic(key_dir / "rotation.json", json.dumps(rotation))
                publish(key_fd, staging_fd, name)
                return rotation
        except BaseException as error:
            if isinstance(error, OSError):
                raise RotationError(EXIT_CONFIG, f"staging {name} failed: {error}") from error
            raise


def publish(key_fd, staging_fd, name):
    """Move the complete staging directory of `name`, open as `staging_fd`, into place in the key directory `key_fd`."""
    os.rename(f".staging-{name}", name, src_dir_fd=key_fd, dst_dir_fd=key_fd)
    if not is_entry(key_fd, name, staging_fd):
        set_aside(key_fd, name)
        raise RotationError(EXIT_CONFIG, f"the staging directory of {name} was exchanged for something else while it was "
                                         f"moved into place")
    os.fsync(key_fd)


def publish_recorded(key_dir, rotation):
    """Finish what a run stopped after it had recorded `rotation`: move its pair into place, if the staging directory is
    there and holds it whole. Whether it did."""
    staging = key_dir / f".staging-{rotation['new']}"
    try:
        with directory(key_dir) as key_fd, directory(staging.name, key_fd, os.O_NOFOLLOW) as staging_fd:
            if not (is_there(staging / "READY") and loadable(staging)):
                return False
            cert = parse_opcert(read_regular("node.cert", staging_fd))
            if (cert.counter, cert.start_period) != (rotation["counter"], rotation["startPeriod"]):
                return False
            publish(key_fd, staging_fd, rotation["new"])
            return True
    except (FileNotFoundError, NotADirectoryError):
        return False


def stage(s, cli, staging, key_fd, staging_fd, counter, period):
    """The work of `generate` in the open directory `staging_fd`, the entry `staging` of the key directory `key_fd`: a
    complete pair, forced to disk; returns its OpCert.

    The node can rename that entry and put a link in its place, so the driver names what it reads, removes and
    completes from the descriptors. `docker run -v` takes a path only: the entry is compared with the descriptor
    before and after each command, which finds an exchange but cannot prevent one while the container starts."""
    def unchanged():
        if not is_entry(key_fd, staging.name, staging_fd):
            raise RotationError(EXIT_CONFIG, f"{staging} was exchanged for something else while it was in use")

    def cardano_cli(args, mounts=()):
        unchanged()
        cli.run(args, mounts=[(staging, "/work", "rw"), *mounts])
        unchanged()

    cardano_cli(["node", "key-gen-KES", "--verification-key-file", "/work/kes.vkey",
                 "--signing-key-file", "/work/kes.skey"])
    cardano_cli(["node", "new-counter", "--cold-verification-key-file", "/cold/cold.vkey",
                 "--counter-value", str(counter), "--operational-certificate-issue-counter-file", "/work/issue.counter"],
                [(s.cold_vkey, "/cold/cold.vkey", "ro")])
    cardano_cli(["node", "issue-op-cert", "--kes-verification-key-file", "/work/kes.vkey",
                 "--cold-signing-key-file", "/cold/cold.skey",
                 "--operational-certificate-issue-counter-file", "/work/issue.counter",
                 "--kes-period", str(period), "--out-file", "/work/node.cert"],
                [(s.cold_skey, "/cold/cold.skey", "ro")])
    cert = parse_opcert(read_regular("node.cert", staging_fd))
    hot = parse_vkey(read_regular("kes.vkey", staging_fd))
    cold = parse_vkey(s.cold_vkey.read_text())
    problems = [p for ok, p in ((cert.hot_vkey == hot, "the certificate names another KES key"),
                                (cert.counter == counter, f"the counter is {cert.counter}, not {counter}"),
                                (cert.start_period == period, f"the start period is {cert.start_period}"),
                                (cert.cold_vkey == cold, "the certificate carries another cold key")) if not ok]
    if problems:
        raise RotationError(EXIT_CONFIG, "the new certificate is wrong: " + "; ".join(problems))
    for leftover in ("kes.vkey", "issue.counter"):
        os.unlink(leftover, dir_fd=staging_fd)
    seal(staging_fd, "kes.skey", 0o600)
    seal(staging_fd, "node.cert", 0o644)
    ready = os.open("READY", os.O_WRONLY | os.O_CREAT | os.O_EXCL | os.O_NOFOLLOW, 0o600, dir_fd=staging_fd)
    try:
        os.fsync(ready)
    finally:
        os.close(ready)
    os.fsync(staging_fd)
    unchanged()
    return cert


BY_HAND = 'docs/running/forging.md, "Settling a rotation by hand"'


def finish(s, node, key_dir, rotation):
    """Offer the recorded pair to the node, and erase the previous one when it has taken it; False if there is no such
    pair, and the record is dropped. Whatever else happens leaves both pairs and the record, for the next run to offer the
    pair again, and has the status that says so."""
    try:
        with failing_as(EXIT_UNCONFIRMED):
            return settle(s, node, key_dir, rotation)
    except RotationError as error:
        if error.status in (EXIT_REFUSED, EXIT_UNCONFIRMED):
            raise
        raise RotationError(EXIT_UNCONFIRMED, f"{error}; the rotation is not finished: run again") from error


def settle(s, node, key_dir, rotation):
    old, new = rotation["old"], rotation["new"]
    if current_generation(key_dir) not in (old, new):
        raise RotationError(EXIT_UNCONFIRMED, f"`current` names neither {old} nor {new}, the pairs of the rotation that "
                                              f"is not finished, and was left as it is: {BY_HAND}")
    if not is_there(key_dir / new) and not publish_recorded(key_dir, rotation):
        # an earlier version erased it, or it was moved away: there is nothing to offer
        if not go_back(node, key_dir, old, new):
            raise RotationError(EXIT_UNCONFIRMED, f"the new pair {new} is not there, and the node cannot load {old}: {BY_HAND}")
        (key_dir / "rotation.json").unlink()
        fsync_dir(key_dir)
        say(step="warning", message=f"the recorded pair {new} is not there: its record is dropped, and {old} is offered "
                                    f"to the node again")
        return False
    if not loadable(key_dir / new):
        back = go_back(node, key_dir, old, new)
        raise RotationError(EXIT_UNCONFIRMED, f"the node cannot load the new pair {new}: a file of it is missing or "
                                              f"damaged, or its key is not the certificate's. {where(back, old)}. Nothing was erased: {BY_HAND}")
    if current_generation(key_dir) != new:
        switch_link(key_dir, new)
    before = node.log_lines(utc_now())  # nothing, unless the clock was set back
    since = utc_now()  # after that read, which may take long: a line it did not see yet may be older than the signal
    node.hangup()
    say(step="signalled", counter=rotation["counter"], generation=new)
    deadline = time.monotonic() + s.confirm_timeout
    verdict, events = None, []
    while verdict is None and time.monotonic() < deadline:
        time.sleep(s.poll)
        events = [event for event in node.log_lines(since) if event not in before]
        verdict = confirmation(events, rotation["counter"], rotation["startPeriod"])
    if verdict == "refused":
        why = next(e for e in reversed(events) if e.get("event") == "kesReloadRefused")
        back = go_back(node, key_dir, old, new)
        raise RotationError(EXIT_REFUSED if back else EXIT_UNCONFIRMED,
                            f"the node refused the new pair {new} ({why.get('kind')}: {why.get('message')}). "
                            f"{where(back, old)}. The new one is kept, and the next run offers it again. If it is refused "
                            f"for good (Expired, or a Counter the chain has passed): {BY_HAND}")
    if verdict is None:
        raise RotationError(EXIT_UNCONFIRMED, f"no kesReloaded with counter {rotation['counter']} as the node's last word "
                                              f"on its credentials within {s.confirm_timeout:.0f} s; run again to finish")
    if current_generation(key_dir) != new:
        raise RotationError(EXIT_UNCONFIRMED, f"`current` was moved from {new} meanwhile; nothing was erased")
    if old != new:
        fsync_dir(key_dir)  # a run stopped after it moved the link may not have forced that to disk
        scrub(key_dir / old)
    (key_dir / "rotation.json").unlink()
    fsync_dir(key_dir)
    try:
        write_atomic(s.state_file, f"{rotation['counter']}\n")
    except OSError as error:  # the rotation is done, and the certificate in use has the counter too
        say(step="warning", message=f"could not note the last counter in {s.state_file}: {error}")
    say(step="confirmed", counter=rotation["counter"], generation=new)
    return True


def go_back(node, key_dir, old, new):
    """Point `current` at the previous pair and signal the node; False, with nothing done, if the node cannot load that
    pair either. The signal is sent even if the link is there already: a stopped run may not have sent it."""
    if old == new or not loadable(key_dir / old):
        return False
    if current_generation(key_dir) != old:
        switch_link(key_dir, old)
    node.hangup()
    return True


def where(back, old):
    return f"The previous pair {old} is back in place" if back else f"`current` was left as it is, for want of {old}"


def clean_leftovers(key_dir, current):
    """With no rotation recorded: erase the staging directories and temporary names of a stopped run. A generation that is
    not in use is none of them, whoever put it there, and is only named: an operator's link may need it, or a fork."""
    with directory(key_dir) as key_fd:
        for child in sorted(key_dir.iterdir()):
            if child.name.startswith((".current.", ".node.cert.")) and child.name.endswith(".tmp") \
                    and (child.is_symlink() or child.is_file()):
                child.unlink()  # a link not yet moved, or the copy of a certificate for a query
            elif child.name.startswith(".staging-") and child.is_dir() and not child.is_symlink():
                erase_leftover(key_fd, child.name)
            elif child.name.startswith("gen-") and child.name != current:
                say(step="warning", message=f"{child.name} is not in use and no recorded rotation names it: kept. Remove "
                                            f"it by hand when nothing needs its key")


def run(s, cli=None, node=None):
    key_dir = s.key_dir
    if not key_dir.is_dir():
        raise RotationError(EXIT_CONFIG, f"{key_dir} is not a directory")
    try:
        # never through a link and never truncating: the node writes in this directory. O_NONBLOCK: a FIFO of that name
        # fails the open instead of holding it for ever. 0o666 less the umask is the mode `open(..., "w")` made it with
        lock_fd = os.open(key_dir / ".lock", os.O_WRONLY | os.O_CREAT | os.O_NOFOLLOW | os.O_NONBLOCK, 0o666)
    except OSError as e:
        raise RotationError(EXIT_CONFIG, f"cannot open the lock file {key_dir / '.lock'}: {e}") from e
    with os.fdopen(lock_fd, "w") as lock:  # one run at a time
        if not stat.S_ISREG(os.fstat(lock.fileno()).st_mode):  # a FIFO the node holds open for reading does open
            raise RotationError(EXIT_CONFIG, f"the lock file {key_dir / '.lock'} is not a regular file")
        try:
            fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
        except BlockingIOError:
            say(step="busy", message="another run holds the lock")
            s.observed["busy"] = True
            return EXIT_OK
        except OSError as e:
            raise RotationError(EXIT_CONFIG, f"cannot lock {key_dir / '.lock'}: {e}") from e
        with failing_as(EXIT_CONFIG):
            return rotate(s, cli or Cli(s), node)


def rotate(s, cli, node):
    key_dir = s.key_dir
    node = node or Node(s, cli)
    if s.testnet_magic is None and s.cold_skey.exists():
        say(step="warning", message=f"this run is for mainnet (no --testnet-magic) and the cold signing key is online, "
                                    f"at {s.cold_skey}: a mainnet pool keeps it offline and issues the certificate by "
                                    f"hand. Here it is read by the image {s.cli_image}"
                                    + ("" if "@sha256:" in s.cli_image else
                                       ", whatever the local store holds under that name: name it by digest"))
    current = current_generation(key_dir)
    # a rotation that was not confirmed is finished first, and no other is begun
    rotation = read_rotation(key_dir)
    if rotation:
        say(step="resuming", rotation=rotation)
        if finish(s, node, key_dir, rotation):
            s.observed["rotated"] = True
            return EXIT_OK
        current = current_generation(key_dir)
    if not (key_dir / current).is_dir():
        raise RotationError(EXIT_CONFIG, f"{key_dir / 'current'} points at {current}, which does not exist")
    clean_leftovers(key_dir, current)
    genesis = json.loads(s.shelley_genesis.read_text())
    per_period, max_evolutions = genesis["slotsPerKESPeriod"], genesis["maxKESEvolutions"]
    if per_period == 0:
        raise RotationError(EXIT_CONFIG, f"{s.shelley_genesis}: slotsPerKESPeriod is 0, and a KES period lasts at least one slot")
    tip = node.tip()
    if not tip or "slot" not in tip:
        raise RotationError(EXIT_NODE_DOWN, "the node's socket does not answer `query tip`" + getattr(node, "last_error", str)())
    period = kes_period(tip["slot"], per_period)
    cert_text = read_regular(key_dir / current / "node.cert", follow=True)
    cert = parse_opcert(cert_text)
    left = periods_left(cert, period, max_evolutions)
    say(step="checked", slot=tip["slot"], kesPeriod=period, counter=cert.counter, start=cert.start_period,
        remaining=left, threshold=s.threshold)
    s.observed["remaining"] = left
    if left > s.threshold:
        return EXIT_OK
    on_chain = node.on_chain_counter(cert_text)
    local = None
    if on_chain is None:
        # the certificate in use is one that was issued, whatever the note says
        local = max(read_local_counter(s) or 0, cert.counter)
        say(step="warning", message="the node did not report the pool's counter (query kes-period-info); "
                                    "using the last counter issued here", local=local)
    counter = next_counter(on_chain, local)
    if generation_name(counter, period) == current or (counter, period) == (cert.counter, cert.start_period):
        # the node's log could not tell the new pair from it
        raise RotationError(EXIT_CONFIG, f"the pair in use is already the one for counter {counter} and KES period {period}: "
                                         f"there is none to issue before the next period. Is --threshold {s.threshold} "
                                         f"too high?")
    rotation = generate(s, cli, key_dir, current, counter, period)
    say(step="issued", **rotation)
    if not finish(s, node, key_dir, rotation):
        raise RotationError(EXIT_UNCONFIRMED, f"{rotation['new']} was gone before it was offered to the node: run again")
    s.observed["rotated"] = True
    return EXIT_OK


# ---------------------------------------------------------------- metrics (node_exporter textfile collector)

METRIC_PREFIX = "scarab_kes_rotation_"
LAST_RUN, LAST_SUCCESS, LAST_ROTATION = "last_run_timestamp_seconds", "last_success_timestamp_seconds", \
    "last_rotation_timestamp_seconds"
LAST_STATUS, REMAINING = "last_exit_status", "periods_remaining"
_HELP = {
    LAST_RUN: "Unix time the driver last finished a run (not counting a run that found another holding the lock).",
    LAST_SUCCESS: "Unix time of the last run that ended with exit status 0 (checked, or rotated and confirmed).",
    LAST_ROTATION: "Unix time the node last confirmed credentials this driver put in place.",
    LAST_STATUS: "Exit status of the last run: 0 ok, 1 new pair refused (kept), 2 rotation not finished, 3 node unreachable, 4 setup wrong.",
    REMAINING: "KES periods the certificate in use had left when the driver last looked (before any rotation).",
}


def read_metrics(path):
    """The values of an earlier metrics file (name without the prefix -> number); {} when there is none."""
    values = {}
    try:
        for line in read_regular(path, follow=True).splitlines():
            if line.startswith(METRIC_PREFIX):
                name, _, value = line.partition(" ")
                values[name[len(METRIC_PREFIX):]] = float(value)
    except (OSError, ValueError, RotationError):
        pass
    return values


def metrics_text(values):
    lines = []
    for name in (LAST_RUN, LAST_SUCCESS, LAST_ROTATION, LAST_STATUS, REMAINING):
        if name in values:
            lines += [f"# HELP {METRIC_PREFIX}{name} {_HELP[name]}", f"# TYPE {METRIC_PREFIX}{name} gauge",
                      f"{METRIC_PREFIX}{name} {values[name]:.17g}"]
    return "\n".join(lines) + "\n"


def write_metrics(s, status, now):
    """Write the textfile after a run: the time and status of this one, and the times of earlier successes kept."""
    if s.metrics_file is None or s.observed.get("busy"):
        return
    values = read_metrics(s.metrics_file)
    values[LAST_RUN], values[LAST_STATUS] = now, status
    if status == EXIT_OK:
        values[LAST_SUCCESS] = now
    if s.observed.get("rotated"):
        values[LAST_ROTATION] = now
    if "remaining" in s.observed:
        values[REMAINING] = s.observed["remaining"]
    write_atomic(s.metrics_file, metrics_text(values), mode=0o644)


# ---------------------------------------------------------------- command line

def read_env_file(path):
    values = {}
    for line in pathlib.Path(path).read_text().splitlines():
        line = line.strip()
        if line and not line.startswith("#") and "=" in line:
            name, _, value = line.partition("=")
            values[name.strip()] = value.strip().strip("'\"")
    return values


def parse_args(argv, environ):
    early = argparse.ArgumentParser(add_help=False)
    early.add_argument("--env-file")
    pre, _ = early.parse_known_args(argv)
    p = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    p.add_argument("--env-file", help="NAME=value lines (ROTATE_KES_*) read before the environment")
    env = dict(environ)
    if pre.env_file:
        env.update(read_env_file(pre.env_file))

    def default(name, fallback=None):
        return env.get("ROTATE_KES_" + name, fallback)

    p.add_argument("--key-dir", default=default("KEY_DIR"), help="the directory the node mounts, with `current`")
    p.add_argument("--cold-skey", default=default("COLD_SKEY"), help="the pool's cold signing key")
    p.add_argument("--cold-vkey", default=default("COLD_VKEY"), help="the cold verification key (default: beside the signing key)")
    p.add_argument("--socket", default=default("SOCKET"), help="the node's local (node-to-client) socket")
    p.add_argument("--shelley-genesis", default=default("SHELLEY_GENESIS"), help="the Shelley genesis file")
    p.add_argument("--testnet-magic", type=int, default=default("TESTNET_MAGIC"), help="network magic (omit for mainnet)")
    p.add_argument("--container", default=default("CONTAINER"), help="the node's container: signalled and read for the reload event")
    p.add_argument("--log-file", default=default("LOG_FILE"), help="read the node's events from this file instead of the container's log")
    p.add_argument("--signal-command", default=default("SIGNAL_COMMAND"), help="command that sends SIGHUP to the node (default docker kill -s HUP)")
    p.add_argument("--cli-image", default=default("CLI_IMAGE", CLI_IMAGE),
                   help="the image cardano-cli runs from; it is given the cold key, so name it by digest, and pull it first")
    p.add_argument("--user", default=default("USER", f"{os.getuid()}:{os.getgid()}"), help="uid:gid of the cardano-cli container")
    p.add_argument("--threshold", type=int, default=int(default("THRESHOLD", 10)), help="rotate when this many KES periods or fewer are left")
    p.add_argument("--confirm-timeout", type=float, default=float(default("CONFIRM_TIMEOUT", 60)), help="seconds to wait for the reload event")
    p.add_argument("--poll", type=float, default=float(default("POLL", 1)), help="seconds between looks at the log")
    p.add_argument("--state-file", default=default("STATE_FILE"), help="the last counter issued (default <key-dir>/last-counter)")
    p.add_argument("--metrics-file", default=default("METRICS_FILE"),
                   help="write Prometheus text metrics here after each run (a node_exporter textfile-collector file)")
    args = p.parse_args(argv)
    missing = [n for n in ("key_dir", "cold_skey", "socket", "shelley_genesis") if not getattr(args, n)]
    if missing:
        p.error("missing " + ", ".join("--" + n.replace("_", "-") for n in missing))
    key_dir = pathlib.Path(args.key_dir)
    cold_skey = pathlib.Path(args.cold_skey)
    return Settings(
        key_dir=key_dir, cold_skey=cold_skey,
        cold_vkey=pathlib.Path(args.cold_vkey) if args.cold_vkey else cold_skey.with_suffix(".vkey"),
        socket=pathlib.Path(args.socket), shelley_genesis=pathlib.Path(args.shelley_genesis),
        testnet_magic=args.testnet_magic, container=args.container,
        log_file=pathlib.Path(args.log_file) if args.log_file else None,
        signal_command=shlex.split(args.signal_command) if args.signal_command else [],
        cli_image=args.cli_image, user=args.user, threshold=args.threshold,
        confirm_timeout=args.confirm_timeout, poll=args.poll,
        state_file=pathlib.Path(args.state_file) if args.state_file else key_dir / "last-counter",
        metrics_file=pathlib.Path(args.metrics_file) if args.metrics_file else None)


def main(argv=None, environ=None):
    settings = parse_args(sys.argv[1:] if argv is None else argv, os.environ if environ is None else environ)
    try:
        status = run(settings)
    except RotationError as e:
        say(step="failed", status=e.status, message=str(e))
        status = e.status
    try:
        write_metrics(settings, status, time.time())
    except OSError as e:  # the metrics are a courtesy: they never change the run's outcome
        say(step="warning", message=f"could not write the metrics file: {e}")
    return status


if __name__ == "__main__":
    sys.exit(main())
