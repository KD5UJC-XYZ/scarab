// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.era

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
import xyz.kd5ujc.scarab.ledger.state.EraTag
import xyz.kd5ujc.scarab.protocol.Era as ProtocolEra

/** The witness set the reference shares from Shelley to Mary (`newtype ShelleyTxWits era =
  * MkShelleyTxWits (MemoBytes (ShelleyTxWitsRaw era))` over `data ShelleyTxWitsRaw`, cardano-ledger
  * f649f975 `eras/shelley/impl/src/Cardano/Ledger/Shelley/TxWits.hs:80-101`), with the bytes it
  * arrived as. Parameterised by what differs between the eras, the script `S`: Shelley's MultiSig
  * behind Shelley's witness set. Each era's witness set is an opaque type over it, so the
  * representation is shared and the types are not; it has no `CanEqual`, so under strict equality
  * two of its values are compared only as the same era's.
  *
  * @param bootstrap
  *   the bootstrap witnesses, one per address root ([[BootstrapWitness.set]])
  * @param scripts
  *   the era's scripts, by hash
  * @param scriptArrival
  *   the scripts' hashes in the order they arrived, each once
  */
final class ShelleyTxWitsRep[S] private[era] (
    val raw: Bytes,
    val vkeys: SortedSet[WitVKey],
    val bootstrap: Vector[BootstrapWitness],
    val scripts: SortedMap[Bytes, S],
    val scriptArrival: Vector[Bytes]
):
  // Not a case class: its derived `Mirror` would make one from any fields, whatever its bytes.
  private def fields: Any = (raw, vkeys, bootstrap, scripts, scriptArrival)
  override def equals(that: Any): Boolean = that match
    case o: ShelleyTxWitsRep[?] => fields == o.fields
    case _                      => false
  override def hashCode(): Int = fields.hashCode
  override def toString: String = s"ShelleyTxWitsRep($fields)"

