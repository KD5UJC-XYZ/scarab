// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.storage.haskell.state

import xyz.kd5ujc.scarab.ledger.{Proposals, StoredProposals}
import xyz.kd5ujc.scarab.ledger.era.conway.ConwayProposals
import xyz.kd5ujc.scarab.ledger.state.ProtVer
import xyz.kd5ujc.scarab.models.runtime.Codec

import Wire.imap

/** The node's flat record of Conway's proposals ([[ConwayProposals.toStored]]), read and written by
  * Conway's codec of them as the reference reads its `state` file
  * ([[HaskellStateCodecs.conwayProposals]]): for the suites that compare a reference file's
  * proposals as the flat record.
  */
object StoredProposalsCodec:
  given storedProposals(using ProtVer): Codec[Proposals] =
    HaskellStateCodecs.conwayProposals.imap(ConwayProposals.toStored)(StoredProposals.typed)
