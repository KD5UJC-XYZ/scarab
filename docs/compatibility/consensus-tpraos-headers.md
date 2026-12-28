<!-- SPDX-License-Identifier: Apache-2.0 -->
# Consensus: TPraos headers (Shelley to Alonzo)

Part of the [compatibility matrix](../compatibility.md); the register entry is `consensus-tpraos-headers` in [compatibility.json](../data/compatibility.json). The three sections below are the cells of the former matrix row, unchanged.

## Status as recorded

implemented: overlay schedule, two VRF certificates, 512-bit leader value; typed protocol/state, vocabulary, VRF-verdict and threshold failures (M11-E/#82)

## Evidence

unit/property; devnet e2e (`leaderUnchecked` 0 in every era); Preview Alonzo/Babbage sync (every non-overlay header threshold-checked); the 512-bit cases of the leader-threshold reference corpus (#770)

## Explicitly unchecked or unconfirmed

overlay-slot headers have no threshold check (by definition); TPraos forging is recorded on the [block forging](block-forging.md) page (#1729)

The [shared KES arithmetic boundary checks](consensus-praos-headers.md#kes-arithmetic-boundaries) preserve the reference’s rejection of overflowing windows.

The [OCERT KES relative-period handling](consensus-praos-headers.md#kes-relative-periods) preserves the deployed reference verifier's path without Int narrowing.

## VRF verification

Both certificates are verified by the verifier of the Praos headers, with the evidence given
[there](consensus-praos-headers.md#vrf-verification) (#1402).
