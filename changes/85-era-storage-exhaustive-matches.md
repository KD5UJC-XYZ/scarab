### Changed (storage, #85)

- Replaced the five grouped-shape calls (`era.cert`, `era.gov`, `era.instantStake`, `era.stashedAvvm`)
  in `EpochStateCodecs` and `SnapshotV5` with exhaustive matches on `ShelleyBasedEra[E]` so the
  grouped shapes can be removed in slice 13d. Byte-identical: no format version bump, no migration,
  and no schema fingerprint or snapshot fixture changes.
