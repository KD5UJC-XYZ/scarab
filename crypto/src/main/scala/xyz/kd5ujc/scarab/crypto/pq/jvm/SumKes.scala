// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.crypto.pq.jvm

import scala.annotation.tailrec
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.crypto.Blake2b
import xyz.kd5ujc.scarab.crypto.pq.PqKesScheme
import xyz.kd5ujc.scarab.crypto.pq.PqShim.Failure

/** Sum6KES over a [[KesLeaf]], in both of gouroboros 21e6ecb575's forms (`SumScheme.Verify`,
  * `kes/sum_leaf.go:505-561`): the plain form of cardano-base's `SumKES`, and the hashed compact
  * form (`sum_leaf.go:69-86`). The networks' schemes `Sum6FNDSA512` and `HashedCompactSum6FNDSA512`
  * (`kes/leaf.go:39-47`) are the FN-DSA-512 leaf in the two forms, and gouroboros 30d54e0c51e9's
  * `Sum6MLDSA44` and `HashedCompactSum6MLDSA44` (`kes/leaf.go:53-59`, `sum_leaf.go` unchanged
  * there) the ML-DSA-44 leaf in the two. The descent is that of the Ed25519 Sum6KES
  * (`crypto.kes.Sum6Kes`), with the leaf's key size where it has 32. Public inputs only; a
  * prototype, not for production use.
  */
