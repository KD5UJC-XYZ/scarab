// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.era.rules

import cats.{Applicative, Functor, Id, Monad}
import cats.data.{Chain, NonEmptyChain}
import cats.mtl.{Ask, Raise, Stateful, Tell}
import cats.syntax.all.*
import xyz.kd5ujc.scarab.codec.{Bytes, Cbor, Node}
import xyz.kd5ujc.scarab.ledger.{
  ByteStrings,
  CborRead,
  DecodeField,
  DecodeSite,
  DetachedRecords,
  LedgerDecodeError,
  LedgerDefect,
  TranslationError,
  TxEnv,
  Unsigned,
  Verdicts
}
import xyz.kd5ujc.scarab.ledger.Unsigned.Width.W32
import xyz.kd5ujc.scarab.ledger.dijkstra.V12
import xyz.kd5ujc.scarab.ledger.era.*
import xyz.kd5ujc.scarab.ledger.era.Relation.*
import xyz.kd5ujc.scarab.ledger.era.dijkstra.{
  DijkstraEraPParams,
  DijkstraTx,
  DijkstraUTxO,
  EbReferences,
  EndorserBlock
}
import xyz.kd5ujc.scarab.ledger.rules.{Globals, Judge, Sts, Test, ValidationPolicy}
import xyz.kd5ujc.scarab.ledger.state.{
  ChainAccountState,
  Dijkstra,
  EbAnnouncement,
  EpochNo,
  EraTag,
  LedgerState,
  SlotNo,
  TxIx
}
import xyz.kd5ujc.scarab.plutus.{ExUnits, ScriptDecoder, ScriptEvaluator}
import xyz.kd5ujc.scarab.protocol.{EbHash, LeiosTxHash}

// The EB and EBLEDGERS rules of the Leios build (cardano-ledger 8261c3ff,
// `eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Rules/{Eb,EbLedgers}.hs`, c76a9ea0b, 34fd7e157,
// 9c2446a2c, ec3b6cb98, 42eadbdfe, 7be4ad66f) and the application of an endorser block without
// validation that consensus makes of a certified one (`applyEndorserBlockNoValidation`,
// `Dijkstra/Block.hs:149-171`, 10320be00), which replaces rc-2026w47's application of the closure
// by consensus (`DijkstraClosure.applyLeiosClosure`).

/** `data EbLedgersPredFailure era` (`Dijkstra/Rules/EbLedgers.hs:163-171`, cardano-ledger
  * 8261c3ff), its constructors in the order of their tags (0 to 6, `:185-209`).
  */
enum EbLedgersPredFailure[E <: EraTag]:
  case EbLedgersLedgerFailure(failure: LedgerPredFailure[E])

  /** The bytes of the transactions so far (supplied) and `maxEndorserBlockTxsSize` (expected). */
  case EbLedgersEbTxsSizeTooBig(mismatch: Mismatch[RelLTEQ, Unsigned[W32]])

  /** The units of the transactions so far (supplied) and `maxEndorserBlockExUnits` (expected). */
  case EbLedgersEbExUnitsTooBig(mismatch: Mismatch[RelLTEQ, ExUnits])

  /** The reference scripts' bytes so far (supplied) and `maxRefScriptSizePerEndorserBlock`. */
  case EbLedgersEbRefScriptsSizeTooBig(mismatch: Mismatch[RelLTEQ, Long])

  /** The endorser block's transaction count (supplied) and its references' count (expected). */
  case EbLedgersEbTxsCountMismatch(mismatch: Mismatch[RelEQ, Long])

  /** The transaction at `ix` whose hash (supplied) differs from its reference's (expected). */
  case EbLedgersEbTxHashMismatch(ix: TxIx, mismatch: Mismatch[RelEQ, LeiosTxHash])

  /** The transaction at `ix` whose original size (supplied) differs from its reference's
    * (expected).
    */
  case EbLedgersEbTxSizeMismatch(ix: TxIx, mismatch: Mismatch[RelEQ, Unsigned[W32]])

/** `data EbPredFailure era` (`Dijkstra/Rules/Eb.hs:120-128`, cardano-ledger 8261c3ff), its
  * constructors in the order of their tags (0 to 6, `:142-166`).
  */
enum EbPredFailure[E <: EraTag]:
  case EbLedgersFailure(failure: EbLedgersPredFailure[E])

  /** No announcement in the ledger state: the hash of the endorser block's references. */
  case EbWasNotAnnouncedInEB(hash: EbHash)

  /** The references' size (supplied) and `maxEndorserBlockReferencesSize` (expected). */
  case EbReferencesSizeTooBigInEB(mismatch: Mismatch[RelLTEQ, Long])

  /** The slot of the last tick (supplied) and the announcement's (expected). */
  case EbAnnouncementSlotMismatchInEB(mismatch: Mismatch[RelEQ, SlotNo])

  /** The references' hash (supplied) and the announced hash (expected). */
  case EbAnnouncementHashMismatchInEB(mismatch: Mismatch[RelEQ, EbHash])

  /** The references' size (supplied) and the announced size (expected). */
  case EbAnnouncementSizeMismatchInEB(mismatch: Mismatch[RelEQ, Long])

  /** The announced endorser block was applied before: the announced hash. */
  case EbAlreadyAppliedInEB(hash: EbHash)

