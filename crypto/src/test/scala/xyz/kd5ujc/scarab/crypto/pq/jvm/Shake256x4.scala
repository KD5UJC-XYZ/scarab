// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.crypto.pq.jvm

import org.bouncycastle.crypto.digests.SHAKEDigest

/** go-fn-dsa v0.3.0's test generator `shake256x4` (`fndsa/util_test.go:52-122`): four SHAKE256 of
  * the seed and a byte 0 to 3, read 136 bytes each at a refill and interleaved eight bytes at a
  * time into a buffer of 544; a read of two or eight bytes that would pass the buffer's end refills
  * it and drops what was left. Ported so that the reference's own floating-point and FFT tests run
  * on the same inputs. Test code: it keeps its state in place.
  */
final class Shake256x4(seed: Array[Byte]):
  private val states: Vector[SHAKEDigest] = Vector.tabulate(4) { i =>
    val d = new SHAKEDigest(256)
    d.update(seed, 0, seed.length)
    d.update(i.toByte)
    d
  }
  private val buffer = new Array[Byte](4 * 136)
  private var pointer = buffer.length

  private def refill(): Unit =
    val chunk = new Array[Byte](136)
    for i <- 0 until 4 do
      states(i).doOutput(chunk, 0, 136)
      for j <- 0 until 17 do System.arraycopy(chunk, 8 * j, buffer, (i << 3) + (j << 5), 8)
    pointer = 0

  private def at(i: Int): Long = buffer(i) & 0xffL

  def nextU8(): Int =
    if pointer == buffer.length then refill()
    pointer += 1
    at(pointer - 1).toInt

  def nextU16(): Int =
    if pointer >= buffer.length - 1 then refill()
    pointer += 2
    (at(pointer - 2) | (at(pointer - 1) << 8)).toInt

  def nextU64(): Long =
    if pointer >= buffer.length - 7 then refill()
    pointer += 8
    (0 until 8).foldLeft(0L)((x, i) => x | (at(pointer - 8 + i) << (8 * i)))
