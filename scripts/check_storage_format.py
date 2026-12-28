#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""STORAGE FORMAT CHANGE guard: persisted formats are frozen until Scarab leaves pre-release (FMT-1).

The guard computes the persisted-format surface from the tree and compares it with the committed manifest
`docs/data/storage-format.json`. Any difference fails, with a message that starts `STORAGE FORMAT CHANGE` and
points to FMT-1 (docs/design-rules.md). The surface is:

- `registry`: what `PersistedFormat.scala` declares: the `FormatVersion` cases, each `FileKind`'s label, families
  and history (version and identifier), the `readableFrom` cases, the `UtxoKeyLayout` cases and the current one,
  the `FormatLoss` cases, and a digest of the file's code;
- `magics`: every eight-byte format magic (`SCRB...`, `CSL...`) written as a string literal in a `src/main` Scala
  source of any module, by file, so that a new magic anywhere is seen;
- `migrations`: the registered snapshot steps of `SnapshotMigration.scala` (the `converted` chains and the `step`
  pairs), the `fromV<n>` conversions each `SnapshotV<n>` defines, and the files that implement `Migration[F]`.
  They must agree with the registry: one step between each pair of consecutive readable snapshot versions, each
  conversion defined by its `SnapshotV<n>`, and each `converted` chain the steps from its version to the current
  one; a tree in which they do not is refused, whatever the manifest says;
