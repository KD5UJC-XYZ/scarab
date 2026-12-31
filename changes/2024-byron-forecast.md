### Fixed (header validation, #2024)

- A header that comes while the node's ledger is still in Byron, or falls back into it on a switch of forks, is judged by
  what that ledger forecasts, in the reference's order: the range of the forecast, the number, slot, parent and checkpoint,
  the era, then the era's own rules. In several cases near the end of Byron the node waited for a header the reference
  refuses, or refused one the reference waits for. No header of the recorded chains changes from accepted to refused.
- A Byron header after a Shelley block gets the reference's answer: none past the forecast, and a refusal for its place
  or, where the ledger forecasts a Shelley-based era, for its era. The node refused it for want of a Byron ledger. On a
  chain that starts in Shelley the slot of such a header is still read with the wrong length of a Byron epoch, so the
  answer can differ there.
- A header of the era the node's ledger forecasts, after a block of a later era, waits for the ledger to advance once it
  passes the envelope checks, those of every era and its own era's. The node judged a
  Shelley-based one with the later era's state.
