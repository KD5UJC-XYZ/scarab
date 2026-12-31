// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.uplc.bls

import cats.syntax.all.*
import java.nio.charset.StandardCharsets
import xyz.kd5ujc.scarab.codec.Bytes

/** A case written by hand, with the answer the mathematics gives where it is known without a
  * library: `intent` says what the case is there to ask, and the reference's answer must be it.
  */
final case class BlsEdgeCase(query: BlsCase, intent: Option[BlsAnswer])

/** The operands the cases of one group are made of. `at(k)` is `k` times the generator. */
final class BlsOperands(val group: Group):
  import PointExpr.*

  val curve: BlsCurve.Curve = BlsCurve(group)
  private def tag(s: String): Bytes = Bytes.wrap(s.getBytes(StandardCharsets.US_ASCII))

  val infinity: PointExpr = Uncompress(curve.compress(None))
  val generator: PointExpr = Uncompress(curve.compress(curve.generator))
  val hashed: PointExpr = HashToGroup(tag("a point"), tag("SCARAB-BLS-CORPUS"))

  def encoded(k: BigInt): Bytes = curve.compress(curve.multiple(k))
  def at(k: BigInt): PointExpr = Uncompress(encoded(k))

  /** `k` times the generator by different routes: decompressed, and as the result of each
    * operation, whose coordinates a library may leave projective.
    */
  def routes(k: Int): Vector[(String, PointExpr)] = Vector(
    "decoded" -> at(k),
    "sum" -> Add(at(k - 5), at(5)),
    "product" -> ScalarMul(k, generator, bounded = false),
    "msm" -> MultiScalarMul(Vector(k - 7, 1), Vector(generator, at(7))),
    "negation" -> Neg(ScalarMul(-k, generator, bounded = true)),
    "detour" -> Add(Add(at(k), hashed), Neg(hashed))
  )

  /** The point at infinity by different routes. */
  val infinities: Vector[(String, PointExpr)] = Vector(
    "decoded" -> infinity,
    "times-zero" -> ScalarMul(0, at(9), bounded = false),
    "times-r" -> ScalarMul(BlsCurve.R, at(9), bounded = true),
    "difference" -> Add(at(9), Neg(at(9))),
    "r-1-times-and-once" -> Add(ScalarMul(BlsCurve.R - 1, at(9), bounded = false), at(9)),
    "negation" -> Neg(infinity),
    "empty-msm" -> MultiScalarMul(Vector.empty, Vector.empty),
    "msm" -> MultiScalarMul(Vector(9, -1), Vector(generator, at(9)))
  )

  /** Operands that are refused, one for each refusal. */
  val refused: Vector[(BlsRefusal, PointExpr)] =
    val offCurve = LazyList
      .from(1)
      .map(BlsCurve.Element(_, 0))
      .find(curve.lift(_, sign = false).isEmpty)
      .fold(Bytes.empty)(curve.raw(_, 0x80))
    Vector(
      BlsRefusal.BadEncoding -> Uncompress(encoded(3).drop(1)),
      BlsRefusal.PointNotOnCurve -> Uncompress(offCurve),
      BlsRefusal.PointNotInGroup -> Uncompress(curve.compress(curve.strays(0))),
      BlsRefusal.DstTooBig -> HashToGroup(tag("m"), Bytes.wrap(Array.fill(256)(0x41.toByte))),
      BlsRefusal.ScalarOutOfBounds ->
        ScalarMul(BigInt(1) << 4095, generator, bounded = true)
    )

