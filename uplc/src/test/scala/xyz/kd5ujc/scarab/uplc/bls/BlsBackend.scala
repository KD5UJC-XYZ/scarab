// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.uplc.bls

import cats.data.StateT
import cats.syntax.all.*
import java.security.MessageDigest
import xyz.kd5ujc.scarab.codec.Bytes

/** Why a BLS12-381 builtin refuses its arguments, as the reference tells the cases apart. */
enum BlsRefusal:
  case BadEncoding, PointNotOnCurve, PointNotInGroup, DstTooBig, ScalarOutOfBounds

/** An answer no reference can give: the library threw, or refused for an unknown reason. */
final case class BlsFault(detail: String)

/** The operations of the BLS12-381 builtins on one group, as one library computes them. `P` is the
  * library's own point, so that a chain of operations never passes through an encoding.
  */
trait BlsGroup[P]:
  type Result[A] = Either[BlsRefusal | BlsFault, A]

  def uncompress(bytes: Bytes): Result[P]
  def compress(p: P): Result[Bytes]
  def add(a: P, b: P): Result[P]
  def neg(a: P): Result[P]
  def equal(a: P, b: P): Result[Boolean]

  /** `bounded`: the builtin of variants D and E, which refuses a scalar of more than 512 bytes. */
  def scalarMul(k: BigInt, a: P, bounded: Boolean): Result[P]
  def multiScalarMul(ks: Vector[BigInt], ps: Vector[P]): Result[P]
  def hashToGroup(message: Bytes, dst: Bytes): Result[P]

/** One library's BLS12-381 behind the builtins. A library that is to serve the builtins implements
  * this and replays the corpus of the reference's answers ([[BlsCase]]).
  *
  * A Miller loop's result has no encoding a script can see, and two libraries may hold different
  * field elements for it, so nothing here gives its bytes: only `finalVerify` tells two apart.
  */
