# Leios fleet monitoring

Open **Leios** (UID `scarab-leios`) and select one or more **Nodes**. The first row shows each selected node's scrape health, tip and mempool, plus vote outcomes and endorser-block timings when a comparison exporter supplies them. The node name in that exporter must match the collector's instance label. The dashboard also works with node metrics alone.

Each collapsed section carries the panels, units, queries and Grafana transformations from a [Musashi W49 operator dashboard](https://github.com/input-output-hk/ouroboros-leios/tree/f29ddfb0e04ee76d80a2b95898e36c2fc410f35f/demo/proto-devnet/config/dashboards). Node queries use the selection. Sums in the forging and bandwidth panels cover the selected nodes. The voting tables that must count each seat once, and the peer announcement fan-in table, take a single observer from that selection. Load-generator rates measure the network input. Ranking-block execution time uses the ranking-block counter for both the total and the per-node lines.

**Intersect cardano-node metrics** carries all 22 time series in the [reference dashboard](https://github.com/IntersectMBO/cardano-node/blob/78843ec2cf0b43fd323387224c60df66acc636c5/bench/grafana-datasource/dashboards/node-metrics.json), queried from Prometheus. The original also has tracer-specific node inventory, startup, sync and uptime API views. Those use Intersect's Grafana plugin and a connected cardano-tracer. The fleet overview uses scrape endpoints for inventory.

## What an empty panel means

A relay can observe votes and certificates while never casting a vote or forging a block. Counters derived from traces start at collection time. Allow at least two scrapes inside a rate window. Very short upstream windows require a faster scrape interval. A node without a particular measurement contributes no sample.

| Input | Panels that depend on it |
|---|---|
| Forge resource totals and cumulative confirmed transaction bytes emitted by the node | Forged ranking/endorser block counts, transaction bytes, execution memory/time, reference scripts and confirmed throughput |
| A load generator sending the upstream firehose or centrifuge counters | Offered transaction load and estimated ingest bytes |
| Reference call instrumentation | Thread/stack duration, allocations and trace waterfall |
| Peer announcement and fetch-decision events, including per-peer offers and request sizes | Fan-in, equivocations, scheduler latency, requested bandwidth and announcement age |
| Tally, threshold, vote and validation traces | Certification margins, observer tables, seat participation and cache effectiveness |

W49's public dashboard definitions include measurements absent from some W49 node builds. The collector forwards available quantities and preserves missing fields. For example, a Haskell RTS counter describes the Haskell runtime. A JVM measurement has a different meaning. The threshold variable reads the observed protocol parameter for the Leios environment.

## Collect from Docker nodes on a Linux worker

Use one unique instance name per node across the monitored network. The worker needs Docker Compose, Python 3, access to the nodes' loopback metrics ports, the Docker json-file logging driver, and access to the monitoring server's Loki push and Prometheus remote-write endpoints. The collector follows the current log from its end on first use and persists positions and its remote-write WAL in the `leios-fleet_positions` volume.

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

3. Run `python3 collector.py inventory.json` from that directory. It fetches and verifies the four pinned upstream Alloy modules and provisions the collector. Its HTTP listener binds to loopback port 19483. The collector has read-only mounts of the selected Docker container log directories, a writable private state volume, and no capabilities or Docker socket. The host-side reconciliation command needs Docker access.
4. Install `leios-fleet.service` and `leios-fleet.timer` under `~/.config/systemd/user/`, then run `systemctl --user daemon-reload` and `systemctl --user enable --now leios-fleet.timer`. The timer reconciles the log mounts when a container gets a new ID. A worker using a user service across logouts needs lingering enabled.
5. Check `up{job="integrations/cardano-node",environment="leios"}` in Prometheus and `{environment="leios",kind="LeiosVoteAcquired"}` in Loki. To retire the collector, disable its timer and run `docker compose -f collector/compose.json down`.

## Regenerate and verify

Run `python3 ops/monitoring/leios/build_dashboard.py` on the development host. The repository keeps the generator and the SHA-256 of each input. To install or update only this dashboard on a provisioned server, run `ops/monitoring/deploy.sh leios-dashboard <ssh-destination> <remote-server-dir>`. It generates locally and publishes the completed JSON with an atomic rename. For offline regeneration, pass `--inputs DIR` with the seven W49 files named `w49-<topic>.json` and Intersect's `node-metrics.json`.

The live query verifier accepts repeated `--leios-node NAME` options and `--leios-threshold FRACTION` alongside the ordinary host, container and backend arguments. Supply the threshold observed for that environment. Its receipt reports empty and nonfinite results separately from query errors.
