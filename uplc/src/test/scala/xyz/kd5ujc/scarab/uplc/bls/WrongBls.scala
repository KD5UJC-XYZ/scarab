// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.uplc.bls

import cats.syntax.all.*
import java.nio.charset.StandardCharsets
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.uplc.DefaultFun
import xyz.kd5ujc.scarab.uplc.DefaultFun.*

/** Libraries that are each wrong in one operation, over the production one: what the comparison
  * ([[BlsReplay]]) must be able to see. Each is a mistake that a real library or its binding could
  * make.
  */
object WrongBls:
  /** A backend, and the builtin it has wrong. */
  final case class Wrong(operation: DefaultFun, backend: BlsBackend)

  /** One group of the production operations, with what a mistake in it needs; `unchecked` gives the
    * point of an encoding on the curve, without the subgroup check.
    */
  private final class Parts[P](
      val right: BlsGroup[P],
      val group: Group,
      val unchecked: Bytes => P
  ):
    val curve: BlsCurve.Curve = BlsCurve(group)
    val zero: P = unchecked(curve.compress(None))
    val generator: P = unchecked(curve.compress(curve.generator))
    val lowOrder: Set[Bytes] =
      BlsCurve
        .smallOrders(group)
        .map(curve.torsion)
        .flatMap(a => Vector(a, curve.neg(a)))
        .map(curve.compress)
        .toSet
    def is(a: P, b: P): Boolean = right.equal(a, b) == Right(true)
    def isZero(a: P): Boolean = is(a, zero)

  private class Altered[P](val parts: Parts[P]) extends BlsGroup[P]:
    protected val right: BlsGroup[P] = parts.right
    def uncompress(bytes: Bytes): Result[P] = right.uncompress(bytes)
    def compress(p: P): Result[Bytes] = right.compress(p)
    def add(a: P, b: P): Result[P] = right.add(a, b)
    def neg(a: P): Result[P] = right.neg(a)
    def equal(a: P, b: P): Result[Boolean] = right.equal(a, b)
    def scalarMul(k: BigInt, a: P, bounded: Boolean): Result[P] = right.scalarMul(k, a, bounded)
    def multiScalarMul(ks: Vector[BigInt], ps: Vector[P]): Result[P] = right.multiScalarMul(ks, ps)
    def hashToGroup(message: Bytes, dst: Bytes): Result[P] = right.hashToGroup(message, dst)

  private class Over(
      val name: String,
      val g1: BlsGroup[G1Element] = ScarabBls.g1,
      val g2: BlsGroup[G2Element] = ScarabBls.g2
  ) extends BlsBackend:
    type P1 = G1Element
    type P2 = G2Element
    type Ml = MlResult
    def millerLoop(a: P1, b: P2): Result[Ml] = ScarabBls.millerLoop(a, b)
    def mulMlResult(a: Ml, b: Ml): Result[Ml] = ScarabBls.mulMlResult(a, b)
    def finalVerify(a: Ml, b: Ml): Result[Boolean] = ScarabBls.finalVerify(a, b)

  private val parts1 = Parts(ScarabBls.g1, Group.G1, G1Element.fromCompressed)
  private val parts2 = Parts(ScarabBls.g2, Group.G2, G2Element.fromCompressed)

  private type Alteration = [P] => Parts[P] => BlsGroup[P]

  private def groups(g1: DefaultFun, g2: DefaultFun)(
      mistakes: (String, Alteration)*
  ): Vector[Wrong] =
    mistakes.toVector.flatMap((name, alter) =>
      Vector(
        Wrong(g1, Over(s"G1 $name", g1 = alter(parts1))),
        Wrong(g2, Over(s"G2 $name", g2 = alter(parts2)))
      )
    )

  private def decoding(
      change: [P] => (Parts[P], Bytes) => Either[BlsRefusal | BlsFault, P]
  ): Alteration = [P] =>
    (p: Parts[P]) =>
      new Altered[P](p):
        override def uncompress(bytes: Bytes): Result[P] = change(p, bytes)

  private def flagged(bytes: Bytes, clear: Int, set: Int): Bytes =
    if bytes.isEmpty then bytes
    else Bytes(bytes.value.updated(0, ((bytes.value(0) & ~clear) | set).toByte))

  private def hasFlags(bytes: Bytes, flags: Int): Boolean =
    bytes.headOption.exists(b => (b & flags) == flags)

  /** The coordinates of an encoding, each reduced. */
  private def reduced(bytes: Bytes): Bytes =
    val halves = (0 until bytes.size / 48).toVector.map(i =>
      val half = BigInt(1, bytes.slice(48 * i, 48 * i + 48).toArray)
      if i == 0 then half.mod(BigInt(1) << 381) else half
    )
    val digits = halves.flatMap { x =>
      val b = x.mod(BlsCurve.P).toByteArray.toVector.dropWhile(_ == 0)
      Vector.fill(48 - b.size)(0.toByte) ++ b
    }
    flagged(Bytes(digits), 0, bytes.value(0) & 0xe0)

  private val uncompress = groups(Bls12_381_G1_uncompress, Bls12_381_G2_uncompress)(
    "uncompress without the subgroup check" -> decoding(
      [P] =>
        (p: Parts[P], b: Bytes) =>
          p.right.uncompress(b) match
            case Left(BlsRefusal.PointNotInGroup) => Right(p.unchecked(b))
            case result                           => result
    ),
    "uncompress takes a point of low order" -> decoding(
      [P] =>
        (p: Parts[P], b: Bytes) =>
          if p.lowOrder(b) then Right(p.unchecked(b)) else p.right.uncompress(b)
    ),
    "uncompress calls every point off the group off the curve" -> decoding(
      [P] =>
        (p: Parts[P], b: Bytes) =>
          p.right.uncompress(b).leftMap {
            case BlsRefusal.PointNotInGroup => BlsRefusal.PointNotOnCurve
            case other                      => other
        }
    ),
    "uncompress calls every point off the curve a bad encoding" -> decoding(
      [P] =>
        (p: Parts[P], b: Bytes) =>
          p.right.uncompress(b).leftMap {
            case BlsRefusal.PointNotOnCurve => BlsRefusal.BadEncoding
            case other                      => other
        }
    ),
    "uncompress ignores the sign" -> decoding(
      [P] => (p: Parts[P], b: Bytes) => p.right.uncompress(flagged(b, 0x20, 0))
    ),
    "uncompress ignores the sign of infinity" -> decoding(
      [P] =>
        (p: Parts[P], b: Bytes) =>
          p.right.uncompress(if hasFlags(b, 0x40) then flagged(b, 0x20, 0) else b)
    ),
    "uncompress ignores the bytes of infinity" -> decoding(
      [P] =>
        (p: Parts[P], b: Bytes) =>
          if b.size == p.curve.size && hasFlags(b, 0xc0) && !hasFlags(b, 0x20) then Right(p.zero)
          else p.right.uncompress(b)
    ),
    "uncompress ignores the last byte of infinity" -> decoding(
      [P] =>
        (p: Parts[P], b: Bytes) =>
          if b.size == p.curve.size && hasFlags(b, 0xc0) then
            p.right.uncompress(b.take(b.size - 1) ++ Bytes.wrap(Array(0.toByte)))
          else p.right.uncompress(b)
    ),
    "uncompress ignores bytes 40 to 47 of infinity" -> decoding(
      [P] =>
        (p: Parts[P], b: Bytes) =>
          if b.size == p.curve.size && hasFlags(b, 0xc0) then
            p.right.uncompress(b.take(40) ++ Bytes.wrap(new Array[Byte](8)) ++ b.drop(48))
          else p.right.uncompress(b)
    ),
    "uncompress does not ask for the compression flag" -> decoding(
      [P] => (p: Parts[P], b: Bytes) => p.right.uncompress(flagged(b, 0, 0x80))
    ),
    "uncompress reduces the coordinates" -> decoding(
      [P] =>
        (p: Parts[P], b: Bytes) =>
          p.right.uncompress(if b.size == p.curve.size then reduced(b) else b)
    ),
    "uncompress ignores bytes that follow" -> decoding(
      [P] => (p: Parts[P], b: Bytes) => p.right.uncompress(b.take(p.curve.size))
    ),
    "uncompress takes the uncompressed form" -> decoding(
      [P] =>
        (p: Parts[P], b: Bytes) =>
          if b.size == 2 * p.curve.size && !hasFlags(b, 0x80) then
            Either.catchNonFatal(p.unchecked(b)).leftMap(e => BlsFault(e.toString))
          else p.right.uncompress(b)
    ),
    "uncompress takes an empty string for infinity" -> decoding(
      [P] => (p: Parts[P], b: Bytes) => if b.isEmpty then Right(p.zero) else p.right.uncompress(b)
    )
  ) :+ Wrong(
    Bls12_381_G2_uncompress,
    Over(
      "G2 uncompress clears flag bits of the second half",
      g2 = new Altered(parts2):
        override def uncompress(bytes: Bytes): Result[G2Element] =
          right.uncompress(
            if bytes.size == 96 then bytes.take(48) ++ flagged(bytes.drop(48), 0xe0, 0) else bytes
          )
    )
  )

  private val compress = groups(Bls12_381_G1_compress, Bls12_381_G2_compress)(
    "compress leaves the sign out" -> ([P] =>
      (p: Parts[P]) =>
        new Altered[P](p):
          override def compress(a: P): Result[Bytes] =
            right.compress(a).map(b => if hasFlags(b, 0x40) then b else flagged(b, 0x20, 0))),
    "compress gives infinity as zeros" -> ([P] =>
      (p: Parts[P]) =>
        new Altered[P](p):
          override def compress(a: P): Result[Bytes] =
            right.compress(a).map(b => if hasFlags(b, 0x40) then flagged(b, 0xff, 0) else b))
  )

  private val add = groups(Bls12_381_G1_add, Bls12_381_G2_add)(
    "add has no doubling" -> ([P] =>
      (p: Parts[P]) =>
        new Altered[P](p):
          override def add(a: P, b: P): Result[P] =
            if p.is(a, b) then Right(p.zero) else right.add(a, b)),
    "add doubles opposite points" -> ([P] =>
      (p: Parts[P]) =>
        new Altered[P](p):
          override def add(a: P, b: P): Result[P] =
            right.add(a, b).flatMap(sum => if p.isZero(sum) then right.add(a, a) else Right(sum))),
    "add gives infinity for infinity on the right" -> ([P] =>
      (p: Parts[P]) =>
        new Altered[P](p):
          override def add(a: P, b: P): Result[P] =
            if p.isZero(b) then Right(b) else right.add(a, b)),
    "add gives infinity for infinity on the left" -> ([P] =>
      (p: Parts[P]) =>
        new Altered[P](p):
          override def add(a: P, b: P): Result[P] =
            if p.isZero(a) then Right(a) else right.add(a, b)),
    "add takes points of one y for one point" -> ([P] =>
      (p: Parts[P]) =>
        new Altered[P](p):
          private val lambda = BlsCurve.X * BlsCurve.X - 1
          override def add(a: P, b: P): Result[P] =
            right
              .scalarMul(lambda, a, bounded = true)
              .flatMap(c => if p.is(b, c) then right.add(a, a) else right.add(a, b)))
  )

  private val neg = groups(Bls12_381_G1_neg, Bls12_381_G2_neg)(
    "neg changes nothing" -> ([P] =>
      (p: Parts[P]) =>
        new Altered[P](p):
          override def neg(a: P): Result[P] = Right(a)),
    "neg fails on infinity" -> ([P] =>
      (p: Parts[P]) =>
        new Altered[P](p):
          override def neg(a: P): Result[P] =
            if p.isZero(a) then Left(BlsFault("infinity")) else right.neg(a))
  )

  private val equal = groups(Bls12_381_G1_equal, Bls12_381_G2_equal)(
    "equal ignores the sign" -> ([P] =>
      (p: Parts[P]) =>
        new Altered[P](p):
          override def equal(a: P, b: P): Result[Boolean] =
            right.neg(b).map(c => p.is(a, b) || p.is(a, c))),
    "equal is false for two infinities" -> ([P] =>
      (p: Parts[P]) =>
        new Altered[P](p):
          override def equal(a: P, b: P): Result[Boolean] = Right(p.is(a, b) && !p.isZero(a))),
    "equal is true beside infinity on the right" -> ([P] =>
      (p: Parts[P]) =>
        new Altered[P](p):
          override def equal(a: P, b: P): Result[Boolean] = Right(p.is(a, b) || p.isZero(b))),
    "equal is true beside infinity on the left" -> ([P] =>
      (p: Parts[P]) =>
        new Altered[P](p):
          override def equal(a: P, b: P): Result[Boolean] = Right(p.is(a, b) || p.isZero(a))),
    "equal is always true" -> ([P] =>
      (p: Parts[P]) =>
        new Altered[P](p):
          override def equal(a: P, b: P): Result[Boolean] = Right(true)),
    "equal is always false" -> ([P] =>
      (p: Parts[P]) =>
        new Altered[P](p):
          override def equal(a: P, b: P): Result[Boolean] = Right(false))
  )

  /** The scalar another than the one given, once the right bound has passed it. */
  private def multiplying(change: BigInt => BigInt): Alteration = [P] =>
    (p: Parts[P]) =>
      new Altered[P](p):
        override def scalarMul(k: BigInt, a: P, bounded: Boolean): Result[P] =
          right.scalarMul(k, a, bounded).flatMap { product =>
            val other = change(k)
            if other == k then Right(product) else right.scalarMul(other, a, bounded = false)
        }

  private val Bound = BigInt(1) << 4095

  /** The bound replaced by `refuses` (of the scalar and of whether the builtin is bounded). */
  private def bounding(refuses: (BigInt, Boolean) => Boolean): Alteration = [P] =>
    (p: Parts[P]) =>
      new Altered[P](p):
        override def scalarMul(k: BigInt, a: P, bounded: Boolean): Result[P] =
          if refuses(k, bounded) then Left(BlsRefusal.ScalarOutOfBounds)
          else right.scalarMul(k, a, bounded = false)

  private def mask(bits: Int): BigInt = (BigInt(1) << bits) - 1

  private val scalarMul = groups(Bls12_381_G1_scalarMul, Bls12_381_G2_scalarMul)(
    "scalarMul takes the absolute value" -> multiplying(_.abs),
    "scalarMul keeps 256 bits" -> multiplying(k => (k.abs & mask(256)) * k.signum),
    "scalarMul keeps 255 bits" -> multiplying(k => (k.abs & mask(255)) * k.signum),
    "scalarMul keeps 512 bits" -> multiplying(k => (k.abs & mask(512)) * k.signum),
    "scalarMul reads two's complement as unsigned" -> multiplying(k =>
      if k.signum < 0 then k + (BigInt(1) << (k.bitLength / 8 * 8 + 8)) else k
    ),
    "scalarMul takes r-1 for r" -> multiplying(k =>
      if k.mod(BlsCurve.R) == BlsCurve.R - 1 then BigInt(0) else k
    ),
    "scalarMul by a multiple of r gives the point" -> multiplying(k =>
      if k != 0 && k.mod(BlsCurve.R) == 0 then BigInt(1) else k
    ),
    "scalarMul by zero gives the point" -> multiplying(k => if k == 0 then BigInt(1) else k),
    "scalarMul has no bound" -> bounding((_, _) => false),
    "scalarMul bounds every variant" -> bounding((k, _) => k < -Bound || k >= Bound),
    "scalarMul refuses the least scalar" ->
      bounding((k, bounded) => bounded && k.abs >= Bound),
    "scalarMul refuses the greatest scalar" ->
      bounding((k, bounded) => bounded && (k < -Bound || k >= Bound - 1)),
    "scalarMul takes the first scalar above the bound" ->
      bounding((k, bounded) => bounded && (k < -Bound || k > Bound)),
    "scalarMul takes the first scalar below the bound" ->
      bounding((k, bounded) => bounded && (k < -Bound - 1 || k >= Bound)),
    "scalarMul fails on infinity" -> ([P] =>
      (p: Parts[P]) =>
        new Altered[P](p):
          override def scalarMul(k: BigInt, a: P, bounded: Boolean): Result[P] =
            if p.isZero(a) then Left(BlsFault("infinity")) else right.scalarMul(k, a, bounded))
  )

  /** A sum over other terms than those given, once the right one is not refused. */
  private def summing(
      change: [P] => (Parts[P], Vector[(BigInt, P)]) => Vector[(BigInt, P)]
  ): Alteration = [P] =>
    (p: Parts[P]) =>
      new Altered[P](p):
        override def multiScalarMul(ks: Vector[BigInt], ps: Vector[P]): Result[P] =
          right.multiScalarMul(ks, ps).flatMap { sum =>
            val terms = ks.zip(ps)
            val others = change(p, terms)
            if others == terms then Right(sum)
            else right.multiScalarMul(others.map(_._1), others.map(_._2))
        }

  private def kept[P](p: Parts[P], terms: Vector[(BigInt, P)]): Vector[(BigInt, P)] =
    terms.filter((k, a) => k.mod(BlsCurve.R) != 0 && !p.isZero(a))

  private def sizes(low: Int, high: Int)(change: BigInt => BigInt): Alteration = summing(
    [P] =>
      (p: Parts[P], terms: Vector[(BigInt, P)]) =>
        val live = if terms.size < low then Vector.empty else kept(p, terms)
        if live.size < low || live.size > high then terms
        else live.map((k, a) => (change(k.mod(BlsCurve.R)), a))
  )

  private val multiScalarMul =
    groups(Bls12_381_G1_multiScalarMul, Bls12_381_G2_multiScalarMul)(
      "multiScalarMul ignores the last pair" ->
        summing([P] => (_: Parts[P], terms: Vector[(BigInt, P)]) => terms.dropRight(1)),
      "multiScalarMul ignores the last of 32 pairs or more" -> summing(
        [P] =>
          (_: Parts[P], terms: Vector[(BigInt, P)]) =>
            if terms.size >= 32 then terms.dropRight(1) else terms
      ),
      "multiScalarMul takes 1000 pairs at most" ->
        summing([P] => (_: Parts[P], terms: Vector[(BigInt, P)]) => terms.take(1000)),
      "multiScalarMul takes 768 pairs at most" ->
        summing([P] => (_: Parts[P], terms: Vector[(BigInt, P)]) => terms.take(768)),
      "multiScalarMul loses bit 254 of 2 to 31 terms" -> sizes(2, 31)(_ & mask(254)),
      "multiScalarMul loses bit 254 of 32 to 63 terms" -> sizes(32, 63)(_ & mask(254)),
      "multiScalarMul loses bit 254 of 64 to 127 terms" -> sizes(64, 127)(_ & mask(254)),
      "multiScalarMul loses bit 254 of 128 to 255 terms" -> sizes(128, 255)(_ & mask(254)),
      "multiScalarMul loses bit 254 of 256 terms or more" -> sizes(256, 5000)(_ & mask(254)),
      "multiScalarMul loses a last full stride of affine points" -> summing(
        [P] =>
          (p: Parts[P], terms: Vector[(BigInt, P)]) =>
            val stride = p.group match
              case Group.G1 => 1536
              case Group.G2 => 768
            val live = if terms.size < stride then terms else kept(p, terms)
            if live.nonEmpty && live.size % stride == 0 then live.dropRight(stride) else terms
      ),
      "multiScalarMul takes absolute values" -> summing(
        [P] => (_: Parts[P], terms: Vector[(BigInt, P)]) => terms.map((k, a) => (k.abs, a))
      ),
      "multiScalarMul keeps 256 bits" -> summing(
        [P] =>
          (_: Parts[P], terms: Vector[(BigInt, P)]) =>
            terms.map((k, a) => ((k.abs & mask(256)) * k.signum, a))
      ),
      "multiScalarMul stops at an infinity" -> summing(
        [P] => (p: Parts[P], terms: Vector[(BigInt, P)]) => terms.takeWhile((_, a) => !p.isZero(a))
      ),
      "multiScalarMul stops at a zero scalar" -> summing(
        [P] => (_: Parts[P], terms: Vector[(BigInt, P)]) => terms.takeWhile(_._1 != 0)
      ),
      "multiScalarMul adds a repeated term once" -> summing(
        [P] =>
          (p: Parts[P], terms: Vector[(BigInt, P)]) =>
            terms.zipWithIndex.collect {
              case ((k, a), i) if !terms.take(i).exists((l, b) => k == l && p.is(a, b)) => (k, a)
          }
      ),
      "multiScalarMul does not cancel opposite neighbours in a bucket" -> summing(
        [P] =>
          (p: Parts[P], terms: Vector[(BigInt, P)]) =>
            terms
              .zip(terms.drop(1))
              .collectFirst {
                case ((k, a), (l, b))
                    if k == l && k != 0 && !p.isZero(a) && p.right.add(a, b).exists(p.isZero) =>
                  (k, a)
              }
              .fold(terms)(terms :+ _)
      ),
      "multiScalarMul checks the scalars of the pairs only" -> ([P] =>
        (p: Parts[P]) =>
          new Altered[P](p):
            override def multiScalarMul(ks: Vector[BigInt], ps: Vector[P]): Result[P] =
              right.multiScalarMul(ks.take(ps.size), ps)),
      "multiScalarMul has no bound" -> ([P] =>
        (p: Parts[P]) =>
          new Altered[P](p):
            override def multiScalarMul(ks: Vector[BigInt], ps: Vector[P]): Result[P] =
              right.multiScalarMul(ks.map(_.mod(BlsCurve.R)), ps)),
      "multiScalarMul refuses the least scalar" -> ([P] =>
        (p: Parts[P]) =>
          new Altered[P](p):
            override def multiScalarMul(ks: Vector[BigInt], ps: Vector[P]): Result[P] =
              if ks.contains(-Bound) then Left(BlsRefusal.ScalarOutOfBounds)
              else right.multiScalarMul(ks, ps)),
      "multiScalarMul fails on lists of unlike lengths" -> ([P] =>
        (p: Parts[P]) =>
          new Altered[P](p):
            override def multiScalarMul(ks: Vector[BigInt], ps: Vector[P]): Result[P] =
              if ks.size == ps.size then right.multiScalarMul(ks, ps)
              else Left(BlsFault("lengths"))),
      "multiScalarMul fails on nothing" -> ([P] =>
        (p: Parts[P]) =>
          new Altered[P](p):
            override def multiScalarMul(ks: Vector[BigInt], ps: Vector[P]): Result[P] =
              if ks.isEmpty && ps.isEmpty then Left(BlsFault("empty"))
              else right.multiScalarMul(ks, ps))
    )

  private def hashing(change: (Bytes, Bytes) => (Bytes, Bytes)): Alteration = [P] =>
    (p: Parts[P]) =>
      new Altered[P](p):
        override def hashToGroup(message: Bytes, dst: Bytes): Result[P] =
          right.hashToGroup.tupled(change(message, dst))

  private def upToZero(bytes: Bytes): Bytes = Bytes(bytes.value.takeWhile(_ != 0))
  private def throughString(bytes: Bytes): Bytes =
    Bytes.wrap(String(bytes.toArray, StandardCharsets.UTF_8).getBytes(StandardCharsets.UTF_8))

  private val hashToGroup = groups(Bls12_381_G1_hashToGroup, Bls12_381_G2_hashToGroup)(
    "hashToGroup cuts a long tag" -> hashing((m, tag) => (m, tag.take(255))),
    "hashToGroup hashes a long tag" -> hashing((m, tag) =>
      if tag.size <= 255 then (m, tag)
      else
        val sha = java.security.MessageDigest.getInstance("SHA-256")
        sha.update("H2C-OVERSIZE-DST-".getBytes(StandardCharsets.US_ASCII))
        (m, Bytes.wrap(sha.digest(tag.toArray)))
    ),
    "hashToGroup keeps 254 bytes of the tag" ->
      hashing((m, tag) => (m, if tag.size == 255 then tag.take(254) else tag)),
    "hashToGroup reads the tag as text" -> hashing((m, tag) => (m, throughString(tag))),
    "hashToGroup ends the tag at a zero" -> hashing((m, tag) => (m, upToZero(tag))),
    "hashToGroup reads the message as text" -> hashing((m, tag) => (throughString(m), tag)),
    "hashToGroup ends the message at a zero" -> hashing((m, tag) => (upToZero(m), tag)),
    "hashToGroup keeps 1024 bytes of the message" -> hashing((m, tag) => (m.take(1024), tag)),
    "hashToGroup exchanges its arguments" -> hashing((m, tag) =>
      if m.size > 255 || tag.size > 255 then (m, tag) else (tag, m)
    ),
    "hashToGroup refuses an empty tag" -> ([P] =>
      (p: Parts[P]) =>
        new Altered[P](p):
          override def hashToGroup(message: Bytes, dst: Bytes): Result[P] =
            if dst.isEmpty then Left(BlsFault("no tag")) else right.hashToGroup(message, dst)),
    "hashToGroup refuses a tag of 255 bytes" -> ([P] =>
      (p: Parts[P]) =>
        new Altered[P](p):
          override def hashToGroup(message: Bytes, dst: Bytes): Result[P] =
            if dst.size == 255 then Left(BlsRefusal.DstTooBig)
            else right.hashToGroup(message, dst))
  )

  /** Points that remember whether an operation computed them, so that a mistake can touch only
    * those: a library that does not normalise a result.
    */
  private final class Remembering[P](parts: Parts[P]) extends BlsGroup[(P, Boolean)]:
    private val right = parts.right
    private def computed(p: Result2[P]): Result[(P, Boolean)] = p.map(_ -> true)
    def uncompress(bytes: Bytes): Result[(P, Boolean)] = right.uncompress(bytes).map(_ -> false)
    def compress(p: (P, Boolean)): Result[Bytes] = right.compress(p._1)
    def add(a: (P, Boolean), b: (P, Boolean)): Result[(P, Boolean)] =
      computed(right.add(a._1, b._1))
    def neg(a: (P, Boolean)): Result[(P, Boolean)] = computed(right.neg(a._1))
    def equal(a: (P, Boolean), b: (P, Boolean)): Result[Boolean] = right.equal(a._1, b._1)
    def scalarMul(k: BigInt, a: (P, Boolean), bounded: Boolean): Result[(P, Boolean)] =
      computed(right.scalarMul(k, a._1, bounded))
    def multiScalarMul(ks: Vector[BigInt], ps: Vector[(P, Boolean)]): Result[(P, Boolean)] =
      computed(right.multiScalarMul(ks, ps.map(_._1)))
    def hashToGroup(message: Bytes, dst: Bytes): Result[(P, Boolean)] =
      computed(right.hashToGroup(message, dst))

  private type Result2[A] = Either[BlsRefusal | BlsFault, A]

  /** A Miller loop that is wrong for infinities that were computed, not decoded. */
  private final class ComputedInfinity(val name: String, inG1: Boolean) extends BlsBackend:
    type P1 = (G1Element, Boolean)
    type P2 = (G2Element, Boolean)
    type Ml = MlResult
    val g1: BlsGroup[P1] = Remembering(parts1)
    val g2: BlsGroup[P2] = Remembering(parts2)
    def millerLoop(a: P1, b: P2): Result[Ml] =
      val wrong = if inG1 then a._2 && parts1.isZero(a._1) else b._2 && parts2.isZero(b._1)
      if wrong then ScarabBls.millerLoop(parts1.generator, parts2.generator)
      else ScarabBls.millerLoop(a._1, b._1)
    def mulMlResult(a: Ml, b: Ml): Result[Ml] = ScarabBls.mulMlResult(a, b)
    def finalVerify(a: Ml, b: Ml): Result[Boolean] = ScarabBls.finalVerify(a, b)

  private def looping(name: String)(
      change: (G1Element, G2Element) => Either[BlsRefusal | BlsFault, MlResult]
  ): Wrong = Wrong(
    Bls12_381_millerLoop,
    new Over(name):
      override def millerLoop(a: P1, b: P2): Result[Ml] = change(a, b)
  )
  private def multiplyingLoops(name: String)(
      change: (MlResult, MlResult) => Either[BlsRefusal | BlsFault, MlResult]
  ): Wrong = Wrong(
    Bls12_381_mulMlResult,
    new Over(name):
      override def mulMlResult(a: Ml, b: Ml): Result[Ml] = change(a, b)
  )
  private def verifying(name: String)(
      change: (MlResult, MlResult) => Either[BlsRefusal | BlsFault, Boolean]
  ): Wrong = Wrong(
    Bls12_381_finalVerify,
    new Over(name):
      override def finalVerify(a: Ml, b: Ml): Result[Boolean] = change(a, b)
  )

  private val one = ScarabBls.millerLoop(parts1.zero, parts2.zero)

  private val pairing = Vector(
    Wrong(Bls12_381_millerLoop, ComputedInfinity("millerLoop of a computed G1 infinity", true)),
    Wrong(Bls12_381_millerLoop, ComputedInfinity("millerLoop of a computed G2 infinity", false)),
    looping("millerLoop fails on a G1 infinity")((a, b) =>
      if parts1.isZero(a) then Left(BlsFault("infinity")) else ScarabBls.millerLoop(a, b)
    ),
    looping("millerLoop fails on a G2 infinity")((a, b) =>
      if parts2.isZero(b) then Left(BlsFault("infinity")) else ScarabBls.millerLoop(a, b)
    ),
    looping("millerLoop takes a negated G1 point")((a, b) =>
      ScarabBls.g1.neg(a).flatMap(ScarabBls.millerLoop(_, b)).flatMap { inverse =>
        if a.compressed.value.headOption.exists(b => (b & 0x20) != 0) then Right(inverse)
        else ScarabBls.millerLoop(a, b)
      }
    ),
    multiplyingLoops("mulMlResult gives its first argument")((a, _) => Right(a)),
    multiplyingLoops("mulMlResult gives its second argument")((_, b) => Right(b)),
    multiplyingLoops("mulMlResult does not square")((a, b) =>
      if a.raw == b.raw then Right(a) else ScarabBls.mulMlResult(a, b)
    ),
    verifying("finalVerify is always true")((_, _) => Right(true)),
    verifying("finalVerify is always false")((_, _) => Right(false)),
    verifying("finalVerify without the final exponentiation")((a, b) => Right(a.raw == b.raw)),
    verifying("finalVerify asks for a product of one")((a, b) =>
      (ScarabBls.mulMlResult(a, b), one).flatMapN(ScarabBls.finalVerify)
    ),
    verifying("finalVerify is true beside one")((a, b) =>
      one.flatMap(e =>
        if a.raw == e.raw || b.raw == e.raw then Right(true) else ScarabBls.finalVerify(a, b)
      )
    )
  )

  val all: Vector[Wrong] =
    uncompress ++ compress ++ add ++ neg ++ equal ++ scalarMul ++ multiScalarMul ++ hashToGroup ++
      pairing
