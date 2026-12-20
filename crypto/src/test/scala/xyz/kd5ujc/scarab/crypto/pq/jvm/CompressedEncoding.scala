// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.crypto.pq.jvm

import xyz.kd5ujc.scarab.codec.Bytes

/** The compressed encoding of an FN-DSA-512 s2, as go-fn-dsa v0.3.0's `comp_encode` writes it
  * (`fndsa/codec.go:144-189`), for crafting signatures: per coefficient a sign bit, the low 7 bits
  * of its absolute value, the high bits in unary ended by a one, least significant bit first.
  */
object CompressedEncoding:
  /** The bytes of a signature after its header and nonce. */
  val Size: Int = FnDsa512.SignatureSize - 1 - FnDsa512.NonceSize

  /** `coefficients` encoded, cut or zero-padded to `size` bytes; `minusZero` marks the coefficients
    * written as -0.
    */
  def apply(coefficients: Seq[Int], size: Int = Size, minusZero: Set[Int] = Set.empty): Bytes =
    val bits = coefficients.zipWithIndex.flatMap { (x, i) =>
      val w = math.abs(x)
      Vector(x < 0 || minusZero(i)) ++ (0 until 7).map(b => ((w >> b) & 1) == 1) ++
        Vector.fill(w >> 7)(false) :+ true
    }
    Bytes.wrap(
      Array.tabulate(size)(j =>
        (0 until 8)
          .foldLeft(0)((byte, b) =>
            if bits.lift(8 * j + b).contains(true) then byte | (1 << b) else byte
          )
          .toByte
      )
    )

  /** `signature` with its compressed part replaced by 512 coefficients of 700, which take 896 bytes
    * where a signature has 625: the data runs past the buffer.
    */
  def runningPastEnd(signature: Bytes): Bytes =
    signature.take(1 + FnDsa512.NonceSize) ++ apply(Vector.fill(512)(700))
