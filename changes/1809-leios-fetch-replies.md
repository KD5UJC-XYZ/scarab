### Added (Leios fetch replies, #1809)

- The handling of LeiosFetch answers as rc-2026w51 has it: a peer's endorser block body is checked, then prepared and
  written by two workers of the node with the transactions the mempool has, so that neither the mempool nor the disk
  holds up the peer's next answer; transactions are settled by what the store confirms; and every answer's bytes are
  counted as needed, redundant, evicted or invalid. The node does not use it yet: its fetch client is switched to it
  with rc-2026w51's fetch policy.
