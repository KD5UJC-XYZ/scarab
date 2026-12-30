#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# runner-job.sh HARNESS OUT PROCS WARMUP_S ROUNDS SAMPLE_MS: the benchmark in one GitHub-hosted runner job
# (.github/workflows/pq-witness-bench.yml), on Linux, macOS or Windows (Git Bash). It builds pricebench with the Go
# on PATH, makes a vectors file (64 keys per scheme, as on our machines), and runs PROCS times, one at a time: a Go
# process, a Go process with Go's SHA-256 instructions turned off (GODEBUG cpu.sha=off on amd64, cpu.sha2=off on
# arm64; not on Windows, where Go ignores it), and a JVM process on HARNESS (pack-jvm-harness.sh's output) with the java on PATH. Each is held to two
# processors (GOMAXPROCS, -XX:ActiveProcessorCount). Writes to OUT: job.txt (the machine as the job saw it),
# job.log, go.tsv, go-shaoff.tsv and jvm.tsv. A JVM process that fails is logged and the job goes on.
set -uo pipefail
case "$(uname -s)" in
  MINGW* | MSYS* | CYGWIN*) os=windows sep=';' exe=.exe ;;
  Darwin) os=macos sep=: exe= ;;
  *) os=linux sep=: exe= ;;
esac
posix() { if [ $os = windows ]; then cygpath -u "$1"; else echo "$1"; fi; }
here=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
H=$(cd "$(posix "$1")" && pwd); mkdir -p "$(posix "$2")"; O=$(cd "$(posix "$2")" && pwd); P=$3; WS=$4; R=$5; MS=$6
W=$(mktemp -d); cd "$W" || exit 1
log() { echo "$(date -u +%FT%TZ) $*" >> "$O/job.log"; }
load() {
  case $os in
    linux) cut -d' ' -f1-3 /proc/loadavg ;;
    macos) sysctl -n vm.loadavg | tr -d '{}' | xargs ;;
    *) echo n/a ;;
  esac
}
kv() { printf '%s\t%s\n' "$1" "$2" >> "$O/job.txt"; }
ps1() { powershell -NoProfile -Command "$1" | tr -d '\r'; }

(cd "$here/pricebench" && GOFLAGS=-mod=readonly GOTOOLCHAIN=local CGO_ENABLED=0 go build -trimpath -o "$W/pricebench$exe" .) || exit 1
pb=$W/pricebench$exe
case "$("$pb" cpuinfo | awk '$1 == "goarch" {print $2}')" in arm64) off=cpu.sha2=off ;; *) off=cpu.sha=off ;; esac

