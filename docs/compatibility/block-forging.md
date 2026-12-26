<!-- SPDX-License-Identifier: Apache-2.0 -->
# Block forging

Part of the [compatibility matrix](../compatibility.md); the register entry is `block-forging` in [compatibility.json](../data/compatibility.json). The three sections below are the cells of the former matrix row, unchanged.

## Status as recorded

implemented: TPraos in Shelley through Alonzo, Praos in Babbage and Conway, and in the Leios build also Praos2 on a Dijkstra ledger
(#1291); forging from a per-epoch leader schedule (#1101, an approved Deviation,
[design](../design/leader-schedule.md)): the schedule of the current epoch, and of the next once its nonce is
known, is computed from the committed chain and the credentials in force (in the Leios build on a Dijkstra ledger
too, #54), ahead of the slots and spread over the
time left; a clock fiber keeps the reference's blockchain time (`checkValidClockChange` with its trace and its
stop beyond 20 s, `startTimeInTheFuture`, `currentSlotUnknown`); a slot driver takes the slots as
`knownSlotWatcher` does and publishes every slot's outcome, a slot not led with `startLeadershipCheck` and its ending line (the
reference's line of a check before the leader check, else `nodeNotLeader`, with `stateInfo` between them where the
slot's checks reached the key's update and it succeeded, as the reference writes it) and counted as before; under the
release builds a forging fiber forges a
led slot 50 ms before its onset, the leader check made again against the chain then, and hands the block to chain
selection at the onset (or at the slot driver's take of the slot, where the wall clock moved back after the take) only
if its
block context, inputs and credentials still hold, else forges it again; a led slot of a KES period the clock has not
reached at the wake, in practice a period's first slot, is forged at its onset, as the reference forges it, once the
slot driver has updated the key and hands it over; under the Leios build the forging fiber forges no slot ahead of
its onset, only the led slots the slot driver hands over at their slots, and the slot driver, once a slot is settled,
looks one slot ahead, unless `PreparedForging` is false, and prepares the selection of a slot the pool leads until
that slot begins, as the reference's forging thread forges a slot and then looks ahead
([prepared forging](relay-and-mempool.md#validation-time-limits)); only an attempt admitted at its slot (begun, or
made again, once the clock fiber had published it or the slot driver had taken it) changes the KES state for it (an evolution, a poisoning, a period's update to
record), checked by `HotKeys` under the key's lock, a reload excepted, and an attempt not admitted that would change
it ends and is made again at the onset, or at the slot driver's take of the slot if that comes first; the KES key is
updated at each period's first slot under a reservation that a forge holds from its update
to its signature, in memory, and written back to its file only for a slot that passed the forecast check, never at a later period than that slot's, so a reading of the clock ahead (at a period's first slot past the forecast range, or at a reload) writes nothing and a restart reads the file as it was; at start-up a key in its file ahead of the current period is logged as `kesKeyAhead` with how to recover (#1101, the KES row of 2026-11-18 in the decisions register, [ADR 0015 amendment](../adr/0015-kes-key-written-back-and-checked-reload.md#amendment-2026-11-18-only-a-confirmed-period-is-written-back)); the schedule is published in four gauges and the `leaderSchedule` line; the forged body is encoded as the reference encodes it, each of its four parts definite up to 23 entries and indefinite above (#987); the two checks of the block just built (body size, decoding) are forge defects: the slot ends without a block, the block's transactions leave the mempool and the node goes on, logged as `forgeDefect` and counted in `scarab_forge_defects_total` (owner decision of 2026-11-14, #987); G7-F3 retains typed terminal storage/unavailable/internal/defect outcomes, prevents signing after key-update failure and preserves the KES failure event/metric; the leader check computes the VRF output of every slot and builds the proof only for a won slot, where the reference evaluates the certified VRF (output and proof) for every slot (`checkIsLeader`, consensus 808e4005 `Protocol/Praos.hs` 408-434): the decision of every slot and a won slot's VRF output and proof are the same, and only the work changes: a lost slot builds no proof, and a won slot computes its output once more while it is proved (#1024); ECVRF draft-03 proving, Sum6 KES generate/sign/evolve, opcert loading; typed operational-certificate input/verifier causes retained through OCERT, credential checks and reload refusals (#82); KES signing-key validation returns closed error cases with depth/period/length payloads, preserved through `ForgeError.KesKey` and `KesEvolution` (#82); dynamic block forging as cardano-node 11.1.3 (`Run.hs` 620-668, #906): a SIGHUP that finds the VRF key, the certificate or the KES key file absent disables forging (no slot started, no block, no KES write-back, `blockForgingUpdate` `DisabledBlockForging`, `forging_enabled_int` 0), a later SIGHUP that finds good files enables it, and `--start-as-non-producing-node`, `--non-producing-node` and `StartAsNonProducingNode` start with forging disabled; a reload forges with the VRF key it read, and from the opening of the stores a SIGHUP is the reference's initial one (topology read again, `blockForgingUpdate` `NotEffective`) and then the full one on every node (#919); the forge waits for chain selection's verdict on its own block without a deadline, as the reference's forging thread waits on `blockProcessed`, and a timer beside that wait offers one `adoptionPending` line (Warning) for a block whose wait it finds still pending when it runs at the onset of the next slot (a verdict that comes first is not counted), counted in `scarab_forge_adoption_pending_total`, with `scarab_forge_adoption_pending_seconds` until its outcome (#1147, an approved Deviation, [ADR 0029's amendment](../adr/0029-lanes-the-critical-path-never-waits.md#amendment-2026-12-16-the-open-questions-settled))

A slot that had begun when the node started is not signed, nor a Leios vote in an election whose window had
opened by then (#1970, an approved Deviation, the decisions register's row of 2026-12-25): the node reads its start
once from the clock as it begins, before its storage is opened and replayed, and the forger and the voter take that
one value; a block header is signed only for a slot whose onset comes after it (`Signable`: the lent KES key signs
only through `HotKeys.Signer.signed`, which encodes the header body in the permit's slot) and a vote only in a window
that opens after it (`LeiosVotingRun.Votable`), under every build and in every era. The start never moves: a clock
that steps back after it and a SIGHUP reload leave it. Each led slot skipped logs `startSlotSkipped` with the start
and the clock's reading, each window skipped `leiosWindowOpenAtStart` with both. The reference forges in the slot
its forging thread starts in, and nothing persisted says what a process before signed, so a restart within a slot
it forged in signs a second block there. On a right clock Scarab gives up at most the start slot's block. A node
started on a clock that was ahead, then put right, skips its led slots, and its votes in the windows that open, until
the clock passes the start's reading or the node is started again; the skip lines show it, their `started` later
than their `now`, and the node serves on meanwhile (its clock fiber is the reference's, which takes its first
reading as it comes). (For votes the reference is held back after a restart by the announcement's age, past L_hdr
by the time the window opens; the floor does not depend on it,
[Leios](ouroboros-leios.md#no-vote-in-a-window-open-at-the-start).) The node does not wait for its peers' tip
before forging (#1978).

`ForgeInterleavingSuite` holds a forged block's adoption past the next slot's onset through the forger itself.

## Explicitly unchecked or unconfirmed

The start-slot floor (#1970): a clock stepped back across a restart (the new process starting at an instant
before the old process's last signature) is not covered, since nothing persisted records that signature (#1978); no
devnet scenario restarts a pool within a slot it leads.

The earlier-era ticket tests exercise deterministic changes of predecessor and mempool.
They do not measure timing on a live network.

The schedule (#1101): the Antithesis run of the base configuration (above) was made before the fixes of the review
of the final diff; the devnet runs at `604c93439` and the Antithesis run with 250-slot KES periods at `e3d4692d0`
carry them. No Antithesis run sends SIGHUP, so a reload under faults is not exercised. A held
transaction the selection has no verdict on is reachable in the wired forger only through a test's ledger (the
state's parameters cannot hold a deposit beyond its range); the differential test reaches it so. The KES key's
`kesEvolved` line comes from whichever of the slot driver and a forge moves the key in the period,
only by an attempt admitted at its slot or by a reload, and its write-back from the first check of a slot that passed the forecast check after it (the slot driver's or a forge's); neither is held with the slot's lines. A reading of the clock ahead that stays inside the forecast range (at most the stability window past the tip, one KES period on mainnet parameters) passes that check, and the key of that slot's period is written back, as the reference would sign with it there; a restart after the clock comes back then waits for that period, and `kesKeyAhead` says so (a remaining limit until the KES agent, accepted 2026-11-18). A reload keeps the key in use only while it is not past the period it must sign in; otherwise it installs the file's key, as the reference's reload makes its hot key afresh from the file, so a SIGHUP once the clock is right recovers a key left past the present. A slot not led whose ledger cannot be
carried into its epoch (a failed boundary tick) logs `nodeNotLeader`
where the per-slot loop logged `forgeFailed`, as the reference, which ticks the ledger to a slot only for a slot it leads.

No test reaches a forge defect with transactions to evict: the selection is bounded by the same parameters as the size check, and only a bug of ours can fail either check; the eviction is the call a forged invalid block makes (#987). A reference block with more than 23 auxiliary data entries or invalid transactions was not captured; those two parts follow the reference's encoder by source reading and unit tests only.

Relative KES targets are checked before narrowing, with an exact typed cause and a terminal
outcome when a configured window outlasts the signing key. The source correspondence and
implementation are described in the [error design](../design/domain-errors.md); regression
coverage includes period 64, signed-Int overflow and 32-bit wraparound, same-key and replacement
reloads, configured-window expiry precedence, and period 63 as a usable control. These are
executed Scarab tests, not a native-node comparison on a pathological genesis. The separate
forging-window end-overflow discrepancy remains tracked in
[#474](https://github.com/KD5UJC-XYZ/scarab/issues/474#issuecomment-6759847567).

Byron PBFT production is conditional on a network requiring it (#223, H7); no KES agent (H2); the evolved KES key is written back to its file, which the Haskell node never does (H2a), and the KES key and certificate are reloaded on SIGHUP after a check the Haskell node does not make; the write-back never makes a key file that is not there; on Linux the evolved key replaces the file by `renameat2(RENAME_EXCHANGE)`, and elsewhere a move in the instant between the existence check and the rename can still put the key back ([#918](https://github.com/KD5UJC-XYZ/scarab/issues/918), ADR 0015 amendment of 2026-11-13); no bulk credentials file (#222); opcert issuing is the driver `scripts/pool/rotate_kes.py` (`cardano-cli` does the signing), exercised by the devnet `kes-rotate` only; on a public network, run on preprod only: from epoch 321 (2026-10-23) the producer forged in each of its first seven leader slots and six of those blocks are on the canonical chain, the seventh lost in a same-height battle (H1/H1a, [#115](https://github.com/KD5UJC-XYZ/scarab/issues/115), [evidence log](evidence-log-1.md)); mainnet not run; a slot the loop overran is not forged late, as in the reference, so at 1 CPU on a loaded host about one leader slot in a hundred runs was lost that way (evidence log; since #543 such a slot is passed over without a count, as the reference's `knownSlotWatcher` does); side-channel properties of the secret-scalar arithmetic not reviewed
