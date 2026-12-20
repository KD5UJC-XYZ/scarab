// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.crypto.pq.jvm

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

  private def u(decimal: String): Long = java.lang.Long.parseUnsignedLong(decimal)

  /** `mulConst` (`ring.go:28-31`): the first product wraps modulo 2^64 by design. */
  def mulConst(a: Long, b: Long, q: Long): Long = ((((a * b) >>> 32) + 1) * q) >>> 32

  def pProduct(a: Long, b: Long): Long = mulConst(a, b * u("5206161166958592001"), P)
  def hatProduct(a: Long, b: Long): Long = mulConst(a, b * u("4458602998682878017"), QHat)
  def hatConvert(a: Long): Long = mulConst(a, u("5855145954016288630"), QHat)

  /** `correct` (`ring.go:62`): `r` in [-q, q) to [0, q). */
  def correct(r: Long, q: Long): Long = r + ((r >> 63) & q)

  private val ReciprocalQ0 = java.lang.Long.divideUnsigned(-1L, Q0)
  private val ReciprocalP = java.lang.Long.divideUnsigned(-1L, P)
  private val ReciprocalQHat = java.lang.Long.divideUnsigned(-1L, QHat)

  /** `reduceSigned` (`ring.go:48-55`): the canonical residue of `a` modulo `q`. */
  def reduceSigned(a: Long, q: Long): Long =
    val reciprocal = q match
      case Q0   => ReciprocalQ0
      case P    => ReciprocalP
      case QHat => ReciprocalQHat
      case _    => java.lang.Long.divideUnsigned(-1L, q)
    val sign = a >> 63
    val magnitude = (a ^ sign) - sign
    val quotient = Math.unsignedMultiplyHigh(magnitude, reciprocal)
    val r = correct(magnitude - quotient * q - q, q)
    correct((r ^ sign) - sign, q)

  def hatReduceCoeff(a: Long): Long = reduceSigned(a, QHat)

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
  ) =
    val half = a.length / (2 * groups)
    def x(j: Int) = if groups == 1 && firstScale != 0 then mulConst(a(j), firstScale, q) else a(j)
    IArray.tabulate(a.length) { k =>
      val group = k / (2 * half)
      val twiddle = roots(groups + group)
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
  ) =
    val half = a.length / (2 * groups)
    IArray.tabulate(a.length) { k =>
      val group = k / (2 * half)
      val twiddle = roots(groups + group)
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
  def pIntt(a: IArray[Long]): IArray[Long] = inverse(a, PInvRoots, P, u("17870283321658773263"))
  def hatNtt(a: Hat): Hat = forward(a, HatRoots, QHat, u("5855145954016288630"))
  def hatIntt(a: Hat): Hat = inverse(a, HatInvRoots, QHat, u("1292252848315686915"))

  private val ToReference = u("12191446746712278813")

  /** `toCRT` (`ring.go:107-114`). */
  def toCrt(a: Poly): Crt =
    Crt(a.map(x => reduceSigned(x, Q0)), a.map(x => mulConst(reduceSigned(x, P), ToReference, P)))

  /** `roundToCRT` (`ring.go:116-121`): 61 a, its residue modulo 61 zero. */
  def roundToCrt(a: Poly): Crt =
    Crt(IArray.fill(32)(0L), a.map(x => mulConst(reduceSigned(x * Q0, P), ToReference, P)))

  /** `crtRound` (`ring.go:123-132`): floor(x / 61) of the canonical lift x. */
  def crtRound(a: Crt): Poly =
    IArray.tabulate(32) { i =>
      val delta = pProduct(a.p(i), 1) - a.q0(i) + P
      mulConst(mulConst(delta, u("9157516120954838369"), P), ToReference, P)
    }

  /** `fromCRT` (`ring.go:134-140`). */
  def fromCrt(a: Crt): Poly =
    val rounded = crtRound(a)
    IArray.tabulate(32)(i => rounded(i) * Q0 + a.q0(i))

  def crtAdd(a: Crt, b: Crt): Crt =
    Crt(
      IArray.tabulate(32)(i => correct(a.q0(i) + b.q0(i) - Q0, Q0)),
      IArray.tabulate(32)(i => correct(a.p(i) + b.p(i) - P, P))
    )

  def crtSub(a: Crt, b: Crt): Crt =
    Crt(
      IArray.tabulate(32)(i => correct(a.q0(i) - b.q0(i), Q0)),
      IArray.tabulate(32)(i => correct(a.p(i) - b.p(i), P))
    )

  /** The negacyclic product of two length-32 sequences under `times`, before reduction: entry `k`
    * is the sum over i + j = k less the sum over i + j = k + 32.
    */
  private def negacyclic(
      a: IArray[Long],
      b: IArray[Long],
      times: (Long, Long) => Long
  ): IArray[Long] =
    IArray.tabulate(32) { k =>
      val low = (0 to k).foldLeft(0L)((s, i) => s + times(a(i), b(k - i)))
      val high = (k + 1 until 32).foldLeft(0L)((s, i) => s + times(a(i), b(k + 32 - i)))
      low - high
    }

  /** `mulQ0` (`ring.go:158-169`). */
  private def mulQ0(a: IArray[Long], b: IArray[Long]): IArray[Long] =
    negacyclic(a, b, _ * _).map(reduceSigned(_, Q0))

  /** `crtMul` (`ring.go:171-183`): both parts by the schoolbook product. */
  def crtMul(a: Crt, b: Crt): Crt =
    Crt(mulQ0(a.q0, b.q0), negacyclic(a.p, b.p, pProduct).map(reduceSigned(_, P)))

  /** `crtMulNTT` (`ring.go:185-191`): the P parts in the NTT domain, the 61 parts not. */
  def crtMulNtt(a: Crt, b: Crt): Crt =
    Crt(mulQ0(a.q0, b.q0), IArray.tabulate(32)(i => pProduct(a.p(i), b.p(i))))

  /** `crtDot` and `crtDotNTT` (`ring.go:193-213`). */
  def crtDot(a: Seq[Crt], b: Seq[Crt]): Crt =
    a.lazyZip(b).foldLeft(Crt.zero) { case (s, (x, y)) => crtAdd(s, crtMul(x, y)) }
  def crtDotNtt(a: Seq[Crt], b: Seq[Crt]): Crt =
    a.lazyZip(b).foldLeft(Crt.zero) { case (s, (x, y)) => crtAdd(s, crtMulNtt(x, y)) }

  /** `polyMul` and `polyAdd` (`ring.go:215-233`), in the integers. */
  def polyMul(a: Poly, b: Poly): Poly = negacyclic(a, b, _ * _)
  def polyAdd(a: Poly, b: Poly): Poly = IArray.tabulate(32)(i => a(i) + b(i))

  /** `hatMul` (`ring_hat.go:3-26`): factor k has X^4 = zeta for even k, -zeta for odd. */
  def hatMul(a: Hat, b: Hat): Hat =
    IArray.tabulate(128) { index =>
      val (k, i) = (index / 4, index % 4)
      def at(x: Hat, j: Int) = x(4 * k + j)
      val low = (0 to i).foldLeft(0L)((s, p) => s + hatProduct(at(a, p), at(b, i - p)))
      val high = (i + 1 to 3).foldLeft(0L)((s, p) => s + hatProduct(at(a, p), at(b, 4 + i - p)))
      val folded =
        if i == 3 then low
        else
          val hi = mulConst(high, HatRoots(16 + k / 2), QHat)
          if k % 2 == 0 then low + hi else low - hi
      hatReduceCoeff(folded)
    }

  def hatReduce(a: Hat): Hat = a.map(hatReduceCoeff)
  def hatAdd(a: Hat, b: Hat): Hat = IArray.tabulate(128)(i => hatReduceCoeff(a(i) + b(i)))
  def hatSub(a: Hat, b: Hat): Hat = IArray.tabulate(128)(i => hatReduceCoeff(a(i) - b(i)))

  /** `hatRow` (`ring_hat.go:42-56`): the identity column `index` and the columns from `start`. */
  private def hatRow(row: IndexedSeq[Hat], x: IndexedSeq[Hat], index: Int, start: Int): Hat =
    hatReduce((start until row.length).foldLeft(x(index)) { (out, i) =>
      val t = hatMul(row(i), x(i))
      IArray.tabulate(128)(j => out(j) + t(j))
    })

  def hatB0(row: IndexedSeq[Hat], x: IndexedSeq[Hat], index: Int): Hat = hatRow(row, x, index, 7)
  def hatB(row: IndexedSeq[Hat], x: IndexedSeq[Hat], index: Int): Hat =
    hatRow(row, x, 7 + index, 16)

  /** `canonicalHat` (`lanes.go:49`): a signed coefficient in (-qhat, qhat) to [0, qhat). */
  def canonicalHat(x: Long): Long = x + ((x >> 63) & QHat)

  /** `shortNTT` (`lanes.go:51-57`). */
  def shortNtt(s: IArray[Long]): Hat = hatNtt(s.map(canonicalHat))
