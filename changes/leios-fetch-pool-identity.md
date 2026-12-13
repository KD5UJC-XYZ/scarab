### Fixed (Leios fetch, #54)

- The reply to a transactions request ingests and retires only the jobs of the point it was asked for. Before, a reply
  that came back after its endorser block was pruned and fetched again matched the new jobs by number. When the mempool
  held other transactions the second time, the reply wrote transactions already taken from the mempool and retired jobs
  it had not fetched, and the rest of the closure was never fetched. A stale reply still releases the peer's jobs in
  flight and its bytes.
- A peer's jobs in flight are kept by point. Before, what a peer still owed for an endorser block that was pruned and
  fetched again hid the new jobs of the same numbers from it: when it was the only peer to offer the closure, the fetch
  decision dropped its offer with nothing asked, and the closure was not fetched until the endorser block was offered
  again.
