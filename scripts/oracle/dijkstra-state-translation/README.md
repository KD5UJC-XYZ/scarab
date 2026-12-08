<!-- SPDX-License-Identifier: Apache-2.0 -->
# Dijkstra translation: the ledger state

**Status: Current** — optional offline reference oracle for [#826](https://github.com/KD5UJC-XYZ/scarab/issues/826).

Build the [Leios testnet oracle image](../leios-testnet/README.md) first, then:

```sh
docker build --label xyz.kd5ujc.scarab.kind=oracle \
  -f scripts/oracle/dijkstra-state-translation/Dockerfile -t scarab-dijkstra-state-translation-w49:local .
python3 scripts/oracle/dijkstra-state-translation/run.py            # offline: inputs, program and fixture match the provenance
python3 scripts/oracle/dijkstra-state-translation/run.py --replay   # run the image (no network, read-only) and compare
python3 scripts/oracle/dijkstra-state-translation/run.py --record   # rewrite the fixture and its provenance
python3 scripts/oracle/dijkstra-state-translation/run.py --record --accept-build   # ... for a build reviewed anew
```

The [W49 Conway state](../../../fixtures/leios/state-w49/README.md) at slot 197 and the
Dijkstra genesis from the same devnet are the translation inputs. The runner checks the
configured genesis hash and extracts the original Conway `NewEpochState` bytes from the
version-2 extended ledger state. The immutable image uses the W49 Cabal project of
cardano-node `2d43d1c5` and cardano-ledger `7e72138b`.

The Haskell program decodes and re-encodes Conway at version 9, applies
`TranslateEra DijkstraEra NewEpochState`, and round-trips the result at version 12.
It also reads the UTxO table and runs `upgradeTxOut` for every entry. The runner
checks the image's executable, build files, unchanged source checkouts, configured input
and ledger source digests. The [W49 recording](../../../fixtures/reference/dijkstra-state-translation-w49/README.md)
describes the results. The [historical recording](../../../fixtures/reference/dijkstra-state-translation/README.md)
retains the W44 input and result.
