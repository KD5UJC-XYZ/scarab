<!-- SPDX-License-Identifier: Apache-2.0 -->
# Post-quantum prototype fixtures

Public inputs for the post-quantum prototype that follows Blink Labs' Dingo (`xyz.kd5ujc.scarab.crypto.pq`).

## CIP-0206 test vectors

`cip0206/test-vectors.json` is `CIP-0206/test-vectors.json` of cardano-foundation/CIPs at commit
`9b02c3e55721ec72dbd2afab2c611efc7400c01e`, licensed CC-BY-4.0, copied unmodified from
blinklabs-io/gouroboros at `ab1345fcdf` (`pqcrypto/testdata/cip0206-test-vectors.json`, whose README states
the source and the licence). Its keys come from fixed public seeds; it holds no secret.

Read by `PqObjectSuite` (crypto): the eight encoding vectors and the eight rejection vectors against
`PqObject.parse`. Read by `PqShimSuite` (crypto), when the post-quantum library is built: the sixteen
verification vectors against `VerifyObject` through the library, where `failure` is a malformed pair
(mismatched schemes, or an object of the wrong kind). The builtin a vector names is not modelled: a
vector whose only fault is the builtin it is given to (an SLH-DSA pair handed to `verifyMlDsaSignature`)
verifies here, as it does in gouroboros's `VerifyObject`, and the suite says so. Read by `Cip0206Suite`
(uplc): the sixteen verification vectors through the two builtins they name, where the builtin is modelled and
such a vector fails as plutigo's does; the file is the one plutigo tests them with (`cek/testdata/cip0206-test-vectors.json`
at `5a9a468dbe59`, the same bytes).

## CIP-0213 test vectors

`cip0213/test-vectors.json` is `CIP-0213/test-vectors.json` of the proposal cardano-foundation/CIPs#1341 (branch
`cip-kes-mldsa-block-production` of quantova-inc/CIPs) at its head commit `9da6d5b81ddedb556f5096c5e022cb166cdc3430`,
licensed CC-BY-4.0 as the proposal states, copied unmodified (190,223 bytes, SHA-256
`b569be29d2f48e7d5810eaaf36ce1991c7f1ee38d05a1789c3b579b0c605b2c1`). Its keys come from a fixed public master seed;
it holds only root keys, messages and signatures, no secret.

Read by `MlDsa44KesSuite` (crypto): the fifteen ML-DSA-44 cases against `SumKes` in the plain form, the fifteen
Ed25519 cases against the node's `Sum6Kes`, and the master seed against both signers.

## Sum6KES over ML-DSA-44, as gouroboros v0.227.4 computes it

`gouroboros-mldsa-kes/vectors.json` (201,370 bytes, SHA-256
`988a92255b497400f099bde6a02b7d928506440eec9790d32483eaef92a662d3`) is the output of
`gouroboros-mldsa-kes/generator`, an original Apache-2.0 Go program of this repository, run as `generator gen`
with Go 1.27.4 (`golang:1.27.4-bookworm`) over blinklabs-io/gouroboros
`v0.227.4-0.20261222175140-30d54e0c51e9` and blinklabs-io/bursa `v0.31.1-0.20261220182946-83c39ea122db`, the
versions blinklabs-io/dingo at `8fcc6221c0dd888074d7cc16a136da18a0ded39a` builds with (both Apache-2.0); the
generator's `go.sum` pins them and their dependencies. The output is a function of the program: two runs give the
same bytes.

For the two KES schemes a Shelley genesis selects with `pqCrypto.kes` `sum6-ml-dsa-44` and
`hashed-compact-sum6-ml-dsa-44` (`kes.Sum6MLDSA44` and `kes.HashedCompactSum6MLDSA44`), and for two public seeds
(the bytes 0 to 31, and 32 bytes of `0x2a`), it holds each key's root and, at all 64 periods, the SHA-256 of the
key's data, of its signature object over a fixed message (`KESSignObject`) and of the CBOR of the key file bursa
writes for it (`PQKESSigningKeyFile`); the first key's signature objects at periods 0, 1, 31, 32 and 63 in full;
and nineteen edits of them per scheme with the verdict of `KESVerifyObject` on each. It holds no key data and no
key file, only digests of them, of keys made from public seeds.

