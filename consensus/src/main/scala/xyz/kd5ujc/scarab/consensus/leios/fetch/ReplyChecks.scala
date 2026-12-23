// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.consensus.leios.fetch

import cats.data.NonEmptyMap
import scala.collection.immutable.{SortedMap, SortedSet}
import xyz.kd5ujc.scarab.codec.{Bytes, DomainError}
import xyz.kd5ujc.scarab.consensus.leios.{BytesSize, JobCommitment, LeiosJob, LeiosJobId}
import xyz.kd5ujc.scarab.crypto.Blake2b
import xyz.kd5ujc.scarab.protocol.LeiosTxHash

/** Why an answer to a transactions request is not one an honest peer sends
  * (`ExnLeiosBlockTxsWrongCount` and `ExnLeiosBlockTxsJobMismatch`, ouroboros-consensus ee9649b0
  * `MiniProtocol/LeiosFetch/Client/Replies.hs:335-344`); it costs the peer its connection.
  */
enum LeiosTxsReplyFault extends DomainError:
  /** Not as many transactions arrived as were requested. */
  case WrongCount(requested: Int, arrived: Int)

  /** The job's transactions are of another total size than the job's (`JobBytesSizeMismatch`). */
  case JobByteSizeMismatch(job: LeiosJobId)

  /** The job's transactions are not the ones, at the sizes, the job commits to
    * (`JobCommitmentMismatch`).
    */
  case JobCommitmentMismatch(job: LeiosJobId)

/** What an answer to a transactions request is held to, by the jobs its request carries, without
  * the state of the fetch (ouroboros-consensus ee9649b0
  * `MiniProtocol/LeiosFetch/Client/Replies.hs:1016-1027,1200-1249`).
  */
object ReplyChecks:
  /** The answer's transactions by the offset each is for: the union of the covered jobs' offsets,
    * ascending, is the order the peer read the request's bitmap in (`offsetsSet` and `aligned`,
    * `Client/Replies.hs:1097-1100` at ee9649b0). An answer of another number of transactions is
    * refused.
    */
  def aligned(
      jobs: NonEmptyMap[Int, LeiosJob],
      txs: Vector[Bytes]
  ): Either[LeiosTxsReplyFault, SortedMap[Int, Bytes]] =
    val offsets =
      jobs.foldLeft(SortedSet.empty[Int])((acc, job) => acc ++ job.offsets.toSortedSet)
    Either.cond(
      txs.sizeIs == offsets.size,
      SortedMap.from(offsets.iterator.zip(txs)),
      LeiosTxsReplyFault.WrongCount(offsets.size, txs.size)
    )

  /** `checkJobSize` (`Client/Replies.hs:1213-1226` at ee9649b0): the sizes of the job's
    * transactions in the answer sum to the job's, the sum a `Word32` as the reference's. No
    * hashing, so that a redundant answer costs no CPU.
    */
  def checkJobSize(
      aligned: SortedMap[Int, Bytes],
      id: LeiosJobId,
      job: LeiosJob
  ): Either[LeiosTxsReplyFault, Unit] =
    val sizes = job.offsets.toSortedSet.iterator.flatMap(aligned.get).map(_.size.toLong)
    Either.cond(
      BytesSize.wrap(sizes.sum) == job.bytes,
      (),
      LeiosTxsReplyFault.JobByteSizeMismatch(id)
    )

  /** `checkJobCommitment` (`Client/Replies.hs:1232-1249` at ee9649b0): the job's transactions,
    * ascending by offset, each with its hash, if their hashes and sizes are the ones the job
    * commits to. Only the first answer for a job is hashed.
    */
  def checkJobCommitment(
      aligned: SortedMap[Int, Bytes],
      id: LeiosJobId,
      job: LeiosJob
  ): Either[LeiosTxsReplyFault, Vector[(Int, LeiosTxHash, Bytes)]] =
    val hashed = job.offsets.toSortedSet.toVector.flatMap(off =>
      aligned.get(off).map(bs => (off, LeiosTxHash.fromBytes(Blake2b.hash256.hash(bs)), bs))
    )
    Either.cond(
      JobCommitment.of(hashed.map((_, h, bs) => (h, BytesSize.wrap(bs.size.toLong)))) ==
        job.commitment,
      hashed,
      LeiosTxsReplyFault.JobCommitmentMismatch(id)
    )
