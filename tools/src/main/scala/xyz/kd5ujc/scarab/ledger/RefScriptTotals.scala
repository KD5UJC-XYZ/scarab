// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger

import cats.syntax.all.*
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.ledger.era.{
  AlonzoBlock,
  AlonzoBlockError,
  AlonzoEraTx,
  BabbageEraTxBody,
  DecodedBlock,
  EraBlockBody,
  EraTx,
  EraTxBody,
  IsPhase2Valid,
  Language,
  Plutus,
  PlutusLanguage as LanguageOf,
  Script,
  Tx,
  TxLevel,
  UTxOs
}
import xyz.kd5ujc.scarab.ledger.era.conway.{ConwayBlock, ConwayBlockError}
import xyz.kd5ujc.scarab.ledger.era.rules.BabbageUtxo
import xyz.kd5ujc.scarab.ledger.state.{Alonzo, Babbage, Conway, EraTag}
import xyz.kd5ujc.scarab.plutus.PlutusLanguage
import xyz.kd5ujc.scarab.protocol.{Era, StateLayout}
import xyz.kd5ujc.scarab.uplc.{Availability, PlutusRelease, ProtocolMajor}
import xyz.kd5ujc.scarab.uplc.flat.{FlatError, ScriptDecodeError, SerialisedScript}

/** The bytes of the reference scripts a block's transactions name, as the two rules that hold a
  * block to `maxRefScriptSizePerBlock` count them (#1979), from no more of the UTxO set than the
  * sizes of the reference scripts its outputs carry.
  */
