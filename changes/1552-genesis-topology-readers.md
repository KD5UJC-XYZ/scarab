### Fixed (ledger and node, #1552)

- The readers of the genesis files after `GenesisSchema` accepted them, the topology and the
  checkpoints file read their numbers as the reference's `FromJSON` instances read their types,
  instead of Circe's decoders:
  - the Shelley parameters, `lovelacePerUTxOWord` and the Conway deposits and periods with the
    check's readers (`GenesisSchema.numberAt`), at the types of cardano-ledger f649f975, 29a7d656
    and 9df9f98c, refused at the field's path as the check refuses them;
  - the Shelley genesis's `epochLength` and `maxLovelaceSupply` as the `Word64`s they are, and held
    as `Word64`s (`EpochGeometry.epochLength`, `ShelleyGenesis.maxLovelaceSupply`);
  - the topology's `valency`, `hotValency` and `warmValency` as the 64-bit `Int`, with
    `valency <|> hotValency`; `useLedgerAfterSlot` as any number, a positive one floored into a
    `Word64` slot; a relay's `port` as an `Int` inside `parseMaybe`; a refusal is
    `ConfigProblem.TopologyNumber`;
  - a checkpoint's `blockNo` as a `BlockNo`, a `Word64`, refused as
    `CheckpointsFile.Problem.BlockNumber`.
- What changes under the 11.1 build too, as cardano-node 11.1.3 reads these values (none of these
  readers depends on the build):
  - an exponent past 2^64 wraps as aeson's machine `Int` does, so a genesis the check accepted with
    `minFeeA: 44e18446744073709551616` starts with 44, where the reader refused it after the check
    (every one of these fields, and the topology's and checkpoints' numbers alike);
  - `epochLength` from 2^63 to 2^64 - 1 is read, where it was refused;
  - a numeric string (`"5"`) is refused for a valency, `useLedgerAfterSlot` and `blockNo`, where
    Circe read it (for the genesis numbers the check already refused it);
  - a valency beyond 32 bits is read, up to the 64-bit `Int`, and is fitted to its group;
  - a `valency` that `FromJSON Int` refuses (a string, a fraction, a number beyond 64 bits) falls
    back to `hotValency`, as a missing or `null` one did, and a missing or malformed `hotValency`
    is then the refusal (`MissingValency`, `TopologyNumber`); before, such a `valency` was refused;
  - a positive `useLedgerAfterSlot` from 2^64 up wraps modulo 2^64, as the reference's `floor` into
    `SlotNo` does (`18446744073709551616` is after slot 0), where it was held whole, and no power of
    ten is expanded to read it;
  - a relay's `port` that is a string, a fraction or beyond 64 bits makes the relay an SRV name,
    where it was refused as `TopologyPort`; an `Int` port outside 0 to 65535 is still refused;
  - a malformed `useLedgerAfterSlot` and `blockNo` name their typed cause (`NumberError`), where
    they were `JsonField`.
