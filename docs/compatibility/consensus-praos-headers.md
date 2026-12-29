<!-- SPDX-License-Identifier: Apache-2.0 -->
# Consensus: Praos headers (Babbage, Conway)

Part of the [compatibility matrix](../compatibility.md); the register entry is `consensus-praos-headers` in [compatibility.json](../data/compatibility.json). The three sections below are the cells of the former matrix row, unchanged.

## Status as recorded

implemented: VRF, KES, opcert counters, nonce evolution, leader threshold; typed Praos and threshold causes retained through header/block validation and forging (M11-E/#82); checked before the block is fetched against a ledger view forecast within the stability window (G6)

## Evidence

unit/property; golden Praos/VRF/KES/opcert vectors; devnet nonce comparison (all five Praos nonces); Preview sync (every header threshold-checked); leader-threshold reference corpus `fixtures/reference/leader-threshold` (490 cases; `ln(1 - f)` from the reference's own `splitLn` for any active-slot coefficient in (0, 1], verdicts on both sides of the threshold for 256- and 512-bit leader values; #770)

## Explicitly unchecked or unconfirmed

header protocol-version rule on mainnet (`HeaderProtVerTooHigh`), checked with the block in Conway's BBODY and no longer with the header (#935), exercised on forged headers and on captured blocks judged as on mainnet (no recorded refusal of the reference); a header's forecast crossing one era where two start together, and a potential parameter update counted only from the entered epoch's slot of no return (#2024), follow the source and are exercised on altered configurations and states, with no recorded reference verdict; Byron to Shelley derived from the Byron update state (B13, C1); the corpus's verdicts come from a copy of `checkLeaderNatValue`'s body in the oracle harness, because `cardano-protocol` is not in the reference image (the `splitLn`, `taylorExpCmp` and `mkActiveSlotCoeff` it calls are the installed library's); `MaxReached` of `taylorExpCmp` is not exercised (with stake at most 1 the comparison decides first)

## KES arithmetic boundaries

The shared TPraos/Praos `OCertRules` checks the KES window with exact arithmetic. An end at or above
2^64 is refused: the reference's Word64 addition wraps below the start, making its two window
inequalities unsatisfiable (cardano-ledger `f649f975`, `TPraos/Rules/OCert.hs:84-90`). This preserves
the rejection rather than accepting an exact window that the reference rejects. `ProviderDefectSuite` checks the largest representable end and the first
overflowing end. Ordinary windows and the cold-key-before-KES check order are unchanged.


## KES relative periods

The OCERT window uses the original full-width relative period before invoking KES. At verification,
`OCertRules` selects the same Sum6KES path as the deployed reference without narrowing that period
modulo 2^32. For any nonnegative period at least 63, the six choices at 32, 16, 8, 4, 2 and 1 all go
right, as they do for 63. The deployed SingleKES leaf ignores the remaining period. Thus selecting
63 preserves the hash calls, selected key and signature verification; it is not a new lifetime cap.
The window and cold-certificate checks retain their order, and signing/key-evolution limits remain
unchanged.

Source: cardano-base `060819b59c184b951a54e3c563304983c53a3eac`,
`Cardano/Crypto/KES/Sum.hs:190-197` and `Single.hs:104-106`; the same source blobs are in the Leios
pin `c1e1ed8d7ae39c111c73fc5f59ac37ce5933b83c`. The source's leaf assertion is omitted in the deployed
11.1.3 binary and the captured Leios library. Exact binary/image identities and the dated inspection
command are in the [capture provenance](../../fixtures/sum6/period-boundaries-provenance.json).
An assertion-enabled build is not covered by this equivalence.

[Native boundary cases](../../fixtures/sum6/README.md#native-relative-period-boundary-capture-2026-11-09)
cover both rejection of earlier-leaf signatures at large periods and final-leaf acceptance.
`ProviderDefectSuite` compares the original predicate verdicts; it does not establish a complete
header, modified-genesis startup or network verdict. With a configured lifetime at most 64,
relative periods above 63 cannot reach KES after window validation.

## VRF verification

`StrictDraft03` gives the verdict of the reference's `crypto_vrf_ietfdraft03_verify`, and its output, on the 4,653
fixed-size rows of the [corpus](../../fixtures/vrf/README.md) (#1402). Among them are 133 accepted and 157 refused
proofs whose public key, Gamma or both have a component of small order, or are of small order: the case where a
verifier that subtracts [c]Y differs from the reference, which adds [-c mod L]Y. The same rows were run through the
verifier inside the released executable of each supported build, with no difference:

| `--reference-build` | Executable run | Source pin in the node's flake |
|---|---|---|
| `11.1` | cardano-node 11.1.3 | IntersectMBO/libsodium `dbb48cce` |
| `11.2` | cardano-node 11.2.4 | IntersectMBO/libsodium `dbb48cce` |
| `leios` | cardano-node of rc-2026w51 (`644be620`) | IntersectMBO/libsodium `dbb48cce`; that the image was built through that flake is not established |

None links the VRF code bundled in cardano-crypto-praos ([how that was read](../running/fuzzing.md#differential-targets-against-the-references-libsodium-1418)).

Not established: agreement on inputs outside the corpus and the differential fuzz runs; and the Haskell code around
the C function was read, not run (`Cardano.Crypto.VRF.Praos.verify`, cardano-base `060819b5`). An alpha above 1 MiB is
a kept difference that no header reaches ([decisions](../decisions.md#reference-fidelity), #1418).