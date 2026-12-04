<!-- SPDX-License-Identifier: Apache-2.0 -->
# A local devnet with Docker Compose

Part of [Running the node and the devnet scenarios](../running.md).

This is the newcomer's devnet ([#1630](https://github.com/KD5UJC-XYZ/scarab/issues/1630)): a local Cardano
network made and run from published images only. Nothing is built, and nothing but Docker is installed. It comes as
two Compose files, each standing alone: one in which Scarab produces every block alone, and a cluster in which Scarab
is one pool of three, beside two cardano-node pools.

## From a release

From the first release that publishes it, each release publishes both files as a Compose package,
`ghcr.io/kd5ujc-xyz/scarab-devnet` ([releases.md](../design/releases.md#the-devnet-compose-package-added-2026-12-04)),
and nothing needs a checkout:

```sh
docker compose -f oci://ghcr.io/kd5ujc-xyz/scarab-devnet:alpha up            # Scarab alone
docker compose -f oci://ghcr.io/kd5ujc-xyz/scarab-devnet:alpha-cluster up    # the cluster
```

- **Tags:** `<version>` and `<version>-cluster` name one release's files, and `alpha` and `alpha-cluster` the latest
  alpha release's. Each artifact pins its release's Scarab image and the official `cardano-node` image by digest.
- **Commands:** the commands below take the same `-f oci://...`, such as `down -v`.
- **Older Compose:** running from the registry needs Docker Compose 2.34.0 or later. For an older Compose, from
  2.23.1 (the first that takes a config's content in the file), the release attaches each file as an asset
  (`scarab-devnet-<version>.yaml`, `scarab-devnet-<version>-cluster.yaml`). Download one, then
  `docker compose -f scarab-devnet-<version>.yaml up`.
- **Signatures:** the artifacts are signed as the image is. The release notes give the `cosign verify` command.

## From a checkout

Until a release publishes the package, or to run the files as they are on a branch:

```sh
docker compose -f docker/devnet/compose.yaml up        # Scarab produces every block alone
docker compose -f docker/devnet/cluster.yaml up        # Scarab is one pool of three, beside two cardano-node pools
```

Ctrl-C stops either.

They need Docker with Docker Compose 2.34.0 or later, the minimum the published package names. The Scarab image is
built for linux/amd64 only; on Apple silicon Docker runs it under emulation, which is slower. The official
`cardano-node` image is built for both platforms. Both files publish Scarab's node-to-node port on `127.0.0.1:3001`,
so only one of them runs at a time.
[The devnet scenarios](devnet.md) are a different thing: the test harness, which builds the node from source and
runs it beside Haskell pools.

## What they run

| Service | Image | What it does |
|---|---|---|
| `genesis` | official `cardano-node` 11.1.3 | runs once per `up`: makes the network in the volume, then prints a banner with the faucet's address and how to run `cardano-cli` |
| `scarab` | the Scarab release image | the node: starts once `genesis` has ended without error and forges with pool 1's keys; alone, with no peer, or in the cluster with pools 2 and 3 as its peers; its node-to-node port is published on `127.0.0.1:3001` |
| `pool2`, `pool3` (cluster only) | official `cardano-node` 11.1.3 | `cardano-node run` with pool 2's or pool 3's keys; each has the other pool and Scarab as its peers |
| `cli` | official `cardano-node` 11.1.3 | idles, for `docker exec ... cardano-cli`, with `CARDANO_NODE_SOCKET_PATH` (Scarab's socket) and `CARDANO_NODE_NETWORK_ID=42` set |

Every image is pinned by digest in the files. Everything lives in one named volume (`scarab-devnet_devnet`, or
`scarab-devnet-cluster_devnet`), mounted at `/devnet` in each container; the files mount nothing from the host.
Scarab's log follows the banner, with a `forged` event for each block it makes; in the cluster the pools' logs are
interleaved with it.

## Using it

From a second terminal, with the single node (in the cluster, the container is `scarab-devnet-cluster-cli-1`):

```sh
docker exec scarab-devnet-cli-1 cardano-cli conway query tip
docker exec scarab-devnet-cli-1 sh -c 'cardano-cli conway query utxo --address "$(cat faucet/payment.addr)"'
docker cp scarab-devnet-cli-1:/devnet/faucet ./faucet     # the faucet's keys, for a wallet or a script
```

Scarab's socket, `/devnet/node.socket`, appears a few seconds after the banner, once the node has started. In the
cluster the pools' sockets are `/devnet/pool2/node.socket` and `/devnet/pool3/node.socket`. To ask a cardano-node
pool instead of Scarab, add `--socket-path /devnet/pool2/node.socket`. A tool that speaks node-to-client (Ogmios, an
indexer) runs in a container that mounts the volume and runs as root, as the `cli` container does, to reach a
socket; the pools' directories are root's, mode 0700. Another node connects to port 3001, which
speaks node-to-node. The keys are for this local network only, and new ones are made with every devnet.

## Stopping, keeping and removing

- Ctrl-C stops every service. Scarab has 120 seconds to write its snapshot before Docker kills it, and a cardano-node
  pool 60.
- The next `up` throws the devnet away and makes a new one.
- `SCARAB_DEVNET_KEEP=1 docker compose -f docker/devnet/compose.yaml up` resumes the devnet in the volume instead
  (the same with `cluster.yaml`).
  - That works only if the nodes resume within 3k/f slots of the chain's last block. That is 180 slots, 3 minutes,
    in both files: k 60 and f 1.0 alone, k 24 and f 0.4 in the cluster.
  - Since the nodes forge a block every slot or few while they run, that means a stop of less than about 3 minutes.
  - After a longer stop, neither Scarab nor cardano-node 11.1.3 forges on that chain again. Both log that they have
    no ledger view for the slot (`noLedgerView`, `TraceNoLedgerView`), since the ledger view is forecast at most that
    far past the tip. Make a new devnet then.
- A second `up` while the nodes run leaves the devnet as it is.
- `docker compose -f docker/devnet/compose.yaml down -v` (or `cluster.yaml`) removes the containers and the volume.

The KES keys last 129600 × 60 slots, about 90 days from the devnet's start; the banner gives the date.

## The network

`genesis` runs the call `cardano-testnet` 11.1.3 makes inside `create-env`, from the official image:
`cardano-cli conway genesis create-testnet-data`.
- It makes one pool, or three in the cluster, with three UTxO keys, three stake delegators and three DReps, and a
  start time 15 seconds ahead.
- It passes the specification files `cardano-testnet` writes for `create-env --num-pool-nodes 1 --testnet-magic 42
  --slot-length 1 --active-slots-coeff 1.0 --epoch-length 600`. In the cluster, the run is `--num-pool-nodes 3` with
  `--active-slots-coeff 0.4`.
- It uses the node configuration `create-env` writes, and in the single node its topology, with one change: k.

| | Alone (`compose.yaml`) | Cluster (`cluster.yaml`) |
|---|---|---|
| Network magic | 42 | 42 |
| Eras | Conway from the start (every `Test<Era>HardForkAtEpoch` at 0) | the same |
| Pools | 1: Scarab | 3, with equal stake: Scarab (pool 1), and cardano-node 11.1.3 (pools 2 and 3) |
| Slot | 1 s | 1 s |
| f (active slots coefficient) | 1.0: the one pool leads every slot | 0.4: a block about every 2.5 slots, and fewer slots led by two pools at once |
| Epoch | 600 slots (10 minutes) | 600 slots |
| k (security parameter) | 60, which is epoch length × f / 10; `cardano-testnet` sets 5 | 24, by the same rule |
| KES | 129600 slots a period, 60 evolutions | the same |
| Faucet | UTxO key 1, 15,000,003 test ADA, copied to `/devnet/faucet/` as `payment.skey`, `payment.vkey` and `payment.addr` | the same |

Scarab's own copies of pool 1's keys are in `/devnet/keys`, owned by the image's user (uid 10001). The VRF key and the
operational certificate are mode 0400. The KES key is mode 0600, since the node writes the evolved key back.

In the cluster:
- Each pool's keys are in `/devnet/pool<n>/keys`, mode 0400, owned by root, as the official image runs.
- Each pool's topology is one local-root group of the other two nodes by their service names, in the shape
  `create-env` writes for its nodes. Scarab takes `--peer pool2:3001 --peer pool3:3001`.
- The three nodes start together once `genesis` has ended, so each name is on the Compose network before the others
  look it up.
- Two pools sometimes lead the same slot, and only one of their blocks stays on the chain. A transaction in the
  losing block may then be gone: a node drops the transactions of a block of its own from its mempool once it has
  applied the block, as cardano-node does, and none comes back with a rollback. A transaction that does not appear
  is submitted again, as a wallet does.
- cardano-node reads `/proc/self/io` for its resource statistics and stops on a kernel without it (WSL 6.18.54.1).
  There, and only there, `genesis` sets `TraceOptionResourceFrequency` to 0 in the configuration, as the devnet
  scenarios do.

## Your own build of Scarab

A second Compose file names another image for the `scarab` service, and nothing else changes:

```yaml
# mine.yaml
services:
  scarab:
    image: scarab-devnet-check:mine
    pull_policy: never
```

```sh
docker compose -f docker/devnet/compose.yaml -f mine.yaml up      # or cluster.yaml
```

The release image's recipe is `docker/candidate.Dockerfile` over the node's assembly JAR
(`bash scripts/sbtw node/assembly`).
`python3 scripts/devnet_compose_check.py --build --project mine --keep-image` builds that image from the checkout
(in the JDK image, as [CONTRIBUTING.md](../../CONTRIBUTING.md#build-docker-or-the-nix-shell) builds), checks both
devnets with it, and keeps it as `scarab-devnet-check:mine`.

## The check

`scripts/devnet_compose_check.py` runs each file as a newcomer does, under a project name of its own and on another
port (its docstring gives every step; `--file single` or `--file cluster` runs one). It checks the following:

- `genesis` makes a devnet, and Scarab forges.
- In the cluster, each cardano-node pool's chain holds a block Scarab forged, and Scarab's chain a block of each
  pool. A pool is in a node's operational certificate counters (`query protocol-state`) only once one of its blocks
  is on that node's chain.
- The faucet holds a UTxO, and a transfer from its key, made with `cardano-cli` through Scarab's socket, pays its
  payee, as every node's socket shows.
- A second `up` leaves the running devnet alone.
- Scarab stops as a SIGTERM ends it, and in the cluster the pools end with status 0.
- `SCARAB_DEVNET_KEEP=1` resumes the devnet: every node's tip grows and still holds the transfer's output. A plain
  `up` makes a new one.
- `down -v` leaves no container or volume.

`.github/workflows/devnet-compose.yml` runs it on both files with an image of the commit, built once by the release
recipe. It runs on a pull request that changes the files, the image recipe, the launcher or the check, every night,
by hand, and on version tags.

With `--oci <file>=oci://<repository>@<digest>` it runs a published artifact instead, with the images it pins, as
a release's retrieval check does ([releases.md](../design/releases.md#the-devnet-compose-package-added-2026-12-04)).

## When the reference is re-pinned

The files follow the default reference build. On a re-pin:
- Update the image digests in both files.
- Take the four specification files again from the new `cardano-testnet`, for each file's `create-env` parameters
  above. They are written in a temporary directory and removed, so run `create-env` with `CARDANO_CLI` set to a script
  that copies each `--spec-<era>` file before it runs the real `cardano-cli`. Then set k as above.
- Take the node configuration, and the single node's topology, from the same `create-env` output. The cluster's
  topologies keep `create-env`'s shape, with the service names as addresses.
- Then run the check.