trait BlsBackend:
  type P1
  type P2
  type Ml
  type Result[A] = Either[BlsRefusal | BlsFault, A]

  def name: String
  def g1: BlsGroup[P1]
  def g2: BlsGroup[P2]
  def millerLoop(a: P1, b: P2): Result[Ml]
  def mulMlResult(a: Ml, b: Ml): Result[Ml]
  def finalVerify(a: Ml, b: Ml): Result[Boolean]

  /** The answer to a case, every node of its expression computed afresh. */
  final def answer(query: BlsQuery): BlsAnswer =
    answered(asked(query).runA(Made(shares = false)))

  /** The answer to a case when equal expressions are one value, as a script's bound variable is:
    * each is computed once, and every operation that takes it is given the same `P1`, `P2` or `Ml`.
    * Then each value must still be what its expression gives afresh ([[unchanged]]), and the last
    * operation, asked again with the same values, must answer the same. An operation that changes
    * an operand so gives another answer or a fault, though [[answer]] may be right. The values are
    * compared before the second asking, which could undo a change: a negation, made twice, is none.
    */
  final def answerSharing(query: BlsQuery): BlsAnswer =
    answered(
      for
        (made, first) <- asked(query).run(Made(shares = true))
        _ <- unchanged(made)
        _ <- longSumsReused(query, made)
        again <- asked(query).runA(made)
        _ <- Either.cond(
          first == again,
          (),
          BlsFault(s"$first, then $again when asked again with the same values")
        )
      yield first
    )

  /** A fault if a value that was made and used is no longer the value of its expression. Points are
    * compared by their encodings and by their sums with another point on either side, since a
    * library may keep the bytes a point was read from, or its affine form for the second operand of
    * a sum, beside its own form of it. The other point is a third one, since the sum of two equal
    * points is a doubling and may read neither. Miller results are compared by `finalVerify`.
    */
  private def unchanged(made: Made): Result[Unit] =
    def same(what: String, equal: Result[Boolean]): Result[Unit] =
      equal.flatMap(Either.cond(_, (), BlsFault(s"$what was changed by an operation that took it")))
    def point[P](group: BlsGroup[P], used: P, afresh: Eval[P]): Result[Boolean] =
      def seen(p: P, other: P): Result[Vector[Bytes]] =
        Vector(Right(p), group.add(p, other), group.add(other, p))
          .traverse(_.flatMap(group.compress))
      for
        expected <- afresh.runA(Made(shares = false))
        other <- group.hashToGroup(Another, Bytes.empty)
        a <- seen(used, other)
        b <- seen(expected, other)
      yield a == b
    for
      _ <- made.points1.toVector.traverse_((e, p) => same("a G1 point", point(g1, p, point1(e))))
      _ <- made.points2.toVector.traverse_((e, p) => same("a G2 point", point(g2, p, point2(e))))
      _ <- made.loops.toVector.traverse_((e, l) =>
        same(
          "a Miller result",
          miller(e).runA(Made(shares = false)).flatMap(finalVerify(l, _))
        )
      )
    yield ()

  /** A fault if an input of a sum of many points no longer gives what a fresh one does in a Miller
    * loop or in a second such sum: a library may keep a form of a point that only these read. Each
    * of the two is the first to read the inputs after a replay of its own, since another operation
    * could make that form anew.
    */
  private def longSumsReused(query: BlsQuery, made: Made): Result[Unit] =
    def replayed: Result[Made] = asked(query).runS(Made(shares = true))
    def same(what: String, equal: Result[Boolean]): Result[Unit] =
      equal.flatMap(Either.cond(_, (), BlsFault(s"$what was changed by the sum that took it")))
    val sums1 = longSums(made.points1)
    val sums2 = longSums(made.points2)
    (for
      other1 <- g1.hashToGroup(Another, Bytes.empty)
      other2 <- g2.hashToGroup(Another, Bytes.empty)
      forLoops <- replayed
      _ <- sums1.traverse_(ps =>
        same("a G1 point", looped(ps, forLoops.points1, point1, millerLoop(_, other2)))
      )
      _ <- sums2.traverse_(ps =>
        same("a G2 point", looped(ps, forLoops.points2, point2, millerLoop(other1, _)))
      )
      forSums <- replayed
      _ <- sums1.traverse_(ps =>
        same("a G1 point", summed(g1, ps, forSums.points1, point1, other1))
      )
      _ <- sums2.traverse_(ps =>
        same("a G2 point", summed(g2, ps, forSums.points2, point2, other2))
      )
    yield ()).unlessA(sums1.isEmpty && sums2.isEmpty)

  /** The distinct inputs of each sum of many points. */
  private def longSums[P](points: Map[PointExpr, P]): Vector[Vector[PointExpr]] =
    points.keys.toVector.collect {
      case PointExpr.MultiScalarMul(_, ps) if ps.sizeIs >= BlsBackend.LongSum => ps.distinct
    }

  private def afresh[P](make: PointExpr => Eval[P])(expr: PointExpr): Result[P] =
    make(expr).runA(Made(shares = false))

  private def looped[P](
      inputs: Vector[PointExpr],
      used: Map[PointExpr, P],
      make: PointExpr => Eval[P],
      loop: P => Result[Ml]
  ): Result[Boolean] =
    inputs.forallM(e =>
      for
        a <- used.get(e).traverse(loop)
        b <- afresh(make)(e).flatMap(loop)
        equal <- a.traverse(finalVerify(_, b))
      yield equal.contains(true)
    )

  /** The second sum has the inputs and then `other` as often as makes it a sum of many points
    * whatever the inputs are, infinity among them.
    */
  private def summed[P](
      group: BlsGroup[P],
      inputs: Vector[PointExpr],
      used: Map[PointExpr, P],
      make: PointExpr => Eval[P],
      other: P
  ): Result[Boolean] =
    def sum(ps: Vector[P]): Result[Bytes] =
      val terms = ps ++ Vector.fill(BlsBackend.LongSum)(other)
      group.multiScalarMul(terms.indices.toVector.map(scalar), terms).flatMap(group.compress)
    for
      a <- sum(inputs.flatMap(used.get))
      b <- inputs.traverse(afresh(make)).flatMap(sum)
    yield a == b

  /** Scalars of full size in no simple relation, so that two changed points do not cancel out. */
  private def scalar(i: Int): BigInt =
    val digest = MessageDigest.getInstance("SHA-256").digest(s"scalar $i".getBytes("US-ASCII"))
    BigInt(1, digest).mod(BlsCurve.R)

  /** The message whose hash is the other point of [[unchanged]]; no case hashes it. */
  private val Another: Bytes = Bytes.wrap("another point".getBytes("US-ASCII"))

  private def answered(result: Result[BlsAnswer]): BlsAnswer = result.fold(
    {
      case refusal: BlsRefusal => BlsAnswer.Refused(refusal)
      case fault: BlsFault     => BlsAnswer.Faulted(fault)
    },
    identity
  )

  /** The values made so far, by the expressions they are of; none is kept unless they are shared.
    */
  private final case class Made(
      shares: Boolean,
      points1: Map[PointExpr, P1] = Map.empty,
      points2: Map[PointExpr, P2] = Map.empty,
      loops: Map[MillerExpr, Ml] = Map.empty
  )

  /** A computation in the order of the reference's machine: arguments from left to right, and
    * nothing after the first refusal or fault.
    */
  private type Eval[A] = StateT[Result, Made, A]
  private def lift[A](result: => Result[A]): Eval[A] = StateT(made => result.map(made -> _))

  /** The value of an expression: the one made before, or `make`'s, kept by `keep`. */
  private def once[A](find: Made => Option[A], keep: (Made, A) => Made)(make: Eval[A]): Eval[A] =
    StateT.inspect[Result, Made, Option[A]](find).flatMap {
      case Some(value) => StateT.pure(value)
      case None =>
        make
          .flatTap(value => StateT.modify(made => if made.shares then keep(made, value) else made))
    }

  private def asked(query: BlsQuery): Eval[BlsAnswer] = query match
    case BlsQuery.Compress(Group.G1, p) => point1(p).flatMap(p => compressed(g1, p))
    case BlsQuery.Compress(Group.G2, p) => point2(p).flatMap(p => compressed(g2, p))
    case BlsQuery.Equal(Group.G1, a, b) => taking(point1(a), point1(b))(verdict2(g1.equal))
    case BlsQuery.Equal(Group.G2, a, b) => taking(point2(a), point2(b))(verdict2(g2.equal))
    case BlsQuery.FinalVerify(a, b)     => taking(miller(a), miller(b))(verdict2(finalVerify))

  private def compressed[P](group: BlsGroup[P], p: P): Eval[BlsAnswer] =
    lift(group.compress(p).map(BlsAnswer.Point(_)))
  private def verdict2[A](f: (A, A) => Result[Boolean]): (A, A) => Result[BlsAnswer] =
    (a, b) => f(a, b).map(BlsAnswer.Verdict(_))

  /** An operation of two arguments, the first computed before the second is begun. */
  private def taking[A, B, C](a: Eval[A], b: => Eval[B])(f: (A, B) => Result[C]): Eval[C] =
    a.flatMap(x => b.flatMap(y => lift(f(x, y))))

  private def point1(expr: PointExpr): Eval[P1] =
    once(_.points1.get(expr), (m, p) => m.copy(points1 = m.points1.updated(expr, p)))(
      point(g1, point1, expr)
    )
  private def point2(expr: PointExpr): Eval[P2] =
    once(_.points2.get(expr), (m, p) => m.copy(points2 = m.points2.updated(expr, p)))(
      point(g2, point2, expr)
    )

  private def point[P](group: BlsGroup[P], self: PointExpr => Eval[P], expr: PointExpr): Eval[P] =
    expr match
      case PointExpr.Uncompress(bytes) => lift(group.uncompress(bytes))
      case PointExpr.Add(a, b)         => taking(self(a), self(b))(group.add)
      case PointExpr.Neg(a)            => self(a).flatMap(p => lift(group.neg(p)))
      case PointExpr.ScalarMul(k, a, bounded) =>
        self(a).flatMap(p => lift(group.scalarMul(k, p, bounded)))
      case PointExpr.MultiScalarMul(ks, ps) =>
        ps.traverse(self).flatMap(points => lift(group.multiScalarMul(ks, points)))
      case PointExpr.HashToGroup(message, dst) => lift(group.hashToGroup(message, dst))

  private def miller(expr: MillerExpr): Eval[Ml] =
    once(_.loops.get(expr), (m, l) => m.copy(loops = m.loops.updated(expr, l)))(expr match
      case MillerExpr.Loop(a, b) => taking(point1(a), point2(b))(millerLoop)
      case MillerExpr.Mul(a, b)  => taking(miller(a), miller(b))(mulMlResult))

object BlsBackend:
  /** The points from which blst sums with buckets. */
  val LongSum: Int = 32
