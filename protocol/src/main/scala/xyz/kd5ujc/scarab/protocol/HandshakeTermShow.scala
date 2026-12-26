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

  /** The chunks of an indefinite byte string as one, copied once into one array, so that a string
    * split into many small chunks costs time linear in its bytes.
    */
  private def joined(chunks: Vector[Bytes]): Bytes =
    Bytes.wrap(Array.concat(chunks.map(_.toArray)*))

  /** Whether `n` is an `Int` (64 bits), which cborg reads as `TInt`. */
  def isInt(n: BigInt): Boolean = n >= IntMin && n <= IntMax

  /** `show` of a term. Stack safe and in time linear in what it writes: a term nests as deep as its
    * message is long, so its pieces are laid out from a work list, each written once.
    */
  def term(t: Term): String = rendered(List(Piece.Show(0, t)))

  /** The derived `show` of `NodeToNodeVersionData` and of `NodeToClientVersionData`
    * (ouroboros-network e1d9cb90
    * `cardano-diffusion/api/lib/Cardano/Network/NodeToNode/Version.hs:122-129` and
    * `NodeToClient/Version.hs:120-124`); a magic shows as its constructor and number (`Quiet`,
    * `ouroboros-network/api/lib/Ouroboros/Network/Magic.hs:16-18`).
    */
  def nodeToNode(data: Handshake.Data): String =
    val mode =
      if data.initiatorOnly then "InitiatorOnlyDiffusionMode"
      else "InitiatorAndResponderDiffusionMode"
    val sharing = if data.peerSharing then "PeerSharingEnabled" else "PeerSharingDisabled"
    val peras = if data.peras then "PerasSupported" else "PerasUnsupported"
    s"NodeToNodeVersionData {networkMagic = NetworkMagic ${data.magic}, diffusionMode = $mode, " +
      s"peerSharing = $sharing, query = ${boolean(data.query)}, perasSupport = $peras}"
  def nodeToClient(data: Handshake.Data): String =
    s"NodeToClientVersionData {networkMagic = NetworkMagic ${data.magic}, " +
      s"query = ${boolean(data.query)}}"
  private def boolean(b: Boolean): String = if b then "True" else "False"

  /** `show` of a list of terms. */
  def list(ts: Vector[Term]): String = rendered(listed(ts))

  /** What is left to write: text as it is, or a term at a precedence. */
  private enum Piece:
    case Text(text: String)
    case Show(precedence: Int, term: Term)

  private def rendered(pieces: List[Piece]): String =
    @scala.annotation.tailrec
    def go(todo: List[Piece], written: List[String]): List[String] = todo match
      case Nil                      => written
      case Piece.Text(text) :: rest => go(rest, text :: written)
      case Piece.Show(p, t) :: rest => go(shows(p, t) ::: rest, written)
    go(pieces, Nil).reverse.mkString

  private def listed(ts: Vector[Term]): List[Piece] =
    Piece.Text("[") :: ts.toList.zipWithIndex.flatMap((t, i) =>
      if i == 0 then List(Piece.Show(0, t)) else List(Piece.Text(","), Piece.Show(0, t))
    ) ::: List(Piece.Text("]"))

  private def paren(p: Int, s: String): String = if p > 10 then s"($s)" else s

  /** A constructor applied to `inner` at precedence `p`: in parentheses above 10. */
  private def applied(p: Int, constructor: String, inner: List[Piece]): List[Piece] =
    if p > 10 then (Piece.Text(s"($constructor ") :: inner) ::: List(Piece.Text(")"))
    else Piece.Text(s"$constructor ") :: inner

  /** `showsPrec 11` of a number: negative ones in parentheses. */
  private def arg(s: String): String = if s.startsWith("-") then s"($s)" else s

  private def unsigned(bytes: Bytes): BigInt = BigInt(1, bytes.toArray)

  /** One step of `showsPrec p t`: its leaf text, or its constructor around its parts. */
  private def shows(p: Int, t: Term): List[Piece] = t match
    case Term.Integer(n) =>
      List(Piece.Text(paren(p, s"${if isInt(n) then "TInt" else "TInteger"} ${arg(n.toString)}")))
    case Term.Tag(tag, Term.ByteString(b)) if tag == 2 =>
      List(Piece.Text(paren(p, s"TInteger ${unsigned(b)}")))
    case Term.Tag(tag, Term.ByteString(b)) if tag == 3 =>
      List(Piece.Text(paren(p, s"TInteger ${arg((-1 - unsigned(b)).toString)}")))
    case Term.Bool(b)           => List(Piece.Text(paren(p, s"TBool ${boolean(b)}")))
    case Term.Arr(vs, definite) => applied(p, if definite then "TList" else "TListI", listed(vs))
    case Term.Map(kvs, definite) =>
      val entries = kvs.toList.zipWithIndex.flatMap { case ((k, v), i) =>
        (if i == 0 then Nil else List(Piece.Text(","))) :::
          List(
            Piece.Text("("),
            Piece.Show(0, k),
            Piece.Text(","),
            Piece.Show(0, v),
            Piece.Text(")")
          )
      }
      applied(
        p,
        if definite then "TMap" else "TMapI",
        (Piece.Text("[") :: entries) ::: List(Piece.Text("]"))
      )
    case Term.Text(s) => List(Piece.Text(paren(p, s"TString ${HaskellShow.text(s)}")))
    case Term.TextChunks(cs) =>
      List(Piece.Text(paren(p, s"TStringI ${HaskellShow.text(cs.mkString)}")))
    case Term.ByteString(b) => List(Piece.Text(paren(p, s"TBytes ${HaskellShow.bytes(b)}")))
    case Term.ByteChunks(cs) =>
      List(Piece.Text(paren(p, s"TBytesI ${HaskellShow.bytes(joined(cs))}")))
    case Term.Tag(tag, value) => applied(p, s"TTagged $tag", List(Piece.Show(11, value)))
    case Term.Simple(22)      => List(Piece.Text("TNull"))
    case Term.Simple(n)       => List(Piece.Text(paren(p, s"TSimple $n")))
    case Term.FloatBits(2, bits) =>
      List(Piece.Text(paren(p, s"THalf ${arg(float(half(bits.toInt)))}")))
    case Term.FloatBits(4, bits) =>
      List(
        Piece.Text(paren(p, s"TFloat ${arg(float(java.lang.Float.intBitsToFloat(bits.toInt)))}"))
      )
    case Term.FloatBits(_, bits) =>
      List(
        Piece.Text(
          paren(p, s"TDouble ${arg(double(java.lang.Double.longBitsToDouble(bits.toLong)))}")
        )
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
    else
      val bits = java.lang.Float.floatToRawIntBits(x)
      val exponent = (bits >>> 23) & 0xff
      val fraction = BigInt(bits & 0x7fffff)
      if exponent == 0 then generic(floatToDigits(fraction, -149, 24, -149))
      else generic(floatToDigits(fraction + (BigInt(1) << 23), exponent - 150, 24, -149))

  private def double(x: Double): String =
    if x.isNaN then "NaN"
    else if x.isInfinite then if x > 0 then "Infinity" else "-Infinity"
    else if x < 0 || (x == 0 && 1 / x < 0) then "-" + double(-x)
    else
      val bits = java.lang.Double.doubleToRawLongBits(x)
      val exponent = ((bits >>> 52) & 0x7ff).toInt
      val fraction = BigInt(bits & 0xfffffffffffffL)
      if exponent == 0 then generic(floatToDigits(fraction, -1074, 53, -1074))
      else generic(floatToDigits(fraction + (BigInt(1) << 52), exponent - 1075, 53, -1074))

  /** ghc's `floatToDigits 10` (ghc-internal 9.1003.0 `GHC/Internal/Float.hs`, after Burger and
    * Dybvig) of the non-negative number `f * 2^e`, `p` the digits of its type and `minExp` its
    * least exponent, `floatRange` 's first less `p`: its decimal digits and the exponent `k` of
    * `0.d1d2... * 10^k`, as the decimal it gives. Its bounds are exclusive, so it does not always
    * give the fewest digits: `1e23` is `9.999999999999999e22`.
    */
  private def floatToDigits(f: BigInt, e: Int, p: Int, minExp: Int): java.math.BigDecimal =
    if f == 0 then java.math.BigDecimal.ZERO
    else
      val two = BigInt(2)
      val hidden = two.pow(p - 1)
      val (r, s, mUp, mDn) =
        if e >= 0 then
          val be = two.pow(e)
          if f == hidden then (f * be * 4, BigInt(4), be * 2, be) else (f * be * 2, two, be, be)
        else if e > minExp && f == hidden then (f * 4, two.pow(-e + 1) * 2, two, BigInt(1))
        else (f * 2, two.pow(-e) * 2, BigInt(1), BigInt(1))
      val ten = BigInt(10)
      // `fixup` from an estimate below the exponent: the least `k` with `r + mUp <= 10^k * s`
      val estimate = (f.bitLength + e) * 3 / 10 - 3
      val k = Iterator
        .iterate(estimate)(_ + 1)
        .find(n => if n >= 0 then r + mUp <= ten.pow(n) * s else ten.pow(-n) * (r + mUp) <= s)
        .getOrElse(estimate)
      val (r0, s0, up0, dn0) =
        if k >= 0 then (r, s * ten.pow(k), mUp, mDn)
        else
          val bk = ten.pow(-k)
          (r * bk, s, mUp * bk, mDn * bk)
      // `gen`: a digit at a time until the next is decided by the bounds
      @scala.annotation.tailrec
      def gen(ds: Vector[Int], rn: BigInt, mUpN: BigInt, mDnN: BigInt): Vector[Int] =
        val (dn, rn1) = (rn * 10) /% s0
        val up = mUpN * 10
        val dn1 = mDnN * 10
        (rn1 < dn1, rn1 + up > s0) match
          case (true, false)  => ds :+ dn.toInt
          case (false, true)  => ds :+ (dn.toInt + 1)
          case (true, true)   => ds :+ (if rn1 * 2 < s0 then dn.toInt else dn.toInt + 1)
          case (false, false) => gen(ds :+ dn.toInt, rn1, up, dn1)
      val ds = gen(Vector.empty, r0, up0, dn0)
      // `0.d1d2... * 10^k`
      new java.math.BigDecimal(new java.math.BigInteger(ds.mkString), ds.size - k)

  /** `formatRealFloat FFGeneric Nothing` of a non-negative number from its `floatToDigits`, its
    * digits as they are: fixed notation where the decimal exponent `e` (the number being
    * `0.d1d2... * 10^e`) is from 0 to 7, else exponent notation.
    */
  private def generic(shortest: java.math.BigDecimal): String =
    val d = shortest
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
