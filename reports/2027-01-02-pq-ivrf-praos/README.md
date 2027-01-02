# A hash-based indexed VRF in the Praos header: sizes, a demo and open questions

**Status: proposal for discussion, not a design.** Nothing here is implemented in a node, and no cryptographer has reviewed it. The demo is a Python program that anyone can run; it is not a security argument.

Dingo's benchmark of the post-quantum prototype reports a 6,148 B LaV public key, a 13,974 B proof and 4.1 ms verification. Its Praos harness reports a mean header of 24,757 B and attributes about 20.3 kB of it to the VRF ([Dingo #7792, comment of 18 December 2026](https://github.com/blinklabs-io/dingo/issues/7792#issuecomment-7842850817)). This report asks whether the hash-based indexed VRF (iVRF) of Esgin, Ersoy, Kuchta, Loss, Sakzad, Steinfeld, Yang and Zhao could take LaV's place. The scheme is section 3.1 of "A New Look at Blockchain Leader Election: Simple, Efficient, Sustainable and Post-Quantum" (ASIA CCS 2023, [ePrint 2022/993](https://eprint.iacr.org/2022/993)).

| | Public key | Proof | Verification |
|---|---:|---:|---|
| LaV (Dingo #7792) | 6,148 B | 13,974 B | 4.1 ms |
| iVRF, 2^23 slots per key | 32 B | 768 B | 25 hash calls, given the input digest |

## The scheme, as adapted here

- **Key.** A pool derives one 32-byte secret value per slot from a seed, hashes each into a leaf, and builds a Merkle tree over the leaves. The 32-byte root is the public key.
- **Evaluation in slot s.** The input is Praos's: the hash of the 8-byte big-endian slot followed by the epoch nonce. The output is `v = H("ivrf-out" ‖ value_s ‖ input)`. The proof is value_s and its Merkle path, 32·(1 + height) bytes.
- **Verification.** Hash the value into a leaf, fold the path up to the root, compare with the registered root, and recompute the output. A header would carry the value and the path; a receiver derives the output from them and the input.
- **Leader value and nonce value.** As Praos derives them today: the leader value is the integer `H("L" ‖ v)`, and the nonce contribution is `H(H("N" ‖ v))` ([cardano-ledger 89d02d31, `Praos/VRF.hs` lines 64–134](https://github.com/IntersectMBO/cardano-ledger/blob/89d02d31f78cb8116866d10683f08e78c8d40e59/libs/cardano-protocol/src/Cardano/Protocol/Praos/VRF.hs#L64-L134)).

One index per slot is the paper's case t = 1. The mapping of indices to slots, the input and the two derived values are our adaptation, not the paper's.

| Tree | Proof | Slots covered, at 1 s |
|---|---:|---:|
| 2^19 | 640 B | 6.07 days |
| 2^20 | 672 B | 12.14 days |
| 2^23 | 768 B | 97.09 days |
| 2^25 | 832 B | 388.36 days |

For scale only: Dingo's VRF-free Tachys runs reported mean post-quantum headers of 4,488 B, or 1,923 B with compact KES and certificate reuse (same comment). A 768 B proof on top gives about 5.3 kB and 2.7 kB. No wire format is defined here.

## What we read

1. **The paper's theorems.** Uniqueness under collision resistance (Theorem 4.1), pseudorandomness under a pseudorandom generator and a PRF property of the hash family (4.2), unbiasability under everywhere preimage resistance (4.3). None of the three uses a random oracle. They are stated for the authenticated construction of section 3.2, of which the paper calls 3.1 a special case. They are asymptotic statements about a hash family sampled by an honest parameter generation: not a security level for BLAKE2b-256, and not a statement about Praos.
2. **What Praos asks of its VRF** (David, Gaži, Kiayias, Russell, [ePrint 2017/573](https://eprint.iacr.org/2017/573), section 3.2). Praos says the usual VRF definition "is too weak for our purposes": it needs a simulation-based definition, proofs that are "simulatable without knowlege of the VRF output", and unpredictability under malicious key generation. It realises that functionality in the random oracle model under CDH (Theorem 2). Its footnote 4 adds that "a weaker condition of mere unpredictability can be sufficient for the security of our protocol".
3. **The published attack on X-VRF is on a different construction.** Bodaghi and Safavi-Naini, "Breaking X-VRF" (Financial Cryptography 2024), attack the uniqueness of the WOTS+ signature inside X-VRF, and the attack needs a known hash collision. Section 3.1 of iVRF contains no WOTS+ signature.
4. **When a registered VRF key takes effect** (cardano-ledger 89d02d31, tag `cardano-ledger-conway-1.25.0.1`). Election in epoch e reads the "set" snapshot ([`LedgerState/Types.hs` line 693](https://github.com/IntersectMBO/cardano-ledger/blob/89d02d31f78cb8116866d10683f08e78c8d40e59/eras/shelley/impl/src/Cardano/Ledger/Shelley/LedgerState/Types.hs#L693)), which is the "mark" snapshot taken at the start of e−1 ([`Rules/Snap.hs` lines 96–100](https://github.com/IntersectMBO/cardano-ledger/blob/89d02d31f78cb8116866d10683f08e78c8d40e59/eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/Snap.hs#L96-L100)), and the VRF key hash comes from that snapshot ([`State/SnapShots.hs` line 698](https://github.com/IntersectMBO/cardano-ledger/blob/89d02d31f78cb8116866d10683f08e78c8d40e59/libs/cardano-ledger-core/src/Cardano/Ledger/State/SnapShots.hs#L698)). For a certificate included in epoch r:

   | Certificate in r | First mark snapshot with the new key | Earliest election epoch |
   |---|---|---|
   | New pool | start of r+1 | r+2 |
   | Existing pool changes its VRF key | start of r+2 | r+3 |

   A changed key is one epoch later: a re-registration is stored as future parameters ([`Shelley/Rules/Pool.hs` lines 287–297](https://github.com/IntersectMBO/cardano-ledger/blob/89d02d31f78cb8116866d10683f08e78c8d40e59/eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/Pool.hs#L287-L297)), which are activated at the epoch boundary ([`Rules/PoolReap.hs` lines 137–155](https://github.com/IntersectMBO/cardano-ledger/blob/89d02d31f78cb8116866d10683f08e78c8d40e59/eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/PoolReap.hs#L137-L155)) after that boundary's snapshot is taken ([`Conway/Rules/Epoch.hs` lines 289–294](https://github.com/IntersectMBO/cardano-ledger/blob/89d02d31f78cb8116866d10683f08e78c8d40e59/eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Epoch.hs#L289-L294)). These are earliest epochs: a new pool also needs a delegator in the snapshot, and a later re-registration can replace pending parameters.
5. **When the epoch nonce is fixed** ([ouroboros-consensus 82ecba32, `Protocol/Praos.hs` lines 451–462 and 509–515](https://github.com/IntersectMBO/ouroboros-consensus/blob/82ecba329d7d054340bf707d44fe6e9ac27cec40/ouroboros-consensus-protocol/src/ouroboros-consensus-protocol/Ouroboros/Consensus/Protocol/Praos.hs#L451-L515)). The nonce of e is the candidate nonce combined with a block hash latched at the start of e−1. A block in e−1 updates the candidate only if its slot is more than the randomness stabilisation window before e; the window is ⌈4k/f⌉ slots ([`StabilityWindow.hs` lines 28–35](https://github.com/IntersectMBO/cardano-ledger/blob/89d02d31f78cb8116866d10683f08e78c8d40e59/eras/shelley/impl/src/Cardano/Ledger/Shelley/StabilityWindow.hs#L28-L35)). With mainnet's k = 2,160, f = 0.05 and 432,000-slot epochs, blocks in the first 259,200 slots of e−1 can contribute to the candidate for e, and on a given chain both components are fixed for the remaining 172,800 slots.
6. **Together.** A key first used in epoch e was fixed at the start of e−1 or earlier, and blocks after that point still contribute to the nonce of e. So the existing snapshot schedule already places registration before the nonce, provided the protocol reads the root from that same snapshot.
7. **Duplicate VRF keys.** From protocol version 11 the ledger refuses a new pool whose VRF key hash is already registered ([`Shelley/Rules/Pool.hs` lines 251–273](https://github.com/IntersectMBO/cardano-ledger/blob/89d02d31f78cb8116866d10683f08e78c8d40e59/eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/Pool.hs#L251-L273), [`Shelley/Era.hs` line 262](https://github.com/IntersectMBO/cardano-ledger/blob/89d02d31f78cb8116866d10683f08e78c8d40e59/eras/shelley/impl/src/Cardano/Ledger/Shelley/Era.hs#L262)). Under the Conway rule a re-registration may use the pool's active hash or a hash absent from the registry. Dijkstra requires exactly one registered occurrence for the pool's own active or pending hash, and any other proposed hash to be absent ([`Dijkstra/Rules/Pool.hs` lines 262–297](https://github.com/IntersectMBO/cardano-ledger/blob/89d02d31f78cb8116866d10683f08e78c8d40e59/eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Rules/Pool.hs#L262-L297)).

## What the demo shows

`ivrf_demo.py` implements the scheme and six experiments with BLAKE2b-256 from the Python standard library; `output.txt` is its output. Experiments 4 to 6 use one epoch of 86,400 slots and f = 0.05, as on quantum-dingo. The counts are deterministic for the fixed seeds and nonces in the program.

- **Accept and refuse (2).** An honest proof is accepted. Refused: the same proof in the next slot, another slot's value under this slot's path, an altered output, an altered path, another key's root, an index past the tree. (The program's verifier takes a claimed output and compares it with its recomputation.)
- **Cost (3), CPython, one core.** Key generation is 3N − 1 hash calls: 2.21 s at 2^20, and by extrapolation (not run) about 18 s at 2^23. At 2^20 evaluation took 4.0 µs and verification 16.2 µs, input hashing included; verification repeats one warm proof. A whole tree is 2N − 1 digests, 512 MiB at 2^23; the paper describes keeping part of it. The paper's ten hours at 2^23 is for the authenticated variant, and it says most of that is Falcon key generation.
- **One output feeds both the leader check and the nonce (4).** Slots led against expected: 37 / 44.3, 213 / 221.3 and 886 / 881.8 at relative stake 0.01, 0.05 and 0.20. The threshold uses 100-digit decimals, not the reference's fixed-point comparison.
- **Why the root must precede the nonce (5).** With the nonce known first, the best of 256 seeds led 64 slots against 44.3 expected (mean over the 256: 44.6). Under eight other nonces that seed led 42.6 on average. This shows selection after the fact; it does not measure the entropy available at a real registration cutoff.
- **One root under two pool ids (6).** A value published in a block verifies, with its path, under the same root whichever pool presents it. With Praos's input, a second pool id holding the same root had a verifying proof under its own threshold in all 79 of the first pool's led slots (equal stake). With the pool id hashed into the input, the reused proof still verified in 94 of 94 slots, and was under the second pool's threshold in 0. No registration or chain is modelled.

The demo departs from section 3.1 in two ways: a fixed BLAKE2b-256 with domain tags in place of a sampled hash family, and each secret value computed as a hash of seed and index in place of an iterated generator.

## Open questions

A. **Does iVRF give the VRF that Praos's analysis assumes?** The paper proves game-based properties: uniqueness, pseudorandomness for an index never queried to the evaluation oracle during the game, and unbiasability (the adversary fixes key, index and target output, then a uniform input is drawn). Praos asks for a simulation-based functionality (item 2). Two specific points:
   - In section 3.1 the proof contains the per-index value and its Merkle path, and the output hashes that value together with the input. Can such a proof be simulated without knowing the output, other than by programming the hash as a random oracle? Separately, for maliciously generated keys, does iVRF meet the weaker unpredictability condition of footnote 4?
   - The paper's unbiasability is adapted from Esgin et al. (FC 2021). Brandt ([ePrint 2025/766](https://eprint.iacr.org/2025/766), section 1) reports that Giunta and Stewart (Eurocrypt 2024) identified issues with the FC 2021 definition. Brandt also says that the FC 2021 definition assumes a trusted setup, and that the Praos functionality cannot be instantiated in the UC plain model. Does iVRF meet either Giunta–Stewart notion, and which notion does Praos need?
B. **Adaptive corruption.** The paper assumes no corruption within a round, and t = 1 is its standard period-based setting. Whoever holds the seed can compute the pool's schedule for every epoch whose nonce is known. Does Praos need past values erased (the paper's iterated generator), and is that worth specifying?
C. **Renewal.** A tree has a fixed life, and a changed key registered in epoch r can first be used in r+3. On mainnet 2^23 slots (8,388,608) covers one KES lifetime (62 × 129,600 = 8,035,200). Should the certificate carry the root's first slot, so that the next root can be registered while the current one is in use?
D. **What the verifier reads.** Today the header carries the VRF key and the ledger holds its hash. With a root, is it read from the snapshot alone, and is the index the slot minus the root's first slot?
E. **Tree size.** One long-lived tree, or one per epoch (640 B at 2^19 for mainnet's 432,000 slots, and a registration every epoch)?
F. **Duplicate roots.** In experiment 6 the second pool id reused the first pool's proof under their shared root. Is the existing duplicate rule (item 7) enough, for example against a copy of a root registered before the original?

## Related work

- **Ethereum EIP-8321, "Hash-Chain RANDAO"** ([draft](https://eips.ethereum.org/EIPS/eip-8321), created 5 July 2026). A validator commits to the tip of a hash chain and reveals one link per proposed block into the RANDAO mix. A registration becomes active three epochs after inclusion, so that the chain is fixed before the seed of any duty it serves. The EIP notes that commitments are copyable and says that, with its hash accumulator, mixing a copied reveal again does not cancel the earlier contribution. It also says that a reveal exposed in an orphaned block remains the validator's required next contribution. It is a commit-reveal scheme for the mix, not a VRF, and it does not cite iVRF.
- **Brandt, "Unbiasable Verifiable Random Functions from Generic Assumptions"** (ePrint 2025/766). Constructions meeting the Giunta–Stewart unbiasability notions from generic assumptions, without setup. Read for its account of the definitions (question A); its constructions are not evaluated here.
- **Lai, Yu and Zhou, "Triple Cryptanalysis of Isogeny-Based VRFs from Asiacrypt 2025"** ([ePrint 2026/1623](https://eprint.iacr.org/2026/1623)). Attacks on a different post-quantum VRF family; it does not concern iVRF.

## Limits

- No implementation in a node, no header or certificate encoding, no measurement on the JVM or in Go.
- The demo is not constant time and not for production use. Its timings are CPython's.
- Experiments 4 and 6 use one seed and one nonce each; experiment 5 uses 256 seeds under one nonce and one seed under eight more. None is a statistical test.

## Reproduce

`python3 ivrf_demo.py` runs all six experiments with the parameters used for `output.txt`; experiment 3's times vary by machine. `python3 ivrf_demo.py --quick` uses smaller parameters. Python 3.8 or later, standard library only. The seeds in the program are fixed labels, not keys of any pool.
