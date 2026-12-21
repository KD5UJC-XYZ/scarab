// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.protocol

import cats.data.NonEmptyVector
import xyz.kd5ujc.scarab.codec.DomainError
import xyz.kd5ujc.scarab.protocol.LeiosWord.Word32

/** Why the LeiosFetch client ends the connection over a peer's answer: one an honest peer would not
  * send (`ExnLeiosFetchInvalidReply` and `JobMismatch`,
  * `MiniProtocol/LeiosFetch/Client/Replies.hs:169-219` of ouroboros-consensus d6856cd1, whose
  * thread death disconnects the peer).
  */
enum LeiosFetchFault:
  /** `ExnLeiosBlockWrongHash`: the body does not hash to the endorser block asked for. */
  case BodyHashMismatch(point: EbPoint, received: EbHash)

  /** W49 `ExnLeiosBlockTooBig` (ouroboros-consensus d6856cd1 `LeiosFetch/Client/Replies.hs`): the
    * serialized EB body exceeds the ledger bound at its requested slot.
    */
  case BlockTooBig(point: EbPoint, sent: Word32, bound: Word32)

  /** `ExnLeiosBlockUndecodable` (ouroboros-consensus e22007791 `Client/Replies.hs:353-354`): bytes
    * that hash to the endorser block asked for and are not one, as the ledger decodes it (none
    * listed, a transaction listed twice, a hash that is not 32 bytes, a size beyond a `Word32`).
    */
  case BlockUndecodable(point: EbPoint, cause: DomainError)

  /** `ExnLeiosBlockTxsWrongCount`: another number of transactions than the request names. */
  case TxsCountMismatch(point: EbPoint, received: Int, requested: Int)

  /** `ExnLeiosBlockTxsJobMismatch` of `JobBytesSizeMismatch` (`checkJobSize`). */
  case JobByteSizeMismatch(point: EbPoint, job: Int)

  /** `ExnLeiosBlockTxsJobMismatch` of `JobCommitmentMismatch` (`checkJobCommitment`). */
  case JobCommitmentMismatch(point: EbPoint, job: Int)

  /** `ExnLeiosBlockTxsWrongSize` (ouroboros-consensus ee9649b0 `Client/Replies.hs:344-349`): the
    * store wrote none of the transactions at these offsets, as their sizes are not the ones their
    * endorser block declares. An honest peer offers only a closure it holds, and its store would
    * not have taken these either.
    */
  case TxsWrongSize(point: EbPoint, offsets: NonEmptyVector[Int])

  /** `ExnLeiosBlockWrongSize`: the body is not of the size the peer offered it at. */
  case BlockWrongSize(point: EbPoint, offered: Word32, sent: Word32)

  /** `ExnLeiosClosureTooBig`: the body's transactions sum to more bytes than the closure's bound,
    * the sum a `Word64` as the reference's (at most `maxTxsPerEb` sizes of 32 bits each).
    */
  case ClosureTooBig(point: EbPoint, referenced: Long, bound: Word32)

  /** `ExnLeiosTxDefinitelyTooBig` (ouroboros-consensus e77b540d `Client/Replies.hs:326-334`): the
    * largest transaction the body references is larger than `maxTxSize` allows even with the one
    * percent the bound adds, so it must fail the ledger's size check.
    */
  case TxDefinitelyTooBig(point: EbPoint, largest: LeiosWord.Word64, bound: LeiosWord.Word64)

  def message: String = this match
    case BodyHashMismatch(p, h) =>
      s"the body sent for ${LeiosFetchFault.text(p)} hashes to ${h.bytes.hex}"
    case BlockTooBig(p, sent, bound) =>
      s"the body of ${LeiosFetchFault.text(p)} is ${sent.toLong} bytes, more than ${bound.toLong}"
    case BlockUndecodable(p, cause) =>
      s"the body sent for ${LeiosFetchFault.text(p)} does not decode: $cause"
    case TxsCountMismatch(p, got, asked) =>
      s"$got transactions sent of ${LeiosFetchFault.text(p)} for $asked requested"
    case JobByteSizeMismatch(p, j) =>
      s"the transactions of job $j of ${LeiosFetchFault.text(p)} are not of the job's size"
    case JobCommitmentMismatch(p, j) =>
      s"the transactions of job $j of ${LeiosFetchFault.text(p)} are not the ones it commits to"
    case TxsWrongSize(p, offsets) =>
      s"the transactions sent at offsets ${offsets.toVector.mkString(", ")} of ${LeiosFetchFault.text(p)} are not of the sizes it declares"
    case BlockWrongSize(p, offered, sent) =>
      s"the body of ${LeiosFetchFault.text(p)} is ${sent.toLong} bytes, offered at ${offered.toLong}"
    case ClosureTooBig(p, referenced, bound) =>
      s"the body of ${LeiosFetchFault.text(p)} references $referenced bytes, more than ${bound.toLong}"
    case TxDefinitelyTooBig(p, largest, bound) =>
      s"the body of ${LeiosFetchFault.text(p)} references a transaction of ${largest.toBigInt} bytes, more than ${bound.toBigInt}"

object LeiosFetchFault:
  private def text(p: EbPoint): String = s"${p.hash.bytes.hex} at slot ${p.slot.toBigInt}"
