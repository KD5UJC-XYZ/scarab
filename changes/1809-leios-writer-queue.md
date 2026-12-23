### Changed (Leios store writes, #1809)

- The Leios store has one writer and one queue, as rc-2026w51's has (`submitJob` and `startWriter` of its
  LeiosDB): every write of the fetch, the forge and the collections is a job of one FIFO queue of 29, whose
  slot is free again as the writer takes the job. A write that fails stops the writer, refuses every job
  behind it with the cause, and stops the node even when nobody waits for that write; a node that stops
  first makes every write it accepted. Before, a write held one of 29 slots until it had landed, and only
  the fetch's and the forge's took one.
