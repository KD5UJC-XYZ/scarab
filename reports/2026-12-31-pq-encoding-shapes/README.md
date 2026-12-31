# 58 transaction encodings and a block at 99.1% of the body-size limit on quantum-dingo

On 30–31 December 2026, 58 transactions were included in 58 blocks on quantum-dingo (network magic 165, protocol 12). This report lists them and gives the submitted bytes for eight of them. It also records one block of our pool. This is an unaudited prototype, run with test funds.

## The 58 transactions

| Group | Transactions | Bytes, least to greatest | In blocks with tag 69 | In blocks with tag 67 |
|---|---:|---:|---:|---:|
| `plain`: plain payments (funding and a baseline) | 3 | 1,722 to 5,789 | 1 | 2 |
| `width`: integer and length widths | 7 | 1,722 to 1,753 | 4 | 3 |
| `indefinite`: indefinite-length containers and chunked strings | 8 | 1,722 to 1,772 | 2 | 6 |
| `order`: ordering, duplicates and set tags | 9 | 1,718 to 7,206 | 5 | 4 |
| `auxiliary`: auxiliary data forms | 3 | 1,759 to 1,765 | 1 | 2 |
| `numbers`: big numbers | 19 | 1,724 to 13,544 | 8 | 11 |
| `padding`: padding and redundancy | 6 | 3,300 to 65,532 | 4 | 2 |
| `boundary`: exact boundaries | 3 | 1,721 to 1,727 | 1 | 2 |
| all | 58 | 1,718 to 65,532 | 26 | 32 |

