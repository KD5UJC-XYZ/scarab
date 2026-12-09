// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.era.allegra

import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.ledger.ReferenceCorpus
import xyz.kd5ujc.scarab.ledger.era.{DecodedBlock, EraTxError, ShelleyBlockBody}
import xyz.kd5ujc.scarab.ledger.state.{Allegra, Mary}
import xyz.kd5ujc.scarab.protocol.{Era, StateLayout}

/** Helpers for Allegra's and Mary's block body readers and decoder corpus seeds. */
object AllegraMaryTestKit extends munit.Assertions:
  /** Allegra's block body of a decoded block, as the era's reader reads it
    * ([[ShelleyBlockBody.allegraOf]], which only the era's package reaches).
    */
  def allegraBlockBody(
      decoded: DecodedBlock,
      layout: StateLayout
  ): Either[EraTxError, ShelleyBlockBody[Allegra]] =
    ShelleyBlockBody.allegraOf(decoded, layout)

  /** Mary's block body of a decoded block, as the era's reader reads it
    * ([[ShelleyBlockBody.maryOf]], which only the era's package reaches).
    */
  def maryBlockBody(
      decoded: DecodedBlock,
      layout: StateLayout
  ): Either[EraTxError, ShelleyBlockBody[Mary]] =
    ShelleyBlockBody.maryOf(decoded, layout)

  /** The rows of the reference's decoder corpora ([[ReferenceCorpus]], which only the ledger's
    * package reaches) of one era, accepted and refused, by what each is read as.
    */
  final case class ReferenceRows(
      bodies: Vector[Array[Byte]],
      witnesses: Vector[Array[Byte]],
      transactions: Vector[Array[Byte]],
      bodyVerdicts: Map[Bytes, Boolean],
      witnessVerdicts: Map[Bytes, Boolean],
      transactionVerdicts: Map[Bytes, Boolean]
  )

  /** The rows of the reference's decoder corpora at `era`: for the fuzz module's seeds. */
  def referenceRows(era: Era): ReferenceRows =
    val rows = ReferenceCorpus.Corpus.values.toVector.flatMap(c =>
      ReferenceCorpus.load(c).fold(e => fail(s"${c.directory}: $e"), _.filter(_.era == era))
    )
    def of(kind: ReferenceCorpus.Kind) = rows.filter(_.kind == kind)
    def bytesOf(kind: ReferenceCorpus.Kind) = of(kind).map(_.raw.toArray)
    def verdictsOf(kind: ReferenceCorpus.Kind) = of(kind).map(r => r.raw -> r.accepted).toMap
    ReferenceRows(
      bytesOf(ReferenceCorpus.Kind.Body),
      bytesOf(ReferenceCorpus.Kind.Witnesses),
      bytesOf(ReferenceCorpus.Kind.Transaction),
      verdictsOf(ReferenceCorpus.Kind.Body),
      verdictsOf(ReferenceCorpus.Kind.Witnesses),
      verdictsOf(ReferenceCorpus.Kind.Transaction)
    )
