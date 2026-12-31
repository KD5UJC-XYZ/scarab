// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.plutus.scalus

import io.circe.syntax.*
import java.nio.file.{Files, Path}
import munit.ScalaCheckSuite
import org.scalacheck.{Arbitrary, Prop, Test as Check}
import org.scalacheck.Prop.propBoolean
import scala.jdk.CollectionConverters.*
import xyz.kd5ujc.scarab.plutus.{
  EvalFailure,
  EvalRequest,
  EvalResult,
  ExUnits,
  ExternalScriptFailure,
  PlutusBoundaryCorpus,
  PlutusLanguage,
  ScarabEvaluator,
  ScriptFailure,
  UplcScripts
}
import xyz.kd5ujc.scarab.uplc.{DefaultFun, DefaultUni}
import xyz.kd5ujc.scarab.uplc.bls.{
  BlsAnswer,
  BlsBackend,
  BlsCase,
  BlsCorpus,
  BlsFailure,
  BlsGroup,
  BlsQuery,
  BlsReplay,
  BlstError,
  Group,
  ScalarOperation,
  ScarabBls
}
import xyz.kd5ujc.scarab.uplc.bls.BlsCase.given
import xyz.kd5ujc.scarab.uplc.builtin.{
  BuiltinFailure,
  EvaluationFailure,
  UnliftingBound,
  UnliftingCause
}
import xyz.kd5ujc.scarab.uplc.cek.{CekError, CekFailure}
import xyz.kd5ujc.scarab.uplc.ledger.EvaluationError
import xyz.kd5ujc.scarab.uplc.oracle.GeneratedReplay.field
import xyz.kd5ujc.scarab.uplc.oracle.SplitRng

/** Scalus's BLS12-381 ([[ScalusBls]]) against the reference's recorded answers and against Scarab's
  * on fresh random cases; then both evaluators on small scripts that call each of the builtins, so
  * that the machines' dispatch, costs and bounds are compared and not only the libraries.
  *
  * Of a script that fails, Scarab's error is compared: the builtin, its failure and the log line,
  * and for an argument of the wrong type the builtin, the position and the type it had, but not the
  * type that was expected. Scalus's evaluator gives one failure for every builtin and no log, so only that is asked
  * of it here; [[ScalusBls]] compares the whole text of its refusals. Scalus's budget of a failing
  * script is not compared exactly ([[budgetsFit]]). No budget of the reference is read here. Those
  * of its conformance cases are compared with Scarab's in `CekConformanceSuite` and with Scalus's
  * in `ScalusThreeWayEvaluationSuite`, and those of `plutus-unlifting-bounds` with both in the
  * latter.
  */
