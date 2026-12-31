// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.plutus.scalus

import cats.syntax.all.*
import scalus.uplc.{BuiltinSemanticsVariant, CardanoBuiltins, Constant, DefaultFun, DefaultUni}
import scalus.uplc.builtin.{ByteString, PlatformSpecific, given}
import scalus.uplc.builtin.bls12_381.{G1Element, G2Element, MLResult}
import scalus.uplc.eval.{BuiltinCostModel, BuiltinException, CekValue, NoLogger}
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.uplc.bls.{BlsBackend, BlsFault, BlsGroup, BlsRefusal, Group}

/** Scalus's BLS12-381, as its machine computes the builtins: `PlutusVM` gives `CardanoBuiltins` the
  * same `given PlatformSpecific`, whose functions call `scalus.crypto.jni.Blst` (blst v0.3.15 in
  * `libscalus_crypto`).
  *
  * The platform's `scalarMul` and `multiScalarMul` reduce any scalar modulo the group order. The
  * 512-byte bound is `CardanoBuiltins` 's, so those two operations go through its denotations:
  * `scalarMul` with the bound of variants D and E, or without it as in variants A to C, and
  * `multiScalarMul`, bounded in every variant. This adapter adds no check of its own.
  *
  * Scalus tells its refusals apart by the text of an exception only. Each operation names the whole
  * text of each of its refusals, for its group and its argument; every other exception is a
  * [[BlsFault]].
  */
