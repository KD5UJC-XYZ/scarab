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

Use one unique instance name per node across the monitored network. The worker needs Docker Compose, Python 3, access to the nodes' loopback metrics ports, a Docker-readable json-file, local or journald log driver, and access to the monitoring server's Loki push and Prometheus remote-write endpoints. The first collection starts at installation time. The host reads timestamped records through Docker, including retained rotations and early events from a replacement container. Per-node time cursors live beside the inventory in `log-cursors/`. A cursor advances after the local Alloy receiver accepts the interval. A partially delivered interval can be retried. Docker log retention limits catch-up after extended outages. Alloy keeps its remote-write WAL in the `leios-fleet_positions` volume.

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

3. Run `python3 collector.py inventory.json` from that directory. It fetches and verifies the four pinned upstream Alloy modules and provisions the collector. Its HTTP listener binds to loopback port 19483. Alloy receives logs through its loopback push listener on port 19484. Its only mounts are a read-only configuration directory and its private state volume. The host reconciliation command needs Docker access. It checks container identity before scraping and reports individual unavailable nodes while collecting the others.
4. Install `leios-fleet.service` and `leios-fleet.timer` under `~/.config/systemd/user/`, then run `systemctl --user daemon-reload` and `systemctl --user enable --now leios-fleet.timer`. The timer checks for replacement containers and forwards new observations every ten seconds. A worker using a user service across logouts needs lingering enabled.
5. Check `up{job="integrations/cardano-node",environment="leios"}` in Prometheus and `{environment="leios",kind="LeiosVoteAcquired"}` in Loki. To retire the collector, disable its timer and run `docker compose -f collector/compose.json down`.

## Regenerate and verify

Run `python3 ops/monitoring/leios/build_dashboard.py` on the development host. The repository keeps the generator and the SHA-256 of each input. To install or update only this dashboard on a provisioned server, run `ops/monitoring/deploy.sh leios-dashboard <ssh-destination> <remote-server-dir>`. It generates locally and publishes the completed JSON with an atomic rename. For offline regeneration, pass `--inputs DIR` with the seven W49 files named `w49-<topic>.json` and Intersect's `node-metrics.json`.

The live query verifier accepts repeated `--leios-node NAME` options and `--leios-threshold FRACTION` alongside the ordinary host, container and backend arguments. Supply the threshold observed for that environment. Its receipt reports empty and nonfinite results separately from query errors.
