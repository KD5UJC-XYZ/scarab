### Fixed (networking, #893)

- `ConnectionManager.awaitOutboundDemotion` now reads through `changing` and waits for the exact
  remaining time-wait interval instead of reading the raw table and busy-polling every millisecond
  after expiry, so an active outbound demotion waiter purges an expired `Terminating` entry
  (`Terminating -> Terminated`) and settles as soon as time-wait expires without waiting for an
  unrelated table change.
