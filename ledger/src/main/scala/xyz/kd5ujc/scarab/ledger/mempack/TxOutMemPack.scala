// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.mempack

import scala.annotation.tailrec
import xyz.kd5ujc.scarab.ledger.{ByteStrings, DecodeField, FieldKeys}
import cats.syntax.all.*
import xyz.kd5ujc.scarab.codec.{Bytes, Node, Value as CborValue}
import xyz.kd5ujc.scarab.ledger.{
  Address,
  CborRead,
  Credential,
  Datum,
  NativeScript,
  Script,
  ScriptKind,
  TxOut,
  Value
}
import xyz.kd5ujc.scarab.ledger.dijkstra.{
  DijkstraLanguage,
  DijkstraScript as FlatDijkstraScript,
  V12
}
import xyz.kd5ujc.scarab.ledger.era.dijkstra.DijkstraNativeScript
import xyz.kd5ujc.scarab.ledger.state.{EraTag, ShelleyBasedEra}
import xyz.kd5ujc.scarab.protocol.Era

import MemPack.{Failure, Feature, Packer, Quantity, Result, TagSite, Unpacker}

/** What a MemPack `TxOut` stores of an output: the ledger's address bytes, the value, the datum and
  * the reference script, with no trace of how the output arrived. The node's [[TxOut]] adds the
  * original encoding, which a MemPack output does not have (the reference's `TxOut` does not
  * either: its sizes come from encoding it again).
  */
final case class TxOutParts(
    address: Bytes,
    value: Value,
    datum: Datum,
    script: Option[RefScript]
)

/** A reference script as the MemPack `Script` holds it: the original CBOR of a native script, or
  * the bytes of a Plutus script (its language is the kind).
  */
final case class RefScript(kind: ScriptKind, bytes: Bytes)

/** The MemPack encoding of the ledger's `TxOut` for the Shelley-based eras, as `cardano-ledger`
  * writes it into the `tables` file of a LedgerDB snapshot and as `mempack` 0.2.1.0 packs it. The
  * grammar and its sources are in `docs/design/haskell-snapshots.md`, section 4; the era is a
  * witness, so a constructor that the era does not have is refused with a typed [[Failure]], not
  * guessed.
  *
  * Dijkstra's output is Babbage's (`type TxOut DijkstraEra = BabbageTxOut DijkstraEra`,
  * `eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/TxOut.hs:29`, cardano-ledger 9df9f98c), packed
  * by the same instance (`MemPack (BabbageTxOut era)`, `eras/babbage/impl/src/Cardano/Ledger/
  * Babbage/TxOut.hs:164-216`), with Dijkstra's script in tag 5: `AlonzoScript` (`Alonzo/
  * Scripts.hs:513-532`), whose native script is the bytes it memoizes (`MemPack
  * (DijkstraNativeScript era)`, `Dijkstra/Scripts.hs:365-368`, `packMemoBytesM`,
  * `MemoBytes/Internal.hs:131-135`), unpacked by decoding them whole at Dijkstra's version 12
  * (`unpackMemoBytesM`, `decodeMemoBytes`, `MemoBytes/Internal.hs:137-158`;
  * `ProtVerLow DijkstraEra = 12`,
  * `libs/cardano-ledger-core/internal/Cardano/Ledger/Internal/Definition/Era.hs:140`), and whose
  * Plutus script is the language's tag, 0 to 3 for PlutusV1 to PlutusV4, and its bytes (`MemPack
  * (PlutusScript DijkstraEra)`, `Dijkstra/Scripts.hs:446-465`). An earlier era's language tag 3 is
  * unknown, as `unknownTagM` of Conway's instance has it (`Conway/Scripts.hs:184-200`).
  *
  * The constructor of an output depends on how it was built (`mkTxOut`): a basic output (no
  * reference script, a datum hash or none) of ada only to a base address is the compact "Addr28"
  * form (tags 2 and 3), the others the general ones (0, 1, 4, 5). An output carried over from an
  * earlier era keeps the constructor it had, so [[decode]] takes every constructor of the era and
  * [[encode]] the canonical one: the decoded output is equal to the original, the encoded bytes are
  * equal to the original's when the original was canonical.
  */
