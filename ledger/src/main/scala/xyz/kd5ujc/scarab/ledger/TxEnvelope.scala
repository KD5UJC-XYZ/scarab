// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger

import cats.syntax.all.*
import xyz.kd5ujc.scarab.codec.{Bytes, Cbor, Node, Value}
import xyz.kd5ujc.scarab.crypto.Blake2b
import xyz.kd5ujc.scarab.ledger.era.EraTxError
import xyz.kd5ujc.scarab.ledger.era.dijkstra.DijkstraTx
import xyz.kd5ujc.scarab.protocol.{Era, ReferenceBuild}

/** Whole-transaction envelope splitter and Alonzo+ serializer: extracts `Block.Transaction` parts
  * from a wire CBOR node without coupling callers to any flat transaction AST, and writes the
  * 4-element Alonzo+ envelope `[body, witnesses, is_valid, auxiliary_data / nil]`.
  */
object TxEnvelope:
  /** The parts of a whole transaction `node` of `era`, each as its original bytes, with the
    * validity flag it is read with. A whole transaction is reached through submission only: a block
    * holds its transactions' parts apart.
    *
    * Before Alonzo it is the `RecD` record `ShelleyTx` of the body, the witness set and the
    * auxiliary data or null (`eras/shelley/impl/src/Cardano/Ledger/Shelley/Tx.hs:184-192`,
    * cardano-ledger f649f975): a definite list of three items, or the detached record of them
    * ([[CborRead.record]]); a non-empty indefinite list is refused (#688). From Alonzo it is
    * `decodeRecordNamed "AlonzoTx"` (`eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Tx.hs:532-553`),
    * definite or indefinite: the third item is the validity flag when it is a boolean, the list
    * then holding four items, and otherwise the auxiliary data or null of a valid transaction of
    * three (#699). In Dijkstra it is `decodeDijkstraTopTx`, read whole by `build` 's Dijkstra
    * decoder ([[era.dijkstra.DijkstraTx.submittedFor]]), whose refusal is the decoder's error; a
    * value its own bounds rule out is no refusal of the bytes, and the parts are its items'.
    */
  def parts(
      node: Node,
      era: Era,
      build: ReferenceBuild
  ): Either[LedgerDecodeError, Block.Transaction] =
    era match
      // the mempool form of Dijkstra, decoded whole: the flag, if given, must be `true`
      case Era.Dijkstra =>
        DijkstraTx.submittedFor(build)(node) match
          case Right(t) =>
            Right(Block.Transaction(t.body.raw, t.wits.raw, t.auxData.map(_.raw), true))
          case Left(EraTxError.Decode(e)) => Left(e)
          case Left(
                EraTxError.NotInEra(_) | EraTxError.NoDelegatee | EraTxError.Vocab(_) |
                EraTxError.PParams(_) | EraTxError.ScriptsReadAgain | EraTxError.OtherLevel |
                EraTxError.WitnessDataReadAgain | EraTxError.StoredOutputDiffers |
                EraTxError.TranslationReadBack(_)
              ) =>
            split(node, era)
      case Era.Byron | Era.Shelley | Era.Allegra | Era.Mary | Era.Alonzo | Era.Babbage |
          Era.Conway =>
        split(node, era)

  private def split(node: Node, era: Era): Either[LedgerDecodeError, Block.Transaction] =
    def transaction(body: Node, witnesses: Node, aux: Node, valid: Boolean) =
      val auxBytes = Option.unless(CborRead.isNull(aux.value))(aux.original)
      Block.Transaction(body.original, witnesses.original, auxBytes, valid)
    def length(expected: Int, actual: Int): Either[LedgerDecodeError, Block.Transaction] =
      Left(LedgerDecodeError.ArrayLength(DecodeField.Transaction, expected, actual))
    if era.ordinal < Era.Alonzo.ordinal then
      CborRead.record(node, 3, DecodeField.Transaction).flatMap {
        case Vector(body, witnesses, aux) => Right(transaction(body, witnesses, aux, true))
        case xs                           => length(3, xs.size)
      }
    else
      def at(xs: Vector[Node], i: Int, site: DecodeField, shape: LedgerDecodeError.Shape) =
        xs.lift(i)
          .toRight(
            if node.isIndefinite then LedgerDecodeError.Expected(site, shape, Value.Simple(31))
            else LedgerDecodeError.Syntax(Cbor.Error.UnexpectedEnd)
          )
      CborRead.array(node, DecodeField.Transaction).flatMap { xs =>
        for
          body <- at(xs, 0, DecodeField.TransactionBody, LedgerDecodeError.Shape.Map)
          witnesses <- at(xs, 1, DecodeField.WitnessSet, LedgerDecodeError.Shape.Map)
          flag = xs.lift(2).map(_.value).collect { case Value.Bool(v) => v }
          expected = if flag.isDefined then 4 else 3
          aux <- at(xs, expected - 1, DecodeField.AuxiliaryData, LedgerDecodeError.Shape.ArrayOrMap)
          _ <- Either.cond(
            xs.sizeIs == expected,
            (),
            if node.isIndefinite then LedgerDecodeError.IndefiniteLength(DecodeField.Transaction)
            else LedgerDecodeError.ArrayLength(DecodeField.Transaction, expected, xs.size)
          )
        yield transaction(body, witnesses, aux, flag.getOrElse(true))
      }

  /** Decodes a whole transaction node of `era`: before Alonzo (`ShelleyTx`,
    * `Shelley/Tx.hs:175-194`, cardano-ledger f649f975) via `CborRead.record(node, 3, ...)` before
    * reading the body, witnesses, and optional auxiliary data; from Alonzo onward in wire field
    * order (`body`, `witnesses`, optional phase-two `is_valid` flag, and `auxiliary_data / nil`),
    * checking the record length only after the fields are read (`Alonzo/Tx.hs:538-553`), while
    * preserving the hashed body id whenever the body element was extracted so a downstream
    * projection failure keeps its identity.
    */
  private[scarab] def decodeRecordWithBodyId[B, W, A, T](node: Node, era: Era)(
      readBody: Node => Either[EraTxError, B],
      readWits: Node => Either[EraTxError, W],
      readAux: Node => Either[EraTxError, A]
  )(
      build: (Block.Transaction, B, W, Boolean, Option[A]) => T
  ): Either[(Option[Bytes], EraTxError), T] =
    def readOptionalAux(auxNode: Node, bodyId: => Option[Bytes]) =
      if CborRead.isNull(auxNode.value) then Right(None)
      else readAux(auxNode).map(Some(_)).leftMap(e => (bodyId, e))
    if era.ordinal < Era.Alonzo.ordinal then
      CborRead
        .record(node, 3, DecodeField.Transaction)
        .leftMap(e => (None, EraTxError.Decode(e)))
        .flatMap {
          case Vector(bodyNode, wNode, auxNode) =>
            lazy val bodyId = Some(Blake2b.hash256.hash(bodyNode.original))
            for
              b <- readBody(bodyNode).leftMap(e => (bodyId, e))
              w <- readWits(wNode).leftMap(e => (bodyId, e))
              a <- readOptionalAux(auxNode, bodyId)
              parts = Block.Transaction(
                bodyNode.original,
                wNode.original,
                a.map(_ => auxNode.original),
                true
              )
            yield build(parts, b, w, true, a)
          case xs =>
            Left(
              (
                None,
                EraTxError.Decode(
                  LedgerDecodeError.ArrayLength(DecodeField.Transaction, 3, xs.size)
                )
              )
            )
        }
    else
      def refused(id: Option[Bytes], e: LedgerDecodeError) = (id, EraTxError.Decode(e))
      def at(
          xs: Vector[Node],
          i: Int,
          site: DecodeField,
          shape: LedgerDecodeError.Shape,
          id: => Option[Bytes]
      ) =
        xs.lift(i)
          .toRight(
            refused(
              id,
              if node.isIndefinite then LedgerDecodeError.Expected(site, shape, Value.Simple(31))
              else LedgerDecodeError.Syntax(Cbor.Error.UnexpectedEnd)
            )
          )
      CborRead
        .array(node, DecodeField.Transaction)
        .leftMap(e => (None, EraTxError.Decode(e)))
        .flatMap { xs =>
          at(xs, 0, DecodeField.TransactionBody, LedgerDecodeError.Shape.Map, None).flatMap {
            bodyNode =>
              lazy val bodyId = Some(Blake2b.hash256.hash(bodyNode.original))
              for
                b <- readBody(bodyNode).leftMap(e => (bodyId, e))
                witsNode <- at(xs, 1, DecodeField.WitnessSet, LedgerDecodeError.Shape.Map, bodyId)
                w <- readWits(witsNode).leftMap(e => (bodyId, e))
                flag = xs.lift(2).map(_.value).collect { case Value.Bool(v) => v }
                expected = if flag.isDefined then 4 else 3
                auxNode <- at(
                  xs,
                  expected - 1,
                  DecodeField.AuxiliaryData,
                  LedgerDecodeError.Shape.ArrayOrMap,
                  bodyId
                )
                a <- readOptionalAux(auxNode, bodyId)
                _ <- Either.cond(
                  xs.sizeIs == expected,
                  (),
                  refused(
                    bodyId,
                    if node.isIndefinite then
                      LedgerDecodeError.IndefiniteLength(DecodeField.Transaction)
                    else LedgerDecodeError.ArrayLength(DecodeField.Transaction, expected, xs.size)
                  )
                )
                valid = flag.getOrElse(true)
                parts = Block.Transaction(
                  bodyNode.original,
                  witsNode.original,
                  a.map(_ => auxNode.original),
                  valid
                )
              yield build(parts, b, w, valid, a)
          }
        }

  /** The whole transaction `[body, witnesses, is_valid, auxiliary_data / nil]` of Alonzo onward of
    * its parts, each as its original bytes, and the flag: what the reference relays and lists for a
    * transaction it holds. That is `wrapCBORinCBOR toCBOR tx`
    * (`ouroboros-consensus-cardano/src/shelley/Ouroboros/Consensus/Shelley/Ledger/Mempool.hs:256-259`,
    * ouroboros-consensus 82ecba32) of `toCBORForMempoolSubmission`
    * (`eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Tx.hs:489-513`, cardano-ledger f649f975): a
    * definite list of four whose parts keep the bytes they were read from, however the transaction
    * was submitted ([[parts]]). Its size is the one the reference measures (`wireSizeTxF`,
    * `libs/cardano-ledger-core/src/Cardano/Ledger/Core.hs:667-679`).
    */
  def envelope(t: Block.Transaction): Bytes =
    Bytes.fromArray(Array(0x84.toByte)) ++ t.body ++ t.witnesses ++
      Bytes.fromArray(Array((if t.isValid then 0xf5 else 0xf4).toByte)) ++
      t.auxiliaryData.getOrElse(Bytes.fromArray(Array(0xf6.toByte)))
