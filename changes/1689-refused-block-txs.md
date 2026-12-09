### Fixed (Leios, #1689)

- When the node's own Leios block is refused by its rules (or has no verdict), only the ranking block's transactions leave the mempool, as rc-2026w49 removes them; the transactions of the endorser block forged with it stay, where rc-2026w44's forge removed both.
