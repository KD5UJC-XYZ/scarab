// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.era.dijkstra

import cats.syntax.all.*
import xyz.kd5ujc.scarab.codec.{Bytes, Cbor, Node, Value}
import xyz.kd5ujc.scarab.crypto.Blake2b
import xyz.kd5ujc.scarab.ledger.{DecodeField, DecodeSite, LedgerDecodeError, Unsigned}
import xyz.kd5ujc.scarab.ledger.Unsigned.Width.W32
import xyz.kd5ujc.scarab.ledger.dijkstra.V12
import xyz.kd5ujc.scarab.ledger.era.{
  AlonzoEraTx,
  AlonzoEraTxAuxData,
  AlonzoEraTxWits,
  BothLevels,
  EraTxAuxData,
  EraTxBody,
  EraTxError,
  EraTxWits,
  IsPhase2Valid,
  OMap,
  PParams,
  SupportedPlutusRunnable,
  TxLevel
}
import xyz.kd5ujc.scarab.ledger.era.conway.ConwayTx
import xyz.kd5ujc.scarab.ledger.state.{Coin, Dijkstra}
import xyz.kd5ujc.scarab.plutus.ExUnits
import xyz.kd5ujc.scarab.protocol.{LeiosTxHash, ReferenceBuild}

/** A Dijkstra transaction of level `L`: `Tx l DijkstraEra` (`data DijkstraTx l era`,
  * `eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Tx.hs:97-110`, cardano-ledger 9df9f98c): its
  * body of that level, witness set and auxiliary data, each Dijkstra's. A top-level transaction
  * ([[DijkstraTx.TopTx]], `DijkstraTx`) also has its phase-two flag; a sub-transaction
  * ([[DijkstraTx.SubTx]], `DijkstraSubTx`) has none. Made only by [[DijkstraTx]]'s decoders.
  */
sealed abstract class DijkstraTx[L <: TxLevel] private[dijkstra] (
    val body: DijkstraTxBody[L],
    val wits: DijkstraTxWits,
    val auxData: Option[DijkstraTxAuxData]
):
  /** The transaction's id, its body's hash. */
  def id: Bytes = body.id

  /** `sizeDijkstraTxF` (`Tx.hs:310-319`, cardano-ledger 9df9f98c): the bytes of the body, the
    * witnesses and the auxiliary data (one byte for none) as they arrived, and one for the list of
    * three that holds them (`toCBORForSizeComputation`, `Tx.hs:297-308`).
    */
  def sizeTxF: Long = 1L + body.raw.size + wits.raw.size + auxData.fold(1L)(_.raw.size.toLong)