object EbLedgersPredFailure:
  import Encoding.*

  given [E <: EraTag]: CanEqual[EbLedgersPredFailure[E], EbLedgersPredFailure[E]] =
    CanEqual.derived

  /** The EBLEDGERS-owned predicate failures (tags 1 to 6), whose CBOR does not depend on a nested
    * `LedgerPredFailure` codec.
    */
  type NonLedger[E <: EraTag] =
    EbLedgersEbTxsSizeTooBig[E] | EbLedgersEbExUnitsTooBig[E] | EbLedgersEbRefScriptsSizeTooBig[E] |
      EbLedgersEbTxsCountMismatch[E] | EbLedgersEbTxHashMismatch[E] | EbLedgersEbTxSizeMismatch[E]

  private type Result[A] = Either[LedgerDecodeError, A]

  private def encodeMismatch[R <: Relation, A](m: Mismatch[R, A])(enc: A => Encoding): Encoding =
    encodeListLen(2) |+| enc(m.supplied) |+| enc(m.expected)

  /** `DecCBOR (Mismatch r a)` (`BaseTypes.hs:868-873`, `Decoding/Coders.hs:478-502`, cardano-ledger
    * 8261c3ff): `RecD Mismatch <! From <! From` accepts a definite 2-item array or a detached empty
    * indefinite list (`9f ff <supplied> <expected>` via [[DetachedRecords]]), and refuses non-empty
    * indefinite arrays.
    */
  private def decodeMismatch[R <: Relation, A](n: Node, site: DecodeSite)(
      dec: Node => Result[A]
  ): Result[Mismatch[R, A]] =
    CborRead
      .record(n, 2, site)
      .flatMap(xs => (dec(xs(0)), dec(xs(1))).mapN(Mismatch[R, A]))

  private def encodeExUnits(u: ExUnits): Encoding =
    encodeListLen(2) |+| encodeInteger(u.mem) |+| encodeInteger(u.steps)

  private def decodeTxIx(n: Node): Result[TxIx] =
    V12
      .word16(n, DecodeField.TxIx)
      .flatMap(w =>
        TxIx
          .txIxFromIntegral(w)
          .toRight(
            LedgerDecodeError.NumberOutOfRange(DecodeField.TxIx, BigInt(w), 0, V12.Word16Max)
          )
      )

  /** `DecCBOR (SafeHash EraIndependentTx)` (`Decoding/DecCBOR.hs:556-562`, `Decoder.hs:341-346`,
    * cardano-ledger 8261c3ff): a definite-length byte string of 32 bytes.
    */
  private def decodeTxHash(n: Node, site: DecodeSite): Result[LeiosTxHash] =
    given ByteStrings = ByteStrings.Definite
    CborRead.bytesN(n, 32, site).map(LeiosTxHash.fromBytes)

  private[rules] def decodeSummand[A](n: Node, site: DecodeSite)(
      body: BigInt => Option[Node => Result[A]]
  ): Result[A] =
    CborRead.array(n, site).flatMap { xs =>
      for
        tagNode <- xs.headOption.toRight(LedgerDecodeError.ArrayLength(site, 2, 0))
        tag <- V12.word(tagNode, site, V12.Word64Max)
        read <- body(tag).toRight(LedgerDecodeError.UnknownTag(site, tag))
        payloadNode <- xs.lift(1).toRight(LedgerDecodeError.ArrayLength(site, 2, 1))
        value <- read(payloadNode)
        _ <- Either.cond(xs.sizeIs == 2, (), LedgerDecodeError.ArrayLength(site, 2, xs.size))
      yield value
    }

  /** `EncCBOR (EbTxsCountMismatch era)` (`Dijkstra/Rules/EbLedgers.hs:130-132`, cardano-ledger
    * 8261c3ff): `[supplied, expected]`.
    */
  def encodeTxsCountMismatch(mismatch: Mismatch[RelEQ, Long]): Encoding =
    encodeMismatch(mismatch)(x => encodeInteger(BigInt(x)))

  /** `DecCBOR (EbTxsCountMismatch era)` (`Dijkstra/Rules/EbLedgers.hs:130-132`, cardano-ledger
    * 8261c3ff): `RecD Mismatch` of two 64-bit integers.
    */
  def decodeTxsCountMismatch(n: Node): Result[Mismatch[RelEQ, Long]] =
    decodeMismatch[RelEQ, Long](n, DecodeField.EbLedgersPredFailure)(
      V12.int64(_, DecodeField.EbLedgersPredFailure)
    )

  /** `EncCBOR (EbTxHashMismatch era)` (`Dijkstra/Rules/EbLedgers.hs:140-142`, cardano-ledger
    * 8261c3ff): `[ix, [supplied, expected]]`.
    */
  def encodeTxHashMismatch(ix: TxIx, mismatch: Mismatch[RelEQ, LeiosTxHash]): Encoding =
    encodeListLen(2) |+| encodeInteger(BigInt(ix.index)) |+|
      encodeMismatch(mismatch)(h => encodeBytes(h.bytes))

  /** `DecCBOR (EbTxHashMismatch era)` (`Dijkstra/Rules/EbLedgers.hs:144-147`, cardano-ledger
    * 8261c3ff): `decodeRecordNamed "EbTxHashMismatch" (const 2)`.
    */
  def decodeTxHashMismatch(n: Node): Result[(TxIx, Mismatch[RelEQ, LeiosTxHash])] =
    DecCBOR.recordNamed(n, 2, DecodeField.EbTxHashMismatch)(
      (
        DecCBOR.field(decodeTxIx),
        DecCBOR.field(
          decodeMismatch[RelEQ, LeiosTxHash](_, DecodeField.EbTxHashMismatch)(
            decodeTxHash(_, DecodeField.EbTxHashMismatch)
          )
        )
      ).tupled
    )

  /** `EncCBOR (EbTxSizeMismatch era)` (`Dijkstra/Rules/EbLedgers.hs:154-156`, cardano-ledger
    * 8261c3ff): `[ix, [supplied, expected]]`.
    */
  def encodeTxSizeMismatch(ix: TxIx, mismatch: Mismatch[RelEQ, Unsigned[W32]]): Encoding =
    encodeListLen(2) |+| encodeInteger(BigInt(ix.index)) |+|
      encodeMismatch(mismatch)(encodeWord)

  /** `DecCBOR (EbTxSizeMismatch era)` (`Dijkstra/Rules/EbLedgers.hs:158-161`, cardano-ledger
    * 8261c3ff): `decodeRecordNamed "EbTxSizeMismatch" (const 2)`.
    */
  def decodeTxSizeMismatch(n: Node)(using
      at: DecodeAt
  ): Result[(TxIx, Mismatch[RelEQ, Unsigned[W32]])] =
    DecCBOR.recordNamed(n, 2, DecodeField.EbTxSizeMismatch)(
      (
        DecCBOR.field(decodeTxIx),
        DecCBOR.field(
          decodeMismatch[RelEQ, Unsigned[W32]](_, DecodeField.EbTxSizeMismatch)(
            DecCBOR.unsigned[W32].decCBOR(_)(using at.at(DecodeField.EbTxSizeMismatch))
          )
        )
      ).tupled
    )

  /** Concrete `EncCBOR` for the six EBLEDGERS-owned failure constructors (tags 1 to 6), usable
    * without a nested `LedgerPredFailure` codec.
    */
  given nonLedgerEncCBOR[E <: EraTag]: EncCBOR[NonLedger[E]] =
    case EbLedgersEbTxsSizeTooBig(m) =>
      encodeListLen(2) |+| encodeInteger(BigInt(1)) |+| encodeMismatch(m)(encodeWord)
    case EbLedgersEbExUnitsTooBig(m) =>
      encodeListLen(2) |+| encodeInteger(BigInt(2)) |+| encodeMismatch(m)(encodeExUnits)
    case EbLedgersEbRefScriptsSizeTooBig(m) =>
      encodeListLen(2) |+| encodeInteger(BigInt(3)) |+|
        encodeMismatch(m)(x => encodeInteger(BigInt(x)))
    case EbLedgersEbTxsCountMismatch(m) =>
      encodeListLen(2) |+| encodeInteger(BigInt(4)) |+| encodeTxsCountMismatch(m)
    case EbLedgersEbTxHashMismatch(ix, m) =>
      encodeListLen(2) |+| encodeInteger(BigInt(5)) |+| encodeTxHashMismatch(ix, m)
    case EbLedgersEbTxSizeMismatch(ix, m) =>
      encodeListLen(2) |+| encodeInteger(BigInt(6)) |+| encodeTxSizeMismatch(ix, m)

  private def decodeNonLedgerTag[E <: EraTag](using
      at: DecodeAt
  ): BigInt => Option[Node => Result[NonLedger[E]]] =
    val site = DecodeField.EbLedgersPredFailure
    {
      case t if t == 1 =>
        Some(x =>
          decodeMismatch[RelLTEQ, Unsigned[W32]](x, site)(
            DecCBOR.unsigned[W32].decCBOR(_)(using at.at(site))
          ).map(EbLedgersEbTxsSizeTooBig(_))
        )
      case t if t == 2 =>
        Some(x =>
          decodeMismatch[RelLTEQ, ExUnits](x, site)(
            DecCBOR.exUnits.decCBOR(_)(using at.at(site)).map(_.units)
          ).map(EbLedgersEbExUnitsTooBig(_))
        )
      case t if t == 3 =>
        Some(x =>
          decodeMismatch[RelLTEQ, Long](x, site)(V12.int64(_, site))
            .map(EbLedgersEbRefScriptsSizeTooBig(_))
        )
      case t if t == 4 =>
        Some(x => decodeTxsCountMismatch(x).map(EbLedgersEbTxsCountMismatch(_)))
      case t if t == 5 =>
        Some(x => decodeTxHashMismatch(x).map((ix, m) => EbLedgersEbTxHashMismatch(ix, m)))
      case t if t == 6 =>
        Some(x => decodeTxSizeMismatch(x).map((ix, m) => EbLedgersEbTxSizeMismatch(ix, m)))
      case _ => None
    }

  /** Concrete `DecCBOR` for the six EBLEDGERS-owned failure constructors (tags 1 to 6), usable
    * without a nested `LedgerPredFailure` codec.
    */
  given nonLedgerDecCBOR[E <: EraTag]: DecCBOR[NonLedger[E]] with
    def decCBOR(n: Node)(using at: DecodeAt): Result[NonLedger[E]] =
      decodeSummand(n, DecodeField.EbLedgersPredFailure)(decodeNonLedgerTag[E])

  /** `EncCBOR (EbLedgersPredFailure era)` (`Dijkstra/Rules/EbLedgers.hs:181-193`, cardano-ledger
    * 8261c3ff): `[tag, payload]` for tags 0 to 6, taking the nested ledger failure encoder
    * explicitly.
    */
  def encodeWith[E <: EraTag](f: EbLedgersPredFailure[E])(
      encLedger: LedgerPredFailure[E] => Encoding
  ): Encoding = f match
    case EbLedgersLedgerFailure(inner) =>
      encodeListLen(2) |+| encodeInteger(BigInt(0)) |+| encLedger(inner)
    case own: NonLedger[E] => nonLedgerEncCBOR[E].encCBOR(own)

  /** `DecCBOR (EbLedgersPredFailure era)` (`Dijkstra/Rules/EbLedgers.hs:195-209`, cardano-ledger
    * 8261c3ff): `Summands "EbLedgersPredFailure"` for tags 0 to 6, taking the nested ledger failure
    * decoder explicitly.
    */
  def decodeWith[E <: EraTag](n: Node)(
      decLedger: Node => Result[LedgerPredFailure[E]]
  )(using at: DecodeAt): Result[EbLedgersPredFailure[E]] =
    val site = DecodeField.EbLedgersPredFailure
    val nonLedger = decodeNonLedgerTag[E]
    decodeSummand(n, site) {
      case t if t == 0 => Some(x => decLedger(x).map(EbLedgersLedgerFailure(_)))
      case t           => nonLedger(t)
    }

  /** Decodes raw CBOR bytes of `EbLedgersPredFailure` (tags 0 to 6), supporting detached `RecD`
    * `Mismatch` records (`9f ff <supplied> <expected>`) through [[DetachedRecords]].
    */
  def decodeBytesWith[E <: EraTag](
      raw: Bytes,
      ledgerShape: DetachedRecords.Shape = DetachedRecords.Shapes.dijkstraLedgerPredFailure()
  )(
      decLedger: Node => Result[LedgerPredFailure[E]]
  )(using at: DecodeAt): Result[EbLedgersPredFailure[E]] =
    DetachedRecords.read(
      raw,
      Cbor.Limits.Unbounded,
      DetachedRecords.Shapes.ebLedgersPredFailure(ledgerShape)
    )(LedgerDecodeError.Syntax(_))(decodeWith(_)(decLedger))

  /** Decodes raw CBOR bytes of EBLEDGERS-owned failures (tags 1 to 6), supporting detached `RecD`
    * `Mismatch` records through [[DetachedRecords]].
    */
  def decodeNonLedgerBytes[E <: EraTag](raw: Bytes)(using at: DecodeAt): Result[NonLedger[E]] =
    DetachedRecords.read(
      raw,
      Cbor.Limits.Unbounded,
      DetachedRecords.Shapes.ebLedgersPredFailure()
    )(LedgerDecodeError.Syntax(_))(nonLedgerDecCBOR[E].decCBOR)

  /** `EncCBOR (EbLedgersPredFailure era)` (`Dijkstra/Rules/EbLedgers.hs:181-193`, cardano-ledger
    * 8261c3ff): `[tag, payload]` for tags 0 to 6.
    */
  given encCBOR[E <: EraTag](using
      encLedger: EncCBOR[LedgerPredFailure[E]]
  ): EncCBOR[EbLedgersPredFailure[E]] = encodeWith(_)(encLedger.encCBOR)

  /** `DecCBOR (EbLedgersPredFailure era)` (`Dijkstra/Rules/EbLedgers.hs:195-209`, cardano-ledger
    * 8261c3ff): `Summands "EbLedgersPredFailure"` for tags 0 to 6.
    */
  given decCBOR[E <: EraTag](using
      decLedger: DecCBOR[LedgerPredFailure[E]]
  ): DecCBOR[EbLedgersPredFailure[E]] with
    def decCBOR(n: Node)(using at: DecodeAt): Result[EbLedgersPredFailure[E]] =
      decodeWith(n)(decLedger.decCBOR(_)(using at.at(DecodeField.EbLedgersPredFailure)))

