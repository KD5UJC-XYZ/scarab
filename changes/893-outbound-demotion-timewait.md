### Fixed (networking, #893)

- `ConnectionManager.awaitOutboundDemotion` now reads through `changing` and waits for the exact
  remaining time-wait interval instead of reading the raw table and busy-polling every millisecond
  after expiry, so a connection released into `Terminating` time-wait publishes
  `Terminating -> Terminated`, purges its table entry and settles outbound demotion as soon as
  time-wait expires without waiting for an unrelated table change.
