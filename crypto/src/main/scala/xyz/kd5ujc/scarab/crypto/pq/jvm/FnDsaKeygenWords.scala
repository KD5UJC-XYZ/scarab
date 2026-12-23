// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.crypto.pq.jvm

import scala.annotation.tailrec

/** The working storage of FN-DSA key generation ([[FnDsaKeygen]]) and the loops over it. go-fn-dsa
  * v0.3.0 computes in place, in one buffer of 32-bit words (`tmp`, 5n words) and one of fixed-point
  * values (`tmp_fxr`, 2.5n), and hands its functions slices of them at offsets that overlap from
  * one step to the next (`fndsa/kgen.go:37-45`, the layouts of `kgen_ntru.go`): (f, g) of a deeper
  * level saved at the end of `tmp` and read back later, F of the deeper level at its start. The
  * port keeps that layout, offset for offset, so that every value is read from where the reference
  * wrote it.
  *
  * FUN-2: a kept imperative site, the arrays written in place being the reference's own working
  * storage ([[FnDsaKeygen]] says why it is mirrored rather than rewritten), and kept for (a), the
  * cost of key generation; its measurement is not yet recorded in `docs/performance`. The arrays
  * are made by one call of [[FnDsaKeygen.keygen]] and never leave it; the loops are tail-recursive,
  * with no `var` and no `while`. Variable time, a prototype, not for production use.
  */
private[jvm] object FnDsaKeygenWords:
  /** The Go slice `array[offset:]` of 32-bit words: an `Int` holds a `uint32`'s bits. */
  final class Words(val array: Array[Int], val offset: Int):
    inline def apply(i: Int): Int = array(offset + i)
    inline def update(i: Int, value: Int): Unit = array(offset + i) = value
    def from(k: Int): Words = Words(array, offset + k)

    /** Go's `len` of the slice: to the end of the array. */
    def length: Int = array.length - offset

  /** The Go slice `array[offset:]` of fixed-point values (`fxr`, a `uint64` in two's complement).
    */
  final class Fixed(val array: Array[Long], val offset: Int):
    inline def apply(i: Int): Long = array(offset + i)
    inline def update(i: Int, value: Long): Unit = array(offset + i) = value
    def from(k: Int): Fixed = Fixed(array, offset + k)

  /** A `uint32` widened to `uint64`. */
  inline def u64(x: Int): Long = x & 0xffffffffL

  /** The top bit of a word extended to a full mask (`tbmask`, `kgen_mp31.go:37-39`). */
  inline def tbmask(x: Int): Int = x >> 31

  /** Go's `copy(dst, src)` of `length` words, overlapping or not, as `memmove`. */
  def copyWords(dst: Words, src: Words, length: Int): Unit =
    System.arraycopy(src.array, src.offset, dst.array, dst.offset, length)

  /** `body` for each index from `from` until `until`, in order. */
  inline def each(from: Int, until: Int)(inline body: Int => Unit): Unit =
    @tailrec def go(i: Int): Unit = if i < until then
      body(i)
      go(i + 1)
    go(from)

  /** `body` for each index from `from` down to `to`, both included. */
  inline def eachDown(from: Int, to: Int)(inline body: Int => Unit): Unit =
    @tailrec def go(i: Int): Unit = if i >= to then
      body(i)
      go(i - 1)
    go(from)

  /** `step` folded over the indices from `from` until `until`, from `initial`, with no boxing. */
  inline def foldInts(from: Int, until: Int, initial: Int)(inline step: (Int, Int) => Int): Int =
    @tailrec def go(i: Int, acc: Int): Int = if i >= until then acc else go(i + 1, step(acc, i))
    go(from, initial)

  /** [[foldInts]] for a `Long` accumulator. */
  inline def foldLongs(from: Int, until: Int, initial: Long)(
      inline step: (Long, Int) => Long
  ): Long =
    @tailrec def go(i: Int, acc: Long): Long = if i >= until then acc else go(i + 1, step(acc, i))
    go(from, initial)

  /** Whether `p` holds at every index from `from` until `until`, the first failure ending it. */
  inline def all(from: Int, until: Int)(inline p: Int => Boolean): Boolean =
    @tailrec def go(i: Int): Boolean =
      if i >= until then true else if p(i) then go(i + 1) else false
    go(from)
