### Changed (block forging, #1970)

- A block-producing node signs no block for the slot it started in, and under the Leios build casts no vote in an
  election whose vote window was already open when it started. The node reads its start once from the clock, and the
  forger and the voter take that one value; a clock that steps back after it, and a SIGHUP reload, do not move it. A
  node started again within a slot it had forged can no longer sign a second block for that slot, and a node started
  within a window it had voted in no longer relies only on the announcement's age to keep it from voting there again.
  On a right clock it gives up at most that slot's block and those votes, and says so in a `startSlotSkipped` or
  `leiosWindowOpenAtStart` line. The reference forges and votes in them (an approved deviation).
- A clock that was ahead when the node started and is put back before the forger's clock reads it again is logged as
  `clockBehindStart`, with both readings, and is then handled as any clock moved back: within the 20-second rewind
  limit no slot is forged until the clock reaches the start's, and further back the node stops, so that a restart on
  the right clock reads the start again.