object ShelleyTxWitsRep:
  // `witField`, `eras/shelley/impl/src/Cardano/Ledger/Shelley/TxWits.hs:233-250`, cardano-ledger
  // f649f975
  private val keys: Set[Int] = Set(0, 1, 2)

  /** What the keys read so far set: the reference's `emptyWitnessSet`, each field set by its key.
    */
  private final case class Read[S](
      vkeys: Vector[(Bytes, Bytes)] = Vector.empty,
      scripts: Vector[(Bytes, S)] = Vector.empty,
      bootstrap: Vector[BootstrapWitness] = Vector.empty
  )

  /** What differs between the eras' readers of the witness set: the era, whose decoder version the
    * values are read at, its script reader and its scripts' hash.
    */
  final case class Readers[S](
      era: ProtocolEra,
      script: Node => ByteStrings ?=> Either[LedgerDecodeError, S],
      hash: S => Bytes,
      atVersion: Option[DecoderVersion] = None
  ):
    val version: DecoderVersion = atVersion.getOrElse(DecoderVersion.of(era))

  /** A witness set from its bytes: `DecCBOR (Annotator (ShelleyTxWitsRaw era))` (`SparseKeyed
    * "ShelleyTxWitsRaw"` of `witField` with no required key,
    * `eras/shelley/impl/src/Cardano/Ledger/Shelley/TxWits.hs:218-250`, cardano-ledger f649f975),
    * written once for the eras from Shelley to Mary, at the era's decoder version. The keys are
    * read as they are written, as `decodeSparse` reads them
    * (`libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Decoding/Coders.hs:545-597`): a key
    * read before is refused, then a key the witness set does not know, then its value. Each value
    * is a plain list (`decodeList`) read by the flat decoder's reader of its key at the era's
    * version ([[ShelleyTxWitsRep.decode]]), so each refuses what that reader refuses, with its
    * error: the key witnesses alike are one (`Set.fromList`), and so are the scripts with one hash
    * (`Map.fromElems hashScript`), whose bytes are one, and of the bootstrap witnesses of one root
    * the last is kept ([[BootstrapWitness.set]]). A script is read by the era's reader, each of its
    * levels with its own bytes. The bytes are parsed once; an input that holds an empty indefinite
    * list and that the plain parse refuses is parsed again with the detached records a walk finds
    * ([[DetachedRecords.read]]).
    */
  def decode[S](raw: Bytes, readers: Readers[S]): Either[EraTxError, ShelleyTxWitsRep[S]] =
    DetachedRecords
      .read(
        raw,
        Cbor.Limits.Unbounded,
        DetachedRecords.Shapes.witnesses(readers.era, readers.version)
      )(LedgerDecodeError.Syntax(_))(read(_, readers))
      .bimap(EraTxError.Decode(_), project(raw, _))

  /** [[decode]] of a witness set's item, parsed already with no detached record in it. */
  def fromItem[S](n: Node, readers: Readers[S]): Either[EraTxError, ShelleyTxWitsRep[S]] =
    read(n, readers).bimap(EraTxError.Decode(_), project(n.original, _))

  private def read[S](root: Node, readers: Readers[S]): Either[LedgerDecodeError, Read[S]] =
    val what = DecodeField.WitnessSet
    CborRead
      .map(root, what)
      .flatMap(_.foldM((Read[S](), Set.empty[Int])) { case ((fields, seen), (k, v)) =>
        for
          key <- CborRead
            .uint(k, what / DecodeSite.Qualifier.Key)
            .flatMap(key =>
              Either.cond(key.isValidInt, key.toInt, LedgerDecodeError.UnknownKey(what, key))
            )
          _ <- Either.cond(!seen.contains(key), (), LedgerDecodeError.DuplicateKey(what))
          _ <- Either.cond(keys.contains(key), (), LedgerDecodeError.UnknownFields(what, Set(key)))
          set <- field(key, v, fields, readers)
        yield (set, seen + key)
      })
      .map(_._1)

  /** The value of `key` read into `fields` (`witField`, `Shelley/TxWits.hs:233-250`, cardano-ledger
    * f649f975) by the flat decoder's reader of the key at the era's version.
    */
  private def field[S](
      key: Int,
      n: Node,
      fields: Read[S],
      readers: Readers[S]
  ): Either[LedgerDecodeError, Read[S]] =
    val version = readers.version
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
          .flatMap(_.traverse(readers.script(_)))
          .map(s => fields.copy(scripts = Unique.firstsBy(s.map(m => readers.hash(m) -> m))(_._1)))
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
  private def project[S](raw: Bytes, r: Read[S]): ShelleyTxWitsRep[S] =
    ShelleyTxWitsRep(
      raw,
      SortedSet.from(r.vkeys.map(WitVKey(_, _))),
      r.bootstrap,
      SortedMap.from(r.scripts),
      r.scripts.map(_._1)
    )

  /** The companion of an era's witness set `W`, an opaque type over this representation: its
    * fields, read only, written once for every era. Only the file that defines `W` can give the
    * evidence that `W` is the representation.
    */
  abstract class Fields[W, S](using is: W =:= ShelleyTxWitsRep[S]):
    extension (w: W)
      /** The shared representation, read only. */
      def rep: ShelleyTxWitsRep[S] = is(w)
      def raw: Bytes = is(w).raw
      def vkeys: SortedSet[WitVKey] = is(w).vkeys
      def bootstrap: Vector[BootstrapWitness] = is(w).bootstrap
      def scripts: SortedMap[Bytes, S] = is(w).scripts
      def scriptArrival: Vector[Bytes] = is(w).scriptArrival

  /** `EraTxWits` of every era whose witness set is this representation, written once as the
    * reference writes Shelley's lenses once over `ShelleyTxWits era` (`addrShelleyTxWitsL`,
    * `bootAddrShelleyTxWitsL` and `scriptShelleyTxWitsL`, `Shelley/TxWits.hs:136-159`,
    * cardano-ledger f649f975). An era's instance names its scripts' class; only its own file can
    * give the evidence that its witness set is the representation.
    */
  final class Instance[E <: EraTag](scripts: EraScript[E])(using
      rep: TxWits[E] =:= ShelleyTxWitsRep[Script[E]]
  ) extends EraTxWits[E]:
    override def scriptsOf: EraScript[E] = scripts
    override def addrTxWits(wits: TxWits[E]): SortedSet[WitVKey] = rep(wits).vkeys
    override def bootAddrTxWits(wits: TxWits[E]): Vector[BootstrapWitness] = rep(wits).bootstrap
    override def scriptTxWits(wits: TxWits[E]): SortedMap[Bytes, Script[E]] = rep(wits).scripts
    override def scriptTxWitsArrival(wits: TxWits[E]): Vector[Bytes] = rep(wits).scriptArrival
