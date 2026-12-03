<p align="center">
  <img src="docs/assets/scarab-logo.png" alt="Scarab logo" width="200">
</p>

<h1 align="center">Scarab</h1>

<p align="center"><strong>A Cardano™-compatible node in functional Scala 3</strong><br>
tagless-final cats-effect · cats-mtl · tested against the Haskell reference node</p>

<p align="center">
  <a href="https://github.com/KD5UJC-XYZ/scarab/actions/workflows/ci.yml"><img alt="CI" src="https://github.com/KD5UJC-XYZ/scarab/actions/workflows/ci.yml/badge.svg?branch=main"></a>
  <a href="https://github.com/KD5UJC-XYZ/scarab/actions/workflows/e2e.yml"><img alt="Devnet E2E (nightly)" src="https://github.com/KD5UJC-XYZ/scarab/actions/workflows/e2e.yml/badge.svg"></a>
  <a href="https://github.com/KD5UJC-XYZ/scarab/actions/workflows/fuzz.yml"><img alt="Fuzz (nightly)" src="https://github.com/KD5UJC-XYZ/scarab/actions/workflows/fuzz.yml/badge.svg"></a>
  <a href="https://github.com/KD5UJC-XYZ/scarab/actions/workflows/cuddle-crosscheck.yml"><img alt="CDDL cross-check" src="https://github.com/KD5UJC-XYZ/scarab/actions/workflows/cuddle-crosscheck.yml/badge.svg?branch=main"></a>
</p>

> [!WARNING]
> **Pre-release.** Scarab is under active development and has not had an external audit. Use it on testnets
> and devnets, or as a mainnet follower. Do not use it with mainnet funds or to run production stake pools.
> See [SECURITY.md](SECURITY.md).

