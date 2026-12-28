#!/usr/bin/env bash
# reproduce.sh OUT: rebuilds the report's scripts into OUT and compares them with scripts/ and uplc/.
# Needs aiken v1.1.21+42babe5 (it fetches aiken-lang/stdlib v2.2.0 on the first build), Go 1.27.4 with the modules
# pinned by ../2026-12-28-pq-fndsa-plutus/harness/go.mod and go.sum, and python3. Stops at the first difference.
set -euo pipefail
H="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
O=$(mkdir -p "${1:?output directory}" && cd "$1" && pwd)
FN="$H/../2026-12-28-pq-fndsa-plutus"
hash224() { python3 -I -c 'import hashlib,sys; print(hashlib.blake2b(bytes([3])+bytes.fromhex(sys.argv[1]),digest_size=28).hexdigest())' "$1"; }
code() { python3 -I -c 'import json,sys; print([v for v in json.load(open(sys.argv[1]))["validators"] if v["title"]==sys.argv[2]][0]["compiledCode"])' "$1" "$2"; }

# 1. the seven validators, unapplied (scripts/unapplied.tsv)
rm -rf "$O/hybrid-guards"; cp -r "$H/hybrid-guards" "$O/hybrid-guards"
(cd "$O/hybrid-guards" && aiken build > /dev/null)
tail -n +2 "$H/scripts/unapplied.tsv" | while IFS=$'\t' read -r v size h _; do
  c=$(code "$O/hybrid-guards/plutus.json" "$v.spend")
  [ "$(hash224 "$c")" = "$h" ] && [ $(( ${#c} / 2 )) = "$size" ] || { echo "DIFFERS: $v"; exit 1; }
  echo "same: $v ($size B, $h)"
done

# 2. the lab guards: each validator applied to its parameters (scripts/lab-guards.tsv), except ed_fn (step 3)
tail -n +2 "$H/scripts/lab-guards.tsv" | while IFS=$'\t' read -r g kind _ h _ _ params; do
  [ "$kind" = ed_fn ] && continue
  m=native_signer; case $kind in ed_slh|keyhash_slh) m=in_script ;; esac
  cp "$O/hybrid-guards/plutus.json" "$O/in.json"
  for p in ${params//,/ }; do
    (cd "$O/hybrid-guards" && aiken blueprint apply -i "$O/in.json" -o "$O/out.json" -m "$m" -v "$kind" "$p" > /dev/null 2>&1)
    mv "$O/out.json" "$O/in.json"
  done
  c=$(code "$O/in.json" "$m.$kind.spend")
  [ "$c" = "$(tr -d '\n' < "$H/scripts/$g.cbor.hex")" ] && [ "$(hash224 "$c")" = "$h" ] || { echo "DIFFERS: $g"; exit 1; }
  echo "same: $g ($kind, $h)"
done

# 3. the FN-DSA hybrid: the wrapper text, encoded and applied to the 2026-12-28 report's verifier
(cd "$FN/harness" && go build -o "$O/fndsaplutus" .)
python3 -B -I "$H/uplc/hybrid_wrappers.py" "$O/uplc" d56f83d1179902882d2fc80352a34ac183d8ac55dc04308d5eaf77b3
cmp "$O/uplc/fn_hybrid.uplc" "$H/uplc/fn_hybrid/wrapper.uplc"
"$O/fndsaplutus" encode -in "$O/uplc/fn_hybrid.uplc" -out "$O/uplc/fn_hybrid-wrapper.flat.hex" > /dev/null
"$O/fndsaplutus" apply -f "$O/uplc/fn_hybrid-wrapper.flat.hex" -a "$FN/fndsa512/scripts/verifier.flat.hex" -out "$O/uplc/fn_hybrid.flat.hex" > /dev/null
same() { [ "$(tr -d '\n' < "$1")" = "$(tr -d '\n' < "$2")" ] || { echo "DIFFERS: $1"; exit 1; }; }
same "$O/uplc/fn_hybrid-wrapper.flat.hex" "$H/uplc/fn_hybrid/wrapper.flat.hex"
same "$O/uplc/fn_hybrid.flat.hex" "$H/uplc/fn_hybrid/program.flat.hex"
p=$(tr -d '\n' < "$H/uplc/fn_hybrid/program.cbor.hex")
[ "$(hash224 "$p")" = "$(tr -d '\n' < "$H/uplc/fn_hybrid/program.hash")" ] && [ "$p" = "$(tr -d '\n' < "$H/scripts/ed-fn.cbor.hex")" ] || { echo "DIFFERS: fn_hybrid CBOR"; exit 1; }
echo "same: fn_hybrid (wrapper, program, $(tr -d '\n' < "$H/uplc/fn_hybrid/program.hash"))"
echo "all scripts reproduced"
