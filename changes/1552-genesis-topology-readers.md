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
    `Word64` slot; a relay's `port` as an `Int` inside `parseMaybe`, an SRV relay's name kept as
    written with a `.` appended; a refusal is `ConfigProblem.TopologyNumber`;
  - a checkpoint's `blockNo` as a `BlockNo`, a `Word64`, refused as
    `CheckpointsFile.Problem.BlockNumber`.
- The Babbage cost per UTxO byte is derived from the cost per word as the reference derives it
  (`coinsPerUTxOWordToCoinsPerUTxOByte`: `div` 8, rounded down, then made a `Word64`), in the
  genesis's parameters and at the Alonzo-to-Babbage translation, so a negative
  `lovelacePerUTxOWord`, which the genesis's `Integer` reads, gives 2^64 - 1 for -1, where it gave 0.
- What changes under the 11.1 build too, as cardano-node 11.1.3 reads these values. The words, the
  topology and the checkpoints read the same under every build; the `Integer` coins
  (`lovelacePerUTxOWord`, `dRepDeposit`, `govActionDeposit`) take the build's exponent bounds, so
  one written with an exponent below -1024 is read under 11.1 and refused by the check under 11.2
  and Leios:
  - an exponent past 2^64 wraps as aeson's machine `Int` does, so a genesis the check accepted with
    `minFeeA: 44e18446744073709551616` starts with 44, where the reader refused it after the check
    (every one of these fields, and the topology's and checkpoints' numbers alike);
  - `epochLength` from 2^63 to 2^64 - 1 is read, where it was refused;
  - a numeric string (`"5"`) is refused for a valency, `useLedgerAfterSlot` and `blockNo`, where
    Circe read it (for the genesis numbers the check already refused it);
  - a valency beyond 32 bits is read, up to the 64-bit `Int`, and is fitted to its group;
  - a `valency` that `FromJSON Int` refuses falls back to `hotValency`, as a missing or `null` one
    did, and a missing or malformed `hotValency` is then the refusal (`MissingValency`,
    `TopologyNumber`): a numeric string, which Circe read, now falls back, so
    `"valency": "2", "hotValency": 3` is a hot valency of 3 where it was 2; a fraction or a number
    beyond 64 bits, which Circe refused, now falls back too;
  - a positive `useLedgerAfterSlot` from 2^64 up, whose floor the reference wraps silently into the
    `Word64` (`18446744073709551616` would be after slot 0), is refused as `TopologyNumber` with
    `NumberError.FloorBeyondWord64`, where it was held whole: an Improvement of that defect
    (REF-2 (c)), as row 23 of #474 makes the relay port's wrap a refusal
    (https://github.com/KD5UJC-XYZ/scarab/issues/474#issuecomment-7110675460); fractional and
    negative values keep the reference's floor and sign, and no power of ten is expanded to read it;
  - a relay's `port` that is a string, a fraction or beyond 64 bits makes the relay an SRV name,
    where it was refused as `TopologyPort`; an `Int` port outside 0 to 65535 is still refused;
  - an SRV relay's name that is not a valid DNS name (`relay..example`) is kept and gives no peer
    at its lookup, where the topology was refused as `TopologyHost`;
  - a malformed `useLedgerAfterSlot` and `blockNo` name their typed cause (`NumberError`), where
    they were `JsonField`.
