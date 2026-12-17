// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.storage.haskell.state

import cats.Order
import scala.collection.immutable.{SortedMap, SortedSet}
import xyz.kd5ujc.scarab.codec.{Bytes, Interned, Rational, Value}
import xyz.kd5ujc.scarab.ledger.Nonce
import xyz.kd5ujc.scarab.ledger.json.BoundedRatio
import xyz.kd5ujc.scarab.ledger.state.{ProtVer, Sorted, VocabError, Word64}
import xyz.kd5ujc.scarab.models.runtime.{
  Codec,
  ConstraintViolation,
  DecodeError,
  Decoded,
  Node,
  Writer,
  at
}

import DecodeError.{Arity, Kind}

/** The encoding version the Haskell ledger's binary layer runs at
  * (`Cardano.Ledger.Binary.Version`): `ProtVer` of the mirror, whose major number is what the
  * format depends on. Consensus writes a state of an era at the lowest version of that era
  * (`toEraCBOR`, `Core/Era.hs:233`), see [[Versions.eraLow]]; a decoder can be run at any version,
  * as the reference's can.
  */
extension (v: ProtVer)
  /** `ifEncodingVersionAtLeast (natVersion @major)`. */
  def atLeast(major: Int): Boolean = v.major.toBigInt >= major

/** The combinators the Haskell ledger-state codecs are built from: the shapes of the ledger's
  * `EncCBOR` /`DecCBOR` of numbers, containers and options, each with the decoder's checks.
  * Instances for the mirror's own types are in [[HaskellStateCodecs]].
  *
  * Sources: `cardano-ledger-binary` 1.9.1.0 (`Encoding/Encoder.hs`, `Decoding/Decoder.hs`), and the
  * ledger packages named in each combinator.
  */