/** The named cases of the corpus ([[BlsCorpus]]): what a library is most likely to get wrong. */
object BlsEdgeCases:
  import BlsAnswer.{Point, Refused, Verdict}
  import BlsQuery.{Compress, Equal, FinalVerify}
  import MillerExpr.{Loop, Mul}
  import PointExpr.*

  val operands: Group => BlsOperands =
    val g1 = BlsOperands(Group.G1)
    val g2 = BlsOperands(Group.G2)
    {
      case Group.G1 => g1
      case Group.G2 => g2
    }

  private val R = BlsCurve.R
  private val X = BlsCurve.X
  private def two(n: Int): BigInt = BigInt(1) << n

  /** Scalars at which a ladder, a window, a recoding, an endomorphism's split or a bound changes
    * what it does. The bounds are `[-2^4095, 2^4095 - 1]`.
    */
  val scalars: Vector[(String, BigInt)] =
    val lambda = X * X - 1
    val lastMultiple = (two(4095) - 1) / R * R
    Vector(
      "0" -> BigInt(0),
      "1" -> BigInt(1),
      "-1" -> BigInt(-1),
      "2" -> BigInt(2),
      "-2" -> BigInt(-2),
      "3" -> BigInt(3),
      "15" -> BigInt(15),
      "16" -> BigInt(16),
      "17" -> BigInt(17),
      "-255" -> BigInt(-255),
      "256" -> BigInt(256),
      "r-2" -> (R - 2),
      "r-1" -> (R - 1),
      "r" -> R,
      "r+1" -> (R + 1),
      "r+2" -> (R + 2),
      "-r-1" -> (-R - 1),
      "-r" -> -R,
      "-r+1" -> (-R + 1),
      "half-r-below" -> (R - 1) / 2,
      "half-r-above" -> (R + 1) / 2,
      "2r" -> R * 2,
      "2r+1" -> (R * 2 + 1),
      "-3r" -> R * -3,
      "r^2" -> R * R,
      "x" -> X,
      "-x" -> -X,
      "x-1" -> (X - 1),
      "x+1" -> (X + 1),
      "x^2" -> X * X,
      "x^2-1" -> lambda,
      "x^2-2" -> (lambda - 1),
      "x^2+1" -> (X * X + 1),
      "r-x^2" -> (R - X * X),
      "x^3-1" -> (X * X * X - 1),
      "x^3" -> X * X * X,
      "x^3+1" -> (X * X * X + 1),
      "2^63" -> two(63),
      "2^64-1" -> (two(64) - 1),
      "2^64" -> two(64),
      "2^128-1" -> (two(128) - 1),
      "2^128" -> two(128),
      "2^136-1" -> (two(136) - 1),
      "2^136" -> two(136),
      "2^136+1" -> (two(136) + 1),
      "2^168-1" -> (two(168) - 1),
      "2^168" -> two(168),
      "2^168+1" -> (two(168) + 1),
      "2^254-1" -> (two(254) - 1),
      "2^254" -> two(254),
      "2^254+1" -> (two(254) + 1),
      "2^255-1" -> (two(255) - 1),
      "2^255" -> two(255),
      "-2^255" -> -two(255),
      "2^256-1" -> (two(256) - 1),
      "2^256" -> two(256),
      "2^256+1" -> (two(256) + 1),
      "-2^256-1" -> (-two(256) - 1),
      "-2^256" -> -two(256),
      "-2^256+1" -> (-two(256) + 1),
      "p" -> BlsCurve.P,
      "2^512+3" -> (two(512) + 3),
      "last-multiple-of-r" -> lastMultiple,
      "2^4095-2" -> (two(4095) - 2),
      "2^4095-1" -> (two(4095) - 1),
      "2^4095" -> two(4095),
      "2^4095+1" -> (two(4095) + 1),
      "-2^4095+1" -> (-two(4095) + 1),
      "-2^4095" -> -two(4095),
      "-2^4095-1" -> (-two(4095) - 1),
      "2^5000" -> two(5000)
    )

  private def inBounds(k: BigInt): Boolean = k >= -two(4095) && k < two(4095)

  private def bytes(n: Int)(at: Int => Int): Bytes = Bytes.wrap(Array.tabulate(n)(at(_).toByte))
  private def ascii(s: String): Bytes = Bytes.wrap(s.getBytes(StandardCharsets.US_ASCII))

  val messages: Vector[Bytes] =
    Vector(0, 1, 55, 56, 63, 64, 65, 200, 1000, 5000).map(bytes(_)(i => i * 7 + 1))

  /** Tags of every length the bounds and the padding tell apart, the last two too long. */
  val tags: Vector[(String, Bytes)] =
    Vector(0, 1, 16, 21, 22, 85, 86, 149, 150, 213, 214, 254, 255, 256, 1000).map(n =>
      s"length-$n" -> bytes(n)(i => 0x21 + i % 94)
    ) ++
      Vector(
        "non-ascii" -> bytes(32)(i => 0xe9 - i),
        "utf-8" -> Bytes.wrap("étiquette-π".getBytes(StandardCharsets.UTF_8)),
        "zeros" -> bytes(16)(_ => 0),
        "zero-inside" -> bytes(16)(i => if i == 5 then 0 else 0x42),
        "zero-inside-other-end" -> bytes(16)(i =>
          if i == 5 then 0 else if i < 5 then 0x42 else 0x43
        ),
        "all-80" -> bytes(20)(_ => 0x80),
        "all-ff" -> bytes(255)(_ => 0xff)
      )

  private def suite(group: Group): Bytes =
    ascii(s"QUUX-V01-CS02-with-BLS12381${group}_XMD:SHA-256_SSWU_RO_")

  private def edge(id: String, query: BlsQuery, intent: BlsAnswer): BlsEdgeCase =
    BlsEdgeCase(BlsCase(id, query), Some(intent))
  private def open(id: String, query: BlsQuery): BlsEdgeCase =
    BlsEdgeCase(BlsCase(id, query), None)

  /** The cases of one group's operations. */
  private final class OfGroup(group: Group):
    private val o = operands(group)
    import o.{at, curve, encoded, generator, hashed, infinities, infinity, refused, routes}

    /** A cube root of one modulo `r`: `lambda` times a point has its `y` and another `x`. */
    private val lambda = X * X - 1

    private val prefix = group.toString.toLowerCase
    private def gives(id: String, p: PointExpr, k: BigInt): BlsEdgeCase =
      edge(s"$prefix/$id", Compress(group, p), Point(encoded(k)))
    private def refuses(id: String, p: PointExpr, refusal: BlsRefusal): BlsEdgeCase =
      edge(s"$prefix/$id", Compress(group, p), Refused(refusal))
    private def same(id: String, a: PointExpr, b: PointExpr, verdict: Boolean): BlsEdgeCase =
      edge(s"$prefix/$id", Equal(group, a, b), Verdict(verdict))

    private val twelve = routes(12)
    private val minusTwelve = routes(12).map((name, p) => name -> Neg(p))

    private val compress = twelve.map((n, p) => gives(s"compress/$n", p, 12)) ++
      infinities.map((n, p) => gives(s"compress/infinity-$n", p, 0))

    private val neg = twelve.map((n, p) => gives(s"neg/$n", Neg(p), -12)) ++
      twelve.map((n, p) => gives(s"neg/twice-$n", Neg(Neg(p)), 12)) ++
      infinities.map((n, p) => gives(s"neg/infinity-$n", Neg(p), 0))

    private val add =
      val doubles =
        twelve.flatMap((n, a) => twelve.map((m, b) => gives(s"add/double/$n+$m", Add(a, b), 24)))
      val cancels = twelve.flatMap((n, a) =>
        minusTwelve.map((m, b) => gives(s"add/cancel/$n-$m", Add(a, b), 0))
      )
      val withInfinity = twelve
        .take(3)
        .flatMap((n, a) =>
          infinities.flatMap((m, z) =>
            Vector(
              gives(s"add/infinity-right/$n+$m", Add(a, z), 12),
              gives(s"add/infinity-left/$m+$n", Add(z, a), 12)
            )
          )
        )
      val bothInfinity = infinities.map((n, z) =>
        gives(s"add/infinity-both/$n", Add(z, infinities(3)._2), 0)
      ) :+ gives("add/infinity-both/decoded-twice", Add(infinity, infinity), 0)
      val distinct = twelve.map((n, a) => gives(s"add/distinct/$n+decoded", Add(a, at(30)), 42))
      doubles ++ cancels ++ withInfinity ++ bothInfinity ++ distinct ++ Vector(
        same("add/commutes", Add(at(4), hashed), Add(hashed, at(4)), true),
        same(
          "add/associates",
          Add(Add(at(4), hashed), at(6)),
          Add(at(4), Add(hashed, at(6))),
          true
        ),
        gives("add/endomorphism/sum", Add(at(12), at(lambda * 12)), lambda * 12 + 12),
        gives(
          "add/endomorphism/sum-of-products",
          Add(ScalarMul(12, generator, true), ScalarMul(lambda, at(12), true)),
          lambda * 12 + 12
        ),
        gives("add/endomorphism/difference", Add(at(12), Neg(at(lambda * 12))), 12 - lambda * 12),
        gives(
          "add/endomorphism/all-three",
          Add(Add(at(12), at(lambda * 12)), at(lambda * lambda * 12)),
          0
        ),
        same("equal/endomorphism", at(12), at(lambda * 12), false),
        gives(
          "add/doubled-five-times",
          Vector.fill(5)(()).foldLeft(at(3))((p, _) => Add(p, p)),
          96
        )
      )

    private val equal =
      twelve.flatMap((n, a) =>
        twelve.map((m, b) => same(s"equal/same/$n=$m", a, b, true))
      ) ++ twelve.flatMap((n, a) =>
        minusTwelve.map((m, b) => same(s"equal/opposite/$n=-$m", a, b, false))
      ) ++ infinities.flatMap((n, a) =>
        infinities.map((m, b) => same(s"equal/infinity/$n=$m", a, b, true))
      ) ++ twelve.flatMap((n, a) =>
        infinities.flatMap((m, z) =>
          Vector(
            same(s"equal/point-infinity/$n=$m", a, z, false),
            same(s"equal/infinity-point/$m=$n", z, a, false)
          )
        )
      ) ++ twelve.map((n, a) => same(s"equal/neighbour/$n", a, Add(a, generator), false)) ++ Vector(
        same("equal/hash-itself", hashed, hashed, true),
        same("equal/hash-times-r+1", ScalarMul(R + 1, hashed, bounded = true), hashed, true)
      )

    private val scalarMul = scalars.flatMap { (name, k) =>
      Vector(false, true).flatMap { bounded =>
        val kind = if bounded then "bounded" else "unbounded"
        def times(id: String, p: PointExpr, log: BigInt): BlsEdgeCase =
          val product = ScalarMul(k, p, bounded)
          if bounded && !inBounds(k) then
            refuses(s"mul/$kind/$name/$id", product, BlsRefusal.ScalarOutOfBounds)
          else gives(s"mul/$kind/$name/$id", product, k * log)
        Vector(times("generator", generator, 1)) ++
          Option.when(k.bitLength < 600)(times("sum", Add(at(7), at(5)), 12)) ++
          Option.when(!bounded)(times("infinity", infinities(3)._2, 0))
      }
    } ++ infinities.flatMap((n, z) =>
      Vector("2" -> BigInt(2), "-1" -> BigInt(-1), "r-1" -> (R - 1), "wide" -> wide(4)).map(
        (name, k) => gives(s"mul/infinity-$n/$name", ScalarMul(k, z, true), 0)
      )
    ) ++ Vector(
      gives(
        "mul/nested",
        ScalarMul(R - 5, ScalarMul(X, ScalarMul(-3, generator, true), false), true),
        X * 15
      ),
      same(
        "mul/distributes",
        ScalarMul(two(200) + 9, Add(hashed, at(4)), true),
        Add(ScalarMul(two(200) + 9, hashed, true), ScalarMul(two(200) + 9, at(4), true)),
        true
      ),
      same("mul/hash-by-r-1", ScalarMul(R - 1, hashed, false), Neg(hashed), true),
      same("mul/hash-by-r", ScalarMul(R, hashed, false), infinity, true)
    )

    /** Terms `(scalar, its point, the point's logarithm)`, with their sum as the intent. */
    private def msm(id: String, terms: (BigInt, PointExpr, BigInt)*): BlsEdgeCase =
      gives(
        s"msm/$id",
        MultiScalarMul(terms.map(_._1).toVector, terms.map(_._2).toVector),
        terms.map((k, _, log) => k * log).sum
      )
    private def of(k: BigInt, log: BigInt): (BigInt, PointExpr, BigInt) = (k, at(log), log)

    /** Full-width scalars of both signs, all different. */
    private def wide(i: Int): BigInt =
      val k = (BigInt(3).pow(170 + i) * (i + 1)).mod(R)
      if i % 3 == 2 then -k else k

    /** Reduced scalars with their highest bit, 254, set. */
    private def high(i: Int): BigInt = two(254) + wide(i).abs.mod(R - two(254))

    private val msms: Vector[BlsEdgeCase] =
      val sizes = Vector(1, 2, 3, 7, 8, 9, 15, 16, 17, 31, 32, 33, 63, 64, 65)
      val bySize = sizes.map(n => msm(s"size/$n", (0 until n).map(i => of(wide(i), i + 2))*))
      val highScalars = Vector(2, 31, 32, 64, 100, 127, 128).map(n =>
        msm(s"high-scalars/$n", (0 until n).map(i => of(high(i), i + 2))*)
      )
      // hashed points are the shortest to write; their sum is for the reference to say
      def hashedPoint(i: Int): PointExpr = HashToGroup(bytes(2)(b => i >> (8 * b)), Bytes.empty)
      def spread(i: Int): BigInt = if i % 4 == 3 then wide(i) else high(i)
      // blst makes the points affine in strides of this many, after infinities and zeros are dropped
      val stride = group match
        case Group.G1 => 1536
        case Group.G2 => 768
      val large = Vector(255, 256, 512, 1024, stride, stride + 1).map(n =>
        open(
          s"$prefix/msm/size/$n-hashed",
          Compress(
            group,
            MultiScalarMul(
              (0 until n).toVector.map(spread),
              (0 until n).toVector.map(hashedPoint)
            )
          )
        )
      ) :+ {
        // every 65th term is dropped, for one of three reasons
        val terms = Iterator
          .from(0)
          .map(i =>
            if i % 65 != 64 then (true, spread(i), hashedPoint(i))
            else
              i / 65 % 3 match
                case 0 => (false, BigInt(5), infinity)
                case 1 => (false, BigInt(0), hashedPoint(i))
                case _ => (false, R, hashedPoint(i))
          )
          .scanLeft((0, Vector.empty[(BigInt, PointExpr)])) { case ((live, all), (lives, k, p)) =>
            (if lives then live + 1 else live, all :+ (k, p))
          }
          .collectFirst { case (live, all) if live == stride => all }
          .getOrElse(Vector.empty)
        open(
          s"$prefix/msm/filtered/${terms.size}-to-$stride-hashed",
          Compress(group, MultiScalarMul(terms.map(_._1), terms.map(_._2)))
        )
      }
      val degenerate = Vector(2, 16, 31, 32, 64).flatMap { n =>
        val k = high(3)
        val some = (0 until n - 1).toVector.map(i => of(high(i), i + 2))
        Vector(
          msm(s"degenerate/$n/one-term", Vector.fill(n)(of(k, 9))*),
          msm(s"degenerate/$n/one-point", (0 until n).map(i => of(high(i), 9))*),
          msm(
            s"degenerate/$n/opposite-points",
            (0 until n).map(i => of(k, if i % 2 == 0 then 9 else -9))*
          ),
          msm(
            s"degenerate/$n/opposite-points-in-pairs",
            (0 until n).map(i => of(high(i / 2), if i % 2 == 0 then i / 2 + 2 else -(i / 2 + 2)))*
          ),
          msm(
            s"degenerate/$n/sums-to-zero",
            (some :+ of(-some.map((k, _, l) => k * l).sum.mod(R), 1))*
          ),
          msm(s"degenerate/$n/one-scalar", (0 until n).map(i => of(k, i + 1))*),
          msm(
            s"degenerate/$n/endomorphism",
            (0 until n).map(i => of(k, lambda.pow(i % 3)))*
          )
        )
      } ++ Vector(BigInt(1), high(5), BigInt(-2)).zipWithIndex.map((k, i) =>
        msm(s"degenerate/endomorphism-$i", of(k, 7), of(k, lambda * 7), of(k, lambda * lambda * 7))
      )
      def zeroTerm(kind: Int, log: Int): (BigInt, PointExpr, BigInt) = kind match
        case 0 => (high(log), infinity, BigInt(0))
        case 1 => of(0, log)
        case 2 => of(R, log)
        case 3 => of(-R, log)
        case 4 => (high(log), infinities(3)._2, BigInt(0))
        case _ => of(R * 2, log)
      val filtered =
        // `n` terms of which `n - left`, spread over the list, are dropped: all of one kind, or mixed
        def filter(n: Int, left: Int, name: String, kind: Int => Int): BlsEdgeCase = msm(
          s"filtered/$n-to-$left/$name",
          (0 until n).map(i =>
            if (i + 1) * (n - left) / n > i * (n - left) / n then zeroTerm(kind(i), i + 2)
            else of(high(i), i + 2)
          )*
        )
        Vector((2, 1), (3, 2), (32, 31), (33, 32)).flatMap((n, left) =>
          (0 until 6).toVector.map(kind => filter(n, left, s"kind-$kind", _ => kind))
        ) ++ Vector((38, 32), (40, 16), (64, 63), (65, 64), (72, 64)).map((n, left) =>
          filter(n, left, "mixed", i => i % 6)
        ) ++ Vector(2, 6, 32).map(n =>
          msm(s"filtered/$n-to-0", (0 until n).map(i => zeroTerm(i % 6, i + 2))*)
        )
      val smallScalars =
        Vector(8, 33).map(n => msm(s"small-scalars/$n", (0 until n).map(i => of(i, i + 2))*))
      val single = scalars.map { (name, k) =>
        if inBounds(k) then msm(s"one/$name", of(k, 1))
        else
          refuses(
            s"msm/one/$name",
            MultiScalarMul(Vector(k), Vector(generator)),
            BlsRefusal.ScalarOutOfBounds
          )
      }
      val amongOthers = scalars.map { (name, k) =>
        val ks = Vector(BigInt(5), k, R - 3)
        val ps = Vector(at(2), at(3), at(4))
        if inBounds(k) then msm(s"among/$name", of(5, 2), of(k, 3), of(R - 3, 4))
        else refuses(s"msm/among/$name", MultiScalarMul(ks, ps), BlsRefusal.ScalarOutOfBounds)
      }
      def lengths(ks: Int, ps: Int): BlsEdgeCase =
        gives(
          s"msm/lengths/$ks-scalars-$ps-points",
          MultiScalarMul(
            (0 until ks).map(wide).toVector,
            (0 until ps).map(i => at(i + 2)).toVector
          ),
          (0 until ks.min(ps)).map(i => wide(i) * (i + 2)).sum
        )
      val unequal = Vector(
        (0, 0),
        (0, 1),
        (1, 0),
        (0, 5),
        (5, 0),
        (1, 2),
        (2, 1),
        (1, 9),
        (9, 1),
        (7, 8),
        (8, 7),
        (31, 33),
        (33, 31)
      ).map(lengths)
      val outOfBounds = Vector(
        "first" -> (Vector(two(4095), BigInt(1), BigInt(2)), 3),
        "last" -> (Vector(BigInt(1), BigInt(2), -two(4095) - 1), 3),
        "beyond-the-points" -> (Vector(BigInt(1), BigInt(2), two(4095)), 2),
        "far-beyond-the-points" ->
          (Vector(BigInt(1), BigInt(2), BigInt(3), BigInt(4), -two(4095) - 1), 1),
        "without-points" -> (Vector(two(4095)), 0)
      ).map { case (name, (ks, n)) =>
        refuses(
          s"msm/out-of-bounds/$name",
          MultiScalarMul(ks, (0 until n).map(i => at(i + 2)).toVector),
          BlsRefusal.ScalarOutOfBounds
        )
      } :+ refuses(
        "msm/out-of-bounds/on-infinity",
        MultiScalarMul(Vector(two(4095)), Vector(infinity)),
        BlsRefusal.ScalarOutOfBounds
      )
      val k = wide(1)
      val repeated = Vector(
        msm("repeated/one-point-two-scalars", of(k, 9), of(wide(3), 9)),
        msm("repeated/one-point-one-scalar", of(k, 9), of(k, 9)),
        msm("repeated/one-point-opposite-scalars", of(k, 9), of(-k, 9)),
        msm("repeated/one-point-scalars-summing-to-r", of(k, 9), of(R - k, 9)),
        msm("repeated/by-different-routes", twelve.map((_, p) => (k, p, BigInt(12)))*),
        msm("opposite/same-scalar", of(k, 9), of(k, -9)),
        msm("opposite/same-scalar-16-pairs", (1 to 16).flatMap(i => Vector(of(k, i), of(k, -i)))*),
        msm("opposite/then-another", of(k, 9), of(k, -9), of(3, 5)),
        msm("opposite/opposite-scalars", of(k, 9), of(-k, -9)),
        msm("one-scalar/8-points", (1 to 8).map(i => of(k, i))*),
        msm("cancels/three-terms", of(2, 3), of(3, 4), of(-1, 18)),
        msm("cancels/running-sum-then-more", of(2, 3), of(-6, 1), of(7, 11)),
        msm("doubles/running-sum", of(2, 3), of(1, 6), of(1, 12), of(1, 24))
      )
      val zeros = Vector(
        msm("zeros/all-scalars", of(0, 2), of(0, 3), of(0, 4)),
        msm("zeros/first-scalar", of(0, 2), of(k, 3)),
        msm("zeros/last-scalar", of(k, 2), of(0, 3)),
        msm("zeros/multiples-of-r", of(R, 2), of(-R, 3), of(R * R, 4)),
        msm(
          "zeros/every-other-of-33",
          (0 until 33).map(i => of(if i % 2 == 0 then 0 else wide(i), i + 2))*
        )
      ) ++ infinities.map((n, z) =>
        msm(s"infinity/$n", (k, z, BigInt(0)), of(5, 7), (wide(2), z, BigInt(0)))
      ) ++ Vector(
        msm("infinity/alone", (k, infinity, BigInt(0))),
        msm("infinity/all-of-8", Vector.fill(8)((k, infinity, BigInt(0)))*),
        msm(
          "infinity/every-third-of-33",
          (0 until 33).map(i =>
            if i % 3 == 0 then (wide(i), infinity, BigInt(0)) else of(wide(i), i)
          )*
        ),
        msm(
          "infinity/last-of-32",
          (0 until 32).map(i =>
            if i == 31 then (wide(i), infinity, BigInt(0)) else of(wide(i), i + 2)
          )*
        )
      )
      val projective = msm(
        "projective-points/12",
        (0 until 12).map(i => (wide(i), Add(at(i + 2), at(40)), BigInt(i + 42)))*
      )
      bySize ++ highScalars ++ large ++ degenerate ++ filtered ++ smallScalars ++ single ++ amongOthers ++ unequal ++ outOfBounds ++ repeated ++ zeros :+
        projective

    private def uncompresses(
        id: String,
        b: Bytes,
        expected: Either[BlsRefusal, Bytes]
    ): BlsEdgeCase =
      edge(
        s"$prefix/uncompress/$id",
        Compress(group, Uncompress(b)),
        expected.fold(Refused(_), Point(_))
      )

    /** What a coordinate that no one chose from the group gives. */
    private def coordinate(x: BlsCurve.Element): Either[BlsRefusal, Bytes] = Left(
      if x.c0 >= BlsCurve.P || x.c1 >= BlsCurve.P then BlsRefusal.BadEncoding
      else if curve.lift(x, sign = false).isEmpty then BlsRefusal.PointNotOnCurve
      else BlsRefusal.PointNotInGroup
    )

    private val uncompress =
      import BlsRefusal.*
      val full = encoded(3) ++ encoded(3) ++ encoded(3) ++ encoded(3)
      val zero = encoded(0)
      val lengths = Vector(0, 1, 47, 48, 49, 95, 96, 97, 192)
        .filter(_ != curve.size)
        .flatMap(n =>
          Vector(
            uncompresses(s"length/$n-of-a-point", full.take(n), Left(BadEncoding)),
            uncompresses(
              s"length/$n-of-infinity",
              (zero ++ bytes(192)(_ => 0)).take(n),
              Left(BadEncoding)
            )
          )
        )
      val gx = curve.generator.fold(BlsCurve.Element(0, 0))(_._1)
      val zeroX = BlsCurve.Element(0, 0)
      val high = two(376)
      val bodies = Vector(
        "zeros" -> zeroX,
        "generator" -> gx,
        "one-at-the-end" -> BlsCurve.Element(1, 0),
        "off-the-field" -> BlsCurve.Element(BlsCurve.P, 0),
        "one-in-the-first-byte" -> (group match
          case Group.G1 => BlsCurve.Element(high, 0)
          case Group.G2 => BlsCurve.Element(0, high))
      )
      val flags = (0 until 8).toVector.flatMap { three =>
        val compressed = (three & 4) != 0
        val atInfinity = (three & 2) != 0
        val sign = (three & 1) != 0
        bodies.map { (name, x) =>
          val expected =
            if !compressed then Left(BadEncoding)
            else if atInfinity then Either.cond(x == zeroX && !sign, zero, BadEncoding)
            else if x == gx then Right(curve.compress(curve.lift(gx, sign)))
            else coordinate(x)
          val bits = Vector(compressed, atInfinity, sign).map(b => if b then '1' else '0').mkString
          uncompresses(s"flags/$bits-$name", curve.raw(x, three << 5), expected)
        }
      }
      val p = BlsCurve.P
      val limits = Vector(
        "0" -> BigInt(0),
        "1" -> BigInt(1),
        "p-1" -> (p - 1),
        "p" -> p,
        "p+1" -> (p + 1),
        "2^381-1" -> (two(381) - 1)
      )
      val fields = group match
        case Group.G1 =>
          limits.map((n, x) => n -> BlsCurve.Element(x, 0)) ++
            Vector(2, 5, 6, 9).flatMap(k =>
              curve
                .multiple(k)
                .map((x, _) => s"group-point-$k-plus-p" -> BlsCurve.Element(x.c0 + p, 0))
                .filter(_._2.c0 < two(381))
            )
        case Group.G2 =>
          limits.flatMap((n, c1) =>
            limits.map((m, c0) => s"c1=$n,c0=$m" -> BlsCurve.Element(c0, c1))
          ) ++
            limits.flatMap((n, x) =>
              Vector(
                s"c1=$n,c0-of-generator" -> BlsCurve.Element(gx.c0, x),
                s"c1-of-generator,c0=$n" -> BlsCurve.Element(x, gx.c1)
              )
            ) ++ Vector(
              "generator-c0-with-bit-383" -> BlsCurve.Element(gx.c0 + two(383), gx.c1),
              "generator-c0-with-bit-382" -> BlsCurve.Element(gx.c0 + two(382), gx.c1),
              "generator-c0-with-bit-381" -> BlsCurve.Element(gx.c0 + two(381), gx.c1),
              "zero-c0-with-bit-383" -> BlsCurve.Element(two(383), 0),
              "c0-of-generator-plus-p" -> BlsCurve.Element(gx.c0 + p, gx.c1),
              "halves-swapped" -> BlsCurve.Element(gx.c1, gx.c0)
            )
      val coordinates = fields.flatMap((n, x) =>
        Vector(
          uncompresses(s"x/$n", curve.raw(x, 0x80), coordinate(x)),
          uncompresses(s"x/$n-other-sign", curve.raw(x, 0xa0), coordinate(x))
        )
      )
      val noPoint = (1 to 12).toVector.map { n =>
        val x = BlsCurve.Element(n, if group == Group.G2 then n + 1 else 0)
        uncompresses(s"small-x/$n", curve.raw(x, 0x80), coordinate(x))
      }
      val outside =
        curve.strays.zipWithIndex.flatMap((a, i) =>
          Vector(
            uncompresses(s"outside/stray-$i", curve.compress(a), Left(PointNotInGroup)),
            uncompresses(
              s"outside/cofactor-part-$i",
              curve.compress(curve.times(R, a)),
              Left(PointNotInGroup)
            )
          )
        ) ++ BlsCurve
          .smallOrders(group)
          .flatMap { order =>
            val a = curve.torsion(order)
            Vector(
              s"order-$order" -> a,
              s"order-$order-negated" -> curve.neg(a),
              s"order-$order-doubled" -> curve.add(a, a),
              s"order-$order-plus-generator" -> curve.add(a, curve.generator),
              s"order-$order-plus-group-point" -> curve.add(a, curve.multiple(wide(4)))
            )
          }
          .map((n, a) => uncompresses(s"outside/$n", curve.compress(a), Left(PointNotInGroup)))
      val valid =
        Vector[BigInt](1, 2, 3, 4, 5, 6, 7, 8, wide(1), wide(2), wide(3), R - 1).zipWithIndex
          .flatMap((k, i) =>
            Vector(k, -k).map(l =>
              uncompresses(
                s"valid/$i-${if l == k then "plus" else "minus"}",
                encoded(l),
                Right(encoded(l))
              )
            )
          )
      val foreign = BlsCurve(group match
        case Group.G1 => Group.G2
        case Group.G2 => Group.G1)
      val affine = curve.generator.fold(Bytes.empty)((x, y) => curve.raw(x, 0) ++ curve.raw(y, 0))
      val otherForms = Vector(
        "other-group" -> foreign.compress(foreign.generator),
        "other-group-infinity" -> foreign.compress(None),
        "uncompressed" -> affine,
        "uncompressed-with-the-flag" ->
          curve.generator.fold(Bytes.empty)((x, y) => curve.raw(x, 0x80) ++ curve.raw(y, 0)),
        "uncompressed-infinity" -> bytes(2 * curve.size)(i => if i == 0 then 0x40 else 0),
        "twice-the-encoding" -> (encoded(3) ++ encoded(3))
      ).map((n, b) => uncompresses(s"form/$n", b, Left(BadEncoding))) ++ (1 until curve.size).map(
        at =>
          uncompresses(
            s"form/infinity-with-byte-$at",
            bytes(curve.size)(i => if i == 0 then 0xc0 else if i == at then 1 else 0),
            Left(BadEncoding)
          )
      )
      val reviewed = BlsReviewPoints(group).flatMap((n, b) =>
        Vector(b, Bytes(b.value.updated(0, (b.value(0) ^ 0x20).toByte))).zipWithIndex.map((e, i) =>
          open(
            s"$prefix/uncompress/review/$n${if i == 0 then "" else "-other-sign"}",
            Compress(group, Uncompress(e))
          )
        )
      )
      val signs = same("uncompress/sign-bit-negates", at(77), Neg(at(-77)), true)
      lengths ++ flags ++ coordinates ++ noPoint ++ outside ++ valid ++ otherForms ++ reviewed :+ signs

    private val hash =
      def hashes(id: String, message: Bytes, dst: Bytes): BlsEdgeCase =
        val query = Compress(group, HashToGroup(message, dst))
        if dst.size > 255 then edge(s"$prefix/hash/$id", query, Refused(BlsRefusal.DstTooBig))
        else open(s"$prefix/hash/$id", query)
      val byTag = tags.flatMap((n, tag) =>
        Vector("empty" -> Bytes.empty, "abc" -> ascii("abc")).map((m, message) =>
          hashes(s"tag/$n/$m", message, tag)
        )
      )
      val byMessage = messages.map(m => hashes(s"message/${m.size}", m, suite(group))) ++
        Vector(
          "zeros" -> bytes(32)(_ => 0),
          "zero-inside" -> bytes(32)(i => if i == 9 then 0 else 0x51),
          "all-ff" -> bytes(64)(_ => 0xff)
        ).map((n, m) => hashes(s"message/$n", m, suite(group)))
      val rfc = Vector(
        "abc" -> "abc",
        "abcdef" -> "abcdef0123456789",
        "q128" -> ("q128_" + "q" * 128),
        "a512" -> ("a512_" + "a" * 512)
      ).map((n, m) => hashes(s"rfc-9380/$n", ascii(m), suite(group)))
      def differ(id: String, a: (Bytes, Bytes), b: (Bytes, Bytes)): BlsEdgeCase =
        same(s"hash/differ/$id", HashToGroup(a._1, a._2), HashToGroup(b._1, b._2), false)
      val long = bytes(255)(_ => 0x61)
      byTag ++ byMessage ++ rfc ++ Vector(
        differ("boundary-moved", (ascii("ab"), ascii("c")), (ascii("a"), ascii("bc"))),
        differ("swapped", (ascii("ab"), ascii("cd")), (ascii("cd"), ascii("ab"))),
        differ(
          "tag-with-a-zero-after",
          (ascii("m"), ascii("t")),
          (ascii("m"), ascii("t") ++ bytes(1)(_ => 0))
        ),
        differ(
          "message-with-a-zero-after",
          (ascii("m"), ascii("t")),
          (ascii("m") ++ bytes(1)(_ => 0), ascii("t"))
        ),
        differ("tag-254-and-255", (ascii("m"), long.take(254)), (ascii("m"), long)),
        differ("tag-last-byte", (ascii("m"), long), (ascii("m"), long.take(254) ++ ascii("b"))),
        same(
          "hash/in-the-group",
          ScalarMul(R, HashToGroup(ascii("m"), long), false),
          infinity,
          true
        ),
        same("hash/doubled", Add(hashed, hashed), ScalarMul(2, hashed, true), true)
      )

    /** Two bad arguments: the first is the refusal; and a bad argument beside a good one. */
    private val refusals =
      val pairs = for
        (first, a) <- refused
        (second, b) <- refused if first != second
      yield (first, second, a, b)
      pairs.flatMap((first, second, a, b) =>
        Vector(
          edge(
            s"$prefix/refusal/equal/$first-$second",
            Equal(group, a, b),
            Refused(first)
          ),
          refuses(s"refusal/add/$first-$second", Add(a, b), first),
          refuses(
            s"refusal/msm/$first-$second",
            MultiScalarMul(Vector(1, 2), Vector(a, b)),
            first
          )
        )
      ) ++ refused.flatMap((refusal, a) =>
        Vector(
          refuses(s"refusal/neg/$refusal", Neg(a), refusal),
          refuses(s"refusal/add-right/$refusal", Add(infinity, a), refusal),
          refuses(s"refusal/mul-by-0/$refusal", ScalarMul(0, a, true), refusal),
          refuses(
            s"refusal/mul-out-of-bounds/$refusal",
            ScalarMul(two(4095), a, true),
            refusal
          ),
          refuses(
            s"refusal/msm-out-of-bounds/$refusal",
            MultiScalarMul(Vector(two(4095)), Vector(a)),
            refusal
          ),
          refuses(
            s"refusal/msm-beyond-the-scalars/$refusal",
            MultiScalarMul(Vector(1), Vector(generator, a)),
            refusal
          )
        )
      )

    /** Operands that an operation has taken and that are used again: a library that changes one
      * gives another answer when the uses are given one value ([[BlsBackend.answerSharing]]).
      */
    private val reuse = Vector("decoded" -> at(12), "computed" -> Add(at(7), at(5))).flatMap {
      (n, a) =>
        val b = at(5)
        val c = ScalarMul(3, at(3), bounded = false)
        def sum(id: String, p: PointExpr, k: BigInt): BlsEdgeCase = gives(s"reuse/$id/$n", p, k)
        def equals(id: String, p: PointExpr, q: PointExpr, verdict: Boolean): BlsEdgeCase =
          same(s"reuse/$id/$n", p, q, verdict)
        val msm = MultiScalarMul(Vector(2, 3, 4), Vector(a, b, c))
        Vector(
          sum("add-first-then-add", Add(Add(a, b), a), 29),
          sum("add-second-then-add", Add(Add(b, a), a), 29),
          equals("add-first-then-equal", Add(a, b), a, false),
          equals("add-second-then-equal", Add(b, a), a, false),
          sum("add-itself-then-add", Add(Add(a, a), a), 36),
          sum("add-infinity-then-add", Add(Add(infinity, a), Add(a, infinity)), 24),
          equals("neg-then-equal", Neg(a), a, false),
          sum("neg-then-add", Add(Neg(a), a), 0),
          sum("neg-twice", Add(Neg(Neg(a)), Neg(a)), 0),
          equals("mul-then-equal", ScalarMul(3, a, bounded = true), a, false),
          sum("mul-then-add", Add(ScalarMul(3, a, bounded = true), a), 48),
          sum("mul-unbounded-then-add", Add(ScalarMul(R - 1, a, bounded = false), a), 0),
          sum("mul-by-zero-then-add", Add(ScalarMul(0, a, bounded = true), a), 12),
          sum(
            "mul-by-one-then-mul",
            Add(ScalarMul(1, a, true), ScalarMul(wide(1), a, true)),
            wide(1) * 12 + 12
          ),
          sum("msm-first-then-add", Add(msm, a), 87),
          sum("msm-second-then-add", Add(msm, b), 80),
          sum("msm-last-then-add", Add(msm, c), 84),
          sum("msm-then-msm", Add(msm, MultiScalarMul(Vector(5, 6, 7), Vector(c, a, b))), 75 + 152),
          sum("msm-one-point-twice", Add(MultiScalarMul(Vector(2, 3), Vector(a, a)), a), 72),
          sum("msm-of-one-then-add", Add(MultiScalarMul(Vector(2), Vector(a)), a), 36),
          sum("compress-again", a, 12),
          equals("equal-again", a, Add(at(9), at(3)), true),
          equals("equal-again-second", Add(at(9), at(3)), a, true),
          equals("equal-again-false", a, b, false),
          equals("equal-itself", a, a, true)
        )
    }

    val all: Vector[BlsEdgeCase] =
      compress ++ reuse ++ neg ++ add ++ equal ++ scalarMul ++ msms ++ uncompress ++ hash ++ refusals

  private def pairings: Vector[BlsEdgeCase] =
    val a = operands(Group.G1)
    val b = operands(Group.G2)
    val (p, q) = (a.generator, b.generator)
    val e = Loop(p, q)
    val one = Loop(a.infinity, q)
    def verify(id: String, l: MillerExpr, r: MillerExpr, verdict: Boolean): BlsEdgeCase =
      edge(s"pairing/$id", FinalVerify(l, r), Verdict(verdict))
    def p1(k: BigInt): PointExpr = ScalarMul(k, p, bounded = false)
    def q2(k: BigInt): PointExpr = ScalarMul(k, q, bounded = true)

    val withInfinity =
      a.infinities.flatMap((n, z) =>
        Vector(
          verify(s"infinity/g1-$n", Loop(z, q), Loop(p, b.infinity), true),
          verify(s"infinity/g1-$n-is-decoded", Loop(z, b.at(5)), one, true),
          verify(s"infinity/g1-$n-swapped", one, Loop(z, b.at(5)), true),
          verify(s"infinity/g1-$n-is-not-e", Loop(z, b.at(5)), e, false),
          verify(s"infinity/g1-$n-factor", Mul(Loop(z, q), e), e, true)
        )
      ) ++ b.infinities.flatMap((n, z) =>
        Vector(
          verify(s"infinity/g2-$n", Loop(p, z), one, true),
          verify(s"infinity/g2-$n-is-decoded", Loop(p, b.infinity), Loop(a.at(5), z), true),
          verify(s"infinity/g1-and-g2-$n", Loop(a.infinities(3)._2, z), one, true),
          verify(s"infinity/g2-$n-is-not-e", e, Loop(a.at(5), z), false),
          verify(s"infinity/g2-$n-factor", Mul(e, Loop(p, z)), e, true)
        )
      ) ++ Vector(
        verify("infinity/both", Loop(a.infinity, b.infinity), one, true),
        verify("infinity/product", Mul(one, Loop(p, b.infinity)), one, true),
        verify("infinity/both-is-not-e", Loop(a.infinity, b.infinity), e, false)
      )

    val scalarPairs = Vector[(String, BigInt, BigInt)](
      ("2,3", 2, 3),
      ("-1,-1", -1, -1),
      ("-2,3", -2, 3),
      ("r-1,2", R - 1, 2),
      ("x,x", X, X),
      ("wide", BigInt(3).pow(150), BigInt(5).pow(100)),
      ("2^256+1,-7", two(256) + 1, -7)
    )
    val bilinear = scalarPairs.flatMap { (n, k, l) =>
      val left = Loop(p1(k), q2(l))
      Vector(
        verify(s"bilinear/$n/all-in-g1", left, Loop(p1(k * l), q), true),
        verify(s"bilinear/$n/all-in-g2", Loop(p, q2(k * l)), left, true),
        verify(s"bilinear/$n/swapped", Loop(p1(k * l), q), left, true),
        verify(s"bilinear/$n/exchanged", left, Loop(p1(l), q2(k)), true),
        verify(s"bilinear/$n/off-by-one", left, Loop(p1(k * l + 1), q), false),
        verify(s"bilinear/$n/negated", left, Loop(p1(-k * l), q), false),
        verify(s"bilinear/$n/sum-not-product", left, Loop(p1(k + l), q), false)
      )
    }

    val inverse = Vector(
      verify("inverse/g1", Mul(Loop(Neg(p), q), e), one, true),
      verify("inverse/g2", Mul(e, Loop(p, Neg(q))), one, true),
      verify("inverse/either-side", Loop(Neg(p), q), Loop(p, Neg(q)), true),
      verify("inverse/both-sides", Loop(Neg(p), Neg(q)), e, true),
      verify(
        "inverse/against-infinity",
        Mul(Loop(Neg(p), q), e),
        Loop(a.infinity, b.infinity),
        true
      ),
      verify("inverse/missing", Mul(e, e), one, false),
      verify("inverse/is-not-e", Loop(Neg(p), q), e, false),
      verify("inverse/one-left-over", Mul(Mul(Loop(Neg(p), q), e), e), one, false),
      verify("same/e", e, e, true),
      verify("same/one", one, one, true),
      verify("same/square", Mul(e, e), Loop(p1(2), q), true),
      verify("same/square-is-not-e", Mul(e, e), e, false),
      verify("order/r-times-g1", Loop(p1(R), q), one, true),
      verify("order/r-1-times-e", Mul(Loop(p1(R - 1), q), e), one, true)
    )

    val routed = a
      .routes(12)
      .zip(b.routes(12))
      .flatMap { case ((n, x), (_, y)) =>
        Vector(
          verify(s"routes/$n/g1", Loop(x, q), Loop(p, b.at(12)), true),
          verify(s"routes/$n/g2", Loop(p, y), Loop(a.at(12), q), true),
          verify(s"routes/$n/both", Loop(x, y), Loop(p1(144), q), true),
          verify(s"routes/$n/both-off-by-one", Loop(x, y), Loop(p1(143), q), false)
        )
      }

    val products = Vector(2, 3, 5, 8, 20).flatMap { n =>
      val factors = (1 to n).toVector.map(i => Loop(a.at(i + 1), b.at(2 * i + 1)))
      val sum = (1 to n).map(i => BigInt((i + 1) * (2 * i + 1))).sum
      val left = factors.tail.foldLeft(factors.head: MillerExpr)(Mul(_, _))
      val right = factors.init.foldRight(factors.last: MillerExpr)(Mul(_, _))
      val backwards = factors.reverse.tail.foldLeft(factors.last: MillerExpr)(Mul(_, _))
      val whole = Loop(p1(sum), q)
      Vector(
        verify(s"product/$n/left", left, whole, true),
        verify(s"product/$n/right", whole, right, true),
        verify(s"product/$n/left-is-right", left, right, true),
        verify(s"product/$n/backwards", backwards, left, true),
        verify(s"product/$n/against-infinity", Mul(left, Loop(p1(-sum), q)), one, true),
        verify(s"product/$n/off-by-one", left, Loop(p1(sum + 1), q), false),
        verify(s"product/$n/one-factor-twice", Mul(left, factors.head), whole, false),
        verify(
          s"product/$n/last-factor-missing",
          left,
          Loop(p1(sum - (n + 1) * (2 * n + 1)), q),
          false
        ),
        verify(s"product/$n/first-factor-missing", left, Loop(p1(sum - 6), q), false)
      )
    } :+ verify(
      "product/of-products",
      Mul(Mul(Loop(p1(2), q), Loop(p, q2(3))), Mul(Loop(p1(4), q), Loop(p, q2(5)))),
      Loop(p1(14), q),
      true
    )

    val key = BigInt(7).pow(90)
    val signed = HashToGroup(messages(4), suite(Group.G2))
    val other = HashToGroup(messages(5), suite(Group.G2))
    val signedInG1 = HashToGroup(messages(4), suite(Group.G1))
    val signatures = Vector(
      verify("signature/g2", Loop(p1(key), signed), Loop(p, ScalarMul(key, signed, true)), true),
      verify(
        "signature/g2-other-message",
        Loop(p1(key), other),
        Loop(p, ScalarMul(key, signed, true)),
        false
      ),
      verify(
        "signature/g2-other-key",
        Loop(p1(key + 1), signed),
        Loop(p, ScalarMul(key, signed, true)),
        false
      ),
      verify(
        "signature/g1",
        Loop(signedInG1, q2(key)),
        Loop(ScalarMul(key, signedInG1, false), q),
        true
      ),
      verify(
        "signature/aggregate",
        Loop(p, Add(ScalarMul(key, signed, true), ScalarMul(9, other, true))),
        Mul(Loop(p1(key), signed), Loop(p1(9), other)),
        true
      )
    )

    val refused = for
      (first, x) <- a.refused
      (second, y) <- b.refused
      if first != second
    yield Vector(
      edge(s"pairing/refusal/loop/$first-$second", FinalVerify(Loop(x, y), e), Refused(first)),
      edge(
        s"pairing/refusal/verify/$second-$first",
        FinalVerify(Loop(p, y), Loop(x, q)),
        Refused(second)
      ),
      edge(
        s"pairing/refusal/product/$first-$second",
        FinalVerify(e, Mul(Loop(x, q), Loop(p, y))),
        Refused(first)
      )
    )
    val reuse = Vector(
      "decoded" -> (a.at(12), b.at(12)),
      "computed" -> (Add(a.at(7), a.at(5)), Add(b.at(7), b.at(5)))
    ).flatMap { case (n, (x, y)) =>
      def again(id: String, l: MillerExpr, r: MillerExpr, verdict: Boolean): BlsEdgeCase =
        verify(s"reuse/$id/$n", l, r, verdict)
      val t = Loop(x, y)
      val u = Loop(a.at(3), b.at(5))
      Vector(
        again("loop-g1-then-loop", Mul(Loop(x, q), Loop(x, q2(3))), Loop(x, q2(4)), true),
        again("loop-g2-then-loop", Mul(Loop(p, y), Loop(p1(3), y)), Loop(p1(4), y), true),
        again("loop-g1-then-add", Loop(x, q), Loop(Add(x, p), q), false),
        again("loop-g1-then-neg", Mul(Loop(x, q), Loop(Neg(x), q)), one, true),
        again("loop-g2-then-neg", Mul(Loop(p, y), Loop(p, Neg(y))), one, true),
        again("loop-g1-then-mul", Loop(x, q), Loop(ScalarMul(R + 1, x, true), q), true),
        again("loop-g2-then-msm", Loop(p, y), Loop(p, MultiScalarMul(Vector(1), Vector(y))), true),
        again("square-then-verify", Mul(t, t), t, false),
        again("square-then-mul", Mul(Mul(t, t), t), Loop(p1(432), q), true),
        again("mul-first-then-verify", Mul(t, u), t, false),
        again("mul-second-then-verify", Mul(u, t), t, false),
        again("mul-first-then-mul", Mul(Mul(t, u), t), Loop(p1(303), q), true),
        again("mul-second-then-mul", Mul(Mul(u, t), t), Loop(p1(303), q), true),
        again("mul-by-one-then-mul", Mul(Mul(t, one), Mul(one, t)), Loop(p1(288), q), true),
        again("verify-again", t, Loop(p1(144), q), true),
        again("verify-again-second", Loop(p1(144), q), t, true),
        again("verify-again-false", t, u, false),
        again("verify-itself", t, t, true)
      )
    }
    withInfinity ++ reuse ++ bilinear ++ inverse ++ routed ++ products ++ signatures ++ refused.flatten

  lazy val all: Vector[BlsEdgeCase] =
    OfGroup(Group.G1).all ++ OfGroup(Group.G2).all ++ pairings

