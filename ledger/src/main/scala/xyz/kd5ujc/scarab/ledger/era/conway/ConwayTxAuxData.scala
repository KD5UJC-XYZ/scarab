// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.era.conway

import scala.collection.immutable.SortedMap
import cats.data.NonEmptyVector
import cats.syntax.all.*
import xyz.kd5ujc.scarab.codec.{Bytes, Cbor, Node, Unique}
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
import xyz.kd5ujc.scarab.plutus.PlutusLanguage
import xyz.kd5ujc.scarab.ledger.era.{AlonzoEraTxAuxData, AlonzoTxAuxDataRep, EraTxError}
import xyz.kd5ujc.scarab.ledger.state.Conway
import xyz.kd5ujc.scarab.protocol.Era

/** Conway's auxiliary data: `AlonzoTxAuxData ConwayEra` (`type TxAuxData ConwayEra =
  * AlonzoTxAuxData ConwayEra`, `eras/conway/impl/src/Cardano/Ledger/Conway/TxAuxData.hs:24`,
  * cardano-ledger f649f975), the representation Alonzo's auxiliary data has
  * ([[AlonzoTxAuxDataRep]]) with Conway's native scripts, a type of its own. Its Plutus scripts
  * arrive in the encoded map's order, each list in its order. Made only by
  * [[ConwayTxAuxData.decode]].
  */
opaque type ConwayTxAuxData = AlonzoTxAuxDataRep[ConwayTimelock]

