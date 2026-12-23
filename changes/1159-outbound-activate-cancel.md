### Fixed (networking, #1159)

- `OutboundPeers.activate` now watches the supervised hot-session fiber alongside `started.get` (including when the
  activation waiter itself is cancelled), handles a children supervisor that was already shut down, settles all hot
  protocol handles for that activation using the connection's recorded failure (`mux.failure` before generic
  `Aborted`), and publishes terminal session outcomes before waking application readers so pre-start node-fatal
  defects reach the fatal sink. `OutboundPeers.establishAt` and `outboundUse` also race readiness against
  supervised producer termination so a child cancelled before its first step returns a typed error instead of
  hanging.