object Wire:
  /** `DecodeError` for the item `n`. */
  def failure[A](n: Node, kind: Kind): Decoded[A] = Left(DecodeError.at(n, kind))

  // ---- numbers

  /** A `Word8`, `Word16`, `Word32` or `Word64` (`bits` wide) as a number. */
  def word(bits: Int): Codec[BigInt] = Codec.uintBig((BigInt(1) << bits) - 1)

  val word16: Codec[BigInt] = word(16)
  val word32: Codec[BigInt] = word(32)

  /** A `Word64` held as its bits (`encodeWord64`/`decodeWord64`). */
  val word64: Codec[Word64] = new Codec[Word64]:
    private val under = word(64)
    def decode(n: Node): Decoded[Word64] =
      under.decode(n).map(v => Word64.fromUnsigned(v.toLong))
    def encode(a: Word64, out: Writer): Unit = out.uint(a.toBigInt)

  /** An `Integer` (`encodeInteger`/`decodeInteger`): a plain integer, or a bignum (tags 2 and 3).
    */
  val integer: Codec[BigInt] = new Codec[BigInt]:
    def decode(n: Node): Decoded[BigInt] = n.value match
      case Value.UInt(v) => Right(v)
      case Value.NInt(v) => Right(v)
      case Value.Tag(t, inner) if t == 2 || t == 3 =>
        inner.value match
          case Value.ByteString(b) =>
            val magnitude = BigInt(1, b.toArray)
            Right(if t == 2 then magnitude else -1 - magnitude)
          case _ => Left(Codec.mismatch("byte string", inner))
      case _ => Left(Codec.mismatch("integer", n))
    def encode(a: BigInt, out: Writer): Unit = out.integer(a)

  /** A smart constructor's refusal, as the decode error that names it. */
  def violation(e: VocabError): Kind = Kind.Domain(e)

  extension [R](c: Codec[R])
    /** The codec of `A`, written as `R` and read through a smart constructor whose refusal is a
      * located decode error. `check` is `R` 's.
      */
    def validated[A](make: R => Either[VocabError, A])(unmake: A => R): Codec[A] =
      new Codec[A]:
        def decode(n: Node): Decoded[A] =
          c.decode(n).flatMap(make(_).left.map(e => DecodeError.at(n, violation(e))))
        def encode(a: A, out: Writer): Unit = c.encode(unmake(a), out)
        override def check(a: A): Option[ConstraintViolation] = c.check(unmake(a))

    /** The codec of `A`, an exact image of `R` (no refusal possible). */
    def imap[A](to: R => A)(from: A => R): Codec[A] =
      new Codec[A]:
        def decode(n: Node): Decoded[A] = c.decode(n).map(to)
        def encode(a: A, out: Writer): Unit = c.encode(from(a), out)
        override def check(a: A): Option[ConstraintViolation] = c.check(from(a))

  extension [A <: AnyRef](c: Codec[A])
    /** The codec of `A` whose decoded values are shared across one decode: equal values come out as
      * the one instance that was decoded first, of `kind` (see
      * [[xyz.kd5ujc.scarab.codec.Interned]]).
      */
    def interned(kind: Interned[A]): Codec[A] =
      new Codec[A]:
        def decode(n: Node): Decoded[A] = c.decode(n).map(n.share(kind))
        def encode(a: A, out: Writer): Unit = c.encode(a, out)
        override def check(a: A): Option[ConstraintViolation] = c.check(a)

  /** The hashes of a decode, of every size: the same key, script or pool hash is in many places. */
  private val hashes = new Interned[Bytes]

  /** A byte string of exactly `size` bytes, shared across a decode. */
  def hash(size: Int): Codec[Bytes] = Codec.bytesSized(size, size).interned(hashes)

  // ---- rationals

  private def ratioItems(n: Node): Decoded[(BigInt, BigInt)] = n.value match
    case Value.Arr(xs) if xs.sizeIs == 2 =>
      for
        num <- integer.decode(xs(0)).at("numerator")
        den <- integer.decode(xs(1)).at("denominator")
        _ <- Either.cond(
          den.signum != 0,
          (),
          DecodeError.at(xs(1), Kind.OutOfRange("a non-zero denominator", den)).at("denominator")
        )
      yield (num, den)
    case Value.Arr(xs) => Left(DecodeError.at(n, Kind.BadArity(Arity.Exactly(2), xs.size)))
    case _             => Left(Codec.mismatch("array", n))

  /** `decodeIntegralRational @Word64` after its tag (`Decoding/DecCBOR.hs:271-280`, cardano-ledger
    * 9df9f98c): `decodeList` of `Word64`, then exactly two of them, the denominator not zero.
    */
  private def word64RatioItems(n: Node): Decoded[(BigInt, BigInt)] = n.value match
    case Value.Arr(xs) =>
      xs.foldLeft[Decoded[Vector[BigInt]]](Right(Vector.empty))((acc, x) =>
        acc.flatMap(vs => word(64).decode(x).map(vs :+ _))
      ).flatMap {
        case Vector(num, den) if den.signum != 0 => Right((num, den))
        case Vector(_, den) =>
          Left(
            DecodeError.at(xs(1), Kind.OutOfRange("a non-zero denominator", den)).at("denominator")
          )
        case vs => Left(DecodeError.at(n, Kind.BadArity(Arity.Exactly(2), vs.size)))
      }
    case _ => Left(Codec.mismatch("array", n))

  /** A plain `Ratio Integer` (`encodeRatio`, `Encoder.hs:301-306`): tag 30 from version 9, absent
    * before. The decoder takes the tag when it is there from version 9 (`decodeRational`,
    * `Decoder.hs:474-483`).
    */
  def ratio(using v: ProtVer): Codec[Rational] = new Codec[Rational]:
    def decode(n: Node): Decoded[Rational] =
      val body = n.value match
        case Value.Tag(t, inner) if v.atLeast(9) && t == 30 => Right(inner)
        case Value.Tag(t, _) => Left(DecodeError.at(n, Kind.BadTag(30, t)))
        case _               => Right(n)
      body.flatMap(ratioItems(_).map((a, b) => Rational(a, b)))
    def encode(a: Rational, out: Writer): Unit =
      if v.atLeast(9) then out.tag(30)
      out.arrayHead(2)
      out.integer(a.numerator)
      out.integer(a.denominator)

  /** A bounded ratio (`UnitInterval`, `NonNegativeInterval`, `PositiveInterval`): always tag 30,
    * whatever the version (`Plain.encodeRatioWithTag`, `BaseTypes.hs:384`), both numbers `Word64`,
    * and in `lo..hi` (`hi` absent: unbounded above). The decoder requires the tag and reads the two
    * numbers with `items`; the reduced value is then bounded (`boundRational`).
    */
  private def bounded(
      what: String,
      lo: Rational,
      hi: Option[Rational],
      items: Node => Decoded[(BigInt, BigInt)]
  ): Codec[Rational] =
    new Codec[Rational]:
      private val max = (BigInt(1) << 64) - 1
      def decode(n: Node): Decoded[Rational] = n.value match
        case Value.Tag(t, inner) if t == 30 =>
          items(inner).flatMap { (num, den) =>
            val r = Rational(num, den)
            val fits = r.numerator.signum >= 0 && r.numerator <= max && r.denominator <= max
            if fits && r >= lo && hi.forall(r <= _) then Right(r)
            else Left(DecodeError.at(n, Kind.OutOfRange(what, num)))
          }
        case Value.Tag(t, _) => Left(DecodeError.at(n, Kind.BadTag(30, t)))
        case _               => Left(Codec.mismatch("tag 30", n))
      def encode(a: Rational, out: Writer): Unit =
        out.tag(30)
        out.arrayHead(2)
        out.uint(a.numerator)
        out.uint(a.denominator)
      override def check(a: Rational): Option[ConstraintViolation] =
        Codec.refuse(
          !(a.numerator.signum >= 0 && a.numerator <= max && a.denominator <= max &&
            a >= lo && hi.forall(a <= _)),
          "ratio",
          what,
          s"${a.numerator}/${a.denominator}"
        )

  /** How `decCBOR` of `BoundedRatio b Word64` reads the two numbers at version `v`
    * (`BaseTypes.hs:407-428`, cardano-ledger 9df9f98c): from version 12
    * `decodeIntegralRational @Word64`, each a `Word64`; before it `Plain.decodeRationalWithTag`
    * (`Binary/Plain.hs:159-167`), each an `Integer`, so that `[-1, -1]` reads as 1 there.
    */
  private def boundedItems(v: ProtVer): Node => Decoded[(BigInt, BigInt)] =
    if v.atLeast(12) then word64RatioItems else ratioItems

  private val unitWhat = "a ratio in 0..1"
  private val nonNegativeWhat = "a non-negative ratio"

  /** `UnitInterval`: a ratio in 0..1, read as before version 12 ([[unitIntervalAt]]). */
  val unitInterval: Codec[Rational] =
    bounded(unitWhat, Rational.zero, Some(Rational.one), ratioItems)

  /** `NonNegativeInterval`: a ratio of two `Word64` s, read as before version 12
    * ([[nonNegativeIntervalAt]]).
    */
  val nonNegativeInterval: Codec[Rational] =
    bounded(nonNegativeWhat, Rational.zero, None, ratioItems)

  /** `UnitInterval` read as at version `v` ([[boundedItems]]). */
  def unitIntervalAt(using v: ProtVer): Codec[Rational] =
    bounded(unitWhat, Rational.zero, Some(Rational.one), boundedItems(v))

  /** `NonNegativeInterval` read as at version `v` ([[boundedItems]]). */
  def nonNegativeIntervalAt(using v: ProtVer): Codec[Rational] =
    bounded(nonNegativeWhat, Rational.zero, None, boundedItems(v))

  /** `PositiveInterval` (cardano-ledger 9df9f98c `BaseTypes.hs:489-510`): a ratio of two `Word64` s
    * of at least `positiveIntervalEpsilon`, `1 % 10^19`, read as at version `v` ([[boundedItems]]).
    */
  def positiveIntervalAt(using v: ProtVer): Codec[Rational] =
    bounded("a positive ratio", BoundedRatio.Positive.lower, None, boundedItems(v))

  // ---- options

  /** `StrictMaybe a` and `Maybe a` (`encodeStrictMaybe`, `Encoder.hs:331`): `[]` or `[x]`. */
  def strictMaybe[A](inner: Codec[A]): Codec[Option[A]] = new Codec[Option[A]]:
    def decode(n: Node): Decoded[Option[A]] = n.value match
      case Value.Arr(xs) if xs.isEmpty     => Right(None)
      case Value.Arr(xs) if xs.sizeIs == 1 => inner.decode(xs(0)).map(Some(_))
      case Value.Arr(xs) => Left(DecodeError.at(n, Kind.BadArity(Arity.OneOf(0, 1), xs.size)))
      case _             => Left(Codec.mismatch("array", n))
    def encode(a: Option[A], out: Writer): Unit = a match
      case None => out.arrayHead(0)
      case Some(x) =>
        out.arrayHead(1)
        inner.encode(x, out)
    override def check(a: Option[A]): Option[ConstraintViolation] = a.flatMap(inner.check)

  /** A `StrictMaybe` that this build holds only empty: `[]` is read, and written, as `None`; a
    * present item is refused with `refusal`, unread, and a list of another length as
    * [[strictMaybe]] refuses it.
    */
  def emptyStrictMaybe[E <: xyz.kd5ujc.scarab.codec.DomainError](refusal: E): Codec[None.type] =
    new Codec[None.type]:
      def decode(n: Node): Decoded[None.type] = n.value match
        case Value.Arr(xs) if xs.isEmpty     => Right(None)
        case Value.Arr(xs) if xs.sizeIs == 1 => Left(DecodeError.at(xs(0), Kind.Domain(refusal)))
        case Value.Arr(xs) => Left(DecodeError.at(n, Kind.BadArity(Arity.OneOf(0, 1), xs.size)))
        case _             => Left(Codec.mismatch("array", n))
      def encode(a: None.type, out: Writer): Unit = out.arrayHead(0)

  /** `encodeNullStrictMaybe` (`Encoder.hs:340`): `null` or the value itself. */
  def nullable[A](inner: Codec[A]): Codec[Option[A]] = Codec.nullable(inner)

  // ---- nonces

  /** `Nonce` (`BaseTypes.hs:574-577`): `[0]` for the neutral nonce, `[1, hash]`. */
  val nonce: Codec[Nonce] = new Codec[Nonce]:
    private val h = hash(32)
    def decode(n: Node): Decoded[Nonce] =
      variant(n).flatMap {
        case (t, Vector()) if t == 0  => Right(Nonce.Neutral)
        case (t, Vector(x)) if t == 1 => h.decode(x).map(Nonce.Hash(_)).at("hash")
        case (t, xs)                  => unknownVariant(n, "Nonce", t, xs.size)
      }
    def encode(a: Nonce, out: Writer): Unit = a match
      case Nonce.Neutral =>
        out.arrayHead(1)
        out.uint(0L)
      case Nonce.Hash(x) =>
        out.arrayHead(2)
        out.uint(1L)
        h.encode(x, out)
    override def check(a: Nonce): Option[ConstraintViolation] = a match
      case Nonce.Neutral => None
      case Nonce.Hash(x) => h.check(x)

  // ---- containers

  /** A set: tag 258 from version 9, and the variable-length framing (`encodeSet`,
    * `Encoder.hs:479-491`). The decoder takes elements in any order and either length form
    * (`decodeSet`, `Decoder.hs:952-962`): from version 9 the tag is optional and a repeated element
    * is an error; before it the tag is not permitted and repeats are ignored.
    *
    * The elements go into a builder of the set: inserting them one by one into the immutable set,
    * or collecting them first and building the set from them, decoded a real preprod state 20 to 30
    * percent slower and allocated twice as much (`docs/performance.md` section 47).
    */
  @SuppressWarnings(Array("org.wartremover.warts.MutableDataStructures"))
  def setOf[A](elem: Codec[A])(using Order[A], ProtVer): Codec[SortedSet[A]] =
    val v = summon[ProtVer]
    new Codec[SortedSet[A]]:
      def decode(n: Node): Decoded[SortedSet[A]] =
        // an array is asked for first: reading the value of a set of a million elements would make
        // the vector of its items, which is what this decoder is here to avoid
        val body = n.items match
          case Some(_) => Right(n)
          case None =>
            n.value match
              case Value.Tag(t, inner) if v.atLeast(9) && t == 258 => Right(inner)
              case Value.Tag(t, _) => Left(DecodeError.at(n, Kind.BadTag(258, t)))
              case _               => Right(n)
        body.flatMap(b =>
          b.items match
            case Some(items) =>
              // the builder is local to this call and does not escape it
              val builder = SortedSet.newBuilder[A](using Order[A].toOrdering)
              Elements.decodeInto(items, elem)(builder += _).flatMap { seen =>
                val set = builder.result()
                if v.atLeast(9) && set.sizeIs != seen then
                  Left(DecodeError.at(b, Kind.DuplicateElement(s"${seen - set.size} repeated")))
                else Right(set)
              }
            case None => Left(Codec.mismatch("array", b))
        )
      def encode(a: SortedSet[A], out: Writer): Unit =
        if v.atLeast(9) then out.tag(258)
        out.variableArray(a.size)(a.foreach(elem.encode(_, out)))
      override def check(a: SortedSet[A]): Option[ConstraintViolation] =
        a.iterator.flatMap(elem.check).nextOption()

  /** A map, in key order, with the variable-length framing (`encodeMap`, `Encoder.hs:397-408`). The
    * decoder takes entries in any order and either length form (`decodeMapByKey`,
    * `Decoder.hs:815-830`); from version 9 a repeated key is an error, before it the last wins.
    *
    * The entries go into a builder of the map, as [[setOf]]'s elements do (section 47).
    */
  @SuppressWarnings(Array("org.wartremover.warts.MutableDataStructures"))
  def mapOf[K, V](key: Codec[K], value: Codec[V])(using Order[K], ProtVer): Codec[SortedMap[K, V]] =
    val v = summon[ProtVer]
    new Codec[SortedMap[K, V]]:
      def decode(n: Node): Decoded[SortedMap[K, V]] = n.entries match
        case Some(entries) =>
          // the builder is local to this call and does not escape it
          val builder = SortedMap.newBuilder[K, V](using Order[K].toOrdering)
          Elements.decodePairsInto(entries, key, value)(builder += _ -> _).flatMap { seen =>
            val map = builder.result()
            if v.atLeast(9) && map.sizeIs != seen then
              Left(DecodeError.at(n, Kind.DuplicateKey(s"${seen - map.size} repeated")))
            else Right(map)
          }
        case _ => Left(Codec.mismatch("map", n))
      def encode(a: SortedMap[K, V], out: Writer): Unit =
        out.variableMap(a.size)(a.foreach { (k, x) =>
          key.encode(k, out)
          value.encode(x, out)
        })
      override def check(a: SortedMap[K, V]): Option[ConstraintViolation] =
        a.iterator.flatMap((k, x) => key.check(k).orElse(value.check(x))).nextOption()

  /** A map the caller holds unordered (the node's own `Map`), written in key order with the
    * variable-length framing, as [[mapOf]]; read in either framing.
    */
  def sortedMapOf[K: Order, V](key: Codec[K], value: Codec[V])(using ProtVer): Codec[Map[K, V]] =
    mapOf(key, value).imap(m => m: Map[K, V])(m => Sorted.map(m))

  /** A set the caller holds unordered, written in element order, as [[setOf]]. */
  def sortedSetOf[A: Order](elem: Codec[A])(using ProtVer): Codec[Set[A]] =
    setOf(elem).imap(s => s: Set[A])(s => Sorted.set(s))

  /** A set with a definite length whatever its size (tag 258 from version 9): how a few
    * node-to-client answers write one, with the order and the reading of [[sortedSetOf]].
    */
  def definiteSetOf[A: Order](elem: Codec[A])(using v: ProtVer): Codec[Set[A]] =
    val sorted = sortedSetOf(elem)
    new Codec[Set[A]]:
      def decode(n: Node): Decoded[Set[A]] = sorted.decode(n)
      def encode(a: Set[A], out: Writer): Unit =
        if v.atLeast(9) then out.tag(258)
        out.arrayHead(a.size)
        Sorted.set(a).foreach(elem.encode(_, out))
      override def check(a: Set[A]): Option[ConstraintViolation] = sorted.check(a)

  /** A map with a definite length whatever its size, with the order and the reading of
    * [[sortedMapOf]].
    */
  def definiteMapOf[K: Order, V](key: Codec[K], value: Codec[V])(using
      ProtVer
  ): Codec[Map[K, V]] =
    val sorted = sortedMapOf(key, value)
    new Codec[Map[K, V]]:
      def decode(n: Node): Decoded[Map[K, V]] = sorted.decode(n)
      def encode(a: Map[K, V], out: Writer): Unit =
        out.mapHead(a.size)
        Sorted.map(a).foreach { (k, x) =>
          key.encode(k, out)
          value.encode(x, out)
        }
      override def check(a: Map[K, V]): Option[ConstraintViolation] = sorted.check(a)

  /** The codec of a value that is only ever written (an answer of the node-to-client protocol that
    * the reference never reads back): reading it is refused.
    */
  def writeOnly[A](shape: String)(put: (A, Writer) => Unit): Codec[A] = new Codec[A]:
    def decode(n: Node): Decoded[A] =
      Left(DecodeError.at(n, Kind.Unsupported(s"reading $shape (it is only written)")))
    def encode(a: A, out: Writer): Unit = put(a, out)

  /** A sequence (`StrictSeq`, `encodeStrictSeq`, `Encoder.hs:516`): the variable-length framing in
    * order; the decoder reads either length form.
    *
    * The elements are put in front of a list and turned around once: appending each to a vector
    * copies the vector's last block every time, and decoded a real preprod state about 9 percent
    * slower (`docs/performance.md` section 47).
    */
  def seqOf[A](elem: Codec[A]): Codec[Vector[A]] = new Codec[Vector[A]]:
    def decode(n: Node): Decoded[Vector[A]] = n.items match
      case Some(items) =>
        Elements
          .foldInto(items, elem)(List.empty[A])((xs, x) => x :: xs)
          .map(_._1.reverseIterator.toVector)
      case None => Left(Codec.mismatch("array", n))
    def encode(a: Vector[A], out: Writer): Unit =
      out.variableArray(a.size)(a.foreach(elem.encode(_, out)))
    override def check(a: Vector[A]): Option[ConstraintViolation] =
      a.iterator.flatMap(elem.check).nextOption()

  /** The items of an array of known size, or the arity error. */
  def items(n: Node, size: Int): Decoded[Vector[Node]] =
    xyz.kd5ujc.scarab.models.runtime.Arr.exact(n, size)

  /** A tagged alternative `[tag, field ...]`: the tag and the fields after it. */
  def variant(n: Node): Decoded[(BigInt, Vector[Node])] = n.value match
    case Value.Arr(first +: fields) =>
      first.value match
        case Value.UInt(tag) => Right((tag, fields))
        case _               => Left(Codec.mismatch("unsigned integer", first))
    case Value.Arr(_) => Left(DecodeError.at(n, Kind.BadArity(Arity.AtLeast(1), 0)))
    case _            => Left(Codec.mismatch("array", n))

  /** An alternative with a tag or arity the sum does not have. */
  def unknownVariant[A](n: Node, sum: String, tag: BigInt, size: Int): Decoded[A] =
    Left(
      DecodeError.at(n, Kind.LiteralMismatch(s"a $sum alternative", s"tag $tag with $size fields"))
    )

  /** Decode a list of items with one codec, reporting the index of the first failure. */
  private[state] object Elements:
    def decodeAll[A](items: Vector[Node], elem: Codec[A]): Decoded[Vector[A]] =
      foldInto(items.iterator, elem)(Vector.empty[A])(_ :+ _).map(_._1)

    /** The elements of an array decoded as they are read and folded into `zero` with `step`: a
      * sequence of a million is never held as a vector of its nodes as well. Answers the result and
      * the number of elements, or the first failure and the index it is at.
      */
    def foldInto[A, B](items: Iterator[Node], elem: Codec[A])(zero: B)(
        step: (B, A) => B
    ): Decoded[(B, Int)] =
      @scala.annotation.tailrec
      def go(result: B, i: Int): Decoded[(B, Int)] =
        if !items.hasNext then Right((result, i))
        else
          elem.decode(items.next()) match
            case Right(a) => go(step(result, a), i + 1)
            case Left(e)  => Left(e.at(s"[$i]"))
      go(zero, 0)

    /** The elements of an array decoded as they are read, each handed to `out` and none kept here:
      * a set of a million is never held as a vector of its nodes or of its decoded elements.
      * Answers the number of elements, or the first failure and the index it is at.
      */
    def decodeInto[A](items: Iterator[Node], elem: Codec[A])(out: A => Unit): Decoded[Int] =
      @scala.annotation.tailrec
      def go(i: Int): Decoded[Int] =
        if !items.hasNext then Right(i)
        else
          elem.decode(items.next()) match
            case Right(a) =>
              out(a)
              go(i + 1)
            case Left(e) => Left(e.at(s"[$i]"))
      go(0)

    /** The entries of a map decoded as they are read, each pair handed to `out`: a map of a million
      * entries is never held as a vector of the pairs of its nodes or of its decoded pairs. Answers
      * the number of entries, or the first failure and the index it is at.
      */
    def decodePairsInto[K, V](
        pairs: Iterator[(Node, Node)],
        key: Codec[K],
        value: Codec[V]
    )(out: (K, V) => Unit): Decoded[Int] =
      @scala.annotation.tailrec
      def go(i: Int): Decoded[Int] =
        if !pairs.hasNext then Right(i)
        else
          val (k, x) = pairs.next()
          key.decode(k).left.map(_.at(s"key[$i]")) match
            case Left(e) => Left(e)
            case Right(kk) =>
              value.decode(x).left.map(_.at(s"value[$i]")) match
                case Left(e) => Left(e)
                case Right(vv) =>
                  out(kk, vv)
                  go(i + 1)
      go(0)
