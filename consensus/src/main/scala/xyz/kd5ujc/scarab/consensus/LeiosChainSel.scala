// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.consensus

import scala.collection.immutable.SortedSet
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.ledger.Block
import xyz.kd5ujc.scarab.protocol.{EbHash, EbPoint}
import xyz.kd5ujc.scarab.protocol.LeiosWord.Word64

/** Whether a block's body carries a Leios certificate. */
enum LeiosCert derives CanEqual:
  /** It does: the block certifies the endorser block its predecessor announced. */
  case Carried

  /** It does not, or the block is of an era without Leios. */
  case Absent

/** What chain selection reads of a block for the acquired-endorser-block gate: the two Leios fields
  * of the reference's VolatileDB `BlockInfo`, `biHasLeiosCert` and `biLeiosAnnouncedEb`
  * (ouroboros-consensus 2416493b `Storage/VolatileDB/API.hs:189-215`), taken from the block as
  * `extractBlockInfo` takes them (`Storage/VolatileDB/Impl/Parser.hs:119-140`): the certificate of
  * the body (`blockLeiosCert`) and the endorser block the header announces
  * (`headerLeiosAnnouncement`), both of a Dijkstra block only
  * (`ouroboros-consensus-cardano/.../Cardano/Block.hs:1605-1615`).
  */
final case class LeiosBlockInfo(cert: LeiosCert, announced: Option[EbHash])

object LeiosBlockInfo:
  /** A block of an era without Leios. */
  val Absent: LeiosBlockInfo = LeiosBlockInfo(LeiosCert.Absent, None)

  def of(block: Block): LeiosBlockInfo = block match
    case b: Block.Dijkstra =>
      LeiosBlockInfo(
        b.block.leiosCertificate.fold(LeiosCert.Absent)(_ => LeiosCert.Carried),
        b.block.header.leios.announcement.map(_.hash)
      )
    case _: Block.Shelley | _: Block.Byron => Absent

/** The endorser block points whose closure the store holds (`AcquiredEbs`, ouroboros-consensus
  * a65b396b `ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/Storage/ChainDB/Impl/
  * Leios.hs:92-123`): each point acquired, its slot and endorser block's hash, and the slot the set
  * was last pruned to, below which no point is recorded, so that an acquisition that arrives after
  * a pruning cannot undo it.
  */
final case class AcquiredLeiosEbs private (points: SortedSet[EbPoint], prunedSlot: BigInt):
  /** `isAcquiredEb`. */
  def contains(point: EbPoint): Boolean = points.contains(point)

  /** `insertAcquiredEb`: the point recorded, none where it is older than the pruning. */
  def inserted(point: EbPoint): Option[AcquiredLeiosEbs] =
    Option.unless(point.slot.toBigInt < prunedSlot)(copy(points = points + point))

  /** `pruneAcquiredEbs`: without every point older than the immutable tip's slot, which the set is
    * then pruned to; `None` if nothing changed (or the tip is the origin).
    */
  def pruned(immutableTip: Option[BigInt]): Option[AcquiredLeiosEbs] =
    immutableTip.flatMap { tip =>
      val (gone, kept) = points.partition(_.slot.toBigInt < tip)
      val at = tip.max(prunedSlot)
      Option.when(gone.nonEmpty || at != prunedSlot)(AcquiredLeiosEbs(kept, at))
    }

object AcquiredLeiosEbs:
  private given Ordering[EbPoint] =
    Ordering.by[EbPoint, (BigInt, String)](p => (p.slot.toBigInt, p.hash.bytes.hex))

  val empty: AcquiredLeiosEbs = AcquiredLeiosEbs(SortedSet.empty, BigInt(0))

  /** `mkAcquiredEbs`: the completed points of the store's scan at open. */
  def of(points: Vector[EbPoint]): AcquiredLeiosEbs =
    points.foldLeft(empty)((acquired, p) => acquired.inserted(p).getOrElse(acquired))

/** What the gate reads of a block of the forest: its slot, its predecessor's hash (none: genesis)
  * and its Leios fields (`BlockInfo` 's `biSlotNo`, `biPrevHash` and `biLeios`).
  */
final case class LeiosForestBlock(slot: BigInt, prevHash: Option[Bytes], info: LeiosBlockInfo)

/** The acquired-endorser-block gate of chain selection (ouroboros-consensus 2416493b
  * `Storage/ChainDB/Impl/ChainSel.hs:1778-1844`): a ranking block whose certificate references an
  * endorser block whose closure is not acquired is hidden from candidate construction, both as a
  * tip and as a successor, as invalid blocks are, but only until the closure is acquired.
  */
object LeiosCertGate:
  /** `isUnacquiredCertRB` (`ChainSel.hs:1796-1821` at ouroboros-consensus 2416493b): `lookup` is
    * the raw forest, so that the predecessor's announcement is read whatever else hides it.
    *
    *   - a block not in the forest, or without a certificate, is not hidden;
    *   - a certifying block on genesis certifies nothing, and is hidden;
    *   - one whose predecessor is not in the forest or announced nothing is hidden;
    *   - otherwise it is hidden unless its predecessor's endorser block is acquired.
    */
  def unacquired(acquired: AcquiredLeiosEbs, lookup: Bytes => Option[LeiosForestBlock])(
      hash: Bytes
  ): Boolean =
    lookup(hash) match
      case None                                                                  => false
      case Some(LeiosForestBlock(_, _, LeiosBlockInfo(LeiosCert.Absent, _)))     => false
      case Some(LeiosForestBlock(_, None, LeiosBlockInfo(LeiosCert.Carried, _))) => true
      // the certified point: the predecessor's slot and the endorser block it announced
      // (`isParkedCertRB`'s `certified`, ouroboros-consensus a65b396b
      // `Storage/ChainDB/Impl/Leios.hs:147-153`)
      case Some(LeiosForestBlock(_, Some(previous), LeiosBlockInfo(LeiosCert.Carried, _))) =>
        lookup(previous)
          .flatMap(p => p.info.announced.map(eb => EbPoint(Word64.clamped(p.slot), eb)))
          .forall(point => !acquired.contains(point))

  /** The hashes of `forest` the gate hides (`ignoreUnacquiredCertRB`, `ignoreUnacquiredCertRBSuc`,
    * `ChainSel.hs:1828-1844` at ouroboros-consensus 2416493b).
    */
  def hidden(acquired: AcquiredLeiosEbs, forest: Map[Bytes, LeiosForestBlock]): Set[Bytes] =
    forest.keysIterator.filter(unacquired(acquired, forest.get)).toSet

  /** The ranking blocks parked on `eb`: the certifying successors, not known invalid, of the blocks
    * of `forest` that announce it (`reprocessPoints` of `chainSelReprocessLeiosEb`,
    * `ChainSel.hs:654-673` at ouroboros-consensus 2416493b).
    */
  def parkedOn(
      eb: EbHash,
      forest: Map[Bytes, LeiosForestBlock],
      invalid: Bytes => Boolean
  ): Set[Bytes] =
    val announcers = forest.collect {
      case (hash, LeiosForestBlock(_, _, LeiosBlockInfo(_, Some(announced)))) if announced == eb =>
        hash
    }.toSet
    forest.collect {
      case (hash, LeiosForestBlock(_, Some(previous), LeiosBlockInfo(LeiosCert.Carried, _)))
          if announcers(previous) && !invalid(hash) =>
        hash
    }.toSet