object SumKes:
  val Depth = 6
  val Periods: Long = 1L << Depth
  private val HashSize = 32

  /** `hashLeaf` (`sum_leaf.go:584-589`): Blake2b-256 of 0x00 and the leaf key. */
  private val LeafPrefix = Bytes.wrap(Array[Byte](0x00))

  /** `hashNode` (`sum_leaf.go:591-597`): Blake2b-256 of 0x01 and the two children. */
  private val InnerPrefix = Bytes.wrap(Array[Byte](0x01))

  /** The two layouts of a signature and of the keys of the tree's nodes. */
  enum Form:
    /** cardano-base's: a node's key is Blake2b-256 of its children's, a leaf's is the leaf key, and
      * the signature carries both children's keys at every level.
      */
    case Plain

    /** gouroboros's hashed compact form: every node key is a 32-byte hash with a prefix that tells
      * a leaf (0x00) from an inner node (0x01), and the signature carries the signing leaf's key
      * and one sibling hash per level.
      */
    case HashedCompact

  /** A Sum6KES: its leaf and its form. */
  final case class Construction(leaf: KesLeaf, form: Form):
    /** A subtree's key: the leaf's own at depth 0 in the plain form, a hash otherwise (`vkSize`,
      * `sum_leaf.go:176-181`).
      */
    def nodeKeySize(depth: Int): Int = form match
      case Form.Plain if depth == 0        => leaf.keySize
      case Form.Plain | Form.HashedCompact => HashSize

    /** `sigSize` (`sum_leaf.go:183-194`) at `depth`: the plain form's leaf signature and two child
      * keys per level, or the hashed form's leaf signature, leaf key and one hash per level.
      */
    def signatureSize(depth: Int): Int = form match
      case Form.Plain => leaf.signatureSize + (1 to depth).map(d => 2 * nodeKeySize(d - 1)).sum
      case Form.HashedCompact => leaf.signatureSize + leaf.keySize + depth * HashSize

    /** The signature size of the whole tree: 2780 and 1755 bytes for FN-DSA-512, 5364 and 3924 for
      * ML-DSA-44.
      */
    def signatureSize: Int = signatureSize(Depth)

    /** The key of a depth-0 node over the leaf key `key` (`leafNode`, `sum_leaf.go:319-325`). */
    def leafNode(key: Bytes): Bytes = form match
      case Form.Plain         => key
      case Form.HashedCompact => Blake2b.hash256.hash(LeafPrefix ++ key)

    /** The key of a node over its children's (`hashPair`, `sum_leaf.go:571-576`). */
    def innerNode(left: Bytes, right: Bytes): Bytes = form match
      case Form.Plain         => Blake2b.hash256.hash(left ++ right)
      case Form.HashedCompact => Blake2b.hash256.hash(InnerPrefix ++ left ++ right)

  object Construction:
    /** The construction of a network's KES scheme (`KESSchemeOf`, `pqcrypto/kes.go:24-35`;
      * gouroboros 30d54e0c51e9 `pqcrypto/kes.go:26-39`). Sum6KES over ML-DSA-44 in the plain form
      * is also CIP-0213's, the layout its "Signature size" specifies.
      */
    def of(scheme: PqKesScheme): Construction = scheme match
      case PqKesScheme.Sum6FnDsa512 => Construction(KesLeaf.FnDsa512, Form.Plain)
      case PqKesScheme.HashedCompactSum6FnDsa512 =>
        Construction(KesLeaf.FnDsa512, Form.HashedCompact)
      case PqKesScheme.Sum6MlDsa44 => Construction(KesLeaf.MlDsa44, Form.Plain)
      case PqKesScheme.HashedCompactSum6MlDsa44 =>
        Construction(KesLeaf.MlDsa44, Form.HashedCompact)

  def signatureSize(scheme: PqKesScheme): Int = Construction.of(scheme).signatureSize

  /** Whether `signature` is valid for `message` at `period` under the root key `root`, in a
    * network's scheme. Its leaf never fails, so its answer is the construction's `Right`.
    */
  def verify(
      scheme: PqKesScheme,
      root: Bytes,
      period: Long,
      message: Bytes,
      signature: Bytes
  ): Either[Failure, Boolean] = verify(Construction.of(scheme), root, period, message, signature)

  /** Whether `signature` is valid for `message` at `period` under the root key `root`. A period
    * outside [0, 64) or a signature of another size is not (`Verify`, `sum_leaf.go:507-518`; the
    * period is unsigned there, so a negative one here is too large there). A leaf library that
    * throws is its `Failure.Defect`.
    */
  def verify(
      construction: Construction,
      root: Bytes,
      period: Long,
      message: Bytes,
      signature: Bytes
  ): Either[Failure, Boolean] =
    if period < 0L || period >= Periods || signature.size != construction.signatureSize then
      Right(false)
    else
      construction.form match
        case Form.Plain         => plain(construction, Depth, root, period, message, signature)
        case Form.HashedCompact => hashed(construction, root, period, message, signature)

  /** `verify` (`sum_leaf.go:540-561`): at each level the hash of the two children's keys is the
    * key, and the period's bit chooses the child; at the bottom the leaf verifies.
    */
  @tailrec private def plain(
      construction: Construction,
      depth: Int,
      key: Bytes,
      period: Long,
      message: Bytes,
      signature: Bytes
  ): Either[Failure, Boolean] =
    if depth == 0 then construction.leaf.verify(key, message, signature)
    else
      val child = construction.signatureSize(depth - 1)
      val width = construction.nodeKeySize(depth - 1)
      val left = signature.slice(child, child + width)
      val right = signature.slice(child + width, child + 2 * width)
      val half = 1L << (depth - 1)
      if construction.innerNode(left, right) != key then Right(false)
      else if period >= half then
        plain(construction, depth - 1, right, period - half, message, signature.take(child))
      else plain(construction, depth - 1, left, period, message, signature.take(child))

  /** `verifyHashed` (`sum_leaf.go:520-538`): the leaf verifies under the key the signature holds,
    * and that key's leaf hash, combined with the sibling of each level on the side the period's bit
    * says, is the root.
    */
  private def hashed(
      construction: Construction,
      root: Bytes,
      period: Long,
      message: Bytes,
      signature: Bytes
  ): Either[Failure, Boolean] =
    val leaf = construction.leaf
    val leafKey = signature.slice(leaf.signatureSize, leaf.signatureSize + leaf.keySize)
    leaf.verify(leafKey, message, signature.take(leaf.signatureSize)).map { verified =>
      verified &&
      (0 until Depth).foldLeft(construction.leafNode(leafKey)) { (node, level) =>
        val at = leaf.signatureSize + leaf.keySize + level * HashSize
        val sibling = signature.slice(at, at + HashSize)
        if ((period >>> level) & 1L) == 1L then construction.innerNode(sibling, node)
        else construction.innerNode(node, sibling)
      } == root
    }
