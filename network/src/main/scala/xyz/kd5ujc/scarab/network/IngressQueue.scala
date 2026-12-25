// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.network

import cats.data.Chain
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.network.IngressQueue.{Frame, ShortChunkSize, ShortChunksMergeCount}

/** The payloads queued for one mini-protocol and side, as a value: the chunks of the reference's
  * `IngressQueueState` (network-mux 1.2.0.0, `Network/Mux/Types.hs:242-371` at ouroboros-network
  * f4bf3dd0). Short chunks are merged [[ShortChunksMergeCount]] at a time, and the merged chunk
  * joins the large ones once it has [[ShortChunkSize]] bytes. What a mini-protocol reads is a
  * stream, so neither its bytes nor their order depend on where the chunks end.
  *
  * No two neighbours among the large chunks are both short, but for the first, which may have been
  * read in part. So, unless SDUs are kept apart, a queue of `n` bytes holds at most
  * `2 * n / ShortChunkSize + 2` of them, and fewer than [[ShortChunksMergeCount]] short ones,
  * however often bytes are put back.
  *
  * @param large
  *   the chunks read first, oldest first
  * @param short
  *   the short chunks queued since the last move to `large`, newest first
  * @param shortCount
  *   the length of `short`
  * @param shortBytes
  *   the bytes in `short`
  */
private[network] final case class IngressQueue private (
    large: Chain[Frame],
    short: List[Frame],
    shortCount: Int,
    shortBytes: Int
):
  def isEmpty: Boolean = large.isEmpty && short.isEmpty
  def nonEmpty: Boolean = !isEmpty

  /** Queue an SDU's payload (`queueIngress`, `Types.hs:302-338` at f4bf3dd0). */
  def enqueue(frame: Frame): IngressQueue =
    if frame.bytes.size >= ShortChunkSize then
      val moved = moveShort
      moved.copy(large = moved.large.append(frame))
    else
      val queued = copy(
        short = frame :: short,
        shortCount = shortCount + 1,
        shortBytes = shortBytes + frame.bytes.size
      )
      if queued.shortCount < ShortChunksMergeCount then queued
      else if queued.shortBytes >= ShortChunkSize then queued.moveShort
      else queued.copy(short = Frame.merge(queued.short).toList, shortCount = 1)

  /** Queue an SDU's payload as a chunk of its own. */
  def enqueueApart(frame: Frame): IngressQueue =
    val moved = moveShort
    moved.copy(large = moved.large.append(frame))

  /** Every chunk, oldest first, after `earlier` (`takeIngressQueue` and `pushBackIngressQueue`,
    * `Types.hs:376-404` at f4bf3dd0). The short chunks are merged here, and so are two short
    * neighbours where `earlier` ends, which the reference leaves apart.
    */
  def after(earlier: Chain[Frame]): Chain[Frame] =
    moveShort.large.uncons.fold(earlier)((first, rest) => Frame.append(earlier, first) ++ rest)

  /** The first chunk, and the queue without it. */
  def uncons: Option[(Frame, IngressQueue)] =
    moveShort.large.uncons.map((frame, rest) => (frame, IngressQueue.of(rest)))

  /** The number of chunks held. */
  def chunks: Long = large.size + shortCount

  private def moveShort: IngressQueue =
    Frame.merge(short).fold(this)(merged => IngressQueue.of(Frame.append(large, merged)))

private[network] object IngressQueue:
  /** Chunks below this size are short (`shortChunkSize`, `Types.hs:271-272` at f4bf3dd0). */
  val ShortChunkSize: Int = 3300

  /** How many short chunks are merged at once (`shortChunksMergeCount`, `Types.hs:279-280` at
    * f4bf3dd0).
    */
  val ShortChunksMergeCount: Int = 16

  val empty: IngressQueue = of(Chain.empty)

  /** The queue of the chunks `IngressQueue.after` gave, or of what is left of them. */
  def of(large: Chain[Frame]): IngressQueue = IngressQueue(large, Nil, 0, 0)

  /** Consecutive bytes of the stream, and the number of the last SDU they came in. `Remainder` is
    * what is left of a chunk whose start has been read.
    */
  enum Frame:
    case Whole(frameSeq: BigInt, payload: Bytes)
    case Remainder(frameSeq: BigInt, payload: Bytes)

    def seq: BigInt = this match
      case Whole(s, _)     => s
      case Remainder(s, _) => s
    def bytes: Bytes = this match
      case Whole(_, p)     => p
      case Remainder(_, p) => p
    def isWhole: Boolean = this match
      case Whole(_, _)     => true
      case Remainder(_, _) => false

    /** This chunk and the `next` of the stream as one. */
    def followedBy(next: Frame): Frame = this match
      case Whole(_, p)     => Whole(next.seq, p ++ next.bytes)
      case Remainder(_, p) => Remainder(next.seq, p ++ next.bytes)

  object Frame:
    /** `frame` after `chunks`, as one with their last if both are short. */
    def append(chunks: Chain[Frame], frame: Frame): Chain[Frame] = chunks.initLast match
      case Some((init, last))
          if last.bytes.size < ShortChunkSize && frame.bytes.size < ShortChunkSize =>
        init.append(last.followedBy(frame))
      case _ => chunks.append(frame)

    /** Consecutive whole payloads, newest first, as one chunk; a single one as it is. */
    def merge(newestFirst: List[Frame]): Option[Frame] = newestFirst match
      case Nil         => None
      case only :: Nil => Some(only)
      case newest :: _ =>
        val out = new Array[Byte](newestFirst.map(_.bytes.size).sum)
        // newest first: each payload ends where the one after it starts
        val _ = newestFirst.foldLeft(out.length) { (end, frame) =>
          frame.bytes.copyTo(out, end - frame.bytes.size)
          end - frame.bytes.size
        }
        Some(Whole(newest.seq, Bytes.wrap(out)))
