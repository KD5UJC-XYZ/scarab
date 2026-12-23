// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.crypto.pq.jvm

import javax.crypto.Cipher
import javax.crypto.spec.SecretKeySpec
import scala.annotation.tailrec
import xyz.kd5ujc.scarab.codec.Bytes

/** LaV-128-FS's randomness as gouroboros 21e6ecb575 draws it (`internal/lav/internal/core/
  * random.go`): an AES-256-CTR stream per 32-byte seed and 64-bit nonce, read through draw sessions
  * of 64-byte blocks, and SHAKE256 for hashing a message to the outer ring. The proving key's
  * secret is drawn here too ([[ternary]]), by a loop that branches on the stream: variable time; a
  * prototype, not for production use.
  */
private[jvm] object LavSampling:
  import LavRing.*

  /** The AES-256-CTR stream of `newPRG` (`random.go:16-24`): the counter block is the nonce
    * little-endian in its first 8 bytes and a big-endian count in its last 8, from 0.
    */
  final case class Prg(seed: Bytes, nonce: Long, blocks: Long):
    /** The nonce and the count alone: the seed may be secret (the proving key's, a proof's). */
    override def toString: String = s"LavSampling.Prg(<secret>, $nonce, $blocks)"

    /** The 64 bytes of the stream from block `index` on, four AES blocks (`fill`,
      * `random.go:26-31`).
      */
    def block(index: Long): IArray[Byte] =
      val counters = (0 until 4).flatMap(j =>
        (0 until 8).map(b => (nonce >>> (8 * b)).toByte) ++
          (0 until 8).map(b => ((4 * index + j) >>> (8 * (7 - b))).toByte)
      )
      IArray.unsafeFromArray(Prg.ecb(seed, counters.toArray))

    /** The next `size` bytes of the stream, a whole number of 64-byte blocks (`fill`,
      * `random.go:26-31`, as the samplers that fill whole batches call it), and the stream after.
      */
    def take(size: Int): (IArray[Byte], Prg) =
      val count = size / 64
      val counters = (0 until 4 * count).flatMap(j =>
        (0 until 8).map(b => (nonce >>> (8 * b)).toByte) ++
          (0 until 8).map(b => ((4 * blocks + j) >>> (8 * (7 - b))).toByte)
      )
      (IArray.unsafeFromArray(Prg.ecb(seed, counters.toArray)), copy(blocks = blocks + count))

  object Prg:
    def apply(seed: Bytes, nonce: Long): Prg = Prg(seed, nonce, 0L)

    /** AES-256 on independent blocks: the JDK's cipher, made and used within the call (FUN-2, a
      * third-party API).
      */
    private def ecb(key: Bytes, blocks: Array[Byte]): Array[Byte] =
      val cipher = Cipher.getInstance("AES/ECB/NoPadding")
      cipher.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(key.toArray, "AES"))
      cipher.doFinal(blocks)

  /** A draw session (`draw`, `random.go:33-46`): a draw of `width` bytes that would cross the end
    * of the current 64-byte block starts the next block, the rest of the current one unused.
    */
  final case class Draw(prg: Prg, buffer: IArray[Byte], position: Int):
    def apply(width: Int): (Long, Draw) =
      val next =
        if position + width > 64 then
          Draw(prg.copy(blocks = prg.blocks + 1), prg.block(prg.blocks), 0)
        else this
      val value = (0 until width).foldLeft(0L)((v, i) =>
        v | ((next.buffer(next.position + i) & 0xffL) << (8 * i))
      )
      (value, next.copy(position = next.position + width))

    /** The stream as the session leaves it, for a session the next sampler starts. */
    def end: Prg = prg

  object Draw:
    def start(prg: Prg): Draw = Draw(prg, IArray.fill(64)(0.toByte), 64)

  /** `drawBelow` (`random.go:48-55`). */
  @tailrec def below(draw: Draw, width: Int, limit: Long): (Long, Draw) =
    val (x, next) = draw(width)
    if x < limit then (x, next) else below(next, width, limit)

  /** A source of little-endian words, either a draw session or a SHAKE256 stream. */
  trait Source[S]:
    def draw(state: S, width: Int): (Long, S)

  given Source[Draw] = (state, width) => state(width)

  /** `sampleCRTWith` (`random.go:57-64`) of the secret rank's 40 polynomials: per coefficient a
    * residue modulo 61, then one modulo p.
    */
  def crts[S](state: S)(using source: Source[S]): (Ranked[Crt], S) =
    @tailrec def below(s: S, width: Int, limit: Long): (Long, S) =
      val (x, next) = source.draw(s, width)
      if x < limit then (x, next) else below(next, width, limit)
    Ranked.unfold(state) { start =>
      val (coefficients, last) = (0 until 32).foldLeft((Vector.empty[(Long, Long)], start)) {
        case ((out, s), _) =>
          val (q0, s1) = below(s, 1, 244)
          val (p, s2) = below(s1, 5, 1097498362337L)
          (out :+ (q0 % Q0, p % P), s2)
      }
      (Crt(IArray.from(coefficients.map(_._1)), IArray.from(coefficients.map(_._2))), last)
    }

  /** `sampleHatWith` (`random.go:89-94`): 4-byte words below the largest multiple of qhat. */
  def hatCoefficients(count: Int, draw: Draw): (IArray[Long], Draw) =
    val limit = ((1L << 32) / QHat) * QHat
    val (values, last) = (0 until count).foldLeft((Vector.empty[Long], draw)) {
      case ((out, d), _) =>
        val (x, next) = below(d, 4, limit)
        (out :+ (x % QHat), next)
    }
    (IArray.from(values), last)

  /** `sampleHatPolys` (`random.go:100-107`): `count` polynomials in one session. */
  def hats(count: Int, prg: Prg): (Vector[Hat], Prg) =
    val (values, last) = hatCoefficients(128 * count, Draw.start(prg))
    (values.grouped(128).toVector, last.end)

  /** `sampleTernary` (`random.go:80-87`): the secret rank's 40 polynomials of coefficients in {-1,
    * 0, 1}, a byte below 255 modulo 3 each, in one draw session.
    */
  def ternary(prg: Prg): Ranked[Poly] =
    Ranked
      .unfold(Draw.start(prg)) { start =>
        val (values, last) = (0 until 32).foldLeft((Vector.empty[Long], start)) {
          case ((out, d), _) =>
            val (x, next) = below(d, 1, 255)
            (out :+ ((x & 0xffffffffL) % 3 - 1), next)
        }
        (IArray.from(values), last)
      }
      ._1

  /** The SHAKE256 stream of `msg`, read a word at a time (`gCRT`, `random.go:70-78`). */
  final case class Shake(message: Bytes, output: Bytes, position: Int)

  given Source[Shake] = (state, width) =>
    val s =
      if state.position + width <= state.output.size then state
      else state.copy(output = Shake256(2 * state.output.size)(state.message))
    val value = (0 until width).foldLeft(0L)((v, i) =>
      v | (s.output.byteOr(s.position + i)(0L)(b => b & 0xffL) << (8 * i))
    )
    (value, s.copy(position = s.position + width))

  /** `gCRT` (`random.go:70-78`): the secret rank's 40 outer polynomials hashed from `message`. */
  def hashToCrts(message: Bytes): Ranked[Crt] =
    crts(Shake(message, Shake256(Ranked.Size * 32 * 7)(message), 0))._1

  /** `sampleChallenge` (`random.go:109-124`): eleven signed positions in each of four columns, by
    * the reference's partial Fisher-Yates shuffle.
    */
  def challenge(prg: Prg): IArray[Long] =
    val (signs, start) = Draw.start(prg)(6)
    val steps = for
      i <- 0 until 4
      j <- 21 until 32
    yield (i, j)
    @tailrec def position(d: Draw, j: Int): (Int, Draw) =
      val (x, next) = d(1)
      val at = (x & 31).toInt
      if at > j then position(next, j) else (at, next)
    val (out, _, _) = steps.foldLeft((Vector.fill(128)(0L), signs, start)) {
      case ((c, s, d), (i, j)) =>
        val (x, next) = position(d, j)
        val moved = c.updated(4 * j + i, c(4 * x + i))
        (moved.updated(4 * x + i, 1 - 2 * (s & 1)), s >>> 1, next)
    }
    IArray.from(out)
