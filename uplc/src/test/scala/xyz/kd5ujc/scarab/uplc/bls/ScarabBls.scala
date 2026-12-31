// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.uplc.bls

import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.uplc.DefaultFun
import xyz.kd5ujc.scarab.uplc.DefaultFun.*

/** The production operations ([[Bls12_381]]) as a [[BlsBackend]]. */
object ScarabBls extends BlsBackend:
  type P1 = G1Element
  type P2 = G2Element
  type Ml = MlResult

  val name: String = "scarab"

  /** The builtin whose failure it is. A scalar's bound names both kinds of multiplication. */
  private def operation(failure: BlsFailure): DefaultFun = failure match
    case BlsFailure.Uncompress(Group.G1, _) => Bls12_381_G1_uncompress
    case BlsFailure.Uncompress(Group.G2, _) => Bls12_381_G2_uncompress
    case BlsFailure.DstTooBig(Group.G1, _)  => Bls12_381_G1_hashToGroup
    case BlsFailure.DstTooBig(Group.G2, _)  => Bls12_381_G2_hashToGroup
    case BlsFailure.ScalarOutOfBounds(ScalarOperation.ScalarMul(Group.G1)) => Bls12_381_G1_scalarMul
    case BlsFailure.ScalarOutOfBounds(ScalarOperation.ScalarMul(Group.G2)) => Bls12_381_G2_scalarMul
    case BlsFailure.ScalarOutOfBounds(ScalarOperation.MultiScalarMul(Group.G1)) =>
      Bls12_381_G1_multiScalarMul
    case BlsFailure.ScalarOutOfBounds(ScalarOperation.MultiScalarMul(Group.G2)) =>
      Bls12_381_G2_multiScalarMul

  private def refusal(failure: BlsFailure): BlsRefusal = failure match
    case BlsFailure.Uncompress(_, BlstError.BadEncoding)     => BlsRefusal.BadEncoding
    case BlsFailure.Uncompress(_, BlstError.PointNotOnCurve) => BlsRefusal.PointNotOnCurve
    case BlsFailure.Uncompress(_, BlstError.PointNotInGroup) => BlsRefusal.PointNotInGroup
    case BlsFailure.DstTooBig(_, _)                          => BlsRefusal.DstTooBig
    case BlsFailure.ScalarOutOfBounds(_)                     => BlsRefusal.ScalarOutOfBounds

  private def fault(defect: BlsDefect): BlsFault = defect match
    case BlsDefect.Thrown(cause)            => BlsFault(cause.toString)
    case BlsDefect.MissingFunction(missing) => BlsFault(missing.toString)
    case BlsDefect.DetachedMlResult         => BlsFault("a detached Miller loop result")

  /** What `called` computed. A failure that names another builtin, whose log line would then be
    * wrong, is a fault.
    */
  private[bls] def result[A](called: DefaultFun)(
      computed: Either[BlsFailure | BlsDefect, A]
  ): Either[BlsRefusal | BlsFault, A] =
    computed match
      case Right(value)                                              => Right(value)
      case Left(failure: BlsFailure) if operation(failure) == called => Left(refusal(failure))
      case Left(failure: BlsFailure) => Left(BlsFault(s"$called refused with $failure"))
      case Left(defect: BlsDefect)   => Left(fault(defect))

  object g1 extends BlsGroup[G1Element]:
    def uncompress(bytes: Bytes): Result[G1Element] =
      result(Bls12_381_G1_uncompress)(Bls12_381.G1.uncompress(bytes))
    def compress(p: G1Element): Result[Bytes] = Right(p.compressed)
    def add(a: G1Element, b: G1Element): Result[G1Element] =
      result(Bls12_381_G1_add)(Bls12_381.G1.add(a, b))
    def neg(a: G1Element): Result[G1Element] = result(Bls12_381_G1_neg)(Bls12_381.G1.neg(a))
    def equal(a: G1Element, b: G1Element): Result[Boolean] =
      result(Bls12_381_G1_equal)(Bls12_381.G1.equal(a, b))
    def scalarMul(k: BigInt, a: G1Element, bounded: Boolean): Result[G1Element] =
      result(Bls12_381_G1_scalarMul)(Bls12_381.G1.scalarMul(k, a, bounded))
    def multiScalarMul(ks: Vector[BigInt], ps: Vector[G1Element]): Result[G1Element] =
      result(Bls12_381_G1_multiScalarMul)(Bls12_381.G1.multiScalarMul(ks, ps))
    def hashToGroup(message: Bytes, dst: Bytes): Result[G1Element] =
      result(Bls12_381_G1_hashToGroup)(Bls12_381.G1.hashToGroup(message, dst))

  object g2 extends BlsGroup[G2Element]:
    def uncompress(bytes: Bytes): Result[G2Element] =
      result(Bls12_381_G2_uncompress)(Bls12_381.G2.uncompress(bytes))
    def compress(p: G2Element): Result[Bytes] = Right(p.compressed)
    def add(a: G2Element, b: G2Element): Result[G2Element] =
      result(Bls12_381_G2_add)(Bls12_381.G2.add(a, b))
    def neg(a: G2Element): Result[G2Element] = result(Bls12_381_G2_neg)(Bls12_381.G2.neg(a))
    def equal(a: G2Element, b: G2Element): Result[Boolean] =
      result(Bls12_381_G2_equal)(Bls12_381.G2.equal(a, b))
    def scalarMul(k: BigInt, a: G2Element, bounded: Boolean): Result[G2Element] =
      result(Bls12_381_G2_scalarMul)(Bls12_381.G2.scalarMul(k, a, bounded))
    def multiScalarMul(ks: Vector[BigInt], ps: Vector[G2Element]): Result[G2Element] =
      result(Bls12_381_G2_multiScalarMul)(Bls12_381.G2.multiScalarMul(ks, ps))
    def hashToGroup(message: Bytes, dst: Bytes): Result[G2Element] =
      result(Bls12_381_G2_hashToGroup)(Bls12_381.G2.hashToGroup(message, dst))

  def millerLoop(a: G1Element, b: G2Element): Result[MlResult] =
    result(Bls12_381_millerLoop)(Bls12_381.Pairing.millerLoop(a, b))
  def mulMlResult(a: MlResult, b: MlResult): Result[MlResult] =
    result(Bls12_381_mulMlResult)(Bls12_381.Pairing.mulMlResult(a, b))
  def finalVerify(a: MlResult, b: MlResult): Result[Boolean] =
    result(Bls12_381_finalVerify)(Bls12_381.Pairing.finalVerify(a, b))
