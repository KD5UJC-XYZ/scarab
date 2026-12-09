<!-- SPDX-License-Identifier: Apache-2.0 -->
# W49 Dijkstra example transaction

The 15,666 bytes of `tx.cbor` are the upstream ledger's example transaction in submission format.
SHA-256 is `1c3b62fdcaa22f0d19f49773d26b9861a44a51b80bbd6c6b646323b79767d98f`. The source is the Apache-2.0 licensed
[cardano-ledger golden](https://github.com/IntersectMBO/cardano-ledger/blob/7e72138b4b4979d6b3159ea5c3adcd2c290f9e7f/eras/dijkstra/impl/golden/tx.cbor).

`DijkstraCodecsSuite` decodes the transaction and serializes it for inclusion in a block. Its
Blake2b-256 hash in that form is `d23d5e799d52f05ded20cb7785ed10c49aa4c4e0ecce53a76559799fe814d8ab`.
The reference computes this hash over the transaction including its phase-2 validity flag.
See the [expected hash](https://github.com/IntersectMBO/cardano-ledger/blob/7e72138b4b4979d6b3159ea5c3adcd2c290f9e7f/eras/dijkstra/impl/golden/hashtx.hex) and
[upstream test](https://github.com/IntersectMBO/cardano-ledger/blob/7e72138b4b4979d6b3159ea5c3adcd2c290f9e7f/eras/dijkstra/impl/test/Test/Cardano/Ledger/Dijkstra/GoldenSpec.hs).
