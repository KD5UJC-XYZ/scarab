### Fixed (node, #1547)

- The configuration's `LowLevelGenesisOptions`, the Conway genesis DReps and the peer snapshot's
  stakes read their numbers as the reference's `FromJSON` instances read their types, with the
  aeson of the configured build, instead of Circe's decoders:
  - `BucketCapacity` and `BucketRate` as `Integer`, `CSJJumpSize` as `SlotNo` (a `Word64`), and
    `BlockFetchGracePeriod` and `GDDRateLimit` as `DiffTime`;
  - a DRep's `expiry` and `deposit` as `Word64`, refused at the DRep's path in the Conway genesis;
  - `accumulatedStake` and `relativeStake` as `Rational`: a number with an exponent within -1024
    to 1024 under every build, or a `{"numerator", "denominator"}` object, refused as
    `PeerSnapshotError.Number`.
- What changes under the 11.1 build too, as cardano-node 11.1.3 reads these values:
  - a number written as a JSON string (`"5"`), which Circe read for the genesis options and the
    DReps, is refused;
  - an exponent above 1024 is refused for the bucket settings, the two periods and the stakes;
  - an exponent past 2^64 wraps as aeson's machine-width exponent does, so
    `1e18446744073709551616` is 1, and `1e18446744073709551615` is 0.1 for the periods and the
    stakes, where Circe refused both;
  - a stake below exponent -1024, `0e-1025` among them, is refused, and its object form is read;
  - `MaxKnownMajorProtocolVersion` is no longer read, as no reference build reads it: any value is
    accepted, and a genesis directory's configuration reports it among the keys not read.
- Under the 11.2 and Leios builds, the bucket settings, the two periods and a stake object's
  components are also refused below exponent -1024, as aeson 2.2.5.1 refuses them.
