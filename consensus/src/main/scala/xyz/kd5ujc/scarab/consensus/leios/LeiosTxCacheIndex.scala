// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.consensus.leios

import cats.syntax.all.*
import scala.collection.immutable.{SortedMap, SortedSet}
import xyz.kd5ujc.scarab.consensus.leios.fetch.ArrivalBytes
import xyz.kd5ujc.scarab.consensus.leios.LeiosOrders.{ebPointOrdering, txHashOrdering}
import xyz.kd5ujc.scarab.ledger.era.Version
import xyz.kd5ujc.scarab.protocol.{EbPoint, LeiosTxHash, TxLocation}
import xyz.kd5ujc.scarab.protocol.LeiosWord.Word64

/** The major protocol version a transaction was validated under, as the LeiosTxCache records it
  * (`VersionWord16`, `newtype VersionWord16 = MkVersionWord16 Word16`,
  * `Ouroboros/Consensus/Ledger/SupportsMempool.hs:329-331`, ouroboros-consensus a65b396b; the
  * `TxValidated` of `Leios/TxCache/API.hs:155-162`): the mempool's ledger's
  * (`tickedLedgerMajorProtocolVersionWord16`, `Mempool/Init.hs:123-128`), the forge's ticked
  * state's (`validatedUnder`, `Shelley/Ledger/Forge.hs:112-115`) and the voter's state's
  * (`Shelley/Leios.hs:221-223`). A closure's transaction is reapplied only when the cache holds it
  * validated under that very version (`Leios/Voting.hs:472-474`).
  */
opaque type VersionWord16 = Int

object VersionWord16:
  /** `toVersionWord16` (`SupportsMempool.hs:333-338`, ouroboros-consensus a65b396b): a major
    * version's word, total as the ledger's versions are below 2^16 ([[Version.Max]]).
    */
  def toVersionWord16(major: Version): VersionWord16 = major.value

  extension (v: VersionWord16) def value: Int = v

  given CanEqual[VersionWord16, VersionWord16] = CanEqual.derived

/** Whether a transaction the cache holds was applied, and what it records of it (`TxState`,
  * `Leios/TxCache/API.hs:155-162` at ouroboros-consensus d6856cd1).
  */
enum TxState[+A, +V] derives CanEqual:
  /** Fetched, but applied neither by the mempool nor by the voting thread. */
  case Inserted(payload: A)

  /** Applied, with what it was applied under. */
  case Validated(validated: V)

/** What the cache held of a transaction before it landed (`TxArrivalPrior`,
  * `Leios/TxCache/API.hs:176-186` at d6856cd1).
  */
enum TxArrivalPrior derives CanEqual:
  /** The point it landed at is not retained: evicted, or its body ignored as too old. */
  case Evicted

  case WasAbsent, WasHeld

/** What the cache held of a body's transactions as it took the body in
  * (`LeiosTxCacheInsertBodySummary`, filled by `summarise`, `Leios/TxCache/Reference.hs:189-208` at
  * d6856cd1): the transactions it lists, how many of them are held and how many validated, and the
  * transactions the cache holds. The capacity the reference reports beside them is one constant
  * ([[LeiosTxCacheIndex.ReportedCapacity]]).
  */
final case class InsertBodySummary(txsInEb: Int, acquired: Int, validated: Int, cacheTxCount: Int)
    derives CanEqual

/** A transaction the index holds (`TrackedTx`, `Leios/TxCache/Reference.hs:77-88` at d6856cd1).
  *
  * @param youngestReference
  *   the youngest retained point it landed at, or whose body was taken in while the index held it
  *   and lists it. Points are evicted oldest first, so it is forgotten with this one.
  * @param location
  *   the youngest retained point it landed at, with its offset there
  */
final case class TrackedTx[+A, +V](
    youngestReference: EbPoint,
    state: TxState[A, V],
    location: Option[TxLocation]
)

/** The LeiosTxCache's index (`LeiosTxCacheIndex`, `Leios/TxCache/Reference.hs:62-75` at
  * ouroboros-consensus d6856cd1), the reference implementation's pure index: the bodies taken in at
  * the [[LeiosTxCacheIndex.MaxPointCount]] youngest points, and the transactions they list that a
  * write landed. `A` is what is recorded of a transaction fetched and not applied, `V` of one
  * applied.
  *
  * Its records are hints. A location may name bytes the store deleted since, which costs a fetch:
  * the store copies a fill only where its bytes hash to the transaction listed (`Leios/TxCache.hs`
  * 22-34).
  *
  * Two points of one endorser block are two entries. Invariant: at most
  * [[LeiosTxCacheIndex.MaxPointCount]] points. The constructor is private, so only the operations
  * below make an index.
  *
  * @param prunedSlot
  *   the greatest slot [[evictOlderThan]] has pruned to, 0 before any
  * @param pointState
  *   the retained points, each with the transactions its body lists, in its order
  */
