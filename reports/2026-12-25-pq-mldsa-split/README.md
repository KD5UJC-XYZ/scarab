# Split ML-DSA verification on quantum-dingo: register a key once, then verify each spend in Plutus V3

**Status: complete.** Both sequences are on quantum-dingo (magic 165, protocol 12) on 2026-12-25: 8 transactions for ML-DSA-44 (21:41Z to 22:06Z) and 16 for ML-DSA-65 (22:30Z to 23:18Z). Both ran first on a local network with quantum-dingo's protocol parameters, where every negative case was refused by all five nodes. This is an unaudited prototype, run with test funds.

The [2026-12-24 guard](../2026-12-24-pq-mldsa-guard/README.md) (A1 below) verifies ML-DSA-44 in one Plutus V3 script, at 87% of quantum-dingo's 14M memory limit. An ML-DSA-65 verifier in one script (logicalmechanism-try-20261210's generator re-parametrised, with tr from the datum) does not fit one transaction: 21,582,045 memory and 17.19B steps (median of 60 vault spends, measured offline). Part of FIPS 204 verification depends only on the public key pk = (ρ, t1): ExpandA(ρ), the verifier's transform of the matrix, and tr = SHAKE256(pk, 64). Here that part runs once per key, in a registration certified by a token. Each spend reads the result from reference inputs and does only the work that depends on the signature.

| | Transaction | Units used (mem / steps; % of 14M / 10B) | Size | Fee (ada) |
|---|---|---|---|---|
| ML-DSA-44 | registration (once per key) | 9,667,538 / 5,020,471,788 (69.05% / 50.20%) | 21,837 B | 2.212149 |
| | vault spend | 5,815,286 / 3,795,852,664 (41.54% / 37.96%) | 6,590 B | 1.202476 |
| | A1 spend, 2026-12-24, for comparison | 12,220,497 / 7,327,420,826 (87.29% / 73.27%) | 6,558 B | 1.887833 |
| ML-DSA-65 | stage A (once per key) | 9,051,508 / 4,419,353,790 (64.65% / 44.19%) | 6,283 B | 1.397633 |
| | stage B (once per key) | 4,025,719 / 7,684,397,756 (28.76% / 76.84%) | 28,029 B | 2.299542 |
| | stage C (once per key) | 9,087,031 / 3,309,002,477 (64.91% / 33.09%) | 8,722 B | 1.385634 |
| | two matrix pieces (once per key, no script) | none | 35,611 B each | 1.722265 each |
| | vault spend | 9,852,188 / 6,701,926,019 (70.37% / 67.02%) | 7,593 B | 1.671328 |

- All figures are measured on the public transactions, except A1's, which is from the 2026-12-24 report. For each script transaction, the units were evaluated on the exact final transaction on four paths, and all four agreed: Dingo's path (gouroboros `EvaluatePlutusScripts` over plutigo v0.13.5, as Dingo 14accd2 pins them), plutigo's CEK machine on the script context, plutigo's ledger path, and Scarab's evaluator (e519af4bb).
- The second vault spend of each run is in the tables below. Spends differ a little, because each signs its own transaction.
- quantum-dingo's limits apply: 14M memory and 10B steps per transaction, 65,536 B per transaction.

## Public transactions (magic 165)

ML-DSA-44:

| Step | Transaction | Size | Fee (lovelace) | Declared mem / steps | Used mem / steps | Slot | Block | Block time (UTC) | Issuer (CIP-0203 tag) |
|---|---|---|---|---|---|---|---|---|---|
| 1. publish P as a reference script | `760bc7b07a49cb69cdcea7c93da510e848bdb10dba4d0578441f5808ce4cffde` | 13,400 B | 744,981 | | | 650680 | 31089 | 21:41:12 | `0094ab90…` (69) |
| 2. publish the vault as a reference script | `1181756bccd2f57183bf31c01ce2bb99a25cbc40c316b35fabe9d0dbbb66a8d8` | 11,583 B | 665,033 | | | 650841 | 31097 | 21:43:53 | `96f50359…` (67) |
| 3. register: P mints n; certificate output | `c4ad0c121472f97d3c600f76bc59abfc9d8ac7aabd961c6892a7e800ee07f9b9` | 21,837 B | 2,212,149 | 10,000,000 / 5,200,000,000 | 9,667,538 / 5,020,471,788 | 651067 | 31105 | 21:47:39 | `614780f0…` (69) |
| 4. lock two vaults of 10 ada | `f561c38538c829bcc645c1f5feb5f13588f25d9d40efab969b4e31b7ec739f7c` | 4,042 B | 333,229 | | | 651297 | 31122 | 21:51:29 | `614780f0…` (69) |
| 5. vault spend 1 | `6037f77cdb3b4e03a2634ba8486643ded839432bf990973f13fbd4d8778db126` | 6,590 B | 1,202,476 | 6,100,000 / 4,000,000,000 | 5,815,286 / 3,795,852,664 | 651629 | 31140 | 21:57:01 | `614780f0…` (69) |
| 6. vault spend 2 | `ae34c3dcaff6e93030d58a5a5584d373c6a0acbce0befc13c3d1be0cdad7cf65` | 6,590 B | 1,196,706 | 6,000,000 / 4,000,000,000 | 5,821,078 / 3,791,193,843 | 651830 | 31150 | 22:00:22 | `614780f0…` (69) |
| 7. native ML-DSA-44 spend to the wallet | `0ef227f24cf09346c0eab2e0bad3de31bee6d1454699e76481f2309566ac47c9` | 3,872 B | 327,749 | | | 652017 | 31163 | 22:03:29 | `96f50359…` (67) |
| 8. native ML-DSA-44 spend to the wallet | `6c2fe2f380137188bba9de4c85d97054f83e641618de90d0db46ed413b4d4776` | 3,872 B | 327,749 | | | 652197 | 31170 | 22:06:29 | `614780f0…` (69) |

