#!/usr/bin/env bash
# build.sh [OUT [FORM]]: builds the split ML-DSA-65 guard into OUT (default out/), FORM slots64 (the default, the form
# used on quantum-dingo) or slots32: the cores (gen/split65.py), the three registration policies [policy-wrapper core]
# (hashes PA, PB, PC; PC's wrapper has PA and PB compiled in) and the vault [vault-wrapper(PC) spend-FORM]. Prints each
# program's size and V3 hash. MLDSASPLIT names the harness binary built from ../harness (default: mldsasplit on PATH).
set -euo pipefail
cd "$(dirname "${BASH_SOURCE[0]}")"; O=${1:-out}; FORM=${2:-slots64}; MS=${MLDSASPLIT:-mldsasplit}; mkdir -p "$O"
CB=coreB; [ "$FORM" = slots32 ] && CB=coreB-slots32
python3 -B -I gen/split65.py "$O" coreA $CB coreC spend-$FORM > /dev/null
for n in coreA $CB coreC spend-$FORM; do $MS encode -in "$O/$n.uplc" -out "$O/$n.flat.hex" > /dev/null; done
hash() { sed -n 's/.*V3 hash \([0-9a-f]*\).*/\1/p' "$1"; }
python3 -B -I src/wrappers65.py "$O" "$FORM"
for x in A B; do
  $MS encode -in "$O/policy$x-wrapper.uplc" -out "$O/policy$x-wrapper.flat.hex" > /dev/null
done
$MS apply -f "$O/policyA-wrapper.flat.hex" -a "$O/coreA.flat.hex" -out "$O/policyA.flat.hex" | tee "$O/policyA.info"
$MS apply -f "$O/policyB-wrapper.flat.hex" -a "$O/$CB.flat.hex" -out "$O/policyB.flat.hex" | tee "$O/policyB.info"
PA=$(hash "$O/policyA.info"); PB=$(hash "$O/policyB.info")
python3 -B -I src/wrappers65.py "$O" "$FORM" "$PA" "$PB"
$MS encode -in "$O/policyC-wrapper.uplc" -out "$O/policyC-wrapper.flat.hex" > /dev/null
$MS apply -f "$O/policyC-wrapper.flat.hex" -a "$O/coreC.flat.hex" -out "$O/policyC.flat.hex" | tee "$O/policyC.info"
PC=$(hash "$O/policyC.info")
python3 -B -I src/wrappers65.py "$O" "$FORM" "$PA" "$PB" "$PC"
$MS encode -in "$O/vault-$FORM-wrapper.uplc" -out "$O/vault-wrapper.flat.hex" > /dev/null
$MS apply -f "$O/vault-wrapper.flat.hex" -a "$O/spend-$FORM.flat.hex" -out "$O/vault.flat.hex" | tee "$O/vault.info"
printf 'PA %s\nPB %s\nPC %s\nVAULT %s\n' "$PA" "$PB" "$PC" "$(hash "$O/vault.info")" > "$O/ids.txt"; cat "$O/ids.txt"
