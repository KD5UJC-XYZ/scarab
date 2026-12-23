// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.crypto.pq.jvm

import cats.syntax.either.*
import java.util.Arrays
import org.bouncycastle.crypto.digests.Blake2bDigest
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.crypto.pq.PqKesScheme
import xyz.kd5ujc.scarab.crypto.pq.PqKesKey.Failure
import xyz.kd5ujc.scarab.crypto.pq.jvm.SumKes.{Construction, Form}

/** Sum6KES signing keys of a network's scheme, in either form, kept as gouroboros 21e6ecb575 keeps
  * them (`SumSecretKey`, `kes/sum_leaf.go:95-110`): the secret key data a key file holds, laid out
  * by `keyGen` (`:250-296`) as, at each level, the child's data, the right child's seed and the two
  * children's keys, so that the active leaf's seed leads it; and the active leaf's key, derived
  * once when the leaf becomes active, as a leaf that is a `keyExpander` is kept (`:49-59`). The
  * data are the library's byte for byte at every period, so a key file evolved here reads there and
  * the other way round. Its signatures verify with [[SumKes.verify]].
  *
  * The leaf is the scheme's ([[KesLeafSigner.of]]): the FN-DSA-512 signer the caller gives, or the
  * JVM's ML-DSA-44 leaf, whose tree, data and key file gouroboros 30d54e0c51e9 lays out as the
  * FN-DSA-512 ones (`sum_leaf.go` is unchanged there), with keys of 1312 bytes at the lowest level
  * of the plain form, and whose active leaf holds its seed ([[KesLeafSigner.MlDsa44]]).
  *
  * The data of a key are erased in place where the reference erases them: the seed of a leaf once
  * it is spent, the seed of a right subtree once the subtree is made from it, the expanded seeds of
  * a level once its children are made, each in the one array its hash was written into, and the
  * hash's input; the copy of the active leaf's seed handed to the leaf once its key is made. What
  * the leaf keeps and erases, and what it does not, [[FnDsaLeafSigner.Jvm]] and
  * [[KesLeafSigner.MlDsa44]] say. Not erased: the message words Bouncy Castle's Blake2b reads each
  * block into (an array local to its `compress`, which does not clear it), the immutable node keys
  * and signatures, which are public, and any copy the JVM makes on its own. A prototype, variable
  * time, not for production use.
  */