object TxOutMemPack:
  // What this reads is stored: the encoding of an output already decoded, or a snapshot's
  // output. It keeps reading in any form that was stored.
  private given ByteStrings = ByteStrings.Chunked

  /** The output packed, in the format of era `E`, its assets in the [[MultiAssetForm.Flat]] form of
    * every layout before [[xyz.kd5ujc.scarab.protocol.StateLayout.Node12]]; a snapshot's tables are
    * packed in the form of their layout.
    */
  def encode[E <: EraTag](out: TxOut)(using ShelleyBasedEra[E]): Result[Bytes] =
    encode[E](out, MultiAssetForm.Flat)

  /** The output packed, in the format of era `E`, its assets in `form`. */
  def encode[E <: EraTag](out: TxOut, form: MultiAssetForm)(using
      ShelleyBasedEra[E]
  ): Result[Bytes] =
    partsOf[E](out).flatMap(encodeParts(_, form))

  /** The output stored in `bytes`, with a canonical CBOR encoding in [[TxOut.raw]]. */
  def decode[E <: EraTag](bytes: Bytes)(using ShelleyBasedEra[E]): Result[TxOut] =
    decode[E](bytes, MultiAssetForm.Flat)

  /** The output stored in `bytes`, its assets in `form`. */
  def decode[E <: EraTag](bytes: Bytes, form: MultiAssetForm)(using
      ShelleyBasedEra[E]
  ): Result[TxOut] =
    decodeParts(bytes, form).flatMap(toTxOutOf[E])

  def encodeParts[E <: EraTag](p: TxOutParts)(using ShelleyBasedEra[E]): Result[Bytes] =
    encodeParts[E](p, MultiAssetForm.Flat)

  def encodeParts[E <: EraTag](p: TxOutParts, form: MultiAssetForm)(using
      ShelleyBasedEra[E]
  ): Result[Bytes] =
    choose(p, form).map { rep =>
      val packer = new Packer(size(rep))
      pack(rep, packer)
      packer.result
    }

  def decodeParts[E <: EraTag](bytes: Bytes)(using ShelleyBasedEra[E]): Result[TxOutParts] =
    decodeParts[E](bytes, MultiAssetForm.Flat)

  def decodeParts[E <: EraTag](bytes: Bytes, form: MultiAssetForm)(using
      ShelleyBasedEra[E]
  ): Result[TxOutParts] =
    val in = Unpacker.of(bytes)
    unpackRep(in, form).flatMap(rep => in.finished.flatMap(_ => fromRep(rep)))

  // ---- the output and its parts

  /** The parts of an output of an era up to Conway. The reference script's bytes are read from the
    * output's encoding; an output that has a script but no encoding (built, not read) is refused.
    */
  def parts(out: TxOut): Result[TxOutParts] = partsWith(out)(alonzoScript)

  /** The parts of an output of era `E`, its reference script read as the era reads one. */
  def partsOf[E <: EraTag](out: TxOut)(using ShelleyBasedEra[E]): Result[TxOutParts] =
    partsWith(out)(referenceScript[E])

  private def partsWith(out: TxOut)(script: Node => Result[RefScript]): Result[TxOutParts] =
    out.scriptRef match
      case None => Right(TxOutParts(out.address.raw, out.value, out.datum, None))
      case Some(_) =>
        referenceItem(out.raw)
          .flatMap(script)
          .map(s => TxOutParts(out.address.raw, out.value, out.datum, Some(s)))

  /** The reader of the reference script of an output of era `E`, from the field that holds it. */
  private def referenceScript[E <: EraTag](using
      era: ShelleyBasedEra[E]
  ): Node => Result[RefScript] =
    era match
      case ShelleyBasedEra.SDijkstra => dijkstraScript
      case ShelleyBasedEra.SShelley | ShelleyBasedEra.SAllegra | ShelleyBasedEra.SMary |
          ShelleyBasedEra.SAlonzo | ShelleyBasedEra.SBabbage | ShelleyBasedEra.SConway =>
        alonzoScript

  /** The item of the reference-script field (key 3) of the output's encoding `raw`. */
  private def referenceItem(raw: Bytes): Result[Node] =
    if raw.size == 0 then Left(Failure.ScriptBytesMissing)
    else
      for
        node <- TxOut.node(raw).leftMap(Failure.ScriptRefused(_))
        fields <- CborRead
          .fields(node, DecodeField.Output, FieldKeys.Stored)
          .leftMap(Failure.ScriptRefused(_))
        wrapped <- fields.get(3).toRight(Failure.ReferenceScriptMissing)
      yield wrapped

  /** A reference script of an era up to Conway: `#6.24(bytes .cbor [kind, payload])`, the kinds
    * [[packedKind]] knows.
    */
  private def alonzoScript(wrapped: Node): Result[RefScript] =
    for
      inner <- wrapped.value match
        case CborValue.Tag(t, i) if t == 24 =>
          CborRead.bytes(i, DecodeField.ReferenceScript).leftMap(Failure.ScriptRefused(_))
        case _ => Left(Failure.ReferenceScriptWrapper)
      script <- CborRead.decode(inner).leftMap(Failure.ScriptRefused(_))
      two <- CborRead.arrayN(script, 2, DecodeField.Script).leftMap(Failure.ScriptRefused(_))
      tag <- CborRead.uint(two(0), DecodeField.ScriptType).leftMap(Failure.ScriptRefused(_))
      kind <- packedKind(tag).toRight(Failure.UnknownScriptKind(tag))
      bytes <-
        if kind == ScriptKind.Native then Right(two(1).original)
        else CborRead.bytes(two(1), DecodeField.PlutusScript).leftMap(Failure.ScriptRefused(_))
    yield RefScript(kind, bytes)

  /** A Dijkstra reference script, read as the Leios build's block decoder reads it, at version 12
    * ([[V12.nested]], [[FlatDijkstraScript.script]]): a native script as the bytes it was read
    * from, which it memoizes and MemPack packs (a native script with a guard, which the stored
    * output keeps without a tree, is packed so from the output's own bytes), a Plutus script as its
    * language and its program's bytes.
    */
  private def dijkstraScript(wrapped: Node): Result[RefScript] =
    V12
      .nested(wrapped, DecodeField.ReferenceScript)
      .flatMap((_, item) => FlatDijkstraScript.script(item))
      .leftMap(Failure.ScriptRefused(_))
      .map {
        case FlatDijkstraScript.Native(raw)            => RefScript(ScriptKind.Native, raw)
        case FlatDijkstraScript.Plutus(language, code) => RefScript(kindOf(language), code)
      }

  private def kindOf(language: DijkstraLanguage): ScriptKind = language match
    case DijkstraLanguage.PlutusV1 => ScriptKind.PlutusV1
    case DijkstraLanguage.PlutusV2 => ScriptKind.PlutusV2
    case DijkstraLanguage.PlutusV3 => ScriptKind.PlutusV3
    case DijkstraLanguage.PlutusV4 => ScriptKind.PlutusV4

  /** The node's output for `p` of an era up to Conway, with the canonical encoding (the legacy
    * array without an inline datum or a script, else the keyed map) as its original bytes.
    */
  def toTxOut(p: TxOutParts): Result[TxOut] = toTxOutWith(p)(timelockReference)

  /** The node's output for `p` of era `E`, its native reference script read as the era reads one.
    */
  def toTxOutOf[E <: EraTag](p: TxOutParts)(using ShelleyBasedEra[E]): Result[TxOut] =
    toTxOutWith(p)(nativeReference[E])

  private def toTxOutWith(p: TxOutParts)(native: Bytes => Result[Script]): Result[TxOut] =
    for
      address <- Address.decode(p.address, Address.Mode.Stored).left.map(Failure.AddressRefused(_))
      scriptRef <- p.script.traverse(s => refScript(s, native))
    yield
      val valueCbor = CanonicalCbor.value(p.value)
      TxOut(
        CanonicalCbor.output(p, valueCbor),
        address,
        p.value,
        p.datum,
        scriptRef,
        valueCbor.size
      )

  /** An output's reference script, kept as an output keeps it ([[Script.withoutBytes]]), so the
    * output read again from its encoding is equal to this one; a native script read by `native`.
    */
  private def refScript(s: RefScript, native: Bytes => Result[Script]): Result[Script] =
    s.kind match
      case ScriptKind.Native => native(s.bytes)
      case plutus            => Right(Script.plutus(plutus, s.bytes).withoutBytes)

  /** The reader of a native reference script's bytes of era `E`. */
  private def nativeReference[E <: EraTag](using era: ShelleyBasedEra[E]): Bytes => Result[Script] =
    era match
      case ShelleyBasedEra.SDijkstra => dijkstraNative
      case ShelleyBasedEra.SShelley | ShelleyBasedEra.SAllegra | ShelleyBasedEra.SMary |
          ShelleyBasedEra.SAlonzo | ShelleyBasedEra.SBabbage | ShelleyBasedEra.SConway =>
        timelockReference

  /** A reference script, Babbage's: a time lock. */
  private def timelockReference(bytes: Bytes): Result[Script] =
    CborRead
      .decode(bytes)
      .flatMap(n => Script.native(n, NativeScript.Form.Timelock))
      .map(_.withoutBytes)
      .leftMap(Failure.ScriptRefused(_))

  /** A Dijkstra native script, decoded whole at version 12 as `unpackMemoBytesM` decodes it
    * ([[DijkstraNativeScript]]), kept as the stored output keeps one: its hash over the bytes, and
    * the time-lock tree of a script without a guard, none for one with a guard
    * ([[DijkstraNativeScript.timelock]], the form of
    * `xyz.kd5ujc.scarab.ledger.era.dijkstra.DijkstraTxOut.toStored`).
    */
  private def dijkstraNative(bytes: Bytes): Result[Script] =
    CborRead
      .decode(bytes)
      .flatMap(DijkstraNativeScript.read)
      .leftMap(Failure.ScriptRefused(_))
      .map(n => Script(ScriptKind.Native, FlatDijkstraScript.Native(bytes).hash, n.timelock))

  // ---- the constructors

  private final case class Addr28Extra(a: Long, b: Long, c: Long, d: Long)

  /** `DataHash32`: a 32-byte hash as four big-endian words. */
  private final case class DataHash32(a: Long, b: Long, c: Long, d: Long):
    def bytes: Bytes =
      def word(k: Int): Long = k match
        case 0 => a
        case 1 => b
        case 2 => c
        case _ => d
      Bytes.wrap(Array.tabulate(32)(i => (word(i / 8) >>> (56 - 8 * (i % 8))).toByte))

  private object DataHash32:
    /** The words of a hash of exactly 32 bytes; none for any other length. */
    def of(h: Bytes): Option[DataHash32] =
      if h.size != 32 then None
      else
        for
          a <- h.bigEndian(0, 8)
          b <- h.bigEndian(8, 8)
          c <- h.bigEndian(16, 8)
          d <- h.bigEndian(24, 8)
        yield DataHash32(a, b, c, d)

  private enum PackedValue:
    case AdaOnly(coin: Long)

    /** Assets in the [[MultiAssetForm.Flat]] form: their number and the representation. */
    case Flat(coin: Long, count: Int, rep: Bytes)

    /** Assets in the [[MultiAssetForm.Packed]] form (`CompactValueMultiAsset`, `Value.hs:509-545`,
      * cardano-ledger 48bf9494).
      */
    case Packed(coin: Long, rep: Bytes)

  /** The constructors of `AlonzoTxOut` and `BabbageTxOut` (`Alonzo/TxOut.hs:144` (cardano-ledger
    * f649f975), `Babbage/TxOut.hs:133`), by tag; the Shelley and Mary `TxOutCompact` is tag 0.
    */
  private enum Rep:
    case Compact(address: Bytes, value: PackedValue)
    case CompactDH(address: Bytes, value: PackedValue, dataHash: Bytes)
    case Addr28(stake: Credential, extra: Addr28Extra, coin: Long)
    case Addr28DH(stake: Credential, extra: Addr28Extra, coin: Long, dataHash: DataHash32)
    case CompactDatum(address: Bytes, value: PackedValue, inline: Bytes)
    case CompactRefScript(address: Bytes, value: PackedValue, datum: Datum, script: RefScript)

  // ---- what an era has

  private def eraOf[E <: EraTag](using era: ShelleyBasedEra[E]): Era = era match
    case ShelleyBasedEra.SShelley  => Era.Shelley
    case ShelleyBasedEra.SAllegra  => Era.Allegra
    case ShelleyBasedEra.SMary     => Era.Mary
    case ShelleyBasedEra.SAlonzo   => Era.Alonzo
    case ShelleyBasedEra.SBabbage  => Era.Babbage
    case ShelleyBasedEra.SConway   => Era.Conway
    case ShelleyBasedEra.SDijkstra => Era.Dijkstra

  /** The highest constructor tag of the era's `TxOut`. */
  private def maxTag[E <: EraTag](using era: ShelleyBasedEra[E]): Int = era match
    case ShelleyBasedEra.SShelley | ShelleyBasedEra.SAllegra | ShelleyBasedEra.SMary    => 0
    case ShelleyBasedEra.SAlonzo                                                        => 3
    case ShelleyBasedEra.SBabbage | ShelleyBasedEra.SConway | ShelleyBasedEra.SDijkstra => 5

  /** Shelley and Allegra values are a `CompactForm Coin`; from Mary a `CompactValue`. */
  private def coinOnlyValues[E <: EraTag](using ShelleyBasedEra[E]): Boolean =
    eraOf[E] match
      case Era.Shelley | Era.Allegra => true
      case _                         => false

  /** The Plutus languages of the era's `PlutusScript` (`Babbage/Scripts.hs:134` (cardano-ledger
    * f649f975), `Conway/Scripts.hs:184`; `Dijkstra/Scripts.hs:446-465`, cardano-ledger 9df9f98c).
    */
  private def languages[E <: EraTag](using era: ShelleyBasedEra[E]): Int = era match
    case ShelleyBasedEra.SShelley | ShelleyBasedEra.SAllegra | ShelleyBasedEra.SMary |
        ShelleyBasedEra.SAlonzo =>
      1
    case ShelleyBasedEra.SBabbage  => 2
    case ShelleyBasedEra.SConway   => 3
    case ShelleyBasedEra.SDijkstra => 4

  private def requireTag[E <: EraTag](tag: Int, feature: Feature)(using
      ShelleyBasedEra[E]
  ): Result[Unit] =
    Either.cond(maxTag[E] >= tag, (), Failure.NotInEra(feature, eraOf[E]))

  // ---- choosing the constructor (`mkTxOut`)

  private val TwoTo64 = BigInt(1) << 64

  private def word64(v: BigInt, what: Quantity): Result[Long] =
    if v.signum < 0 || v.bitLength > 64 then Left(Failure.OutOfRange(what)) else Right(v.toLong)

  private def packedValue[E <: EraTag](v: Value, form: MultiAssetForm)(using
      ShelleyBasedEra[E]
  ): Result[PackedValue] =
    for
      coin <- word64(v.coin, Quantity.Coin)
      assets <- form match
        case MultiAssetForm.Flat =>
          MultiAssetRep
            .build(v.assets)
            .map((n, rep) => Option.when(n > 0)(PackedValue.Flat(coin, n, rep)))
        case MultiAssetForm.Packed =>
          PackedMultiAsset.build(v.assets).map(_.map(PackedValue.Packed(coin, _)))
      value <- assets match
        case None => Right(PackedValue.AdaOnly(coin))
        case Some(value) =>
          Either.cond(
            !coinOnlyValues[E],
            value,
            Failure.NotInEra(Feature.MultiAssetValue, eraOf[E])
          )
    yield value

  /** Network, payment and stake credential of a base address of exactly the 57 bytes the compact
    * form rebuilds.
    */
  private def baseAddress(a: Bytes): Option[(Int, Credential, Credential)] =
    Address.decode(a, Address.Mode.Stored).toOption.flatMap { address =>
      address.kind match
        case Address.Kind.Shelley(net, pay, Some(stake), None)
            if (net == 0 || net == 1) && address.raw.size == 57 =>
          Some((net, pay, stake))
        case _ => None
    }

  /** The payment hash of a base address as the reference packs it: its first 24 bytes as three
    * big-endian words, the last 4 in the high half of the fourth, with the network and the kind of
    * credential in its low bits. None if the hash is shorter than 28 bytes.
    */
  private def addr28Extra(net: Int, payment: Credential): Option[Addr28Extra] =
    val h = payment.hash
    val key = payment match
      case Credential.Key(_)    => 1L
      case Credential.Script(_) => 0L
    for
      a <- h.bigEndian(0, 8)
      b <- h.bigEndian(8, 8)
      c <- h.bigEndian(16, 8)
      last <- h.bigEndian(24, 4)
    yield Addr28Extra(a, b, c, (last << 32) | (net.toLong << 1) | key)

  private def choose[E <: EraTag](p: TxOutParts, form: MultiAssetForm)(using
      ShelleyBasedEra[E]
  ): Result[Rep] =
    for
      value <- packedValue[E](p.value, form)
      language <- p.script.traverse(checkLanguage[E])
      rep <- (p.datum, language) match
        case (datum, Some(script)) =>
          requireTag[E](5, Feature.ReferenceScript).as(
            Rep.CompactRefScript(p.address, value, datum, script)
          )
        case (Datum.NoDatum, None) =>
          Right(compactOrAddr28(p.address, value, None))
        case (Datum.Hash(h), None) =>
          requireTag[E](1, Feature.DatumHash).as(compactOrAddr28(p.address, value, Some(h)))
        case (Datum.Inline(d), None) =>
          requireTag[E](4, Feature.InlineDatum).as(Rep.CompactDatum(p.address, value, d))
    yield rep

  /** The kind of a reference script's tag, of the kinds an output of an era up to Conway can hold:
    * none has PlutusV4 (Dijkstra's reference scripts are read by [[dijkstraScript]]), so its tag is
    * unknown here, as it was before the stored kind had it.
    */
  private def packedKind(tag: BigInt): Option[ScriptKind] =
    ScriptKind.values.find(_.tag == tag).flatMap {
      case ScriptKind.PlutusV4 => None
      case k @ (ScriptKind.Native | ScriptKind.PlutusV1 | ScriptKind.PlutusV2 |
          ScriptKind.PlutusV3) =>
        Some(k)
    }

  private def checkLanguage[E <: EraTag](s: RefScript)(using
      ShelleyBasedEra[E]
  ): Result[RefScript] =
    def within(needed: Int, feature: Feature) =
      Either.cond(languages[E] >= needed, s, Failure.NotInEra(feature, eraOf[E]))
    s.kind match
      case ScriptKind.Native | ScriptKind.PlutusV1 => Right(s)
      case ScriptKind.PlutusV2                     => within(2, Feature.PlutusV2)
      case ScriptKind.PlutusV3                     => within(3, Feature.PlutusV3)
      case ScriptKind.PlutusV4                     => within(4, Feature.PlutusV4)

  /** Tags 2 and 3 for an ada-only output to a base address, tags 0 and 1 otherwise. */
  private def compactOrAddr28[E <: EraTag](
      address: Bytes,
      value: PackedValue,
      dataHash: Option[Bytes]
  )(using ShelleyBasedEra[E]): Rep =
    val compact = dataHash match
      case None    => Rep.Compact(address, value)
      case Some(h) => Rep.CompactDH(address, value, h)
    (value, maxTag[E] >= 2) match
      case (PackedValue.AdaOnly(coin), true) =>
        val addr28 =
          for
            (net, pay, stake) <- baseAddress(address)
            extra <- addr28Extra(net, pay)
            rep <- dataHash match
              case None    => Some(Rep.Addr28(stake, extra, coin))
              case Some(h) => DataHash32.of(h).map(Rep.Addr28DH(stake, extra, coin, _))
          yield rep
        addr28.getOrElse(compact)
      case _ => compact

  // ---- sizes and packing

  private def valueSize(v: PackedValue): Int = v match
    case PackedValue.AdaOnly(coin) => 1 + MemPack.varLenSize(coin)
    case PackedValue.Flat(coin, n, rep) =>
      1 + MemPack.varLenSize(coin) + MemPack.varLenSize(n.toLong) + MemPack.sizedSize(rep.size)
    case PackedValue.Packed(coin, rep) =>
      1 + MemPack.varLenSize(coin) + MemPack.sizedSize(rep.size)

  private def datumSize(d: Datum): Int = d match
    case Datum.NoDatum   => 1
    case Datum.Hash(_)   => 1 + 32
    case Datum.Inline(b) => 1 + MemPack.sizedSize(b.size)

  private def scriptSize(s: RefScript): Int = s.kind match
    case ScriptKind.Native => 1 + MemPack.sizedSize(s.bytes.size)
    case _                 => 2 + MemPack.sizedSize(s.bytes.size)

  private def size(rep: Rep): Int = 1 + (rep match
    case Rep.Compact(a, v)        => MemPack.sizedSize(a.size) + valueSize(v)
    case Rep.CompactDH(a, v, _)   => MemPack.sizedSize(a.size) + valueSize(v) + 32
    case Rep.Addr28(_, _, coin)   => 29 + 32 + MemPack.varLenSize(coin) + 1
    case Rep.Addr28DH(_, _, c, _) => 29 + 32 + MemPack.varLenSize(c) + 1 + 32
    case Rep.CompactDatum(a, v, d) =>
      MemPack.sizedSize(a.size) + valueSize(v) + MemPack.sizedSize(d.size)
    case Rep.CompactRefScript(a, v, d, s) =>
      MemPack.sizedSize(a.size) + valueSize(v) + datumSize(d) + scriptSize(s))

  private def packValue(v: PackedValue, out: Packer): Unit =
    v match
      case PackedValue.AdaOnly(coin) =>
        out.tag(0)
        out.varLen(coin)
      case PackedValue.Flat(coin, n, rep) =>
        out.tag(1)
        out.varLen(coin)
        out.varLen(n.toLong)
        out.sized(rep)
      case PackedValue.Packed(coin, rep) =>
        out.tag(1)
        out.varLen(coin)
        out.sized(rep)

  private def packCredential(c: Credential, out: Packer): Unit =
    c match
      case Credential.Script(h) =>
        out.tag(0)
        out.raw(h)
      case Credential.Key(h) =>
        out.tag(1)
        out.raw(h)

  private def packWords(h: DataHash32, out: Packer): Unit =
    out.word64le(h.a)
    out.word64le(h.b)
    out.word64le(h.c)
    out.word64le(h.d)

  private def packDatum(d: Datum, out: Packer): Unit = d match
    case Datum.NoDatum => out.tag(0)
    case Datum.Hash(h) =>
      out.tag(1)
      out.raw(h)
    case Datum.Inline(b) =>
      out.tag(2)
      out.sized(b)

  private def packScript(s: RefScript, out: Packer): Unit = s.kind match
    case ScriptKind.Native =>
      out.tag(0)
      out.sized(s.bytes)
    case plutus =>
      out.tag(1)
      out.tag(plutus.tag - 1)
      out.sized(s.bytes)

  private def pack(rep: Rep, out: Packer): Unit = rep match
    case Rep.Compact(a, v) =>
      out.tag(0)
      out.sized(a)
      packValue(v, out)
    case Rep.CompactDH(a, v, h) =>
      out.tag(1)
      out.sized(a)
      packValue(v, out)
      out.raw(h)
    case Rep.Addr28(stake, extra, coin) =>
      out.tag(2)
      packCredential(stake, out)
      packExtra(extra, out)
      packCoin(coin, out)
    case Rep.Addr28DH(stake, extra, coin, h) =>
      out.tag(3)
      packCredential(stake, out)
      packExtra(extra, out)
      packCoin(coin, out)
      packWords(h, out)
    case Rep.CompactDatum(a, v, d) =>
      out.tag(4)
      out.sized(a)
      packValue(v, out)
      out.sized(d)
    case Rep.CompactRefScript(a, v, d, s) =>
      out.tag(5)
      out.sized(a)
      packValue(v, out)
      packDatum(d, out)
      packScript(s, out)

  private def packCoin(coin: Long, out: Packer): Unit =
    out.tag(0)
    out.varLen(coin)

  private def packExtra(e: Addr28Extra, out: Packer): Unit =
    out.word64le(e.a)
    out.word64le(e.b)
    out.word64le(e.c)
    out.word64le(e.d)

  // ---- unpacking

  private def unpackValue[E <: EraTag](
      in: Unpacker,
      form: MultiAssetForm
  )(using ShelleyBasedEra[E]): Result[PackedValue] =
    in.tag.flatMap {
      case 0 => in.varLen.map(PackedValue.AdaOnly(_))
      case 1 if !coinOnlyValues[E] =>
        form match
          case MultiAssetForm.Flat =>
            for
              coin <- in.varLen
              count <- in.length
              rep <- in.sized
            yield PackedValue.Flat(coin, count, rep)
          case MultiAssetForm.Packed =>
            for
              coin <- in.varLen
              rep <- in.sized
            yield PackedValue.Packed(coin, rep)
      case 1 if coinOnlyValues[E] =>
        Left(Failure.UnknownTag(TagSite.CompactCoin, 1))
      case t => Left(Failure.UnknownTag(TagSite.CompactValue, t))
    }

  private def unpackCoin(in: Unpacker): Result[Long] =
    in.tag.flatMap {
      case 0 => in.varLen
      case t => Left(Failure.UnknownTag(TagSite.CompactCoin, t))
    }

  private def unpackCredential(in: Unpacker): Result[Credential] =
    in.tag.flatMap {
      case 0 => in.raw(28).map(Credential.Script(_))
      case 1 => in.raw(28).map(Credential.Key(_))
      case t => Left(Failure.UnknownTag(TagSite.Credential, t))
    }

  private def unpackExtra(in: Unpacker): Result[Addr28Extra] =
    for
      a <- in.word64le
      b <- in.word64le
      c <- in.word64le
      d <- in.word64le
    yield Addr28Extra(a, b, c, d)

  /** `DataHash32`: four words, each the little-endian write of a big-endian word of the hash. */
  private def unpackHash32(in: Unpacker): Result[DataHash32] =
    for
      a <- in.word64le
      b <- in.word64le
      c <- in.word64le
      d <- in.word64le
    yield DataHash32(a, b, c, d)

  private def unpackDatum(in: Unpacker): Result[Datum] =
    in.tag.flatMap {
      case 0 => Right(Datum.NoDatum)
      case 1 => in.raw(32).map(Datum.Hash(_))
      case 2 => in.sized.map(Datum.Inline(_))
      case t => Left(Failure.UnknownTag(TagSite.Datum, t))
    }

  private def unpackScript[E <: EraTag](in: Unpacker)(using ShelleyBasedEra[E]): Result[RefScript] =
    in.tag.flatMap {
      case 0 => in.sized.map(RefScript(ScriptKind.Native, _))
      case 1 =>
        in.tag.flatMap { language =>
          val kind = language match
            case 0 => Right(ScriptKind.PlutusV1)
            case 1 =>
              Either.cond(
                languages[E] >= 2,
                ScriptKind.PlutusV2,
                Failure.NotInEra(Feature.PlutusV2, eraOf[E])
              )
            case 2 =>
              Either.cond(
                languages[E] >= 3,
                ScriptKind.PlutusV3,
                Failure.NotInEra(Feature.PlutusV3, eraOf[E])
              )
            // Dijkstra's PlutusV4; an earlier era has no tag 3 (`unknownTagM`)
            case 3 if languages[E] >= 4 => Right(ScriptKind.PlutusV4)
            case t                      => Left(Failure.UnknownTag(TagSite.PlutusLanguage, t))
          kind.flatMap(k => in.sized.map(RefScript(k, _)))
        }
      case t => Left(Failure.UnknownTag(TagSite.Script, t))
    }

  private def unpackRep[E <: EraTag](in: Unpacker, form: MultiAssetForm)(using
      ShelleyBasedEra[E]
  ): Result[Rep] =
    in.tag.flatMap { tag =>
      val feature = tag match
        case 1     => Some(Feature.DatumHash)
        case 2 | 3 => Some(Feature.Addr28Constructor)
        case 4     => Some(Feature.InlineDatum)
        case 5     => Some(Feature.ReferenceScript)
        case _     => None
      if tag > maxTag[E] then
        Left(feature match
          case Some(f) if tag <= 5 => Failure.NotInEra(f, eraOf[E])
          case _                   => Failure.UnknownTag(TagSite.TxOutConstructor, tag))
      else
        tag match
          case 0 =>
            for
              a <- in.sized
              v <- unpackValue[E](in, form)
            yield Rep.Compact(a, v)
          case 1 =>
            for
              a <- in.sized
              v <- unpackValue[E](in, form)
              h <- in.raw(32)
            yield Rep.CompactDH(a, v, h)
          case 2 =>
            for
              stake <- unpackCredential(in)
              extra <- unpackExtra(in)
              coin <- unpackCoin(in)
            yield Rep.Addr28(stake, extra, coin)
          case 3 =>
            for
              stake <- unpackCredential(in)
              extra <- unpackExtra(in)
              coin <- unpackCoin(in)
              h <- unpackHash32(in)
            yield Rep.Addr28DH(stake, extra, coin, h)
          case 4 =>
            for
              a <- in.sized
              v <- unpackValue[E](in, form)
              d <- in.sized
            yield Rep.CompactDatum(a, v, d)
          case 5 =>
            for
              a <- in.sized
              v <- unpackValue[E](in, form)
              d <- unpackDatum(in)
              s <- unpackScript[E](in)
            yield Rep.CompactRefScript(a, v, d, s)
          case t => Left(Failure.UnknownTag(TagSite.TxOutConstructor, t))
    }

  // ---- from the constructors back to the parts

  private def unsigned(l: Long): BigInt = if l >= 0 then BigInt(l) else BigInt(l) + TwoTo64

  private def value(v: PackedValue): Result[Value] = v match
    case PackedValue.AdaOnly(coin) => Right(Value(unsigned(coin), Map.empty))
    case PackedValue.Flat(coin, n, rep) =>
      MultiAssetRep.read(n, rep).map(Value(unsigned(coin), _))
    case PackedValue.Packed(coin, rep) =>
      PackedMultiAsset.read(rep).map(Value(unsigned(coin), _))

  /** The 57-byte base address a compact output stands for (`decodeAddress28`,
    * `Alonzo/TxOut.hs:127`, cardano-ledger f649f975).
    */
  private def address28(stake: Credential, e: Addr28Extra): Bytes =
    val out = new Array[Byte](57)
    val keyPayment = (e.d & 1L) != 0
    val network = ((e.d >>> 1) & 1L).toInt
    val keyStake = stake match
      case Credential.Key(_)    => true
      case Credential.Script(_) => false
    out(0) = ((if keyPayment then 0 else 0x10) | (if keyStake then 0 else 0x20) | network).toByte
    def put(at: Int, w: Long, bytes: Int): Unit =
      @tailrec def go(k: Int): Unit =
        if k < bytes then
          out(at + k) = (w >>> (8 * (bytes - 1 - k))).toByte
          go(k + 1)
      go(0)
    put(1, e.a, 8)
    put(9, e.b, 8)
    put(17, e.c, 8)
    put(25, e.d >>> 32, 4)
    stake.hash.copyTo(out, 29)
    Bytes.wrap(out)

  private def fromRep(rep: Rep): Result[TxOutParts] = rep match
    case Rep.Compact(a, v)      => value(v).map(TxOutParts(a, _, Datum.NoDatum, None))
    case Rep.CompactDH(a, v, h) => value(v).map(TxOutParts(a, _, Datum.Hash(h), None))
    case Rep.Addr28(stake, e, coin) =>
      Right(TxOutParts(address28(stake, e), Value(unsigned(coin), Map.empty), Datum.NoDatum, None))
    case Rep.Addr28DH(stake, e, coin, h) =>
      Right(
        TxOutParts(address28(stake, e), Value(unsigned(coin), Map.empty), Datum.Hash(h.bytes), None)
      )
    case Rep.CompactDatum(a, v, d)        => value(v).map(TxOutParts(a, _, Datum.Inline(d), None))
    case Rep.CompactRefScript(a, v, d, s) => value(v).map(TxOutParts(a, _, d, Some(s)))
