// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger

import xyz.kd5ujc.scarab.ledger.era.conway.ConwayProposals
import xyz.kd5ujc.scarab.ledger.state.Conway

/** Conway's proposals, which the governance state holds as the era's, from and as the node's flat
  * record of them, for the suites that state proposals flat: [[typed]] reads a record as
  * `mkProposals` does ([[ConwayProposals.fromStored]]), and [[stored]] gives the record back
  * ([[ConwayProposals.toStored]]).
  */
object StoredProposals:
  /** `record` as Conway's proposals; a record that does not read fails the suite. */
  def typed(record: Proposals): era.Proposals[Conway] =
    ConwayProposals
      .fromStored(record)
      .fold(e => throw AssertionError(s"the proposals do not read: $e"), identity)

  /** The actions `actions` over the roots `roots`, as Conway's proposals ([[typed]]). */
  def typed(actions: Vector[GovActionState], roots: PrevIds = PrevIds()): era.Proposals[Conway] =
    typed(Proposals(actions, roots))

  /** No proposal over the roots `roots`. */
  def empty(roots: PrevIds = PrevIds()): era.Proposals[Conway] =
    era.Proposals.empty[Conway](ConwayProposals.roots(roots))

  extension (ps: era.Proposals[Conway])
    /** The node's flat record of `ps`. */
    def stored: Proposals = ConwayProposals.toStored(ps)
