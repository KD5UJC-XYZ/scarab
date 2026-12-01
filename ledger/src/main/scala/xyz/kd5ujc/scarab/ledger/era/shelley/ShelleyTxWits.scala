// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.era.shelley

import scala.collection.immutable.{SortedMap, SortedSet}
import cats.syntax.all.*
import xyz.kd5ujc.scarab.codec.{Bytes, Cbor, Node, Unique}
import xyz.kd5ujc.scarab.ledger.{
  BootstrapWitness,
  ByteStrings,
  CborRead,
  DecodeField,
  DecodeSite,
  DecoderVersion,
  DetachedRecords,
  LedgerDecodeError
}
import xyz.kd5ujc.scarab.ledger.era.{EraTxError, EraTxWits, ShelleyTxWitsRep, WitVKey}
import xyz.kd5ujc.scarab.ledger.state.Shelley
import xyz.kd5ujc.scarab.protocol.Era

/** Shelley's witness set: `ShelleyTxWits ShelleyEra` (`type TxWits ShelleyEra = ShelleyTxWits
  * ShelleyEra`, cardano-ledger f649f975
  * `eras/shelley/impl/src/Cardano/Ledger/Shelley/TxWits.hs:162`), the representation Shelley's
  * witness set has ([[ShelleyTxWitsRep]]) with Shelley's scripts, by hash, a type of its own. Made
  * only by [[ShelleyTxWits.decode]].
  */
opaque type ShelleyTxWits = ShelleyTxWitsRep[ShelleyMultiSig]

