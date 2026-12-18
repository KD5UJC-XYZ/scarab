### Changed (logging, #1147)
- **Logging never waits on a sink.** Each log sink (stdout, stderr, the file) has a queue of its own, of 2048 lines,
  and a writer of its own; nothing that logs waits for a line to be written, so a stdout pipe nobody reads, a stalled
  terminal or a slow disk no longer stops the node, its forging or its fatal halt
  ([ADR 0028](https://github.com/KD5UJC-XYZ/scarab/blob/main/docs/adr/0028-logging-never-waits.md)). The lines kept are in the same order in every sink, and under
  no backpressure each sink writes the bytes it wrote before.
- **A sink whose queue is full drops the line, and says how many.** Only that sink loses the line. The next line it
  takes is preceded there by a `logLinesDropped` line (`Scarab.Node.LogLinesDropped`) with the count, and the counter
  `scarab_log_dropped_total{sink}` counts the drops. When that line's write fails, its count is carried forward to
  a later `logLinesDropped` line of the sink, or to the summary at the end, which reports a `logLinesDropped` line still
  being written at the cutoff as a write in flight. Where the node drops, cardano-node's caller waits for room: an
  approved Deviation.
- **At the end of a run each sink has 5 seconds to write the lines it took,** then is cut off: the process still
  exits with its exit code (4 after a stall exit, the fault's after a fatal error), and one line on stderr says, by
  sink, what was left unwritten. stdout and stderr are written through their descriptors, so a failed write there
  (a closed pipe) is reported as a log file's failure is.
- **A stderr nobody reads no longer keeps the process from its exit code.** The line a failed start writes on stderr
  (`scarab: ...`), and the runtime's starvation warning when no log is open, are waited for at most a second each.
  For the failed start's line, where cardano-node waits without a bound, this is an approved Deviation.
