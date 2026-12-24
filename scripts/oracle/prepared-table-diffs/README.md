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

### Payment on a Babbage-to-Alonzo rollback

The second signed transaction also runs through each era's native mempool decoder and
`applyTxWithFullValidation`, with static checks and signature verification enabled. Both eras
accept the 10 ada input, 9 ada payment and 1 ada fee. Their resulting UTxOs contain the same
new output key and the same encoded output: `paymentOutputs` records the Alonzo encoding,
and `paymentRowBytesEqual` that the Babbage row is identical.
`PreparedPaymentRematchSuite` compares Scarab's Babbage admission row and its Alonzo
reapplication output with those bytes. It also checks that Scarab carries the Babbage row
into Babbage but not back into Alonzo. Scarab gives up a snapshot with such a row and makes
the ordinary selection instead, an approved Deviation recorded in the
[decisions register](../../../docs/decisions/reference-fidelity.md).

W49's transaction rematcher tries the earlier era's decoder when the ledger tip retracts.
Rows follow a separate rule: W49 tags an inserted output by its admission era, and its
table projection can translate a row into its own or a later era. On a reverse-era insertion
that function has no defined result. This is a source observation about the projected value.
The experiment exercised full admission in the two individual eras; it did not run a live
forging worker or establish its outcome. [Transaction rematching](https://github.com/IntersectMBO/ouroboros-consensus/blob/d6856cd1ef9bf303cd73798f5aff6032f555c5d6/ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/HardFork/Combinator/InjectTxs.hs#L160-L192)
· [table projection](https://github.com/IntersectMBO/ouroboros-consensus/blob/d6856cd1ef9bf303cd73798f5aff6032f555c5d6/ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/HardFork/Combinator/Ledger.hs#L1141-L1158)
· [Cardano output translation](https://github.com/IntersectMBO/ouroboros-consensus/blob/d6856cd1ef9bf303cd73798f5aff6032f555c5d6/ouroboros-consensus-cardano/src/ouroboros-consensus-cardano/Ouroboros/Consensus/Cardano/Ledger.hs#L139-L162)
· [direction of translation](https://github.com/input-output-hk/sop-extras/blob/4be1be58eea493146e31a6da6c29286904fd2ca0/sop-extras/src/Data/SOP/Tails.hs#L130-L140)

[Direction.hs](Direction.hs) runs the total `extendWithTails` helper from the pinned
`sop-extras` source against the recorded payment output. The identity and forward paths
return the supplied bytes, and the reverse path returns `Nothing`. The forward step is
supplied, not W49's own `txOutTranslations`, so the run shows the direction of translation
only, nothing about W49's forward result. For this payment the two ledgers independently
encode the output identically, which is the only cross-era agreement observed.
The [direction result](direction.json) and the full-ledger payment result are checked together
by `PreparedAdmissionOriginSuite`. To repeat with the linked `sop-extras` revision and
`sop-core` 0.5.0.2 in the Cabal environment, run from the repository root:

```sh
tmp=$(mktemp -d)
cabal exec -- ghc -package sop-extras -package sop-core -package aeson -outputdir "$tmp" \
  scripts/oracle/prepared-table-diffs/Direction.hs -o "$tmp/direction"
"$tmp/direction" "$(python3 -c 'import json; print(json.load(open("scripts/oracle/prepared-table-diffs/result.json"))["paymentOutputs"][0])')"
```

The older-era decoder excludes Babbage collateral returns (transaction-body key 16) and inline
datums (the Babbage map-form output). Such transactions cannot reach Alonzo's successful
rematch. The two ledgers encode the ordinary payment's own row identically; cross-era
agreement for other surviving inputs and phase-two results remains unverified.
[Alonzo body fields](https://github.com/IntersectMBO/cardano-ledger/blob/7e72138b4b4979d6b3159ea5c3adcd2c290f9e7f/eras/alonzo/impl/src/Cardano/Ledger/Alonzo/TxBody.hs#L463-L492)
· [Alonzo output decoder](https://github.com/IntersectMBO/cardano-ledger/blob/7e72138b4b4979d6b3159ea5c3adcd2c290f9e7f/eras/alonzo/impl/src/Cardano/Ledger/Alonzo/TxOut.hs#L390-L412)

With a [Leios-testnet ledger oracle image](../leios-testnet/README.md) built at the W49 ledger pin
and a local ouroboros-consensus clone containing the W49 commit, replay from the repository root:

```sh
python3 scripts/oracle/prepared-table-diffs/run.py "$CONSENSUS_CLONE" --image "$W49_LEDGER_IMAGE"
```

The recorded run used GHC 9.10.3 in W49 ledger image
`sha256:f39867263033e1c51f62facbce3ed5b850baa472a83b9977676a3cd27f6e7019`.
Its Cabal plan selects cardano-ledger-alonzo 1.19.0.0, cardano-ledger-babbage 1.16.0.0,
cardano-ledger-core 1.24.0.0 and small-steps 1.2.0.0 at the ledger revision above.

The driver reads the pinned Diff module directly from Git, selects the image's installed ledger
libraries by Cabal unit ID, runs the comparison offline in a temporary container, and checks the
result.