final class ScalusBlsThreeWaySuite extends ScalaCheckSuite:
  override val munitTimeout = scala.concurrent.duration.Duration(10, "min")

  override def beforeAll(): Unit =
    super.beforeAll()
    ScalusNativeCrypto.verifySync().fold(e => fail(e.message), identity)

  // --- the libraries ---------------------------------------------------------------------------

  private def queryOf(seed: Long): BlsQuery = BlsCorpus.randomQuery.runA(SplitRng(seed)).value

  /** How `backend` differs from Scarab on the query of a seed. A fault is a difference too. */
  private def difference(backend: BlsBackend, seed: Long): Option[String] =
    val query = queryOf(seed)
    val (scarab, other) = (ScarabBls.answer(query), backend.answer(query))
    val faulted = List(scarab, other).exists {
      case BlsAnswer.Faulted(_) => true
      case _                    => false
    }
    Option.when(faulted || scarab != other)(
      s"seed $seed: Scarab $scarab, ${backend.name} $other: " +
        BlsCase(s"seed-$seed", query).asJson.noSpaces
    )

  override def scalaCheckTestParameters: Check.Parameters =
    super.scalaCheckTestParameters.withMinSuccessfulTests(400)

  test("Scalus gives the reference's recorded answers") {
    val differences = BlsReplay.differences(ScalusBls)
    assert(differences.isEmpty, differences.take(10).mkString(s"${differences.size}\n", "\n", ""))
  }

  property("Scalus and Scarab give the same answers to random cases") {
    Prop.forAllNoShrink(Arbitrary.arbitrary[Long]) { seed =>
      val found = difference(ScalusBls, seed)
      found.isEmpty :| found.getOrElse("")
    }
  }

  /** Scalus's library with one operation wrong. */
  private abstract class Faulty(val name: String) extends BlsBackend:
    type P1 = ScalusBls.P1
    type P2 = ScalusBls.P2
    type Ml = ScalusBls.Ml
    def g1: BlsGroup[P1] = ScalusBls.g1
    def g2: BlsGroup[P2] = ScalusBls.g2
    def millerLoop(a: P1, b: P2): Result[Ml] = ScalusBls.millerLoop(a, b)
    def mulMlResult(a: Ml, b: Ml): Result[Ml] = ScalusBls.mulMlResult(a, b)
    def finalVerify(a: Ml, b: Ml): Result[Boolean] = ScalusBls.finalVerify(a, b)

  private object NegatedSum extends Faulty("Scalus with a negated G1 add"):
    override val g1: BlsGroup[P1] = new BlsGroup[P1]:
      private val under = ScalusBls.g1
      export under.{add as _, Result as _, *}
      def add(a: P1, b: P1): Result[P1] = under.add(a, b).flatMap(under.neg)

  private object AlwaysVerified extends Faulty("Scalus with a finalVerify that always holds"):
    override def finalVerify(a: Ml, b: Ml): Result[Boolean] =
      ScalusBls.finalVerify(a, b).map(_ => true)

  List(NegatedSum, AlwaysVerified).foreach { faulty =>
    test(s"${faulty.name} is caught by the recorded answers and by random cases") {
      assert(BlsReplay.differences(faulty).nonEmpty, "the recorded answers")
      assert((0L until 400L).exists(difference(faulty, _).nonEmpty), "the random cases")
    }
  }

  // --- the machines ----------------------------------------------------------------------------

  /** Compressed points of one group: the multiples of its generator that the scripts compute, and
    * the encodings with the least `x` that are not on the curve, or on it outside the group. They
    * were computed by affine arithmetic over Python integers, with no BLS library. The two hashes
    * are the reference's (`scripts/oracle/plutus/bls`): of 65,536 and of 65,537 bytes `61`, with
    * the tag `61`.
    */
  private final case class Points(
      group: Group,
      one: String,
      two: String,
      three: String,
      five: String,
      eight: String,
      minusOne: String,
      largest: String,
      aboveLargest: String,
      smallest: String,
      belowSmallest: String,
      offCurve: String,
      offGroup: String,
      hashOfBound: String,
      hashBeyondBound: String
  ):
    val size: Int = one.length / 2
    val zero: String = "c0" + "00" * (size - 1)

  private val onG1 = Points(
    Group.G1,
    one = "97f1d3a73197d7942695638c4fa9ac0fc3688c4f9774b905a14e3a3f171bac58" +
      "6c55e83ff97a1aeffb3af00adb22c6bb",
    two = "a572cbea904d67468808c8eb50a9450c9721db309128012543902d0ac358a62a" +
      "e28f75bb8f1c7c42c39a8c5529bf0f4e",
    three = "89ece308f9d1f0131765212deca99697b112d61f9be9a5f1f3780a51335b3ff9" +
      "81747a0b2ca2179b96d2c0c9024e5224",
    five = "b0e7791fb972fe014159aa33a98622da3cdc98ff707965e536d8636b5fcc5ac7" +
      "a91a8c46e59a00dca575af0f18fb13dc",
    eight = "a85ae765588126f5e860d019c0e26235f567a9c0c0b2d8ff30f3e8d436b10825" +
      "96e5e7462d20f5be3764fd473e57f9cf",
    minusOne = "b7f1d3a73197d7942695638c4fa9ac0fc3688c4f9774b905a14e3a3f171bac58" +
      "6c55e83ff97a1aeffb3af00adb22c6bb",
    largest = "b57d5d4f51fe96758e485b34553f3d2902bcc20a74f32a92e4321302eb0149d3" +
      "7d6544e95806ca4b87f211c07fee7a4a",
    aboveLargest = "92021779526966ee3dac91e2425cfaaea8f2345d33d7d09ccf6373138b4776d5" +
      "46f6bc11ac87f8e24bbe858eb41b192f",
    smallest = "b2021779526966ee3dac91e2425cfaaea8f2345d33d7d09ccf6373138b4776d5" +
      "46f6bc11ac87f8e24bbe858eb41b192f",
    belowSmallest = "b8cf93a90701812677e2c36a948181c8b9d128b6b9372e5840513b38215bf555" +
      "d0082612c05bc6372b5bf40b95acf11f",
    offCurve = "8000000000000000000000000000000000000000000000000000000000000000" +
      "00000000000000000000000000000001",
    offGroup = "8000000000000000000000000000000000000000000000000000000000000000" +
      "00000000000000000000000000000004",
    hashOfBound = "a8224bacfb690756b922ccb34b84c436ebe2473e70664fb97062352ff7d17f12" +
      "df84e7569d006b5ad29685cd1caa4784",
    hashBeyondBound = "b4aa3e9aa4d9f33c6804e1632184ea2bed5a8e7ce1d6e0fe241ab4b4bdb53f97" +
      "947dcd6ae84dff19914e0ba5a48ad18a"
  )
  private val onG2 = Points(
    Group.G2,
    one = "93e02b6052719f607dacd3a088274f65596bd0d09920b61ab5da61bbdc7f5049" +
      "334cf11213945d57e5ac7d055d042b7e024aa2b2f08f0a91260805272dc51051" +
      "c6e47ad4fa403b02b4510b647ae3d1770bac0326a805bbefd48056c8c121bdb8",
    two = "aa4edef9c1ed7f729f520e47730a124fd70662a904ba1074728114d1031e1572" +
      "c6c886f6b57ec72a6178288c47c335771638533957d540a9d2370f17cc7ed586" +
      "3bc0b995b8825e0ee1ea1e1e4d00dbae81f14b0bf3611b78c952aacab827a053",
    three = "89380275bbc8e5dcea7dc4dd7e0550ff2ac480905396eda55062650f8d251c96" +
      "eb480673937cc6d9d6a44aaa56ca66dc122915c824a0857e2ee414a3dccb23ae" +
      "691ae54329781315a0c75df1c04d6d7a50a030fc866f09d516020ef82324afae",
    five = "80fb837804dba8213329db46608b6c121d973363c1234a86dd183baff112709c" +
      "f97096c5e9a1a770ee9d7dc641a894d60411a5de6730ffece671a9f21d65028c" +
      "c0f1102378de124562cb1ff49db6f004fcd14d683024b0548eff3d1468df2688",
    eight = "92be651a5fa620340d418834526d37a8c932652345400b4cd9d43c8f41c080f4" +
      "1a6d9558118ebeab9d4268bb73e850e102142a58bae275564a6d63cb6bd6266c" +
      "a66bef07a6ab8ca37b9d0ba2d4effbccfd89c169649f7d0e8a3eb006846579ad",
    minusOne = "b3e02b6052719f607dacd3a088274f65596bd0d09920b61ab5da61bbdc7f5049" +
      "334cf11213945d57e5ac7d055d042b7e024aa2b2f08f0a91260805272dc51051" +
      "c6e47ad4fa403b02b4510b647ae3d1770bac0326a805bbefd48056c8c121bdb8",
    largest = "8ba857f7236378c3e7d1cd270556c8245cb99c66c0d26ef28ddb0be95dbab34e" +
      "06a95aa674bd3584981d0d4663dc219d0e9c4b380c8046e1e67995425442a310" +
      "beeaf493a6a88c51f79ea1159739f48da0f3de95eeae15a1e1af6ad7d55e6ca3",
    aboveLargest = "8eaebca31e0c2d84621ed5a7bff8ede6d5407a63c8a9181a275b5188992bb4a2" +
      "e58e9d6aaf8c25a2a0da4214b04def6e09ebc3825a8a9244d4e1cd26b29fc8bb" +
      "d455069c00aea850c5d574328bf11f95369211dc0b69f474f4b0d296ebc5418e",
    smallest = "aeaebca31e0c2d84621ed5a7bff8ede6d5407a63c8a9181a275b5188992bb4a2" +
      "e58e9d6aaf8c25a2a0da4214b04def6e09ebc3825a8a9244d4e1cd26b29fc8bb" +
      "d455069c00aea850c5d574328bf11f95369211dc0b69f474f4b0d296ebc5418e",
    belowSmallest = "a1be0743774da318a90f30547215d1bf2621500af4c95458d051cc328655f238" +
      "e8c72868cb824e0c715c6bafff8285df15778ba579587e4f6a20dc9c7577a3de" +
      "8c1747638797acf4267c57ca85ff0e250a58b19fb1160e87225f77faeb294cca",
    offCurve = "8000000000000000000000000000000000000000000000000000000000000000" +
      "0000000000000000000000000000000000000000000000000000000000000000" +
      "0000000000000000000000000000000000000000000000000000000000000001",
    offGroup = "8000000000000000000000000000000000000000000000000000000000000000" +
      "0000000000000000000000000000000000000000000000000000000000000000" +
      "0000000000000000000000000000000000000000000000000000000000000002",
    hashOfBound = "8421b7b31a92c408cff7268e1d16646111ce1c34a64f0f8e9a872619a5db7cf7" +
      "13c3f5e99f6665421727f2b21db5e431036ad9b743a649b3ab89db3c1af477c2" +
      "8cf5f3c233fb6d56b215aa53e325701379110d0d2dd5c8c23e45b8583bab0b0a",
    hashBeyondBound = "8fcfa9644cb0acd7bdc538a86f4bb443a44890f6217c039057aedd0914d1d264" +
      "325cb0d2e02a10038411d5fb3abed6e702f7aaf4ee7c1c67ca1297c0b6ffdae2" +
      "cf4a466c9c38a3574f50f2ab4539059b1bbb91923f111db823cf83e9589be68a"
  )

  /** What a script comes to: a value it compares with a constant, or the failure of a builtin. */
  private enum Expected:
    case Holds

    /** The builtin refuses, and the reference logs the line. */
    case Refuses(function: DefaultFun, failure: BlsFailure, line: String)

    /** The builtin's first argument is a unit. */
    case Mistyped(function: DefaultFun)

    /** The builtin's first argument is longer than 65,536 bytes, which variants D and E refuse. */
    case TooLong(function: DefaultFun)

  private final case class Script(name: String, body: String, expected: Bounds => Expected):
    val program: String = s"(program 1.0.0 $body)"

    /** The BLS builtins the script calls. */
    val calls: Set[DefaultFun] = blsBuiltins.filter(f => body.contains(s"(builtin ${f.name})"))

  /** Whether the machine bounds the scalar of `scalarMul` and the length of a byte string: variants
    * D and E.
    */
  private enum Bounds:
    case Unbounded, Bounded

  private lazy val blsBuiltins: Set[DefaultFun] =
    DefaultFun.values.filter(_.name.startsWith("bls12_381_")).toSet
  private val multiScalar: Set[DefaultFun] =
    Set(DefaultFun.Bls12_381_G1_multiScalarMul, DefaultFun.Bls12_381_G2_multiScalarMul)

  private def app(function: String, arguments: String*): String =
    arguments.foldLeft(function)((f, a) => s"[ $f $a ]")
  private def call(name: String, arguments: String*): String =
    app(s"(builtin $name)", arguments*)
  private def bytes(hex: String): String = s"(con bytestring #$hex)"
  private def integer(k: BigInt): String = s"(con integer $k)"

  /** `next` if the condition is the value wanted, and `error` if not. */
  private def check(condition: String, wanted: Boolean, next: String = "(con unit ())"): String =
    val (yes, no) = (s"(delay $next)", "(delay (error))")
    val (whenTrue, whenFalse) = if wanted then (yes, no) else (no, yes)
    s"(force ${app("(force (builtin ifThenElse))", condition, whenTrue, whenFalse)})"

  /** The checks one after the other, each a condition and the value wanted. */
  private def inOrder(checks: Vector[(String, Boolean)]): String =
    checks.foldRight("(con unit ())")((c, next) => check(c._1, c._2, next))

  /** `body` with each name bound to the value of its term, which is computed once. */
  private def sharing(bindings: (String, String)*)(body: String): String =
    bindings.foldRight(body) { case ((name, term), inner) => s"[ (lam $name $inner) $term ]" }

  private val Beyond: BigInt = BigInt(1) << 4095

  private def scripts(p: Points): Vector[Script] =
    val g = s"bls12_381_${p.group}"
    def point(hex: String): String = call(s"${g}_uncompress", bytes(hex))
    def compressesTo(term: String, hex: String): String =
      call("equalsByteString", call(s"${g}_compress", term), bytes(hex))
    def comesTo(term: String, hex: String): String = check(compressesTo(term, hex), wanted = true)
    def builtin(operation: String): DefaultFun =
      blsBuiltins.find(_.name == s"${g}_$operation").getOrElse(fail(s"no ${g}_$operation"))
    def holds(name: String, body: String): Script =
      Script(s"${p.group} $name", body, _ => Expected.Holds)
    def refuses(name: String, term: String, expected: Expected): Script =
      Script(s"${p.group} $name", comesTo(term, p.zero), _ => expected)
    def refused(error: BlstError, line: String): Expected =
      Expected.Refuses(builtin("uncompress"), BlsFailure.Uncompress(p.group, error), line)
    val badEncoding = refused(BlstError.BadEncoding, "BLST_BAD_ENCODING")
    def outOfBounds(function: String, operation: ScalarOperation): Expected =
      Expected.Refuses(
        builtin(function),
        BlsFailure.ScalarOutOfBounds(operation),
        s"Scalar exceeds 512-byte bound for ${p.group}.$function"
      )
    def mul(k: BigInt, a: String): String = call(s"${g}_scalarMul", integer(k), a)
    def msm(ks: Vector[BigInt], ps: Vector[String]): String =
      call(
        s"${g}_multiScalarMul",
        s"(con (list integer) [${ks.mkString(",")}])",
        ps.foldRight(s"(con (list ${g}_element) [])")((a, rest) =>
          app("(force (builtin mkCons))", a, rest)
        )
      )
    def hash(message: String, dst: String): String =
      call(s"${g}_hashToGroup", bytes(message), bytes(dst))
    val (one, two) = (point(p.one), point(p.two))
    // `a` and `b` are computed once, and both are compressed again after each operation
    val shared =
      val operations = Vector(
        compressesTo(call(s"${g}_add", "a", "b"), p.three) -> true,
        compressesTo(call(s"${g}_add", "a", "a"), p.two) -> true,
        compressesTo(call(s"${g}_neg", "a"), p.minusOne) -> true,
        call(s"${g}_equal", "a", "a") -> true,
        call(s"${g}_equal", "a", "b") -> false,
        compressesTo(mul(5, "a"), p.five) -> true,
        compressesTo(msm(Vector(2, 3), Vector("a", "b")), p.eight) -> true,
        compressesTo(msm(Vector(2, 3), Vector("a", "a")), p.five) -> true
      )
      sharing("a" -> one, "b" -> two)(
        inOrder(
          operations.flatMap(
            Vector(_, compressesTo("a", p.one) -> true, compressesTo("b", p.two) -> true)
          )
        )
      )
    val beyond = Vector(("above", Beyond, p.aboveLargest), ("below", -Beyond - 1, p.belowSmallest))

    Vector(
      holds("uncompress and compress", comesTo(one, p.one)),
      holds("uncompress the point at infinity", comesTo(point(p.zero), p.zero)),
      holds("add", comesTo(call(s"${g}_add", one, two), p.three)),
      holds("add of a point to itself", comesTo(call(s"${g}_add", one, one), p.two)),
      holds("neg", comesTo(call(s"${g}_neg", one), p.minusOne)),
      holds(
        "equal, of one point made in two ways",
        check(call(s"${g}_equal", call(s"${g}_add", one, one), two), wanted = true)
      ),
      holds("equal, of two points", check(call(s"${g}_equal", one, two), wanted = false)),
      holds("scalarMul", comesTo(mul(5, one), p.five)),
      holds("scalarMul by zero", comesTo(mul(0, one), p.zero)),
      holds("scalarMul by -1", comesTo(mul(-1, one), p.minusOne)),
      holds("scalarMul by the largest bounded scalar", comesTo(mul(Beyond - 1, one), p.largest)),
      holds("scalarMul by the smallest bounded scalar", comesTo(mul(-Beyond, one), p.smallest)),
      holds("multiScalarMul", comesTo(msm(Vector(2, 3), Vector(one, two)), p.eight)),
      holds(
        "multiScalarMul with a scalar too many",
        comesTo(msm(Vector(2, 3, 7), Vector(one, two)), p.eight)
      ),
      holds("multiScalarMul of nothing", comesTo(msm(Vector.empty, Vector.empty), p.zero)),
      holds(
        "multiScalarMul by the largest bounded scalar",
        comesTo(msm(Vector(Beyond - 1), Vector(one)), p.largest)
      ),
      refuses("uncompress, too short", point(p.one.drop(2)), badEncoding),
      refuses("uncompress, of nothing", point(""), badEncoding),
      refuses("uncompress, no compressed flag", point("00" * p.size), badEncoding),
      refuses(
        "uncompress, not a field element",
        point("9f" + "ff" * (p.size - 1)),
        badEncoding
      ),
      refuses(
        "uncompress, not on the curve",
        point(p.offCurve),
        refused(BlstError.PointNotOnCurve, "BLST_POINT_NOT_ON_CURVE")
      ),
      refuses(
        "uncompress, not in the group",
        point(p.offGroup),
        refused(BlstError.PointNotInGroup, "BLST_POINT_NOT_IN_GROUP")
      ),
      refuses(
        "hashToGroup, a tag of 256 bytes",
        hash("3f", "00" * 256),
        Expected.Refuses(
          builtin("hashToGroup"),
          BlsFailure.DstTooBig(p.group, 256),
          "HashToCurveDstTooBig"
        )
      ),
      holds(
        "hashToGroup of 65536 bytes",
        comesTo(hash("61" * 65536, "61"), p.hashOfBound)
      ),
      Script(
        s"${p.group} hashToGroup of 65537 bytes",
        comesTo(hash("61" * 65537, "61"), p.hashBeyondBound),
        {
          case Bounds.Unbounded => Expected.Holds
          case Bounds.Bounded   => Expected.TooLong(builtin("hashToGroup"))
        }
      ),
      holds("points shared by every operation", shared)
    ) ++ beyond.map { (side, k, product) =>
      Script(
        s"${p.group} scalarMul $side the bound",
        comesTo(mul(k, one), product),
        {
          case Bounds.Unbounded => Expected.Holds
          case Bounds.Bounded   => outOfBounds("scalarMul", ScalarOperation.ScalarMul(p.group))
        }
      )
    } ++ beyond.map { (side, k, _) =>
      refuses(
        s"multiScalarMul $side the bound, with no point for the scalar",
        msm(Vector(1, k), Vector(one)),
        outOfBounds("multiScalarMul", ScalarOperation.MultiScalarMul(p.group))
      )
    } ++ hashes.map { h =>
      val expected = field[String](h, p.group.toString.toLowerCase(java.util.Locale.ROOT))
      val dst = field[String](h, "dst")
      holds(
        s"hashToGroup with the tag ${dst.take(16)} of ${dst.length / 2} bytes",
        comesTo(hash(field[String](h, "message"), dst), expected)
      )
    }

  /** Points of the reference, exported from its crypto module. */
  private lazy val hashes: Vector[io.circe.Json] =
    Files
      .readAllLines(Path.of("fixtures/reference/plutus-boundaries/hash-vectors.jsonl"))
      .asScala
      .toVector
      .map(line => io.circe.parser.parse(line).fold(e => fail(e.message), identity))

  private lazy val pairings: Vector[Script] =
    // `a`, `b` and their Miller result `m` are computed once and used again after each operation
    def shared: String =
      def compressesTo(group: Group, term: String, hex: String): (String, Boolean) =
        call("equalsByteString", call(s"bls12_381_${group}_compress", term), bytes(hex)) -> true
      def verified(x: String, y: String): String = call("bls12_381_finalVerify", x, y)
      def product(x: String, y: String): String = call("bls12_381_mulMlResult", x, y)
      val (fresh, doubled) = (loop(onG1.one, onG2.one), loop(onG1.two, onG2.one))
      val points =
        Vector(compressesTo(Group.G1, "a", onG1.one), compressesTo(Group.G2, "b", onG2.one))
      val operations = Vector(
        verified("m", call("bls12_381_millerLoop", "a", "b")) -> true,
        verified("m", "m") -> true,
        verified("m", doubled) -> false,
        verified(product("m", "m"), doubled) -> true,
        verified(product("m", fresh), doubled) -> true,
        verified(product(fresh, "m"), doubled) -> true
      )
      sharing(
        "a" -> p(onG1.one),
        "b" -> q(onG2.one),
        "m" -> call("bls12_381_millerLoop", "a", "b")
      )(inOrder(points ++ operations.flatMap(o => (o +: points) :+ (verified("m", fresh) -> true))))
    def p(hex: String): String = call("bls12_381_G1_uncompress", bytes(hex))
    def q(hex: String): String = call("bls12_381_G2_uncompress", bytes(hex))
    def loop(a: String, b: String): String = call("bls12_381_millerLoop", p(a), q(b))
    def script(name: String, a: String, b: String, equal: Boolean): Script =
      Script(name, check(call("bls12_381_finalVerify", a, b), equal), _ => Expected.Holds)
    Vector(
      script(
        "finalVerify, e(3P, 2Q) = e(2P, 3Q)",
        loop(onG1.three, onG2.two),
        loop(onG1.two, onG2.three),
        true
      ),
      script(
        "finalVerify, e(P, Q) and e(2P, Q)",
        loop(onG1.one, onG2.one),
        loop(onG1.two, onG2.one),
        false
      ),
      script(
        "mulMlResult, e(P, 2Q) e(P, Q) = e(3P, Q)",
        call("bls12_381_mulMlResult", loop(onG1.one, onG2.two), loop(onG1.one, onG2.one)),
        loop(onG1.three, onG2.one),
        true
      ),
      script(
        "millerLoop of the points at infinity",
        loop(onG1.zero, onG2.one),
        loop(onG1.one, onG2.zero),
        true
      ),
      Script(
        "a Miller result and its points, shared by every operation",
        shared,
        _ => Expected.Holds
      )
    )

  private lazy val mistyped: Vector[Script] = blsBuiltins.toVector.sortBy(_.flatTag).map { f =>
    Script(
      s"${f.name} of units",
      call(f.name, Vector.fill(f.arity)("(con unit ())")*),
      _ => Expected.Mistyped(f)
    )
  }

  private lazy val allScripts: Vector[Script] =
    scripts(onG1) ++ scripts(onG2) ++ pairings ++ mistyped

  private val scarabMachine = ScarabEvaluator.interpreter
  private val scalusMachine = ScalusEvaluator.interpreter

  private final case class Setting(language: PlutusLanguage, protocol: Int):
    val variant: Bounds =
      if protocol < 11 then Bounds.Unbounded else Bounds.Bounded
    private val costModel: Vector[Long] = PlutusBoundaryCorpus.costModel(language, protocol)

    /** `builtinsIntroducedIn` (`PlutusLedgerApi/Common/Versions.hs:320-343`, plutus 1.70.0.0). */
    def has(f: DefaultFun): Boolean =
      protocol >= 11 || language == PlutusLanguage.V3 && !multiScalar(f)

    def request(script: Script, budget: ExUnits = PlutusBoundaryCorpus.budget): EvalRequest =
      EvalRequest(
        language,
        protocol,
        UplcScripts.compile(script.program),
        Vector.empty,
        costModel,
        budget
      )

  private def scarabFits(expected: Expected, result: EvalResult): Boolean =
    (expected, result) match
      case (Expected.Holds, EvalResult.Success(_, _)) => true
      case (
            _,
            EvalResult.Failure(
              EvalFailure.Script(
                ScriptFailure
                  .Uplc(EvaluationError.Cek(CekFailure(CekError.Builtin(called, why), _)), logs)
              ),
              _,
              _
            )
          ) =>
        (expected, why) match
          case (
                Expected.Refuses(function, failure, line),
                BuiltinFailure.Evaluation(EvaluationFailure.Bls(found))
              ) =>
            called == function && found == failure && logs == Vector(line)
          case (Expected.Mistyped(function), BuiltinFailure.Unlifting(found)) =>
            found.cause match
              case UnliftingCause.WrongType(0, _, DefaultUni.Unit) =>
                called == function && logs.isEmpty
              case _ => false
          case (Expected.TooLong(function), BuiltinFailure.Unlifting(found)) =>
            called == function && logs == Vector("ByteString overflow") &&
            found.cause == UnliftingCause.OutOfBounds(0, UnliftingBound.CByteString)
          case _ => false
      case _ => false

  /** Scalus's evaluator tells a builtin's failure from `error`, and not one refusal from another:
    * [[ScalusBls]] does that. Scalus 1.5.0 does not bound the length of a byte string (F20 of
    * `docs/design/scalus-evaluation.md`), and its snapshot does.
    */
  private def scalusFits(expected: Expected, result: EvalResult): Boolean =
    val succeeds = expected match
      case Expected.Holds                                   => true
      case Expected.TooLong(_)                              => !ScalusSupport.supportsPlutus1_73
      case Expected.Refuses(_, _, _) | Expected.Mistyped(_) => false
    result match
      case EvalResult.Success(_, _) => succeeds
      case EvalResult.Failure(
            EvalFailure.Script(ScriptFailure.External(ExternalScriptFailure.BuiltinFailure, _, _)),
            _,
            _
          ) =>
        !succeeds
      case _ => false

  private val Step = ExUnits(BigInt(100), BigInt(16000))

  /** Equal budgets where the script succeeds. Where it fails they differ in ways no ledger rule
    * sees, and Scarab's is the reference's. The reference has not yet spent the steps since its
    * last 200 (Note [Cost slippage], `Cek/Internal.hs:350-421`, plutus 1.70.0.0) and Scalus has, so
    * Scalus's is larger by less than 200 steps, and the costs of the builtins are equal. How many
    * steps it is larger by is not compared. For an argument that does not unlift Scalus also spends
    * the builtin's cost, and the reference none (`PlutusCore/Builtin/Meaning.hs:248-262`), so
    * nothing is compared.
    */
  private def budgetsFit(expected: Expected, scarab: ExUnits, scalus: ExUnits): Boolean =
    expected match
      case Expected.Holds => scarab == scalus
      case Expected.Refuses(_, _, _) =>
        val steps = (scalus.mem - scarab.mem) / Step.mem
        steps >= 0 && steps < 200 &&
        scalus == ExUnits(scarab.mem + steps * Step.mem, scarab.steps + steps * Step.steps)
      case Expected.Mistyped(_) | Expected.TooLong(_) => true

  private def undecoded(result: EvalResult): Boolean = result match
    case EvalResult.Failure(EvalFailure.Decode(_), _, _) => true
    case _                                               => false

  private def outOfBudget(result: EvalResult): Boolean = result match
    case EvalResult.Failure(EvalFailure.OutOfBudget, _, _) => true
    case _                                                 => false

  test("the scripts call each of the 19 BLS builtins, with a value and with a failure") {
    assertEquals(blsBuiltins.size, 19)
    val (failing, passing) =
      allScripts.partition(_.expected(Bounds.Bounded) != Expected.Holds)
    assertEquals(passing.flatMap(_.calls).toSet, blsBuiltins)
    assertEquals(failing.flatMap(_.calls).toSet, blsBuiltins)
  }

  for
    (language, protocols) <- List(
      PlutusLanguage.V1 -> List(10, 11),
      PlutusLanguage.V2 -> List(10, 11),
      PlutusLanguage.V3 -> List(9, 10, 11)
    )
    protocol <- protocols
  do
    test(s"both machines agree in verdict and budget on the BLS scripts, $language at $protocol") {
      val setting = Setting(language, protocol)
      val problems = allScripts.flatMap { script =>
        val request = setting.request(script)
        val (scarab, scalus) = (scarabMachine.evaluate(request), scalusMachine.evaluate(request))
        def problem(what: String): Option[String] =
          Some(s"${script.name}: $what: Scarab $scarab, Scalus $scalus".take(1000))
        if !script.calls.forall(setting.has) then
          if undecoded(scarab) && undecoded(scalus) then None else problem("not refused")
        else
          val expected = script.expected(setting.variant)
          if !scarabFits(expected, scarab) then problem(s"Scarab, not $expected")
          else if !scalusFits(expected, scalus) then problem(s"Scalus, not $expected")
          else if !budgetsFit(expected, scarab.spent, scalus.spent) then problem("budgets")
          else None
      }
      assert(problems.isEmpty, problems.mkString(s"${problems.size}\n", "\n", ""))
    }

  test("the exact budget suffices on both machines, and one unit less of either does not") {
    val setting = Setting(PlutusLanguage.V3, 11)
    allScripts.filter(_.expected(setting.variant) == Expected.Holds).foreach { script =>
      val exact = scarabMachine.evaluate(setting.request(script)).spent
      List(("Scarab", scarabMachine), ("Scalus", scalusMachine)).foreach { (name, machine) =>
        def under(budget: ExUnits): EvalResult = machine.evaluate(setting.request(script, budget))
        assert(under(exact).isSuccess, s"$name, ${script.name}")
        assert(outOfBudget(under(exact.copy(mem = exact.mem - 1))), s"$name memory, ${script.name}")
        assert(
          outOfBudget(under(exact.copy(steps = exact.steps - 1))),
          s"$name steps, ${script.name}"
        )
      }
    }
  }

  test("a script that compares with a wrong constant fails on both machines") {
    val setting = Setting(PlutusLanguage.V3, 11)
    val names = Set("G1 add", "G1 points shared by every operation")
    val wrong = scripts(onG1.copy(three = onG1.five)).filter(script => names(script.name))
    assertEquals(wrong.map(_.name).toSet, names)
    wrong.foreach { script =>
      val request = setting.request(script)
      scarabMachine.evaluate(request) match
        case EvalResult.Failure(
              EvalFailure.Script(
                ScriptFailure.Uplc(EvaluationError.Cek(CekFailure(CekError.ErrorTerm, _)), _)
              ),
              _,
              _
            ) =>
          ()
        case other => fail(s"Scarab gave $other")
      scalusMachine.evaluate(request) match
        case EvalResult.Failure(
              EvalFailure.Script(ScriptFailure.External(ExternalScriptFailure.ExplicitError, _, _)),
              _,
              _
            ) =>
          ()
        case other => fail(s"Scalus gave $other")
    }
  }
