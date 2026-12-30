// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.uplc

import scala.util.Random

/** The applications [[BuiltinTimeMain]] spends a budget on: every builtin with the operands that
  * were looked at for its worst case at protocol 11 (#1403), as programs that end in success.
  *
  * An operand is a constant of the script or a value the script makes of its constants before the
  * loop, so that every program fits a transaction: what the making costs is part of the budget the
  * program spends. Two operands that must be equal are made twice, for an evaluator may answer at
  * once for one object compared with itself.
  */
object BuiltinBudgetShapes:

  /** Whether the loop drops each result or holds all of them until it ends. */
  enum Results:
    case Dropped, Held

  /** One builtin applied to the operands `arguments`, which are terms closed under `bindings` (a
    * name and the term it is bound to, in order). `calls` applications make one turn of the loop:
    * more of them leave less of the budget to the loop's own steps. `words` has the size its name
    * gives each integer of a size, a term closed under `bindings` as an argument is.
    */
  final case class Shape(
      function: DefaultFun,
      operands: String,
      bindings: Vector[(String, String)],
      arguments: Vector[String],
      language: PlutusLanguage = PlutusLanguage.V3,
      calls: Int = 1,
      words: Vector[(String, Int)] = Vector.empty
  ):
    def name: String = function.name + (if operands.isEmpty then "" else s" $operands") +
      (if language == PlutusLanguage.V3 then "" else s" [$language]")

    /** The program that applies the builtin `turns * calls` times, all but its last argument given
      * once before the loop, and returns unit; under `parameters` lambdas, for the arguments the
      * ledger gives a script.
      */
    def program(turns: Long, results: Results, parameters: Int = 0): String =
      val applied = ap(head(function), arguments.init*)
      val step = "[[self self] [[(builtin subtractInteger) n] (con integer 1)]]"
      val next = results match
        case Results.Dropped => step
        // the environment of the pending application holds the turn's results
        case Results.Held => s"[(lam done [(lam kept done) r]) $step]"
      val body =
        (1 to calls).foldLeft(next)((inner, _) => s"[(lam r $inner) [op ${arguments.last}]]")
      val loop =
        "[[(lam f [f f]) (lam self (lam n (force [[[(force (builtin ifThenElse)) " +
          s"[[(builtin equalsInteger) n] (con integer 0)]] (delay (con unit ()))] (delay $body)])))] " +
          s"(con integer $turns)]"
      val whole = (bindings :+ ("op" -> applied)).foldRight(loop) { case ((name, term), inner) =>
        let(name, term)(inner)
      }
      s"(program 1.0.0 ${"(lam argument " * parameters}$whole${")" * parameters})"

    /** For each integer of [[words]], a program that succeeds when it has exactly as many. */
    def sized: Vector[(String, String)] = words.map { (operand, size) =>
      def test(relation: DefaultFun, bound: BigInt)(inner: String): String =
        s"(force [[[(force (builtin ifThenElse)) ${call(relation, operand, int(bound))}] " +
          s"(delay (error))] (delay $inner)])"
      val least = BigInt(1) << (64 * (size - 1))
      // the most an integer has from protocol 11 is less than the last of 4,096 words
      val most = (BigInt(1) << (64 * size).min(262143)) - 1
      val whole = bindings.foldRight(
        test(DefaultFun.LessThanInteger, least)(
          s"(force [[[(force (builtin ifThenElse)) " +
            s"${call(DefaultFun.LessThanEqualsInteger, operand, int(most))}] " +
            "(delay (con unit ()))] (delay (error))])"
        )
      ) { case ((name, term), inner) => let(name, term)(inner) }
      s"$name: $operand" -> s"(program 1.0.0 $whole)"
    }

  private def head(function: DefaultFun): String =
    (0 until function.signature.forces)
      .foldLeft(s"(builtin ${function.name})")((term, _) => s"(force $term)")

  private def let(name: String, value: String)(body: String): String = s"[(lam $name $body) $value]"
  private def ap(f: String, args: String*): String = args.foldLeft(f)((acc, a) => s"[$acc $a]")
  private def call(function: DefaultFun, args: String*): String = ap(head(function), args*)

  // ---- constants ----

  private def random(seed: Int): Random = new Random(1403L * 31 + seed)

  /** A positive integer of exactly `words` 64-bit words. */
  private def number(words: Int, seed: Int): BigInt =
    BigInt(64 * words, random(seed)).setBit(64 * words - 1)

  private def int(n: BigInt): String = s"(con integer $n)"
  private def bool(v: Boolean): String = s"(con bool ${if v then "True" else "False"})"
  private def bs(hex: String): String = s"(con bytestring #$hex)"
  private def hexOf(bytes: Int, seed: Int): String =
    val r = random(seed)
    Vector.fill(bytes)(f"${r.nextInt(256)}%02x").mkString

  /** The most bytes an argument may have from protocol 11 (`CByteString`). */
  private val ByteStringMax = 65536

  // ---- operands that a script makes ----

  /** `name` bound to an integer of `words` words: a constant up to 512 words, else the product of
    * an integer of half as many and its successor, times one of a word where `words` is odd. A made
    * one is some bits short of its last word, to be within what the arithmetic takes from protocol
    * 11 (`CInteger`, 262,143 bits and a sign).
    */
  private def integer(name: String, words: Int, seed: Int): Vector[(String, String)] =
    if words <= 512 then Vector(name -> int(number(words, seed)))
    else made(name, words, seed)

  private def made(name: String, words: Int, seed: Int): Vector[(String, String)] =
    if words <= 512 then Vector(name -> int(number(words, seed) >> 1))
    else if words % 2 == 1 then
      made(s"${name}e", words - 1, seed) :+
        (name -> call(DefaultFun.MultiplyInteger, s"${name}e", int(number(1, seed + 1))))
    else
      made(s"${name}h", words / 2, seed) ++ Vector(
        s"${name}l" -> call(DefaultFun.AddInteger, s"${name}h", int(1)),
        name -> call(DefaultFun.MultiplyInteger, s"${name}h", s"${name}l")
      )

  /** `name` bound to `bytes` bytes (a power of two past 4,096): random up to there, then doubled.
    */
  private def byteString(name: String, bytes: Int, seed: Int): Vector[(String, String)] =
    if bytes <= 4096 then Vector(name -> bs(hexOf(bytes, seed)))
    else doubled(name, bs(hexOf(4096, seed)), bytes / 4096, DefaultFun.AppendByteString)

  private def zeros(name: String, bytes: Int): Vector[(String, String)] =
    if bytes <= 4096 then Vector(name -> call(DefaultFun.ReplicateByte, int(bytes), int(0)))
    else
      doubled(
        name,
        call(DefaultFun.ReplicateByte, int(4096), int(0)),
        bytes / 4096,
        DefaultFun.AppendByteString
      )

  /** `term` appended to itself until it is `times` as long, a power of two. */
  private def doubled(
      name: String,
      term: String,
      times: Int,
      append: DefaultFun
  ): Vector[(String, String)] =
    if times <= 1 then Vector(name -> term)
    else
      doubled(s"${name}h", term, times / 2, append) :+ (name -> call(
        append,
        s"${name}h",
        s"${name}h"
      ))

  /** `chars` characters: one byte each in UTF-8, or three. */
  private def string(name: String, chars: Int, wide: Boolean): Vector[(String, String)] =
    val unit = if wide then "\\8364" else "a"
    val base = chars.min(1024)
    doubled(name, s"(con string \"${unit * base}\")", chars / base, DefaultFun.AppendString)

  private def dataList(n: Int): String =
    s"(con data (List [${Vector.fill(n)("I 0").mkString(", ")}]))"
  private def dataMap(n: Int): String =
    s"(con data (Map [${Vector.fill(n)("(I 0, I 0)").mkString(", ")}]))"
  private def dataNest(depth: Int): String =
    s"(con data (${"List [" * depth}I 0${"]" * depth}))"
  private def listOfData(n: Int): String = call(DefaultFun.UnListData, dataList(n))
  private def pairsOfData(n: Int): String = call(DefaultFun.UnMapData, dataMap(n))
  private def ints(is: Seq[Int]): String = s"(con (list integer) [${is.mkString(", ")}])"

  /** A value of `currencies` by `tokens`, its keys `width` bytes that differ in the last two. */
  private def value(
      currencies: Int,
      tokens: Int,
      width: Int,
      first: Int = 0
  ): String =
    def key(i: Int) = s"B #${"ab" * (width - 2)}${f"$i%04x"}"
    val entries = (first until first + currencies).map(c =>
      s"(${key(c)}, Map [${(0 until tokens).map(t => s"(${key(t)}, I 1)").mkString(", ")}])"
    )
    call(DefaultFun.UnValueData, s"(con data (Map [${entries.mkString(", ")}]))")
  private def keyOf(i: Int, width: Int): String = bs(s"${"ab" * (width - 2)}${f"$i%04x"}")

  private val G1 = bs(
    "97f1d3a73197d7942695638c4fa9ac0fc3688c4f9774b905a14e3a3f171bac586c55e83ff97a1aeffb3af00adb22c6bb"
  )
  private val G2 = bs(
    "93e02b6052719f607dacd3a088274f65596bd0d09920b61ab5da61bbdc7f5049334cf11213945d57e5ac7d055d042b7e" +
      "024aa2b2f08f0a91260805272dc51051c6e47ad4fa403b02b4510b647ae3d1770bac0326a805bbefd48056c8c121bdb8"
  )

  /** The generators and points that are not them. */
  private val points: Vector[(String, String)] = Vector(
    "g1" -> call(DefaultFun.Bls12_381_G1_uncompress, G1),
    "g2" -> call(DefaultFun.Bls12_381_G2_uncompress, G2),
    "p1" -> call(DefaultFun.Bls12_381_G1_add, "g1", "g1"),
    "p2" -> call(DefaultFun.Bls12_381_G2_add, "g2", "g2")
  )
  private val loops: Vector[(String, String)] = points ++ Vector(
    "ml" -> call(DefaultFun.Bls12_381_millerLoop, "g1", "g2"),
    "mk" -> call(DefaultFun.Bls12_381_millerLoop, "g1", "g2")
  )

  /** `n` scalars of 255 bits and `n` points of `group` (its generator times 2, 4, 8 ...). */
  private def sums(n: Int, group: String, from: String, add: DefaultFun): Vector[(String, String)] =
    val scalars = s"(con (list integer) [${(1 to n).map(i => number(4, i) >> 1).mkString(", ")}])"
    val made = (1 to n).toVector.flatMap { i =>
      val before = if i == 1 then from else s"q${i - 1}"
      val rest = if i == 1 then s"(con (list $group) [])" else s"l${i - 1}"
      Vector(s"q$i" -> call(add, before, before), s"l$i" -> call(DefaultFun.MkCons, s"q$i", rest))
    }
    points ++ made :+ ("ks" -> scalars)

  // ---- the shapes ----

  import DefaultFun.*

  private def words(n: Int): String = if n == 1 then "1 word" else s"$n words"

  private def numbers(f: DefaultFun, x: Int, y: Int, calls: Int): Shape =
    Shape(
      f,
      s"${words(x)} by ${words(y)}",
      integer("x", x, 1) ++ integer("y", y, 11),
      Vector("x", "y"),
      calls = calls,
      words = Vector("x" -> x, "y" -> y)
    )

  /** Many calls a turn while the operands are small. */
  private def perTurn(size: Int): Int = if size <= 16 then 16 else if size <= 256 then 4 else 1

  private val arithmetic: Vector[Shape] =
    Vector(AddInteger, SubtractInteger).flatMap(f =>
      Vector(1, 16, 256, 2048, 4096).map(n => numbers(f, n, n, perTurn(n)))
    ) ++
      Vector(EqualsInteger, LessThanInteger, LessThanEqualsInteger).flatMap(f =>
        Vector(1, 256, 4096).map(n =>
          Shape(
            f,
            s"two equal of ${words(n)}",
            integer("x", n, 1) ++ integer("y", n, 1),
            Vector("x", "y"),
            calls = perTurn(n),
            words = Vector("x" -> n, "y" -> n)
          )
        )
      ) ++
      (Vector(1, 2, 4, 8, 16, 32, 39, 40, 64, 128, 256, 512, 1024, 2048, 3000)
        .map(n => n -> n) ++
        Vector(1 -> 16, 1 -> 256, 1 -> 1024, 1 -> 4096, 8 -> 1024, 39 -> 1024, 39 -> 4096) ++
        Vector(40 -> 120, 40 -> 1024, 40 -> 4096, 256 -> 4096, 1024 -> 4096))
        .map((x, y) => numbers(MultiplyInteger, x, y, perTurn(x * y)))

  // among them the longest dividends that `Division` leaves to `BigInteger` for a divisor of one,
  // two and three words
  private val divisions: Vector[Shape] =
    for
      language <- Vector(PlutusLanguage.V3, PlutusLanguage.V2)
      f <- Vector(DivideInteger, QuotientInteger, RemainderInteger, ModInteger)
      (x, y) <- Vector(
        (1, 1),
        (2, 1),
        (16, 1),
        (256, 1),
        (2048, 1),
        (16, 8),
        (32, 16),
        (64, 32),
        (80, 40),
        (128, 64),
        (256, 128),
        (512, 256),
        (1024, 512),
        (2048, 1024),
        (4096, 2048),
        (1024, 8),
        (1024, 16),
        (1024, 39),
        (1024, 40),
        (1024, 80),
        (2048, 8),
        (2048, 20),
        (2048, 40),
        (1024, 4),
        (1024, 1),
        (1537, 2),
        (1026, 3),
        (4096, 1),
        (4096, 2),
        (4096, 3),
        (4096, 4),
        (4096, 8),
        (4096, 16),
        (4096, 40),
        (4096, 128),
        (4096, 129),
        (1024, 960),
        (2048, 2040),
        (4096, 4096),
        (4032, 4096)
      )
    yield numbers(f, x, y, perTurn(x)).copy(language = language)

  /** What a quotient is made of, for which `BigInteger` divides in less time than its length says.
    */
  private enum Quotient(val name: String):
    case Zeros extends Quotient("zeros but for its first digit and last")
    case Halves extends Quotient("digits of 32 bits")
    case Ones extends Quotient("ones")

  /** Exact divisions by a divisor of `divisor` words, of a dividend with `more` words more: 256 or
    * fewer, times a power of two. The quotient has as many, but one more where it is zeros between
    * two digits of one, the first of them on top of the others.
    */
  private def structured(f: DefaultFun, q: Quotient, divisor: Int, more: Int): Shape =
    val base = more.min(256)
    val power = BigInt(1) << (64 * base)
    val doublings = Iterator.iterate(base)(_ * 2).takeWhile(_ < more).size
    // `power` squared again and again, the first `count` of them
    def powers(count: Int) = (0 until count).toVector.map(i =>
      s"b$i" -> (if i == 0 then int(power) else call(MultiplyInteger, s"b${i - 1}", s"b${i - 1}"))
    )
    // `unit` beside itself until it has all the words, from the powers below the last
    def repeated(unit: BigInt) = powers(doublings) ++ (0 to doublings).map(i =>
      s"q$i" -> (if i == 0 then int(unit)
                 else
                   call(
                     AddInteger,
                     s"q${i - 1}",
                     call(MultiplyInteger, s"q${i - 1}", s"b${i - 1}")
                   ))
    )
    // only what the quotient is made from, as the rest would take from the divisions' budget
    val (made, whole, length) = q match
      case Quotient.Zeros =>
        (powers(doublings + 1), call(AddInteger, s"b$doublings", int(1)), more + 1)
      case Quotient.Halves =>
        val digits = (power - 1) / ((BigInt(1) << 64) - 1) * BigInt(0x9e3779b9L)
        (repeated(digits), s"q$doublings", more)
      case Quotient.Ones => (repeated(power - 1), s"q$doublings", more)
    Shape(
      f,
      s"by ${words(divisor)}, a quotient of ${words(length)}, ${q.name}",
      made ++ integer("y", divisor, 11) :+
        ("x" -> call(MultiplyInteger, "y", whole)),
      Vector("x", "y"),
      calls = perTurn(divisor + more),
      words = Vector("x" -> (divisor + more), "y" -> divisor, whole -> length)
    )

  private val structuredDivisions: Vector[Shape] =
    for
      language <- Vector(PlutusLanguage.V3, PlutusLanguage.V2)
      f <- Vector(DivideInteger, ModInteger)
      (divisor, more) <- Vector(
        (1, 1024),
        (1, 2048),
        (2, 2048),
        (8, 2048),
        (32, 96),
        (32, 2048),
        (64, 2048),
        (128, 96),
        (128, 2048)
      )
      q <- Quotient.values.toVector
    yield structured(f, q, divisor, more).copy(language = language)

  private val exponentiation: Vector[Shape] =
    def shape(b: Int, e: Int, m: Int, even: Boolean, negative: Boolean): Shape =
      // no operand may have more than 8,191 bits
      def bounded(n: BigInt): BigInt = n >> (n.bitLength - 8190).max(0)
      val modulus = bounded(number(m, 3))
      // a negative exponent needs a base with an inverse
      val m0 = if even then modulus.clearBit(0) else modulus.setBit(0)
      val (base, mod) =
        if negative then
          val x = bounded(number(b, 1))
          val coprime = Iterator.iterate(x)(_ + 1).dropWhile(_.gcd(m0) != 1).next()
          (coprime, m0)
        else (bounded(number(b, 1)), m0)
      val exponent = bounded(number(e, 2))
      Shape(
        ExpModInteger,
        s"${words(e)}${if negative then ", negative," else ""} modulo ${words(m)}" +
          (if even then ", even" else ""),
        Vector(
          "x" -> int(base),
          "e" -> int(if negative then -exponent else exponent),
          "m" -> int(mod)
        ),
        Vector("x", "e", "m"),
        calls = if m * e <= 16 then 8 else 1
      )
    val one = Vector(1, 2, 4, 8, 16, 32, 64, 128)
    one.map(m => shape(m, 1, m, even = false, negative = false)) ++
      one.map(m => shape(m, 1, m, even = true, negative = false)) ++
      one.map(m => shape(m, 1, m, even = false, negative = true)) ++
      Vector(4, 16, 32, 48).map(m => shape(m, m, m, even = false, negative = false)) ++
      Vector(4, 16, 32, 48).map(m => shape(m, m, m, even = true, negative = false)) :+
      shape(1, 128, 1, even = false, negative = false)

  private val conversions: Vector[Shape] =
    (for
      big <- Vector(true, false)
      order = if big then "big-endian" else "little-endian"
      n <- Vector(1, 8, 64, 256, 1024)
    yield Shape(
      IntegerToByteString,
      s"${words(n)}, $order",
      integer("x", n, 1),
      Vector(bool(big), int(0), "x"),
      calls = perTurn(n),
      words = Vector("x" -> n)
    )) ++ Vector(true, false).map(big =>
      Shape(
        IntegerToByteString,
        s"1 word padded to 8,192 bytes, ${if big then "big" else "little"}-endian",
        integer("x", 1, 1),
        Vector(bool(big), int(8192), "x")
      )
    ) ++ (for
      big <- Vector(true, false)
      n <- Vector(8, 64, 512, 4096, 32768)
    yield Shape(
      ByteStringToInteger,
      s"$n bytes, ${if big then "big" else "little"}-endian",
      byteString("x", n, 1),
      Vector(bool(big), "x"),
      calls = perTurn(n / 8)
    ))

  private def oneString(f: DefaultFun, n: Int, more: Vector[String] = Vector.empty): Shape =
    Shape(
      f,
      s"$n bytes",
      byteString("x", n, 1),
      "x" +: more,
      calls = perTurn(n / 8)
    )

  private val byteStrings: Vector[Shape] =
    Vector(8, 1024, ByteStringMax).flatMap(n =>
      Vector(
        Shape(
          AppendByteString,
          s"$n bytes and as many",
          byteString("x", n, 1) ++ byteString("y", n, 2),
          Vector("x", "y"),
          calls = perTurn(n / 8)
        ),
        Shape(ConsByteString, s"onto $n bytes", byteString("x", n, 1), Vector(int(7), "x")),
        Shape(
          SliceByteString,
          s"all but one of $n bytes",
          byteString("x", n, 1),
          Vector(int(1), int(n), "x"),
          calls = 16
        ),
        oneString(LengthOfByteString, n).copy(calls = 16),
        oneString(IndexByteString, n, Vector(int(n - 1))).copy(calls = 16)
      ) ++ Vector(EqualsByteString, LessThanByteString, LessThanEqualsByteString).map(f =>
        Shape(
          f,
          s"two equal of $n bytes",
          byteString("x", n, 1) ++ byteString("y", n, 1),
          Vector("x", "y"),
          calls = perTurn(n / 8)
        )
      )
    )

  private val hashes: Vector[Shape] =
    for
      f <- Vector(Sha2_256, Sha3_256, Blake2b_256, Blake2b_224, Keccak_256, Ripemd_160)
      n <- Vector(0, 32, 136, 8192, ByteStringMax)
    yield oneString(f, n).copy(calls = if n <= 136 then 8 else 1)

  // RFC 8032 section 7.1 test 1; the ECDSA and Schnorr vectors are plutus's conformance vectors 01
  private val signatures: Vector[Shape] =
    val ed25519 = Vector(
      bs("d75a980182b10ab7d54bfed3c964073a0ee172f3daa62325af021a68f707511a"),
      bs(
        "e5564300c360ac729086e2cc806e828a84877f1eb8e5d974d873e065224901555fb8821590a33bacc61e39701cf9b46b" +
          "d25bf5f0595bbe24655141438e7a100b"
      )
    )
    val schnorr = Vector(
      bs("dff1d77f2a671c5f36183726db2341be58feae1da2deced843240f7b502ba659"),
      bs(
        "6896bd60eeae296db48a229ff71dfe071bde413e6d43f917dc8dcf8c78de33418906d11ac976abccb20b091292bff4ea" +
          "897efcb639ea871cfa95f6de339e4b0a"
      )
    )
    Vector(
      Shape(
        VerifyEcdsaSecp256k1Signature,
        "valid",
        Vector("h" -> call(Sha2_256, bs(""))),
        Vector(
          bs("032e433589dce61863199171f4d1e3fa946a5832621fcd29559940a0950f96fb6f"),
          "h",
          bs(
            "4941155e2303988a1be97a021fbaf9fe6064d05ea694bc5e89328f297154e5c63a2f3e7b5f509294a4c2e22feb697a16" +
              "b792fabfebe9d0f38403b1c929836b5a"
          )
        )
      ),
      Shape(
        VerifySchnorrSecp256k1Signature,
        "valid, 32 bytes",
        Vector.empty,
        Vector(
          schnorr.head,
          bs("243f6a8885a308d313198a2e03707344a4093822299f31d0082efa98ec4e6c89"),
          schnorr.last
        )
      ),
      Shape(
        VerifyEd25519Signature,
        "valid, 0 bytes",
        Vector.empty,
        Vector(ed25519.head, bs(""), ed25519.last)
      )
    ) ++ Vector(ByteStringMax).flatMap(n =>
      Vector(
        Shape(
          VerifySchnorrSecp256k1Signature,
          s"not valid, $n bytes",
          byteString("x", n, 1),
          Vector(schnorr.head, "x", schnorr.last)
        ),
        Shape(
          VerifyEd25519Signature,
          s"not valid, $n bytes",
          byteString("x", n, 1),
          Vector(ed25519.head, "x", ed25519.last)
        )
      )
    )

  private val strings: Vector[Shape] =
    for
      wide <- Vector(false, true)
      width = if wide then "three-byte" else "one-byte"
      // `decodeUtf8` takes no more bytes than [[ByteStringMax]]
      n <- Vector(1, 1024, if wide then 16384 else 65536)
      x = string("x", n, wide)
      few = perTurn(n)
      shape <- Vector(
        Shape(AppendString, s"$n $width characters and as many", x, Vector("x", "x"), calls = few),
        Shape(
          EqualsString,
          s"two equal of $n $width characters",
          x ++ string("y", n, wide),
          Vector("x", "y"),
          calls = few
        ),
        Shape(EncodeUtf8, s"$n $width characters", x, Vector("x"), calls = few),
        Shape(
          DecodeUtf8,
          s"$n $width characters",
          x :+ ("b" -> call(EncodeUtf8, "x")),
          Vector("b"),
          calls = few
        ),
        Shape(Trace, s"$n $width characters", x, Vector("x", "(con unit ())"), calls = 16)
      )
    yield shape

  private val control: Vector[Shape] =
    val unit = "(con unit ())"
    val pair = Vector("x" -> "(con (pair data data) (I 0, I 0))")
    Vector(
      Shape(IfThenElse, "", Vector.empty, Vector(bool(true), unit, unit)),
      Shape(ChooseUnit, "", Vector.empty, Vector(unit, unit)),
      Shape(FstPair, "", pair, Vector("x")),
      Shape(SndPair, "", pair, Vector("x"))
    ).map(_.copy(calls = 16))

  private val lists: Vector[Shape] =
    val unit = "(con unit ())"
    Vector(1, 4000).flatMap { n =>
      val x = Vector("x" -> listOfData(n))
      val is = Vector("x" -> ints(0 until n.min(2000)))
      Vector(
        Shape(ChooseList, s"$n items", x, Vector("x", unit, unit)),
        Shape(MkCons, s"onto $n items", x, Vector("(con data (I 0))", "x")),
        Shape(HeadList, s"$n items", x, Vector("x")),
        Shape(TailList, s"$n items", x, Vector("x")),
        Shape(TailList, s"${n.min(2000)} integers", is, Vector("x")),
        Shape(NullList, s"$n items", x, Vector("x")),
        Shape(DropList, s"${n / 2} of $n items", x, Vector(int(n / 2), "x"))
      ).map(_.copy(calls = 16))
    }

  private val data: Vector[Shape] =
    val unit = "(con unit ())"
    val n = 4000
    Vector(
      Shape(ChooseData, "", Vector.empty, Vector("(con data (I 0))", unit, unit, unit, unit, unit)),
      Shape(ConstrData, s"$n fields", Vector("x" -> listOfData(n)), Vector(int(0), "x")),
      Shape(MapData, s"$n entries", Vector("x" -> pairsOfData(n)), Vector("x")),
      Shape(ListData, s"$n items", Vector("x" -> listOfData(n)), Vector("x")),
      Shape(IData, "", Vector.empty, Vector(int(0))),
      Shape(BData, "", Vector.empty, Vector(bs("00"))),
      Shape(UnConstrData, "", Vector("x" -> "(con data (Constr 0 [I 0, I 0]))"), Vector("x")),
      Shape(UnMapData, s"$n entries", Vector("x" -> dataMap(n)), Vector("x")),
      Shape(UnListData, s"$n items", Vector("x" -> dataList(n)), Vector("x")),
      Shape(UnIData, "", Vector("x" -> "(con data (I 0))"), Vector("x")),
      Shape(UnBData, "", Vector("x" -> "(con data (B #00))"), Vector("x")),
      Shape(MkPairData, "", Vector.empty, Vector("(con data (I 0))", "(con data (I 0))")),
      Shape(MkNilData, "", Vector.empty, Vector(unit)),
      Shape(MkNilPairData, "", Vector.empty, Vector(unit))
    ).map(_.copy(calls = 16)) ++
      Vector(
        "I 0" -> "(con data (I 0))",
        "a list of 4,000 I 0" -> dataList(4000),
        "a map of 2,000 I 0" -> dataMap(2000),
        "2,000 nested lists" -> dataNest(2000)
      ).flatMap((label, term) =>
        Vector(
          Shape(
            EqualsData,
            s"two equal, $label",
            Vector("x" -> term, "y" -> term),
            Vector("x", "y")
          ),
          Shape(SerialiseData, label, Vector("x" -> term), Vector("x"))
        )
      ) ++ Vector(
        Shape(
          EqualsData,
          "a map of 4,000 and I",
          Vector("x" -> dataMap(4000)),
          Vector("x", "(con data (I 9))")
        ),
        Shape(
          EqualsData,
          "two equal B of 65,536 bytes",
          (byteString("a", 65536, 1) :+ ("x" -> call(BData, "a"))) ++
            (byteString("b", 65536, 1) :+ ("y" -> call(BData, "b"))),
          Vector("x", "y")
        ),
        Shape(
          SerialiseData,
          "B of 65,536 bytes",
          byteString("a", 65536, 1) :+ ("x" -> call(BData, "a")),
          Vector("x")
        ),
        Shape(
          SerialiseData,
          "I of 2,048 words",
          integer("a", 2048, 1) :+ ("x" -> call(IData, "a")),
          Vector("x")
        )
      )

  private val bls: Vector[Shape] =
    val scalar = int(number(4, 1) >> 1)
    // the most a scalar may be (`scalarMulE`): 4,096 bits
    val wide = int((BigInt(1) << 4095) - 1)
    Vector(
      Shape(Bls12_381_G1_add, "", points, Vector("g1", "p1")),
      Shape(Bls12_381_G1_neg, "", points, Vector("p1")),
      Shape(
        Bls12_381_G1_equal,
        "",
        points :+ ("q1" -> call(Bls12_381_G1_add, "g1", "g1")),
        Vector("p1", "q1")
      ),
      Shape(Bls12_381_G1_compress, "", points, Vector("p1")),
      Shape(Bls12_381_G1_uncompress, "", Vector.empty, Vector(G1)),
      Shape(Bls12_381_G1_scalarMul, "255 bits", points, Vector(scalar, "p1")),
      Shape(Bls12_381_G1_scalarMul, "4,095 bits", points, Vector(wide, "p1")),
      Shape(Bls12_381_G1_hashToGroup, "1 byte", Vector.empty, Vector(bs("00"), bs("00"))),
      Shape(
        Bls12_381_G1_hashToGroup,
        "1 byte, a tag of 255 bytes",
        Vector.empty,
        Vector(bs("00"), bs("00" * 255))
      ),
      Shape(
        Bls12_381_G1_hashToGroup,
        "65,536 bytes",
        byteString("x", 65536, 1),
        Vector("x", bs("00"))
      ),
      Shape(Bls12_381_G2_add, "", points, Vector("g2", "p2")),
      Shape(Bls12_381_G2_neg, "", points, Vector("p2")),
      Shape(
        Bls12_381_G2_equal,
        "",
        points :+ ("q2" -> call(Bls12_381_G2_add, "g2", "g2")),
        Vector("p2", "q2")
      ),
      Shape(Bls12_381_G2_compress, "", points, Vector("p2")),
      Shape(Bls12_381_G2_uncompress, "", Vector.empty, Vector(G2)),
      Shape(Bls12_381_G2_scalarMul, "255 bits", points, Vector(scalar, "p2")),
      Shape(Bls12_381_G2_scalarMul, "4,095 bits", points, Vector(wide, "p2")),
      Shape(Bls12_381_G2_hashToGroup, "1 byte", Vector.empty, Vector(bs("00"), bs("00"))),
      Shape(
        Bls12_381_G2_hashToGroup,
        "1 byte, a tag of 255 bytes",
        Vector.empty,
        Vector(bs("00"), bs("00" * 255))
      ),
      Shape(
        Bls12_381_G2_hashToGroup,
        "65,536 bytes",
        byteString("x", 65536, 1),
        Vector("x", bs("00"))
      ),
      Shape(Bls12_381_millerLoop, "", points, Vector("p1", "p2")),
      Shape(Bls12_381_mulMlResult, "", loops, Vector("ml", "mk")),
      Shape(Bls12_381_finalVerify, "", loops, Vector("ml", "mk"))
    ) ++ Vector(1, 16, 128).flatMap(n =>
      Vector(
        Shape(
          Bls12_381_G1_multiScalarMul,
          s"$n points",
          sums(n, "bls12_381_G1_element", "g1", Bls12_381_G1_add),
          Vector("ks", s"l$n")
        ),
        Shape(
          Bls12_381_G2_multiScalarMul,
          s"$n points",
          sums(n, "bls12_381_G2_element", "g2", Bls12_381_G2_add),
          Vector("ks", s"l$n")
        )
      )
    )

  private val bits: Vector[Shape] =
    Vector(8, 1024, ByteStringMax).flatMap { n =>
      val two = byteString("x", n, 1) ++ byteString("y", n, 2)
      val few = perTurn(n / 8)
      Vector(AndByteString, OrByteString, XorByteString).map(f =>
        Shape(f, s"$n bytes and as many", two, Vector(bool(true), "x", "y"), calls = few)
      ) ++ Vector(
        oneString(ComplementByteString, n),
        oneString(ReadBit, n, Vector(int(8L * n - 1))).copy(calls = 16),
        oneString(ShiftByteString, n, Vector(int(1))),
        oneString(ShiftByteString, n, Vector(int(-1)))
          .copy(operands = s"$n bytes, towards lower bits"),
        oneString(RotateByteString, n, Vector(int(1))),
        oneString(CountSetBits, n),
        oneString(FindFirstSetBit, n),
        Shape(FindFirstSetBit, s"$n zero bytes", zeros("x", n), Vector("x"), calls = few)
      )
    } ++ Vector(0, 1, 100, 2000).map(k =>
      Shape(
        WriteBits,
        s"4,096 bytes, $k indices",
        byteString("x", 4096, 1),
        Vector("x", ints((0 until k).map(_ * 16)), bool(true)),
        calls = if k == 0 then 16 else 1
      )
    ) ++ Vector(1, 8192).map(n =>
      Shape(
        ReplicateByte,
        s"$n bytes",
        Vector.empty,
        Vector(int(n), int(1)),
        calls = perTurn(n / 8)
      )
    )

  private val arrays: Vector[Shape] =
    val array = Vector("a" -> call(ListToArray, listOfData(4000)))
    Vector(1, 4000).map(n =>
      Shape(ListToArray, s"$n items", Vector("x" -> listOfData(n)), Vector("x"), calls = perTurn(n))
    ) ++ Vector(
      Shape(LengthOfArray, "4000 items", array, Vector("a"), calls = 16),
      Shape(IndexArray, "4000 items", array, Vector("a", int(3999)), calls = 16)
    )

  private val values: Vector[Shape] =
    Vector((1, 1, 2), (1, 2000, 2), (1000, 1, 2), (30, 30, 2), (1, 300, 32), (150, 1, 32)).flatMap {
      (c, t, w) =>
        val label = s"$c x $t entries, $w-byte keys"
        val v = value(c, t, w)
        val x = Vector("x" -> v)
        val few = if c * t == 1 then 8 else 1
        Vector(
          Shape(
            InsertCoin,
            label,
            x,
            Vector(keyOf(c - 1, w), keyOf(t - 1, w), int(5), "x"),
            calls = 8
          ),
          Shape(LookupCoin, label, x, Vector(keyOf(c - 1, w), keyOf(t - 1, w), "x"), calls = 8),
          Shape(
            ValueContains,
            s"two equal, $label",
            x :+ ("y" -> call(ScaleValue, int(1), "x")),
            Vector("x", "y"),
            calls = few
          ),
          Shape(ValueData, label, x, Vector("x"), calls = few),
          Shape(UnValueData, label, x :+ ("d" -> call(ValueData, "x")), Vector("d"), calls = few),
          Shape(ScaleValue, label, x, Vector(int(3), "x"), calls = few),
          Shape(
            UnionValue,
            s"two equal, $label",
            x :+ ("y" -> call(ScaleValue, int(1), "x")),
            Vector("x", "y"),
            calls = few
          )
        )
    }

  /** Every shape. */
  lazy val all: Vector[Shape] =
    arithmetic ++ divisions ++ structuredDivisions ++ exponentiation ++ conversions ++ byteStrings ++ hashes ++ signatures ++
      strings ++ control ++ lists ++ data ++ bls ++ bits ++ arrays ++ values

  /** The builtins no program of the release the mainnet builds link may name, at any protocol:
    * batch 7, which 1.73.0.0 makes available ([[PlutusRelease.Plutus1_73]]).
    */
  val unavailable: Set[DefaultFun] =
    Set(MultiIndexArray, Policies, AssetCount, KeepPolicies, DropPolicies)

  /** The other builtins no shape applies: none. */
  def missing: Set[DefaultFun] = DefaultFun.values.toSet -- unavailable -- all.map(_.function)