final case class LeiosTxCacheIndex[A, V] private (
    prunedSlot: Word64,
    pointState: SortedMap[EbPoint, Vector[LeiosTxHash]],
    txState: SortedMap[LeiosTxHash, TrackedTx[A, V]]
):
  import LeiosTxCacheIndex.{MaxPointCount, released, younger}

  /** `evictOlderThan` (`Reference.hs:102-117` at d6856cd1): every point strictly older than
    * `boundary` evicted, and [[prunedSlot]] advanced to it, never back. The points evicted.
    */
  def evictOlderThan(boundary: Word64): (LeiosTxCacheIndex[A, V], SortedSet[EbPoint]) =
    val pruned = if boundary.toBigInt > prunedSlot.toBigInt then boundary else prunedSlot
    val (old, kept) = pointState.span((p, _) => p.slot.toBigInt < pruned.toBigInt)
    (
      LeiosTxCacheIndex(
        pruned,
        kept,
        old.foldLeft(txState) { case (txs, (p, body)) => released(p, body, txs) }
      ),
      SortedSet.from(old.keys)
    )

  /** `evictOldestIfFull` (`Reference.hs:119-127` at d6856cd1). */
  private def evictOldestIfFull: LeiosTxCacheIndex[A, V] =
    pointState.headOption
      .filter(_ => pointState.sizeIs >= MaxPointCount)
      .fold(this)((oldest, body) =>
        copy(pointState = pointState - oldest, txState = released(oldest, body, txState))
      )

  /** `insertBody` (`Reference.hs:152-187` at d6856cd1): the body at `point`, which lists the
    * transactions `txs`, taken in, with `point` the youngest reference of each the index holds, if
    * it is younger. Where the points are full the oldest is evicted first. Nothing changes, and
    * there is no summary, where the point is retained already, is strictly older than
    * [[prunedSlot]], or is older than every point of a full index.
    *
    * Either way, where each of them landed, by its offset in the body, after the eviction: the
    * sources of the body's fills.
    */
  def insertBody(
      point: EbPoint,
      txs: Vector[LeiosTxHash]
  ): (LeiosTxCacheIndex[A, V], (Option[InsertBodySummary], SortedMap[Int, TxLocation])) =
    val tooOld = point.slot.toBigInt < prunedSlot.toBigInt ||
      (pointState.sizeIs >= MaxPointCount &&
        pointState.headOption.exists((oldest, _) => younger(oldest, point)))
    if tooOld || pointState.contains(point) then (this, (None, located(txs)))
    else
      val idx = evictOldestIfFull
      (
        idx.copy(
          pointState = idx.pointState.updated(point, txs),
          txState = txs.foldLeft(idx.txState)((held, h) =>
            held
              .get(h)
              .filter(tx => younger(point, tx.youngestReference))
              .fold(held)(tx => held.updated(h, tx.copy(youngestReference = point)))
          )
        ),
        (Some(idx.summary(txs)), idx.located(txs))
      )

  /** `summarise` (`Reference.hs:189-208` at d6856cd1). */
  private def summary(txs: Vector[LeiosTxHash]): InsertBodySummary =
    txs.foldLeft(InsertBodySummary(txs.size, 0, 0, txState.size))((s, h) =>
      txState.get(h).map(_.state) match
        case None                      => s
        case Some(TxState.Inserted(_)) => s.copy(acquired = s.acquired + 1)
        case Some(TxState.Validated(_)) =>
          s.copy(acquired = s.acquired + 1, validated = s.validated + 1)
    )

  /** `locateTxs` (`Reference.hs:258-268` at d6856cd1). */
  private def located(txs: Vector[LeiosTxHash]): SortedMap[Int, TxLocation] =
    SortedMap.from(txs.zipWithIndex.flatMap((h, off) => lookupTxLocation(h).map(off -> _)))

  /** `insertLandedTx` (`Reference.hs:210-248` at d6856cd1): a write landed the transaction `txh`,
    * which the body at `point` lists at `offset`. The younger of the points it is referenced from
    * and landed at are kept, and one validated stays so. Nothing where `point` is not retained.
    */
  def insertLandedTx(
      point: EbPoint,
      offset: Int,
      txh: LeiosTxHash,
      state: TxState[A, V]
  ): (LeiosTxCacheIndex[A, V], TxArrivalPrior) =
    if !pointState.contains(point) then (this, TxArrivalPrior.Evicted)
    else
      val here = Some(TxLocation(point, offset))
      val (tx, prior) = txState.get(txh) match
        case None => (TrackedTx(point, state, here), TxArrivalPrior.WasAbsent)
        case Some(held) =>
          (
            TrackedTx(
              if younger(point, held.youngestReference) then point else held.youngestReference,
              (state, held.state) match
                case (TxState.Inserted(_), kept @ TxState.Validated(_)) => kept
                case (TxState.Inserted(_) | TxState.Validated(_), _)    => state
              ,
              held.location.filter(at => younger(at.point, point)).orElse(here)
            ),
            TxArrivalPrior.WasHeld
          )
      (copy(txState = txState.updated(txh, tx)), prior)

  /** `classifyTxs` (ouroboros-consensus ee9649b0 `Leios/TxCache/Reference.hs:66-76`): the bytes of
    * these transactions, by their sizes, as the index stands: all evicted where `point` is not
    * retained, otherwise needed where the index holds no such transaction and redundant where it
    * does. Each occurrence of a repeated hash counts. Nothing is recorded.
    */
  def classifyTxs(point: EbPoint, txs: Vector[(LeiosTxHash, BytesSize)]): ArrivalBytes =
    val retained = pointState.contains(point)
    txs.foldMap((txh, size) =>
      if !retained then ArrivalBytes.evicted(size)
      else if txState.contains(txh) then ArrivalBytes.extra(size)
      else ArrivalBytes.good(size)
    )

  /** `lookupTx` (`Reference.hs:250-252` at d6856cd1). */
  def lookupTx(txh: LeiosTxHash): Option[TxState[A, V]] = txState.get(txh).map(_.state)

  /** `lookupTxLocation` (`Reference.hs:254-256` at d6856cd1). */
  def lookupTxLocation(txh: LeiosTxHash): Option[TxLocation] = txState.get(txh).flatMap(_.location)

