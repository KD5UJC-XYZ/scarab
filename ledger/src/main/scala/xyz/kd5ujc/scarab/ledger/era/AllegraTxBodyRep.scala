// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.era

import scala.collection.immutable.{SortedSet, TreeMap}
import cats.syntax.all.*
import xyz.kd5ujc.scarab.codec.{Bytes, Cbor, Node}
import xyz.kd5ujc.scarab.ledger.{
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
import xyz.kd5ujc.scarab.ledger.rules.Convert
import xyz.kd5ujc.scarab.ledger.state.{Coin, EraTag, Withdrawals}
import xyz.kd5ujc.scarab.protocol.Era as ProtocolEra

/** The transaction body the reference shares between Allegra and Mary (`data AllegraTxBodyRaw ma l
  * era`, cardano-ledger f649f975 `eras/allegra/impl/src/Cardano/Ledger/Allegra/TxBody.hs:94-106`;
  * `type MaryTxBodyRaw l = AllegraTxBodyRaw MultiAsset l MaryEra`,
  * `eras/mary/impl/src/Cardano/Ledger/Mary/TxBody.hs:86`), with the bytes it arrived as
  * (`MemoBytes`), whose hash is the transaction's id. Parameterised as the reference's is, by the
  * era `E`, whose outputs, certificates and update it holds, and by what it mints, `M`: nothing at
  * Allegra (`()`), a multi-asset at Mary. Its bodies are of the top level only (`STopTxOnly`,
  * `Allegra/TxBody.hs:167-168`, `Mary/TxBody.hs:167-168`). Each era's body is an opaque type over
  * it, so the representation is shared and the types are not; it has no `CanEqual`, so under strict
  * equality two of its values are compared only as the same era's. Made only by
  * [[AllegraTxBodyRep.read]].
  *
  * @param inputs
  *   the inputs (`atbrInputs`), in the ledger's `TxIn` order
  * @param vldt
  *   the validity interval (`atbrValidityInterval`): key 8 its start, key 3 its end
  */
final class AllegraTxBodyRep[E <: EraTag, M] private (
    val raw: Bytes,
    val inputs: SortedSet[TxIn],
    val outputs: Vector[TxOut[E]],
    val certs: Vector[TxCert[E]],
    val withdrawals: Withdrawals,
    val fee: Coin,
    val vldt: ValidityInterval,
    val update: Option[KeptUpdate[E]],
    val auxDataHash: Option[Bytes],
    val mint: M
):
  // Not a case class: its derived `Mirror` would make one from any fields, whatever its bytes.
  private def fields: Any =
    (raw, inputs, outputs, certs, withdrawals, fee, vldt, update, auxDataHash, mint)
  override def equals(that: Any): Boolean = that match
    case o: AllegraTxBodyRep[?, ?] => fields == o.fields
    case _                         => false
  override def hashCode(): Int = fields.hashCode
  override def toString: String = s"AllegraTxBodyRep($fields)"
  lazy val id: Bytes = xyz.kd5ujc.scarab.crypto.Blake2b.hash256.hash(raw)

object AllegraTxBodyRep:
  /** What differs between the eras' decoders of the body: the era and its decoder version, the
    * readers of an output, a certificate and the mint, and the mint of a body without key 9
    * (`mempty`, `emptyAllegraTxBodyRaw`, `Allegra/TxBody.hs:240-252`, cardano-ledger f649f975).
    */
  final case class Readers[E <: EraTag, M](
      era: ProtocolEra,
      output: Node => Either[EraTxError, TxOut[E]],
      cert: ShelleyTxCerts.Parsed => Either[EraTxError, TxCert[E]],
      mint: Node => Either[EraTxError, M],
      emptyMint: M,
      atVersion: Option[DecoderVersion] = None
  ):
    val version: DecoderVersion = atVersion.getOrElse(DecoderVersion.of(era))

  // `bodyFields`, `Allegra/TxBody.hs:194-222`, cardano-ledger f649f975
  private val known: Set[Int] = (0 to 9).toSet

  /** What the keys read so far set: the reference's `emptyAllegraTxBodyRaw`
    * (`Allegra/TxBody.hs:240-252`, cardano-ledger f649f975), each field set by its key; the inputs,
    * outputs and fee are required, so their defaults are never read.
    */
  private final case class Fields[E <: EraTag, M](
      inputs: Option[SortedSet[TxIn]],
      outputs: Option[Vector[TxOut[E]]],
      certs: Vector[TxCert[E]],
      withdrawals: Withdrawals,
      fee: Option[Coin],
      invalidHereafter: Option[BigInt],
      invalidBefore: Option[BigInt],
      update: Option[KeptUpdate[E]],
      auxDataHash: Option[Bytes],
      mint: M
  )

  /** A body from its bytes: `DecCBOR (AllegraTxBodyRaw ma l era)` (`SparseKeyed "AllegraTxBodyRaw"`
    * of `bodyFields` and the required keys 0 to 2, `Allegra/TxBody.hs:136-153`, cardano-ledger
    * f649f975) at the era's decoder version, 3 at Allegra and 4 at Mary. The keys are read as they
    * are written, as `decodeSparse` reads them
    * (`libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Decoding/Coders.hs:545-597`): a key
    * read before is refused (`duplicateKey`), then a key the era does not know (`invalidField`),
    * then its value is read; after the last key a body without its inputs, outputs or fee is
    * refused, by the first of them missing in that order (`unusedRequiredKeys`,
    * `Coders.hs:642-653`). Each value is read by the flat decoder's reader of its field at the
    * era's version, so each refuses what the flat decoder refuses, with its error. The bytes are
    * parsed once; an input that holds an empty indefinite list and that the plain parse refuses is
    * parsed again with the detached records a walk finds, as the flat decoder parses it
    * ([[DetachedRecords.read]]).
    */
  def decode[E <: EraTag, M](raw: Bytes, readers: Readers[E, M])(using
      EraPParamsToBabbage[E]
  ): Either[EraTxError, AllegraTxBodyRep[E, M]] =
    DetachedRecords
      .read(
        raw,
        Cbor.Limits.Unbounded,
        DetachedRecords.Shapes.body(readers.era, readers.version)
      )(e => EraTxError.Decode(LedgerDecodeError.Syntax(e)))(read(raw, _, readers))

  /** [[decode]] of a body's item, parsed already with no detached record in it. */
  def fromItem[E <: EraTag, M](n: Node, readers: Readers[E, M])(using
      EraPParamsToBabbage[E]
  ): Either[EraTxError, AllegraTxBodyRep[E, M]] =
    read(n.original, n, readers)

  private def read[E <: EraTag, M](raw: Bytes, root: Node, readers: Readers[E, M])(using
      EraPParamsToBabbage[E]
  ): Either[EraTxError, AllegraTxBodyRep[E, M]] =
    val what = DecodeField.TransactionBody
    def decode[A](r: Either[LedgerDecodeError, A]): Either[EraTxError, A] =
      r.leftMap(EraTxError.Decode(_))
    def required[A](a: Option[A], site: DecodeSite): Either[EraTxError, A] =
      a.toRight(EraTxError.Decode(LedgerDecodeError.MissingField(what, site)))
    val empty = Fields[E, M](
      None,
      None,
      Vector.empty,
      Withdrawals.empty,
      None,
      None,
      None,
      None,
      None,
      readers.emptyMint
    )
    for
      entries <- decode(CborRead.map(root, what))
      read <- entries.foldM((empty, Set.empty[Int])) { case ((fields, seen), (k, v)) =>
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
          set <- field(key, v, fields, readers)
        yield (set, seen + key)
      }
      fields = read._1
      inputs <- required(fields.inputs, DecodeField.Inputs)
      outputs <- required(fields.outputs, DecodeField.Outputs)
      fee <- required(fields.fee, DecodeField.Fee)
    yield AllegraTxBodyRep(
      raw,
      inputs,
      outputs,
      fields.certs,
      fields.withdrawals,
      fee,
      ValidityInterval(fields.invalidBefore, fields.invalidHereafter),
      fields.update,
      fields.auxDataHash,
      fields.mint
    )

  /** The value of `key`, one the era knows, read into `fields` (`bodyFields`,
    * `Allegra/TxBody.hs:194-222`, cardano-ledger f649f975) at the era's version: the inputs keep
    * the first of the elements alike, the certificates keep their repeats, and a repeated
    * withdrawal's account keeps its last amount.
    */
  private def field[E <: EraTag, M](
      key: Int,
      n: Node,
      fields: Fields[E, M],
      readers: Readers[E, M]
  )(using EraPParamsToBabbage[E]): Either[EraTxError, Fields[E, M]] =
    val version = readers.version
    given ByteStrings = ByteStrings.of(version)
    def decode[A](r: Either[LedgerDecodeError, A]): Either[EraTxError, A] =
      r.leftMap(EraTxError.Decode(_))
    key match
      case 0 =>
        decode(CborRead.set(n, DecodeField.Inputs, version)(TxIn.decode))
          .map(i => fields.copy(inputs = Some(SortedSet.from(i))))
      case 1 =>
        decode(CborRead.array(n, DecodeField.Outputs))
          .flatMap(_.traverse(readers.output))
          .map(o => fields.copy(outputs = Some(o)))
      case 2 => decode(CborRead.uint(n, DecodeField.Fee)).map(c => fields.copy(fee = Some(Coin(c))))
      case 3 =>
        decode(CborRead.uint(n, DecodeField.Ttl)).map(s => fields.copy(invalidHereafter = Some(s)))
      case 4 =>
        decode(
          CborRead
            .array(n, DecodeField.Certificates)
            .flatMap(_.traverse(ShelleyTxCerts.read(_, version)))
        ).flatMap(_.traverse(readers.cert))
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
      case 6 => decode(KeptUpdate.decodeAt[E](n, version)).map(u => fields.copy(update = Some(u)))
      case 7 =>
        decode(CborRead.bytesN(n, 32, DecodeField.AuxiliaryDataHash))
          .map(h => fields.copy(auxDataHash = Some(h)))
      case 8 =>
        decode(CborRead.uint(n, DecodeField.ValidityStart))
          .map(s => fields.copy(invalidBefore = Some(s)))
      case 9 => readers.mint(n).map(m => fields.copy(mint = m))
      // a key the era does not know was refused before its value is read
      case _ => Right(fields)