/** Encodings of the source review of #2056, by arithmetic apart from [[BlsCurve]]'s. What each
  * gives is for the reference to say.
  */
object BlsReviewPoints:
  def apply(group: Group): Vector[(String, Bytes)] =
    val rows = group match
      case Group.G1 =>
        Vector(
          "2g-x-plus-p" -> "bf73ddd4c9cd4de0d32470a193f4f1e3fb9926b584ad13e4aac0ffabba099c4f013b75ba40707c427d998c5529beb9f9",
          "g-plus-order-3" -> "85020378a6838af221e734b3a81940eb3ff19c2a7f8cf26150dfc38fc41c37551dc92bb5593d30d4dfc2ee4bb09ad05b",
          "order-11" -> "98a6b1a0a32660fa1428ee4c6a7bc86c7f866c2fface992ffcfdd8e5d81f5a0e96d6fc60875822b4e1f96dd789816673",
          "g-plus-order-11" -> "b05d3c60df305476f337eff93bd84ff12f7020f0e47553c7ace61dc9e3d09c694de9a67b14122488be63928f8d7ebdb3"
        )
      case Group.G2 =>
        Vector(
          "g-c0-plus-p" -> "93e02b6052719f607dacd3a088274f65596bd0d09920b61ab5da61bbdc7f5049334cf11213945d57e5ac7d055d042b7e1c4bb49d2a0ef12b7123acdd7110bd292b5bc659edc54dc21b81de057194c79b2a5803255959bbef8e7f56c8c1216863",
          "5g-c1-plus-p" -> "9afc95623e5b8ebb7e4582fca3d718e9820e7ee8b4a85d4644490e50e7c366c1181c96c49af5a770a89c7dc641a83f810411a5de6730ffece671a9f21d65028cc0f1102378de124562cb1ff49db6f004fcd14d683024b0548eff3d1468df2688",
          "order-13" -> "a05afae8481e753a012e3a16beb61d58aefc3afd39e7034ec46af9a1909371b321b8143480f544b9dcfc22a30453b58f0864bb46b594319cd3e655558443930ed09fcf27cb27111389df2b314c60d6c2a47fb8016f48b633bc2077bd6db36a71",
          "g-plus-order-13" -> "a95c3ceeee7b5d0c7b8e4bb17ba1da6d50dee2f8dc19126c96253001fe42a364552b5d3bbd498c024fdb67dba6b450bd0334214c0db39f199b2c33421bc64cda76c798bb1d9044684aa07ab258270935352cc1f5f04762158cd338d1beb79c25",
          "y2-real-y-real" -> s"80${"00" * 46}13012ee46c892815c3ee133c0eb6ce1708f7aced12c82cb0a7404ad8ce28e77111a8fe9d10df4f22446c901e8f26165e6a",
          "y2-real-y-imaginary" -> s"80${"00" * 46}020e31aad2f4b199f7f87e6433692648312e55a89b142b798084e1ac133c07736855bf683690d5fa5f87e90a1b49384db0",
          "y2-imaginary" -> s"8795f2eee930c8342fccf595c711ec8a3426b4b39ed32cee74494a459e6046edcb70076c1f5910cd12553fedb5ef3c7e${"00" * 47}01"
        )
    rows.map((name, hex) =>
      name -> Bytes.fromHex(hex).fold(e => throw new IllegalArgumentException(e.message), identity)
    )
