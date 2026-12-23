### Changed (Leios announcements and forged endorser blocks, #1809)

- The node takes in at most 128 announcements it has yet to act on and four endorser blocks of its own forge whose
  writes are not settled, as rc-2026w51 does. An announcement is accepted and relayed only once it has its place, so
  nothing is announced to a peer that the node then forgets. With four forged endorser blocks unsettled the forge waits
  before it submits its next ranking block, and goes on as soon as one is settled; a slow disk can so delay a ranking
  block, as it can the reference's. Before, both queues had no bound. An announcement that waited is neither accepted
  nor relayed if the immutable tip has passed its election meanwhile, and not relayed if it has become too old. From the
  moment the forge hands an endorser block over, no new request for it goes to a peer's queue, and a node that ends of
  itself first writes those it holds.
