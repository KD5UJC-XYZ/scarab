// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.protocol

import xyz.kd5ujc.scarab.codec.Bytes
import scala.concurrent.duration.*

/** Reference request bounds, independent of the mempool. ouroboros-network 2fb69829,
  * TxSubmission/Outbound.hs:107-173,185-208 and TxSubmission/Inbound/V2/Policy.hs:94; protocol
  * TxSubmission2/Codec.hs:50-93.
  */
object TxSubmissionPolicy:
  val MaxUnacknowledged = 10
  val ShortWait: FiniteDuration = 10.seconds

  /** Why a TxSubmission2 peer is refused. The refusals of the side that offers transactions are the
    * reference's `TxSubmissionProtocolError`, one case per constructor with its fields
    * (`ouroboros-network/lib/Ouroboros/Network/TxSubmission/Outbound.hs:46-55`, ouroboros-network
    * 4646039f; `:43-50` at c45735a5, which has no `ProtocolErrorDuplicateTxIds`), and [[message]]
    * presents each as the reference's node does: the constructor's `show`, which its peer
    * monitoring writes where a hot mini-protocol fails (`PeerMonitoringResult`,
    * `PeerSelection/PeerStateActions.hs:696`; its `withProtocolTemp` field is the `show` of the
    * result holding the exception, `Tracing/PeerSelection/PeerStateActions.hs:38-41`,
    * ouroboros-network 4646039f).
    */
  enum Violation:
    /** `ProtocolErrorAckedTooManyTxids`: more ids acknowledged than are unacknowledged. */
    case AckedTooManyTxids

    /** `ProtocolErrorRequestedNothing`: a blocking request for no ids, or a non-blocking one that
      * neither acknowledges nor asks for any.
      */
    case RequestedNothing

    /** `ProtocolErrorRequestedTooManyTxids reqNo unackedNo maxUnacked`: the ids `requested` with
      * the `unacknowledged` held before the request's acknowledgement would pass the window.
      */
    case RequestedTooManyTxids(requested: Int, unacknowledged: Int, maxUnacknowledged: Int)

    /** `ProtocolErrorRequestBlocking`: a blocking request while ids stay unacknowledged. */
    case RequestBlocking

    /** `ProtocolErrorRequestNonBlocking`: a non-blocking request that leaves no id unacknowledged.
      */
    case RequestNonBlocking

    /** `ProtocolErrorRequestedUnavailableTx`: a body asked for whose id is not unacknowledged. */
    case RequestedUnavailableTx

    /** `ProtocolErrorDuplicateTxIds txid`: one request names `id` twice. */
    case DuplicateTxIds(id: Bytes)

    /** A body asked for again under the same advertisement: an approved deviation, which the
      * reference does not refuse ([[bodies]]). It is presented as the reference's constructor for a
      * transaction that is not available "because it was previously requested"
      * (`ProtocolErrorRequestedUnavailableTx`'s `displayException`, `Outbound.hs:77-79` at
      * ouroboros-network 4646039f).
      */
    case AlreadyRequested(id: Bytes)

    /** Counts that are not 16-bit words: no message carries them (the codec reads `Word16`), so
      * only a caller of [[acknowledge]] can pass them.
      */
    case Counts(acknowledged: Int, requested: Int)
    case ExcessOffers(received: Int, requested: Int)
    case DuplicateOffer

    def message: String = this match
      case AckedTooManyTxids => "ProtocolErrorAckedTooManyTxids"
      case RequestedNothing  => "ProtocolErrorRequestedNothing"
      // `NumTxIdsToReq` and `NumTxIdsToAck` show through `Quiet`, with no field name
      // (`TxSubmission2/Type.hs:140-152`, ouroboros-network c45735a5 and 4646039f)
      case RequestedTooManyTxids(r, n, m) =>
        s"ProtocolErrorRequestedTooManyTxids (NumTxIdsToReq $r) $n (NumTxIdsToAck $m)"
      case RequestBlocking        => "ProtocolErrorRequestBlocking"
      case RequestNonBlocking     => "ProtocolErrorRequestNonBlocking"
      case RequestedUnavailableTx => "ProtocolErrorRequestedUnavailableTx"
      // the reference shows the hard-fork combinator's id; here its hash, in hex (#796)
      case DuplicateTxIds(id)  => s"ProtocolErrorDuplicateTxIds ${id.hex}"
      case AlreadyRequested(_) => "ProtocolErrorRequestedUnavailableTx"
      case Counts(a, r)        => s"counts outside uint16: acknowledged $a, requested $r"
      case ExcessOffers(n, r)  => s"received $n offers after requesting $r"
      case DuplicateOffer      => "duplicate offered transaction id"

  /** How the side that offers transactions treats a request for more ids than its window holds
    * (`TxOutboundVersion`, ouroboros-network 7732e7ec
    * `ouroboros-network/lib/Ouroboros/Network/TxSubmission/Outbound.hs:89-105`).
    */
  enum OutboundVersion derives CanEqual:
    /** The window, [[MaxUnacknowledged]], is shared by both sides: a request past it is a violation
      * (`TxOutboundV_1`, and the release builds' outbound side, which knows no other).
      */
    case V1

    /** The window is the offering side's own: it answers with as many ids as fit, which can be none
      * for a non-blocking request (`TxOutboundV_2`, `Outbound.hs:137-150, 209-222` at
      * ouroboros-network 7732e7ec).
      */
    case V2

  /** The ids a request of `request` is answered with when `outstanding` stay unacknowledged after
    * its acknowledgement: the request itself under [[OutboundVersion.V1]], at most what fits the
    * window under [[OutboundVersion.V2]] (`reqNo`, `Outbound.hs:137-150` at ouroboros-network
    * 7732e7ec).
    */
  def answered(version: OutboundVersion, outstanding: Int, request: Int): Int = version match
    case OutboundVersion.V1 => request
    case OutboundVersion.V2 => request.min(MaxUnacknowledged - outstanding).max(0)

  /** How the side that offers transactions takes a `MsgRequestTxs` ([[bodies]]): the build's rule.
    */
  enum BodiesRule derives CanEqual:
    /** The reference's checks of the whole request, then each advertisement asked for once, a
      * request for an id whose advertisements have all been asked for refused as
      * [[Violation.AlreadyRequested]]: an approved deviation from ouroboros-network c45735a5, which
      * serves an id again (ADR 0008, amendment of 2026-11-14, requests for transaction bodies).
      */
    case Advertisement

    /** Each id in one right fold, as ouroboros-network f4bf3dd0 does (`lookupTxIds`,
      * `TxSubmission/Outbound.hs:214-241`): one named twice in the request is
      * [[Violation.DuplicateTxIds]]; otherwise its oldest entry of the window not yet asked for is
      * taken, and an id whose entries have all been asked for is [[Violation.DuplicateTxIds]] too;
      * an id with no entry is [[Violation.RequestedUnavailableTx]].
      */
    case Entries

  object BodiesRule:
    /** The rule of `build` 's network: 11.2.4's ouroboros-network f4bf3dd0 bounds the requests by
      * entry (`requestedIdxs`); 11.1.3's c45735a5 does not, and Scarab keeps its approved rule
      * there. The Leios build's reference, rc-2026w50, bounds them as f4bf3dd0 does (610b560d), but
      * Scarab's Leios network still mirrors rc-2026w49 (7732e7ec), which does not: it keeps the
      * approved rule until it catches up with its reference (#1813).
      */
    def of(build: ReferenceBuild): BodiesRule = build match
      case ReferenceBuild.Release11_1 => Advertisement
      case ReferenceBuild.Release11_2 => Entries
      case ReferenceBuild.Leios       => Advertisement

  /** One advertisement of the unacknowledged window, oldest first: the id offered and whether a
    * `MsgRequestTxs` has asked for it.
    */
  final case class Advertised[I](id: I, requested: Boolean = false)

  /** Check the peer's requested credit before looking up any transactions, as the reference's
    * `recvMsgRequestTxIds` does, in its order (`Outbound.hs:106-172` at ouroboros-network 4646039f,
    * the same at c45735a5, 98-164): an acknowledgement past the unacknowledged ids, then a window
    * passed (counted on the ids unacknowledged before the acknowledgement less those it
    * acknowledges), then the blocking style. Even an empty mempool does not permit a request larger
    * than the window. Acknowledgement drops the oldest `ack` advertisements, and with them whether
    * they were asked for.
    */
  def acknowledge[A](
      unacked: Vector[A],
      blocking: Boolean,
      ack: Int,
      request: Int,
      version: OutboundVersion = OutboundVersion.V1
  ): Either[Violation, Vector[A]] =
    val retained = unacked.drop(ack)
    // `recvMsgRequestTxIds` (`Outbound.hs:131-222`, ouroboros-network 7732e7ec): the request is
    // checked against the window as it is answered, which under V2 never exceeds it; the empty
    // request is judged on the request as it came (`reqNo0`), and a blocking one answered with
    // none is past the window (unreachable with a window of 10 and no id outstanding)
    val asked = answered(version, retained.size, request)
    if ack < 0 || ack > 65535 || request < 0 || request > 65535 then
      Left(Violation.Counts(ack, request))
    else if ack > unacked.size then Left(Violation.AckedTooManyTxids)
    // under V2 `reqNo` is the request clamped to the window, so this never fires there
    else if unacked.size - ack + asked > MaxUnacknowledged then
      Left(Violation.RequestedTooManyTxids(asked, unacked.size, MaxUnacknowledged))
    else if blocking then
      if request == 0 then Left(Violation.RequestedNothing)
      else if retained.nonEmpty then Left(Violation.RequestBlocking)
      // a blocking request answered with none is past the window, refused with `reqNo0`
      else if asked == 0 then
        Left(Violation.RequestedTooManyTxids(request, unacked.size, MaxUnacknowledged))
      else Right(retained)
    else if request == 0 && ack == 0 then Left(Violation.RequestedNothing)
    else if retained.isEmpty then Left(Violation.RequestNonBlocking)
    else Right(retained)

  /** A `MsgRequestTxs` may name only ids that are outstanding and were not already asked for
    * (network specification, `network-spec/miniprotocols.tex` 1392-1393 at ouroboros-network
    * c45735a5), each once (1396-1398 at 2fb69829). The ids are checked as the reference's
    * `recvMsgRequestTxs` checks them (`Outbound.hs:179-209` at ouroboros-network 4646039f): from
    * the last to the first (`foldr`), each first against those already checked
    * ([[Violation.DuplicateTxIds]]), then against the window
    * ([[Violation.RequestedUnavailableTx]]), and the first failure, from the end, is the refusal.
    *
    * An id offered more than once in the window is outstanding once per advertisement: a request
    * takes the oldest advertisement of the id not yet asked for, and asking for an id whose
    * advertisements have all been asked for is [[Violation.AlreadyRequested]], where the reference
    * would look it up. So the bodies served between acknowledgements are at most the advertisements
    * of the window. An approved deviation (ADR 0008, amendment of 2026-11-14, requests for
    * transaction bodies): the reference's receivers ask for an id again only after it was
    * advertised again, V1 when it is no longer in its own unacknowledged sequence (`Inbound/V1.hs`
    * 365-375), V2 when an advertisement puts it back among those available (`Inbound/V2/State.hs`
    * 1040-1043, 1446-1453; the duplicate is expected, 370-375), at ouroboros-network c45735a5.
    *
    * A duplicate id is refused and the connection ends, as `ProtocolErrorDuplicateTxIds` of
    * ouroboros-network `3e6802b18` (PR #5435, in 2fb69829 and 4646039f) and the network
    * specification's `MsgRequestTxs` ("MUST NOT contain duplicates") require. ouroboros-network
    * c45735a5, which cardano-node 11.1.3 links, sends the transaction, while it is still in the
    * mempool, once for each time the request names it, and refuses a request with any id outside
    * the window whatever its place (`TxSubmission/Outbound.hs:171-193`). An approved deviation
    * (`docs/decisions.md`, #956, 2026-11-14): no 11.1.3 peer names an id twice, as its requests are
    * maps from id to size.
    *
    * Under [[BodiesRule.Entries]] the request is checked and marked in one fold, as the reference
    * does at ouroboros-network f4bf3dd0: the rule above is then the reference's own, and the
    * refusal of an id asked for again is its `ProtocolErrorDuplicateTxIds`.
    *
    * @return
    *   The window with the advertisements asked for marked.
    */
  def bodies(rule: BodiesRule)(
      unacked: Vector[Advertised[Bytes]],
      ids: Vector[Bytes]
  ): Either[Violation, Vector[Advertised[Bytes]]] = rule match
    case BodiesRule.Advertisement => advertisements(unacked, ids)
    case BodiesRule.Entries       => entries(unacked, ids)

  /** [[BodiesRule.Entries]]: each id from the last to the first, as `lookupTxIds` folds them
    * (`TxSubmission/Outbound.hs:214-241` at ouroboros-network f4bf3dd0), against the entries asked
    * for before the request (`requestedIdxs`).
    */
  private def entries(
      unacked: Vector[Advertised[Bytes]],
      ids: Vector[Bytes]
  ): Either[Violation, Vector[Advertised[Bytes]]] =
    ids.reverseIterator
      .foldLeft[Either[Violation, (Set[Bytes], Vector[Advertised[Bytes]])]](
        Right((Set.empty, unacked))
      ) { (checked, id) =>
        checked.flatMap((seen, window) =>
          if seen(id) then Left(Violation.DuplicateTxIds(id))
          else
            unacked.indexWhere(a => a.id == id && !a.requested) match
              case -1 if unacked.exists(_.id == id) => Left(Violation.DuplicateTxIds(id))
              case -1                               => Left(Violation.RequestedUnavailableTx)
              case at => Right((seen + id, window.updated(at, Advertised(id, requested = true))))
        )
      }
      .map(_._2)

  /** [[BodiesRule.Advertisement]]. */
  private def advertisements(
      unacked: Vector[Advertised[Bytes]],
      ids: Vector[Bytes]
  ): Either[Violation, Vector[Advertised[Bytes]]] =
    // the reference's checks of the whole request first (`lookupTxIds`, a right fold that stops at the
    // first refusal, `TxSubmission/Outbound.hs:242-261`, ouroboros-network 7732e7ec), so that the approved
    // rule below never stands in for a refusal of the reference's
    ids.reverseIterator
      .foldLeft[Either[Violation, Set[Bytes]]](Right(Set.empty)) { (checked, id) =>
        checked.flatMap(seen =>
          if seen(id) then Left(Violation.DuplicateTxIds(id))
          else if !unacked.exists(_.id == id) then Left(Violation.RequestedUnavailableTx)
          else Right(seen + id)
        )
      }
      .flatMap(_ =>
        ids.reverseIterator.foldLeft[Either[Violation, Vector[Advertised[Bytes]]]](Right(unacked)) {
          (checked, id) =>
            checked.flatMap(window =>
              window.indexWhere(a => a.id == id && !a.requested) match
                case -1 => Left(Violation.AlreadyRequested(id))
                case at => Right(window.updated(at, Advertised(id, requested = true)))
            )
        }
      )

  /** The receiver's byte limit for a message in state `StTxs`: `largeByteLimit`
    * (`byteLimitsTxSubmission2`, ouroboros-network c45735a5
    * `ouroboros-network/protocols/lib/Ouroboros/Network/Protocol/TxSubmission2/Codec.hs:47-58`;
    * `ouroboros-network/api/lib/Ouroboros/Network/Protocol/Limits.hs:105-106`), the codec's own
    * ([[TxSubmission2.maxMessageBytes]]).
    */
  val ReplyByteLimit: Long = TxSubmission2.MaxMessageBytes.toLong

  /** `MsgReplyTxs` around its transactions: the array of two, the tag, and the indefinite list's
    * start and break.
    */
  private val ReplyFraming = 4L

  /** How many of the bodies of one reply, of the encoded `sizes` in request order, it carries: the
    * longest prefix whose reply stays within [[ReplyByteLimit]], so a reply is never one an honest
    * receiver refuses. A body left out is one the reply omits, as one no longer held is omitted.
    *
    * The bound cannot be reached today and is kept as defence in depth. The bodies of one reply are
    * those of distinct ids of the unacknowledged window, so at most [[MaxUnacknowledged]] (10),
    * each at most `TxSubmission2.MaxOriginalBytes` (65,536) bytes, 65,545 encoded (a held
    * transaction is also no larger than the protocol's maximum transaction size): 655,454 bytes at
    * most.
    */
  def replyWithin(sizes: Vector[Long]): Int =
    sizes.scanLeft(ReplyFraming)(_ + _).drop(1).takeWhile(_ <= ReplyByteLimit).size

  def offers(ids: Vector[Bytes], requested: Int): Either[Violation, Unit] =
    if ids.sizeIs > requested then Left(Violation.ExcessOffers(ids.size, requested))
    else if ids.distinct.sizeIs != ids.size then Left(Violation.DuplicateOffer)
    else Right(())

  /** The reference's state deadlines, `timeLimitsTxSubmission2` (ouroboros-network c45735a5,
    * `Ouroboros/Network/Protocol/TxSubmission2/Codec.hs:78-88`): `StInit`, `StIdle` and blocking
    * `StTxIds` wait for ever, non-blocking `StTxIds` and `StTxs` have `shortWait`. Our server emits
    * only blocking ID requests, so its ID wait is indefinite.
    */
  def timeLimit(state: TxSubmission2.State): Option[FiniteDuration] = state match
    case TxSubmission2.State.Txs | TxSubmission2.State.Ids(false) => Some(ShortWait)
    case _                                                        => None
