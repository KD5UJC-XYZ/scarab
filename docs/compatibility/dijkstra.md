<!-- SPDX-License-Identifier: Apache-2.0 -->
# Dijkstra (next era)

Part of the [compatibility matrix](../compatibility.md); the register entry is `dijkstra` in [compatibility.json](../data/compatibility.json). The reference for Dijkstra is the build of the public Leios testnet (cardano-node `b004fe0c`, cardano-ledger `9df9f98c`, ouroboros-consensus `2416493b`; [decisions](../decisions.md), #711 and #54).

## Status as recorded

partial: the era is named; under `--reference-build leios` the node follows it and applies its blocks on the era rules, under `--reference-build 12.0` with that release's own rules (below), and `11.1` and `11.2` refuse to enter it. Their maximum major protocol version is 11, and the Dijkstra trigger never fires below 12 (owner decision OD-4 on #54). Implemented as the Leios testnet build does it:
- the era, its place in the hard-fork sequence, and the typed `DijkstraNotYet` refusals (#801);
- block, header and transaction decoding (#806);
- the Dijkstra genesis and its protocol parameters (#807);
- the flat ledger rules BBODY, LEDGERS, LEDGER, UTXOW and UTXO (with Conway’s UTXOS), CERTS, CERT, POOL, GOVCERT and GOV, with failure types and reference tags, as entry points only tests reach (#54, T6); the node runs the era types' rules instead (below);
- UTXOW's check of the failing native scripts in Dijkstra's form, as `evalDijkstraNativeScript` evaluates them with the body's guards: a reference script with a guard, which the stored output keeps without a time-lock tree, is read again from the output's bytes and never passes unevaluated (#1126);
- UTXO's and SUBUTXO's check of a transaction's end, by Dijkstra's own `validateOutsideForecast` (rc-2026w50, #1805): with redeemers, an end the era history the ledger is given cannot convert is refused, by UTXO as `OutsideForecast` and by SUBUTXO as `SubOutsideForecast`, with no extension past the forecast horizon;
- the translation of a Conway ledger state into Dijkstra (#816);
- its transactions on the era types, of both levels, read from what the block decoder reads and equal to it on every Dijkstra transaction the repository holds, each pool registration with its parameters at the state's types and its voting key (`sppBlsKey`; #85);
- the certificate rules (CERTS, CERT, DELEG, POOL and GOVCERT), ENTITIES and the SUB rules on the era types, which the node runs within a Dijkstra block's BBODY under the Leios build (#85, #54). A withdrawal or direct deposit they apply changes an account's balance in `Word64` arithmetic that wraps, as the reference's `subtractCompactCoin` and `addCompactCoin` do (cardano-ledger 9df9f98c `libs/cardano-ledger-core/src/Cardano/Ledger/Coin.hs:202-218`, through `applyWithdrawals` and `applyDirectDeposits`, `State/Account.hs:284-305`). A withdrawal wraps a balance only on a transaction ENTITIES already refuses, for withdrawing past the account's original balance or, in the legacy mode, for not draining it (`Dijkstra/Rules/Entities.hs:291-296`). ENTITIES alone does not stop a deposit from wrapping a balance: a decoded deposit up to the `Word64` maximum into a registered account passes its checks, and the addition wraps as the reference's does. What bounds it is the ledger's value conservation, since a transaction cannot deposit more lovelace than it consumes and the supply is far below 2^64. So the wrap has no effect on consensus, persisted state or configuration; on the wire it is the value a later failure of the same refusal carries, as the reference's does (`DijkstraCertsSuite`). It is a Mirror;
- the upgrade of stored outputs with native reference scripts after a validated crossing block, preserving outputs created in Dijkstra (#815);
- the other parts of the crossing (#823): the mempool's transaction translation and rematch, the ledger-view forecast across the boundary, and the Praos to Praos2 chain-dependent state;
- the header gate's rules for a Dijkstra header under `--reference-build leios` (#54): Dijkstra's own ledger-view forecast or the one across the boundary, the chain-dependent state translated into Praos2's, and Praos2's envelope and protocol rules, as the build's ChainSync client runs them; the release builds keep refusing a Dijkstra header as of the wrong era;
- Dijkstra blocks applied by the node under the Leios build (#54), in the order of `Forker.applyBlock` (ouroboros-consensus `2416493b` `Storage/LedgerDB/Forker.hs:624-687`): a certifying ranking block's Leios checks against its parent's unticked state, a refusal being the block's; only once they hold, the certified endorser block's closure read from the endorser-block store and applied to that state before the tick, a missing or undecodable closure stopping the node as the reference's `error` does; the closure is read at the endorser block's point, from the partition its slot falls in as the reference's reads choose ([the store's layout](persistence-leios-store.md)), so a certifying block the start replays from the immutable chain applies the closure its promotion copied (`LeiosStoreSuite`, `LeiosBackgroundSuite`); then the tick, BBODY on the era types (the declared body size among its checks; the certificate flag held to the body both ways, and LEDGERS run only on a block nothing refused, as rc-2026w50 orders them, #1802), and Praos2's header rules, checkpoints included, with the ledger view of the state ticked before BBODY (`applyHelper`, `Ledger/Extended.hs:297-311`), and the cumulative transaction bytes. A limit of this build that valid peer input can meet (a script the evaluator cannot judge, proposals the state's record cannot hold, the node's two readings of a block's bytes that disagree) withholds the block with no verdict: no peer is blamed and nothing is recorded invalid. Block application and the replays of the received log and the immutable store all run these rules; a failure of the node's own while the received log is replayed stops the start, and the chain it selected is not cut back. `follow` refuses the Leios build without an endorser-block store to open (neither `--db` nor `DatabasePath`); W49 ignores the removed `LeiosDbConfig` selector. The devnet chain from Origin, through the crossing, and the public testnet's first blocks are adopted as the reference adopted them (`MirrorDijkstraSuite`); the release builds keep refusing a Dijkstra block (`DijkstraNotYet.Rules`).

Under the Leios build the node's maximum major version is the configured one (12 on the testnet) and its era history enters Dijkstra, from the genesis on the public testnet, where the header gate validates the chain's headers (`DijkstraHeaderGateSuite`), and `follow` runs that build and applies its Dijkstra blocks. The `12.0` build enters Dijkstra as its configuration and genesis say, its greatest major version being 12 (`Node12SettingsSuite`). The maximum of `11.1` and `11.2` stays 11, which never enters Dijkstra.

The continuation is tracked in [#826](https://github.com/KD5UJC-XYZ/scarab/issues/826) for the
reference-build behavior, committee and state lifecycle, and Dijkstra persistence, and in
[#54](https://github.com/KD5UJC-XYZ/scarab/issues/54) for the remaining rules and production
integration. The experimental protocol-version work in
[#788](https://github.com/KD5UJC-XYZ/scarab/pull/788) follows an end-to-end crossing by Scarab;
the reference-only devnet evidence below does not satisfy that condition.

W49 builds its endorser block body from transaction references in input order. If a hash
recurs, its first position and declared size determine its entry. The W49 ledger comparison
in `LeiosStoreSuite` checks the resulting bytes. `DijkstraEndorserBlockSuite` also checks
that the forger retains the full input transaction sequence and pairs each hash with its bytes.

## Evidence

- **Unit tests:** `DijkstraNotYetSuite`, `DijkstraCodecsSuite`, `DijkstraGenesisSuite`, `DijkstraTranslationSuite`, `DijkstraTxTranslationSuite`, `DijkstraRematchSuite`, `DijkstraCrossingSuite`, `DijkstraStoredOutputsSuite`, `DijkstraStateTranslationSuite`, `DijkstraRulesOracleSuite`, `DijkstraNativeScriptEvalSuite`, `DijkstraHeaderRulesSuite`, `DijkstraHeaderGateSuite`, and for the closure read of an endorser block fetched again in part, `LeiosStoreSuite` and `LeiosBackgroundSuite`.
- **Reference oracles** on the Leios build, each with its recorded cases:
  - `scripts/oracle/dijkstra-genesis` (`fixtures/reference/dijkstra-genesis`);
  - `scripts/oracle/dijkstra-translation` (`fixtures/reference/dijkstra-translation`);
  - `scripts/oracle/dijkstra-state-translation` (`fixtures/reference/dijkstra-state-translation`): the ledger's translation of the captured Conway state `fixtures/leios/state/conway-195`, equal byte for byte to `Translate.conwayToDijkstra`'s (`DijkstraStateTranslationSuite`); the consensus parts of the crossing are not compared;
  - `scripts/oracle/dijkstra-crossing` (`fixtures/reference/dijkstra-crossing`);
  - `scripts/oracle/dijkstra-rules` (`fixtures/reference/dijkstra-rules`): individual rules agree on the cases they complete. The era rules, ENTITIES among them, give every case the reference's verdict and bytes.
- **Stored-output translation:** `DijkstraStoredOutputsSuite` checks the reference translation cases against both memory and RocksDB stores, including bytes, hashes, sizes, totals and spent outputs. The node crossing suite checks entry from earlier eras and that an invalid block never triggers the store pass.
- **The Leios devnet chain `fixtures/dijkstra-devnet`** (Conway to Dijkstra, from the reference-only cluster of #791):
  - its blocks and headers decode;
  - its Conway blocks replay through the node's rules;
  - every Dijkstra header the reference adopted passes `Praos2.validate` against the translated chain-dependent state and the forecast view;
  - and the node's header rules accept them, each read from its ChainSync envelope, with the replayed Conway state as the anchor (`DijkstraHeaderRulesSuite`; a changed KES signature is refused as `InvalidKesSignatureOCERT`).
- **The public Leios testnet:** from its ledger state at slot 2,168,639 (`fixtures/leios/state/testnet-2168639`), the node's header rules accept the eight headers that follow it (`fixtures/leios/testnet/headers-after-2168639.tsv`), the leader check on the stake of that state's 154 pools; a certificate flag set too soon after the announcement is refused as `LeiosCertTooYoung`, before the signatures (`DijkstraHeaderRulesSuite`); the node's canonical header gate validates the same eight headers from that state (`DijkstraHeaderGateSuite`). A local run on a copy of a reference node's database of that chain (2026-11-18, not published) accepted the 275 headers within the forecast range of its ledger snapshot at slot 2,570,380 and stopped at the range, and Praos2's tick and reupdate over the 6,500 headers from there to slot 2,721,550 gave the Praos2 state of the reference's snapshot at that slot, field for field.

### The rules of the 12.0 build

The `12.0` build follows cardano-ledger `89d02d31`, with its core, api, mary and allegra packages at `48bf9494`, where
it differs from the Leios build at protocol version 12 (#1979). Each line names the suite that holds
both builds' behaviour:

- the Leios committee is selected from the pools of the snapshot's pool distribution, those with a delegator, and not
  from every pool (`State/SnapShots.hs:470, 634-645, 689-704`; `LeiosCommitteeCandidatesSuite`);
- POOLREAP removes the votes of the pools it retires from the proposals (`Dijkstra/Rules/PoolReap.hs:174-178, 189`;
  `DijkstraEpochPoolUpdateSuite`);
- a withdrawal of zero is accepted beside a Plutus V1 to V3 script, a positive one must still drain its account
  (`Dijkstra/Rules/Entities.hs:388-409`; `DijkstraCertsSuite`, `DijkstraLedgerSuite`);
- starting balance intervals are refused in the contexts of Plutus V1 to V3 (`Dijkstra/TxInfo.hs:511-514`), which moves
  the tags of the three failures after it by one (`:266-289`; `DijkstraPlutusContextSuite`, `DijkstraRejectionSuite`);
- a multi-asset value has no bound on its size from decoder version 12 (`Mary/Value.hs:397-409`, `48bf9494`;
  `MultiAssetDecodeSuite`, `Node12ForgedBlockSuite`);
- a block body and an endorser block's references hold at most 65,535 transactions
  (`Dijkstra/BlockBody/Internal.hs:216-230`, `Dijkstra/Block/Endorser.hs:75-79`; `LeiosBlockSuite`,
  `DijkstraClosureSuite`).

Conway's and Alonzo's rules differ too: see [Conway](ledger-conway.md) and [Alonzo and Babbage](ledger-alonzo-babbage.md).

A test branch that joined these rules with the other stages ran beside cardano-node 12.0.0 on devnets that crossed from
Conway into Dijkstra, forging and voting; blocks, votes and twelve node-to-client replies agreed
([record](https://github.com/KD5UJC-XYZ/scarab/issues/1979#issuecomment-8086757294), 2026-12-25, one run each). Those
runs were not aimed at the rules above one by one, which rest on the suites.

Open under #1979: a block with more than 65,535 transactions and also a duplicate datum is refused for the duplicate,
where 12.0.0 names the count.

### W49 testnet protocol-parameter fixtures

At cardano-node `2d43d1c5`, the two protocol-parameter fixtures in
`cardano-testnet/test/cardano-testnet-test/files/golden/queries` are identical after JSON
decoding. The same object appears four times in `govStateOut.json`, as the current and
previous parameters of the governance state and of its next enactment state. Its PlutusV4
cost model contains 251 coefficients.

To reproduce the genesis input, run the W49 image's
`cardano-cli dijkstra genesis create-testnet-data --testnet-magic 42 --genesis-keys 0 --pools 0 --stake-delegators 0 --out-dir <directory>`.
It writes 369 coefficients in `dijkstra-genesis.json`. The harness takes the initial
PlutusV4 parameter count from the ledger, which declares 369 at this pin.
[Harness defaults](https://github.com/IntersectMBO/cardano-node/blob/2d43d1c55d653dcdea665f638d24bc5a5349391a/cardano-testnet/src/Testnet/Defaults.hs#L206-L220) ·
[Ledger parameter counts](https://github.com/IntersectMBO/cardano-ledger/blob/7e72138b/libs/cardano-ledger-core/src/Cardano/Ledger/Plutus/CostModels.hs#L234-L242)

A startup probe used W49 image digest
`sha256:40f490ff4620b437f104ec26690720bcb636883ffcbcb1a305e6e3ceb90f1be4`
with the testnet configuration, recomputing the Dijkstra genesis hash for each length.
The binary refused lengths 250, 251, 252, 368 and 370 while reading genesis. With 369
it passed genesis and reached the deliberately missing topology file. Scarab also refused
the 251-element input. Given the complete CLI-generated genesis, Scarab's
`DijkstraGenesis.read` and `upgrade` returned the same 369 coefficients and matched the
fixtures on all 23 other Dijkstra genesis parameters. The first 251 coefficients matched
every position in the fixtures.

This comparison checks genesis decoding and parameter translation. The full query against
the original W49 harness at the same chain point remains unverified.
`DijkstraGovernanceAnswersSuite` separately compares wire answers on recorded states.
[Genesis tests](../../ledger/src/test/scala/xyz/kd5ujc/scarab/ledger/dijkstra/DijkstraGenesisSuite.scala) ·
[Query tests](../../node/src/test/scala/xyz/kd5ujc/scarab/node/ntc/DijkstraGovernanceAnswersSuite.scala)

## Explicitly unchecked or unconfirmed

- **Not implemented:**
  - A Dijkstra block's scripts run serially, a script the evaluator cannot judge is withheld without the transaction the other eras name, and its evaluations are not counted ([#85](https://github.com/KD5UJC-XYZ/scarab/issues/85#issuecomment-7067709618)); the epoch boundary is implemented: Dijkstra's EPOCH, SNAP (the Leios committee of `ppLeiosCommitteeSize`, the key age the KES constants give), and POOLREAP and POOLUPDATE as rc-2026w50 orders them (#1804): POOLREAP retires the pools retiring at the epoch with their active parameters, their deposits to the active reward accounts, and releases the VRF and BLS key hashes pools stop using; the DRep pulser is started before POOLUPDATE, which then adopts the future parameters of the pools still registered, the voting key keeping its registration epoch when the pool already holds it. The boundary is checked byte for byte by `DijkstraEpochReferenceSuite` against rc-2026w49's own TICK, whose cases rc-2026w50's order leaves unchanged (none retires a pool whose pending parameters change its reward account; `DijkstraPoolReapSuite` and `DijkstraEpochPoolUpdateSuite` check those), on both captured Dijkstra states across two boundaries, with and without the reward update, and on states derived from them with retirements and re-registrations (`fixtures/reference/dijkstra-epoch-w49`), the testnet's keyed pools re-registered among them, whose future parameters carry no voting key (#826); the node's tick of a Dijkstra state runs that EPOCH on the era types, with the ratification and enactment the DRep pulser reaches, its governance state read from the stored record before each tick and written back after it, and the same cases give the build's states byte for byte through the node's tick, the ratify case's state, with a proposed update of keys 47 and 48, read and written back byte for byte by the node's codec and ticked alike by the node and on the era's record (#85);
  - the node-to-client queries and failure encoders;
  - a crossing forged by the Scala node on a devnet; the node follows one: on a Leios-build devnet (`devnet.py up-dijkstra`) it followed the chain from Conway into Dijkstra and across nine Dijkstra epoch boundaries, refusing and withholding no block (2026-11-21, #85).
- **Persistence:**
  - the Dijkstra ledger state in the 11.1 line's Haskell `state` layout (`DijkstraNotYet.LedgerState`); the Leios build's is read and written ([layout support](persistence-leios-state-layout.md)), its governance state as the era's record with its proposals' Dijkstra parameter updates (#826), but for a Peras epoch context (#826);
  - before the crossing block, the mempool, forger and node-to-client paths that tick into Dijkstra still need the stored-output upgrade wired into their reads (#54, T11).
- **A Leios network:** state snapshots in every Shelley-based era, Dijkstra among them, can be imported and exported under the selected Leios build ([layout support](persistence-leios-state-layout.md)). A Dijkstra snapshot of a real database is imported once its point's block is: `import-haskell-db --reference-build leios` stores the chain's Dijkstra blocks, and the node applies them under that build (#54); [the offline replay](../leios.md#13-offline-replay-against-the-references-ledger-states-g1-54) replays the testnet's windows against the reference's states. Dijkstra's genesis injection is implemented at the ledger level (Conway's injection, the VRF key hashes counted and the Leios committee seated on the initial snapshots, `Dijkstra/Transition.hs:59-101`); under the Leios build the node starts a chain in Dijkstra when its configuration has `ExperimentalHardForksEnabled` and `TestDijkstraHardForkAtEpoch: 0`, as the public testnet's has (its maximum major protocol version is its own, 12, `Cardano/Node.hs:548-549`, ouroboros-consensus 2416493b), and `DijkstraGenesisStartSuite` checks that start, and its UTxO, against the build's own genesis state byte for byte. The major protocol version the node's forged headers carry is the build's own too (`cardanoProtocolVersion`, cardano-node b004fe0c `Protocol/Cardano.hs:192-194`): 12 with `ExperimentalHardForksEnabled` and 11 without, where the release builds keep 12 and 11; the minor is Scarab's CIP-0203 block producer identifier, 73 (255 with `--producer-id opt-out`), where the reference writes its release minor (12.0, 11.0, 11.2): an approved Deviation (#1348). A Dijkstra header holds the version as its version info (`extendHeaderBodyWithLeios`, ouroboros-consensus 2416493b `Shelley/Protocol/Praos.hs:275-300`). `ForgedProtocolVersionSuite` checks that under the testnet's configuration the node forges 12.73 (12.255 opted out), that the testnet headers after slot 2,168,639 the reference forged carry 12.0, its major, and that Dijkstra's BBODY accepts either signal against the testnet's parameters and refuses major 11 (`HeaderProtVerTooLow`). Under the Leios build the forger forges Dijkstra ranking blocks with Praos2 on a Dijkstra tip (#54): with the transactions of the pool's snapshot of the slot (`getSnapshotFor`, `DijkstraSnapshots.ofPool`), an endorser block for those past the ranking block's capacity, and certifying no endorser block; the pool admits Dijkstra transactions by Dijkstra's MEMPOOL under that build, with the reference's measures and capacity (#54); the block's ledger is the parent's state ticked once to its slot, as block application ticks it (#85). A release build's forger refuses a Dijkstra tip (`ForgeProtocolProblem.Earlier`). The W49 forger translates its selected Conway parent into Dijkstra before ticking to the target slot. For a protocol-version trigger it uses the selected parent’s count of blocks after the voting deadline. The [forge boundary suite](../../node/src/test/scala/xyz/kd5ujc/scarab/node/forge/ConwayForgeTickSuite.scala) compares the translated parent byte for byte with W49 and checks a single tick at slots 207 and 407, plus activation at the voting threshold. Following that build applies its Dijkstra blocks (#54); the [selection scope](persistence-leios-state-layout.md#explicitly-unchecked-or-unconfirmed) distinguishes implemented rule selection from the remaining lifecycle work (#826). The endorser-block store exists, and `import-haskell-db` reads a Leios node's `leios.vol.db` and `leios.imm.db` into it; under the Leios build the node opens it, seeds chain selection's acquired endorser blocks from it, promotes the endorser blocks that immutable ranking blocks certify and collects it, and the fetch logic writes the endorser blocks and transactions it fetches into it (#54).
