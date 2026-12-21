# Post-quantum prototype monitoring

Open **Scarab PQ prototype** (UID `scarab-pq`, folder "Scarab PQ prototype") and select one or more **Nodes**. It shows the nodes of the post-quantum devnet (`environment="quantum-dingo"`) side by side, a Scarab node and a Dingo node each from its own metrics:

| Row | What it shows |
|---|---|
| Sizes | Scarab's header size by form (number of header-body fields, and whether the operational certificate's authority is signed, introduced or reused), block body, block and mempool transaction sizes; Dingo's forged block size and transaction rate |
| Validation time and its parts | Scarab's block application time, its header checks by the work they did (verified or reused) and the verification per applied block, a block's time from validation to commit, and the post-quantum library by operation: time per call, calls, share of the library's time (the VRF's among them) and the library's time beside the process's CPU time; Dingo's block stages |
| Resources | CPU, memory, disk and network of the `qd-*` containers (cAdvisor), and what each process reports of itself |
| Chain following | Both tips and their difference, each node's distance from its peer's tip, reconnections, ChainSync and BlockFetch times, forks |
| Propagation | Slot start to BlockFetch delivery, to arrival at validation and to adoption (quantiles, and the share within 1, 3 and 5 s) |
| Producer | Leader slots and their outcomes, the schedule, forging and adoption time, KES periods, and the cost of KES signing, KES evolution and VRF proving |
| Dingo beside Scarab (same host) | The quantities both implementations export, one panel each, titled "Both": distance from the highest tip, growth of the tip, fork switches, slot start to adoption and to BlockFetch delivery (quantiles and shares), connections by the side that opened them, peers known, established and active, CPU and memory of the process and of its container, heap, time in garbage collection pauses, and each container's network and block IO. Where the two define a quantity differently (header verification, block application and commit) or only one exports it (connections by use) a "Scarab" panel and a "Dingo" panel stand side by side. Each description says what each series measures |

A panel is empty for a node that does not export its metric. The last row selects a node's container by the node's name, so it expects the container of node `<name>` to be `qd-<name>`. A Dingo node that forges nothing exports no block or header size, so the sizes have no pair. The Scarab names are in [docs/running/metrics.md](../../../docs/running/metrics.md); the Dingo names are listed in `build_dashboard.py` (`DINGO`).

## Run the collector on the devnet's host

The collector is a Grafana Alloy instance of its own, apart from the [agent](../README.md). It scrapes the nodes' `/metrics` every 10 s, reads the resources and the Docker logs of the containers named `qd-*`, and pushes to the monitoring server.

The nodes must serve their metrics where another container can reach them:

- Scarab: `--metrics-listen 0.0.0.0:12798`.
- Dingo: the environment variable `DINGO_METRICS_BIND_ADDR=0.0.0.0` (it binds 127.0.0.1 by default), and `--metrics-port` when the port is not 12798.

Do not give a `qd-*` container the labels `scarab.metrics.port` or `scarab.role`: they are the agent's.

1. Copy `collector.alloy`, `compose.yaml` and `.env.example` to a directory on the host.
2. Copy `.env.example` to `.env`. Set `PQ_HOST` (the `instance` label), the two push URLs of the monitoring server (`http://monitor-host:9090/api/v1/write`, `http://monitor-host:3100/loki/api/v1/push`) and `PQ_DOCKER_NETWORK`, the Docker network the `qd-*` containers are on. The collector joins that network, so no port is published.
3. Write `targets.json` beside them from `targets.example.json`: one entry per node, with its address on that network, the `node` name the dashboard shows, and `implementation` (`scarab` or `dingo`). The collector reads the file again when it changes, so a replaced node needs no restart.
4. `docker compose up -d`. Check `up{environment="quantum-dingo"}` in Prometheus and `{environment="quantum-dingo"}` in Loki.

### A host where cAdvisor sees no container

On Docker Desktop the collector's cgroup tree is the distribution's, not the containers', and cAdvisor gives no `container_*` series. There, set `PQ_CONTAINER_SOURCE=docker-stats` in `.env`, copy `docker_stats_exporter.py` beside `compose.yaml`, and start with `docker compose --profile docker-stats up -d`. The exporter reads the Docker API (`/containers/<id>/stats`) for the containers named `qd-*` and serves the metric names the dashboard reads, under the same labels; it holds the Docker socket, sends only GET requests, and only the collector can reach it. The collector takes one source, the one named, so no series arrives twice.

What differs from cAdvisor: a container that shares another's network namespace has no network series; `container_fs_usage_bytes` is the writable layer only, read at most once a minute.

When the nodes' ports are published to the host's loopback instead, replace `networks: [devnet]` and the `networks:` section in `compose.yaml` by `network_mode: host`, and name `127.0.0.1:<port>` in `targets.json`.

The collector holds the Docker socket and reads `/var/lib/docker`, which holds the containers' file systems and volumes, key files in them included ([What the agent can reach](../README.md#what-the-agent-can-reach)).

## What keeps these series out of the other dashboards and alerts

- Every series and stream carries `environment="quantum-dingo"` and `job="pq-prototype"`, and none carries `host` or `role`. The general dashboards select `host=~"$host"` in every query and fill `$host` from the `host` label; the pool rules select `role="pool"` or `job="scarab"`.
- Three pool rules read a metric name without any matcher. The collector does not send `cardano_node_metrics_peerSelection_Hot_int` and `scarab_follower_stalled` (PoolNoHotPeers, PoolFollowerStalled). It sends `scarab_peer_tip_slot` with `container="pq-peer-tip"`, a value no slot series has, so PoolBehindPeers, which pairs the two on `(host, container)`, finds no pair.
- A general dashboard whose `$host` has no value at all sends `host=~""`, which matches every series without a `host` label, these among them.
- The agent takes the logs of every container whose name contains `scarab-`, `qd-scarab-follower` among them, when it runs on the same host. Name the container without `scarab-` (for example `qd-follower`), or run no agent there.

A pool rule or a general query added later that reads a node metric without a matcher needs the same treatment here; `scripts/tests/test_dashboard_pq.py` fails when a rule does.

## Install the dashboard on the server

`deploy.sh server` ships the dashboard (`server/grafana/provisioning/dashboards-pq/scarab-pq.json`) and its provider (`server/grafana/provisioning/dashboards/pq.yaml`) with the rest of `server/`; both are under the directory Grafana already mounts, so `compose.yaml` does not change and no container is recreated. Grafana reads a new provider when it starts or when its provisioning is reloaded, so after the first deploy run one of these in the server's directory:

```sh
curl -fsS -X POST -u admin:<password> http://monitor-host:3000/api/admin/provisioning/dashboards/reload
docker compose restart grafana
```

After that Grafana reads a changed `scarab-pq.json` by itself.

## Regenerate and verify

```sh
python3 ops/monitoring/pq/build_dashboard.py
python3 -m unittest scripts.tests.test_dashboard_pq -v
```