Read by `MlDsa44KesVectorsSuite` (crypto) against the JVM's keys and verifier, and by `PqPoolKeysSuite` (node)
for the key files of a pool. The other direction is `generator verify FILE`, which reads signatures and key files
another implementation made (`MlDsaKesCrossCheck` in `tools` writes Scarab's) and checks them with gouroboros and
bursa. To run it, from `gouroboros-mldsa-kes/generator`: `go build -trimpath -o generator . && ./generator gen >
../vectors.json`.

## FN-DSA-512 Leios votes, as Dingo makes and checks them

`dingo-fndsa-votes/vectors.json` (235,888 bytes, SHA-256
`8728283bd4f2f2937b8b04d1fef4d8505e153c82aee5a2f399dcacdeecf7aa47`) is the output of
`dingo-fndsa-votes/generator/zz_fndsa_vectors_test.go`, an original Apache-2.0 Go test of this repository, run
with Go 1.27.5 (`golang:1.27.5-bookworm`) as a test of package `ledger/leios` of blinklabs-io/dingo at
`679bebd8fe6ed93027feb26840db3d7377411567` (Apache-2.0), which builds with blinklabs-io/gouroboros
`v0.234.3-0.20261231162756-bf8e77665412` and pornin/go-fn-dsa `v0.3.0`. It calls Dingo's own FN-DSA-512 vote code
(`ledger/leios/pq.go`), the one a Shelley genesis selects with `pqCrypto.leiosVotes` `fn-dsa-512`, and
gouroboros's LeiosNotify encoder.

It holds three voting keys made from public seeds (the bytes 0 to 31, 32 bytes of `0xff`, 32 bytes of zero),
signatures of fixed entropy under both domains, registrations with their proofs of possession, two votes with
the LeiosNotify offer that carries each, certificates of committees of 3, 9 and 900 seats whose seat `i` has the
key of 32 bytes of `i`, and Dingo's verdicts on twenty-five edited vote lists and eight key registrations. Every
key is made from a public seed; it holds no other secret. Signatures other than those of fixed entropy are
randomised, as Dingo signs, so two runs differ in those bytes and agree in every verdict.

Read by `FnDsaVotesSuite` (crypto). To run the generator, copy it into `ledger/leios` of a checkout of Dingo at
that commit and run `FNDSA_VECTORS_OUT=vectors.json go test -run TestEmitFnDsaVectors ./ledger/leios/` there.

`dingo-fndsa-votes/pool-registration.json` (6,006 bytes, SHA-256
`93642155fe98d88fb6cd82190376fa53f5dfbb4eec506aaf0216b993d151e5eb`) is the output of
`dingo-fndsa-votes/pool-rule/zz_pq_pool_key_test.go`, an original Apache-2.0 Go test of this repository, run with
Go 1.27.5 as a test of package `ledger/dijkstra` of blinklabs-io/gouroboros at `bf8e77665412` (Apache-2.0), the
version Dingo 679bebd builds with. It holds a Dijkstra pool registration certificate whose `leiosKey` is the first
registration of `vectors.json` (an FN-DSA-512 key of a public seed and its proof), as gouroboros writes it, the
same certificate without a key, and the verdicts of gouroboros's POOL rule (`UtxoValidatePoolCertificates`) on
it in a transaction and in a sub-transaction. It is deterministic and holds no secret.

Read by `DingoFnDsaPoolRegistrationSuite` (ledger). To run the generator, copy it into `ledger/dijkstra` of a
checkout of gouroboros at that commit and run `PQ_VECTORS=vectors.json PQ_POOL_OUT=pool-registration.json go test
-run TestZzPqPoolRegistration ./ledger/dijkstra/` there.

## A block and a transaction of Dingo's post-quantum devnet

`dingo/block-slot-75.cbor` and `dingo/tx.cbor` were produced by a local devnet of blinklabs-io/dingo at
`91dbdeae33306f0a6723592696629817af4f0fae` (with gouroboros at `ab1345fcdf`): `internal/test/devnet/pqnet/run.sh
-q 1 -l 1 -r 1` with its unmodified generator and genesis templates, three block producers, one relay and
its transaction pump, on 2026-12-17. They are original bytes, generated by Apache-2.0 tooling on throwaway
keys the devnet made for that run; only public keys and signatures are in them. The run's other artifacts
are not published.

- `block-slot-75.cbor` (24,805 bytes, SHA-256 `3a4fb229e91bfe566ed408402416b5ffce1283c0bf13e34cfa3fd248fbc4d055`):
  block 4 at slot 75, hash `f9f650a5…b7dc975c`, as the relay stored it (`[8, block]`), read from the relay's
  immutable chunk file. Its header has an FN-DSA-512 issuer key and certificate signature, a 32-byte hot
  key, a Sum6KES over FN-DSA-512 signature, and a LaV key, proof and 128-byte output; its body has a Leios
  certificate and no transactions.
- `tx.cbor` (3,849 bytes, SHA-256 `b859d4d443147207080a622221f984db4a4dddd43b5456f48f504871a0bbcc78`):
  transaction `2a92a282…8ee2cc27` of the pump, with one ML-DSA-44 key witness, in the form of four items
  in which an endorser block's closure brought it to a following Scarab node, read from that node's
  endorser-block store.

The network's values the suites need: Shelley genesis hash
`135ab365c5e85bac46657edb678b0e7229ea82b4091d0e7846bd70ce77ccfaa7` (the nonce of epoch 0), `pqCrypto`
`vrfParamsSeed` `64696e676f2d70712d6465766e65742d6c61762d706172616d732d7631000000`, `slotsPerKESPeriod` 100,
`maxKESEvolutions` 62.

Read by `PqDecodingSuite` and `PqVerdictsSuite` (ledger) and `PqTentativeHeaderSuite` (consensus); the
tests that verify signatures need the post-quantum library (`native/pqshim/build.sh`) and are skipped
without it.

## Blocks of the public post-quantum devnet

`quantum-dingo/block-0.cbor`, `block-1.cbor` and `block-642.cbor` are blocks of the public devnet
`quantum-dingo` (`quantum-dingo.uplc.dev`, network magic 165, system start 2026-12-18T08:56:32Z) of Dingo's
post-quantum prototype. They are public chain data, which carries no licence of its own: original bytes as a Dingo node at
`615343434b993194176963b0a8ed257ff6c4845e` that follows the network stored them (`[8, block]`), read from
that node's immutable chunk files on 2026-12-18, where they were more than the security parameter below its
tip. Only public keys and signatures are in them. The node's other files are not published.

Their headers have the ten fields of Praos, without the two Leios fields, a 28-byte pool hash for the
issuer, and a hashed compact Sum6KES signature of 1,759 bytes; their bodies have three items, no
certificates. The hashes are those of the node's index, and each is the previous hash of the next block.

- `block-0.cbor` (23,741 bytes, SHA-256 `896a8c5c35d862c3250392b089569fb85709f51221ca170c997f886fcf88d1ab`):
  block 0 at slot 983, hash `479af20c…8f3ed2b3`, the chain's first; its certificate is introduced with the
  pool's cold key.
- `block-1.cbor` (22,178 bytes, SHA-256 `83a628de3b6b13b701a7d4b0d965892095d3231b02793ad6025281c49c0c9fea`):
  block 1 at slot 1,048, hash `bf513982…2f24e12c`, by the same pool; its certificate is reused.
- `block-642.cbor` (26,101 bytes, SHA-256 `57dbf02c356f072945d94eb899258aaa26af71f6fd279dd49cdf6ecb3ef4ee62`):
  block 642 at slot 15,814, hash `94f908b8…0843a03b`, with one transaction.

The network's values the suite needs, from its published genesis: Shelley genesis hash
`d69415addecb53226d4d27cd0d205b069dfc0cefafe6206dc0fc6776fc157947` (the nonce of epoch 0), `pqCrypto`
`vrfParamsSeed` `d7fef62e08b9884d9a205e1586d5a1e72653e324ed7b2ab55dbefbd8c87796ed`, `kes`
`hashed-compact-sum6-fn-dsa-512`, `opcertReuse` true, `slotsPerKESPeriod` 129,600, `maxKESEvolutions` 62.

Read by `PqPublicChainSuite` (ledger); its test that verifies signatures needs the post-quantum library and
is skipped without it. The suite does not apply the blocks to a ledger state.
