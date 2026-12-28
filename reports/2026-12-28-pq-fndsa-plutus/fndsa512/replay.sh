#!/usr/bin/env bash
# replay.sh [OUT]: replays the offline measurements that need no unpublished input, into OUT (default replay/),
# and compares them with measurements/ (gen/replay_check.py):
#   the 158 cases of cases/main.tsv on the verifier's test builds (full, pfx, mu) on plutigo, on go-fn-dsa and on
#   the Python model; the probe cases (cases/probe.tsv) on the probe builds; the probe with a zero mask; the bare
#   verifier on the two public spends, whose key, message and signature gen/spends.py derives from transactions/
#   (cases/public-spends.tsv). Costs: plutusv3-costs.json.
# FNDSAPLUTUS names the harness binary built from ../harness (default: fndsaplutus on PATH). Python 3, standard library.
set -euo pipefail
cd "$(dirname "${BASH_SOURCE[0]}")"; O=${1:-replay}; FP=${FNDSAPLUTUS:-fndsaplutus}; C=plutusv3-costs.json; mkdir -p "$O"
python3 -B -I gen/emit.py "$O" full pfx mu probe probe-nozero
for v in full pfx mu probe probe-nozero; do $FP encode -in "$O/core-$v.uplc" -out "$O/core-$v.flat.hex" > /dev/null; done
python3 -B -I gen/jobs.py main ../cases/main.tsv "$O"
python3 -B -I gen/jobs.py probe ../cases/probe.tsv "$O/probe.jobs"
python3 -B -I gen/jobs.py zero ../cases/main.tsv "$O/zero.jobs"
python3 -B -I gen/spends.py ../transactions "$O/public-spends.tsv" > /dev/null
python3 -B -I gen/jobs.py spends "$O/public-spends.tsv" "$O/spends.jobs"
for v in full pfx mu; do $FP batch -program "$O/core-$v.flat.hex" -jobs "$O/main-$v.jobs" -out "$O/main-$v.out" -costs $C > /dev/null; done
$FP batch -program "$O/core-probe.flat.hex" -jobs "$O/probe.jobs" -out "$O/probe.out" -costs $C > /dev/null
$FP batch -program "$O/core-probe-nozero.flat.hex" -jobs "$O/probe.jobs" -out "$O/probe-nozero.out" -costs $C > /dev/null
$FP batch -program "$O/core-probe.flat.hex" -jobs "$O/zero.jobs" -out "$O/zero.out" -costs $C > /dev/null
$FP batch -program "$O/core-full.flat.hex" -jobs "$O/spends.jobs" -out "$O/spends.out" -costs $C > /dev/null
$FP fndsa verify -in ../cases/main.tsv -out "$O/main-go.tsv"
python3 -B -I gen/replay_check.py "$O"
