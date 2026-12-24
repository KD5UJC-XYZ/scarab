### Fixed (Leios forging, #1942)

- The Leios build's forger, preparing the block of a slot its leader schedule leads, takes the schedule's VRF proof of
  that slot instead of proving it again before the preparation starts. A slow proof there could start the preparation
  after the slot's onset, and the block was then signed with none of the mempool's transactions. The block, its
  header's proof included, is the same.
