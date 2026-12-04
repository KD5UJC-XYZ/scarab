<!-- SPDX-License-Identifier: Apache-2.0 -->
# A local devnet with Docker Compose

Part of [Running the node and the devnet scenarios](../running.md).

This is the newcomer's devnet ([#1630](https://github.com/KD5UJC-XYZ/scarab/issues/1630)): a local Cardano
network in which Scarab produces every block alone, made and run from published images only. Nothing is built, and
nothing but Docker is installed. Each release is to publish the file as a Compose package
([releases.md](../design/releases.md#the-devnet-compose-package-added-2026-12-04)); until then, run it from a
checkout:

```sh
docker compose -f docker/devnet/compose.yaml up        # Ctrl-C stops it
```

It needs Docker with Docker Compose 2.34.0 or later, the minimum the published package names. The Scarab image is
built for linux/amd64 only; on Apple silicon Docker runs it under emulation, which is slower. The official
`cardano-node` image is built for both platforms.
[The devnet scenarios](devnet.md) are a different thing: the test harness, which builds the node from source and
runs it beside Haskell pools.

## What it runs

| Service | Image | What it does |
|---|---|---|
| `genesis` | official `cardano-node` 11.1.3 | runs once per `up`: makes the network in the volume, then prints a banner with the faucet's address and how to run `cardano-cli` |
| `scarab` | the Scarab release image | the node: starts once `genesis` has ended without error, forges every block with pool 1's keys, no peer; its node-to-node port is published on `127.0.0.1:3001` |
| `cli` | official `cardano-node` 11.1.3 | idles, for `docker exec ... cardano-cli`, with `CARDANO_NODE_SOCKET_PATH` and `CARDANO_NODE_NETWORK_ID=42` set |

Both images are pinned by digest in the file. Everything lives in one named volume (`scarab-devnet_devnet`), mounted
at `/devnet` in each container; the file mounts nothing from the host. Scarab's log follows the banner, with a
`forged` event for each block.

## Using it

From a second terminal:

```sh
docker exec scarab-devnet-cli-1 cardano-cli conway query tip
docker exec scarab-devnet-cli-1 sh -c 'cardano-cli conway query utxo --address "$(cat faucet/payment.addr)"'
docker cp scarab-devnet-cli-1:/devnet/faucet ./faucet     # the faucet's keys, for a wallet or a script
```

The node's socket, `/devnet/node.socket`, appears a few seconds after the banner, once the node has started. A tool
that speaks node-to-client (Ogmios, an indexer) runs in a container that mounts the volume to reach it; another
node connects to port 3001, which speaks node-to-node. The keys are for this local network only, and new ones are
made with every devnet.

## Stopping, keeping and removing

- Ctrl-C stops every service. The node has 120 seconds to write its snapshot before Docker kills it.
- The next `up` throws the devnet away and makes a new one.
- `SCARAB_DEVNET_KEEP=1 docker compose -f docker/devnet/compose.yaml up` resumes the devnet in the volume instead.
  That works only if the node resumes within 3k/f slots (180 slots, 3 minutes) of the chain's last block. Since the
  node forges a block every slot while it runs, that means a stop of less than about 3 minutes. Later, neither
  Scarab nor cardano-node 11.1.3 forges on that chain again: both log that they have no ledger view for the slot
  (`noLedgerView`, `TraceNoLedgerView`), since the ledger view is forecast at most that far past the tip. Make a new
  devnet then.
- A second `up` while the node runs leaves the devnet as it is.
- `docker compose -f docker/devnet/compose.yaml down -v` removes the containers and the volume.

The KES key lasts 129600 × 60 slots, about 90 days from the devnet's start; the banner gives the date.

## The network

`genesis` runs the call `cardano-testnet` 11.1.3 makes inside `create-env`: `cardano-cli conway genesis
create-testnet-data`, from the official image, with one pool, three UTxO keys, three stake delegators and three
DReps, and a start time 15 seconds ahead. It passes the specification files `cardano-testnet` writes for
`create-env --num-pool-nodes 1 --testnet-magic 42 --slot-length 1 --active-slots-coeff 1.0 --epoch-length 600`,
and uses the node configuration and topology `create-env` writes, with one change: k.

| | |
|---|---|
| Network magic | 42 |
| Eras | Conway from the start (every `Test<Era>HardForkAtEpoch` at 0) |
| Slot | 1 s |
| f (active slots coefficient) | 1.0: the one pool leads every slot |
| Epoch | 600 slots (10 minutes) |
| k (security parameter) | 60, which is epoch length × f / 10; `cardano-testnet` sets 5 |
| KES | 129600 slots a period, 60 evolutions |
| Faucet | UTxO key 1, 15,000,003 test ADA, copied to `/devnet/faucet/` as `payment.skey`, `payment.vkey` and `payment.addr` |

The node's own copies of the pool's keys are in `/devnet/keys`, owned by the image's user (uid 10001). The VRF key and
the operational certificate are mode 0400. The KES key is mode 0600, since the node writes the evolved key back.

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
docker compose -f docker/devnet/compose.yaml -f mine.yaml up
```

The release image's recipe is `docker/candidate.Dockerfile` over the node's assembly JAR
(`bash scripts/sbtw node/assembly`).
`python3 scripts/devnet_compose_check.py --build --project mine --keep-image` builds that image from the checkout
(in the JDK image, as [CONTRIBUTING.md](../../CONTRIBUTING.md#build-docker-or-the-nix-shell) builds), checks the
devnet with it, and keeps it as `scarab-devnet-check:mine`.

## The check

`scripts/devnet_compose_check.py` runs the file as a newcomer does, under a project name of its own and on another
port (its docstring gives every step). It checks the following:

- `genesis` makes a devnet, and the node forges.
- The faucet holds a UTxO, and a transfer from its key, made with `cardano-cli`, pays its payee.
- A second `up` leaves the running devnet alone.
- The node stops as a SIGTERM ends it.
- `SCARAB_DEVNET_KEEP=1` resumes the devnet, and a plain `up` makes a new one.
- `down -v` leaves no container or volume.

`.github/workflows/devnet-compose.yml` runs it with an image of the commit, built by the release recipe. It runs on a
pull request that changes the file, the image recipe, the launcher or the check, every night, by hand, and on version
tags.

## When the reference is re-pinned

The file follows the default reference build. On a re-pin, update both image digests, and take the four
specification files again from the new `cardano-testnet`. They are written in a temporary directory and removed, so
run `create-env` with the parameters above and `CARDANO_CLI` set to a script that copies each `--spec-<era>` file
before it runs the real `cardano-cli`. Then set k as above. Take the node configuration and the topology from the
same `create-env` output. Then run the check.