- The 58 transactions are in 58 blocks, slots 1,088,787 to 1,101,514: 26 blocks carry tag 69 and 32 carry tag 67. Each fee equals the minimum fee; together they paid 25.049922 ada.
- Three submitted transactions were 65,532 bytes each (65,531 fee-size bytes). The network's `maxTxSize` was 65,536 bytes, and the reference node-to-node submission policy separately caps the advertised size at 65,540 bytes ([ouroboros-network 610b560d, `Policy.hs` lines 35–52](https://github.com/IntersectMBO/ouroboros-network/blob/610b560d8fb2a7c299c6d49ace3b22f6c2253e0a/ouroboros-network/lib/Ouroboros/Network/TxSubmission/Inbound/V2/Policy.hs#L35-L52)).
- Tag is the protocol minor version in the block header. The 58 inclusion blocks carry 67 or 69. Our block at slot 1,108,414 carries 73. An earlier report lists the [observed tags](../2026-12-30-pq-header-propagation/README.md#the-network).

`transactions.tsv` has one row per transaction: `shape`, `group`, `encoding`, `bytes_present` (hex excerpts that occur in the submitted bytes), `txid`, `bytes`, `fee` (lovelace), `slot`, `block`, `block_hash`, `issuer_tag`.

## The encodings

`transactions/plain-payment.cbor` is the comparison transaction: one input, two outputs to enterprise addresses, a fee, a ttl and one FN-DSA-512 key witness. Its body is a definite map with keys 0 to 3 ascending, its input set is tag 258 over a definite array, every integer and length has its shortest head, and it has no auxiliary data. A row's `encoding` says how that transaction differs. Each signature is over the body bytes as sent.

- **`width`**. Longer heads than the value needs: the body's map keys, the input index, fee and ttl, the output coins, the witness set's key 0 (as `18 00` and as `1b` followed by an eight-byte argument), array and byte string lengths in the body and in the witness, and tag 258 encoded as `da 00000102`.
- **`indefinite`**. Indefinite-length forms of the input set and its `[tx id, index]` pair, the output array and output maps, the body map, the witness set and its witness array, the auxiliary data map, metadata lists and maps, and a Plutus datum; metadata byte and text strings in two chunks.
- **`order`**. Body keys in the order 3, 2, 1, 0; asset names in a mint and in an output value longest first (and, for comparison, shortest first); a metadata map with keys in the order 2, 1; one key twice in a map inside a metadatum, and in a map inside a Plutus datum; the input set and the witness set as plain arrays without tag 258; two witnesses in either order.
- **`auxiliary`**. Auxiliary data as the two-element array `[metadata, scripts]` and as tag 259 over a map, with metadata and empty. The other groups use the bare metadata map where metadata is present.
- **`numbers`**. A ttl of 2^64-1, a validity start of 0, a metadata label of 2^64-1; metadata and datum integers 2^64-1 and -(2^64); datum bignums of 64, 1,000 and 8,000 bytes and a negative one of 8,000 bytes, the longer ones in chunks of at most 64 bytes; datum bignums `c2 41 01`, `c2 40` and `c2 42 0001`; constructor tag 102 with index 0 and with index 2^64-1; a mint and a burn of 2^63-1 of one asset. For the datum field only: the reference's Plutus data decoder reads tags 2 and 3 and bounds each chunk of the magnitude at 64 bytes ([plutus 88917934, `Data.hs` lines 209–307](https://github.com/IntersectMBO/plutus/blob/889179340895f53f3fbf00502d220fedfbb5b737/plutus-core/plutus-core/src/PlutusCore/Data.hs#L209-L307)).
- **`padding`**. Three key witnesses for three keys on a one-input payment, and 30 for 30 keys at 65,532 bytes; two key witnesses with the same verification-key bytes and two distinct signature byte strings (FN-DSA-512, and ML-DSA-44); metadata of 63,776 bytes; a 57,371-byte datum in the witness set whose hash is the datum hash of an output.
- **`boundary`**. A fee equal to the minimum fee (true of all 58 rows), an output of 857,690 lovelace, and a validity interval of ten slots. For the output field only: 857,690 is 4,310 x (160 + 39) for the 39-byte output, the reference's minimum ([cardano-ledger df9c5805, `TxOut.hs` lines 695–716](https://github.com/IntersectMBO/cardano-ledger/blob/df9c580532e62a0a5dc819656586865c7c55819f/eras/babbage/impl/src/Cardano/Ledger/Babbage/TxOut.hs#L695-L716)).

The other two rows of `plain` have one input and 50 outputs, and five inputs and five outputs. The baseline has one input, so it provides no input-order comparison.

Eight submitted transactions, one per group:

| File | Group | Bytes | Tx id |
|---|---|---:|---|
| `transactions/auxiliary-tagged-form.cbor` | `auxiliary` | 1,765 | `34b4bf9ff8bd0138…` |
| `transactions/body-keys-descending.cbor` | `order` | 1,721 | `0100538939bc2042…` |
| `transactions/datum-bignum-leading-zero.cbor` | `numbers` | 1,732 | `824639e8be47dbb4…` |
| `transactions/indefinite-witness-set.cbor` | `indefinite` | 1,724 | `14f54fe1116587f2…` |
| `transactions/interval-ten-slots.cbor` | `boundary` | 1,727 | `92ea84ac87d35694…` |
| `transactions/plain-payment.cbor` | `plain` | 1,722 | `044823ad1f76f120…` |
| `transactions/two-signatures-fndsa.cbor` | `padding` | 3,300 | `89d9841800ea022d…` |
| `transactions/wide-lengths.cbor` | `width` | 1,730 | `c67b5a4b66965dfe…` |

Use the listed block hashes and transaction IDs to locate the other 50 transactions.

## Block 53,724

Our pool led slot 1,108,414.

- Block 53,724 at slot 1,108,414 (`ce2cfbbcdc541ae0792dfe279471034270253e8b17b6d3a25450ccac71638003`, tag 73) holds 17 transactions, 16 of them submitted by this run, each 16,001 bytes with a fee of 0.859381 ada. Its body is 259,869 bytes of the 262,144 allowed (99.1%); the whole block is 282,069 bytes.
- The 16 were submitted within 0.233 s, the last 13.668 s before the slot started.
- Our producer log recorded preparation at +144 ms, forging at +331 ms and local adoption at +404 ms from slot start.

These are local events of our producer. `block.tsv` has the figures and `block-transactions.tsv` the 17 transaction IDs in block order. Position 0 was not submitted by this run.

## Parameters

Protocol parameters as our node's local state query returned them during the run: maxTxSize 65,536, maxBlockBodySize 262,144, minFeeA 44, minFeeB 155,381, coinsPerUTxOByte 4,310. For these submitted envelopes the fee size is one byte less than the file, so `fee` is 44 x (`bytes` - 1) + 155,381 in every row: the reference computes the fee size from the mempool encoding, which omits the validity flag ([cardano-ledger df9c5805, `Tx.hs` lines 563–584](https://github.com/IntersectMBO/cardano-ledger/blob/df9c580532e62a0a5dc819656586865c7c55819f/eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Tx.hs#L563-L584)).

Raw producer logs are unpublished.

## Checking this report

`python3 recompute.py` (standard library) reproduces the summary table, fee arithmetic and selected block figures. For eight submitted files it checks byte length, the hash of the original transaction body and the presence of the listed hex excerpts; it also decodes each file's fee field and, for `two-signatures-fndsa.cbor`, both witnesses (equal key bytes, different signature bytes). It does not query the network.

## Limits

- Each encoding was included once, on a small test network. Inclusion in a block is the only result reported.
- Tag is self-declared by the block's issuer and is not authenticated as a software identity.
