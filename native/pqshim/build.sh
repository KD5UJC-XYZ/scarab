#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
#
# Builds native/pqshim/target/libpqshim.so (and its C header) in the Go image, for the platform of the
# image. Go is not run on the host. GOCACHE_DIR and GOMODCACHE_DIR name host directories for Go's build
# and module caches (default: under native/pqshim/target); the first build downloads the modules go.sum
# pins. A node on a network whose Shelley genesis enables pqCrypto is given the library's path in
# SCARAB_PQSHIM.
set -euo pipefail
here=$(cd "$(dirname "$0")" && pwd)
image=${PQSHIM_GO_IMAGE:-golang:1.27.4-bookworm}
gocache=${GOCACHE_DIR:-$here/target/gocache}
gomodcache=${GOMODCACHE_DIR:-$here/target/gomod}
mkdir -p "$here/target" "$gocache" "$gomodcache"
docker run --rm --user "$(id -u):$(id -g)" -e HOME=/tmp -e GOCACHE=/gocache -e GOMODCACHE=/gomod \
  -e GOFLAGS=-mod=readonly -v "$gocache":/gocache -v "$gomodcache":/gomod -v "$here":/src -w /src "$image" \
  go build -trimpath -buildmode=c-shared -o target/libpqshim.so .
sha256sum "$here/target/libpqshim.so"
