// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.mempack

import cats.syntax.all.*
import scala.collection.immutable.SortedMap
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.protocol.StateLayout

import MemPack.{Failure, MultiAssetFault, Packer, Quantity, Result, Unpacker}

/** How the `tables` file of a snapshot holds the assets of an output, which its format version does
  * not tell (`tablesCodecVersion` is 1 for both, `Storage/LedgerDB/V2/InMemory.hs:219`,
  * ouroboros-consensus ea09ca5b): the layout of the state beside it does.
  */
enum MultiAssetForm derives CanEqual:
  /** The number of assets and the flat representation with offsets ([[MultiAssetRep]]). */
  case Flat

  /** The nested, packed representation of cardano-node 12.0 ([[PackedMultiAsset]]). */
  case Packed

object MultiAssetForm:
  /** The form in the tables of a snapshot whose `state` is of `layout`. */
  def of(layout: StateLayout): MultiAssetForm = layout match
    case StateLayout.Node11_1 | StateLayout.Node11_2 | StateLayout.Leios => Flat
    case StateLayout.Node12                                              => Packed

/** The assets of a value as cardano-node 12.0 packs them (`MemPack (MultiAssetInternal a)`,
  * `eras/mary/impl/src/Cardano/Ledger/Mary/Value.hs:800-925`, cardano-ledger 48bf9494):
  *
  * {{{
  * Length     the number of policies, then per policy, by id descending:
  *   28 bytes   the policy id
  *   Length     the number of its assets, then per asset, by name descending:
  *     1 byte     the length of the name * 4 + w
  *     2^w bytes  the quantity, little endian, in the fewest of 1, 2, 4 or 8 bytes that hold it
  *     the name
  * }}}
  *
  * Names compare by their bytes, a prefix first (`Ord AssetName`, `Value.hs:132-136`). There is no
  * limit on the size, as the flat form's 16-bit offsets set one.
  */
private[ledger] object PackedMultiAsset:
  private val PolicySize = 28
  private val TwoTo64 = BigInt(1) << 64

  /** The longest name whose length fits the six bits the header has for it. */
  private val MaxName = 63

  private final case class Asset(name: Bytes, quantity: Long):
    /** The power of two of the quantity's width in bytes (`sizeBucket`, `Value.hs:779-798`,
      * cardano-ledger 48bf9494).
      */
    val width: Int =
      val bits = 64 - java.lang.Long.numberOfLeadingZeros(quantity)
      if bits <= 8 then 0 else if bits <= 16 then 1 else if bits <= 32 then 2 else 3
    def size: Int = 1 + (1 << width) + name.size

  private def asset(name: Bytes, quantity: BigInt): Result[Asset] =
    if quantity.signum < 0 || quantity.bitLength > 64 then Left(Failure.OutOfRange(Quantity.Asset))
    else if name.size > MaxName then Left(Failure.BadMultiAsset(MultiAssetFault.NameTooLong))
    else Right(Asset(name, quantity.toLong))

  private def descending[A](held: Map[Bytes, A]): Vector[(Bytes, A)] =
    held.toVector.sortBy(_._1)(using Ordering[Bytes].reverse)

  /** The representation of `assets`, none when there is no policy (`compactMaryValue`,
    * `Value.hs:577-590`, cardano-ledger 48bf9494). It holds what the map holds, a zero quantity and
    * a policy without assets among them (`packMultiAssetM`, `Value.hs:853-887`). A policy id that
    * is not of 28 bytes is refused before anything is sized.
    */
  def build(assets: Map[Bytes, Map[Bytes, BigInt]]): Result[Option[Bytes]] =
    descending(assets)
      .traverse((policy, names) =>
        if policy.size != PolicySize then Left(Failure.BadMultiAsset(MultiAssetFault.PolicySize))
        else descending(names).traverse(asset.tupled).map(policy -> _)
      )
      .map(policies => Option.when(policies.nonEmpty)(packed(policies)))

  private def packed(policies: Vector[(Bytes, Vector[Asset])]): Bytes =
    val size = MemPack.varLenSize(policies.size.toLong) + policies.foldMap((_, held) =>
      PolicySize + MemPack.varLenSize(held.size.toLong) + held.foldMap(_.size)
    )
    val out = new Packer(size)
    out.varLen(policies.size.toLong)
    policies.foreach { (policy, held) =>
      out.raw(policy)
      out.varLen(held.size.toLong)
      held.foreach { a =>
        out.tag((a.name.size << 2) | a.width)
        out.littleEndian(a.quantity, 1 << a.width)
        out.raw(a.name)
      }
    }
    out.result

  /** The assets of a representation (`unpackMultiAssetM`, `Value.hs:887-921`, cardano-ledger
    * 48bf9494), which nothing may follow. As the reference does, it keeps a zero quantity and a
    * policy without assets, and reads a quantity in more bytes than it needs. Policies or names
    * that do not descend are refused, where the reference builds its maps in the order read without
    * a look at it (`replicateDistinctDescM`, `libs/cardano-data/src/Data/MapExtras.hs:363-368`), so
    * that of such bytes, which it never writes, it makes a map that does not find its own keys: an
    * Improvement (#1979).
    */
  def read(rep: Bytes): Result[Map[Bytes, Map[Bytes, BigInt]]] =
    val in = Unpacker.of(rep)
    for
      policies <- entries(in, MultiAssetFault.PoliciesNotDescending)(
        in.raw(PolicySize)
          .flatMap(policy =>
            entries(in, MultiAssetFault.NamesNotDescending)(readAsset(in)).map(policy -> _)
          )
      )
      _ <- in.finished
    yield policies

  private def readAsset(in: Unpacker): Result[(Bytes, BigInt)] =
    for
      header <- in.tag
      quantity <- in.littleEndian(1 << (header & 3))
      name <- in.raw(header >>> 2)
    // a quantity is a Word64: above 2^63 it reads as a negative Long
    yield name -> (if quantity >= 0 then BigInt(quantity) else BigInt(quantity) + TwoTo64)

  /** A `Length` and that many entries, each key below the one before it. Every entry takes bytes,
    * so a count beyond the input ends at the first entry it does not hold. The map is sorted, so
    * that keys of one hash code cost no more than others.
    */
  private def entries[A](in: Unpacker, fault: MultiAssetFault)(
      entry: => Result[(Bytes, A)]
  ): Result[Map[Bytes, A]] =
    in.length.flatMap(count =>
      (0, Option.empty[Bytes], SortedMap.empty[Bytes, A]).tailRecM[Result, Map[Bytes, A]] {
        case (at, _, held) if at >= count => Right(Right(held))
        case (at, previous, held) =>
          entry.flatMap { (key, value) =>
            if previous.exists(p => Ordering[Bytes].gteq(key, p)) then
              Left(Failure.BadMultiAsset(fault))
            else Right(Left((at + 1, Some(key), held.updated(key, value))))
          }
      }
    )
