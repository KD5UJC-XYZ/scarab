#!/usr/bin/env bash
# build.sh [OUT]: builds the FN-DSA-512 verifier and the vault into OUT (default out/) and compares them with scripts/.
#   verifier  gen/emit.py writes verifier.uplc; the harness encodes it to flat
#   vault     [wrapper verifier]: improve.blue's plutus-falcon-512 example wrapper (wrapper/wrapper.flat.hex, unchanged)
#             applied to the verifier by the harness
# FNDSAPLUTUS names the harness binary built from ../harness (default: fndsaplutus on PATH). Python 3, standard library.
set -euo pipefail
cd "$(dirname "${BASH_SOURCE[0]}")"; O=${1:-out}; FP=${FNDSAPLUTUS:-fndsaplutus}; mkdir -p "$O"
python3 -B -I gen/emit.py "$O"
$FP encode -in "$O/verifier.uplc" -out "$O/verifier.flat.hex" > /dev/null
$FP apply -f wrapper/wrapper.flat.hex -a "$O/verifier.flat.hex" -out "$O/vault.flat.hex" > /dev/null
python3 -B -I gen/cborhash.py "$O" verifier vault
for n in verifier vault; do for e in flat.hex cbor.hex hash; do cmp "$O/$n.$e" "scripts/$n.$e"; done; done
echo "identical to scripts/"
