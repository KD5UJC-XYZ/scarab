### Fixed (logging, #1147)
- **At the end of a run a log line has one outcome, and the end does not split a line between sinks.** A write that
  failed just as its sink was cut off could be reported both as failed and as in flight, and a line logged as the log
  closed could reach one sink and not another that would have taken it.
- **Lines on one output no longer break into each other.** A failed start's line and a warning with no log open now
  take turns with the log's own lines there. Two terminals are no longer taken for one destination, so a stalled one
  does not hold back the other.
- **A `--log-file` that leads to stdout or stderr takes turns with that stream and is never rotated.** Its lines could
  break into the stream's, and a rotation could replace `/dev/stdout` itself. A log file that is another device or a
  pipe is not rotated either.
- **A library's or the runtime's warning logged just as the log closes no longer raises where it was logged**: it is in
  the log, or on stderr if the log had closed first.
