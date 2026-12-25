### Fixed (storage: a pool's relays and an account address's network in the ledger state, #1967)
- **A pool's relays and an account address's network in the ledger state are read as the reference reads them.** The
  state codecs kept a pool's relays (a registered pool's `spsRelays`, the future parameters' `sppRelays`) as the bytes
  they came in without reading them, and took an account address's network from its header's low nibble, 0 to 15. A
  relays array holding something that is not a relay (nightly fuzz, `leios-state` seeds 20796650 and 20812400), or a
  treasury withdrawal to an account of network 2 to 15 (`node11_2-state` seeds 20810384 and 20812398), was accepted and
  then refused by the writer; a proposal's return account of network 2 to 15 was accepted and written back. Relays are
  now read with `DecCBOR StakePoolRelay` at the state's version and in its layout's build, and an account address
  whose header is not `0xe0`, `0xe1`, `0xf0` or `0xf1` is refused, as `decodeAccountAddressT` refuses it, in every
  layout. This is a storage format change of the reader only (FMT-1, approved 2026-12-25); the writer is unchanged.
  Every state Scarab or the reference writes holds its relays as the reference writes them, so it reads as before; a
  state holding a relay the reference cannot read back, such as a genesis pool's DNS name over 128 bytes (64 below
  version 9), or chunked DNS text outside the Leios and 11.2 layouts from version 12, is now refused on reading, as
  the reference refuses it. On restore such a snapshot counts as undecodable, so the fallback deletes it with its
  checkpoint and tries an older one. No genesis in the repository gives a pool relays.
