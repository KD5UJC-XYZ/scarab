#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# runbench.sh DIR TAG PROCS WARMUP_S ROUNDS SAMPLE_MS: the benchmark on one of our machines. DIR holds bin/pricebench
# (a static linux/amd64 build), ScarabVerifyBench.java, cp.txt (the classpath as seen at /b), the classes and jars it
# names, and vectors/vectors.tsv. PROCS times, one at a time, each in a throwaway container limited to 2 CPUs and
# 2 GB with no network: a Go process, a Go process with Go's SHA-256 instructions turned off (GODEBUG=cpu.sha=off),
# and a JVM process. Rows go to DIR/out/TAG-go.tsv, TAG-go-shaoff.tsv and TAG-jvm.tsv; the processor, the load
# average before each process and the processes' own lines to DIR/out/TAG.log. NICE (default 0) sets each process's
# niceness inside its container: 10 on machine D; the earlier runs predate the option and match 0.
set -euo pipefail
B=$(cd "$1" && pwd); TAG=$2; P=$3; WS=$4; R=$5; MS=$6
IMAGE=${IMAGE:-scarab-jdk:local}
NICE=${NICE:-0}
L=(--label xyz.kd5ujc.scarab.kind=devnet --label xyz.kd5ujc.scarab.owner=pq-pricing)
RUN=(docker run --rm "${L[@]}" --network none --cpus 2 --memory 2g -u "$(id -u):$(id -g)" -v "$B:/b" -w /b)
CP=$(cat "$B/cp.txt")
mkdir -p "$B/out"
log() { echo "$(date -u +%FT%TZ) $*" >> "$B/out/$TAG.log"; }
load() { cut -d' ' -f1-3 /proc/loadavg; }
log "host $(nproc) processors; $(grep -m1 'model name' /proc/cpuinfo); kernel $(uname -r); load $(load); $(free -m | awk '/Mem:/{print "available MiB " $7}')"
log "image $IMAGE $(docker image inspect "$IMAGE" --format '{{.Id}}')"
log "niceness $NICE"
"${RUN[@]}" --name "pqprice-$TAG-cpuinfo" --entrypoint nice "$IMAGE" -n "$NICE" /b/bin/pricebench cpuinfo \
  >> "$B/out/$TAG.log" 2>&1
"${RUN[@]}" --name "pqprice-$TAG-cpuinfo-shaoff" -e GODEBUG=cpu.sha=off --entrypoint nice "$IMAGE" -n "$NICE" \
  /b/bin/pricebench cpuinfo >> "$B/out/$TAG.log" 2>&1
gorun() {
  "${RUN[@]}" --name "pqprice-$TAG-$1-$2" -e GOMAXPROCS=2 -e "GODEBUG=$3" --entrypoint nice "$IMAGE" -n "$NICE" \
    /b/bin/pricebench bench -vec /b/vectors/vectors.tsv -proc "$2" -warmup-s "$WS" -rounds "$R" -sample-ms "$MS" \
    -out "/b/out/$TAG-$1.tsv" >> "$B/out/$TAG.log" 2>&1
}
for i in $(seq 1 "$P"); do
  log "go proc $i start; load $(load)"
  gorun go "$i" ""
  log "go-shaoff proc $i start; load $(load)"
  gorun go-shaoff "$i" cpu.sha=off
  log "jvm proc $i start; load $(load)"
  "${RUN[@]}" --name "pqprice-$TAG-jvm-$i" -e MALLOC_ARENA_MAX=2 --entrypoint nice "$IMAGE" -n "$NICE" java -Xmx1g \
    -XX:+UseG1GC -XX:ActiveProcessorCount=2 --sun-misc-unsafe-memory-access=allow --enable-native-access=ALL-UNNAMED \
    -XX:+UnlockDiagnosticVMOptions -XX:-ReduceAllocationMerges -cp "$CP" /b/ScarabVerifyBench.java \
    /b/vectors/vectors.tsv "$i" "$WS" "$R" "$MS" "/b/out/$TAG-jvm.tsv" >> "$B/out/$TAG.log" 2>&1
done
log "end; load $(load)"
