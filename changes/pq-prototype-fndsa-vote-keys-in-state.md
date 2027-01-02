### Changed (Leios, pq-prototype branch)

- Storage format, V10 in place, on the pq-prototype branch only: a pool's registered voting key in the ledger state
  may be an FN-DSA-512 key as well as a BLS one. A state that holds BLS keys only is written and read exactly as
  before, so existing snapshots load unchanged; a build before this one refuses a state that holds an FN-DSA-512 key.
- On a network of FN-DSA-512 votes, a genesis pool's key is registered with the pool, and a pool that registers
  again without a key loses it when the registration takes effect, as in Dingo: the committee seated from the next
  mark snapshot seats it keyless. A snapshot an earlier build wrote on such a network holds no genesis key, so its
  pools seat keyless until the node syncs again from genesis. Networks of BLS votes are unchanged.
