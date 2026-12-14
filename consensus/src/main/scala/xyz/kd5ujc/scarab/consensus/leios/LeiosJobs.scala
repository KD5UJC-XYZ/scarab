// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.consensus.leios

import cats.data.NonEmptySet
import scala.collection.immutable.{SortedMap, SortedSet}
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.crypto.Blake2b
import xyz.kd5ujc.scarab.protocol.LeiosTxHash

/** A job's commitment to the transactions it covers and their sizes: the Blake2b-256 of each one's
  * hash followed by its size in four big-endian bytes, in ascending offset order (`JobCommitment`,
  * `jobCommitmentOfTxs`, `MiniProtocol/LeiosFetch/Jobs.hs:69-79` of ouroboros-consensus d6856cd1).
  * It lets an answer be checked against the job without the endorser block's body. An answer whose
  * transaction is not of the size the body declares fails it, as there.
  */
opaque type JobCommitment = Bytes

object JobCommitment:
  def of(txs: Iterable[(LeiosTxHash, BytesSize)]): JobCommitment =
    Blake2b.hash256.hash(
      Bytes.wrap(txs.iterator.flatMap((h, size) => h.bytes.toArray ++ size.bigEndian).toArray)
    )

  extension (c: JobCommitment) def bytes: Bytes = c

  given CanEqual[JobCommitment, JobCommitment] = CanEqual.derived

/** The id of a job in its pool: 0-based, stable for the pool's lifetime (`LeiosJobId`,
  * `Jobs.hs:100-101` at d6856cd1). A point's pool is built once, so a reply for a point names only
  * that pool's jobs.
  */
opaque type LeiosJobId = Int

object LeiosJobId:
  def apply(id: Int): LeiosJobId = id
  extension (id: LeiosJobId) def toInt: Int = id

/** A unit of transaction-fetch work: the body offsets one `MsgLeiosBlockTxsRequest` fetches, the
  * size on the wire of those transactions and the commitment the answer is checked against
  * (`LeiosJob`, `Jobs.hs:83-95` at d6856cd1). A job covers at least one transaction.
  */
final case class LeiosJob(offsets: NonEmptySet[Int], bytes: BytesSize, commitment: JobCommitment)
    derives CanEqual

/** A job with how many peers have a request for it in flight (`LeiosJobState`, `Jobs.hs:108-109` at
  * d6856cd1).
  */
final case class LeiosJobState(job: LeiosJob, multiplicity: Int) derives CanEqual

/** The jobs of one acquired endorser block not yet fetched, with the reverse index by multiplicity
  * that gives a least-requested job at once (`LeiosJobPool`, `Jobs.hs:117-123` at d6856cd1). The
  * index is the exact inverse of the multiplicities: every job is in the bucket of its own.
  */
final case class LeiosJobPool private (
    jobs: SortedMap[Int, LeiosJobState],
    byMultiplicity: SortedMap[Int, NonEmptySet[Int]]
) derives CanEqual:
  import LeiosJobPool.*

  /** `nullJobPool`: no job is left, the whole closure is fetched. */
  def isEmpty: Boolean = jobs.isEmpty

  /** `lookupJob`. */
  def lookup(id: LeiosJobId): Option[LeiosJob] = jobs.get(id.toInt).map(_.job)

  /** `restrictToPending`: the entries of `m` whose job is still in the pool. */
  def restrictToPending[A](m: SortedMap[Int, A]): SortedMap[Int, A] =
    m.filter((k, _) => jobs.contains(k))

  /** `pickLeastRequestedJobExcept` (`Jobs.hs:189-234` at d6856cd1): a job of the lowest
    * multiplicity that is not `excluded`, drawn uniformly from those with the generator, with one
    * more request recorded for it; nothing, and no draw, if every job is excluded.
    */
  def pickLeastRequestedExcept(
      prng: StdGen,
      excluded: SortedSet[Int]
  ): Option[(LeiosJobId, LeiosJob, LeiosJobPool, StdGen)] =
    byMultiplicity.iterator
      .map((m, bucket) => (m, bucket.toSortedSet.diff(excluded)))
      .find((_, eligible) => eligible.nonEmpty)
      .flatMap { (m, eligible) =>
        val (i, next) = prng.uniformR(0L, eligible.size.toLong - 1L)
        eligible.iterator.drop(i.toInt).nextOption().flatMap { id =>
          jobs.get(id).map { state =>
            val pool = LeiosJobPool(
              jobs.updated(id, LeiosJobState(state.job, m + 1)),
              bucketInsert(m + 1, id, bucketDelete(m, id, byMultiplicity))
            )
            (LeiosJobId(id), state.job, pool, next)
          }
        }
      }

  /** `unpickJob` (`Jobs.hs:239-262` at d6856cd1): one request fewer in flight for the job, floored
    * at zero; nothing if the job has been completed.
    */
  def unpick(id: LeiosJobId): LeiosJobPool =
    jobs.get(id.toInt).fold(this) { state =>
      val m = state.multiplicity
      val decremented = math.max(0, m - 1)
      LeiosJobPool(
        jobs.updated(id.toInt, LeiosJobState(state.job, decremented)),
        bucketInsert(decremented, id.toInt, bucketDelete(m, id.toInt, byMultiplicity))
      )
    }

  /** `completeJob` (`Jobs.hs:265-278` at d6856cd1): the job is fetched, gone from the pool. */
  def complete(id: LeiosJobId): LeiosJobPool =
    jobs.get(id.toInt).fold(this) { state =>
      LeiosJobPool(jobs - id.toInt, bucketDelete(state.multiplicity, id.toInt, byMultiplicity))
    }

