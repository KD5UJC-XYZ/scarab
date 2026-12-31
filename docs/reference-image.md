# Reference image

**Status: Current recipe for the pinned reference release.** Updating that release requires
new checksum pins and evidence; the commands below do not select the latest release.

The devnet scenarios in [running.md](running.md) compare the Scala node against the official Haskell
`cardano-node`. `scripts/prepare_reference_image.py` builds the local image
`cardano-reference-11.1.3:local` from the official release archive. It needs local Linux
Docker and Python 3 and installs nothing. By default it downloads nothing; `--download` (used by the
nightly end-to-end workflow) fetches the pinned URL and verifies it before use.

## Prepare once

Download the exact
[official archive](https://github.com/IntersectMBO/cardano-node/releases/download/11.1.3/cardano-node-11.1.3-linux-amd64.tar.gz)
outside the checkout.

- Size: 233694227 bytes
- SHA-256: `530fb99986fbdccc46f9ee0dd86cabb1393b015feac9173cb731d89fa748365f`, also listed in the
  [official checksum manifest](https://github.com/IntersectMBO/cardano-node/releases/download/11.1.3/cardano-node-11.1.3-sha256sums.txt)
- Release source revision: `938cba990357ae7c4b7f95c8f75dd9d31174bbeb`
- Component versions: node 11.1.3, CLI 11.2.3.0, testnet 11.1.1 (its version output calls itself
  `cardano-node` and has a zero git stamp). Testnet links API 11.6.0.0 and CLI 11.2.3.0.

The digest-pinned official base image must already be in the local Docker cache:

```sh
docker pull ghcr.io/intersectmbo/cardano-node@sha256:b863d5751bf691588995a8e12509057076e207270db65e88bb16bd543aaa9347
python3 scripts/prepare_reference_image.py /absolute/path/cardano-node-11.1.3-linux-amd64.tar.gz
```

Or let the script fetch and verify the archive (HTTPS only; the file is renamed into place only after
the size and SHA-256 match, and a present verified file is reused):

```sh
python3 scripts/prepare_reference_image.py --download --pull-base
```

`--download-dir` sets the location (default `${SCARAB_DATA_DIR:-/tmp/scarab}/release`) and
`--pull-base` pulls the digest-pinned base image first.

An optional `--tag` changes the image name (default `cardano-reference-<release>:local`, so
`cardano-reference-11.1.3:local`).

## The 11.2 line: cardano-node 11.2.4

`--release 11.2.4` builds `cardano-reference-11.2.4:local` from the release the `11.2` reference build is pinned
at, the newest release of the 11.2 line, as the
[ADR 0001 amendment of 2026-12-15](adr/0001-haskell-node-as-reference.md#amendment-2026-12-15-the-112-line-moves-to-cardano-node-1124)
says. The scenarios still run `cardano-reference-11.1.3:local` by default, and the nightly workflows build only that
one.

- [Official archive](https://github.com/IntersectMBO/cardano-node/releases/download/11.2.4/cardano-node-11.2.4-linux-amd64.tar.gz)
- Size: 249626569 bytes
- SHA-256: `fb69ec27ecf7ccaa9b44cdc0d4b3cc1e1a97898947b649a451faa9cd48ed5540`, also listed in the
  [official checksum manifest](https://github.com/IntersectMBO/cardano-node/releases/download/11.2.4/cardano-node-11.2.4-sha256sums.txt)
- Release source revision: `206291115de9cc2c6661827e60748468062f421b`
- Component versions: node 11.2.4, CLI 11.7.0.0, testnet 11.4.0 (its version output calls itself
  `cardano-node` and has a zero git stamp; it links API 11.12.0.0).
- The pinned base image is the same as 11.1.3's, and the same checks apply.
- The image's `db-analyser` is therefore 11.1.3's. `--release 11.2.4 --analyser <directory>` builds no image and
  writes the one of the 11.2.4 archive to `<directory>/db-analyser`, for
  [the ledger state comparison](running/oracle.md).

```sh
python3 scripts/prepare_reference_image.py --release 11.2.4 /absolute/path/cardano-node-11.2.4-linux-amd64.tar.gz
python3 scripts/prepare_reference_image.py --release 11.2.4 --download --pull-base
```

`--release 11.2.1` still builds the line's earlier release, which the `11.2` build was pinned at until
2026-12-15:

- [Official archive](https://github.com/IntersectMBO/cardano-node/releases/download/11.2.1/cardano-node-11.2.1-linux-amd64.tar.gz)
- Size: 249149875 bytes
- SHA-256: `88276ed753f460ee876c03c305ad68de9e4a16945f7c741e08130bf296791174`, also listed in the
  [official checksum manifest](https://github.com/IntersectMBO/cardano-node/releases/download/11.2.1/cardano-node-11.2.1-sha256sums.txt)
- Release source revision: `90bc1cd9380a78a63091ff673f8c5693152c8f60`
- Component versions: node 11.2.1, CLI 11.7.0.0, testnet 11.2.1 (its version output calls itself
  `cardano-node` and has a zero git stamp; it links API 11.12.0.0).

```sh
python3 scripts/prepare_reference_image.py --release 11.2.1 /absolute/path/cardano-node-11.2.1-linux-amd64.tar.gz
python3 scripts/prepare_reference_image.py --release 11.2.1 --download --pull-base
```

`cardano-testnet create-env` of 11.2.1 writes its `configuration.yaml` in the cardano-config
envelope (`$schema`, `Configuration`), which cardano-node 11.1.3 does not read, and Scarab reads only under
`--reference-build 11.2` and only from `--config`; the flat
form that 11.1.3's `create-env` writes is still read by cardano-node 11.2.1, as its release notes
say. So the devnet runs 11.2.1 pools with the 11.1.3 image's tools:
`python3 scripts/devnet.py --name <yours> up --node-image cardano-reference-11.2.1:local` runs every
pool on 11.2.1's `cardano-node`, and `--node-image 2=cardano-reference-11.2.1:local` only pool 2,
beside two 11.1.3 pools. Genesis, configuration and `cardano-testnet` stay 11.1.3's, and so does the `cardano-cli`
that `cardano-testnet` runs itself (`CARDANO_CLI`). A `cardano-cli` on the container's `PATH` that reads an 11.2.1
pool's socket (`--socket-path`, `CARDANO_NODE_SOCKET_PATH`, or the pool behind a proxy socket) runs 11.2.1's,
copied from the same image, so the scenarios read a pool with the tools of its own release; any other runs 11.1.3's.
`up` prints and keeps (`nodes.json`) the version of each pool's node. `pool`, `kes-rotate` and
`dynamic-forging` take the same option for their two Haskell pools (`--node-image cardano-reference-11.2.1:local`
for both, `N=` for one; the pool whose keys the Scala node holds runs no Haskell node), so Scarab forges among
11.2.1 pools; `pool-summary.json` names each pool's release under `nodes`. Until the scenarios' queries took the pool's own
`cardano-cli` (#1742), the scenario's ledger checks and its leadership oracle read an 11.2.1 observer with 11.1.3's:
its `query ledger-state` returned no JSON, so the blocks-made count and the ledger comparisons failed; and, apart from the tools,
`DebugNewEpochState` differed from the Scala node's in every sample, the `11.1` build's state not being 11.2.1's. What
such a run shows is the block path: the pools' logs (`AddedToCurrentChain` of the Scala node's blocks, and no refusal)
and the whole UTxO ([#1002](https://github.com/KD5UJC-XYZ/scarab/issues/1002#issuecomment-7692609447)).

## The 12.0 build: cardano-node 12.0.1 and 12.0.0

`--release 12.0.1` builds `cardano-reference-12.0.1:local` from the release that the `12.0` reference build
mirrors ([#1979](https://github.com/KD5UJC-XYZ/scarab/issues/1979)), as the
[ADR 0001 amendment of 2026-12-30](adr/0001-haskell-node-as-reference.md#amendment-2026-12-30-the-120-line-moves-to-cardano-node-1201)
says. No scenario or workflow uses this image by default. Upstream
publishes the release as a pre-release.

- [Official archive](https://github.com/IntersectMBO/cardano-node/releases/download/12.0.1/cardano-node-12.0.1-linux-amd64.tar.gz)
- Size: 266467673 bytes
- SHA-256: `8002969e54f19a620c94f31ae55d3d8d11a2de7c708500fdbb5dbd8d0ba2cce6`, also listed in the
  [official checksum manifest](https://github.com/IntersectMBO/cardano-node/releases/download/12.0.1/cardano-node-12.0.1-sha256sums.txt)
- Release source revision: `3d11801b2dbec354dfcd66943981f553a6b0093b`
- Component versions: node 12.0.1, CLI 12.0.0.0, testnet 12.0.0 (its version output calls itself
  `cardano-node` and has a zero git stamp; it links API 12.0.0.0).
- The pinned base image is the same as 11.1.3's, and the same checks apply.
- The image's `db-analyser` is 11.1.3's here too. `--release 12.0.1 --analyser <directory>` writes the one of the
  12.0.1 archive to `<directory>/db-analyser` and builds no image.

```sh
python3 scripts/prepare_reference_image.py --release 12.0.1 /absolute/path/cardano-node-12.0.1-linux-amd64.tar.gz
python3 scripts/prepare_reference_image.py --release 12.0.1 --download --pull-base
```

Its pools run as those of 11.2.4 do, with the 11.1.3 image's tools:
`python3 scripts/devnet.py --name <yours> up --node-image cardano-reference-12.0.1:local`, and `soak`, `ntc` and
`pool` with the same option, which chooses the reference nodes' image only: the build the Scala node runs as is
`--reference-build` (`12.0` beside this image). cardano-node 12.0.1 always reads the Dijkstra genesis its configuration names, and
the file that 11.1.3's `create-env` writes lacks a field of it, so with a pool of 12.0.1 the devnet takes that one
file from the 12.0.1 image's own `create-env`. It also drops `ExperimentalProtocolsEnabled` from the configuration
of every node: with that key an 11.x node and a 12.0.1 node refuse each other at the handshake. The chain is in
Conway at the version the 11.1.3 genesis starts in.

For Dijkstra and Leios, `python3 scripts/devnet.py --name <yours> leios-traffic --follow --node-image
cardano-reference-12.0.1:local` runs the Leios cluster with the `cardano-node` and `cardano-cli` of 12.0.1. The
network's genesis files and configuration stay those of the pinned Leios testnet image, whose container the nodes run
in, so that image must be present too. The scenario starts the Scala node with `--reference-build 12.0`, so it needs a
node that runs that build.

`--release 12.0.0` builds `cardano-reference-12.0.0:local` the same way from the release before it, which the build was
pinned at until 2026-12-30: archive 266462815 bytes, SHA-256
`09d1824f97604147b648f9d5f846e66c3b6bb063fd5d12c9dd3e26ef8ed28830`, source revision
`d9ee5c7aae585c611c1f16111da100955451b998`. Its Haskell sources and dependencies are 12.0.1's, and the `db-analyser` of the two
archives is the same file; the ledger state comparison needs 12.0.1 in pool 1, whose chain it reads.

## What the script verifies

1. The Docker context is the plain local socket (no `DOCKER_HOST`/`DOCKER_CONTEXT` override) and
   the engine runs Linux containers.
2. The pinned base image is present locally.
3. The archive size and SHA-256 match (also directly after a `--download`) the values above.
4. No archive member has an absolute path, a `..` component or a backslash.
5. Exactly one regular file each for `cardano-node`, `cardano-cli` and `cardano-testnet` exists,
   and each matches its pinned SHA-256.

Only those three executables are copied out (no keys or network configuration). The image is
built `FROM` the pinned base with `--pull=false --network=none`, installs the binaries in
`/opt/reference/bin` on `PATH` and clears the entrypoint.
