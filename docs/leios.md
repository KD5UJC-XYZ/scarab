# Ouroboros Leios: design note (roadmap N1)

Status: Scarab runs a block-producing stake pool on the public Leios testnet: it follows the testnet's chain,
forges ranking blocks and the endorser blocks they announce, and votes on endorser blocks
([evidence log](compatibility/evidence-log-6.md); what it implements and checks, [Dijkstra](compatibility/dijkstra.md)
and [Ouroboros Leios](compatibility/ouroboros-leios.md)). This note began as the design note of that work; its
sections 8 to 11 are records of the earlier stages, the pure N2 crypto (section 9) and the N3 read-only follow of the
public testnet (section 11, when the node itself could not follow it, 11.4). Against a Leios node, headers and blocks were checked on the public chain
(154,698 headers, every Praos check but the stake-dependent leader threshold); protocols 18 and 19
were never answered (sections 8, 10 and 11.7). The Leios reference is the build the testnet runs
(section 12, #711); the testnet was restarted on 2026-10-18, so section 11 describes the network
before it. The node names that build `--reference-build leios`
([flags](running/flags.md)): an **unstable** prototype build, meant for `ExperimentalHardForksEnabled`,
which can change or go away at any time; this build imports and exports its ledger state layout, and `follow` runs it and applies its
Dijkstra blocks ([Dijkstra](compatibility/dijkstra.md), #54). The protocol is
still moving: every statement below carries the source and revision it was read from, and where
the sources disagree the disagreement is recorded rather than resolved. Pre-release software,
not audited. Read together with [architecture.md](architecture.md),
[compatibility.md](compatibility.md) and [roadmap.md](roadmap.md) (groups L and N).

Dates are 2026-10-14 (the day of reading) unless stated. "Linear Leios" is the variant in
CIP-164; the research paper's three-block-type design (input blocks, endorser blocks, ranking
blocks) is not what is being built.

## 1. Sources and revisions

The table pins the repositories and revisions used for the source review. Local clone locations
are private working details; reproduce the review from these upstream identities.

| Source | Revision read | Notes |
|---|---|---|
| [CIP-164 "Ouroboros Linear Leios"](https://github.com/cardano-foundation/CIPs/tree/master/CIP-0164) (`cardano-foundation/CIPs`) | status **Proposed**, created 2025-03-07; last change to the CIP `a2cac18039` (2026-09-15, PR #1250 "voting consistent with implementation + complete parameter list"); repository master `20776563ab` (2026-10-13) | Earlier revisions: #1078 (original), #1167 (2026-06-09, mini-protocols refined after Buidler Fest), #1196 (committee selection, stake-based truncation), #1250. 3,480 lines; CDDL in Appendix B |
| [Leios R&D repository](https://github.com/input-output-hk/ouroboros-leios) | `main` `614b10d2` (2026-10-13) | `docs/leios-design` (node-level design), `docs/ImpactAnalysis.md`, `docs/threat-model.md`, `docs/status-report-2026q2.md` (dated 2026-06-24, provisional), `crypto-benchmarks.rs` (Rust BLS reference and `Specification.md`), `sim-rs`, `docs/haskell-simulator`, `leios-trace-hs`/`leios-trace-verifier`, `testnet/` (relay setup and pinned config). The CDDL drafts that used to live in `docs/cddl` were removed; last at `52f416a2` |
| [Protocol-level Agda specification](https://github.com/input-output-hk/ouroboros-leios-formal-spec) | tags V1.0, V1.1, V1.2; `main` `55b54f9f` (2026-10-01); the CIP links `formal-spec/Leios/Linear.lagda.md` at V1.0 | The EB-must-not-be-empty voting rule is cited by the CIP at commit `c7f8d618` |
| [Ledger formalization](https://github.com/IntersectMBO/formal-ledger-specifications/issues/1295) (`IntersectMBO/formal-ledger-specifications` #1295, "[Leios] tracking issue") | issue closed 2026-10-01; work on the `leios-main` branch, fork `williamdemeo/formal-ledger-specifications`, design note #1297 (`docs/leios/design-note.md`) | "Leios Ledger Formalization (LLF)": new block fields, parameters, BLS key and proof of possession in pool registration, epoch committee, vote and certificate validity, application of a certified EB. Plan: six weeks in three stages; metatheory, `Computational` instances and extraction are deferred follow-ups |
| [Dijkstra era](https://github.com/IntersectMBO/cardano-ledger/tree/master/eras/dijkstra) (`cardano-ledger`) | local clone `a51efc77`; remote master `ba863cf5` (2026-10-14); `cardano-ledger-dijkstra` 0.5.0.0 changelog | Concrete CDDL: `eras/dijkstra/impl/cddl/data/dijkstra.cddl`. [PR #5872](https://github.com/IntersectMBO/cardano-ledger/pull/5872) "Add LeiosCert to DijkstraBlockBody" merged 2026-06-30 |
| [`cardano-base`](https://github.com/IntersectMBO/cardano-base) | master `9c964bec` (2026-10-13) | `cardano-crypto-leios` package (types `EbHash`, `LeiosCert`; scaffold PR #670); BLS12-381 DSIGN with proof of possession in `cardano-crypto-class` (`Cardano/Crypto/DSIGN/BLS12381/Internal.hs`), vectors in `cardano-crypto-class/bls12-381-test-vectors` |
| Consensus prototype: [`ouroboros-consensus` branch `leios-prototype`](https://github.com/IntersectMBO/ouroboros-consensus/tree/leios-prototype) | `cef41f6b` (2026-10-14) | Modules `LeiosDemoLogic`, `LeiosDemoTypes`, `LeiosTxCache`, `LeiosVoteState`, the SQLite `LeiosDB` (explanation in `docs/website/contents/explanations/leiosdb.md`), `Test/Consensus/Leios`, golden file `ouroboros-consensus-cardano/golden/cardano/leios/LeiosVote`. Many contributor branches (`ch1bo/leios-*`, `bladyjoker/leios-*`) |
| Network and node prototype branches | `ouroboros-network` `leios-prototype` `f0243fe6` (2026-10-11, mux demo only); `cardano-node` `leios-prototype` `715b8d2a` (2026-10-11) | The released reference node (11.1.3, 2026-09-29) has no Leios |
| [Cardano Blueprint](https://github.com/cardano-scaling/cardano-blueprint) | `main` `fe4cceb9` (2026-10-13); `leios-fetch/messages.cddl` pinned at `0460c5a6` (2026-10-16) | `src/network/node-to-node/leios-notify` and `leios-fetch`: state machines and `messages.cddl`. **The most current wire description; it differs from the CIP text** (section 4) |
| Public Leios testnet "musashi" (closed alpha) | network magic 164; config served at <https://book.play.dev.cardano.org/environments-pre/leios/>; pinned copy at `ouroboros-leios/testnet/config` (`MinNodeVersion` 11.1.0.164-prototype-2026w36); the live `config.json` read on 2026-10-14 says `11.1.0.164-prototype-2026w38a`, and on 2026-11-03 `11.2.0.164-rc-2026w44` | Bootstrap relay `leios-node.play.dev.cardano.org:3001`. Restarted on 2026-10-18 (section 12): `systemStart` 2026-10-18T00:00:00Z, every genesis hash new, `TestDijkstraHardForkAtEpoch` 0. Before it: `systemStart` 2026-09-07T00:00:00Z, Dijkstra genesis hash `aa1238f5...41085` (section 11). Also a faucet (<https://faucet.leios.play.dev.cardano.org/basic-faucet>), a community explorer, KleioScan (<https://kleioscan.com/#/leios>, ranking and endorser blocks), no hosted query API found (Koios serves mainnet, Preview and PreProd only; checked 2026-11-18, so a local node of the testnet's image answers queries), dashboards, Docker images (`ghcr.io/input-output-hk/ouroboros-leios/cardano-node-testnet`) and relays that publish a `leios.db` other implementations can side-load (Porto workshop report, June 2026; owner's copy) |
| **The Leios reference** (#711, decided 2026-11-03; re-pinned 2026-11-23, #1365, 2026-12-04, #1573, 2026-12-16, #1799, and 2026-12-18, #1865): the build the testnet runs, release `rc-2026w51` of `ouroboros-leios`, `--reference-build leios` (`leios-rc-2026w51`; until 2026-12-18 `rc-2026w50`, `leios-rc-2026w50`; until 2026-12-16 `rc-2026w49`, `leios-rc-2026w49`; until 2026-12-04 `rc-2026w47`, `leios-rc-2026w47`; until 2026-11-23 `rc-2026w44`, tag commit `12998e99`, `leios-b004fe0c`) | `cardano-node` `644be6202a64dda12d2d622b90a712af0aeccc6d` (11.3.0.164); its `cabal.project` pins cardano-ledger `8261c3ff482d0c081d332144a2f8d90ddda480d1`, ouroboros-consensus `ee9649b0d1e10ad522f925ea2f7ec4150e454e88` and ouroboros-network `b658ab887dc2f852b71521b53a3aa92d2c8ff3b6`, and takes cardano-base from CHaP (cardano-crypto-class 2.7.0.0, released from `f779339b`, whose code differs from `0e09588551fc519720cba17d1016c2f25666aff6`'s only in the secp256k1 verify calls' FFI types) and plutus 1.73.0.0. Before it, `rc-2026w50`'s `abef1282d116c90edf22b16b859412eb19dc345d` (branch `leios-main-compat`) pinned cardano-ledger `df9c580532e62a0a5dc819656586865c7c55819f`, ouroboros-consensus `e77b540d075d2876ab73eabf35e51c44f4f221b6`, ouroboros-network `610b560d8fb2a7c299c6d49ace3b22f6c2253e0a` and cardano-base `0e09588551fc519720cba17d1016c2f25666aff6`; `rc-2026w49` as re-tagged on 2026-12-04, `2d43d1c55d653dcdea665f638d24bc5a5349391a`, pinned cardano-ledger `7e72138b4b4979d6b3159ea5c3adcd2c290f9e7f`, ouroboros-consensus `d6856cd1ef9bf303cd73798f5aff6032f555c5d6`, ouroboros-network `7732e7ec55aebe14248b4958fd58050a7d723d71` and cardano-base `3446787a29853c81fab4ae85e24d4beb71607aae`, as the re-cut `78843ec2cf0b43fd323387224c60df66acc636c5` (branch `leios-main`) did with cardano-ledger `fa5547e6f32509839e725f82f8b4e7edd0d1be63` and ouroboros-consensus `34a515b82439260f08513b6a4655a32e0caf634b`; before that, `rc-2026w47`'s `b9c1dbea7dd2affa4fe06403720c09ffcdcc2c13` (branch `leios-prototype`) pinned ouroboros-consensus `d91b355756945df073f0acce83e24c021e7b0d88` and, as `rc-2026w44`'s `b004fe0c50913dcdaa827a98e68a43d0ccce152a` (ouroboros-consensus `2416493bfdbe93b761b3a4bb1ccf2b4a913e5e4b`) did, cardano-ledger `9df9f98cce86c5f2195142b2c02dd9b39dd9dc7c`, ouroboros-network `2f1c154f248659b89523d5679ca532f442e7ed2a`, cardano-base `c1e1ed8d7ae39c111c73fc5f59ac37ce5933b83c` | How each was established, and what the build reads: section 12. Registered in `docs/data/reference-pins.json` |
| Independent implementations (existence only, not read in depth) | `txpipe/pallas` `pallas-network2/src/protocol/leiosnotify.rs`; `input-output-hk/leios-tools` (`net-rs` Rust node-side tooling with adversarial behaviours) | Useful cross-checks for codecs |
| Leios paper | <https://eprint.iacr.org/2025/1115.pdf> | Background only |

**When the Leios reference is re-pinned, check which hash an endorser block names its transactions
by.** At ouroboros-consensus `2416493b` it is `hashTxBytes`, the Blake2b-256 of the transaction's
raw CBOR (`Leios/Types.hs:162-163`, ouroboros-consensus 2416493b), which the LeiosDB checks on
insert (`LeiosDB/Impl/SQLite/Insert.hs:231`, ouroboros-consensus 2416493b); the endorser-block
store (`RocksLeiosStore`, #830) does the same (`LeiosEb.hashTx`). The Dijkstra ledger's `hashTx` is another hash: the
Blake2b-256 of the body, witness and auxiliary-data hashes and the validity flag
(`Dijkstra/Tx.hs:440-470`, cardano-ledger 9df9f98c), which consensus does not call at that pin. If a
later pin names transactions by the ledger's `hashTx`, the store, LeiosFetch and the closure checks
must follow, or Scarab would disagree with the reference about an endorser block's closure, a
split risk ([#85](https://github.com/KD5UJC-XYZ/scarab/issues/85#issuecomment-7024127184)).

## 2. What Linear Leios changes

Leios is an overlay on Praos: the ranking-block (RB) chain, its fork choice, leader election, KES
and VRF are unchanged (the CIP says chain selection follows the densest chain rule as in Genesis,
and EBs never influence it). It adds more transaction capacity per unit of time:

1. A leader forges an RB as today and **may announce** one endorser block (EB) in the RB header.
   An EB is only a list of transaction references: a map from transaction hash to transaction size,
   at most 512 kB (CIP, Table 7), referencing up to 12 MB of transactions.
2. Peers fetch the EB and the transactions it references (most already in their mempools), validate
   them as a valid extension of the announcing RB, and a stake-selected **committee** votes.
3. Votes are small BLS signatures over the hash of the announcing RB header. A quorum is
   aggregated by the next RB producer into a **certificate**: a bitfield over the epoch's committee
   plus one aggregate signature.
4. A later RB, at least `ceil((3 L_hdr + L_vote + L_diff) / slotLength)` slots after the announcing
   RB (14 slots with the CIP's example 1 s + 4 s + 7 s, as `3 + 4 + 7`), may carry the certificate
   instead of transactions; the certified EB's transactions then enter the ledger. An RB carries
   either a certificate or its own transactions, never both. An EB whose certificate cannot be
   included in time is discarded. About half of the RBs will therefore still carry transactions
   directly (0.95^13 is about 51% at f = 0.05).

Timing rules (CIP, "Protocol Flow" and "Protocol Parameters"):

- equivocation detection `3 L_hdr` from the announcement; a node votes only if it saw the header
  within `L_hdr`, saw no equivocating header for the slot, finished validating before
  `3 L_hdr + L_vote`, the EB is announced by the latest RB on its current chain, the EB is a
  valid extension of the announcing RB, and the EB is non-empty;
- constraints that make Leios security reduce to Praos security: `Delta_reapply < Delta_applyTxs`
  and `Delta_EB^W < 3 L_hdr + L_vote + L_diff + (Delta_RB - Delta_applyTxs)`, with
  `L_diff >= Delta_EB^W + Delta_reapply - Delta_RB - 3 L_hdr - L_vote`;
- the three `L` values are wall-clock durations, not slots; only the RB-to-RB comparison rounds
  up to slots;
- at most two announcements per (slot, issuer) election are relayed; announcements whose
  operational-certificate issue number is below the settled ledger value or more than one above
  it are ignored (the CIP's section on OCINs; a hot-key leak is then tolerated for up to roughly
  36 h instead of 90 days).

Parameters (CIP Table 7 "feasible" values; the testnet uses smaller ones):

| Parameter | CIP Table 7 | Musashi `dijkstra-genesis.json` |
|---|---|---|
| committee size `N_c` | 900 | `leiosCommitteeSize` 900 |
| quorum `tau` | 0.75 (`0.5 < tau < sigma(N_c)`) | `leiosQuorumStakeThreshold` 0.75 |
| `L_hdr` | 1 s | `leiosAnnouncementPeriodLength` 1000 (ms) |
| `L_vote` | 4 s | `leiosVotePeriodLength` 4000 |
| `L_diff` | 7 s | `leiosDiffusionPeriodLength` 7000 |
| max EB size `S_EB` | 512 kB | `maxEndorserBlockReferencesSize` 100000 |
| max EB transaction bytes `S_EB-tx` | 12 MB | `maxEndorserBlockTxsSize` 1000000 |
| max EB reference-script bytes | 12 MB | `maxRefScriptSizePerEndorserBlock` 4000000 |
| max EB execution units | 2000G steps, 7000M memory | `maxEndorserBlockExecutionUnits` 100000000000 steps, 310000000 memory |

Dijkstra encodes these as protocol parameters 40 to 48 (48 is the per-EB reference-script size limit) in `protocol_param_update`, with times in milliseconds (`uint .size 4`)
and the committee size as `uint .size 2`.

### Committee and keys

- The committee for an epoch is the top `N_c` pools by active stake from the stake distribution
  at the epoch boundary, ties broken by pool id ascending; the pool's position is its seat index
  (`voter_id`). Every seat votes on every EB of the epoch with its pool's stake as weight. A
  pool that has no valid voting key holds a *keyless* seat and cannot sign; a certificate naming a
  keyless signer is invalid. Earlier designs (wFA^LS with local sortition) were dropped in PR #1196.
- Dijkstra's `LEDGER`-side implementation seats the committee in the `SNAP` rule on the fresh mark
  snapshot (changelog 0.5.0.0), and exposes it through a `DijkstraEraForecast`.
- Voting keys are BLS12-381 **MinSig**: verification key in G2, signature and proof of possession
  in G1. The proof of possession is mandatory (rogue-key defence). The key rides in the pool
  registration certificate as the optional `bls_key` field of `pool_params`. Since #1573 the
  reference's `dijkstra.cddl` takes the key and the proof uncompressed,
  `bls_key = [bls_pubkey : bytes .size 192, bls_possession_proof : bytes .size 96]`, and a
  signature compressed, `leios_signature = bytes .size 48` (cardano-ledger fa5547e6
  `eras/dijkstra/impl/cddl/data/dijkstra.cddl:475, 488, 947`). Before #1573 it took the compressed
  forms, `bls_key = [bytes .size 96, bytes .size 48]` (cardano-ledger 9df9f98c, `:486`), as the
  CIP still does (`a2cac18039`, Appendix B). Activation is aligned with VRF key activation (epoch
  boundary).
  Rotation (about every 90 days) is **not settled**: pool re-registration versus a block-carried,
  opcert-style key is open (status report, "Key registration and rotation").
- `cardano-base` uses the IETF "POP" ciphersuite with the canonical `BLS_SIG_` and `BLS_POP_`
  domain-separation tags fixed internally per curve variant. The older Rust specification in
  `ouroboros-leios` describes the proof of possession as a 96-byte pair; the CIP, and
  `dijkstra.cddl` before #1573, use one G1 point compressed, 48 bytes, and since #1573
  `dijkstra.cddl` uses that point uncompressed, 96 bytes. Treat the encodings in `dijkstra.cddl`
  plus the `cardano-base` vectors as
  authoritative for N2 and confirm by cross-checking vectors, not by reading prose.

### Votes and certificates

```
leios_vote        = [announcing_rb_hash : hash32, voter_id : uint, vote_signature : bytes .size 48]
leios_certificate = [signers : bytes .size (0 .. 8192), signature : bytes .size 48]   ; dijkstra.cddl
```

The signed message is `announcing_rb_hash`. Certificate verification (CIP): format; voters are
committee members; signatures valid; summed stake of signers at least `tau` times total active
stake; verified against the announcing RB determined from the certifying RB's chain context (not
carried in the certificate). The signer bitfield is `ceil(N/8)` bytes (113 bytes for 900 seats).

## 3. Block and ledger format (Dijkstra)

From `dijkstra.cddl` at cardano-ledger `a51efc77` (the CIP's Appendix B diff is older and
differs in shape):

- `header_body` ends with `..., block_body_contains_leios_cert : bool,
  eb_references_announcement : [eb_hash : hash32, eb_size : uint .size 4] / nil`. The CIP draft
  instead has optional `announced_eb`, `announced_eb_size` and `certified_eb` fields. The header also
  carries `header_version_info = [highest_supported_major_version, self_reported_software_tag]`.
- `block_body_hash` carries the comment "merkle triple root", unchanged from earlier eras'
  CDDL. **It is stale** (section 11.5): in Dijkstra the hash is the Blake2b-256 digest of the whole
  encoded body, and `block_body_size` is that body's size; checked on real blocks.
- `block_body = [transactions, leios_certificate / nil, peras_certificate / nil]`.
- `pool_params` gains optional `bls_key`.
- Dijkstra changelog 0.5.0.0: new `LeiosBbodySignal` for `BBODY`, `LeiosEraBlockHeader` class,
  `kesMaxKeyAgeEpochs` (how long a registered voting key stays valid from the KES parameters),
  `seatInitialLeiosCommittee` taking a `TransitionConfig`, `encodeLeiosCert`/`decodeLeiosCert`,
  nine Leios parameters.
- Ledger application: a certified EB's transactions are validated against the state of the
  announcing RB (the certifying RB's predecessor); the "no validation" reapplication path is what
  makes adoption affordable (early ledger benchmarks: about 5x for value transactions, 50x for
  script transactions, status report). The ledger-side Agda rules are the LLF (`LEDGERS`,
  `BBODY`, CHAIN threading with pending announcement and timing window).

Activation (CIP "Versioning" and the design document): a new major protocol version and a new
ledger era (Dijkstra) because the block format changes (CIP-84 applies). The design document
lists two fall-backs if Leios and Dijkstra do not line up: Leios in the following era, or the
format in Dijkstra with validation failing until an intra-era hard fork enables it (feature
flags, as Peras does). Peras and Leios in one hard fork is possible but discouraged. No
mainnet date or protocol version is fixed; the CIP's own acceptance list (load tests, blueprint
conformance tests, formal spec, DeltaQ model, BLS key rotation specified, agreed parameters,
peer-reviewed implementation, months of open testnet, infrastructure readiness, executed hard
fork) is all unchecked.

## 4. Network

### 4.1 What the CIP says (revision `a2cac18039`)

Four new mini-protocols: `LeiosAnnounce`, `LeiosVotes`, `LeiosBlockNotify` (all
`StIdle --RequestNext(N)--> StBusy{tokens}` credit-based streams, intended usage: request 1000
then 100 more per 100 received, pipelined) and `LeiosFetch` (request/response: multi-block
request with all transactions for syncing, and a block-transactions request addressed by index
bitmaps, a roaring-bitmap style byte string of 9-octet slices). ChainSync headers carry the
announcement fields; BlockFetch bodies carry certificates; TxSubmission is unchanged. The
requirements are freshest-first delivery, Praos independence (Praos traffic must not be delayed
by Leios), existing resources and tolerable complexity. Nodes must also fetch EBs of competing
forks (those within the security parameter).

### 4.2 What the implementation and Blueprint say (newer)

`cardano-blueprint` `fe4cceb9` documents two protocols, which is what the prototype node speaks:

- **LeiosNotify, mini-protocol number 18.** States `StIdle` (client agency), `StBusy` (server),
  `StQuit` (server). Messages (CBOR arrays tagged by integer): `MsgDone [0]`, `MsgQuit [1]`,
  `MsgCanceled [2]`, `MsgLeiosNotificationRequestNext [3]`, `MsgLeiosBlockAnnouncement [4,
  announcement]` (the announcement is exactly the RB header bytes, with its KES signature),
  `MsgLeiosBlockOffer [5, point, eb_size]`, `MsgLeiosBlockTxsOffer [6, point]`, `MsgLeiosVotes
  [7, [1* vote]]`; `point = [slot, eb_hash]`. Votes and announcements are folded into one
  notification stream; a note says a separate votes protocol could take votes away later.
- **LeiosFetch, mini-protocol number 19.** `StIdle`, `StBlock`, `StBlockTxs`. `MsgDone [0]`,
  `MsgLeiosBlockRequest [1, point]`, `MsgLeiosBlock [2, endorser_block]`,
  `MsgLeiosBlockTxsRequest [3, point, bitmaps]`, `MsgLeiosBlockTxs [4, point, bitmaps,
  tx_list]`; `endorser_block = {* hash32 => uint32}`; `bitmaps = {* word16 => word64}` (64-wide
  windows). The Blueprint moved on 2026-10-16 (`0460c5a6`, following ouroboros-consensus#2416):
  `MsgLeiosBlockTxs [4, tx_list]` with each transaction `#6.24(bytes .cbor
  dijkstra.block_transaction)`, and `endorser_block = {+ hash32 => uint32}` (section 11.6, X12). The catch-up range request of the design document "was never implemented and is
  no longer planned"; catch-up uses ChainSync and BlockFetch plus per-EB fetches.

So the CIP's four-protocol text is already out of date relative to the code; the Blueprint
itself marks `endorser_block`, `bitmaps` and `tx` as underspecified and the bitmap encoding as
under discussion. The CIP says it "should be amended as implementors refine".

### 4.3 N2N versions and the handshake

The testnet relay answers a version query with exactly versions 14, 15 and 16 (section 8): no
new handshake version number was observed for Leios. Whether the Leios mini-protocols are gated
by a version, by the Dijkstra era, or by a node-side feature flag could not be established
without opening them, and this note makes no claim. That is the first thing N3 must resolve.
It also bore on G4, done 2026-10-17: the node now offers 14 and 15, and 16 with `ExperimentalProtocolsEnabled`, which the
testnet configuration sets (X9 of section 11.6). Version 16 adds only the Peras flag to the version data (cardano-diffusion
`NodeToNode/Version.hs` 85 to 95 and 187 to 189, identical at `c5117705` that cardano-node 11.1.3 pins, at `4b3ab766` that the testnet release `8c44d145` pins and at `96ee6e0e`
that the tip of the prototype's `cardano-node` branch pins; `latestReleasedNodeVersion` is 15 in consensus 4.2.1.0 and in the
release's `27fa649f` alike); the Leios mini-protocols have no version of their own. Answered in section
11.5 item 3: the release the testnet runs does not gate the Leios protocols on the version at all; what the relay does with
them is 11.7.

### 4.4 Other network-side changes

- Mempool: the CIP requires capacity of at least `2 x (maxBlockBodySize + S_EB-tx)` (24 MB with
  the 12 MB limit); the Porto workshop report puts the working figure at about 12 MB with
  per-transaction validation of 1 to 100 microseconds, and notes ledger, ChainDB, tx
  submission, the EB store and forging all depend on the mempool. The testnet sets
  `MempoolCapacityBytesOverride` 2,000,000.
- High-throughput TxSubmission (a "v2" in `ouroboros-network`) is a separate track, not part of
  CIP-164.
- Node-to-client: Leios-aware nodes serve certified blocks over LocalChainSync *inlined*: the
  certified EB's transactions are spliced into the ordinary segwit segments of the
  `ranking_block` CDDL, so existing N2C clients work unchanged. The header's `block_body_hash`
  covers the on-chain (empty) body, not the inlined one. New LocalStateQuery queries (for
  example the selected committee) are still to be added.
- Prioritisation: Praos traffic must not be delayed by Leios; the design relies on the
  multiplexer's fairness plus bounded kernel send buffers (`TCP_NOTSENT_LOWAT`), measurement
  still open.
- Chain selection in the prototype must treat a certified RB whose EB closure is missing like a
  missing body: filter, fetch the closure, re-select (ouroboros-consensus #2076 replaces the first
  "staging area" design).

## 5. Mapping onto this codebase

A proposal, mostly not built: of the rows below only the BLS keys (N2) and the pure codecs and clients of protocols 18 and
19 exist. The file names are those of the codebase before the module split (#82; see
[architecture.md](architecture/modules.md#modules)): `Handshake.scala` is now in `protocol/`, `Header.scala` and `Block.scala` in
`ledger/`. `jblst` is declared directly by `crypto` ([ADR 0025](adr/0025-jblst.md); blst-java until 2026-10-30, N2); the Plutus BLS12-381 builtins of the own evaluator use it too.

| Leios change | Where it lands | Notes and reuse |
|---|---|---|
| Protocol ids 18, 19; pure codecs and state machines | `protocol/` (pure codecs, like `ChainSync`, `TxSubmission2`); `network` (`Protocols`, new `LeiosNotifyClient/Server`, `LeiosFetchClient/Server`, registered in `NodeToNodeServer.Protocol` and `NodeToNode.over`) | `Mux`, `MuxChannel.recv` with incremental decoders and `Timed` are reusable as is. Credit and pipelining do not exist for these two, so keep them simple. Per-protocol agency and size limits as for the existing ones |
| Handshake versions and flags | `network/Handshake.scala`, `HandshakeClient` | Done in G4: `protocol/ProtocolVersion.scala` (`NtnVersion`, `NtcVersion`), offers up to `NodeToNode.Settings.maxVersion`, 16 with `ExperimentalProtocolsEnabled`; the Peras flag is never set |
| Dijkstra headers (announcement, cert flag, version info) | `node/Header.scala`, `Block.scala` | New era variant next to Conway; header hash and KES body-signature validation reuse `Praos`; body hash must cover the new body fields (L1 to confirm) |
| Certificate verification in block validation | `LedgerRules.scala` (`NodeRules`), `consensus/` | A new pure `LeiosCertificate` rule: committee lookup in the ledger view, signer-stake sum against `tau`, aggregate-signature check. The committee is a pure function of the mark snapshot, so it belongs in the ledger state with `ledger/Stake.scala` and `consensus/LedgerView.scala` |
| Committee and pool BLS keys | `ledger/Stake.scala`, certificate decoding in `ledger/Tx.scala`, `ledger/ProtocolParams.scala` (keys 40 to 48; Peras adds 49 and 50) | Pool-registration CDDL has `bls_key`; SNAP-time seating with the stable sort (stake descending, pool id ascending) |
| BLS keys, vote signing, aggregation, verification | new `crypto/.../bls/` next to `vrf/`, `kes/` | The SWIG binding of blst (then `foundation.icon:blst-java:0.3.2` through Scalus 1.2.0; since [ADR 0025](adr/0025-jblst.md) `tech.pegasys:jblst:0.3.18`) exposes `supranational.blst.{SecretKey,P1,P2,P1_Affine,P2_Affine,Pairing}`: `keygen`, `sign_with`, `hash_to` (with DST), `aggregate`/`add`, `in_group`, `compress`, `serialize`, `core_verify` taking a G2 key (MinSig works: G1 signatures, G2 keys), and `Pairing` aggregate/commit/finalverify. Covers key generation, signing, proof of possession, aggregation, subgroup checks and verification. Checked in N2 (section 9): the `P1_Affine(byte[])`/`P2_Affine(byte[])` constructors decode (and accept uncompressed forms and do not check the subgroup, so we check length, flag and `in_group` ourselves), the DST strings, and handle use as local accumulators; `aggregate` repeats the subgroup check on every call, so sums use `add`. Not checked: constant-time behaviour. The binding is a direct dependency of `crypto` (jblst, ADR 0025) |
| Forging: announce an EB, vote, build certificates | `forge/` (`Forger`, `BlockBuilder`, `Leadership`) | New pure `EbBuilder` from mempool snapshots, a vote-casting step with the node-local timers `L_hdr`/`L_vote`, a vote store with tally per announcing RB, certificate aggregation at forge time, key-file reading for the BLS key (`KeyFiles`) |
| Mempool | `mempool/Mempool.scala`, `MempoolState.scala` | Capacity and validation-latency requirements change (section 4.4); the "validated once, flagged" transaction set `S` of the CIP maps to a validation-verdict cache beside `VerificationCache`. The existing `--mempool-bytes` flag is the knob |
| EB store, transaction cache, closures | `storage/` | New `EbStore[F]` algebra: EBs and their transaction closures by hash for volatile forks, durable for certified EBs on the immutable chain (served to syncing peers, inlined for N2C). The prototype uses SQLite (`LeiosDB`); we would key it in RocksDB or files like `ImmutableStore`. Open question in the design: whether the committee is materialised in ledger state or recomputed |
| Chain selection with missing closures | `consensus/ChainSelection.scala`, `Follower.scala` | Candidate chains with an unresolved certificate are filtered until the closure arrives |
| N2C inlined blocks and new queries | `ntc/` (`NtcQuery`, `StateQuerySource`), `relay/ChainServer.scala` | Splice closure transactions into the segwit segments when serving; the Dijkstra era history entry |
| Observability | `log/NodeEvent.scala` (the log), `Query.scala` | New events: `LeiosBlockForged`, `LeiosBlockCertified`, EB acquired, vote accepted; the prototype logs similar kinds |

Everything above stays inside the existing style: pure rules, `F` only at the edges, a closed
error ADT (new `NodeError` cases for certificate and EB failures), and a recorded evidence row.

## 6. Risks and open questions

Specification in flux (as of the revisions in section 1):

- CIP versus code: mini-protocol set and numbering, header fields, proof of possession size,
  vote `voter_id` (`uint` in the CIP, `word16` in the Blueprint). The CIP is "Proposed"; the Blueprint is the freshest wire description and
  marks parts underspecified (EB map, bitmaps, transaction list encoding).
- BLS key rotation mechanism (CIP Appendix A requirement 2 unmet) and the activation boundary.
- Where the committee lives (ledger state versus derived at the boundary).
- Per-transaction execution-unit limits inside EBs (CIP discussion #1213), which parameters are
  governance-updatable, and constitution guard rails for them. The prototype hard-codes them.
- The certificate-to-ledger interaction (BBODY check, application order, timing window): the LLF
  Agda work is partly merged and the plan lists metatheory, extraction and conformance as
  deferred; there is no executable reference for the ledger rules except the Haskell code.
- Whether the N2N handshake gains a version for Leios (section 4.3), and the interplay with
  Peras (shared certificate and voting machinery; Peras `ObjectDiffusion` is the stated fallback).
- Catch-up without a range request; design of syncing from historical EBs (`leios.db` side-load
  exists in the testnet, which suggests the on-disk format may matter for interoperability).
- Resource figures: Praos-over-Leios isolation, GC and disk pressure under a worst-case burst,
  and the voting protocol at mainnet-scale committees are judged by prototype only. Resource
  requirements "cannot be estimated yet" (Porto report).
- Security: votes and certificates add a new cryptographic surface (rogue-key defence, subgroup
  and infinity checks, deterministic encodings), the BLS aggregate layer is "peer reviewed, awaiting
  independent audit"; our own code would be new and unaudited. The CIP's liveness threat (a
  26% stake attacker can block certification at `tau = 0.75`) is a throughput, not a safety, issue.
- Scope risk for this project: Leios touches consensus, the ledger, storage, mempool and the
  network. The Haskell implementation itself is a prototype; verifying against it before the
  design settles risks rework. The staged plan therefore separates pure, vector-testable parts
  (N2) from following the live network (N3) from block-producing interoperation (N4).

Contingencies the ecosystem discusses (Porto report): disabling by stake, a node setting to not
fetch or not vote, gradual rollout. A node that implements only the RB side can follow the chain
if it can resolve certified EBs; a node that does not validate certificates should say so.

## 7. Staged plan (refines N2 to N4)

Dependencies: **L1** (Dijkstra era: header, body, pool parameters, protocol parameters 40 to
48, `LEDGER`/`BBODY` for the new body hash and transactions) is a prerequisite for N3 and N4.
**G4** (handshake versions 15 and 16) was a prerequisite for N3 if the testnet required them; it is done (X9), and the
testnet accepted version 16 from us. N2 depends on neither.

**N2: BLS keys, votes and certificates (pure, in `crypto`).** Done 2026-10-14, results and deviations in section 9. Acceptance:

1. `crypto` has `LeiosBls` (MinSig): secret-key generation from a seed, public key (G2, 96 bytes),
   `sign`, `verify`, proof of possession (`create`, `verify`), `aggregate` signatures and public
   keys, and strict decoding that rejects off-curve, wrong-subgroup, infinity (where the scheme
   forbids it) and non-canonical encodings. Dependency: the blst binding declared directly (jblst
   since ADR 0025), licence recorded.
2. Pure `Committee.select(stakeDistribution, N_c)` with the CIP's order (stake descending, pool id
   ascending, truncated) and `Certificate.verify(committee, signers, signature, announcingRbHash,
   tau)` including the keyless-signer and quorum rules; `Vote` encode/decode per CDDL.
3. Test vectors from `cardano-base` (`bls12-381-test-vectors`, the POP/AUG vectors) and the
   golden `LeiosVote` file in `ouroboros-consensus-cardano/golden/cardano/leios`, each with
   provenance in a fixtures README; vectors from the Rust reference in `crypto-benchmarks.rs`
   cross-checked, with the 96-byte versus 48-byte proof-of-possession discrepancy resolved
   against `dijkstra.cddl` and recorded.
4. Properties: an aggregate of valid votes verifies; removing, duplicating, reordering signers,
   flipping any signature bit, replaying with another announcing hash, or a rogue key without a
   valid proof of possession all fail; certificate size is `ceil(N/8) + 48 + overhead`.
5. `check` passes; a recorded micro-benchmark of verification on 900 seats (the node needs it on
   the RB critical path). No ledger, network or node change in this stage.

**N3: follow the public testnet (read-only).** Prerequisites: L1 for decoding, G4 as needed.
Acceptance:

1. A recorded handshake and version result (done once: section 8) plus the first mini-protocol
   exchange on 18/19 (only after the owner confirms the exchange is acceptable against that
   public relay), with the observed gating (version, era, flag) documented here.
2. Pure codecs for LeiosNotify and LeiosFetch with round-trip and malformed-input tests against
   the Blueprint `messages.cddl`, and raw captured messages as fixtures with provenance
   (relay, date, node version).
3. Dijkstra RB headers and bodies decoded from the testnet (including `eb_references_announcement`
   and `leios_certificate`); the follower reaches the tip, validates the RB-side rules it can
   (Praos header rules, certificate structure, certificate signature and quorum using N2 and the
   committee from the stake distribution), and reports precisely what is skipped (EB transaction
   validation, ledger application, Plutus with the V4 cost model) in the same style as the
   Preview bootstrap report.
4. EB announcement, EB body and closure fetches work against the relay; the fetched closure
   hashes to what the announcement says; no EB transaction is applied unless the ledger rules for
   the Dijkstra era exist (L1).
5. Evidence row in `docs/compatibility.md`: testnet name, node version string, number of RBs,
   certificates verified, certificates failing (expected zero), and the "not checked" list.

**N4: devnet prototype against the reference.** Prerequisite: a buildable Leios reference node
(the `leios-prototype` branches or a release) in the reference image mechanism of
[reference-image.md](reference-image.md); the Dijkstra and committee rules from N3. Acceptance:

1. A `devnet.py` scenario with Haskell Leios pools and the Scala node as relay: every EB
   announcement, EB, vote bundle and certificate seen by the Scala node equals the reference's
   (hashes and raw bytes), committees equal at each epoch boundary, and the ledger state (K1
   comparator extended to Dijkstra) equal at epoch boundaries.
2. The Scala node forges RBs that announce EBs, votes as a committee member with a registered key
   and builds certificates that the Haskell nodes accept; its own announced EBs are fetched and
   certified by the reference committee.
3. Throughput and mempool numbers recorded with the performance conventions of
   [performance.md](performance.md), including the mempool capacity and validation latency
   targets above.
4. Contingency settings implemented and tested: do not fetch EBs, do not vote.
5. Honest scoping: if the reference is not stable enough at this point, the stage ends with the
   scenario defined and the divergence list from N3, not a partial implementation.

## 8. Testnet connectivity spike (2026-10-14)

Scope: network handshake only; no ledger work, no data kept beyond the bytes below. Done with
our own pure `Handshake` codec and the runtime's `Bearer.tcp` and `Mux` (a throwaway program built
against the compiled classes of the checkout). An attempt to open mini-protocol 18 after the
handshake was first declined by the session's safety policy; after the owner approved it on
2026-10-14 it was run (section 10): the relay closed the connection, so section 4's protocol numbers
still rest on the Blueprint and the prototype source, not on a live exchange.

Target: `leios-node.play.dev.cardano.org:3001` (resolves to 34.251.133.12), network magic 164.

| Proposal | Reply bytes (hex) | Meaning |
|---|---|---|
| versions 14, 15, 16 with the query flag | `8203a30e8418a4f401f40f8418a4f401f4108518a4f401f4f4` | `MsgQueryReply`: the relay supports exactly 14, 15 and 16; data for 14 and 15 `[164, false, 1, false]`, for 16 `[164, false, 1, false, false]`, that is initiator-and-responder, peer sharing enabled, no query, (v16) Peras flag false |
| version 14 | `83010e8418a4f500f4` | accepted 14; `[164, true, 0, false]` initiator only, no peer sharing (the answer to our initiator-only data) |
| version 15 | `83010f8418a4f500f4` | accepted 15, same data |
| version 16 | `8301108518a4f500f4f4` | accepted 16, same data plus Peras flag false |

Conclusions for N3: the relay accepts our handshake at all of 14 to 16 with magic 164; there is
no Leios-specific version number; the Peras bit is off. Raw replies are in the table, small
enough to be fixtures if N3 wants them (handshake codec test, provenance: relay above, node
version string `11.1.0.164-prototype-2026w38a` per the live config, 2026-10-14). Network
characteristics for N3: Shelley genesis `epochLength` 21600, `slotLength` 1, `securityParam` 108,
`activeSlotsCoeff` 0.05, `systemStart` 2026-09-07T00:00:00Z, protocol version 11.0, hard forks
to Conway at epoch 0, `ExperimentalHardForksEnabled` and `ExperimentalProtocolsEnabled`, a
`LeiosDbConfig` SQLite file; peer snapshot point slot 280825 / hash
`85f25eb3...c91d69`.

## 9. N2 results: BLS keys, votes and certificates (2026-10-14)

Implemented in `crypto/src/main/scala/xyz/kd5ujc/scarab/crypto/bls/` (pure; the only effect is the native library call,
confined to `MinSig.guard`). Roadmap item N2 / issue 71. Not audited; pre-release software.

### API

- `MinSig`: `sign`, `verify`, `provePossession`, `verifyPossession`, `aggregateSignatures`,
  `aggregateKeys`, `verifyAggregate`; the tags are `BLS_SIG_BLS12381G1_XMD:SHA-256_SSWU_RO_POP_`
  and `BLS_POP_BLS12381G1_XMD:SHA-256_SSWU_RO_POP_` (the `BLS12381MinSigDSIGN` choice in
  `cardano-base` `Cardano.Crypto.DSIGN.BLS12381.Internal`: no augmentation, tags fixed per curve).
  The signed message of a vote and of a certificate is the announcing RB hash's
  `getSignableRepresentation`. Since #1573 it is the hash's 32 bytes alone
  (`hashToBytes . unRankingBlockHash`, ouroboros-consensus 34a515b8
  `ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/Leios/Types.hs:161-162`, signed by
  `signVote`, `Leios/Voting.hs:661-667`; LEIOSCERT verifies a certificate over the same bytes,
  cardano-ledger fa5547e6 `eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Rules/LeiosCert.hs:137`;
  `RbHash.signable`), and the W49 testnet's certificate of block 24,193 verifies
  (`LeiosCertificateFixtureSuite`). From 2026-11-21 (#73) to #1573 it was the hash's CBOR encoding
  `58 20 || hash` (34 bytes, ouroboros-consensus 2416493b `Leios/Types.hs:138-141`), under which the
  testnet's certificate of block 97,276 verified; before #73 Scarab signed the 32 raw bytes, under
  which that certificate does not verify. The message of a proof of possession is the 96 compressed
  bytes of the key.
- Typed values with private constructors: `Seed` (32 bytes), `SecretKey` (non-zero scalar below
  the group order; `generate(seed)` is `blst_keygen` as `genKeyDSIGN`), `VerificationKey` (G2),
  `Signature` and `ProofOfPossession` (G1). A signature is 48 bytes compressed; its strict decoder
  requires the exact length, the compression flag, a valid point and the prime-order subgroup, and
  rejects the identity. Since #1573 a key (192 bytes) and a proof (96) are uncompressed and decoded
  as cardano-base 0e095885 decodes them (`rawDecodeFixedSized`,
  `cardano-crypto-class/src/Cardano/Crypto/DSIGN/BLS12381/Internal.hs:471-480, 654-665`): blst's
  `deserialize` of the uncompressed form only, a point on the curve other than the identity, the
  subgroup left to verification. Since rc-2026w50 (#1803) a buffer with the compression flag is
  refused, where cardano-base 3446787a let blst read the compressed form in its first half and
  ignore the rest; each key or proof is kept as its point's own uncompressed encoding. Opaque types: `Seed`, `SeatId` (16 bits), `RbHash`, `Signers` (bitfield,
  at most 8192 bytes as the Dijkstra block body's CDDL bounds it; `Signers.fromBytesUnbounded`
  reads release 11.1's certificates, whose bitfield has no bound), `Weight` (an exact `Rational`,
  the reference's `type Weight = Rational`).
- `Committee.fromSeats` (checks each proof of possession once; a failing proof makes a keyless seat,
  as `mkLeiosCommittee`), `Committee.honoured` (seats whose keys the ledger already admitted),
  `Committee.select(candidates, N_c)` (stake descending, pool id ascending, truncated), `Vote`
  (`sign`, `verify`, `encode`, `decode`), `Certificate` (`aggregate`, `verify`, `encode`, `decode`).
  `Certificate.verify` is `verifyLeiosCert` of cardano-base `c1e1ed8d` (`Leios.hs:289-340`): committee
  size, bitfield length (bits at or beyond the committee size ignored), keyless signers, the exact
  summed weight against `required`, then one pairing check against the sum of the signers' keys,
  failing with the reference's five `VerificationError` cases.
- Every other failure is a `BlsError` case (closed ADT; no strings, no exceptions); a failure of the
  native library during verification stays `BlsError.Backend`, no verdict on the certificate. The
  CBOR codecs are strict (shortest form, definite length, no trailing bytes) and fail with `CborFault`.

### Decisions where the sources are silent or differ (all recorded here, none silent)

- **A proof of possession is one G1 point** (a signature), not the 96-byte pair of the older Rust
  specification in `ouroboros-leios/crypto-benchmarks.rs`. Before #1573 it was read compressed, 48
  bytes: the proofs in the proto-devnet genesis are 48 bytes and verify, and regenerate byte for
  byte from the secret keys. Since #1573 it is encoded uncompressed, 96 bytes
  (`PossessionProofSizeDSIGN`, cardano-base 3446787a
  `cardano-crypto-class/src/Cardano/Crypto/DSIGN/BLS12381/Internal.hs:584-585`), and the
  proto-devnet's proofs, read from their compressed form, still verify (`MinSigVectorSuite`).
- **Padding bits of the signer bitfield are ignored**, as `verifyLeiosCert` ignores them
  (`globalIx < n`). Until 2026-11-21 Scarab refused a certificate with one set (`SignersPaddingSet`), a
  difference never approved that refused certificates the reference accepts; it was corrected to the
  reference (#73).
- **No signer is no case of its own**: the weight is zero, so `InsufficientWeight` against any positive
  threshold, and `InvalidSignature` (the empty key sum) when nothing is required, as in the reference.
  Until 2026-11-21 Scarab refused it as `NoSigners`; corrected with the padding rule.
- **A vote's signature that is the identity** is decoded from LeiosNotify as the reference decodes
  it (`Signature.decoded`, `LeiosNotifyDecoder`), and verification refuses it, as cardano-base
  3446787a refuses it at verification (`blsCoreVerify`, `Internal.hs:345-364`, through `verifyDSIGN`,
  `:413-414`) and at aggregation (`:617-619`); the strict `Vote.decode` rejects it at decode. A proof
  that is the identity is rejected at decode, as cardano-base 3446787a rejects it
  (`Internal.hs:662-664`). A certificate's signature is decoded as the reference decodes it, the
  identity included (`Signature.decoded`), and verification refuses it.
- **Quorum is a fraction of total active stake**: each seat weighs its pool's stake ratio and the
  threshold is `ppLeiosQuorumStakeThreshold` (`getLeiosCommitteeFromView`, ouroboros-consensus
  2416493b `Shelley/Ledger/Ledger.hs:990-993`), both exact; the caller passes `required`.
- Not modelled here (ledger-side, N3/L1): expiry of a registered key after
  `ceil(slotsPerKESPeriod * maxKESEvolutions / epochLength) + 2` epochs (Blueprint), activation at
  the epoch boundary, the choice of the announcing RB.

### Vectors

| Source | What it proves |
|---|---|
| Proto-devnet pools 1 to 3 (`ouroboros-leios/demo/proto-devnet`: `bls.skey`/`bls.vkey` and the `blsKey` proofs in `shelley-genesis.json`, made by `cardano-cli` on `cardano-base`) | secret key to verification key; each registered proof verifies under the `BLS_POP_` tag with the key's 96 compressed bytes as message; **our regenerated proof equals the registered one byte for byte** (BLS signing is deterministic, so this fixes tag and message framing; the proto-devnet wrote keys and proofs compressed, 96 and 48 bytes, the encoding read before #1573) |
| `cardano-base` `serde_test_vectors` | a signature's off-curve, outside-subgroup and uncompressed encodings are refused with the right reason; for a key or a proof, an off-curve encoding is refused and a compressed one has the wrong length, and since #1573 an uncompressed one outside the subgroup decodes and is refused by verification, as in cardano-base 3446787a (`testBLSOutsideSubgroup`, `cardano-crypto-class/testlib/Test/Crypto/DSIGN.hs:291`) |
| Golden `LeiosVote` of the consensus prototype (`leios-prototype` `cef41f6b`) | `[hash, 1000, signature]` decodes, the signature is a valid G1 point, and re-encoding gives the same bytes |
| Not used | `bls_sig_aug_test_vectors` (NUL/AUG ciphersuite for G2 signatures, a different scheme); no seed-to-key golden exists upstream, so key generation from a seed is covered by the same library call and by determinism only |

Properties (ScalaCheck, `LeiosCertificateSuite`): any valid vote verifies; an aggregate of valid
votes is a certificate that verifies with the signers' weight; flipping any single bit of the
signature or the hash, or a bit of the signer bitfield that names a seat, fails; another announcing
hash fails; a duplicated signature, an added or removed signer, a signature moved to another seat
fail; a signature made under another tag fails; a vote or a certificate whose signature is the
identity never verifies; certificate size is `ceil(N/8) + 48` plus 4 to 6 bytes of CBOR heads (166
bytes for 900 seats; the property draws up to 2,000 seats, which give 4 or 5); committee seating
equals a model sort. A test shows a rogue-key aggregate verifying when keys are aggregated without
proofs and stopped by the committee (`SignerWithoutKey`). Keys and proofs are checked by two
exhaustive sweeps (deterministic tests, not ScalaCheck properties) over one seat of each sign flag:
every one-bit flip of a key or a proof is refused at decode (`MalformedPoint`), the compression flag
included; a compressed key or proof padded to the uncompressed size is refused too, as cardano-base
0e095885's own test has it.

### Benchmark: 900 seats

`tools/runMain xyz.kd5ujc.scarab.crypto.bls.BlsBenchmark`, one thread, JDK in the build container, warm, host shared
with other jobs (indicative only):

| Operation | Time |
|---|---|
| verify a certificate, 700 signers (at least 3/4) | median 1.7 ms (min 1.2, max 2.9) |
| verify a certificate, 900 signers | median 1.6 ms (min 1.4, max 2.6) |
| verify one vote | 0.6 ms |
| aggregate 900 signatures | 0.5 ms |
| sign a vote | 0.19 ms |
| build the committee (900 decoded keys, 900 proof checks), once per epoch | 0.7 s |

The first version used the binding's `aggregate`, which re-runs the subgroup check on every call, and
took 45 ms; the sum uses `add`, and blst's `core_verify` checks the subgroup of the key it verifies
under, the summed key included. A certificate is cheap enough for the RB critical path; the
committee build belongs to the epoch boundary.

## 10. N3 probe of the public testnet relay (2026-10-14, owner-approved)

Read-only connection to `leios-node.play.dev.cardano.org:3001`, magic 164, with our runtime
(`Bearer.tcp`, `Mux`, `HandshakeClient`, `KeepAliveClient`) and the new pure codecs
`LeiosNotify`/`LeiosFetch` (`network/`, Blueprint `messages.cddl`; round-trip, state-admission and
malformed-input tests) with clients `LeiosNotifyClient`/`LeiosFetchClient` (`network/`).
The probe is `LeiosProbe` in the test sources of `network`
(`tools/runMain xyz.kd5ujc.scarab.network.LeiosProbe <host> <port> <magic> <seconds> <outfile>`).

| Attempt | Result |
|---|---|
| Versions 14, 15, 16, initiator only, KeepAlive only, 40 s | handshake accepts 16; the connection stays up (pings answered) |
| Same, then `MsgLeiosNotificationRequestNext` `[3]` on protocol 18 | the relay **closes the connection** within a second, before any reply |
| Version 16 only with the Peras flag set | accepted; closed the same way on protocol 18 |
| Duplex (initiator and responder) connection, listening on 18 and 19 for 60 s without sending | handshake accepted, no bytes on 18 or 19 (the relay does not start its Leios client toward a connection it has not promoted) |

So **no EB announcement, offer, vote or certificate was received, and nothing was verified against
real data**: the relay does not serve LeiosNotify to an initiator-only follower that has not run
the Praos protocols, or does not offer protocol 18 on versions 14 to 16 at all. The first
possibility fits an on-demand responder that exists only for a warm or hot peer; the second fits
the gating being something other than the version (section 4.3). N3 must settle which by driving
ChainSync, BlockFetch and TxSubmission first (needs Dijkstra header decoding, L1) or by asking the
Leios team; this note makes no claim beyond the table. The recorded handshake replies are now a
test (`fixtures/leios/testnet/handshake-replies.tsv`, `LeiosTestnetHandshakeSuite`). Even with real
votes, verification needs the committee: the Shelley genesis of the testnet has one pool with
`blsKey: null`, so the voting keys exist only in on-chain pool registrations (N3 with L1).

Follow-up (section 11.7, 2026-10-16): driving ChainSync and BlockFetch first, on version 16, and a
LeiosFetch request in place of the LeiosNotify one, end the same way, so the first possibility above
(the Praos protocols not having been run) is ruled out; the cause is still open.

## 11. N3: following the public testnet (2026-10-16, owner-approved, read-only)

Status: current (what was run and what it showed). Dates are 2026-10-16. Everything below was read
from the public relay `leios-node.play.dev.cardano.org:3001` (network magic 164) as a client that
submits nothing: no transaction, no vote. In this work the relay saw ten connections, one at a time:
a ChainSync and BlockFetch probe (version 14), two probes with one LeiosNotify pull (version 16), one
with one LeiosFetch request (version 16), two short header captures (300 and 20 headers), the full
header capture, two block captures (2 and 7 blocks) and one run of the node's own `CaptureMain`
(the baseline of 11.4). The full header capture was 154,698 headers in 200 seconds at 64 headers
per pipelined round with 25 ms between rounds (a syncing node's pace on one peer, about 84 MB);
blocks were fetched one at a time, half a second apart. The captures are kept outside the
repository; the fixtures take what the tests need.

### 11.1 The published configuration

The testnet's own name is `musashi` (the dojo network of the Leios team). Its configuration is
published, with the other Cardano environments, at
**`https://book.play.dev.cardano.org/environments-pre/leios/`** (`config.json`, `topology.json`,
`peer-snapshot.json` and the byron, shelley, alonzo, conway and dijkstra genesis files), the
deployment of `input-output-hk/cardano-playground` `docs/environments-pre/leios/`. The Leios team's
relay recipe, `input-output-hk/ouroboros-leios` `testnet/` (`README.md`, `pin-config.sh`,
`run-node.sh`; main `614b10d2`), pins an older snapshot of the same files and names the bootstrap
relay `leios-node.play.dev.cardano.org:3001`. The files of 2026-10-16 were kept in
`fixtures/leios/testnet/config/`, byte for byte as downloaded, until #743 replaced them with those of
the restarted network (section 12). Seven of the eight equal the pinned
snapshot of the relay recipe; `config.json` differs (the recipe's is older: `MinNodeVersion`
`11.1.0.164-prototype-2026w36`, `MempoolCapacityBytesOverride` 2,000,000 and a `Filepath` for the
LeiosDb, none of which the live file has; the live one adds snapshot delays and different trace
forwarder queues). The live `config.json` is the authority.

| File | SHA-256 (of the file) | Blake2b-256 (the hash `config.json` lists) |
|---|---|---|
| `config.json` | `de4673d1e527baf0ddfc0a87be0a9ba906eafb78ae97d6f1a1eafdc2d5f0233c` | not listed |
| `topology.json` | `d260ed809bed60384c8837443d8457062a58d7dca00a4e38d75fd65b486ff2cb` | not listed |
| `peer-snapshot.json` | `8bb27980a308bf2e046021ff8d3763f4af4879c2145011a47d2cfcd280163085` | not listed |
| `byron-genesis.json` | `4620a2a14b26731467c954263eb2af9b86e5f5248aae247f1c183ca0368dde65` | `5809f031d8dc8ae8091f66a80ebe8f7d173e475436110c462a0533ed65954639` (over the canonical JSON, as the node verifies it) |
| `shelley-genesis.json` | `da8508afc546a0b1824d93629a7a5fc8c0898d85095c2cf1b25730eb99d5a151` | `1944510a4fd91415444285231058f6f6ff0f6f3ff3d0356c76c00c5a77f29567` |
| `alonzo-genesis.json` | `23bf365cae730137ad6868787f20ef4f58e446d22617d7b824f1c75695c760b5` | `387a7c4880477ce7b128566fa7f9f9ed99ee04476084e9f6332b6d42d907faab` |
| `conway-genesis.json` | `51e9d92f09ea79e61811983b4b1e299926a61b352c3313aaebc7c287169ae2f0` | `e2951aa7f08dcd89bb6ca7fcf9acae5c46bdefb5a9affbac769bbe1902e982eb` |
| `dijkstra-genesis.json` | `e3a0f8edd086e0c1fccc9fa04b58fa76b8f735ce1214f854072078f7c823e8be` | `aa1238f505479a9b104d2cc001b4bf951062cd527200bea9a1857bdd0dc41085` |

`LeiosTestnetConfigSuite` checks every listed hash with the node's own `StartFile.read`.
Not published: signing, KES, VRF or operational-certificate keys of the pools (none are needed for a
read-only follower), a checkpoints file, and the committee: the testnet's BLS voting keys exist only
in the pool registrations on the chain (the Shelley genesis pool has `blsKey: null`).

### 11.2 The parameters

| What | Value | From |
|---|---|---|
| Name, magic | `musashi`, 164 | `shelley-genesis.json` `networkMagic`; `ouroboros-leios` `testnet/README.md` |
| Node build | `MinNodeVersion` `11.1.0.164-prototype-2026w38a`. The release of 2026-09-22 (`input-output-hk/ouroboros-leios` `f65db01c`; its CHANGELOG: "no state wipe and no respin: schema and wire formats are unchanged from w38") is `cardano-node` `8c44d145` on `leios-prototype`, which pins `ouroboros-consensus` `27fa649f`, `cardano-ledger` `d93c6546`, `ouroboros-network` `4b3ab766`, `cardano-base` `fbfb3f05` (`flake.lock` and `cabal.project` at those revisions). Whether the relay runs that exact build or a later one is not published | `config.json`; the above |
| Consensus | `Protocol: Cardano`, `ConsensusMode: PraosMode`, `ExperimentalHardForksEnabled`, `ExperimentalProtocolsEnabled`, `TxSubmissionLogicVersion: TxSubmissionLogicV2`, `LeiosDbConfig.Backend: SQLite` | `config.json` |
| Eras | `Test{Shelley,Allegra,Mary,Alonzo,Babbage,Conway}HardForkAtEpoch` all 0: no Byron block. There is no `TestDijkstraHardForkAtEpoch`: the chain enters Dijkstra by itself (11.3) | `config.json` |
| Time | `systemStart` 2026-09-07T00:00:00Z, `slotLength` 1 s, `epochLength` 21,600, `securityParam` 108, `activeSlotsCoeff` 0.05, `slotsPerKESPeriod` 129,600, `maxKESEvolutions` 62 | `shelley-genesis.json` |
| Protocol version | genesis 11.0 (Conway); every header reports `[12, 0]` or `[12, 67]` (11.3) | `shelley-genesis.json`; headers |
| Genesis stake | none at the top level; `extraConfig` seats one pool (`fd32267b…ea88`, VRF key hash `f8eb3533…bdc5`, cost 0, margin 0, `blsKey: null`) with 900,000,000 lovelace delegated to it, and 30,000,000,000,000,000 lovelace in an enterprise address; maximum supply 45,000,000,000,000,000 | `shelley-genesis.json` |
| Leios parameters | committee 900, quorum 0.75, announcement period 1,000, vote period 4,000, diffusion period 7,000 slots; EB transactions 1,000,000 bytes, EB references 100,000 bytes, EB execution units 310,000,000 memory and 100,000,000,000 steps; reference scripts 1,048,576 bytes per block, 4,000,000 per EB, 204,800 per transaction; minimum pool margin 0.015; reference script cost 1.2 per 25,600 bytes; a Plutus V4 cost model of 251 values | `dijkstra-genesis.json` |
| Block limits | `maxBlockBodySize` 90,112, `maxBlockHeaderSize` 1,100, `maxTxSize` 16,384 | `shelley-genesis.json` |
| Peers | one bootstrap relay; `useLedgerAfterSlot` 151,200; the peer snapshot lists the same host three times (the three big ledger pools at slot 280,825, hash `85f25eb3…1d69`) | `topology.json`, `peer-snapshot.json` |
| Handshake | versions 14, 15, 16 accepted, magic 164, no Leios-specific version, Peras off (section 8) | the relay |

### 11.3 What the chain looks like (blocks 0 to 154,697, captured 21:57 UTC)

| Observation | Value |
|---|---|
| Headers | 154,698, from block 0 (slot 12) to block 154,697 (slot 3,448,307, epoch 159); the relay's tip was block 154,701 |
| Era index of the envelope | 6 (Conway) for blocks 0 to 4,254 (epochs 0 to 3), **7 (Dijkstra) from block 4,255 (slot 86,463, the 64th slot of epoch 4)** to the tip: 4,255 and 150,443 headers |
| Header shape | **12 elements in both**: the Praos header body with the protocol version replaced by `header_version_info` and the two Leios fields appended (`dijkstra.cddl` 56 to 71). The Conway-indexed blocks have it too (11.5) |
| Header element 9 (`protocol_version` in the release, `header_version_info` in the pinned CDDL) | `[12, 0]` in 153,845 headers, `[12, 67]` in 853 (first at block 28,533, last at 154,222): major version 12, the first Dijkstra protocol version; the second number is a minor version in the release and a software tag in the CDDL (11.5 item 2) |
| Block layout | index 6, block tag 7: `[header, bodies, witnesses, auxiliary data, invalid]` (the Conway layout); index 7, tag 8: `[header, [transactions, leios_certificate / nil, peras_certificate / nil]]` |
| Block body hash | tag 7: the merkle digest of the component hashes; **tag 8: the Blake2b-256 digest of the whole encoded body**, and `block_body_size` is the body's encoded size (11.5) |
| Producers | epochs 0 and 1: the genesis pool only (1,062 and 1,050 headers); epochs 2 on: three pools; from epoch 15 on: more, 147 distinct issuers in all (most first seen between epochs 15 and 24) |
| Announcing headers | 65,469 (42%); first at block 17,397, slot 371,614 (epoch 17); `eb_size` 37 to 199,998 bytes (median 99,183) |
| Headers with `block_body_contains_leios_cert` | 25,531 (16.5%); first at block 17,403, slot 371,723; 24,251 of them also announce, 1,280 do not |
| Block bodies | largest 88,873 bytes, median 73 bytes: most blocks are empty or hold a certificate, full blocks come with the transaction generator |

### 11.4 How far this node followed

"Follow" has two meanings here, and the answers differ.

**The node itself stops at the first header.** `follow --config config.json` reads the
configuration (every hash verified; `ExperimentalHardForksEnabled` is recorded in `configUnsupported`
as "the Dijkstra era is not implemented"), derives the genesis ledger from `extraConfig` (two outputs,
one pool: `GenesisState` already reads that, 11.5 item 4), connects, agrees version 14, and
intersects at Origin. The first header's envelope has index 6, `NtNHeader.codec` accepts it, and
`Header.fromRaw(Conway)` refuses its 12 elements: the node's own capture path (`CaptureMain`, which
uses `Peer.nodeToNode`) ends with `protocol: decode header: expected 10-element array`, a typed
`PeerError.Protocol`, at block 0. Zero blocks, zero headers.

**The new read-only tools followed the whole chain**, header by header, from Origin to block 154,697
(`LeiosCaptureMain` captures, `LeiosCheckMain` checks; the rules are `LeiosHeaderChain` in
`consensus`, the decoders `HfcHeader` in `protocol` and `LeiosHeader` and `LeiosBlock` in `ledger`):

| Check, per header | Result over the 154,698 headers |
|---|---|
| Envelope `[era, tag24(header)]` decodes (`HfcHeader`: Conway-indexed, Dijkstra-indexed, any other index kept as a value) | 4,255 + 150,443, none unrecognised |
| `LeiosHeader` decodes the 12-element body | all |
| Chain: `prev_hash` is the previous header's hash (Blake2b-256 of the exact header bytes), block numbers rise by one, slots rise | all |
| Operational certificate: the cold key's signature over hot key, sequence number and KES period; the KES period within `maxKESEvolutions` 62 of the certificate's | all |
| KES signature (Sum6KES) over the exact header body bytes | all |
| Operational certificate counters never decrease per issuer | all |
| VRF proof under the epoch nonce (evolved from the hash of the Shelley genesis file through 160 epochs: evolving nonce per block, candidate nonce frozen 4k/f slots before the end of the epoch, last-block nonce of the previous epoch) | all. The VRF input contains the nonce, so one wrong nonce anywhere would fail every later header: the nonce rules of Praos hold unchanged for these headers over 160 epochs |
| Leader threshold against the genesis stake | 2,112 headers (epochs 0 and 1, led by the one genesis pool, relative stake 1) |
| Leader threshold, epochs 2 on | **152,586 headers `Unchecked`**: the stake comes from the chain's transactions (pool registrations, delegations), which this follower does not apply; an issuer's VRF key is taken on trust at first sight |
| Block bodies | the six blocks then kept as fixtures (replaced by #743; two of tag 7, four of tag 8: empty, with transactions, announcing, certifying) decode, and in every one the body hash and the body size equal the header's, the certificate flag equals the presence of the certificate, and a certificate does not come with transactions (`LeiosBlock.faults`; consensus `Shelley/Ledger/Block.hs` 224 to 231); the body hash of two 88 kB tip blocks was checked by hand as well |
| Leios certificate | decoded strictly (`Certificate.decode`: bitfield up to 8,192 bytes, a signature that is a valid G1 point); **not verified** in this check (2026-10-16); verified since #73 against the committee of a captured state (X5) |

Nothing was applied to a ledger: 0 blocks are ledger-validated, because the Dijkstra era has no
ledger rules in this node and the Conway-indexed blocks carry a header the Conway rules do not read.
The whole check takes about four minutes on one core (`LeiosCheckMain`: 255 s, 2026-10-16).

### 11.5 Findings that change what sections 3, 4 and 10 say

1. **The hash of a Dijkstra body is not a merkle root.** Section 3 repeated the CDDL comment
   "merkle triple root". The ledger computes `hashBlockBody (MkDijkstraBlockBody m) = extractHash $
   getMemoBytesHash m` (cardano-ledger `eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/BlockBody/Internal.hs`
   line 120): the Blake2b-256 digest of the original encoding of the whole body
   `[transactions, leios_certificate, peras_certificate]`. Checked on four real blocks.
2. **The Leios header is in blocks tagged Conway.** In the release the testnet runs, the Praos header
   body is the one type of Babbage, Conway and Dijkstra (`ouroboros-consensus` `27fa649f`:
   `Cardano/CanHardFork.hs` line 130 and following has all three as `ShelleyBlock (Praos c)`), and it
   carries an optional Leios extension: `ouroboros-consensus-protocol` `Protocol/Praos/Header.hs`
   lines 118 to 121 (`hbProtVer`, `hbLeiosExt :: StrictMaybe HeaderLeiosExtension`), 141 to 150
   (the certificate flag and the EB announcement), 228 to 243 (the encoder writes 10 or 12 elements
   by whether the extension is there) and 262 to 265 (the decoder reads either). Every header of
   this chain has it, so Conway blocks (blocks 0 to 4,254) have the 12-element header and the old
   five-part body, and Dijkstra blocks the same header with the new two-part block. A decoder
   written to `conway.cddl` (10 elements) cannot read this network's first block. In that release
   the element before the Leios fields is `hbProtVer`, a protocol version (`[12, 0]`; `[12, 67]` in
   853 headers, a minor version of 67, issued by 10 of the 147 pools; the cause is not known); the pinned `dijkstra.cddl` and cardano-ledger
   name it `header_version_info = [highest_supported_major_version, self_reported_software_tag]`
   with the same wire format (cardano-ledger-core `Block.hs` 147 to 156, "neither field is
   validated"). The consensus main branch (`8f56bc89`, which this repository pins) instead has a
   separate `Praos2` protocol for Dijkstra only (`Shelley/Protocol/Praos.hs` 228 to 326): the
   testnet follows the prototype release, not main.
3. **The N2N handshake does not gate Leios.** `Ouroboros.Consensus.Network.NodeToNode` of the release
   (the comment before `initiator` and `initiatorAndResponder`: "network currently doesn't enable
   protocols conditional on the protocol version"; `withHot` with `StartOnDemand` for mini-protocols 18
   and 19) registers the Leios protocols as hot protocols of every version. Section 4.3's open
   question "version, era or flag" is answered: not the version. What the relay does on 18 and 19 is
   11.7.
4. **The genesis `extraConfig` is read already.** `GenesisInjections.read` reads `initialFunds`,
   `stakePools` and `stakeCredentials` from `extraConfig` (cardano-ledger `Shelley/Genesis.hs` 213 to
   260, the embedded `data` form); the node derives the two genesis outputs, the one pool and the
   genesis stake of epochs 0 and 1 (`LeiosTestnetConfigSuite`). The file form of an injection
   (`InjectionFromFile`, 796 to 846) is not read. `PoolParams` has no BLS key, so a registered
   voting key would be dropped.
5. **LeiosNotify carries at most sixteen votes in the prototype**: `MsgLeiosVotes = [7, [1*16 vote]]` in
   `ouroboros-consensus-cardano/cddl/node-to-node/leiosnotify/leiosNotify.cddl` (consensus main
   `144cb4f1`, 2026-10-14: "TODO Bound the votes in the blueprint too"); the Blueprint does not bound
   them. The codec refused more until #744 (2026-11-03): the decoder of the build the testnet runs
   (ouroboros-consensus `2416493b`, `LeiosDemoOnlyTestNotify.hs:384-388`) reads a definite list of any
   number of votes, and the codec did too; rc-2026w49 bounds them again, 1 to 16 (`decodeListUpTo`,
   ouroboros-consensus a65b396b `Ouroboros/Consensus/MiniProtocol/LeiosNotify/Type.hs:349-353`), and so
   does the codec (section 12.3). The same file shows
   `announcement = header.header`: the announcement is the ChainSync header of the announcing block,
   whichever era index it has.
6. **A compatibility hazard the node has, not a Leios finding.** `NodeToNode.over` and
   `NodeToNodeServer.Protocol` give the multiplexer the protocols 0, 2, 3, 4 and 8, and `Mux.scala`
   (line 109) ends the connection at the first SDU on any other protocol number ("data on
   unexpected mini-protocol"). A Haskell Leios peer that has this node on a duplex connection can
   start its LeiosNotify and LeiosFetch initiators on 18 and 19 (`initiatorAndResponder` of the
   release, `StartOnDemand`); that was not observed, because the relay never started them toward us
   (11.7), so this is read from the two sources, not shown on the wire.

### 11.6 What is implemented and what is not: the gap table

IDs are stable names for the integrator to turn into issues; none was filed ("Not yet" points at
these). "Cited" is the source read, at the revisions of sections 1 and 11.2 and, where it says
"pinned", at the revisions in `models/src/main/cddl/upstream/SOURCES`.

| ID | What is missing | Where it matters | Cited |
|---|---|---|---|
| **X1** | The node cannot follow this chain yet. A peer's ChainSync header of era index 7 is read as the Leios header (`NtNHeader`, `Header.fromRaw`), and under `--reference-build leios` the header gate validates it as the build's ChainSync client does (#54): the ledger view forecast from the anchor (Conway's across the boundary, `DijkstraCrossing.forecast`, or Dijkstra's own, `forecastInEra`), the chain-dependent state translated into Praos2's and ticked, then the envelope and Praos2's rules, the leader check on the forecast stake (`NodeHeaderRules`, `Praos2Headers`; `DijkstraHeaderRulesSuite`). With the node's own setup of the testnet (maximum major version 12, the chain started in Dijkstra with Praos2's state, #54) the gate validates the chain's headers from its genesis and from a captured ledger state (`DijkstraHeaderGateSuite`). What still stops it: `follow` refuses the Leios build (`ReferenceBuildFlag.follows`), and `LedgerRules` applies no Dijkstra block (`DijkstraNotYet.Rules`) | the follower | `dijkstra.cddl` 56 to 71, 105 to 114; 11.4 |
| **X2** | `Era` has no `Dijkstra`: the era history, `HardForkConfig` (no trigger at protocol version 12, `eraProtVerLow` 12), `ShelleyBasedEra`, the state mirror and the Haskell state-file telescope know seven eras. The chain enters Dijkstra at epoch 4 with no `TestDijkstraHardForkAtEpoch`, so a governance hard fork to protocol version 12 the node would have to derive from its own ledger. Adding the case breaks exhaustive matches in `consensus` (`HardFork.scala`, `SomeEra.scala`), `storage` (`ConsensusCodecs.scala`, `LedgerFileCodecs.scala`) and the era generators of `consensus` tests; this stage did not touch them | consensus, storage | cardano-ledger-core `Internal/Definition/Era.hs` 140 (pinned) |
| **X3** | No Dijkstra ledger: `LEDGER`, `BBODY` with the Leios signal (`LeiosBbodySignal`), the transaction body (key 14 `guards` in place of `required_signers`, sub-transactions, the inline `is_valid` flag, Plutus V4 as `language 3` with the cost model of `dijkstra-genesis.json`), certificates, `pool_params.bls_key`, the rules that use the protocol parameters Dijkstra adds (update keys 34 to 56, which `ProtocolParams` holds; the translation from Conway is implemented, `Translate.conwayToDijkstra`, except for the outputs in the backing store, whose native reference scripts it does not re-encode; the node does not enter Dijkstra) | the rules | `dijkstra.cddl` 3 to 54, 116 and following, 719 to 733 (pinned); the Dijkstra changelog (section 3) |
| **X4** | No stake distribution without a ledger: from epoch 2 the leader threshold of every header (152,586 of 154,698) is unchecked, and a pool's registered VRF key is not compared | header-first validation | 11.4 |
| **X5** | The checks block application runs on a certifying block before the certified endorser block's closure (`Forker.applyBlock`, ouroboros-consensus 2416493b `Storage/LedgerDB/Forker.hs:631-666`) are mirrored as a pure function (`LeiosCertification.check`, #73; tracked before as #102): the parent's announcement, its hash, the committee of its tip (the set snapshot's, with `ppLeiosQuorumStakeThreshold`, `leiosCommitteeOfTip`) and `verifyLeiosCert`, failing with the reference's four `LeiosExtValidationError` cases. The testnet's certifying block 97,276 passes them from its parent's state (`LeiosCertificateFixtureSuite`). What remains: the node does not apply a Dijkstra block yet, so nothing calls the check (X1, X3), and chain selection's forecast check of a certificate (`LeiosCertificateForecastRejected`) is not mirrored | `LeiosBlock`, `Certificate.verify`, `consensus.leios` | `dijkstra.cddl` 937 to 942; section 9 |
| **X6** | `peras_certificate` is carried as bytes; the ledger's `validatePerasCert` is a placeholder that returns `False` | Peras | cardano-ledger `BlockBody/Internal.hs` 235 to 246 (pinned) |
| **X7** | Endorser blocks: an announcement is recognised in a header (65,469 on this chain), and a certifying block's certified closure is applied before its tick ([Dijkstra](compatibility/dijkstra.md), #54); the EB store (`<db>/leios`, #830), with an import of a reference node's LeiosDB in the W49 schema (`import-haskell-db`, `LeiosReferenceDb`), is wired to open at the start of a node of the Leios build (`LeiosStorage`, #54). W49 ignores the old `LeiosDbConfig` key and `follow` requires a directory through `--db` or `DatabasePath`; the chain database promotes and collects the store as the immutable tip moves (#830), and fetching is what fills it; chain selection parks a ranking block whose certified endorser block's closure the node has not acquired at the announced point and reconsiders it once it has (`LeiosCertGate`, #54), which on a Leios network parks every certifying block until something writes the store; the reference's fetch decision is mirrored as pure code (`consensus.leios`: the fetch state, the decision over the peers' offers and the closure's jobs, drawn with the reference's `StdGen`), keyed by an endorser block's point, its slot and hash, as rc-2026w49 keys it, so that a block announced again at another slot is fetched, voted on and selected there on its own (#1688; the store still holds one body per hash); the node runs it (#54): the decision loop, which decides at each change that can matter and at a request's deadline, as rc-2026w51's does (paced at 20 ms until then, #1809), the state started from the store's complete closures and pruned at the immutable tip (`FetchKernel`), and each answer checked, written through the store chain selection reads and reported as acquired at its point once that write landed, as `processLeiosBlock` and `processLeiosBlockTxs` do (`LeiosAcquisitions`), a body hashed against the point asked for (`Replies`; `RepliesSuite`, `LeiosFetchRegistrationSuite`). What makes an endorser block fetchable is ChainSync's (#54): each header the gate validates goes, with the header state as of its predecessor and the ledger view it carries (`hswtLedgerView`), to the connection's handling inside the peer's bracket (`LeiosChainSync`): a certifying header's claim is counted, a second endorser block claimed certified for one election costing the peer the connection (`noteCertificationClaim`), and the endorser block its predecessor announced recorded as offered at that view's `plvMaxEbTxsSize`; an announcement, counted once per election by the node's own dedup (`LeiosAnnouncements`, `onAnnouncementCentral`'s `selfPeer`), focuses its endorser block; an accepted Genesis jump records the offers of its headers past the last jump; the decision reads the slot the node's blockchain time publishes (`BlockchainTime`, `hardForkBlockchainTime`) and the closure's bound forecast from the immutable tip (`LeiosChainSyncSuite`, `LeiosFetchForecastSuite`, `BlockchainTimeSuite`, and `LeiosFetchEndToEndSuite`, after the first case of `RecoveryPath.hs` up to the certificate's verification). An announcement is relayed (#54), a peer's over ChainSync and one the node forged alike: a new one, an equivocation too, is appended to the node's one log of what it relays, before it is published locally, and every peer's LeiosNotify server reads that log from its start (`LeiosCentral.announced`, `LeiosNotifyLog`, `LeiosNotifyRelay`; `onValidAnnouncement`, `leiosNotifyServer`, #1678); what the fetch logic reports as acquired (`AcquiredEb` and `AcquiredEbTxs`, `LeiosAcquisitions`) is offered in the log while it holds an announcement at that point, each part once, with no lead from the immutable tip, as rc-2026w49 offers (`LeiosNotifyRelay`, `leiosOfferRelay`; `LeiosNotifyRelaySuite`); `LeiosMinOfferLead` is not read. Each hot peer runs a LeiosNotify client (#54): a peer's announcement is counted against its own (`onAnnouncement`), its slot's onset held to the clock's skew, relayed while at most 300 s old and refused past 600 s (`announcementValidity`), checked against the immutable tip out of context (`validateAnnouncementHeader`), then processed as one over ChainSync is; its body and closure offers are held to its announcements and recorded as its offers; its votes go to the vote state (`LeiosNotifyHandling`, `LeiosNotifyPeerState`; `LeiosNotifyClientSuite`, `LeiosAnnouncementCheckSuite`), and each vote the vote state counts is appended to the log until its deadline. The node votes (#54) as rc-2026w49's voter does (`runLeiosVoting`, #1573): with the `--shelley-bls-key` keys read at start, a keeper keeps a vote round for each acquired closure whose election, as the immutable tip forecasts it, seats one of the keys, until the round's window to vote ends, and makes current the round of the block the selection's tip announces, never one below the slot of a round made current before or voted in; a voter takes the current round once the node accepted its announcement within `L_hdr` of the election slot's onset and saw no other of its election, validates its block at once, asking before each transaction whether the round is still current, votes once the window opens if it still is, the tip announcing the block and no equivocation seen, and takes the round up again if the tip comes back to it; the block is voted on if the closure applies to the announcing block's own state, at the block's slot, which is its announcer's (no tick, as rc-2026w49's `validateEraEndorserBlock`), each transaction the transaction cache holds validated under that state's major protocol version reapplied without LEDGER's static checks and every other applied with all of them, as rc-2026w49's re-builder does (`validateEbClosure`), the witness signatures of those it applies in full, and of their sub-transactions, verified in parallel while the spent outputs are read and handed to the rules by the node's verification cache, the application staying in order (`VerificationCache.warmWitnesses`, an Improvement, #79), and the window is still open; a peer's closure transactions whose every input is on the chain are pre-validated as they arrive, in parallel on the tip's state in its epoch, and recorded as validated when they pass, so the check reapplies them (`LeiosPrevalidation`, an Improvement, #79); each seat's vote goes to the vote state, which the servers relay (`LeiosVotingRun`, `LeiosVoter`, `LeiosClosureCheck`; `LeiosVotingRunSuite`, `LeiosClosureCheckSuite`); the forger certifies (#54): a Dijkstra block whose parent announced an endorser block at least the certification gap earlier and for whose parent the vote state assembled a certificate carries the certificate and no transaction (`decideLeiosCertify`, `mkBody`), whether the store holds the closure or not, as rc-2026w49 certifies (`getLeiosCertToForge`, #1573); without the closure it announces no endorser block, and chain selection parks it until the closure is acquired, as it parks any such block; where the slot's preparation applied the certified closure ahead of the slot, the endorser block it may announce is made of the pool's transactions revalidated on the parent with that closure applied, ticked to the slot (`PreparedForging.dijkstra`, as rc-2026w49's `prepareOn`, ouroboros-consensus `d6856cd1` `NodeKernel/Forge.hs:412-433`); a slot forged without a preparation, or whose preparation found the closure missing or refused, announces none ([prepared forging](compatibility/relay-and-mempool.md#validation-time-limits), #1573, #1689; the Leios build's forger does not use the certifying view of #1380, `Forger.warming` and `CertifyingView`), traced as `leiosBlockCertified`, `leiosBlockForged`, `leiosBlockAnnounced` and `leiosCertifiedAndAnnounced` (`DijkstraForge`, `LeiosCertifier`; `DijkstraCertifySuite`, and block 97,276's body and header reproduced from its certificate in `LeiosCertificateFixtureSuite`). A wanted body is written together with those of its transactions the mempool holds, taken from its index of them by the hash an endorser block lists them by, so only the others become jobs and a closure the mempool holds whole is acquired with its body, in the decision's first round (`leiosTxsInMempool`, `writeBodyWithLocalTxs`, #54; `RepliesSuite`, `LeiosFetchLatencySuite`, `DijkstraMempoolSuite`). The node keeps the reference's LeiosTxCache (#54): the announcements of the 128 newest endorser blocks, their bodies and the transactions those reference, by count, each transaction recorded as fetched or as validated under a protocol version's parity, by the mempool (its transactions a body pulls) or by the voting thread (what it validated in full), and evicted before each collection of the store (`LeiosTxCache`, `LeiosTxCacheIndex`; `LeiosTxCacheIndexSuite`, `LeiosTxCacheSuite`); a forged closure's transactions are recorded as validated under the forge's version; no cross-EB fills (the cache's transaction locations); and there is no inlining for node-to-client | storage, consensus, `ntc` | sections 4.4 and 5; `dijkstra.cddl` 105 to 108 |
| **X8** | Mini-protocols 18 and 19 were never answered by the relay (11.7). Under `--reference-build leios`, with an endorser-block store, every connection that agreed on node-to-node version 16 or later carries protocols 18 and 19, hot and started on demand (`HotBundle.leiosAt`, `versionHasLeios` and `withHot` of the reference's `NodeToNode.hs`; #54); a release build's connections are unchanged. LeiosFetch's runtime is the reference's (#54): the pipelined client of depth 150 (`LeiosFetchPipelined`), which each hot activation runs inside the per-peer bracket (`FetchPeers.registered`, `LeiosFetchNode.initiator`), the server answering from the endorser-block store as a hot responder (`LeiosFetchServer`, `LeiosFetchStoreHandler`), their decoder resumed across SDUs, and the ingress limits of rc-2026w51, by side (`IngressLimits.leios`); one node fetches a body and its closure from another's store through them (`LeiosFetchRegistrationSuite`). LeiosNotify's server runs as the reference's (#54): it counts each request as a credit and holds it, answers the held requests in order with what comes next in the node's log for its peer (X7), votes that follow one another in one message, and answers its quit with `MsgCanceled` for each request still held, then `MsgDone`, so the peer can demote the connection and promote it again on the same bearer; a request that finds 1,000 credits held ends the connection (`LeiosNotifyServer`, `leiosNotifyServerPeerLookahead`, `leiosNotifyServer`; `LeiosNotifyServerSuite`), and the probe's LeiosNotify client and the LeiosFetch client, against one server, are told of an endorser block's announcement, body and closure and fetch the body (`LeiosNotifyRelaySuite`). LeiosNotify's client runs as the reference's (#54), beside the LeiosFetch client of each hot activation: 1,000 requests outstanding, each held back until the immutable tip can forecast the current slot (`awaitImmTipCanForecastNow`), and, told to stop, `MsgQuit` at once, the replies outstanding collected unhandled, then `MsgDone` (`LeiosNotifyPipelined`, `leiosNotifyClientPeerPipelined`; `LeiosNotifyPipelinedSuite`, `LeiosNotifyClientSuite`) | network | consensus `NodeToNode.hs` of the release |
| **X9** | ~~Handshake: the node offers version 14 only; the relay accepts 14 to 16, 16 adding the Peras flag~~ Resolved (G4, [#34](https://github.com/KD5UJC-XYZ/scarab/issues/34)): both sides offer 14 and 15 by default, as cardano-node 11.1.3 (`latestReleasedNodeVersion` is 15, `Cardano/Node.hs` 456 of consensus 4.2.1.0), and 16 with `ExperimentalProtocolsEnabled` (`limitToLatestReleasedVersion`, diffusion `Node.hs` 1152 to 1165). The Peras flag is off, so version 16 differs from 15 only by the fifth element of the version data. The public Leios testnet sets the key, so its relay is offered 14 to 16 and answers 16 | handshake | section 8; `LeiosTestnetHandshakeSuite`, `HandshakeNegotiationSuite` |
| **X10** | `TxSubmissionLogicVersion: TxSubmissionLogicV2` is not modelled. The Leios mempool is, under the Leios build (#54): Dijkstra transactions are admitted by Dijkstra's MEMPOOL, and the capacity is a ranking block plus one endorser block's reservation (`computeMempoolCapacity`), the testnet build's figure on a devnet (698,176 bytes on `up-dijkstra`'s parameters) | mempool, TxSubmission2 | `config.json` |
| **X11** | `ConsensusMode: PraosMode` with ledger peers after slot 151,200 and a peer snapshot: no ledger peers, no peer snapshot, one bootstrap relay only | topology | `topology.json`, `peer-snapshot.json` |
| **X12** | The CDDL pipeline (`models-gen`) takes the Leios CDDL it was given: `dijkstra:header` (12-element body, round trip byte for byte, `LeiosTestnetHeaderSuite`), consensus' `leiosNotify.cddl` (a module `leios-notify`; its `;# import header as header` needs `header.cddl` as a second module of that name; `LeiosNotifyCddlSuite` compares the generated reader with the hand-written codec, sixteen votes included) and, since G4, the Blueprint's `leios-fetch/messages.cddl`, now at `0460c5a6` ([#174](https://github.com/KD5UJC-XYZ/scarab/issues/174); a module `leios-fetch`; its `base` is the consensus `base` module plus `word16` in `overrides/base-word16.cddl`, and it includes the `dijkstra` era module for `dijkstra.block_transaction`, so the generated reader decodes each transaction; `LeiosFetchCddlSuite`, the cuddle root `leios-fetch:leiosBlockFetchMessage`, fuzz targets `leios-fetch` and `leios-notify`). Since 2026-10-20 ouroboros-consensus `main` has its own LeiosFetch CDDL (#2416, merged; `tx = #6.24(bytes)`, the inner type left open because neither the protocol nor the LeiosDB decodes it); the Blueprint's file stays the pin. The wire of `0460c5a6`, which the codec writes: `MsgLeiosBlockTxs` is `[4, [* tx]]` (the client checks the answer against its own request, `LeiosFetch.answers`), a transaction is `#6.24(bytes)` whose bytes the codec keeps as they came and does not read (as the reference decoder), an endorser block names at least one and at most `maxTxsPerEb` = 17,142 transactions (`(600,000 - 5) / 35`, `Leios/Types.hs` of ouroboros-consensus `7b239a16`), and so does a transaction list, definite or indefinite. The older form of `fe4cceb9` (`[4, point, bitmaps, tx_list]`) was read as `LeiosFetch.Message.LegacyBlockTxs` until #744 removed it: the Leios testnet's build (ouroboros-consensus `2416493b`, section 12) writes only `[4, [* tx]]`, as a definite list, and its decoder reads a definite message list whose length is matched with the key before any field (`LeiosDemoOnlyTestFetch.hs:279-282, 319-323, 350-388`); the codec now reads and writes `MsgLeiosBlockTxs` and the message frame so. Bitmaps: the Blueprint draws an indefinite-length map; the reference decoder (`decodeBitmaps`, `MiniProtocol/LeiosFetch/Type.hs` of ouroboros-consensus `main` `7b239a16`, 2026-10-22, lines 387 to 435) takes `decodeMapLenOrIndef`, so a definite map is accepted, and its encoder always writes the indefinite one. This codec reads both and writes the indefinite one, for byte parity. The decoder also applies the reference's checks, each a typed error: at most `ceil(maxTxsPerEb / 64)` = 268 entries (`TooMany`), no zero bitmap (`ZeroBitmap`), no window at or above 268 (`BitmapWindowOutOfRange`), windows strictly ascending (`BitmapWindowsNotAscending`), in the reference's order. As in native `encodeLeiosEb`, `encodeLeiosFetch` and `encodeBitmaps`, the pure encoder writes the supplied typed values; emptiness, collection bounds and bitmap semantics are decoder checks. It has no receive-state byte cap, and the `fe4cceb9` form carries the same bitmaps and decode checks. The generated reader and the codec have explicit differences, tested separately: the codec does not read the bytes inside tag 24 (the generated reader requires a Dijkstra block transaction), and the CDDL has neither the entry bound where the codec has `maxTxsPerEb` nor the bitmap checks above, and the generated writer writes a definite bitmaps map where the codec writes the indefinite one (`LeiosFetchCddlSuite` reads each other's bytes). The native `decodeNestedCborBytes` primitive accepts definite byte strings only; chunked byte strings remain accepted by the generated Blueprint reader and are explicitly refused by the codec comparison test. `LeiosFetchDecoder` checks declared collection bounds before entries and each bitmap before the following entry, then validates record arity after its fields, following `decodeRecordSum`/`decodeRecordNamed`; it preserves every opaque transaction payload byte. `LeiosFetch.byteLimit` records the reference receive limits (Idle 65,535, Block 600,010, BlockTxs 550,000 bytes; Done inactive), and the block client passes its state limit to the mux driver. This does not implement the transaction-fetch client or establish relay interoperability. The decoders read every hash as exactly 32 bytes, as the testnet build's `decodeFixedSized` does (#744); the `EbHash` and `TxHash` wrappers themselves keep any bytes. `LeiosWordSuite` checks the full unsigned slot/bitmap range, bounded transaction sizes, separate hash roles and constructor refusal outside each word type; the ranking-block announcement and cryptographic hash-length checks remain separate. Not generated: `dijkstra:block` and `pool_params` (the 12 rules with a required member after an optional one, `docs/models.md` section 8). The cross-check was run for both new modules (G4) and again for LeiosFetch at `0460c5a6` (#174, `cddl_crosscheck.py run --count 40`: `leios-fetch` 40 of 40 terms in each direction, 31 byte-exact, no exemption) | `models` | `models/src/main/cddl/models.conf` |
| **X13** | `header_version_info` is not interpreted: nothing compares `highest_supported_major_version` with the chain's version or the node's maximum; the earlier eras' `protocol_version` is checked against the ledger's on mainnet | envelope checks | cardano-ledger-core `Block.hs` 147 to 156 |

### 11.7 The Leios mini-protocols against the relay

Three probes, each its own connection and each after ChainSync from a known point to the relay's tip:
(a) one `MsgLeiosNotificationRequestNext` on protocol 18 (version 16, initiator only); (b) one
`MsgLeiosBlockRequest` on protocol 19 for the endorser block the newest announcing header names (slot
3,448,578, EB hash `5cac54a5…fcfb`; version 16); (c) section 10's probes of 2026-10-14: the request
without the Praos protocols, and a duplex connection that only listens. The relay accepts the
handshake, serves ChainSync and BlockFetch normally, and **ends the connection within a second of the
first message on protocol 18 or 19** ("closed by peer"); a duplex connection that sends nothing gets
nothing on 18 or 19 in 60 seconds. No raw LeiosNotify or LeiosFetch message was therefore captured,
and no endorser block, vote or announcement message was seen. (The testnet release,
`11.1.0.164-prototype-2026w38a`, predates ouroboros-consensus#2416, so it may still have spoken the form of
Blueprint `fe4cceb9`; the build the restarted testnet runs does not, and #744 removed that form, X12.) Hypotheses, none shown: (1) the
relay's handling of an initiator-only inbound peer has no responder for 18 and 19 (in the release,
`initiator` registers them as `InitiatorProtocolOnly` and only `initiatorAndResponder` as responders
too); (2) the responder exists only for a peer the relay has made hot in its own peer governor, and
our connection is inbound and unknown to it; (3) the sender-driven driver of LeiosNotify
(`runLookaheadFixedSenderPeerWithLimits`, byte limit `smallByteLimit` in `LeiosDemoOnlyTestNotify.hs`)
rejects a first request that is not part of a pipelined credit run (the usage the CIP describes:
request 1,000, then 100 more per 100 received). Settling it needs the relay's trace (`Net.Mux.Remote`,
`LeiosNotify.Remote` at Debug are in its own `config.json`, not ours to read) or a local Haskell node
(11.8).

### 11.8 Proposed plan for #73 (devnet prototype)

1. **Get the reference node** in the reference-image mechanism ([reference-image.md](reference-image.md)): the
   Leios team's relay image (`ghcr.io/input-output-hk/ouroboros-leios/cardano-node-testnet`) or a build of
   `cardano-node` `8c44d145` (the w38a release) for the testnet's behaviour, and the proto-devnet of
   `ouroboros-leios` `demo/proto-devnet` (three pools with BLS keys; section 9's vectors come from it) for a
   private network. Record the revision of every dependency as 11.2 does.
2. **Settle the gating on a loopback network, with the reference's own trace.** One Haskell Leios node (no
   public host), the namespaces `Net.Mux.Remote`, `Net.InboundGovernor.Remote`, `LeiosNotify.Remote` and
   `LeiosFetch.Remote` at Debug, and `LeiosChainProbe` as initiator-only, then as duplex with the Praos
   protocols served. Outcome: which hypothesis of 11.7 holds and the first message the responder accepts.
3. **Let the node follow the devnet's Dijkstra chain** (X1, X2): `HfcHeader` in `Peer`/`NodeToNode.connect`,
   `LeiosHeader` and `LeiosBlock` in the header and block paths, `Era.Dijkstra` with its trigger, a
   Dijkstra `EraLedgerState` starting from the Conway rules (the header and block layouts differ; the
   transaction rules mostly do not on a devnet that submits Conway-shaped transactions), and a typed refusal
   for what is not ported (X3), so a Dijkstra block is never applied as a Conway one.
4. **Committee and certificates** (X5): read `bls_key` from the devnet's pool registrations into the ledger
   state (a `PoolParams` field and its CDDL), seat the committee at the epoch boundary with
   `Committee.select`, verify each certificate against its announcing ranking block with section 9's code, and
   compare with the reference's committee query.
5. **Mini-protocols** (X8): carry 18 and 19 in the multiplexer and the servers, serve and consume LeiosNotify
   and LeiosFetch for the devnet, store EBs and closures (X7), hash-check an EB against its announcement.
6. **The scenario** in `scripts/devnet.py`: Haskell Leios pools plus the Scala node as relay; compare
   announcements, EBs, vote bundles, certificates and the committee with the reference's (hash and bytes), and
   the ledger at epoch boundaries (the K1 comparator extended to Dijkstra). Throughput with the conventions of
   [performance.md](performance.md). Stop at the defined scenario and the divergence list if the reference is
   not stable enough. The Haskell half is `devnet.py leios-traffic` (#73): BLS-registered reference pools that
   announce, vote on and certify endorser blocks under a load past the ranking block, judged on every node's
   chain ([running/devnet.md](running/devnet.md)); the Scala relay is still to join it.
7. **Regression**: the header rules stay a test (`LeiosHeaderChainSuite` runs the first 1,100 headers from
   the genesis; `LeiosCheckMain` runs any capture), and a new capture is taken when the testnet respins: the
   restart of 2026-10-18 was one, and #743 replaced the captures of this section with the restarted
   network's.

## 12. The Leios reference: the build the testnet runs (2026-11-03, #711)

Status: current. Decided on 2026-11-03 on [#711](https://github.com/KD5UJC-XYZ/scarab/issues/711):
the Leios reference is the build the public Leios testnet runs, not the released node (whose
consensus gives the Dijkstra block a Praos header) and not unreleased consensus `main`. Its
revisions are in section 1 and `docs/data/reference-pins.json`.

### 12.1 How the build was identified

- Since 2026-12-18 the reference build is release `rc-2026w51` of `ouroboros-leios` (`leios-rc-2026w51`, #1865): its
  image `ghcr.io/input-output-hk/ouroboros-leios/cardano-node-testnet:rc-2026w51` (digest
  `sha256:2123455446621cab3b2f2bbfc73b4234c8915f3a8c236643565a0d71d1f59df5`, which `scripts/devnet/dijkstra.py` pins)
  reports cardano-node `644be6202a64dda12d2d622b90a712af0aeccc6d` (11.3.0.164), whose `cabal.project` pins
  cardano-ledger `8261c3ff482d0c081d332144a2f8d90ddda480d1`, ouroboros-consensus
  `ee9649b0d1e10ad522f925ea2f7ec4150e454e88` and ouroboros-network `b658ab887dc2f852b71521b53a3aa92d2c8ff3b6`; it
  pins no cardano-base, and links CHaP's cardano-crypto-class 2.7.0.0, released from `f779339b`, whose code differs
  from `0e09588551fc519720cba17d1016c2f25666aff6`'s only in the secp256k1 verify calls' FFI types. Its release notes require a respin: the node refuses the indefinite
  byte strings the chain before it holds (cardano-ledger#6326). Its `state` layout is rc-2026w49's, so
  `leios-rc-2026w49` and `leios-rc-2026w50` are read as it.
- From 2026-12-16 to 2026-12-18 the reference build was release `rc-2026w50` of `ouroboros-leios` (`leios-rc-2026w50`, #1799): its
  image `ghcr.io/input-output-hk/ouroboros-leios/cardano-node-testnet:rc-2026w50` (digest
  `sha256:509b2798ee7235889c18361d95560524cf43933ff084671cd5b6dc3633932d38`, which `scripts/devnet/dijkstra.py` pinned until 2026-12-18)
  reports cardano-node `abef1282d116c90edf22b16b859412eb19dc345d` (11.3.0.164, branch `leios-main-compat`), whose
  `cabal.project` pins cardano-ledger `df9c580532e62a0a5dc819656586865c7c55819f`, ouroboros-consensus
  `e77b540d075d2876ab73eabf35e51c44f4f221b6`, ouroboros-network `610b560d8fb2a7c299c6d49ace3b22f6c2253e0a` and
  cardano-base `0e09588551fc519720cba17d1016c2f25666aff6`. There was no respin: the release follows the chain the
  rc-2026w49 nodes made, and keeps their `state` layout, so `leios-rc-2026w49` is read as it.
- From 2026-12-04 to 2026-12-16 the reference build was release `rc-2026w49` of `ouroboros-leios` (`leios-rc-2026w49`, #1573), the
  build of the testnet respun from that day. Its image
  `ghcr.io/input-output-hk/ouroboros-leios/cardano-node-testnet:rc-2026w49` as re-cut on 2026-12-04 at 00:40Z (digest
  `sha256:eb2296ddbfad5a59ab7dff9c288bfc88ef2c6021b93e119dba181ee0eb32ff3f`, which `scripts/devnet/dijkstra.py`
  pins) reports cardano-node `78843ec2cf0b43fd323387224c60df66acc636c5` (branch `leios-main`): `2570ee81`, which the
  tag's first image reported, built with plutus 1.73.0.0 and a cardano-ledger whose PlutusV4 cost model takes all
  369 parameters. Its `cabal.project` pins cardano-ledger `fa5547e6f32509839e725f82f8b4e7edd0d1be63` (the sources of
  `cf400247eedcc2d442e89bbdd48ac3e79c977f66` but for that count, `Plutus/CostModels.hs`), ouroboros-consensus
  `34a515b82439260f08513b6a4655a32e0caf634b` (the sources of `a65b396bd67e209edaad2ec874e13c6105da85fa`),
  ouroboros-network `7732e7ec55aebe14248b4958fd58050a7d723d71` and cardano-base
  `3446787a29853c81fab4ae85e24d4beb71607aae`. Its release notes (ouroboros-leios `CHANGELOG.md`, `rc-2026w49`) say
  that it no longer carries the prototype's wire and certificate formats and requires a respin, and its ledger state
  layout is not `rc-2026w47`'s: Scarab reads no snapshot recorded under a former name of the build, so a node of it
  syncs the respun chain from its genesis or imports a database of the new build
  ([snapshots](running/snapshots.md)).
- From 2026-11-23 to 2026-12-04 the reference build was release `rc-2026w47` (published 2026-11-20,
  `leios-rc-2026w47`, #1365). Its image `ghcr.io/input-output-hk/ouroboros-leios/cardano-node-testnet:rc-2026w47` (digest
  `sha256:9f10c52796370fc5a0aaceb81d7ffe492d9ac371970c8ea33ecfba1bae2c16cd`) reports cardano-node
  `b9c1dbea7dd2affa4fe06403720c09ffcdcc2c13`, whose `cabal.project` pins ouroboros-consensus
  `d91b355756945df073f0acce83e24c021e7b0d88` and the same cardano-ledger and ouroboros-network as
  `rc-2026w44`. Its release notes, and those of `rc-2026w45` and `rc-2026w46`, say "No resync, no
  respin". The rest of this list records the `rc-2026w44` build it replaced.
- The testnet's live `config.json` (read 2026-11-03) names `MinNodeVersion` `11.2.0.164-rc-2026w44`.
- Release `rc-2026w44` of `input-output-hk/ouroboros-leios` (published 2026-11-01, tag commit
  `12998e99`): its `flake.lock` locks the input `cardano-node-leios` (branch `leios-prototype`) at
  `b004fe0c50913dcdaa827a98e68a43d0ccce152a`, and the release's image
  `ghcr.io/input-output-hk/ouroboros-leios/cardano-node-testnet:rc-2026w44` (digest
  `sha256:70439665b4b93c58ecaa8f73c8919ac7b358f938dd262b6644cd515270773fca`) reports, with
  `--version`, node version 11.2.0.164 and that git revision.
- That commit's `cabal.project` pins, by `source-repository-package`, the cardano-ledger,
  ouroboros-consensus, ouroboros-network and cardano-base revisions of section 1 (and cardano-api,
  cardano-cli, cardano-keys, cardano-config and typed-protocols revisions this note does not use).
- The release notes say that nodes of `rc-2026w44` and of the previous release, `rc-2026w43`, talk to
  each other with unchanged wire formats; the node of `rc-2026w43` pins the same cardano-ledger and
  cardano-base revisions, and so does that of `rc-2026w42`, so the decoders this section relies on are
  those of every node the testnet has accepted since its restart.

The oracle of `scripts/oracle/leios-testnet` is built from these revisions (the ledger and
cardano-base packages from source; consensus's two-line block envelope copied), and
`fixtures/reference/leios-testnet-blocks` holds its verdicts (on blocks and headers since #711, on
transactions alone since #750; its README and `provenance.json` have the counts).

### 12.2 What the build reads, and what changed in this node

Read at the pinned revisions; each is a case of the corpus.

| What | The build | Before #711 this node read |
|---|---|---|
| Eras | `CardanoShelleyEras`: Babbage and Conway `ShelleyBlock (Praos c)`, Dijkstra `ShelleyBlock (Praos2 c)` whose header is the Leios header (`Cardano/Block.hs:269-278`, `Protocol/Praos2.hs:57`) | a Leios header in blocks of tag 7 too (the release of section 11.5 item 2) |
| Block envelope | `[tag, block]`, `enforceSize`: a definite list; tag 7 Conway, 8 Dijkstra (`Cardano/Node.hs:174-199`) | tag 7 and 8 as Leios blocks; an indefinite envelope |
| Block, body, transaction | `decodeRecordNamed` of 2, 3 and 4 items, definite or indefinite; the transactions `decodeSeq` (`Dijkstra/Block.hs:34-42`, `BlockBody/Internal.hs:191-208`, `Tx.hs:175-182`) | the same; unchanged |
| Header, header body, version info, announcement | `decodeRecordNamed`, definite or indefinite (`Leios/BlockHeader.hs:308-344`, `Block.hs:163-166, 184-189`); no `RecD` record, so a detached one is refused | `RecD` records, a detached form read and an indefinite one refused (cardano-ledger f649f975, #716) |
| Version info | `BlockHeaderVersionInfo`: two `Word32`, neither validated (`Block.hs:147-166`) | a `ProtVer`, the major at most 13 |
| VRF certificate | `decodeRecordNamed`, definite or indefinite; the output exactly 64 bytes (`Decoding/DecCBOR.hs:627-652`) | a definite list, an output of any length |
| KES signature | over the header body's original bytes (`getSignableRepresentation = originalBytes`, `Leios/BlockHeader.hs:164-165`) | over the body encoded again |
| Leios certificate | `decodeRecordNamed` of the signers (at most 8,192 bytes) and the signature, byte strings definite or chunked (`Decoding/DecCBOR.hs:721-736`); the signature a compressed G1 point of the subgroup, the identity included (cardano-base `BLS12381/Internal.hs:476-491`), which verification refuses | canonical CBOR only, and the identity refused at decode |
| Records in a transaction | every `RecD` record is read by `decodeRecordNamed` from decoder version 12 (e.g. `Mary/Value.hs:308-321`) | decoded at version 12 (#750, section 12.5) |

`LeiosBlock.decode` and `LeiosHeader.decode` now read as the first column says, and the header
decoding corpus of #716 no longer holds Leios cases (they are in the new corpus).

### 12.3 The network after its restart (read-only, 2026-11-03)

The testnet was restarted on 2026-10-18 (`systemStart` 2026-10-18T00:00:00Z, every genesis file and
hash new, `TestDijkstraHardForkAtEpoch` 0), so sections 11.1 to 11.4 describe a chain that no longer
exists. Four short connections to `leios-node.play.dev.cardano.org:3001`, submitting nothing:

- a handshake version query: versions 14, 15 and 16 offered, magic 164, duplex, peer sharing on,
  Peras off (as in section 11.2);
- ChainSync from Origin, 30 headers: era index 7 from block 0, 12-element Leios headers, tip block
  64,646; and 300 headers from the peer snapshot's point (slot 174,225): none announces an endorser
  block or carries the certificate flag, and every body is 4 bytes (`[[], null, null]`);
- BlockFetch of blocks 0, 1 and 8,562: tag 8, empty; kept in `fixtures/leios/testnet/blocks-rc-2026w44.tsv`.

The build's LeiosFetch codec writes `MsgLeiosBlockTxs` as `[4, [* tx]]` (ouroboros-consensus
2416493b, `LeiosDemoOnlyTestFetch.hs:319-323`), the form of ouroboros-consensus#2416, so #744 removed
the older form `LeiosFetch.Message.LegacyBlockTxs` (X12). The rest of both Leios codecs now follows the
build too (#744), where it had followed ouroboros-consensus `7b239a16` or the Blueprint: every message of
LeiosNotify and LeiosFetch is read as rc-2026w49's `decodeRecordSum` reads it (ouroboros-consensus a65b396b
`Ouroboros/Consensus/MiniProtocol/LeiosNotify/Type.hs:250-255`, `MiniProtocol/LeiosFetch/Type.hs:282-285`): a
list, definite or indefinite, its key matched with the state, then its fields, then its length or break checked; a
point is `enforceSize 2` with a 32-byte hash (`decodeLeiosPoint`, `LeiosDemoTypes.hs:208-211`); an
endorser block is a definite map (`decodeMapLen`) of 32-byte hashes (`decodeLeiosEb`, `:1301-1310`);
`MsgLeiosVotes` is a list of 1 to 16 votes, definite or indefinite, each `enforceSize 3` of a 32-byte hash, a
`Word16` of any head width and a 48-byte signature that may be the identity (`decodeLeiosVote`,
`:1379-1390`); an announcement is a header in the hard-fork envelope of one of the eras. The header
inside that envelope is read by the decoder of its era too (#757), as the build's node-to-node header
decoder reads it: the codec is in the `protocol` module, which cannot reach the ledger's header decoders,
so the node supplies them (`LeiosNotify.AnnouncementReader`, `AnnouncedHeaders`), and a header its era's
decoder refuses fails the message with that refusal. The framing bounds are the build's too: each state's byte limit (`byteLimitsLeiosNotify`, 65,535 bytes in
Idle and Quit and 1,536 in Busy at rc-2026w49; `byteLimitsLeiosFetch`, 65,535, 600,010 and 550,000), applied by the
receiving driver, and no depth or item budget of the decoder's own.

### 12.4 What still stops this node following the testnet

The integration work belongs to [#73](https://github.com/KD5UJC-XYZ/scarab/issues/73);
the configuration and validation follow-ups are linked below.

1. The node starts this chain in Dijkstra and its header gate validates the chain's headers with
   Praos2 under the Leios build, from the genesis on (X1), but `follow` refuses the build and no
   Dijkstra block is applied.
2. `NodeConfig` reads the Dijkstra genesis file/hash and epoch/version triggers when experimental
   hard forks are enabled, and `StartFiles.read` checks the supplied file and
   reads it as the reference's `FromJSON DijkstraGenesis` does (#54). The Leios and
   `LedgerDB` settings are retained with the pinned reader's types and defaults and reported as
   recognised and unused; they do not activate Dijkstra or configure its services (#745).
   [Configuration behavior](running/configuration.md#configuration-and-topology-files) describes
   the conditional parsing and snapshot precedence. Topology parsing also reads and uses
   `useLedgerAfterSlot` (1,000 in the captured topology).
3. ~~The configuration fixtures, the header captures and the suites over them are of the network
   before the restart, and `LeiosHeaderChain` and `LeiosCheckMain` read a header of era index 6 as a
   Leios header.~~ Resolved by #743: the fixtures are the restarted network's, and a header is read by
   its era as the build reads it (`LeiosHeader.byEra`: index 7 the Leios header, an earlier index that
   era's Praos or TPraos header).
4. No Dijkstra ledger (X3): a transaction is decoded (section 12.5) but no rule applies to it; no stake
   distribution (X4), certificate verification (X5), endorser blocks (X7), mini-protocols 18 and 19
   (X8), `TxSubmissionLogicV2` (X10), ledger peers or the peer snapshot (X11).
5. The pure `consensus.Praos2` header rules consume a supplied ledger forecast and are compared
   with the build's native validator (section 12.6, #746). The follower still needs Dijkstra era
   activation and production of that forecast; the validator does not supply either.
6. The build's Praos header (Babbage, Conway) is also read by `decodeRecordNamed` at these revisions,
   where this node follows cardano-ledger f649f975 for those eras; no such block occurs on the testnet.

### 12.5 A block's transactions (#750)

Each transaction of a Dijkstra block is decoded as the build decodes it, by
`decodeDijkstraTopTxInBlock` at decoder version 12 (cardano-ledger 9df9f98c,
`eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Tx.hs:175-182`); `ledger/.../dijkstra/` holds the
readers, `DijkstraTx.inBlockFor` the entry, and `LeiosBlock.decode` refuses a block whose transaction
the build refuses. Decoding only: no rule of the Dijkstra ledger is applied (X3). What the readers
mirror, at that revision:

| Part | The build |
|---|---|
| Body | `decodeSparseKeyed` (`Decoding/Decoder.hs:1228-1287`): keys 0 to 27 as `TxBody.hs:347-479` lists them; inputs, outputs and fee required; fee, collateral (13, 16, 17), sub-transactions (23) and starting balance intervals (27) a top-level transaction's only; a present collection empty is refused (`failOnNull`, `failOnMempty`) except the guards (14); the donation positive |
| Sub-transactions | key 23: a non-empty set (tag 258 allowed) of `[body, witnesses, auxiliary data / null]` whose bodies are of the sub-transaction level, no transaction id (the hash of the body's original bytes) twice; they do not nest |
| Guards, required guards | key 14 `decodeGuards`: the first element decides whether all are credentials or key hashes; key 24 a non-empty map of credentials to Plutus `Data` or null |
| Deposits, balance intervals | keys 25 to 27: non-empty maps of account addresses; an interval an unsigned coin or `[lower / null, upper / null]`, not both null |
| Outputs, values | `decodeBabbageTxOut`: a map (not one of an eight-byte length head) or `[address, value (, datum hash)]`; a multi-asset map non-empty at version 12 (`Mary/Value.hs:325-350`); a reference script `AlonzoScript` with Plutus V1 to V4 |
| Certificates | `DijkstraTxCert` (`TxCert.hs:233-250`): tags 0, 1, 5 and 6 refused; a pool registration's voting key slot (`StakePool.hs:744-770`): a list or null after the VRF key hash, its key a G2 and its proof a G1 point of the subgroup, neither the identity |
| Governance | votes, and proposals whose parameter update is Dijkstra's `PParamsUpdate` of update keys 0 to 56 (`Dijkstra/PParams.hs`); a hard fork's major at most 13 |
| Witnesses | `AlonzoTxWits` at version 12: every set non-empty and without duplicates, by key and signature, by key, chain code and attributes (bootstrap), or by the hash of the original bytes (scripts, datums); Plutus V4 at key 8; redeemers a map only, of purposes 0 to 6 |
| Auxiliary data | a metadata map; `[metadata, native scripts]` read by `decodeRecordNamed`; or the tag 259 over keys 0 to 5 (Plutus V4 at 5) |
| Forms | every record definite or indefinite, never detached; byte strings and text chunked or not; bounded rationals the tag 30 over two `Word64` (`decodeIntegralRational`) |

The corpus `fixtures/reference/leios-testnet-blocks` holds the build's verdict on each transaction
of the captured blocks and on synthetic ones at each of these boundaries, and
`LeiosTestnetBlockReferenceSuite` requires the same verdict, transaction id, validity flag, script
and datum hashes, redeemer map (last value for a repeated key, in key order) and sub-transactions
of Scarab.

### 12.6 Praos2 header validation (#746)

`consensus.Praos2` consumes a typed header-only ledger view, epoch forecast and chain-dependent
state. Its `tick`, `validate`, `validateProtocol` and trusted-header `reupdate` correspond to the
public testnet build's functions below. This pure API does not activate Dijkstra, apply a block,
persist its state or connect the node to the testnet; the stored forms of that state, the V10
sidecar's `ChainDepState.Praos2` and the Leios layout's `PolyPraosState` codec, are the storage's
(#826).

| Order / transition | Reference at consensus `2416493b` | Implementation |
|---|---|---|
| Tick before validation | [`tickChainDepStatePolyPraos`](https://github.com/IntersectMBO/ouroboros-consensus/blob/2416493bfdbe93b761b3a4bb1ccf2b4a913e5e4b/ouroboros-consensus-protocol/src/ouroboros-consensus-protocol/Ouroboros/Consensus/Protocol/PolyPraos.hs#L551-L587) | Query the old epoch's geometry; at an epoch change rotate epoch/previous/last-epoch nonces and clear the announcement |
| Block number, minimum slot, previous hash, checkpoint | [`validateHeaderEnvelope`](https://github.com/IntersectMBO/ouroboros-consensus/blob/2416493bfdbe93b761b3a4bb1ccf2b4a913e5e4b/ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/HeaderValidation.hs#L374-L438) | First failure in that order; original header hash for checkpoints |
| Supported ledger major, header size, body size | [`additionalEnvelopeChecks`](https://github.com/IntersectMBO/ouroboros-consensus/blob/2416493bfdbe93b761b3a4bb1ccf2b4a913e5e4b/ouroboros-consensus-cardano/src/shelley/Ouroboros/Consensus/Shelley/Protocol/EnvelopeChecks.hs) | Ledger major, not the producer's advertised version; exact original header size |
| EB size, certificate predecessor, certificate age | [`leiosHeaderChecks`](https://github.com/IntersectMBO/ouroboros-consensus/blob/2416493bfdbe93b761b3a4bb1ccf2b4a913e5e4b/ouroboros-consensus-protocol/src/ouroboros-consensus-protocol/Ouroboros/Consensus/Protocol/PolyPraos.hs#L715-L769) | Immediate predecessor's announcement, a non-origin last slot and the current header slot's forecast length |
| Operational certificate, counter, VRF | [`updateChainDepStatePolyPraos`](https://github.com/IntersectMBO/ouroboros-consensus/blob/2416493bfdbe93b761b3a4bb1ccf2b4a913e5e4b/ouroboros-consensus-protocol/src/ouroboros-consensus-protocol/Ouroboros/Consensus/Protocol/PolyPraos.hs#L600-L668) | KES window, cold signature, original-body KES signature, counter lower/upper bounds, registered VRF key, proof and leader threshold |
| State update | Same source, `reupdateChainDepStatePolyPraos` | Last slot, counter, evolving/candidate/lab nonces and replacement of the previous announcement, including replacement with none |

The pool view preserves `IndividualPoolStake.individualPoolStake` as an exact Rational and its
typed pool ID and VRF hash. It does not recompute the fraction from `individualTotalPoolStake`:
that amount can include proposal deposits excluded from the stored fraction
([ledger `9df9f98c`, `PoolDistr.hs`](https://github.com/IntersectMBO/cardano-ledger/blob/9df9f98cce86c5f2195142b2c02dd9b39dd9dc7c/libs/cardano-ledger-core/src/Cardano/Ledger/State/PoolDistr.hs#L54-L67)).
The fraction's numerator and denominator remain unbounded integers. Two native cases exposed
the incorrect coin-normalizing adapter before this correction, one with a differing stored share
and another whose denominator exceeds `Word64`.

Certification uses `ceil((3*A + V + D)/slotMillis)`, with unbounded intermediate milliseconds,
slot length truncated to whole milliseconds and unsigned slot addition. KES end-period addition,
counter increment, epoch increment and nonce-window slot addition retain the reference's unsigned
machine-word behavior. A forecast or crypto provider failure is a typed defect, separate from
refusing a header. The native `succ` exception at the maximum block/slot number is also represented
as a defect. The header ledger view omits committee/quorum/transaction-size fields, which none of
these header predicates read; the native harness supplies them explicitly.

Executed comparison, 2026-11-04: all 1,100 `rc-2026w44` recorded headers and every resulting
protocol-state field agree with the compiled native validator. The capture has no announcements
or certificates. A further 61 synthetic cases cover 19 accepted transitions, 36 refusals and six
timing results, including valid native-signed announcements/certificates, rejection precedence,
counter increments and unsigned overflow. `Praos2ReferenceSuite` retains all cases and compares
all accepted state fields and the exact refusal constructor/domain arguments. Native diagnostic
text is retained but its rendering is outside this measured comparison; complete remaining native
presentation parity is required under [#796](https://github.com/KD5UJC-XYZ/scarab/issues/796) and
[the diagnostic-parity decision](adr/0001-haskell-node-as-reference.md#amendment-2026-11-04-exact-diagnostic-and-refusal-parity).
Supplied genesis stake covers only
the capture's first two epochs; these results do not establish Dijkstra ledger-forecast, block-body,
committee/certificate-aggregation or live-node conformance. The [maintained results](../fixtures/reference/leios-praos2/README.md)
and [reproduction harness](../scripts/oracle/leios-praos2/README.md) record that scope and the source pins.

The crossing from Conway is in `consensus.DijkstraCrossing` (#823): the Praos state carried into
Praos2 with no announcement (`TranslateProto (Praos c) (Praos2 c)`, `Protocol/Praos2.hs:189-200`) and
the Dijkstra ledger view forecast from a Conway ledger state
(`crossEraForecastConwayToDijkstraWrapper`, `Cardano/CanHardFork.hs:767-808`). `DijkstraCrossingSuite`
validates the eight Dijkstra headers of [the devnet chain](../fixtures/dijkstra-devnet/README.md) with
them from its Conway blocks; neither is wired into the node, which does not enter Dijkstra.

## 13. Offline replay against the reference's ledger states (G1, #54)

`LeiosReplayMain` (`tools`, `xyz.kd5ujc.scarab.node.tools`) replays one window of the public testnet
offline and compares the state it reaches with the reference's. It adds no rule: every step is the shipped
path under `--reference-build leios`.

1. **Stage the chain.** The reference node's ImmutableDB, up to the end state's slot, and its LeiosDB
   (`leios.vol.db`, `leios.imm.db`) go into a fresh database, as `import-haskell-db` stores them
   ([snapshots](running/snapshots.md)). The LeiosDB must have the W49 schema: one in rc-2026w47's
   schema is refused, so a database recorded under that build cannot be staged.
2. **Import the start state**, as `import-ledger-snapshot` imports it.
3. **Apply the blocks** after the start state, as the node's start applies its stored blocks
   (`ChainStorage.open`). The rules are the node's own, built as `follow` builds them (`MirrorRules`), with
   the endorser-block store open beside them as `follow` opens it. The replay must start from the imported
   state: a snapshot skipped or refused, or a start from genesis, is an error.
4. **Export and compare.** The state at the end slot is exported as `export-ledger-snapshot` exports it.
   Its `state`, `tables` and `meta` are compared byte for byte with the end state's. The report gives the
   first differing byte of each file that differs. For `state` it also gives where the decoded states first
   differ (`Diff`), or that they decode to the same state, or which side does not decode.

A reference ledger directory is the `ledger/<slot>` that the reference node, or its `db-analyser
--store-ledger`, writes: `state`, `tables` and `meta`, named after its tip's slot. `--end-slot` gives the
end's slot where the directory is not named after it. `--plutus-workers N` sets the scripts' workers as `follow`'s flag
sets them ([running](running.md)), the node's default where it is not given; the `started` line prints
the count, so `--plutus-workers 1` against a larger count compares the serial rules with the bounded
workers on the same window. The end directory's files are recorded before anything is written; one that is not there, or
holds none of the three, is refused (`error`), and so is an exported file that is the end's own. The program prints JSON lines (`leiosReplay`). Its
last line and exit code are the outcome:

| Outcome | Exit | Meaning |
|---|---|---|
| `matched` | 0 | every file of the end directory is the exported one, byte for byte, and it holds all three |
| `matched`, `notCompared` not empty | 6 | the files it holds match, but some are missing: not a pass (CNF-2) |
| `differs` | 4 | the first difference, located |
| `halted` | 3 | the rules do not apply the block at this slot yet (`BlockFailure.NotYet`, with its part); not a pass |
| `withheld` | 3 | the node has no verdict on the block of this slot for a part it does not hold yet, and withholds it as the follower does (`LeiosReplayMain.noVerdictNotYet`, with its `BlockNoVerdict`); not a pass |
| `refused` | 5 | the rules refuse a block that the reference applied, with the typed failure |
| `error` | 1 | no verdict: the inputs, the staging, the start state or the export failed (typed) |

A halted or refused window exports nothing.

### Running a window

Each window runs in a fresh database of its own. The reference database and the states are mounted
read-only and are never written. In the checkout, with `$scarab_cache` and `$scarab_git_metadata` set as
[CONTRIBUTING.md](../CONTRIBUTING.md#build-docker-only) sets them, build `tools` and write its classpath in
the JDK image, then run the program in a container capped like any other run, with no network:

```sh
docker run --rm -v "$PWD":/work -v "$scarab_cache":/work/.cache \
  -v "$scarab_git_metadata:$scarab_git_metadata:ro" -w /work --user "$(id -u):$(id -g)" \
  -e HOME=/work/.cache/home scarab-jdk:local bash -c \
  'bash scripts/sbtw tools/compile "export tools/Runtime/fullClasspath" | grep -v "^\[" | tail -1 > .cache/tools-classpath.txt'
docker run --rm --network none --cpus 8 --memory 24g --user "$(id -u):$(id -g)" -e HOME=/tmp \
  -v "$PWD":/work:ro -v "$scarab_cache":/work/.cache:ro \
  -v <reference node directory>:/ref:ro -v <reference ledger states>:/states:ro -v <scratch>:/scratch \
  -w /work scarab-jdk:local java -XX:+UnlockDiagnosticVMOptions -XX:-ReduceAllocationMerges -Xmx16g --enable-native-access=ALL-UNNAMED \
  --sun-misc-unsafe-memory-access=allow -cp "$(cat "$scarab_cache/tools-classpath.txt")" \
  xyz.kd5ujc.scarab.node.tools.LeiosReplayMain --config /ref/config.json --haskell-db /ref/db \
  --start /states/<start slot> --end /states/<end slot> --db /scratch/<window>/db --out /scratch/<window>/out
```

The classpath names the checkout's compiled classes, so do not build in the checkout while a window runs.

`<reference node directory>` holds the testnet configuration (`config.json` and its genesis files) and the
node's `db/` (`immutable/`, `protocolMagicId`, `leios.vol.db` and `leios.imm.db`). The LeiosDB is imported
in full for every window, so each window's database holds a copy of it, and staging takes most of a
window's time ([the evidence log](compatibility/evidence-log-6.md) has G1's). A database without the two
LeiosDB files has no closures, so its certifying blocks cannot be applied.

The windows, each run hop by hop from the reference's own start state:

| Window | Epochs | Hops (start slot → end slot) | What it exercises |
|---|---|---|---|
| G1 | 89 → 100 | 1,943,999 → 2,168,639 | the gate: 10,245 ranking blocks, 4,259 closures (6.07 million transactions), a re-registration with a voting key, sub-transactions, a direct deposit |
| P | 46 → 49 | 1,015,165 → 1,036,794 → 1,058,391 → 1,079,994 | Plutus |
| G | 69 → 74 | 1,511,985 → 1,533,582 → 1,555,188 → 1,576,750 → 1,598,375 → 1,619,990 | a parameter change of the endorser-block limits, proposed, ratified and enacted |

G1's end state is `fixtures/leios/state/testnet-2168639` (`--end /work/fixtures/leios/state/testnet-2168639
--end-slot 2168639`). It holds `state` only, so a G1 run against it is at best `matched` with `tables` and
`meta` not compared (exit 6). A pass needs a directory that also holds the reference's `tables` and `meta`
of slot 2,168,639. The states are private local data and are not published; the provenance of windows P and
G (the testnet build's `db-analyser`, replaying the recorded database) is recorded with them.

The tests that read these states take their directory from the environment variable
`SCARAB_LEIOS_REFERENCE_STATES` (`LeiosReferenceStates`, in the storage tests), laid out as the windows' own:
`g1/<slot>`, `window-p/<slot>` and `window-g/<slot>`, each named after its state's tip slot and holding the
reference's `state`, `tables` and `meta`. G1's start is `g1/1943999`. Unset, each such test is skipped by
name and names the variable, an environmental skip that
[#54](https://github.com/KD5UJC-XYZ/scarab/issues/54#issuecomment-7070543699) tracks; set to a directory
that does not hold a state a test reads, that test fails.

### What the Dijkstra rules apply in a window

The node's rules apply Dijkstra blocks under the Leios build (#85 D8), and a window whose start and end
are the same state is the import–export round trip of that state. With them, G1 and the three hops of
window P each end with `matched` (exit 0): the node's state, tables and meta at the end slot are the
reference's, byte for byte. The earlier runs on the recorded database, from before the rules applied a
Dijkstra block, are in the [evidence log](compatibility/evidence-log-6.md). Since a Dijkstra state's governance
state is held as the era's record (#826), window G's proposal of the endorser-block limits, parameters Dijkstra
adds, is read, applied, ratified and enacted: its hops through that proposal, 1,533,582 to 1,555,188, 1,576,750
and 1,598,375, each end with `matched` (exit 0), with 1,016, 1,004 and 1,080 blocks applied, and so do the
window's first and last hops (local runs of 2026-11-22 on the private recorded database, not published). Before it, the first withheld the block that
proposed the change and the other two ended with a typed `error` before any block.

A window passes where the node's block application applies what the reference applies, all through
`MirrorRules`, which the program builds as `follow` does:

- a Dijkstra block through Dijkstra's BBODY, the refusal `BlockFailure.NotYet(DijkstraNotYet.Rules)` lifted;
- before a certifying block, the closure of the endorser block its predecessor announced, applied to the
  unticked parent's state (`applyLeiosClosure`), read from the endorser-block store that the program opens
  as `follow` does (`LeiosStorage.follows`) and gives both the chain database and the rules, with the
  tip's Leios committee as `follow` keeps it;
- the parts of Dijkstra's LEDGER the window's transactions reach (for G1: sub-transactions, a direct
  deposit, a pool re-registration with a voting key, account certificates), and EPOCH and SNAP at each
  boundary, with the Leios committee;
- a state that the build's layout writes back as the reference does, which the round trips above show for
  every state the replay starts from.
