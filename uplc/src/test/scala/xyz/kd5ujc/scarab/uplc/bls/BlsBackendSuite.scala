// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.uplc.bls

import io.circe.parser.decode
import java.util.concurrent.atomic.AtomicReference
import munit.FunSuite
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.uplc.DefaultFun
import xyz.kd5ujc.scarab.uplc.DefaultFun.*

/** The evaluation of the BLS12-381 cases itself: the order of the calls and where it stops, which
  * failures of the production operations are refusals, and which rows are answers.
  */
final class BlsBackendSuite extends FunSuite:
  import BlsAnswer.{Faulted, Refused}
  import BlsQuery.{Compress, Equal, FinalVerify}
  import MillerExpr.{Loop, Mul}
  import PointExpr.*

  private def text(s: String): Bytes = Bytes.wrap(s.getBytes("US-ASCII"))
  private def named(s: String): PointExpr = HashToGroup(text(s), Bytes.empty)
  private val refused: PointExpr = Uncompress(text("refused"))
  private val faulty: PointExpr = Uncompress(text("fault"))

  /** A library whose values are what was called. It refuses or fails on the two encodings above,
    * and throws, which nothing catches, when it is called after that.
    */
  private final class Recording extends BlsBackend:
    type P1 = String
    type P2 = String
    type Ml = String
    val name = "recording"
    private val log = AtomicReference(Vector.empty[String])
    private val ended = AtomicReference(false)
    def calls: Vector[String] = log.get
    private def call[A](what: String)(result: Result[A]): Result[A] =
      if ended.get then throw new AssertionError(s"$what was called after the end")
      log.updateAndGet(_ :+ what)
      if result.isLeft then ended.set(true)
      result
    private def value(what: String): Result[String] = call(what)(Right(what))

    private final class Recorded(group: String) extends BlsGroup[String]:
      def uncompress(bytes: Bytes): Result[String] =
        call(s"$group.uncompress")(
          if bytes == text("refused") then Left(BlsRefusal.BadEncoding) else Left(BlsFault("fault"))
        )
      def compress(p: String): Result[Bytes] = call(s"$group.compress")(Right(text(p)))
      def add(a: String, b: String): Result[String] = value(s"($a+$b)")
      def neg(a: String): Result[String] = value(s"-$a")
      def equal(a: String, b: String): Result[Boolean] = call(s"$a==$b")(Right(a == b))
      def scalarMul(k: BigInt, a: String, bounded: Boolean): Result[String] = value(s"$k*$a")
      def multiScalarMul(ks: Vector[BigInt], ps: Vector[String]): Result[String] =
        value(ps.mkString("sum(", ",", ")"))
      def hashToGroup(message: Bytes, dst: Bytes): Result[String] =
        value(String(message.toArray, "US-ASCII"))
    val g1: BlsGroup[String] = Recorded("G1")
    val g2: BlsGroup[String] = Recorded("G2")
    def millerLoop(a: String, b: String): Result[String] = value(s"e($a,$b)")
    def mulMlResult(a: String, b: String): Result[String] = value(s"$a.$b")
    def finalVerify(a: String, b: String): Result[Boolean] = call(s"$a==$b")(Right(a == b))

  private val ways = Vector[(String, BlsBackend => BlsQuery => BlsAnswer)](
    "afresh" -> (_.answer),
    "sharing" -> (_.answerSharing)
  )

  private val (a, b, c, d) = (named("a"), named("b"), named("c"), named("d"))

  test("nothing is computed after a refusal or a fault, and the first of two is the answer") {
    val ends = Vector(
      (refused, faulty, Refused(BlsRefusal.BadEncoding)),
      (faulty, refused, Faulted(BlsFault("fault")))
    )
    for
      (first, second, expected) <- ends
      group <- Group.values.toVector
      query <- Vector(
        Compress(group, Add(first, second)),
        Compress(group, Add(first, a)),
        Compress(group, Add(Add(a, first), second)),
        Compress(group, Neg(first)),
        Compress(group, ScalarMul(2, first, bounded = true)),
        Compress(group, MultiScalarMul(Vector(1, 2, 3), Vector(a, first, second))),
        Equal(group, first, second),
        Equal(group, Neg(a), first),
        FinalVerify(Loop(first, second), Loop(a, b)),
        FinalVerify(Loop(a, first), Loop(second, b)),
        FinalVerify(Mul(Loop(a, b), Loop(first, b)), Loop(second, b)),
        FinalVerify(Loop(a, b), Mul(Loop(a, first), Loop(a, second)))
      )
      (way, answer) <- ways
    do assertEquals(answer(Recording())(query), expected, s"$query $way")
  }

  test("arguments are computed from left to right, each before its operation") {
    val query = FinalVerify(Mul(Loop(Add(a, b), c), Loop(a, Neg(d))), Loop(b, c))
    val afresh = Recording()
    afresh.answer(query)
    assertEquals(
      afresh.calls,
      Vector(
        "a",
        "b",
        "(a+b)",
        "c",
        "e((a+b),c)",
        "a",
        "d",
        "-d",
        "e(a,-d)",
        "e((a+b),c).e(a,-d)"
      ) ++
        Vector("b", "c", "e(b,c)", "e((a+b),c).e(a,-d)==e(b,c)")
    )
    // one value for each expression of a group; the last operation is asked twice
    val sharing = Recording()
    sharing.answerSharing(query)
    val expected =
      Vector("a", "b", "(a+b)", "c", "e((a+b),c)", "d", "-d", "e(a,-d)", "e((a+b),c).e(a,-d)") ++
        Vector("e(b,c)") ++ Vector.fill(2)("e((a+b),c).e(a,-d)==e(b,c)")
    // what follows compares the values with fresh ones
    assertEquals(sharing.calls.take(expected.size), expected)
  }

  test("one expression is another value in each group") {
    val sharing = Recording()
    sharing.answerSharing(FinalVerify(Loop(a, a), Loop(a, a)))
    assertEquals(
      sharing.calls.take(5),
      Vector("a", "a", "e(a,a)") ++ Vector.fill(2)("e(a,a)==e(a,a)")
    )
  }

  test("a failure of the production operations that names another builtin is a fault") {
    val failures = Group.values.toVector.flatMap { group =>
      def of(g1: DefaultFun, g2: DefaultFun): DefaultFun = group match
        case Group.G1 => g1
        case Group.G2 => g2
      BlstError.values.toVector.map(e =>
        of(Bls12_381_G1_uncompress, Bls12_381_G2_uncompress) -> BlsFailure.Uncompress(group, e)
      ) ++ Vector(
        of(Bls12_381_G1_hashToGroup, Bls12_381_G2_hashToGroup) -> BlsFailure.DstTooBig(group, 256),
        of(Bls12_381_G1_scalarMul, Bls12_381_G2_scalarMul) ->
          BlsFailure.ScalarOutOfBounds(ScalarOperation.ScalarMul(group)),
        of(Bls12_381_G1_multiScalarMul, Bls12_381_G2_multiScalarMul) ->
          BlsFailure.ScalarOutOfBounds(ScalarOperation.MultiScalarMul(group))
      )
    }
    for
      (called, _) <- failures
      (named, failure) <- failures
    do
      ScarabBls.result[Unit](called)(Left(failure)) match
        case Left(_: BlsRefusal) => assertEquals(named, called, s"$failure")
        case Left(_: BlsFault)   => assertNotEquals(named, called, s"$failure")
        case Right(_)            => fail(s"$failure is a result")
  }

  test("a row with a key beside its id and answer is no answer") {
    import BlsReplay.{Answered, given}
    val answer = """"id":"x","answer":{"verdict":true}"""
    assertEquals(decode[Answered](s"{$answer}"), Right(Answered("x", BlsAnswer.Verdict(true))))
    assert(decode[Answered](s"""{$answer,"toolError":"thrown"}""").isLeft)
    assert(
      decode[Answered]("""{"id":"x","answer":{"verdict":true,"refused":"BadEncoding"}}""").isLeft
    )
  }
