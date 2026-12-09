// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node

import scala.collection.immutable.SortedSet
import cats.syntax.all.*
import xyz.kd5ujc.scarab.consensus.state.{MirrorClock, MirrorState, Placement}
import xyz.kd5ujc.scarab.ledger.{
  Header,
  PosixClock,
  Prepared,
  ProtocolParams,
  SystemStart,
  TxIn,
  TxOut as FlatTxOut
}
import xyz.kd5ujc.scarab.ledger.era.*
import xyz.kd5ujc.scarab.ledger.era.alonzo.AlonzoPParams
import xyz.kd5ujc.scarab.ledger.era.babbage.BabbagePParams
import xyz.kd5ujc.scarab.ledger.era.conway.{ConwayBlockHeader, ConwayPParams}
import xyz.kd5ujc.scarab.ledger.era.rules.{AlonzoBlockRun, BabbageBlockRun}
import xyz.kd5ujc.scarab.ledger.rules.{EraLedger, EraNes}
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
  * (Alonzo's extended from the block's slot, `AlonzoBlockRun.clockOf`, #85). Shelley, Allegra and
  * Mary blocks run no Plutus script, so none is speculated: what such a block creates would matter
  * only to a later queued block of an era with scripts on a tip of the same era, and a tip of
  * Shelley, Allegra or Mary speculates no block of another era. Byron and Dijkstra blocks, and a
  * block that does not decode or whose redeemers declare more units than the block may hold, are
  * not speculated either.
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
      case i: EraNes.InEra[e] if EraNes.eraOf(i.era) == header.era && scripted(header.era) =>
        val horizon = MirrorClock.horizon(state, placement, header.era, header.slot)
        Prepared.decode(raw, state.ext.layout.stateLayout).flatMap { prepared =>
          (i.era, prepared) match
            case (ShelleyBasedEra.SAlonzo, Prepared.Alonzo(read)) =>
              era[Alonzo, TPraosBlockHeader](
                AlonzoBlockRun.clockOf(header.slot, start, horizon),
                i.nes,
                read.block.toOption,
                p => AlonzoPParams.fromStored(p).map(PParams[Alonzo](_)),
                _ => None
              )
            case (ShelleyBasedEra.SBabbage, Prepared.Babbage(read)) =>
              era[Babbage, PraosBlockHeader](
                BabbageBlockRun.clockOf(header.slot, start, horizon),
                i.nes,
                read.block.toOption,
                p => BabbagePParams.fromStored(p).map(PParams[Babbage](_)),
                b => EraTxBody.babbage.collateralReturn(b)
              )
            case (ShelleyBasedEra.SConway, Prepared.Conway(read)) =>
              era[Conway, ConwayBlockHeader](
                MirrorClock.conway(start, state, placement, header.slot),
                i.nes,
                read.block.toOption,
                p => ConwayPParams.fromStored(p).map(PParams[Conway](_)),
                b => EraTxBody.conway.collateralReturn(b)
              )
            // Shelley, Allegra and Mary run no Plutus script; a block the era's types refuse is not
            // speculated
            case _ => None
        }
      case _ => None
    }

  /** Whether a block of `era` can hold a script this speculates: Alonzo's, Babbage's and Conway's.
    * Shelley, Allegra and Mary run no Plutus script, and a Dijkstra block is not speculated, so
    * their blocks are not decoded here.
    */
  private def scripted(era: xyz.kd5ujc.scarab.protocol.Era): Boolean = era match
    case xyz.kd5ujc.scarab.protocol.Era.Alonzo | xyz.kd5ujc.scarab.protocol.Era.Babbage |
        xyz.kd5ujc.scarab.protocol.Era.Conway =>
      true
    case xyz.kd5ujc.scarab.protocol.Era.Byron | xyz.kd5ujc.scarab.protocol.Era.Shelley |
        xyz.kd5ujc.scarab.protocol.Era.Allegra | xyz.kd5ujc.scarab.protocol.Era.Mary |
        xyz.kd5ujc.scarab.protocol.Era.Dijkstra =>
      false

  /** Whether the units the transactions `txs` declare fit the block's limit of `pp`. */
  private def fits[E <: EraTag](pp: ProtocolParams, txs: Vector[Tx[TxLevel.Top, E]])(using
      x: AlonzoEraTx[E]
  ): Boolean =
    given x.bodyOf.Level[TxLevel.Top] = x.bodyOf.top
    txs
      .foldLeft(xyz.kd5ujc.scarab.plutus.ExUnits.zero)(_ + x.getTotalExUnits[TxLevel.Top](_))
      .fits(pp.maxBlockExUnits)

  /** A block read into era `E` 's types (`block`), speculated on the era's state `nes` with the
    * clock `clock`: each transaction's requests collected by the era's collection, from the outputs
    * read into the era ([[UTxOs.fromStored]]); a valid transaction creates its outputs as the era's
    * rules store them, an invalid one its collateral return (if any).
    */
  private[scarab] def era[E <: EraTag, H](
      clock: PosixClock,
      nes: NewEpochState[E],
      block: Option[Block[H, E]],
      pparams: ProtocolParams => Either[PParamsError, PParams[E]],
      collReturn: TxBody[TxLevel.Top, E] => Option[TxOut[E]]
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
    given x.bodyOf.Level[TxLevel.Top] = x.bodyOf.top
    for
      b <- block
      params <- pparams(current).toOption
      txs = bb.txSeqBlockBody(b.blockBody)
      if fits(current, txs)
    yield
      val scriptedTxs =
        txs.filter(e => x.witsOf.rdmrsTxWits(x.wits[TxLevel.Top](e)).entries.nonEmpty)
      val created = txs.foldLeft(Map.empty[TxIn, FlatTxOut]) { (made, e) =>
        val body = x.body[TxLevel.Top](e)
        if x.isValid(e) == IsPhase2Valid.Phase2Valid then
          made ++ UTxOs
            .txouts[E, TxLevel.Top](body)(using x.bodyOf, x.bodyOf.top)
            .unUTxO
            .view
            .mapValues(stored.toStored)
        else
          val id = x.bodyOf.id[TxLevel.Top](body)
          val outputs = x.bodyOf.outputs[TxLevel.Top](body).size
          made ++ TxIn
            .collOuts(id, outputs, collReturn(body))
            .map((in, out) => in -> stored.toStored(out))
      }
      ScriptsAhead.Scripts(
        scriptedTxs.size,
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
