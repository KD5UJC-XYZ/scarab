<!-- SPDX-License-Identifier: Apache-2.0 -->
# Decoders under hostile input (CBOR, blocks and headers of every era, transaction bodies, witnesses and submitted transactions, addresses, Plutus data, node-to-client queries)

Part of the [compatibility matrix](../compatibility.md); the register entry is `decoders-hostile-input` in [compatibility.json](../data/compatibility.json). The three sections below are the cells of the former matrix row, unchanged.

## Status as recorded

implemented: every decoder returns a value or a typed error, in bounded time and memory, also for items nested beyond the thread's stack

## Evidence

structured fuzzing (K3): `fuzz` project, ScalaCheck generators with byte, length-field, nesting, indefinite-length and tag mutations of the committed fixtures and of valid items sampled from the pinned CDDL, deterministic seeds, properties never-throws, time and allocation bounds (a 10-byte input declaring 2^60 elements), decode-encode round trips, including the node's volatile log and the configuration and topology JSON ([fuzzing](../running/fuzzing.md)); 400,000 cases per target in the longest run so far (4 seeds of 100,000), bugs found in [findings.md](../findings.md); `check` runs a one-minute budget, the nightly workflow `fuzz.yml` many seeds. Keys of one hash code: `SharedHashCodeSuite` reads keys that share one hash code through these paths, each within a bound of time:
- the flat and the era decoders: fetched bodies of Babbage's, Conway's and Dijkstra's tags, Alonzo blocks, and a Conway transaction the mempool reads;
- the check of a fetched Byron body's update proposal;
- the read sets of a Mary, an Alonzo, a Conway and a Dijkstra block;
- node-to-client queries.

The decoders find repeats by sorting, and the era types hold the maps and sets that `docs/design/era-typed-transactions.md` §3.5 names at sorted types; the mint maps stay hash maps, bounded per value

## Explicitly unchecked or unconfirmed

fuzzing finds crashes, not wrong verdicts (that is the oracle's job); the generators reach 1 to 25 percent valid items per target, so deep ledger rules behind a valid transaction are exercised by the ledger suites, not by the fuzzer; registered file and operator-JSON targets and known uncovered paths are inventoried in [fuzzing](../running/fuzzing.md#persisted-formats-and-operator-json-200), with gaps tracked under [#200](https://github.com/KD5UJC-XYZ/scarab/issues/200); keys of one hash code are tested on the paths `SharedHashCodeSuite` names only: the maps and sets the ledger rules build from a transaction within `maxTxSize` or a body within `maxBBSize` are bounded by that size and not tested so, and a value's asset names are bounded per value ([#1216](https://github.com/KD5UJC-XYZ/scarab/issues/1216))
