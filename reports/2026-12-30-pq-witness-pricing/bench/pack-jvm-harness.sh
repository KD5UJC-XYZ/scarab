#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# pack-jvm-harness.sh OUT: run at the repository's root, compiles the ledger module and what it depends on with
# scripts/sbtw, and copies its runtime classpath to OUT/cp (directories and jars, numbered in classpath order), with
# OUT/cp.txt naming the entries relative to OUT, one a line. runner-job.sh runs ScarabVerifyBench.java on it.
set -euo pipefail
out=$1
mkdir -p "$out/cp"
line=$(bash scripts/sbtw "export ledger/Runtime/fullClasspath" | tee /dev/stderr | grep -E '^/[^ ]*\.jar' | tail -1)
IFS=: read -ra entries <<< "$line"
: > "$out/cp.txt"
i=0
for e in "${entries[@]}"; do
  i=$((i + 1))
  name=$(printf '%03d-%s' "$i" "$(basename "$e")")
  if [ -d "$e" ]; then cp -R "$e" "$out/cp/$name"; else cp "$e" "$out/cp/$name"; fi
  echo "cp/$name" >> "$out/cp.txt"
done
echo "$i classpath entries; $(du -sh "$out" | cut -f1)"
