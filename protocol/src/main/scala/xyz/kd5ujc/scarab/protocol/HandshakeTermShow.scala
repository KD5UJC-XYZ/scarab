// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.protocol

import cats.Eval
import cats.syntax.all.*
import xyz.kd5ujc.scarab.codec.{Bytes, HaskellShow}

import Handshake.Term

/** `show` of a handshake's version data as the reference's refusal text prints it: cborg's `Term`
  * with its derived `Show` (cborg 0.2 `Codec/CBOR/Term.hs`: `TInt`, `TInteger`, `TBytes`,
  * `TBytesI`, `TString`, `TStringI`, `TList`, `TListI`, `TMap`, `TMapI`, `TTagged`, `TBool`,
  * `TNull`, `TSimple`, `THalf`, `TFloat`, `TDouble`), an integer that fits an `Int` as `TInt` and
  * any other, a bignum's tag included, as `TInteger`, as `decodeTerm` reads them; strings and bytes
  * as ghc shows them ([[HaskellShow]]), and floating point numbers as `showFloat` does
  * (`formatRealFloat FFGeneric`, ghc-internal `GHC/Internal/Float.hs`).
  */
private[protocol] object HandshakeTermShow:
  private val IntMin = BigInt(Long.MinValue)
  private val IntMax = BigInt(Long.MaxValue)

  /** Whether `n` is an `Int` (64 bits), which cborg reads as `TInt`. */
  def isInt(n: BigInt): Boolean = n >= IntMin && n <= IntMax

  /** `show` of a term. Stack safe: a term nests as deep as its message is long. */
  def term(t: Term): String = shows(0, t).value

  /** `show` of a list of terms. */
  def list(ts: Vector[Term]): String = listed(ts).value

  private def listed(ts: Vector[Term]): Eval[String] =
    ts.traverse(t => Eval.defer(shows(0, t))).map(_.mkString("[", ",", "]"))

  private def paren(p: Int, s: String): String = if p > 10 then s"($s)" else s

  /** `showsPrec 11` of a number: negative ones in parentheses. */
  private def arg(s: String): String = if s.startsWith("-") then s"($s)" else s

  private def unsigned(bytes: Bytes): BigInt = BigInt(1, bytes.toArray)

  private def shows(p: Int, t: Term): Eval[String] = t match
    case Term.Integer(n) =>
      Eval.now(paren(p, s"${if isInt(n) then "TInt" else "TInteger"} ${arg(n.toString)}"))
    case Term.Tag(tag, Term.ByteString(b)) if tag == 2 =>
      Eval.now(paren(p, s"TInteger ${unsigned(b)}"))
    case Term.Tag(tag, Term.ByteString(b)) if tag == 3 =>
      Eval.now(paren(p, s"TInteger ${arg((-1 - unsigned(b)).toString)}"))
    case Term.Bool(b) => Eval.now(paren(p, s"TBool ${if b then "True" else "False"}"))
    case Term.Arr(vs, definite) =>
      listed(vs).map(l => paren(p, s"${if definite then "TList" else "TListI"} $l"))
    case Term.Map(kvs, definite) =>
      kvs
        .traverse((k, v) =>
          (Eval.defer(shows(0, k)), Eval.defer(shows(0, v))).mapN((a, b) => s"($a,$b)")
        )
        .map(es =>
          paren(p, s"${if definite then "TMap" else "TMapI"} ${es.mkString("[", ",", "]")}")
        )
    case Term.Text(s)        => Eval.now(paren(p, s"TString ${HaskellShow.text(s)}"))
    case Term.TextChunks(cs) => Eval.now(paren(p, s"TStringI ${HaskellShow.text(cs.mkString)}"))
    case Term.ByteString(b)  => Eval.now(paren(p, s"TBytes ${HaskellShow.bytes(b)}"))
    case Term.ByteChunks(cs) =>
      Eval.now(paren(p, s"TBytesI ${HaskellShow.bytes(cs.foldLeft(Bytes.empty)(_ ++ _))}"))
    case Term.Tag(tag, value) =>
      Eval.defer(shows(11, value)).map(v => paren(p, s"TTagged $tag $v"))
    case Term.Simple(22) => Eval.now("TNull")
    case Term.Simple(n)  => Eval.now(paren(p, s"TSimple $n"))
    case Term.FloatBits(2, bits) =>
      Eval.now(paren(p, s"THalf ${arg(float(half(bits.toInt)))}"))
    case Term.FloatBits(4, bits) =>
      Eval.now(paren(p, s"TFloat ${arg(float(java.lang.Float.intBitsToFloat(bits.toInt)))}"))
    case Term.FloatBits(_, bits) =>
      Eval.now(
        paren(p, s"TDouble ${arg(double(java.lang.Double.longBitsToDouble(bits.toLong)))}")
      )

  /** A half-precision number as the `Float` cborg reads it into. */
  private def half(bits: Int): Float =
    val sign = if (bits & 0x8000) != 0 then -1f else 1f
    val exponent = (bits >>> 10) & 0x1f
    val mantissa = bits & 0x3ff
    if exponent == 0 then sign * mantissa * Math.pow(2, -24).toFloat
    else if exponent == 31 then if mantissa == 0 then sign * Float.PositiveInfinity else Float.NaN
    else sign * (1f + mantissa / 1024f) * Math.pow(2, exponent - 15).toFloat

  private def float(x: Float): String =
    if x.isNaN then "NaN"
    else if x.isInfinite then if x > 0 then "Infinity" else "-Infinity"
    else if x < 0 || (x == 0 && 1 / x < 0) then "-" + float(-x)
    else generic(digits(new java.math.BigDecimal(x.toDouble), _.floatValue == x))

  private def double(x: Double): String =
    if x.isNaN then "NaN"
    else if x.isInfinite then if x > 0 then "Infinity" else "-Infinity"
    else if x < 0 || (x == 0 && 1 / x < 0) then "-" + double(-x)
    else generic(digits(new java.math.BigDecimal(x), _.doubleValue == x))

  /** `floatToDigits 10` of a non-negative number whose exact value is `exact`: the fewest
    * significant digits that read back as it (`readsBack`), the nearest such decimal to it, as
    * Burger and Dybvig's free-format algorithm gives them, found by rounding the exact value to one
    * digit more at a time. Zero is the digit 0.
    */
  private def digits(
      exact: java.math.BigDecimal,
      readsBack: java.math.BigDecimal => Boolean
  ): java.math.BigDecimal =
    if exact.signum == 0 then java.math.BigDecimal.ZERO
    else
      LazyList
        .from(1)
        .map(n => exact.round(new java.math.MathContext(n, java.math.RoundingMode.HALF_EVEN)))
        .find(readsBack)
        .getOrElse(exact)

  /** `formatRealFloat FFGeneric Nothing` of a non-negative number from its `floatToDigits`: fixed
    * notation where the decimal exponent `e` (the number being `0.d1d2... * 10^e`) is from 0 to 7,
    * else exponent notation.
    */
  private def generic(shortest: java.math.BigDecimal): String =
    val d = shortest.stripTrailingZeros
    val digits = d.unscaledValue.toString
    if d.unscaledValue.signum == 0 then "0.0"
    else
      val e = digits.length - d.scale
      if e < 0 || e > 7 then
        val rest = if digits.length == 1 then "0" else digits.drop(1)
        s"${digits.head}.${rest}e${e - 1}"
      else if e == 0 then s"0.$digits"
      else if digits.length <= e then digits + "0" * (e - digits.length) + ".0"
      else s"${digits.take(e)}.${digits.drop(e)}"
