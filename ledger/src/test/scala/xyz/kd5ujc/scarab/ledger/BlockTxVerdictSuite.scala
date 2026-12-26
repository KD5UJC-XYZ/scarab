// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger

import cats.syntax.all.*
import munit.FunSuite
import xyz.kd5ujc.scarab.ledger.EraDefaultReaders.*
import xyz.kd5ujc.scarab.codec.{Bytes, Cbor}
import xyz.kd5ujc.scarab.ledger.era.EraTxError
import xyz.kd5ujc.scarab.protocol.{Era, StateLayout}

import ReferenceCorpus.{Case, Corpus, Kind}

/** The block decoder refuses a block's transaction only with a verdict (#1733): the era's decoder
  * ([[BlockTransport.decodeEraTx]]) refuses it as the decoder's ([[EraTxError.Decode]]) or as
  * outside the era ([[EraTxError.NotInEra]]), never by a projection of the node's own
  * ([[EraTxError.isProjection]]), which lets the block through transport and withholds it without a
  * verdict when it is applied. Every body and whole transaction of the reference's recorded corpora
  * (`fixtures/reference`, each with what the unchanged released decoders of cardano-ledger f649f975
  * did with it), of either verdict, is read as a block holds it in every [[StateLayout]]: a body
  * with no witnesses and no auxiliary data, a whole transaction split into its parts as the node
  * splits a submitted one (every era's envelope, and detached records in every era).
  */
class BlockTxVerdictSuite extends FunSuite:
  private val eras =
    Vector(Era.Shelley, Era.Allegra, Era.Mary, Era.Alonzo, Era.Babbage, Era.Conway)

  private val noWitnesses = Bytes.fromArray(Array(0xa0.toByte))

  private def split(row: Case): Either[LedgerDecodeError, Block.Transaction] =
    DetachedRecords
      .read(row.raw, Cbor.Limits.Unbounded, DetachedRecords.Shapes.transaction(row.era))(
        LedgerDecodeError.Syntax(_)
      )(TxEnvelope.parts(_, row.era))

  /** Each body and whole transaction of the eras, with the transaction a block holds it as. */
  private val rows: Vector[(Case, Either[LedgerDecodeError, Block.Transaction])] =
    Corpus.values.toVector
      .flatTraverse(ReferenceCorpus.load)
      .fold(e => fail(e.toString), identity)
      .filter(r => eras.contains(r.era))
      .flatMap(r =>
        r.kind match
          case Kind.Body => Some(r -> Right(Block.Transaction(r.raw, noWitnesses, None, true)))
          case Kind.Transaction => Some(r -> split(r))
          case Kind.Witnesses   => None
      )

  test("every whole transaction of the corpora splits into the parts a block holds") {
    val whole = rows.filter(_._1.kind == Kind.Transaction)
    assert(whole.nonEmpty, "the corpora hold no whole transaction")
    val unsplit = whole.flatMap((r, t) => t.swap.toOption.map(e => s"${r.id} (${r.era}): $e"))
    assertEquals(unsplit, Vector.empty[String], "whole transactions that do not split")
  }

  for era <- eras; layout <- StateLayout.values do
    test(s"$era in $layout: a body and a whole transaction the reference accepts are read") {
      def read(kind: Kind) = rows
        .filter((r, _) => r.era == era && r.kind == kind && r.accepted)
        .flatMap(_._2.toOption)
        .filter(BlockTransport.decodeEraTx(_, era, layout).isRight)
      assert(read(Kind.Body).nonEmpty, s"$era in $layout: no body the reference accepts is read")
      // the corpora hold no whole Shelley transaction
      if era != Era.Shelley then
        assert(
          read(Kind.Transaction).nonEmpty,
          s"$era in $layout: no whole transaction the reference accepts is read"
        )
    }

  for era <- eras do
    test(s"$era: no row of the reference's corpora is withheld without a verdict") {
      val withheld =
        for
          (row, split) <- rows.filter(_._1.era == era)
          t <- split.toOption.toVector
          layout <- StateLayout.values.toVector
          cause <- BlockTransport.decodeEraTx(t, era, layout).swap.toOption.toVector
          if EraTxError.isProjection(cause)
        yield
          val verdict = if row.accepted then "accepts" else "refuses"
          s"${row.id} (${row.name}; the reference $verdict it) in $layout: $cause"
      assertEquals(withheld, Vector.empty[String], s"$era: rows withheld without a verdict")
    }
