// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node.leiosbudget

import cats.effect.kernel.Async
import cats.mtl.{Handle, Raise}
import cats.mtl.syntax.all.*
import cats.syntax.all.*
import scala.collection.immutable.{SortedMap, SortedSet}
import scala.concurrent.duration.FiniteDuration
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.consensus.leios.{
  AcquiredFrom,
  BytesSize,
  ElId,
  InsertBodySummary,
  LeiosAcquisition,
  LeiosJobId,
  LeiosJobPool,
  TxState
}
import xyz.kd5ujc.scarab.consensus.leios.fetch.{
  ArrivalBytes,
  BlockTxSources,
  FetchEvent,
  FetchRequest,
  LeiosTxsReplyFault,
  ReplyChecks
}
import xyz.kd5ujc.scarab.consensus.leios.peerbudget.{
  BudgetDecision,
  BudgetOutstanding,
  EbFetchState,
  EbState,
  FetchLimits
}
import xyz.kd5ujc.scarab.node.LeiosTxCache
import xyz.kd5ujc.scarab.node.forge.ForgedLeiosEb
import xyz.kd5ujc.scarab.node.leiosfetch.{MVar, Readiness, Replies}
import xyz.kd5ujc.scarab.node.mempool.LeiosTxIndex
import xyz.kd5ujc.scarab.protocol.LeiosWord.Word32
import xyz.kd5ujc.scarab.protocol.{
  EbPoint,
  LeiosFetchFault,
  LeiosTxHash,
  ReferenceBuild,
  TxLocation
}
import xyz.kd5ujc.scarab.storage.{LeiosEb, LeiosStore, LeiosStoreError, LeiosWrite, LocalFill}

import BudgetReplies.{Disposition, Handled}

/** What the node does with a LeiosFetch answer, and with an endorser block it forged
  * (`MiniProtocol/LeiosFetch/Client/Replies.hs:294-757` of ouroboros-consensus ea09ca5b; its
  * `LeiosFetchClientContext`, `142-168`, is this class's parameters).
  *
  * An answer is handled to its end before the next one of its peer is taken: checked, given back to
  * the peer's budget, written, and settled once its write has landed. What is acquired is told as
  * the write lands, whatever of it the store took: the store drops the write of a point it has
  * collected already, which [[LeiosAcquisition]] allows. A peer that goes while a write is under
  * way settles nothing of it: the write still lands, and the endorser block is fetched again.
  *
  * An answer an honest peer would not send is raised as its [[LeiosFetchFault]], which ends the
  * connection. The store's failure is the node's own: it is told to `failed`, which stops the node,
  * and never charged to the peer.
  *
  * @param mempool
  *   the index of the node's mempool, which a body's transactions are taken from (`lfcMempoolTxs`)
  * @param emit
  *   tells the rest of the node what was acquired; called under `outstanding`, so it must not wait
  * @param now
  *   the time since the start of the chain, by which an acquisition's age is told
  * @param prevalidate
  *   where a voting node offers a peer's transactions for pre-validation (`LeiosPrevalidation`, an
  *   Improvement, #79), once their write landed; the offer only queues them
  */
