// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.consensus.leios.fetch

import scala.collection.immutable.Queue

/** How many entries a queue of node-owned work holds, queued and running together: at least one
  * (`newOwnedWork`, ouroboros-consensus ee9649b0 `MiniProtocol/LeiosFetch/OwnedWork.hs:64-69`,
  * which calls `error` on a capacity that is not positive).
  */
opaque type WorkCapacity = Int

object WorkCapacity:
  /** The capacity, unless it is not positive. */
  def from(entries: Int): Option[WorkCapacity] = Option.when(entries > 0)(entries)

  /** The kernel's three queues (`Kernel.hs:284-286` at ee9649b0). */
  val Metadata: WorkCapacity = 128
  val Bodies: WorkCapacity = 2
  val Forged: WorkCapacity = 4

  extension (capacity: WorkCapacity) def entries: Int = capacity
  given CanEqual[WorkCapacity, WorkCapacity] = CanEqual.derived

/** The capacities of the node's three queues of owned work: accepted announcements, prepared bodies
  * and forged endorser blocks (`newLeiosFetchKernelFromState`, `Kernel.hs:284-286` at ee9649b0).
  */
final case class WorkCapacities(
    metadata: WorkCapacity,
    bodies: WorkCapacity,
    forged: WorkCapacity
) derives CanEqual

object WorkCapacities:
  val default: WorkCapacities =
    WorkCapacities(WorkCapacity.Metadata, WorkCapacity.Bodies, WorkCapacity.Forged)

/** Which admission of a queue an entry is: a key can be admitted again once its entry has gone, and
  * a caller who waits for the first is not answered by the second. The reference gives each entry a
  * `TMVar` of its own; this is its name here.
  */
opaque type Ticket = BigInt

object Ticket:
  private[fetch] val first: Ticket = BigInt(0)
  extension (ticket: Ticket) private[fetch] def next: Ticket = ticket + 1
  given CanEqual[Ticket, Ticket] = CanEqual.derived

/** The work can no longer be admitted, or an admission waited for will not be answered
  * (`WorkClosed`, `OwnedWork.hs:57-62` at ee9649b0).
  */
case object WorkClosed

/** What a queue is doing (`stopped` and `failure`, `OwnedWork.hs:39-41` at ee9649b0): admitting;
  * draining, admitting nothing new; or failed, its waiters refused. A failure stops the queue too.
  */
enum WorkStatus derives CanEqual:
  case Open, Draining, Failed

/** A queued key whose entry is not waiting for a worker: the invariant the transitions keep, broken
  * (the `error` of `withOwnedWorkN` 's dequeue, `OwnedWork.hs:177-178` at ee9649b0). A worker that
  * meets it fails with it, as the reference's worker dies of that `error`.
  */
case object QueuedWithoutOwner

/** What a caller of [[OwnedWork.submit]] got (`Admission`, `OwnedWork.hs:49-55` at ee9649b0): the
  * entry it now owns, another caller's entry for the key it joins, or a key already done, whose
  * wait is answered at once.
  */
enum WorkAdmission[K] derives CanEqual:
  case Owned(key: K, ticket: Ticket)
  case Joined(key: K, ticket: Ticket)
  case Completed()

  /** `newlyOwned`: this caller supplied the payload. */
  def newlyOwned: Boolean = this match
    case Owned(_, _)                => true
    case Joined(_, _) | Completed() => false

/** Where an entry is: queued, waiting for a worker (its key in `queued`); taken by a worker; or
  * past its first phase, its handler having returned its settlement (the `TMVar` its waiters read,
  * full, `OwnedWork.hs:42` and `184` at ee9649b0). Only a taken entry is accepted or settled, so a
  * queued key always has its queued entry.
  */
enum WorkPhase derives CanEqual:
  case Queued, Taken, Accepted

/** An entry queued or running: its payload, which admission it is, and its phase. */
final case class WorkEntry[V](payload: V, ticket: Ticket, phase: WorkPhase)

