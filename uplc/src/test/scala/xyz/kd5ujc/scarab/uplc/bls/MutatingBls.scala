// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.uplc.bls

import java.util.concurrent.atomic.AtomicReference
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.uplc.DefaultFun
import xyz.kd5ujc.scarab.uplc.DefaultFun.*

/** Libraries over the production one whose points and Miller results are mutable, as jblst's and
  * blst's are, and each of which has one operation write to an operand after it has computed the
  * right result. [[BlsBackend.answer]] cannot tell one from a right library, since no value is used
  * twice there; [[BlsBackend.answerSharing]] must.
  */
object MutatingBls:
  /** What reads a point, where a library keeps a form of it for that reader alone. */
  private enum Reader:
    case Loop, LongSum

  /** A value that an operation can write to. */
  private final class Cell[A](val initial: A):
    private val held = AtomicReference(initial)
    private val kept = AtomicReference(Map.empty[Reader, A])
    def value: A = held.get
    def write(a: A): Unit = held.set(a)
    def valueFor(reader: Reader): A = kept.get.getOrElse(reader, value)
    def writeFor(reader: Reader, a: A): Unit =
      val _ = kept.updateAndGet(_.updated(reader, a))
    def forget(reader: Reader): Unit =
      val _ = kept.updateAndGet(_.removed(reader))

  /** The operand that is written to. */
  private enum Spoils:
    case Compressed(group: Group)
    case AddFirst(group: Group)
    case AddSecond(group: Group)
    case Negated(group: Group)
    case EqualFirst(group: Group)
    case EqualSecond(group: Group)
    case Multiplied(group: Group)
    case EqualBoth(group: Group)
    case SumFirst(group: Group)
    case LongSumFirst(group: Group)
    case LongSumNative(group: Group)
    case LongSumAffine(group: Group)
    case LongSumForLoops(group: Group)
    case LongSumForSums(group: Group)
    case SumLast(group: Group)
    case LoopG1
    case LoopG2
    case ProductFirst
    case ProductSecond
    case VerifiedFirst
    case VerifiedSecond

  private final class CellGroup[P](
      right: BlsGroup[P],
      group: Group,
      spoils: Spoils
  ) extends BlsGroup[Cell[P]]:
    private def spoil(at: Spoils, cell: Cell[P], other: => Result[P]): Unit =
      if at == spoils then other.foreach(cell.write)
    private def made(p: Result[P]): Result[Cell[P]] = p.map(Cell(_))

    /** What `compress` and the first operand of `add` read. A library that keeps the affine form of
      * a point beside this one reads that for the second operand, and only when the two differ, so
      * these and a doubling miss a change to it.
      */
    private def jacobian(p: Cell[P]): P =
      if spoils == Spoils.LongSumAffine(group) then p.initial else p.value

    def uncompress(bytes: Bytes): Result[Cell[P]] = made(right.uncompress(bytes))
    def hashToGroup(message: Bytes, dst: Bytes): Result[Cell[P]] =
      made(right.hashToGroup(message, dst))
    def compress(p: Cell[P]): Result[Bytes] =
      // a library that keeps the bytes of a point does not see that its own form of it has changed
      val bytes =
        right.compress(if spoils == Spoils.LongSumNative(group) then p.initial else jacobian(p))
      spoil(Spoils.Compressed(group), p, right.neg(p.value))
      bytes
    def add(a: Cell[P], b: Cell[P]): Result[Cell[P]] =
      val sum = right.equal(jacobian(a), jacobian(b)).flatMap { doubling =>
        right.add(jacobian(a), if doubling then jacobian(b) else b.value)
      }
      spoil(Spoils.AddFirst(group), a, sum)
      spoil(Spoils.AddSecond(group), b, sum)
      made(sum)
    def neg(a: Cell[P]): Result[Cell[P]] =
      val negated = right.neg(a.value)
      spoil(Spoils.Negated(group), a, negated)
      made(negated)
    def equal(a: Cell[P], b: Cell[P]): Result[Boolean] =
      val verdict = right.equal(a.value, b.value)
      val difference = right.neg(b.value).flatMap(right.add(a.value, _))
      spoil(Spoils.EqualFirst(group), a, difference)
      spoil(Spoils.EqualSecond(group), b, difference)
      if spoils == Spoils.EqualBoth(group) then
        // both are computed before either is written, so that one value given twice is negated once
        val negated = (right.neg(a.value), right.neg(b.value))
        negated._1.foreach(a.write)
        negated._2.foreach(b.write)
      verdict
    def scalarMul(k: BigInt, a: Cell[P], bounded: Boolean): Result[Cell[P]] =
      val product = right.scalarMul(k, a.value, bounded)
      spoil(Spoils.Multiplied(group), a, product)
      made(product)
    def multiScalarMul(ks: Vector[BigInt], ps: Vector[Cell[P]]): Result[Cell[P]] =
      val long = ps.sizeIs >= BlsBackend.LongSum
      val sum =
        right.multiScalarMul(ks, ps.map(p => if long then p.valueFor(Reader.LongSum) else p.value))
      ps.headOption.foreach(spoil(Spoils.SumFirst(group), _, sum))
      ps.lastOption.foreach(spoil(Spoils.SumLast(group), _, sum))
      if long then
        ps.headOption.foreach { p =>
          spoil(Spoils.LongSumFirst(group), p, sum)
          spoil(Spoils.LongSumNative(group), p, sum)
          spoil(Spoils.LongSumAffine(group), p, sum)
          if spoils == Spoils.LongSumForLoops(group) then sum.foreach(p.writeFor(Reader.Loop, _))
          if spoils == Spoils.LongSumForSums(group) then sum.foreach(p.writeFor(Reader.LongSum, _))
        }
      made(sum)

  private final class Mutating(val name: String, spoils: Spoils) extends BlsBackend:
    type P1 = Cell[G1Element]
    type P2 = Cell[G2Element]
    type Ml = Cell[MlResult]
    val g1: BlsGroup[P1] = CellGroup(ScarabBls.g1, Group.G1, spoils)
    val g2: BlsGroup[P2] = CellGroup(ScarabBls.g2, Group.G2, spoils)

    def millerLoop(a: P1, b: P2): Result[Ml] =
      val loop = ScarabBls.millerLoop(a.valueFor(Reader.Loop), b.valueFor(Reader.Loop))
      if spoils == Spoils.LoopG1 then ScarabBls.g1.neg(a.value).foreach(a.write)
      // a loop makes the form that long sums read anew, so that only a sum made before it is wrong
      a.forget(Reader.LongSum)
      b.forget(Reader.LongSum)
      // the loop's running point ends at a multiple of the operand by the curve's parameter
      if spoils == Spoils.LoopG2 then
        ScarabBls.g2.scalarMul(BlsCurve.X, b.value, bounded = false).foreach(b.write)
      loop.map(Cell(_))

    private def product(first: Spoils, second: Spoils)(a: Ml, b: Ml): Result[MlResult] =
      val multiplied = ScarabBls.mulMlResult(a.value, b.value)
      if spoils == first then multiplied.foreach(a.write)
      if spoils == second then multiplied.foreach(b.write)
      multiplied

    def mulMlResult(a: Ml, b: Ml): Result[Ml] =
      product(Spoils.ProductFirst, Spoils.ProductSecond)(a, b).map(Cell(_))
    def finalVerify(a: Ml, b: Ml): Result[Boolean] =
      val verdict = ScarabBls.finalVerify(a.value, b.value)
      product(Spoils.VerifiedFirst, Spoils.VerifiedSecond)(a, b).flatMap(_ => verdict)

  private def of(operation: DefaultFun, what: String, spoils: Spoils): WrongBls.Wrong =
    WrongBls.Wrong(operation, Mutating(s"$operation that writes to $what", spoils))

  val all: Vector[WrongBls.Wrong] = Vector(
    of(Bls12_381_G1_compress, "its operand", Spoils.Compressed(Group.G1)),
    of(Bls12_381_G2_compress, "its operand", Spoils.Compressed(Group.G2)),
    of(Bls12_381_G1_add, "the first operand", Spoils.AddFirst(Group.G1)),
    of(Bls12_381_G2_add, "the first operand", Spoils.AddFirst(Group.G2)),
    of(Bls12_381_G1_add, "the second operand", Spoils.AddSecond(Group.G1)),
    of(Bls12_381_G2_add, "the second operand", Spoils.AddSecond(Group.G2)),
    of(Bls12_381_G1_neg, "its operand", Spoils.Negated(Group.G1)),
    of(Bls12_381_G2_neg, "its operand", Spoils.Negated(Group.G2)),
    of(Bls12_381_G1_equal, "the first operand", Spoils.EqualFirst(Group.G1)),
    of(Bls12_381_G2_equal, "the first operand", Spoils.EqualFirst(Group.G2)),
    of(Bls12_381_G1_equal, "the second operand", Spoils.EqualSecond(Group.G1)),
    of(Bls12_381_G2_equal, "the second operand", Spoils.EqualSecond(Group.G2)),
    of(Bls12_381_G1_scalarMul, "its operand", Spoils.Multiplied(Group.G1)),
    of(Bls12_381_G2_scalarMul, "its operand", Spoils.Multiplied(Group.G2)),
    of(Bls12_381_G1_multiScalarMul, "the first point", Spoils.SumFirst(Group.G1)),
    of(Bls12_381_G2_multiScalarMul, "the first point", Spoils.SumFirst(Group.G2)),
    of(Bls12_381_G1_multiScalarMul, "the last point", Spoils.SumLast(Group.G1)),
    of(Bls12_381_G2_multiScalarMul, "the last point", Spoils.SumLast(Group.G2)),
    of(Bls12_381_millerLoop, "the G1 operand", Spoils.LoopG1),
    of(Bls12_381_millerLoop, "the G2 operand", Spoils.LoopG2),
    of(Bls12_381_mulMlResult, "the first operand", Spoils.ProductFirst),
    of(Bls12_381_mulMlResult, "the second operand", Spoils.ProductSecond),
    of(Bls12_381_finalVerify, "the first operand", Spoils.VerifiedFirst),
    of(Bls12_381_finalVerify, "the second operand", Spoils.VerifiedSecond)
  )

  /** Those whose answers stay right even when they are asked twice, since no case uses the operand
    * again in a way that shows it: only comparing the operands themselves finds them.
    */
  val silent: Vector[WrongBls.Wrong] = Vector(
    of(Bls12_381_G1_equal, "both operands", Spoils.EqualBoth(Group.G1)),
    of(Bls12_381_G2_equal, "both operands", Spoils.EqualBoth(Group.G2)),
    of(Bls12_381_G1_multiScalarMul, "a long sum's first point", Spoils.LongSumFirst(Group.G1)),
    of(Bls12_381_G2_multiScalarMul, "a long sum's first point", Spoils.LongSumFirst(Group.G2)),
    of(Bls12_381_G1_multiScalarMul, "a point but not its bytes", Spoils.LongSumNative(Group.G1)),
    of(Bls12_381_G2_multiScalarMul, "a point but not its bytes", Spoils.LongSumNative(Group.G2)),
    of(Bls12_381_G1_multiScalarMul, "a point's affine form", Spoils.LongSumAffine(Group.G1)),
    of(Bls12_381_G2_multiScalarMul, "a point's affine form", Spoils.LongSumAffine(Group.G2)),
    of(Bls12_381_G1_multiScalarMul, "what a loop reads", Spoils.LongSumForLoops(Group.G1)),
    of(Bls12_381_G2_multiScalarMul, "what a loop reads", Spoils.LongSumForLoops(Group.G2)),
    of(Bls12_381_G1_multiScalarMul, "what a long sum reads", Spoils.LongSumForSums(Group.G1)),
    of(Bls12_381_G2_multiScalarMul, "what a long sum reads", Spoils.LongSumForSums(Group.G2))
  )
