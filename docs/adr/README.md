# Architecture decision records

Short records of the decisions that shape Scarab: the context, what was decided, and what follows
from it. A decision that is reversed is not edited away: a new record supersedes it, and the old
one says so. New records copy [the template](template.md) and take the next number.

| # | Decision | Status | Date |
|---|---|---|---|
| [0001](0001-haskell-node-as-reference.md) | The Haskell node is the reference design | Accepted | 2026-10-15 |
| [0002](0002-tagless-final-and-cats-mtl.md) | Tagless final with cats-mtl capabilities and closed error types | Accepted | 2026-10-11 |
| [0003](0003-plutus-through-scalus.md) | Plutus evaluation through Scalus, behind our own interface | Superseded by 0027 (amended 2026-11-15) | 2026-10-11 |
| [0004](0004-docker-only-build.md) | Build and run only in containers | Accepted | 2026-10-10 |
| [0005](0005-cbor-codec-and-scodec.md) | Our own byte-preserving CBOR codec; scodec only for read-once fixed layouts | Accepted; the decode into our own tree is superseded by [0013](0013-cbor-documents-are-an-index-over-the-input.md) | 2026-10-15 |
| [0006](0006-versioned-formats-migrate-on-open.md) | Persisted formats are versioned and migrate on open; never a forced replay | Accepted | 2026-10-15 |
| [0007](0007-era-indexed-state.md) | Era-indexed state: phantom eras, a closed witness and match types | Accepted | 2026-10-15 |
| [0008](0008-networking-mirrors-ouroboros-network.md) | Networking mirrors ouroboros-network | Accepted | 2026-10-25 |
| [0009](0009-ledger-mirror-step-2.md) | Ledger mirror step 2: three jumps behind a differential harness | Accepted (jumps 1 and 2 done; the harness is removed); D8's eager reward calculation is superseded by [0019](0019-incremental-reward-calculation.md) | 2026-10-15 |
| [0010](0010-scala-3-3-lts.md) | Scala 3.3 LTS | Superseded by 0026 | 2026-10-14 |
| [0011](0011-stack-safety.md) | Recursion over data from outside is stack safe | Accepted | 2026-10-16 |
| [0012](0012-portable-blst.md) | One portable libblst for every x86-64 CPU, shipped where blst-java loads it | Superseded by 0025 (Plutus part earlier by 0020) | 2026-10-16 |
| [0013](0013-cbor-documents-are-an-index-over-the-input.md) | CBOR documents are an index over the input | Accepted | 2026-10-16 |
| [0014](0014-typed-log.md) | A typed log: `Tell` of lines built from typed events, routed by namespace and severity | Accepted; amended 2026-12-10, and 2026-12-16: writes no longer serialised on the caller, by [0028](0028-logging-never-waits.md) | 2026-10-16 |
| [0015](0015-kes-key-written-back-and-checked-reload.md) | The evolved KES key is written back, and credentials are reloaded on SIGHUP only after a check | Accepted | 2026-10-17 |
| [0016](0016-peer-states-and-the-governor.md) | Peer states carry the in-progress transitions, and the governor is a pure decision function under a thin loop | Accepted | 2026-10-17 |
| [0017](0017-fibers-end-with-values.md) | A fiber ends with a value; a typed error does not cross a fiber as an exception | Accepted | 2026-10-17 |
| [0018](0018-parallel-plutus-after-ordered-preparation.md) | Bounded Plutus workers after ordered ledger preparation | Accepted | 2026-10-18 |
| [0019](0019-incremental-reward-calculation.md) | Rewards advance through the reference's resumable pure machine | Accepted | 2026-10-19 |
| [0020](0020-plutus-native-crypto-through-scalus-crypto-jni.md) | Plutus native crypto through scalus-crypto-jni | Conditionally reactivated (amended 2026-12-14) for the opt-in `plutus-scalus` backend only; superseded for Scarab's default `uplc` evaluator by 0027 | 2026-10-23 |
| [0021](0021-ledger-state-residency-and-utxo-checkpoints.md) | Ledger state residency: snapshots bind their UTxO checkpoint, received bodies are read back from their log | Accepted | 2026-10-23 |
| [0022](0022-defaults-follow-the-reference-binary.md) | Defaults follow the reference binary | Accepted | 2026-10-23 |
| [0023](0023-two-kes-credential-sources.md) | Two KES credential sources: the file path keeps ADR 0015's write-back, the agent path is the forward-secure one | Accepted | 2026-10-25 |
| [0024](0024-adopt-the-upstream-kes-agent.md) | H2 adopts the upstream KES agent as it is: the client only, and no remote signing | Accepted; amended 2026-11-07, 2026-11-17 and 2026-11-25 | 2026-10-25 |
| [0025](0025-jblst.md) | BLS12-381 through jblst, the maintained Java binding of blst | Accepted | 2026-10-30 |
| [0026](0026-scala-3-9.md) | Scala 3.9 | Accepted | 2026-10-30 |
| [0027](0027-own-uplc-evaluator-as-a-correctness-backend.md) | Scarab's own UPLC evaluator, an opt-in correctness backend with no Scalus in it | Accepted; amended 2026-11-15, 2026-12-04, 2026-12-14, and 2026-12-25: default Plutus evaluator, with Scalus re-admitted as an opt-in isolated second VM (`plutus-scalus`) for following only | 2026-11-12 |
| [0028](0028-logging-never-waits.md) | Logging never waits: a bounded queue per sink, and a line that does not fit is dropped and counted | Accepted; amended 2026-12-16: the drain at shutdown has one deadline per sink, then discards queued lines and counts them and an unconfirmed write; and 2026-12-28: one step at the closing, one turn per destination | 2026-12-16 |
| [0029](0029-lanes-the-critical-path-never-waits.md) | Lanes: the critical path never waits, checked by the capabilities a component is given | Accepted; amended 2026-12-16: the node's own forged block waits for its verdict, goes ahead of network blocks, and a timer at the next slot's onset reports the wait if it is still pending when the timer runs; node-to-client protocols in `Serving`, heavy queries batched; the compiler, then a guard; amended 2026-12-18: compute off the pool and inputs are kinds of their own in the catalogue, with a step's bounded watch and locks of bounded steps | 2026-12-16 |
