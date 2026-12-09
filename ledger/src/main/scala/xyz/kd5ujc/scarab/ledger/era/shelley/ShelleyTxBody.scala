// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.era.shelley

import scala.collection.immutable.{SortedSet, TreeMap}
import cats.syntax.all.*
import xyz.kd5ujc.scarab.codec.{Bytes, Cbor, Node}
import xyz.kd5ujc.scarab.ledger.{
  Address,
  ByteStrings,
  CborRead,
  DecodeField,
  DecodeSite,
  DecoderVersion,
  DetachedRecords,
  LedgerDecodeError,
  RewardAccount,
  TxIn
}
import xyz.kd5ujc.scarab.ledger.era.{
  EraTxError,
  EraTxOut,
  KeptUpdate,
  LedgerLevelTxInfo,
  ShelleyEraTxBodyExactShelley,
  ShelleyEraTxCertToBabbage,
  ShelleyTxCerts,
  TopOnly,
  TxBody,
  TxLevel
}
import xyz.kd5ujc.scarab.ledger.rules.Convert
import xyz.kd5ujc.scarab.ledger.state.{Coin, Shelley, SlotNo, Withdrawals}
import xyz.kd5ujc.scarab.protocol.{Era, StateLayout}

/** A Shelley transaction body: `TxBody TopTx ShelleyEra` (`data ShelleyTxBodyRaw`, cardano-ledger
  * f649f975 `eras/shelley/impl/src/Cardano/Ledger/Shelley/TxBody.hs:105-116`), with the bytes it
  * arrived as (`MemoBytes`, `:211`), whose hash is the transaction's id. Its outputs are Shelley
  * outputs, its certificates Shelley certificates in the order read (a `StrictSeq`, repeats kept),
  * its time to live the last slot it is valid in, and its update proposal the typed one with the
  * bytes the node stores it by ([[KeptUpdate]]). Shelley's bodies are of the top level only
  * (`STopTxOnly`, `:118-119`). Made only by [[ShelleyTxBody.decode]].
  *
  * @param inputs
  *   the inputs (`stbrInputs`), in the ledger's `TxIn` order
  * @param ttl
  *   the time to live (`stbrTtl`), a key the body must have
  */
final class ShelleyTxBody private (
    val raw: Bytes,
    val inputs: SortedSet[TxIn],
    val outputs: Vector[ShelleyTxOut],
    val certs: Vector[ShelleyTxCert],
    val withdrawals: Withdrawals,
    val fee: Coin,
    val ttl: SlotNo,
    val update: Option[KeptUpdate[Shelley]],
    val auxDataHash: Option[Bytes]
):
  // Not a case class: its derived `Mirror` would make one from any fields, whatever its bytes.
  private def fields: Any =
    (raw, inputs, outputs, certs, withdrawals, fee, ttl.toBigInt, update, auxDataHash)
  override def equals(that: Any): Boolean = that match
    case o: ShelleyTxBody => fields == o.fields
    case _                => false
  override def hashCode(): Int = fields.hashCode
  override def toString: String = s"ShelleyTxBody($fields)"
  lazy val id: Bytes = xyz.kd5ujc.scarab.crypto.Blake2b.hash256.hash(raw)