object ShelleyTxWits extends ShelleyTxWitsRep.Fields[ShelleyTxWits, ShelleyMultiSig]:
  given CanEqual[ShelleyTxWits, ShelleyTxWits] = CanEqual.derived

  private val version = DecoderVersion.of(Era.Shelley)

  // `witField`, `Shelley/TxWits.hs:233-250`, cardano-ledger f649f975
  private val keys: Set[Int] = Set(0, 1, 2)

  /** What the keys read so far set: the reference's `emptyWitnessSet`, each field set by its key.
    */
  private final case class Fields(
      vkeys: Vector[(Bytes, Bytes)] = Vector.empty,
      scripts: Vector[(Bytes, ShelleyMultiSig)] = Vector.empty,
      bootstrap: Vector[BootstrapWitness] = Vector.empty
  )

  /** A Shelley witness set from its bytes: `DecCBOR (Annotator (ShelleyTxWitsRaw era))`
    * (`SparseKeyed "ShelleyTxWitsRaw"` of `witField` with no required key,
    * `Shelley/TxWits.hs:218-250`, cardano-ledger f649f975) at Shelley's decoder version, 2. The
    * keys are read as they are written, as `decodeSparse` reads them
    * (`libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Decoding/Coders.hs:545-597`): a key
    * read before is refused, then a key the witness set does not know, then its value. Each value
    * is a plain list (`decodeList`) read by the flat decoder's reader of its key at version 2
    * ([[xyz.kd5ujc.scarab.ledger.Witnesses.decode]]), so each refuses what that reader refuses,
    * with its error: the key witnesses alike are one (`Set.fromList`), and so are the scripts with
    * one hash (`Map.fromElems hashScript`), whose bytes are one, and of the bootstrap witnesses of
    * one root the last is kept ([[BootstrapWitness.set]]). A script is read by Shelley's reader,
    * each of its levels with its own bytes. The bytes are parsed once; an input that holds an empty
    * indefinite list and that the plain parse refuses is parsed again with the detached records a
    * walk finds ([[DetachedRecords.read]]).
    */
  def decode(raw: Bytes): Either[EraTxError, ShelleyTxWits] =
    DetachedRecords
      .read(raw, Cbor.Limits.Unbounded, DetachedRecords.Shapes.witnesses(Era.Shelley, version))(
        LedgerDecodeError.Syntax(_)
      )(read)
      .bimap(EraTxError.Decode(_), project(raw, _))

  /** [[decode]] of a witness set's item, parsed already with no detached record in it
    * ([[ShelleyTx.fromEnvelope]]).
    */
  private[shelley] def fromItem(n: Node): Either[EraTxError, ShelleyTxWits] =
    read(n).bimap(EraTxError.Decode(_), project(n.original, _))

  private def read(root: Node): Either[LedgerDecodeError, Fields] =
    val what = DecodeField.WitnessSet
    CborRead
      .map(root, what)
      .flatMap(_.foldM((Fields(), Set.empty[Int])) { case ((fields, seen), (k, v)) =>
        for
          key <- CborRead
            .uint(k, what / DecodeSite.Qualifier.Key)
            .flatMap(key =>
              Either.cond(key.isValidInt, key.toInt, LedgerDecodeError.UnknownKey(what, key))
            )
          _ <- Either.cond(!seen.contains(key), (), LedgerDecodeError.DuplicateKey(what))
          _ <- Either.cond(keys.contains(key), (), LedgerDecodeError.UnknownFields(what, Set(key)))
          set <- field(key, v, fields)
        yield (set, seen + key)
      })
      .map(_._1)

  /** The value of `key` read into `fields` (`witField`, `Shelley/TxWits.hs:233-250`, cardano-ledger
    * f649f975) by the flat decoder's reader of the key at version 2.
    */
  private def field(key: Int, n: Node, fields: Fields): Either[LedgerDecodeError, Fields] =
    given ByteStrings = ByteStrings.of(version)
    def list(what: DecodeField) = CborRead.array(n, what)
    key match
      case 0 =>
        list(DecodeField.VkeyWitnesses)
          .flatMap(_.traverse { w =>
            CborRead
              .arrayN(w, 2, DecodeField.VkeyWitness)
              .flatMap(xs =>
                (
                  CborRead.bytesN(xs(0), 32, DecodeField.Vkey),
                  CborRead.bytesN(xs(1), 64, DecodeField.Signature)
                ).tupled
              )
          })
          .map(v => fields.copy(vkeys = Unique.firstsBy(v)(identity)))
      case 1 =>
        list(DecodeField.NativeScripts)
          .flatMap(_.traverse(ShelleyMultiSig.read(_)))
          .map(s =>
            fields.copy(scripts =
              Unique.firstsBy(s.map(m => ShelleyMultiSig.instance.hashScript(m) -> m))(_._1)
            )
          )
      case 2 =>
        // every witness is kept for `BootstrapWitness.set`, which keeps the last of a root
        list(DecodeField.BootstrapWitnesses)
          .flatMap(_.traverse { w =>
            CborRead.arrayN(w, 4, DecodeField.BootstrapWitness).flatMap { xs =>
              (
                CborRead.bytesN(xs(0), 32, DecodeField.BootstrapVkey),
                CborRead.bytesN(xs(1), 64, DecodeField.BootstrapSignature),
                BootstrapWitness.chainCode(xs(2), version),
                CborRead.bytes(xs(3), DecodeField.Attributes)
              ).mapN(BootstrapWitness(_, _, _, _))
            }
          })
          .map(b => fields.copy(bootstrap = BootstrapWitness.set(b)))
      // a key the witness set does not know was refused before its value is read
      case _ => Right(fields)

  /** The witness set the keys read, in its representation. */
  private def project(raw: Bytes, r: Fields): ShelleyTxWits =
    ShelleyTxWitsRep(
      raw,
      SortedSet.from(r.vkeys.map(WitVKey(_, _))),
      r.bootstrap,
      SortedMap.from(r.scripts),
      r.scripts.map(_._1)
    )

  /** `EraTxWits ShelleyEra` (`Shelley/TxWits.hs:161-173`, cardano-ledger f649f975): Shelley's
    * lenses.
    */
  val instance: EraTxWits[Shelley] = ShelleyTxWitsRep.Instance[Shelley](ShelleyMultiSig.instance)
