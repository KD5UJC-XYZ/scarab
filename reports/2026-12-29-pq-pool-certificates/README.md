# Pool certificates with post-quantum witnesses: transaction size against maxTxSize, and when rewards and pledge follow a change

**Status: draft.** Run on 2026-12-29 on local networks of three Dingo and two Scarab nodes (magic 42). Nothing was sent to quantum-dingo or any other public network. This is an unaudited prototype, run with test keys and test funds.

A pool's parameters change by re-registration, which the cold key and every owner must witness. CIP-0175 as #1373 revises it (read at 8ea954b5) adds cold-credential rotation and an optional pool update certificate, and keeps the staged timing: reward account and owner changes take effect "Next epoch boundary, as staged pool parameters today" (`CIP-0175/README.md:336`). This report measures three things those texts depend on, with every key already post-quantum:
- how large a pool registration is, and how many owners fit mainnet's 16,384-byte transaction limit;
- after a reward-account change, at which boundaries the old account and the new one are paid;
- after an owner change, at which boundaries the pledge is met.

| Question | Result | Basis |
|---|---|---|
| Size of a registration witnessed by its cold key, a fee payer and k owners, all one algorithm, no metadata | per owner: ML-DSA-44 +3,777 B from 11,503 B at k = 1; ML-DSA-65 +5,306 from 16,090; FN-DSA-512 +1,608 from 4,996; SLH-DSA-SHA2-128s +7,932 from 23,968 | **run**: 61 transactions built, 13 sent on one network and 4 on another; a size model matches all 61 to the byte (**computed**) |
| Owners that fit 16,384 B | ML-DSA-44 2, ML-DSA-65 1, FN-DSA-512 8, SLH-DSA none | on a network with maxTxSize 16,384 (Dingo, Scarab), **run** for ML-DSA-44 (two owners accepted, three refused) and for ML-DSA-65's one-owner fit; the other bounds **computed** |
| The first registration over 16,384 B (ML-DSA-44, three owners, 19,057 B) and SLH-DSA with one owner (23,968 B), on that network | refused by all five nodes | **run** (Dingo, Scarab), a stated experiment |
| The same shapes up to 63,598 B under maxTxSize 65,536 | accepted and included on all five nodes | **run** (Dingo, Scarab) |
| A reward-account change made in epoch n | the new account was first paid at the boundary into n+5 in all three changes; before that the reward went to the old account (at n+1 to n+4 for the change made in epoch 3), or to the treasury once the old account was deregistered | **run** (Dingo, Scarab); the rule **read** in Scarab and in cardano-ledger's source |
| The old account deregistered in the epoch of the change | the pool's reward at n+1 to n+4, 128.981826 ada, went to the treasury | **run**; separated from the treasury's ordinary growth to the lovelace (**computed**) |
| Owners changed to a key with no stake, funded three epochs later | pool reward 0 at two boundaries, where 44.942966 ada was due had the pledge been met (computed), left in the reserves; the pool kept forging | **run** (Dingo, Scarab) |
| Owners changed to a key that already held the pledge | no boundary unpaid | **run** (Dingo, Scarab) |

Each experiment ran once: three reward-account changes on one network, one owner change to a funded key and one to an unfunded key. The five nodes of a network agree on one chain; they are not five independent trials.

