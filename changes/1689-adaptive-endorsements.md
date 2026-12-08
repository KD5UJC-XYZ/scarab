### Added (Leios, #1689)

- Adaptive endorsements as rc-2026w49 runs them: with `LeiosAdaptiveEndorsements` set (`Enabled`, by default true, `Decrease` 0.8, `Increase` 0.02, `MinScale` 0.1), a controller follows the selection while the node is caught up, cuts the share of the endorser-block capacity the node forges with after each announcement that could have been certified and missed its quorum, and steps it back after each that reached it. Each sample is logged as `leiosAdaptiveEb` (Info), as the reference logs it. rc-2026w44's keys (`GainP`, `Attack`, `Release`, `AliveWindow`) are no longer read.
  After a rollback that leaves only the anchor, the controller waits for the next retained header before sampling.
