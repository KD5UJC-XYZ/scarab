# Account migration on quantum-dingo: an emulated classical account's credentials moved to native post-quantum keys

**Status: draft.** The lab run is complete. The public sequence ran on quantum-dingo on 2026-12-28, in epoch 10, as four transactions, and all four are on chain. This is an unaudited prototype, run with test funds.

An account is more than a payment key. It also has:
- a stake credential that is registered, delegated to a pool and delegated to a DRep;
- the balance and deposits behind that stake credential;
- a DRep.

A committee member or a pool operator holds further credentials. quantum-dingo (magic 165, Dijkstra era, protocol 12) takes only post-quantum key witnesses, from genesis.

This report asks, role by role, whether a post-quantum key hash can be the credential, with a native post-quantum witness authorising it. It then moves an account's payment, stake and DRep credentials to post-quantum keys, credential by credential. On the local network it also replaces a committee member's classical cold credential, and a pool's owner and reward account. It does not move every kind of authority an account can hold: [What cannot be migrated](#what-cannot-be-migrated-and-why) lists what is left behind.

quantum-dingo refuses every Ed25519 witness, so the "classical account" here is built from Plutus V3 scripts that check an Ed25519 signature. There is one script per key: payment, stake, DRep and committee cold. This widens the [2026-12-23 guard migration](../2026-12-23-pq-guard-migration/README.md) from spending to certificates, withdrawals and votes. On mainnet these credentials would be Ed25519 key hashes, with no script, no redeemer and no collateral.