ML-DSA-65:

| Step | Transaction | Size | Fee (lovelace) | Declared mem / steps | Used mem / steps | Slot | Block | Block time (UTC) | Issuer (CIP-0203 tag) |
|---|---|---|---|---|---|---|---|---|---|
| 1. publish PA | `8c1dcb7414cc559d2afe4dc210996569eb2bdde842cc62fa4f97d5ddaf9c549c` | 9,916 B | 591,685 | | | 653634 | 31229 | 22:30:26 | `614780f0…` (69) |
| 2. publish PB | `c36b3c5eaadc45dfdacd1beb3a2e631e53384c1f6df4262e18cf340b1abe854d` | 9,915 B | 591,641 | | | 653788 | 31238 | 22:33:00 | `96f50359…` (67) |
| 3. publish PC | `2e205764475936edf74613e0cdd6cd2646bd97847df9847ecdea3426b29c8628` | 7,249 B | 474,337 | | | 653959 | 31250 | 22:35:51 | `614780f0…` (69) |
| 4. publish the vault | `07770ce3fa08f6a04766db39c53b8434a38578a3b05ff878c6ff870d6e6a8239` | 10,187 B | 603,609 | | | 654121 | 31257 | 22:38:33 | `96f50359…` (67) |
| 5. stage A: PA mints TA | `681cf50fc3e6ec21b834c27bc3407575a6f342e88c4cbf8286ee72d1746284dc` | 6,283 B | 1,397,633 | 9,400,000 / 4,600,000,000 | 9,051,508 / 4,419,353,790 | 654404 | 31274 | 22:43:16 | `96f50359…` (67) |
| 6. stage B: PB mints TB | `ac0661292243343e91066e1d63d292f076e8ab6ba793c3deae8deed9bb2adc59` | 28,029 B | 2,299,542 | 4,200,000 / 8,000,000,000 | 4,025,719 / 7,684,397,756 | 654592 | 31281 | 22:46:24 | `614780f0…` (69) |
| 7. stage C: PC mints n; certificate output | `8421fbb6241392ede983623f42ab7ca68a14ed0c70b1b3fd58791d72b71d4795` | 8,722 B | 1,385,634 | 9,400,000 / 3,500,000,000 | 9,087,031 / 3,309,002,477 | 654787 | 31291 | 22:49:39 | `96f50359…` (67) |
| 8. matrix piece 1 | `2e0e78a749d1edb01e9186148b227558ba5b461dc9b7c566af6abd50585cfb4e` | 35,611 B | 1,722,265 | | | 654954 | 31298 | 22:52:26 | `614780f0…` (69) |
| 9. matrix piece 2 | `9efc4b29553f719336c760c47dc70dfc8323f40dd63952461684fa3d1368bdbd` | 35,611 B | 1,722,265 | | | 655154 | 31311 | 22:55:46 | `614780f0…` (69) |
| 10. lock two vaults of 10 ada | `85cee26c5fa657fe2a760adfbed32082c6a3ad954ec1dddccc352cd86cccee91` | 4,042 B | 333,229 | | | 655388 | 31322 | 22:59:40 | `614780f0…` (69) |
| 11. vault spend 1 | `3f3a62b4644fe9269d67d7947b5b93f4397804ab556198527d6f31ea20fa49a7` | 7,593 B | 1,671,328 | 10,200,000 / 6,900,000,000 | 9,852,188 / 6,701,926,019 | 655569 | 31328 | 23:02:41 | `614780f0…` (69) |
| 12. vault spend 2 | `c9b217a353a1f6005b93a2cb7fdbc3c1e6ac3b41539a316eec6c10e8365df0a7` | 7,593 B | 1,678,538 | 10,200,000 / 7,000,000,000 | 9,861,877 / 6,709,807,340 | 655730 | 31340 | 23:05:22 | `96f50359…` (67) |
| 13. native ML-DSA-44 spend to the wallet | `8dd306439206b7e9a04c65cf58d0326a1cd6ebd33565a89681f16e809d7db87a` | 3,872 B | 327,749 | | | 655903 | 31348 | 23:08:15 | `614780f0…` (69) |
| 14. native ML-DSA-44 spend to the wallet | `7695aee923725523815ee9a157f7e3b7b3dc71ddb21b50534262793f6b0db815` | 3,872 B | 327,749 | | | 656065 | 31356 | 23:10:57 | `96f50359…` (67) |
| 15. burn TA | `b78938bc11a360aab2b060895c0b626d12fada4c80d9429fe278b492c3bebafb` | 8,007 B | 660,029 | 800,000 / 200,000,000 | 708,677 / 151,730,250 | 656269 | 31369 | 23:14:21 | `96f50359…` (67) |
| 16. burn TB | `49194aaffa9e52c307ee598de8611f79a67d7c3d191b5d4d133121fcc22b4672` | 8,007 B | 644,144 | 400,000 / 300,000,000 | 367,557 / 194,453,313 | 656487 | 31381 | 23:17:59 | `96f50359…` (67) |