final class BudgetReplies[F[_], P](
    limits: FetchLimits,
    outstanding: MVar[F, BudgetOutstanding[P]],
    readiness: Readiness[F],
    cache: LeiosTxCache[F],
    mempool: F[LeiosTxIndex],
    store: LeiosStore[F],
    emit: Vector[LeiosAcquisition] => F[Unit],
    now: F[FiniteDuration],
    observe: FetchEvent[P] => F[Unit],
    failed: LeiosStoreError => F[Unit],
    prevalidate: Option[(EbPoint, Vector[(Int, LeiosTxHash, Bytes)]) => F[Unit]]
)(using F: Async[F]):

  /** `processLeiosBlock` (`Client/Replies.hs:309-392` at ea09ca5b) of the bytes `peer` sent for
    * `request`. Bytes that are not the endorser block asked for change nothing. A body that is and
    * is refused is held with nothing to fetch, so that neither its closure nor the same bytes sent
    * again cost anything more at this point; it is never written or told of. The size the peer
    * offered is checked last, once the body is the node's: dropping it would let a peer deny the
    * node an endorser block by misstating its own offer.
    */
  def block(peer: P, request: FetchRequest.Body, bytes: Bytes)(using
      raise: Raise[F, LeiosFetchFault]
  ): F[Handled] =
    val point = request.point
    val sent = BytesSize.wrap(bytes.size.toLong)
    def arrived(as: ArrivalBytes): F[Unit] = observe(FetchEvent.BlockArrived(peer, point, as))
    def refused(fault: LeiosFetchFault): F[Handled] =
      arrived(ArrivalBytes.invalid(sent)) *> raise.raise(fault)
    val missized = LeiosFetchFault
      .BlockWrongSize(point, word32(request.offeredSize), word32(sent))
      .raise[F, Unit]
      .whenA(sent != request.offeredSize)
    // decoded before the state is taken, which the answers of every peer share
    F.delay(Replies.validated(request, bytes, ReferenceBuild.Release12_0)).flatMap {
      case Left(fault: LeiosFetchFault.BodyHashMismatch) => refused(fault)
      case verdict =>
        outstanding
          .evalModify(o => disposed(peer, request, sent, verdict, o))
          .flatTap(_ => readiness.signal)
          .flatMap {
            case Disposition.Refused(fault) => refused(fault)
            case Disposition.Discarded(as)  => arrived(as) *> missized.as(Handled.Done)
            case Disposition.ToWrite(eb, located, cached) =>
              stored(writeWithLocalTxs(point, eb, located, cached))(
                settleBody(peer, point, eb, _) *> missized
              )
          }
    }

  /** What is done with the body, with the request given back: under the state, so that an answer
    * settled meanwhile is seen (`Client/Replies.hs:324-348` at ea09ca5b). The body goes into the
    * transaction cache here, which says where some recent point holds any of its transactions.
    */
  private def disposed(
      peer: P,
      request: FetchRequest.Body,
      sent: BytesSize,
      verdict: Either[LeiosFetchFault, LeiosEb],
      o: BudgetOutstanding[P]
  ): F[(BudgetOutstanding[P], Disposition)] =
    val point = request.point
    val refunded = BudgetDecision.refundEbRequest(peer, point, request.offeredSize, o)
    verdict match
      case Left(fault) =>
        F.pure((refunded.acquireEbBody(point, LeiosJobPool.empty), Disposition.Refused(fault)))
      case Right(eb) =>
        o.ebState.get(point).map(_.fetch) match
          case None => F.pure((refunded, Disposition.Discarded(ArrivalBytes.evicted(sent))))
          // another answer's write settled first
          case Some(EbFetchState.BodyAcquired(_)) =>
            F.pure((refunded, Disposition.Discarded(ArrivalBytes.extra(sent))))
          case Some(EbFetchState.NoBody) =>
            cache
              .insertBody(point, eb)
              .map((cached, located) => (refunded, Disposition.ToWrite(eb, located, cached)))

  /** `writeBodyWithLocalTxs` (`Client/Replies.hs:502-550` at ea09ca5b): the body written with those
    * of its transactions the node has at hand, so that none of them is fetched: those its mempool
    * holds, and the others that landed at another point (`located`), which the store copies from
    * there. Those of the mempool that the write landed are recorded as validated under its version.
    * Gives the offsets the write found or left at the point, whatever a promotion does since.
    */
  private def writeWithLocalTxs(
      point: EbPoint,
      eb: LeiosEb,
      located: SortedMap[Int, TxLocation],
      cached: Option[InsertBodySummary]
  )(using Raise[F, LeiosStoreError]): F[SortedSet[Int]] =
    val refs = Replies.references(eb)
    for
      index <- mempool
      pooled = refs.flatMap { case (off, (hash, _)) => index.txs.get(hash).map(off -> _) }
      fills = (located -- pooled.keySet).toVector.map(LocalFill(_, _))
      _ <- observe(
        FetchEvent.TxSources(
          point,
          BlockTxSources(fills.size, pooled.size, refs.size - fills.size - pooled.size),
          cached
        )
      )
      held <- written(LeiosWrite.EbBodyOffsets(point, eb, fills, pooled))
      _ <- index.protVer.traverse_(version =>
        cache.insertLandedTxs(
          point,
          landedAt(refs, pooled.keySet & held),
          TxState.Validated(version)
        )
      )
    yield held

  /** `settleBody` (`Client/Replies.hs:417-478` at ea09ca5b), once the body's write has landed: the
    * body is held, with jobs for the transactions the point does not hold, and what is acquired is
    * told. Nothing where the point was pruned meanwhile, or another answer settled first.
    */
  private def settleBody(
      peer: P,
      point: EbPoint,
      eb: LeiosEb,
      held: SortedSet[Int]
  ): F[Unit] =
    val refs = Replies.references(eb)
    val size = BytesSize.wrap(eb.encodedSize)
    def arrived(as: BytesSize => ArrivalBytes): FetchEvent[P] =
      FetchEvent.BlockArrived(peer, point, as(size))
    for
      told <- settle(o =>
        def dropped(as: BytesSize => ArrivalBytes) =
          (
            o,
            Vector.empty[LeiosAcquisition],
            (_: FiniteDuration) => Vector[FetchEvent[P]](arrived(as))
          )
        o.ebState.get(point) match
          case None                                           => dropped(ArrivalBytes.evicted)
          case Some(EbState(_, EbFetchState.BodyAcquired(_))) => dropped(ArrivalBytes.extra)
          case Some(EbState(onset, EbFetchState.NoBody))      =>
            // only here: an answer that settles nothing does not pay for the division
            val jobs = LeiosJobPool.of(limits.maxJob, limits.maxJobTxCount, refs -- held)
            val body = LeiosAcquisition.Eb(
              point,
              size,
              Replies.bytesOf(refs).toBigInt,
              AcquiredFrom.Fetched(onset)
            )
            (
              o.acquireEbBody(point, jobs),
              body +: Option.when(jobs.isEmpty)(LeiosAcquisition.EbTxs(point)).toVector,
              (at: FiniteDuration) =>
                val age = onset.map(at - _)
                Vector(arrived(ArrivalBytes.good), FetchEvent.BlockAcquired(point, age)) ++
                  Option.when(jobs.isEmpty)(FetchEvent.BlockTxsAcquired(point, age))
            )
      )
      _ <- cache.insertLandedTxs(point, landedAt(refs, held), TxState.Inserted(()))
      _ <- readiness.signal
      _ <- traced(told)
    yield ()

  /** `acquireForgedEb` (`Client/Replies.hs:571-617` at ea09ca5b): an endorser block the node's own
    * forge produced in the election `el`, taken in as one that arrived with no peer: its body into
    * the cache, then written together with its whole closure; once that landed its transactions are
    * recorded as validated under the forge's version, the endorser block is held with no job left,
    * and what of it was not told yet is.
    */
  def forged(el: ElId, eb: ForgedLeiosEb)(using Raise[F, LeiosStoreError]): F[Unit] =
    val point = EbPoint(el.slot, eb.point.hash)
    val refs = Replies.references(eb.body)
    val closure = SortedMap.from(eb.closure.toVector.zipWithIndex.map { case ((_, bytes), off) =>
      off -> bytes
    })
    for
      _ <- cache.insertBody(point, eb.body)
      _ <- written(LeiosWrite.EbBodyOffsets(point, eb.body, Vector.empty, closure))
      _ <- cache.insertLandedTxs(
        point,
        landedAt(refs, refs.keySet),
        TxState.Validated(eb.txsProtVer)
      )
      told <- settle { o =>
        val onset = o.ebState.get(point).flatMap(_.onset)
        val (next, acquired) = o.holdForgedEb(
          el,
          point.hash,
          BytesSize.wrap(eb.body.encodedSize),
          Replies.bytesOf(refs).toBigInt
        )
        (
          next,
          acquired,
          (at: FiniteDuration) =>
            acquired.map {
              case LeiosAcquisition.Eb(_, _, _, _) =>
                FetchEvent.BlockAcquired(point, onset.map(at - _))
              case LeiosAcquisition.EbTxs(_) =>
                FetchEvent.BlockTxsAcquired(point, onset.map(at - _))
            }
        )
      }
      _ <- readiness.signal
      _ <- traced(told)
    yield ()

  /** `processLeiosBlockTxs` (`Client/Replies.hs:620-704` at ea09ca5b) of the transactions `peer`
    * sent for `request`. The number of them and the size of every job are checked first, without
    * hashing, so that a peer that sends too much is ended even for a job completed since. Only jobs
    * still pending are hashed and written. The state is not held through either, so it may be stale
    * by then, harmlessly: a completed job never becomes pending again, and a transaction written
    * again is the same bytes.
    *
    * The bytes are given back to the peer's budget as soon as the answer is read; its jobs stay
    * this peer's until the write lands.
    */
  def transactions(peer: P, request: FetchRequest.Transactions, txs: Vector[Bytes])(using
      raise: Raise[F, LeiosFetchFault]
  ): F[Handled] =
    val point = request.point
    val jobs = request.jobs.toSortedMap
    val batch = BytesSize.wrap(txs.foldLeft(0L)(_ + _.size.toLong))
    def checked[A](result: Either[LeiosTxsReplyFault, A]): F[A] =
      result.fold(
        fault =>
          observe(FetchEvent.TxsArrived(peer, point, ArrivalBytes.invalid(batch))) *>
            raise.raise(Replies.txsFault(point, fault)),
        F.pure
      )
    for
      aligned <- checked(
        ReplyChecks
          .aligned(request.jobs, txs)
          .flatTap(aligned =>
            jobs.toVector
              .traverse_((id, job) => ReplyChecks.checkJobSize(aligned, LeiosJobId(id), job))
          )
      )
      refunded <- outstanding.modify { o =>
        val next = BudgetDecision.refundTxRequest(peer, batch, o)
        (next, next)
      }
      _ <- readiness.signal
      pending = BudgetDecision.pendingJobs(request, refunded)
      unused = (jobs -- pending.keySet).values.map(_.bytes).foldLeft(BytesSize.zero)(_ + _)
      discarded = refunded.ebState.get(point).map(_.fetch) match
        case Some(EbFetchState.BodyAcquired(_)) => ArrivalBytes.extra(unused)
        // pruned meanwhile, and perhaps announced again since: transactions are asked for only once
        // the body is held
        case Some(EbFetchState.NoBody) | None => ArrivalBytes.evicted(unused)
      ingested <- checked(
        pending.toVector.flatTraverse((id, job) =>
          ReplyChecks.checkJobCommitment(aligned, LeiosJobId(id), job)
        )
      )
      handled <- stored(
        written(
          LeiosWrite.TxsLanded(point, SortedMap.from(ingested.map((off, _, raw) => off -> raw)))
        )
      )(_ =>
        for
          // once the write landed, so that the cache holds a transaction only once the store does
          landed <- cache.insertArrived(
            point,
            ingested.map((off, hash, raw) => (off, hash, BytesSize.wrap(raw.size.toLong))),
            TxState.Inserted(())
          )
          _ <- prevalidate.traverse_(_(point, ingested))
          _ <- settleTxs(peer, request, landed |+| discarded)
        yield ()
      )
    yield handled

  /** `settleTxs` (`Client/Replies.hs:711-747` at ea09ca5b): the request's jobs retired, now that
    * the write of their transactions has landed, and the closure told if this left the point no
    * job.
    */
  private def settleTxs(
      peer: P,
      request: FetchRequest.Transactions,
      arrival: ArrivalBytes
  ): F[Unit] =
    val point = request.point
    def jobsOf(o: BudgetOutstanding[P]): Option[LeiosJobPool] =
      o.ebState.get(point).map(_.fetch).collect { case EbFetchState.BodyAcquired(jobs) => jobs }
    settle { o =>
      val next = BudgetDecision.completeTxRequest(peer, request, o)
      val completed = jobsOf(o).exists(!_.isEmpty) && jobsOf(next).exists(_.isEmpty)
      val onset = next.ebState.get(point).flatMap(_.onset)
      (
        next,
        Option.when(completed)(LeiosAcquisition.EbTxs(point)).toVector,
        (at: FiniteDuration) =>
          FetchEvent.TxsArrived(peer, point, arrival) +:
            Option
              .when(completed)(FetchEvent.BlockTxsAcquired(point, onset.map(at - _)))
              .toVector
      )
    }.flatMap(told => readiness.signal *> traced(told))

  /** `write` handed to the store's writer and landed. Both waits can be cancelled: a write that was
    * accepted lands all the same.
    */
  private def written[R](write: LeiosWrite[R])(using Raise[F, LeiosStoreError]): F[R] =
    F.uncancelable(poll => store.submit(write, poll)).flatMap(_.await)

  /** `settled` of what the store gives `write`. Its failure is told as the node's, and ends the
    * handling, and with it the client.
    */
  private def stored[A](write: Raise[F, LeiosStoreError] ?=> F[A])(
      settled: A => F[Unit]
  ): F[Handled] =
    Handle
      .allow[LeiosStoreError](write.map(_.asRight[LeiosStoreError]))
      .rescue(error => F.pure(error.asLeft[A]))
      .flatMap(
        _.fold(error => failed(error).as(Handled.Stopped(error)), settled(_).as(Handled.Done))
      )

  /** A settlement, its acquisitions told under the lock that orders them, and what it gives:
    * neither the state nor what was told of it happens without the other (`modifyMVarMasked`,
    * `Client/Replies.hs:427-451` at ea09ca5b).
    */
  private def settle[X](
      change: BudgetOutstanding[P] => (BudgetOutstanding[P], Vector[LeiosAcquisition], X)
  ): F[X] =
    F.uncancelable(_ =>
      outstanding.evalModify { o =>
        val (next, acquired, value) = change(o)
        emit(acquired).as((next, value))
      }
    )

  /** What a settlement has to tell, at the time read after it, so that the ages run until what was
    * acquired is told (`Client/Replies.hs:463-465` at ea09ca5b).
    */
  private def traced(told: FiniteDuration => Vector[FetchEvent[P]]): F[Unit] =
    now.flatMap(at => told(at).traverse_(observe))

  private def landedAt(
      refs: Replies.References,
      offsets: collection.Set[Int]
  ): Vector[(Int, LeiosTxHash)] =
    refs.toVector.collect { case (off, (hash, _)) if offsets(off) => off -> hash }

  private def word32(size: BytesSize): Word32 = Word32.wrap(size.toLong)

object BudgetReplies:
  /** What became of the handling of an answer that is no fault of its peer. */
  enum Handled derives CanEqual:
    /** It ended, whether or not the answer was of use. */
    case Done

    /** The node's store failed with `error`, which ends the client too: the reference's client
      * waits for the write in its own thread, where the failure is thrown.
      */
    case Stopped(error: LeiosStoreError)

  /** What is done with a body, decided while the state is held (`BodyDisposition`,
    * `Client/Replies.hs:395-402` at ea09ca5b).
    */
  private enum Disposition:
    /** Beyond its point's bounds, or undecodable, so never written. */
    case Refused(fault: LeiosFetchFault)

    /** No longer wanted, its bytes counted so. */
    case Discarded(arrival: ArrivalBytes)

    /** Wanted, with where the cache knows its transactions to be, and its summary of the body. */
    case ToWrite(
        eb: LeiosEb,
        located: SortedMap[Int, TxLocation],
        cached: Option[InsertBodySummary]
    )