object ScalusBls extends BlsBackend:
  type P1 = G1Element
  type P2 = G2Element
  type Ml = MLResult

  def name: String = "Scalus"

  private lazy val platform: PlatformSpecific = summon[PlatformSpecific]

  /** The library is touched only once it is verified ([[ScalusNativeCrypto]]). */
  private lazy val verified: Result[Unit] =
    ScalusNativeCrypto.verifySync().bimap(problem => BlsFault(problem.message), _ => ())

  private type Refusals = PartialFunction[Throwable, BlsRefusal]
  private val noRefusal: Refusals = PartialFunction.empty

  private def call[A](refusals: Refusals)(body: => A): Result[A] =
    verified.flatMap { _ =>
      Either
        .catchNonFatal(body)
        .leftMap(e =>
          refusals.applyOrElse[Throwable, BlsRefusal | BlsFault](
            e,
            other => BlsFault(s"${other.getClass.getName}: ${other.getMessage}")
          )
        )
    }

  /** The denotations of a variant. A denotation does not read the costs. */
  private def denotations(variant: BuiltinSemanticsVariant): CardanoBuiltins =
    new CardanoBuiltins(BuiltinCostModel.vanRossemReferenceE, platform, variant)
  private lazy val bounding = denotations(BuiltinSemanticsVariant.E)
  private lazy val unbounding = denotations(BuiltinSemanticsVariant.C)

  private def scalusBytes(bytes: Bytes): ByteString = ByteString.fromArray(bytes.toArray)
  private def scarabBytes(bytes: ByteString): Bytes = Bytes.fromArray(bytes.bytes)

  /** `require` of `JVMPlatformSpecific` puts this before its message. */
  private val Required = "requirement failed: "

  /** One group: the platform's functions, and how its points are constants of the machine. */
  private abstract class PlatformGroup[P](group: Group, uni: DefaultUni) extends BlsGroup[P]:
    protected def constant(p: P): Constant
    protected def element(value: Constant): Option[P]
    protected def scalarMulFun: DefaultFun
    protected def multiScalarMulFun: DefaultFun
    protected def compressedSize: Int

    /** The refusals of `uncompress`, whose texts quote the bytes. */
    protected def badPoint(bytes: ByteString): Refusals =
      val badEncodings = Set(
        s"${Required}Invalid length of bytes for compressed point of $group: " +
          s"expected $compressedSize, actual: ${bytes.size}, byteString: $bytes",
        s"${Required}Compressed bit isn't set for point in $group, byteString: $bytes",
        "BLST_ERROR: bad point encoding"
      )
      {
        case e: IllegalArgumentException if badEncodings(e.getMessage) => BlsRefusal.BadEncoding
        case e: IllegalArgumentException if e.getMessage == "BLST_ERROR: point is not on curve" =>
          BlsRefusal.PointNotOnCurve
        case e: IllegalArgumentException if e.getMessage == "BLST_ERROR: point is not in group" =>
          BlsRefusal.PointNotInGroup
      }

    protected def bigDst(dst: ByteString): Refusals =
      case e: IllegalArgumentException
          if e.getMessage ==
            s"${Required}Invalid length of bytes for dst parameter of hashToGroup of $group, " +
            s"expected: <= 255, actual: ${dst.size}" =>
        BlsRefusal.DstTooBig

    private def outOfBounds(operation: String): Refusals =
      case e: BuiltinException
          if e.getMessage == s"Scalar exceeds 512-byte bound for $group.$operation" =>
        BlsRefusal.ScalarOutOfBounds

    private def denotation(builtins: CardanoBuiltins, function: DefaultFun, refusals: Refusals)(
        arguments: Constant*
    ): Result[P] =
      call(refusals)(
        builtins.getBuiltinRuntime(function).f(NoLogger, arguments.map(CekValue.VCon(_)))
      ).flatMap {
        case CekValue.VCon(value) =>
          element(value).toRight(BlsFault(s"$function gave the constant $value"))
        case other => Left(BlsFault(s"$function gave the value $other"))
      }

    def scalarMul(k: BigInt, a: P, bounded: Boolean): Result[P] =
      denotation(
        if bounded then bounding else unbounding,
        scalarMulFun,
        outOfBounds("scalarMul")
      )(Constant.Integer(k), constant(a))

    def multiScalarMul(ks: Vector[BigInt], ps: Vector[P]): Result[P] =
      denotation(bounding, multiScalarMulFun, outOfBounds("multiScalarMul"))(
        Constant.List(DefaultUni.Integer, ks.map(Constant.Integer(_)).toList),
        Constant.List(uni, ps.map(constant).toList)
      )

  val g1: BlsGroup[P1] =
    new PlatformGroup[P1](Group.G1, DefaultUni.BLS12_381_G1_Element):
      protected def constant(p: P1): Constant = Constant.BLS12_381_G1_Element(p)
      protected def element(value: Constant): Option[P1] = value match
        case Constant.BLS12_381_G1_Element(p) => Some(p)
        case _                                => None
      protected def scalarMulFun: DefaultFun = DefaultFun.Bls12_381_G1_scalarMul
      protected def multiScalarMulFun: DefaultFun = DefaultFun.Bls12_381_G1_multiScalarMul
      protected def compressedSize: Int = 48

      def uncompress(bytes: Bytes): Result[P1] =
        val compressed = scalusBytes(bytes)
        call(badPoint(compressed))(platform.bls12_381_G1_uncompress(compressed))
      def compress(p: P1): Result[Bytes] =
        call(noRefusal)(scarabBytes(platform.bls12_381_G1_compress(p)))
      def add(a: P1, b: P1): Result[P1] = call(noRefusal)(platform.bls12_381_G1_add(a, b))
      def neg(a: P1): Result[P1] = call(noRefusal)(platform.bls12_381_G1_neg(a))
      def equal(a: P1, b: P1): Result[Boolean] =
        call(noRefusal)(platform.bls12_381_G1_equal(a, b))
      def hashToGroup(message: Bytes, dst: Bytes): Result[P1] =
        val tag = scalusBytes(dst)
        call(bigDst(tag))(platform.bls12_381_G1_hashToGroup(scalusBytes(message), tag))

  val g2: BlsGroup[P2] =
    new PlatformGroup[P2](Group.G2, DefaultUni.BLS12_381_G2_Element):
      protected def constant(p: P2): Constant = Constant.BLS12_381_G2_Element(p)
      protected def element(value: Constant): Option[P2] = value match
        case Constant.BLS12_381_G2_Element(p) => Some(p)
        case _                                => None
      protected def scalarMulFun: DefaultFun = DefaultFun.Bls12_381_G2_scalarMul
      protected def multiScalarMulFun: DefaultFun = DefaultFun.Bls12_381_G2_multiScalarMul
      protected def compressedSize: Int = 96

      def uncompress(bytes: Bytes): Result[P2] =
        val compressed = scalusBytes(bytes)
        call(badPoint(compressed))(platform.bls12_381_G2_uncompress(compressed))
      def compress(p: P2): Result[Bytes] =
        call(noRefusal)(scarabBytes(platform.bls12_381_G2_compress(p)))
      def add(a: P2, b: P2): Result[P2] = call(noRefusal)(platform.bls12_381_G2_add(a, b))
      def neg(a: P2): Result[P2] = call(noRefusal)(platform.bls12_381_G2_neg(a))
      def equal(a: P2, b: P2): Result[Boolean] =
        call(noRefusal)(platform.bls12_381_G2_equal(a, b))
      def hashToGroup(message: Bytes, dst: Bytes): Result[P2] =
        val tag = scalusBytes(dst)
        call(bigDst(tag))(platform.bls12_381_G2_hashToGroup(scalusBytes(message), tag))

  def millerLoop(a: P1, b: P2): Result[Ml] =
    call(noRefusal)(platform.bls12_381_millerLoop(a, b))
  def mulMlResult(a: Ml, b: Ml): Result[Ml] =
    call(noRefusal)(platform.bls12_381_mulMlResult(a, b))
  def finalVerify(a: Ml, b: Ml): Result[Boolean] =
    call(noRefusal)(platform.bls12_381_finalVerify(a, b))
