### Changed (block forging, #1970)

- A block-producing node signs no block for the slot its forger started in, and under the Leios build casts no vote in
  an election whose vote window was already open when its voting thread started. The start is read once from the clock;
  a clock that steps back after it, and a SIGHUP reload, do not move it. A node started again within a slot it had
  forged can no longer sign a second block for that slot, and a node started within a window it had voted in no longer
  relies only on the announcement's age to keep it from voting there again. It gives up at most that slot's block and
  those votes, and says so in a `startSlotSkipped` or `leiosWindowOpenAtStart` line. The reference forges and votes in
  them (an approved deviation).