object LeiosJobPool:
  /** `emptyJobPool`. */
  val empty: LeiosJobPool = LeiosJobPool(SortedMap.empty, SortedMap.empty)

  /** `mkJobPool` (`Jobs.hs:135-158` at d6856cd1): the missing transactions, by offset, partitioned
    * greedily in offset order. A job grows while it holds fewer than `maxJobTxCount` transactions
    * and the next one keeps it within `maxJobBytes` (the sum a `Word32`, modulo 2^32^ as the
    * reference's), and always holds at least one. The misses are walked in ascending numeric offset
    * order, as `IntMap.toAscList` walks them, whatever order the given map keeps.
    */
  def of(
      maxJobBytes: BytesSize,
      maxJobTxCount: Int,
      misses: collection.Map[Int, (LeiosTxHash, BytesSize)]
  ): LeiosJobPool =
    final case class Growing(
        offsets: NonEmptySet[Int],
        bytes: BytesSize,
        txs: Vector[(LeiosTxHash, BytesSize)]
    )
    def flush(g: Growing): LeiosJob = LeiosJob(g.offsets, g.bytes, JobCommitment.of(g.txs))
    val (done, last) =
      misses.toVector
        .sortBy(_._1)(using Ordering.Int)
        .foldLeft((Vector.empty[LeiosJob], Option.empty[Growing])) {
          case ((done, None), (off, (h, sz))) =>
            (done, Some(Growing(NonEmptySet.one(off), sz, Vector(h -> sz))))
          case ((done, Some(g)), (off, (h, sz))) =>
            if g.txs.sizeIs < maxJobTxCount && (g.bytes + sz) <= maxJobBytes then
              (done, Some(Growing(g.offsets.add(off), g.bytes + sz, g.txs :+ (h -> sz))))
            else (done :+ flush(g), Some(Growing(NonEmptySet.one(off), sz, Vector(h -> sz))))
        }
    val all = done ++ last.map(flush)
    val ids = all.indices
    LeiosJobPool(
      SortedMap.from(ids.map(i => i -> LeiosJobState(all(i), 0))),
      NonEmptySet
        .fromSet(SortedSet.from(ids))
        .fold(SortedMap.empty[Int, NonEmptySet[Int]])(s => SortedMap(0 -> s))
    )

  private def bucketDelete(
      m: Int,
      id: Int,
      buckets: SortedMap[Int, NonEmptySet[Int]]
  ): SortedMap[Int, NonEmptySet[Int]] =
    buckets.get(m).fold(buckets) { bucket =>
      NonEmptySet
        .fromSet(bucket.toSortedSet - id)
        .fold(buckets - m)(rest => buckets.updated(m, rest))
    }

  private def bucketInsert(
      m: Int,
      id: Int,
      buckets: SortedMap[Int, NonEmptySet[Int]]
  ): SortedMap[Int, NonEmptySet[Int]] =
    buckets.updated(m, buckets.get(m).fold(NonEmptySet.one(id))(_.add(id)))