: > "$O/job.txt"
kv runner "${RUNNER_LABEL:-?}"; kv job "${JOB_INDEX:-?}"; kv image "${ImageOS:-?} ${ImageVersion:-?}"; kv os_family "$os"
kv uname "$(uname -srm)"
case $os in
  linux)
    kv os "$(. /etc/os-release && echo "$PRETTY_NAME")"
    kv cpu "$(lscpu | sed -n 's/^Model name: *//p' | head -1)"
    kv vendor "$(lscpu | sed -n 's/^Vendor ID: *//p' | head -1)"
    kv logical_cpus "$(nproc)"
    kv virtualisation "$(systemd-detect-virt 2>/dev/null || echo ?); $(cat /sys/class/dmi/id/sys_vendor 2>/dev/null) $(cat /sys/class/dmi/id/product_name 2>/dev/null)"
    kv flags "$(grep -m1 -E '^(flags|Features)' /proc/cpuinfo | tr ' ' '\n' | grep -xE 'sha_ni|sha2|sha512|sha3|asimd|aes|avx2|avx512f' | sort | paste -sd' ')"
    kv memory_mib "$(free -m | awk '/Mem:/{print $2}')"
    ;;
  macos)
    kv os "macOS $(sw_vers -productVersion) ($(sw_vers -buildVersion))"
    kv cpu "$(sysctl -n machdep.cpu.brand_string)"
    kv logical_cpus "$(sysctl -n hw.ncpu)"
    kv virtualisation "hv_vmm_present=$(sysctl -n kern.hv_vmm_present 2>/dev/null || echo ?); $(sysctl -n hw.model)"
    kv flags "$(for f in FEAT_SHA256 FEAT_SHA512 FEAT_SHA3 AdvSIMD FEAT_AES; do printf '%s=%s ' "$f" "$(sysctl -n hw.optional.arm.$f 2>/dev/null || sysctl -n hw.optional.$f 2>/dev/null || echo ?)"; done)"
    kv memory_mib "$(($(sysctl -n hw.memsize) / 1048576))"
    ;;
  windows)
    kv os "$(ps1 '(Get-CimInstance Win32_OperatingSystem | ForEach-Object { $_.Caption + " " + $_.Version })')"
    kv cpu "$(ps1 '(Get-CimInstance Win32_Processor | Select-Object -First 1).Name')"
    kv logical_cpus "${NUMBER_OF_PROCESSORS:-?}"
    kv virtualisation "$(ps1 '(Get-CimInstance Win32_ComputerSystem | ForEach-Object { $_.Manufacturer + " " + $_.Model })')"
    kv memory_mib "$(ps1 '[math]::Round((Get-CimInstance Win32_ComputerSystem).TotalPhysicalMemory / 1MB)')"
    ;;
esac
"$pb" cpuinfo | while read -r k v; do kv "go_$k" "$v"; done
kv go_shaoff "$off"
GODEBUG=$off "$pb" cpuinfo 2> /dev/null | awk '$1 == "sha256_ns" {print $2}' | while read -r v; do kv go_shaoff_sha256_ns "$v"; done
kv java "$(java -version 2>&1 | tr -d '\r' | paste -sd' ' -)"
kv load_start "$(load)"

"$pb" gen -n 64 -out vectors.tsv || exit 1
kv vectors_sha256 "$( (sha256sum vectors.tsv 2>/dev/null || shasum -a 256 vectors.tsv) | cut -c1-64)"
cp -R "$H" harness
cp "$here/ScarabVerifyBench.java" harness/
printf -- '-cp\n%s\n' "$(sed 's#^#harness/#' harness/cp.txt | tr -d '\r' | paste -sd"$sep" -)" > jvm.args

for i in $(seq 1 "$P"); do
  log "go proc $i start; load $(load)"
  GOMAXPROCS=2 "$pb" bench -vec vectors.tsv -proc "$i" -warmup-s "$WS" -rounds "$R" -sample-ms "$MS" -out go.tsv >> "$O/job.log" 2>&1 ||
    { log "go proc $i failed"; exit 1; }
  if [ "$os" != windows ]; then
    log "go-shaoff proc $i start ($off); load $(load)"
    GOMAXPROCS=2 GODEBUG=$off "$pb" bench -vec vectors.tsv -proc "$i" -warmup-s "$WS" -rounds "$R" -sample-ms "$MS" -out go-shaoff.tsv \
      >> "$O/job.log" 2>&1 || { log "go-shaoff proc $i failed"; exit 1; }
  fi
  log "jvm proc $i start; load $(load)"
  java -Xmx1g -XX:+UseG1GC -XX:ActiveProcessorCount=2 --sun-misc-unsafe-memory-access=allow --enable-native-access=ALL-UNNAMED \
    -XX:+UnlockDiagnosticVMOptions -XX:-ReduceAllocationMerges @jvm.args harness/ScarabVerifyBench.java \
    vectors.tsv "$i" "$WS" "$R" "$MS" jvm.tsv >> "$O/job.log" 2>&1 || log "jvm proc $i failed (exit $?)"
done
kv load_end "$(load)"
log "end; load $(load)"
for f in go.tsv go-shaoff.tsv jvm.tsv; do [ -f "$f" ] && cp "$f" "$O/"; done
exit 0
