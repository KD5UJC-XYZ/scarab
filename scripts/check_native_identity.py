#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""The native crypto libraries a JAR carries match their pins and pass the ADX/BMI2 switch check.

Scarab ships two pinned native crypto library families:
1. `tech.pegasys:jblst` (blst v0.3.17, ADR 0025), pinned in `Blst.pinned` (`crypto/.../bls/Blst.scala`).
2. `org.scalus:scalus-crypto-jni:0.1.0` (ADR 0020, amendment of 2026-12-14), pinned in `CryptoPlatform`
   (`plutus-scalus/.../ScalusNativeCrypto.scala`) for the opt-in `--plutus-vm scalus` evaluator.

This script checks a JAR (the assembly, `jblst`, or `scalus-crypto-jni`) against those pins and runs
`check_native_isa.py` on the Linux/amd64 library(ies): their ADX/BMI2 code must sit behind blst's
run-time CPU switch so the JVM never dies with SIGILL on older x86-64 processors.

    python3 scripts/check_native_identity.py <jar> [--require-scalus-crypto] [--scalus-crypto-jar] [--output <dir>]

It writes `receipt.json` to the output directory: coordinates, pinned and packaged SHA-256 of each
library, and ISA results. The release candidate binds that receipt to its JAR.
Pure standard library, plus `objdump` for the ISA check.
"""
from pathlib import Path
import argparse
import hashlib
import json
import re
import sys
import zipfile

import check_native_isa

ROOT = Path(__file__).resolve().parents[1]
PINS = 'crypto/src/main/scala/xyz/kd5ujc/scarab/crypto/bls/Blst.scala'
SCALUS_PINS = 'plutus-scalus/src/main/scala/xyz/kd5ujc/scarab/plutus/scalus/ScalusNativeCrypto.scala'
LICENCE_INDEX = 'licenses/index.json'
DEPENDENCIES = 'project/Dependencies.scala'
PREFIX = 'supranational/blst/'
LINUX_AMD64 = 'Linux/amd64/libblst.so'
LIBRARY = 'tech.pegasys:jblst'
BLST_COMMIT = '54e6e55674722fc2797ebb4bbb71b26d881eb4b8'

SCALUS_PREFIX = 'natives/'
SCALUS_LINUX_AMD64 = 'natives/linux_64/libscalus_crypto.so'
SCALUS_LIBRARY = 'org.scalus:scalus-crypto-jni'
SCALUS_VERSION = '0.1.0'


def pins_from(text):
    """The pinned sha-256 of each library resource, by its name under `supranational/blst/`, from the
    text of `Blst.scala`."""
    found = dict(re.findall(r'"([A-Za-z]+/[A-Za-z0-9_]+/[A-Za-z0-9_.]+)" -> "([a-f0-9]{64})"', text))
    if LINUX_AMD64 not in found:
        raise ValueError(f'{PINS} pins no {LINUX_AMD64}')
    return found


def scalus_pins_from(text):
    """The pinned sha-256 of each `scalus-crypto-jni` native resource from `ScalusNativeCrypto.scala`."""
    found = dict(re.findall(
        r'"(natives/[A-Za-z0-9_]+/[A-Za-z0-9_.]+)",\s*LibraryDigest\.pinned\("([a-f0-9]{64})"\)',
        text,
    ))
    if SCALUS_LINUX_AMD64 not in found:
        raise ValueError(f'{SCALUS_PINS} pins no {SCALUS_LINUX_AMD64}')
    return found


def version_from(text):
    """The jblst version, from the text of `project/Dependencies.scala`."""
    found = re.findall(r'val jblst = "([^"]+)"', text)
    if len(found) != 1:
        raise ValueError(f'{DEPENDENCIES} must declare one jblst version')
    return found[0]


def pins(root=ROOT):
    return pins_from((root / PINS).read_text())


def scalus_pins(root=ROOT):
    return scalus_pins_from((root / SCALUS_PINS).read_text())


def packaged(jar):
    """The sha-256 of each `supranational/blst/<os>/<arch>/<library>` entry of the JAR."""
    with zipfile.ZipFile(jar) as archive:
        return {name[len(PREFIX):]: hashlib.sha256(archive.read(name)).hexdigest()
                for name in archive.namelist()
                if name.startswith(PREFIX) and name.count('/') == 4 and not name.endswith('/')}


def packaged_scalus(jar):
    """The sha-256 of each `natives/<platform>/<library>` entry containing `scalus_crypto`."""
    with zipfile.ZipFile(jar) as archive:
        return {name: hashlib.sha256(archive.read(name)).hexdigest()
                for name in archive.namelist()
                if name.startswith(SCALUS_PREFIX) and name.count('/') == 2 and not name.endswith('/')
                and 'scalus_crypto' in name.rsplit('/', 1)[-1]}


# The ADX/BMI2 analysis of a library inside a JAR (a seam for tests, whose JARs hold no real library).
analyse_library = check_native_isa.check


def _isa_summary(isa):
    return isa and {k: isa[k] for k in ('instructions', 'extensionFunctions', 'gatedRegion')} | {
        'ungatedEntries': len(isa['ungatedEntries'])}


def verify_scalus_texts(jar, scalus_pins_text):
    """Verify `scalus-crypto-jni` native entries and Linux/amd64 ADX/BMI2 gating for a JAR."""
    expected, found = scalus_pins_from(scalus_pins_text), packaged_scalus(jar)
    resources = {name: {'pinned': expected.get(name), 'packaged': found.get(name)}
                 for name in sorted(set(expected) | set(found))}
    problems = [name for name, pair in resources.items() if pair['pinned'] != pair['packaged']]
    isa = analyse_library(Path(jar), member=SCALUS_LINUX_AMD64) if SCALUS_LINUX_AMD64 in found else None
    section = {
        'status': 'failed',
        'library': SCALUS_LIBRARY,
        'version': SCALUS_VERSION,
        'resources': resources,
        'isa': _isa_summary(isa),
    }
    if problems:
        section['error'] = 'packaged scalus-crypto-jni libraries differ from the pins: ' + ', '.join(problems)
    elif isa is None or isa['ungatedEntries']:
        section['error'] = f'{SCALUS_LINUX_AMD64} has ADX/BMI2 code outside the CPU switch'
    else:
        section['status'] = 'passed'
    return section


def expects_scalus_crypto(index_text):
    """Whether `licenses/index.json` declares the packaged Linux/amd64 `scalus-crypto-jni` native library."""
    data = json.loads(index_text)
    return any(SCALUS_LINUX_AMD64 in entry.get('paths', ()) for entry in data.get('natives', ()))


def verify_texts(jar, pins_text, dependencies_text, scalus_pins_text=None, require_scalus=False):
    """The receipt, from the texts of the pinned source files; `status` is `passed` only when
    every pinned library is packaged with its pinned bytes, nothing unpinned is, and the Linux/amd64
    library(ies) have no ungated ADX/BMI2 entry."""
    expected, found = pins_from(pins_text), packaged(jar)
    receipt = {'schemaVersion': 1, 'status': 'failed', 'library': LIBRARY, 'version': version_from(dependencies_text),
               'blstCommit': BLST_COMMIT, 'jarSha256': hashlib.sha256(Path(jar).read_bytes()).hexdigest(),
               'resources': {name: {'pinned': expected.get(name), 'packaged': found.get(name)}
                             for name in sorted(set(expected) | set(found))}}
    problems = [name for name, pair in receipt['resources'].items() if pair['pinned'] != pair['packaged']]
    isa = analyse_library(Path(jar), member=PREFIX + LINUX_AMD64) if LINUX_AMD64 in found else None
    receipt['isa'] = _isa_summary(isa)
    scalus_found = packaged_scalus(jar)
    scalus_section = None
    if scalus_found and scalus_pins_text is None:
        receipt['error'] = 'packaged scalus-crypto-jni libraries present without pins'
        return receipt
    if require_scalus and scalus_pins_text is None:
        receipt['error'] = 'scalus-crypto-jni pins were not supplied'
        return receipt
    if scalus_pins_text is not None and (require_scalus or scalus_found):
        scalus_section = verify_scalus_texts(jar, scalus_pins_text)
        receipt['plutusCrypto'] = scalus_section
    if problems:
        receipt['error'] = 'packaged libraries differ from the pins: ' + ', '.join(problems)
    elif isa is None or isa['ungatedEntries']:
        receipt['error'] = f'{LINUX_AMD64} has ADX/BMI2 code outside the CPU switch'
    elif scalus_section is not None and scalus_section['status'] != 'passed':
        receipt['error'] = scalus_section['error']
    else:
        receipt['status'] = 'passed'
    return receipt


def verify(jar, root=ROOT, require_scalus=False):
    """The receipt for the pins of the source tree at `root`."""
    scalus_path = root / SCALUS_PINS
    scalus_text = scalus_path.read_text() if scalus_path.is_file() else None
    return verify_texts(jar, (root / PINS).read_text(), (root / DEPENDENCIES).read_text(),
                        scalus_pins_text=scalus_text, require_scalus=require_scalus)


def verify_scalus_jar(jar, root=ROOT):
    """Standalone receipt for a `scalus-crypto-jni` JAR (without jblst entries)."""
    section = verify_scalus_texts(jar, (root / SCALUS_PINS).read_text())
    return {'schemaVersion': 1, 'jarSha256': hashlib.sha256(Path(jar).read_bytes()).hexdigest()} | section


def main():
    parser = argparse.ArgumentParser(description=__doc__.split('\n\n')[0])
    parser.add_argument('jar', type=Path, help='a JAR carrying jblst and/or scalus-crypto-jni libraries')
    parser.add_argument('--require-scalus-crypto', action='store_true',
                        help='require all pinned scalus-crypto-jni native libraries in the JAR (for assemblies)')
    parser.add_argument('--scalus-crypto-jar', action='store_true',
                        help='verify a standalone scalus-crypto-jni JAR (no jblst entries)')
    parser.add_argument('--output', type=Path, help='directory for receipt.json')
    args = parser.parse_args()
    if args.scalus_crypto_jar:
        receipt = verify_scalus_jar(args.jar)
    else:
        receipt = verify(args.jar, require_scalus=args.require_scalus_crypto)
    if args.output:
        args.output.mkdir(parents=True, exist_ok=True)
        (args.output / 'receipt.json').write_text(json.dumps(receipt, indent=2) + '\n')
    print(json.dumps(receipt, indent=2))
    return 0 if receipt['status'] == 'passed' else 1


if __name__ == '__main__':
    sys.exit(main())
