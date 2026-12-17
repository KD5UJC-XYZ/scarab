// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.consensus.leios

import cats.Order
import cats.data.NonEmptyMap
import scala.collection.immutable.SortedMap
import scala.concurrent.duration.FiniteDuration
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.crypto.bls.RbHash
import xyz.kd5ujc.scarab.protocol.{EbHash, EbPoint, LeiosTxHash}
import xyz.kd5ujc.scarab.protocol.LeiosWord.Word64

/** A size in bytes on the Leios protocols: the reference's `BytesSize`, a `Word32`
  * (`Ouroboros/Consensus/Leios/Types.hs` 194 of ouroboros-consensus 2416493b). Its sum and
  * difference are modulo 2^32^, as on a `Word32`; the fetch logic's sums stay far below that (a
  * peer's budget is at most 60 MiB and one request adds at most the 600,000 bytes of a body or the
  * 500,000 of a transaction request), so the wrap is the reference's and never reached.
  */
opaque type BytesSize = Long

object BytesSize:
  private val Mask = 0xffffffffL

  /** `fromIntegral` into a `Word32`: the low 32 bits. */
  def wrap(n: Long): BytesSize = n & Mask

  val zero: BytesSize = 0L

  extension (a: BytesSize)
    def toLong: Long = a
    def +(b: BytesSize): BytesSize = (a + b) & Mask
    def -(b: BytesSize): BytesSize = (a - b) & Mask
    def <=(b: BytesSize): Boolean = a <= b
    def >(b: BytesSize): Boolean = a > b

    /** The four bytes of the `Word32`, most significant first (`BSB.word32BE`). */
    def bigEndian: Array[Byte] =
      Array((a >>> 24).toByte, (a >>> 16).toByte, (a >>> 8).toByte, a.toByte)

  given Ordering[BytesSize] = Ordering.Long
  given CanEqual[BytesSize, BytesSize] = CanEqual.derived

/** The orders of the reference's keys: an endorser-block hash as `PackedBytes 32` orders, which is
  * its bytes' unsigned lexicographic order (as the `cardano-crypto-class-2.6.0.0` unit of the Leios
  * image compares them, `scripts/oracle/leios-stdgen`); a point by its slot and then its hash
  * (`LeiosPoint`'s derived `Ord`, `Leios/Types.hs` 172-174 at 2416493b).
  */
object LeiosOrders:
  given ebHashOrder: Order[EbHash] = Order.from((a, b) => a.bytes.compareTo(b.bytes))
  given ebPointOrder: Order[EbPoint] =
    Order.from((a, b) =>
      val bySlot = a.slot.toBigInt.compare(b.slot.toBigInt)
      if bySlot != 0 then bySlot else ebHashOrder.compare(a.hash, b.hash)
    )
  given ebHashOrdering: Ordering[EbHash] = ebHashOrder.toOrdering

  /** A transaction hash and an announcing header's hash as `TxHash` and `RbHash` order
    * (`Leios/Types.hs` 116-117, 147-148 at 2416493b): their bytes' unsigned lexicographic order.
    * Keys a peer chooses are kept in ordered maps by these, as the reference keeps them, never
    * hashed: `Bytes.hashCode` collisions are cheap to make.
    */
  given txHashOrdering: Ordering[LeiosTxHash] = (a, b) => a.bytes.compareTo(b.bytes)
  given rbHashOrdering: Ordering[RbHash] = (a, b) => a.bytes.compareTo(b.bytes)
  given ebPointOrdering: Ordering[EbPoint] = ebPointOrder.toOrdering
  given slotOrdering: Ordering[Word64] = Ordering.by(_.toBigInt)

/** An election: its slot and the pool's id, the hash of its cold key (`ElId`,
  * `LeiosDemoLogic/Announcements/ElBimap.hs` 24-46 at 2416493b), ordered by slot first and then by
  * the id's bytes.
  */
final case class ElId(slot: Word64, pool: Bytes) derives CanEqual

object ElId:
  given Order[ElId] = Order.from((a, b) =>
    val bySlot = a.slot.toBigInt.compare(b.slot.toBigInt)
    if bySlot != 0 then bySlot else a.pool.compareTo(b.pool)
  )
  given Ordering[ElId] = Order[ElId].toOrdering

/** What an announcement names: its election, the endorser block and the size it announced the body
  * at (`AnnouncementFields`, `LeiosDemoTypes.hs` 1756-1770 at 2416493b).
  */
