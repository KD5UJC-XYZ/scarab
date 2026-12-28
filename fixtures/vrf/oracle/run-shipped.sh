#!/bin/sh
# SPDX-License-Identifier: Apache-2.0
# Compiles shipped_verify.c, runs it on a released cardano-node executable for every fixed-size row of vectors.tsv,
# additional.tsv and torsion.tsv, and compares the verdicts and outputs with the recorded ones. It first prints the
# one byte match of a direct call of the verifier, and fails when there is another match of its address or when the
# symbol before the call is not the worker of Cardano.Crypto.VRF.Praos.verify (shipped_verify.c says what that shows).
# Expects, read-only: /node, the executable, and /vrf, the directory fixtures/vrf. Run with no network.
set -eu
gcc --version | head -1
sha256sum /node
gcc -O1 -Wall -Wextra -Werror -o /tmp/shipped_verify /vrf/oracle/shipped_verify.c
/tmp/shipped_verify --call /node
check() {
  /tmp/shipped_verify /node < "/vrf/$1" > /tmp/actual.tsv
  grep -v "$(printf '\tMALFORMED')\$" "/vrf/$2" > /tmp/expected.tsv
  cmp /tmp/expected.tsv /tmp/actual.tsv
  echo "$1: $(wc -l < /tmp/actual.tsv) rows equal $2"
}
check vectors.tsv expected.tsv
check additional.tsv additional-results.tsv
check torsion.tsv torsion-results.tsv
