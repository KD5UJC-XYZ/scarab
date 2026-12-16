// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger

import cats.syntax.all.*
import munit.FunSuite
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
  * with no witnesses and no auxiliary data, a whole transaction split into its parts.
  */
class BlockTxVerdictSuite extends FunSuite:
  private val eras =
    Vector(Era.Shelley, Era.Allegra, Era.Mary, Era.Alonzo, Era.Babbage, Era.Conway)

  private val rows: Vector[Case] =
    Corpus.values.toVector
      .flatTraverse(ReferenceCorpus.load)
      .fold(e => fail(e.toString), identity)
      .filter(r => eras.contains(r.era) && r.kind != Kind.Witnesses)

  private val noWitnesses = Bytes.fromArray(Array(0xa0.toByte))

  /** The row as a block holds it; none for a whole transaction whose envelope does not split. */
  private def transaction(row: Case): Option[Block.Transaction] = row.kind match
    case Kind.Body => Some(Block.Transaction(row.raw, noWitnesses, None, true))
    case Kind.Transaction =>
      DetachedRecords
        .read(row.raw, Cbor.Limits.Unbounded, DetachedRecords.Shapes.transaction(row.era))(
          LedgerDecodeError.Syntax(_)
        )(TxEnvelope.parts(_, row.era))
        .toOption
    case Kind.Witnesses => None

  test("the corpora hold, in every era, a row the reference accepts that is read whole") {
    eras.foreach { era =>
      val read = rows
        .filter(r => r.era == era && r.accepted)
        .flatMap(transaction)
        .filter(BlockTransport.decodeEraTx(_, era, StateLayout.Node11_1).isRight)
      assert(read.nonEmpty, s"$era: no row the reference accepts is read")
    }
  }

  for era <- eras do
    test(s"$era: no row of the reference's corpora is withheld without a verdict") {
      val withheld =
        for
          row <- rows.filter(_.era == era)
          t <- transaction(row).toVector
          layout <- StateLayout.values.toVector
          cause <- BlockTransport.decodeEraTx(t, era, layout).swap.toOption.toVector
          if EraTxError.isProjection(cause)
        yield
          val verdict = if row.accepted then "accepts" else "refuses"
          s"${row.id} (${row.name}; the reference $verdict it) in $layout: $cause"
      assertEquals(withheld, Vector.empty[String], s"$era: rows withheld without a verdict")
    }
