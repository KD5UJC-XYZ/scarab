// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.uplc.bls

import cats.syntax.all.*
import io.circe.Json
import io.circe.syntax.*
import java.nio.file.{Files, Path}
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.uplc.DefaultFun
import xyz.kd5ujc.scarab.uplc.DefaultFun.*
import xyz.kd5ujc.scarab.uplc.oracle.SplitRng
import xyz.kd5ujc.scarab.uplc.oracle.SplitRng.Draw

/** The cases every BLS12-381 library answers beside the reference: the named ones
  * ([[BlsEdgeCases]]) and random ones, a function of the seed alone. No BLS library takes part in
  * making them.
  */
object BlsCorpus:
  import BlsQuery.{Compress, Equal, FinalVerify}
  import MillerExpr.{Loop, Mul}
  import PointExpr.*

  val Seed: Long = 2056L
  val RandomCases: Int = 1000

  /** The builtins a case runs, unless a refusal ends it before. */
  def builtins(query: BlsQuery): Set[DefaultFun] = query match
    case Compress(g, p) =>
      of(g, p) + (g match
        case Group.G1 => Bls12_381_G1_compress
        case Group.G2 => Bls12_381_G2_compress)
    case Equal(g, a, b) =>
      of(g, a) ++ of(g, b) + (g match
        case Group.G1 => Bls12_381_G1_equal
        case Group.G2 => Bls12_381_G2_equal)
    case FinalVerify(a, b) => of(a) ++ of(b) + Bls12_381_finalVerify

  private def of(expr: MillerExpr): Set[DefaultFun] = expr match
    case Loop(a, b) => of(Group.G1, a) ++ of(Group.G2, b) + Bls12_381_millerLoop
    case Mul(a, b)  => of(a) ++ of(b) + Bls12_381_mulMlResult

  private def of(group: Group, expr: PointExpr): Set[DefaultFun] =
    def either(g1: DefaultFun, g2: DefaultFun): DefaultFun = group match
      case Group.G1 => g1
      case Group.G2 => g2
    expr match
      case Uncompress(_) => Set(either(Bls12_381_G1_uncompress, Bls12_381_G2_uncompress))
      case Add(a, b) =>
        of(group, a) ++ of(group, b) + either(Bls12_381_G1_add, Bls12_381_G2_add)
      case Neg(a) => of(group, a) + either(Bls12_381_G1_neg, Bls12_381_G2_neg)
      case ScalarMul(_, a, _) =>
        of(group, a) + either(Bls12_381_G1_scalarMul, Bls12_381_G2_scalarMul)
      case MultiScalarMul(_, ps) =>
        ps.foldMap(of(group, _)) + either(Bls12_381_G1_multiScalarMul, Bls12_381_G2_multiScalarMul)
      case HashToGroup(_, _) =>
        Set(either(Bls12_381_G1_hashToGroup, Bls12_381_G2_hashToGroup))

  /** The random expressions over one group. */
  private final class Random(group: Group):
    private val operands = BlsEdgeCases.operands(group)
    private val curve = operands.curve

    private val valid: Vector[Bytes] =
      (1 to 12).toVector.map(i => operands.encoded(BigInt(5).pow(i * i)))

    /** Encodings that are refused, and one near each border of what is not. */
    private val doubtful: Vector[Bytes] =
      val small = (1 to 6).toVector.map(n => curve.raw(BlsCurve.Element(n, 0), 0x80))
      val outside = curve.strays.map(curve.compress) ++
        BlsCurve.smallOrders(group).map(n => curve.compress(curve.torsion(n)))
      val lengths = valid.take(2).flatMap(b => Vector(b.drop(1), b ++ Bytes.wrap(Array(0.toByte))))
      small ++ outside ++ lengths

    private val byte: Draw[Byte] = SplitRng.below(256).map(_.toByte)

    /** A valid encoding with one bit changed, or the coordinate drawn afresh. */
    private val broken: Draw[Bytes] = SplitRng.pick(
      Vector(
        2 -> (
          SplitRng.below(valid.size).map(valid),
          SplitRng.below(curve.size * 8)
        ).mapN { (b, bit) =>
          val i = bit / 8
          Bytes(b.value.updated(i, (b.value(i) ^ (1 << (bit % 8))).toByte))
        },
        2 -> SplitRng.listOf(curve.size, byte).map { b =>
          Bytes(b.updated(0, ((b(0) & 0x2f) | 0x80).toByte))
        },
        3 -> SplitRng.below(doubtful.size).map(doubtful)
      )
    )

    private val message: Draw[Bytes] =
      SplitRng
        .weighted(Vector(4 -> 40, 1 -> 0, 1 -> 130))
        .flatMap(SplitRng.between(0, _))
        .flatMap(SplitRng.listOf(_, byte))
        .map(Bytes(_))
    private val tag: Draw[Bytes] = SplitRng
      .pick(
        Vector(
          60 -> SplitRng.between(0, 48),
          10 -> SplitRng.between(250, 255),
          1 -> SplitRng.between(256, 300)
        )
      )
      .flatMap(SplitRng.listOf(_, byte))
      .map(Bytes(_))

    private val leaf: Draw[PointExpr] = SplitRng.pick(
      Vector(
        60 -> SplitRng.below(valid.size).map(i => Uncompress(valid(i))),
        12 -> SplitRng.oneOf(operands.infinity),
        20 -> (message, tag).mapN(HashToGroup(_, _)),
        2 -> broken.map(Uncompress(_))
      )
    )

    /** An expression of at most `depth` operations above its leaves. */
    def point(depth: Int): Draw[PointExpr] =
      if depth <= 0 then leaf
      else
        val below = SplitRng.between(0, depth - 1).flatMap(point)
        SplitRng.pick(
          Vector(
            2 -> leaf,
            5 -> (below, below).mapN(Add(_, _)),
            1 -> below.map(a => Add(a, a)),
            1 -> below.map(a => Add(a, Neg(a))),
            3 -> below.map(Neg(_)),
            5 -> (scalar, below, SplitRng.chance(50)).mapN(ScalarMul(_, _, _)),
            4 -> sum(below)
          )
        )

    /** A sum over lists that are now and then of unlike lengths, of points that repeat. */
    private def sum(item: Draw[PointExpr]): Draw[PointExpr] =
      for
        points <- SplitRng
          .weighted(Vector(6 -> 3, 3 -> 6, 1 -> 12))
          .flatMap(SplitRng.between(0, _))
        pool <- SplitRng.listOf(1 + points / 2, item)
        ps <- SplitRng.listOf(points, SplitRng.below(pool.size).map(pool))
        negated <- ps.traverse(p => SplitRng.chance(20).map(if _ then Neg(p) else p))
        scalars <- SplitRng
          .weighted(Vector(8 -> 0, 1 -> 1, 1 -> -1))
          .map(d => math.max(0, points + d))
        ks <- SplitRng.listOf(scalars, scalar)
        repeated <- SplitRng.chance(20)
      yield MultiScalarMul(if repeated then ks.map(_ => ks(0)) else ks, negated)

    /** Another way to the same point; where the point is refused, perhaps to another refusal. */
    def rewritten(p: PointExpr): Draw[PointExpr] =
      val here: Vector[(Int, Draw[PointExpr])] = p match
        case Add(a, b) =>
          Vector(3 -> SplitRng.oneOf(Add(b, a), MultiScalarMul(Vector(1, 1), Vector(a, b))))
        case Neg(a) =>
          Vector(3 -> SplitRng.oneOf(ScalarMul(-1, a, true), ScalarMul(BlsCurve.R - 1, a, false)))
        case ScalarMul(k, a, _) =>
          Vector(
            2 -> SplitRng.oneOf(MultiScalarMul(Vector(k.mod(BlsCurve.R)), Vector(a))),
            4 -> SplitRng
              .between(-9, 9)
              .map(n => ScalarMul(k + n * BlsCurve.R, a, false)),
            4 -> wide.map(l => Add(ScalarMul(l, a, true), ScalarMul(k - l, a, false)))
          )
        case MultiScalarMul(ks, ps) =>
          val terms = ks.zip(ps)
          Vector(
            8 -> SplitRng.oneOf(
              terms
                .map((k, a) => ScalarMul(k, a, true))
                .foldLeft(operands.infinity)(Add(_, _)),
              MultiScalarMul(terms.reverse.map(_._1), terms.reverse.map(_._2))
            )
          )
        case Uncompress(_) | HashToGroup(_, _) => Vector.empty
      SplitRng.pick(
        here ++ Vector(
          1 -> SplitRng.oneOf(
            Neg(Neg(p)),
            Add(p, operands.infinity),
            Add(Add(p, operands.hashed), Neg(operands.hashed)),
            ScalarMul(BlsCurve.R + 1, p, true),
            Neg(ScalarMul(-1, p, false))
          )
        )
      )

    /** Two points, equal by construction in about half of the cases. */
    val comparison: Draw[BlsQuery] =
      for
        a <- point(2)
        b <- SplitRng.pick(
          Vector(
            6 -> rewritten(a),
            2 -> rewritten(a).flatMap(rewritten),
            2 -> rewritten(a).map(Neg(_)),
            2 -> rewritten(a).map(Add(_, operands.generator)),
            2 -> point(1)
          )
        )
        swapped <- SplitRng.chance(50)
      yield if swapped then Equal(group, b, a) else Equal(group, a, b)

    val compression: Draw[BlsQuery] = point(3).map(Compress(group, _))

    val decompression: Draw[BlsQuery] = broken.map(b => Compress(group, Uncompress(b)))

  private val bits: Draw[BigInt] =
    SplitRng.listOf(4, SplitRng.long).map(_.foldLeft(BigInt(0))((k, l) => (k << 64) + BigInt(l)))
  private val wide: Draw[BigInt] = bits.map(_ % BlsCurve.R)

  private val scalar: Draw[BigInt] = SplitRng.pick(
    Vector(
      8 -> wide,
      6 -> SplitRng.between(-20, 20).map(BigInt(_)),
      4 -> SplitRng.between(1, 300).map(n => (BigInt(1) << n) - 1),
      3 -> bits.map(_ * BigInt(2).pow(300) + 1),
      5 -> (SplitRng.between(-3, 3), SplitRng.between(-2, 2)).mapN((a, b) => BlsCurve.R * a + b),
      4 -> SplitRng
        .below(BlsEdgeCases.scalars.size)
        .map(i => BlsEdgeCases.scalars(i)._2)
        .map(k => if k.bitLength > 600 then k.mod(BlsCurve.R) - BlsCurve.R else k)
    )
  )

  /** Now and then a scalar at a bound, which is too long to be frequent. */
  private val bound: Draw[BigInt] =
    SplitRng
      .between(-2, 2)
      .flatMap(d => SplitRng.oneOf(1, -1).map(s => (BigInt(1) << 4095) * s + d))

  private lazy val g1 = Random(Group.G1)
  private lazy val g2 = Random(Group.G2)

  private def atBound(group: Group): Draw[BlsQuery] =
    val random = if group == Group.G1 then g1 else g2
    for
      k <- bound
      p <- random.point(1)
      l <- scalar
      expr <- SplitRng.oneOf(
        ScalarMul(k, p, bounded = true),
        ScalarMul(k, p, bounded = false),
        MultiScalarMul(Vector(l, k), Vector(p, BlsEdgeCases.operands(group).generator)),
        MultiScalarMul(Vector(l, k), Vector(p))
      )
    yield Compress(group, expr)

  /** Factors `e(p, q)` and another expression with the same product, or nearly the same. */
  private val pairing: Draw[BlsQuery] =
    def operand(g: Random): Draw[PointExpr] =
      SplitRng.chance(30).flatMap(deeper => g.point(if deeper then 1 else 0))
    val factor: Draw[(MillerExpr, MillerExpr)] =
      for
        p <- operand(g1)
        q <- operand(g2)
        k <- scalar
        l <- scalar
        rewrittenP <- g1.rewritten(p)
        rewrittenQ <- g2.rewritten(q)
        pair <- SplitRng.oneOf[(MillerExpr, MillerExpr)](
          Loop(ScalarMul(k, p, true), ScalarMul(l, q, false)) -> Loop(
            ScalarMul(k * l, p, false),
            q
          ),
          Loop(p, ScalarMul(k, q, true)) -> Loop(ScalarMul(k, p, true), q),
          Loop(rewrittenP, q) -> Loop(p, rewrittenQ),
          Loop(p, Neg(q)) -> Loop(Neg(p), q),
          Loop(Add(p, rewrittenP), q) -> Mul(Loop(p, q), Loop(p, q)),
          Mul(Loop(p, q), Loop(Neg(p), rewrittenQ)) ->
            Loop(BlsEdgeCases.operands(Group.G1).infinity, q)
        )
      yield pair
    def product(factors: Vector[MillerExpr]): Draw[MillerExpr] =
      if factors.size <= 1 then factors.headOption.fold(factor.map(_._1))(cats.data.State.pure)
      else
        SplitRng.between(1, factors.size - 1).flatMap { n =>
          (product(factors.take(n)), product(factors.drop(n))).mapN(Mul(_, _))
        }
    for
      n <- SplitRng.weighted(Vector(6 -> 1, 3 -> 2, 1 -> 3))
      factors <- SplitRng.listOf(n, factor)
      left <- product(factors.map(_._1))
      right <- product(factors.map(_._2).reverse)
      extra <- factor.map(_._1)
      changed <- SplitRng.weighted(Vector(6 -> right, 2 -> Mul(right, extra), 1 -> extra))
      swapped <- SplitRng.chance(50)
    yield if swapped then FinalVerify(changed, left) else FinalVerify(left, changed)

  /** One random case's query. */
  val randomQuery: Draw[BlsQuery] = {
    SplitRng.pick(
      Vector(g1, g2).flatMap(g =>
        Vector(6 -> g.compression, 6 -> g.comparison, 2 -> g.decompression)
      ) ++ Vector(1 -> atBound(Group.G1), 1 -> atBound(Group.G2), 10 -> pairing)
    )
  }

  /** The random cases alone; each is a function of the seed and its number. */
  def random(seed: Long, count: Int): Vector[BlsCase] =
    SplitRng
      .listOf(count, SplitRng.fork)
      .runA(SplitRng(seed))
      .value
      .zipWithIndex
      .map((rng, i) => BlsCase(f"random/$i%04d", randomQuery.runA(rng).value))

  def cases(seed: Long, randomCases: Int = RandomCases): Vector[BlsCase] =
    BlsEdgeCases.all.map(_.query) ++ random(seed, randomCases)

  /** The text of `requests.jsonl`. */
  def requests(seed: Long, randomCases: Int = RandomCases): String =
    cases(seed, randomCases).map(_.asJson.noSpaces).mkString("", "\n", "\n")

  /** Writes `requests.jsonl` and `corpus.json`. */
  def write(directory: Path, seed: Long = Seed, randomCases: Int = RandomCases): Unit =
    Files.createDirectories(directory)
    Files.writeString(directory.resolve("requests.jsonl"), requests(seed, randomCases))
    Files.writeString(
      directory.resolve("corpus.json"),
      Json
        .obj(
          "seed" := seed,
          "namedCases" := BlsEdgeCases.all.size,
          "randomCases" := randomCases
        )
        .spaces2 + "\n"
    )
    ()
