### Fixed (Byron ledger)
- **A Byron payment's outputs are recorded under the id the reference gives them, whatever encoding the block holds
  ([#966](https://github.com/KD5UJC-XYZ/scarab/issues/966)).** The reference encodes the transaction and its addresses again
  before it hashes and stores them; Scarab used the bytes as received. The two differ only for a payment that is not in the
  canonical encoding, whose outputs could then be spent on one node and not on the other. Neither mainnet nor preprod has such a
  payment, so their databases need no rebuild.
