<!-- SPDX-License-Identifier: Apache-2.0 -->
# Dijkstra transactions, submitted and in a block

**Status: Current** — optional offline reference oracle for
[#1974](https://github.com/KD5UJC-XYZ/scarab/issues/1974).

One program, `Main.hs`, on the unchanged ledger of each of the two builds whose node enters Dijkstra: the Leios testnet's and 12.0.
Each has its package plan in a directory of its own (`leios`, `r12`): the repositories fetched by commit, the project and its frozen
versions. Build the [existing context-reference image](../plutus/context/README.md) first, then, once for each build:

```sh
cd scripts/oracle/dijkstra-mempool
docker build --build-arg BUILD=leios -t scarab-dijkstra-mempool-leios-deps:local .
docker build --build-arg BUILD=r12 -t scarab-dijkstra-mempool-r12-deps:local .
```

An image holds the packages alone, about 11 GB. Cabal resolves them from the index states the project names, and `run.py` runs
nothing in an image whose plan is not the recorded one (`cabal.project`, its freeze file and `sources.txt`). The harness is compiled and run from the checkout, without a network:

```sh
python3 scripts/oracle/dijkstra-mempool/run.py leios            # compares with the fixture; 12.0 likewise
python3 scripts/oracle/dijkstra-mempool/run.py leios --record   # writes it
```

Each case names the verdict it is for, a refusal by a constructor its failures have to show, and the program ends without output
where another comes. It also applies two transactions that run one script in one LEDGERS and one after the other, and ends
unless both give the same state, as LEDGERS hands the scripts it read on to the next transaction and LEDGER alone does not.

The [fixture](../../../fixtures/reference/dijkstra-mempool/README.md) lists the fields and the scope. The keys are made of fixed seeds;
no node is run.
