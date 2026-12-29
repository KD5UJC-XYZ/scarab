### Fixed (header validation, #935)

- A Conway header whose major protocol version is more than one above the ledger's is no longer refused with the
  header on mainnet: as in the reference, the header is valid, and the block is refused when it is applied
  (`HeaderProtVerTooHigh` of BBODY). No block is accepted that was refused before.
