#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Check public CHaP and fixture-inventory exceptions with CI's real gitleaks rules and synthetic negative controls."""
import hashlib
import json
import os
from pathlib import Path
import secrets
import subprocess
import tempfile

ROOT = Path(__file__).resolve().parents[1]
IMAGE = "ghcr.io/gitleaks/gitleaks:v8.24.3@sha256:e1b35e12a8c6fa8901f060459cfb6b2fc4c484d3afbe3b029733a3bbfab07055"
TARGET = "scripts/oracle/byron/full/cabal.project"
INVENTORY = "docs/data/fixture-inventory.json"


def text_envelope(kind, cbor_hex):
    """A cardano-cli TextEnvelope: the "type" line precedes "cborHex", as cardano-cli writes it."""
    return json.dumps({"type": kind, "description": "Scanner control", "cborHex": cbor_hex}, indent=4) + "\n"


def scan(source, expected, target_path=TARGET, git_history=False):
    with tempfile.TemporaryDirectory(prefix="scarab-secret-scan-") as temporary:
        directory = Path(temporary)
        target = directory / "repo" / target_path
        target.parent.mkdir(parents=True)
        target.write_text(source)
        if git_history:
            # CI scans git hunks, not dir mode's arbitrary byte chunks of large files.
            repo = directory / "repo"
            subprocess.run(["git", "init", "--quiet", str(repo)], check=True, capture_output=True)
            subprocess.run(["git", "-C", str(repo), "add", "."], check=True, capture_output=True)
            subprocess.run(["git", "-C", str(repo), "-c", "user.name=Scarab scanner control",
                            "-c", "user.email=scanner-control@example.invalid", "-c", "commit.gpgsign=false",
                            "commit", "--quiet", "-m", "Public inventory scanner control"],
                           check=True, capture_output=True)
        report = directory / "report.json"
        done = subprocess.run([
            "docker", "run", "--rm", "--network", "none", "--user", f"{os.getuid()}:{os.getgid()}",
            "-e", "HOME=/tmp", "-w", "/test/repo", "-v", f"{directory}:/test", "-v", f"{ROOT / '.gitleaks.toml'}:/config.toml:ro",
            IMAGE, "git" if git_history else "dir", ".", "--config", "/config.toml", "--no-banner", "--redact",
            "--exit-code", "1", "--report-format", "json", "--report-path", "/test/report.json",
        ], text=True, capture_output=True)
        findings = json.loads(report.read_text())
        locations = [(row["RuleID"], row["File"], row["StartLine"]) for row in findings]
        assert done.returncode == bool(expected), (done.returncode, done.stderr, locations[:3])
        assert all(row["File"].endswith(target_path) for row in findings), "unexpected fixture path"
        actual = {(row["RuleID"], row["StartLine"]) for row in findings}
        assert actual == expected and len(findings) == len(expected), actual


