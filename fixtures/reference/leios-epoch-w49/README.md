<!-- SPDX-License-Identifier: Apache-2.0 -->
# Conway epoch transitions on W49

The native ledger created six Conway states from the public W49 respin genesis. The controls vary the test pool's voting key, a keyless re-registration, and retirement. Each input is ticked five times in sequence, at the first slot of epochs 1, 2 and 3 and halfway through epochs 1 and 2. Re-registration and retirement are applied directly to the state to isolate their effects. [Native inputs and outcomes](cases.jsonl) · [Source revisions, image and digests](provenance.json)

The Scala suite decodes and re-encodes every input, checks the native epoch parameters, and compares all 30 resulting state digests and the complete snapshot and pool-state bytes. The native state is encoded without its UTxO, matching the oracle's explicitly empty UTxO for this experiment. [Scala comparison](../../../node/src/test/scala/xyz/kd5ujc/scarab/node/LeiosEpochReferenceSuite.scala)

Run `python3 scripts/oracle/leios-epoch/run.py --w49` with the W49 base image available. The public genesis is set to protocol version 10 to start the native Conway state. The earlier W47 run is retained independently. [Haskell probe](../../../scripts/oracle/leios-epoch/Main.hs) · [Historical corpus](../leios-epoch/README.md)