object DijkstraTx:
  /** That a value of the era's types was read from bytes by the decoder here, in [[inBlock]],
    * [[submitted]] or [[translate]] (or a witness set's or auxiliary data's decoder through them):
    * only this object makes one, and it keeps it, so a body's level and bytes are the ones it was
    * read with.
    */
  final class FromBytes private[DijkstraTx] ()

  private given FromBytes = FromBytes()

  /** A witness set read from its item in the era's types ([[DijkstraTxWits.read]]). */
  private[dijkstra] def witsOf(
      n: Node,
      build: ReferenceBuild = ReferenceBuild.Leios
  ): Either[EraTxError, DijkstraTxWits] =
    DijkstraTxWits.read(n, build)

  /** Auxiliary data read from its item in the era's types ([[DijkstraTxAuxData.read]]). */
  private[dijkstra] def auxDataOf(
      n: Node,
      build: ReferenceBuild = ReferenceBuild.Leios
  ): Either[EraTxError, DijkstraTxAuxData] =
    DijkstraTxAuxData.read(n, build)

  /** A top-level transaction (`DijkstraTx`, `Tx.hs:98-104`, cardano-ledger 9df9f98c;
    * `MkDijkstraTopTx (MemoBytes (DijkstraTopTxRaw era))`, `Tx.hs:150-165`, cardano-ledger
    * 8261c3ff), carrying the block-format bytes it was decoded from or encoded as (`original`).
    */
  final class TopTx private[DijkstraTx] (
      topBody: DijkstraTxBody[TxLevel.Top],
      topWits: DijkstraTxWits,
      val isValid: IsPhase2Valid,
      topAuxData: Option[DijkstraTxAuxData],
      val original: Bytes
  ) extends DijkstraTx[TxLevel.Top](topBody, topWits, topAuxData):
    // Not a case class: its derived `Mirror` would make one from any fields, whatever its bytes.
    private def fields: Any = (body, wits, isValid, auxData)
    override def equals(that: Any): Boolean = that match
      case o: TopTx => fields == o.fields
      case _        => false
    override def hashCode(): Int = fields.hashCode
    override def toString: String = s"TopTx($fields)"

  /** A sub-transaction (`DijkstraSubTx`, `Tx.hs:105-110`, cardano-ledger 9df9f98c). */
  final class SubTx private[DijkstraTx] (
      subBody: DijkstraTxBody[TxLevel.Sub],
      subWits: DijkstraTxWits,
      subAuxData: Option[DijkstraTxAuxData]
  ) extends DijkstraTx[TxLevel.Sub](subBody, subWits, subAuxData):
    private def fields: Any = (body, wits, auxData)
    override def equals(that: Any): Boolean = that match
      case o: SubTx => fields == o.fields
      case _        => false
    override def hashCode(): Int = fields.hashCode
    override def toString: String = s"SubTx($fields)"

  given [L <: TxLevel]: CanEqual[DijkstraTx[L], DijkstraTx[L]] = CanEqual.derived

  /** `isPhase2ValidDijkstraTxL` (`Tx.hs:279-282`, cardano-ledger 9df9f98c): the phase-two flag, of
    * a top-level transaction only.
    */
  def isValid(tx: DijkstraTx[TxLevel.Top]): IsPhase2Valid = tx match
    case t: TopTx => t.isValid

  private def encodeBlockForm(
      body: DijkstraTxBody[TxLevel.Top],
      wits: DijkstraTxWits,
      isValid: IsPhase2Valid,
      auxData: Option[DijkstraTxAuxData]
  ): Bytes =
    import xyz.kd5ujc.scarab.ledger.HeaderBodyEncoding.{False, Null, True, join, list}
    join(
      Vector(
        list(4),
        body.raw.toArray,
        wits.raw.toArray,
        auxData.fold(Null)(_.raw.toArray),
        isValid match
          case IsPhase2Valid.Phase2Valid   => True
          case IsPhase2Valid.Phase2Invalid => False
      )
    )

  /** `originalBytes` of `SafeToHash (Tx TopTx DijkstraEra)` (`Tx.hs:233-236, 555-558`,
    * cardano-ledger 8261c3ff): the memoized block-format bytes of the transaction.
    */
  def originalBytes(tx: DijkstraTx[TxLevel.Top]): Bytes = tx match
    case t: TopTx => t.original

  /** `hashAnnotated` of `HashAnnotated (Tx TopTx DijkstraEra) EraIndependentTx` (`Tx.hs:163-164,
    * 238-239, 560-561`, cardano-ledger 8261c3ff): Blake2b-256 of [[originalBytes]].
    */
  def hashAnnotated(tx: DijkstraTx[TxLevel.Top]): LeiosTxHash =
    LeiosTxHash.fromBytes(Blake2b.hash256.hash(originalBytes(tx)))

  /** `originalBytesSize32` (`Hashes.hs:481-489`, cardano-ledger 8261c3ff): the length of
    * [[originalBytes]] as a `Word32`.
    */
  def originalBytesSize32(tx: DijkstraTx[TxLevel.Top]): Unsigned[W32] =
    Unsigned.wrapping[W32](BigInt(originalBytes(tx).size))

  /** `toCBORForBlockInclusion` (`Tx.hs:527-533`, cardano-ledger 9df9f98c): `[body, witnesses,
    * auxiliary_data / null, is_valid]`, the body, the witness set and the auxiliary data each
    * written as the bytes it memoizes, the phase-two flag last. The reference keeps no bytes of the
    * whole transaction (`Tx.hs:483-489`): a block and an endorser block hold this encoding
    * (`serializeTxForLeios`), whatever form the transaction arrived in. Of a top-level transaction
    * only, as the reference's is.
    */
  def forBlockInclusion(tx: DijkstraTx[TxLevel.Top]): Bytes =
    tx match
      case t: TopTx => encodeBlockForm(t.body, t.wits, t.isValid, t.auxData)

  /** `decodeDijkstraTopTxInBlock` (`Tx.hs:175-182`, cardano-ledger 9df9f98c): a transaction of a
    * block body, its validity flag last, read from its item straight into Dijkstra's types in one
    * pass, with the build's block decoder's refusals in its order. The node is trusted to be the
    * CBOR parser's, its value the reading of its bytes, as every decoder of the node assumes: a
    * node built by hand (`Node.apply`) can hold a value its bytes are not (#85).
    */
  def inBlock(n: Node): Either[EraTxError, DijkstraTx[TxLevel.Top]] =
    inBlockFor(ReferenceBuild.Leios)(n)

  /** [[inBlock]] for `build`. */
  private[ledger] def inBlockFor(build: ReferenceBuild)(
      n: Node
  ): Either[EraTxError, DijkstraTx[TxLevel.Top]] =
    V12
      .record(n, 4, DecodeField.Transaction)
      .leftMap(EraTxError.Decode(_))
      .flatMap(xs =>
        (
          DijkstraTxBody.readTop(xs(0), subTxFor(build), build),
          DijkstraTxWits.read(xs(1), build),
          nullable(xs(2), build),
          V12.bool(xs(3), DecodeField.IsValid).leftMap(EraTxError.Decode(_))
        ).mapN((body, wits, aux, valid) =>
          TopTx(body, wits, IsPhase2Valid.of(valid), aux, n.original)
        )
      )

  /** `decodeDijkstraTopTx @era False` (`Tx.hs:138-158`, cardano-ledger f649f975): release 11.1
    * block-body transaction without inline `is_valid` flag (validity comes from `invalid_txs`).
    */
  private[ledger] def inRelease11_1Block(n: Node): Either[EraTxError, DijkstraTx[TxLevel.Top]] =
    V12
      .record(n, 3, DecodeField.Transaction)
      .leftMap(EraTxError.Decode(_))
      .flatMap(xs =>
        (
          DijkstraTxBody.readTop(
            xs(0),
            subTxFor(ReferenceBuild.Release11_1),
            ReferenceBuild.Release11_1
          ),
          DijkstraTxWits.read(xs(1), ReferenceBuild.Release11_1),
          nullable(xs(2), ReferenceBuild.Release11_1)
        ).mapN((body, wits, aux) =>
          TopTx(
            body,
            wits,
            IsPhase2Valid.Phase2Valid,
            aux,
            encodeBlockForm(body, wits, IsPhase2Valid.Phase2Valid, aux)
          )
        )
      )

  /** `decodeDijkstraTopTx` (`Tx.hs:152-169`, cardano-ledger 9df9f98c): a transaction as a client or
    * a peer submits it, valid.
    */
  def fromSubmission(
      raw: Bytes,
      build: ReferenceBuild = ReferenceBuild.Leios
  ): Either[EraTxError, DijkstraTx[TxLevel.Top]] =
    Cbor
      .decode(raw, Cbor.Limits.Unbounded)
      .leftMap(e => EraTxError.Decode(LedgerDecodeError.Syntax(e)))
      .flatMap(submittedFor(build))

  /** The mempool form read from its item, already read as CBOR within the reader's own bounds (the
    * node-to-node transaction submission's, `RelayedTransactions`): three items, or four with a
    * boolean third, which must be `true`, before the auxiliary data (`decodeDijkstraTopTx`,
    * `Tx.hs:152-169`, cardano-ledger 9df9f98c).
    */
  def submitted(n: Node): Either[EraTxError, DijkstraTx[TxLevel.Top]] =
    submittedFor(ReferenceBuild.Leios)(n)

  /** [[submitted]] with the body and witness decoders of `build`: the mempool form is the same in
    * every build (`decodeDijkstraTopTx`, `Tx.hs:138-158` at cardano-ledger f649f975, release 11.1,
    * whose `DecCBOR` passes `True` for the flag; `Tx.hs:152-169` at 29a7d656, release 11.2, and at
    * 9df9f98c, Leios), its body and witness set those of the build's ledger. A release build's
    * node-to-node codec reads it: its reference enables every era on the wire
    * (`CardanoNodeToNodeVersion2`, `Cardano/Node.hs:279-292`, ouroboros-consensus 82ecba32).
    */
  def submittedFor(build: ReferenceBuild)(n: Node): Either[EraTxError, DijkstraTx[TxLevel.Top]] =
    submittedFrame(build)(n).flatten

  // The set decoder checks repeated hashes in its annotator (Annotated.hs:257-273 at 048b78d2).
  // For the sub-body's key 24, only the Leios pin checks empty maps and repeated keys there
  // (TxBody.hs:472-475 and Annotated.hs:279-291 at 9df9f98c).
  private[dijkstra] enum Annotations derives CanEqual:
    case InBlock
    case Submitted(build: ReferenceBuild)

    private def deferred(e: LedgerDecodeError): Boolean = this match
      case InBlock => false
      case Submitted(build) =>
        e match
          case LedgerDecodeError.DuplicateElement(
                DecodeField.Datums | DecodeField.NativeScripts | DecodeField.SubTransactions
              ) =>
            true
          case LedgerDecodeError.Empty(DecodeField.RequiredTopLevelGuards) |
              LedgerDecodeError.DuplicateElement(
                DecodeSite.Within(DecodeField.RequiredTopLevelGuards, DecodeSite.Qualifier.Key)
              ) =>
            build match
              case ReferenceBuild.Leios | ReferenceBuild.Release12_0       => true
              case ReferenceBuild.Release11_1 | ReferenceBuild.Release11_2 => false
          case _ => false

    def field[A](
        r: Either[LedgerDecodeError, A]
    ): Either[LedgerDecodeError, Either[LedgerDecodeError, A]] =
      r match
        case Left(e) if deferred(e) => Right(Left(e))
        case other                  => other.map(Right(_))

    def transaction[A](r: Either[EraTxError, A]): Either[EraTxError, Either[EraTxError, A]] =
      r match
        case Left(e @ EraTxError.Decode(cause)) if deferred(cause) => Right(Left(e))
        case other                                                 => other.map(Right(_))

  /** The two results of the submitted transaction reader. The inner result is the reference
    * annotator, which the wire wrapper inspects after checking for leftover bytes.
    */
  def submittedFrame(
      build: ReferenceBuild
  )(n: Node): Either[EraTxError, Either[EraTxError, DijkstraTx[TxLevel.Top]]] =
    val annotations = Annotations.Submitted(build)
    V12.list(n, DecodeField.Transaction).leftMap(EraTxError.Decode(_)).flatMap { xs =>
      val flagged = xs
        .lift(2)
        .exists(_.value match
          case Value.Bool(_) => true
          case _             => false)
      val size = if flagged then 4 else 3
      val lengthError = EraTxError.Decode(
        LedgerDecodeError.ArrayLength(DecodeField.Transaction, size, xs.size)
      )
      def member(i: Int) = xs.lift(i).toRight(lengthError)
      for
        bodyNode <- member(0)
        body <- annotations.transaction(
          DijkstraTxBody.readTop(bodyNode, submittedSub(build), build, annotations)
        )
        witnessNode <- member(1)
        witnesses <- annotations.transaction(
          DijkstraTxWits.read(witnessNode, build, annotations)
        )
        _ <- Either.cond(
          !flagged || xs.lift(2).exists(_.value == Value.Bool(true)),
          (),
          EraTxError.Decode(LedgerDecodeError.InvalidFlagSubmitted)
        )
        auxNode <- member(size - 1)
        aux <- nullable(auxNode, build)
        _ <- Either.cond(xs.sizeIs == size, (), lengthError)
      yield (body, witnesses).mapN((b, w) =>
        TopTx(
          b,
          w,
          IsPhase2Valid.Phase2Valid,
          aux,
          encodeBlockForm(b, w, IsPhase2Valid.Phase2Valid, aux)
        )
      )
    }

  // `decodeNullStrictMaybe` of auxiliary data.
  private def nullable(
      n: Node,
      build: ReferenceBuild
  ): Either[EraTxError, Option[DijkstraTxAuxData]] = n.value match
    case Value.Null => Right(None)
    case _          => DijkstraTxAuxData.read(n, build).map(Some(_))

  /** `DecCBOR (Annotator (DijkstraTx SubTx era))` (`Tx.hs:184-192`, cardano-ledger 9df9f98c):
    * `decodeRecordNamed "DijkstraSubTx" (const 3)` of a body of the sub-transaction level, a
    * witness set and auxiliary data or null, read from the item into Dijkstra's types.
    */
  private def subTx(n: Node): Either[EraTxError, DijkstraTx[TxLevel.Sub]] =
    subTxFor(ReferenceBuild.Leios)(n)

  private def subTxFor(
      build: ReferenceBuild
  )(n: Node): Either[EraTxError, DijkstraTx[TxLevel.Sub]] =
    V12.record(n, 3, DecodeField.SubTransaction).leftMap(EraTxError.Decode(_)).flatMap { xs =>
      for
        body <- DijkstraTxBody.readSub(xs(0), build)
        witnesses <- DijkstraTxWits.read(xs(1), build)
        aux <- nullable(xs(2), build)
      yield SubTx(body, witnesses, aux)
    }

  // The submitted GenTx reads each field before checking the final count. Block decoding keeps
  // its historical record check, covered by DijkstraOnePassSuite's fixed block corpus.
  private def submittedSub(build: ReferenceBuild)(
      n: Node
  ): Either[EraTxError, DijkstraTx[TxLevel.Sub]] =
    val annotations = Annotations.Submitted(build)
    V12.list(n, DecodeField.SubTransaction).leftMap(EraTxError.Decode(_)).flatMap { xs =>
      val lengthError =
        EraTxError.Decode(LedgerDecodeError.ArrayLength(DecodeField.SubTransaction, 3, xs.size))
      def member(i: Int) = xs.lift(i).toRight(lengthError)
      for
        bodyNode <- member(0)
        body <- annotations.transaction(DijkstraTxBody.readSub(bodyNode, build, annotations))
        witnessNode <- member(1)
        witnesses <- annotations.transaction(
          DijkstraTxWits.read(witnessNode, build, annotations)
        )
        auxNode <- member(2)
        aux <- nullable(auxNode, build)
        _ <- Either.cond(xs.sizeIs == 3, (), lengthError)
        checkedBody <- body
        checkedWitnesses <- witnesses
      yield SubTx(checkedBody, checkedWitnesses, aux)
    }

  /** The setter of `isPhase2ValidTxL` (`isPhase2ValidDijkstraTxL`, `Tx.hs:279-283`, cardano-ledger
    * 9df9f98c): the top-level transaction with its phase-two flag set to `isValid`, its body,
    * witnesses and auxiliary data as they are, which the flag is not part of. The mempool sets it
    * on a transaction from a peer (`tx & isPhase2ValidTxL .~ Phase2Valid`, and `Phase2Invalid` when
    * only the flag is refused, `applyAlonzoBasedTx`, ouroboros-consensus 2416493b
    * `ouroboros-consensus-cardano/src/shelley/Ouroboros/Consensus/Shelley/Eras.hs:291-342`).
    */
  def withIsValid(tx: DijkstraTx[TxLevel.Top], isValid: IsPhase2Valid): DijkstraTx[TxLevel.Top] =
    tx match
      case t: TopTx =>
        TopTx(
          t.body,
          t.wits,
          isValid,
          t.auxData,
          encodeBlockForm(t.body, t.wits, isValid, t.auxData)
        )

  /** `TranslateEra DijkstraEra (Tx TopTx)` (`eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/
    * Translation.hs:53-68`, cardano-ledger 9df9f98c): the body, the witness set and the auxiliary
    * data of a Conway transaction, in that order, each written as Conway memoized it (`toCBOR` of a
    * memoized part is the bytes it was read from) and read whole at Dijkstra's lowest version
    * (`translateEraThroughCBOR`,
    * `libs/cardano-ledger-core/src/Cardano/Ledger/Core/Translation.hs:115-123`, the same at
    * cardano-ledger f649f975 and 9df9f98c), the phase-two flag kept. The first part refused is
    * named, as the label each read is given names it. Each part keeps its bytes, so the id is
    * Conway's.
    *
    * Nothing calls it. cardano-node 11.1 injects a Conway transaction into Dijkstra with it
    * (`hardForkInjectTxs`, `Cardano/CanHardFork.hs:182, 221-222`, through
    * `translateTxConwayToDijkstraWrapper`, `:851-858`, and
    * `translateValidatedTxConwayToDijkstraWrapper`, `:860-868`, ouroboros-consensus 82ecba329), but
    * Scarab's 11.1 build never enters Dijkstra; 11.2 and the Leios build decode the transaction
    * again instead (`rematchValidatedTxs` and `matchTx`, `InjectTxs.hs:75, 164, 177, 215`,
    * ouroboros-consensus 808e4005 and d91b3557), the node's `EraInjection.Redecode`.
    */
  def translate(conway: ConwayTx): Either[DijkstraTxTranslationError, DijkstraTx[TxLevel.Top]] =
    for
      body <- throughCbor(DijkstraTxPart.TxBody, conway.body.raw)(DijkstraTxBody.readTop(_, subTx))
      wits <- throughCbor(DijkstraTxPart.TxWits, conway.wits.raw)(DijkstraTxWits.decode)
      aux <- conway.auxData.traverse(a =>
        throughCbor(DijkstraTxPart.TxAuxData, a.raw)(DijkstraTxAuxData.decode)
      )
    yield TopTx(
      body,
      wits,
      conway.isValid,
      aux,
      encodeBlockForm(body, wits, conway.isValid, aux)
    )

  // A part's bytes read whole as one item, with no budget of items, string bytes or nesting
  // (`translateViaCBORAnnotator`, `libs/cardano-ledger-binary/src/Cardano/Ledger/Binary.hs:60-70`,
  // cardano-ledger 9df9f98c), then by `read`; a refusal names the part.
  private def throughCbor[A](part: DijkstraTxPart, raw: Bytes)(
      read: Node => Either[EraTxError, A]
  ): Either[DijkstraTxTranslationError, A] =
    xyz.kd5ujc.scarab.codec.Cbor
      .decode(raw, xyz.kd5ujc.scarab.codec.Cbor.Limits.Unbounded)
      .leftMap(e => EraTxError.Decode(LedgerDecodeError.Syntax(e)))
      .flatMap(read)
      .leftMap(DijkstraTxTranslationError.Undecodable(part, _))

  /** `instance EraTx DijkstraEra` (`Tx.hs:216-253`, cardano-ledger 9df9f98c) and `instance
    * AlonzoEraTx DijkstraEra` (`Tx.hs:413-422`), of both levels. The size for the fee is the
    * class's default (`Core.hs`), the bytes of the parts and the list's, which is
    * [[DijkstraTx.sizeTxF]]'s count. `mkBasicTx` is not a member of the class here, as for Conway;
    * `validateNativeScript` is `validateDijkstraNativeScript` (`Tx.hs:427-438`); `allInputsTxBodyF`
    * is [[EraTxBody.allInputs]].
    */
  val instance: AlonzoEraTx[Dijkstra] { val bodyOf: EraTxBody.dijkstra.type } =
    new AlonzoEraTx[Dijkstra]:
      override val bodyOf: EraTxBody.dijkstra.type = EraTxBody.dijkstra
      override def witsOf: AlonzoEraTxWits[Dijkstra] = EraTxWits.dijkstra
      override def auxDataOf: AlonzoEraTxAuxData[Dijkstra] = EraTxAuxData.dijkstra
      override def body[L <: TxLevel](tx: DijkstraTx[L])(using BothLevels[L]): DijkstraTxBody[L] =
        tx.body
      override def wits[L <: TxLevel](tx: DijkstraTx[L])(using BothLevels[L]): DijkstraTxWits =
        tx.wits
      override def auxData[L <: TxLevel](tx: DijkstraTx[L])(using
          BothLevels[L]
      ): Option[DijkstraTxAuxData] = tx.auxData
      // `txStAnnTxG` and `cacheStAnnTxG`, `Tx.hs:225-231`, cardano-ledger 9df9f98c
      override def txStAnnTx[L <: TxLevel](stAnnTx: DijkstraStAnnTx[L])(using
          BothLevels[L]
      ): DijkstraTx[L] = stAnnTx match
        case s: DijkstraStAnnTx.TopTx => s.dsattTx
        case s: DijkstraStAnnTx.SubTx => s.dsastTx
      override def cacheStAnnTx[L <: TxLevel](stAnnTx: DijkstraStAnnTx[L])(using
          BothLevels[L]
      ): Map[Bytes, SupportedPlutusRunnable[Dijkstra]] = stAnnTx match
        case s: DijkstraStAnnTx.TopTx => s.dsattPlutusRunnableCache.value
        case s: DijkstraStAnnTx.SubTx => s.dsastPlutusRunnableCache.value
      override def sizeTxForFeeCalculation[L <: TxLevel](tx: DijkstraTx[L])(using
          BothLevels[L]
      ): Long = tx.sizeTxF
      // `sizeTxF = dijkstraTxL . sizeDijkstraTxF`, `Tx.hs:243`, cardano-ledger 9df9f98c
      override def sizeTxF[L <: TxLevel](tx: DijkstraTx[L])(using BothLevels[L]): Long = tx.sizeTxF
      // `validateNativeScript = validateDijkstraNativeScript`, `Tx.hs:427-438`, cardano-ledger
      // 9df9f98c: the script for the key hashes of the key witnesses, the validity interval and the
      // body's guards
      override def validateNativeScript[L <: TxLevel](
          tx: DijkstraTx[L],
          native: DijkstraNativeScript
      )(using l: BothLevels[L]): Boolean =
        val txBody = body[L](tx)
        val vi = bodyOf.vldt[L](txBody)
        native.eval(
          witsOf.addrTxWits(wits[L](tx)).map(_.keyHash),
          vi.invalidBefore,
          vi.invalidHereafter,
          txBody.guards.toVector.map {
            case xyz.kd5ujc.scarab.ledger.state.Credential.KeyHashObj(h) =>
              xyz.kd5ujc.scarab.ledger.Credential.Key(h.bytes)
            case xyz.kd5ujc.scarab.ledger.state.Credential.ScriptHashObj(h) =>
              xyz.kd5ujc.scarab.ledger.Credential.Script(h.bytes)
          }.toSet
        )
      // `getMinFeeTx = getConwayMinFeeTx`, `Tx.hs:249`, cardano-ledger 9df9f98c
      override def getMinFeeTx[L <: TxLevel](
          pp: PParams[Dijkstra],
          tx: DijkstraTx[L],
          refScriptsSize: Long
      )(using l: BothLevels[L]): Coin =
        ConwayTx.getConwayMinFeeTx[Dijkstra, L](pp, tx, refScriptsSize)(using this, l)
      override def isValid(tx: DijkstraTx[TxLevel.Top]): IsPhase2Valid = DijkstraTx.isValid(tx)
      // `getTotalExUnits`, `Tx.hs:417-422`, cardano-ledger 9df9f98c: the witnesses' units, and at the top level each
      // sub-transaction's
      override def getTotalExUnits[L <: TxLevel](tx: DijkstraTx[L])(using
          l: BothLevels[L]
      ): ExUnits =
        val own = super.getTotalExUnits[L](tx)
        l match
          case BothLevels.Top =>
            EraTxBody.dijkstra
              .subTransactions(tx.body)
              .toVector
              .foldLeft(own)((total, sub) =>
                total + getTotalExUnits[TxLevel.Sub](sub)(using BothLevels.Sub)
              )
          case BothLevels.Sub => own