def w49_controls(api_token, signing_envelope, type_line):
    """Bind each exact generic-token exception to public data and check the same fields still scan."""
    refusal = ROOT / "fixtures/reference/refusals"
    corpus = refusal / "conway-bootstrap-attributes-leios-w49"
    recorded = json.loads((corpus / "corpus.json").read_bytes())
    genesis_digest = recorded["genesis"]["shelley-genesis.json"]
    genesis_file = refusal / "genesis" / f"{genesis_digest}-shelley-genesis.json"
    genesis = genesis_file.read_bytes()
    assert hashlib.sha256(genesis).hexdigest() == genesis_digest
    cases = recorded["cases"][0]
    case_data = (corpus / cases["file"]).read_bytes()
    assert hashlib.sha256(case_data).hexdigest() == cases["sha256"]
    state_file = corpus / json.loads(case_data.splitlines()[0])["state"]
    state = state_file.read_bytes()
    assert hashlib.sha256(state).hexdigest() == state_file.stem
    pools = json.loads(genesis)["extraConfig"]["stakePools"]["data"].values()
    credentials = {pool["accountAddress"]["credential"]["keyHash"] for pool in pools}
    assert len(credentials) == 3
    for credential in credentials:
        raw = bytes.fromhex(credential)
        # KeyHashObj is CBOR [0, bytes28] in the independent Haskell DebugNewEpochState answer.
        assert len(raw) == 28 and state.count(bytes.fromhex("8200581c") + raw) == 4
    provenance = ROOT / "fixtures/reference/leios-genesis-w49/provenance.json"
    fixture_digest = hashlib.sha256((ROOT / "fixtures/leios/bls/devnet-pools.tsv").read_bytes()).hexdigest()
    assert json.loads(provenance.read_bytes())["compressedKeySourceSha256"] == fixture_digest
    for path, field, values in [(genesis_file, "keyHash", credentials),
                                (provenance, "compressedKeySourceSha256", {fixture_digest})]:
        tracked = str(path.relative_to(ROOT))
        original = path.read_text()
        scan(original, set(), tracked, git_history=True)
        lines = [line for line in original.splitlines() if any(value in line for value in values)]
        assert len(lines) == len(values)
        exact = "\n".join(lines) + "\n"
        expected = {("generic-api-key", i) for i in range(1, len(lines) + 1)}
        scan(exact, expected, "controls/" + tracked, git_history=True)
        scan(exact.replace(field, "api_key"), expected, tracked, git_history=True)
        mutated = exact
        for i, value in enumerate(sorted(values)):
            replacement = hashlib.sha256(f"{api_token}-{i}".encode()).hexdigest()[:len(value)]
            mutated = mutated.replace(value, replacement)
        scan(mutated, expected, tracked, git_history=True)
        scan(signing_envelope, {("cardano-text-envelope-signing-key", type_line)}, tracked, git_history=True)


