// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.crypto.pq.jvm

import java.nio.charset.StandardCharsets.US_ASCII
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.crypto.pq.{PqAlgorithm, PqKind, PqObject, PqShim, VrfParamsSeed}

/** LaV-128-FS verification as gouroboros 21e6ecb575 computes it, the VRF of Dingo's post-quantum
  * prototype (`pqcrypto/vrf.go:71-96` over the vendored `internal/lav`): the outer rounding proof
  * of `core/plus.go` and `core/rounding.go` and the inner LANES proof of `core/lanes.go`, with the
  * Fiat-Shamir transcript of `core/fs.go`. The arithmetic is [[LavRing]]'s and the randomness
  * [[LavSampling]]'s. Written here so that a second implementation checks the first: integer
  * arithmetic only, exact, on public inputs. A prototype: variable time and not audited, not for
  * production use.
  */
object Lav:
  import LavRing.*
  import LavSampling.*

  private[jvm] val PublicRank = 48
  private[jvm] val RoundBits = 26
  val OutputSize: Int = 32 * 4
  val VerifyingKeySize: Int = PublicRank * OutputSize
  private[jvm] val LanesNormBound = 403616040L

  /** `fsDomain` (`fs.go:13`). */
  private val Domain = "BlinkLabs/LaV/Lav128FS/v1/"

  /** The public setup a network fixes in genesis, expanded from its seed (`NewPublicParams`,
    * `core/lav.go:36-44`): the LANES matrices, then the 48 x 40 outer matrix, from one stream.
    */
  final class Params private (
      val seed: Bytes,
      private[jvm] val b0: Vector[Vector[Hat]],
      private[jvm] val b: Vector[Vector[Hat]],
      private[jvm] val a: Vector[Ranked[Crt]]
  ):
    /** The LANES matrices as the outer transcript's prefix carries them (`prefix`,
      * `plus.go:44-53`), the same for every proof of the setup.
      */
    private[jvm] val matrixBytes: Bytes = Lav.hatBytes((b0 ++ b).flatten)

  object Params:
    /** `lanesGenerate` (`lanes.go:31-46`) and the rows of `a` (`core/lav.go:40-42`). */
    def expand(setup: VrfParamsSeed): Params =
      val seed = setup.bytes
      val one: Hat = IArray.tabulate(128)(i => if i % 4 == 0 then 21302177L else 0L)
      val zero: Hat = IArray.fill(128)(0L)
      def rows(count: Int, sampledFrom: Int, identity: Int => Int)(
          prg: Prg
      ): (Vector[Vector[Hat]], Prg) =
        (0 until count).foldLeft((Vector.empty[Vector[Hat]], prg)) { case ((out, stream), i) =>
          val (sampled, next) = LavSampling.hats(22 - sampledFrom, stream)
          val fixed = Vector.tabulate(sampledFrom)(j => if j == identity(i) then one else zero)
          (out :+ (fixed ++ sampled), next)
        }
      val (b0, afterB0) = rows(7, 7, i => i)(Prg(seed, 0))
      val (b, afterB) = rows(9, 16, 7 + _)(afterB0)
      val (a, _) = (0 until PublicRank).foldLeft((Vector.empty[Ranked[Crt]], afterB)) {
        case ((out, stream), _) =>
          val (row, next) = crts(Draw.start(stream))
          (out :+ row, next.end)
      }
      new Params(seed, b0, b, a)

  /** A verification key, the 48 polynomials `t` (`ParseVerifyingKey`, `core/lav.go:257-271`). */
  final case class VerifyingKey private[jvm] (t: Vector[Poly]):
    /** `VerifyingKey.Bytes` (`core/lav.go:246-255`): each coefficient in 32 bits little-endian. */
    def bytes: Bytes = words(t, 4)

  object VerifyingKey:
    def parse(body: Bytes): Option[VerifyingKey] =
      Option
        .when(body.size == VerifyingKeySize)(
          (0 until PublicRank).toVector.traverseOption(i =>
            poly(body.slice(i * OutputSize, (i + 1) * OutputSize))
          )
        )
        .flatten
        .map(VerifyingKey(_))

  /** `ParseOutput` (`core/lav.go:279-285`): 32 little-endian words, each below p. */
  def parseOutput(bytes: Bytes): Option[Poly] =
    Option.when(bytes.size == OutputSize)(poly(bytes)).flatten

  /** `decodePoly` (`core/lav.go:235-244`). */
  private def poly(bytes: Bytes): Option[Poly] =
    (0 until 32).toVector
      .traverseOption(i => bytes.littleEndian(4 * i, 4).filter(_ < P))
      .map(IArray.from)

  extension [A](as: Vector[A])
    private def traverseOption[B](f: A => Option[B]): Option[Vector[B]] =
      as.foldLeft(Option(Vector.empty[B]))((out, a) => out.flatMap(bs => f(a).map(bs :+ _)))

  /** `VRFParams.Verify` (`pqcrypto/vrf.go:71-96`): `Left(Failure.Malformed)` where it returns an
    * error, which is every input that is not a LaV key object, a 128-byte output and a LaV proof
    * object that decodes; otherwise the verdict.
    */
  def vrfVerify(params: Params)(
      key: Bytes,
      message: Bytes,
      output: Bytes,
      proof: Bytes
  ): Either[PqShim.Failure, Boolean] =
    (for
      k <- PqObject.parseAs(key, PqKind.PublicKey).toOption
      p <- PqObject.parseAs(proof, PqKind.VrfProof).toOption
      if k.algorithm == PqAlgorithm.LaV128Fs && p.algorithm == PqAlgorithm.LaV128Fs
      verifyingKey <- VerifyingKey.parse(k.body)
      value <- parseOutput(output)
      decoded <- LavProof.decode(p.body)
    yield verify(params, verifyingKey, message, value, decoded)).toRight(PqShim.Failure.Malformed)

  /** `Verify` (`core/lav.go:199-213`), of an output [[vrfVerify]] parsed: its 32 coefficients, as
    * `ParseOutput` gives them (`core/lav.go:279-285`); [[vrfVerify]] is the only way in.
    */
  private def verify(
      params: Params,
      key: VerifyingKey,
      message: Bytes,
      value: Poly,
      proof: LavProof
  ): Boolean =
    val b = hashToCrts(message)
    val w = reconstruct(params, proof, transformedKey(key))
    val statement = fsStatement(params.seed, key.t, value, message)
    plusVerify(params, b, value, proof, statement, highBits(w))

  private def transformed(x: Crt): Crt = x.copy(p = pNtt(x.p))

  /** `transformed` (`core/lav.go:100-106`): 61 t, its P parts in the NTT domain. */
  private[jvm] def transformedKey(key: VerifyingKey): Vector[Crt] =
    key.t.map(t => transformed(roundToCrt(t)))

  /** `reconstruct` (`core/lav.go:108-124`): A z - c 61 t, from the key as [[transformedKey]]. */
  private[jvm] def reconstruct(params: Params, proof: LavProof, qt: Vector[Crt]): Vector[Poly] =
    val z = proof.z.map(p => transformed(toCrt(p)))
    val c = transformed(toCrt(proof.c))
    params.a.lazyZip(qt).map { (row, q) =>
      val x = crtSub(crtDotNtt(row, z), crtMulNtt(c, q))
      fromCrt(x.copy(p = pIntt(x.p)))
    }

  /** `writeHigh` (`core/lav.go:126-132`): each coefficient's high bits, 16 bits little-endian. */
  private[jvm] def highBits(polys: Vector[Poly]): Bytes =
    bytes(polys.length * 64) { i =>
      val high = (polys(i / 64)((i % 64) / 2) + (1L << (RoundBits - 1)) - 1) >> RoundBits
      (high >>> (8 * (i % 2))).toByte
    }

  /** `negOne` (`rounding.go:43-48`): -1 with its p part in the Plantard representation. */
  private[jvm] val NegativeOne: Crt =
    Crt(
      IArray.tabulate(32)(i => if i == 0 then 60L else 0L),
      IArray.tabulate(32)(i => if i == 0 then 773725730L else 0L)
    )

  /** The rounding gadget (`roundingG1`, `roundingG2`, `rounding.go:32-41`). */
  private val Gadget = IArray(1L, 3L, 9L, 17L)
  private def g1(i: Int, j: Int): Long = if i == j then 1L else 0L
  private def g2(i: Int, j: Int): Long = if j / 4 == i then Gadget(j % 4) else 0L

  /** The part of the outer transcript that does not depend on the proof's opening (`prefix`,
    * `plus.go:35-80`), the relation of `roundingRelation` (`rounding.go:43-48`).
    */
  private[jvm] def prefix(
      params: Params,
      b: Ranked[Crt],
      value: Poly,
      t0: Vector[Hat],
      t: Vector[Hat],
      statement: Bytes
  ): Bytes =
    ascii(Domain + "outer\u0000") ++ statement ++ params.matrixBytes ++
      crtBytes(b.toVector :+ NegativeOne :+ roundToCrt(value)) ++ GadgetBytes ++ hatBytes(t0 ++ t)

  /** The gadgets G1 and G2 as `prefix` writes them, each entry 40 bits little-endian. */
  private val GadgetBytes: Bytes =
    val gadgets = (0 until 32).flatMap(i => (0 until 32).map(g1(i, _))) ++
      (0 until 32).flatMap(i => (0 until 128).map(g2(i, _)))
    Bytes.wrap(gadgets.flatMap(le(_, 5)).toArray)

  /** `plusVerify` (`plus.go:187-212`). */
  private def plusVerify(
      params: Params,
      b: Ranked[Crt],
      value: Poly,
      proof: LavProof,
      statement: Bytes,
      rho: Bytes
  ): Boolean =
    // `plusNormBad` (`plus.go:133-141`)
    def within(bound: Long)(x: Long) = ((bound - x) | (x + bound)) >= 0
    val inBounds = proof.z.toVector.forall(_.forall(within(LavProof.PhiEtaBound))) &&
      proof.f.forall(within(LavProof.PhiEtaMBound))
    inBounds && {
      val zCrt = proof.z.map(toCrt)
      val offset = polyMul(IArray.fill(32)(Q0 / 2), proof.c)
      val f = polyAdd(proof.f, offset)
      val t = roundToCrt(value)
      val w =
        crtSub(crtAdd(crtDot(b, zCrt), crtMul(NegativeOne, toCrt(f))), crtMul(toCrt(proof.c), t))
      val (c, digest) =
        outerChallenge(prefix(params, b, value, proof.t0, proof.t, statement), w, rho)
      c.sameElements(proof.c) &&
      lanesVerify(params, proof, fsInnerStatement(digest, proof.z.toVector, proof.f))
    }

  /** `outerChallenge` (`plus.go:90-105`): a coefficient of +-1 to +-16 from each digest byte. */
  private[jvm] def outerChallenge(prefix: Bytes, w: Crt, rho: Bytes): (IArray[Long], Bytes) =
    val digest = Shake256(32)(prefix, crtBytes(Vector(w)), rho)
    val c = IArray.tabulate(32)(i =>
      digest.byteOr(i)(0L) { byte =>
        val x = byte & 0xff
        (1 - 2 * ((x >> 4) & 1)).toLong * (1 + (x & 15))
      }
    )
    (c, digest)

  /** The inner relation's matrix `a`, 64 x 192 (`innerRelation`, `plus.go:113-131`; its `u` is `f`
    * then zeros): the first block enforces u + c m = f in the negacyclic ring, the second G1 m - G2
    * v = 0.
    */
  private[jvm] def innerRelation(c: IArray[Long]): (Int, Int) => Long =
    (row, column) =>
      if row < 32 then
        if column == row then 1L
        else if column >= 32 && column < 64 then
          val i = column - 32
          if row < i then -c(32 + row - i) else c(row - i)
        else 0L
      else
        val i = row - 32
        if column >= 32 && column < 64 then g1(i, column - 32)
        else if column >= 64 then -g2(i, column - 64)
        else 0L

  /** `lanesVerify` (`lanes.go:172-211`). */
  private def lanesVerify(params: Params, proof: LavProof, base: Bytes): Boolean =
    val norm = proof.innerZ.foldLeft(0L)((s, p) => p.foldLeft(s)((t, x) => t + x * x))
    norm < LanesNormBound && {
      val z = proof.innerZ.map(shortNtt)
      val cNtt = shortNtt(challenge(Prg(proof.seed, 2)))
      val w =
        (0 until 7).toVector.map(i => hatSub(hatB0(params.b0(i), z, i), hatMul(cNtt, proof.t0(i))))
      val (first, alpha, gamma) = fsFirstRound(base, proof.tn(0), w)
      val bz = (0 until 6).toVector.map(i => hatB(params.b(i), z, i))
      val v = openMembership(params, proof, cNtt, z, bz, alpha)
      val h = hatIntt(proof.h)
      h(0) == 0 && {
        val u: Int => Long = j => if j < 32 then proof.f(j) else 0L
        val (phi, uGamma) = linearCombination(innerRelation(proof.c), u, gamma)
        val tau0: Hat = IArray.tabulate(128)(j => if j % 4 == 0 then QHat - uGamma else 0L)
        val tau = addLinearForm(tau0, phi, proof.t)
        val lhs = addLinearForm(hatB(params.b(6), z, 6), phi, bz)
        val rhs = hatMul(cNtt, hatSub(hatAdd(tau, proof.tn(0)), proof.h))
        val vPrime = hatSub(lhs, rhs)
        fsLastRound(first, proof.tn, proof.h, v, vPrime) == proof.seed
      }
    }

  /** `openMembership` (`lanes_membership.go:28-47`). */
  private def openMembership(
      params: Params,
      proof: LavProof,
      c: Hat,
      z: Vector[Hat],
      bz: Vector[Hat],
      alpha: Vector[Hat]
  ): Hat =
    val f8 = hatSub(hatB(params.b(8), z, 8), hatMul(c, proof.tn(2)))
    val cubic = (2 until 6).foldLeft(hatMul(c, f8)) { (sum, i) =>
      val f = hatSub(bz(i), hatMul(c, proof.t(i)))
      val term = hatMul(alpha(i - 2), hatMul(hatMul(f, hatAdd(f, c)), hatSub(f, c)))
      hatAdd(sum, term)
    }
    hatSub(hatAdd(cubic, hatB(params.b(7), z, 7)), hatMul(c, proof.tn(1)))

  /** `linearCombination` (`lanes.go:80-91`): A^T gamma and u^T gamma, in the reference's order. */
  private[jvm] def linearCombination(
      a: (Int, Int) => Long,
      u: Int => Long,
      gamma: IArray[Long]
  ): (IArray[Long], Long) =
    val (phi, uGamma) = (0 until 64).foldLeft((IArray.fill(192)(0L), 0L)) {
      case ((phi, uGamma), j) =>
        val g = gamma(j)
        (
          IArray.tabulate(192)(i => hatReduceCoeff(phi(i) + hatProduct(canonicalHat(a(j, i)), g))),
          hatReduceCoeff(uGamma + hatProduct(canonicalHat(u(j)), g))
        )
    }
    (phi.map(v => hatConvert(32 * v)), hatConvert(uGamma))

  /** `addLinearForm` (`lanes.go:94-102`): each of the 192 scalars in its quartic block. */
  private[jvm] def addLinearForm(acc: Hat, phi: IArray[Long], values: Vector[Hat]): Hat =
    hatReduce(IArray.tabulate(128) { j =>
      (0 until 6).foldLeft(acc(j))((s, i) => s + hatProduct(phi(32 * i + j / 4), values(i)(j)))
    })

  /** `fsHash` (`fs.go:16-21`): SHAKE256 of the domain, the label, a zero byte and `initial`. */
  private[jvm] def fsHash(label: String, initial: Bytes): Bytes =
    ascii(Domain + label + "\u0000") ++ initial

  /** `fsStatement` (`fs.go:46-54`). */
  private[jvm] def fsStatement(
      setup: Bytes,
      key: Vector[Poly],
      value: Poly,
      message: Bytes
  ): Bytes =
    Shake256(32)(fsHash("statement", setup), outer(key :+ value), message)

  /** `fsInnerStatement` (`fs.go:63-70`). */
  private[jvm] def fsInnerStatement(outerDigest: Bytes, z: Vector[Poly], f: Poly): Bytes =
    Shake256(32)(fsHash("inner", outerDigest), outer(z :+ f))

  /** `fsFirstRound` (`fs.go:75-85`): its digest, the four membership challenges alpha and the 64
    * linear-relation challenges gamma.
    */
  private[jvm] def fsFirstRound(
      base: Bytes,
      tn0: Hat,
      w: Vector[Hat]
  ): (Bytes, Vector[Hat], IArray[Long]) =
    val seed = Shake256(32)(fsHash("round1", base), hatBytes(tn0 +: w))
    (seed, hats(4, Prg(seed, 0))._1, hatCoefficients(64, Draw.start(Prg(seed, 1)))._1)

  /** `fsLastRound` (`fs.go:89-95`). */
  private[jvm] def fsLastRound(first: Bytes, tn: Vector[Hat], h: Hat, v: Hat, vPrime: Hat): Bytes =
    Shake256(32)(fsHash("round2", first), hatBytes(Vector(tn(1), tn(2), h, v, vPrime)))

  private def ascii(s: String): Bytes = Bytes.wrap(s.getBytes(US_ASCII))

  /** `outerPolyHash` (`fs.go:23-29`): each coefficient as 64 bits little-endian. */
  private def outer(polys: Vector[Poly]): Bytes = words(polys, 8)

  /** `innerPolyHash` and `appendHat` (`fs.go:31-37`, `plus.go:39-43`): 32 bits little-endian. */
  private def hatBytes(polys: Vector[Hat]): Bytes = words(polys, 4)

  /** `appendCRT` (`plus.go:82-88`): per coefficient the residue modulo 61 in a byte, then the p
    * part in 32 bits little-endian.
    */
  private def crtBytes(polys: Vector[Crt]): Bytes =
    bytes(polys.length * 160) { i =>
      val p = polys(i / 160)
      val k = (i % 160) / 5
      val b = i % 5
      if b == 0 then p.q0(k).toByte else (p.p(k) >>> (8 * (b - 1))).toByte
    }

  private def le(x: Long, width: Int): IndexedSeq[Byte] =
    (0 until width).map(i => (x >>> (8 * i)).toByte)

  /** The coefficients of `polys`, all of one size, each in `width` bytes little-endian. */
  private[jvm] def words(polys: Vector[IArray[Long]], width: Int): Bytes =
    val size = polys.headOption.fold(0)(_.length)
    bytes(polys.length * size * width) { i =>
      val c = i / width
      (polys(c / size)(c % size) >>> (8 * (i % width))).toByte
    }
