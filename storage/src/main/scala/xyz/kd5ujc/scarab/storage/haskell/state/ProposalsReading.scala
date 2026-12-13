// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.storage.haskell.state

/** How a family of state codecs reads the governance proposals of a Conway state. */
enum ProposalsReading derives CanEqual:
  /** As the reference reads its own `state` file (`decSharePlusCBOR`, cardano-ledger f649f975,
    * `eras/conway/impl/src/Cardano/Ledger/Conway/Governance/Proposals.hs:401-406`): of two
    * proposals with one id the first is kept, and `mkProposals` rebuilds the store, refusing a
    * proposal that attaches to neither its lineage's root nor an earlier proposal of its lineage
    * ([[xyz.kd5ujc.scarab.ledger.era.Proposals.mkProposals]]).
    */
  case Reference

  /** As a native snapshot wrote them: the proposals in the order written, each one kept, and the
    * store `mkProposals` builds of them under the roots written (`Proposals.hs:338-354`,
    * cardano-ledger f649f975), as Conway's governance state holds its proposals in the era's typed
    * form. The native format is Scarab's own (ADR 0006): a snapshot is not rewritten, as keeping
    * only the first of a repeated id would do, but a store `mkProposals` refuses (an action that
    * attaches to neither its tree's root nor an earlier action of its tree, or an id recorded
    * twice) is refused, which the restore answers by deleting the snapshot.
    */
  case AsWritten
