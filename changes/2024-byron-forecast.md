### Fixed (header validation, #2024)

- A header that comes while the node's ledger is still in Byron, or falls back into it on a switch of forks, is judged by
  what that ledger forecasts, in the reference's order: the range of the forecast, the number, slot, parent and checkpoint,
  the era, then the era's own rules. In several cases near the end of Byron the node waited for a header the reference
  refuses, or refused one the reference waits for. No header of the recorded chains changes from accepted to refused.
- A Byron header after a Shelley block gets the reference's answer: none past the forecast, and a refusal for its place
  or its era within it. The node refused it for want of a Byron ledger.
