<!-- SPDX-License-Identifier: Apache-2.0 -->
# Ledger: Alonzo and Babbage

Part of the [compatibility matrix](../compatibility.md); the register entry is `ledger-alonzo-babbage` in [compatibility.json](../data/compatibility.json). The sections below record the implementation, evidence and remaining limits.

## Status as recorded

implemented incl. collateral, inline datums, reference inputs and scripts; Babbage checks the collateral count without redeemers and Alonzo does not check it, as the reference (`Babbage/Rules/Utxo.hs:412`; `Alonzo/Rules/Utxo.hs:570-572` has no such test, cardano-ledger f649f975; #412), and bootstrap output attributes/network are checked under either validity flag (#178); UTXO records every failing predicate in the era's order (#412); the payment key (or Byron root) of every collateral input is a needed key witness whether or not the transaction has redeemers, in every era from Alonzo (`getShelleyWitsVKeyNeededNoGov` over `spendableInputsTxBodyF`, cardano-ledger f649f975 `Shelley/UTxO.hs`, `Alonzo/TxBody.hs`, `Babbage/TxBody.hs`, `Conway/TxBody.hs`; #331); BBODY checks the body, LEDGERS and then the execution units of the whole block, as `alonzoBbodyTransition` does (`Alonzo/Rules/Bbody.hs:149-167,186-214`, #412); the script integrity hash has a language view for every Plutus language the transaction needs, with `null` for the cost model of a language the parameters have none for (`41 f6` for PlutusV1, `f6` for V2 and V3; `getLanguageView`, `eras/alonzo/impl/src/Cardano/Ledger/Alonzo/PParams.hs:566-584`, cardano-ledger f649f975; #344), so such a transaction passes UTXOW and fails collection with `NoCostModel`. The index of a redeemer's purpose is the item's position narrowed to a `Word32`, as the reference's `zipAsIxItem` narrows it (`fromIntegral`, `Alonzo/UTxO.hs:364-368`, cardano-ledger f649f975; the era types' `AlonzoUTxO.zipAsIxItem` with `Unsigned.wrapping`): the wrap is never reached, since a transaction is at most `maxTxSize` bytes, a `Word32`, and each of its items takes a byte or more, so no transaction has 2^32 items; it has no effect on consensus, persisted state, wire data or configuration.

## Evidence

`CollateralWitnessSuite` (protocols 5 to 11: a collateral key missing from the signers is `MissingVKeyWitnesses` with no redeemers; signed, and no-collateral, controls), `PreConwayUtxoPredicatesSuite` (both validity flags, 64/65-byte attribute payloads, output networks, reference output-predicate order, collateral returns and decoded-set collateral accounting), `ShelleyLedgerSuite` (signed LEDGER refusal and accepted boundary controls), `ShelleyInstantStakeReferenceSuite` (32 results of the released `addShelleyInstantStake`/`deleteShelleyInstantStake` for the credential and pointer maps under the Shelley and Babbage `TxOut`: Word64 wrap, missing-entry insertion, zero removal, add-before-delete, `TxIn` order; [scope and pins](../../fixtures/reference/instant-stake/README.md), #299); 32 original bodies measured against 128 unchanged released Haskell predicate calls (including direct Conway collateral API checks) ([scope and pins](../../fixtures/reference/pre-conway-utxo/README.md)); unit/property; devnet e2e (8 + 8 comparisons, matched); Preview Alonzo/Babbage sync (whole chain, no rule failure); `ScriptIntegritySuite` (null language views and their hashes, computed outside Scarab from the reference's encoding) and `ConwayRulesSuite` (a body hashed without the language is `PPViewHashesDontMatch`, one hashed with the null view is `CollectErrors` `NoCostModel`; #344); empty-redeemers script data hash on real Preview blocks (`PreviewEmptyRedeemersSuite`: Babbage `0x80`, redeemers key absent and explicit `0x80`; Conway protocols 9 to 12 `0xa0`; B6)

`ValueNotConservedUTxO` counts minted tokens as consumed and burned ones as produced, as the reference does (`getConsumedMaryValue` and `burnedMultiAssets`, cardano-ledger f649f975 `Mary/UTxO.hs:72-97`; #828, `ValueConservationSuite`). The verdict was already the reference's; the failure's payload now is too.

Under the `12.0` build, refused at start until its other stages land, Alonzo's UTXO counts the collateral inputs as
Babbage's does (`Alonzo/Rules/Utxo.hs:575`, cardano-ledger 89d02d31; #1979), with or without redeemers and under
either validity flag (`PreConwayUtxoPredicatesSuite`). `11.1` and `11.2` do not, as their references.

Each era's UTXO runs its own checks whatever the protocol version (cardano-ledger f649f975; #867, `EraNotVersionUtxoSuite`, through each era's LEDGER): Alonzo at version 4 takes its minimum from `coinsPerUTxOWord` (`Alonzo/TxOut.hs:370-372`) and limits values by `maxValSize`, the last output first (`Alonzo/Rules/Utxo.hs:400-424`); Babbage at version 6 takes its minimum from `coinsPerUTxOByte` with `BabbageOutputTooSmallUTxO` (`Babbage/TxOut.hs:230`, `Babbage/Rules/Utxo.hs:302-321`) and takes the collateral return off the collateral (`Babbage/Rules/Utxo.hs:170-192`).

UTXOW also follows the era whatever the protocol version (#880, `EraNotVersionUtxowSuite`, through each era's LEDGER): Alonzo at version 4 permits datums and reads its tag-259 auxiliary data; Alonzo at version 7 checks every supplied native script before the missing-script check (`Alonzo/Rules/Utxow.hs:324-372` at cardano-ledger f649f975). Babbage at version 6 includes reference inputs and the collateral return among supplemental datum hashes (`Babbage/UTxO.hs:74-84`) and checks malformed reference scripts (`Babbage/Rules/Utxow.hs:379`). Absent redeemers use the era's `eraProtVerLow`, so Babbage at version 9 still hashes `0x80` (`Alonzo/TxWits.hs:157-162,203-211,227-230`, `MemoBytes/Internal.hs:294-295`). `ScriptIntegritySuite` checks the unchanged preimage bytes in every era at its usual versions; `PreviewEmptyRedeemersSuite` preserves the real Babbage and Conway transaction hashes even when only their protocol version is changed. The script decoder still receives the protocol version; the mismatch failure changes at version 11 as the reference does (`Alonzo/Rules/Utxow.hs:282-286`).

The scripts a transaction needs come from one list, the era's `getScriptsNeeded` (cardano-ledger
f649f975): UTXOW's needed scripts, the redeemers it asks for and those it reports missing, and
UTXOS's collection (`EraUTxO.scriptsNeededStAnnTx`). In Alonzo and Babbage a certificate that occurs again
in a transaction takes the redeemer index of its first occurrence (`getAlonzoScriptsNeeded`,
`Alonzo/UTxO.hs:318-361`; `Babbage/UTxO.hs:52`); from Conway each certificate has its own position
(`getConwayScriptsNeeded`, `Conway/UTxO.hs:62-80`). So before Conway a transaction with two identical
script-locked certificates is accepted with one redeemer at the first index, and refused with
`ExtraRedeemers` when it carries one redeemer per position (`hasExactSetOfRedeemers`,
`Alonzo/Rules/Utxow.hs:239-262`). UTXOW used to give each certificate its own position in every era,
and gave both such transactions the opposite verdict before Conway; UTXOS already took the era's
indices. `MissingRedeemers` lists the purposes in the order of that list: spending, withdrawing,
certifying, minting, then voting and proposing (`extSymmetricDifference`, `Alonzo/Rules/Utxow.hs:378-383`;
`Conway/UTxO.hs:67-73`). It used to list minting before certifying and withdrawing, which changed the
LocalTxSubmission refusal bytes but not the verdict. `CertificateRedeemerIndexSuite` runs both
transactions and the order through the rules the node's pool applies (each era's LEDGER, Conway's
MEMPOOL); `MissingRedeemersRefusalSuite` has the refusal's CBOR, derived by hand from the
reference's encoders. The reference node 11.1.3 answered both on the devnet, in Alonzo at
protocol 5 and Babbage at 7: two identical script-locked delegations with a redeemer at index 0
accepted, with redeemers at 0 and 1 refused with `ExtraRedeemers` (certificate index 1), with none
refused listing the first occurrence twice; delegations to two pools with a redeemer at 0 refused
with the second's missing redeemer; and the refusal of a transaction that needs the script for
spending, withdrawing, certifying and minting with no redeemer
(`fixtures/devnet/redeemer-index.jsonl`, recorded by the `e2e` load). `RedeemerIndexReferenceSuite`
puts each of those transactions to the node's pool rules and requires the same verdict, and of a
refusal the same bytes. The collection's request order is compared with the reference in
`ContextCollectionSuite` and `RecordedScriptContextsSuite`.

UTXOS and the block's execution units run in every era from Alonzo whatever the protocol version (cardano-ledger f649f975): Alonzo at version 4 evaluates the scripts against the `is_valid` flag and takes the collateral of a transaction that fails phase 2 (`Alonzo/Rules/Utxos.hs:159-238`, `Alonzo/Rules/Utxo.hs:775-784`, `Babbage/Rules/Utxo.hs:474-485`; #881, `EraNotVersionUtxosSuite`, through Alonzo's LEDGER), and limits the execution units of the block (`validateExUnits`, `Alonzo/Rules/Bbody.hs:149-167,212`; #882, `PreConwayBbodySuite`), which Shelley's BBODY does not, at any version.

The slot of no return (`getTheSlotOfNoReturn`, cardano-ledger f649f975 `Slot.hs:106-114`), which TICK's solidifying of the future parameters and the PPUP too-late check use, is computed exactly (`EpochGeometrySuite`). The reference's `Word64` doubling of the stability window wraps for a window of 2^63 slots or more, which Scarab does not reproduce (#825): an approved deviation ([owner decision](https://github.com/KD5UJC-XYZ/scarab/issues/474#issuecomment-6747536849)). The first slot of the next epoch, from which it is taken, is a `Word64` there and wraps past 2^64; Scarab's is exact (#1233). So is the end of an era in the era history a script's validity interval is translated with (`Horizon`), where the reference multiplies epochs by the epoch length in a `Word64` (`mkUpperBound`, ouroboros-consensus 82ecba32 `HardFork/History/Summary.hs:125-141`) and a fork epoch configured near 2^64 wraps; `GetEraStart` and `GetInterpreter` answer with the reference's wrapped bounds (`EraStartSuite`). Both are approved deviations ([owner decision](https://github.com/KD5UJC-XYZ/scarab/issues/1233#issuecomment-8073253124)).

The script-context translator takes the ledger era through UTXOS and `Phase2` (#883): Alonzo's
Byron-output omission, Babbage's refusal, its V1 reference-field restrictions and each era's validity
interval are selected by era (`Alonzo/Plutus/TxInfo.hs:130-149,252-263`, `Babbage/TxInfo.hs:119-154,319-370`,
cardano-ledger f649f975). `ScriptContextEraSuite` exercises each era's script collection and evaluation at mismatched versions;
`ScriptContextUsualVersionSuite` preserves complete CBOR bytes at each usual version.

Protocol-parameter updates and the decentralisation view follow the era, whatever its protocol
version (cardano-ledger f649f975; #884). PPUP and UPEC apply key 17 as Alonzo's
`coinsPerUTxOWord` (`Alonzo/PParams.hs:658-664`) or Babbage's `coinsPerUTxOByte`
(`Babbage/PParams.hs:405-412`); the conversion is only the Babbage translation, including the
future parameters (`Babbage/Translation.hs:84-91`, `Babbage/PParams.hs:316-345,389-391`).
`PreConwayRulesSuite` exercises a Babbage update at version 6, its adoption without a second
conversion, an Alonzo update at version 7, and the subsequent conversion at the era boundary.
The era's `ppDG` is `d` through Alonzo (`Alonzo/PParams.hs:338`) and zero from Babbage
(`Babbage/PParams.hs:198`): `PreConwayBbodySuite` checks the blocks counted in Alonzo at version 7
and Babbage at version 6, and `EraTransitionSuite` checks both production TPraos header paths at
Alonzo version 7. The parameter record and snapshot schema are unchanged.

Dated evidence (2026-11-10, #884): the original Alonzo-to-Babbage translation kept both raw
proposal maps unchanged, whereas the reference upgrades them (`Babbage/Translation.hs:155-168`).
The owner approved including this resolved difference in #884 and explicitly recording it
([approval record](https://github.com/KD5UJC-XYZ/scarab/issues/884#issuecomment-6774945758)).
`ProtocolParamProposalTranslationGapSuite` reproduces it through signed early/late PPUP votes,
the translation and `Hfc.tick`, both at an epoch-triggered Babbage version 6 and the ordinary
version-6-to-7 transition. It converts the stored key-17 values 40003 and 48003 into 5000 and
6000, removes the obsolete fields, preserves untouched fields' original bytes and leaves an
unread legacy key 17 unadoptable. This establishes a valid ordinary-version scenario, not an
observed occurrence on an actual public chain. No retained reference divergence is approved;
the pending proposals' replacement values are the era translation itself, with no schema change.

The Mary-to-Alonzo translation upgrades both proposal maps as the reference does (`upgradePParamsUpdate def`,
`Alonzo/Translation.hs:156-169`, cardano-ledger f649f975; #85): a pending Mary proposal loses its minimum UTxO
value (key 15) and keeps every other field's bytes, so two proposals that differ only in key 15 are one update in
Alonzo's vote. Until then the flat translation kept key 15 and counted them apart.
`ProtocolParamProposalTranslationGapSuite` votes such a pair through the translation and the first Alonzo epoch
boundary, and fails without the change; `ShelleyPParamsSuite` holds the drop to the era types' upgrade of a
generated Mary update. No public network held such a proposal at the boundary, so this is a constructed
scenario, not an observed one; the record's glue still reads key 15 from an Alonzo record an earlier build
stored.

The parameters themselves, current, previous and future, are upgraded with the Alonzo genesis
(`upgradePParams` with `UpgradeAlonzoPParams`, `Alonzo/Translation.hs:64-71`, `Alonzo/PParams.hs:599-633`,
cardano-ledger f649f975; #85): Alonzo's fields are the genesis's and its PlutusV1 model is the only cost model.
A normal replay from Byron or Shelley is unchanged: the step it replaces also took the cost per UTxO word from
the Alonzo genesis, and the node's flat record already held the genesis's other Alonzo fields
(`MaryAlonzoTranslationSuite`, for the mainnet, preprod and preview genesis files). A bare reference Mary record,
which holds no Alonzo field, now enters Alonzo with the genesis's, where the replaced step left them empty;
`MaryAlonzoRecordedSuite` upgrades the recorded Haskell Mary state's previous, current and predicted parameters
and compares them with the reference's recorded Alonzo state of the same chain. On a devnet that starts in Conway,
the passing Alonzo and Babbage states hold PlutusV1 alone, as the reference's do.

### The output index bound (#85)

The reference numbers a body's outputs with the 16-bit `TxIx`, so its `txouts` creates at most 65,536 entries and a
collateral return's index is clamped to 65,535 (`State/UTxO.hs:146-158` and `Babbage/Collateral.hs:43-61`, the
same at cardano-ledger f649f975, 29a7d656 and 9df9f98c). Scarab's UTxO rules, instant stake, the reference scripts a
block counts, Allegra's and Mary's three bounded output checks and the Plutus contexts from Babbage on follow it.
Alonzo's Plutus V1 context still holds every output, as the reference's does. `TxOutsBoundSuite` pins the index
sequence, the clamp, Babbage's and Conway's creation and stake, and Mary's checks against Shelley's;
`EraPlutusContextSuite` pins the bounded Conway contexts, on the era types and on the node's path. No transaction
within the current size limits reaches the bound, so no recorded chain evidence exercises it.

## Explicitly unchecked or unconfirmed

block execution-unit limits are validated (protocol >= 5) but only by unit tests (`ShelleyBbodySuite`) and the sync; no Alonzo-era transaction with datums and no redeemers exists on Preview, so that case of the integrity hash (`0x80` redeemers) has no chain evidence of its own (the Babbage case is the same code)

The node applies Alonzo and Babbage blocks with their era rules (`AlonzoBlockRun`, `BabbageBlockRun`, #85), as the reference applies them (`applyBlockEither` with `ValidateAll`, cardano-ledger f649f975 `Shelley/API/Validation.hs`): Alonzo's BBODY, which Babbage's is, on the era types, a refused block's failures every one the rules record (#412). Their state and phase-2 counters equal the flat rules' on every Alonzo and Babbage block of the era-walking captures and Preview's first 20 blocks (`AlonzoBbodySuite`, `BabbageBbodySuite`) and, in an offline replay at the switch whose raw data is not published, on Preview's first 100,000 blocks from genesis; and `AlonzoSwitchSuite` fails if either era goes back to the flat rules. The governance record's stored proposals are read through the era's glue as the flat rule applies them (`LegacyProposalRecordSuite`).