object SumKesSigning:
  private val SeedSize = 32

  /** A key of `scheme` at `period`: its data, its 32-byte root key and the active leaf's key, of
    * which the caller owns the array of `data` and the leaf key, and erases both with [[erase]].
    * The key carries its scheme, which lays out its data, so that it is signed and evolved in no
    * other.
    */
  final class Made private[jvm] (
      val scheme: PqKesScheme,
      val period: Int,
      private[jvm] val data: Array[Byte],
      val root: Bytes,
      private[jvm] val leaf: KesLeafSigner.Expanded
  ):
    private[jvm] def construction: Construction = Construction.of(scheme)

    private[jvm] def copied: Made = new Made(scheme, period, data.clone(), root, leaf.copied)

    /** Zeroes the key's data and its leaf key. */
    def erase(): Unit =
      Arrays.fill(data, 0.toByte)
      leaf.erase()

  /** `SecretKeySize` (`sum_leaf.go:196-212`): 2338 bytes for the plain form over FN-DSA-512, 3168
    * over ML-DSA-44, 608 for the hashed form over either.
    */
  def keySize(construction: Construction): Int = keySize(construction, SumKes.Depth)

  /** `skSize`: a seed, and per level a seed and two children's keys. */
  private def keySize(construction: Construction, depth: Int): Int =
    SeedSize + (1 to depth).map(d => SeedSize + 2 * construction.nodeKeySize(d - 1)).sum

  /** The key of `seed` at period 0 (`KeyGen`, `sum_leaf.go:222-248`): what the library's `KeyGen`
    * makes, for the suites, which generate their keys. A seed of another size than 32 bytes is
    * refused as data of another size.
    */
  private[scarab] def generate(
      scheme: PqKesScheme,
      fnDsa: FnDsaLeafSigner,
      seed: Bytes
  ): Either[Failure, Made] =
    val construction = Construction.of(scheme)
    val signer = KesLeafSigner.of(construction.leaf, fnDsa)
    Either
      .cond(seed.size == SeedSize, seed.toArray, Failure.KeyLength(seed.size, SeedSize))
      .flatMap { owned =>
        val data = new Array[Byte](keySize(construction))
        val made = keyGen(construction, signer, SumKes.Depth, owned, data, 0)
        Arrays.fill(owned, 0.toByte)
        erasedOnFailure(data)(made.map((root, leaf) => new Made(scheme, 0, data, root, leaf)))
      }

  /** The key a file holds as `[period, data]` (`SecretKeyFromBytes`, `sum_leaf.go:602-635`): the
    * period, then the data's size, refused in that order (`:606-619`), the root key from the stored
    * keys of the top level's children (`rootKey`, `:637-647`), and the active leaf's key from the
    * seed that leads the data. `data` is copied; its caller erases its own.
    */
  def stored(
      scheme: PqKesScheme,
      fnDsa: FnDsaLeafSigner,
      period: BigInt,
      data: Array[Byte]
  ): Either[Failure, Made] =
    val construction = Construction.of(scheme)
    val signer = KesLeafSigner.of(construction.leaf, fnDsa)
    for
      at <- Either.cond(
        period >= 0 && period < SumKes.Periods,
        period.toInt,
        Failure.PeriodOutOfRange(period)
      )
      _ <- Either.cond(
        data.length == keySize(construction),
        (),
        Failure.KeyLength(data.length, keySize(construction))
      )
      owned = data.clone()
      leaf <- erasedOnFailure(owned)(activeLeaf(signer, owned))
    yield new Made(scheme, at, owned, rootKey(construction, owned), leaf)

  /** The root key of the data of a key of depth 6 (`rootKey`): the top level's two stored keys,
    * combined.
    */
  private def rootKey(construction: Construction, data: Array[Byte]): Bytes =
    val keys = keySize(construction, SumKes.Depth - 1) + SeedSize
    val width = construction.nodeKeySize(SumKes.Depth - 1)
    construction.innerNode(range(data, keys, width), range(data, keys + width, width))

  /** The key of the leaf whose seed leads `data`. */
  private def activeLeaf(
      signer: KesLeafSigner,
      data: Array[Byte]
  ): Either[Failure, KesLeafSigner.Expanded] =
    val seed = Arrays.copyOfRange(data, 0, SeedSize)
    val leaf = signer.expand(seed)
    Arrays.fill(seed, 0.toByte)
    leaf

  /** `message` signed by `key` at its period (`Sign`, `sum_leaf.go:347-368`): the raw signature,
    * [[SumKes.Construction.signatureSize]] bytes.
    */
  def sign(fnDsa: FnDsaLeafSigner, key: Made, message: Bytes): Either[Failure, Bytes] =
    val construction = key.construction
    val signer = KesLeafSigner.of(construction.leaf, fnDsa)
    signed(construction, signer, SumKes.Depth, key.period, key.data, key.leaf, message)

  /** The key of the period after `key` 's (`Update`, `sum_leaf.go:446-477`), in data of its own:
    * `key` is left as it is, for its caller to erase. The last period's key has no next
    * (`PeriodOutOfRange` of the period after it), as the reference's is exhausted.
    */
  def evolved(fnDsa: FnDsaLeafSigner, key: Made): Either[Failure, Made] =
    val signer = KesLeafSigner.of(key.construction.leaf, fnDsa)
    if key.period + 1 >= SumKes.Periods then Left(Failure.PeriodOutOfRange(key.period + 1))
    else
      val data = key.data.clone()
      erasedOnFailure(data)(
        update(key.construction, signer, SumKes.Depth, key.period, data, 0)
          // a period's first leaf is always made by the update; were it not, the seed leading the
          // data is that leaf's
          .flatMap(_.fold(activeLeaf(signer, data))(Right(_)))
          .map(new Made(key.scheme, key.period + 1, data, key.root, _))
      )

  /** `made`, with `data` erased where it failed. */
  private def erasedOnFailure[A](data: Array[Byte])(made: Either[Failure, A]): Either[Failure, A] =
    made.leftMap { failure =>
      Arrays.fill(data, 0.toByte)
      failure
    }

  /** `expandSeed` (`kes/sign.go:209-219`): Blake2b-256 of the separator and the seed, written into
    * the array returned, which is the only one this code makes of it: its caller erases it. The
    * input is erased after the hash; a digest of its own is made for it, so that the hash's output
    * is written into that array and nowhere else (`doFinal` resets the digest, zeroing its buffer
    * and state).
    */
  private def expand(seed: Array[Byte], separator: Byte): Array[Byte] =
    val input = new Array[Byte](1 + SeedSize)
    input(0) = separator
    System.arraycopy(seed, 0, input, 1, SeedSize)
    val digest = new Blake2bDigest(256)
    digest.update(input, 0, input.length)
    val expanded = new Array[Byte](SeedSize)
    digest.doFinal(expanded, 0)
    Arrays.fill(input, 0.toByte)
    expanded

  private def range(data: Array[Byte], from: Int, size: Int): Bytes =
    Bytes.wrap(Arrays.copyOfRange(data, from, from + size))

  /** `keyGen`: the subtree of `seed` at `depth` at its first period written into `data` from `at`,
    * its node key, and its first leaf's key.
    */
  private def keyGen(
      construction: Construction,
      signer: KesLeafSigner,
      depth: Int,
      seed: Array[Byte],
      data: Array[Byte],
      at: Int
  ): Either[Failure, (Bytes, KesLeafSigner.Expanded)] =
    if depth == 0 then
      System.arraycopy(seed, 0, data, at, SeedSize)
      signer.expand(seed).map(leaf => (construction.leafNode(leaf.verifying), leaf))
    else
      val left = expand(seed, 0x01)
      val right = expand(seed, 0x02)
      val child = keySize(construction, depth - 1)
      val width = construction.nodeKeySize(depth - 1)
      val made =
        keyGen(construction, signer, depth - 1, left, data, at).flatMap { (leftKey, leaf) =>
          nodeKey(construction, signer, depth - 1, right)
            .leftMap { failure =>
              leaf.erase()
              failure
            }
            .map { rightKey =>
              System.arraycopy(right, 0, data, at + child, SeedSize)
              leftKey.copyTo(data, at + child + SeedSize)
              rightKey.copyTo(data, at + child + SeedSize + width)
              (construction.innerNode(leftKey, rightKey), leaf)
            }
        }
      Arrays.fill(left, 0.toByte)
      Arrays.fill(right, 0.toByte)
      made

  /** `publicKeyFromSeed` (`sum_leaf.go:298-315`): the node key of the subtree of `seed` at `depth`,
    * every leaf key of it made once.
    */
  private def nodeKey(
      construction: Construction,
      signer: KesLeafSigner,
      depth: Int,
      seed: Array[Byte]
  ): Either[Failure, Bytes] =
    if depth == 0 then signer.publicKey(seed).map(construction.leafNode)
    else
      val left = expand(seed, 0x01)
      val right = expand(seed, 0x02)
      val made =
        for
          leftKey <- nodeKey(construction, signer, depth - 1, left)
          rightKey <- nodeKey(construction, signer, depth - 1, right)
        yield construction.innerNode(leftKey, rightKey)
      Arrays.fill(left, 0.toByte)
      Arrays.fill(right, 0.toByte)
      made

  /** `sign` and `signLeaf` (`sum_leaf.go:370-444`): the leaf's signature with the active leaf's key
    * (and that leaf's verifying key, in the hashed form), then from the bottom level up both
    * children's stored keys, or in the hashed form the stored key of the sibling of the child the
    * period is in.
    */
  private def signed(
      construction: Construction,
      signer: KesLeafSigner,
      depth: Int,
      period: Int,
      data: Array[Byte],
      leaf: KesLeafSigner.Expanded,
      message: Bytes
  ): Either[Failure, Bytes] =
    if depth == 0 then
      signer
        .sign(leaf, message)
        .map(signature =>
          construction.form match
            case Form.Plain         => signature
            case Form.HashedCompact => signature ++ leaf.verifying
        )
    else
      val keys = keySize(construction, depth - 1) + SeedSize
      val width = construction.nodeKeySize(depth - 1)
      val half = 1 << (depth - 1)
      val inRight = period >= half
      signed(
        construction,
        signer,
        depth - 1,
        if inRight then period - half else period,
        data,
        leaf,
        message
      ).map(below =>
        construction.form match
          case Form.Plain => below ++ range(data, keys, 2 * width)
          case Form.HashedCompact =>
            below ++ range(data, if inRight then keys else keys + width, width)
      )

  /** `update` (`sum_leaf.go:479-503`): the subtree of `depth` in `data` from `at` moved from
    * `period` to the next, and the key of the leaf that becomes active where this level makes it: a
    * spent left half gives way to the right one, made from the seed kept for it, which is then
    * erased; a spent leaf's seed is erased.
    */
  private def update(
      construction: Construction,
      signer: KesLeafSigner,
      depth: Int,
      period: Int,
      data: Array[Byte],
      at: Int
  ): Either[Failure, Option[KesLeafSigner.Expanded]] =
    if depth == 0 then
      Arrays.fill(data, at, at + SeedSize, 0.toByte)
      Right(None)
    else
      val child = keySize(construction, depth - 1)
      val half = 1 << (depth - 1)
      if period + 1 < half then update(construction, signer, depth - 1, period, data, at)
      else if period + 1 == half then
        val seed = Arrays.copyOfRange(data, at + child, at + child + SeedSize)
        val made = keyGen(construction, signer, depth - 1, seed, data, at)
        Arrays.fill(seed, 0.toByte)
        Arrays.fill(data, at + child, at + child + SeedSize, 0.toByte)
        made.map((_, leaf) => Some(leaf))
      else update(construction, signer, depth - 1, period - half, data, at)
