### Changed (Leios fetch, #1688)

- Under the Leios build the node fetches, offers, votes on and selects an endorser block at its point, its slot and
  hash, as rc-2026w49 does. Before, it kept them by hash alone, at the newest slot announced.
- A peer is asked for a request only if it fits in what is left of the peer's byte cap. Before, the last request could
  go past it.
- The endorser block the node forges is held once it is written, and its transactions are recorded as validated.
  Before, its closure was fetched back from the peers that offered it.
- The slots still worth voting on follow the ledger's Leios periods. Before, they were the last ten.
- A peer whose transactions are not of the sizes the endorser block declares is disconnected, also where the sizes of
  a request add up.

- At most 29 writes of the fetch and the forge are admitted at once, a body being one write. Before, 27 were, for the
  fetch alone, a body taking two.

### Fixed (Leios fetch, #1688)

- An endorser block announced again at another slot is acquired there only once a peer's offer there was fetched.
  Before, the node voted on it at once where it held it at the older slot, and a closure completed at one slot opened
  an election at the other.
- A closure is asked for at the point the peer offered. Before, it was asked for at the newest slot of its hash, and an
  rc-2026w49 peer disconnects whoever asks for a point it does not hold.
- A node that forges an endorser block it already holds offers it at the new slot.
- Transactions that begin with a zero byte are stored and served. Before, an endorser block with one was never
  complete.
- The voter sees every endorser block acquired since the node started. Before, one acquired before the voting thread ran
  was never voted on.
- A failure of the endorser-block store during the write of a peer's answer stops the node also where the peer's client
  was stopped meanwhile. Before, the failure could go unreported.
- A peer's answer written after the chain was promoted past its endorser block is dropped, unless the chain certified the
  endorser block and still waits for its transactions. Before, it brought back an endorser block that had been collected.
- An endorser block is copied to the immutable partition only once all its transactions are held. Before, one copied in
  part was never completed.
- A header that claims a certificate, on a block whose Leios parameters the node does not know, no longer counts against
  the peer that sent it.
