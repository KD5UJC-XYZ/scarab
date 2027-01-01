#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# Scans the immutable chunks FIRST to LAST of a public network for Byron payments that are not in the
# canonical encoding (scan.c), one line a chunk and then the sums. The chunks come
# from Mithril's per-file archives; each is held in the empty directory WORK while it is read,
# which keeps the scanner and the digests and is the caller's to remove. Each is compared with the digest Mithril's aggregator
# publishes for the file. The exit status is 1 if a chunk is missing, fails or has another digest.
# Needs gcc, curl, jq, zstd and GNU tar.
#
#   scan.sh release-mainnet 0 207 WORK
#   scan.sh release-preprod 0 3 WORK
set -euo pipefail
network=$1 first=$2 last=$3
here=$(cd "$(dirname "$0")" && pwd)
work=$(cd "$4" && pwd)
held=$(ls -A "$work")
[ -z "$held" ] || { echo "$4 is not empty" >&2; exit 2; }
gcc -O2 -Wall -Wextra -Werror -o "$work/scan" "$here/scan.c"
curl -sSf --retry 5 "https://aggregator.$network.api.mithril.network/aggregator/artifact/cardano-database/digests" |
  jq -r '.[] | select(.immutable_file_name | endswith(".chunk")) | "\(.immutable_file_name) \(.digest)"' > "$work/digests"
export work network
chunk() {
  set -o pipefail
  local name digest line
  name=$(printf %05d "$1")
  curl -sSf --retry 5 "https://storage.googleapis.com/cdn.aggregator.$network.api.mithril.network/cardano-database/immutable/$name.tar.zst" |
    zstd -dc | tar -xOf - --wildcards '*.chunk' > "$work/$name" &&
    digest=$(sha256sum < "$work/$name" | cut -d' ' -f1) && grep -qx "$name.chunk $digest" "$work/digests" &&
    line=$("$work/scan" "$name" < "$work/$name") && echo "$line sha256 $digest" || echo "$name FAILED"
  : > "$work/$name"
}
export -f chunk
seq "$first" "$last" | xargs -P 8 -I{} bash -c 'chunk {}' | sort | awk -v expected=$((last - first + 1)) '
  { print }
  /FAILED/ { failed = 1; next }
  { n++; blocks += $3; boundaries += $5; later += $7; payments += $9; others += $11 }
  END {
    print "chunks", n, "blocks", blocks, "boundaries", boundaries, "later", later, "payments", payments, "notcanonical", others
    exit failed || n != expected
  }'
