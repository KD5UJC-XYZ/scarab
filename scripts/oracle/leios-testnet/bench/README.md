# Leios closure benchmark: the reference side

**Status: Current.** An optional, hand-run harness for #1380. It times the reference ledger's
part of the Leios voting thread's closure check on the same input `ClosureBench` (in `tools`) checks,
so the two implementations are compared on one host and one input.

`ClosureBench --export <dir> ...` writes the input it checks:

| File | Contents |
|---|---|
| `nes.cbor` | the new-epoch state, as the Haskell node writes it (`DebugNewEpochState`'s codec, UTxO `map(0)`) |
| `utxo.cbor` | the outputs the closure spends from before it: a map of `[txid, index]` to each output's ledger bytes |
| `closure.cbor` | an array of the closure's transactions in block form |
| `references.cbor` | the endorser block's own bytes, its references, whose hash is the EB hash |
| `cached.json` | the positions the transaction cache holds |
| `slot.txt` | the slot the closure is checked at |

Outside the timed span the harness ticks the state to the slot (`applyTickNoEvents`), sets the
endorser block's announcement at that slot as its announcing block leaves it, and gives the state
only the outputs the closure spends from, as `readTables` of the block's keys gives consensus.
Inside it, as the W49 voter's `validateEraEndorserBlock` does inside its timer (ouroboros-consensus
d6856cd1, `ouroboros-consensus-cardano/src/shelley/Ouroboros/Consensus/Shelley/Leios.hs:200-271`):
- it decodes the references and every transaction (`decodeEndorserBlock`);
- makes the re-builder (`mkInitEbReBuilderState`, cardano-ledger 7e72138b);
- adds each transaction in order (`snocTxEbReBuilder`): at a cached position as the token
  `unsafeMakeValidatedTx` makes on the state the transaction meets, otherwise in full;
- and finalizes (`finalizeEbReBuilder`), forcing the final UTxO.

The table read, the cache's bookkeeping and the step that asks whether to go on are not run.
`cached.json` lists every position whose transaction hash the cache holds, as both sides find cache
hits by hash. Each run prints one JSON line (`closureBenchReference`).

`Main.hs` builds with `-fno-full-laziness`, so that every run computes its check: without it, GHC
shares the first run's result with the later ones.

The image starts from the W49 Leios oracle image (`scarab-leios-testnet-w49:local`, [the oracle](../README.md))
for its GHC and its cabal store. `cabal.project` carries the W49 oracle's pins (`../cabal.project.w49`).
The harness is threaded and takes runtime options: `+RTS -T -I0 -A16m -qg1 -qb1 -N2 -RTS` are those
the cardano-node executable is built with (`cardano-node.cabal`, cardano-node 2d43d1c5). Build and run
from the checkout:

```sh
docker build -f scripts/oracle/leios-testnet/bench/Dockerfile -t scarab-leios-closure-bench-w49:local .
docker run --rm -v <bench data>:/bench:ro scarab-leios-closure-bench-w49:local \
  /bench/config/shelley-genesis.json /bench/<export dir> 4
```

The run data, the snapshot and the transactions, are not published.
