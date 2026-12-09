// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.era

import scala.annotation.unused
import scala.collection.immutable.SortedMap
import cats.Id
import cats.syntax.all.*
import xyz.kd5ujc.scarab.codec.{Bytes, Cbor, Node, Unique, Value}
import xyz.kd5ujc.scarab.ledger.{
  ByteStrings,
  CborRead,
  DecodeField,
  DecoderVersion,
  DetachedRecords,
  LedgerDecodeError,
  Metadatum,
  Unsigned
}
import xyz.kd5ujc.scarab.ledger.state.EraTag
import xyz.kd5ujc.scarab.plutus.ScriptDecoder
import xyz.kd5ujc.scarab.protocol.Era as ProtocolEra

/** The auxiliary data the reference shares between Allegra and Mary (`AllegraTxAuxData era`, a
  * `MemoBytes` of `AllegraTxAuxDataRaw era`, the metadata and the native scripts, cardano-ledger
  * f649f975 `eras/allegra/impl/src/Cardano/Ledger/Allegra/TxAuxData.hs:81-89, 133`; Mary's is
  * Allegra's, `eras/mary/impl/src/Cardano/Ledger/Mary/TxAuxData.hs:28`), with the bytes it arrived
  * as, which the body's auxiliary data hash is over. Parameterised by the era's native script `S`.
  * Each era's auxiliary data is an opaque type over it; it has no `CanEqual`, so under strict
  * equality two of its values are compared only as the same era's. Made only by
  * [[AllegraTxAuxDataRep.decode]].
  *
  * @param metadata
  *   by label (a `Word64`)
  * @param nativeScripts
  *   the native scripts, in the order read (a `StrictSeq`)
  */
final class AllegraTxAuxDataRep[S] private (
    val raw: Bytes,
    val metadata: SortedMap[Unsigned[Unsigned.Width.W64], Metadatum],
    val nativeScripts: Vector[S]
):
  // Not a case class: its derived `Mirror` would make one from any fields, whatever its bytes.
  private def fields: Any = (raw, metadata, nativeScripts)
  override def equals(that: Any): Boolean = that match
    case o: AllegraTxAuxDataRep[?] => fields == o.fields
    case _                         => false
  override def hashCode(): Int = fields.hashCode
  override def toString: String = s"AllegraTxAuxDataRep($fields)"