object ConwayTxAuxData extends AlonzoTxAuxDataRep.Fields[ConwayTxAuxData, ConwayTimelock]:
  given CanEqual[ConwayTxAuxData, ConwayTxAuxData] = CanEqual.derived

  // the languages in `Language`'s order, as `Map Language` keeps them
  private given Ordering[PlutusLanguage] = Ordering.by(_.id)

  private given Ordering[Unsigned[Unsigned.Width.W64]] = Ordering.by(_.value)

  private val version = DecoderVersion.of(Era.Conway)

  /** Conway's auxiliary data from its bytes, read in one pass (#85): `DecCBOR (Annotator
    * (AlonzoTxAuxDataRaw era))` at decoder version 9, in any of the three forms Conway reads,
    * chosen by the token (`decodeTxAuxDataByTokenType`,
    * `eras/alonzo/impl/src/Cardano/Ledger/Alonzo/TxAuxData.hs:215-312`, cardano-ledger f649f975): a
    * metadata map, the `[metadata, native scripts]` record (`RecD` below version 12), or the map
    * tagged 259 (`SparseKeyed "AlonzoTxAuxData"` of `auxDataField`). The bytes are parsed once and
    * each metadatum and native script read once into Conway's types; an input that holds an empty
    * indefinite list and that the plain parse refuses is parsed again with the detached records a
    * walk finds, as the flat decoder parses it ([[DetachedRecords.read]]).
    *
    * The tagged map's entries are processed in wire order (`SparseKeyed` / `applyField` order,
    * `Coders.hs:565-583`, `Alonzo/TxAuxData.hs:260-301`): each key is read as a `Word` and refused
    * if already seen before its own value is read, then its value is decoded (or an unknown key
    * refused) before advancing to the next entry; Conway's native-script reader is the flat one's.
    * The labels become `Word64` values last, as the projection made them.
    */
  def decode(raw: Bytes): Either[EraTxError, ConwayTxAuxData] = decodeAt(raw, version)

  /** [[decode]] at `version`, as `decodeFull'` reads at an explicit decoder version. */
  private[ledger] def decodeAt(
      raw: Bytes,
      version: DecoderVersion,
      layout: xyz.kd5ujc.scarab.protocol.StateLayout =
        xyz.kd5ujc.scarab.protocol.StateLayout.Node11_1
  ): Either[EraTxError, ConwayTxAuxData] =
    DetachedRecords
      .read(
        raw,
        Cbor.Limits.Unbounded,
        DetachedRecords.Shapes.auxiliaryDataAt(Era.Conway, version.value)
      )(LedgerDecodeError.Syntax(_))(read(_, version, layout))
      .flatMap(project(raw, _))
      .leftMap(EraTxError.Decode(_))

  /** [[decode]] of auxiliary data's item, parsed already with no detached record in it
    * ([[ConwayTx.fromEnvelope]]).
    */
  private[conway] def fromItem(n: Node): Either[EraTxError, ConwayTxAuxData] =
    fromItemAt(n, version)

  private[conway] def fromItemAt(
      n: Node,
      version: DecoderVersion,
      layout: xyz.kd5ujc.scarab.protocol.StateLayout =
        xyz.kd5ujc.scarab.protocol.StateLayout.Node11_1
  ): Either[EraTxError, ConwayTxAuxData] =
    read(n, version, layout).flatMap(project(n.original, _)).leftMap(EraTxError.Decode(_))

  /** What the first phase read: each label's item and its metadatum, the native scripts, and the
    * Plutus scripts of each key, in the order the keys are written.
    */
  private final case class Read(
      metadata: Vector[(Node, Metadatum)],
      native: Vector[ConwayTimelock],
      plutus: Vector[(PlutusLanguage, Vector[Bytes])]
  )

  // The first phase: the flat reader of an Alonzo-family item (`Alonzo/TxAuxData.hs:277-300`,
  // cardano-ledger f649f975).
  private def read(
      node: Node,
      version: DecoderVersion,
      layout: xyz.kd5ujc.scarab.protocol.StateLayout
  ): Either[LedgerDecodeError, Read] =
    given ByteStrings = ByteStrings.forLayout(version, layout)
    def plutus(language: PlutusLanguage, minimum: Int, value: Node, newest: Int = 11) =
      if !version.atLeast(minimum) then
        Left(
          LedgerDecodeError.NumberOutOfRange(
            DecodeField.AuxiliaryScriptProtocol,
            version.value,
            minimum,
            newest
          )
        )
      else
        CborRead
          .array(value, DecodeField.AuxiliaryPlutusScripts)
          .flatMap(_.traverse(CborRead.bytes(_, DecodeField.AuxiliaryPlutusScript)))
          .map(language -> _)
    CborRead.auxiliaryForm(node, 259, DecodeField.AuxiliaryData)(
      onMap = readMetadata(node, version).map(Read(_, Vector.empty, Vector.empty)),
      onArr = CborRead
        .record(node, 2, DecodeField.AuxiliaryData, version)
        .flatMap(xs =>
          (readMetadata(xs(0), version), readNative(xs(1))).mapN(Read(_, _, Vector.empty))
        ),
      onTagged = contents =>
        CborRead
          .map(contents, DecodeField.AuxiliaryData)
          .flatMap(
            _.foldM((Read(Vector.empty, Vector.empty, Vector.empty), Set.empty[BigInt])) {
              case ((r, seen), (k, value)) =>
                for
                  key <- CborRead.uint(k, DecodeField.AuxiliaryField)
                  _ <- Either.cond(
                    !seen.contains(key),
                    (),
                    LedgerDecodeError.DuplicateKey(DecodeField.AuxiliaryData)
                  )
                  next <-
                    if key == 0 then readMetadata(value, version).map(m => r.copy(metadata = m))
                    else if key == 1 then readNative(value).map(n => r.copy(native = n))
                    else if key == 2 then
                      plutus(PlutusLanguage.V1, 5, value).map(p => r.copy(plutus = r.plutus :+ p))
                    else if key == 3 then
                      plutus(PlutusLanguage.V2, 7, value).map(p => r.copy(plutus = r.plutus :+ p))
                    else if key == 4 then
                      plutus(PlutusLanguage.V3, 9, value).map(p => r.copy(plutus = r.plutus :+ p))
                    else if key == 5 then
                      plutus(PlutusLanguage.V4, 12, value, 12)
                        .map(p => r.copy(plutus = r.plutus :+ p))
                    else Left(LedgerDecodeError.UnknownTag(DecodeField.AuxiliaryField, key))
                yield (next, seen + key)
            }
          )
          .map(_._1)
    )

  // A metadata map: each label a `Word` and its metadatum read, then no label twice (from version
  // 9, `Metadata.hs:153-222`, cardano-ledger f649f975).
  private def readMetadata(
      node: Node,
      version: DecoderVersion
  ): Either[LedgerDecodeError, Vector[(Node, Metadatum)]] =
    CborRead.map(node, DecodeField.Metadata).flatMap { pairs =>
      pairs
        .traverse((label, value) =>
          CborRead
            .uint(label, DecodeField.MetadataLabel)
            .flatMap(l => Metadatum.read(value, version.atLeast(3)).map(m => (l, (label, m))))
        )
        .flatMap(read =>
          Either.cond(
            !version.atLeast(9) || !Unique.repeats(read.map(_._1)),
            read.map(_._2),
            LedgerDecodeError.DuplicateKey(DecodeField.MetadataLabels)
          )
        )
    }

  private def readNative(
      node: Node
  )(using ByteStrings): Either[LedgerDecodeError, Vector[ConwayTimelock]] =
    CborRead
      .array(node, DecodeField.AuxiliaryNativeScripts)
      .flatMap(_.traverse(ConwayTimelock.read(_)))

  // The second phase: the labels made `Word64`s, and the Plutus scripts by language and in the order
  // their keys are written, as the projection made them.
  private def project(raw: Bytes, r: Read): Either[LedgerDecodeError, ConwayTxAuxData] =
    r.metadata
      .traverse((label, m) =>
        Unsigned.read[Unsigned.Width.W64](label, DecodeField.MetadataLabel).map(_ -> m)
      )
      .map { metadata =>
        // an empty list adds no language (`addPlutusScripts`, `Alonzo/TxAuxData.hs:315-321`,
        // cardano-ledger f649f975)
        val plutus = SortedMap.from(
          r.plutus.flatMap((l, scripts) => NonEmptyVector.fromVector(scripts).map(l -> _))
        )
        val arrival = r.plutus.flatMap((l, scripts) => scripts.map(l -> _))
        AlonzoTxAuxDataRep(raw, SortedMap.from(metadata), r.native, plutus, arrival)
      }

  /** `EraTxAuxData`, `AllegraEraTxAuxData` and `AlonzoEraTxAuxData ConwayEra`
    * (`Conway/TxAuxData.hs:20-42`, cardano-ledger f649f975): Alonzo's lenses and validation.
    */
  val instance: AlonzoEraTxAuxData[Conway] =
    AlonzoTxAuxDataRep.Instance[Conway](ConwayScript.instance)
