### Changed (block forging, #1970)

- A block-producing node signs no block for the slot it started in, and under the Leios build casts no vote in an
  election whose vote window was already open when it started. The node reads its start once from the clock as the
  first thing it does, before any setup, and the forger and the voter take that one value; a clock that
  steps back after it, and a SIGHUP reload, do not move it. A node started again within a slot it had forged can no
  longer sign a second block for that slot, and a node started within a window it had voted in no longer relies
  only on the announcement's age to keep it from voting there again. On a right clock it gives up at most that
  slot's block and those votes, and says so in a `startSlotSkipped` or `leiosWindowOpenAtStart` line with the start
  and the clock's reading; the node's `started` line says the start (`startedAt`). A node started on a clock that
  was ahead, then put right, skips its led slots and votes until the clock passes the start or the node is started
  again. The floor stops nothing; a clock the node has already read put back more than 20 seconds stops it, as
  before and as in the reference. The reference forges and votes in them (an approved deviation).
