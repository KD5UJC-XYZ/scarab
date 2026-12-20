// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.crypto.pq.jvm

import scala.annotation.tailrec
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.crypto.Blake2b
import xyz.kd5ujc.scarab.crypto.pq.PqKesScheme

/** Sum6KES over an FN-DSA-512 leaf, in both of gouroboros 21e6ecb575's forms (`SumScheme.Verify`,
  * `kes/sum_leaf.go:505-561`; the schemes `Sum6FNDSA512` and `HashedCompactSum6FNDSA512`,
  * `kes/leaf.go:39-47`), over [[FnDsa512]]. The descent is that of the Ed25519 Sum6KES
  * (`crypto.kes.Sum6Kes`), with the leaf keys of 897 bytes where it has 32. Public inputs only; a
  * prototype, not for production use.
  */
object SumKes:
  private val Depth = 6
  private val HashSize = 32
  private val LeafKey = FnDsa512.KeySize
  private val LeafSignature = FnDsa512.SignatureSize

  /** A subtree's key: the leaf's own at depth 0 in the plain form, a hash above it (`vkSize`,
    * `sum_leaf.go:176-181`).
    */
  private def plainKeySize(depth: Int): Int = if depth == 0 then LeafKey else HashSize

  /** The leaf signature and, at each level from the bottom, the two children's keys (`sigSize`,
    * `sum_leaf.go:183-194`): 2780 bytes at depth 6.
    */
  private def plainSignatureSize(depth: Int): Int =
    LeafSignature + (1 to depth).map(d => 2 * plainKeySize(d - 1)).sum

  /** The leaf signature, the leaf key and one sibling hash per level: 1755 bytes. */
  private val HashedSignatureSize = LeafSignature + LeafKey + Depth * HashSize

  def signatureSize(scheme: PqKesScheme): Int = scheme match
    case PqKesScheme.Sum6FnDsa512              => plainSignatureSize(Depth)
    case PqKesScheme.HashedCompactSum6FnDsa512 => HashedSignatureSize

  /** Whether `signature` is valid for `message` at `period` under the root key `root`. A period
    * outside [0, 64) or a signature of another size is not (`Verify`, `sum_leaf.go:507-518`; the
    * period is unsigned there, so a negative one here is too large there).
    */
  def verify(
      scheme: PqKesScheme,
      root: Bytes,
      period: Long,
      message: Bytes,
      signature: Bytes
  ): Boolean =
    period >= 0L && period < (1L << Depth) && signature.size == signatureSize(scheme) &&
      (scheme match
        case PqKesScheme.Sum6FnDsa512              => plain(Depth, root, period, message, signature)
        case PqKesScheme.HashedCompactSum6FnDsa512 => hashed(root, period, message, signature))

  /** `verify` (`sum_leaf.go:540-561`): at each level the hash of the two children's keys is the
    * key, and the period's bit chooses the child; at the bottom the leaf verifies.
    */
  @tailrec private def plain(
      depth: Int,
      key: Bytes,
      period: Long,
      message: Bytes,
      signature: Bytes
  ): Boolean =
    if depth == 0 then FnDsa512.verify(key, message, signature)
    else
      val child = plainSignatureSize(depth - 1)
      val width = plainKeySize(depth - 1)
      val left = signature.slice(child, child + width)
      val right = signature.slice(child + width, child + 2 * width)
      val half = 1L << (depth - 1)
      if Blake2b.hash256.hash(left ++ right) != key then false
      else if period >= half then
        plain(depth - 1, right, period - half, message, signature.take(child))
      else plain(depth - 1, left, period, message, signature.take(child))

  /** `verifyHashed` (`sum_leaf.go:520-538`): the leaf verifies under the key the signature holds,
    * and that key's leaf hash, combined with the sibling of each level on the side the period's bit
    * says, is the root.
    */
  private def hashed(root: Bytes, period: Long, message: Bytes, signature: Bytes): Boolean =
    val leafKey = signature.slice(LeafSignature, LeafSignature + LeafKey)
    FnDsa512.verify(leafKey, message, signature.take(LeafSignature)) &&
    (0 until Depth).foldLeft(leaf(leafKey)) { (node, level) =>
      val at = LeafSignature + LeafKey + level * HashSize
      val sibling = signature.slice(at, at + HashSize)
      if ((period >>> level) & 1L) == 1L then inner(sibling, node) else inner(node, sibling)
    } == root

  private val LeafPrefix = Bytes.wrap(Array[Byte](0x00))
  private val InnerPrefix = Bytes.wrap(Array[Byte](0x01))

  /** `hashLeaf` (`sum_leaf.go:584-589`): Blake2b-256 of 0x00 and the leaf key. */
  private def leaf(key: Bytes): Bytes = Blake2b.hash256.hash(LeafPrefix ++ key)

  /** `hashNode` (`sum_leaf.go:591-597`): Blake2b-256 of 0x01 and the two children. */
  private def inner(left: Bytes, right: Bytes): Bytes =
    Blake2b.hash256.hash(InnerPrefix ++ left ++ right)