- `format_sources`: a code digest of each source that is nothing but persisted-format code: the readers and writers
  of the snapshot versions (`SnapshotV<n>.scala`), the sidecar schema, the checkpoint binding and its digest, the
  snapshot migration, the generic migration and atomic replacement, the storage codec and its instances, the
  network identity record and its file, the layout of the Leios endorser-block store (`LeiosStoreLayout`: its
  version, families, keys and records), and the codecs of the Haskell ledger state that a V10 snapshot's body holds
  (`HASKELL_STATE_SOURCES`, in `haskell/state`: the codec traits from `VocabularyCodecs` to `LedgerFileCodecs`, the
  objects they write with, `Envelope`, `Wire`, `Record`, `Params`, `ConwayCodecs` and `NodeOrders`, and the choice of
  those codecs by layout, `HaskellStateCodecs`, `HaskellLedgerFile`, `HaskellState`, `ReferenceLayout` and
  `ProposalsReading`), with the CBOR writer and the codec base they write through (`RUNTIME_SOURCES`,
  `models.runtime`'s `Writer` and `Codec`). The state codecs also write node-to-client answers and a Haskell node's
  `state` file for import and export, and the writer and the codec base write every codec of the models runtime; an
  edit made for those is a storage format change too;
- `format_members`: a code digest of each persisted-format definition in a file that also holds other code: the
  UTxO store's key and value coding (`UtxoStore.Coding`), the memory store's `utxo.bin` (`MemoryUtxoStore`'s
  `checkpoint` and `restore`), the RocksDB store's stamp key, its writes and stamp read and its companion (key
  layouts and their conversion), the immutable store's index and `format` file (`FileImmutableStore`'s magic,
  sizes, entry codec and migrations), the volatile log's records (`VolatileRecord`, `VolatileStore`'s sizes,
  kinds, flags, codec and file names), the snapshot file's checksum and name (`FileLedgerSnapshots`) and the
  checkpoint directory's name (`StateBacking.stem`), and the definitions of other packages on the write and read
  path of a V10 snapshot's Haskell state: the pool relays' reading and writing (`object PoolRelays`, the octets of
  a relay's addresses, its port), the conversions of a pool's future parameters both ways (`Convert`) and the
  reading of their metadata at the state's decoder version (`PoolMetadata.read`, `PoolParams.metadataAt` and the
  URL's limit, the `CborRead` and `ByteStrings` readers they use, the hashes' sizes and the margin's bound), the
  keys and readers of a stored parameter update (`ConwayParam`, `ConwayParamUpdate.decodeStored`), the orders its
  maps and sets are written in (`Sorted`, the hash, coin, credential, `DRep`, `WithOrigin`, `Word64`, `Ptr` and
  `Voter` orders, `Bytes.compareTo`), the era indices (`enum Era`), the layout of each reference build
  (`StateLayout.of`) and the CBOR decoder the body is read with (`Cbor`'s limits and decoder, the `Document` an
  item's value is read from). A definition is its header line and what follows while a bracket it opened is open or
  the lines are indented under it;
- `frozen_schemas`: a code digest of each frozen schema (`SnapshotSidecarV<n>.scala`, `Frozen*.scala`);
- `goldens`: for `CodecSuite`, `FormatGoldenSuite`, `SnapshotGoldenSuite`, and `V10BodyGoldenSuite` with its cases
  (`V10BodyCases`), every string literal (the golden bytes, fingerprints, magics and file hashes, and the test
  names) and a code digest;
- `previous_version_suites`: a code digest of each suite that reads a previous version (`*Migration*Suite`,
  `NetworkIdentity*Suite` in the storage test packages);
- `fixtures`: the SHA-256 of every file under `fixtures/snapshot-*` and `fixtures/network-identity-*` but their
  Markdown (the READMEs that record provenance), the golden V10 bodies of `fixtures/snapshot-v10-bodies` among
  them.

A code digest is of the source without its comments, each removed at the token boundary it stands on (`lex`), with
trailing white space and empty lines dropped outside string literals; literals, indentation and the separation of
tokens are kept as written, so a comment edit, inline or on a line of its own, does not fire and a change of meaning
does. A missing anchor (a file, a definition, a parse that finds nothing) is a STORAGE FORMAT CHANGE too, never a
smaller surface. Whatever the surface is, the snapshot kind must stay readable from V8 with a registered migration
path from V8 to its current version: deployed stores are V8 (FMT-1).

The guard does not see a persisted byte that none of these pins: a layout written inline in the rest of a file it
reads in part (the immutable store's chunk and index file names in its `open` and preflight code, the RocksDB
options in the store's class), or an encoding defined in a file not listed here. Of the Haskell state, it does not
see the codecs no V10 snapshot reaches (`UtxoCodecs`, `DijkstraCodecs`, the tables, `meta` file and checksum of a
Haskell node's snapshot directory, the ancillary manifest), the definitions of other packages it does not list
(the decoders the state codecs use for transactions and node-to-client answers, a script's kind and its tag, the
ledger's types themselves) and the reference build's name in a V10 header (`ReferenceBuild`). The golden V10 bodies
of `fixtures/snapshot-v10-bodies`, which `fixtures` pins and `V10BodyGoldenSuite` reads and writes again, catch a
change of those bytes from code no definition here holds. Its docstring is the list of what it sees.

The manifest holds the surface and the record of the approval that admitted it. Its `approval` entry holds
`question`, `asked_at`, `decision` and `decided_at` (UTC ISO 8601 with seconds and `Z`, decided after asked, not
in the future), all nonempty, the question naming the storage format, and `surface_sha256`, the digest of the
surface it admits. The question is recorded as it was asked and the decision in neutral words, never as the owner's
exact answer. That entry RECORDS an approval the owner gave in the chat session doing the work, in answer to the
question asked there before the change was written. It is evidence of that decision, never an approval itself: this
guard checks only its presence and its form, and cannot see whether the owner gave it. With no approval entry the
surface must be the baseline this guard pins (`BASELINE_SURFACE_SHA256`), the surface of `main` when the freeze
began, which records what existed and approves nothing.

`FORMAT_CHANGE_PATHS` is the one list of the paths a storage format change may touch, beside the paths of a one-off
exception the owner approved for one pull request (`ONE_OFF_PATHS`, restricted to its repository and refs by
`ONE_OFF_REFS`). The policy check runs this guard as `main` holds it, so an exception lands first, as a storage format change
of its own, and a follow-up pull request removes its entry once its pull request merges, as FMT-1's procedure
says. `FREEZE_PATHS` holds the paths whose change makes a pull request a storage format change:
`scripts/pr_policy.py` refuses such a pull request unless it follows FMT-1, and touches nothing outside the list,
because a storage format change is a pull request of its own. Every path the surface reads is in the list. The guard
is self-contained, so that no other script's change alters what it sees.

    python3 scripts/check_storage_format.py                   check (the default)
    python3 scripts/check_storage_format.py --print-surface   print the surface and its digest as JSON

Pure standard library.
"""
from __future__ import annotations

from datetime import datetime, timedelta, timezone
from pathlib import Path
from typing import NamedTuple
import argparse
import hashlib
import json
import os
import re
import sys

ROOT = Path(__file__).resolve().parents[1]
MANIFEST = 'docs/data/storage-format.json'
GUARD = 'scripts/check_storage_format.py'
GUARD_TESTS = 'scripts/tests/test_check_storage_format.py'
RULE = 'docs/design-rules.md#fmt-1'
REGISTRY = 'ledger/src/main/scala/xyz/kd5ujc/scarab/ledger/PersistedFormat.scala'
STORAGE_MAIN = 'storage/src/main/scala/xyz/kd5ujc/scarab/storage'
MIGRATION = f'{STORAGE_MAIN}/SnapshotMigration.scala'
GOLDEN_SUITES = (
    'node/src/test/scala/xyz/kd5ujc/scarab/storage/CodecSuite.scala',
    'storage/src/test/scala/xyz/kd5ujc/scarab/storage/FormatGoldenSuite.scala',
    'node/src/test/scala/xyz/kd5ujc/scarab/storage/SnapshotGoldenSuite.scala',
    'storage/src/test/scala/xyz/kd5ujc/scarab/storage/V10BodyGoldenSuite.scala',
    'storage/src/test/scala/xyz/kd5ujc/scarab/storage/V10BodyCases.scala',
)
STORAGE_TESTS = ('node/src/test/scala/xyz/kd5ujc/scarab/storage', 'storage/src/test/scala/xyz/kd5ujc/scarab/storage')
PREVIOUS_VERSION_SUITE = re.compile(r'(?:\w*Migration\w*|NetworkIdentity\w*)Suite\.scala')
FROZEN_SCHEMA = re.compile(r'(?:SnapshotSidecarV\d+|Frozen\w+)\.scala')
SNAPSHOT_READER = re.compile(r'SnapshotV(\d+)\.scala')
# The sources that are nothing but persisted-format code, besides the `SnapshotV<n>` readers and the frozen schemas.
FORMAT_SOURCES = (
    'ledger/src/main/scala/xyz/kd5ujc/scarab/ledger/NetworkIdentity.scala',
    f'{STORAGE_MAIN}/NetworkIdentityFile.scala',
    f'{STORAGE_MAIN}/SnapshotSidecar.scala',
    f'{STORAGE_MAIN}/CheckpointBinding.scala',
    MIGRATION,
    f'{STORAGE_MAIN}/Migrate.scala',
    f'{STORAGE_MAIN}/Codec.scala',
    f'{STORAGE_MAIN}/NodeCodecs.scala',
    f'{STORAGE_MAIN}/ProductFields.scala',
    f'{STORAGE_MAIN}/LeiosStoreLayout.scala',
)
HASKELL_STATE = f'{STORAGE_MAIN}/haskell/state'
# The codecs of the Haskell ledger state that a V10 snapshot's body holds (`SnapshotV5.parts` and `decodeBody`, through
# `ReferenceLayout`), and nothing else: the files of `haskell/state` that no snapshot reaches are not here. Added under
# the owner's approval of 2026-11-20 (asked 03:23:52Z, answered 03:23:56Z).
HASKELL_STATE_SOURCES = tuple(f'{HASKELL_STATE}/{name}.scala' for name in (
    'ReferenceLayout', 'HaskellLedgerFile', 'HaskellState', 'HaskellStateCodecs', 'ProposalsReading',
    'LedgerFileCodecs', 'ConsensusCodecs', 'EpochStateCodecs', 'RewardCodecs', 'SnapshotCodecs', 'GovStateCodecs',
    'CertStateCodecs', 'NodeTypeCodecs', 'VocabularyCodecs',
    'Envelope', 'Wire', 'Record', 'Params', 'ConwayCodecs', 'NodeOrders',
))
# The CBOR writer and the codec base of the models runtime, which every one of those codecs writes through (the same
# approval).
MODELS_RUNTIME = 'models/src/main/scala/xyz/kd5ujc/scarab/models/runtime'
RUNTIME_SOURCES = (f'{MODELS_RUNTIME}/Writer.scala', f'{MODELS_RUNTIME}/Codec.scala')
LEDGER_MAIN = 'ledger/src/main/scala/xyz/kd5ujc/scarab/ledger'
LEDGER_STATE = f'{LEDGER_MAIN}/state'
PROTOCOL_MAIN = 'protocol/src/main/scala/xyz/kd5ujc/scarab/protocol'
CODEC_MAIN = 'codec/src/main/scala/xyz/kd5ujc/scarab/codec'
POOL_RELAYS = f'{LEDGER_MAIN}/PoolRelays.scala'
CONWAY_PARAM_UPDATE = f'{LEDGER_MAIN}/ConwayParamUpdate.scala'
# The persisted-format definitions in files that also hold other code: (name, file, enclosing definition or None,
# the definition), each a header the code holds once; a definition is its header line and the lines indented under it.
FORMAT_MEMBERS = (
    ('UtxoStore.Coding', f'{STORAGE_MAIN}/UtxoStore.scala', None, r'object Coding:'),
    ('MemoryUtxoStore.checkpoint', f'{STORAGE_MAIN}/UtxoStore.scala', r'final class MemoryUtxoStore\b',
     r'def checkpoint\('),
    ('MemoryUtxoStore.restore', f'{STORAGE_MAIN}/UtxoStore.scala', r'final class MemoryUtxoStore\b', r'def restore\('),
    ('RocksUtxoStore.StampKey', f'{STORAGE_MAIN}/RocksUtxoStore.scala', r'final class RocksUtxoStore\b',
     r'private val StampKey\b'),
    ('RocksUtxoStore.write', f'{STORAGE_MAIN}/RocksUtxoStore.scala', r'final class RocksUtxoStore\b', r'def write\('),
    ('RocksUtxoStore.flushed', f'{STORAGE_MAIN}/RocksUtxoStore.scala', r'final class RocksUtxoStore\b',
     r'def flushed\b'),
    ('object RocksUtxoStore', f'{STORAGE_MAIN}/RocksUtxoStore.scala', None, r'object RocksUtxoStore:'),
    *(('FileImmutableStore.' + name, f'{STORAGE_MAIN}/ImmutableStore.scala', r'object FileImmutableStore:', header)
      for name, header in (('IndexMagic', r'val IndexMagic\b'), ('FormatText', r'val FormatText\b'),
                           ('HeaderSize', r'val HeaderSize\b'), ('EntrySize', r'val EntrySize\b'),
                           ('magicOf', r'private def magicOf\('),
                           ('indexMigration', r'private\[storage\] def indexMigration\['),
                           ('formatMigration', r'private\[storage\] def formatMigration\['),
                           ('encode', r'private\[storage\] def encode\('), ('decode', r'private def decode\('),
                           ('crcOf', r'private\[storage\] def crcOf\('),
                           ('entries', r'private\[storage\] def entries\('))),
    ('VolatileRecord', f'{STORAGE_MAIN}/VolatileStore.scala', None, r'enum VolatileRecord:'),
    *(('VolatileStore.' + name, f'{STORAGE_MAIN}/VolatileStore.scala', r'object VolatileStore:', header)
      for name, header in (('HeaderSize', r'val HeaderSize\b'), ('KindBlock', r'private val KindBlock\b'),
                           ('KindRollback', r'private val KindRollback\b'),
                           ('FlagBoundary', r'private val FlagBoundary\b'),
                           ('FlagOrigin', r'private val FlagOrigin\b'), ('encode', r'def encode\('),
                           ('decodeAll', r'def decodeAll\('), ('Scanned', r'private object Scanned:'),
                           ('Suffix', r'private val Suffix\b'), ('nameOf', r'private def nameOf\('))),
    ('FileLedgerSnapshots', f'{STORAGE_MAIN}/LedgerSnapshots.scala', None, r'object FileLedgerSnapshots:'),
    ('StateBacking.stem', f'{STORAGE_MAIN}/StateBacking.scala', r'object StateBacking:', r'def stem\('),
    ('StateBacking.Stem', f'{STORAGE_MAIN}/StateBacking.scala', r'object StateBacking:', r'private val Stem\b'),
    ('StateBacking.isStem', f'{STORAGE_MAIN}/StateBacking.scala', r'object StateBacking:', r'def isStem\('),
    # The definitions of other packages on the V10 body's write and read path (2026-11-20): what the Haskell state
    # codecs call to write or read its bytes, and the orders its maps and sets are written in.
    # The relays of a pool, which `ConwayCodecs.poolRelays` reads (`decodeState`) and writes again (`encode`).
    ('object PoolRelays', POOL_RELAYS, None, r'object PoolRelays:'),
    ('Ipv4', POOL_RELAYS, None, r'final case class Ipv4\b'),
    ('Ipv6', POOL_RELAYS, None, r'final case class Ipv6\b'),
    ('object Ipv6', POOL_RELAYS, None, r'object Ipv6:'),
    ('RelayIp.be', POOL_RELAYS, r'object RelayIp:', r'private\[ledger\] def be\('),
    ('RelayIp.fromOctets', POOL_RELAYS, r'object RelayIp:', r'def fromOctets\('),
    ('RelayPort', POOL_RELAYS, None, r'object RelayPort:'),
    # the future parameters of a pool, written as the node's `PoolParams` and read back from them: the conversions,
    # the reading of their metadata at the state's decoder version (the URL's limit) and of the hashes' sizes
    *(('Convert.' + name, f'{LEDGER_MAIN}/rules/Convert.scala', r'object Convert:', header)
      for name, header in (('poolParamsBack', r'def poolParamsBack\('),
                           ('rewardAccountBack', r'def rewardAccountBack\('),
                           ('stakePoolParams', r'def stakePoolParams\('), ('keyHash', r'def keyHash\['),
                           ('credential', r'def credential\['), ('back', r'def back\['),
                           ('accountAddress', r'def accountAddress\('))),
    ('PoolMetadata.read', f'{LEDGER_STATE}/StakePool.scala', r'object PoolMetadata:', r'def read\('),
    *(('PoolParams.' + name, f'{LEDGER_MAIN}/Tx.scala', r'object PoolParams:', header)
      for name, header in (('metadataAt', r'private\[ledger\] def metadataAt\('), ('urlAt', r'private def urlAt\('),
                           ('metadata', r'private def metadata\('))),
    *(('CborRead.' + name, f'{LEDGER_MAIN}/CborRead.scala', r'private\[ledger\] object CborRead:', header)
      for name, header in (('decode', r'def decode\('), ('bytes', r'def bytes\('), ('indefinite', r'def indefinite\('),
                           ('text', r'def text\('), ('arrayN', r'def arrayN\('))),
    ('ByteStrings.of', f'{LEDGER_MAIN}/ByteStrings.scala', r'object ByteStrings:', r'def of\('),
    ('checked', f'{LEDGER_STATE}/Vocabulary.scala', None, r'private def checked\('),
    ('UnitInterval.boundRational', f'{LEDGER_STATE}/Vocabulary.scala', r'object UnitInterval:',
     r'def boundRational\('),
    # a stored parameter update: its keys, the reading of each value (indefinite `Prices` and `ExUnits` among them)
    ('enum ConwayParam', CONWAY_PARAM_UPDATE, None, r'enum ConwayParam\('),
    ('object ConwayParam', CONWAY_PARAM_UPDATE, None, r'object ConwayParam:'),
    *(('ConwayParamUpdate.' + name, CONWAY_PARAM_UPDATE, r'object ConwayParamUpdate:', header)
      for name, header in (('decodeStored', r'def decodeStored\('), ('read', r'private def read\('),
                           ('fromEncoded', r'def fromEncoded\('), ('add', r'extension \(u: ConwayParamUpdate\)'))),
    # the orders the maps and sets of the state are written in
    *(('Sorted.' + name, f'{LEDGER_STATE}/Shared.scala', r'object Sorted:', header)
      for name, header in (('orderingOf', r'private def orderingOf\['), ('map', r'def map\['), ('set', r'def set\['))),
    ('SortOrder', f'{LEDGER_STATE}/Shared.scala', None, r'abstract class SortOrder\['),
    ('Order[Ptr]', f'{LEDGER_STATE}/Shared.scala', None, r'given Order\[Ptr\]'),
    ('hashOrder', f'{LEDGER_STATE}/Vocabulary.scala', None, r'private val hashOrder\b'),
    ('bigOrder', f'{LEDGER_STATE}/Vocabulary.scala', None, r'private val bigOrder\b'),
    ('Credential.CredentialOrder', f'{LEDGER_STATE}/Vocabulary.scala', r'object Credential:',
     r'private final class CredentialOrder\['),
    ('Order[DRep]', f'{LEDGER_STATE}/Vocabulary.scala', r'object DRep:', r'given Order\[DRep\]'),
    ('Order[WithOrigin]', f'{LEDGER_STATE}/Vocabulary.scala', r'object WithOrigin:', r'given \[A: Order\]: Order\['),
    ('Word64.order', f'{LEDGER_STATE}/Word64.scala', r'object Word64:', r'val order\b'),
    ('Ordering[Ptr]', f'{LEDGER_MAIN}/Address.scala', r'object Ptr:', r'given Ordering\[Ptr\]'),
    ('Ordering[Credential]', f'{LEDGER_MAIN}/Address.scala', r'object Credential:', r'given Ordering\[Credential\]'),
    ('Voter.order', f'{LEDGER_MAIN}/Governance.scala', r'object Voter:', r'given order\b'),
    ('Voter.credential', f'{LEDGER_MAIN}/Governance.scala', r'object Voter:', r'private def credential\('),
    ('Bytes.compareTo', 'codec/src/main/scala/xyz/kd5ujc/scarab/codec/Bytes.scala', r'final class Bytes private\b',
     r'def compareTo\('),
    # the era indices of the telescope and the tip, and the layout each reference build writes
    ('enum Era', f'{PROTOCOL_MAIN}/Era.scala', None, r'enum Era\('),
    ('enum StateLayout', f'{PROTOCOL_MAIN}/StateLayout.scala', None, r'enum StateLayout\b'),
    ('StateLayout.of', f'{PROTOCOL_MAIN}/StateLayout.scala', r'object StateLayout:', r'def of\('),
    # the CBOR decoder the body is read with: its limits (floats, simple values) and what it accepts, indefinite
    # lengths among them, and the reading of an item's value
    *(('Cbor.' + name, f'{CODEC_MAIN}/Cbor.scala', r'object Cbor:', header)
      for name, header in (('Limits', r'final case class Limits\('),
                           ('decode', r'def decode\(bytes: Bytes, limits: Limits = '),
                           ('decoded', r'private def decoded\('), ('Decoder', r'private final class Decoder\('))),
    ('Document', f'{CODEC_MAIN}/Document.scala', None, r'private\[codec\] final class Document\('),
)
# The files outside the storage module that hold pinned definitions: a storage format change may touch them.
MEMBER_FILES_ELSEWHERE = tuple(sorted({path for _, path, _, _ in FORMAT_MEMBERS if not path.startswith('storage/')}))
FIXTURE_DIRS = ('fixtures/snapshot-*', 'fixtures/network-identity-*')
MAGIC = re.compile(r'(?:SCRB|CSL)[A-Z0-9]{4,5}')
DEPLOYED = 'V8'
# The digest of the surface of main (bc0e4995a, after #994 merged) on 2026-11-14, when the freeze began. It admits
# that surface with no approval entry; it approves nothing.
BASELINE_SURFACE_SHA256 = '70764189f895a35b3fd61c4f52d4e968c8fc3e729ea0dfe5d4d8e6f8f8289c0d'

# The paths a storage format change may touch, and nothing else (FMT-1). First what the owner named: the
# persisted-format code and its tests, the migration, the snapshot fixtures, the manifest, the storage-migration
# documents and a changelog fragment.
OWNER_NAMED_PATHS = (
    MANIFEST,
    GUARD,
    GUARD_TESTS,
    REGISTRY,
    'ledger/src/main/scala/xyz/kd5ujc/scarab/ledger/NetworkIdentity.scala',
    f'{STORAGE_MAIN}/*.scala',
    *HASKELL_STATE_SOURCES,
    *RUNTIME_SOURCES,
    *MEMBER_FILES_ELSEWHERE,
    'storage/src/test/scala/xyz/kd5ujc/scarab/storage/*.scala',
    'node/src/test/scala/xyz/kd5ujc/scarab/storage/*.scala',
    'node/src/test/scala/xyz/kd5ujc/scarab/node/NativeSnapshots.scala',
    'tools/src/main/scala/xyz/kd5ujc/scarab/storage/*.scala',
    'fixtures/snapshot-*/**',
    'fixtures/network-identity-*/**',
    'docs/storage-migrations.md',
    'docs/adr/0006-versioned-formats-migrate-on-open.md',
    'docs/architecture/persistence.md',
    'docs/running/snapshots.md',
    'changes/*.md',
)
# Then what the other gates require in the same change: the code map lists suites and entry points, the fixture
# inventory every fixture, the documentation check's baseline its findings, a level 3 change its compatibility
# register entry and page, a decision its register row, a new decoder its fuzz target (CONTRIBUTING.md), and the
# correspondence map an entry or a glue line for each new definition of a mirrored area (REF-6).
REQUIRED_BY_OTHER_GATES = (
    'docs/data/codemap.json',
    'docs/codemap.md',
    'docs/data/fixture-inventory.json',
    'docs/data/docs-check-baseline.json',
    'docs/data/compatibility.json',
    'docs/compatibility.md',
    'docs/compatibility/persistence*.md',
    'docs/decisions.md',
    'docs/decisions/*.md',
    'fuzz/src/test/scala/xyz/kd5ujc/scarab/fuzz/Targets.scala',
    'docs/data/correspondence/**.json',
)
FORMAT_CHANGE_PATHS = OWNER_NAMED_PATHS + REQUIRED_BY_OTHER_GATES
# A one-off path list is usable only when the numbered pull request has these exact refs within the named repository.
# Keep the number keys of ONE_OFF_PATHS literal: the trusted PR policy reads them without running this file.
class PullRequestRefs(NamedTuple):
    repository_id: int
    repository: str
    head_ref: str
    base_ref: str


ONE_OFF_REFS: dict[int, PullRequestRefs] = {
    1977: PullRequestRefs(1410796506, 'KD5UJC-XYZ/scarab', 'fix/state-decoders-read-as-reference', 'main'),
    1989: PullRequestRefs(1410796506, 'KD5UJC-XYZ/scarab', 'feat/1979-layout-12.0', 'main'),
}
ONE_OFF_PATHS: dict[int, tuple[str, ...]] = {
    1977: (
        'docs/compatibility/ledger-address-headers.md',
        'docs/data/pinned-citation-baseline.json',
        'docs/design/era-typed-transactions.md',
        'storage/src/test/scala/xyz/kd5ujc/scarab/storage/haskell/state/DijkstraEpochStateSuite.scala',
        'storage/src/test/scala/xyz/kd5ujc/scarab/storage/haskell/state/FuturePoolParamsCodecSuite.scala',
        'storage/src/test/scala/xyz/kd5ujc/scarab/storage/haskell/state/HaskellStateCodecSuite.scala',
    ),
    1989: (
        'NOTICE',
        'consensus/src/main/scala/xyz/kd5ujc/scarab/consensus/DijkstraCrossing.scala',
        'consensus/src/main/scala/xyz/kd5ujc/scarab/consensus/EraConsensusConfig.scala',
        'consensus/src/main/scala/xyz/kd5ujc/scarab/consensus/Praos2.scala',
        'consensus/src/main/scala/xyz/kd5ujc/scarab/consensus/leios/LeiosCertification.scala',
        'consensus/src/main/scala/xyz/kd5ujc/scarab/consensus/state/CardanoLedgerState.scala',
        'consensus/src/main/scala/xyz/kd5ujc/scarab/consensus/state/EraHistory.scala',
        'consensus/src/main/scala/xyz/kd5ujc/scarab/consensus/state/GenesisMirror.scala',
        'consensus/src/main/scala/xyz/kd5ujc/scarab/consensus/state/InitialStakeSnapshots.scala',
        'consensus/src/main/scala/xyz/kd5ujc/scarab/consensus/state/ShelleyLedgerState.scala',
        'consensus/src/main/scala/xyz/kd5ujc/scarab/consensus/state/Telescope.scala',
        'docs/adr/0001-haskell-node-as-reference.md',
        'docs/data/pinned-citation-baseline.json',
        'docs/data/reference-inventory/scope.json',
        'docs/data/reference-pins.json',
        'docs/design/haskell-snapshots.md',
        'docs/reference-image.md',
        'docs/running/flags.md',
        'fixtures/haskell-state-12.0/README.md',
        'fixtures/haskell-state-12.0/conway-239/meta',
        'fixtures/haskell-state-12.0/conway-239/state',
        'fixtures/haskell-state-12.0/conway-239/tables',
        'fixtures/haskell-state-12.0/conway-43/meta',
        'fixtures/haskell-state-12.0/conway-43/state',
        'fixtures/haskell-state-12.0/conway-43/tables',
        'fixtures/haskell-state-12.0/dijkstra-1259/meta',
        'fixtures/haskell-state-12.0/dijkstra-1259/state',
        'fixtures/haskell-state-12.0/dijkstra-1259/tables',
        'fixtures/haskell-state-12.0/dijkstra-341/meta',
        'fixtures/haskell-state-12.0/dijkstra-341/state',
        'fixtures/haskell-state-12.0/dijkstra-341/tables',
        'fixtures/log/golden-cardano.jsonl',
        'fixtures/log/golden.jsonl',
        'ledger-engine/src/main/scala/xyz/kd5ujc/scarab/ledger/engine/Session.scala',
        'ledger-engine/src/test/scala/xyz/kd5ujc/scarab/ledger/engine/SessionSuite.scala',
        'ledger/src/main/scala/xyz/kd5ujc/scarab/ledger/Block.scala',
        'ledger/src/main/scala/xyz/kd5ujc/scarab/ledger/ConfigProblem.scala',
        'ledger/src/main/scala/xyz/kd5ujc/scarab/ledger/DetachedRecords.scala',
        'ledger/src/main/scala/xyz/kd5ujc/scarab/ledger/GenesisCostModels.scala',
        'ledger/src/main/scala/xyz/kd5ujc/scarab/ledger/GenesisPoolFields.scala',
        'ledger/src/main/scala/xyz/kd5ujc/scarab/ledger/Header.scala',
        'ledger/src/main/scala/xyz/kd5ujc/scarab/ledger/Horizon.scala',
        'ledger/src/main/scala/xyz/kd5ujc/scarab/ledger/LedgerDecodeError.scala',
        'ledger/src/main/scala/xyz/kd5ujc/scarab/ledger/LeiosBlock.scala',
        'ledger/src/main/scala/xyz/kd5ujc/scarab/ledger/PlutusReleases.scala',
        'ledger/src/main/scala/xyz/kd5ujc/scarab/ledger/ProtocolHeader.scala',
        'ledger/src/main/scala/xyz/kd5ujc/scarab/ledger/dijkstra/DijkstraCertificates.scala',
        'ledger/src/main/scala/xyz/kd5ujc/scarab/ledger/dijkstra/DijkstraGenesis.scala',
        'ledger/src/main/scala/xyz/kd5ujc/scarab/ledger/dijkstra/DijkstraParamUpdate.scala',
        'ledger/src/main/scala/xyz/kd5ujc/scarab/ledger/dijkstra/V12.scala',
        'ledger/src/main/scala/xyz/kd5ujc/scarab/ledger/era/dijkstra/DijkstraTx.scala',
        'ledger/src/main/scala/xyz/kd5ujc/scarab/ledger/era/dijkstra/DijkstraTxWits.scala',
        'ledger/src/main/scala/xyz/kd5ujc/scarab/ledger/era/rules/Bbody.scala',
        'ledger/src/main/scala/xyz/kd5ujc/scarab/ledger/era/rules/Certs.scala',
        'ledger/src/main/scala/xyz/kd5ujc/scarab/ledger/era/rules/ConwayMempoolRun.scala',
        'ledger/src/main/scala/xyz/kd5ujc/scarab/ledger/era/rules/DijkstraBbody.scala',
        'ledger/src/main/scala/xyz/kd5ujc/scarab/ledger/era/rules/DijkstraCerts.scala',
        'ledger/src/main/scala/xyz/kd5ujc/scarab/ledger/era/rules/LedgerFailures.scala',
        'ledger/src/main/scala/xyz/kd5ujc/scarab/ledger/era/rules/Utxo.scala',
        'ledger/src/main/scala/xyz/kd5ujc/scarab/ledger/json/FromJson.scala',
        'ledger/src/main/scala/xyz/kd5ujc/scarab/ledger/mempack/MemPack.scala',
        'ledger/src/main/scala/xyz/kd5ujc/scarab/ledger/mempack/PackedMultiAsset.scala',
        'ledger/src/main/scala/xyz/kd5ujc/scarab/ledger/mempack/TxOutMemPack.scala',
        'ledger/src/main/scala/xyz/kd5ujc/scarab/ledger/rules/ConwayEpoch.scala',
        'ledger/src/main/scala/xyz/kd5ujc/scarab/ledger/rules/DijkstraPoolReap.scala',
        'ledger/src/main/scala/xyz/kd5ujc/scarab/ledger/rules/DijkstraPoolUpdate.scala',
        'ledger/src/main/scala/xyz/kd5ujc/scarab/ledger/rules/DijkstraSnap.scala',
        'ledger/src/main/scala/xyz/kd5ujc/scarab/ledger/rules/GenesisStart.scala',
        'ledger/src/main/scala/xyz/kd5ujc/scarab/ledger/rules/Judgment.scala',
        'ledger/src/main/scala/xyz/kd5ujc/scarab/ledger/rules/NewEpoch.scala',
        'ledger/src/main/scala/xyz/kd5ujc/scarab/ledger/rules/Rewards.scala',
        'ledger/src/main/scala/xyz/kd5ujc/scarab/ledger/rules/Snap.scala',
        'ledger/src/main/scala/xyz/kd5ujc/scarab/ledger/state/CertState.scala',
        'ledger/src/main/scala/xyz/kd5ujc/scarab/ledger/state/EpochState.scala',
        'ledger/src/main/scala/xyz/kd5ujc/scarab/ledger/state/LeiosCommitteeSelection.scala',
        'ledger/src/main/scala/xyz/kd5ujc/scarab/ledger/state/Rewards.scala',
        'ledger/src/main/scala/xyz/kd5ujc/scarab/ledger/state/SnapShots.scala',
        'ledger/src/test/scala/xyz/kd5ujc/scarab/ledger/CostModelNameTablesSuite.scala',
        'ledger/src/test/scala/xyz/kd5ujc/scarab/ledger/FlatRecording.scala',
        'ledger/src/test/scala/xyz/kd5ujc/scarab/ledger/era/dijkstra/DijkstraCertsSuite.scala',
        'ledger/src/test/scala/xyz/kd5ujc/scarab/ledger/era/dijkstra/DijkstraCorpus.scala',
        'ledger/src/test/scala/xyz/kd5ujc/scarab/ledger/era/dijkstra/DijkstraTxSuite.scala',
        'ledger/src/test/scala/xyz/kd5ujc/scarab/ledger/era/rules/LedgerInjectionSuite.scala',
        'ledger/src/test/scala/xyz/kd5ujc/scarab/ledger/era/rules/PreConwayLedgerInjectionSuite.scala',
        'ledger/src/test/scala/xyz/kd5ujc/scarab/ledger/json/ExponentBoundsSuite.scala',
        'ledger/src/test/scala/xyz/kd5ujc/scarab/ledger/mempack/PackedMultiAssetSuite.scala',
        'ledger/src/test/scala/xyz/kd5ujc/scarab/ledger/rules/PoolBlsKeyLayoutSuite.scala',
        'ledger/src/test/scala/xyz/kd5ujc/scarab/ledger/rules/PreConwayUtxoPredicatesSuite.scala',
        'network/src/main/scala/xyz/kd5ujc/scarab/network/IngressLimits.scala',
        'network/src/test/scala/xyz/kd5ujc/scarab/network/IngressLimitsSuite.scala',
        'node/src/main/scala/xyz/kd5ujc/scarab/node/AppliedBlockTotals.scala',
        'node/src/main/scala/xyz/kd5ujc/scarab/node/FetchCandidates.scala',
        'node/src/main/scala/xyz/kd5ujc/scarab/node/FetchCoordinator.scala',
        'node/src/main/scala/xyz/kd5ujc/scarab/node/HeaderValidation.scala',
        'node/src/main/scala/xyz/kd5ujc/scarab/node/LedgerDbSettings.scala',
        'node/src/main/scala/xyz/kd5ujc/scarab/node/LeiosSettings.scala',
        'node/src/main/scala/xyz/kd5ujc/scarab/node/LeiosStorage.scala',
        'node/src/main/scala/xyz/kd5ujc/scarab/node/Main.scala',
        'node/src/main/scala/xyz/kd5ujc/scarab/node/MirrorDijkstra.scala',
        'node/src/main/scala/xyz/kd5ujc/scarab/node/MirrorRules.scala',
        'node/src/main/scala/xyz/kd5ujc/scarab/node/NodeConfig.scala',
        'node/src/main/scala/xyz/kd5ujc/scarab/node/NodeMuxCounters.scala',
        'node/src/main/scala/xyz/kd5ujc/scarab/node/NodeSetup.scala',
        'node/src/main/scala/xyz/kd5ujc/scarab/node/PeerSnapshot.scala',
        'node/src/main/scala/xyz/kd5ujc/scarab/node/ReferenceBuildFlag.scala',
        'node/src/main/scala/xyz/kd5ujc/scarab/node/RpcSettings.scala',
        'node/src/main/scala/xyz/kd5ujc/scarab/node/forge/ConwaySnapshot.scala',
        'node/src/main/scala/xyz/kd5ujc/scarab/node/forge/EarlierSnapshots.scala',
        'node/src/main/scala/xyz/kd5ujc/scarab/node/forge/Forger.scala',
        'node/src/main/scala/xyz/kd5ujc/scarab/node/log/TraceOptions.scala',
        'node/src/main/scala/xyz/kd5ujc/scarab/node/mempool/Capacity.scala',
        'node/src/main/scala/xyz/kd5ujc/scarab/node/mempool/EraInjection.scala',
        'node/src/main/scala/xyz/kd5ujc/scarab/node/mempool/MempoolState.scala',
        'node/src/main/scala/xyz/kd5ujc/scarab/node/mempool/MempoolTimeouts.scala',
        'node/src/main/scala/xyz/kd5ujc/scarab/node/mempool/PoolLedger.scala',
        'node/src/main/scala/xyz/kd5ujc/scarab/node/mempool/RelayedTransactions.scala',
        'node/src/main/scala/xyz/kd5ujc/scarab/node/metrics/HotDemotionGauges.scala',
        'node/src/main/scala/xyz/kd5ujc/scarab/node/ntc/CertStateAnswers.scala',
        'node/src/main/scala/xyz/kd5ujc/scarab/node/ntc/DebugStateForm.scala',
        'node/src/main/scala/xyz/kd5ujc/scarab/node/ntc/DijkstraFailureCbor.scala',
        'node/src/main/scala/xyz/kd5ujc/scarab/node/ntc/EraHistory.scala',
        'node/src/main/scala/xyz/kd5ujc/scarab/node/ntc/GovStateAnswers.scala',
        'node/src/main/scala/xyz/kd5ujc/scarab/node/ntc/LedgerConfig.scala',
        'node/src/main/scala/xyz/kd5ujc/scarab/node/ntc/LeiosQueryAnswers.scala',
        'node/src/main/scala/xyz/kd5ujc/scarab/node/ntc/NtcQuery.scala',
        'node/src/main/scala/xyz/kd5ujc/scarab/node/ntc/QueryAnswers.scala',
        'node/src/main/scala/xyz/kd5ujc/scarab/node/ntc/QueryTable.scala',
        'node/src/main/scala/xyz/kd5ujc/scarab/node/tools/CaptureMain.scala',
        'node/src/test/scala/xyz/kd5ujc/scarab/consensus/DijkstraCrossingSuite.scala',
        'node/src/test/scala/xyz/kd5ujc/scarab/ledger/era/AlonzoLedgerSuite.scala',
        'node/src/test/scala/xyz/kd5ujc/scarab/ledger/era/AlonzoUtxoSuite.scala',
        'node/src/test/scala/xyz/kd5ujc/scarab/ledger/era/AlonzoUtxowSuite.scala',
        'node/src/test/scala/xyz/kd5ujc/scarab/ledger/era/BabbageLedgerSuite.scala',
        'node/src/test/scala/xyz/kd5ujc/scarab/ledger/era/BabbageUtxoSuite.scala',
        'node/src/test/scala/xyz/kd5ujc/scarab/ledger/era/BabbageUtxowSuite.scala',
        'node/src/test/scala/xyz/kd5ujc/scarab/ledger/era/EraUtxoSuite.scala',
        'node/src/test/scala/xyz/kd5ujc/scarab/ledger/era/FlatBlockRecordings.scala',
        'node/src/test/scala/xyz/kd5ujc/scarab/ledger/era/FlatRuleCells.scala',
        'node/src/test/scala/xyz/kd5ujc/scarab/ledger/era/PreAlonzoBbodySuite.scala',
        'node/src/test/scala/xyz/kd5ujc/scarab/ledger/era/PreAlonzoLedgerSuite.scala',
        'node/src/test/scala/xyz/kd5ujc/scarab/ledger/era/PreAlonzoUtxoSuite.scala',
        'node/src/test/scala/xyz/kd5ujc/scarab/ledger/era/PreAlonzoUtxowSuite.scala',
        'node/src/test/scala/xyz/kd5ujc/scarab/node/DijkstraEpochReferenceSuite.scala',
        'node/src/test/scala/xyz/kd5ujc/scarab/node/ForgedProtocolVersionSuite.scala',
        'node/src/test/scala/xyz/kd5ujc/scarab/node/NetworkConfigSuite.scala',
        'node/src/test/scala/xyz/kd5ujc/scarab/node/OutboundActivateCancelSuite.scala',
        'node/src/test/scala/xyz/kd5ujc/scarab/node/PeerCertRbDeliverySuite.scala',
        'node/src/test/scala/xyz/kd5ujc/scarab/node/PeerSnapshotSuite.scala',
        'node/src/test/scala/xyz/kd5ujc/scarab/node/RecordedLeiosSetup.scala',
        'node/src/test/scala/xyz/kd5ujc/scarab/node/ReferenceBuildStartSuite.scala',
        'node/src/test/scala/xyz/kd5ujc/scarab/node/ReferenceBuildSuite.scala',
        'node/src/test/scala/xyz/kd5ujc/scarab/node/RpcSettingsSuite.scala',
        'node/src/test/scala/xyz/kd5ujc/scarab/node/forge/DijkstraCertifySuite.scala',
        'node/src/test/scala/xyz/kd5ujc/scarab/node/forge/EarlierPreparedSuite.scala',
        'node/src/test/scala/xyz/kd5ujc/scarab/node/mempool/ConwayMempoolRunSuite.scala',
        'node/src/test/scala/xyz/kd5ujc/scarab/node/mempool/DijkstraMempoolSuite.scala',
        'node/src/test/scala/xyz/kd5ujc/scarab/node/mempool/EraMempoolSuite.scala',
        'node/src/test/scala/xyz/kd5ujc/scarab/node/mempool/MempoolSuite.scala',
        'node/src/test/scala/xyz/kd5ujc/scarab/node/ntc/ConwayCertsChecksSuite.scala',
        'node/src/test/scala/xyz/kd5ujc/scarab/node/ntc/ConwayUtxoChecksSuite.scala',
        'node/src/test/scala/xyz/kd5ujc/scarab/node/ntc/DijkstraPoolSessionSuite.scala',
        'node/src/test/scala/xyz/kd5ujc/scarab/node/ntc/FlatRecordings.scala',
        'node/src/test/scala/xyz/kd5ujc/scarab/node/ntc/LeiosQueryAnswersSuite.scala',
        'node/src/test/scala/xyz/kd5ujc/scarab/node/tools/HaskellImportCommandSuite.scala',
        'node/src/test/scala/xyz/kd5ujc/scarab/storage/haskell/HaskellImportSuite.scala',
        'protocol/src/main/scala/xyz/kd5ujc/scarab/protocol/PeerSharing.scala',
        'protocol/src/main/scala/xyz/kd5ujc/scarab/protocol/ProtocolVersion.scala',
        'protocol/src/main/scala/xyz/kd5ujc/scarab/protocol/ReferenceBuild.scala',
        'protocol/src/main/scala/xyz/kd5ujc/scarab/protocol/TxSubmission2.scala',
        'protocol/src/main/scala/xyz/kd5ujc/scarab/protocol/TxSubmissionPolicy.scala',
        'protocol/src/test/scala/xyz/kd5ujc/scarab/protocol/TxSubmissionOutboundReferenceSuite.scala',
        'storage/src/main/scala/xyz/kd5ujc/scarab/storage/haskell/HaskellImport.scala',
        'storage/src/main/scala/xyz/kd5ujc/scarab/storage/haskell/state/SnapshotTableStream.scala',
        'storage/src/main/scala/xyz/kd5ujc/scarab/storage/scls/SclsStateMapper.scala',
        'storage/src/test/scala/xyz/kd5ujc/scarab/storage/haskell/state/ConwayProposalsCodecSuite.scala',
        'storage/src/test/scala/xyz/kd5ujc/scarab/storage/haskell/state/DijkstraEpochStateSuite.scala',
        'storage/src/test/scala/xyz/kd5ujc/scarab/storage/haskell/state/FuturePoolParamsCodecSuite.scala',
        'storage/src/test/scala/xyz/kd5ujc/scarab/storage/haskell/state/Node12LayoutSuite.scala',
        'storage/src/test/scala/xyz/kd5ujc/scarab/storage/haskell/state/SnapshotTableStreamSuite.scala',
        'tools/src/main/scala/xyz/kd5ujc/scarab/node/tools/ClosureBench.scala',
        'tools/src/main/scala/xyz/kd5ujc/scarab/node/tools/TxSubmitPeer.scala',
    ),
}
# A pull request that changes one of these is a storage format change (scripts/pr_policy.py): the manifest, and the
# guard and its tests, so that weakening the guard is as loud as a format change.
FREEZE_PATHS = (MANIFEST, GUARD, GUARD_TESTS)
NOT_A_FRAGMENT = 'changes/README.md'

FIELDS = ('question', 'asked_at', 'decision', 'decided_at')
UTC = re.compile(r'\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}(?:\.\d{1,6})?Z')
CLOCK_SKEW = timedelta(minutes=10)
STORAGE_FORMAT = re.compile(r'\bstorage[ -]format\b', re.IGNORECASE)


class SurfaceError(Exception):
    """An anchor of the surface is missing or no longer parses: a storage format change in itself."""


# ------------------------------------------------------------------ the allowlist

def pattern(glob: str) -> re.Pattern[str]:
    """`**` is any text, `*` any text within one path segment."""
    parts = re.split(r'(\*\*|\*)', glob)
    return re.compile(''.join('.*' if p == '**' else '[^/]*' if p == '*' else re.escape(p) for p in parts))


ALLOWED = tuple(pattern(g) for g in FORMAT_CHANGE_PATHS)


def allowed(path: str) -> bool:
    return path != NOT_A_FRAGMENT and any(p.fullmatch(path) for p in ALLOWED)


def event_paths(argv=None, environ=None) -> list[str]:
    """The event files this process was given: `GITHUB_EVENT_PATH`, which GitHub writes for the policy check, and the
    `--event` argument of `scripts/pr_policy.py`, which overrides it there."""
    argv = sys.argv[1:] if argv is None else argv
    environ = os.environ if environ is None else environ
    given = [environ.get('GITHUB_EVENT_PATH')]
    # argparse takes any prefix of `--event` that no other option of pr_policy.py shares, from `--e`, with its value
    # after it or after `=`
    def event_option(arg: str) -> bool:
        return len(arg) >= 3 and '--event'.startswith(arg)
    for i, arg in enumerate(argv):
        option, equals, value = arg.partition('=')
        if event_option(option) and equals:
            given.append(value)
        elif event_option(arg) and i + 1 < len(argv):
            given.append(argv[i + 1])
    return [p for p in given if p]


def pull_request_identity(pull) -> tuple[int, PullRequestRefs] | None:
    if not isinstance(pull, dict) or type(pull.get('number')) is not int or pull['number'] < 1:
        return None
    sides = [pull.get(side) for side in ('head', 'base')]
    for side in sides:
        if not isinstance(side, dict) or not isinstance(side.get('repo'), dict):
            return None
        if (type(side['repo'].get('id')) is not int or not isinstance(side['repo'].get('full_name'), str)
                or not isinstance(side.get('ref'), str)):
            return None
    head, base = sides
    repo = base['repo']
    if head['repo']['id'] != repo['id'] or head['repo']['full_name'] != repo['full_name']:
        return None
    return pull['number'], PullRequestRefs(repo['id'], repo['full_name'], head['ref'], base['ref'])


def policy_pull_request(argv=None, environ=None) -> tuple[int, PullRequestRefs] | None:
    """All supplied policy events must agree on the number, repository identity and refs."""
    identities = {event_pull_request(p) for p in event_paths(argv, environ)}
    return identities.pop() if len(identities) == 1 else None


def event_pull_request(path: str) -> tuple[int, PullRequestRefs] | None:
    try:
        event = json.loads(Path(path).read_text(encoding='utf-8'))
    except (OSError, ValueError, UnicodeDecodeError):
        return None
    return pull_request_identity(event.get('pull_request')) if isinstance(event, dict) else None


def outside_format_change(files, pull_request=None) -> list[str]:
    """Use the supplied constituent PR in a queue, or the agreed PR identity from ordinary policy events."""
    identity = policy_pull_request() if pull_request is None else pull_request_identity(pull_request)
    once = ()
    if identity is not None:
        number, refs = identity
        if ONE_OFF_REFS.get(number) == refs:
            once = ONE_OFF_PATHS.get(number, ())
    return sorted(f for f in files if not allowed(f) and f not in once)


def touches_freeze(files) -> bool:
    return any(f in FREEZE_PATHS for f in files)


# ------------------------------------------------------------------ the approval record

def parse_utc(text) -> datetime | None:
    if not isinstance(text, str) or not UTC.fullmatch(text.strip()):
        return None
    try:
        return datetime.fromisoformat(text.strip().replace('Z', '+00:00'))
    except ValueError:
        return None


def approval_problems(entry, now: datetime) -> list[str]:
    """What is wrong with the form of an approval record (`question`, `asked_at`, `decision`, `decided_at`); nothing
    when it is well formed. The form is all a tool can check: whether the owner gave that decision in the chat
    session doing the work is not in the tree."""
    if not isinstance(entry, dict):
        return ['the approval record is an object with question, asked_at, decision and decided_at']
    found = [f'{f} is missing or empty' for f in FIELDS if not isinstance(entry.get(f), str) or not entry[f].strip()]
    if found:
        return found
    asked, decided = parse_utc(entry['asked_at']), parse_utc(entry['decided_at'])
    for name, value in (('asked_at', asked), ('decided_at', decided)):
        if value is None:
            found.append(f'{name} is not a UTC ISO 8601 time with seconds and Z, such as 2026-11-14T09:30:00Z')
    if asked is not None and decided is not None:
        if decided <= asked:
            found.append('decided_at is not after asked_at: the question comes first')
        if decided > now + CLOCK_SKEW:
            found.append('decided_at is in the future')
    if not STORAGE_FORMAT.search(entry['question']):
        found.append('the question does not say plainly that it is a storage format change')
    return found


# ------------------------------------------------------------------ reading Scala sources

def comment_end(source: str, i: int) -> int:
    """The index after the block comment that opens at `i`; Scala block comments nest."""
    depth, n = 0, len(source)
    while i < n:
        if source.startswith('/*', i):
            depth, i = depth + 1, i + 2
        elif source.startswith('*/', i):
            depth, i = depth - 1, i + 2
            if depth == 0:
                return i
        else:
            i += 1
    return n


def literal_end(source: str, i: int, triple: bool, interpolated: bool) -> int:
    """From just after the opening quote: the index after the closing quote. An interpolation's `${...}` is skipped
    as code, so a quote or a brace inside it does not end the literal."""
    n = len(source)
    while i < n:
        if triple and source.startswith('"""', i):
            i += 3
            while i < n and source[i] == '"':
                i += 1
            return i
        if not triple and source[i] in '"\n':
            return i + 1
        if interpolated and source.startswith('${', i):
            i = expression_end(source, i + 2)
        elif interpolated and (source.startswith('$$', i) or source.startswith('$"', i)):
            i += 2
        elif source[i] == '\\' and not triple:
            i += 2 if not interpolated or source[i + 1:i + 2] in ('"', '\\') else 1
        else:
            i += 1
    return n


def expression_end(source: str, i: int) -> int:
    """From just after `${`: the index after its closing brace, with literals and comments inside it skipped."""
    depth, n = 0, len(source)
    while i < n:
        if source.startswith('/*', i):
            i = comment_end(source, i)
        elif source.startswith('//', i):
            end = source.find('\n', i)
            i = n if end < 0 else end
        elif source[i] == '"':
            triple = source.startswith('"""', i)
            interpolated = i > 0 and (source[i - 1].isalnum() or source[i - 1] == '_')
            i = literal_end(source, i + (3 if triple else 1), triple, interpolated)
        elif source[i] == '}' and depth == 0:
            return i + 1
        else:
            depth += {'{': 1, '}': -1}.get(source[i], 0)
            i += 1
    return n


SPACE = ' \t'
# Characters next to which a removed comment leaves no space: white space and the delimiters, beside which no two
# tokens fuse.
DELIMITERS = SPACE + '\n()[]{},;.'


def lex(source: str) -> list[tuple[str, str]]:
    """`source` as code and literal pieces, comments removed: (`code`, text) and (`literal`, the string or character
    literal as written, quotes included). A comment is removed at the token boundary it stands on, so that the code
    reads as it would without it: it leaves a space only between two tokens that would otherwise fuse (`a/**/b` is
    `a b`); the white space after it goes when white space, an opening bracket or the start of a line comes before
    it, and the white space before it when a delimiter follows it, so that a comment between two tokens, or before
    the first token of a line, leaves the spacing and the indentation the line has without it. A comment that spans
    lines is a line break, as Scala reads it: the code after it keeps its own indentation."""
    out: list[tuple[str, str]] = []
    i, n, start = 0, len(source), 0

    def code_to(j: int) -> None:
        if j > start:
            out.append(('code', source[start:j]))

    def line_so_far() -> str:
        """The text of the line the output is on, up to here."""
        parts = []
        for _, text in reversed(out):
            parts.append(text)
            if '\n' in text:
                break
        return ''.join(reversed(parts)).rpartition('\n')[2]

    def removed(begin: int, end: int) -> int:
        """Replace the comment from `begin` to `end` and return where the code goes on."""
        if '\n' in source[begin:end]:
            # a line break in a comment still ends the line: the comment is one, and what follows keeps its indentation
            out.append(('code', '\n'))
            return end
        line = line_so_far()
        before = line[-1] if line else '\n'
        after = source[end] if end < n else '\n'
        if before in SPACE + '\n' or before in '([{':
            if not line.strip(SPACE) or after in SPACE or before in '([{':
                # indentation, white space on both sides or an opening bracket before: the white space after the
                # comment goes
                while end < n and source[end] in SPACE:
                    end += 1
            elif after in DELIMITERS:
                # white space between a token and a delimiter: the white space before the comment goes
                kind, text = out[-1]
                out[-1] = (kind, text.rstrip(SPACE))
        elif before not in DELIMITERS and after not in DELIMITERS:
            out.append(('code', ' '))
        return end

    while i < n:
        if source.startswith('/*', i):
            end = comment_end(source, i)
            code_to(i)
            i = start = removed(i, end)
        elif source.startswith('//', i):
            end = source.find('\n', i)
            end = n if end < 0 else end
            code_to(i)
            i = start = removed(i, end)
        elif source[i] == '"':
            interpolated = i > 0 and (source[i - 1].isalnum() or source[i - 1] == '_')
            triple = source.startswith('"""', i)
            end = literal_end(source, i + (3 if triple else 1), triple, interpolated)
            code_to(i)
            out.append(('literal', source[i:end]))
            i = start = end
        elif source[i] == "'" and i + 2 < n and (source[i + 2] == "'" or source[i + 1] == '\\'):
            end = source.find("'", i + 2)
            end = n if end < 0 else end + 1
            code_to(i)
            out.append(('literal', source[i:end]))
            i = start = end
        else:
            i += 1
    code_to(n)
    return out


def scan(source: str) -> tuple[str, list[str]]:
    """`source` without its comments (string and character literals kept as written, line breaks kept), and the
    contents of its string literals."""
    pieces = lex(source)
    contents = []
    for kind, text in pieces:
        if kind == 'literal' and text.startswith('"'):
            quote = 3 if text.startswith('"""') else 1
            contents.append(text[quote:max(quote, len(text) - quote)])
    return ''.join(text for _, text in pieces), contents


def masked(source: str) -> tuple[str, list[str]]:
    """`source` without its comments, each literal replaced by a placeholder of one line, and the literals in order:
    white space is read outside literals only, and their braces and line breaks do not count as code."""
    texts: list[str] = []
    out = []
    for kind, text in lex(source):
        if kind == 'literal':
            out.append(f'\0{len(texts)}\0')
            texts.append(text)
        else:
            out.append(text)
    return ''.join(out), texts


def normalized(code: str) -> str:
    """Code without trailing white space and empty lines: indentation is kept."""
    return '\n'.join(line.rstrip() for line in code.splitlines() if line.strip())


def digest_of_masked(code: str, texts: list[str]) -> str:
    """The digest of masked code: normalized outside its literals, which are put back as written."""
    plain = re.sub('\0(\\d+)\0', lambda m: texts[int(m.group(1))], normalized(code))
    return hashlib.sha256(plain.encode()).hexdigest()


def code_digest(source: str) -> str:
    return digest_of_masked(*masked(source))


def read(root: Path, path: str) -> str:
    file = root / path
    if not file.is_file():
        raise SurfaceError(f'{path} is gone')
    return file.read_text(encoding='utf-8')


def required(found, what: str):
    if not found:
        raise SurfaceError(f'{what} not found')
    return found


def block(code: str, start: str, end: str, what: str) -> str:
    """The text from the first match of `start` to the next match of `end` after it."""
    opened = required(re.search(start, code), what)
    closed = re.search(end, code[opened.end():])
    return code[opened.start():opened.end() + (closed.start() if closed else len(code) - opened.end())]


def indent(line: str) -> int:
    return len(line) - len(line.lstrip())


def depth_change(line: str) -> int:
    return sum({'(': 1, '[': 1, '{': 1, ')': -1, ']': -1, '}': -1}.get(c, 0) for c in line)


def member(code: str, scope: str | None, header: str, what: str) -> str:
    """In masked code, the definition whose header line matches `header` (once, within `scope`'s definition when one
    is given): the header line, and every line after it while a bracket it opened is still open or the line is empty
    or indented further, so that a signature over several lines and a body in braces are whole."""
    if scope is not None:
        code = member(code, None, scope, what)
    lines = code.splitlines()
    heads = [i for i, line in enumerate(lines) if re.match(r'\s*' + header, line)]
    if len(heads) != 1:
        raise SurfaceError(f'{what}: {len(heads)} definitions where one was expected')
    start, depth = heads[0], depth_change(lines[heads[0]])
    end = len(lines)
    for i in range(start + 1, len(lines)):
        if depth <= 0 and lines[i].strip() and indent(lines[i]) <= indent(lines[start]):
            end = i
            break
        depth += depth_change(lines[i])
    return '\n'.join(lines[start:end])


# ------------------------------------------------------------------ the surface

def registry(root: Path) -> dict:
    source = read(root, REGISTRY)
    code, _ = scan(source)
    versions = required(re.search(r'enum FormatVersion\b[^:]*:\s*case ([^\n]+)', code), 'the FormatVersion cases')
    kinds = {}
    for match in required(list(re.finditer(r'case (\w+)\s+extends FileKind\(', code)), 'the FileKind cases'):
        body = block(code[match.start():], r'case \w+\s+extends FileKind\(', r'\n\s*case \w+\s+extends|\n\s*def ',
                     f'FileKind.{match.group(1)}')
        families = required(re.search(r'List\(([^)]*)\)', body), f'the families of {match.group(1)}')
        kinds[match.group(1)] = {
            'label': required(re.search(r'"([^"]*)"', body), f'the label of {match.group(1)}').group(1),
            'families': re.findall(r'"([^"]*)"', families.group(1)),
            'history': [[v, ident] for v, ident in required(
                re.findall(r'FormatVersion\.(V\d+)\s*->\s*"([^"]*)"', body), f'the history of {match.group(1)}')],
        }
    readable = block(code, r'def readableFrom\b', r'\n\s*def ', 'readableFrom')
    layouts = block(code, r'enum UtxoKeyLayout\b', r'\nobject UtxoKeyLayout\b', 'UtxoKeyLayout')
    losses = block(code, r'enum FormatLoss\b', r'\n\s*def ', 'FormatLoss')
    return {
        'versions': [v.strip() for v in versions.group(1).split(',')],
        'kinds': kinds,
        'readableFrom': {k: v.strip() for k, v in required(
            re.findall(r'case (\w+)\s*=>\s*([^\n]+)', readable), 'the readableFrom cases')},
        'utxoKeyLayouts': required(re.findall(r'\n\s*case (\w+)', layouts), 'the UtxoKeyLayout cases'),
        'utxoKeyLayoutCurrent': required(re.search(r'val current: UtxoKeyLayout = (\w+)', code),
                                         'the current UtxoKeyLayout').group(1),
        'formatLosses': required(re.findall(r'\n\s*case (\w+\([^)]*\))', losses), 'the FormatLoss cases'),
        'code_sha256': code_digest(source),
    }


def scala_main_sources(root: Path) -> list[str]:
    return sorted(p.relative_to(root).as_posix() for p in root.glob('*/src/main/**/*.scala')
                  if '/src_managed/' not in p.as_posix())


def mentioning(root: Path, raw: re.Pattern[str]) -> list[tuple[str, str]]:
    """The main sources whose raw text matches `raw`, with their text: a cheap filter before the lexer, which only
    drops what cannot match after it."""
    return [(p, t) for p in scala_main_sources(root) for t in (read(root, p),) if raw.search(t)]


def magics(root: Path) -> dict:
    found = {}
    for path, text in mentioning(root, MAGIC):
        _, literals = scan(text)
        names = sorted({lit for lit in literals if len(lit) == 8 and MAGIC.fullmatch(lit)})
        if names:
            found[path] = names
    return required(found, 'the format magics in src/main')


def snapshot_readers(root: Path) -> dict[str, Path]:
    return {f'V{m.group(1)}': p for p in sorted((root / STORAGE_MAIN).glob('SnapshotV*.scala'))
            for m in (SNAPSHOT_READER.fullmatch(p.name),) if m}


def migrations(root: Path) -> dict:
    code, _ = scan(read(root, MIGRATION))
    converted = block(code, r'def converted\b', r'\n\s*(?:def |final class |object |val )', 'SnapshotMigration.converted')
    cases = list(re.finditer(r'case\s+FormatVersion\s*\.\s*(V\d+)\s*=>', converted))
    if len(cases) != len(re.findall(r'\bcase\b', converted)) - len(re.findall(r'case\s+_\s*=>', converted)):
        raise SurfaceError('SnapshotMigration.converted has a case this guard cannot read')
    chains = {}
    for at, match in enumerate(required(cases, 'the converted cases')):
        rest = converted[match.end():cases[at + 1].start() if at + 1 < len(cases) else None]
        rest = re.split(r'\bcase\s+_\s*=>', rest)[0]
        chains[match.group(1)] = [f'{o}.{f}' for o, f in re.findall(r'(SnapshotV\d+)\s*\.\s*(fromV\d+)', rest)]
    steps = required(re.findall(r'case\s*\(\s*FormatVersion\s*\.\s*(V\d+)\s*,\s*FormatVersion\s*\.\s*(V\d+)\s*\)',
                                code), 'the step pairs')
    conversions = {}
    for version, path in snapshot_readers(root).items():
        body, _ = scan(path.read_text(encoding='utf-8'))
        conversions[path.stem] = sorted(set(re.findall(r'\bdef (fromV\d+)\b', body)))
    implementers = sorted(p for p, t in mentioning(root, re.compile(r'\bMigration\s*\['))
                          if re.search(r'\bnew\s+Migration\s*\[|\bextends\b[^{\n]*\bMigration\s*\[', scan(t)[0]))
    return {
        'converted': chains,
        'steps': [list(s) for s in steps],
        'conversions': required(conversions, 'the SnapshotV<n> readers'),
        'implementers': required(implementers, 'the Migration implementations'),
    }


def migration_problems(reg: dict, found: dict) -> list[str]:
    """Where the registered snapshot migration disagrees with the registry: the readable versions are the snapshot
    history from `readableFrom` on, and each but the current one has its step to the next, defined by the next
    version's reader, and a `converted` chain of the steps to the current one."""
    snapshot = reg['kinds'].get('SnapshotFile')
    if snapshot is None:
        return ['the SnapshotFile kind is gone']
    history = [v for v, _ in snapshot['history']]
    oldest = reg['readableFrom'].get('SnapshotFile', 'FormatVersion.' + history[0]).removeprefix('FormatVersion.')
    if oldest not in history:
        return [f'readableFrom {oldest} is not a snapshot version']
    readable = history[history.index(oldest):]
    pairs = list(zip(readable, readable[1:]))
    out = []
    if sorted(map(tuple, found['steps'])) != sorted(pairs):
        out.append(f'the step pairs {found["steps"]} are not the consecutive readable versions {pairs}')
    for at, (before, after) in enumerate(pairs):
        conversion = f'fromV{before[1:]}'
        if conversion not in found['conversions'].get(f'Snapshot{after}', []):
            out.append(f'Snapshot{after} does not define {conversion}')
        expected = [f'Snapshot{b}.fromV{a[1:]}' for a, b in pairs[at:]]
        if found['converted'].get(before) != expected:
            out.append(f'converted {before} is {found["converted"].get(before)}, not the steps {expected}')
    extra = sorted(set(found['converted']) - {a for a, _ in pairs})
    if extra:
        out.append(f'converted has cases for {extra}, which are not readable versions before the current one')
    return out


def goldens(root: Path) -> dict:
    out = {}
    for path in GOLDEN_SUITES:
        source = read(root, path)
        _, literals = scan(source)
        out[path] = {'literals': sorted(set(required(literals, f'the literals of {path}'))),
                     'code_sha256': code_digest(source)}
    return out


def digests_of(root: Path, directories, name: re.Pattern[str], what: str) -> dict:
    found = {p.relative_to(root).as_posix(): code_digest(p.read_text(encoding='utf-8'))
             for d in directories for p in (root / d).glob('*.scala') if name.fullmatch(p.name)}
    return dict(sorted(required(found, what).items()))


def format_sources(root: Path) -> dict:
    paths = [*FORMAT_SOURCES, *HASKELL_STATE_SOURCES, *RUNTIME_SOURCES,
             *(p.relative_to(root).as_posix() for p in snapshot_readers(root).values())]
    return {path: code_digest(read(root, path)) for path in sorted(set(paths))}


def format_members(root: Path) -> dict:
    out = {}
    for name, path, scope, header in FORMAT_MEMBERS:
        code, texts = masked(read(root, path))
        out[f'{path}#{name}'] = digest_of_masked(member(code, scope, header, f'{path}#{name}'), texts)
    return out


def fixtures(root: Path) -> dict:
    found = {}
    for glob in FIXTURE_DIRS:
        for directory in root.glob(glob):
            for file in directory.rglob('*'):
                if file.is_file() and file.suffix != '.md':
                    found[file.relative_to(root).as_posix()] = hashlib.sha256(file.read_bytes()).hexdigest()
    return dict(sorted(required(found, 'the snapshot and identity fixtures').items()))


def surface(root: Path = ROOT) -> dict:
    return {
        'registry': registry(root),
        'magics': magics(root),
        'migrations': migrations(root),
        'format_sources': format_sources(root),
        'format_members': format_members(root),
        'frozen_schemas': digests_of(root, (STORAGE_MAIN,), FROZEN_SCHEMA, 'the frozen schemas'),
        'goldens': goldens(root),
        'previous_version_suites': digests_of(root, STORAGE_TESTS, PREVIOUS_VERSION_SUITE,
                                              'the previous-version suites'),
        'fixtures': fixtures(root),
    }


def digest(found: dict) -> str:
    return hashlib.sha256(json.dumps(found, sort_keys=True, separators=(',', ':')).encode()).hexdigest()


def surface_paths(root: Path = ROOT) -> list[str]:
    """Every file the surface reads, for the check that the allowlist covers them."""
    found = surface(root)
    return sorted({REGISTRY, *found['magics'], *found['format_sources'], *found['frozen_schemas'],
                   *found['goldens'], *found['previous_version_suites'], *found['fixtures'],
                   *(path for _, path, _, _ in FORMAT_MEMBERS), *found['migrations']['implementers']})


# ------------------------------------------------------------------ the checks

def deployed_problems(found: dict) -> list[str]:
    """The snapshot kind stays readable from V8 and migrates from V8 to its current version."""
    reg = found['registry']
    snapshot = reg['kinds'].get('SnapshotFile')
    if snapshot is None:
        return ['the SnapshotFile kind is gone']
    versions, history = reg['versions'], [v for v, _ in snapshot['history']]
    out = []
    oldest = reg['readableFrom'].get('SnapshotFile', 'FormatVersion.' + history[0]).removeprefix('FormatVersion.')
    if DEPLOYED not in history or oldest not in versions or versions.index(oldest) > versions.index(DEPLOYED):
        out.append(f'the snapshot reader of {DEPLOYED} is gone (readableFrom {oldest})')
    steps, at, seen = dict((a, b) for a, b in found['migrations']['steps']), DEPLOYED, {DEPLOYED}
    while at != history[-1] and steps.get(at) not in (None, *seen):
        at = steps[at]
        seen.add(at)
    if at != history[-1]:
        out.append(f'no registered migration path from {DEPLOYED} to {history[-1]} (it stops at {at})')
    return out


def flatten(value, prefix=''):
    if isinstance(value, dict):
        for key, inner in value.items():
            yield from flatten(inner, f'{prefix}.{key}' if prefix else key)
    else:
        yield prefix, value


def differences(recorded: dict, found: dict, limit: int = 40) -> list[str]:
    old, new = dict(flatten(recorded)), dict(flatten(found))
    lines = [f'  added    {k}' for k in sorted(new.keys() - old.keys())]
    lines += [f'  removed  {k}' for k in sorted(old.keys() - new.keys())]
    lines += [f'  changed  {k}' for k in sorted(old.keys() & new.keys()) if old[k] != new[k]]
    return lines[:limit] + ([f'  ... and {len(lines) - limit} more'] if len(lines) > limit else [])


def loud(lines) -> str:
    return '\n'.join(['STORAGE FORMAT CHANGE', *lines, '',
                      f'Persisted formats are frozen until Scarab leaves pre-release ({RULE}). Stop: ask the owner',
                      'explicitly, in the chat session doing the work, before the change is written; a subagent',
                      'stops and reports to its lead. A change the owner approves there is a pull request of its',
                      f'own, and {MANIFEST} records the question and the decision with their UTC times.'])


def problems(root: Path, manifest, now: datetime) -> list[str]:
    """Empty when the tree's surface is the manifest's and the manifest's record admits it; otherwise the report."""
    try:
        found = surface(root)
    except SurfaceError as error:
        return [loud([f'the persisted-format surface cannot be read: {error}'])]
    out = []
    held = deployed_problems(found)
    if held:
        out.append(loud([f'FMT-1: the {DEPLOYED} reader and the migration path from {DEPLOYED} stay.', *held]))
    inconsistent = migration_problems(found['registry'], found['migrations'])
    if inconsistent:
        out.append(loud(['the registered snapshot migration disagrees with the format registry:',
                         *(f'  {p}' for p in inconsistent)]))
    if not isinstance(manifest, dict) or not isinstance(manifest.get('surface'), dict):
        return out + [loud([f'{MANIFEST} is missing, is not JSON, or has no surface'])]
    if manifest['surface'] != found:
        out.append(loud([f'the persisted-format surface differs from {MANIFEST}:',
                         *differences(manifest['surface'], found)]))
        return out
    approval, current = manifest.get('approval'), digest(found)
    if approval is None:
        if current != BASELINE_SURFACE_SHA256:
            out.append(loud([f'{MANIFEST} records a surface other than the baseline, with no approval entry.']))
        return out
    trouble = approval_problems(approval, now)
    if isinstance(approval, dict) and approval.get('surface_sha256') != current:
        trouble.append('its surface_sha256 is not the digest of this surface: it records the approval of another '
                       'change')
    if trouble:
        out.append(loud([f'the approval entry of {MANIFEST} is not well formed:', *(f'  {t}' for t in trouble)]))
    return out


def load_manifest(root: Path):
    """The manifest, or None when it is missing or is not JSON (`problems` reports either)."""
    file = root / MANIFEST
    if not file.is_file():
        return None
    try:
        return json.loads(file.read_text(encoding='utf-8'))
    except (ValueError, UnicodeDecodeError):
        return None


def main(argv=None) -> int:
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument('--print-surface', action='store_true', help='print the surface and its digest as JSON')
    parser.add_argument('--root', type=Path, default=ROOT)
    args = parser.parse_args(argv)
    if args.print_surface:
        try:
            found = surface(args.root)
        except SurfaceError as error:
            print(loud([f'the persisted-format surface cannot be read: {error}']), file=sys.stderr)
            return 1
        print(json.dumps({'surface': found, 'surface_sha256': digest(found)}, indent=1, sort_keys=True))
        return 0
    found = problems(args.root, load_manifest(args.root), datetime.now(timezone.utc))
    for report in found:
        print(report, file=sys.stderr)
    if not found:
        print('storage format: unchanged from docs/data/storage-format.json')
    return 1 if found else 0


if __name__ == '__main__':
    sys.exit(main())
