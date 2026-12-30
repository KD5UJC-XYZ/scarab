### Added (monitoring, #2044)
- **The monitoring agent can also send to an OpenTelemetry collector.** With `ops/monitoring/agent/compose.otlp.yaml` the
  agent sends, over OTLP (gRPC) to the collector named by `OTLP_ENDPOINT`, the log records of the node events matching
  `OTLP_LOG_EVENTS` (default `extended`, a block added to the selected chain), stamped with the node's own time where the line
  has one, and the node metrics. Other events, host metrics and container metrics are not sent, and a deployment
  without the override is unchanged.