object ShelleyTxBody:
  given CanEqual[ShelleyTxBody, ShelleyTxBody] = CanEqual.derived

  private val version: DecoderVersion = DecoderVersion.of(Era.Shelley)

  // `boxBody`, `Shelley/TxBody.hs:155-164`, cardano-ledger f649f975
  private val known: Set[Int] = (0 to 7).toSet

  /** What the keys read so far set: the reference's `basicShelleyTxBodyRaw` (`:186-197`), each
    * field set by its key. The time to live's default, the largest slot, is never read: the key is
    * required.
    */
  private final case class Fields(
      inputs: Option[SortedSet[TxIn]] = None,
      outputs: Option[Vector[ShelleyTxOut]] = None,
      certs: Vector[ShelleyTxCert] = Vector.empty,
      withdrawals: Withdrawals = Withdrawals.empty,
      fee: Option[Coin] = None,
      ttl: Option[SlotNo] = None,
      update: Option[KeptUpdate[Shelley]] = None,
      auxDataHash: Option[Bytes] = None
  )

  /** A Shelley body from its bytes: `DecCBOR (ShelleyTxBodyRaw l ShelleyEra)` (`SparseKeyed
    * "TxBody"` of `boxBody` and the required keys 0 to 3, `Shelley/TxBody.hs:134-142`,
    * cardano-ledger f649f975) at Shelley's decoder version, 2. The keys are read as they are
    * written, as `decodeSparse` reads them (`libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/
    * Decoding/Coders.hs:545-597`): a key read before is refused (`duplicateKey`), then a key
    * Shelley does not know (`invalidField`), then its value is read; after the last key a body
    * without its inputs, outputs, fee or time to live is refused, by the first of them missing in
    * that order (`unusedRequiredKeys`, `Coders.hs:642-653`, whose message names each one). Each
    * value is read by the flat decoder's reader of its field at version 2, so each refuses what the
    * flat decoder refuses, with its error. The bytes are parsed once; an input that holds an empty
    * indefinite list and that the plain parse refuses is parsed again with the detached records a
    * walk finds, as the flat decoder parses it ([[DetachedRecords.read]]). A pool's parameters are
    * read in `layout`, the layout of the build that reads it ([[ShelleyTxCert.build]]).
    */
  def decode(raw: Bytes, layout: StateLayout): Either[EraTxError, ShelleyTxBody] =
    decodeAt(raw, layout, version)

  /** [[decode]] at `version`, as `decodeFull'` reads at an explicit decoder version. */
  private[scarab] def decodeAt(
      raw: Bytes,
      layout: StateLayout,
      version: DecoderVersion
  ): Either[EraTxError, ShelleyTxBody] =
    DetachedRecords
      .read(raw, Cbor.Limits.Unbounded, DetachedRecords.Shapes.body(Era.Shelley, version))(e =>
        EraTxError.Decode(LedgerDecodeError.Syntax(e))
      )(read(raw, _, layout, version))

  /** [[decode]] of a body's item, parsed already with no detached record in it
    * ([[ShelleyTx.fromEnvelope]]).
    */
  private[shelley] def fromItem(n: Node, layout: StateLayout): Either[EraTxError, ShelleyTxBody] =
    fromItemAt(n, layout, version)

  private[shelley] def fromItemAt(
      n: Node,
      layout: StateLayout,
      version: DecoderVersion
  ): Either[EraTxError, ShelleyTxBody] =
    read(n.original, n, layout, version)

  private def read(
      raw: Bytes,
      root: Node,
      layout: StateLayout,
      version: DecoderVersion
  ): Either[EraTxError, ShelleyTxBody] =
    val what = DecodeField.TransactionBody
    def decode[A](r: Either[LedgerDecodeError, A]): Either[EraTxError, A] =
      r.leftMap(EraTxError.Decode(_))
    def required[A](a: Option[A], site: DecodeSite): Either[EraTxError, A] =
      a.toRight(EraTxError.Decode(LedgerDecodeError.MissingField(what, site)))
    for
      entries <- decode(CborRead.map(root, what))
      read <- entries.foldM((Fields(), Set.empty[Int])) { case ((fields, seen), (k, v)) =>
        for
          key <- decode(
            CborRead
              .uint(k, what / DecodeSite.Qualifier.Key)
              .flatMap(key =>
                Either.cond(key.isValidInt, key.toInt, LedgerDecodeError.UnknownKey(what, key))
              )
          )
          _ <- Either.cond(
            !seen.contains(key),
            (),
            EraTxError.Decode(LedgerDecodeError.DuplicateKey(what))
          )
          _ <- Either.cond(
            known.contains(key),
            (),
            EraTxError.Decode(LedgerDecodeError.UnknownFields(what, Set(key)))
          )
          set <- field(key, v, fields, layout, version)
        yield (set, seen + key)
      }
      fields = read._1
      inputs <- required(fields.inputs, DecodeField.Inputs)
      outputs <- required(fields.outputs, DecodeField.Outputs)
      fee <- required(fields.fee, DecodeField.Fee)
      ttl <- required(fields.ttl, DecodeField.Ttl)
    yield ShelleyTxBody(
      raw,
      inputs,
      outputs,
      fields.certs,
      fields.withdrawals,
      fee,
      ttl,
      fields.update,
      fields.auxDataHash
    )

  /** The value of `key`, one Shelley knows, read into `fields` (`boxBody`,
    * `Shelley/TxBody.hs:155-164`, cardano-ledger f649f975) at version 2 ([[decode]]): the inputs
    * keep the first of the elements alike, the certificates keep their repeats, and a repeated
    * withdrawal's account keeps its last amount.
    */
  private def field(
      key: Int,
      n: Node,
      fields: Fields,
      layout: StateLayout,
      version: DecoderVersion
  ): Either[EraTxError, Fields] =
    given ByteStrings = ByteStrings.of(version)
    val mode = Address.Mode.at(version)
    def decode[A](r: Either[LedgerDecodeError, A]): Either[EraTxError, A] =
      r.leftMap(EraTxError.Decode(_))
    key match
      case 0 =>
        decode(CborRead.set(n, DecodeField.Inputs, version)(TxIn.decode))
          .map(i => fields.copy(inputs = Some(SortedSet.from(i))))
      case 1 =>
        decode(CborRead.array(n, DecodeField.Outputs))
          .flatMap(_.traverse(ShelleyTxOut.read(_, mode)))
          .map(o => fields.copy(outputs = Some(o)))
      case 2 => decode(CborRead.uint(n, DecodeField.Fee)).map(c => fields.copy(fee = Some(Coin(c))))
      case 3 =>
        decode(CborRead.uint(n, DecodeField.Ttl))
          .flatMap(s => SlotNo.fromBigInt(s).leftMap(EraTxError.Vocab(_)))
          .map(s => fields.copy(ttl = Some(s)))
      case 4 =>
        decode(
          CborRead
            .array(n, DecodeField.Certificates)
            .flatMap(_.traverse(ShelleyTxCerts.read(_, version)))
        ).flatMap(_.traverse(ShelleyTxCert.build(_, layout, version)))
          .map(c => fields.copy(certs = c))
      case 5 =>
        decode(
          CborRead
            .map(n, DecodeField.Withdrawals)
            .flatMap(_.traverse { case (k, v) =>
              (
                CborRead.bytes(k, DecodeField.WithdrawalAccount).flatMap(RewardAccount.decode),
                CborRead.uint(v, DecodeField.Withdrawal).map(Coin(_))
              ).tupled
            })
            .flatMap(ws =>
              if version.atLeast(9) then
                CborRead.unique(ws.map(_._1), DecodeField.Withdrawals).as(ws)
              else Right(ws)
            )
        ).flatMap(ws =>
          // below version 9 an account written twice keeps its last amount (`Map.fromList`)
          Convert.withdrawals(TreeMap.from(ws)).leftMap(EraTxError.Vocab(_))
        ).map(w => fields.copy(withdrawals = w))
      case 6 =>
        decode(KeptUpdate.decodeAt[Shelley](n, version)).map(u => fields.copy(update = Some(u)))
      case 7 =>
        decode(CborRead.bytesN(n, 32, DecodeField.AuxiliaryDataHash))
          .map(h => fields.copy(auxDataHash = Some(h)))
      // a key Shelley does not know was refused before its value is read
      case _ => Right(fields)

  /** `EraTxBody ShelleyEra` and `ShelleyEraTxBody ShelleyEra` (`Shelley/TxBody.hs:210-262`,
    * cardano-ledger f649f975), with the time to live of Shelley alone.
    */
  val instance: ShelleyEraTxBodyExactShelley[Shelley] { type Level[L <: TxLevel] = TopOnly[L] } =
    new ShelleyEraTxBodyExactShelley[Shelley]:
      type Level[L <: TxLevel] = TopOnly[L]
      override def top: TopOnly[TxLevel.Top] = TopOnly.Top
      override def levelOf[L <: TxLevel](level: LedgerLevelTxInfo[L, Shelley]): TopOnly[L] =
        // the information's sub-transactions are none at Shelley, which has no script context: only
        // the level is read
        level match
          case _: LedgerLevelTxInfo.LedgerTopTxInfo[?] => TopOnly.Top
      override def outputsOf: EraTxOut[Shelley] = ShelleyTxOut.instance
      override def certsOf: ShelleyEraTxCertToBabbage[Shelley] = ShelleyTxCert.instance
      override def id[L <: TxLevel](body: TxBody[L, Shelley])(using l: TopOnly[L]): Bytes =
        l match
          case TopOnly.Top => body.id
      override def inputs[L <: TxLevel](body: TxBody[L, Shelley])(using
          l: TopOnly[L]
      ): SortedSet[TxIn] =
        l match
          case TopOnly.Top => body.inputs
      override def outputs[L <: TxLevel](body: TxBody[L, Shelley])(using
          l: TopOnly[L]
      ): Vector[ShelleyTxOut] =
        l match
          case TopOnly.Top => body.outputs
      override def fee(body: ShelleyTxBody): Coin = body.fee
      override def withdrawals[L <: TxLevel](body: TxBody[L, Shelley])(using
          l: TopOnly[L]
      ): Withdrawals =
        l match
          case TopOnly.Top => body.withdrawals
      override def auxDataHash[L <: TxLevel](body: TxBody[L, Shelley])(using
          l: TopOnly[L]
      ): Option[Bytes] =
        l match
          case TopOnly.Top => body.auxDataHash
      override def certs[L <: TxLevel](body: TxBody[L, Shelley])(using
          l: TopOnly[L]
      ): Vector[ShelleyTxCert] =
        l match
          case TopOnly.Top => body.certs
      // `allInputsTxBodyF = inputsTxBodyL`, `Shelley/TxBody.hs:220`, cardano-ledger f649f975
      override def allInputs(body: ShelleyTxBody): SortedSet[TxIn] = body.inputs
      // `spendableInputsTxBodyF = inputsTxBodyL`, `Shelley/TxBody.hs:217`, cardano-ledger f649f975
      override def spendableInputs[L <: TxLevel](body: TxBody[L, Shelley])(using
          l: TopOnly[L]
      ): SortedSet[TxIn] =
        l match
          case TopOnly.Top => body.inputs
      // `updateTxBodyL`, `Shelley/TxBody.hs:260-262`, cardano-ledger f649f975, with the bytes the
      // node keeps the proposal by
      override def keptUpdate(body: ShelleyTxBody): Option[KeptUpdate[Shelley]] = body.update
      // `ttlTxBodyL`, `Shelley/TxBody.hs:256-258`, cardano-ledger f649f975
      override def ttl(body: ShelleyTxBody): SlotNo = body.ttl
