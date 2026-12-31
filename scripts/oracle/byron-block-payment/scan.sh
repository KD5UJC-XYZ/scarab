#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# Scans the immutable chunks FIRST to LAST of a public network for Byron payments that are not in the
# canonical encoding (scan.c), one line a chunk and then the sums. The chunks are streamed from
# Mithril's per-file archives and are not kept. A chunk that fails is named and the exit status is 1.
# Needs gcc, curl, zstd and GNU tar.
#
#   scan.sh release-mainnet 0 207
#   scan.sh release-preprod 0 3
set -euo pipefail
network=$1 first=$2 last=$3
here=$(cd "$(dirname "$0")" && pwd)
work=$(mktemp -d)
gcc -O2 -Wall -Werror -o "$work/scan" "$here/scan.c"
export work network
chunk() {
  set -o pipefail
  local name
  name=$(printf %05d "$1")
  curl -sSf --retry 5 "https://storage.googleapis.com/cdn.aggregator.$network.api.mithril.network/cardano-database/immutable/$name.tar.zst" |
    zstd -dc | tar -xOf - --wildcards '*.chunk' | "$work/scan" "$name" || echo "$name FAILED"
}
export -f chunk
seq "$first" "$last" | xargs -P 8 -I{} bash -c 'chunk {}' | sort | awk '
  { print }
  /FAILED/ { failed = 1; next }
  { n++; blocks += $3; boundaries += $5; later += $7; payments += $9; others += $11 }
  END {
    print "chunks", n, "blocks", blocks, "boundaries", boundaries, "later", later, "payments", payments, "notcanonical", others
    exit failed
  }'
echo "the scanner is left in $work"