Marks: **run** = measured on the local networks, with the implementations named; **computed** = arithmetic on measured values, shown; **read** = from source at a pin, with file:line. Pins: D = Dingo 14accd2, G = gouroboros 30c41160 (Dingo's pin), S = Scarab e519af4bb with paths under `ledger/src/main/scala/xyz/kd5ujc/scarab/ledger/`. CIP texts: #1373 at 8ea954b5, #1346 at d80dde2f, CIP-0206 at 09adeffd.

## What was run

- **Nodes.** Each network had five nodes: three Dingo 14accd2 (a relay and two forging pools, pool1 and pool2) and two Scarab e519af4bb (the producer forging pool3, and a follower). Each transaction was built against the Dingo relay and sent to one node, Dingo pool1 or the Scarab producer as `steps.tsv` and `r1-sizes.tsv` say. The two over-limit registrations on C were sent to all five. Each was then looked up on all five.
- **Rules.** Dijkstra era, protocol 12, native post-quantum vkey witnesses only, no Ed25519 anywhere. quantum-dingo's protocol parameters: maxTxSize 65,536, minFeeA 44, minFeeB 155,381, minPoolCost 340 ada, poolDeposit 500 ada, rho 0.003, tau 0.2, a0 0.3, nOpt 2. 600-slot epochs of 1 s slots, k = 5, active-slot coefficient 0.1, maxLovelaceSupply 2,000,000 ada, reserves 100,000 ada at genesis.
- **Genesis pools.** pool1 to pool3 have FN-DSA-512 cold keys. Their reward accounts are the ML-DSA-44 stake keys st1 to st3, and each st key delegates 300,000 ada to its own pool, as the pool's only delegator. Owners none, pledge 0, cost 0, margin 0.
- **The four networks.**
  - **B**: the registration sizes. It was stopped after these transactions were included, and none of its later reads is used.
  - **C**: B's genesis but for maxTxSize 16,384, a stated experiment to see each node's verdict on the first over-limit registration. It ran for about 100 slots.
  - **A**: the reward-account changes, and the owner change to a funded key.
  - **D**: the owner change to an unfunded key.
- **Agreement.** On A and D each epoch's read was taken on all five nodes, and the five reported the same ledger values (`measurements/epoch-reads.tsv`). At the end of A and of D all five nodes had the same tip, and the Scarab producer's chain held every block of the relay's (on A, with one more at its tip).
- **Witness encoding.** Each witness is a vkey witness `[key, signature]` whose two byte strings are CIP-0206 objects, `version ‖ algId ‖ kind ‖ body` with a 4-byte header (CIP-0206 lines 46-68): ML-DSA-44 1,316 + 2,424 B, ML-DSA-65 1,956 + 3,313, FN-DSA-512 901 + 670, SLH-DSA-SHA2-128s 36 + 7,860. FN-DSA-512 (algId 0xF001) is quantum-dingo's addition and not in CIP-0206's table. This is not #1346's `pq_witness = [alg_id, vkey, signature]` in a new witness-set entry 9 (#1346 lines 286-291). That encoding was not built; it would change each witness by a few bytes.

## Registration size

Shape (`r1-sizes.tsv`): one pool registration certificate with pledge 1,000 ada, cost 340 ada, margin 1/100, one IPv4 relay and no metadata; one input and one output, both the fee payer's; reward account the first owner. The cold key, the fee payer and the k owners are distinct keys of one algorithm. Each owner witnesses the transaction, as the ledger requires for a registration that is new or changes anything but the voting key (**read**: G `ledger/common/rules.go:1100-1106`, S `era/dijkstra/DijkstraUTxO.scala:61-80`).
- `reg`: a new pool.
- `upd`: the same pool re-registered with cost 341 ada. Each `upd` was the same size as its `reg`.
- `rot`: `upd` with cost 342 ada and one more vkey witness, from a second key of the cold key's algorithm. Nothing in the body requires that witness: it is not a required signer, and no certificate field names the key. The shape has the witness set of a rotation that the old and the new cold key sign, and owners too. It is not a rotation certificate: #1373's rotation also names the new cold credential in the body (`CIP-0175/README.md:264, 270-273`), at least a 28-byte hash more. No implementation here has one.

sizeTxF in bytes (**run**: built against the Dingo relay), with every key already post-quantum. Bold cells are over 16,384 B.

| | k = 1 | k = 2 | k = 3 | k = 4 | k = 5 | per owner |
|---|---|---|---|---|---|---|
| ML-DSA-44 | 11,503 | 15,280 | **19,057** | **22,834** | **26,611** | 3,777 |
| ML-DSA-65 | 16,090 | **21,396** | **26,702** | **32,008** | **37,314** | 5,306 |
| FN-DSA-512 | 4,996 | 6,604 | 8,212 | 9,820 | 11,428 | 1,608 |
| SLH-DSA-SHA2-128s | **23,968** | **31,900** | **39,832** | **47,764** | **55,696** | 7,932 |
| `rot`, ML-DSA-44 | 15,250 | **19,027** | **22,804** | **26,581** | **30,358** | 3,777 |
| `rot`, ML-DSA-65 | **21,366** | **26,672** | **31,978** | **37,284** | **42,590** | 5,306 |
| `rot`, FN-DSA-512 | 6,574 | 8,182 | 9,790 | 11,398 | 13,006 | 1,608 |
| `rot`, SLH-DSA-SHA2-128s | **31,870** | **39,802** | **47,734** | **55,666** | **63,598** | 7,932 |

- **Size model** (**computed**). sizeTxF = 232 + 30k + the sum of the witnesses, each counted with its CBOR framing: 3,747 B for ML-DSA-44, 5,276 for ML-DSA-65, 1,578 for FN-DSA-512 and 7,902 for SLH-DSA. The framing is 7 B a witness, 6 B for SLH-DSA, whose 36-byte key takes a 2-byte header. 30 B is an owner's key hash in the certificate. The model gives all 61 built sizes to the byte, the mixed one included (`sizeTxF_model`). Everything but the witnesses is 262 to 382 B. The FN-DSA-512 signatures were 670 B in every transaction here.
- **Owners that fit 16,384 B.** ML-DSA-44: 2 (15,280 B, accepted on C). ML-DSA-65: 1 (16,090 B, accepted on C, 294 B to spare). FN-DSA-512: 8, at 16,252 B (computed). SLH-DSA: none. A cold key and a fee payer alone come to 16,036 B (computed), and every owner adds 7,932 B. With `rot`'s extra witness: ML-DSA-44 1 (15,250 B, built); ML-DSA-65 0 (16,060 B); FN-DSA-512 7 (16,222 B); SLH-DSA none (23,938 B with no owner). The last three are computed.
- **Witness byte budget** (computed from the model). With the smallest body, 16,384 B holds the bytes of 4 ML-DSA-44, 3 ML-DSA-65, 10 FN-DSA-512 or 2 SLH-DSA witnesses, whatever their roles. This is a byte budget, not a count of owners: the cold key, the fee payer and each signing owner are each one of these witnesses. A fifth ML-DSA-44 witness (18,735 B of witnesses), a fourth ML-DSA-65 or a third SLH-DSA does not fit with any body. Mixed algorithms add up the same way: an FN-DSA-512 cold key and fee payer with three ML-DSA-44 owners is 14,719 B, and with four it is 18,496 B.
- **Mixed case** (run). An FN-DSA-512 cold key, an ML-DSA-44 fee payer and four owners (ML-DSA-44, ML-DSA-65, FN-DSA-512, SLH-DSA): 24,180 B.
- **Accepted on 65,536.** Thirteen were sent on B: `reg`, `upd` and `rot` at k = 5 for each algorithm, and the mixed case, alternately to Dingo pool1 and the Scarab producer. All thirteen were accepted and included on all five nodes (run, Dingo and Scarab), up to 63,598 B. Both implementations accepted `rot`'s extra witness, which nothing required.
- **Over 16,384 (network C, run, Dingo and Scarab).**
  - Two controls were accepted and included on all five nodes: ML-DSA-44 with two owners (15,280 B, sent to Dingo pool1) and ML-DSA-65 with one (16,090 B, sent to the Scarab producer).
  - The first registration over the limit, ML-DSA-44 with three owners (19,057 B), was sent to each of the five nodes, and so was SLH-DSA with one owner (23,968 B). All five refused both.
  - For the 19,057-byte transaction, Dingo logged `transaction size too large: size 19057, max 16384` and Scarab `MaxTxSizeUTxO(Mismatch(19057,16384))`.
- **What #1373 changes about which witnesses a change needs** (read: `CIP-0175/README.md:264-266, 330-338`).
  - A rotation is witnessed by the current and the new cold credential, and "Pool owners do not sign a rotation".
  - Under the update certificate, relays, metadata and VRF keys need the cold credential only. Pledge, cost, margin, reward account and owners need the cold credential and the owners, and an owner change needs both the current and the new owners.

  For pledge, cost, margin or reward-account changes with unchanged owners, the signer counts above carry over to the update certificate. For an owner change, count the distinct keys in the union of the current and the new owners: replacing one owner with another key adds a signer although the certificate still names one owner. The update certificate's body was not built.
- **Rotation without owner witnesses** (computed). A rotation by re-registration that names k owners but carries only the two cold-key witnesses and the payer's would be 232 + 30k B plus three witnesses, plus the new credential's field (not built). With ML-DSA-44 that is 11,473 + 30k B. An SLH-DSA cold key rotating to another SLH-DSA key with an FN-DSA-512 payer comes to 17,614 + 30k B, over the limit. Under today's re-registration rule the owners sign as well, which gives the `rot` rows.
- **Not in these sizes.** Mainnet registrations usually carry pool metadata and often more relays (computed from the CBOR field sizes, not built). Metadata, a URL of up to 128 B and a 32-byte hash, adds 35 to 164 B; a further IPv4 relay with a port adds 11 B, and a DNS name more.

## Mainnet pools by number of owners

Read from the public Koios API (`pool_list` with status registered, then `pool_info`) in epoch 676, on 2026-12-29: 2,872 registered pools (`mainnet-owners.tsv`, made by `mainnet_owners.py`). Owners are the stake key hashes in a pool's registration.

| Owners | Pools | Pools with at least that many | Share of sampled active stake in pools with at least that many |
|---|---:|---:|---:|
| 1 | 2,463 | 2,872 | 100% |
| 2 | 328 | 409 | 22.1% |
| 3 | 42 | 81 | 7.6% |
| 4 | 27 | 39 | 6.1% |
| 5 or more | 12 | 12 | 1.8% |

The largest has 15 owners. Set against "Owners that fit 16,384 B" above (**computed**: a count joined to a measured size, not a run on mainnet), and taking the cold key, the fee payer and every owner under one algorithm in the measured shape:

- ML-DSA-44 (two owners fit): the 81 pools with three or more owners would not fit;
- ML-DSA-65 (one fits): the 409 with two or more;
- FN-DSA-512 (eight fit): one pool;
- SLH-DSA-SHA2-128s (none fits): all.

Mixing algorithms can raise or lower the number of owners that fit. Adding pool metadata or further relays increases the size of an otherwise identical registration.

The read is of a live list, not pinned to a block: the epoch and date describe when it was collected. Repeated reads within epoch 676 differed by a few pools (one gave 2,873 pools with 2,464 single-owner; another 2,467 single-owner and 324 two-owner), and the 81 with three or more was the same in each. The stake shares are of the active stake Koios reported for these pools, 74 of which reported none.

## Reward account change

Setup on A (run; `steps.tsv`). Each step was accepted by the node it was sent to and included on all five.
- **pool1.** Its reward account st1 (ML-DSA-44) changed to b1 (ML-DSA-44, registered in epoch 0 and delegating nowhere), by a re-registration in epoch 3 at slot 1861. st1 stays registered and keeps delegating its 300,000 ada to pool1.
- **pool2.** st2 changed to ra2 (ML-DSA-65) in epoch 0, at slot 159. ra2 then changed to b2 (FN-DSA-512) in epoch 5 at slot 3068, and at slot 3083 one transaction withdrew ra2's whole balance and deregistered it.
- **Each re-registration** keeps the pool's cold key and VRF key and sets cost 340 ada and margin 1/100.

Each pool's reward at each boundary was computed from the relay's reads and chain (`recompute.py`; formula below). At every boundary from 2 on, the computed reward of each pool equals, to the lovelace, the rise of exactly one account's balance, or the treasury's residual (table: **computed** rewards; destinations **inferred** from the balance changes the nodes reported).

| Boundary into | Blocks of epoch | pool1 reward (ada) | Went to | pool2 reward (ada) | Went to | Treasury residual (ada) |
|---|---|---|---|---|---|---|
| 2 | 0 | 25.517928 | st1 | 29.770916 | st2 | 0 |
| 3 | 1 | 30.030453 | st1 | 22.196422 | st2 | 0 |
| 4 | 2 | 14.560819 | st1 | 20.385147 | st2 | 0 |
| 5 | 3 | 26.218834 | st1 | 21.849028 | ra2 | 0 |
| 6 | 4 | 39.201372 | st1 | 24.682345 | treasury | 24.682345 |
| 7 | 5 | 20.605776 | st1 | 35.151031 | treasury | 35.151031 |
| 8 | 6 | 26.618635 | b1 | 35.024520 | treasury | 35.024520 |
| 9 | 7 | 27.014777 | b1 | 34.123930 | treasury | 34.123930 |
| 10 | 8 | 36.279213 | b1 | 24.576241 | b2 | 0 |
| 11 | 9 | 23.058654 | b1 | 27.382153 | b2 | 0 |

- **First credit to the new account at n+5** (run, Dingo and Scarab). In all three changes the new account was first paid at the boundary into n+5, for the blocks of epoch n+3:
  - pool1 at n = 3: st1 was paid at n+1 to n+4 (boundaries 4 to 7, for the blocks of epochs 2 to 5), b1 from 8;
  - pool2 at n = 0: st2 was paid at boundaries 2 to 4 (boundary 1 distributed no reward), ra2 from 5;
  - pool2 at n = 5: ra2 was deregistered in epoch 5, so its share at boundaries 6 to 9 went to the treasury; b2 was paid from 10.
- **Why** (read).
  - Dijkstra's epoch rule takes the mark snapshot while the pools' current parameters are still in force, and adopts the pending ones after it (S `era/rules/Epoch.scala:157-185`, POOLUPDATE last at `:335-336`, citing `Dijkstra/Rules/Epoch.hs`). Conway's takes SNAP before POOLREAP, which adopts the pending parameters (S `rules/ConwayEpoch.scala:129-135, 166-167`, `rules/PoolReap.scala:29-31`).
  - The go snapshot selects the account for the leader share (S `rules/Rewards.scala:253-259`). At payout, a reward addressed to an unregistered credential goes to the treasury (S `rules/NewEpoch.scala:126-138`).
  - So a change made in epoch n is current from n+1. It is first recorded in the snapshot taken at the boundary into n+2. That snapshot is go two epochs later, for the blocks of n+3, paid at the boundary into n+5.
  - cardano-ledger orders them the same way (read, a source comparison only). Dijkstra at df9c5805 takes SNAP and then POOLUPDATE, with the comment that pools adopt their future parameters only after the mark snapshot is taken (`eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Rules/Epoch.hs:234-258`). Conway at f649f975 takes SNAP before POOLREAP (`eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Epoch.hs:285-290`).
  - Dingo takes its reward inputs from the registrations in effect for the ended epoch (D `ledger/snapshot/rotation.go:48-53, 893-903`; read, not traced further). Its nodes paid the same amounts to the same accounts.
- **On mainnet** (computed). With 5-day epochs, the boundary into n+4 falls 15 to 20 days after the change and the boundary into n+5 falls 20 to 25 days after it, depending on when in epoch n the change is made. These are boundary dates; a payment also needs a reward to distribute.
- **Old account deregistered** (run, Dingo and Scarab). pool2's rewards at the boundaries into 6, 7, 8 and 9 went to the treasury (ra2 had no delegation of its own), 128.981826 ada in all. That is everything ra2 would have received, including the reward for epoch 4's blocks, earned before the change was made.
- **Separating that from the treasury's ordinary growth** (computed).
  - At each boundary the treasury grows by deltaT1 = floor(tau × (fees + deltaR1)), with deltaR1 = floor(min(1, blocks / 60) × rho × reserves) (read: S `rules/Rewards.scala:183-200`). It also receives the rewards of accounts that are no longer registered (read: S `rules/NewEpoch.scala:126-133`).
  - deltaT1 is computed from the relay's reserves and its chain: the blocks of the epoch two back and their fees. Every transaction on the chain is in `steps.tsv`, so every fee is known.
  - The residual, read minus deltaT1, is 0 at every boundary from 1 to 11 except 6 to 9, where it equals pool2's computed reward.
  - The reserves account for the rest. Their change equals -deltaR1 plus the pot less the rewards paid: the residual is 0 at every boundary of A from 2 to 11 (`boundaries.tsv`).

## Pledge through an owner change

Setup (run; `steps.tsv`). Each step was accepted and included on all five nodes. o2 is an ML-DSA-44 stake key, and the pledge is 1,000 ada throughout.
- **(a) The new owner holds the pledge before the change** (A, pool3, forged by the Scarab producer).
  - Owners [st3] from a re-registration in epoch 1; st3 delegates 300,000 ada to pool3.
  - In epoch 2, o2 was registered, delegated to pool3 and given 1,500 ada at a base address with o2 as its stake key.
  - Owners changed to [o2] in epoch 3.
- **(b) The new owner holds nothing at the change** (D, pool1, forged by Dingo pool1).
  - Owners [st1] from a re-registration in epoch 0.
  - o2 was registered and delegated to pool1 in epoch 0, with no funds.
  - Owners changed to [o2] in epoch 1, and o2 was given 1,500 ada in epoch 4.

The pledge is checked against the stake that the owners delegate to the pool in the go snapshot; if it is not met, the pool's reward is 0 (read: S `rules/Rewards.scala:217-228`, D `ledger/rewards/rewards.go:1300-1303`). By the timing above, owners set in epoch n are checked from the boundary into n+5. They are checked against the stake they held at the end of epoch n+1.

(a) A, pool3:

| Boundary into | Owners, pledge (current in epoch e-4) | pool3 reward (ada, computed) | Went to (inferred) |
|---|---|---|---|
| 2-5 | none, 0 | 30.588640 to 35.253141 | st3 |
| 6 | st3, 1,000 ada | 20.333040 | st3 |
| 7 | st3, 1,000 ada | 31.524643 | st3 |
| 8 | o2, 1,000 ada | 25.225596 | st3 |
| 9 | o2, 1,000 ada | 25.601007 | st3 |
| 10 | o2, 1,000 ada | 25.754645 | st3 |
| 11 | o2, 1,000 ada | 34.598873 | st3 |

(b) D, pool1:

| Boundary into | Owners, pledge (current in epoch e-4) | pool1 blocks | Reward if pledge met (ada, computed) | Went to (inferred) | Treasury residual | Reserves residual |
|---|---|---|---|---|---|---|
| 2 | none, 0 | 21 | 30.759574 | st1 | 0 | 0 |
| 3 | none, 0 | 18 | 26.256639 | st1 | 0 | 0 |
| 4 | none, 0 | 17 | 24.709701 | st1 | 0 | 0 |
| 5 | st1, 1,000 ada | 21 | 28.583218 | st1 | 0 | 0 |
| 6 | o2, 1,000 ada | 15 | 21.772356 | none | 0 | 21.772356 |
| 7 | o2, 1,000 ada | 16 | 23.170610 | none | 0 | 23.170610 |
| 8 | o2, 1,000 ada | 15 | 21.734010 | st1 | 0 | 0 |
| 9 | o2, 1,000 ada | 20 | 24.808923 | st1 | 0 | 0 |

- **(a) No gap** (run, Dingo and Scarab). o2 became pool3's current owner at the boundary into 4. The first payout using o2's snapshot was at the boundary into 8, and no boundary was unpaid.
- **(b) Two boundaries unpaid** (run, Dingo and Scarab).
  - pool1's reward was 0 at the boundaries into 6 and 7. Their go snapshots were taken at the boundaries into 3 and 4 (by the timing above); they name o2 as the only owner and hold no stake of o2's.
  - Had the pledge been met, the 15 and 16 blocks pool1 forged in epochs 4 and 5 would have earned 44.942966 ada (computed). No account received it.
  - Payment resumed at the boundary into 8, whose snapshot was taken at the boundary into 5 and holds the 1,500 ada o2 received in epoch 4.
  - o2 already held the pledge at both unpaid boundaries: what counts is the snapshot, not the balance at the boundary.
- **Where the unpaid reward went** (computed). It stayed in the reserves, not the treasury: on D the treasury residual is 0 at every boundary, and the reserves residual equals pool1's computed reward at boundaries 6 and 7 and is 0 at the others.
- **When the new owners must hold the pledge** (computed from the timing, consistent with both variants). To qualify for the first payout using the new owners, their combined stake delegated to the pool must meet the pledge by the end of epoch n+1. Each later deficient snapshot zeroes any reward the pool would otherwise earn for that epoch. On mainnet an epoch is 5 days.

## How rewards were computed

`recompute.py` follows the reward update as Scarab implements it (read: S `rules/Rewards.scala:127-155, 183-245`), from the Dingo relay's rows of `measurements/epoch-reads.tsv` and from `measurements/blocks.tsv`, with fees from `steps.tsv`. For the boundary into epoch e:
- **Inputs.** The blocks and fees are those of epoch e-2. The reserves and go stakes are as read in epoch e-1. The pledge and reward account are those current in epoch e-4, the go snapshot's.
- **The pot.** deltaR1 = floor(min(1, blocks / 60) × rho × reserves), deltaT1 = floor(tau × (fees + deltaR1)), and pot = fees + deltaR1 - deltaT1.
- **Each pool's reward.** f = floor(pool blocks / blocks × total active / pool stake × maxPool(pot, pool stake / (maxSupply - reserves), pledge / (maxSupply - reserves))), with a0 = 0.3, nOpt = 2 and no pledge leverage limit (maxPledgeLeverage null in this genesis), computed as if the pledge were met.

## What these rewards do and do not generalise to

- **The reward account took the whole pool reward.** Every pool's reward here, 14.6 to 39.2 ada a boundary, was below 340 ada.
  - Where the go snapshot held a re-registration (cost 340 ada), the leader's share was therefore all of it (read).
  - Where it held the genesis parameters (cost 0, margin 0, no owners), the reward account was also the pool's only delegator. The reads show whole-balance changes, which cannot tell a leader credit from a member credit to the same credential. In Scarab at the pin, with the Leios reference build these nodes ran, the protocol-12 effective-cost rule applies the 340 ada minimum to a declared cost of 0 too, so Scarab computes these as leader shares as well (read: S `state/Rewards.scala:290-294`).
  - pool2's second change (ra2 to b2) is between two re-registrations with cost 340 ada. So that switch, ra2's share (to the treasury) through n+4 and b2's from n+5, is the leader's share on both sides.
- **A pool with other delegators and a reward above cost** (read, not run).
  - The timing above applies to the leader share, whose account the go snapshot selects. Each member's share follows that member's own credential and does not move with a reward-account change (S `rules/Rewards.scala:253-259, 289-345`).
  - So a deregistered old reward account sends to the treasury the leader share and any member reward due to that credential, not the pool's whole reward (S `rules/NewEpoch.scala:126-138`).
  - An unmet pledge zeroes the pool's maxP, and every reward of the pool comes from it, members' included (S `rules/Rewards.scala:217-228`). Here there were no members' rewards to lose.

## Reproduce

- `python3 recompute.py --check` recomputes `rewards.tsv` and `boundaries.tsv` from `measurements/epoch-reads.tsv`, `measurements/blocks.tsv` and `steps.tsv`, and exits 1 if either differs from the published file. Without `--check` it prints both.
- The size model's column `sizeTxF_model` in `r1-sizes.tsv` follows from the formula above and the `witness_bytes_by_alg` column.
- **What is not published.** The transaction builder, the network harness, the keys, the transactions' CBOR and the nodes' logs.

## What this does not show

- **The first rotation away from Ed25519.** These networks have no Ed25519 keys, so every size here is the steady state with every key already post-quantum. A registration that rotates away from an Ed25519 cold key while its owners still sign with Ed25519 carries 101 B witnesses for them (96 B and 5 B of framing) and is smaller. It was not run.
- **A rotation certificate or the update certificate.** Neither exists in Dingo or Scarab. `rot` is an extra witness on a registration (above), and the update certificate's body was not built.
- **#1346's witness encoding.** The witnesses here are CIP-0206 objects in the vkey witness set.
- **The Haskell node.** It was not run. The reward timing is observed on Dingo and Scarab and read in Scarab's source; cardano-ledger's source was read for the order of snapshot and pool adoption only, and Dingo's was not traced beyond the lines cited.
- **Mainnet.** Mainnet durations are computed from its 5-day epoch. The networks here ran 600-second epochs, and the timing is counted in boundaries, which do not depend on the epoch length in the rules read.
- **maxTxSize 16,384.** Network C is a stated experiment: B's genesis with that one value changed, for four distinct registration transactions; each of the two over the limit was sent to all five nodes.
- **Pool metadata, more relays, more inputs.** Each adds body bytes to the model's 232 + 30k; none was built.
- **Not reviewed or audited.** Nothing here is reviewed or audited, and everything ran with test funds.

## Files

- `r1-sizes.tsv`: the 61 built registrations, with:
  - kind, algorithm, owners and witnesses;
  - the built size, the model's size and the fee;
  - for those sent on B or C, the size sent, the node sent to, its reply, the nodes holding it and the transaction id.
- `steps.tsv`: the reward and pledge runs' transactions, with network, epoch, slot, the node sent to and its reply, the nodes holding it, transaction id, size, fee and what each does. It also lists what each key label stands for.
- `measurements/epoch-reads.tsv`: per network, epoch and node, the ledger state as each node reported it, at least 30 slots after the boundary:
  - tip, treasury and reserves;
  - each account's reward balance or `unreg`;
  - each pool's current and pending reward account, owners and pledge, its cost and margin, and its go stake;
  - the go snapshot's total.
- `measurements/blocks.tsv`: every block of A and D on the relay's chain, with slot, epoch, block number, hash, issuing pool and transaction ids.
- `rewards.tsv`: per network, boundary and pool: blocks, go stake, pot, the go snapshot's reward account, owners and pledge, the computed reward and where it went.
- `boundaries.tsv`: per network and boundary: blocks, fees, deltaR1, deltaT1, the treasury's change and residual, and the reserves' change and residual.
- `mainnet-owners.tsv`: mainnet's registered pools by number of owners, epoch 676; `mainnet_owners.py` fetches the data from Koios and prints the table. The fetched snapshot is not published.
- `recompute.py`: computes `rewards.tsv` and `boundaries.tsv` from the three files above.