object RefScriptTotals:
  /** What the two rules read of a transaction: the outputs it names (the union of its spent and its
    * reference inputs, `txNonDistinctRefScriptsSize`, `Conway/UTxO.hs:161-170`, cardano-ledger
    * f649f975), the outputs it removes and the sizes of the reference scripts of those it creates:
    * its inputs and its outputs if it is flagged valid, else its collateral and its collateral
    * return (`updateUTxOState`, `Babbage/Rules/Utxo.hs:449-486`, cardano-ledger f649f975).
    */
  final case class TxScripts(names: Set[TxIn], removes: Set[TxIn], creates: Map[TxIn, Long])

  /** A script of a ledger language, as the ledger holds it. */
  final case class PlutusBytes(language: PlutusLanguage, script: Bytes)

  /** A block of an era that has Plutus scripts: what each transaction does to the reference scripts
    * in order (nothing before Babbage, which has none), and the Plutus scripts it carries in its
    * witnesses, its auxiliary data and all its outputs, those that never enter the UTxO set too:
    * the ledger holds every one of them to the decoder (`allSizedOutputsTxBodyF`,
    * `Babbage/Rules/Utxow.hs:256-265`, cardano-ledger 89d02d31).
    */
  final case class BlockScripts(era: Era, txs: Vector[TxScripts], plutus: Set[PlutusBytes])

  /** A block read: its number, but for a Byron block's, and its scripts if its era has Plutus's. */
  final case class BlockRead(number: Option[BigInt], scripts: Option[BlockScripts])

  enum Fault:
    case Decode(cause: ChainError)
    case ReadAlonzo(cause: AlonzoBlockError)
    case ReadConway(cause: ConwayBlockError)
    case BeyondConway

    /** The block decoder and the era's reader name two eras for one block. */
    case OtherEra(era: Era)

  /** The size of the reference script of each unspent output that carries one. */
  type Live = Map[TxIn, Long]

  /** A block's two totals: against the UTxO set before the block, as `totalRefScriptSizeInBlock`
    * counts up to protocol version 10 (`Conway/Rules/Bbody.hs:357-370`, cardano-ledger f649f975),
    * and against the set each transaction is applied to, as `conwayLedgersTransition` counts at
    * every version (`Conway/Rules/Ledgers.hs:193-234`, cardano-ledger 89d02d31).
    */
  final case class Totals(beforeBlock: Long, asApplied: Long)

  /** The totals of a block of `txs` on `live`, and the reference scripts left after it. */
  def apply(live: Live, txs: Vector[TxScripts]): (Live, Totals) =
    def size(held: Live, tx: TxScripts): Long =
      tx.names.iterator.flatMap(held.get).sum
    txs.foldLeft((live, Totals(0L, 0L))) { case ((held, totals), tx) =>
      (
        held -- tx.removes ++ tx.creates,
        Totals(totals.beforeBlock + size(live, tx), totals.asApplied + size(held, tx))
      )
    }

  /** The block `raw` read by the 11.1 line's decoders. */
  def read(raw: Bytes): Either[Fault, BlockRead] =
    val layout = StateLayout.Node11_1
    DecodedBlock.decode(raw, Header.buildFor(layout)) match
      case Left(ChainError.Decode(_, LedgerDecodeError.ByronBlockUnexpected)) =>
        Right(BlockRead(None, None))
      case Left(cause) => Left(Fault.Decode(cause))
      case Right(Left(other)) =>
        other.era match
          case Era.Byron    => Right(BlockRead(None, None))
          case Era.Dijkstra => Left(Fault.BeyondConway)
          case era          => Left(Fault.OtherEra(era))
      case Right(Right(decoded)) =>
        val scripts: Either[Fault, Option[BlockScripts]] = decoded.block.era match
          case Era.Byron | Era.Shelley | Era.Allegra | Era.Mary => Right(None)
          case Era.Dijkstra                                     => Left(Fault.BeyondConway)
          case Era.Alonzo =>
            AlonzoBlock
              .alonzoOf(decoded, layout)
              .fold(b => Left(Fault.OtherEra(b.era)), _.block.bimap(Fault.ReadAlonzo(_), Some(_)))
              .map(_.map { block =>
                val txs = EraBlockBody.alonzo.txSeqBlockBody(block.blockBody)
                BlockScripts(
                  Era.Alonzo,
                  Vector.empty,
                  txs.iterator.flatMap(carried[Alonzo](_)(using EraTx.alonzo)).toSet
                )
              })
          case Era.Babbage =>
            AlonzoBlock
              .babbageOf(decoded, layout)
              .fold(b => Left(Fault.OtherEra(b.era)), _.block.bimap(Fault.ReadAlonzo(_), Some(_)))
              .map(
                _.map(block =>
                  ofBabbage[Babbage](
                    Era.Babbage,
                    EraBlockBody.babbage.txSeqBlockBody(block.blockBody)
                  )(using EraTx.babbage, EraTxBody.babbage, EraTxBody.babbage.top)
                )
              )
          case Era.Conway =>
            ConwayBlock
              .of(decoded, layout)
              .fold(b => Left(Fault.OtherEra(b.era)), _.block.bimap(Fault.ReadConway(_), Some(_)))
              .map(
                _.map(block =>
                  ofBabbage[Conway](
                    Era.Conway,
                    EraBlockBody.conway.txSeqBlockBody(block.blockBody)
                  )(using EraTx.conway, EraTxBody.conway, EraTxBody.conway.top)
                )
              )
        scripts.map(BlockRead(Some(decoded.block.header.blockNo), _))

  private def ofBabbage[E <: EraTag](era: Era, txs: Vector[Tx[TxLevel.Top, E]])(using
      t: AlonzoEraTx[E],
      b: BabbageEraTxBody[E],
      lb: b.Level[TxLevel.Top]
  ): BlockScripts =
    val o = b.outputsOf
    def created(tx: Tx[TxLevel.Top, E]): Map[TxIn, Script[E]] =
      val body = t.body[TxLevel.Top](tx)(using t.bodyOf.top)
      val outputs = t.isValid(tx) match
        case IsPhase2Valid.Phase2Valid   => UTxOs.txouts[E, TxLevel.Top](body).unUTxO
        case IsPhase2Valid.Phase2Invalid => BabbageUtxo.collOuts[E](body).unUTxO
      outputs.flatMap((in, out) => o.referenceScript(out).map(in -> _))
    val all = txs.map { tx =>
      val body = t.body[TxLevel.Top](tx)(using t.bodyOf.top)
      val spent = b.inputs[TxLevel.Top](body)
      val made = created(tx)
      TxScripts(
        names = Set.from(b.referenceInputs[TxLevel.Top](body) ++ spent),
        removes = t.isValid(tx) match
          case IsPhase2Valid.Phase2Valid   => Set.from(spent)
          case IsPhase2Valid.Phase2Invalid => Set.from(b.collateralInputs(body)),
        creates = made.view.mapValues(o.scripts.originalBytes(_).size.toLong).toMap
      ) -> (carried(tx) ++ b
        .allSizedOutputs[TxLevel.Top](body)
        .flatMap(out => o.referenceScript(out.value).flatMap(plutusOf[E])))
    }
    BlockScripts(era, all.map(_._1), all.iterator.flatMap(_._2).toSet)

  private def plutusOf[E <: EraTag](script: Script[E])(using t: AlonzoEraTx[E]) =
    val s = t.witsOf.scriptsOf
    s.toPlutusScript(script)
      .map(plutus =>
        s.withPlutusScript(plutus)(
          [L <: Language] => (p: Plutus[L], l: LanguageOf[L]) => PlutusBytes(l.language, p.binary)
        )
      )

  /** The Plutus scripts of a transaction's witnesses and auxiliary data. */
  private def carried[E <: EraTag](tx: Tx[TxLevel.Top, E])(using
      t: AlonzoEraTx[E]
  ): Vector[PlutusBytes] =
    given t.bodyOf.Level[TxLevel.Top] = t.bodyOf.top
    val witnessed = t.witsOf
      .scriptTxWits(t.wits[TxLevel.Top](tx))
      .valuesIterator
      .flatMap(plutusOf[E])
      .toVector
    val auxiliary = t
      .auxData[TxLevel.Top](tx)
      .toVector
      .flatMap(t.auxDataOf.plutusScripts(_).toVector)
      .flatMap((language, scripts) => scripts.toVector.map(PlutusBytes(language, _)))
    witnessed ++ auxiliary

  /** What a script is to a decoder with the bounds. */
  enum Verdict derives CanEqual:
    case Reads, ManyTags, ManyFields, Refused

  /** `script` read at version 11, the first at which plutus 1.71 applies the bounds: every builtin
    * and version an earlier protocol has is available there, so a script an earlier one reads is
    * refused there for its bounds or for the bytes after it, which is found last. A script refused
    * there for anything else is refused at every earlier version no later in its bytes, so no
    * decoder reaches a bound in it that lies beyond.
    */
  def verdict(script: PlutusBytes): Verdict =
    SerialisedScript.deserialiseScript(script.language, ProtocolMajor.VanRossem, script.script)(
      using PlutusRelease.Plutus1_71
    ) match
      case Right(_) => Verdict.Reads
      case Left(ScriptDecodeError.Flat(FlatError.Refused(refusal))) =>
        refusal match
          case Availability.Refusal.ConstantTypeTooLarge(_, _, _) => Verdict.ManyTags
          case Availability.Refusal.ConstrTooManyFields(_, _, _)  => Verdict.ManyFields
          case _                                                  => Verdict.Refused
      case Left(_) => Verdict.Refused
