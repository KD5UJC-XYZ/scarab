### Added (Storage, #43)

- Added the `import-scalus-db` CLI subcommand (`--scalus-db <dir> (--genesis-dir <dir> | --config <config.json>) --db <dir> [--stop-slot N] [--reference-build <build>]`) to stream and verify raw immutable blocks from a Scalus-marked (or unmarked) Scarab database into a clean unmarked Scarab database without copying snapshots, UTxO state, volatile blocks, or `.plutus-vm-scalus` (Path A block-only import, #43; evaluator isolation policy in ADR 0027). The source database is read-only and never modified; missing source network identity, overlapping or aliased database paths, Scalus-marked targets, non-zero origin block numbers, corrupt indexed slots (including at or beyond `--stop-slot`), and Leios builds without endorser-store import are refused with typed errors.

### Added (Plutus, #43)

- Restored multi-follower `--plutus-vm scarab --plutus-vm scalus` cross-checking in `scripts/devnet.py e2e` and added `--plutus-vm` support to `pool`, `pool-eras` (Shelley through Conway), and `K1OfflineMain` (including Byron-to-Shelley genesis linking for preprod). When `scalus` is selected for `pool` or `pool-eras`, the harness first verifies that the shipping `Main` CLI still refuses `--forge` with `--plutus-vm scalus` (exit status 2) before exercising forging via the devnet-only `tools` entry point `DevnetScalusForgeMain`.