Scarab is an independent implementation of a Cardano node, written so that it can be read and reasoned
about: effects are abstract (`F[_]`), domain errors are closed types raised through cats-mtl, the rules
are pure functions over values, and the algebras carry cats-laws and ScalaCheck properties. The
[Haskell node](https://github.com/IntersectMBO/cardano-node) is the reference: its types are the model
for ours, and its formats are what we read and write. Compatibility claims below are bounded by
the linked source comparisons, fixtures and recorded runs.

## Quick start

Follow the Preview testnet from genesis with the published image: fetch the network's configuration, then start
the node, with `<version>` the [latest release](https://github.com/KD5UJC-XYZ/scarab/releases)'s tag without its
leading `v`:

```sh
mkdir -p "$HOME/scarab-preview/config" && cd "$HOME/scarab-preview/config"
for f in config.json topology.json peer-snapshot.json checkpoints.json byron-genesis.json shelley-genesis.json alonzo-genesis.json conway-genesis.json; do
  curl -fsSL -O "https://book.play.dev.cardano.org/environments/preview/$f"
done
docker run --rm -it --name scarab-preview --user "$(id -u):$(id -g)" -e SCARAB_HEAP_SIZE=3g \
  -v "$HOME/scarab-preview:/data" ghcr.io/kd5ujc-xyz/scarab:<version> \
  follow --config /data/config/config.json --topology /data/config/topology.json --db /data/db
```

Stop it with Ctrl-C or `docker stop -t 120 scarab-preview`, which gives it time to write a snapshot; it resumes
from it on the next start. The disk and memory Preview needs are in
[the configuration guide](docs/running/configuration.md#preview). Preprod works the same way with
[its own configuration](docs/running/configuration.md#preprod); mainnet also needs `checkpoints.json`, as
[the tester's runbook](docs/running/tester-runbook.md#3-mainnet-from-a-mithril-snapshot-to-the-tip) shows, and a much
larger `SCARAB_HEAP_SIZE` than Preview's ([the measured mainnet sync](docs/performance/mainnet-follower.md#73-mainnet-from-genesis-to-the-tip-on-one-build-uninterrupted-25)).

From a writable Scarab checkout, with Nix on x86-64 Linux, one command fetches the configuration and runs the
node: `nix run .#preview`
(also `.#preprod`, `.#mainnet`; [docs/nix.md](docs/nix.md)). To build from source, see
[CONTRIBUTING.md](CONTRIBUTING.md#build-docker-or-the-nix-shell).

## Features

- **Eras:** Byron (PBFT, ledger, update system) through Shelley, Allegra, Mary, Alonzo, Babbage and Conway, with
  the hard forks between them.
- **Consensus:** TPraos and Praos header validation (VRF, KES, operational certificates, nonces, leader schedule),
  chain selection, the hard-fork combinator, and Ouroboros Genesis (GSM, LoE/GDD, LoP, ChainSync jumping, devoted
  fetching; [scope and limits](docs/compatibility/ouroboros-genesis.md)).
- **Ledger:** every Shelley-based rule set, all certificates and Conway governance (proposals, votes, DReps,
  ratification, enactment); native scripts and Plutus V1 to V3 on Scarab's own evaluator (the `uplc` module). The
  state is held in types that mirror the Haskell node's own, indexed by era, so a rule cannot touch another era's
  data.
- **Networking:** node-to-node ChainSync, BlockFetch, TxSubmission2, KeepAlive and PeerSharing, client and server;
  inbound and duplex connections; the target-driven peer governor ([as built](docs/design/peer-selection.md)) and
  connection manager; it serves a Haskell relay.
- **Node:** immutable and volatile stores, ledger snapshots, a RocksDB UTxO set, mempool, Praos block forging
  ([eras and scope](docs/compatibility.md)), node-to-client LocalStateQuery,
  LocalTxSubmission, LocalTxMonitor and ChainSync, and a start from a Mithril snapshot.
- **Haskell formats:** reads the Haskell ImmutableDB, and reads and writes the Haskell ledger-state file byte for
  byte.
- **Ouroboros Leios:** a block-producing stake pool on the public Leios testnet, following the testnet's prototype
  build ([docs/leios.md](docs/leios.md)).

## Verified against the Haskell node

- **Public networks:** syncs from genesis to the tip on mainnet, preprod and Preview, each tip compared with the
  chain's.
- **Ledger state:** epoch-boundary ledger states compared with the Haskell node's, and the Haskell node's
  ledger-state file decoded and re-encoded byte for byte.
- **Plutus:** the upstream `plutus-conformance` suite, run whole.
- **Block production:** blocks forged by Scarab adopted by the network.
- **Devnets:** scenarios against Haskell nodes on a local cluster, every night: following, relaying, forging,
  governance and Plutus load, node-to-client answers.
- **Fuzzing:** structured fuzzing of the decoders of what peers, node-to-client clients and blocks send; the paths
  without a target are listed in [the fuzzing page](docs/running/fuzzing.md).

The [compatibility matrix](docs/compatibility.md) holds every check with its evidence, its scope and what remains
open; bugs real chain data revealed are in [docs/findings.md](docs/findings.md).

## How it is built

```scala
// The era is a type. A Conway ledger state carries Conway's certificate and governance state, and a
// rule written for one era does not compile against another's data.
final case class LedgerState[E <: EraTag](cert: CertState[E], utxo: UTxOState[E])

type GovState[E <: EraTag] = E match
  case Shelley => ShelleyGovState
  // ... Allegra, Mary, Alonzo, Babbage likewise
  case Conway  => ConwayGovState

// Capabilities, not concrete effects: configuration through Ask, state through Stateful, typed failure through
// Raise. A sub-rule of the epoch tick runs on the part of the state a lens names (ledger.rules.Epoch).
def within[F[_]: Monad, Env, S, S0, Sig](sub: Sts[Env, S, Sig, TickFailure], env: Env, signal: Sig, lens: Lens[S0, S])(
    using Ask[F, Globals], Stateful[F, S0], Raise[F, TickFailure]): F[Unit]
```

- **Tagless final** at every effect boundary: the core is polymorphic in `F`, and the design rules confine `IO` to
  the program's edges ([EFF-2](docs/design-rules.md#eff-2)).
- **Closed error types** raised with `Raise` and handled with `Handle`; no exceptions for domain errors, no
  stringly-typed control flow.
- **Original bytes kept**: what is hashed or signed is the bytes the reference hashes and signs.
- **Exact arithmetic** (`Rational`) in the ledger; no floating point except where the reference has it.
- **Laws and properties**: cats-laws, monocle-law and ScalaCheck properties on the algebras, codecs and state
  conversions.

![Runtime module dependency graph](docs/assets/modules.png)

Arrows point from dependency to consumer; sbt enforces an acyclic graph. The diagram shows the direct compile
dependencies of the runtime modules; its [Graphviz source](docs/assets/modules.dot) sits beside it, and `build.sbt`
defines them.

<details>
<summary>What each module holds</summary>

| Module | Contents |
|---|---|
| `codec` | CBOR with original-bytes preservation, `Bytes`, exact `Rational` |
| `crypto` | Blake2b, strict Ed25519, VRF (verify and prove), Sum6 KES, BLS12-381, operational certificates |
| `protocol` | Pure Ouroboros mini-protocol codecs and state machines |
| `network` | fs2 bearer, multiplexer, handshake, client and server roles of every mini-protocol |
| `uplc` | Scarab's own Plutus evaluator: the term model, the Flat decoder, the CEK machine, the builtins and their costing |
| `plutus` | The Plutus evaluator algebra and its adapter of the own evaluator (`uplc`) |
| `ledger` | Blocks, headers, genesis, transactions, the Byron to Conway rules, and the era-indexed Haskell-shaped state (`ledger.state`) |
| `consensus` | Praos, TPraos and PBFT, chain selection, the hard-fork combinator, header rules, the consensus side of the state (`consensus.state`) |
| `storage` | Immutable and volatile stores, ledger snapshots, the UTxO store, format migrations, the Haskell ImmutableDB reader and ledger-state codec |
| `node` | Peers, follower, relay, mempool, forging, node-to-client, query server, `Main` |
| `models-gen`, `models` | A CDDL parser and code generator; the models generated from the pinned upstream CDDL (used by tests, and its runtime by the ledger-state codec) |
| `fuzz` | Structured fuzzing of the decoders ([coverage and gaps](docs/running/fuzzing.md)) |
| `tools` | Programs run by hand (benchmarks, probes, fixture writers), outside the node ([TOOL-1](docs/design-rules.md#tool-1)) |
| `warts` | The design rules' own WartRemover warts, which the compiler runs on the main sources of every module but `tools` and `warts`, generated code excluded |

Alongside: `fixtures/` (test vectors and captured chain data, each with its provenance), `scripts/` (`devnet.py`
scenarios, the pinned `sbtw` launcher), `docs/`.
</details>

## Documentation

| To | Read |
|---|---|
| **Run it** | [Running the node](docs/running.md) (every `follow` flag, networks, data directories) · [Configuration](docs/running/configuration.md) · [Nix](docs/nix.md) · [Performance](docs/performance.md) |
| **Check it** | [Compatibility](docs/compatibility.md) · [Findings](docs/findings.md) · [Implementer notes](docs/implementer-notes.md) · [Leios](docs/leios.md) |
| **Build on it** | [CONTRIBUTING](CONTRIBUTING.md) · [Architecture](docs/architecture.md) · [Design rules](docs/design-rules.md) · [Code map](docs/codemap.md) · [Process](docs/process.md) · [Playbooks](docs/playbooks/README.md) · [Models](docs/models.md) · [Reference image](docs/reference-image.md) |
| **Review it** | [SECURITY](SECURITY.md) · [Threat model](docs/security/threat-model.md) · [External review brief](docs/security/external-review.md) · [Decisions](docs/adr/README.md) · [Designs](docs/design/README.md) · [Licences](docs/licenses.md) |

## Project

What is planned and in progress is in the [roadmap](docs/roadmap.md), generated from the issues; releases and their
notes are on the [releases page](https://github.com/KD5UJC-XYZ/scarab/releases), and changes by release in the
[changelog](CHANGELOG.md). The [project health](https://github.com/KD5UJC-XYZ/scarab/actions/workflows/project-health.yml)
workflow summarises CI on `main`.

## Contributing, security, licence

Contributions are welcome: read [CONTRIBUTING.md](CONTRIBUTING.md) (the build in Docker or the Nix shell, style rules,
the gates each kind of change must pass), [docs/process.md](docs/process.md) and the
[Code of Conduct](CODE_OF_CONDUCT.md). Agent sessions follow [AGENTS.md](AGENTS.md). Report security problems as
[SECURITY.md](SECURITY.md#reporting) describes. Never commit signing keys.

Licensed under [Apache-2.0](LICENSE). Third-party notices and fixture attributions are in [NOTICE](NOTICE); resolved
dependency licences in [docs/licenses.md](docs/licenses.md).

### Affiliation and trademark

Scarab is not affiliated with or endorsed by Input Output Global, Intersect, the Cardano Foundation or EMURGO, and is
not the Cardano node software they distribute. "Cardano" is used only to describe protocol compatibility; it is a
trademark of the Cardano Foundation, CHE-184.477.354, Dammstrasse 16, 6300 Zug, Switzerland, in Switzerland and other
countries. See [SECURITY.md](SECURITY.md), [NOTICE](NOTICE) and
[docs/licenses.md](docs/licenses.md#name-and-trademark-wording).