object LeiosTxCacheIndex:
  /** `maxLeiosPointCount` (`Leios/TxCache/API.hs:49-64` at ouroboros-consensus d6856cd1). */
  val MaxPointCount: Int = 128

  /** What the cache's load is read against (`2 ^ defaultLeiosTxCacheShift`,
    * `Leios/TxCache/API.hs:72-83` at ouroboros-consensus ee9649b0): the buckets of the node's hash
    * table there. The reference's index with no table, which this one mirrors, reports it too, so
    * that the load means one thing (`newPureLeiosTxCache`, `Leios/TxCache.hs:67-73` there); it
    * bounds nothing here.
    */
  val ReportedCapacity: Int = 1 << 22

  /** Whether `a` is evicted after `b`: a greater slot, then a greater hash. */
  private def younger(a: EbPoint, b: EbPoint): Boolean = Ordering[EbPoint].gt(a, b)

  /** `releasePoint` (`Reference.hs:133-150` at d6856cd1): what is held because of `point`, the
    * oldest retained, forgotten: each transaction of its `body` whose youngest reference it is, and
    * each location at it.
    */
  private def released[A, V](
      point: EbPoint,
      body: Vector[LeiosTxHash],
      txs: SortedMap[LeiosTxHash, TrackedTx[A, V]]
  ): SortedMap[LeiosTxHash, TrackedTx[A, V]] =
    body.foldLeft(txs)((held, h) =>
      held.get(h) match
        case None                                      => held
        case Some(tx) if tx.youngestReference == point => held - h
        case Some(tx) if tx.location.exists(_.point == point) =>
          held.updated(h, tx.copy(location = None))
        case Some(_) => held
    )

  /** `emptyLeiosTxCacheIndex` (`Reference.hs:90-96` at d6856cd1). The hashes are ordered by their
    * bytes, as the reference's `Map` s order them, never hashed: a body lists any hashes its
    * producer chooses, and `Bytes.hashCode` collisions are cheap to make, so a hash map of them
    * could be made to take time quadratic in a body's size under the fetch logic's lock.
    */
  def empty[A, V]: LeiosTxCacheIndex[A, V] = ordered(summon)

  /** The empty index whose transactions are ordered by `txs`: [[empty]], or, in tests, an ordering
    * that counts its comparisons.
    */
  def ordered[A, V](txs: Ordering[LeiosTxHash]): LeiosTxCacheIndex[A, V] =
    LeiosTxCacheIndex(
      Word64.fromUnsigned(0L),
      SortedMap.empty,
      SortedMap.empty[LeiosTxHash, TrackedTx[A, V]](using txs)
    )
