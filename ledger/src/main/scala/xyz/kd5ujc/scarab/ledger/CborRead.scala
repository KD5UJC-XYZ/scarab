// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger

import xyz.kd5ujc.scarab.codec.Rational
import cats.syntax.all.*
import xyz.kd5ujc.scarab.codec.{Bytes, Cbor, Node, Unique, Value}
import xyz.kd5ujc.scarab.crypto.pq.PqObject

/** Total readers over decoded CBOR. Every failure names what was being read. */
/** How the unsigned keys of a record map are read. */
enum FieldKeys:
  /** At full width, as the reference reads them (`invalidField` reads a `Word`, `Binary/Coders.hs`,
    * cardano-ledger f649f975): a key beyond `Int` names no field and is
    * [[LedgerDecodeError.UnknownKey]]. Every read of a block, a transaction or a query.
    */
  case FullWidth

  /** As the builds before #379 read them, as their low 32 bits: what such a build stored still
    * reads as it read then (ADR 0006). The stores' re-reads of their own outputs alone.
    */
  case Stored

private[ledger] object CborRead:
  /** `bytes`, read by default as the reference's ledger decoders read, with no budget but its size
    * ([[Cbor.Limits.Unbounded]], #749).
    */
  def decode(bytes: Bytes, limits: Cbor.Limits = Cbor.Limits.Unbounded): Result[Node] =
    Cbor.decode(bytes, limits).leftMap(LedgerDecodeError.Syntax(_))

  type Result[A] = Either[LedgerDecodeError, A]

  def uint(n: Node, what: DecodeSite): Result[BigInt] = n.value match
    case Value.UInt(v) => Right(v)
    case _ => Left(LedgerDecodeError.Expected(what, LedgerDecodeError.Shape.Unsigned, n.value))

  def int(n: Node, what: DecodeSite): Result[BigInt] = n.value match
    case Value.UInt(v) => Right(v)
    case Value.NInt(v) => Right(v)
    case _ => Left(LedgerDecodeError.Expected(what, LedgerDecodeError.Shape.Integer, n.value))

  /** `DecCBOR Language = decodeEnumBounded` (`Plutus/Language.hs:331-333`, cardano-ledger
    * f649f975): an integer naming one of the four languages, independent of which languages an era
    * permits in its scripts or cost models.
    */
  def language(n: Node): Result[xyz.kd5ujc.scarab.plutus.PlutusLanguage] =
    int(n, DecodeField.CostModelLanguage).flatMap { id =>
      xyz.kd5ujc.scarab.plutus.PlutusLanguage.values
        .find(l => BigInt(l.id) == id)
        .toRight(LedgerDecodeError.UnknownTag(DecodeField.CostModelLanguage, id))
    }

  /** A byte string in a form `strings` reads ([[ByteStrings]]): an indefinite (chunked) string,
    * whose head is `0x5f`, is refused where only a definite one is read. The value is the joined
    * chunks, and the node keeps its original bytes either way. A node built by hand without
    * original bytes was not read from a chunked string.
    */
  def bytes(n: Node, what: DecodeSite)(using strings: ByteStrings): Result[Bytes] = n.value match
    case Value.ByteString(v) =>
      Either.cond(strings.reads(n), v, LedgerDecodeError.IndefiniteLength(what))
    case _ => Left(LedgerDecodeError.Expected(what, LedgerDecodeError.Shape.Bytes, n.value))

  def bytesN(n: Node, size: Int, what: DecodeSite)(using ByteStrings): Result[Bytes] =
    bytes(n, what).flatMap(b =>
      Either.cond(b.size == size, b, LedgerDecodeError.ByteLength(what, size, b.size))
    )

  /** A byte string of exactly `size` bytes, or one that is the post-quantum object `asObject`
    * reads: decoding is context-free, as in Dingo's prototype, and whether the network takes the
    * form is validation's (`validateFixedOrObjectByteString`, gouroboros 21e6ecb575
    * `ledger/babbage/babbage.go:353-379`, which takes an object from a definite string only, as
    * here). Anything else is refused as a string of the wrong size.
    */
  def bytesNOrObject(n: Node, size: Int, what: DecodeSite)(
      asObject: Bytes => Option[PqObject]
  )(using ByteStrings): Result[Bytes] =
    bytes(n, what).flatMap(b =>
      if b.size == size then Right(b)
      else if asObject(b).isDefined then definite(n, what).as(b)
      else Left(LedgerDecodeError.ByteLength(what, size, b.size))
    )

  /** Whether the item is a map whose length is written in eight bytes (head `0xbb`): cborg's
    * `TypeMapLen64` (`Codec/CBOR/Decoding.hs`, cborg 0.2.10.0), where `0xa0` to `0xba` are
    * `TypeMapLen` on a 64-bit machine. A decoder that chooses between a map and a list by
    * `peekTokenType` and names `TypeMapLen` alone reads such a map as a list (#701). A node built
    * by hand is not one.
    */
  def mapLength64(n: Node): Boolean = n.original.byteOr(0)(false)(b => (b & 0xff) == 0xbb)

  /** The item's head is not of indefinite length (additional information 31): a string, array or
    * map read by a decoder that takes the definite form only (the Byron decoders).
    */
  def definite(n: Node, what: DecodeSite): Result[Unit] =
    Either.cond(!n.isIndefinite, (), LedgerDecodeError.IndefiniteLength(what))

  /** A text value and whether its head is indefinite (chunked), or `None` when the item is not
    * text: the text rule's head test in one place (see [[text]]). A reader whose refusals are its
    * own takes the flag and maps it to its own error (`PoolRelays.dns`,
    * `PoolRelayError.IndefiniteDnsName`) instead of writing the head test again (#435, #562).
    */
  def indefinite(n: Node): Option[(String, Boolean)] = n.value match
    case Value.Text(v) => Some((v, n.isIndefinite))
    case _             => None

  /** A Shelley-through-Conway text field: a definite-length string only.
    *
    * These fields are read with `decodeString` (cborg, through `instance DecCBOR Text` in
    * `libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Decoding/DecCBOR.hs:356-358`,
    * cardano-ledger f649f975), which takes a definite string at that reference pin: an indefinite
    * (chunked) one, whose head is `0x7f`, is not text there and cborg fails it with "expected
    * string". Dijkstra uses `dijkstra.V12.text`: the newer pinned ledger permits chunked text at
    * version 12 (cardano-ledger 9df9f98c `Decoding/Decoder.hs:1564-1569,1582-1598`). Other forms
    * that stay chunked have their own readers: transaction metadata (`decodeMetadatum`,
    * `Metadata.hs:153-222`) and Plutus `Data`. A node built by hand without original bytes was not
    * read from a chunked string.
    */
  def text(n: Node, what: DecodeSite): Result[String] = indefinite(n) match
    case Some((v, chunked)) =>
      Either.cond(
        !chunked,
        v,
        LedgerDecodeError.IndefiniteLength(what)
      )
    case None => Left(LedgerDecodeError.Expected(what, LedgerDecodeError.Shape.Text, n.value))

  /** A `Url` or a `DnsName`: definite text ([[text]]) of at most 64 bytes of UTF-8 below decoder
    * version 9 and 128 from it (`instance DecCBOR Url`, `instance DecCBOR DnsName`:
    * `ifDecoderVersionAtLeast (natVersion @9) (textDecCBOR 128) (textDecCBOR 64)`, `textSizeN`
    * measuring `lengthWord8`; `libs/cardano-ledger-core/src/Cardano/Ledger/BaseTypes.hs:644-697`,
    * cardano-ledger f649f975).
    */
  def url(n: Node, what: DecodeSite, version: DecoderVersion): Result[String] =
    text(n, what).flatMap { s =>
      val limit = if version.atLeast(9) then 128 else 64
      val size = s.getBytes(java.nio.charset.StandardCharsets.UTF_8).length
      Either.cond(size <= limit, s, LedgerDecodeError.TextTooLong(what, limit, size))
    }

  def bool(n: Node, what: DecodeSite): Result[Boolean] = n.value match
    case Value.Bool(v) => Right(v)
    case _ => Left(LedgerDecodeError.Expected(what, LedgerDecodeError.Shape.Boolean, n.value))

  /** The items of a list. A detached record ([[Node.isDetached]]) is not one: the reference reads
    * an empty indefinite list as a record's head only where it reads a `RecD` record ([[record]]),
    * and anywhere else as the empty list it is, the items after it being read by the enclosing
    * decoder.
    */
  def array(n: Node, what: DecodeSite): Result[Vector[Node]] = n.value match
    case Value.Arr(xs) =>
      Either.cond(!n.isDetached, xs, LedgerDecodeError.DetachedList(what))
    case _ => Left(LedgerDecodeError.Expected(what, LedgerDecodeError.Shape.Array, n.value))

  /** The items of a list of `size` items, definite or indefinite: where the reference reads the
    * length with `decodeListLenOrIndef` (`decodeRecordNamed`, `decodeRecordSum`, `decodeList`).
    * Where it reads it with `decodeListLen`, [[enforceSize]] reads the list.
    */
  def arrayN(n: Node, size: Int, what: DecodeSite): Result[Vector[Node]] =
    array(n, what).flatMap(xs =>
      Either.cond(xs.sizeIs == size, xs, LedgerDecodeError.ArrayLength(what, size, xs.size))
    )

  /** `enforceSize`: the items of a definite list of exactly `size` items ([[Node.enforceSize]]). An
    * indefinite list is [[LedgerDecodeError.IndefiniteLength]] whatever it holds.
    */
  def enforceSize(n: Node, size: Int, what: DecodeSite): Result[Vector[Node]] =
    n.enforceSize(size).leftMap {
      case Node.NotSized.NotAList(value) =>
        LedgerDecodeError.Expected(what, LedgerDecodeError.Shape.Array, value)
      case Node.NotSized.Indefinite     => LedgerDecodeError.IndefiniteLength(what)
      case Node.NotSized.Length(actual) => LedgerDecodeError.ArrayLength(what, size, actual)
    }

  /** A record the reference reads with `RecD` below decoder version 12: `decodeCount (RecD cn) n`
    * reads the length with `decodeRecordNamed` around a decoder that reads nothing
    * (`Decoding/Coders.hs:482`, cardano-ledger f649f975), so a non-empty indefinite list meets the
    * check for its break before its first field and fails with "Excess terms in array"
    * (`decodeListLikeT`, `Decoding/Decoder.hs:690-708`). A definite list of `size` items is the
    * record. An empty indefinite list passes that check, and the reference then reads the fields
    * from the items after its break: read with them ([[DetachedRecords]]), it is the detached
    * record of those `size` fields ([[Node.isDetached]]) and is the record too (#687). Any other
    * item is not one.
    */
  def record(n: Node, size: Int, what: DecodeSite): Result[Vector[Node]] =
    n.value match
      case Value.Arr(xs) if n.isDetached =>
        Either.cond(xs.sizeIs == size, xs, LedgerDecodeError.ArrayLength(what, size, xs.size))
      case _ => enforceSize(n, size, what)

  /** `RecD` before 12, `decodeRecordNamed` around the fields from 12 (`Plutus/ExUnits.hs:195-203`,
    * cardano-ledger f649f975).
    */
  def record(n: Node, size: Int, what: DecodeSite, version: DecoderVersion): Result[Vector[Node]] =
    if version.atLeast(12) then arrayN(n, size, what) else record(n, size, what)

  /** The encoding a value read as `n` is kept by when it is written into another document: its
    * original bytes, except that a detached record ([[Node.isDetached]]) is kept with the head of a
    * definite list of its fields before their original bytes (`9f ff f1 f2` is kept as `82 f1 f2`),
    * so that the document holds it as one item, as the reference's own state holds the record. The
    * reference keeps the decoded value and writes it again; nothing hashes these bytes.
    */
  def kept(n: Node): Bytes =
    n.value match
      // the fields follow the `9f ff` and end where the record does
      case Value.Arr(xs) if n.isDetached => listHead(xs.size) ++ n.original.drop(2)
      case _                             => n.original

  /** The head of a definite list of `size` items, in its shortest form. */
  private def listHead(size: Int): Bytes =
    if size < 24 then Bytes.wrap(Array((0x80 | size).toByte))
    else if size < 256 then Bytes.wrap(Array(0x98.toByte, size.toByte))
    else if size < 65536 then Bytes.wrap(Array(0x99.toByte, (size >> 8).toByte, size.toByte))
    else
      Bytes.wrap(
        Array(
          0x9a.toByte,
          (size >> 24).toByte,
          (size >> 16).toByte,
          (size >> 8).toByte,
          size.toByte
        )
      )

  def map(n: Node, what: DecodeSite): Result[Vector[(Node, Node)]] = n.value match
    case Value.Map(kvs) => Right(kvs)
    case _ => Left(LedgerDecodeError.Expected(what, LedgerDecodeError.Shape.Map, n.value))

  /** Whether `v` is CBOR `null` (RFC 8949 simple value 22), matching every constructor explicitly.
    */
  def isNull(v: Value): Boolean = v match
    case Value.Null => true
    case Value.UInt(_) | Value.NInt(_) | Value.ByteString(_) | Value.Text(_) | Value.Arr(_) |
        Value.Map(_) | Value.Tag(_, _) | Value.Bool(_) | Value.Simple(_) | Value.Float(_, _) =>
      false

  /** Dispatches on `n.value` being a CBOR map vs any other value, matching every constructor
    * explicitly.
    */
  def mapOrElse[A](n: Node)(onMap: => Result[A])(onOther: => Result[A]): Result[A] =
    n.value match
      case Value.Map(_) => onMap
      case Value.UInt(_) | Value.NInt(_) | Value.ByteString(_) | Value.Text(_) | Value.Arr(_) |
          Value.Tag(_, _) | Value.Bool(_) | Value.Null | Value.Simple(_) | Value.Float(_, _) =>
        onOther

  /** Dispatches on `n.value` being a CBOR map, array, or `expectedTag`, matching every constructor
    * explicitly.
    */
  def auxiliaryForm[A](n: Node, expectedTag: BigInt, what: DecodeSite)(
      onMap: => Result[A],
      onArr: => Result[A],
      onTagged: Node => Result[A]
  ): Result[A] = n.value match
    case Value.Map(_)                            => onMap
    case Value.Arr(_)                            => onArr
    case Value.Tag(t, inner) if t == expectedTag => onTagged(inner)
    case Value.Tag(_, _) | Value.UInt(_) | Value.NInt(_) | Value.ByteString(_) | Value.Text(_) |
        Value.Bool(_) | Value.Null | Value.Simple(_) | Value.Float(_, _) =>
      Left(LedgerDecodeError.Expected(what, LedgerDecodeError.Shape.ArrayOrMap, n.value))

  /** Reads a map from decoder version 9 (refusing a 64-bit count), or falls back to `onLegacyList`
    * below version 12; from version 12 only a non-64-bit map is accepted (`Expected(..., Map,
    * ...)`).
    */
  def mapOrLegacyList[A](n: Node, what: DecodeSite, version: DecoderVersion)(
      onMap: Vector[(Node, Node)] => Result[A]
  )(onLegacyList: => Result[A]): Result[A] =
    def expectedMap(other: Value): Result[A] =
      Left(LedgerDecodeError.Expected(what, LedgerDecodeError.Shape.Map, other))
    n.value match
      case other @ Value.Map(kvs) =>
        if version.atLeast(9) && !mapLength64(n) then onMap(kvs)
        else if !version.atLeast(12) then onLegacyList
        else expectedMap(other)
      case other @ Value.Arr(_) =>
        if !version.atLeast(12) then onLegacyList else expectedMap(other)
      case other @ (Value.UInt(_) | Value.NInt(_) | Value.ByteString(_) | Value.Text(_) |
          Value.Tag(_, _) | Value.Bool(_) | Value.Null | Value.Simple(_) | Value.Float(_, _)) =>
        if !version.atLeast(12) then onLegacyList else expectedMap(other)

  /** The elements of a set-like list. From decoder version 9 the reference allows the tag 258 and
    * does not require it (`allowTag setTag`, `decodeSetLikeEnforceNoDuplicates`, Decoder.hs); below
    * it no tag is read (`decodeSet`, `decodeList`), so a tagged list is not an array there.
    */
  def list(n: Node, what: DecodeSite, version: DecoderVersion): Result[Vector[Node]] = n.value match
    case Value.Tag(t, inner) if t == 258 && version.atLeast(9) => array(inner, what)
    case _                                                     => array(n, what)

  /** `decodeSet` / `decodeOSet`. Duplicates are judged on the decoded elements, so two encodings of
    * one element are one element: from version 9 they fail the decode (the decoded set is smaller
    * than the count read); below it the set keeps the first occurrence (`Set.fromList <$>
    * decodeCollection`, Decoder.hs). Only the decoded elements are collapsed: the caller keeps the
    * original bytes that are hashed or signed.
    */
  def set[A: Ordering](n: Node, what: DecodeSite, version: DecoderVersion)(
      elem: Node => Result[A]
  ): Result[Vector[A]] =
    list(n, what, version).flatMap(
      _.traverse(elem).flatMap(as =>
        if version.atLeast(9) then unique(as, what) else Right(Unique.firsts(as))
      )
    )

  /** A sequence the reference decodes with `decodeStrictSeq` before version 9 (duplicates kept) and
    * as an `OSet` from it. From version 9 duplicates fail the decode (`decodeOSet`,
    * `Data/OSet/Strict.hs:109-116`, f649f975): the set is the elements under the reference's
    * derived `Ord`, so `identity` maps an element to the value that `Ord` compares, which for a
    * field Scarab keeps as its original encoding is the meaning of the encoding ([[Semantic]]).
    */
  def oset[A, K: Ordering](n: Node, what: DecodeSite, version: DecoderVersion)(
      elem: Node => Result[A]
  )(identity: A => K): Result[Vector[A]] =
    if version.atLeast(9) then
      list(n, what, version)
        .flatMap(_.traverse(elem))
        .flatMap(xs => unique(xs.map(identity), what).as(xs))
    else list(n, what, version).flatMap(_.traverse(elem))

  /** The elements of a list the reference reads into a `Set` and silently collapses duplicates of
    * (`Set.fromList <$> decodeList`), judged on the decoded elements. From version 9 the list must
    * not be empty (`decodeNonEmptyList`, TxWits.hs `addrWitsSetDecoder`).
    */
  def tolerantSet[A: Ordering](n: Node, what: DecodeSite, version: DecoderVersion)(
      elem: Node => Result[A]
  ): Result[Vector[A]] =
    list(n, what, version)
      .flatMap(xs => nonEmpty(xs, what, version.atLeast(9)))
      .flatMap(_.traverse(elem))
      .map(Unique.firsts)

  /** `xs` unless it is empty where the reference refuses an empty collection. */
  def nonEmpty[A](xs: Vector[A], what: DecodeSite, required: Boolean): Result[Vector[A]] =
    Either.cond(!required || xs.nonEmpty, xs, LedgerDecodeError.Empty(what))

  /** `xs` unless an element occurs twice (a `Map` or `Set` whose size is below the count read),
    * found by sorting, as the reference's `Set.fromList` finds it ([[Unique]]).
    */
  def unique[A: Ordering](xs: Vector[A], what: DecodeSite): Result[Vector[A]] =
    Either.cond(!Unique.repeats(xs), xs, LedgerDecodeError.DuplicateElement(what))

  /** Map with unsigned-integer keys, rejecting duplicate keys, the keys read as `keys` says. */
  def fields(
      n: Node,
      what: DecodeSite,
      keys: FieldKeys = FieldKeys.FullWidth
  ): Result[Map[Int, Node]] =
    map(n, what).flatMap { kvs =>
      kvs
        .traverse { case (k, v) =>
          uint(k, what / DecodeSite.Qualifier.Key).flatMap(key =>
            keys match
              case FieldKeys.FullWidth =>
                Either.cond(key.isValidInt, key.toInt -> v, LedgerDecodeError.UnknownKey(what, key))
              case FieldKeys.Stored => Right(key.toInt -> v)
          )
        }
        .flatMap(pairs =>
          Either
            .cond(
              !Unique.repeats(pairs.map(_._1)),
              pairs.toMap,
              LedgerDecodeError.DuplicateKey(what)
            )
        )
    }

  /** A constructor tag as a decoder dispatches on it: `decodeRecordSum` and `Summands` read it with
    * `decodeWord`, at full width (`Binary/Decoding/Decoder.hs:670`, `Binary/Coders.hs`,
    * cardano-ledger-binary of cardano-ledger f649f975), so a tag beyond `Int` is none of the small
    * tags of any constructor, never its low 32 bits.
    */
  def small(tag: BigInt): Option[Int] = Option.when(tag.isValidInt)(tag.toInt)

  /** The interval a rational field is bounded to (`BoundedRatio`, `BaseTypes.hs`, f649f975). */
  enum Bound:
    /** `UnitInterval`: 0 to 1 (a pool margin, a committee quorum, a voting threshold). */
    case Unit

    /** `NonNegativeInterval`: 0 up to the `Word64` maximum (a price, `a0`). */
    case NonNegative

  /** The value of tag 30 as the reference decodes it below decoder version 12: `fromCBOR` of
    * `BoundedRatio` reads `decodeRationalWithTag` (`Binary/Plain.hs:155-163`), a tag 30 over a
    * definite or indefinite array of two `decodeInteger` s (any sign, bignum tags 2 and 3
    * included), refuses a zero denominator, and builds `n % d`; `decCBOR` dispatches to it for
    * versions below 12 and to `decodeIntegralRational` from 12 (`BaseTypes.hs:416-427`,
    * cardano-ledger f649f975). The value is then bounded by `boundRational`
    * (`BaseTypes.hs:348-374`): the reduced numerator and denominator must fit the underlying
    * `Word64`, and the value lie in the type's interval. Equal rationals are one value whatever the
    * signs, factors or integer forms they were written with.
    */
  def rational(n: Node, what: DecodeSite, bound: Bound): Result[Rational] =
    ratio(n, what).flatMap(r =>
      Either.cond(
        fits(r, bound),
        r,
        LedgerDecodeError.RationalOutOfBounds(what, LedgerDecodeError.OutOfBounds.Reduced(r))
      )
    )

  /** From 12, `BoundedRatio Word64` reads unsigned components before reducing the ratio
    * (`BaseTypes.hs:416-427`; `Binary/Decoding/DecCBOR.hs:214-225`, cardano-ledger f649f975).
    */
  def rational(n: Node, what: DecodeSite, bound: Bound, version: DecoderVersion): Result[Rational] =
    if !version.atLeast(12) then rational(n, what, bound)
    else
      n.value match
        case Value.Tag(t, inner) if t == 30 =>
          for
            xs <- arrayN(inner, 2, what)
            num <- Unsigned.read[Unsigned.Width.W64](xs(0), what).map(_.value)
            den <- Unsigned.read[Unsigned.Width.W64](xs(1), what).map(_.value)
            _ <- Either.cond(den != 0, (), LedgerDecodeError.ZeroDenominator(what))
            r = Rational(num, den)
            _ <- Either.cond(
              fits(r, bound),
              (),
              LedgerDecodeError.RationalOutOfBounds(what, LedgerDecodeError.OutOfBounds.Reduced(r))
            )
          yield r
        case _ => Left(LedgerDecodeError.ExpectedTag(what, 30, n.value))

  /** `decodeRationalWithTag` (`Binary/Plain.hs:159-168`, cardano-ledger 29a7d656), then the first
    * test of `fromRationalBoundedRatio` over `Word64` (`BaseTypes.hs:349-360`): the reduced
    * rational, when its numerator's magnitude and its denominator are below 2^64. The reference
    * refuses any other in every field, whatever its sign or interval; it is refused here as soon as
    * a bounded run of Euclid's algorithm shows it ([[Rational.within]]), so that no input costs
    * time quadratic in its length, and its reduced value is not kept.
    */
  private[ledger] def ratio(n: Node, what: DecodeSite): Result[Rational] = n.value match
    case Value.Tag(t, inner) if t == 30 =>
      arrayN(inner, 2, what).flatMap(xs =>
        (integer(xs(0), what), integer(xs(1), what)).tupled.flatMap { case (num, den) =>
          if den == 0 then Left(LedgerDecodeError.ZeroDenominator(what))
          else
            Rational
              .within(num, den, Word64Bits)
              .toRight(
                LedgerDecodeError.RationalOutOfBounds(
                  what,
                  LedgerDecodeError.OutOfBounds.Wide(num.abs.bitLength, den.abs.bitLength)
                )
              )
        }
      )
    case _ => Left(LedgerDecodeError.ExpectedTag(what, 30, n.value))

  private val Word64Bits = 64
  private val Word64Max = (BigInt(1) << Word64Bits) - 1

  /** `fromRationalBoundedRatio` over `Word64`. */
  private[ledger] def fits(r: Rational, bound: Bound): Boolean =
    r.numerator >= 0 && r.numerator <= Word64Max && r.denominator <= Word64Max &&
      (bound match
        case Bound.Unit        => r <= Rational.one
        case Bound.NonNegative => true)

  /** `decodeInteger` (cborg `Read.hs`, `peekTokenType` and `readBigUInt`): an integer item of any
    * head width, or a bignum, which cborg recognizes only by the one-byte heads `0xc2` and `0xc3`
    * and reads with `tryConsumeBytes`, a definite byte string. A tag 2 or 3 with a widened head
    * (`0xd8 0x02`) or over an indefinite byte string is not an integer there. Neither distinction
    * is in the decoded tree, so they are read from the original bytes of the tag and its content; a
    * definite byte string of any length head or with leading zeros is still a bignum.
    */
  def integer(n: Node, what: DecodeSite): Result[BigInt] = n.value match
    case Value.UInt(v)                                                     => Right(v)
    case Value.NInt(v)                                                     => Right(v)
    case Value.Tag(t, inner) if (t == 2 || t == 3) && bignumHead(n, inner) =>
      // cborg's bignum is a definite string in every version; `bignumHead` has checked it.
      bytes(inner, what)(using ByteStrings.Definite).map { b =>
        val magnitude = BigInt(1, b.toArray)
        if t == 2 then magnitude else -1 - magnitude
      }
    case _ => Left(LedgerDecodeError.Expected(what, LedgerDecodeError.Shape.Integer, n.value))

  /** The network id of key 15, Alonzo onward (`bodyFields 15` reads it with `From`:
    * `eras/alonzo/impl/src/Cardano/Ledger/Alonzo/TxBody.hs:484`, `Babbage/TxBody.hs:563`,
    * `Conway/TxBody.hs:233`, cardano-ledger f649f975): `DecCBOR Network`, a `decodeWord8` that
    * `word8ToNetwork` takes as `Testnet` (0) or `Mainnet` (1) and fails otherwise
    * (`libs/cardano-ledger-core/src/Cardano/Ledger/BaseTypes.hs:886-907`).
    */
  private[ledger] def networkId(n: Node): Result[BigInt] =
    Unsigned
      .read[Unsigned.Width.W8](n, DecodeField.NetworkId)
      .map(_.value)
      .flatMap(v =>
        Either.cond(v <= 1, v, LedgerDecodeError.NumberOutOfRange(DecodeField.NetworkId, v, 0, 1))
      )

  /** The tag is the one-byte head `0xc2` / `0xc3` and its content a definite-length byte string. */
  private def bignumHead(tag: Node, content: Node): Boolean =
    tag.original.headOption.forall(head => head == 0xc2.toByte || head == 0xc3.toByte) &&
      content.original.headOption.forall(first =>
        ((first & 0xff) >> 5) == 2
      ) && !content.isIndefinite
