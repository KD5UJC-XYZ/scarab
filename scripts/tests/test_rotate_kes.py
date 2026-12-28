# SPDX-License-Identifier: Apache-2.0
"""Unit tests for the KES rotation driver (`scripts/pool/rotate_kes.py`): no Docker, no node; the cardano-cli and
the node are replaced by fakes that write what the real ones write.

Run from the repository root:  python3 -m unittest discover -s scripts/tests -v
"""
import contextlib
import errno
import hashlib
import importlib.util
import io
import itertools
import json
import os
import pathlib
import signal
import stat
import tempfile
import unittest
import unittest.mock
from unittest import mock

SCRIPT = pathlib.Path(__file__).resolve().parents[1] / "pool" / "rotate_kes.py"
spec = importlib.util.spec_from_file_location("rotate_kes", SCRIPT)
rk = importlib.util.module_from_spec(spec)
spec.loader.exec_module(rk)

# a certificate `cardano-cli` wrote for a throwaway cold key: counter 7, start period 12
REAL_CERT = ('{"type": "NodeOperationalCertificate", "description": "", "cborHex": '
             '"8284582036ccb33224f2dc240c8c55dcc4d6163afcd6cd82dd20893495ba5d8b5ec190d8070c584044daaa09697cf955a2f639e8a5e66'
             '30684e334d71dc4c25191a865fd84a67ef75895db4f4eac976a384d247a7640949219972662de852f614566a068ab0ff702582009e8ef34'
             '07c2f3f411da6a1d72e1cc0cb79f8fe8fcca221204eb6be41ad7ab4a"}')
COLD = bytes.fromhex("09e8ef3407c2f3f411da6a1d72e1cc0cb79f8fe8fcca221204eb6be41ad7ab4a")
CLOCK = rk.utc_now  # the driver's own, which `DriverTest` replaces
OUTSIDE = "a file outside the key directory"


def short_writes():
    """`os.write` as a signal or a full device leaves it: no call takes more than three bytes."""
    real = os.write
    return mock.patch.object(rk.os, "write", side_effect=lambda fd, data: real(fd, bytes(data[:3])))


@contextlib.contextmanager
def bounded(seconds=10):
    """Fails what still runs after `seconds`: an open or a read that waits for ever is interrupted."""
    def late(signum, frame):
        raise AssertionError(f"still waiting after {seconds} s")

    before = signal.signal(signal.SIGALRM, late)
    signal.alarm(seconds)
    try:
        yield
    finally:
        signal.alarm(0)
        signal.signal(signal.SIGALRM, before)


def envelope(kind, cbor):
    return json.dumps({"type": kind, "description": "", "cborHex": cbor.hex()})


def uint(n):
    return bytes([n]) if n < 24 else bytes([24, n]) if n < 256 else bytes([25]) + n.to_bytes(2, "big")


def opcert_text(hot, counter, start, cold=COLD):
    cbor = b"\x82\x84" + b"\x58\x20" + hot + uint(counter) + uint(start) + b"\x58\x40" + bytes(64) + b"\x58\x20" + cold
    return envelope("NodeOperationalCertificate", cbor)


def vkey_text(key):
    return envelope("KesVerificationKey_ed25519_kes_2^6", b"\x58\x20" + key)


SEEDS = {}  # what the signing key of each key made here is filled with


def kes_key(seed):
    """A verification key: the hash of the last 64 bytes of its signing key, as in Sum6KES."""
    hot = hashlib.blake2b(seed * 2, digest_size=32).digest()
    SEEDS[hot] = seed
    return hot


def skey_text(hot):
    """The KES signing key of `hot`, of the real size."""
    return envelope("KesSigningKey_ed25519_kes_2^6", b"\x59\x02\x60" + SEEDS[hot] * 19)


def key_in(path):
    """The verification key of the signing key in `path`, None if the content is not a key's."""
    try:
        cbor = bytes.fromhex(json.loads(path.read_text())["cborHex"])
    except ValueError:
        return None
    return hashlib.blake2b(cbor[-64:], digest_size=32).digest() if len(cbor) == 611 else None


# a throwaway key of `cardano-cli node key-gen-KES` (11.1.3): its verification key, and the end of its signing key
REAL_VKEY, REAL_SKEY_END = "da59fcc3ab08f3316ec2a1bfef52b5d41b570f2f938f7751af2c6e10901dbd41", ("e7551a2debb4b039bad81bb16a6b578186abaf5cbe3f17f7a38c6e360dda33e2"
                                    "0fb4593e0bc4b7dce292eb5b3f08cc0cd6fce9c28514892d013ab4f9938e40c3")
FIRST = kes_key(bytes(32))  # the key of the first generation


class Fakes:
    """A cardano-cli that writes the files the real one writes, and a node with a tip, a counter and a log. The node
    tells pairs apart by their keys, as the real one does and its log does not. Signalled, it reads the pair `current`
    names; it keeps the one in force when it refuses another, and has forged with one it takes at once, so that the
    chain has its counter."""
    keys = None  # the key directory, given by `DriverTest.go`

    def __init__(self, tip_slot, on_chain, reply="taken", tip=True):
        self.tip_slot, self.on_chain, self.reply, self.tip_known = tip_slot, on_chain, reply, tip
        self.signals, self.generated = 0, 0
        self.in_force, self.events = FIRST, []
        self.issued = None  # (counter, period) the fake cli was asked for
        self.cold_vkey = COLD
        self.mounts = {}  # the mounts of each cardano-cli command, by its name

    # the Cli
    def run(self, args, mounts=(), check=True):
        work = next(h for h, inside, _ in mounts if inside == "/work")
        self.mounts[args[1]] = list(mounts)
        if args[1] == "key-gen-KES":
            self.generated += 1
            self.hot = kes_key(os.urandom(32))
            (work / "kes.vkey").write_text(vkey_text(self.hot))
            (work / "kes.skey").write_text(skey_text(self.hot))
        elif args[1] == "new-counter":
            self.counter = int(args[args.index("--counter-value") + 1])
            (work / "issue.counter").write_text("counter")
        elif args[1] == "issue-op-cert":
            period = int(args[args.index("--kes-period") + 1])
            self.issued = (self.counter, period)
            (work / "node.cert").write_text(opcert_text(self.hot, self.counter, period, self.cold_vkey))

    # the Node
    def tip(self):
        return {"slot": self.tip_slot} if self.tip_known else None

    def on_chain_counter(self, cert_text):
        return self.on_chain

    def log(self, event, **fields):
        self.events.append({"event": event, "at": rk.utc_now(), **fields})

    def loaded(self):
        """The pair in `current` as `KesFiles.scala` reads it: the certificate and the key, or None for a file that is
        not there, and for a key that is not the certificate's or not a key at all. A stage counts beside a key file that
        was being overwritten with zeros."""
        cert, key, stage = (self.keys / "current" / n for n in ("node.cert", "kes.skey", "kes.skey.next"))
        if not (cert.is_file() and key.is_file()):
            return None, None
        hot = key_in(key) or (key_in(stage) if stage.is_file() and b"\0" in key.read_bytes() else None)
        cert = rk.parse_opcert(cert.read_text())
        return cert, hot if hot == cert.hot_vkey else None

    def take(self, event="kesReloaded"):
        cert, hot = self.loaded()
        if cert is None:
            self.in_force = None
            self.log("blockForgingUpdate", enabled="DisabledBlockForging")
        elif hot is None:
            self.log("kesReloadRefused", kind="KeyNotCertified", message="no")
        elif self.on_chain is not None and not self.on_chain <= cert.counter <= self.on_chain + 1:
            self.log("kesReloadRefused", kind="Counter", message="no")
        else:
            self.in_force = hot
            if self.on_chain is not None:
                self.on_chain = max(self.on_chain, cert.counter)
            self.log(event, opCertCounter=cert.counter, kesStart=cert.start_period)

    def hangup(self):
        self.signals += 1
        if self.reply == "taken":
            self.take()
        elif self.reply == "refused":
            self.log("kesReloadRefused", kind="Counter", message="no")

    def log_lines(self, since):
        return [e for e in self.events if e["at"] >= since]


class DriverTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        root = pathlib.Path(self.tmp.name)
        self.keys = root / "keys"
        self.keys.mkdir()
        (root / "cold").mkdir()
        (root / "cold" / "cold.skey").write_text("cold secret")
        (root / "cold" / "cold.vkey").write_text(vkey_text(COLD))
        (root / "shelley-genesis.json").write_text(json.dumps({"slotsPerKESPeriod": 100, "maxKESEvolutions": 20}))
        self.pair("gen-000000-00000000", FIRST, 0, 0)
        rk.switch_link(self.keys, "gen-000000-00000000")
        # a clock on which no two events have one time, whatever the machine's does
        ticks = itertools.count()
        clock = mock.patch.object(rk, "utc_now", lambda: "2026-12-28T{:02d}:{:02d}:{:02d}Z".format(
            *(lambda n: (n // 3600, n // 60 % 60, n % 60))(next(ticks))))
        clock.start()
        self.addCleanup(clock.stop)
        self.settings = rk.Settings(
            key_dir=self.keys, cold_skey=root / "cold" / "cold.skey", cold_vkey=root / "cold" / "cold.vkey",
            socket=root / "node.socket", shelley_genesis=root / "shelley-genesis.json", testnet_magic=42,
            container="producer", log_file=None, signal_command=[], cli_image="image", user="1000:1000",
            threshold=5, confirm_timeout=0.2, poll=0, state_file=self.keys / "last-counter")

    def pair(self, name, hot, counter, start):
        """A generation of the key directory, whole."""
        gen = self.keys / name
        gen.mkdir()
        (gen / "kes.skey").write_text(skey_text(hot))
        (gen / "node.cert").write_text(opcert_text(hot, counter, start))
        return gen

    def go(self, fakes, **changes):
        fakes.keys = self.keys
        settings = rk.dataclasses.replace(self.settings, **changes)
        return rk.run(settings, cli=fakes, node=fakes)

    def generations(self):
        return sorted(p.name for p in self.keys.iterdir() if p.name.startswith(("gen-", ".staging")))

    def outside(self):
        """A file the driver must never touch: what a link planted in the key directory points at."""
        path = pathlib.Path(self.tmp.name) / "sentinel"
        path.write_text(OUTSIDE)
        return path


class MetricsTest(DriverTest):
    def test_metrics_keep_current_timestamp_precision(self):
        path = self.keys / "rotate-kes.prom"
        settings = rk.dataclasses.replace(self.settings, metrics_file=path)
        now = 1792292758.125
        rk.write_metrics(settings, rk.EXIT_OK, now)
        values = rk.read_metrics(path)
        self.assertEqual(values[rk.LAST_RUN], now)
        self.assertEqual(values[rk.LAST_SUCCESS], now)
        self.assertEqual(values[rk.LAST_STATUS], rk.EXIT_OK)

    def test_failed_run_preserves_the_exact_last_success_timestamp(self):
        path = self.keys / "rotate-kes.prom"
        settings = rk.dataclasses.replace(self.settings, metrics_file=path)
        success = 1792292758.125
        failed = success + 3600.25
        rk.write_metrics(settings, rk.EXIT_OK, success)
        rk.write_metrics(settings, rk.EXIT_NODE_DOWN, failed)
        values = rk.read_metrics(path)
        self.assertEqual(values[rk.LAST_SUCCESS], success)
        self.assertEqual(values[rk.LAST_RUN], failed)
        self.assertEqual(values[rk.LAST_STATUS], rk.EXIT_NODE_DOWN)

    def test_a_planted_temporary_link_is_not_written_through(self):
        sentinel = self.outside()
        path = self.keys / "rotate-kes.prom"
        planted = self.keys / "rotate-kes.prom.tmp"  # the name the temporary file had, which anyone could predict
        planted.symlink_to(sentinel)
        settings = rk.dataclasses.replace(self.settings, metrics_file=path)
        rk.write_metrics(settings, rk.EXIT_OK, 1792292758.125)
        self.assertEqual(sentinel.read_text(), OUTSIDE)
        self.assertTrue(planted.is_symlink())
        self.assertTrue(stat.S_ISREG(path.lstat().st_mode))
        self.assertEqual(rk.read_metrics(path)[rk.LAST_STATUS], rk.EXIT_OK)

    def test_the_metrics_file_keeps_its_mode_and_leaves_no_temporary_file(self):
        path = self.keys / "rotate-kes.prom"
        settings = rk.dataclasses.replace(self.settings, metrics_file=path)
        before = [p.name for p in self.keys.iterdir()]
        umask = os.umask(0)
        os.umask(umask)
        rk.write_metrics(settings, rk.EXIT_OK, 1792292758.125)
        self.assertEqual(stat.S_IMODE(path.lstat().st_mode), 0o644 & ~umask)
        self.assertEqual(sorted(p.name for p in self.keys.iterdir()), sorted(before + [path.name]))

    def test_a_failed_write_leaves_no_temporary_file(self):
        path = self.keys / "rotate-kes.prom"
        before = sorted(p.name for p in self.keys.iterdir())
        with mock.patch.object(rk.os, "replace", side_effect=OSError("no rename today")):
            with self.assertRaises(OSError):
                rk.write_atomic(path, "text")
        self.assertEqual(sorted(p.name for p in self.keys.iterdir()), before)

    def test_a_short_write_is_completed(self):
        path = self.keys / "rotate-kes.prom"
        text = "scarab_kes_rotation_last_exit_status 0\n" * 20
        with short_writes():
            rk.write_atomic(path, text)
        self.assertEqual(path.read_text(), text)


class ScrubTest(DriverTest):
    """The node writes in the key directory and in the generation it reads, so what is found there is erased without
    being followed: a link to the cold key must not have the cold key overwritten."""

    def planted(self):
        """An orphan generation with a key, a link to a file outside and a link to a directory outside."""
        sentinel = self.outside()
        other = pathlib.Path(self.tmp.name) / "elsewhere"
        other.mkdir()
        (other / "kept").write_text("kept")
        gen = self.keys / "gen-000009-00000009"
        gen.mkdir()
        (gen / "kes.skey").write_text("an orphan")
        (gen / "kes.skey.bak").symlink_to(sentinel)
        (gen / "more").symlink_to(other, target_is_directory=True)
        return gen, sentinel, other

    def assert_untouched(self, sentinel, other):
        self.assertEqual(sentinel.read_text(), OUTSIDE)
        self.assertEqual((other / "kept").read_text(), "kept")

    def test_seal_changes_a_staged_file_and_never_a_link_s_target(self):
        staging = self.keys / ".staging-gen-000009-00000009"
        staging.mkdir(mode=0o700)
        (staging / "kes.skey").write_text("staged")
        with rk.directory(staging) as staging_fd:
            rk.seal(staging_fd, "kes.skey", 0o600)
        self.assertEqual(stat.S_IMODE((staging / "kes.skey").stat().st_mode), 0o600)
        # the node can write in the staging directory: a link in a staged file's place must not have the mode set
        # on what it points at (the cold signing key would become readable by everyone)
        sentinel = self.outside()
        sentinel.chmod(0o600)
        for plant in (lambda path: path.symlink_to(sentinel), lambda path: os.link(sentinel, path)):
            (staging / "node.cert").unlink(missing_ok=True)
            plant(staging / "node.cert")
            with rk.directory(staging) as staging_fd, self.assertRaises(rk.RotationError) as raised:
                rk.seal(staging_fd, "node.cert", 0o644)
            self.assertEqual(raised.exception.status, rk.EXIT_CONFIG)
            self.assertEqual(stat.S_IMODE(sentinel.stat().st_mode), 0o600)
            self.assertEqual(sentinel.read_text(), OUTSIDE)

    def test_scrub_removes_a_link_and_leaves_what_it_points_at(self):
        gen, sentinel, other = self.planted()
        rk.scrub(gen)
        self.assertFalse(gen.exists())
        self.assert_untouched(sentinel, other)

    def test_scrub_of_a_link_removes_the_link_only(self):
        _, sentinel, other = self.planted()
        for target in (sentinel, other):
            link = self.keys / "gen-000008-00000008"
            link.symlink_to(target)
            rk.scrub(link)
            self.assertFalse(link.is_symlink())
        self.assert_untouched(sentinel, other)

    def test_scrub_overwrites_all_of_a_file_when_writes_are_short(self):
        secret = "a secret longer than one short write"
        gen = self.keys / "gen-000009-00000009"
        gen.mkdir()
        (gen / "kes.skey").write_text(secret)
        with (gen / "kes.skey").open("rb") as seen:  # reads the file after its removal
            with short_writes():
                rk.scrub(gen)
            self.assertFalse(gen.exists())
            self.assertEqual(seen.read(), bytes(len(secret)))

    def test_scrub_removes_a_hard_link_and_leaves_the_file_it_names(self):
        sentinel = self.outside()
        gen = self.keys / "gen-000000-00000000"
        os.link(sentinel, gen / "kes.skey.bak")
        out = io.StringIO()
        with contextlib.redirect_stdout(out):
            # the end of a rotation: it warns and goes on, or an unfinished one would be left behind for ever
            self.assertEqual(self.go(Fakes(tip_slot=1650, on_chain=0)), rk.EXIT_OK)
        self.assertEqual(self.generations(), ["gen-000001-00000016"])
        self.assertFalse((self.keys / "rotation.json").exists())
        self.assertEqual(sentinel.read_text(), OUTSIDE)
        self.assertIn("kes.skey.bak has 2 names", out.getvalue())

    def test_scrub_removes_a_hard_link_to_a_file_it_may_not_write(self):
        sentinel = self.outside()
        sentinel.chmod(0o400)
        gen = self.keys / "gen-000009-00000009"
        gen.mkdir()
        os.link(sentinel, gen / "kes.skey.bak")
        real = os.open

        def refusing(path, flags, *args, **kwargs):  # what a user who is not root is told, whoever runs this test
            if flags & os.O_ACCMODE != os.O_RDONLY:
                raise PermissionError(13, "Permission denied", path)
            return real(path, flags, *args, **kwargs)

        with mock.patch.object(rk.os, "open", refusing):
            rk.scrub(gen)
        self.assertFalse(gen.exists())
        self.assertEqual(sentinel.read_text(), OUTSIDE)

    def test_scrub_removes_what_is_neither_a_file_nor_a_directory(self):
        gen = self.keys / "gen-000009-00000009"
        gen.mkdir()
        os.mkfifo(gen / "kes.skey")  # nobody reads it: an open for writing that waited would wait for ever
        rk.scrub(gen)
        self.assertFalse(gen.exists())

    def test_scrub_of_nothing_does_nothing(self):
        rk.scrub(self.keys / "gen-000009-00000009")
        self.assertEqual(self.generations(), ["gen-000000-00000000"])

    def test_the_orphan_cleanup_does_not_follow_links(self):
        gen, sentinel, other = self.planted()
        gen = gen.rename(gen.with_name(f".staging-{gen.name}"))
        (gen / "kes.skey.bak").rename(gen / "node.cert")  # a link under the name of a generation's file
        (gen / "more").unlink()
        fakes = Fakes(tip_slot=1000, on_chain=0)
        self.assertEqual(self.go(fakes), rk.EXIT_OK)
        self.assertEqual(self.generations(), ["gen-000000-00000000"])
        self.assertEqual(list(self.keys.glob(".exchanged-*")), [])
        self.assert_untouched(sentinel, other)

    def test_a_leftover_that_holds_anything_else_is_kept_whole(self):
        # what the node put in the place of a directory a stopped run left: only its name is the driver's
        for extra in ("notes.txt", "kes.vkey", "node.cert"):
            with self.subTest(extra):
                planted = self.keys / ".staging-gen-000001-00000016"
                planted.mkdir()
                (planted / "kes.skey").write_text("someone else's")
                if extra == "kes.vkey":
                    (planted / extra).mkdir()  # the name of a file, and a directory
                    (planted / extra / "inside").write_text("kept")
                else:
                    (planted / extra).write_text("kept")
                    if extra == "node.cert":  # the name of a file, and no certificate's size
                        os.truncate(planted / extra, 1 << 40)
                self.assertEqual(self.go(Fakes(tip_slot=1000, on_chain=0)), rk.EXIT_OK)
                self.assertEqual(self.generations(), ["gen-000000-00000000"])
                (kept,) = self.keys.glob(".exchanged-*")
                self.assertEqual((kept / "kes.skey").read_text(), "someone else's")
                self.assertEqual(sorted(p.name for p in kept.iterdir()), sorted(["kes.skey", extra]))
                kept.rename(pathlib.Path(self.tmp.name) / extra)

    def test_a_file_too_large_for_a_key_does_not_hold_up_the_end_of_a_rotation(self):
        with (self.keys / "gen-000000-00000000" / "kes.skey.next").open("wb") as file:
            file.write(b"unknown")
            file.truncate(1 << 40)  # sparse: it takes no room, and to overwrite it would take all there is
        with bounded():
            self.assertEqual(self.go(Fakes(tip_slot=1650, on_chain=0)), rk.EXIT_OK)
        self.assertEqual(self.generations(), ["gen-000001-00000016"])
        (kept,) = self.keys.glob(".exchanged-*")
        with kept.open("rb") as file:
            self.assertEqual(file.read(7), b"unknown")

    def test_a_generation_no_record_names_is_kept(self):
        # the first certificate may be a link of the operator's into it
        gen = self.keys / "gen-000000-00000000"
        other = self.pair("gen-000009-00000009", FIRST, 0, 0)
        (gen / "node.cert").unlink()
        (gen / "node.cert").symlink_to(f"../{other.name}/node.cert")
        for tip in (1000, 1650):
            out = io.StringIO()
            with contextlib.redirect_stdout(out):
                self.assertEqual(self.go(Fakes(tip_slot=tip, on_chain=0)), rk.EXIT_OK)
            self.assertIn(f"{other.name} is not in use", out.getvalue())
            self.assertEqual(key_in(other / "kes.skey"), FIRST)
            self.assertEqual(rk.parse_opcert((other / "node.cert").read_text()).counter, 0)
        self.assertEqual(self.generations(), ["gen-000001-00000016", other.name])

    def test_a_directory_exchanged_as_it_is_made_is_not_worked_in(self):
        other = pathlib.Path(self.tmp.name) / "elsewhere"
        other.mkdir()
        (other / "kes.skey").write_text(OUTSIDE)
        make = pathlib.Path.mkdir

        def exchanged(path, *args, **kwargs):
            make(path, *args, **kwargs)
            path.rmdir()
            other.rename(path)

        fakes = Fakes(tip_slot=1650, on_chain=0)
        with mock.patch.object(pathlib.Path, "mkdir", exchanged), self.assertRaises(rk.RotationError) as caught:
            self.go(fakes)
        self.assertEqual((caught.exception.status, fakes.mounts), (rk.EXIT_CONFIG, {}))
        (kept,) = self.keys.glob(".exchanged-*")
        self.assertEqual((kept / "kes.skey").read_text(), OUTSIDE)
        self.assertEqual(self.generations(), ["gen-000000-00000000"])

    def test_the_key_and_the_certificate_are_on_disk_before_ready(self):
        forced, real_sync, real_open = [], os.fsync, os.open

        def opened(path, *args, **kwargs):
            if path == "READY":
                forced.append("READY")
            return real_open(path, *args, **kwargs)

        def synced(fd):
            forced.append(pathlib.Path(os.readlink(f"/proc/self/fd/{fd}")).name)
            real_sync(fd)

        with mock.patch.object(rk.os, "fsync", synced), mock.patch.object(rk.os, "open", opened):
            self.assertEqual(self.go(Fakes(tip_slot=1650, on_chain=0)), rk.EXIT_OK)
        self.assertEqual(forced[:3], ["kes.skey", "node.cert", "READY"])

    def test_a_rotation_does_not_follow_links_in_the_old_generation(self):
        sentinel = self.outside()
        (self.keys / "gen-000000-00000000" / "kes.skey.bak").symlink_to(sentinel)
        fakes = Fakes(tip_slot=1650, on_chain=0)
        self.assertEqual(self.go(fakes), rk.EXIT_OK)
        self.assertEqual(self.generations(), ["gen-000001-00000016"])
        self.assertEqual(sentinel.read_text(), OUTSIDE)

    def test_a_name_that_is_taken_is_refused_before_anything_is_signed(self):
        name = "gen-000001-00000016"
        other = pathlib.Path(self.tmp.name) / "elsewhere"
        other.mkdir()
        (self.keys / name).symlink_to(other, target_is_directory=True)
        for what in ("a link", "a generation"):
            with self.subTest(what):
                fakes = Fakes(tip_slot=1650, on_chain=0)
                with self.assertRaises(rk.RotationError) as caught:
                    self.go(fakes)
                self.assertEqual((caught.exception.status, fakes.generated), (rk.EXIT_CONFIG, 0))
                self.assertFalse((self.keys / "rotation.json").exists())
                if what == "a link":
                    (self.keys / name).unlink()
                    self.pair(name, kes_key(bytes([9]) * 32), 1, 16)
        self.assertEqual(key_in(self.keys / name / "kes.skey"), kes_key(bytes([9]) * 32))

    def test_a_link_in_place_of_the_staging_directory_is_replaced_not_used(self):
        (self.keys / ".staging-gen-000001-00000016").symlink_to(self.keys / "nowhere")
        self.assertEqual(self.go(Fakes(tip_slot=1650, on_chain=0)), rk.EXIT_OK)
        self.assertEqual(self.generations(), ["gen-000001-00000016"])

    def test_only_another_run_is_busy(self):
        for error, status in ((BlockingIOError(errno.EWOULDBLOCK, "held"), rk.EXIT_OK),
                              (OSError(errno.ENOLCK, "No locks available"), rk.EXIT_CONFIG)):
            fakes = Fakes(tip_slot=1650, on_chain=0)
            with self.subTest(error), mock.patch.object(rk.fcntl, "flock", side_effect=error):
                self.assertEqual(self.status_of_main(fakes), status)
                self.assertEqual((fakes.generated, fakes.signals), (0, 0))

    def test_the_counter_query_reads_a_linked_certificate_through_a_copy(self):
        cert = self.keys / "gen-000000-00000000" / "node.cert"
        kept = pathlib.Path(self.tmp.name) / "first.cert"
        cert.rename(kept)
        cert.symlink_to(kept)
        seen = []

        def docker(command, **_):
            """What the container sees of the key directory is that directory: a link out of it leads nowhere."""
            name = command[command.index("--op-cert-file") + 1].removeprefix("/keys/")
            path = self.keys / name
            seen.append((path.is_symlink(), path.read_text()))
            self.assertIn(f"{self.keys}:/keys:ro", command)
            return rk.subprocess.CompletedProcess(command, 0, '{"qKesNodeStateOperationalCertificateNumber": 4}', "")

        before = sorted(p.name for p in self.keys.iterdir())
        node = rk.Node(self.settings, rk.Cli(self.settings, runner=docker))
        self.assertEqual(node.on_chain_counter(kept.read_text()), 4)
        self.assertEqual(seen, [(False, kept.read_text())])
        self.assertEqual(sorted(p.name for p in self.keys.iterdir()), before)

    def test_a_lock_that_is_a_link_is_refused_and_its_target_kept(self):
        sentinel = self.outside()
        (self.keys / ".lock").symlink_to(sentinel)
        with self.assertRaises(rk.RotationError) as caught:
            self.go(Fakes(tip_slot=1650, on_chain=0))
        self.assertEqual(caught.exception.status, rk.EXIT_CONFIG)
        self.assertEqual(sentinel.read_text(), OUTSIDE)

    def test_a_fifo_the_driver_would_open_ends_the_run(self):
        # an open or a read that waited for the other end would hold the run, and its lock, for ever
        gen = self.keys / "gen-000000-00000000"
        for name in (".lock", "rotation.json", "last-counter", f"{gen.name}/node.cert"):
            planted = self.keys / name
            kept = planted.read_text() if planted.is_file() else None
            planted.unlink(missing_ok=True)
            os.mkfifo(planted)
            with self.subTest(name), bounded(), self.assertRaises(rk.RotationError) as caught:
                self.go(Fakes(tip_slot=1650, on_chain=None))
            self.assertEqual(caught.exception.status, rk.EXIT_CONFIG)
            self.assertEqual(self.generations(), [gen.name])
            planted.unlink()
            if kept is not None:
                planted.write_text(kept)

    def test_a_log_file_that_is_a_fifo_ends_the_run(self):
        log = self.keys / "node.log"
        os.mkfifo(log)
        node = rk.Node(rk.dataclasses.replace(self.settings, log_file=log), cli=None)
        with bounded(), self.assertRaises(rk.RotationError) as caught:
            node.log_lines("2026")
        self.assertEqual(caught.exception.status, rk.EXIT_CONFIG)
        log.unlink()
        line = json.dumps({"event": "kesReloaded", "at": "2026-12-28T00:00:00.000Z"})
        log.write_bytes(b"\xff not JSON\n" * rk.MAX_READ + line.encode() + b"\n")  # a log has no size limit
        self.assertEqual([e["event"] for e in node.log_lines("2026-12-28T00:00:00Z")], ["kesReloaded"])

    def test_a_lock_that_is_a_fifo_someone_reads_is_refused(self):
        os.mkfifo(self.keys / ".lock")
        reader = os.open(self.keys / ".lock", os.O_RDONLY | os.O_NONBLOCK)
        self.addCleanup(os.close, reader)
        with self.assertRaises(rk.RotationError) as caught:
            self.go(Fakes(tip_slot=1650, on_chain=0))
        self.assertEqual(caught.exception.status, rk.EXIT_CONFIG)

    def test_a_recorded_rotation_that_is_a_link_is_refused(self):
        sentinel = self.outside()
        (self.keys / "rotation.json").symlink_to(sentinel)
        with self.assertRaises(rk.RotationError) as caught:
            self.go(Fakes(tip_slot=1650, on_chain=0))
        self.assertEqual(caught.exception.status, rk.EXIT_CONFIG)
        self.assertEqual(sentinel.read_text(), OUTSIDE)

    def test_a_file_without_end_is_not_read_to_the_end(self):
        path = self.keys / "last-counter"
        with path.open("wb") as file:
            file.truncate(rk.MAX_READ * 4)
        asked = []
        real = os.fdopen

        def watched(*args, **kwargs):
            file = real(*args, **kwargs)
            spy = mock.MagicMock(wraps=file)
            spy.__enter__.return_value = spy
            spy.__exit__.side_effect = lambda *_: file.close()
            spy.read.side_effect = lambda size=-1: asked.append(size) or file.read(size)
            return spy

        with mock.patch.object(rk.os, "fdopen", watched), self.assertRaises(rk.RotationError) as caught:
            rk.read_regular(path)
        self.assertEqual(asked, [rk.MAX_READ + 1])
        self.assertEqual(caught.exception.status, rk.EXIT_CONFIG)

    def test_a_certificate_the_operator_linked_is_read(self):
        # the first generation is the operator's own making
        cert = self.keys / "gen-000000-00000000" / "node.cert"
        kept = pathlib.Path(self.tmp.name) / "first.cert"
        cert.rename(kept)
        cert.symlink_to(kept)
        text = kept.read_text()
        self.assertEqual(self.go(Fakes(tip_slot=1650, on_chain=0)), rk.EXIT_OK)
        self.assertEqual(self.generations(), ["gen-000001-00000016"])
        self.assertEqual(kept.read_text(), text)

    def test_switching_the_link_removes_nothing_to_make_room(self):
        # a first generation of the name the temporary link once had: a refused reload goes back to it
        first = self.keys / "current.tmp"
        (self.keys / "gen-000000-00000000").rename(first)
        rk.switch_link(self.keys, first.name)
        with self.assertRaises(rk.RotationError) as caught:
            self.go(Fakes(tip_slot=1650, on_chain=0, reply="refused"))
        self.assertEqual(caught.exception.status, rk.EXIT_REFUSED)
        self.assertEqual(rk.current_generation(self.keys), first.name)
        self.assertEqual((first / "kes.skey").read_text(), skey_text(FIRST))
        self.assertTrue((first / "node.cert").is_file())

    def test_a_link_a_crash_left_unmoved_is_removed_and_its_target_kept(self):
        left = self.keys / ".current.0011223344556677.tmp"
        left.symlink_to("gen-000000-00000000")
        self.assertEqual(self.go(Fakes(tip_slot=1000, on_chain=0)), rk.EXIT_OK)
        self.assertFalse(left.is_symlink())
        self.assertEqual((self.keys / "current" / "kes.skey").read_text(), skey_text(FIRST))

    def exchange(self, after, real=False):
        """Rotate with a node that puts a link to a directory outside, or that directory itself (`real`), in the staging
        directory's place once the cardano-cli command `after` has run; the files of that directory, by name, wherever
        it is then."""
        other = pathlib.Path(self.tmp.name) / "elsewhere"
        other.mkdir()
        for name in ("kes.vkey", "kes.skey", "issue.counter", "node.cert", "READY"):
            (other / name).write_text(f"{OUTSIDE}: {name}")
        staging = self.keys / ".staging-gen-000001-00000016"

        class Exchanging(Fakes):
            def run(self, args, mounts=(), check=True):
                super().run(args, mounts, check)
                if args[1] == after:
                    staging.rename(staging.with_name("aside"))
                    if real:
                        other.rename(staging)
                    else:
                        staging.symlink_to(other, target_is_directory=True)

        def files():
            kept = [other, *self.keys.glob(".exchanged-*")][-1]
            return {p.name: (p.read_text(), p.stat().st_mode) for p in kept.iterdir()}

        return Exchanging(tip_slot=1650, on_chain=0), files

    def test_an_exchanged_staging_directory_ends_the_run_and_what_replaced_it_is_untouched(self):
        fakes, files = self.exchange("key-gen-KES")
        before = files()
        with self.assertRaises(rk.RotationError) as caught:
            self.go(fakes)
        self.assertEqual(caught.exception.status, rk.EXIT_CONFIG)
        self.assertNotIn("issue-op-cert", fakes.mounts)  # no later command, the one that signs among them, was started
        self.assertEqual(files(), before)
        self.assertEqual(self.generations(), ["gen-000000-00000000"])
        self.assertEqual(rk.current_generation(self.keys), "gen-000000-00000000")
        self.assertEqual(fakes.signals, 0)

    def test_a_directory_put_in_the_staging_directory_s_place_is_kept(self):
        for missed in (False, True):
            with self.subTest(missed=missed):
                fakes, files = self.exchange("issue-op-cert", real=True)
                before = files()
                real_check, calls = rk.is_entry, []

                def check(*args):  # misses the exchange until the generation has been moved into place
                    calls.append(args)
                    return True if missed and len(calls) <= 7 else real_check(*args)

                with mock.patch.object(rk, "is_entry", check), self.assertRaises(rk.RotationError) as caught:
                    self.go(fakes)
                self.assertEqual(caught.exception.status, rk.EXIT_CONFIG)
                self.assertEqual(files(), before)
                # erased wherever it was moved to, unless it was recorded: nothing erases a recorded pair
                self.assertEqual(sorted(p.name for p in (self.keys / "aside").iterdir()),
                                 ["READY", "kes.skey", "node.cert"] if missed else [])
                # and the next run, which erases what is left under the driver's own names, goes on
                self.assertEqual(self.go(Fakes(tip_slot=1000, on_chain=0)), rk.EXIT_OK)
                self.assertEqual(files(), before)
                (self.keys / "aside").rename(pathlib.Path(self.tmp.name) / f"aside-{missed}")
                (kept,) = self.keys.glob(".exchanged-*")
                for name in before:
                    (kept / name).unlink()
                kept.rmdir()

    def test_an_exchange_the_comparison_misses_reaches_nothing_outside(self):
        # after the last command, and unseen until the generation is moved: the reads, the removals, the modes and
        # READY go to the directory the driver made
        fakes, files = self.exchange("issue-op-cert")
        before = files()
        answers = [True] * 6 + [True, False]  # around three commands, before the move; after it
        with mock.patch.object(rk, "is_entry", side_effect=answers), self.assertRaises(rk.RotationError) as caught:
            self.go(fakes)
        self.assertEqual(caught.exception.status, rk.EXIT_CONFIG)
        self.assertEqual(files(), before)
        self.assertEqual(key_in(self.keys / "aside" / "kes.skey"), fakes.hot)  # recorded, and so left alone
        self.assertEqual(rk.current_generation(self.keys), "gen-000000-00000000")
        self.assertEqual(fakes.signals, 0)
        self.assertEqual(self.go(Fakes(tip_slot=1000, on_chain=0)), rk.EXIT_OK)
        self.assertFalse((self.keys / "rotation.json").exists())  # the pair it records was never there

    def test_a_genesis_with_a_kes_period_of_no_slots_is_refused(self):
        self.settings.shelley_genesis.write_text(json.dumps({"slotsPerKESPeriod": 0, "maxKESEvolutions": 20}))
        fakes = Fakes(tip_slot=1650, on_chain=0)
        fakes.tip = unittest.mock.Mock(wraps=fakes.tip)
        with self.assertRaises(rk.RotationError) as caught:
            self.go(fakes)
        self.assertEqual(caught.exception.status, rk.EXIT_CONFIG)
        self.assertIn("slotsPerKESPeriod is 0", str(caught.exception))
        # refused before the node is asked: a node that is down does not hide it
        fakes.tip.assert_not_called()
        self.assertEqual(fakes.generated, 0)

    def test_a_recorded_rotation_cannot_name_a_directory_outside(self):
        cold = pathlib.Path(self.tmp.name) / "cold"
        for old in ("../cold", "..", ".", str(cold), ""):
            (self.keys / "rotation.json").write_text(
                json.dumps({"old": old, "new": "gen-000000-00000000", "counter": 0, "startPeriod": 0}))
            fakes = Fakes(tip_slot=1650, on_chain=0)
            with self.assertRaises(rk.RotationError) as caught:
                self.go(fakes)
            self.assertEqual(caught.exception.status, rk.EXIT_CONFIG, old)
            self.assertEqual(fakes.signals, 0)
        self.assertEqual((cold / "cold.skey").read_text(), "cold secret")
        self.assertEqual(self.generations(), ["gen-000000-00000000"])

    def test_a_malformed_record_of_a_rotation_is_refused_before_anything_is_done(self):
        good = {"old": "gen-000000-00000000", "new": "gen-000001-00000016", "counter": 1, "startPeriod": 16}
        orphan = self.keys / "gen-000009-00000009"
        orphan.mkdir()
        bad = ["", "{", "[" * 100000, "[]", "null", "7"]
        bad += [json.dumps({k: v for k, v in good.items() if k != missing}) for missing in good]
        bad += [json.dumps({**good, **change}) for change in (
            {"counter": "1"}, {"counter": True}, {"counter": -1}, {"counter": 1.0}, {"counter": 2}, {"startPeriod": None},
            {"startPeriod": 17}, {"new": "current"}, {"new": ".lock"}, {"old": "current"}, {"old": "rotation.json"},
            {"old": ".lock"}, {"old": "last-counter"}, {"old": ".staging-gen-000001-00000016"}, {"old": "vrf.skey"})]
        (self.keys / "vrf.skey").write_text("the VRF key")
        for text in bad:
            with self.subTest(text[:80]):
                (self.keys / "rotation.json").write_text(text)
                fakes = Fakes(tip_slot=1650, on_chain=0)
                with self.assertRaises(rk.RotationError) as caught:
                    self.go(fakes)
                self.assertEqual(caught.exception.status, rk.EXIT_CONFIG)
                self.assertEqual(rk.current_generation(self.keys), "gen-000000-00000000")
                self.assertEqual((fakes.signals, fakes.generated), (0, 0))
                self.assertTrue(orphan.is_dir())
                self.assertEqual((self.keys / "rotation.json").read_text(), text)
        self.assertEqual((self.keys / "vrf.skey").read_text(), "the VRF key")

    def status_of_main(self, node, **changes):
        """What the process ends with, the settings and the fakes given in place of the command line."""
        node.keys = self.keys
        settings = rk.dataclasses.replace(self.settings, **changes)
        with mock.patch.object(rk, "parse_args", return_value=settings), \
                mock.patch.object(rk, "Cli", return_value=node), mock.patch.object(rk, "Node", return_value=node), \
                contextlib.redirect_stdout(io.StringIO()):
            return rk.main([], {})

    def test_what_is_missing_or_malformed_ends_the_process_with_the_status_of_a_wrong_setup(self):
        cert, genesis = self.keys / "gen-000000-00000000" / "node.cert", self.settings.shelley_genesis
        for path in (cert, genesis):
            good = path.read_text()
            for bad in (None, "", "[]", "{}", '{"cborHex": "82"}', '{"cborHex": 7}'):
                with self.subTest(path.name, bad=bad):
                    path.unlink() if bad is None else path.write_text(bad)
                    self.assertEqual(self.status_of_main(Fakes(tip_slot=1650, on_chain=0)), rk.EXIT_CONFIG)
                    self.assertEqual(rk.current_generation(self.keys), "gen-000000-00000000")
                    path.write_text(good)

        class NoDocker(Fakes):
            def tip(self):
                raise FileNotFoundError(2, "No such file or directory", "docker")

        self.assertEqual(self.status_of_main(NoDocker(tip_slot=1650, on_chain=0)), rk.EXIT_CONFIG)

    def test_what_fails_after_the_link_moved_ends_the_process_with_the_status_of_an_unfinished_rotation(self):
        for step, error in (("hangup", rk.RotationError(rk.EXIT_NODE_DOWN, "no such container")),
                            ("hangup", FileNotFoundError(2, "no docker")),
                            ("log_lines", rk.RotationError(rk.EXIT_CONFIG, "the log is a FIFO")),
                            ("log_lines", PermissionError(13, "Permission denied"))):
            with self.subTest(step, error=error):
                node = Fakes(tip_slot=1650, on_chain=0)
                with mock.patch.object(node, step, side_effect=error):
                    self.assertEqual(self.status_of_main(node), rk.EXIT_UNCONFIRMED)
                self.assertEqual(rk.current_generation(self.keys), "gen-000001-00000016")
                self.assertTrue((self.keys / "rotation.json").exists())
                self.assertEqual(self.generations(), ["gen-000000-00000000", "gen-000001-00000016"])
                self.assertEqual(self.status_of_main(node), rk.EXIT_OK)  # and the next run finishes it
                self.assertEqual(self.generations(), ["gen-000001-00000016"])
                self.setUp()

    def test_current_cannot_point_outside_the_key_directory(self):
        for target in ("..", ".", "../cold", "/"):
            rk.switch_link(self.keys, target)
            with self.assertRaises(rk.RotationError) as caught:
                self.go(Fakes(tip_slot=1650, on_chain=0))
            self.assertEqual(caught.exception.status, rk.EXIT_CONFIG, target)


class ParseTest(unittest.TestCase):
    def test_a_certificate_written_by_cardano_cli(self):
        cert = rk.parse_opcert(REAL_CERT)
        self.assertEqual((cert.counter, cert.start_period, cert.cold_vkey), (7, 12, COLD))
        self.assertEqual(cert.hot_vkey.hex(), "36ccb33224f2dc240c8c55dcc4d6163afcd6cd82dd20893495ba5d8b5ec190d8")

    def test_json_after_the_check_marks_cardano_cli_prints_first(self):
        out = ("\u2713 Operational certificate's KES period is within the correct KES period interval\n"
               "\u2713 The operational certificate counter agrees with the node protocol state counter\n"
               '{\n    "qKesNodeStateOperationalCertificateNumber": 1,\n    "qKesStartKesInterval": 3\n}\n')
        self.assertEqual(rk.json_in(out)["qKesNodeStateOperationalCertificateNumber"], 1)
        self.assertIsNone(rk.json_in("no object here"))
        self.assertIsNone(rk.json_in("{ not json"))

    def test_periods_counters_and_names(self):
        cert = rk.OpCert(bytes(32), 3, 10, COLD)
        self.assertEqual(rk.periods_left(cert, 10, 62), 62)
        self.assertEqual(rk.periods_left(cert, 71, 62), 1)
        self.assertEqual(rk.periods_left(cert, 72, 62), 0)
        self.assertEqual(rk.kes_period(129599, 129600), 0)
        self.assertEqual(rk.kes_period(129600, 129600), 1)
        self.assertEqual(rk.next_counter(5, None), 6)
        self.assertEqual(rk.next_counter(None, 8), 9)
        self.assertEqual(rk.next_counter(None, None), 1)
        self.assertEqual(rk.generation_name(7, 300), "gen-000007-00000300")


    def test_the_verification_key_of_a_signing_key_written_by_cardano_cli(self):
        text = envelope("KesSigningKey_ed25519_kes_2^6", b"\x59\x02\x60" + bytes(544) + bytes.fromhex(REAL_SKEY_END))
        self.assertEqual(rk.skey_vkey(text).hex(), REAL_VKEY)


class RotationTest(DriverTest):
    def test_enough_periods_left_changes_nothing(self):
        fakes = Fakes(tip_slot=1000, on_chain=0)  # period 10: 10 periods left, above the threshold of 5
        self.assertEqual(self.go(fakes), rk.EXIT_OK)
        self.assertEqual(fakes.signals, 0)
        self.assertEqual(self.generations(), ["gen-000000-00000000"])

    def test_a_certificate_running_low_is_replaced_and_the_old_pair_erased(self):
        fakes = Fakes(tip_slot=1650, on_chain=0)  # period 16: 4 left
        self.assertEqual(self.go(fakes), rk.EXIT_OK)
        self.assertEqual(fakes.issued, (1, 16))
        self.assertEqual(fakes.signals, 1)
        self.assertEqual(rk.current_generation(self.keys), "gen-000001-00000016")
        self.assertEqual(self.generations(), ["gen-000001-00000016"])
        self.assertFalse((self.keys / "rotation.json").exists())
        self.assertEqual((self.keys / "last-counter").read_text().strip(), "1")
        new = self.keys / "current"
        self.assertEqual(rk.parse_opcert((new / "node.cert").read_text()).start_period, 16)
        self.assertEqual(key_in(new / "kes.skey"), fakes.hot)
        self.assertEqual(fakes.in_force, fakes.hot)
        # nothing left to do now: the new certificate has 20 periods
        self.assertEqual(self.go(fakes), rk.EXIT_OK)
        self.assertEqual(fakes.signals, 1)

    def test_the_counter_is_one_above_the_chains(self):
        fakes = Fakes(tip_slot=1650, on_chain=41)
        self.go(fakes)
        self.assertEqual(fakes.issued[0], 42)

    def test_without_the_chains_counter_the_last_one_issued_here_stands_in(self):
        fakes = Fakes(tip_slot=1650, on_chain=None)
        (self.keys / "last-counter").write_text("9\n")
        self.go(fakes)
        self.assertEqual(fakes.issued[0], 10)

    def test_the_certificate_in_use_corrects_a_stale_last_counter(self):
        (self.keys / "gen-000000-00000000" / "node.cert").write_text(opcert_text(FIRST, 5, 0))
        for noted in ("3\n", None):
            (self.keys / "last-counter").unlink(missing_ok=True)
            if noted:
                (self.keys / "last-counter").write_text(noted)
            fakes = Fakes(tip_slot=1650, on_chain=None)
            with mock.patch.object(fakes, "run", side_effect=rk.RotationError(rk.EXIT_CONFIG, "no more")), \
                    mock.patch.object(rk, "next_counter", wraps=rk.next_counter) as counted, \
                    self.assertRaises(rk.RotationError):
                self.go(fakes)
            counted.assert_called_once_with(None, 5)

    def test_an_unusable_last_counter_stops_only_the_run_that_needs_it(self):
        noted = self.keys / "last-counter"
        noted.mkdir()
        self.assertEqual(self.go(Fakes(tip_slot=1650, on_chain=0)), rk.EXIT_OK)  # nor when it cannot be written
        self.assertFalse((self.keys / "rotation.json").exists())
        self.assertEqual(self.go(Fakes(tip_slot=3250, on_chain=1)), rk.EXIT_OK)  # and the next one that is due
        self.assertEqual(self.generations(), ["gen-000002-00000032"])
        with self.assertRaises(rk.RotationError) as caught:
            self.go(Fakes(tip_slot=4850, on_chain=None))
        self.assertEqual(caught.exception.status, rk.EXIT_CONFIG)
        noted.rmdir()
        noted.write_text("not a number")
        with self.assertRaises(rk.RotationError) as caught:
            self.go(Fakes(tip_slot=4850, on_chain=None))
        self.assertIn("last-counter does not hold a counter", str(caught.exception))

    def test_not_confirmed_leaves_both_pairs_and_the_next_run_finishes(self):
        fakes = Fakes(tip_slot=1650, on_chain=0, reply="silent")
        with self.assertRaises(rk.RotationError) as caught:
            self.go(fakes)
        self.assertEqual(caught.exception.status, rk.EXIT_UNCONFIRMED)
        self.assertEqual(self.generations(), ["gen-000000-00000000", "gen-000001-00000016"])
        self.assertTrue((self.keys / "rotation.json").exists())
        self.assertEqual(rk.current_generation(self.keys), "gen-000001-00000016")
        fakes.reply = "taken"
        self.assertEqual(self.go(fakes), rk.EXIT_OK)
        self.assertEqual(fakes.signals, 2)
        self.assertEqual(self.generations(), ["gen-000001-00000016"])
        self.assertFalse((self.keys / "rotation.json").exists())

    def test_a_crash_before_the_link_moved_is_finished(self):
        fakes = Fakes(tip_slot=1650, on_chain=0)
        # the state a crash leaves between recording the rotation and switching the link
        new = self.pair("gen-000001-00000016", kes_key(bytes([1]) * 32), 1, 16)
        (self.keys / "rotation.json").write_text(
            json.dumps({"old": "gen-000000-00000000", "new": new.name, "counter": 1, "startPeriod": 16}))
        self.assertEqual(self.go(fakes), rk.EXIT_OK)
        self.assertEqual(rk.current_generation(self.keys), new.name)
        self.assertEqual(self.generations(), [new.name])

    def test_a_refused_reload_puts_the_old_pair_back_and_keeps_the_new_one(self):
        fakes = Fakes(tip_slot=1650, on_chain=0, reply="refused")
        for run in (1, 2):
            with self.assertRaises(rk.RotationError) as caught:
                self.go(fakes)
            self.assertEqual(caught.exception.status, rk.EXIT_REFUSED)
            self.assertIn("(Counter: no)", str(caught.exception))
            self.assertIn("Settling a rotation by hand", str(caught.exception))
            self.assertEqual(rk.current_generation(self.keys), "gen-000000-00000000")
            self.assertEqual(self.generations(), ["gen-000000-00000000", "gen-000001-00000016"])
            self.assertTrue((self.keys / "rotation.json").exists())
            self.assertEqual((fakes.signals, fakes.generated), (2 * run, 1))  # the same pair again, and no other
        fakes.reply = "taken"
        self.assertEqual(self.go(fakes), rk.EXIT_OK)
        self.assertEqual((fakes.in_force, fakes.generated), (fakes.hot, 1))
        self.assertEqual(self.generations(), ["gen-000001-00000016"])

    def test_a_node_that_does_not_answer_changes_nothing(self):
        fakes = Fakes(tip_slot=1650, on_chain=0, tip=False)
        with self.assertRaises(rk.RotationError) as caught:
            self.go(fakes)
        self.assertEqual(caught.exception.status, rk.EXIT_NODE_DOWN)
        self.assertEqual(self.generations(), ["gen-000000-00000000"])

    def test_leftovers_of_a_crashed_run_are_erased(self):
        (self.keys / ".staging-gen-000001-00000015").mkdir()
        (self.keys / ".staging-gen-000001-00000015" / "kes.skey").write_text("half a key")
        fakes = Fakes(tip_slot=1000, on_chain=0)
        self.assertEqual(self.go(fakes), rk.EXIT_OK)
        self.assertEqual(self.generations(), ["gen-000000-00000000"])

    def test_a_certificate_that_names_another_key_is_not_installed(self):
        fakes = Fakes(tip_slot=1650, on_chain=0)
        fakes.cold_vkey = bytes(32)  # the fake cli issues it under another cold key
        with self.assertRaises(rk.RotationError) as caught:
            self.go(fakes)
        self.assertEqual(caught.exception.status, rk.EXIT_CONFIG)
        self.assertEqual(self.generations(), ["gen-000000-00000000"])
        self.assertEqual(fakes.signals, 0)

    def test_each_command_is_given_only_the_cold_key_file_it_reads(self):
        fakes = Fakes(tip_slot=1650, on_chain=0)
        self.assertEqual(self.go(fakes), rk.EXIT_OK)
        s = self.settings

        def beyond_work(command):
            return [m for m in fakes.mounts[command] if m[1] != "/work"]

        self.assertEqual(beyond_work("key-gen-KES"), [])
        self.assertEqual(beyond_work("new-counter"), [(s.cold_vkey, "/cold/cold.vkey", "ro")])
        self.assertEqual(beyond_work("issue-op-cert"), [(s.cold_skey, "/cold/cold.skey", "ro")])

    def test_cold_keys_of_any_name_are_mounted_under_the_names_the_commands_use(self):
        cold = pathlib.Path(self.tmp.name) / "cold"
        (cold / "cold.skey").rename(cold / "pool.skey")
        (cold / "cold.vkey").rename(cold / "pool.vkey")
        fakes = Fakes(tip_slot=1650, on_chain=0)
        self.assertEqual(self.go(fakes, cold_skey=cold / "pool.skey", cold_vkey=cold / "pool.vkey"), rk.EXIT_OK)
        self.assertEqual(fakes.mounts["new-counter"][-1], (cold / "pool.vkey", "/cold/cold.vkey", "ro"))
        self.assertEqual(fakes.mounts["issue-op-cert"][-1], (cold / "pool.skey", "/cold/cold.skey", "ro"))

    def test_a_missing_cold_key_stops_the_run_before_any_command(self):
        # `docker run -v` makes a directory of a host path that is not there
        (pathlib.Path(self.tmp.name) / "cold" / "cold.skey").unlink()
        fakes = Fakes(tip_slot=1650, on_chain=0)
        with self.assertRaises(rk.RotationError) as caught:
            self.go(fakes)
        self.assertEqual(caught.exception.status, rk.EXIT_CONFIG)
        self.assertEqual((fakes.generated, fakes.mounts), (0, {}))
        self.assertEqual(self.generations(), ["gen-000000-00000000"])

    def warnings(self, **changes):
        out = io.StringIO()
        with contextlib.redirect_stdout(out):
            self.assertEqual(self.go(Fakes(tip_slot=1000, on_chain=0), **changes), rk.EXIT_OK)
        return [e["message"] for e in map(json.loads, out.getvalue().splitlines()) if e["step"] == "warning"]

    def test_a_mainnet_run_with_the_cold_key_online_warns(self):
        self.assertEqual(self.warnings(), [])  # the settings of these tests name a test network
        (said,) = self.warnings(testnet_magic=None)
        self.assertIn("mainnet", said)
        self.assertIn(str(self.settings.cold_skey), said)
        self.assertIn("name it by digest", said)
        (said,) = self.warnings(testnet_magic=None, cli_image=rk.CLI_IMAGE)
        self.assertNotIn("name it by digest", said)
        self.settings.cold_skey.unlink()
        self.assertEqual(self.warnings(testnet_magic=None), [])


class Crash(BaseException):
    """The driver's process is gone: nothing after it runs either, no handler of the driver's included."""


class Dying:
    """Runs the driver until the `limit`th step that changes the disk or speaks to the node, and dies before it."""
    STEPS = ("replace", "rename", "unlink", "rmdir", "symlink", "mkdir", "write", "fsync", "fchmod")

    def __init__(self, limit):
        self.limit, self.taken = limit, 0

    def step(self, real):
        def stepped(*args, **kwargs):
            if self.taken >= self.limit:
                raise Crash()
            self.taken += 1
            return real(*args, **kwargs)
        return stepped

    @contextlib.contextmanager
    def around(self, node):
        with contextlib.ExitStack() as patches:
            for name in self.STEPS:
                patches.enter_context(mock.patch.object(rk.os, name, self.step(getattr(os, name))))
            for name in ("run", "hangup", "log_lines"):
                patches.enter_context(mock.patch.object(node, name, self.step(getattr(node, name))))
            yield


class RecoveryTest(DriverTest):
    """The run is stopped before every step it takes, and run again: at most one rotation is outstanding, and nothing is
    erased before the node's word."""
    OLD, NEW, HOT = "gen-000000-00000000", "gen-000001-00000016", kes_key(bytes([1]) * 32)

    def node(self, reply="taken"):
        node = Fakes(tip_slot=1650, on_chain=0, reply=reply)
        node.keys = self.keys
        return node

    def attempt(self, node, **changes):
        """The exit status of a run, and its message if it failed."""
        with contextlib.redirect_stdout(io.StringIO()):
            try:
                return self.go(node, **{"confirm_timeout": 0.005, **changes}), ""
            except rk.RotationError as error:
                return error.status, str(error)

    def status(self, node, **changes):
        return self.attempt(node, **changes)[0]

    def pairs(self):
        """The whole pairs on disk: the key and the counter of each, by its directory."""
        found = {}
        for gen in self.keys.glob("gen-*"):
            if (gen / "kes.skey").is_file() and (gen / "node.cert").is_file():
                cert, hot = rk.parse_opcert((gen / "node.cert").read_text()), key_in(gen / "kes.skey")
                if hot == cert.hot_vkey:
                    found[gen.name] = (hot, cert.counter)
        return found

    def assert_safe(self, node, context=None):
        whole = self.pairs().values()
        self.assertIsNotNone(node.loaded()[1], context)  # what a restart would read
        self.assertIn(node.in_force, [hot for hot, _ in whole], context)  # what the node signs with, and writes back
        self.assertTrue([n for _, n in whole if node.on_chain <= n <= node.on_chain + 1], context)  # what the chain takes

    def empty(self):
        for path in list(self.keys.iterdir()):
            if path.is_dir() and not path.is_symlink():
                for child in path.iterdir():
                    child.unlink()
                path.rmdir()
            else:
                path.unlink()

    def fresh(self):
        self.empty()
        self.pair(self.OLD, FIRST, 0, 0)
        rk.switch_link(self.keys, self.OLD)

    def recorded(self, link, old=OLD):
        """What main's driver, and this one, leave after the record of a rotation: `current` moved or not."""
        self.fresh()
        gen = self.pair(self.NEW, self.HOT, 1, 16)
        (gen / "READY").write_text("")
        (self.keys / "rotation.json").write_text(
            json.dumps({"old": old, "new": self.NEW, "counter": 1, "startPeriod": 16}))
        rk.switch_link(self.keys, link)
        return gen

    def stopped_everywhere(self, prepare, least):
        """The node, after the run that follows `prepare()` was stopped before each step in turn, until a run ends by
        itself, which takes at least `least` steps."""
        for limit in range(1000):
            self.fresh()
            node = prepare()
            try:
                with Dying(limit).around(node):
                    self.status(node)
            except Crash:
                self.assert_safe(node, f"stopped before step {limit}")
                yield f"stopped before step {limit}", node
            else:
                self.assertGreaterEqual(limit, least)
                return
        self.fail("the run never ended")

    def test_a_rotation_stopped_anywhere_is_finished_with_the_pair_it_recorded(self):
        for restarts in (False, True):
            for context, node in self.stopped_everywhere(self.node, 30):
                unfinished = (self.keys / "rotation.json").exists()
                recorded = unfinished or (self.keys / self.NEW).exists()
                self.assertTrue(unfinished or not recorded or not (self.keys / self.OLD).exists(), context)
                offered = node.hot if recorded else None
                if restarts:
                    node.take("forgeStarted")
                    self.assert_safe(node, context)
                self.assertEqual(self.status(node), rk.EXIT_OK, context)
                self.assert_safe(node, context)
                self.assertEqual(self.pairs(), {self.NEW: (node.in_force, 1)}, context)
                self.assertEqual(self.generations(), [self.NEW], context)
                self.assertFalse((self.keys / "rotation.json").exists(), context)
                if recorded:
                    self.assertEqual((node.in_force, node.generated), (offered, 1), context)
                if unfinished:
                    self.assertEqual((self.keys / "last-counter").read_text(), "1\n", context)

    def test_a_refusal_stopped_anywhere_erases_nothing(self):
        for restarts in (False, True):
            for context, node in self.stopped_everywhere(lambda: self.node("refused"), 25):
                recorded = (self.keys / "rotation.json").exists()
                offered = node.hot if recorded else None
                if restarts:
                    node.take("forgeStarted")  # it takes what `current` names, refused or not when it was signalled
                for _ in range(2):
                    self.assertEqual(self.status(node), rk.EXIT_REFUSED, context)
                    self.assert_safe(node, context)
                    self.assertEqual(rk.current_generation(self.keys), self.OLD, context)
                    self.assertEqual(len(self.pairs()), 2, context)
                    if recorded:
                        self.assertEqual((self.pairs()[self.NEW][0], node.generated), (offered, 1), context)
                node.reply = "taken"
                self.assertEqual(self.status(node), rk.EXIT_OK, context)
                self.assertEqual(self.pairs(), {self.NEW: (node.hot, 1)}, context)

    def test_a_pair_taken_after_the_time_was_up_survives_a_later_refusal(self):
        def late():
            node = self.node("silent")
            self.assertEqual(self.status(node), rk.EXIT_UNCONFIRMED)
            node.take()
            node.events.clear()  # a container made anew has an empty log
            node.reply = "refused"
            return node

        for context, node in self.stopped_everywhere(late, 5):
            self.assertEqual(node.in_force, node.hot, context)
            self.assertEqual(self.status(node), rk.EXIT_REFUSED, context)
            self.assert_safe(node, context)
            self.assertEqual(sorted(self.pairs()), [self.OLD, self.NEW], context)

    def test_only_the_last_credential_event_confirms(self):
        def line(event, counter=1, start=16, **fields):
            return {"event": event, "opCertCounter": counter, "kesStart": start, **fields}

        taken, refused, started = line("kesReloaded"), line("kesReloadRefused"), line("forgeStarted")
        on = line("blockForgingUpdate", enabled="EnabledBlockForging")
        off = line("blockForgingUpdate", enabled="DisabledBlockForging")
        for events, verdict in (([], None), ([taken], "taken"), ([taken, on, line("forgedBlock")], "taken"),
                                ([started], None), ([taken, started], None), ([started, taken], "taken"),
                                ([taken, off], None), ([off, taken, on], "taken"), ([taken, refused], "refused"),
                                ([refused, taken], "taken"), ([taken, line("kesReloaded", counter=0, start=0)], None),
                                ([line("kesReloaded", start=15)], None), ([line("kesReloaded", counter=2)], None)):
            with self.subTest([e["event"] for e in events]):
                self.assertEqual(rk.confirmation(events, 1, 16), verdict)

    def test_a_start_with_the_new_pair_does_not_erase_the_previous_one(self):
        node = self.node("silent")
        node.hangup = lambda: node.take("forgeStarted")  # restarted as it was signalled
        self.assertEqual(self.status(node), rk.EXIT_UNCONFIRMED)
        self.assertEqual(sorted(self.pairs()), [self.OLD, self.NEW])
        del node.hangup
        node.reply = "taken"
        self.assertEqual(self.status(node), rk.EXIT_OK)

    def test_a_line_that_was_there_before_the_signal_confirms_nothing(self):
        self.recorded(self.NEW)
        node = self.node("silent")
        node.events.append({"event": "kesReloaded", "at": "2026-12-29T00:00:00Z", "opCertCounter": 1, "kesStart": 16})
        self.assertEqual(self.status(node), rk.EXIT_UNCONFIRMED)  # its time is later: the clock was set back since
        self.assertEqual(sorted(self.pairs()), [self.OLD, self.NEW])

    def test_a_log_that_cannot_be_read_is_not_an_empty_one(self):
        def logs(status, out="", err=""):
            return lambda command, **_: rk.subprocess.CompletedProcess(command, status, out, err)

        def node(runner, **changes):
            return rk.Node(rk.dataclasses.replace(self.settings, **changes), cli=None, runner=runner)

        since = "2026-12-28T12:00:00.250Z"
        for failing in (node(logs(1, err="Error response from daemon")), node(None, log_file=self.keys / "none.log")):
            with self.assertRaises((rk.RotationError, FileNotFoundError)):
                failing.log_lines(since)
            here = self.node("silent")
            here.log_lines = failing.log_lines
            self.assertEqual(self.status(here), rk.EXIT_UNCONFIRMED)
            self.assertEqual(sorted(self.pairs()), [self.OLD, self.NEW])
            self.fresh()

        def lines(*times):
            return "".join(json.dumps({"event": "e", "at": at}) + "\n" for at in times)

        # two streams, and as many decimals as each time needs
        out = lines("2026-12-28T12:00:00Z", "2026-12-28T12:00:00.250001Z", "2026-12-28T12:00:02Z")
        err = lines("2026-12-28T12:00:00.25Z", "2026-12-28T12:00:01.5Z", "yesterday") + "not JSON\n"
        self.assertEqual([e["at"][17:] for e in node(logs(0, out, err)).log_lines(since)],
                         ["00.25Z", "00.250001Z", "01.5Z", "02Z"])

    def test_a_refusal_after_the_erasure_began_leaves_the_link_at_the_new_pair(self):
        self.recorded(self.NEW)
        old = self.keys / self.OLD
        (old / "kes.skey").write_bytes(bytes(100))
        before = {p.name: p.read_bytes() for p in old.iterdir()}
        node = self.node("refused")
        node.in_force = self.HOT
        self.assertEqual(self.status(node), rk.EXIT_UNCONFIRMED)
        self.assert_safe(node)
        self.assertEqual((rk.current_generation(self.keys), node.signals), (self.NEW, 1))
        self.assertEqual({p.name: p.read_bytes() for p in old.iterdir()}, before)
        node.reply = "taken"
        self.assertEqual(self.status(node), rk.EXIT_OK)
        self.assertEqual(self.generations(), [self.NEW])

    def test_a_new_pair_an_earlier_version_began_to_erase_is_not_offered(self):
        def damaged(gen, what):
            key = gen / "kes.skey"
            if what == "only the stage left":
                key.rename(gen / "kes.skey.next")
            elif what == "key overwritten":
                key.write_bytes(bytes(key.stat().st_size))
            elif what == "key cut short":
                key.write_text(envelope("KesSigningKey_ed25519_kes_2^6", b"\x59\x02\x60" + bytes(100)))
            elif what == "key damaged, not erased":  # its stage may be of an earlier period
                (gen / "kes.skey.next").write_text(key.read_text())
                key.write_text(key.read_text()[:500])
            elif what == "stage of another key":
                (gen / "kes.skey.next").write_text(skey_text(FIRST))
                key.write_bytes(bytes(100))
            elif what == "key of another pair":  # whose stage is the right one: the node does not look at it
                key.rename(gen / "kes.skey.next")
                key.write_text(skey_text(FIRST))
            elif what == "key too large":
                os.truncate(key, 1 << 40)
            elif what == "certificate a FIFO":
                (gen / "node.cert").unlink()
                os.mkfifo(gen / "node.cert")
            else:
                (gen / "node.cert").unlink()

        for what in ("only the stage left", "key overwritten", "key cut short", "key of another pair", "key too large",
                     "key damaged, not erased", "stage of another key",
                     "certificate a FIFO", "certificate gone"):
            for link in (self.OLD, self.NEW):  # as the run was stopped, and as its next run then left it
                with self.subTest(what, link=link):
                    gen = self.recorded(link)
                    damaged(gen, what)
                    left = sorted(p.name for p in gen.iterdir())
                    node = self.node()
                    node.in_force = None  # stopped before the signal that switches forging on again
                    for _ in range(2):
                        status, message = self.attempt(node)
                        self.assertEqual(status, rk.EXIT_UNCONFIRMED)
                        self.assertIn("Settling a rotation by hand", message)
                        self.assertEqual((rk.current_generation(self.keys), node.in_force), (self.OLD, FIRST))
                        self.assertEqual(sorted(p.name for p in gen.iterdir()), left)
                    self.settle_by_hand(self.OLD)
                    self.assertEqual(self.status(node), rk.EXIT_OK)
                    self.assertEqual(self.pairs(), {self.NEW: (node.hot, 1)})

    def test_a_file_that_cannot_be_read_says_nothing_about_its_pair(self):
        self.recorded(self.NEW)
        node, real = self.node(), os.open

        def failing(path, *args, **kwargs):
            if str(path).endswith(f"{self.NEW}/kes.skey"):
                raise OSError(errno.EIO, "Input/output error", str(path))
            return real(path, *args, **kwargs)

        with mock.patch.object(rk.os, "open", failing):
            self.assertEqual(self.status(node), rk.EXIT_UNCONFIRMED)
        self.assertEqual((rk.current_generation(self.keys), node.signals), (self.NEW, 0))
        self.assertEqual(sorted(self.pairs()), [self.OLD, self.NEW])

    def test_a_record_of_a_pair_that_is_not_there_is_dropped_and_another_issued(self):
        for link in (self.OLD, self.NEW):
            with self.subTest(link=link):
                gen = self.recorded(link)
                gen.rename(pathlib.Path(tempfile.mkdtemp(dir=self.tmp.name)) / "gone")
                node = self.node()
                node.in_force = None
                self.assertEqual(self.status(node, threshold=0), rk.EXIT_OK)  # not due: only the previous pair is back
                self.assertEqual((rk.current_generation(self.keys), node.in_force), (self.OLD, FIRST))
                self.assertFalse((self.keys / "rotation.json").exists())
                self.assertEqual(self.status(node), rk.EXIT_OK)
                self.assertEqual(self.pairs(), {self.NEW: (node.hot, 1)})
        # and with nothing to go back to, nothing is changed
        gen = self.recorded(self.NEW)
        gen.rename(pathlib.Path(tempfile.mkdtemp(dir=self.tmp.name)) / "gone")
        (self.keys / self.OLD / "kes.skey").unlink()
        self.assertEqual(self.status(self.node()), rk.EXIT_UNCONFIRMED)
        self.assertTrue((self.keys / "rotation.json").exists())
        self.assertEqual(rk.current_generation(self.keys), self.NEW)

    def stopped_before_the_rename(self):
        """A node, after a run that was stopped when it had recorded the rotation and not yet moved the pair."""
        node = self.node()
        with mock.patch.object(rk.os, "rename", side_effect=Crash), self.assertRaises(Crash):
            self.status(node)
        self.assertFalse((self.keys / self.NEW).exists())
        self.assertTrue((self.keys / "rotation.json").exists())
        return node

    def test_a_recorded_pair_that_was_not_moved_into_place_is_used(self):
        for old in ("whole", "damaged"):
            with self.subTest(old=old):
                self.fresh()
                node = self.stopped_before_the_rename()
                hot = node.hot
                if old == "damaged":
                    (self.keys / self.OLD / "kes.skey").write_text("{")
                self.assertEqual(self.status(node), rk.EXIT_OK)
                self.assertEqual((node.in_force, node.generated), (hot, 1))
                self.assertEqual(self.generations(), [self.NEW])

    def test_a_staging_directory_that_is_not_the_recorded_pair_is_not_used(self):
        for what in ("incomplete", "other numbers", "other key"):
            with self.subTest(what):
                self.fresh()
                node = self.stopped_before_the_rename()
                staging = self.keys / f".staging-{self.NEW}"
                if what == "incomplete":
                    (staging / "READY").unlink()
                elif what == "other numbers":
                    (staging / "node.cert").write_text(opcert_text(node.hot, 2, 16))
                else:
                    (staging / "kes.skey").write_text(skey_text(FIRST))
                hot = node.hot
                self.assertEqual(self.status(node), rk.EXIT_OK)
                self.assertEqual((node.in_force, node.generated), (node.hot, 2))
                self.assertNotEqual(node.hot, hot)

    def test_a_recorded_pair_survives_a_failure_to_force_it_to_disk(self):
        for entry in ("rotation.json", self.NEW):  # after the rename of the record, and of the pair
            with self.subTest(entry):
                self.fresh()
                node, sync = self.node(), os.fsync

                def failing(fd):
                    if (self.keys / entry).exists() and os.path.samestat(os.fstat(fd), os.stat(self.keys)):
                        raise OSError(errno.EIO, "Input/output error")
                    sync(fd)

                with mock.patch.object(rk.os, "fsync", failing):
                    self.assertEqual(self.status(node), rk.EXIT_CONFIG)
                hot = node.hot
                self.assertEqual(self.status(node), rk.EXIT_OK)
                self.assertEqual((node.in_force, node.generated), (hot, 1))

    def test_an_error_in_looking_for_the_pair_does_not_drop_its_record(self):
        look = os.lstat

        def failing(path, *args, **kwargs):
            if str(path).endswith(self.NEW):
                raise OSError(errno.EIO, "Input/output error", str(path))
            return look(path, *args, **kwargs)

        self.recorded(self.OLD)
        node = self.node()
        with mock.patch.object(rk.os, "lstat", failing):
            self.assertEqual(self.status(node), rk.EXIT_UNCONFIRMED)
            self.assertTrue((self.keys / "rotation.json").exists())
            self.assertEqual(node.signals, 0)
            self.fresh()
            self.assertEqual(self.status(node), rk.EXIT_CONFIG)  # nor is anything issued under a name not seen to be free
            self.assertEqual(node.generated, 0)

    def test_only_a_confirmation_counts_as_a_rotation(self):
        settings = rk.dataclasses.replace(self.settings, observed={})
        node = self.node()
        with mock.patch.object(rk, "finish", return_value=False), contextlib.redirect_stdout(io.StringIO()), \
                self.assertRaises(rk.RotationError) as caught:
            rk.run(settings, cli=node, node=node)
        self.assertEqual(caught.exception.status, rk.EXIT_UNCONFIRMED)
        self.assertNotIn("rotated", settings.observed)

    def test_no_stop_in_the_erasure_leaves_a_stage_beside_an_overwritten_key(self):
        def prepare():
            node = self.node()
            stage = self.keys / self.OLD / "kes.skey.next"  # an exchange of the node's was interrupted: an earlier period
            stage.write_text(skey_text(FIRST))
            return node

        stops = 0
        for context, _ in self.stopped_everywhere(prepare, 30):
            old = self.keys / self.OLD
            if (old / "kes.skey").exists() and key_in(old / "kes.skey") is None:
                stops += 1
                self.assertFalse((old / "kes.skey.next").exists(), context)
        self.assertGreater(stops, 0)
        # and the removal of the stage is forced to disk before the key is touched
        self.fresh()
        node, steps, sync, write, unlink = prepare(), [], os.fsync, os.write, os.unlink
        old, key = os.stat(self.keys / self.OLD), os.stat(self.keys / self.OLD / "kes.skey")

        def synced(fd):
            steps.append("sync" if os.path.samestat(os.fstat(fd), old) else "")
            sync(fd)

        def written(fd, data):
            steps.append("key" if os.path.samestat(os.fstat(fd), key) else "")
            return write(fd, data)

        def unlinked(path, *args, **kwargs):
            steps.append("stage gone" if path == "kes.skey.next" else "")
            unlink(path, *args, **kwargs)

        with mock.patch.object(rk.os, "fsync", synced), mock.patch.object(rk.os, "write", written), \
                mock.patch.object(rk.os, "unlink", unlinked):
            self.assertEqual(self.status(node), rk.EXIT_OK)
        self.assertEqual([step for step in steps if step][:3], ["stage gone", "sync", "key"])

    def test_the_stage_is_looked_for_beside_the_file_a_linked_key_leads_to(self):
        gen = self.recorded(self.OLD)
        apart = pathlib.Path(tempfile.mkdtemp(dir=self.tmp.name)) / "hot.skey"
        key = (gen / "kes.skey").read_bytes()
        apart.write_bytes(bytes(100) + key[100:])
        (gen / "kes.skey").unlink()
        (gen / "kes.skey").symlink_to(apart)
        self.assertFalse(rk.loadable(gen))
        (gen / "kes.skey.next").write_bytes(key)
        self.assertFalse(rk.loadable(gen))
        apart.with_name("hot.skey.next").write_bytes(key)
        self.assertTrue(rk.loadable(gen))

    def test_the_time_of_a_signal_has_the_decimals_of_the_clock(self):
        with mock.patch.object(rk.time, "time_ns", side_effect=[1792292758_023400000, 1792292758_023900001]):
            first, second = CLOCK(), CLOCK()
        self.assertEqual((first[-11:], second[-11:]), (".023400000Z", ".023900001Z"))
        self.assertLess(rk.instant(first), rk.instant(second))

    def test_the_link_is_on_disk_before_the_previous_pair_is_overwritten(self):
        # the run that moved it may have been stopped before it forced it there
        self.recorded(self.NEW)
        key = os.stat(self.keys / self.OLD / "kes.skey").st_ino
        steps, sync, write, node = [], os.fsync, os.write, self.node()

        def synced(fd):
            steps.append("sync" if os.path.samestat(os.fstat(fd), os.stat(self.keys)) else "")
            sync(fd)

        def written(fd, data):
            steps.append("erase" if os.fstat(fd).st_ino == key else "")
            return write(fd, data)

        with mock.patch.object(rk.os, "fsync", synced), mock.patch.object(rk.os, "write", written):
            self.assertEqual(self.status(node), rk.EXIT_OK)
        self.assertIn("erase", steps)
        self.assertIn("sync", steps[:steps.index("erase")])

    def test_a_reload_logged_between_the_look_at_the_log_and_the_signal_confirms_nothing(self):
        self.recorded(self.NEW)
        node = self.node("silent")
        lines = node.log_lines

        def late(since):
            seen = lines(since)
            if not node.signals:
                node.log("kesReloaded", opCertCounter=1, kesStart=16)
            return seen

        node.log_lines = late
        self.assertEqual(self.status(node), rk.EXIT_UNCONFIRMED)
        self.assertEqual(sorted(self.pairs()), [self.OLD, self.NEW])

    def test_a_key_that_was_being_erased_with_its_stage_is_a_pair_the_node_can_load(self):
        gen = self.recorded(self.OLD)
        key = (gen / "kes.skey").read_bytes()
        (gen / "kes.skey.next").write_bytes(key)
        (gen / "kes.skey").write_bytes(bytes(100) + key[100:])  # a part of the zeros reached the disk
        node = self.node()
        self.assertEqual(self.status(node), rk.EXIT_OK)
        self.assertEqual((node.in_force, self.generations()), (self.HOT, [self.NEW]))

    def test_a_link_someone_else_moved_stops_the_run(self):
        self.recorded(self.OLD)
        self.pair("gen-000005-00000005", kes_key(bytes([5]) * 32), 5, 5)
        rk.switch_link(self.keys, "gen-000005-00000005")
        node, before = self.node(), self.pairs()
        self.assertEqual(self.status(node), rk.EXIT_UNCONFIRMED)
        self.assertEqual((self.pairs(), node.signals), (before, 0))
        self.assertEqual(rk.current_generation(self.keys), "gen-000005-00000005")

    def test_a_link_moved_while_the_node_answers_stops_the_erasure(self):
        self.recorded(self.NEW)
        node = self.node()
        lines = node.log_lines

        def moved(since):
            if node.signals:
                rk.switch_link(self.keys, self.OLD)
            return lines(since)

        node.log_lines = moved
        self.assertEqual(self.status(node), rk.EXIT_UNCONFIRMED)
        self.assertEqual(sorted(self.pairs()), [self.OLD, self.NEW])

    def test_a_refused_pair_that_is_its_own_predecessor_is_kept(self):
        # recorded by an earlier version, with a threshold so high that the pair in use was due
        self.recorded(self.NEW, old=self.NEW)
        node = self.node("refused")
        self.assertEqual(self.status(node), rk.EXIT_UNCONFIRMED)
        self.assertIn(self.NEW, self.pairs())
        node.reply = "taken"
        self.assertEqual(self.status(node), rk.EXIT_OK)
        self.assertIn(self.NEW, self.pairs())

    def test_the_pair_in_use_is_never_issued_over(self):
        for name in (self.NEW, "first"):
            with self.subTest(name):
                self.empty()
                self.pair(name, self.HOT, 1, 16)
                rk.switch_link(self.keys, name)
                node = self.node()  # the pool has not made a block with it
                self.assertEqual(self.status(node, threshold=30), rk.EXIT_CONFIG)
                self.assertEqual((node.generated, node.signals, node.loaded()[1]), (0, 0, self.HOT))

    def settle_by_hand(self, name):
        """What forging.md says of the files: `current` names `name`, the other is elsewhere, and no record is left."""
        rk.switch_link(self.keys, name)
        for gen in self.keys.glob("gen-*"):
            if gen.name != name:
                gen.rename(pathlib.Path(tempfile.mkdtemp(dir=self.tmp.name)) / gen.name)
        (self.keys / "rotation.json").unlink()

    def test_two_pairs_refused_with_time_left_are_settled_with_a_new_one(self):
        for old in (self.OLD, self.NEW):  # the second: a record of an earlier version, of one pair twice
            with self.subTest(old=old):
                self.recorded(self.NEW, old=old)
                node = self.node()
                node.on_chain, node.tip_slot = 5, 1700
                self.assertEqual(self.status(node), rk.EXIT_REFUSED if old == self.OLD else rk.EXIT_UNCONFIRMED)
                self.settle_by_hand(self.NEW)
                self.assertEqual(self.status(node), rk.EXIT_OK)  # not due, which says nothing about the node
                self.assertEqual((node.generated, node.on_chain), (0, 5))
                self.assertEqual(self.status(node, threshold=20), rk.EXIT_OK)  # maxKESEvolutions
                self.assertEqual(self.pairs(), {"gen-000006-00000017": (node.hot, 6)})
                self.assertEqual(node.in_force, node.hot)

    def test_a_pair_that_expired_is_settled_by_hand_and_the_next_run_issues_another(self):
        self.recorded(self.OLD)
        node = self.node("refused")
        node.tip_slot = 4000  # both have
        self.assertEqual(self.status(node), rk.EXIT_REFUSED)
        self.assertEqual(node.generated, 0)
        self.settle_by_hand(self.OLD)
        node.reply = "taken"
        self.assertEqual(self.status(node), rk.EXIT_OK)
        self.assertEqual(self.pairs(), {"gen-000001-00000040": (node.hot, 1)})


class SettingsTest(unittest.TestCase):
    def test_the_images_beside_signing_keys_are_named_by_digest(self):
        root = SCRIPT.parents[2]
        default = rk.parse_args(["--key-dir", "/k", "--cold-skey", "/c", "--socket", "/s", "--shelley-genesis", "/g"], {})
        images = {"--cli-image": default.cli_image}
        for compose in sorted((root / "ops").rglob("compose*.yaml")):
            for line in compose.read_text().splitlines():
                key, _, value = line.strip().partition(":")
                if key == "image":
                    images[f"{compose.relative_to(root)}: {value.strip()}"] = value.strip()
        self.assertGreaterEqual(len(images), 6)
        for where, image in images.items():
            self.assertRegex(image, r"^[^@\s]+:[^@\s]+@sha256:[0-9a-f]{64}$", where)
        self.assertIn(f"ROTATE_KES_CLI_IMAGE={rk.CLI_IMAGE}\n", (SCRIPT.parent / "rotate-kes.env.example").read_text())

    def test_flags_beat_the_environment_file_beats_defaults(self):
        with tempfile.TemporaryDirectory() as tmp:
            env = pathlib.Path(tmp) / "rotate.env"
            env.write_text("# comment\nROTATE_KES_KEY_DIR=/k\nROTATE_KES_COLD_SKEY='/c/cold.skey'\n"
                           "ROTATE_KES_SOCKET=/s\nROTATE_KES_SHELLEY_GENESIS=/g\nROTATE_KES_THRESHOLD=7\n")
            s = rk.parse_args(["--env-file", str(env), "--threshold", "3"], {})
            self.assertEqual((str(s.key_dir), str(s.cold_vkey), s.threshold), ("/k", "/c/cold.vkey", 3))
            s = rk.parse_args(["--env-file", str(env)], {})
            self.assertEqual(s.threshold, 7)
            self.assertIsNone(s.testnet_magic)


if __name__ == "__main__":
    unittest.main()
