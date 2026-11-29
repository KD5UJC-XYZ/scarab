<!-- SPDX-License-Identifier: Apache-2.0 -->
# Ledger: genesis fields (#497)

Part of the [compatibility matrix](../compatibility.md); the register entry is `ledger-genesis-fields` in [compatibility.json](../data/compatibility.json).

## Status as recorded

implemented. At start-up the node checks the Shelley, Alonzo and Conway genesis files field by field against the reference's parsers (`GenesisSchema`), before any reader of its own runs:
- `FromJSON ShelleyGenesis` and `LegacyJSONPParams`, cardano-ledger `f649f975` `Shelley/Genesis.hs:403-437,494-513`;
- `FromJSON AlonzoGenesis`, `Alonzo/Genesis.hs:222-242`, with `ExUnits` and `Prices`, `Plutus/ExUnits.hs:118-128,176-181`;
- `FromJSON ConwayGenesis` and `UpgradeConwayPParams`, `Conway/Genesis.hs:156-165`, `Conway/PParams.hs:1082-1095`.

A required field is required, of the type it is read with: the `Word16`, `Word32` and `Word64` bounds, the bounded ratios as decimals or objects, the nonce tag, the network, hashes, credentials and addresses. A refusal is a typed `ConfigProblem.GenesisField` naming the file and the field's path. The readers that run after the check read the same instances and keep no defaults: `ProtocolParams.fromGenesis`, `GenesisState.globals` and `GenesisState.genDelegs`. `minPoolCost` and `minUTxOValue` are optional, as in the reference.

## Evidence

