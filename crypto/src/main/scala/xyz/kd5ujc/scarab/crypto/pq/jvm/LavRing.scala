// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.crypto.pq.jvm

import scala.annotation.tailrec
import xyz.kd5ujc.scarab.codec.Bytes

/** The rings of LaV-128-FS as gouroboros 21e6ecb575 computes in them (`internal/lav/internal/core/
  * ring.go`, `ring_hat.go`, `ring_roots.go`): the outer ring Z/(61 p)[X]/(X^32 + 1) as a pair of
  * residues ([[Crt]]), the P part Plantard-scaled and transformed by an NTT, and the LANES ring
  * Z/qhat[X]/(X^128 + 1) ([[Hat]]) in its partial NTT basis of 32 quartic factors. The transcript
  * hashes these representations, Plantard scaling included, so they are mirrored as they are, not
  * re-derived: every multiplication by a Plantard constant wraps modulo 2^64 exactly as Go's
  * `uint64` does (`mulConst`, `ring.go:26-31`), which is the arithmetic the scheme is defined in
  * (the reference's boundary behaviour, ARI-2); the other sums stay far below 2^63. Variable time;
  * a prototype, not for production use.
  */
private[jvm] object LavRing:
  val Q0: Long = 61
  val P: Long = 2281701377L
  val QHat: Long = 67112897L

  /** A polynomial of the outer ring, 32 coefficients (`Poly`, `ring.go:15`). */
  type Poly = IArray[Long]

  /** A polynomial of the LANES ring, 128 coefficients (`Hat`, `ring.go:23`). */
  type Hat = IArray[Long]

  /** An outer polynomial as its residues modulo 61 and modulo p (`CRT`, `ring.go:16-19`). */
  final case class Crt(q0: IArray[Long], p: IArray[Long])

  object Crt:
    val zero: Crt = Crt(IArray.fill(32)(0L), IArray.fill(32)(0L))

  /** A vector of the secret rank's 40 entries (`secretRank`, `core/lav.go:11`): the secret s, the
    * mask y, the response z, the message's b and each row of A. The dot products take only these,
    * so that a vector of another length, on which the reference's `crtDot` panics
    * (`ring.go:193-213`), is not one they can be given.
    */
  opaque type Ranked[+A] = Vector[A]

  object Ranked:
    val Size: Int = 40

    def from[A](values: Vector[A]): Option[Ranked[A]] = Option.when(values.lengthIs == Size)(values)

    /** `Size` values, each drawn from the state the one before it left. */
    def unfold[S, A](state: S)(step: S => (A, S)): (Ranked[A], S) =
      (0 until Size).foldLeft((Vector.empty[A], state)) { case ((out, s), _) =>
        val (a, next) = step(s)
        (out :+ a, next)
      }

    extension [A](ranked: Ranked[A])
      def toVector: Vector[A] = ranked
      def map[B](f: A => B): Ranked[B] = ranked.map(f)
      def zipWith[B, C](other: Ranked[B])(f: (A, B) => C): Ranked[C] = ranked.lazyZip(other).map(f)

  private def u(decimal: String): Long = java.lang.Long.parseUnsignedLong(decimal)

  /** `n` values, `f` of each index: the array is filled by the JDK's `Arrays.setAll` and frozen at
    * once, so no value is boxed (`IArray.tabulate` boxes each). FUN-2 (a): the hot path of the LaV
    * verifier, 9x the library's time before (profile in `performance/pq-prototype.md`); the array
    * is local to the call and never seen before it is frozen.
    */
  inline def longs(n: Int)(inline f: Int => Long): IArray[Long] =
    val out = new Array[Long](n)
    java.util.Arrays.setAll(out, i => f(i))
    IArray.unsafeFromArray(out)

  /** `n` bytes, `f` of each index, written into a fresh array and wrapped at once (FUN-2 (a), as
    * [[longs]]: `Array.tabulate` boxes each byte).
    */
  inline def bytes(n: Int)(inline f: Int => Byte): Bytes =
    val out = new Array[Byte](n)
    @tailrec def go(i: Int): Unit = if i < n then
      out(i) = f(i)
      go(i + 1)
    go(0)
    Bytes.wrap(out)

  /** The sum of `f(i)` for `i` from `from` until `until`, with no boxing. */
  inline def sumOver(from: Int, until: Int)(inline f: Int => Long): Long =
    @tailrec def go(i: Int, acc: Long): Long = if i >= until then acc else go(i + 1, acc + f(i))
    go(from, 0L)

  /** `step` folded over `from` until `until` from `initial`, with no boxing. */
  inline def foldOver(from: Int, until: Int, initial: Long)(
      inline step: (Long, Int) => Long
  ): Long =
    @tailrec def go(i: Int, acc: Long): Long = if i >= until then acc else go(i + 1, step(acc, i))
    go(from, initial)

  private val PScale = u("5206161166958592001")
  private val HatScale = u("4458602998682878017")
  private val HatToScale = u("5855145954016288630")
  private val PInverseScale = u("17870283321658773263")
  private val HatInverseScale = u("1292252848315686915")
  private val InverseOf61 = u("9157516120954838369")

  /** `mulConst` (`ring.go:28-31`): the first product wraps modulo 2^64 by design. */
  inline def mulConst(a: Long, b: Long, q: Long): Long = ((((a * b) >>> 32) + 1) * q) >>> 32

  inline def pProduct(a: Long, b: Long): Long = mulConst(a, b * PScale, P)
  inline def hatProduct(a: Long, b: Long): Long = mulConst(a, b * HatScale, QHat)
  def hatConvert(a: Long): Long = mulConst(a, HatToScale, QHat)

  /** `correct` (`ring.go:62`): `r` in [-q, q) to [0, q). */
  inline def correct(r: Long, q: Long): Long = r + ((r >> 63) & q)

  private val ReciprocalQ0 = java.lang.Long.divideUnsigned(-1L, Q0)
  private val ReciprocalP = java.lang.Long.divideUnsigned(-1L, P)
  private val ReciprocalQHat = java.lang.Long.divideUnsigned(-1L, QHat)

  /** `reduceSigned` (`ring.go:48-55`): the canonical residue of `a` modulo `q`, by the reciprocal
    * the reference precomputes for `q`.
    */
  private inline def reduceSigned(a: Long, q: Long, reciprocal: Long): Long =
    val sign = a >> 63
    val magnitude = (a ^ sign) - sign
    val quotient = Math.unsignedMultiplyHigh(magnitude, reciprocal)
    val r = correct(magnitude - quotient * q - q, q)
    correct((r ^ sign) - sign, q)

  def reduceQ0(a: Long): Long = reduceSigned(a, Q0, ReciprocalQ0)
  def reduceP(a: Long): Long = reduceSigned(a, P, ReciprocalP)
  def hatReduceCoeff(a: Long): Long = reduceSigned(a, QHat, ReciprocalQHat)

  private val PRoots: IArray[Long] = IArray(
    "0",
    "2783139825253419406",
    "3911378489849582285",
    "13739625824342667076",
    "4994613084452191226",
    "16297715451121493485",
    "4051950905875537496",
    "4070360109897766091",
    "16360022090938337443",
    "1260801841781336139",
    "12347148887385238591",
    "10108794226251210854",
    "4446540784799406064",
    "2107078276361782921",
    "11253043720455412487",
    "10393881066195588874",
    "1753865598974529551",
    "8200875624690353608",
    "3075946716311312389",
    "7243959789694319171",
    "15736952046595310287",
    "11676164697241627020",
    "10221969561304064888",
    "17610057482526632308",
    "14775384477036034218",
    "11997607818876581650",
    "15850513722546204792",
    "1617940859020368167",
    "13340419621597671200",
    "14996773544331067353",
    "14483582337489380100",
    "14136608636715099242"
  ).map(u)
  private val PInvRoots: IArray[Long] = IArray(
    "0",
    "7983477412708759476",
    "4707118249366884541",
    "14535365583859969332",
    "14376383963811785526",
    "14394793167834014121",
    "2149028622588058132",
    "13452130989257360391",
    "8052863007513962743",
    "7193700353254139130",
    "16339665797347768696",
    "14000203288910145553",
    "8337949847458340763",
    "6099595186324313026",
    "17185942231928215478",
    "2086721982771214174",
    "4310135436994452375",
    "3963161736220171517",
    "3449970529378484264",
    "5106324452111880417",
    "16828803214689183450",
    "2596230351163346825",
    "6449136254832969967",
    "3671359596673517399",
    "836686591182919309",
    "8224774512405486729",
    "6770579376467924597",
    "2709792027114241330",
    "11202784284015232446",
    "15370797357398239228",
    "10245868449019198009",
    "16692878474735022066"
  ).map(u)
  val HatRoots: IArray[Long] = IArray(
    "0",
    "15309534452918227473",
    "1441476195723759768",
    "15473133325820291195",
    "6969354039420396171",
    "8156019709824759973",
    "6998183151042788213",
    "4065494866158964331",
    "8315332943953142396",
    "3801024337331293016",
    "12475140448717527248",
    "2641183489302420022",
    "1871746687454754416",
    "4953568989795301330",
    "1823101169147695433",
    "8159293308964994983",
    "3815745638452354887",
    "15496350592468193045",
    "7040801783678316293",
    "11541889832361780809",
    "6720234794016844547",
    "7488226374682364421",
    "4457846305279597834",
    "15096133444985166152",
    "9330993326473681556",
    "12272275702400135836",
    "595693894531704885",
    "2514763192429374614",
    "6299926103598993263",
    "5686780160048809646",
    "4859135961901600127",
    "241382721893879515"
  ).map(u)
  private val HatInvRoots: IArray[Long] = IArray(
    "0",
    "16078040574103522320",
    "2973610747889260422",
    "17005267877985791849",
    "14381249207550587286",
    "11448560922666763404",
    "10290724363884791644",
    "11477390034289155446",
    "10287450764744556634",
    "16623642904561856184",
    "13493175083914250287",
    "16574997386254797201",
    "15805560584407131595",
    "5971603624992024369",
    "14645719736378258601",
    "10131411129756409221",
    "18205361351815672102",
    "13587608111807951490",
    "12759963913660741971",
    "12146817970110558354",
    "15931980881280177003",
    "17851050179177846732",
    "6174468371309415781",
    "9115750747235870061",
    "3350610628724385465",
    "13988897768429953783",
    "10958517699027187196",
    "11726509279692707070",
    "6904854241347770808",
    "11405942290031235324",
    "2950393481241358572",
    "14630998435257196730"
  ).map(u)

  /** One layer of `forwardNTT` (`ring.go:66-82`) with `groups` groups. */
  private def forwardLayer(
      a: IArray[Long],
      roots: IArray[Long],
      q: Long,
      groups: Int,
      firstScale: Long
  ): IArray[Long] =
    val half = a.length / (2 * groups)
    val scaled = groups == 1 && firstScale != 0
    def x(j: Int) = if scaled then mulConst(a(j), firstScale, q) else a(j)
    longs(a.length) { k =>
      val twiddle = roots(groups + k / (2 * half))
      if k % (2 * half) < half then correct(x(k) + mulConst(a(k + half), twiddle, q) - q, q)
      else correct(x(k - half) - mulConst(a(k), twiddle, q), q)
    }

  /** One layer of `inverseNTT` (`ring.go:84-100`) with `groups` groups. */
  private def inverseLayer(
      a: IArray[Long],
      roots: IArray[Long],
      q: Long,
      groups: Int,
      lastScale: Long
  ): IArray[Long] =
    val half = a.length / (2 * groups)
    longs(a.length) { k =>
      val twiddle = roots(groups + k / (2 * half))
      if k % (2 * half) < half then
        val sum = correct(a(k) + a(k + half) - q, q)
        if groups == 1 then mulConst(sum, lastScale, q) else sum
      else mulConst(correct(a(k - half) - a(k), q), twiddle, q)
    }

  private def forward(a: IArray[Long], roots: IArray[Long], q: Long, firstScale: Long) =
    Vector(1, 2, 4, 8, 16).foldLeft(a)((b, groups) => forwardLayer(b, roots, q, groups, firstScale))

  private def inverse(a: IArray[Long], roots: IArray[Long], q: Long, lastScale: Long) =
    Vector(16, 8, 4, 2, 1).foldLeft(a)((b, groups) => inverseLayer(b, roots, q, groups, lastScale))

  /** `pNTT`, `pINTT`, `hatNTT`, `hatINTT` (`ring.go:102-105`). */
  def pNtt(a: IArray[Long]): IArray[Long] = forward(a, PRoots, P, 0L)
  def pIntt(a: IArray[Long]): IArray[Long] = inverse(a, PInvRoots, P, PInverseScale)
  def hatNtt(a: Hat): Hat = forward(a, HatRoots, QHat, HatToScale)
  def hatIntt(a: Hat): Hat = inverse(a, HatInvRoots, QHat, HatInverseScale)

  private val ToReference = u("12191446746712278813")

  /** `toCRT` (`ring.go:107-114`). */
  def toCrt(a: Poly): Crt =
    Crt(longs(32)(i => reduceQ0(a(i))), longs(32)(i => mulConst(reduceP(a(i)), ToReference, P)))

  /** `roundToCRT` (`ring.go:116-121`): 61 a, its residue modulo 61 zero. */
  def roundToCrt(a: Poly): Crt =
    Crt(longs(32)(_ => 0L), longs(32)(i => mulConst(reduceP(a(i) * Q0), ToReference, P)))

  /** `crtRound` (`ring.go:123-132`): floor(x / 61) of the canonical lift x. */
  def crtRound(a: Crt): Poly =
    longs(32) { i =>
      val delta = pProduct(a.p(i), 1) - a.q0(i) + P
      mulConst(mulConst(delta, InverseOf61, P), ToReference, P)
    }

  /** `fromCRT` (`ring.go:134-140`). */
  def fromCrt(a: Crt): Poly =
    val rounded = crtRound(a)
    longs(32)(i => rounded(i) * Q0 + a.q0(i))

  def crtAdd(a: Crt, b: Crt): Crt =
    Crt(
      longs(32)(i => correct(a.q0(i) + b.q0(i) - Q0, Q0)),
      longs(32)(i => correct(a.p(i) + b.p(i) - P, P))
    )

  def crtSub(a: Crt, b: Crt): Crt =
    Crt(
      longs(32)(i => correct(a.q0(i) - b.q0(i), Q0)),
      longs(32)(i => correct(a.p(i) - b.p(i), P))
    )

  /** Entry `k` of the negacyclic product of two length-32 sequences under `times`, before
    * reduction: the sum over i + j = k less the sum over i + j = k + 32.
    */
  private inline def negacyclicAt(a: IArray[Long], b: IArray[Long], k: Int)(
      inline times: (Long, Long) => Long
  ): Long =
    sumOver(0, k + 1)(i => times(a(i), b(k - i))) -
      sumOver(k + 1, 32)(i => times(a(i), b(k + 32 - i)))

  /** `mulQ0` (`ring.go:158-169`). */
  private def mulQ0(a: IArray[Long], b: IArray[Long]): IArray[Long] =
    longs(32)(k => reduceQ0(negacyclicAt(a, b, k)(_ * _)))

  /** `crtMul` (`ring.go:171-183`): both parts by the schoolbook product. */
  def crtMul(a: Crt, b: Crt): Crt =
    Crt(mulQ0(a.q0, b.q0), longs(32)(k => reduceP(negacyclicAt(a.p, b.p, k)(pProduct(_, _)))))

  /** `crtMulNTT` (`ring.go:185-191`): the P parts in the NTT domain, the 61 parts not. */
  def crtMulNtt(a: Crt, b: Crt): Crt =
    Crt(mulQ0(a.q0, b.q0), longs(32)(i => pProduct(a.p(i), b.p(i))))

  /** The parts of `crts`, for indexing in the products' inner loops. */
  private def parts(crts: IndexedSeq[Crt], part: Crt => IArray[Long]): IArray[IArray[Long]] =
    IArray.from(crts.map(part))

  /** `crtDot` (`ring.go:193-202`): the sum of `crtMul` over the pairs. Every term is a canonical
    * residue and `crtAdd` keeps the sum one, so each part is the residue of the whole sum, reduced
    * once here (the same value, exactly).
    */
  def crtDot(a: Ranked[Crt], b: Ranked[Crt]): Crt =
    val n = Ranked.Size
    val (aq, bq, ap, bp) = (parts(a, _.q0), parts(b, _.q0), parts(a, _.p), parts(b, _.p))
    Crt(
      longs(32)(k => reduceQ0(sumOver(0, n)(j => negacyclicAt(aq(j), bq(j), k)(_ * _)))),
      longs(32)(k => reduceP(sumOver(0, n)(j => negacyclicAt(ap(j), bp(j), k)(pProduct(_, _)))))
    )

  /** `crtDotNTT` (`ring.go:204-213`). The 61 parts as in [[crtDot]]; the P parts are products the
    * reference does not reduce, so their sum is taken step by step, as `crtAdd` takes it.
    */
  def crtDotNtt(a: Ranked[Crt], b: Ranked[Crt]): Crt =
    val n = Ranked.Size
    val (aq, bq, ap, bp) = (parts(a, _.q0), parts(b, _.q0), parts(a, _.p), parts(b, _.p))
    Crt(
      longs(32)(k => reduceQ0(sumOver(0, n)(j => negacyclicAt(aq(j), bq(j), k)(_ * _)))),
      longs(32)(i => foldOver(0, n, 0L)((s, j) => correct(s + pProduct(ap(j)(i), bp(j)(i)) - P, P)))
    )

  /** `polyMul` and `polyAdd` (`ring.go:215-233`), in the integers. */
  def polyMul(a: Poly, b: Poly): Poly = longs(32)(k => negacyclicAt(a, b, k)(_ * _))
  def polyAdd(a: Poly, b: Poly): Poly = longs(32)(i => a(i) + b(i))

  /** `hatMul` (`ring_hat.go:3-26`): factor k has X^4 = zeta for even k, -zeta for odd. */
  def hatMul(a: Hat, b: Hat): Hat =
    longs(128) { index =>
      val k = index >>> 2
      val i = index & 3
      val base = 4 * k
      val low = sumOver(0, i + 1)(p => hatProduct(a(base + p), b(base + i - p)))
      val folded =
        if i == 3 then low
        else
          val high = sumOver(i + 1, 4)(p => hatProduct(a(base + p), b(base + 4 + i - p)))
          val hi = mulConst(high, HatRoots(16 + k / 2), QHat)
          if k % 2 == 0 then low + hi else low - hi
      hatReduceCoeff(folded)
    }

  def hatReduce(a: Hat): Hat = longs(a.length)(i => hatReduceCoeff(a(i)))
  def hatAdd(a: Hat, b: Hat): Hat = longs(128)(i => hatReduceCoeff(a(i) + b(i)))
  def hatSub(a: Hat, b: Hat): Hat = longs(128)(i => hatReduceCoeff(a(i) - b(i)))

  /** `hatRow` (`ring_hat.go:42-56`): the identity column `index` and the columns from `start`. */
  private def hatRow(row: IndexedSeq[Hat], x: IndexedSeq[Hat], index: Int, start: Int): Hat =
    hatReduce((start until row.length).foldLeft(x(index)) { (out, i) =>
      val t = hatMul(row(i), x(i))
      longs(128)(j => out(j) + t(j))
    })

  def hatB0(row: IndexedSeq[Hat], x: IndexedSeq[Hat], index: Int): Hat = hatRow(row, x, index, 7)
  def hatB(row: IndexedSeq[Hat], x: IndexedSeq[Hat], index: Int): Hat =
    hatRow(row, x, 7 + index, 16)

  /** `canonicalHat` (`lanes.go:49`): a signed coefficient in (-qhat, qhat) to [0, qhat). */
  inline def canonicalHat(x: Long): Long = x + ((x >> 63) & QHat)

  /** `shortNTT` (`lanes.go:51-57`). */
  def shortNtt(s: IArray[Long]): Hat = hatNtt(longs(s.length)(i => canonicalHat(s(i))))
