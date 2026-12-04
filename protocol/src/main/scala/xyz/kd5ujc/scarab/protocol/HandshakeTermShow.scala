// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.protocol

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

  /** `show` of a term. */
  def term(t: Term): String = shows(0, t)

  /** `show` of a list of terms. */
  def list(ts: Vector[Term]): String = ts.map(term).mkString("[", ",", "]")

  private def paren(p: Int, s: String): String = if p > 10 then s"($s)" else s

  /** `showsPrec 11` of a number: negative ones in parentheses. */
  private def arg(s: String): String = if s.startsWith("-") then s"($s)" else s

  private def unsigned(bytes: Bytes): BigInt = BigInt(1, bytes.toArray)

  private def shows(p: Int, t: Term): String = t match
    case Term.Integer(n) =>
      paren(p, s"${if isInt(n) then "TInt" else "TInteger"} ${arg(n.toString)}")
    case Term.Tag(tag, Term.ByteString(b)) if tag == 2 => paren(p, s"TInteger ${unsigned(b)}")
    case Term.Tag(tag, Term.ByteString(b)) if tag == 3 =>
      paren(p, s"TInteger ${arg((-1 - unsigned(b)).toString)}")
    case Term.Bool(b)        => paren(p, s"TBool ${if b then "True" else "False"}")
    case Term.Arr(vs, true)  => paren(p, s"TList ${list(vs)}")
    case Term.Arr(vs, false) => paren(p, s"TListI ${list(vs)}")
    case Term.Map(kvs, definite) =>
      val entries = kvs.map((k, v) => s"(${term(k)},${term(v)})").mkString("[", ",", "]")
      paren(p, s"${if definite then "TMap" else "TMapI"} $entries")
    case Term.Text(s)        => paren(p, s"TString ${HaskellShow.text(s)}")
    case Term.TextChunks(cs) => paren(p, s"TStringI ${HaskellShow.text(cs.mkString)}")
    case Term.ByteString(b)  => paren(p, s"TBytes ${HaskellShow.bytes(b)}")
    case Term.ByteChunks(cs) =>
      paren(p, s"TBytesI ${HaskellShow.bytes(cs.foldLeft(Bytes.empty)(_ ++ _))}")
    case Term.Tag(tag, value)    => paren(p, s"TTagged $tag ${shows(11, value)}")
    case Term.Simple(22)         => "TNull"
    case Term.Simple(n)          => paren(p, s"TSimple $n")
    case Term.FloatBits(2, bits) => paren(p, s"THalf ${arg(float(half(bits.toInt)))}")
    case Term.FloatBits(4, bits) =>
      paren(p, s"TFloat ${arg(float(java.lang.Float.intBitsToFloat(bits.toInt)))}")
    case Term.FloatBits(_, bits) =>
      paren(p, s"TDouble ${arg(double(java.lang.Double.longBitsToDouble(bits.toLong)))}")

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
    else if x < 0 || (x == 0 && 1 / x < 0) then "-" + generic(java.lang.Float.toString(-x))
    else generic(java.lang.Float.toString(x))

  private def double(x: Double): String =
    if x.isNaN then "NaN"
    else if x.isInfinite then if x > 0 then "Infinity" else "-Infinity"
    else if x < 0 || (x == 0 && 1 / x < 0) then "-" + generic(java.lang.Double.toString(-x))
    else generic(java.lang.Double.toString(x))

  /** `formatRealFloat FFGeneric Nothing` of a non-negative number from the JDK's shortest decimal
    * of it, which are the digits `floatToDigits` gives: fixed notation where the decimal exponent
    * `e` (the number being `0.d1d2... * 10^e`) is from 0 to 7, else exponent notation.
    */
  private def generic(shortest: String): String =
    val d = BigDecimal(shortest).bigDecimal.stripTrailingZeros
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
