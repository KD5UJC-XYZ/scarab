<!-- SPDX-License-Identifier: Apache-2.0 -->
# Ledger: Byron

Part of the [compatibility matrix](../compatibility.md); the register entry is `ledger-byron` in [compatibility.json](../data/compatibility.json). The three sections below are the cells of the former matrix row, unchanged.

## Status as recorded

implemented: UTxO with witnesses (Byron Ed25519 profile, #392 row below; Byron signing tags, address roots, network magic), value conservation, linear fee, AVVM and non-AVVM genesis UTxO, delegation certificates, update proposals, votes and endorsements, adoption at the epoch boundary, the transition epoch to Shelley derived from the update state (or `TestShelleyHardForkAtEpoch`), the Byron UTxO carried into the Shelley ledger

## Evidence

real mainnet blocks (AVVM redemption, verification-key transactions with one and two inputs: Merkle proofs, signatures, roots, fees), the preprod Byron era (proposals, votes, derived transition at epoch 4 equal to the network's), synthetic signed cases; devnet e2e Byron to Shelley UTxO comparison; software update registration (#748): the system tags of the installer metadata and the application name are checked as `registerSoftwareUpdate` checks them, in its order, and `ByronSoftwareRegistrationReferenceSuite` requires the verdict of the released `registerProposal` for the 42 cases of `fixtures/reference/byron-software-registration` (oracle `scripts/oracle/byron-update-state`, `register`): bounds in code points, ASCII and control characters, several failures at once, the protocol update refused first, and two block update payloads with a vote

Dated evidence (2026-11-13): only the first 65,536 outputs of a transaction enter the UTxO and the
output balance, as `txOutputUTxO` indexes them with `[0 ..] :: [Word16]` (cardano-ledger f649f975,
`Cardano/Chain/UTxO/UTxO.hs:176-185`, `Validation.hs:202-204`); every output's network magic and
attributes are still checked (`Validation.hs:255`). The address root a witness key is checked
against covers the address's attributes encoded again with minimal heads and lengths
(`checkAddrSpendingData`, `Cardano/Chain/Common/Address.hs:306-313`; `encCBORAttributes`,
`Attributes.hs:192-196`), not the attributes as written. `ByronLedgerSuite` pins both with cases
built from those definitions: 65,537 outputs, and addresses whose attribute maps are written as
the accepted wide-head cases of the [decoding corpus](../../fixtures/reference/conway-decoding/README.md).

Dated evidence (2026-11-14): a transaction's checks run in the order of `updateUTxOTxWitness`
(cardano-ledger f649f975, `Cardano/Chain/UTxO/Validation.hs:373-397`), so that of two faults the one
the reference meets first is reported (#969): the inputs and witnesses, then `validateTxAux`
(`Validation.hs:189-217`: size, minimum fee, output balance, input balance, fee, minimum fee
reached), then `validateTx` (`Validation.hs:247-258`: transaction attributes, each output's
attributes and network magic) and the UTxO union. An output address that does not decode is
refused before any of them, as the reference decodes it with the transaction (`TxOut`'s `decCBOR`,
`Cardano/Chain/UTxO/Tx.hs:216-219`). `ByronLedgerSuite` has one case for each pair of faults whose first
error the earlier order reported differently (26 pairs); the order is read from the pinned source,
not replayed through the reference.

Dated evidence (2026-12-31): the outputs a block's payment creates are under the hash of the transaction
encoded again and at addresses encoded again, whatever bytes the block holds, while the witnesses sign the
bytes received (#966; `txOutputUTxO`, `Cardano/Chain/UTxO/UTxO.hs:176-188`, cardano-ledger f649f975). Before,
Scarab used the bytes received for both. `ByronBlockPaymentReferenceSuite` requires the outputs of the released
`updateUTxO` for the 47 encodings of `fixtures/reference/byron-block-payment` (oracle
`scripts/oracle/byron-block-payment`). Neither mainnet nor preprod has such a payment: `scripts/oracle/byron-block-payment/scan.sh`, over the immutable
chunks 0 to 207 of mainnet and 0 to 3 of preprod in Mithril's per-file archives, found all 2,400,911 payments
of mainnet's 4,490,510 Byron main blocks canonical, and no payment in preprod's 45. An existing database of
either network therefore holds the same outputs as before.

Dated evidence (2026-11-19): every verification key in the body of a fetched main block (a
transaction witness's key, a delegation certificate's issuer and delegate, an update proposal's
issuer and a vote's voter) is read as `decCBORXPub` reads it, with `decodeBytesCanonical`, its
length in its shortest form (cardano-ledger f649f975,
`eras/byron/crypto/src/Cardano/Crypto/Signing/VerificationKey.hs:96-97`), as the keys of a header
and of a submitted payload already were (#574, #924); the transport check (`ByronTransport.check`,
through `FetchedBlockIntegrity`) read them at any width before #1219. A key whose length is written
in two bytes (`59 00 40`) makes the body undecodable (`ByronBodyDecode`), before its body proof is
checked, as the reference's block decoder fails on it (`decodeByronBlock`, which a block fetched
from a peer is read with, ouroboros-consensus 82ecba32
`ouroboros-consensus-cardano/src/byron/Ouroboros/Consensus/Byron/Ledger/Serialisation.hs:190-198`
and `Byron/Node/Serialisation.hs:85`; cardano-ledger f649f975 `Block/Body.hs:81-88`,
`UTxO/TxWitness.hs:118-128`, `Delegation/Certificate.hs:209-218`, `Update/Proposal.hs:157-173`,
`Update/Vote.hs:199-209`). `ByronBodyKeysSuite` writes each such key of a recorded block in that
form (mainnet's at epoch 20, slot 1, and preprod's at epoch 0, slot 2,163); no recorded body holds a
delegation certificate, so the one in the header of preprod's first main block is put in that
block's body. A signature, a redeem key or a hash, which the reference reads with plain
`decodeBytes`, is still read at any width. The block's refusal is read from the pinned source: the
reference was run only on a submitted vote whose voter's key is so written, which it refuses (the
`ntc` run of #924 in the evidence log). No persisted format changes; a block an earlier build
received with such a key and still holds in its received-block log fails the start-up check when the
log is opened, and the log's file is cut there, as the reference cuts a VolatileDB file at a block it
cannot read (#1247).

Dated evidence (2026-11-19): a block the node does not fetch again is read the same way. Replay of
the node's own store, resume of its volatile log, and the replay of a reference node's ImmutableDB
once `import-haskell-db` has stored it (the import reads a block's header, not its body) read a main
block's body with the value decoders (`ByronBody.decode`, through `ByronRules`), and these read each
of the same keys with the reader the transport check uses (`ByronTransport.verificationKey`), as the
reference reads its own disk blocks with the block decoder it reads a fetched block with
(`decodeDisk = decodeByronBlock`, ouroboros-consensus 82ecba32
`ouroboros-consensus-cardano/src/byron/Ouroboros/Consensus/Byron/Node/Serialisation.hs:53-54`).
Before, they read the keys at any width. A key so written is refused with its site
(`Expected(<site> / Canonical, Bytes, key)`, the block's `ByronChainError.Body`) before the body
proof; a header's keys are read by the same reader. `ByronBodyKeysSuite` puts the bodies of the
cases above through `ByronBody.decode`; `ByronStoredKeysSuite` imports preprod's first three blocks
with the vote's voter so written from a database laid out as the reference's, and the start that
replays them stops with the block's typed refusal (exit code 1, as for any stored block the rules
refuse), while a volatile log holding that block resumes the chain before it and is cut back there.
The blocks of a public network's chain were accepted by the reference, whose decoder reads keys
so; the recorded mainnet and preprod Byron blocks the suites replay still decode.

Dated evidence (2026-12-25): a node refuses a main block whose header's protocol magic differs from the
genesis one (`ByronChainError.ProtocolMagic`, from `ByronRules.update` before its previous-hash and
ordering checks); `EraTransitionSuite` is the evidence for that verdict. The reference node's block
validation does not test the field, so the refusal is an approved Deviation: its row of 2026-12-25 in the
[decisions register](../decisions.md#reference-fidelity) holds the trace of both sides and what was not
traced. The reference's side is read from its source only; no reference node was run.

## Explicitly unchecked or unconfirmed

a stored block that does not decode, a Byron body with such a key among them, stops the start where the reference truncates its database before the block and starts: its ImmutableDB decodes every block of the newest chunk when it opens and truncates the chunk at one that does not decode (ouroboros-consensus 82ecba32, `Ouroboros/Consensus/Storage/ImmutableDB/Impl/Validation.hs:166-170,434-442`, `ImmutableDB/Impl/Parser.hs:95-111`); a block of an older chunk that does not decode when the ledger replays it (`ChainDB/Impl.hs:183-193`, `ImmutableDB/Stream.hs:84-122`, `ImmutableDB/Impl/Iterator.hs:719-757`) ends the node with `DatabaseCorruption` (`Ouroboros/Consensus/Node/Exit.hs:112-134`), and the next start, the clean-shutdown marker removed (`Node/Recovery.hs:127-133`), validates every chunk and truncates there (`Ouroboros/Consensus/Node.hs:515-521`, `ChainDB/Impl/Args.hs:154-167`); its VolatileDB decodes every block when it opens and truncates the file at one that does not decode (`VolatileDB/Impl/Parser.hs:69-108`, `VolatileDB/Impl/State.hs:412-417`), which the resume above matches; this is the recovery caveat every stricter block decoder has had ([#568](https://github.com/KD5UJC-XYZ/scarab/issues/568); recovery is an earlier snapshot or a resync), and the immutable store validates no more than its newest chunk's entries when it opens ([#346](https://github.com/KD5UJC-XYZ/scarab/issues/346), a Deviation in the [decisions register](../decisions.md)); no store holding such a block has been run; no preprod Byron transaction exists, so the UTxO rules are pinned by mainnet blocks (not contiguous, state not replayed); mainnet-scale UTxO memory and snapshot size not measured; the mempool reads current epoch geometry; the forger still takes the epoch history at start-up (restart after the transition on a derived chain); a block fetched from a peer has every output address decoded in full by the transport check (`ByronTransport.check` through `FetchedBlockIntegrity`), before its body proof and ledger admission, as the reference decodes it with the block body; only a path that reaches `ByronLedger.applyTx` without that check would refuse an undecodable output address when the transaction is checked, after the block's own checks and the transactions before it (which production paths do so is not established), where the reference fails to decode the block body (cardano-ledger f649f975, `Cardano/Chain/Block/Body.hs:81-88`, `UTxO/TxPayload.hs:70-71`, `UTxO/TxAux.hs:108-115`, `UTxO/Tx.hs:110-113,216-219`, `Common/Address.hs:172-176`)
