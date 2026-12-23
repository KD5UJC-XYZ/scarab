// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.crypto.pq.jvm

import scala.annotation.tailrec
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.crypto.pq.{PqAlgorithm, PqKind, PqObject, PqShim}

/** LaV-128-FS key derivation, evaluation and proving as gouroboros 21e6ecb575 computes them: the
  * proving key of `NewProvingKey` (`internal/lav/internal/core/lav.go:64-81`), the proof of `Prove`
  * (`core/lav.go:159-185`) through `roundingProve` (`rounding.go:50-74`), `plusProve`
  * (`plus.go:154-186`) and `lanesProve` (`lanes.go:122-170`), the prover of [[Lav]]'s verifier.
  * Given the proof's 32 coins it is a function, so its proofs are compared byte for byte with the
  * library's, which draws the coins from `crypto/rand` (`ProveWithRand`, `internal/lav/lav.go:
  * 101-110`).
  *
  * It works on the secret key and the proof's masks with branches, table lookups and early exits,
  * and keeps them in arrays nothing erases: variable time, not audited; a prototype, not for
  * production use. It stays in this package, outside the packages whose secret code CRY-1's guard
  * keeps to constant-time routines.
  */
object LavProver:
  import Lav.*
  import LavGaussian.*
  import LavRing.*
  import LavSampling.*

  /** `SeedSize` (`core/lav.go:15`): a proving key's seed and the proof's coins. */
  val SeedSize: Int = 32

  /** `rejectionBound` (`core/lav.go:14`). */
  private val RejectionBound = 33523200L

  /** A proving key (`ProvingKey`, `core/lav.go:46-53`): the ternary secret `s` and the verification
    * key it rounds to.
    */
  final class ProvingKey private[LavProver] (
      private[jvm] val s: Ranked[Poly],
      val verifyingKey: VerifyingKey
  )

  /** `NewProvingKey` (`core/lav.go:64-81`): `s` from the seed's stream, `t` the rounding of A s. */
  def provingKey(params: Params, seed: Bytes): Option[ProvingKey] =
    Option.when(seed.size == SeedSize) {
      val s = ternary(Prg(seed, 0))
      val sNtt = s.map(transformed)
      val t = params.a.map { row =>
        val x = crtDotNtt(row, sNtt)
        crtRound(x.copy(p = pIntt(x.p)))
      }
      ProvingKey(s, VerifyingKey(t))
    }

  private def transformed(p: Poly): Crt =
    val x = toCrt(p)
    x.copy(p = pNtt(x.p))

  /** `Encode` (`pqcrypto/object.go:171-181`) of a LaV body: the header, then the body, which must
    * be of the scheme's size.
    */
  private def lavObject(kind: PqKind, body: Bytes): Either[PqShim.Failure, Bytes] =
    val id = PqAlgorithm.LaV128Fs.id
    val header = Array(PqObject.Version.toByte, (id >>> 8).toByte, id.toByte, kind.tag.toByte)
    PqObject
      .parse(Bytes.wrap(header) ++ body)
      .map(_.encoded)
      .left
      .map(_ => PqShim.Failure.Malformed)

  /** `VRFParams.PublicKeyObject` (`pqcrypto/vrf.go:46-51`): the key object of a 32-byte seed. The
    * library's seed is an array of 32 bytes, so it has no seed of another size; here one is
    * `Malformed`.
    */
  def publicKeyObject(params: Params)(seed: Bytes): Either[PqShim.Failure, Bytes] =
    provingKey(params, seed).toRight(PqShim.Failure.Malformed).flatMap(keyObject)

  /** The key object of a proving key's verification key. */
  def keyObject(key: ProvingKey): Either[PqShim.Failure, Bytes] =
    lavObject(PqKind.PublicKey, key.verifyingKey.bytes)

  /** The output of `message`: the value `Prove` computes before its proof and returns unchanged
    * (`core/lav.go:163-169`), the rounding of b s for the message's b. The library has no
    * evaluation without the proof; this is the same value without one.
    */
  def evaluate(key: ProvingKey, message: Bytes): Poly =
    crtRound(crtDot(hashToCrts(message), key.s.map(toCrt)))

  /** `Output.Bytes` (`core/lav.go:273-277`). */
  def outputBytes(value: Poly): Bytes = words(Vector(value), 4)

  /** `VRFParams.Prove` (`pqcrypto/vrf.go:53-66`) with the proof's coins given: the 128-byte output
    * and the proof object; `Malformed` for a seed or coins of another size than 32 bytes, which the
    * library's arrays cannot be.
    */
  def vrfProve(
      params: Params
  )(seed: Bytes, message: Bytes, coins: Bytes): Either[PqShim.Failure, (Bytes, Bytes)] =
    provingKey(params, seed)
      .toRight(PqShim.Failure.Malformed)
      .flatMap(vrfProveKey(params, _, message, coins))

  /** [[vrfProve]] with the proving key made: the 128-byte output and the proof object of 32 coins;
    * `Malformed` for coins of another size, as `ProveWithRand` refuses a source that gives fewer
    * than 32 (`ReadSeed`'s `io.ReadFull`, `core/lav.go:92-98` and `:191-197`), or where the proof's
    * encoding is not an object of the scheme, as `Encode` returns an error
    * (`pqcrypto/object.go:171-181`).
    */
  def vrfProveKey(
      params: Params,
      key: ProvingKey,
      message: Bytes,
      coins: Bytes
  ): Either[PqShim.Failure, (Bytes, Bytes)] =
    Either.cond(coins.size == SeedSize, (), PqShim.Failure.Malformed).flatMap { _ =>
      val (value, proof) = prove(params, key, message, coins)
      lavObject(PqKind.VrfProof, proof.encoded).map((outputBytes(value), _))
    }

  /** `Prove` (`core/lav.go:159-185`): the output, then attempts from the stream of the coins hedged
    * with the statement (`fsCoins`, `fs.go:56-61`) until one is a proof whose reconstructed
    * commitment passes [[accepted]].
    */
  def prove(params: Params, key: ProvingKey, message: Bytes, coins: Bytes): (Poly, LavProof) =
    val b = hashToCrts(message)
    val sCrt = key.s.map(toCrt)
    val value = crtRound(crtDot(b, sCrt))
    val statement = fsStatement(params.seed, key.verifyingKey.t, value, message)
    val qt = transformedKey(key.verifyingKey)
    val outer = Outer(params, b, value, statement, key.s, sCrt)
    @tailrec def attempt(rng: Prg): LavProof =
      roundingProve(outer, rng) match
        case (Some(proof), _) if accepted(reconstruct(params, proof, qt)) => proof
        case (_, next)                                                    => attempt(next)
    (value, attempt(Prg(Shake256(SeedSize)(fsHash("coins", coins), statement), 0)))

  /** `accepted` (`core/lav.go:134-143`): every coefficient's low part within the bound. */
  private def accepted(w: Vector[Poly]): Boolean =
    w.forall(_.forall { x =>
      val low = x - (((x + (1L << (RoundBits - 1)) - 1) >> RoundBits) << RoundBits)
      ((RejectionBound - low) | (low + RejectionBound)) >= 0
    })

  /** What every attempt of one proof shares: the message's b, the output, the statement and the
    * secret, as polynomials and as residues.
    */
  private final case class Outer(
      params: Params,
      b: Ranked[Crt],
      value: Poly,
      statement: Bytes,
      s: Ranked[Poly],
      sCrt: Ranked[Crt]
  )

  /** `q0Digits` (`rounding.go:8-19`): the digits of x - 30 in the gadget 1, 3, 9, 17 for each x
    * below 61, the one the reference fixes where there are two.
    */
  private val Q0Digits: IArray[IArray[Long]] = IArray(
    (-1, -1, -1, -1),
    (0, -1, -1, -1),
    (1, -1, -1, -1),
    (-1, 0, -1, -1),
    (0, 0, -1, -1),
    (1, 0, -1, -1),
    (-1, 1, -1, -1),
    (0, 1, -1, -1),
    (1, 1, -1, -1),
    (-1, -1, 0, -1),
    (0, -1, 0, -1),
    (1, -1, 0, -1),
    (-1, 0, 0, -1),
    (0, 0, 0, -1),
    (1, 0, 0, -1),
    (-1, 1, 0, -1),
    (0, 1, 0, -1),
    (-1, -1, -1, 0),
    (0, -1, -1, 0),
    (1, -1, -1, 0),
    (-1, 0, -1, 0),
    (0, 0, -1, 0),
    (1, 0, -1, 0),
    (-1, 1, -1, 0),
    (0, 1, -1, 0),
    (1, 1, -1, 0),
    (-1, -1, 0, 0),
    (0, -1, 0, 0),
    (1, -1, 0, 0),
    (-1, 0, 0, 0),
    (0, 0, 0, 0),
    (1, 0, 0, 0),
    (-1, 1, 0, 0),
    (0, 1, 0, 0),
    (1, 1, 0, 0),
    (-1, -1, 1, 0),
    (0, -1, 1, 0),
    (1, -1, 1, 0),
    (-1, 0, 1, 0),
    (0, 0, 1, 0),
    (1, 0, 1, 0),
    (-1, 1, 1, 0),
    (0, 1, 1, 0),
    (1, 1, 1, 0),
    (0, -1, 0, 1),
    (1, -1, 0, 1),
    (-1, 0, 0, 1),
    (0, 0, 0, 1),
    (1, 0, 0, 1),
    (-1, 1, 0, 1),
    (0, 1, 0, 1),
    (1, 1, 0, 1),
    (-1, -1, 1, 1),
    (0, -1, 1, 1),
    (1, -1, 1, 1),
    (-1, 0, 1, 1),
    (0, 0, 1, 1),
    (1, 0, 1, 1),
    (-1, 1, 1, 1),
    (0, 1, 1, 1),
    (1, 1, 1, 1)
  ).map(d => IArray[Long](d._1, d._2, d._3, d._4))

  /** `decomposeQ0` (`rounding.go:21-30`): the row of `x`, zero digits for a value outside it. */
  private def decompose(x: Long): IArray[Long] =
    if x >= 0 && x < Q0 then Q0Digits(x.toInt) else IArray.fill(4)(0L)

  /** The LANES commitment (`Commitment`, `lanes.go:11-14`). */
  private final case class Commitment(t0: Vector[Hat], t: Vector[Hat])

  /** `count` polynomials of `size` samples of `d`, one sampler call each. */
  private def sampled(
      d: Distribution,
      count: Int,
      size: Int,
      rng: Prg
  ): (Vector[IArray[Long]], Prg) =
    (0 until count).foldLeft((Vector.empty[IArray[Long]], rng)) { case ((out, stream), _) =>
      val (p, next) = samples(d, size, stream)
      (out :+ p, next)
    }

  /** `roundingProve` (`rounding.go:50-74`): the rounding's remainder e and its digits with the mask
    * u as the witness, its LANES commitment, then the LANES+ proof; none where it retries.
    */
  private def roundingProve(outer: Outer, rng: Prg): (Option[LavProof], Prg) =
    val e = fromCrt(crtSub(crtDot(outer.b, outer.sCrt), roundToCrt(outer.value)))
    val (u, afterU) = samples(PhiEtaM, 32, rng)
    val m = longs(32)(i => e(i) - Q0 / 2)
    val witness = IArray.from(u.toVector ++ m.toVector ++ e.toVector.flatMap(decompose(_).toVector))
    val (commitment, secret, afterCommit) = lanesCommit(outer.params, witness, afterU)
    plusProve(outer, commitment, secret, m, u, witness, afterCommit)

  /** `lanesCommit` (`lanes.go:59-76`): the 22 short secrets, `t0` and `t` with the witness in the
    * first coefficient of each quartic block of `t`.
    */
  private def lanesCommit(
      params: Params,
      m: IArray[Long],
      rng: Prg
  ): (Commitment, Vector[IArray[Long]], Prg) =
    val (secret, after) = sampled(S1, 22, 128, rng)
    val r = secret.map(shortNtt)
    val t0 = (0 until 7).toVector.map(i => hatB0(params.b0(i), r, i))
    val t = (0 until 6).toVector.map { i =>
      val row = hatB(params.b(i), r, i)
      hatReduce(longs(128) { j =>
        if j % 4 == 0 then row(j) + hatConvert(canonicalHat(m(32 * i + j / 4))) else row(j)
      })
    }
    (Commitment(t0, t), secret, after)

  /** `commitHigh` (`core/lav.go:145-157`): A y in the integers, whose high bits are rho. */
  private def commitHigh(params: Params, y: Ranked[Crt]): Vector[Poly] =
    val yNtt = y.map(x => x.copy(p = pNtt(x.p)))
    params.a.map { row =>
      val x = crtDotNtt(row, yNtt)
      fromCrt(x.copy(p = pIntt(x.p)))
    }

  /** `plusReject` (`plus.go:143-152`): the norm check and the Bernoulli coin of the shift, the coin
    * drawn whatever the norm.
    */
  private def reject(
      z: Vector[Poly],
      shift: Vector[Poly],
      bound: Long,
      d: Distribution,
      rng: Prg
  ): (Boolean, Prg) =
    val exponent = z.indices.foldLeft(0L) { (e, i) =>
      sumOver(0, shift(i).length)(j => shift(i)(j) * (shift(i)(j) - 2 * z(i)(j))) + e
    }
    val bad =
      z.foldLeft(0L)((mask, p) => p.foldLeft(mask)((acc, x) => acc | (bound - x) | (x + bound)))
    val (coin, next) = rejection(d, exponent, rng)
    (((bad >>> 63) | (coin >>> 63)) != 0, next)

  /** `plusProve` (`plus.go:154-186`): masks y until the response passes both rejections, then the
    * LANES proof of the inner relation; none where `lanesProve` retries.
    */
  private def plusProve(
      outer: Outer,
      com: Commitment,
      secret: Vector[IArray[Long]],
      m: Poly,
      u: Poly,
      witness: IArray[Long],
      rng: Prg
  ): (Option[LavProof], Prg) =
    val params = outer.params
    val prefixBytes = prefix(params, outer.b, outer.value, com.t0, com.t, outer.statement)
    val bu = crtMul(NegativeOne, toCrt(u))
    @tailrec def attempt(stream: Prg): (Option[LavProof], Prg) =
      val (y, afterY) = Ranked.unfold(stream)(samples(PhiEta, 32, _))
      val yCrt = y.map(toCrt)
      val w = crtAdd(crtDot(outer.b, yCrt), bu)
      val (c, digest) = outerChallenge(prefixBytes, w, highBits(commitHigh(params, yCrt)))
      val cs = outer.s.map(polyMul(c, _))
      val z = y.zipWith(cs)(polyAdd)
      val cm = polyMul(c, m)
      val f = polyAdd(u, cm)
      val (rejectZ, afterZ) = reject(z.toVector, cs.toVector, LavProof.PhiEtaBound, PhiEta, afterY)
      if rejectZ then attempt(afterZ)
      else
        val (rejectF, afterF) =
          reject(Vector(f), Vector(cm), LavProof.PhiEtaMBound, PhiEtaM, afterZ)
        if rejectF then attempt(afterF)
        else
          val target: Int => Long = j => if j < 32 then f(j) else 0L
          val base = fsInnerStatement(digest, z.toVector, f)
          val (lanes, last) =
            lanesProve(params, innerRelation(c), target, secret, witness, afterF, base)
          (lanes.map(l => LavProof.built(c, z, f, com.t0, com.t, l.tn, l.h, l.seed, l.z)), last)
    attempt(rng)

  /** The LANES part of the proof (`LanesProof`, `lanes.go:18-27`, without the masks it does not
    * carry).
    */
  private final case class Lanes(tn: Vector[Hat], h: Hat, seed: Bytes, z: Vector[IArray[Long]])

  /** Entry `k` of the product in Z[X]/(X^128 + 1). */
  private def negacyclic128(a: IArray[Long], b: IArray[Long], k: Int): Long =
    sumOver(0, k + 1)(i => a(i) * b(k - i)) - sumOver(k + 1, 128)(i => a(i) * b(k + 128 - i))

  /** `lanesProve` (`lanes.go:122-170`). The responses are `int16` there, `shortMul` and the sum
    * with y wrapping modulo 2^16; reducing the exact sum once gives the same value, since the
    * reduction is a ring map.
    */
  private def lanesProve(
      params: Params,
      a: (Int, Int) => Long,
      u: Int => Long,
      secret: Vector[IArray[Long]],
      m: IArray[Long],
      rng: Prg,
      base: Bytes
  ): (Option[Lanes], Prg) =
    val (g, afterG) = hatCoefficients(127, Draw.start(rng))
    val gNtt = hatNtt(longs(128)(i => if i == 0 then 0L else g(i - 1)))
    val r = secret.map(shortNtt)
    val tn0 = hatAdd(hatB(params.b(6), r, 6), gNtt)
    val (y, afterY) = sampled(S2, 22, 128, afterG.end)
    val yNtt = y.map(shortNtt)
    val w = (0 until 7).toVector.map(i => hatB0(params.b0(i), yNtt, i))
    val by = (0 until 6).toVector.map(i => hatB(params.b(i), yNtt, i))
    val (first, alpha, gamma) = fsFirstRound(base, tn0, w)
    val (tn1, tn2, v) = proveMembership(params, m, r, yNtt, by, alpha)
    val (phi, uGamma) = linearCombination(a, u, gamma)
    val h = longs(128) { j =>
      if j % 4 != 0 then gNtt(j)
      else
        val k = j / 4
        hatReduceCoeff(
          gNtt(j) + QHat - uGamma +
            sumOver(0, 6)(i => hatProduct(phi(32 * i + k), hatConvert(canonicalHat(m(32 * i + k)))))
        )
    }
    val vPrime = addLinearForm(hatB(params.b(6), yNtt, 6), phi, by)
    val tn = Vector(tn0, tn1, tn2)
    val seed = fsLastRound(first, tn, h, v, vPrime)
    val c = challenge(Prg(seed, 2))
    val z = secret
      .lazyZip(y)
      .map((s, mask) => longs(128)(k => (negacyclic128(c, s, k) + mask(k)).toShort.toLong))
    val norm = z.foldLeft(0L)((acc, p) => p.foldLeft(acc)((sum, x) => sum + x * x))
    (Option.when(norm < LanesNormBound)(Lanes(tn, h, seed, z)), afterY)

  /** `proveMembership` (`lanes_membership.go:5-26`): the commitments to the cubic X (X - 1) (X + 1)
    * of the digit coefficients at the masks.
    */
  private def proveMembership(
      params: Params,
      m: IArray[Long],
      r: Vector[Hat],
      y: Vector[Hat],
      by: Vector[Hat],
      alpha: Vector[Hat]
  ): (Hat, Hat, Hat) =
    val start = (hatB(params.b(7), r, 7), hatB(params.b(8), r, 8), hatB(params.b(7), y, 7))
    val (t1, t2, v) = (2 until 6).foldLeft(start) { case ((t1, t2, v), i) =>
      val ab = hatMul(alpha(i - 2), by(i))
      val abb = hatMul(ab, by(i))
      val abbb = hatMul(abb, by(i))
      def s(j: Int) = m(32 * i + j / 4)
      (
        longs(128)(j => t1(j) + 3 * QHat - 3 * s(j) * abb(j)),
        longs(128)(j => t2(j) + QHat + (3 * s(j) * s(j) - 1) * ab(j)),
        longs(128)(j => v(j) + abbb(j))
      )
    }
    (hatAdd(t1, hatB(params.b(8), y, 8)), hatReduce(t2), hatReduce(v))
