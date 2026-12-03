// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node

import cats.syntax.all.*
import scala.collection.immutable.SortedSet
import xyz.kd5ujc.scarab.consensus.state.{MirrorClock, MirrorState, Placement}
import xyz.kd5ujc.scarab.ledger.{
  Header,
  PosixClock,
  Prepared,
  ProtocolParams,
  SystemStart,
  Tx as FlatTx,
  TxIn,
  TxOut as FlatTxOut
}
import xyz.kd5ujc.scarab.ledger.era.*
import xyz.kd5ujc.scarab.ledger.era.alonzo.AlonzoPParams
import xyz.kd5ujc.scarab.ledger.era.babbage.BabbagePParams
import xyz.kd5ujc.scarab.ledger.era.conway.{ConwayBlockHeader, ConwayPParams}
import xyz.kd5ujc.scarab.ledger.era.rules.{AlonzoBlockRun, BabbageBlockRun}
import xyz.kd5ujc.scarab.ledger.rules.{EraLedger, EraNes, PreConway, ShelleyBbody}
import xyz.kd5ujc.scarab.ledger.state.{
  Alonzo,
  Babbage,
  Conway,
  EraTag,
  NewEpochState,
  ShelleyBasedEra
}

/** The scripts of a queued block as [[ScriptsAhead]] speculates them on the selected chain at the
  * worker's tip, `state`: by the era of the tip's ledger state, which must be the block's (a block
  * that enters another era is not speculated), with the tip's parameters and its era history at the
  * block's slot, as the rules take them for a block applied on that state (`MirrorRules.shelley`).
  * An Alonzo, Babbage or Conway block has its requests collected as its era's rules collect them
  * (`collectPlutusScriptsWithContext`), through the clock its era's LEDGERS annotates through
  * (Alonzo's extended from the block's slot, `AlonzoBlockRun.clockOf`, #85); a block of an earlier
  * era as the flat rules collect them ([[ScriptsAhead.flat]]). Byron and Dijkstra blocks, and a
  * block that does not decode or whose redeemers declare more units than the block may hold, are
  * not speculated.
  */
