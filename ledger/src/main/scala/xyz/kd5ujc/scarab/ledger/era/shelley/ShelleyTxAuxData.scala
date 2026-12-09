// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.era.shelley

import scala.annotation.unused
import scala.collection.immutable.SortedMap
import cats.Id
import cats.syntax.all.*
import xyz.kd5ujc.scarab.codec.{Bytes, Cbor, Node, Unique, Value}
import xyz.kd5ujc.scarab.ledger.{
  CborRead,
  DecodeField,
  DecoderVersion,
  DetachedRecords,
  LedgerDecodeError,
  Metadatum,
  Unsigned
}
import xyz.kd5ujc.scarab.ledger.era.{EraTxAuxData, EraTxError, ProtVer, UnavailableScript}
import xyz.kd5ujc.scarab.ledger.state.Shelley
import xyz.kd5ujc.scarab.plutus.ScriptDecoder
import xyz.kd5ujc.scarab.protocol.Era

/** Shelley's auxiliary data: `ShelleyTxAuxData ShelleyEra` (`newtype ShelleyTxAuxData era =
  * MkShelleyTxAuxData (MemoBytes (ShelleyTxAuxDataRaw era))` over the metadata by label,
  * cardano-ledger f649f975 `eras/shelley/impl/src/Cardano/Ledger/Shelley/TxAuxData.hs:52-76`), with
  * the bytes it arrived as, which the body's auxiliary data hash is over. Shelley's alone: the eras
  * after it have auxiliary data of their own. Made only by [[ShelleyTxAuxData.decode]].
  *
  * @param metadata
  *   by label (a `Word64`)
  */
final class ShelleyTxAuxData private (
    val raw: Bytes,
    val metadata: SortedMap[Unsigned[Unsigned.Width.W64], Metadatum]
):
  // Not a case class: its derived `Mirror` would make one from any fields, whatever its bytes.
  private def fields: Any = (raw, metadata)
  override def equals(that: Any): Boolean = that match
    case o: ShelleyTxAuxData => fields == o.fields
    case _                   => false
  override def hashCode(): Int = fields.hashCode
  override def toString: String = s"ShelleyTxAuxData($fields)"

object ShelleyTxAuxData:
  given CanEqual[ShelleyTxAuxData, ShelleyTxAuxData] = CanEqual.derived

  private given Ordering[Unsigned[Unsigned.Width.W64]] = Ordering.by(_.value)

  private val version = DecoderVersion.of(Era.Shelley)

  /** Shelley's auxiliary data from its bytes: `DecCBOR (Annotator (ShelleyTxAuxData era))` (`Mem`
    * of `ShelleyTxAuxDataRaw`, whose decoder is the map's, `Shelley/TxAuxData.hs:65-86`,
    * cardano-ledger f649f975) at Shelley's decoder version, 2: a metadata map alone, each label a
    * `Word64` and its metadatum read by `decodeMetadatum`
    * (`libs/cardano-ledger-core/src/Cardano/Ledger/Metadata.hs:153-222`), whose strings have no
    * bound below version 3 ([[Metadatum.decode]]). Below version 9 a label written twice keeps its
    * last metadatum (`Map.fromList`). Any other item is refused as the flat reader refuses it
    * ([[xyz.kd5ujc.scarab.ledger.AuxiliaryScripts.read]]). The bytes are parsed once; an input that
    * holds an empty indefinite list and that the plain parse refuses is parsed again with the
    * detached records a walk finds ([[DetachedRecords.read]]).
    */
  def decode(raw: Bytes): Either[EraTxError, ShelleyTxAuxData] = decodeAt(raw, version)

  /** [[decode]] at `version`, as `decodeFull'` reads at an explicit decoder version. */
  private[ledger] def decodeAt(
      raw: Bytes,
      version: DecoderVersion
  ): Either[EraTxError, ShelleyTxAuxData] =
    DetachedRecords
      .read(
        raw,
        Cbor.Limits.Unbounded,
        DetachedRecords.Shapes.auxiliaryDataAt(Era.Shelley, version.value)
      )(LedgerDecodeError.Syntax(_))(metadata(_, version))
      .bimap(EraTxError.Decode(_), ShelleyTxAuxData(raw, _))

  /** [[decode]] of auxiliary data's item, parsed already with no detached record in it
    * ([[ShelleyTx.fromEnvelope]]).
    */
  private[shelley] def fromItem(n: Node): Either[EraTxError, ShelleyTxAuxData] =
    fromItemAt(n, version)

  private[shelley] def fromItemAt(
      n: Node,
      version: DecoderVersion
  ): Either[EraTxError, ShelleyTxAuxData] =
    metadata(n, version).bimap(EraTxError.Decode(_), ShelleyTxAuxData(n.original, _))

  private def metadata(
      node: Node,
      version: DecoderVersion
  ): Either[LedgerDecodeError, SortedMap[Unsigned[Unsigned.Width.W64], Metadatum]] =
    node.value match
      case _: Value.Map =>
        CborRead
          .map(node, DecodeField.Metadata)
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
      case other =>
        Left(
          LedgerDecodeError.Expected(DecodeField.AuxiliaryData, LedgerDecodeError.Shape.Map, other)
        )

  /** `EraTxAuxData ShelleyEra` (`Shelley/TxAuxData.hs:88-97`, cardano-ledger f649f975): the
    * metadata, and a validation that holds for any (`validateTxAuxData _ _ _ = True`).
    */
  val instance: EraTxAuxData[Shelley] = new EraTxAuxData[Shelley]:
    override def metadata(
        aux: ShelleyTxAuxData
    ): SortedMap[Unsigned[Unsigned.Width.W64], Metadatum] = aux.metadata
    override def originalBytes(aux: ShelleyTxAuxData): Bytes = aux.raw
    override def validateTxAuxData(
        @unused decoder: ScriptDecoder[Id],
        @unused stAnnTxCache: Unit,
        @unused pv: ProtVer,
        @unused aux: ShelleyTxAuxData
    ): Either[UnavailableScript, Boolean] = Right(true)
