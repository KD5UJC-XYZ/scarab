### Fixed (storage: a pool's relays and an account address's network in the ledger state, #1967)
- **A pool's relays and an account address's network in the ledger state are read as the reference reads them.** The
  state codecs kept a pool's relays (a registered pool's `spsRelays`, the future parameters' `sppRelays`) as the bytes
  they came in without reading them, and took an account address's network from its header's low nibble, 0 to 15. A
  relays array holding something that is not a relay (nightly fuzz, `leios-state` seeds 20796650 and 20812400), or a
  treasury withdrawal to an account of network 2 to 15 (`node11_2-state` seeds 20810384 and 20812398), was accepted and
  then refused by the writer; a proposal's return account of network 2 to 15 was accepted and written back. Relays are
  now read with `DecCBOR StakePoolRelay` at the state's version and in its layout's build, and an account address
  whose header is not `0xe0`, `0xe1`, `0xf0` or `0xf1` is refused, as `decodeAccountAddressT` refuses it, in every
  layout. A relay's address and DNS name are read in the forms the build's cardano-ledger-binary takes: an address
  chunked only in the 11.1 and 11.2 layouts from version 12, a name chunked only in the 11.2 layout from version 12,
  both definite at every version in the Leios layout. This is a storage format change of the reader only (FMT-1,
  approved 2026-12-25); the writer is unchanged, and writes every address and name definite. A pool registered by a
  certificate had its relays read with the transaction at the same bounds, so a state holding only such pools reads as
  it did. A genesis pool's DNS name comes from the genesis JSON, which bounds nothing, and the reference writes it into
  the state as it is but reads it back with the bound of the state's version, 64 bytes below version 9 (a Shelley to
  Babbage state) and 128 from it: the reference cannot read back a state of its own that holds such a pool. Such a
  state is now refused on reading, as the reference refuses it, and so is a relay in a form the build does not take.
  The node's default snapshot check (`--snapshot-check structure`) writes such a state, and on restore the snapshot
  counts as undecodable, so the fallback deletes it with its checkpoint and tries an older one; `--snapshot-check full`
  refuses to write it. `import-ledger-snapshot` (and `import-mithril`, which imports the same `state` file) refuses
  a reference ledger snapshot whose state holds such a pool, and publishes nothing; `import-haskell-db` skips the
  source ledger `state` file and is unaffected by this decoder change. The one genesis in the repository that gives pools relays
  (`fixtures/reference/ntc-wallet-peers-11.1.3/peer-relays`: five relays, the longest DNS name 14 bytes) reads as
  before.
