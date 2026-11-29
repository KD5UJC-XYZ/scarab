### Fixed (node, #1549)

- The configuration's remaining numbers and the peer snapshot's words are read as the reference's
  `FromJSON` instances read their types (`parseBoundedIntegral`), instead of Circe's decoders. A
  bounded integral has no exponent bound, so each reads the same under the 11.1, 11.2 and Leios
  builds:
  - `LastKnownBlockVersion-Major` and `-Minor` as `Word16`, `-Alt` as `Word8`;
  - the fourteen `TargetNumberOf...` and `SyncTargetNumberOf...` targets and
    `MinBigLedgerPeersForTrustedState` as the reference's 64-bit `Int`;
  - `MaxConcurrencyDeadline` and `MaxConcurrencyBulkSync` as the reference's 64-bit `Word`;
  - `AcceptedConnectionsLimit`'s `hardLimit` and `softLimit` and `MempoolCapacityBytesOverride` as
    `Word32`;
  - `MaxOutboundConnections`, the node's own key, as an `Int` of the reference, then positive and
    at most 2147483647;
  - the peer snapshot's `NetworkMagic` as `Word32`, `slotNo` and `blockPointSlot` as `Word64`,
    refused as `PeerSnapshotError.Number`, and a relay's `port` as `Int`.
- What changes under the 11.1 build too, as cardano-node 11.1.3 reads these values:
  - a number written as a JSON string (`"5"`), which Circe read for the block version, the targets,
    the `MaxConcurrency` settings and `MinBigLedgerPeersForTrustedState`, is refused;
  - an exponent past 2^64 wraps as aeson's machine-width exponent does, so
    `5e18446744073709551616` is 5 for every one of these readers, where Circe refused it;
  - a block version outside its word, a negative one included, is refused, where Circe read any
    32-bit `Int`;
  - a target or `MinBigLedgerPeersForTrustedState` beyond 32 bits is read: such a target is not
    sane, so the start still refuses it, now as `PeerTargets`;
  - `MinBigLedgerPeersForTrustedState` of 0 or below is read, where it stopped the start as
    `NonPositive`: in Genesis mode without bootstrap peers, in the `Unrestricted` association mode, the
    governor is then trusted with no big ledger peer active, as the reference's comparison is;
  - a `MaxConcurrency` setting up to 2^64 - 1 is read, a value beyond 2^31 - 1 being a limit no count
    of peers reaches, and -1 is refused by `FromJSON Word` where it was refused as negative;
  - with `--config`, `LastKnownBlockVersion-Alt` is required, as the reference's `.:` requires it,
    and `null` is 0; a `null` `-Major` or `-Minor` is refused as a type mismatch
    (`ConfigFieldError.Number`), where it was a missing key;
  - a peer snapshot relay whose `port` is beyond 64 bits is an SRV relay, as the reference reads it,
    where it made the file unreadable;
  - a version 2 file whose `slotNo` is beyond `Word64` (`18446744073709551616`), which decoded and
    stopped the start as `LegacyVersion` in either mode, is now unreadable: Praos starts without it
    and Genesis stops with `UnreadableSnapshot`;
  - a version 23 file whose `blockPointSlot` is beyond `Word64`, which loaded, is now unreadable:
    ignored in Praos mode, fatal at start in Genesis mode;
  - under 11.1, a `version` that is not an `Int` falls through to `NodeToClientVersion`: a valid one
    is decoded, an absent one is `Missing`, and one that is not an `Int` is refused with its typed
    cause (`PeerSnapshotError.Number`); under 11.2 and Leios, a `NodeToClientVersion` that is not an
    `Int` is refused the same way. Both were `Malformed`;
  - the refusals of `AcceptedConnectionsLimit`'s limits, `MaxOutboundConnections` and the snapshot's
    words name their typed cause (`NumberError`).
- A version 1 peer snapshot's relays, which 11.1 reads with `FromJSON LedgerRelayAccessPointV1`, are
  read as a version 2 file's are: that instance reads as `FromJSON LedgerRelayAccessPoint` does at
  ouroboros-network c45735a5, so nothing changes for them.
