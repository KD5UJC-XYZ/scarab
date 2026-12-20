// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.crypto.pq.jvm

import org.bouncycastle.crypto.digests.SHAKEDigest
import xyz.kd5ujc.scarab.codec.Bytes

/** SHAKE256 (FIPS 202) over the concatenation of `parts`, the first `length` bytes of its output.
  * The output of a longer call begins with that of a shorter one, so a caller that needs more
  * output asks again for more. The digest is Bouncy Castle's, one per call.
  */
object Shake256:
  def apply(length: Int)(parts: Bytes*): Bytes =
    val digest = new SHAKEDigest(256)
    parts.foreach(p => p.withRange((array, offset, size) => digest.update(array, offset, size)))
    val out = new Array[Byte](length)
    digest.doFinal(out, 0, length)
    Bytes.wrap(out)
