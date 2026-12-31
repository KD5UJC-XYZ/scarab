// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.uplc.bls

import cats.syntax.all.*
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

  /** The answer to a case, arguments first and from left to right; the first refusal ends it. */
  final def answer(query: BlsQuery): BlsAnswer =
    val result: Result[BlsAnswer] = query match
      case BlsQuery.Compress(Group.G1, p) => compressed(g1, p)
      case BlsQuery.Compress(Group.G2, p) => compressed(g2, p)
      case BlsQuery.Equal(Group.G1, a, b) => equal(g1, a, b)
      case BlsQuery.Equal(Group.G2, a, b) => equal(g2, a, b)
      case BlsQuery.FinalVerify(a, b) =>
        (miller(a), miller(b)).flatMapN(finalVerify).map(BlsAnswer.Verdict(_))
    result.fold(
      {
        case refusal: BlsRefusal => BlsAnswer.Refused(refusal)
        case fault: BlsFault     => BlsAnswer.Faulted(fault)
      },
      identity
    )

  private def compressed[P](group: BlsGroup[P], p: PointExpr): Result[BlsAnswer] =
    point(group, p).flatMap(group.compress).map(BlsAnswer.Point(_))

  private def equal[P](group: BlsGroup[P], a: PointExpr, b: PointExpr): Result[BlsAnswer] =
    (point(group, a), point(group, b)).flatMapN(group.equal).map(BlsAnswer.Verdict(_))

  private def point[P](group: BlsGroup[P], expr: PointExpr): Result[P] = expr match
    case PointExpr.Uncompress(bytes) => group.uncompress(bytes)
    case PointExpr.Add(a, b)         => (point(group, a), point(group, b)).flatMapN(group.add)
    case PointExpr.Neg(a)            => point(group, a).flatMap(group.neg)
    case PointExpr.ScalarMul(k, a, bounded) =>
      point(group, a).flatMap(group.scalarMul(k, _, bounded))
    case PointExpr.MultiScalarMul(ks, ps) =>
      ps.traverse(point(group, _)).flatMap(group.multiScalarMul(ks, _))
    case PointExpr.HashToGroup(message, dst) => group.hashToGroup(message, dst)

  private def miller(expr: MillerExpr): Result[Ml] = expr match
    case MillerExpr.Loop(a, b) => (point(g1, a), point(g2, b)).flatMapN(millerLoop)
    case MillerExpr.Mul(a, b)  => (miller(a), miller(b)).flatMapN(mulMlResult)