The table below gives figures measured on the local network described under [Local network](#local-network). The public migration of one account is under [The public sequence](#the-public-sequence).

| Account | Transaction | What it does | Size | Fee (ada) | Signatures |
|---|---|---|---|---|---|
| C1 | setup | classical account: register the stake credential, delegate it to a pool, register a DRep, delegate votes to it | 6,693 B | 0.525910 | ML-DSA-44 (sponsor); 5 Ed25519 redeemers, 3 distinct signatures |
| C1 | m1 | funds to a post-quantum base address; register an ML-DSA-44 stake key, delegate it, register an SLH-DSA DRep, delegate votes to it | 16,640 B | 0.904194 | ML-DSA-44 ×2, SLH-DSA; 1 Ed25519 redeemer |
| C1 | m2 | withdraw the classical balance (100,000 ada, a returned proposal deposit), deregister the classical stake credential, retire the classical DRep | 9,504 B | 0.617582 | ML-DSA-44 ×2 (sponsor, PQ payment key); 3 Ed25519 redeemers, 2 distinct signatures |
| C2 | one transaction | everything above at once: spend, withdraw (0 ada), deregister, retire, register an FN-DSA stake key and an ML-DSA-65 DRep, delegate both | 13,584 B | 0.818197 | ML-DSA-44 (sponsor), FN-DSA, ML-DSA-65; 4 Ed25519 redeemers, 3 distinct signatures |
| Committee | update | Update Committee action: remove the classical cold credential, add an SLH-DSA cold key | 4,038 B | 0.335053 | ML-DSA-44 |
| Committee | new hot key | the new SLH-DSA cold key authorises an ML-DSA-44 hot key | 11,817 B | 0.677329 | SLH-DSA, ML-DSA-44 |
| Pool | update | re-register the pool with its FN-DSA cold key and pool ID: owner FN-DSA to ML-DSA-65; reward account classical script to ML-DSA-65 key | 7,112 B | 0.470309 | FN-DSA (cold), ML-DSA-65 (new owner) |

- **Sponsor.** The sponsor is a post-quantum key whose output is the collateral for the classical scripts. Collateral is taken only if a script fails, and none failed. The sponsor's witness signs the whole transaction body.
- **Redeemers.** Each classical script took 51-54k memory and 132-171M steps, as the transaction builder measured it by evaluating the script with gouroboros. The same script signing the same message gives the same Ed25519 signature, so a transaction can carry fewer distinct signatures than redeemers.
- **Witness bytes.** In the tables and the TSV files, a witness counts its key object and its signature object, without CBOR framing: 3,740 B for ML-DSA-44 (1,316 + 2,424). An Ed25519 redeemer counts 64 B each time it appears.
- **Size.** Every transaction fits quantum-dingo's 65,536-byte limit. Five exceed mainnet's 16,384 bytes:
  - C1-m1 (16,640 B) and the public sequence's m1, rehearsed (16,636 B) and sent (16,633 B), each by about 250 B, because the SLH-DSA DRep's signature object is 7,860 B (a 7,856-byte signature and a 4-byte header);
  - two committee-update votes that batch five voters each: five DReps (26,291 B), and two DReps with three pools (18,420 B).

## Can a post-quantum key be the credential?

"PQ" below means a key hash formed from a post-quantum key object, with a native post-quantum vkey witness.

Each cell has a citation at the pin in its column header and is marked **read** (from the source) or **run** (on the local network below). The pins are:
- G = gouroboros 30c41160, the version Dingo 14accd2 pins (`go.mod:24`);
- D = Dingo 14accd2;
- S = Scarab e519af4bb, with paths under `ledger/src/main/scala/xyz/kd5ujc/scarab/ledger/` unless they start with `crypto/`;
- the CIP texts: CIP-0206 at 09adeffd, pull request #1346 at d80dde2f, pull request #1371 at 1c927c36.

| Role and action | CIP text | Dingo (G, D) | Scarab (S) | Lab |
|---|---|---|---|---|
| 1. Stake credential: register (cert 7), delegate to a pool (2), delegate votes (9), deregister with refund (8), withdraw | #1346: yes, from its PQ Readiness hard fork. "There is no authorization that lets an existing payment or stake key hash be signed for by a PQ key" (line 266). #1371 §2.4.4: migrate by moving funds and registering a new credential; the old one is still needed to withdraw (lines 1261-1276). **read** | Certificates 2, 7, 8 and 9 need the credential's witness (G `ledger/common/rules.go:909-936`). Key hashes join the needed set at 1084-1094, withdrawals at 1075-1083. Deregistration with a balance is refused after same-transaction withdrawals are applied (G `ledger/conway/rules.go:3671-3703, 3758-3763`). **read** | Needed key hashes: `era/rules/DijkstraUtxow.scala:171-188`. Withdrawals are applied before certificates (`era/rules/DijkstraCerts.scala:820-824`). A balance blocks deregistration (`era/rules/Certs.scala:375-385`). **read** | Yes. Registration, both delegations and deregistration with refund were run under ML-DSA-44/65/87, SLH-DSA and FN-DSA. Non-zero withdrawals were run under ML-DSA-44 (a returned proposal deposit) and ML-DSA-65 (a retired pool's deposit). **run** |
| 2. DRep: register (16), update (18), vote, retire (17) | #1346: yes. An existing DRep migrates by an update certificate with a new credential field (lines 224-233). quantum-dingo has no such field, so a PQ DRep is a new DRep. **read** | Certificates 16-18 need the DRep's witness (G `ledger/common/rules.go:967-981`). A key-hash voter needs a vkey witness (1123-1131). Retirement clears the vote delegations to the DRep (D `database/plugin/metadata/sqlstore/drep_delegators.go:113-152`, from protocol 10) and removes its votes (D `ledger/governance/processing.go:67-105`). **read** | DRep certificates: `era/rules/Certs.scala:552-614`. Retirement clears delegations (`:587-597`) and removes the DRep's votes on open proposals (`era/rules/Gov.scala:551-559`). **read** | Yes, under all five algorithms: register, update, vote and retire. **run** |
| 3. Propose a governance action (deposit, return account) | #1346: once Ed25519 is retired for a role, a proposal that needs an Ed25519 witness is invalid, and pending actions are removed with their deposits returned as if they had expired (lines 307, 311). #1371 does not address proposals. **read** | No vkey witness of the return account is collected (G `ledger/common/rules.go:1061-1145`). A parameter change or treasury withdrawal carries an optional policy hash, which must equal the constitution's optional guardrails hash; both may be absent (G `ledger/conway/rules.go:1044-1104`). A named script is a proposing script (G `ledger/common/rules.go:1777-1783`): a Plutus script needs a proposing redeemer, and a native script must have none (G `ledger/common/rules.go:1880-1896`). After the bootstrap phase, the return account must be registered (G `ledger/conway/rules.go:1413-1450`). **read** | The guardrails script a parameter change or treasury withdrawal names is a proposing script (`era/conway/ConwayUTxO.scala:148-158`). After the bootstrap phase, the return account must be registered (`era/rules/Gov.scala:418-424`). **read** | Yes, with PQ and classical return accounts, for Info and Update Committee actions, which need no guardrails script. One deposit was returned to a PQ account (an enacted action) and one to C1's classical account (an expired action). A deposit whose classical return account was not registered when the action expired went to the treasury. **run** |
| 4. Pool: cold key on registration (3) and retirement (4), owners, reward account | #1346: a pool replaces its cold credential with CIP-0175's certificates, as revised in pull request #1373 (line 258). Snapshots taken earlier name the old pool ID (line 216). #1371: operators must update owner and reward credentials (lines 1275-1276). **read** | The operator and the retiring pool are needed key hashes (G `ledger/common/rules.go:1096-1110`). Owners are needed only for a new pool or a re-registration whose parameters, apart from the BLS voting key, differ from the pending or current ones (G `ledger/common/rules.go:1101-1106`, `ledger/common/pool_owner_witness.go:41-83`). Owners are key hashes; the reward account keeps its credential type (G `ledger/common/certs.go:1353-1398`). A block's pool ID is Blake2b-224 of the issuer key as on the wire, or the pool that a header in the operational-certificate reuse form names (D `internal/issuer/issuer.go:54-77`). **read** | Owners must witness a new pool or changed parameters. A change of the voting key alone, an unchanged re-registration and an un-retirement need no owner (`era/dijkstra/DijkstraUTxO.scala:61-80`). **read** | Yes. An FN-DSA cold key registered, updated and retired a pool. The update kept the cold key and pool ID. It moved the owner from FN-DSA to ML-DSA-65, witnessed by the new owner, and the reward account from a classical script to an ML-DSA-65 key, which received the 500-ada deposit at retirement. FN-DSA pool cold keys voted. **run** |
| 5. Committee: hot key authorisation (14), cold credential | #1346: hot keys by certificate 14 (line 235). A key-hash cold credential moves by an Update Committee action (line 237). **read** | Certificates 14 and 15 need the cold credential's witness (G `ledger/common/rules.go:957-966`). Authorisation needs a current member, or a credential that an open Update Committee action would add, that has not resigned (G `ledger/conway/rules.go:3962-3985`, `ledger/dijkstra/rules.go:696-735`). A hot voter must be authorised by a member that has not resigned (G `ledger/conway/rules.go:4306-4354`); from protocol 11, that member must also be elected (G `ledger/conway/rules.go:4700-4718`). **read** | Authorisation accepts a current or a proposed member, and refuses a cold credential that resigned before (`era/rules/Certs.scala:526-548, 616-627`). From protocol 11, a vote needs a hot credential that an elected member authorised (`era/rules/Gov.scala:56-57, 262-279, 495-506`). **read** | Yes. PQ cold and hot keys work. A classical cold credential was replaced by an SLH-DSA key through an Update Committee action. After that, the removed credential could not authorise a hot key. The hot key it had authorised, which no other member shared, could not vote. **run** |
| 6. Native script naming a PQ key hash; required signers seen from Plutus V3 | #1346: a PQ key hash is a 28-byte key hash, so `sig` and required signers accept it (line 262). **read** | The set of witness key hashes is built from each vkey witness's Blake2b-224 (G `ledger/common/script/native.go:41-66`), and `sig` holds when its hash is in that set (G `ledger/common/script.go:1830-1841`). Required signers (body key 14) need witnesses (G `ledger/common/rules.go:1072-1074`) and are V3's `extra_signatories` (G `ledger/common/script/context.go:657`). **read** | `era/dijkstra/DijkstraNativeScript.scala:170`; `extra_signatories`: `era/dijkstra/DijkstraTxInfo.scala:543-544`. **read** | Yes. A 3-of-5 script over ML-DSA-44/65/87, SLH-DSA and FN-DSA was spent twice with different signer sets, and refused twice with two signers (the signers are in the TSV rows). A V3 script found an ML-DSA-44 key hash in `extra_signatories`. **run** |
| 7. Key hash; two algorithms in one namespace | CIP-0206 defines the object `0x01 ‖ algId ‖ kind ‖ body` (lines 46-68). #1346 hashes `pq_domain_tag ‖ alg_id ‖ vkey` (lines 167-170). quantum-dingo has no domain tag. **read** | The hash is Blake2b-224 of the whole object, header included (G `ledger/common/witness.go:84-98`). Key and signature must name the same algorithm (G `pqcrypto/sign.go:92-109`). Any of the five schemes is accepted in any transaction vkey role (G `ledger/common/pq.go:66-70`). **read** | Blake2b-224 of the vkey bytes (`era/WitVKey.scala:13`). Same algorithm (`crypto/src/main/scala/xyz/kd5ujc/scarab/crypto/pq/jvm/Signatures.scala:28-34`). **read** | Three malformed keys were refused by all five nodes: an ML-DSA-44 object relabelled with algorithm id 0, an ML-DSA-65 object relabelled ML-DSA-87, and an ML-DSA-44 key without its object header. Dingo logged a decode error. Scarab refused the local submission and logged no event. **run** Not run: two well-formed keys of different schemes for one credential, and a well-formed key with a signature of another scheme. |

**On item 7.** The hashed bytes begin with the version byte and the algorithm id, so keys of two algorithms are different byte strings. Two credentials collide only through a Blake2b-224 collision, the same bound as for today's Ed25519 key hashes. A raw 32-byte Ed25519 key cannot equal an object, because the shortest object (SLH-DSA) is 36 bytes.

An address records the address form and whether each credential is a key or a script. The 28-byte key hash records no algorithm. A key credential is satisfied by a valid witness, under an accepted scheme, whose whole key object hashes to it. A wallet or explorer therefore cannot tell from an address whether its key is post-quantum. #1346's tagged addresses exist for that reason (lines 268-281).

**FN-DSA.** FN-DSA-512 (algId 0xF001) is a quantum-dingo addition. It is not in CIP-0206's table.

## The migration sequence

The sequence run here starts from a classical account: a base address (Ed25519 payment, Ed25519 stake), the stake credential registered and delegated to a pool and to a DRep, and a DRep. C1's classical reward account read zero at each read up to epoch 7; its 100,000-ada balance arrived between the phases.

1. **Phase 1, one transaction (C1-m1).** Every output at the classical address went to a base address whose payment and stake parts are new PQ keys. The PQ stake key was registered and delegated to the same pool, and a PQ DRep was registered, with the PQ stake key's votes delegated to it.
2. **Votes, in separate transactions (lab only).** The new DRep voted on C1's Info action (`propose-c1#0`) alone (`c1-vote-qd`), and next to the old DRep (`mixed-drep-votes`). That action expired at the epoch-8 boundary, before phase 2 retired the old DRep.
3. **Phase 2, one transaction (C1-m2).** The classical reward account's whole balance was withdrawn, the classical stake credential deregistered (its deposit refund going to the transaction), and the classical DRep retired.

What each case exercised (run):
- **The public account.** It was created and closed in epoch 10, with setup at slot 900,422 and m2 at slot 901,183. No epoch boundary passed in between, so no stake snapshot held its classical stake credential (derived from the slots). Its withdrawal at m2 was 0 ada.
- **C1.** Phase 1 and phase 2 were in different epochs. C1's classical account was the return account of an Info action proposed in epoch 0. At the epoch-8 boundary that 100,000-ada deposit was credited to it (read at slot 4853 on all five nodes), and phase 2 withdrew it in the same epoch, at slot 4879. Dijkstra takes its snapshot after returning deposits, so the snapshot at that boundary counted the deposit as the classical credential's stake. Any reward for it would fall due at the boundary into epoch 11, after phase 2 (read: S `era/rules/Epoch.scala:160-182`). The lab ended in epoch 8, and member rewards were zero at every read.
- **C2.** One transaction did everything: withdraw all (0 ada), deregister, retire, then register and delegate the new credentials. The ledger applies withdrawals before certificates (S `era/rules/DijkstraCerts.scala:820-824`, G `ledger/conway/rules.go:3671-3703`), so the drained account can be deregistered in the same transaction. The transaction was valid, but a payment was lost. C2's classical account was the return account of an open Info action proposed in epoch 0, and at the epoch-8 boundary its 100,000-ada deposit went to the treasury.
- **The two Info actions** have no parent action. Both were removed at the epoch-8 boundary, which is their own expiry with a lifetime of 6 (below).

**Payments that can still reach an old reward account after its funds move.** This list is read from the pinned sources, was not exercised except where marked, and is not claimed to be exhaustive.
- **Member rewards.** If a reward is earned for stake in a snapshot (the credential delegated to a pool that pays its members a positive reward), it is paid at the third epoch boundary after the snapshot. The reward account's balance counts as stake, and so does any output that still carries the stake credential, so a later credit or a later output extends this (S `rules/StakeDistribution.scala:31-39`, `rules/DijkstraSnap.scala:11-24`, `rules/Rewards.scala:178-187`; D `ledger/epochengine/reward_calculation.go:3902-3917`).
- **Operator rewards.** A pool's leader reward goes to the reward account in the pool's parameters as the snapshot the reward is computed from recorded them. So a former reward account can still be paid after it has left the pool's current and pending parameters (S `rules/Rewards.scala:185-187, 250-258`).
- **Pool deposit.** A retiring pool's deposit goes to the reward account of its active parameters at the reap. Dijkstra reaps before pending parameters take effect (S `rules/DijkstraPoolReap.scala:8-16, 54-65`, `rules/PoolReap.scala:150-195`; D `ledger/epochengine/poolreap.go:104-136`). Run: the lab's pool, updated in epoch 3 and retired at the boundary into epoch 7, paid its deposit to the ML-DSA-65 account its update had set.
- **Direct deposits.** A Dijkstra transaction can credit a reward account directly (body key 25). Registration is checked after the transaction's certificates; if the account is not registered, the transaction fails and nothing goes to the treasury (S `era/rules/DijkstraCerts.scala:846-854`; G `ledger/dijkstra/rules.go:3187-3209`; D `ledger/dijkstra_direct_deposit.go:74-102`).
- **Proposal deposits.** A deposit returns when its action is removed (S `era/rules/Epoch.scala:63-100, 245-289`). That happens in one of three ways:
  - when the action is enacted (D `ledger/governance/enact.go:199-210`);
  - at its own expiry: for an action proposed in epoch p, at the boundary into p + govActionLifetime + 2 (S `era/rules/Gov.scala:186-200, 472-477`, `era/rules/Epoch.scala:325-333`, `era/rules/Ratify.scala:322-324`; D `ledger/governance/epoch.go:403-438`);
  - with its branch: an expiring action takes its descendants with it, and an enacted action takes its competing siblings and their descendants, while enacting a parent keeps its children (S `era/Proposals.scala:455-461`; D `ledger/governance/epoch.go:475-481`).

  Run: an enacted action's deposit went to a PQ account, an expired action's to C1's classical account, and C2's to the treasury.
- **Treasury withdrawals.** An enacted treasury withdrawal pays the account it names, whatever the action's return account (S `era/rules/Epoch.scala:119-143`).
- **Unregistered accounts.** A reward, pool deposit or proposal deposit for an account that is not registered when the payment is applied goes to the treasury; a treasury withdrawal for such an account stays in the treasury (S `rules/NewEpoch.scala:121-139`, `era/rules/Epoch.scala:63-100, 119-143`, `rules/PoolReap.scala:173-192`; D `ledger/epochengine/reward_calculation.go:650-700, 3158-3162`, `ledger/epochengine/poolreap.go:104-136`).

This report gives no procedure that is sufficient to retire the old credential without loss. That needs the account's full inventory of roles, and it was not exercised here.

**Order inside a transaction.** With any Plutus V1-V3 script needed, as the classical scripts are here, Dijkstra applies the "legacy mode": every withdrawal must equal the balance (S `era/rules/DijkstraCerts.scala:623-627`). A partial withdrawal from a PQ key account was accepted alone and refused next to a classical script.

## What cannot be migrated, and why

Each item is marked **run** where the lab or the public sequence showed it, and **read** where it rests on the cited rules.

- **The classical reward balance.** Only the classical stake credential can withdraw it, because a withdrawal needs the credential's own witness (row 1, **read**). A withdrawal from a PQ account signed by another key was refused (**run**). Until phase 2, whoever can sign for the old key can take that balance. An epoch payment to it goes to the treasury if the account is not registered when the payment is applied, and a direct deposit to an unregistered account fails (above, **read**).
- **Proposal deposits.** A proposal names its return account, which cannot be changed.
  - If that account is not registered when the action is removed, the deposit goes to the treasury (**read**). In the lab, C2 deregistered its classical account in epoch 5 while its 100,000-ada proposal was open. At the epoch-8 boundary the treasury rose by 100,056.034948 ada. At the two boundaries before, it had risen by 60.101518 and 60.129910 ada (**run**, `measurements/lab-state-reads.tsv`; the epoch-6 value was read on the Scarab pool only).
  - If it is registered, only the old key can withdraw the deposit, as C1's phase 2 did with its 100,000 ada (**run**).
- **Votes and delegators of a DRep.** A new DRep is a new identity. Retiring the old one removes its votes on open actions and its delegators' delegations, which leaves other delegators without a DRep until they delegate again (row 2, **read**). In the lab the retired DRep had no vote on an open action and no other delegator.
- **A pool's identity.** The pool ID is the hash of the cold key. quantum-dingo has no certificate that replaces a cold key, so a pool with a classical cold key cannot keep its ID: a PQ cold key is a new pool, to which delegators would have to move (**read**). The lab's pool kept its FN-DSA cold key and ID, and moved only its owner and reward account (**run**). KES and VRF keys are out of scope.
- **A committee cold credential.** A member cannot change its own key-hash cold credential. That takes an Update Committee action, with a 100,000-ada deposit and ratification by DReps and pools (**run**). Removing one member does not stop a hot credential that another elected member also authorised (row 5, **read**).
- **Old addresses keep receiving.** An output to an Ed25519 key-hash address was accepted (**run**). Nothing can spend it on quantum-dingo, and on mainnet only the old key could (**read**).
- **Scripts and datums that name old key hashes.** A native script, a Plutus validator or a datum that names an Ed25519 key hash moves away from it only through its own alternatives or update logic. A changed script has a different hash and so a different address (G `ledger/common/script.go:544-546, 1436`). A reference script stays on its output until that output is spent, and a transaction that names that output still uses it. **read**
- **Minting policies and assets.** A token's identity includes the hash of its policy. Moving tokens to a PQ address protects their spending, not the minting and burning that a key-bound policy controls. A PQ policy mints different tokens (#1371 lines 1424-1426, 1451-1460). **read**
- **Pointer and Byron addresses.** A pointer address names a stake registration by its position on chain, not by a key, and from Conway its stake is not counted (S `rules/EraLedger.scala:309-340`). A Byron address is spent with a bootstrap witness, which quantum-dingo refuses (G `ledger/common/pq.go:66-90`). **read**
- **Collateral.** A collateral input is an ordinary output, and a collateral return goes to an ordinary address. One left under the old payment key stays under it (**read**). The lab's classical transactions used one PQ collateral input, the sponsor's (**run**).

## Local network

The local network had five nodes on magic 42:
- three Dingo 14accd2 nodes: a relay and two forging pools;
- two Scarab e519af4bb nodes: a forging pool and a follower.

It used quantum-dingo's protocol parameters unchanged, among them:
- deposits of 2 ada (stake), 500 ada (DRep), 500 ada (pool) and 100,000 ada (governance action);
- govActionLifetime 6, minPoolCost 340 ada and maxTxSize 65,536.

Its genesis differed from quantum-dingo's in these ways:
- maxTxExUnits memory was 16.5M, quantum-dingo's value since its epoch-10 enactment;
- the epoch was 600 slots, with k = 5, an active-slot coefficient of 0.1 and a 600-slot KES period;
- maxLovelaceSupply was 2M ada, which left reserves of 100,000 ada;
- two committee members of ours were added, one key and one classical script.

Per-transaction rows are in `measurements/lab-transactions.tsv` and `measurements/lab-negatives.tsv`. The state reads are in `measurements/lab-state-reads.tsv`.

- **Valid transactions.** 68 valid transactions were sent: 33 through a Dingo pool and 35 through the Scarab pool. All five nodes held each one when checked, except two native-script locks whose outputs the next step had already spent; both are in blocks.
- **Blocks.** The 68 transactions are in 66 blocks. Scarab forged 22 of them, holding 23 transactions, and Dingo forged 44, holding 45. Scarab's include C2's setup, the PQ hot-key authorisation, the committee members' vote, the test pool's registration and retirement, and the rehearsed public m1 and m2. Of the 488 blocks up to slot 4943 on the Dingo relay's chain, Scarab forged 173 (that block list is not published).
- **Final state** (`measurements/lab-state-reads.tsv`, read at the slot-4930 tip in epoch 8):
  - The classical addresses of C1 and C2 hold nothing (read on two Dingo and two Scarab nodes).
  - Their classical stake credentials, and the test pool's former classical reward account, are deregistered, and their classical DReps are not registered (read on the Dingo relay only).
  - The classical committee member is removed: after the update, it could not authorise a hot key (`measurements/lab-negatives.tsv`).
  - The five tips ended equal, at slot 4930, `fbc4ee38…`.
- **State.** Where a quantity was read on more than one node, every node returned the same value. The TSV names the nodes of each read.
  - Read on both implementations: on all five nodes in epochs 1, 2 and 4 and at slot 4853 of epoch 8; on the Dingo relay and the Scarab pool in epochs 5 and 7; and the final address reads, on four nodes.
  - Read on one implementation only: in epoch 6, the treasury, reserves and rehearsal stake accounts (Scarab pool) and the rehearsal addresses (Dingo relay); at the end, the registrations, treasury, reserves and DRep state (Dingo relay).
  - Asked for DRep state, Scarab logged the query as unsupported and closed the connection. It answers that query in Conway but not in Dijkstra, following its reading of the reference's query table (S `node/src/main/scala/xyz/kd5ujc/scarab/node/ntc/QueryAnswers.scala:399-424`, not checked against the reference here). The published DRep values are from the Dingo relay alone.
  - Stake snapshots were read on at least one Dingo node and one Scarab node; those reads are not published.
- **Rewards.**
  - At every read, member rewards were zero: the delegating accounts' balances grew only by returned deposits. The three genesis pools' own reward accounts held 113.6 to 128.0 ada by epoch 5.
  - Our explanation is derived and not measured. With rho 0.003 and reserves of at most 100,000 ada, monetary expansion is at most 300 ada an epoch. After the treasury's 20%, and with the lab's fees of at most 9.21 ada an epoch, at most about 247 ada an epoch is left for all pools together. That is below CIP-23's effective cost, which from protocol 12 is at least minPoolCost (340 ada). A pool whose reward does not exceed its cost pays its members nothing (S `rules/Rewards.scala:146-167, 182-235`, the cost clamp at `state/Rewards.scala:290-293`; Dingo not read).
  - The non-zero balances withdrawn in the lab are returned deposits.
- **Negative cases.** There were 29, and all five nodes refused each one:

| Case | Dingo | Scarab |
|---|---|---|
| Ed25519 vkey witness: in place of a PQ witness, as an extra witness, or for an Ed25519 key-hash credential (3 cases) | rule 18: not a post-quantum object | `InvalidWitnessesUTXOW` |
| a required witness omitted: Ed25519 key-hash stake registration; PQ certificate, withdrawal by another key, required signer, pool retirement, new pool owner (6 cases) | rule 14: missing vkey witness | `MissingVKeyWitnessesUTXOW` (same hashes) |
| a key object relabelled (ML-DSA-44 to algId 0, ML-DSA-65 to ML-DSA-87); an ML-DSA-44 key sent without its object header (1,312 B) | decode error: neither a 32-byte key nor a post-quantum key object | local submission refused (connection closed); no event logged |
| tampered or replayed classical signature; Plutus `signed_by` with the wrong key | script failed, error called | `CekError ErrorTerm` |
| a redeemer omitted for one of two classical certificates | rules 17 and 34: missing redeemer | `MissingRedeemers`, `CollectErrors NoRedeemer` |
| vote delegation to an unregistered DRep; vote by an unregistered DRep; proposal with an unregistered return account | rules 54, 58, 9 | `DelegateeDRepNotRegisteredDELEG`, `VotersDoNotExist`, `ProposalReturnAccountDoesNotExist` |
| hot-key authorisation by a non-member, and by the removed classical member | rule 57: not a CC member | `DijkstraCommitteeIsUnknown` |
| vote by an unauthorised hot key, and by the removed member's hot key | rules 58 and 64 | `UnelectedCommitteeVoters`, `VotersDoNotExist` |
| deregistration with a balance; partial withdrawal in legacy mode | rules 56, 55 | `StakeKeyHasNonZeroAccountBalanceDELEG`, `WithdrawalAmountsInexactInLegacyMode` |
| 3-of-5 native script with two signatures (2 cases) | rule 53: native script failed | `ScriptWitnessNotValidatingUTXOW` |
| after the migration: a withdrawal from the deregistered classical stake credential; a vote by the retired classical DRep | rules 55, 58 | `WithdrawalAccountsMissing`, `VotersDoNotExist` |

## The public sequence

One account was migrated on quantum-dingo in C1's shape, within epoch 10:
- its payment, stake and DRep credentials were classical scripts, set up in the same epoch;
- it was closed at m2 with a withdrawal of 0 ada.

The keys are new, and the scripts are applied to `quantum-dingo/account-migration-v1:magic=165`. The account delegates to a quantum-dingo genesis pool run with Dingo, `614780f0a3a15bcb96c60601763bb150bb2fd23725cef9a757b1f63c`, and the test wallet funds it.

All four transactions were sent through a Dingo node on 2026-12-28 between 18:59 and 19:15 UTC, and all four are on chain:

| Step | What | Transaction | Size | Fee (ada) | Witness bytes | Slot | Block | Issuer (tag) |
|---|---|---|---|---|---|---|---|---|
| fund | the wallet pays 1,030 ada to the classical base address and 30 ada to the sponsor | `292021109a6656c941c01384f234e598149b7e969c9bb681e07171f3e3e24d74` | 3,982 B | 0.332589 | ML-DSA-44 3,740 | 900,191 | 43,328 `8f799abf` | `614780f0…` (69) |
| setup | classical stake registration, pool delegation, DRep registration, vote delegation | `757bdf5537a4c61dc6a346e0fdd5c7ec7ae6b958d63a3b647f5e856d5cd478d6` | 6,680 B | 0.525321 | ML-DSA-44 3,740; 5 Ed25519 redeemers (320), 3 distinct signatures | 900,422 | 43,335 `904bfa32` | `614780f0…` (69) |
| m1 | funds to the PQ base address; PQ stake key (ML-DSA-44) and DRep (SLH-DSA), both delegations | `e875208fb0e911ad1a2753ee60cfb2589646000812e698549c38f38f02d344c9` | 16,633 B | 0.903883 | ML-DSA-44 7,480; SLH-DSA 7,896; 1 Ed25519 redeemer (64) | 900,777 | 43,349 `0faaf745` | `614780f0…` (69) |
| m2 | withdraw the classical balance (0 ada), deregister the classical stake credential, retire the classical DRep | `6c2ef7d29d5aabf664f96e7f1d9798635548edc087400d4eca03f62e866a729f` | 9,482 B | 0.616604 | ML-DSA-44 7,480; 3 Ed25519 redeemers (192), 2 distinct signatures | 901,183 | 43,366 `6404212d` | `96f50359…` (67) |

Per-transaction rows are in `results.tsv`, and the transactions are in `transactions/` as CBOR.

- **Sizes.** Sizes are the ledger's measure of a transaction (`sizeTxF`). Each CBOR file is one byte longer.
- **Redeemers.** Each script's units, as the transaction builder measured them by evaluating the scripts with gouroboros before submission (memory / steps):
  - the payment script's spend: 51,377 / 156,136,317;
  - setup's four certificates: 53,813 / 156,797,825 each;
  - m2's two certificates: 53,719 / 146,455,929 each;
  - m2's withdrawal: 51,321 / 145,773,990.

  The units each transaction declares, about 3% more, are in its CBOR.
- **Rehearsal.** The same four transactions, with lab-network scripts and fresh keys, were first sent on the local network. All five nodes held each one.
- **Fees.** The four fees total 2.378397 ada; the lab rehearsal's totalled 2.377790. The wallet paid fund's fee, and the account paid the other three.
- **Deposits.** The classical deposits (502 ada) were paid at setup and refunded at m2. The PQ deposits (502 ada) remain.
- **Balances.**
  - The account received 1,030 ada. It ends with 1,027.954192 ada: 525.954192 ada in one output at its PQ base address, and 502 ada in PQ deposits. The difference of 2.045808 ada is the fees of setup, m1 and m2.
  - The sponsor still holds its 30 ada; its output was the collateral, and none was taken.
  - The wallet paid 1,060.332589 ada.
- **Rewards.** The classical reward balance was 0 when m2 was built and sent. The classical stake credential was registered at slot 900,422 and deregistered at slot 901,183, both in epoch 10, which ends at slot 950,400. A stake snapshot is taken only at an epoch boundary, so none held stake for it (derived from the slots).
- **Observers** (`measurements/public-observers.tsv`). Three nodes following the network were read: the Dingo node, a Scarab node (the network's Scarab pool) and a Bean node.
  - Before each submission, the Scarab and Dingo nodes reported the same tip (slot and hash), and the Bean node the same slot and the block number the Scarab node reported. The time in the file is when that check logged its result, after the tips were read.
  - In the two minutes after each inclusion, the Scarab and Dingo nodes' logs showed each of them extending the block with its hash, with no rollback and no refused block. The Bean node's tip passed the block's number.
  - A last read of the Scarab and Dingo logs, from 18:58 to 19:21 UTC, also found no rollback and no refused block.
  - None of the four blocks was forged by the Scarab pool.
- **Final state** (`measurements/public-final-state.tsv`). It was read from the Dingo node at slot 901,571, after m2.
  - Nothing remains under the classical credentials:
    - the classical base address and the payment script's enterprise address hold nothing;
    - the classical stake script is deregistered, with no reward account and no delegation;
    - the classical DRep script is not registered.
  - Under the post-quantum credentials:
    - the ML-DSA-44 stake key `62b4bdb56b869f18cff3d524e01ea10788a27596f4516649a7fdc1fa` is registered and delegated to the pool above, with a reward balance of 0; its 2-ada deposit is the one m1's registration certificate paid;
    - the SLH-DSA DRep `546c8dae85af511766ff0fa324ec4561e3c49ac23f3d8ecb9a47dd5d` is registered, and the query reports a 500-ada deposit, expiry epoch 30 and that stake key as its one delegator;
    - the PQ base address holds 525.954192 ada.
  - Both PQ registrations stay on chain. Their 502 ada of deposits is refunded only if they are retired.

## Reproduce

The toolchain is Aiken v1.1.21+42babe5 with stdlib v2.2.0, as in the 2026-12-23 report.

```
cd classical-account && aiken build      # account.account: 597 B, hash ed194eef4639d41524b42bc7edb0958696905fb20d6abbfafc36e51a
aiken blueprint apply -m account -v account -o a1.json <network CBOR>
aiken blueprint apply -i a1.json -m account -v account -o a2.json <Ed25519 public key CBOR>
cd ../signed-by && aiken build           # signed_by: 161 B, hash fdefae317c4a7764a6f39a83e9c35638147e4e7b6c2fbce32f3ec161
```

- **The classical script.** It accepts a redeemer that is an Ed25519 signature by its key over `sha2_256(serialiseData([domain, network, inputs, reference_inputs, outputs, fee, mint, certificates, withdrawals, validity_range, extra_signatories, votes, proposal_procedures, current_treasury_amount, treasury_donation]))`. The domain is `"classical-account/ed25519/v1"`. The same check guards spending, withdrawal, certificates and votes. The message is a projection of the V3 TxInfo, covered under [What this does not show](#what-this-does-not-show).
- **The source comments.** The comments of `classical-account/` were corrected after the run to describe that projection. Comments do not change the compiled script: a rebuild gives the same 597-byte program and hash.
- **Applied scripts.** The public network string and the three public keys are in `scripts/params.txt`; the applied scripts and hashes are in `scripts/`. The public transactions are in `transactions/` and `results.tsv`.
- **What is not published.** The transaction builder, the run logs and the keys are not published. A reader can rebuild the scripts from `classical-account/` and `signed-by/`, apply the parameters in `scripts/params.txt`, and decode the transactions in `transactions/`.

## What this does not show

- **Mainnet's classical credentials.** On mainnet the classical side would be Ed25519 key witnesses. Here it is Plutus scripts that check Ed25519 signatures. The classical transactions therefore carry scripts (690 B each on the local network, 687 B on the public one), redeemers and collateral that mainnet's would not. The PQ side is native.
- **Mainnet's withdrawal rule.** After Conway's bootstrap phase, a withdrawal from a key-hash reward account needs that account to delegate its votes to a DRep (S `era/rules/Ledger.scala:298-317, 431-433`). Dijkstra removes that check (S `era/rules/DijkstraLedger.scala:104-108`), and quantum-dingo runs Dijkstra. On mainnet, then, a withdrawal by the old key is accepted only while the old credential delegates its votes, and retiring the DRep it delegates to clears that delegation (row 2). **read**
- **#1346's mechanism.** quantum-dingo has none of its features: no PQ witness at witness-set key 9, no domain tag, no accepted-algorithms parameter, no tagged addresses, and no certificate that migrates a DRep or pool to a new credential.
  - The stake sequence here is the one #1371 §2.4.4 describes (lines 1261-1276): a new registration, with the old one wound down.
  - The DRep is a new DRep, the option that #1371 weighs against keeping delegations (lines 1317-1344).
  - The pool tested kept its cold key and ID. A pool with a classical cold key could not.
- **Payments after the funds move.** Of the payments listed under the migration sequence, the lab ran proposal-deposit returns (C1, C2), and a retired pool's deposit paid to the pool's new PQ reward account. No member reward was paid, so no reward reached an old reward account. Withdrawal of a non-zero balance by the classical key was shown with a returned proposal deposit, which sits in the same reward account.
- **A closeout procedure.** This report gives no procedure that is sufficient to retire an old credential without loss. That needs the account's full inventory of roles, and it was not exercised here.
- **A pool's cold key.** It was not migrated; quantum-dingo has no certificate for it.
- **Holders without their own DRep.** The sequence run here registers a new DRep. For a holder who delegates to someone else's DRep, or to a predefined voting option (CIP-1694), #1371's sequence delegates the new stake credential's votes again, with no DRep to register (lines 1263-1266). This was not run.
- **Wallets.** The run did not exercise any of these through a wallet: discovery, change-address rotation, signing, or governance-key discovery through a wallet connector (CIP-30, CIP-95).
- **The Haskell node and ledger.** They were not run. The implementations compared are Dingo and Scarab.
- **The classical script's message.** It signs a projection of the V3 TxInfo.
  - The redeemers and the transaction id are outside it, because the body commits to the redeemers. The datum map is left out by choice; inline datums are part of the signed outputs.
  - Body fields that TxInfo does not carry are not signed either, among them the collateral inputs, the collateral return and the auxiliary data hash.
  - The sponsor's PQ witness signs the whole body. So would a mainnet Ed25519 witness.
  - The script is not reviewed or audited.
- **The public network's scope.** One account was migrated publicly. Its classical credentials were scripts, created and closed in the same epoch, with nothing to withdraw. Everything else ran on the local network only: C2's single transaction, the committee and pool migrations, and every negative case.
- **Not reviewed or audited.** Nothing here is reviewed or audited, and everything ran with test funds.

## Files and provenance

- `classical-account/`: the Ed25519 account script (ours), with `aiken.toml` and `aiken.lock`.
- `signed-by/`: the `extra_signatories` probe (ours).
- `scripts/`: the applied public scripts and their parameters.
- `measurements/lab-transactions.tsv`: every valid lab transaction. A row has the lab txid and what the transaction does, its size and fee, witness bytes by algorithm, and redeemer units. It also has deposits, refunds and withdrawals, the implementation it was sent to, how many nodes held it, and the block that holds it.
- `measurements/lab-negatives.tsv`: every negative, with each implementation's reason.
- `measurements/lab-state-reads.tsv`: the lab's state reads by epoch, with the nodes read. They cover treasury, reserves, registrations, reward balances, DRep state, address holdings and the final tips, by role.
- `results.tsv`: the four public transactions. A row has the transaction id and what it does, its size and fee, witness bytes by algorithm, and redeemer units, used (as the builder measured them) and declared. It also has deposits, refunds and withdrawals, and its slot, block, issuer prefix and tag, with the seconds from submission to block.
- `measurements/public-observers.tsv`: for each public block, the observers' tips before submission and after the two-minute follow, by role, and the last read.
- `measurements/public-final-state.tsv`: the public account's registrations, DRep state and address holdings after m2.
- `transactions/`: the four public transactions as CBOR (`pub-fund.cbor`, `pub-setup.cbor`, `pub-m1.cbor`, `pub-m2.cbor`).
