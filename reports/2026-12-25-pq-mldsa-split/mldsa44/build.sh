#!/usr/bin/env bash
# build.sh [OUT]: builds the split ML-DSA-44 guard into OUT (default out/): the cores (src/split.py, from the colll78-v8
# record through A1), the registration policy P = [policy-wrapper reg-core] and the vault [vault-wrapper(P) spend].
# MLDSASPLIT names the harness binary built from ../harness (default: mldsasplit on PATH).
set -euo pipefail
cd "$(dirname "${BASH_SOURCE[0]}")"; O=${1:-out}; MS=${MLDSASPLIT:-mldsasplit}; mkdir -p "$O"
python3 -B src/split.py "$O"
python3 -B src/wrappers.py "$O" 00000000000000000000000000000000000000000000000000000000
$MS encode -in "$O/policy.uplc" -out "$O/policy-wrapper.flat.hex"
$MS apply -f "$O/policy-wrapper.flat.hex" -a "$O/reg-core.flat.hex" -out "$O/policy.flat.hex" | tee "$O/policy.info"
P=$(sed -n 's/.*V3 hash \([0-9a-f]*\).*/\1/p' "$O/policy.info")
python3 -B src/wrappers.py "$O" "$P"
$MS encode -in "$O/vault.uplc" -out "$O/vault-wrapper.flat.hex"
$MS apply -f "$O/vault-wrapper.flat.hex" -a "$O/spend.flat.hex" -out "$O/vault.flat.hex" | tee "$O/vault.info"