/** A bounded queue of work the node owns, admitted in the same transaction as what creates it, and
  * kept until its handler settles it, whoever admitted it (`OwnedWork`, `OwnedWork.hs:27-47` at
  * ee9649b0). Queued and running entries share the bound. A key whose work is confirmed done is
  * remembered, without its payload, until its owner prunes it; such keys take no capacity.
  *
  * Each transition is a pure function: the queue is one part of the state the fetch holds in one
  * `Ref`, and a transaction over that state composes them. Whether the node is closing is read from
  * that state (`externallyClosing`) and given to the transitions that need it.
  *
  * @param retain
  *   which completed keys are still remembered: the owner's last pruning frontier
  *   (`retainCompletion`)
  */
final case class OwnedWork[K, V] private (
    capacity: WorkCapacity,
    status: WorkStatus,
    entries: Map[K, WorkEntry[V]],
    queued: Queue[K],
    completed: Set[K],
    retain: K => Boolean,
    nextTicket: Ticket
):
  private def admitting(closing: Boolean): Either[WorkClosed.type, Unit] =
    Either.cond(!closing && status == WorkStatus.Open, (), WorkClosed)

  /** `submitWork` (`OwnedWork.hs:71-91` at ee9649b0): the key's entry, joined if it has one, done
    * at once if its work was confirmed; `None` while the queue is full, for the whole transaction
    * to run again on the next change, as STM's `check` retries it.
    */
  def submit(
      key: K,
      payload: V,
      closing: Boolean
  ): Either[WorkClosed.type, Option[(OwnedWork[K, V], WorkAdmission[K])]] =
    admitting(closing).map(_ =>
      entries.get(key) match
        case Some(entry) => Some((this, WorkAdmission.Joined(key, entry.ticket)))
        case None if completed.contains(key) => Some((this, WorkAdmission.Completed()))
        case None =>
          Option.when(entries.sizeIs < capacity.entries)(
            (
              copy(
                entries = entries.updated(key, WorkEntry(payload, nextTicket, WorkPhase.Queued)),
                queued = queued.enqueue(key),
                nextTicket = nextTicket.next
              ),
              WorkAdmission.Owned(key, nextTicket)
            )
          )
    )

  /** `canSubmitWork` (`OwnedWork.hs:93-109` at ee9649b0): whether a new entry for the key would be
    * admitted now; an existing entry is not room for another payload of its key.
    */
  def canSubmit(key: K, closing: Boolean): Either[WorkClosed.type, Boolean] =
    admitting(closing).map(_ => !entries.contains(key) && entries.sizeIs < capacity.entries)

  /** `awaitAdmission` (`awaitResult`, `OwnedWork.hs:111-118` at ee9649b0): whether the admitted
    * entry's first phase has ended. A failed queue refuses its waiters; closing alone does not. An
    * entry gone, or replaced by a later admission of its key, ended its first phase before it went,
    * or the queue failed.
    */
  def answered(admission: WorkAdmission[K]): Either[WorkClosed.type, Boolean] =
    admission match
      case WorkAdmission.Completed() => Right(true)
      case WorkAdmission.Owned(key, ticket) =>
        phaseOf(key, ticket)
      case WorkAdmission.Joined(key, ticket) =>
        phaseOf(key, ticket)

  private def phaseOf(key: K, ticket: Ticket): Either[WorkClosed.type, Boolean] =
    if status == WorkStatus.Failed then Left(WorkClosed)
    else Right(entries.get(key).filter(_.ticket == ticket).forall(_.phase == WorkPhase.Accepted))

  /** `pruneCompleted` (`OwnedWork.hs:120-123` at ee9649b0): only completed keys are forgotten, and
    * `keep` is the frontier a later completion is judged by.
    */
  def pruneCompleted(keep: K => Boolean): OwnedWork[K, V] =
    copy(completed = completed.filter(keep), retain = keep)

  /** A worker's next entry, taken off the queue and still owned (`OwnedWork.hs:173-181` at
    * ee9649b0); `None` while the queue is empty, for the worker to wait for a change. A queued key
    * whose entry is not queued is the reference's `error`, [[QueuedWithoutOwner]]: an entry leaves
    * the map only once taken, or with the queue in an abort, so the transitions never make one.
    */
  def take: Either[QueuedWithoutOwner.type, Option[(OwnedWork[K, V], (K, V, Ticket))]] =
    queued.dequeueOption match
      case None => Right(None)
      case Some((key, after)) =>
        entries.get(key).filter(_.phase == WorkPhase.Queued) match
          case None => Left(QueuedWithoutOwner)
          case Some(entry) =>
            Right(
              Some(
                (
                  copy(
                    entries = entries.updated(key, entry.copy(phase = WorkPhase.Taken)),
                    queued = after
                  ),
                  (key, entry.payload, entry.ticket)
                )
              )
            )

  /** The taken entry's handler returned its settlement: its waiters are answered (`putTMVar
    * accepted`, `OwnedWork.hs:184` at ee9649b0). Any other entry, or none, is left as it is.
    */
  def accepted(key: K, ticket: Ticket): OwnedWork[K, V] =
    entries.get(key).filter(entry => entry.ticket == ticket && entry.phase == WorkPhase.Taken) match
      case Some(entry) =>
        copy(entries = entries.updated(key, entry.copy(phase = WorkPhase.Accepted)))
      case None => this

  /** The taken entry's settlement ended: the entry goes, and its key is remembered as done if the
    * work was confirmed and the frontier still keeps it (`OwnedWork.hs:186-191` at ee9649b0). Only
    * the entry a worker took, by its ticket, is settled: a queued one keeps its place.
    */
  def settled(key: K, ticket: Ticket, confirmed: Boolean): OwnedWork[K, V] =
    entries
      .get(key)
      .filter(entry => entry.ticket == ticket && entry.phase != WorkPhase.Queued) match
      case Some(_) =>
        copy(
          entries = entries - key,
          completed = if confirmed && retain(key) then completed + key else completed
        )
      case None => this

  /** Normal close: no new entry is admitted, and the admitted ones drain (`OwnedWork.hs:162` at
    * ee9649b0). A failed queue stays failed.
    */
  def draining: OwnedWork[K, V] =
    if status == WorkStatus.Open then copy(status = WorkStatus.Draining) else this

  /** Whether every admitted entry has settled (`OwnedWork.hs:163` at ee9649b0). */
  def drained: Boolean = entries.isEmpty

  /** A worker failed: the queue admits nothing and refuses its waiters (`OwnedWork.hs:193-198` at
    * ee9649b0). Only the first failure is the cause, which its supervisor keeps.
    */
  def failed: OwnedWork[K, V] =
    if status == WorkStatus.Failed then this else copy(status = WorkStatus.Failed)

  /** An abort: every entry, queued or running, is returned for its owner to abandon in the same
    * transaction, and the queue is emptied and refuses its waiters (`abort`, `OwnedWork.hs:199-210`
    * at ee9649b0).
    */
  def aborted: (OwnedWork[K, V], List[(K, V)]) =
    (
      copy(
        status = WorkStatus.Failed,
        entries = Map.empty,
        queued = Queue.empty,
        completed = Set.empty
      ),
      entries.toList.map((key, entry) => (key, entry.payload))
    )

object OwnedWork:
  /** `newOwnedWork` (`OwnedWork.hs:64-69` at ee9649b0): empty, open, and remembering every
    * completed key until the first pruning.
    */
  def empty[K, V](capacity: WorkCapacity): OwnedWork[K, V] =
    OwnedWork(capacity, WorkStatus.Open, Map.empty, Queue.empty, Set.empty, _ => true, Ticket.first)
