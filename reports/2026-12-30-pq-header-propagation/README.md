# Post-quantum block headers on quantum-dingo: their size, and how fast blocks move between relays and producers

| Question | Result | Basis |
|---|---|---|
| After the earliest estimated announcement among the public relays, how long until each other relay announces the block? | A or B gave the earliest estimated announcement for 615 of the 620 genesis-pool blocks (616 uncorrected). On the 451 blocks seen at both, A and B differed by a median 10.6 ms. G followed at p50 34 ms (p90 45). E, C and D followed at p50 280, 316 and 339 ms (p90 381-473) | **run**: probe, six relays. The estimated announcement is the first mux-header read less RTT/2 |
| From the slot's start, when does the first relay announce a genesis pool's block, and the last of the six? | First relay: p50 160 ms for DINGO-issued blocks and 205 ms for BEAN-issued (p90 346 and 475). Last of the six, on the 413 blocks seen at all six: p50 571 and 596 ms. 400 of the 413 (96.9%) were within 1 s | **run**: probe clock (chrony's error estimate 23-25 ms at its two samples) |
| Do consecutive blocks 1-3 s apart come from different pools as often as blocks further apart? | Different pools issued 51.6% of consecutive chain pairs at 1 s, 50.1% at 1-3 s and 50.7% above 10 s (all pools). We detected no clear short-gap deficit. These counts allow a deficit of several percent and do not identify its cause | **computed** from the chain |
| How large is a header? | 22,150-22,225 B in 21,287 of the 21,292 headers, median 22,187 B. The lattice VRF is about 91% of an ordinary header: its key is 6,151 B and its result 14,121 B at the median. The KES signature is 1,762 B and the operational certificate 38 B. The 5 headers that introduce a cold credential are 23,744-25,929 B. quantum-dingo's limit is 49,152 B; mainnet's is 1,100 B | **run**: the CBOR of every header. Field names **read** |
| How does a header's arrival compare with the RTT? | At A, the median interval from the first mux-header read to the RollForward callback was 135 ms, against a median keep-alive RTT of 139 ms (C 35 against 37 ms, G 128 against 132 ms). The separate block-fetch call took 280 ms at A. An idle sender needing another flight for the 22.2 kB header is consistent with these timings. We did not measure the sender's window | **run**: probe |
| Single observer: slot start to adoption | Scarab producer p50 547 ms, p99 1,488 ms. Dingo follower p50 573 ms, p99 1,434 ms. At the follower the header arrives at p50 288 ms, and the block is adopted 287 ms after that (p50) | **run**: one host on one home network; secondary |

**Status: draft.** The table summarises what we observed on the public post-quantum devnet quantum-dingo (network magic 165). No transaction was sent and no load was run. The report draws on three sources:
- **A relay probe.** For 3.5 hours on 2026-12-29/30, a passive probe followed every reachable public relay at the same time. It ran as a downstream chain-sync peer that also requested blocks.
- **The chain.** 21,292 blocks, from 2026-12-25T00:00Z to 2026-12-29T23:30Z.
- **Two nodes of ours** that follow the network from one host: a Scarab block producer and a Dingo follower.

#1341 estimates that an ML-DSA-44 KES leaf takes the header to "about 6000 bytes". #1371 gives 3,924 B for an ML-DSA-44 KES signature. quantum-dingo already runs headers whose KES, VRF and cold credential are all post-quantum, and its median header is 22,187 B. These are measurements on that network. They do not measure either CIP's design.

Marks: **run** = measured on quantum-dingo by the means named; **computed** = arithmetic on measured values, reproduced by `recompute.py`; **read** = from source or text at a pin, cited by file:line.

Pins: G = gouroboros 30c41160; D = Dingo 14accd2, which pins G; S = Scarab e519af4b. CIP texts: #1341 (CIP-0213) at 9da6d5b8, #1371 at 1c927c36.

## The network

- **Parameters** (**read** from the network's published genesis):
  - 1-second slots and active-slot coefficient f = 0.05, so a block every 20 s on average;
  - k = 432, 86,400-slot epochs, protocol version 12.0;
  - `maxBlockHeaderSize` 49,152 and `maxBlockBodySize` 262,144;
  - `"kes": "hashed-compact-sum6-fn-dsa-512"`, `"opcertReuse": true`.
- **Producers.** The network's public status endpoint names two genesis pools, DINGO (`614780f0`) and BEAN (`96f50359`) (**read**, 2026-12-29). In the window they issued 10,618 and 10,619 blocks, 99.7% of the total (**run**). Four other pools issued 55: `0094ab90` 20, ours (`98bfebc0`) 18, `74e358cc` 14, `2a54bf9a` 3.
- **Observed tags.** We treat a header's protocol minor version as an observed tag. Dingo's source writes 69 (D `internal/version/version.go:30-32`). BEAN-issued headers carry 67, ours 73, `74e358cc`'s 66 or 0, and `2a54bf9a`'s 42 (**run**).
- **Relays and producers.** A downstream peer sees relays, not producers. A and B are listed in the network's published topology, and their addresses are registered to netcup in DE. Which producer sits behind which relay is not visible.
- **No published network-wide timing.** The network's page and status endpoint link no explorer, propagation figures or public metrics (**read**, 2026-12-29).

## 1. Relay to relay: a passive probe on every public relay

**Method** (**run**).
- **Connections.** One process, on one residential connection, held one node-to-node connection to each of seven public relays from 2026-12-29T23:50:55Z to 2026-12-30T03:20:55Z. Our own producer, and the proxy in front of it, were left out.
- **Traffic.** Chain-sync from the tip, and keep-alive at its default 60 s period. The probe queued at most one fetch per announcement and issued requests sequentially per relay, at least 5 s after the callback. At F, 746 announcements found the queue full. Nothing else was sent. The probe is built on gouroboros at D's pin (G).
- **Times.** For each relay and header, the probe recorded the monotonic time of two events: the socket read that returned the first mux header of the RollForward, and entry to the RollForward callback. It timed keep-alive round trips on the same connection, and read the kernel's smoothed RTT every 30 s.
- **Estimated announcement** = the first mux-header read less half the relay's nearest keep-alive RTT. This assumes symmetric paths. The relay with the earliest estimated announcement is the reference for the other relays' lags.
- **What a lag includes.** The relay's own fetch and validation, and every hop between it and the producer. A Dingo relay serves its peers only its validated selected chain (**read**: D `ouroboros/chainsync.go:1569-1580`).

**The relays:**

| relay | public association | network holding the address | registry | keep-alive RTT median (ms) | kernel RTT median (ms) | headers announced | in the lags |
|---|---|---|---|---|---|---|---|
| A | listed in the network's published topology | netcup | DE | 138.7 | 137.1 | 621 | yes |
| B | listed in the network's published topology | netcup | DE | 137.0 | 136.5 | 452 | yes |
| C | Blink Labs DNS name | Google Cloud | US | 36.8 | 36.4 | 611 | yes |
| D | Blink Labs DNS name | Google Cloud | US | 37.5 | 36.9 | 592 | yes |
| E | none (found by peer sharing) | netcup | RIPE | 44.6 | 43.7 | 618 | yes |
| F | none (found by peer sharing) | Verizon Business | US | 69.4 | 69.3 | 1216 | no |
| G | none (found by peer sharing) | DigitalOcean | US | 132.4 | 130.7 | 621 | yes |

- **Relay F** was about 10,800 slots behind at the start, a deficit that grew while its tip stood still. It caught up between about 02:15Z and 02:19Z. We excluded F throughout. Our probe also requested historical blocks during its catch-up: across F's first 1,060 announcements, it completed 314 sequential fetches (8.7 MB).
- **Sessions.** Some of our sessions to B, C and D ended, and the probe reconnected with backoff. Blocks announced while a session was down are missing from that relay's rows.

**Earliest estimated announcement:**

| issuing pool | blocks | first at A | first at B | first at C | first at D | first at E | first at G |
|---|---|---|---|---|---|---|---|
| BEAN-issued | 333 | 135 | 196 | 0 | 0 | 0 | 2 |
| DINGO-issued | 287 | 108 | 176 | 0 | 0 | 0 | 3 |
| other pools | 1 | 0 | 0 | 0 | 0 | 0 | 1 |

Genesis pools' blocks: A or B first for 615 of 620 with the RTT/2 correction and 616 of 620 without it. B was not connected for 169; of those, first at A 165, G 4. On the 451 blocks seen at both A and B, the median absolute difference of their estimated announcements was 10.6 ms.

**Each relay's lag behind the earliest estimated announcement:**

| relay | public association | keep-alive RTT median | first | later | lag p50 | p90 | p99 | max | uncorrected p50, same rows |
|---|---|---|---|---|---|---|---|---|---|
| A | listed in the network's published topology | 139 | 243 | 377 | 11.0 | 25.2 | 173 | 188 | 11.8 |
| B | listed in the network's published topology | 137 | 372 | 79 | 7.6 | 36.0 | 174 | 174 | 4.0 |
| C | Blink Labs DNS name | 36.8 | 0 | 610 | 316 | 411 | 455 | 509 | 265 |
| D | Blink Labs DNS name | 37.5 | 0 | 591 | 339 | 473 | 499 | 537 | 288 |
| E | none (found by peer sharing) | 44.6 | 0 | 617 | 280 | 381 | 406 | 454 | 233 |
| G | none (found by peer sharing) | 132 | 5 | 615 | 34.0 | 44.6 | 116 | 205 | 31.1 |

A and B lead. G follows at about 34 ms; E, C and D at about 280-340 ms. The probe sees neither the peering between relays nor the paths between them.

**From the slot's start**, by the probe clock. chrony was sampled twice: near the start of the run and just after its end. Each time it reported the system time within 0.7 ms of NTP time. Its error estimate, the absolute offset plus half the root delay plus the root dispersion, was 23-25 ms. This applies to the clock, separately from the RTT/2 assumption:

| issuing pool | relay | blocks | p50 | p90 | p95 | p99 | max |
|---|---|---|---|---|---|---|---|
| BEAN-issued | first relay | 333 | 205 | 475 | 634 | 897 | 1,039 |
| BEAN-issued | last of the 6 (blocks seen at all 6) | 223 | 596 | 880 | 987 | 1,148 | 1,498 |
| DINGO-issued | first relay | 287 | 160 | 346 | 458 | 665 | 980 |
| DINGO-issued | last of the 6 (blocks seen at all 6) | 190 | 571 | 770 | 865 | 1,138 | 1,418 |

Of the 413 genesis-pool blocks seen at all 6 relays, 400 (96.9%) had their last estimated announcement within 1 s of the slot start; the other 207 genesis-pool blocks were not seen at all 6.

**By body size** (`recompute.py` table 1d). The first relay's timing shows little fitted association with body size: an unadjusted least-squares slope of -0.1 ms per 1,000 B. The last relay's lag grows with the body: p50 327 ms for empty bodies, 446-474 ms above 8 KiB, and 7.0 ms per 1,000 B over the 413 blocks seen at all six. The header is 22.2 kB in every block, so the probe cannot separate its effect from the body's.

**Header arrival against the RTT:**

| relay | keep-alive RTT median | headers | p50 | p90 | min |
|---|---|---|---|---|---|
| A | 139 | 621 | 135 | 145 | 0.4 |
| B | 137 | 452 | 134 | 142 | 0.3 |
| C | 36.8 | 611 | 35.2 | 41.4 | 0.1 |
| D | 37.5 | 592 | 35.4 | 45.3 | 0.2 |
| E | 44.6 | 618 | 31.2 | 48.2 | 0.3 |
| G | 132 | 621 | 128 | 134 | 0.3 |

- **The medians.** At every relay, the median interval from the first mux-header read to the RollForward callback was close to the relay's keep-alive RTT.
- **The fetch.** The separate block-fetch call took 280 ms at A, 75 ms at C and 264 ms at G (`recompute.py` table 1e).
- **What these timings fit.** An idle sender needing another flight for the 22.2 kB header is consistent with them. Restarting from the initial window after an idle period ([RFC 5681 §4.1](https://www.rfc-editor.org/rfc/rfc5681#section-4.1)) is a plausible mechanism. #1341 counts on a "14600 byte window". We did not measure the sender's window, ACK timing or flight count.
- **Roll-backwards.** B announced one during the probe.

## 2. Consecutive pairs on the chain (computed)

Take two consecutive blocks on the chain, in slots s and s + d. If different pools issued them, the later pool had adopted the earlier block by the time it forged in slot s + d. The chain records the slot gap, but neither forging instant.

**What the counts can show.**
- **The expected share.** Who leads a slot does not depend on who issued the previous block. So, other things equal, the share of pairs by different pools should not depend on d.
- **A deficit at small d.** It would fit blocks of another pool being missed at short gaps.
- **Other causes.** Pool uptime, a changing issuer mix, simultaneous leaders and fork selection can also move the share. A discarded block can change both adjacent pairs.
- **What the chain lacks.** It records the extensions that survived. It does not enumerate missed opportunities.

The counts below include all pools. The intervals treat the counts as independent:

| gap d (s) | pairs by different pools | pairs by the same pool | share by different pools | difference from over 10 s, points (95% interval) |
|---|---|---|---|---|
| 1 | 511 | 479 | 51.6% | +1.0 (-2.3 to +4.2) |
| 2 | 499 | 523 | 48.8% | -1.8 (-5.0 to +1.3) |
| 3 | 479 | 482 | 49.8% | -0.8 (-4.1 to +2.5) |
| 4 | 487 | 482 | 50.3% | -0.4 (-3.7 to +2.9) |
| 5 | 446 | 450 | 49.8% | -0.9 (-4.3 to +2.5) |
| 1-3 | 1,489 | 1,484 | 50.1% | -0.6 (-2.6 to +1.4) |
| 6-10 | 1,834 | 1,789 | 50.6% | 0.0 (-1.9 to +1.8) |
| over 10 | 6,500 | 6,330 | 50.7% | reference |

Genesis pools only (both blocks of the pair by DINGO or BEAN): 1 s 509 / 479 (51.5%); 1-3 s 1,476 / 1,484 (49.9%); over 10 s 6,428 / 6,330 (50.4%).

Same-slot leadership in 430,182 slots, taking each genesis pool's block rate as its leader rate (0.02468, 0.02468): the model gives 262 joint leads for DINGO and BEAN. Our records do not identify how many such pairs occurred.

**By direction and by body size** (`recompute.py` tables 2b, 2c):
- **Direction.** At 1 s, BEAN followed DINGO's block 272 times against 240 BEAN-BEAN pairs. DINGO followed BEAN's 237 times against 239 DINGO-DINGO pairs.
- **Body size.** Split by the earlier block's body size, no class's share at 1-3 s differs from the same class's share above 10 s by more than 1.4 standard errors.

**Observer fork records** (**run**; `offchain.tsv`).
- **What they are.** Our observers recorded 16 blocks that they adopted and the chain later dropped. They see a fork only when they adopted the losing block first.
- **Same slot.** 13 were same-slot rivals, 2 of them our own.
- **Different slots.** 3 were rivals in different slots, 1, 3 and 57 slots apart. The first is our own block at slot 957002: DINGO-issued 957003 was built on the same parent. Our producer's blocks reach the public relays through a proxy. The Dingo follower on the same host adopted them at p50 1,534 ms (18 blocks).
- **The limits.** A 57-slot separation is not a propagation time. The issuers of the two other blocks were not recorded.

**Against the probe.** On the 413 blocks seen at all six relays during the probe, 400 had their last estimated announcement within 1 s of the slot's start. The probe window is not the chain window.

## 3. Header size, and the constructions in it

Every header of the window, measured as the CBOR `[header_body, body_signature]` that chain-sync delivered (**run**). By observed tag, all headers but the five that introduce a cold credential fall in 22,150-22,225 B (`recompute.py` table 3). Field names and constructions are **read** at G.

| field | min | median | max |
|---|---|---|---|
| VRF verification key (LaV128FS) | 6,151 | 6,151 | 6,151 |
| VRF result [output, proof] | 14,084 | 14,121 | 14,159 |
| KES signature | 1,762 | 1,762 | 1,762 |
| operational certificate | 38 | 38 | 3,785 |
| everything else | 113 | 115 | 117 |
| whole header | 22,150 | 22,187 | 25,929 |

Operational certificate sizes: 38 B x 21,287, 1,616 B x 4, 3,785 B x 1. Headers with the 38 B certificate: 21,287, 22,150-22,225 B; the VRF is 91.35-91.39% of each. In the 5 headers that introduce a cold credential it is 78.2-85.3%.

- **VRF: LaV128FS, a lattice VRF.**
  - **Origin.** A modified copy of a Go port of Lav128 (Esgin, Steinfeld, Liu and Ruj, CRYPTO 2023), described as "experimental and unaudited" (G `internal/lav/README.md:3-5, 59`). Its algorithm identifier is a local one (G `pqcrypto/object.go:70-74`).
  - **Key.** 6,148 B: 4 B of object header and 48 polynomials of 128 B.
  - **Result.** A 128 B output and a proof of 13,950-14,025 B in the window. The proof's length varies with its Rice-coded part (G `internal/lav/internal/core/encoding.go:186-200`).
- **KES: HashedCompactSum6KES over FN-DSA-512 leaves, 1,759 B.**
  - **Layout.** 4 B of object header, a 666 B leaf signature, the 897 B leaf key and six 32 B sibling hashes (G `kes/sum_leaf.go:70-87, 183-189`).
  - **Selection.** quantum-dingo selects it in genesis (D `config/cardano/pq.go:40-57`). Its identifiers "carry no meaning outside" the package (G `pqcrypto/object.go:23-24`).
  - **Not the CIPs' constructions.** #1341 proposes an ML-DSA-44 leaf in Sum6KES of 5,364 bytes (`CIP-0213/README.md:71`). #1371's Table 6 gives 3,924 B for ML-DSA-44 under `HashedCompactSum6` (`:913-920`).
- **Operational certificate, with certificate reuse.**
  - **Reuse.** The issuer field holds the 28 B pool key hash. Once an ancestor header has introduced the certificate, its authorisation is empty (G `ledger/babbage/babbage.go:335-351`; `ledger/verify_opcert.go:62-98`).
  - **Introduction.** The introducing header carries the cold key and its signature: 1,579 B for FN-DSA-512 (4 headers), and 3,748 B, the size of an ML-DSA-44 key and signature (1 header).
- **What the CIPs say.**
  - **#1341** sizes the KES leaf only: "An ML-DSA-44 KES leaf takes the header from about 1100 bytes to about 6000 bytes, which is well inside the 14600 byte window" (`CIP-0213/README.md:132-133`). It leaves the VRF unsized (`:149-151`).
  - **#1371** gives no total header size. It says "Unlike signatures, there is no practical PQ replacement for Cardano's VRF yet" (`:1023`).
  - **The size here.** A quantum-dingo header is 1.5 times #1341's 14,600 B window.

## 4. One observer each (secondary)

Two nodes on one host on one home network: our Scarab producer (S e519af4b) and a Dingo follower (D 14accd2). For each block the observing node did not forge, the delay is its adoption time, from the node's log, less the slot's start (**run**). The follower's header and body times come from its per-block gauges, scraped every 10 s (D `ouroboros/chainsync_header_arrival.go:27-60`, `ouroboros/blockfetch_recent_delay.go:25-83`, `ledger/metrics_adoption.go:25-48`). The delay includes forging, every relay hop, our home link, the fetch and the node's own validation. It is neither header propagation alone nor a network-wide figure.

**The host clock.** Recent host synchronisation readings reported a +34 ms offset and a 112-116 ms RTT. We did not establish a whole-window bound on the observers' UTC error. No adoption delay was negative; the smallest was 166 ms.

| observer | issuing pool | blocks | p50 | p90 | p95 | p99 | max | over 5 s |
|---|---|---|---|---|---|---|---|---|
| Scarab producer | DINGO-issued | 10,609 | 480 | 619 | 683 | 1,193 | 105,690 | 15 |
| Scarab producer | BEAN-issued | 10,603 | 643 | 943 | 1,079 | 1,613 | 112,491 | 14 |
| Scarab producer | other pools | 37 | 351 | 647 | 3,023 | 3,085 | 3,085 | 0 |
| Scarab producer | all | 21,249 | 547 | 832 | 971 | 1,488 | 112,491 | 29 |
| Dingo follower | DINGO-issued | 10,607 | 513 | 657 | 735 | 1,135 | 107,592 | 9 |
| Dingo follower | BEAN-issued | 10,595 | 672 | 978 | 1,116 | 1,517 | 48,824 | 4 |
| Dingo follower | other pools | 55 | 473 | 2,371 | 2,517 | 4,463 | 4,463 | 0 |
| Dingo follower | all | 21,257 | 573 | 875 | 1,012 | 1,434 | 107,592 | 13 |

Scarab minus Dingo follower, same block: n 21,239, p1 -274, p50 -30, p99 245, min -74,149, max 10,162 ms.

- **Delays over 5 s, by observed circumstance** (`recompute.py` table 4a).
  - **A rival.** 5 at Scarab and 9 at the follower came at heights where that observer held a rival block.
  - **Both late.** 13 and 4 came when the other observer was also late. Both share a host and a link, so this does not locate the delay.
  - **CPU starvation.** The 11 others, all at Scarab, coincided with CPU-starvation warnings on our host: 85 between 18:32Z and 19:15Z on 2026-12-25 (**run**, Scarab's log). The follower adopted the same blocks in 1.7-4.1 s.
- **Body size.** `recompute.py` table 4c gives the delays by body size.

**Header, body and adoption at the Dingo follower** (`recompute.py` table 4b). The header arrived at p50 288 ms (p99 966), the body was received and decoded at 546 ms (p99 1,327), and the block was adopted at 573 ms, 287 ms after its header (p50). The follower's own header-arrival histogram over the window, interpolated within its buckets, gives p50 0.30 s, p90 0.58 s and p99 0.98 s (**run**, Prometheus). The log names the tip after each commit, and one commit can hold several blocks, so 35 blocks have no adoption line of their own.

**Header arrival by gap**, at the follower (`recompute.py` table 4d):
- **Earlier at 1 s.** At a gap of 1 s, headers arrived earlier than at longer gaps: DINGO-issued p50 122 ms against 219-229 ms, BEAN-issued 323 ms against 379-387 ms. A connection that carried a block a second earlier not needing another flight for the header is consistent with this. We did not measure the sender's window or the path's RTT.
- **The earliest values.** At 1 s, DINGO-issued headers arrived at p1 32 ms. Over the window, 322 of 21,291 headers arrived under 150 ms after the slot's start, the earliest at 12 ms. Without a whole-window clock bound, we cannot say how much of these values is clock error.
- **By day.** For gaps over 2 s, the median for DINGO-issued blocks at our follower was 337 ms during the probe and 221-230 ms on Dec 25-28. The BEAN-issued median was 380 ms during the probe. We could not locate the change along the path (`recompute.py` table 4e).

**Delay against body size** (`recompute.py` table 5).
- **The fits.** Unadjusted least-squares slopes, in ms per 1,000 B of body, over genesis-pool blocks with a recorded delay under 5 s: Scarab adoption 7.4, follower header arrival 0.4, body received 6.6, adoption 6.9.
- **Header arrival.** Its slope shows little fitted association in this sample, which is not independence.
- **The comparison.** #1371 reports "roughly 6–15 ms per additional kB for blocks to reach 95% of nodes", and 7.3 ms per kB from mainnet observations (`:505-507`). That is a different outcome from one observer's delay.

**The probe's blocks at our observers:**

| instant | blocks | p50 | p90 | p95 | p99 | max |
|---|---|---|---|---|---|---|
| first relay, estimated announcement (probe clock) | 620 | 182 | 435 | 525 | 823 | 1,039 |
| last relay, blocks seen at all six (probe clock) | 413 | 583 | 843 | 932 | 1,138 | 1,498 |
| Dingo follower: header arrival | 620 | 361 | 599 | 700 | 989 | 1,214 |
| Dingo follower: adopted | 620 | 630 | 877 | 971 | 1,268 | 1,517 |
| Scarab producer: adopted | 620 | 586 | 847 | 944 | 1,178 | 1,504 |

Dingo follower header arrival minus the first estimated announcement, same block: n 620, p1 29.3, p5 143, p50 174, p95 198, p99 230 ms. Scarab producer adoption p50: DINGO-issued 556 ms in the probe window, 480 ms in the chain window, BEAN-issued 608 ms in the probe window, 643 ms in the chain window.

## Files

- `README.md`: this report.
- `blocks.tsv`: one row per chain block of the window: observed tag, sizes and fields, gap and previous issuer, both observers' times.
- `offchain.tsv`: the 16 off-chain blocks in our observers' records.
- `probe.tsv`: one row per block and relay: first mux-header read and callback (ms from the slot's start), mux segments, nearest keep-alive RTT, fetch time and size.
- `probe-forks.tsv`: the relays' roll-backwards.
- `relays.tsv`: each relay's public association, network and RTTs.
- `probe-observers.tsv`: 670 observer rows spanning 23:36:20–03:21:41 UTC, of which 621 matched the probe.
- `recompute.py`: prints the detailed tables and supporting calculations.

The probe's and the chain scanner's source, raw logs, metric dumps and relay addresses are not published.

## What this does not show

- **More than one vantage point.** The probe ran from one residential connection, and the observers from one host on a home network. Relay lags assume symmetric paths, and absolute times depend on each clock.
- **The producers.** The probe observes relays. It cannot see which producer is behind which relay, how many hops there are, or the producers' forging leads.
- **A large or busy network.** Two pools issue 99.7% of the blocks. Most bodies are under 8 KiB, and traffic is light.
- **Mainnet's parameters.** Slots (1 s) and f (0.05) match mainnet's. k (432 against 2,160), the epoch (1 day against 5) and both size limits differ.
- **The Haskell node.** We did not measure Haskell-node diffusion.
- **The CIPs' constructions.** quantum-dingo's KES, VRF and certificate reuse are its own prototypes. This report measures neither a header near 6 kB nor #1371's construction.
- **Every fork.** Our observers record only forks whose losing block they adopted first, and the probe sees only the relays' roll-backwards.
- **Review or audit.** Nothing here has been reviewed or audited.
