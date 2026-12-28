<!-- SPDX-License-Identifier: Apache-2.0 -->
# Ledger: Shelley to Mary

Part of the [compatibility matrix](../compatibility.md); the register entry is `ledger-shelley-to-mary` in [compatibility.json](../data/compatibility.json). The three sections below are the cells of the former matrix row, unchanged.

## Status as recorded

implemented: UTXOW/UTXO/DELEGS/PPUP, MIR, rewards, epoch boundary; pre-Allegra reward choice, reward prefilter, MIR rules by protocol version, Mary scaled minimum, 4000-byte value limit cross-checked against the ledger source (B7, B8, B12)

## Evidence

unit/property (`RewardsSuite`, `PreConwayRulesSuite`); devnet e2e with three Shelley epochs and boundary load, per-era comparison (Shelley 12, Allegra 4, Mary 4, all matched), including pre-Allegra rewards (two accounts with several rewards, 910,408,206 lovelace ignored), MIR early/mid/late, refused outputs and MIR variants; era fixtures

`ValueNotConservedUTxO` counts minted tokens as consumed and burned ones as produced, as the reference does (`getConsumedMaryValue` and `burnedMultiAssets`, cardano-ledger f649f975 `Mary/UTxO.hs:72-97`; #828, `ValueConservationSuite`). The verdict was already the reference's; the failure's payload now is too.

Each era's UTXO runs its own checks whatever the protocol version, as the reference's rule of each era does (cardano-ledger f649f975; #867, `EraNotVersionUtxoSuite`, through each era's LEDGER): Shelley's inclusive time to live at version 3, Allegra's validity interval with its exclusive upper bound at version 2 (`Shelley/Rules/Utxo.hs:414-423`, `Allegra/Rules/Utxo.hs:176,225-235`), Mary's 4000-byte value limit at version 2 and its order of the outputs at version 5 (`Allegra/Rules/Utxo.hs:211,237-254`), and Mary's minimum, which never finds an output with assets too small, at version 2 (`Mary/TxOut.hs:33`). A chain that starts an era by `Test<Era>HardForkAtEpoch` keeps the version of the era before it; the UTXOW, UTXOS, BBODY, script-context and parameter sites of the same kind follow the era too (#880 to #884).

The slot of no return (`getTheSlotOfNoReturn`, cardano-ledger f649f975 `Slot.hs:106-114`), which TICK's solidifying of the future parameters and the PPUP too-late check use, is computed exactly (`EpochGeometrySuite`). The reference's `Word64` doubling of the stability window wraps for a window of 2^63 slots or more, which Scarab does not reproduce (#825): an approved deviation ([owner decision](https://github.com/KD5UJC-XYZ/scarab/issues/474#issuecomment-6747536849)). The first slot of the next epoch, from which it is taken, is a `Word64` there and wraps past 2^64; Scarab's is exact (#1233). An approved deviation ([owner decision](https://github.com/KD5UJC-XYZ/scarab/issues/1233#issuecomment-8073253124)). The end of an era in the history is exact too, under the same decision, and the start of an era that a client asks for (`GetEraStart`) is the wrapped bound, as the reference answers ([Conway](ledger-conway.md)).

The era-specific parameter and overlay checks, including the resolved Alonzo-to-Babbage
proposal-translation difference (#884), are recorded with their source citations and regression
evidence in [Ledger: Alonzo and Babbage](ledger-alonzo-babbage.md#evidence).

Dated evidence (2026-11-13): the genesis quorum of a MIR certificate counts what the reference's
`keyHashWitnessesTxWits` holds, the hashes of the vkey witnesses and the address roots of the
bootstrap witnesses (cardano-ledger f649f975, `Shelley/Rules/Utxow.hs:295,449-471`, which Alonzo and
Babbage call at `Alonzo/Rules/Utxow.hs:321,359` and `Babbage/Rules/Utxow.hs:302-305`;
`Core.hs:538-544`); the vkey witnesses alone counted before. `ShelleyLedgerSuite` checks Shelley to
Babbage with a case built from that definition: a quorum reached through a bootstrap witness whose
root is a genesis delegate, and a short quorum that names that root.

The node applies Shelley, Allegra and Mary blocks with their era rules (`ShelleyBlockRun`, `AllegraBlockRun`,
`MaryBlockRun`, #85), as the reference applies them (`applyBlockEither` with `ValidateAll`, cardano-ledger
f649f975 `Shelley/API/Validation.hs`): Shelley's BBODY, which Allegra's and Mary's are, on the era types, a refused
block's failures every one the rules record (#829), each block read by its era's reader in the reference's order
(`ShelleyEraBlock`). Their state equals the flat rules' on every block of these eras in the era-walking captures, the
node's own state after each block among them (`ShelleyEraBbodySuite`, `AllegraEraBbodySuite`, `MaryEraBbodySuite`),
and `ShelleySwitchSuite` fails if any of the three eras goes back to the flat rules. Some refusals of these eras'
blocks still precede BBODY and name one cause, after any configured header checkpoint: a declared body size or hash that differs from the body's (not
accumulated with LEDGERS's failures), for a block whose header was not validated first (one the received log kept from
an earlier build's run with `--header-first off`, a flag #1577 removed) a TPraos header failure (the reference applies
the ledger first), and a block delivered by BlockFetch or read back from the received log, which the flat block decoder
reads first, so a block with two faults can be refused for that decoder's cause (#85). The mempool and local submission
of these eras apply a transaction with the era's LEDGER rule, as the reference's `ApplyTx` does (`LedgerMempoolRun`, #1668).

## Explicitly unchecked or unconfirmed

the mainnet replay from genesis compares the reference's ledger projections at the epoch boundaries of these eras (Shelley 28, Allegra 15, Mary 39: [evidence log](evidence-log-6.md), at `a2072cd1c` as the `11.1` build), not each block's verdict, and it replays only valid blocks, so a rule that accepts too much passes it; the `11.2` build's arms of these eras are not replayed; the Allegra/Mary minimum-output test is lenient for values with assets exactly as the 11.1.3 reference is (it differs from the specification text); small comparison counts per era