def main():
    source = (ROOT / TARGET).read_text()
    scan(source, set())
    # Generated only in a disposable directory: neither value is a real credential.
    api_token = hashlib.sha256(b"Scarab secret scanner synthetic negative control").hexdigest()
    api_line = len(source.splitlines()) + 1
    private_marker = "-" * 5 + "BEGIN RSA PRIVATE " + "KEY" + "-" * 5
    private_end = "-" * 5 + "END RSA PRIVATE " + "KEY" + "-" * 5
    # The default rule needs complete framing and a body; this body cannot encode a private key.
    private_fixture = private_marker + "\n" + "not-a-private-key-fixture!" * 4 + "\n" + private_end + "\n"
    controls = source + f'api_key = "{api_token}"\n' + private_fixture
    scan(controls, {("generic-api-key", api_line), ("private-key", api_line + 1)})
    inventory = (ROOT / INVENTORY).read_text()
    scan(inventory, set(), INVENTORY, git_history=True)
    inventory_line = len(inventory.splitlines()) + 1
    scan(inventory + f'api_key = "{api_token}"\n' + private_fixture,
         {("generic-api-key", inventory_line), ("private-key", inventory_line + 1)}, INVENTORY, git_history=True)
    # This is a real public payload digest, not an invented credential or refreshed expectation.
    entries = json.loads(inventory)["files"]
    payload = next(path for path in entries if "key" in path.lower())
    assert hashlib.sha256((ROOT / payload).read_bytes()).hexdigest() == entries[payload]
    entry = f'    "{payload}": "{entries[payload]}",\n'
    scan(entry, set(), INVENTORY)
    # Neither the same entry elsewhere nor arbitrary same-file content satisfies both criteria.
    scan(entry, {("generic-api-key", 1)}, "docs/data/fixture-inventory-copy.json")
    scan(entry, {("generic-api-key", 1)}, "other/" + INVENTORY)
    malformed = [
        f'    "api_key": "{api_token}",\n',
        f'    "{payload}": "{entries[payload].upper()}",\n',
        entry.rstrip("\n") + " extra-content\n",
    ]
    for content in malformed:
        scan(content, {("generic-api-key", 1)}, INVENTORY)
    # The native refusal capture contains public reward-account key hashes. Permit only those
    # exact values at that exact path, without hiding other tokens or signing envelopes there.
    genesis_path = ("fixtures/reference/refusals/genesis/"
                    "41a5c6f0e32ada7b1da933d3603bdebb76adf616b0b32aac15fb5848262859f5-shelley-genesis.json")
    genesis = (ROOT / genesis_path).read_text()
    scan(genesis, set(), genesis_path, git_history=True)
    scan(genesis.rstrip("\n") + f'\napi_key = "{api_token}"\n' + private_fixture,
         {("generic-api-key", len(genesis.splitlines()) + 1),
          ("private-key", len(genesis.splitlines()) + 2)}, genesis_path, git_history=True)
    public_hashes = [pool["accountAddress"]["credential"]["keyHash"]
                     for pool in json.loads(genesis)["extraConfig"]["stakePools"]["data"].values()]
    for public_hash in public_hashes:
        assert len(public_hash) == 56 and all(c in "0123456789abcdef" for c in public_hash)
        scan(f'keyHash = "{public_hash}"\n', {("generic-api-key", 1)},
             "fixtures/reference/refusals/control-public-hash.json")
    pool_rule = "network/src/test/resources/upstream/w49-egress/pool-rule.tsv.manifest.json"
    relay_digest = json.loads((ROOT / pool_rule).read_text())["relayAccessPointSha256"]
    relay_line = f'"relayAccessPointSha256": "{relay_digest}"\n'
    for path in (pool_rule, "scripts/oracle/network-mux/w49-egress/prepare.py"):
        scan(relay_line + f'api_key = "{api_token}"\n', {("generic-api-key", 2)}, path, git_history=True)
    scan(relay_line, {("generic-api-key", 1)}, "other/" + pool_rule, git_history=True)
    # The signing key is random per run and exists only in memory and in the scanner's temporary directory.
    signing_envelope = text_envelope("PaymentSigningKeyShelley_ed25519", "5820" + secrets.token_hex(32))
    type_line = next(number for number, line in enumerate(signing_envelope.splitlines(), 1) if '"type"' in line)
    scan(signing_envelope, {("cardano-text-envelope-signing-key", type_line)}, "keys/payment-control.json")
    scan(signing_envelope, {("cardano-text-envelope-signing-key", type_line), ("cardano-signing-key-file", 1)},
         "keys/payment-control.skey")
    w49_controls(api_token, signing_envelope, type_line)
    # #1167: previously OR'd fixture, Byron genesis and Scala test allowlists now require AND, so a new
    # generic token in any listed file is reported, and a triggering entry at an unlisted path is reported,
    # while the listed public fixtures and CHaP root pass.
    for listed, needle in (
        ("fixtures/devnet/lsq/genesis/shelley-genesis.json", '"keyHash"'),
        ("fixtures/mainnet/byron-genesis-trimmed.json", '"signingKey"'),
        ("fixtures/reference/wallet-queries/manifest.json", '"Ouroboros/Network/PeerSelection/RelayAccessPoint.hs"'),
        ("node/src/test/scala/xyz/kd5ujc/scarab/node/forge/KeyFilesSuite.scala", "oc.hotVkey.hex"),
    ):
        listed_text = (ROOT / listed).read_text()
        scan(listed_text, set(), listed, git_history=True)
        injected_line = len(listed_text.splitlines()) + 1
        scan(listed_text.rstrip("\n") + f'\napi_key = "{api_token}"\n',
             {("generic-api-key", injected_line)}, listed, git_history=True)
        sample = next(line for line in listed_text.splitlines() if needle in line) + "\n"
        scan(sample, {("generic-api-key", 1)}, "other/" + listed, git_history=True)
    verification_envelope = text_envelope("PaymentVerificationKeyShelley_ed25519", "5820" + secrets.token_hex(32))
    scan(verification_envelope, set(), "keys/payment-verification.json")
    print("Secret scan controls passed: public CHaP root and verified inventory digests allowed; "
          "same-file API/private-key, malformed entries and other-path controls detected; "
          "synthetic TextEnvelope signing keys and .skey paths detected; verification keys allowed")


if __name__ == "__main__":
    main()