object EbPredFailure:
  import Encoding.*

  given [E <: EraTag]: CanEqual[EbPredFailure[E], EbPredFailure[E]] = CanEqual.derived

  private type Result[A] = Either[LedgerDecodeError, A]

  private def encodeMismatch[R <: Relation, A](m: Mismatch[R, A])(enc: A => Encoding): Encoding =
    encodeListLen(2) |+| enc(m.supplied) |+| enc(m.expected)

  private def decodeMismatch[R <: Relation, A](n: Node, site: DecodeSite)(
      dec: Node => Result[A]
  ): Result[Mismatch[R, A]] =
    CborRead
      .record(n, 2, site)
      .flatMap(xs => (dec(xs(0)), dec(xs(1))).mapN(Mismatch[R, A]))

  /** `DecCBOR (SafeHash EraIndependentEbReferences)` (`Decoding/DecCBOR.hs:556-562`,
    * `Decoder.hs:341-346`, cardano-ledger 8261c3ff): a definite-length byte string of 32 bytes.
    */
  private def decodeEbHash(n: Node, site: DecodeSite): Result[EbHash] =
    given ByteStrings = ByteStrings.Definite
    CborRead.bytesN(n, 32, site).map(EbHash.fromBytes)

  private def decodeSlotNo(n: Node, site: DecodeSite): Result[SlotNo] =
    V12.word64(n, site).map(w => SlotNo.fromUnsigned(w.toLong))

  /** The EB-owned predicate failures (tags 1 to 6), whose CBOR does not depend on a nested
    * `EbLedgersPredFailure` codec.
    */
  type NonLedgers[E <: EraTag] =
    EbWasNotAnnouncedInEB[E] | EbReferencesSizeTooBigInEB[E] | EbAnnouncementSlotMismatchInEB[E] |
      EbAnnouncementHashMismatchInEB[E] | EbAnnouncementSizeMismatchInEB[E] |
      EbAlreadyAppliedInEB[E]

  /** Concrete `EncCBOR` for the six EB-owned failure constructors (tags 1 to 6). */
  given nonLedgersEncCBOR[E <: EraTag]: EncCBOR[NonLedgers[E]] =
    case EbWasNotAnnouncedInEB(h) =>
      encodeListLen(2) |+| encodeInteger(BigInt(1)) |+| encodeBytes(h.bytes)
    case EbReferencesSizeTooBigInEB(m) =>
      encodeListLen(2) |+| encodeInteger(BigInt(2)) |+|
        encodeMismatch(m)(x => encodeInteger(BigInt(x)))
    case EbAnnouncementSlotMismatchInEB(m) =>
      encodeListLen(2) |+| encodeInteger(BigInt(3)) |+|
        encodeMismatch(m)(s => encodeInteger(s.toBigInt))
    case EbAnnouncementHashMismatchInEB(m) =>
      encodeListLen(2) |+| encodeInteger(BigInt(4)) |+|
        encodeMismatch(m)(h => encodeBytes(h.bytes))
    case EbAnnouncementSizeMismatchInEB(m) =>
      encodeListLen(2) |+| encodeInteger(BigInt(5)) |+|
        encodeMismatch(m)(x => encodeInteger(BigInt(x)))
    case EbAlreadyAppliedInEB(h) =>
      encodeListLen(2) |+| encodeInteger(BigInt(6)) |+| encodeBytes(h.bytes)

  private def decodeNonLedgersTag[E <: EraTag](using
      at: DecodeAt
  ): BigInt => Option[Node => Result[NonLedgers[E]]] =
    val site = DecodeField.EbPredFailure
    {
      case t if t == 1 =>
        Some(x => decodeEbHash(x, site).map(EbWasNotAnnouncedInEB(_)))
      case t if t == 2 =>
        Some(x =>
          decodeMismatch[RelLTEQ, Long](x, site)(
            DecCBOR.unsigned[W32].decCBOR(_)(using at.at(site)).map(_.value.toLong)
          ).map(EbReferencesSizeTooBigInEB(_))
        )
      case t if t == 3 =>
        Some(x =>
          decodeMismatch[RelEQ, SlotNo](x, site)(decodeSlotNo(_, site))
            .map(EbAnnouncementSlotMismatchInEB(_))
        )
      case t if t == 4 =>
        Some(x =>
          decodeMismatch[RelEQ, EbHash](x, site)(decodeEbHash(_, site))
            .map(EbAnnouncementHashMismatchInEB(_))
        )
      case t if t == 5 =>
        Some(x =>
          decodeMismatch[RelEQ, Long](x, site)(V12.int64(_, site))
            .map(EbAnnouncementSizeMismatchInEB(_))
        )
      case t if t == 6 =>
        Some(x => decodeEbHash(x, site).map(EbAlreadyAppliedInEB(_)))
      case _ => None
    }

  /** Concrete `DecCBOR` for the six EB-owned failure constructors (tags 1 to 6). */
  given nonLedgersDecCBOR[E <: EraTag]: DecCBOR[NonLedgers[E]] with
    def decCBOR(n: Node)(using at: DecodeAt): Result[NonLedgers[E]] =
      EbLedgersPredFailure.decodeSummand(n, DecodeField.EbPredFailure)(decodeNonLedgersTag[E])

  /** `EncCBOR (EbPredFailure era)` (`Dijkstra/Rules/Eb.hs:138-150`, cardano-ledger 8261c3ff):
    * `[tag, payload]` for tags 0 to 6, taking the nested EBLEDGERS encoder explicitly.
    */
  def encodeWith[E <: EraTag](f: EbPredFailure[E])(
      encEbLedgers: EbLedgersPredFailure[E] => Encoding
  ): Encoding = f match
    case EbLedgersFailure(inner) =>
      encodeListLen(2) |+| encodeInteger(BigInt(0)) |+| encEbLedgers(inner)
    case own: NonLedgers[E] => nonLedgersEncCBOR[E].encCBOR(own)

  /** `DecCBOR (EbPredFailure era)` (`Dijkstra/Rules/Eb.hs:152-166`, cardano-ledger 8261c3ff):
    * `Summands "EbPredFailure"` for tags 0 to 6, taking the nested EBLEDGERS decoder explicitly.
    */
  def decodeWith[E <: EraTag](n: Node)(
      decEbLedgers: Node => Result[EbLedgersPredFailure[E]]
  )(using at: DecodeAt): Result[EbPredFailure[E]] =
    val site = DecodeField.EbPredFailure
    val nonLedgers = decodeNonLedgersTag[E]
    EbLedgersPredFailure.decodeSummand(n, site) {
      case t if t == 0 => Some(x => decEbLedgers(x).map(EbLedgersFailure(_)))
      case t           => nonLedgers(t)
    }

  /** Decodes raw CBOR bytes of `EbPredFailure` (tags 0 to 6), supporting detached `RecD` `Mismatch`
    * records (`9f ff <supplied> <expected>`) through [[DetachedRecords]].
    */
  def decodeBytesWith[E <: EraTag](
      raw: Bytes,
      ebLedgersShape: DetachedRecords.Shape = DetachedRecords.Shapes.ebLedgersPredFailure()
  )(
      decEbLedgers: Node => Result[EbLedgersPredFailure[E]]
  )(using at: DecodeAt): Result[EbPredFailure[E]] =
    DetachedRecords.read(
      raw,
      Cbor.Limits.Unbounded,
      DetachedRecords.Shapes.ebPredFailure(ebLedgersShape)
    )(LedgerDecodeError.Syntax(_))(decodeWith(_)(decEbLedgers))

  /** Decodes raw CBOR bytes of EB-owned failures (tags 1 to 6), supporting detached `RecD`
    * `Mismatch` records through [[DetachedRecords]].
    */
  def decodeNonLedgersBytes[E <: EraTag](raw: Bytes)(using at: DecodeAt): Result[NonLedgers[E]] =
    DetachedRecords.read(
      raw,
      Cbor.Limits.Unbounded,
      DetachedRecords.Shapes.ebPredFailure()
    )(LedgerDecodeError.Syntax(_))(nonLedgersDecCBOR[E].decCBOR)

  /** `EncCBOR (EbPredFailure era)` (`Dijkstra/Rules/Eb.hs:138-150`, cardano-ledger 8261c3ff):
    * `[tag, payload]` for tags 0 to 6.
    */
  given encCBOR[E <: EraTag](using
      encEbLedgers: EncCBOR[EbLedgersPredFailure[E]]
  ): EncCBOR[EbPredFailure[E]] = encodeWith(_)(encEbLedgers.encCBOR)

  /** `DecCBOR (EbPredFailure era)` (`Dijkstra/Rules/Eb.hs:152-166`, cardano-ledger 8261c3ff):
    * `Summands "EbPredFailure"` for tags 0 to 6.
    */
  given decCBOR[E <: EraTag](using
      decEbLedgers: DecCBOR[EbLedgersPredFailure[E]]
  ): DecCBOR[EbPredFailure[E]] with
    def decCBOR(n: Node)(using at: DecodeAt): Result[EbPredFailure[E]] =
      decodeWith(n)(decEbLedgers.decCBOR(_)(using at.at(DecodeField.EbPredFailure)))

