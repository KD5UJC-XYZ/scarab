<!-- SPDX-License-Identifier: Apache-2.0 -->
# Conway genesis injection on W49

The native harness ran 27 injections using the public W49 respin genesis, with the Shelley protocol version set to 10 for the Conway input. The first row holds the common native initial state. Seven configurations were accepted and twenty were refused. The Scala suite compares each verdict, the complete UTxO, snapshots and registered pools, and the SHA-256 of each accepted ledger state with the UTxO stored separately. Native error text is retained for diagnosis. [Native outcomes](cases.jsonl) · [Input and build digests](provenance.json)

The unmodified public file omits the pool voting key. Controls supply an explicit null, a 192-byte uncompressed verification key and 96-byte proof, a proof from another pool, malformed coordinates, and the historical compressed key for the same pool. A syntactically valid proof from another pool is accepted at genesis. The reference checks a proof's encoding at this boundary. [Public genesis](../../leios/testnet-w49/config/shelley-genesis.json) · [Public BLS test inputs](../../leios/bls/README.md)

Run `python3 scripts/oracle/leios-genesis/run.py --w49` from the repository root with the W49 base image available. The runner compiles the maintained probe against the pinned ledger and verifies the build project and checkouts before comparing every result. The W47 controls retain their original inputs and source pins. [Probe](../../../scripts/oracle/leios-genesis/Main.hs) · [Historical corpus](../leios-genesis/README.md)
