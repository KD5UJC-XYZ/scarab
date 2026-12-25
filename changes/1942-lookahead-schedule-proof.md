### Fixed (Leios forging, #1942)

- The Leios build's forger, preparing the block of a slot its leader schedule leads, takes the schedule's VRF proof of
  that slot instead of proving it again before the preparation starts. The preparation starts that much sooner, with
  more time to take the mempool's transactions before the slot's onset; a slow proof could delay it past the onset,
  and the block was then signed with none of them. The leadership decision and the header's VRF proof are unchanged.