private[scarab] object ScriptsAheadEras:
  def scripts(
      start: SystemStart,
      placement: Placement,
      state: MirrorState,
      header: Header.Shelley,
      raw: xyz.kd5ujc.scarab.codec.Bytes
  ): Option[ScriptsAhead.Scripts] =
    xyz.kd5ujc.scarab.consensus.state.MirrorStep.nesOf(state).flatMap {
      case i: EraNes.InEra[e] if EraNes.eraOf(i.era) == header.era =>
        val horizon = MirrorClock.horizon(state, placement, header.era, header.slot)
        Prepared.decode(raw, state.ext.layout.stateLayout).flatMap { prepared =>
          (i.era, prepared) match
            case (ShelleyBasedEra.SAlonzo, Prepared.Alonzo(read)) =>
              era[Alonzo, TPraosBlockHeader](
                AlonzoBlockRun.clockOf(header.slot, start, horizon),
                i.nes,
                read.envelope,
                read.block.toOption,
                p => AlonzoPParams.fromStored(p).map(PParams[Alonzo](_))
              )
            case (ShelleyBasedEra.SBabbage, Prepared.Babbage(read)) =>
              era[Babbage, PraosBlockHeader](
                BabbageBlockRun.clockOf(header.slot, start, horizon),
                i.nes,
                read.envelope,
                read.block.toOption,
                p => BabbagePParams.fromStored(p).map(PParams[Babbage](_))
              )
            case (ShelleyBasedEra.SConway, Prepared.Conway(read)) =>
              era[Conway, ConwayBlockHeader](
                MirrorClock.conway(start, state, placement, header.slot),
                i.nes,
                read.envelope,
                read.block.toOption,
                p => ConwayPParams.fromStored(p).map(PParams[Conway](_))
              )
            // Shelley, Allegra and Mary, by the flat rules, which collect no script: what their
            // blocks create, for the blocks after them
            case (era, Prepared.Flat(_, decoded)) =>
              PreConway.of(era).flatMap { pre =>
                given PreConway[e] = pre
                given ShelleyBasedEra[e] = era
                decoded.sequence.toOption.flatMap { txs =>
                  val pp = pre.curPParams.get(i.nes.es.ls.utxo)
                  Option.when(ShelleyBbody.exUnitsExceeded[e](pp, txs).isEmpty) {
                    val clock = MirrorClock.of(start, state, placement, header.era, header.slot)
                    val scripted = txs.filter(_.witnesses.redeemers.nonEmpty)
                    ScriptsAhead.Scripts(
                      scripted.size,
                      txs.foldLeft(Map.empty[TxIn, FlatTxOut])(_ ++ ScriptsAhead.created(_)),
                      reads(scripted),
                      pp.maxBlockExUnits,
                      outputs =>
                        ScriptsAhead.flat[e](scripted, pp, slot => clock.posix(slot), outputs)
                    )
                  }
                }
              }
            case _ => None
        }
      case _ => None
    }

  /** What transactions with redeemers read: their inputs and reference inputs. */
  private def reads(scripted: Vector[FlatTx]): SortedSet[TxIn] =
    SortedSet.from(scripted.iterator.flatMap(t => t.body.inputs ++ t.body.referenceInputs))

  /** Whether the units the transactions `txs` declare fit the block's limit of `pp`. */
  private def fits(pp: ProtocolParams, txs: Vector[FlatTx]): Boolean =
    txs
      .foldLeft(xyz.kd5ujc.scarab.plutus.ExUnits.zero)(_ + _.witnesses.totalExUnits)
      .fits(pp.maxBlockExUnits)

  /** A block read into era `E` 's types (`block`, of the block decoder's reading `envelope`),
    * speculated on the era's state `nes` with the clock `clock`: its transactions also read by the
    * flat decoder for what they read and create, each transaction's requests collected by the era's
    * collection, from the outputs read into the era ([[UTxOs.fromStored]]); a valid transaction
    * creates its outputs as the era's rules store them.
    */
  private[scarab] def era[E <: EraTag, H](
      clock: PosixClock,
      nes: NewEpochState[E],
      envelope: xyz.kd5ujc.scarab.ledger.Block.Shelley,
      block: Option[Block[H, E]],
      pparams: ProtocolParams => Either[PParamsError, PParams[E]]
  )(using
      sbe: ShelleyBasedEra[E],
      bb: EraBlockBody[E],
      stored: StoredTxOut[E],
      p: AlonzoEraPParams[E],
      x: AlonzoEraTx[E],
      u: AlonzoEraUTxO[E],
      s: AlonzoEraScript[E],
      c: EraPlutusContext[E],
      needed: ScriptsNeeded[E] =:= AlonzoScriptsNeeded[E]
  ): Option[ScriptsAhead.Scripts] =
    val current = EraLedger.curPParams[E](nes.es.ls.utxo.gov)
    val t = bb.txOf
    given t.bodyOf.Level[TxLevel.Top] = t.bodyOf.top
    for
      b <- block
      flat <- envelope.transactions.traverse(tx => FlatTx.fromBlock(tx, envelope.era).toOption)
      params <- pparams(current).toOption
      txs = bb.txSeqBlockBody(b.blockBody)
      if txs.sizeIs == flat.size && fits(current, flat)
    yield
      val pairs = flat.zip(txs)
      val scripted = pairs.filter(_._1.witnesses.redeemers.nonEmpty)
      val created = pairs.foldLeft(Map.empty[TxIn, FlatTxOut]) { case (made, (f, e)) =>
        if f.isValid then
          made ++ UTxOs
            .txouts[E, TxLevel.Top](t.body[TxLevel.Top](e))(using t.bodyOf, t.bodyOf.top)
            .unUTxO
            .view
            .mapValues(stored.toStored)
        else made ++ ScriptsAhead.created(f)
      }
      val scriptedTxs = scripted.map(_._2)
      ScriptsAhead.Scripts(
        scripted.size,
        created,
        SortedSet.from(scriptedTxs.iterator.flatMap(eraReads[E])),
        current.maxBlockExUnits,
        outputs =>
          scriptedTxs.foldLeft(ScriptsAhead.Collected.empty) { (acc, e) =>
            eraCollection[E](params, slot => clock.posix(slot), e, outputs).fold(
              acc.copy(skipped = acc.skipped + 1)
            ) { collection =>
              acc.copy(
                requests = acc.requests ++ collection.requests,
                collections = acc.collections :+ collection
              )
            }
          }
      )

  /** What LEDGERS reads of the UTxO set for the transaction `e` of era `E` (`ledgersFold`): its
    * spent, collateral and, from Babbage, reference inputs (`allInputs`).
    */
  private[node] def eraReads[E <: EraTag](e: Tx[TxLevel.Top, E])(using
      x: AlonzoEraTx[E]
  ): SortedSet[TxIn] =
    given x.bodyOf.Level[TxLevel.Top] = x.bodyOf.top
    x.bodyOf.allInputs(x.body[TxLevel.Top](e))

  /** The contexts of the scripts of `e`, a transaction of era `E`, collected with the parameters
    * `pp` and the clock `posix` from the outputs `outputs` gives for what LEDGERS reads
    * ([[eraReads]]), read into the era as LEDGERS reads them ([[UTxOs.fromStored]]), and collected
    * from what its annotation collects them from (`mkAlonzoStAnnTx`, `AlonzoStAnnTx.resolve`), here
    * without the runnables of the block's earlier transactions, which the comparison of the scripts
    * used looks through; none where an output is not given or they are not collected.
    */
  private[scarab] def eraCollection[E <: EraTag](
      pp: PParams[E],
      posix: xyz.kd5ujc.scarab.ledger.Phase2.Posix,
      e: Tx[TxLevel.Top, E],
      outputs: TxIn => Option[FlatTxOut]
  )(using
      sbe: ShelleyBasedEra[E],
      stored: StoredTxOut[E],
      p: AlonzoEraPParams[E],
      x: AlonzoEraTx[E],
      u: AlonzoEraUTxO[E],
      s: AlonzoEraScript[E],
      c: EraPlutusContext[E],
      needed: ScriptsNeeded[E] =:= AlonzoScriptsNeeded[E]
  ): Option[ScriptsAhead.Collection] =
    eraReads[E](e).toVector
      .traverse(in => outputs(in).map(in -> _))
      .flatMap(found => UTxOs.fromStored[E](found.toMap).toOption)
      .flatMap(utxo =>
        KeptContexts.of(AlonzoStAnnTx.resolve[E](pp, utxo, Map.empty, e).inputs, posix)
      )
      .map(ScriptsAhead.Collection.Contexts(sbe, _))
