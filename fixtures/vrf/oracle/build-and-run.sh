#!/bin/sh
# SPDX-License-Identifier: Apache-2.0
# Builds the pinned libsodium as fixtures/vrf-proof-to-hash/oracle/build-and-run.sh does, compiles torsion_cases.c
# against it and writes /out/torsion.tsv and /out/torsion-results.tsv.
# Expects, read-only: /in/libsodium-dbb48cce.tar.gz (codeload.github.com/IntersectMBO/libsodium/tar.gz/
# dbb48cce5429cb6585c9034f002568964f1ce567) and /oracle, this directory. Run with no network.
set -eu
src=libsodium-dbb48cce5429cb6585c9034f002568964f1ce567
echo "e4f29ae3c16037e484bb69e3fa22a5565c42adf497f8f88e61ff8d9486ab863e  /in/libsodium-dbb48cce.tar.gz" | sha256sum -c -
mkdir -p /tmp/b/build && cd /tmp/b
tar xzf /in/libsodium-dbb48cce.tar.gz
cd build
CC=gcc CFLAGS="-O2 -g0 -UED25519_COMPAT" "../$src/configure" --prefix=/tmp/b/install --enable-shared \
  --disable-static --disable-dependency-tracking > /tmp/b/configure.log 2>&1
make -j3 V=1 > /tmp/b/make.log 2>&1
sha256sum src/libsodium/.libs/libsodium.so.23.3.0 >&2
gcc --version | head -1 >&2
gcc -O1 -Wall -Werror -I"../$src/src/libsodium/include" -I"../$src/src/libsodium/include/sodium" \
  -Isrc/libsodium/include -o /tmp/b/torsion_cases /oracle/torsion_cases.c \
  -Lsrc/libsodium/.libs -lsodium
LD_LIBRARY_PATH=src/libsodium/.libs /tmp/b/torsion_cases /out/torsion.tsv /out/torsion-results.tsv
