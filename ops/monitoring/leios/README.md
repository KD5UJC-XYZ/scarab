# Leios fleet monitoring

Open **Leios** (UID `scarab-leios`) and select one or more **Nodes**. The first row shows each selected node's scrape health, tip and mempool, plus vote outcomes and endorser-block timings when a comparison exporter supplies them. Configure a single comparison exporter per node under the Prometheus job `leios-cmp`. Its `node` label must match the collector instance. The dashboard also works with node metrics alone.

Each collapsed section carries the panels, units, queries and Grafana transformations from a [Musashi W49 operator dashboard](https://github.com/input-output-hk/ouroboros-leios/tree/f29ddfb0e04ee76d80a2b95898e36c2fc410f35f/demo/proto-devnet/config/dashboards). Node queries use the selection. Sums in the forging and bandwidth panels cover the selected nodes. The voting tables that must count each seat once, the accepted-vote rate per seat, and the peer announcement fan-in table, take a single observer from that selection. Load-generator rates measure the network input. Ranking-block execution time uses the ranking-block counter for both the total and the per-node lines.

**Intersect cardano-node metrics** carries all 22 time series in the [reference dashboard](https://github.com/IntersectMBO/cardano-node/blob/78843ec2cf0b43fd323387224c60df66acc636c5/bench/grafana-datasource/dashboards/node-metrics.json), queried from Prometheus. The original also has tracer-specific node inventory, startup, sync and uptime API views. Those use Intersect's Grafana plugin and a connected cardano-tracer. The fleet overview uses scrape endpoints for inventory.

## Where the values come from

The node's `/metrics` endpoint supplies the chain tip, mempool size and available forge, Leios DB and fetch counters. Prometheus scrapes these independently of log delivery. The Musashi operator dashboards also query two trace-based sources:

- Loki retains individual events for queries such as which seats voted on a particular ranking block.
- The [Musashi Alloy modules](https://github.com/input-output-hk/ouroboros-leios/tree/f29ddfb0e04ee76d80a2b95898e36c2fc410f35f/demo/proto-devnet/config/alloy-modules) count or time selected events and publish `leios_logmetrics_*` series to Prometheus. For example, the declined-vote counter counts observed decline traces. An interruption or replay in the trace pipeline can affect it.

For an audit, distinguish what the node measured, what the collector observed and which inputs were available for that node during the selected interval. A block hash or a decline's detailed message belongs in the event body. The decline counter groups reasons into bounded categories across implementations; the original value remains available in Loki as `reasonDetail`.

## What an empty panel means

A relay can observe votes and certificates while never casting a vote or forging a block. Counters derived from traces start at collection time. Allow at least two scrapes inside a rate window. Very short upstream windows require a faster scrape interval. A node without a particular measurement contributes no sample.

| Input | Panels that depend on it |
|---|---|
| Forge resource totals and cumulative confirmed transaction bytes emitted by the node | Forged ranking/endorser block counts, transaction bytes, execution memory/time, reference scripts and confirmed throughput |
| A load generator sending the upstream firehose or centrifuge counters | Offered transaction load and estimated ingest bytes |
| Reference call instrumentation | Thread/stack duration, allocations and trace waterfall |
| Peer announcement and fetch-decision events, including per-peer offers and request sizes | Fan-in, equivocations, scheduler latency, requested bandwidth and announcement age |
| Tally, threshold, vote and validation traces | Certification margins, observer tables, seat participation and cache effectiveness |

W49's public dashboard definitions include measurements absent from some W49 node builds. The collector forwards available quantities and preserves missing fields. For example, a Haskell RTS counter describes the Haskell runtime. A JVM measurement has a different meaning. The threshold variable reads the observed protocol parameter for the Leios environment. The two tally graphs identify their dashed line as a fixed 75% guide. The voting drill-down includes a Clear EB filter link.

## Supplemental exporter inputs

The following series use the `leioscmp_` prefix and the `node` label. Supply one observation stream for each node to avoid counting it twice.

| Metric suffix | Prometheus type | Observation and additional labels |
|---|---|---|
| `votes_total` | Counter | Vote events per `outcome` and `reason` |
| `stage_events_total` | Counter | Block lifecycle events per `kind` and `stage` |
| `eb_validation_seconds` | Histogram | Endorser-block validation duration in seconds, with standard `le` buckets |
| `forged_total` | Counter | Blocks forged per `kind` |
| `forged_rb_txs_total`, `forged_eb_txs_total` | Counters | Transactions included in forged ranking and endorser blocks, respectively |
| `forged_eb_bytes_total` | Counter | Bytes in the transaction closure of forged endorser blocks |
| `mempool_added_total` | Counter | Transactions added to the mempool |
| `eb_capacity_scale` | Gauge | Adaptive endorser-block capacity scale as a fraction |

## Collect from Docker nodes on a Linux worker

Give each node a unique fleet instance and container name. Docker writes structured stdout and stderr to a dedicated local systemd journal. Alloy follows each container tag with its own saved journal cursor. A replacement with the same tag continues the stream. Node metrics are scraped separately on the configured loopback ports.

On the Linux worker, start the `leios` journal namespace with `sudo systemctl start systemd-journald@leios.service`. Add `Wants=systemd-journald@leios.socket` and `After=systemd-journald@leios.socket` in a `[Unit]` drop-in for `docker.service` and run `sudo systemctl daemon-reload` so the local socket is available when Docker starts. Configure persistent storage and retention in `journald@leios.conf.d/` under `/etc/systemd/`. Size the journal for the expected log volume and outage duration. Use these options when creating each monitored container:

```sh
--log-driver syslog \
--log-opt syslog-address=unixgram:///run/systemd/journal.leios/dev-log \
--log-opt 'tag={{.Name}}' \
--log-opt mode=non-blocking --log-opt max-buffer-size=8m \
--log-opt cache-max-size=50m --log-opt cache-max-file=10
```

Use Docker’s default Unix syslog formatter for this local socket. If the daemon sets a different `syslog-format`, override it with `--log-opt syslog-format=''`. The nonblocking buffer protects the node if local logging falls behind; a full buffer can drop records. Docker's local cache preserves `docker logs`. A container's log driver is fixed at creation. When moving an existing fleet, preserve its images, launch arguments and mounted data, archive and drain each old stream, and roll one node at a time. Keep a producer's leadership window clear. Start the new Alloy source within the journal's retention period. It can catch up as long as the journal retains the records, up to its configured seven-day maximum age. When Alloy reopens a journal, the entry at its saved cursor can be observed again. An unclean exit can replay additional entries after the last saved position. Trace-derived counters include such observations. The journal cursor advances before downstream delivery. The Loki writer has no WAL configured and can exhaust its retries while a trace-derived Prometheus counter has already advanced. A journal rate limit can also discard records before Alloy sees them. The pinned modules restore the event's own timestamp, so Loki's per-stream out-of-order limit applies after a backward clock step. The shipped Loki rejects samples older than 168 hours and retains accepted data for 30 days.

Docker syslog supports one complete structured event per line up to 16,383 UTF-8 bytes in this pipeline. Docker splits longer lines into fragments without continuation metadata. Alloy drops journal messages still above the limit at ingress and exposes `loki_process_dropped_lines_total{reason="leios_oversize"}` at its local metrics endpoint. Journald can strip trailing whitespace before that check, so the counter can understate fragmentation at the producer. Keep detailed payloads within that limit when using these trace-derived panels.

1. Copy `collector.py`, `collector.alloy` and `build_dashboard.py` into `~/.local/share/leios-fleet/` on the worker.
2. Create `inventory.json` beside them. Set the URLs to your monitoring server. The map keys are the values of the dashboard's **Nodes** selector.

   ```json
   {
     "worker": "worker-a-collector",
     "prometheus": "http://monitor-host:9090/api/v1/write",
     "loki": "http://monitor-host:3100/loki/api/v1/push",
     "nodes": {
       "producer-a": {"port": 7071, "container": "leios-producer", "implementation": "scarab"},
       "relay-b": {"port": 12798, "container": "leios-relay", "implementation": "reference"}
     }
   }
   ```

3. Run `python3 collector.py inventory.json` from that directory. It fetches and verifies the four pinned upstream Alloy modules and provisions the collector. Its HTTP listener binds to loopback port 19483. Alloy reads the dedicated journal and collector configuration through read-only mounts and persists its journal positions and remote-write WAL in a private volume. Every instance needs a distinct metrics port. Discovery verifies loopback-compatible TCP port bindings for bridge-network containers. For host-network nodes, the operator supplies the port-to-node association. For a separate tracer endpoint, explicitly set `"externalMetrics": true` on its inventory member and verify the association during deployment. The journal match uses the tag and the journal's trusted Linux UID and process name for rootful Docker.
4. Install `leios-fleet.service` and `leios-fleet.timer` under `~/.config/systemd/user/`, then run `systemctl --user daemon-reload` and `systemctl --user enable --now leios-fleet.timer`. The timer checks scrape targets every ten seconds. The native journal sources run continuously. A worker using a user service across logouts needs lingering enabled.
5. Check `up{job="integrations/cardano-node",environment="leios"}` in Prometheus and `{environment="leios",kind="LeiosVoteAcquired"}` in Loki. To retire the collector, run `systemctl --user disable --now leios-fleet.timer`, wait until `systemctl --user is-active leios-fleet.service` reports inactive or failed, then run `docker compose -f collector/compose.json down`. Keep the journal socket available while any container uses that log driver.

## Regenerate and verify

Run `python3 ops/monitoring/leios/build_dashboard.py` on the development host. The repository keeps the generator and the SHA-256 of each input. To install or update only this dashboard on a provisioned server, run `ops/monitoring/deploy.sh leios-dashboard <ssh-destination> <remote-server-dir>`. It generates locally and publishes the completed JSON with an atomic rename. For offline regeneration, pass `--inputs DIR` with the seven W49 files named `w49-<topic>.json` and Intersect's `node-metrics.json`.

The live query verifier accepts repeated `--leios-node NAME` options and `--leios-threshold FRACTION` alongside the ordinary host, container and backend arguments. Supply the threshold observed for that environment. Its receipt reports empty and nonfinite results separately from query errors.