final case class AnnouncementFields(election: ElId, ebHash: EbHash, ebBodySize: BytesSize)
    derives CanEqual:
  /** `announcementLeiosPoint`: the election's slot and the endorser block. */
  def point: EbPoint = EbPoint(election.slot, ebHash)

/** Which halves of an endorser block one peer has offered at one point (`OfferedHalves`,
  * `MiniProtocol/LeiosFetch/Decision.hs:155-176` of ouroboros-consensus d6856cd1): the body, at the
  * size the peer offered it at, the closure, or both. A peer that offered neither has no offer
  * there.
  */
enum OfferedHalves derives CanEqual:
  case Body(size: BytesSize)
  case Closure
  case BodyAndClosure(size: BytesSize)

  /** Whether the body is offered. */
  def offersBody: Boolean = this match
    case Body(_) | BodyAndClosure(_) => true
    case Closure                     => false

  /** Whether the closure is offered. */
  def offersClosure: Boolean = this match
    case Closure | BodyAndClosure(_) => true
    case Body(_)                     => false

  /** The `Semigroup`: what either offered, and of two body sizes the left one's, the newer's. */
  def combine(older: OfferedHalves): OfferedHalves = (this, older) match
    case (Body(size), Body(_))                     => Body(size)
    case (Body(size), Closure | BodyAndClosure(_)) => BodyAndClosure(size)
    case (Closure, Body(size))                     => BodyAndClosure(size)
    case (Closure, Closure)                        => Closure
    case (Closure, BodyAndClosure(size))           => BodyAndClosure(size)
    case (BodyAndClosure(size), _)                 => BodyAndClosure(size)

/** The serialized EB body and transaction closure bounds acquired together for its slot
  * (`LeiosEbByteSizes SizeLimit`, ouroboros-consensus e77b540d `Leios/Types.hs:537-563`): the
  * body's size, the total of the transactions it references, and the largest one it may reference
  * (`lebMaxSizeOfReferencedTx`, a `Word64` the reference computes from a `Word32`, so below 2^39).
  */
final case class EbBounds(body: BytesSize, txs: BytesSize, referencedTx: Word64) derives CanEqual

object EbBounds:
  val zero: EbBounds = EbBounds(BytesSize.zero, BytesSize.zero, Word64.fromUnsigned(0L))

  /** `leiosEbByteSizeBounds` (ouroboros-consensus e77b540d `Leios/Protocol.hs:164-174`): the
    * ledger's bounds, a referenced transaction allowed one percent above `maxTxSize` for the
    * difference between the size an endorser block lists and the bytes the ledger's check reads,
    * widened before the multiplication and rounded down.
    */
  def fromView(view: xyz.kd5ujc.scarab.consensus.Praos2.LedgerView): EbBounds =
    // below 2^39: a `Word32` times 101 does not overflow a `Long`
    val referencedTx = Word64.fromUnsigned(view.maxTxSize.toLong * 101 / 100)
    EbBounds(
      BytesSize.wrap(view.maxEbReferencesSize.toLong),
      BytesSize.wrap(view.maxEbTxsSize.toLong),
      referencedTx
    )

/** What one peer has offered for one point (`PeerOffer`, `Decision.hs:179-189` at d6856cd1): the
  * ledger's bounds, which an offer of ChainSync brings and one of LeiosNotify does not, and the
  * halves offered.
  */
final case class PeerOffer(ebBounds: Option[EbBounds], offered: OfferedHalves) derives CanEqual:
  /** The `Semigroup` (`Decision.hs:222-227` at d6856cd1): each field on its own. The bounds are
    * computed here, not claimed by the peer, so where both offers have them they agree.
    */
  def combine(older: PeerOffer): PeerOffer =
    PeerOffer(ebBounds.orElse(older.ebBounds), offered.combine(older.offered))

/** What of a peer's offer of a point can no longer help (`OfferPrune`, `Decision.hs:198-205` at
  * d6856cd1). The offers are read in one step and pruned in a later one, and a closure offer may
  * merge into a body offer between them, so the whole offer goes only where no closure offer could
  * help either.
  */
enum OfferPrune derives CanEqual:
  /** The whole offer. */
  case Offer

  /** Its body half, and the whole offer unless it offers the closure. */
  case OfferedBody

