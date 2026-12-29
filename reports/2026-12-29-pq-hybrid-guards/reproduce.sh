#!/usr/bin/env bash
# reproduce.sh OUT: rebuilds the report's scripts into OUT, a new or empty directory. The unapplied validators are
# checked against their published sizes and script hashes (scripts/unapplied.tsv); the lab guards, the public guards,
# the native scripts and uplc/ are compared with their published bytes.
# Needs aiken v1.1.21+42babe5 (it fetches aiken-lang/stdlib v2.2.0 on the first build), Go 1.27.4 with the modules
# pinned by ../2026-12-28-pq-fndsa-plutus/harness/go.mod and go.sum, and python3. Stops at the first difference.
set -euo pipefail
H="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
[ ! -e "${1:?output directory}" ] || [ -z "$(ls -A "$1")" ] || { echo "OUT must be a new or empty directory"; exit 1; }
O=$(mkdir -p "$1" && cd "$1" && pwd)
FN="$H/../2026-12-28-pq-fndsa-plutus"
hash224() { python3 -I -c 'import hashlib,sys; print(hashlib.blake2b(bytes([3])+bytes.fromhex(sys.argv[1]),digest_size=28).hexdigest())' "$1"; }
code() { python3 -I -c 'import json,sys; print([v for v in json.load(open(sys.argv[1]))["validators"] if v["title"]==sys.argv[2]][0]["compiledCode"])' "$1" "$2"; }

# 1. the seven validators, unapplied (scripts/unapplied.tsv)
cp -r "$H/hybrid-guards" "$O/hybrid-guards"
(cd "$O/hybrid-guards" && aiken build > /dev/null)
tail -n +2 "$H/scripts/unapplied.tsv" | while IFS=$'\t' read -r v size h _; do
  c=$(code "$O/hybrid-guards/plutus.json" "$v.spend")
  [ "$(hash224 "$c")" = "$h" ] && [ $(( ${#c} / 2 )) = "$size" ] || { echo "DIFFERS: $v"; exit 1; }
  echo "same: $v ($size B, $h)"
done

# 2. the Aiken guards: each validator applied to its parameters, the lab guards (scripts/lab-guards.tsv, against
#    scripts/NAME.cbor.hex and NAME.hash; ed_fn is step 3) and the public guards (scripts/public-guards.tsv)
apply() {  # kind params -> the applied script's CBOR hex
  local m=native_signer p; case $1 in ed_slh|keyhash_slh) m=in_script ;; esac
  cp "$O/hybrid-guards/plutus.json" "$O/in.json"
  for p in ${2//,/ }; do
    (cd "$O/hybrid-guards" && aiken blueprint apply -i "$O/in.json" -o "$O/out.json" -m "$m" -v "$1" "$p" > /dev/null 2>&1)
    mv "$O/out.json" "$O/in.json"
  done
  code "$O/in.json" "$m.$1.spend"
}
tail -n +2 "$H/scripts/lab-guards.tsv" | while IFS=$'\t' read -r g kind _ h _ _ params; do
  [ "$kind" = ed_fn ] && continue
  c=$(apply "$kind" "$params")
  [ "$c" = "$(tr -d '\n' < "$H/scripts/$g.cbor.hex")" ] && [ "$(hash224 "$c")" = "$h" ] \
    && [ "$h" = "$(tr -d '\n' < "$H/scripts/$g.hash")" ] || { echo "DIFFERS: $g"; exit 1; }
  echo "same: $g ($kind, $h)"
done
tail -n +2 "$H/scripts/public-guards.tsv" | while IFS=$'\t' read -r g kind _ h _ params cbor _; do
  c=$(apply "$kind" "$params")
  [ "$c" = "$cbor" ] && [ "$(hash224 "$c")" = "$h" ] || { echo "DIFFERS: $g"; exit 1; }
  echo "same: $g ($kind, public, $h)"
done

# 2b. the native scripts (scripts/lab-native-scripts.tsv): encoded from their form and leaf key hashes, then hashed
python3 -I - "$H/scripts/lab-native-scripts.tsv" <<'PY'
import hashlib, re, sys
for line in open(sys.argv[1]).read().splitlines()[1:]:
    name, form, size, h, cbor, leaves = line.split("\t")
    keys = re.findall(r"sig ([0-9a-f]{56})", leaves)
    sigs = b"".join(bytes.fromhex("8200581c" + k) for k in keys)
    body = bytes([0x80 | len(keys)]) + sigs
    head = {"all": "8201", "any": "8202"}.get(form) or ("8303" + bytes([int(form.split()[-1])]).hex())
    c = bytes.fromhex(head) + body
    if c.hex() != cbor or len(c) != int(size) or hashlib.blake2b(b"\x00" + c, digest_size=28).hexdigest() != h:
        sys.exit(f"DIFFERS: {name}")
    print(f"same: {name} ({form}, {h})")
PY

# 3. the FN-DSA hybrid: the wrapper text, encoded and applied to the 2026-12-28 report's verifier
(cd "$FN/harness" && go build -o "$O/fndsaplutus" .)
python3 -B -I "$H/uplc/hybrid_wrappers.py" "$O/uplc" d56f83d1179902882d2fc80352a34ac183d8ac55dc04308d5eaf77b3
cmp "$O/uplc/fn_hybrid.uplc" "$H/uplc/fn_hybrid/wrapper.uplc"
"$O/fndsaplutus" encode -in "$O/uplc/fn_hybrid.uplc" -out "$O/uplc/fn_hybrid-wrapper.flat.hex" > /dev/null
"$O/fndsaplutus" apply -f "$O/uplc/fn_hybrid-wrapper.flat.hex" -a "$FN/fndsa512/scripts/verifier.flat.hex" -out "$O/uplc/fn_hybrid.flat.hex" > /dev/null
same() { [ "$(tr -d '\n' < "$1")" = "$(tr -d '\n' < "$2")" ] || { echo "DIFFERS: $1"; exit 1; }; }
same "$O/uplc/fn_hybrid-wrapper.flat.hex" "$H/uplc/fn_hybrid/wrapper.flat.hex"
same "$O/uplc/fn_hybrid.flat.hex" "$H/uplc/fn_hybrid/program.flat.hex"
p=$(python3 -I -c 'import sys; f=bytes.fromhex(open(sys.argv[1]).read().strip()); n=len(f); h=bytes([0x58,n]) if n<256 else (bytes([0x59])+n.to_bytes(2,"big") if n<65536 else bytes([0x5a])+n.to_bytes(4,"big")); print((h+f).hex())' "$O/uplc/fn_hybrid.flat.hex")
[ "$p" = "$(tr -d '\n' < "$H/uplc/fn_hybrid/program.cbor.hex")" ] && [ "$p" = "$(tr -d '\n' < "$H/scripts/ed-fn.cbor.hex")" ] \
  && [ "$(hash224 "$p")" = "$(tr -d '\n' < "$H/uplc/fn_hybrid/program.hash")" ] \
  && [ "$(hash224 "$p")" = "$(tr -d '\n' < "$H/scripts/ed-fn.hash")" ] || { echo "DIFFERS: fn_hybrid CBOR"; exit 1; }
echo "same: fn_hybrid (wrapper, program, $(tr -d '\n' < "$H/uplc/fn_hybrid/program.hash"))"
echo "all scripts reproduced"
