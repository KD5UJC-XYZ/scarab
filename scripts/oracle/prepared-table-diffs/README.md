# Prepared transaction table writes across an era change

The two signed transactions in [transactions.hex](transactions.hex) are the test-key transactions
constructed by `PreparedTablesSuite`. The parent mints with Plutus V1, names a normal input and
a distinct collateral input, and pays an output. The second transaction spends the parent's
original normal input. The suite checks both complete transaction byte strings before comparing
with the [native result](result.json). The inputs and harness are Apache-2.0.

[Main.hs](Main.hs) decodes the parent in Alonzo and Babbage with the W49 ledger at
`7e72138b4b4979d6b3159ea5c3adcd2c290f9e7f`. The comparison supplies the phase-two outcomes:
invalid at admission, valid when rematched. Haskell runs each era's UTXO state update with
`reapplySTS`; Scala supplies two deterministic evaluators to its ordinary admission and
preparation paths. The Haskell program computes row membership changes with the real consensus
`Diff.diff` and checks the second transaction's needed inputs with `Diff.applyDiffForKeys`.
Admission deletes the collateral. Rematching deletes the normal input and adds the parent's output.

Haskell's [hard-fork reapplication](https://github.com/IntersectMBO/ouroboros-consensus/blob/d6856cd1ef9bf303cd73798f5aff6032f555c5d6/ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/HardFork/Combinator/Mempool.hs#L198-L222)
preserves the admission diff, and its [preparation worker](https://github.com/IntersectMBO/ouroboros-consensus/blob/d6856cd1ef9bf303cd73798f5aff6032f555c5d6/ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/Mempool/PreparedTxs.hs#L105-L121)
carries survivors' diffs between chunks. Those two calls are source-checked. The native executable
covers the ledger table updates and resulting input availability. The Scala test also exercises
the preparation worker and advances the backing store between its chunks. The control measures
neither a naturally occurring change in script outcome nor its frequency.

With a [Leios-testnet ledger oracle image](../leios-testnet/README.md) built at the W49 ledger pin
and a local ouroboros-consensus clone containing the W49 commit, replay from the repository root:

```sh
python3 scripts/oracle/prepared-table-diffs/run.py "$CONSENSUS_CLONE" --image "$W49_LEDGER_IMAGE"
```

The driver reads the pinned Diff module directly from Git, selects the image's installed ledger
libraries by Cabal unit ID, runs the comparison offline in a temporary container, and checks the
result.