object OfferPrune:
  /** `pruneOffers` (`Decision.hs:208-217` at d6856cd1). */
  def prune(
      prunes: collection.Map[EbPoint, OfferPrune],
      offers: SortedMap[EbPoint, PeerOffer]
  ): SortedMap[EbPoint, PeerOffer] =
    prunes.foldLeft(offers) {
      case (acc, (point, OfferPrune.Offer)) => acc - point
      case (acc, (point, OfferPrune.OfferedBody)) =>
        acc.updatedWith(point)(_.flatMap { offer =>
          offer.offered match
            case OfferedHalves.Body(_) => None
            case OfferedHalves.Closure => Some(offer)
            case OfferedHalves.BodyAndClosure(_) =>
              Some(offer.copy(offered = OfferedHalves.Closure))
        })
    }

/** Whether the node holds an endorser block's body at a point (`EbFetchState`,
  * `Decision.hs:325-343` at d6856cd1).
  */
enum EbFetchState derives CanEqual:
  /** Only announced, or named by a certificate. */
  case NoBody

  /** The body is held; the jobs of its closure whose transactions are not yet durably written. A
    * body beyond its point's bounds is held with no job too: it is never written, and nothing more
    * is fetched or emitted for it at this point.
    */
  case BodyAcquired(jobs: LeiosJobPool)

/** The state of one tracked point (`EbState`, `Decision.hs:312-322` at d6856cd1): the onset of its
  * slot if something supplied it, and its fetch state. The onset is a `RelativeTime` there,
  * picoseconds since the system start; here a duration since it, which only the arrival's age
  * reads.
  */
final case class EbState(onset: Option[FiniteDuration], fetch: EbFetchState) derives CanEqual

/** A request the fetch logic decided to send (`LeiosFetchRequest`, `Decision.hs:97-124` at
  * d6856cd1).
  */
enum LeiosFetchRequest derives CanEqual:
  /** A body, the size the peer offered it at and both ledger bounds at the point's slot. Only the
    * point is sent. The three sizes are checked when the peer answers.
    */
  case Block(point: EbPoint, offeredSize: BytesSize, bounds: EbBounds)

  /** Transactions of a body: the jobs the request covers by id, each with its commitment. Only the
    * union of their offsets goes on the wire ([[LeiosFetchLogic.offsetsToBitmap]]).
    */
  case BlockTxs(point: EbPoint, jobs: NonEmptyMap[Int, LeiosJob])

/** The fetch logic's limits (`LeiosFetchStaticEnv`, `Decision.hs:731-756` at d6856cd1). The two
  * per-peer caps are hard: a request is made only if it fits in what remains of its peer's.
  */
final case class LeiosFetchStaticEnv(
    maxRequestedBytesSizePerPeer: BytesSize,
    maxRequestBytesSize: BytesSize,
    maxJobBytesSize: BytesSize,
    maxJobTxCount: Int,
    maxLeiosNotifyIngressQueue: BytesSize,
    maxLeiosFetchIngressQueue: BytesSize
):
  /** `maxRequestedBytesSizePerBigLedgerPeer` (`Decision.hs:735` at d6856cd1): as many bytes as the
    * LeiosFetch ingress queue holds.
    */
  def maxRequestedBytesSizePerBigLedgerPeer: BytesSize = maxLeiosFetchIngressQueue

object LeiosFetchStaticEnv:
  /** `maxLeiosTxsRequestBytesSize` (`LeiosFetch/Type.hs:218-219` at d6856cd1). */
  val MaxLeiosTxsRequestBytesSize: BytesSize = BytesSize.wrap(500L * 1000L)

  /** `defaultLeiosFetchStaticEnv` (`Decision.hs:759-772` at d6856cd1), the limits the node runs
    * with: five million bytes per peer, the request bound, jobs of 64 KiB and at most 20,000
    * transactions, ingress queues of 1 MiB and 60 MiB.
    */
  val demo: LeiosFetchStaticEnv = LeiosFetchStaticEnv(
    maxRequestedBytesSizePerPeer = BytesSize.wrap(5L * 1000000L),
    maxRequestBytesSize = MaxLeiosTxsRequestBytesSize,
    maxJobBytesSize = BytesSize.wrap(64L * 1024L),
    maxJobTxCount = 20000,
    maxLeiosNotifyIngressQueue = BytesSize.wrap(1L << 20),
    maxLeiosFetchIngressQueue = BytesSize.wrap(5L * 12L * (1L << 20))
  )

/** Whether a peer is a big-ledger peer (`IsBigLedgerPeer`, ouroboros-network 2f1c154f): the fetch
  * logic gives one a larger budget.
  */
enum IsBigLedgerPeer derives CanEqual:
  case BigLedgerPeer, NotBigLedgerPeer
