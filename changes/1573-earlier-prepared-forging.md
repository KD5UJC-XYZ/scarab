### Added

- The W49 forging implementation can prepare transactions from Shelley through Babbage in ticket order on a selected predecessor. Activation belongs to the separate W49 reference promotion.
- A W49 preparation is abandoned when a surviving ticket holds an output its admission inserted in a later era than the target slot's, which W49 cannot carry back. The ticket stays in the mempool, and the slot's ordinary selection is made at slot onset (an approved Deviation).