/** `InvalidEndorserBlockReferences` (`Dijkstra/Block.hs:173-175`, cardano-ledger 8261c3ff): what
  * `applyEndorserBlockNoValidation` throws when the references of the endorser block it applies are
  * not the ones announced, or it was applied before. Consensus applies an endorser block only once
  * a block certifies the one announced and it is acquired, so the reference meets it as an
  * exception, the node's defect, never a refusal of a block.
  */
final case class InvalidEndorserBlockReferences(failures: NonEmptyChain[EbPredFailure[Dijkstra]])

/** The EB and EBLEDGERS rules of Dijkstra (`Dijkstra/Rules/{Eb,EbLedgers}.hs`, cardano-ledger
  * 8261c3ff).
  */
object DijkstraEb:
  private val dp = DijkstraEraPParams.dijkstra

  /** `ppMaxEndorserBlockReferencesSizeL` (`Dijkstra/PParams.hs`, cardano-ledger 8261c3ff). */
  def maxEndorserBlockReferencesSize(pp: PParams[Dijkstra]): Unsigned[W32] =
    PParams.lensHKD[Dijkstra].andThen(dp.hkdMaxEndorserBlockReferencesSizeL[Identity]).get(pp)

  /** `ppMaxEndorserBlockTxsSizeL` (`Dijkstra/PParams.hs`, cardano-ledger 8261c3ff). */
  def maxEndorserBlockTxsSize(pp: PParams[Dijkstra]): Unsigned[W32] =
    PParams.lensHKD[Dijkstra].andThen(dp.hkdMaxEndorserBlockTxsSizeL[Identity]).get(pp)

  /** `ppMaxEndorserBlockExUnitsL` (`Dijkstra/PParams.hs`, cardano-ledger 8261c3ff). */
  def maxEndorserBlockExUnits(pp: PParams[Dijkstra]): ExUnits =
    PParams
      .lensHKD[Dijkstra]
      .andThen(dp.hkdMaxEndorserBlockExUnitsL[Identity])
      .get(pp)
      .unOrdExUnits
      .units

  /** `ppMaxRefScriptSizePerEndorserBlockL` (`Dijkstra/PParams.hs`, cardano-ledger 8261c3ff). */
  def maxRefScriptSizePerEndorserBlock(pp: PParams[Dijkstra]): Unsigned[W32] =
    PParams.lensHKD[Dijkstra].andThen(dp.hkdMaxRefScriptSizePerEndorserBlockL[Identity]).get(pp)

  /** `validateEbReferencesSize` (`Eb.hs:252-265`, cardano-ledger 8261c3ff): the references' size at
    * most the parameter's.
    */
  def validateEbReferencesSize(
      pp: PParams[Dijkstra],
      refs: EbReferences
  ): Test[EbPredFailure[Dijkstra]] =
    val max = maxEndorserBlockReferencesSize(pp).value.toLong
    Test.failureUnless(
      refs.originalBytesSize <= max,
      EbPredFailure.EbReferencesSizeTooBigInEB(
        Mismatch[RelLTEQ, Long](refs.originalBytesSize, max)
      )
    )

  /** `validateEbAnnouncementSlot` (`Eb.hs:267-275`, cardano-ledger 8261c3ff): the slot of the last
    * tick the announcement's.
    */
  def validateEbAnnouncementSlot(
      ebA: EbAnnouncement,
      lastTickSlot: SlotNo
  ): Test[EbPredFailure[Dijkstra]] =
    Test.failureUnless(
      cats.Eq[SlotNo].eqv(lastTickSlot, ebA.slotNo),
      EbPredFailure.EbAnnouncementSlotMismatchInEB(
        Mismatch[RelEQ, SlotNo](lastTickSlot, ebA.slotNo)
      )
    )

  /** `validateEbAnnouncementHash` (`Eb.hs:277-288`, cardano-ledger 8261c3ff): the references' hash
    * the announced one.
    */
  def validateEbAnnouncementHash(
      announcement: xyz.kd5ujc.scarab.ledger.EbReferencesAnnouncement,
      refs: EbReferences
  ): Test[EbPredFailure[Dijkstra]] =
    Test.failureUnless(
      refs.hash.bytes == announcement.hash.bytes,
      EbPredFailure.EbAnnouncementHashMismatchInEB(
        Mismatch[RelEQ, EbHash](refs.hash, announcement.hash)
      )
    )

  /** `validateEbAnnouncementSize` (`Eb.hs:290-301`, cardano-ledger 8261c3ff): the references' size
    * the announced one.
    */
  def validateEbAnnouncementSize(
      announcement: xyz.kd5ujc.scarab.ledger.EbReferencesAnnouncement,
      refs: EbReferences
  ): Test[EbPredFailure[Dijkstra]] =
    Test.failureUnless(
      refs.originalBytesSize == announcement.size,
      EbPredFailure.EbAnnouncementSizeMismatchInEB(
        Mismatch[RelEQ, Long](refs.originalBytesSize, announcement.size)
      )
    )

  /** `validateEbNotApplied` (`Eb.hs:303-307`, cardano-ledger 8261c3ff): the announced endorser
    * block not applied yet.
    */
  def validateEbNotApplied(ebA: EbAnnouncement): Test[EbPredFailure[Dijkstra]] =
    Test.failureUnless(
      !ebA.isApplied,
      EbPredFailure.EbAlreadyAppliedInEB(ebA.announcement.hash)
    )

  /** `validateEbReferences` (`Eb.hs:237-250`, cardano-ledger 8261c3ff): the four checks of the
    * references against the announcement, in that order, every failure kept.
    */
  def validateEbReferences(
      pp: PParams[Dijkstra],
      ebA: EbAnnouncement,
      refs: EbReferences
  ): Test[EbPredFailure[Dijkstra]] =
    Test.all(
      validateEbReferencesSize(pp, refs),
      validateEbAnnouncementHash(ebA.announcement, refs),
      validateEbAnnouncementSize(ebA.announcement, refs),
      validateEbNotApplied(ebA)
    )

  /** `validateEbTxsSize` (`EbLedgers.hs:284-293`, cardano-ledger 8261c3ff): the cumulative bytes of
    * the transactions so far at most `maxEndorserBlockTxsSize`.
    */
  def validateEbTxsSize(
      pp: PParams[Dijkstra],
      txsSize: Unsigned[W32]
  ): Test[EbLedgersPredFailure.EbLedgersEbTxsSizeTooBig[Dijkstra]] =
    val maxTxsSize = maxEndorserBlockTxsSize(pp)
    Test.failureUnless(
      txsSize.value <= maxTxsSize.value,
      EbLedgersPredFailure.EbLedgersEbTxsSizeTooBig(
        Mismatch[RelLTEQ, Unsigned[W32]](txsSize, maxTxsSize)
      )
    )

  /** `validateEbExUnits` (`EbLedgers.hs:295-304`, cardano-ledger 8261c3ff): the cumulative
    * execution units so far pointwise at most `maxEndorserBlockExUnits`.
    */
  def validateEbExUnits(
      pp: PParams[Dijkstra],
      exUnits: ExUnits
  ): Test[EbLedgersPredFailure.EbLedgersEbExUnitsTooBig[Dijkstra]] =
    val maxExUnits = maxEndorserBlockExUnits(pp)
    Test.failureUnless(
      exUnits.fits(maxExUnits),
      EbLedgersPredFailure.EbLedgersEbExUnitsTooBig(
        Mismatch[RelLTEQ, ExUnits](exUnits, maxExUnits)
      )
    )

  /** `validateEbRefScriptsSize` (`EbLedgers.hs:306-315`, cardano-ledger 8261c3ff): the cumulative
    * reference scripts' bytes so far at most `maxRefScriptSizePerEndorserBlock`.
    */
  def validateEbRefScriptsSize(
      pp: PParams[Dijkstra],
      refScriptsSize: Long
  ): Test[EbLedgersPredFailure.EbLedgersEbRefScriptsSizeTooBig[Dijkstra]] =
    val maxRefScriptsSize = maxRefScriptSizePerEndorserBlock(pp).value.toLong
    Test.failureUnless(
      refScriptsSize <= maxRefScriptsSize,
      EbLedgersPredFailure.EbLedgersEbRefScriptsSizeTooBig(
        Mismatch[RelLTEQ, Long](refScriptsSize, maxRefScriptsSize)
      )
    )

  /** `validateEbTxsCount` (`EbLedgers.hs:317-324`, cardano-ledger 8261c3ff): the number of
    * transactions in the endorser block matches the number of references.
    */
  def validateEbTxsCount(
      ebTxsCount: Long,
      ebRefsCount: Long
  ): Test[EbLedgersPredFailure.EbLedgersEbTxsCountMismatch[Dijkstra]] =
    Test.failureUnless(
      ebTxsCount == ebRefsCount,
      EbLedgersPredFailure.EbLedgersEbTxsCountMismatch(
        Mismatch[RelEQ, Long](ebTxsCount, ebRefsCount)
      )
    )

  /** `validateEbTxHash` (`EbLedgers.hs:326-337`, cardano-ledger 8261c3ff): the transaction's
    * annotated hash (`hashAnnotated`) matches its reference's hash at `ix`.
    */
  def validateEbTxHash(
      ix: TxIx,
      txRefHash: LeiosTxHash,
      tx: Tx[TxLevel.Top, Dijkstra]
  ): Test[EbLedgersPredFailure.EbLedgersEbTxHashMismatch[Dijkstra]] =
    val txHash = DijkstraTx.hashAnnotated(tx)
    Test.failureUnless(
      txHash.bytes == txRefHash.bytes,
      EbLedgersPredFailure.EbLedgersEbTxHashMismatch(
        ix,
        Mismatch[RelEQ, LeiosTxHash](txHash, txRefHash)
      )
    )

  /** `validateEbTxSize` (`EbLedgers.hs:339-350`, cardano-ledger 8261c3ff): the transaction's
    * original byte length (`originalBytesSize32`) matches its reference's declared size at `ix`.
    */
  def validateEbTxSize(
      ix: TxIx,
      txRefSize: Unsigned[W32],
      tx: Tx[TxLevel.Top, Dijkstra]
  ): Test[EbLedgersPredFailure.EbLedgersEbTxSizeMismatch[Dijkstra]] =
    val txSize = DijkstraTx.originalBytesSize32(tx)
    Test.failureUnless(
      txSize.value == txRefSize.value,
      EbLedgersPredFailure.EbLedgersEbTxSizeMismatch(
        ix,
        Mismatch[RelEQ, Unsigned[W32]](txSize, txRefSize)
      )
    )

  /** The failures `applyEndorserBlockNoValidation` throws on (`Dijkstra/Block.hs:161-166`,
    * cardano-ledger 8261c3ff): none announced (`EbWasNotAnnouncedInEB`), or the references'
    * failures against the announcement ([[validateEbReferences]]); the slot is not checked.
    */
  def referencesValidation(
      pp: PParams[Dijkstra],
      announced: Option[EbAnnouncement],
      refs: EbReferences
  ): Option[NonEmptyChain[EbPredFailure[Dijkstra]]] =
    announced match
      case None      => Some(NonEmptyChain.one(EbPredFailure.EbWasNotAnnouncedInEB(refs.hash)))
      case Some(ebA) => Test.failures(validateEbReferences(pp, ebA, refs))

  /** What EBLEDGERS threads from one transaction to the next (`foldM`, `EbLedgers.hs:262-281`,
    * cardano-ledger 8261c3ff): the annotation script cache and the cumulative endorser-block limits
    * (`ConwayBlockBodyLimits`: wrapping `Word32` transaction bytes, execution units and reference
    * scripts' bytes).
    */
  private final case class Threaded(
      cache: StAnnTxCache[Dijkstra],
      txsSize: Unsigned[W32],
      exUnits: ExUnits,
      refScriptsSize: Long
  )

  /** `ebLedgersTransition` (`Dijkstra/Rules/EbLedgers.hs:254-282`, cardano-ledger 8261c3ff):
    *   - checks that the transaction count matches the references' count ([[validateEbTxsCount]]);
    *   - folds `zip3 [minBound ..] ebRefs ebTxs`, skipping remaining transactions once any failure
    *     is recorded (`whenFailureFreeDefault`):
    *     - checks the transaction's hash ([[validateEbTxHash]]) and original size
    *       ([[validateEbTxSize]]) against its reference before applying it;
    *     - annotates against the UTxO set and applies Dijkstra's LEDGER with `LedgerEnv slot (Just
    *       epochNo) ix pp account`;
    *     - checks the cumulative transaction bytes ([[validateEbTxsSize]]), execution units
    *       ([[validateEbExUnits]]) and reference scripts' bytes ([[validateEbRefScriptsSize]]).
    *
    * Under [[ValidationPolicy.ValidateNone]], predicates are skipped, `NonStatic` validation is
    * passed to LEDGER, and the script cache and cumulative limits are left unevaluated so no
    * annotation member is forced that the reference leaves unevaluated.
    */
  def ebLedgersTransition[F[_]: Monad](
      env: LedgersEnv[Dijkstra],
      eb: EndorserBlock,
      context: DijkstraUtxoContext,
      verdicts: Verdicts,
      decoder: ScriptDecoder[Id],
      slotToPOSIXTime: BigInt => Either[TranslationError, BigInt]
  )(using
      ask: Ask[F, Globals],
      state: Stateful[F, LedgerState[Dijkstra]],
      proposals: Stateful[F, Proposals[Dijkstra]],
      judge: Judge[F, EbLedgersPredFailure[Dijkstra]],
      events: Tell[F, Chain[LedgerEvent[Dijkstra]]],
      evaluator: ScriptEvaluator[F],
      unavailable: Raise[F, ScriptVerdictUnavailable],
      stateDefect: Raise[F, UtxoStateDefect],
      defect: Raise[F, LedgerDefect],
      poolDefect: Raise[F, PoolDefect],
      govDefect: Raise[F, GovDefect],
      deferral: Phase2Deferral[F, Dijkstra]
  ): F[Unit] =
    val t = EraTx.dijkstra
    val pp = env.ledgersPp
    val ebRefs = eb.references.txRefs.toVector
    val ebTxs = eb.transactions
    val validating = judge.policy == ValidationPolicy.ValidateAll
    given Judge[F, LedgerPredFailure[Dijkstra]] =
      judge.contramap(EbLedgersPredFailure.EbLedgersLedgerFailure(_))
    val initial = Threaded(Map.empty, Unsigned.wrapping[W32](BigInt(0)), ExUnits.zero, 0L)
    for
      _ <- Sts.runTest[F, EbLedgersPredFailure[Dijkstra]](
        validateEbTxsCount(ebTxs.size.toLong, ebRefs.size.toLong)
      )
      _ <- TxIx.enumerate(ebRefs.zip(ebTxs)).foldLeftM(initial) {
        case (threaded, (((txRefHash, txRefSize), tx), ix)) =>
          Sts.whenFailureFreeDefault[F, EbLedgersPredFailure[Dijkstra], Threaded](threaded)(
            for
              _ <- Sts.runTest[F, EbLedgersPredFailure[Dijkstra]](
                validateEbTxHash(ix, txRefHash, tx)
              )
              _ <- Sts.runTest[F, EbLedgersPredFailure[Dijkstra]](
                validateEbTxSize(ix, txRefSize, tx)
              )
              globals <- ask.ask[Globals]
              current <- state.get
              utxo <- ShelleyUtxo.readStored[F, Dijkstra](
                ShelleyUtxo.restrictKeys(
                  current.utxo.utxo.utxo,
                  t.bodyOf.allInputs(t.body[TxLevel.Top](tx)(using BothLevels.Top))
                )
              )
              cache = if validating then threaded.cache else Map.empty
              stAnnTx = DijkstraLedgers.mkStAnnTx(
                globals.ledger.referenceBuild,
                slotToPOSIXTime,
                pp
              )(utxo, cache, tx)
              txContext =
                if validating then context.copy(validation = TxEnv.Validation.All)
                else context.copy(validation = TxEnv.Validation.NonStatic)
              _ <- judge.nest(
                DijkstraLedger.dijkstraLedgerTransitionOn[F](utxo)(
                  LedgerEnv[Dijkstra](
                    env.ledgersSlotNo,
                    Some(env.ledgersEpochNo),
                    ix,
                    pp,
                    env.ledgersAccount
                  ),
                  stAnnTx,
                  txContext,
                  verdicts,
                  decoder
                )
              )
              next <-
                if validating then
                  val txsSize = Unsigned.wrapping[W32](
                    threaded.txsSize.value + DijkstraTx.originalBytesSize32(tx).value
                  )
                  val exUnits =
                    threaded.exUnits + t.getTotalExUnits[TxLevel.Top](tx)(using BothLevels.Top)
                  val refScriptsSize =
                    threaded.refScriptsSize + DijkstraUTxO.batchNonDistinctRefScriptsSize(utxo, tx)
                  for
                    _ <- Sts.runTest[F, EbLedgersPredFailure[Dijkstra]](
                      validateEbTxsSize(pp, txsSize)
                    )
                    _ <- Sts.runTest[F, EbLedgersPredFailure[Dijkstra]](
                      validateEbExUnits(pp, exUnits)
                    )
                    _ <- Sts.runTest[F, EbLedgersPredFailure[Dijkstra]](
                      validateEbRefScriptsSize(pp, refScriptsSize)
                    )
                  yield Threaded(
                    t.cacheStAnnTx[TxLevel.Top](stAnnTx)(using BothLevels.Top),
                    txsSize,
                    exUnits,
                    refScriptsSize
                  )
                else Monad[F].pure(threaded)
            yield next
          )
      }
    yield ()

  /** `dijkstraEbTransition` (`Dijkstra/Rules/Eb.hs:206-235`, cardano-ledger 8261c3ff): checks the
    * state's announcement (`EbWasNotAnnouncedInEB`, or [[validateEbReferences]] and
    * [[validateEbAnnouncementSlot]]); when failure-free, computes the epoch from `lastTickSlotNo`,
    * runs [[ebLedgersTransition]] and marks the announcement applied.
    */
  def dijkstraEbTransition[F[_]: Monad](
      lastTickSlotNo: SlotNo,
      pp: PParams[Dijkstra],
      account: ChainAccountState,
      eb: EndorserBlock,
      context: DijkstraUtxoContext,
      verdicts: Verdicts,
      decoder: ScriptDecoder[Id],
      slotToPOSIXTime: BigInt => Either[TranslationError, BigInt]
  )(using
      ask: Ask[F, Globals],
      state: Stateful[F, LedgerState[Dijkstra]],
      proposals: Stateful[F, Proposals[Dijkstra]],
      judge: Judge[F, EbPredFailure[Dijkstra]],
      events: Tell[F, Chain[LedgerEvent[Dijkstra]]],
      evaluator: ScriptEvaluator[F],
      unavailable: Raise[F, ScriptVerdictUnavailable],
      stateDefect: Raise[F, UtxoStateDefect],
      defect: Raise[F, LedgerDefect],
      poolDefect: Raise[F, PoolDefect],
      govDefect: Raise[F, GovDefect],
      deferral: Phase2Deferral[F, Dijkstra]
  ): F[Unit] =
    given Judge[F, EbLedgersPredFailure[Dijkstra]] =
      judge.contramap(EbPredFailure.EbLedgersFailure(_))
    for
      before <- state.get
      _ <- before.lastEbAnnouncement match
        case None =>
          Sts.failBecause[F, EbPredFailure[Dijkstra]](
            EbPredFailure.EbWasNotAnnouncedInEB(eb.references.hash)
          )
        case Some(ebA) =>
          Sts.runTest[F, EbPredFailure[Dijkstra]](validateEbReferences(pp, ebA, eb.references)) *>
            Sts.runTest[F, EbPredFailure[Dijkstra]](validateEbAnnouncementSlot(ebA, lastTickSlotNo))
      _ <- Sts.whenFailureFree[F, EbPredFailure[Dijkstra]](
        for
          globals <- ask.ask[Globals]
          epochNo = EpochNo.fromUnsigned(globals.epochOf(lastTickSlotNo.toBigInt).toLong)
          _ <- judge.nest(
            ebLedgersTransition[F](
              LedgersEnv[Dijkstra](lastTickSlotNo.toBigInt, epochNo, pp, account),
              eb,
              context,
              verdicts,
              decoder,
              slotToPOSIXTime
            )
          )
          _ <- state.modify(ls =>
            ls.copy(lastEbAnnouncement =
              ls.lastEbAnnouncement.map(EbAnnouncement.isApplied.replace(true))
            )
          )
        yield ()
      )
    yield ()

  /** The events a rule run with `EPDiscard` tells (`Dijkstra/Block.hs:167-168`, cardano-ledger
    * 8261c3ff): none kept.
    */
  private def discarded[F[_], Ev](using F: Applicative[F]): Tell[F, Chain[Ev]] =
    new Tell[F, Chain[Ev]]:
      val functor: Functor[F] = F
      def tell(events: Chain[Ev]): F[Unit] = F.unit

  /** `applyEndorserBlockNoValidation` (`Dijkstra/Block.hs:149-171`, cardano-ledger 8261c3ff): the
    * endorser block `eb` applied to the ledger state and the proposals the block that announced it
    * left, unticked, by [[dijkstraEbTransition]] with no predicate checked (`ValidateNone`) and its
    * events discarded (`EPDiscard`), once its references hold against the state's announcement
    * ([[referencesValidation]], raised as [[InvalidEndorserBlockReferences]] otherwise).
    */
  def applyEndorserBlockNoValidation[F[_]: Monad](
      lastTickSlotNo: SlotNo,
      pp: PParams[Dijkstra],
      account: ChainAccountState,
      eb: EndorserBlock,
      context: DijkstraUtxoContext,
      verdicts: Verdicts,
      decoder: ScriptDecoder[Id],
      slotToPOSIXTime: BigInt => Either[TranslationError, BigInt]
  )(using
      ask: Ask[F, Globals],
      state: Stateful[F, LedgerState[Dijkstra]],
      proposals: Stateful[F, Proposals[Dijkstra]],
      evaluator: ScriptEvaluator[F],
      unavailable: Raise[F, ScriptVerdictUnavailable],
      stateDefect: Raise[F, UtxoStateDefect],
      defect: Raise[F, LedgerDefect],
      poolDefect: Raise[F, PoolDefect],
      govDefect: Raise[F, GovDefect],
      invalid: Raise[F, InvalidEndorserBlockReferences]
  ): F[Unit] =
    given Judge[F, EbPredFailure[Dijkstra]] = Judge.validateNone
    given Tell[F, Chain[LedgerEvent[Dijkstra]]] = discarded
    // no script is evaluated (`ValidateNone`), so there is none to tell the run of
    given Phase2Deferral[F, Dijkstra] = Phase2Deferral.now
    for
      before <- state.get
      _ <- referencesValidation(pp, before.lastEbAnnouncement, eb.references).fold(Monad[F].unit)(
        failures =>
          invalid.raise[InvalidEndorserBlockReferences, Unit](
            InvalidEndorserBlockReferences(failures)
          )
      )
      _ <- dijkstraEbTransition[F](
        lastTickSlotNo,
        pp,
        account,
        eb,
        context.copy(validation = TxEnv.Validation.NonStatic),
        verdicts,
        decoder,
        slotToPOSIXTime
      )
    yield ()
