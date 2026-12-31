# Monitoring the long runs

Prometheus, Alertmanager, Loki and Grafana on one always-on host (the *server*), and a Grafana Alloy *agent* on
each machine that runs Scarab containers. Agents push outward, so a worker opens no port (Docker
Desktop on Windows cannot publish one to the network without a firewall rule).

```
worker (worker-a, worker-b, ...)                 server (monitor-host)
  scarab-* containers ── stdout ──┐                 Loki        :3100  log streams, 30 days
  host /proc, /sys, docker ───────┼── Alloy ──push──▶ Prometheus  :9090  metrics, 180 days
  scarab-* /metrics ─────────────┘                 Grafana     :3000  dashboards
                                                   Alertmanager :9093 Prometheus's and Loki's alerts to your receivers
```

## What is collected

- **Logs**: the stdout of every container whose name starts with `scarab-` (the agent's own
  container excepted), labelled `host`, `container` and `event` (the node's JSON event name; `text`
  for lines that are not JSON, such as a JVM stack trace). A long run writes every event except the
  per-block `extended` line, plus one `extended` line in 1000 (the run script in
  [docs/running/logging.md](../../docs/running/logging.md)), so the streams stay small and the run panels can still
  plot progress from them.
- **Host and container metrics**: node exporter (`node_*`) and cAdvisor (`container_*`), labelled
  `host`.
  On Docker Desktop (worker-b) cAdvisor sees the containers' cgroups but cannot map them to
  containers (the engine's data directory is not visible from the VM), so per-container series are
  missing there; the node's own `/metrics` covers its memory and CPU. Docker Desktop also has no
  `/proc/net` for the agent, hence `UNIX_DISABLED_COLLECTORS` for that host.
- **Node metrics**: the node's `/metrics` (roadmap J3, [#47](https://github.com/KD5UJC-XYZ/scarab/issues/47)),
  scraped every 15 s from every `scarab-*` container that carries the label `scarab.metrics.port=<port>`.
  A container label `scarab.role` becomes the series label `role` ([Runs](#runs)).

## Dashboards

The five general Scarab dashboards link to one another and carry the time range. Links between the single-node views also retain their node selection. Fleet navigation to a single-node view resets its selectors, so a fleet-wide All selection cannot produce an empty view; click a value in Overview for a drill-down that retains that specific node.
The new views refresh once a minute. Deeper diagnostic rows are collapsed so their queries run
when opened. The existing Node Exporter Full dashboard remains available for machine resources.

| Dashboard | UID | What to use it for |
|---|---|---|
| **Scarab overview** | `scarab-overview` | Fleet comparison: scrape health, phase, uptime, ordinary plus big-ledger peer totals versus targets, observed tip difference, application activity and notable events. Start here. |
| **Scarab network** | `scarab-network` | One node's governor temperatures/targets, discovery origins and ledger maps, promotion/demotion failures and jobs, retry backoff, churn, transport lifecycle/directions, inbound events and searchable peer investigations. |
| **Scarab chain tip and ledger** | `scarab-chain-tip` | One node's tip, applications and validation timings with sample counts, density, headers/ChainSync, rollbacks, epoch/ledger population, local mempool and restart/snapshot evidence. |
| **Scarab pool** | `scarab-pool` | Our producer's forging/adoption/loss, leadership, KES and certificate, rotation driver, alerts, sync and total peer temperatures; collapsed details show our forged body sizes, slot-start-to-adoption timing and public identity. Node, host-only rotation and global missing-metrics alert scopes are shown separately. |
| **Scarab runs** | `scarab-runs` | Live metric-based sync summary, retained sampled synchronization history, raw node logs and host/container resource charts. Its log-based block panels sample one in 1,000 extensions; use the new metric-based views at the tip. |
| **[Leios](leios/README.md)** | `scarab-leios` | Select one or more nodes for the Musashi operator panels and Intersect node metrics. |

The **Network** and **Chain tip** views select one host and dependent node, keeping networks
separate; **Overview** can compare several nodes without combining their tips or populations.
Defaults select the producer on this installation; use the selectors or a dashboard URL with
`?var-host=<host>&var-container=<container>` on another deployment. Grafana provisioning imports
new dashboard files automatically; dashboard-only updates do not require node restarts.

The sources are [`build_dashboards.py`](server/grafana/build_dashboards.py) and its
[`overview_dashboard.py`](server/grafana/overview_dashboard.py),
[`network_dashboard.py`](server/grafana/network_dashboard.py) and
[`chain_dashboard.py`](server/grafana/chain_dashboard.py) and
[`pool_details.py`](server/grafana/pool_details.py) modules. Edit the sources and regenerate:

```sh
python3 ops/monitoring/server/grafana/build_dashboards.py
python3 -m unittest discover -s scripts/tests -p 'test_dashboard*.py' -v
```

### Reading the measurements

- **Temperatures:** hot is active, warm is established minus active, cold is known minus
  established (including peers currently connecting or awaiting retry). Warm can include closing/cooling peers. Ordinary and big-ledger sets are
  disjoint: add them for totals. Local roots are subsets and must not be added again. Known,
  established and active are nested sets; their target charts are not stacked. Deprecated local-root
  temperature names have historically reversed meanings, so the detailed view uses explicit
  known/established/active local-root counters.
- **Transport:** the connection manager and peer governor report different layers. Their counts
  can disagree; the dashboard shows them independently and does not equate a logical hot peer with
  one physical TCP connection. Direction gauges include reservations/negotiation; duplex overlaps
  inbound/outbound and must not be added as a third direction.
- **Tip:** observed peer lag uses the peer tip reported on the follower's last extension. It is
  neither an independently polled highest network tip nor a wall-clock freshness guarantee. A fresh
  scrape proves telemetry ingestion, not a new block or a fresh event-driven collector value.
  Compare activity and peer state alongside lag; do not compare mainnet and testnet heights.
- **Activity and timing:** follower application counts can include reapplication after a rollback;
  they are not unique canonical blocks or transaction throughput. Successful validation timings
  exclude refusals, which are counted separately. ChainSync round duration includes waiting and is
  not RTT. The singleton block-fetch histogram may have zero samples while range fetching is active;
  latency charts are gated by observation counts and show samples beside them.
- **Quiet or missing data:** enum-labelled series can remain absent until their first event; ledger
  population refreshes at epoch events; snapshot size/write duration appear after a write. Zero and
  missing are distinct. Rates require at least two scrapes; increases are extrapolated and can be
  fractional. Empty latency quantiles do not become zero; missing chart segments are not bridged.
- **Scope limits:** current telemetry has no continuous received-block size/transaction-count or
  producing-pool feed, per-peer RTT/bandwidth, or complete competing-branch/tine graph. Sampled
  extension and rollback logs do carry block hashes. Own-pool body sizes from retained `forged` events, slot-start-to-local-adoption timings, leader wins and forged/adopted/lost
  events are available in **Pool**; they do not enumerate winners across the whole network.

No dashboard collects additional chain data, changes log sampling, adds metric labels or reads
node databases. Detailed log views are capped at 200 lines. The peer regex filters retained event
investigations, not Prometheus series. Community **Node Exporter Full** (grafana.com 1860) is fetched
at deploy time into `grafana/dashboards/imported/` on the server, not committed.

### Verify against a running monitoring stack

The read-only verifier executes every generated target, including collapsed rows, using its actual
Prometheus/Loki query mode. It records substituted expressions, durations, sample counts, nonfinite
values, empty results and API errors. Empty results alone are not failures:

```sh
python3 scripts/verify_dashboards.py \
  --prometheus-url http://<monitor-host>:9090 --loki-url http://<monitor-host>:3100 \
  --host <worker> --container <node> --output /tmp/dashboard-queries.json
```

Repeat for each node. `scripts/test_dashboard_queries.py` extracts the generated peer totals, target shortfalls and
node/host/global alert-scope expressions and checks them with Prometheus `promtool`, including separate populations,
local-root double-counting, overshoot, observed zero and missing data. To use Docker's promtool,
prepare fixtures with `--write-dir /tmp/dashboard-query-tests`, then run
`promtool test rules dashboard.tests.json` with that directory as the working directory inside the
Prometheus image. Neither verification changes the nodes or monitoring data.

## Pool alerts

[`server/prometheus/rules/pool.yml`](server/prometheus/rules/pool.yml) holds the alert rules for a block producer
(KES periods, the rotation driver, forged blocks that were not adopted, sync, peers, stalls, restarts); the server's
Prometheus loads them (`rule_files`) and `server/prometheus/tests/pool.test.yml` tests them (`promtool test rules`). The
forging and KES-period rules select `role="pool"` (see [Runs](#runs)); the node-health rules apply to every node.
Prometheus sends firing alerts to the stack's Alertmanager, and so does Loki's ruler for the operator's log rules
(`ruler.alertmanager_url` in [`server/loki/loki.yaml`](server/loki/loki.yaml); where the rule files go is in
[The operator's own files](#the-operators-own-files)). The Alertmanager routes on `severity` to the receivers in
`server/alertmanager/alertmanager.yml`. That file is the operator's: `deploy.sh` writes it from
[`alertmanager.example.yml`](server/alertmanager/alertmanager.example.yml), which sends nothing, when it is missing, and
never overwrites it; it is not committed. The example shows ntfy webhooks, which
[`ntfy_webhook.py`](server/alertmanager/ntfy_webhook.py) writes with the compact templates of
[`ntfy/`](server/alertmanager/ntfy/) inline and at most 10 alerts a notification; the example says why. The rotation
driver's metrics reach Prometheus through the agent's textfile directory (`TEXTFILE_DIR`). The alert table, the
thresholds and their reasons are in [docs/running/monitoring.md](../../docs/running/monitoring.md).

The absence alerts test against the inventory, [`server/prometheus/rules/inventory.yml`](server/prometheus/rules/inventory.yml):
the nodes and hosts this deployment expects to report, which a reviewed change edits when one is added or taken out of
service ([docs/running/monitoring.md](../../docs/running/monitoring.md), "The inventory"). The stack also watches its
own delivery: Prometheus scrapes the Alertmanager and alerts on its failed notifications, and the always-firing
`MonitoringHeartbeat` is routed in the example to a `heartbeat` receiver for a dead man's switch on another machine,
whose URL the operator supplies (none is in the repository).

## What the agent can reach

The agent observes its host with the host's own authority. Its process runs as root in a container that has the
host's root file system mounted read-only at `/host/root` and shares the host's PID namespace (node exporter and
cAdvisor read the host through them), so it can read **every file on the host, key files included**: on a block
producer the KES and VRF keys, and the cold key if it is online there. It also holds the Docker socket; why the
`:ro` on that mount does not restrict the Docker API is in the threat model's
[boundary B10](../../docs/security/threat-model.md#boundary-register), with what remains unchecked.

**Do not deploy the agent on a block-producer host that holds signing keys unless you accept that.** Whoever can
replace the agent's image or its `config.alloy` has what the agent has. A producer's host
metrics and the rotation driver's textfile can be collected by any other node exporter
([docs/running/monitoring.md](../../docs/running/monitoring.md)).

The images of both compose files are pinned by digest (`image: <name>:<tag>@sha256:...`), so a tag moved at the
registry does not change what a deploy runs; a new version is a new tag and digest together
(`docker buildx imagetools inspect <name>:<tag>`).

## Sending to an OpenTelemetry collector

Optional. With [`agent/compose.otlp.yaml`](agent/compose.otlp.yaml) the agent also sends over OTLP (gRPC) to a
collector outside this stack, for example one that several operators of a network share to compare when each
node adopted a block. What it sends to the monitoring server does not change. [`agent/otlp.alloy`](agent/otlp.alloy)
sends:

- **Log records** of the events whose name matches `OTLP_LOG_EVENTS`, a regular expression (unset or empty:
  `extended`, a block added to the selected chain, with its slot, block number and hash), from the containers whose name
  starts with `scarab-`. The record's time is the node's own `at`, not the time the agent read the line; a line
  without a readable `at` keeps the time Docker recorded for it. `at` records when the node emitted `extended`;
  several records can follow one tip change. A record carries the whole matching line and the
  attributes `host`, `container`, `event`, `job`, `role` when the container has one, and `loki.attribute.labels`.
  - A second reader of the containers' stdout and stderr does the filtering, so no other event goes to the
    collector (connection and peer events carry other operators' addresses); the first reader still sends every
    line to the monitoring server. When first enabled, it also reads the earlier lines Docker has kept.
  - A line without an event name is labelled `text`: an expression that matches `text` exports raw diagnostics.
  - The agent reads the `event` field of the node's JSON lines. For `scarab run`, set `--log-stdout json` and enable
    `Chain.Extended` at `Info`; set `--log-every stdout:Chain.Extended=1` to disable sampling, and check
    `scarab_log_dropped_total{sink="stdout"}` for stdout losses ([logging](../../docs/running/logging.md)).
  - Alloy does not start on an expression it cannot compile, and then sends nothing to the monitoring server
    either.
- **The node metrics** of those containers that carry `scarab.metrics.port`, scraped a second time. The collector
  also receives `up`, the `scrape_*` series, the target's labels, and resource attributes identifying the scrape
  job, address, port and URL scheme.

No host or container metrics are sent, and no traces: the node writes none.

```bash
# in the agent's directory on the worker, with OTLP_ENDPOINT=<collector>:4317 in .env
docker compose -f compose.yaml -f compose.otlp.yaml up -d
```

`OTLP_INSECURE=true` is for a collector reached without TLS. The supplied exporter has no credentials configured.
`deploy.sh agent` rewrites `.env` and starts the agent from `compose.yaml` alone: after each deploy, restore
`OTLP_ENDPOINT` and any `OTLP_INSECURE` and `OTLP_LOG_EVENTS` of your own in `.env`, then run the command above again.

## Deploy

**Before the first deploy that brings `prometheus/scrape.d/`** (#1664) to a server whose `prometheus.yml` has scrape
jobs added by hand: move those jobs into a file of `prometheus/scrape.d/` on the server, under a top-level
`scrape_configs:` ([The operator's own files](#the-operators-own-files)). The running Prometheus does not read that
directory until the deploy has replaced `prometheus.yml`, so the jobs are not doubled meanwhile. `deploy.sh server`
checks this before it copies anything ([`scrape_jobs.py`](scrape_jobs.py)): it reads the server's `prometheus.yml` and
`scrape.d/*.yml`, parses each document whole and compares the exact `scrape_configs[].job_name` values. It refuses
(exit 3) when the server's `prometheus.yml` has a job that neither any version of the repository's `prometheus.yml` nor
`scrape.d/` holds, and stops (exit 4) when a file cannot be read or a document is outside the YAML its reader takes
(block collections, quoted and plain scalars, one-line flow collections of scalars: write the file as below).
It also refuses (exit 5) when a job of the server's `scrape.d/` has the name of one in the repository's
`prometheus.yml` (it added `alertmanager`), since Prometheus would refuse the configuration it is restarted with; that
check runs on a first install too. `DEPLOY_DROP_JOBS=1` skips the check of lost jobs, dropping such jobs of the
server's `prometheus.yml` on purpose; it does not skip reading `scrape.d/` or the check of a job name used twice. A job
of the server's `prometheus.yml` named like one of the repository's is replaced by the repository's, whatever it
scraped: rename a job of your own before the repository takes its name.

From a git checkout (`deploy.sh` ships its tracked files only), with ssh access to the hosts:

```bash
cd ops/monitoring
# the server, published on its VPN address
SSH_OPTS="-i ~/.ssh/<key> -o IdentitiesOnly=yes" \
  ./deploy.sh server root@<server> /srv/scarab-monitoring <server VPN address>
# an agent per worker (Docker Desktop hosts also set UNIX_DISABLED_COLLECTORS)
./deploy.sh agent <user>@<worker> /home/<user>/scarab/monitoring-agent worker-a <server VPN address>
UNIX_DISABLED_COLLECTORS=arp,netdev,netstat,softnet SSH_OPTS="-p 2222" \
  ./deploy.sh agent <user>@<worker> /home/<user>/git/scarab/monitoring-agent worker-b <server VPN address>
```

Rerunning a deploy updates the files, recreates the containers whose definition changed and reloads Prometheus
(restarting it when `prometheus.yml` changed, since that file is mounted on its own); the server's `.env`, data and
the operator's own files below are kept. `loki/loki.yaml` is mounted on its own too, and a deploy does not restart Loki:
after one that changed it, run `docker compose restart loki` in the server's directory. Containers restart with the
host (`restart: unless-stopped`).

To try the server locally: copy `server/.env.example` to `server/.env`, set a password, `mkdir -p
prometheus/scrape.d` and `docker compose up -d` in `server/` (ports on 127.0.0.1).

### The operator's own files

A deployment adds what the repository must not hold: scrape jobs for hosts that run no agent, alert rules and
dashboards of its own, the receivers. `deploy.sh server` copies the repository's `server/` over the server's
directory with `tar`, which replaces a file of the same name and deletes nothing, and never ships these paths:
`.env`, `data/`, `alertmanager/alertmanager.yml` and `prometheus/scrape.d/`.

| What | Where on the server | On a redeploy |
|---|---|---|
| Receivers | `alertmanager/alertmanager.yml` | Never shipped; written from the example only when missing. |
| Scrape jobs | `prometheus/scrape.d/*.yml` | Never shipped; the directory is created empty when missing. `prometheus.yml` appends its files' jobs (`scrape_config_files`). |
| Alert rules | `prometheus/rules/<name>.yml` | Kept if the repository has no file of that name; loaded by `rule_files`. |
| Rule tests | `prometheus/tests/<name>.test.yml` | Kept likewise (run with `promtool test rules`; not loaded). |
| Dashboards | `grafana/dashboards/<name>.json` | Kept likewise; Grafana provisions them with the stack's own. |
| Log alert rules | `data/loki/rules/fake/<name>.yml` | Never shipped (under `data/`). Loki's ruler loads them (`fake` is the tenant when authentication is off) and sends their alerts to the Alertmanager. |

A file in `scrape.d/` holds a top-level `scrape_configs:` list, as `prometheus.yml` does:

```yaml
scrape_configs:
  - job_name: my-exporter
    static_configs:
      - targets: ["<address>:<port>"]
        labels: {host: <host>}
```

The naming rule, since a deploy overwrites whatever shares a name with a file of the repository's:

- a private rule, test or dashboard file takes a name no file under `ops/monitoring/server/` has (`git ls-files`), for
  example with a prefix of the deployment's own, and a dashboard a `uid` no committed dashboard uses;
- a job name is unique across `prometheus.yml` and every `scrape.d/` file (Prometheus refuses a duplicate);
- a backup kept in `scrape.d/` or `rules/` does not end in `.yml`, nor one in `grafana/dashboards/` in `.json`, or it is
  loaded beside the file it backs up.

A file the repository deletes stays on the server until removed there, and a dashboard whose file is removed stays
in Grafana (the provider sets `disableDeletion: true`) until it is deleted in Grafana as well.

After changing a scrape job or a rule file, check the configuration with `promtool check config` in the
`prom/prometheus` image, with `scrape.d/` and `rules/` mounted where the compose file mounts them, then reload
Prometheus in the server's directory: `docker compose exec -T prometheus kill -HUP 1` (not `docker kill --signal`,
which cancels the restart policy for the container's next exit). That reload is Prometheus's only. A changed
`alertmanager.yml` needs Alertmanager's own, after `amtool check-config` in the `prom/alertmanager` image:
`docker compose exec -T alertmanager kill -HUP 1`; the file is mounted on its own, so one replaced rather than edited in
place needs `docker compose restart alertmanager`. A dashboard needs nothing: Grafana reads its directory.

These files name the deployment's own hosts, so they belong in a repository of the operator's, not this one; keep
them versioned there with a check that compares them with what is on the server. The inventory
(`prometheus/rules/inventory.yml`) is the exception: it is tracked, as the absence alerts of this project's deployment
depend on it, and a deploy ships it like any rule file; another deployment replaces its entries in its own checkout.

## Runs

Name run containers `scarab-<something>`; nothing else is needed for their logs. For the node's
metrics, give the container the label and the node the listener (only `/metrics` is served there;
see [docs/running/metrics.md](../../docs/running/metrics.md)):

```bash
docker run --name scarab-<run> --label scarab.metrics.port=12798 ... \
  ... follow --metrics-listen 0.0.0.0:12798 ...
```

A long-lived node also declares its role with `--label scarab.role=<role>`; the agent turns it into the series
label `role`. A producer uses `scarab.role=pool`, which the forging and KES-period alerts select. Any node with a role
is watched by `PoolNodeMetricsMissing`, which fires when its series stop arriving (the container is gone or lost its
labels), the case `PoolNodeDown` cannot see: for as long as the node is in the inventory, and for 7 days if it is
not. A node with a role that the inventory does not list fires `NodeNotInInventory`: add a long-lived node's entry
there (host, container, role) when it starts. Short runs leave the label off.

The port is not published. The agent runs on Docker's default bridge, like the runs, and reaches the
port on the container's bridge address. The "Node metrics" row of the dashboard reads these series.