`GenesisSchemaSuite`: 301 retained reference cases ([cases and pins](../../fixtures/reference/genesis-fields/README.md)):
- 61 whole genesis files of the repository;
- every field of the preview files removed or given another JSON type;
- the values the types decide, among them the Shelley fees, deposits and minimums, read as `CompactForm Coin` (`Word64`), and the Conway deposits, an unbounded `Coin` until the upgrade into Conway compacts them (#573);
- the optional fields and the map entries.

Scarab accepts exactly what the reference accepts. A removed field, or one of another type, is refused at its own path. Every accepted file then passes every reader the node runs after the check. For a Shelley file, the parameters and the update quorum read are the reference's. The update quorum is kept a `Word64` whole, as the reference's `Globals` keeps it (#1540).

### Bounded integer exponents

The shared `Scientific.toBoundedInteger` also reads node configuration fields. Its overflow guard
uses the stored exponent as well as the normalized one: moving trailing coefficient zeros into
a 64-bit exponent can wrap it. The reference's `dangerouslyBig` guard reads the stored exponent
([scientific 0.3.8.1, `Data/Scientific.hs:771-802`](https://github.com/basvandijk/scientific/blob/v0.3.8.1/src/Data/Scientific.hs#L771)).

On 2026-11-04, the executed Leios oracle image's aeson 2.3.1.0 / scientific 0.3.8.1 reader refused
`10e9223372036854775807`, `100e9223372036854775806` and `1000e9223372036854775805` as both `Word64`
and signed `Int`. Scarab previously read them as `1`. `JsonValueSuite` preserves the failing
regression for signed and unsigned bounds, and `LeiosSettingsSuite` exercises the real node reader.
Zero remains accepted, while the same nonzero positive inputs read as `Double` remain infinity.
The parser's existing machine-Int exponent wrapping is preserved: `1e18446744073709551616` reads
as `1` in both implementations.

Reproduce a refusal inside the [pinned Leios oracle](../../scripts/oracle/leios-testnet/README.md):

```sh
cabal exec --offline -- ghc -package aeson -e '(Data.Aeson.eitherDecode (Data.ByteString.Lazy.Char8.pack "10e9223372036854775807") :: Either String Data.Word.Word64)'
```

These are numeric-reader comparisons, not a whole-node configuration conformance claim.

### Exponents below -1024, by build (#1544)

The builds link different aeson versions (`docs/data/reference-pins.json`): 11.1.3 links aeson
2.2.5.0, whose `withBoundedScientific_` refuses only an exponent above 1024; 11.2.1 and the Leios
build link aeson 2.2.5.1, which also refuses one below -1024
([`src/Data/Aeson/Types/FromJSON.hs:796-808`, aeson v2.2.5.1](https://github.com/haskell/aeson/blob/v2.2.5.1/src/Data/Aeson/Types/FromJSON.hs#L796)).
The bound is on the exponent as written, so `1.0e-1024` has exponent -1025. It reaches every reader
of `parseIntegral` (`Integer`, `Natural` and the `Coin` s read through them, the components of a
ratio's object form) and `FromJSON Fixed` (the Shelley `slotLength`); `parseBoundedIntegral` (the
words, `Int64`) and `FromJSON Scientific` (the decimal form of a bounded ratio) take neither bound in
either version.

Scarab's readers take the bound of the configured `--reference-build` (`ExponentBounds`): the genesis
check, the genesis and Dijkstra genesis readers (the slot length's first reader among them), the
initial funds, legacy and embedded, the genesis pools, the configuration's snapshot
durations and `DiffTime` s, and the `GetGenesisConfig` and `DebugLedgerConfig` answers. `ExponentBoundsSuite`,
`GenesisExponentBoundsSuite`, `GenesisStartSuite`, `LedgerConfigInputsSuite`, `LeiosSettingsSuite` and `ConfigSuite` check each family at
-1024 (read under every build) and -1025 (read under 11.1, refused under 11.2 and Leios), the
retained pool case `coin-exponent-below-minus-1024` among them.

On 2026-11-29 the released binaries were started on the Conway devnet's genesis files
(`fixtures/devnet/lsq/genesis`) with `govActionDeposit` respelled with 1024 or 1025 trailing zeros
and that exponent. 11.1.3 (`cardano-reference-11.1.3:local`) started with both; 11.2.1
(`cardano-reference-11.2.1:local`) and the Leios release rc-2026w47 started with -1024 and refused
-1025 with `Error in $.govActionDeposit: parsing Integer failed, found a number with exponent -1025,
but it must not be less than -1024`, the text `NumberError.ExponentBelowBound` renders. That run is
a manual whole-node check, not a retained fixture: the library oracle that recorded
`genesis-pool-fields` builds against an image whose package set has aeson 2.2.5.0, and no image in
the repository has 2.2.5.1. Raw run output is not published.

### The configuration's genesis options, the DRep injection and the peer snapshot (#1547)

The readers of these numbers are the `FromJson` mirrors of the reference's types too, with the
configured build:

- `LowLevelGenesisOptions` (`FromJSON GenesisConfigFlags`, cardano-node 11.1.3
  `cardano-node/src/Cardano/Node/Orphans.hs:48-58`): `BucketCapacity` and `BucketRate` as `Integer`,
  `CSJJumpSize` as `SlotNo` (`Word64`), `BlockFetchGracePeriod` and `GDDRateLimit` as `DiffTime`.
- The Conway genesis DReps, legacy and embedded (`FromJSON DRepState`, `DRep.hs:213-221`,
  cardano-ledger f649f975): `expiry` (`EpochNo`) and `deposit` (`CompactForm Coin`) as `Word64`.
- The peer snapshot's `accumulatedStake` and `relativeStake` (`PoolStake` and `AccPoolStake`,
  `Rational` newtypes, `Type.hs:490-501` at ouroboros-network c45735a5): aeson's `FromJSON (Ratio
  Integer)` ([`src/Data/Aeson/Types/FromJSON.hs:1708-1724`, aeson v2.2.5.0](https://github.com/haskell/aeson/blob/v2.2.5.0/src/Data/Aeson/Types/FromJSON.hs#L1708)),
  whose number form is bounded at -1024 and 1024 under every build and whose object form's
  components are `Integer` s.

`MaxKnownMajorProtocolVersion` is read by no parser of the three builds, so the node no longer reads
it. Before, these readers used Circe's decoders: the genesis options and the DReps read a numeric
string, the genesis options and the stakes an exponent above 1024, and the stakes and `DiffTime` s
an exponent below -1024 under every build; a stake's object form, an exponent that wraps at 2^64
(`1e18446744073709551616` is 1) and some values of `MaxKnownMajorProtocolVersion` were refused. `ConfigSuite`, `GenesisStartSuite`,
`PeerSnapshotSuite` and `ExponentBoundsSuite` check each at -1024 and -1025 by build, at the wrap and
at a numeric string. A negative stake, which the reference reads, stays refused, as before: the stake
maps take a share as not negative. That difference is tracked in
[a comment on #1233](https://github.com/KD5UJC-XYZ/scarab/issues/1233#issuecomment-7250989574).

## Explicitly unchecked or unconfirmed

- The entries of `staking`, `delegs`, `initialDReps` and the `extraConfig` injections are checked to their shape only. Their contents are read by `GenesisInjections` and not compared with the reference's entry parsers ([#563](https://github.com/KD5UJC-XYZ/scarab/issues/563)).
- The cost models are [ledger-genesis-cost-models](ledger-genesis-cost-models.md).