object AllegraTxAuxDataRep:
  private given Ordering[Unsigned[Unsigned.Width.W64]] = Ordering.by(_.value)

  /** Auxiliary data of `era` from its bytes: `DecCBOR (Annotator (AllegraTxAuxDataRaw era))`
    * (`Allegra/TxAuxData.hs:185-210`, cardano-ledger f649f975) at the era's decoder version, 3 at
    * Allegra and 4 at Mary. A map is the metadata alone, with no native scripts (`decodeFromMap`);
    * a list is the `RecD` record of two, a definite list of two checked before its fields
    * ([[CborRead.record]]), the metadata and the native scripts (`decodeFromList`), each script
    * read by the era's reader `script`; any other item is refused (`fail`), as the flat reader
    * refuses it ([[xyz.kd5ujc.scarab.ledger.AuxiliaryScripts.read]]). Each label is a `Word64` and
    * its metadatum read by `decodeMetadatum`
    * (`libs/cardano-ledger-core/src/Cardano/Ledger/Metadata.hs:153-222`), its strings bounded to 64
    * bytes from version 3; below version 9 a label written twice keeps its last metadatum
    * (`Map.fromList`). The bytes are parsed once; an input that holds an empty indefinite list and
    * that the plain parse refuses is parsed again with the detached records a walk finds
    * ([[DetachedRecords.read]]).
    */
  def decode[S](raw: Bytes, era: ProtocolEra)(
      script: Node => ByteStrings ?=> Either[LedgerDecodeError, S]
  ): Either[EraTxError, AllegraTxAuxDataRep[S]] =
    decodeAt(raw, era, DecoderVersion.of(era))(script)

  def decodeAt[S](raw: Bytes, era: ProtocolEra, version: DecoderVersion)(
      script: Node => ByteStrings ?=> Either[LedgerDecodeError, S]
  ): Either[EraTxError, AllegraTxAuxDataRep[S]] =
    DetachedRecords
      .read(
        raw,
        Cbor.Limits.Unbounded,
        DetachedRecords.Shapes.auxiliaryDataAt(era, version.value)
      )(LedgerDecodeError.Syntax(_))(read(_, version)(script))
      .bimap(EraTxError.Decode(_), (m, s) => AllegraTxAuxDataRep(raw, m, s))

  /** [[decode]] of auxiliary data's item, parsed already with no detached record in it. */
  def fromItem[S](n: Node, era: ProtocolEra)(
      script: Node => ByteStrings ?=> Either[LedgerDecodeError, S]
  ): Either[EraTxError, AllegraTxAuxDataRep[S]] =
    fromItemAt(n, DecoderVersion.of(era))(script)

  def fromItemAt[S](n: Node, version: DecoderVersion)(
      script: Node => ByteStrings ?=> Either[LedgerDecodeError, S]
  ): Either[EraTxError, AllegraTxAuxDataRep[S]] =
    read(n, version)(script)
      .bimap(EraTxError.Decode(_), (m, s) => AllegraTxAuxDataRep(n.original, m, s))

  private def read[S](node: Node, version: DecoderVersion)(
      script: Node => ByteStrings ?=> Either[LedgerDecodeError, S]
  ): Either[
    LedgerDecodeError,
    (SortedMap[Unsigned[Unsigned.Width.W64], Metadatum], Vector[S])
  ] =
    given ByteStrings = ByteStrings.of(version)
    def metadata(n: Node) =
      CborRead
        .map(n, DecodeField.Metadata)
        .flatMap(
          _.traverse((label, value) =>
            (
              Unsigned.read[Unsigned.Width.W64](label, DecodeField.MetadataLabel),
              Metadatum.decode(value, version)
            ).tupled
          )
        )
        .flatMap(entries =>
          Either.cond(
            !version.atLeast(9) || !Unique.repeats(entries.map(_._1.value)),
            SortedMap.from(entries),
            LedgerDecodeError.DuplicateKey(DecodeField.MetadataLabels)
          )
        )
    node.value match
      case _: Value.Map => metadata(node).map(_ -> Vector.empty)
      case _: Value.Arr =>
        CborRead
          .record(node, 2, DecodeField.AuxiliaryData)
          .flatMap(xs =>
            (
              metadata(xs(0)),
              CborRead
                .array(xs(1), DecodeField.AuxiliaryNativeScripts)
                .flatMap(_.traverse(script(_)))
            ).tupled
          )
      case other =>
        Left(
          LedgerDecodeError.Expected(
            DecodeField.AuxiliaryData,
            LedgerDecodeError.Shape.ArrayOrMap,
            other
          )
        )

  /** `EraTxAuxData era` and `AllegraEraTxAuxData era` of Allegra and Mary
    * (`Allegra/TxAuxData.hs:97-125`, `Mary/TxAuxData.hs:27-37`, cardano-ledger f649f975), written
    * once over the representation: the metadata, the native scripts, and a validation that holds
    * for any (`validateTxAuxData _ _ (AllegraTxAuxData _ as) = as `deepseq` True`), as the scripts
    * were read whole. Only the file that defines the era's opaque auxiliary data can give the
    * evidence `rep`.
    */
  final class Instance[E <: EraTag](using
      rep: TxAuxData[E] =:= AllegraTxAuxDataRep[NativeScript[E]]
  ) extends AllegraEraTxAuxData[E]:
    override def metadata(aux: TxAuxData[E]): SortedMap[Unsigned[Unsigned.Width.W64], Metadatum] =
      rep(aux).metadata
    override def originalBytes(aux: TxAuxData[E]): Bytes = rep(aux).raw
    override def nativeScripts(aux: TxAuxData[E]): Vector[NativeScript[E]] =
      rep(aux).nativeScripts
    override def validateTxAuxData(
        @unused decoder: ScriptDecoder[Id],
        @unused stAnnTxCache: StAnnTxCache[E],
        @unused pv: ProtVer,
        @unused aux: TxAuxData[E]
    ): Either[UnavailableScript, Boolean] = Right(true)