- **Sizes.** Sizes are the ledger's measure (`sizeTxF`); each CBOR file in `transactions/` is one byte longer. Block time is systemStart (2026-12-18T08:56:32Z) plus the slot in seconds.
- **Declared units.** Each script transaction was first built declaring the limits and measured. It was then rebuilt declaring the measured units plus 3%, rounded up (memory to 100,000, steps to 100,000,000). The final transaction was evaluated again on the four paths before it was sent.
- **Observers.** Each transaction was sent through a Dingo node, and the observers were followed for two minutes after its inclusion: a Scarab node (the network's Scarab pool), that Dingo node and a Bean node. For all 24 blocks, the Scarab and Dingo nodes extended past the block with the same hash, and the Bean node's tip passed its number. None of them rolled back or refused a block.
- **Mempool timeout.** The network's Scarab pool timed out once in its mempool, on the first copy of the ML-DSA-44 registration: 1.54 s against its 1.5 s limit (Scarab issue #1936). It admitted the same transaction from another peer 1.4 s later. No ML-DSA-65 transaction timed out there, stage B included.
- **Value.** Each vault held 10 ada. Each vault spend paid its fee from the vault and sent the rest to a test ML-DSA-44 key, which sent it back to the wallet (steps 7-8 and 13-14).
- **Wallet balance.** The wallet's balance fell by 153.636272 ada over the ML-DSA-44 run and by 397.926717 ada over the ML-DSA-65 run. Each is exactly the run's fees (7.010072 and 16.431377 ada) plus the deposits left on chain (146.626200 and 381.495340 ada; see "Costs and deposits").

## Design, ML-DSA-44

- **Registration policy P** (V3, 9,468 B, hash `d56f83d1179902882d2fc80352a34ac183d8ac55dc04308d5eaf77b3`).
  - Its redeemer is `B pk`. P computes D = tr ‖ pk ‖ K on chain: 64 + 1,312 + 14,336 = 15,712 bytes. K is the record verifier's kernel form of ExpandA(ρ), 16 rows of 896 bytes.
  - It requires that the transaction mint, under its policy id, exactly one token name n = blake2b_256(D), with quantity 1.
  - A negative quantity (a burn) is accepted without computing anything.
  - P does not look at outputs. By convention the token goes to an output with the inline datum `B D`: the certificate (16,321 B on chain).
- **Vault** (V3, 7,651 B, hash `1fa7b62f95c440cbe967ac51b237cd7886e2af41b0a055dca1eb00f6`; P's hash is compiled in).
  - Its datum is `B n` (32 bytes); its redeemer is `B sig`.
  - It takes the first reference input holding P's token n, requires that input's inline datum to be `B D` with blake2b_256(D) = n, and verifies sig against D.
  - The message is blake2b_256(serialiseData([ownRef, outputs])), the challenge's example wrapper message.
- **The cores.** Both are cut from the challenge's record verifier `colll78-v8-20261218`, through A1. P computes D with the record's own ExpandA, projection and SHAKE256.
  - The spend keeps hint and z decoding with the norm check, SampleInBall, t1·2^d, the convolution with K, UseHint, μ and c̃′.
  - The record computes SampleInBall's stream as one lane of its 16-stream Keccak, which the spend no longer has. The spend therefore runs one scalar SHAKE256 block on the record's permutation.

## Design, ML-DSA-65

A one-transaction registration would need about 22M memory and 15B steps (estimated). So the registration is three chained stages, each certified by a token whose name hashes its input and output. H is blake2b_256, and the tags "s65A", "s65B" and "s65C" are 4 bytes each. The cores are built with logicalmechanism-try-20261210's generator, re-parametrised for ML-DSA-65.

- **PA** (5,984 B, `ab7279dcdeeda9135980e24c6f4bbf09dfb9ee9b0f7a8e0d920e351a`).
  - Its redeemer is `B pk` (1,952 B). coreA computes smp and trs5:
    - smp is ExpandA's 30 × 256 accepted samples, 3 bytes each (23,040 B);
    - trs5 is the SHAKE256 state after pk's first five 136-byte blocks (200 B).
  - It mints TA = H("s65A" ‖ H(pk) ‖ H(smp) ‖ trs5).
- **PB** (5,983 B, `49ed87009f49169ea877cb64a6be511f0cad1bfcc87c2bef12bbc518`).
  - Its redeemer is `B smp`. coreB computes A = T(smp), the matrix in the form the spend multiplies with: 6 rows of 10 blocks of 1,024 bytes (128 slots of 64 bits each), 61,440 B (the slots64 form).
  - It mints TB = H("s65B" ‖ H(smp) ‖ H(A)).
  - TB states a property of smp alone, so anyone may mint it for any smp.
- **PC** (3,317 B, `ed9b1b9d68d5a7befe30b2e2ab0bf34f85e2f6f86c73f553fbdc955f`; PA's and PB's hashes are compiled in).
  - Its redeemer is `Constr 0 [B pk, B trs5, B hs, B hA]`.
  - It requires one reference input holding PA's token H("s65A" ‖ H(pk) ‖ hs ‖ trs5), and one holding PB's token H("s65B" ‖ hs ‖ hA).
  - coreC finishes tr from trs5 over the rest of pk.
  - It mints n = H("s65C" ‖ tr ‖ pk ‖ hA).
  - By convention n goes to the certificate output, inline datum `B (tr ‖ pk)` (2,016 B; output 2,197 B).
  - A is posted in two plain outputs of 30,720 B each, with no token and at any address. One 65,536-byte transaction cannot create both.
- **Vault** (6,255 B, `c2a4b5ad6aeaea6561e3eccedc23b880b88e61e88bcdd9d8fcee4d6e`; PC's hash is compiled in).
  - Its datum is `B n`. Its redeemer is `Constr 0 [B sig, I c, List [I i…]]`.
  - Reference input c must hold PC's token n.
  - D is the inline datums of reference inputs i… concatenated in that order. It must be 63,456 B, and n = H("s65C" ‖ D[0:2016] ‖ H(D[2016:])).
  - The spend core then verifies sig over the example wrapper message, with tr, pk and A read from D.
- **Every policy.** Each policy mints exactly one name under its id. A burn is accepted without computing anything; any other quantity fails.
- **Storage forms of A.** slots64 was chosen; the other two forms were measured in the spend core only.
  - slots32 (30,720 B, one output): 10,798,420 / 6,999,510,083 at worst.
  - dense, with the transform in the spend: 13,635,046 / 13,158,587,289, over 10B steps.

## Why it is sound (an argument, not a proof)

Assumptions:
- blake2b-256 is collision resistant;
- the ledger runs a minting policy whenever its id is in the mint field, and an output's datum cannot change;
- the cores compute what FIPS 204 and the verifier they come from compute (tested below; not proven);
- each policy requires exactly one name per transaction. A policy runs once however many names a transaction mints under it, so without this check one honest run could mint extra names.

ML-DSA-44:
- A P token named n exists only if P ran on some pk with n = blake2b_256(reg(pk)), where reg(pk) = tr ‖ pk ‖ K(pk).
- The vault accepts D only if blake2b_256(D) = n, so D = reg(pk).
- The spend therefore verifies against an honestly derived (tr, pk, K), which is A1's check for that pk.

ML-DSA-65:
- A TA named x exists only if PA ran on some pk with x = H("s65A" ‖ H(pk) ‖ H(smp) ‖ trs5), with (smp, trs5) = coreA(pk).
- A TB named y = H("s65B" ‖ hs ‖ hA) means that some smp′ with H(smp′) = hs gave H(T(smp′)) = hA.
- PC mints n only with such a TA and TB under PA's and PB's ids. So hs is the hash of pk's own samples, hA = H(A_pk), and tr = SHAKE256(pk, 64).
- The vault's hash check then gives D = tr ‖ pk ‖ A_pk. Pieces that are reordered, missing, duplicated or from another key give another D.
- The tags keep a stage token from being read as a certificate.

The stages are permissionless, and each is a pure function of its input. So a third party can only complete a chain into the correct certificate. A certificate is a public fact about a key, and it authorises nothing. The funder chooses n, as one chooses an address. A vault locked to an n that has no certificate cannot be spent until someone registers that key.

**Availability is the residual risk.** The scripts protect soundness, not availability.

- **Who can remove the data.** The certificate output and the matrix pieces sit at ordinary key addresses, so their holder can spend them at any time; the holder of a certificate token can also burn it. While a vault's certificate (or, at -65, a piece) is gone, the vault cannot be spent.
- **How it comes back.** Nothing is lost for good. The names are deterministic, so anyone can register the same key again and get the same n. At -65, anyone can also post the matrix again, from the chain or computed from pk: the vault checks the pieces by hash, not by who posted them or where.
- **What that costs.** Registering again costs the registration's fees and deposits again: 2.21 ada of fees and a 71.03 ada deposit at -44, and about 8.53 ada of fees and 285.04 ada of deposits at -65. The deposits are returned when the outputs are spent.
- **Mitigations.**
  - A spender need not rely on someone else's copy. At -65 they can post the pieces themselves and name them in the redeemer; at -44 (where the vault takes the first reference input holding n) they can register the key again.
  - Reference inputs are not consumed, so one copy serves any number of vaults and spends at once.
  - Outputs placed at an address whose script always fails cannot be spent by anyone, which makes the data permanent. The cost is that their deposits can never be reclaimed. This was not done here.

## Why the matrix cannot be taken on trust

A design that takes the matrix from the vault's datum, or from anything else the funder supplies, is unsound. Given a victim's pk = (ρ, t1), choose short s1′ and s2′ and random columns 2 to L of A′. Then solve for each row's first column, pointwise in the NTT domain, so that A′·s1′ + s2′ = t1·2^d. Signatures made with (A′, s1′, s2′) verify under the victim's pk and tr with A′ in place of ExpandA(ρ). Such forgeries were made for test keys at both parameter sets; the tool is not published. Outcomes:

- **ML-DSA-44, offline.**
  - The bare spend core accepted 5 of 5 forged signatures with D′ = tr ‖ pk ‖ K(A′), and refused the same 5 with the honest D.
  - The challenge's Python FIPS 204 reference accepted them under (pk, A′) and refused them under (pk, ExpandA(ρ)).
  - P refused to mint a certificate named H(D′), 5 of 5.
  - The vault refused D′ with P's genuine token, 5 of 5, and with a look-alike policy's token, 5 of 5.
- **ML-DSA-65, offline (10 forged keys).**
  - The spend core accepted all 10 forged signatures with D′.
  - PC refused, 10 of 10 each:
    - the forged chain: a genuine TA, and a genuine TB for the forger's samples;
    - the same chain with a fake-policy TA;
    - a forged hA with the genuine TB.
  - The vault refused the forged pieces with the genuine certificate, and with a fake-policy certificate, 10 of 10 each.
  - PB minted a TB for the forger's samples, 10 of 10. That is a true statement about those samples, and no PC mint can use it.
- **Script contexts that pretend the policy minted H(D′).** In these, the vault accepts the forgery (5 of 5 at -44, 10 of 10 at -65). So the binding refuses forged matrices, not the signature check.
- **Lab.** Every forgery case sent to the five nodes was refused by all of them. At -44 these were N3 to N5; at -65, n07 to n10. In the lab, the TB for the forger's samples was minted and accepted, as designed.

## Offline measurements

Two evaluators ran every job except A1's: plutigo v0.13.5's CEK machine and Scarab's evaluator (e519af4bb), with quantum-dingo's PlutusV3 cost model and protocol 12. The units were identical on every job. Every validator context also ran on gouroboros's ledger path (the one Dingo runs), with the same units. Per-case figures are in `measurements/`.

**ML-DSA-44: 950 jobs.**
- They were:
  - reg-core on 226 keys, plus 4 bad keys;
  - the spend core on 230 cases: 120 valid, 60 tampered, and 50 NIST ACVP sigVer and official.json cases;
  - 170 wrong-D cases, 10 of them the forgeries described above;
  - 145 policy contexts and 175 vault contexts.
- 930 of the 950 returned the verdict in their job file. The other 20 are the wrong-D case "long" (D with one byte appended). The spend core returns true there, the same verdict as for D, because it reads only D's first 15,712 bytes. The vault cannot reach that case: it checks blake2b_256 over the whole datum.
- A1's core also ran on the same 230 spend cases, on plutigo only, for the comparison.

| ML-DSA-44 | Memory | Steps |
|---|---|---|
| registration, P on 20 keys | mean 9,672,952, max 9,715,689 | mean 5,021,892,089, max 5,034,893,068 |
| reg-core alone, 226 keys | 9,610,620 to 9,717,286 | 4,984,688,346 to 5,017,422,582 |
| vault spend, 20 keys | mean 5,824,192, max 5,837,620 | mean 3,798,372,487, max 3,812,870,886 |
| vault spend, certificate as the second reference input | max 5,856,787 | max 3,823,042,563 |
| saving against A1's core, 121 paired valid cases (messages of 6 to 1,019 B) | 6,392,917 to 6,499,583 (mean 6,432,838) | 3,547,177,534 to 3,579,911,770 (mean 3,559,627,033) |
| burn | 691,871 | 202,236,411 |

**ML-DSA-65: 8,010 core runs, 5,045 spend-core jobs and 2,864 validator contexts.**
- The core runs:
  - coreA, coreB in the slots64 and slots32 forms, and coreC, each on 2,000 keys;
  - coreB on 10 forged sample sets.
- The spend-core jobs:
  - 1,700 keys with 32-byte messages, 100 vault-message and Python-built valid cases, 30 messages up to 1,024 B;
  - 60 tampered cases, 239 malformed or out-of-range cases, and 641 single edits of one valid case;
  - 45 ACVP sigVer cases, plus 30 ACVP M′ cases on a test build;
  - 1,800 wrong-D cases;
  - 400 runs of the slots32 and dense forms.
- All verdicts were as expected. One set needs explaining: 21 of the 200 cases that flip one t1 bit of pk inside D return true. The spend core takes tr from D and does not hash pk, so a low t1 bit can change and the signature still verifies. The certificate catches it: the vault context with that change was refused, 32 of 32.

| ML-DSA-65 | Memory | Steps |
|---|---|---|
| coreA, 2,000 keys | 8,961,636 to 9,122,126 | 4,365,833,978 to 4,411,492,912 |
| coreB (slots64), every key | 4,005,165 | 7,588,204,742 |
| coreC, every key | 8,996,748 | 3,267,151,816 |
| spend core, 1,906 valid signatures on 32-byte messages, worst | 9,816,801 | 6,614,398,971 |
| stage A, estimated worst: coreA's worst plus PA's constant overhead (22,541 / 34,632,109) | 9,144,667 (65.32%) | 4,446,125,021 (44.46%) |
| vault spend, estimated worst: the spend core's worst plus the vault's constant overhead (96,611 / 113,347,076) | 9,913,412 (70.81%) | 6,727,746,047 (67.28%) |

The estimated rows add a measured worst core to a measured constant overhead; neither was run as one transaction.

## Local network

There were five nodes on magic 42 with quantum-dingo's protocol parameters: three Dingo 14accd2 nodes (a relay and two forging pools) and two Scarab e519af4bb nodes (a forging producer and a follower). The parameters included 14M / 10B, maxTxSize 65,536, the fee constants, coinsPerUTxOByte 4,310 and refInputsCostPerDatumByte 0. Per-transaction rows are in `measurements/lab-transactions.tsv` and `measurements/lab-negatives.tsv`.

- **Valid transactions.** All five nodes held every valid transaction: 13 at -44 and 29 at -65. The -65 transactions include a second key's registration and the return of the pieces.
- **Final tips.** The five tips ended equal: slot 698, `a19a172f…`, at -44; slot 1114, `5b26cd28…`, at -65.
- **Units.** On every script transaction, the four evaluation paths gave identical units.
- **Who forged which blocks.** Scarab forged the blocks holding these script transactions: at -44, the second spend and a look-alike mint; at -65, stage B, the second key's stages A and C, and the TB burn. Dingo forged the blocks holding the rest.
- **Exact declarations.** Some transactions declared exactly their measured units: at -44 the registration and the first spend, at -65 stages A to C and the first spend. Each was also sent declaring one unit less of memory, then one less of steps. All five nodes refused both (OutOfBudget), then accepted the exact declaration.
- **Negative cases.** There were 20: 5 at -44 and 15 at -65. They were:
  - a tampered signature;
  - another key's certificate;
  - pieces reordered, missing, mixed or duplicated;
  - forged matrices with a genuine, look-alike or unregistered certificate;
  - a stage C without TB, with trs5 changed, or with stages of two keys;
  - stages minting another key's name.

  All five nodes refused each of them. Dingo reported "error explicitly called" and Scarab `CekError ErrorTerm`, and the failing units were equal on all four paths.

## Against the single-transaction guard (A1)

| | A1 spend (2026-12-24, `1b4911f8…`) | ML-DSA-44 split, vault spend 1 | Change |
|---|---:|---:|---:|
| memory | 12,220,497 | 5,815,286 | −6,405,211 (−52.41%) |
| steps | 7,327,420,826 | 3,795,852,664 | −3,531,568,162 (−48.20%) |
| size | 6,558 B | 6,590 B | +32 B (the certificate reference input) |
| fee | 1,887,833 | 1,202,476 | −685,357 (−36.30%) |
| vault output, minimum ada (computed) | 1,473 B, 7,038,230 (datum pk and tr) | 80 B, 1,034,400 (datum n) | |

- **What the split adds.**
  - Once per key: the registration, with a fee of 2,212,149 lovelace and the certificate deposit of 71,033,110.
  - Once for all keys: P's publication, with a fee of 744,981 and a deposit of 41,712,180.
- **When it pays off.** Counted in fees, the registration is paid back from the 4th spend under one key. Counting P's publication as well, it is paid back from the 5th.
- **Reference scripts.** The split vault's reference script holds 33,880,910 lovelace; A1's held 48,866,780.
- **ML-DSA-65 has no one-transaction comparison.** Its one-transaction verifier, measured offline at 21,582,045 / 17.19B (median), exceeds both per-transaction limits.

## Costs and deposits

| | ML-DSA-44 | ML-DSA-65 |
|---|---|---|
| Once for all keys: reference scripts | P and vault; fees 1.410014 ada; deposits 75.593090 ada | PA, PB, PC and vault; fees 2.261272 ada; deposits 96.453490 ada |
| Once per key: fees | 2.212149 ada (one transaction) | 8.527339 ada (stages A to C 5.082809, two pieces 3.444530) |
| Once per key: deposits left on chain | certificate 71.033110 ada | certificate 10.158670 ada, two pieces 137.441590 ada each; 285.041850 ada in all |
| Once per key, temporary | | TA and TB, 1.150770 ada each, returned by the burns (fees 1.304173 ada) |
| Per spend | fee 1.20 ada | fee 1.67 to 1.68 ada |

- **Fee of an ML-DSA-65 spend.** For spend 1 the fee is 1,671,328 lovelace, made of these parts:
  - size: 44 × 7,593 + 155,381 = 489,473;
  - memory: 10,200,000 × 0.0577 = 588,540;
  - steps: 6,900,000,000 × 0.0000721 = 497,490;
  - the vault's reference script: 6,255 × 15 = 93,825;
  - a margin of 2,000.
- **Datums read from reference inputs.** The 63,456 bytes cost nothing, because quantum-dingo's refInputsCostPerDatumByte is 0. A per-byte charge, if set, would apply to those bytes (15,712 at -44).
- **What is left on chain.** All the reference scripts, both certificates and the two -65 pieces are still unspent, held by test ML-DSA-44 keys. Any later vault for these two keys can use them.

## Reproduce

```
cd harness && go build -o mldsasplit . && cd ..     # Go 1.27.4; modules as pinned in go.mod and go.sum
(cd mldsa44 && MLDSASPLIT=../harness/mldsasplit ./build.sh out)
for s in policy vault; do cmp mldsa44/out/$s.flat.hex mldsa44/scripts/$s.flat.hex; done
(cd mldsa65 && MLDSASPLIT=../harness/mldsasplit ./build.sh out)   # prints PA, PB, PC and the vault's hash
for s in policyA policyB policyC vault; do cmp mldsa65/out/$s.flat.hex mldsa65/scripts/$s.flat.hex; done
python3 -c 'import hashlib,sys; f=bytes.fromhex(open(sys.argv[1]).read()); c=b"\x59"+len(f).to_bytes(2,"big")+f; print(hashlib.blake2b(b"\x03"+c,digest_size=28).hexdigest())' mldsa65/out/vault.flat.hex
```

- **What the builds need.** Both builds need Python 3 and its standard library, and the harness for `encode` and `apply`. Each reproduces the published scripts byte for byte.
- **Script files.** In `scripts/`, `*.cbor.hex` is the flat program as a CBOR byte string, the form a witness or reference script holds. `*.hash` is blake2b-224 of 0x03 followed by those bytes.
- **Checking the published data.** The public data of both keys is in `mldsa44/data/` and `mldsa65/data/`. A few lines of Python with `hashlib` check it:
  - at -44: D[0:64] = SHAKE256(pk, 64), D[64:1376] = pk, and blake2b_256(D) = n;
  - at -65, with tr = SHAKE256(pk, 64): the certificate datum is tr ‖ pk; TA's name is nameA = H("s65A" ‖ H(pk) ‖ H(smp) ‖ trs5); TB's is nameB = H("s65B" ‖ H(smp) ‖ H(A-piece1 ‖ A-piece2)); and n = H("s65C" ‖ tr ‖ pk ‖ H(A-piece1 ‖ A-piece2)).
- **Checking the transactions.** Each file in `transactions/` is a whole transaction. Its id is blake2b-256 of the body's CBOR bytes. Its outputs, reference scripts, mint and redeemers can be decoded and compared with `results.tsv` and `scripts/`.
- **What is not published.** The transaction builder, the forgery tool, the run logs and the keys are not published.
- **The harness's other commands.** The harness also generates test keys and cases, builds script contexts, and runs batches on plutigo with or without the ledger path; `harness/main.go` and `harness/ctx.go` describe them. Its `forged-*` context variants read a file of forged matrices made by the unpublished tool.

## What this does not show

- **Mainnet's 16,384-byte transaction limit.** The ML-DSA-44 registration (21,837 B), ML-DSA-65 stage B (28,029 B) and the two piece transactions (35,611 B each) exceed it. Every spend fits: 6,590 B and 7,593 B. Ways round it were sized but not built:
  - **ML-DSA-44.** A mint-only registration (about 2.0 KB, estimated), with D in two plain outputs of 8,247 B (computed) that the vault hashes together.
  - **ML-DSA-65.** PB would read smp from reference inputs instead of its redeemer. The pieces would be at most about 11.5 KB with an ML-DSA-44 payer witness, which means 6 pieces in the slots64 form. Each extra reference input adds roughly 8M steps and 30K memory to the spend (estimated from a measured three-piece context).

  Mainnet's other parameters were not queried.
- **Worst cases are estimated.** The worst-case rows add measured parts. Inputs that push SampleInBall or the hint count further were not searched.
- **Paths not exercised.**
  - At -44, the scalar SampleInBall's second block never ran. It needs more than 128 position bytes, which has negligible probability at τ = 39 (estimated).
  - Neither certificate token's burn was sent to a network; it ran in offline contexts only.
  - The return of the -65 pieces ran in the lab only.
  - The slots32 form was measured offline only.
- **The Haskell evaluator and ledger were not run.** The units come from Dingo's path, plutigo and Scarab's evaluator.
- **No public block from the Scarab pool.** None of the public blocks holding these transactions was forged by the network's Scarab pool.
- **The cores' correctness rests on tests.** That is FIPS 204 models, ACVP vectors, rejection sets and two evaluators. It is not proven.
- **Not reviewed or audited.** The design and the argument above have not been reviewed by anyone else. Neither the prototype nor the verifiers inside it is audited.
- **The example wrapper's message.** The vaults sign the challenge's example wrapper message, which commits to the spent output's reference and the outputs only. The challenge describes that wrapper as not an audited contract or a recommended design. Everything here ran with test funds.

## Files and provenance

- `results.tsv`: the 24 public transactions, with full block hashes and seconds to inclusion.
- `transactions/`: their CBOR.
- `measurements/`:
  - `offline-summary.tsv`: every offline set, with its count, verdicts, range of units and agreement;
  - `mldsa44-offline-jobs.tsv`: the ML-DSA-44 jobs, and A1's core on the same spend cases;
  - `mldsa65-spend-valid.tsv`: the spend core on the 1,906 valid ML-DSA-65 signatures (10 of them the forger's, valid under their D′);
  - `mldsa65-coreA.tsv`: coreA on 2,000 keys;
  - `lab-transactions.tsv` and `lab-negatives.tsv`: the local network.
- `mldsa44/`: `src/`, `tools/try15/`, `record/`, `build.sh`, `scripts/`, `data/`, `NOTICE` and `LICENSE`. It is derived from improve.blue (commit `04340edc0ddbc052a72b2e71e4f81b03e0a544b9`, Apache-2.0): the record verifier `colll78-v8-20261218` (by colll78, building on `maxalexweber1-try15-20261215`) and try15's tools.
- `mldsa65/`: `gen/`, `src/`, `build.sh`, `scripts/`, `data/`, `NOTICE` and `LICENSE`. It is derived from the same commit: logicalmechanism-try-20261210's generator (Apache-2.0), re-parametrised for ML-DSA-65. With `MLDSA_PARAM=44` the changed generator still writes the submission's program byte for byte.
- `harness/`: this project's Go harness, over plutigo v0.13.5 and the gouroboros commit Dingo 14accd2 pins.
- Each `NOTICE` lists what is borrowed, what changed and what is new. Each `LICENSE` is the upstream repository's.
