// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node

import scala.annotation.tailrec
import scala.collection.immutable.TreeSet
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.consensus.{ChainSelection, SelectView}
import xyz.kd5ujc.scarab.consensus.leios.CertRb
import xyz.kd5ujc.scarab.ledger.Header
import xyz.kd5ujc.scarab.network.selection.BlockFetchPolicy
import xyz.kd5ujc.scarab.network.selection.BlockFetchPolicy.Refusal
import xyz.kd5ujc.scarab.protocol.ChainSync.Point
import xyz.kd5ujc.scarab.protocol.ReferenceBuild

/** Praos candidate boundary of BlockFetch, without Peras weights or Genesis selection. Reference:
  * consensus 82ecba329 MiniProtocol/BlockFetch/ClientInterface.hs 256–284 and
  * Util/AnchoredFragment.hs 167–210; network c45735a5 BlockFetch/Decision.hs
  * filterPlausibleCandidates, selectForkSuffixes and filterNotAlreadyFetched. A candidate whose
  * point slots never decrease takes a bounded intersection search; any other is scanned from its
  * tip ([[SlotOrder]]). The owner supplies one coherent selected-chain snapshot and any additional
  * downloaded blocks retained outside that chain.
  */
private[node] object FetchCandidates:

  /** The selected chain of one decision and its newest slot. Membership is the window's own
    * ([[ChainSelection.Local.contains]]: its anchor and blocks), whose point set is built once per
    * window, so a decision that sees the same window as the one before builds nothing.
    */
  final class Selected private (val local: ChainSelection.Local, val newestSlot: Option[BigInt]):
    def holds(point: Point): Boolean = local.contains(point)

  object Selected:
    def of(local: ChainSelection.Local): Selected =
      new Selected(
        local,
        (Iterator.single(local.anchor) ++ local.blocks.iterator.map(_.point))
          .flatMap(slotOf)
          .maxOption
      )

  private def slotOf(point: Point): Option[BigInt] = point match
    case Point.Block(slot, _) => Some(slot.value)
    case Point.Origin         => None

  /** Whether a candidate's header slots never decrease, as every candidate that passed the header
    * gate's slot check has them, or nothing is known of their order (a candidate no header gate
    * checked: a session made without one, in tests and tools).
    */
  enum SlotOrder:
    case NonDecreasing, Unchecked

  /** How an [[Announced]] was found: by a scan of its whole candidate, or carried from the one
    * before it through the headers a batch added and removed.
    */
  enum Derivation:
    case Scanned, Carried

  /** The headers of a candidate from position `from` until (not including) `until`. */
  final case class Span(from: Int, until: Int)

  /** What a candidate keeps of what validating each of its headers revealed of its block's
    * certificate, as the build it is fetched under has it, chosen when the candidate's index is
    * built ([[of]]) and kept by every step after it.
    */
  enum CertRbs:
    /** A build whose blocks carry no Leios certificate (11.1, 11.2), whose candidate headers hold
      * no such value (`HeaderWithTime` has only `hwtHeader` and `hwtSlotRelativeTime`,
      * ouroboros-consensus 82ecba329d7d054340bf707d44fe6e9ac27cec40 `HeaderValidation.hs` 586-589
      * and 88ae3dbc203891130b77247d9efd0f5606da1533 `HeaderValidation.hs` 599-602): nothing is
      * looked up or kept, and a request matches each block as claiming none
      * ([[FetchCoordinator.Matching.Uncertified]]).
      */
    case Unkept

    /** The Leios build: one value for each header of the candidate, in its order, as its
      * `HeaderWithTime` holds `hwtCertRbInfo` (ouroboros-consensus ee9649b0 `HeaderValidation.hs`
      * 608-623).
      */
    case Kept(values: Vector[CertRb])

    /** These with `value` for a header rolled forward, read only where they are kept. */
    def appended(value: => CertRb): CertRbs = this match
      case Unkept       => Unkept
      case Kept(values) => Kept(values :+ value)

    /** These without the values of the oldest `count` headers. */
    def drop(count: Int): CertRbs = this match
      case Unkept       => Unkept
      case Kept(values) => Kept(values.drop(count))

    /** These with the values of the oldest `count` headers only. */
    def take(count: Int): CertRbs = this match
      case Unkept       => Unkept
      case Kept(values) => Kept(values.take(count))

    /** What a candidate started again with no headers keeps: as these, of no header. */
    def emptied: CertRbs = take(0)

  object CertRbs:
    /** What a candidate of `headers` keeps under `build`: under the Leios build what validating
      * each revealed, as `certRbOf` has it; under 11.1 and 11.2 nothing, and `certRbOf` is not
      * called.
      */
    def of(build: ReferenceBuild, headers: Vector[Header], certRbOf: Bytes => CertRb): CertRbs =
      build match
        case ReferenceBuild.Release11_1 | ReferenceBuild.Release11_2 => Unkept
        case ReferenceBuild.Leios | ReferenceBuild.Release12_0 =>
          Kept(headers.map(h => certRbOf(h.hash)))

  /** A candidate with what the decisions read of it besides its headers, kept as the candidate
    * changes rather than found again at each announcement or decision (issue 810): the order of its
    * slots, each header as BlockFetch sizes it, where a header does not extend the one before it,
    * its points (base and headers) with how often each occurs, and, under the Leios build, what
    * validating each header revealed of its block's certificate ([[CertRbs]]), which the block is
    * matched with when it arrives, as the reference keeps it in the candidate's `HeaderWithTime`
    * (`hwtCertRbInfo`, ouroboros-consensus ee9649b0 `HeaderValidation.hs` 611): a request carries
    * it from the decision on ([[FetchCoordinator.Allocation]]), whatever the session's header
    * history does meanwhile. A session carries it from batch to batch through [[forward]] and
    * [[backward]], which change the candidate exactly as a ChainSync batch does and touch only the
    * headers that batch adds or removes.
    *
    * Positions of headers that do not extend their predecessor are counted from the first header of
    * the last scan or rebase (`offset` is the position of the current first header), so that
    * dropping the oldest header leaves the others where they are; a rebase counts them from the
    * current first header again.
    */
  final class Announced private (
      val candidate: ChainSelection.Candidate,
      disorder: Int,
      blocks: Vector[BlockFetchPolicy.Header],
      offset: Long,
      breaks: TreeSet[Long],
      points: Map[Point, Int],
      certRbs: CertRbs,
      val derivation: Derivation
  ):
    def order: SlotOrder = if disorder == 0 then SlotOrder.NonDecreasing else SlotOrder.Unchecked

    /** Whether `point` is the candidate's base or the point of one of its headers. */
    def retains(point: Point): Boolean = points.contains(point)

    /** This index as `build` keeps it ([[CertRbs.of]]): itself where it is kept as `build` keeps
      * it; else kept again under `build`, with each header unrevealed, as a header no gate checked
      * ([[Announced.of]]): under the Leios build never as claiming no certificate, and under 11.1
      * and 11.2 with no values, as their decisions hold none.
      */
    def keptUnder(build: ReferenceBuild): Announced = (build, certRbs) match
      case (ReferenceBuild.Release11_1 | ReferenceBuild.Release11_2, CertRbs.Unkept) |
          (ReferenceBuild.Leios | ReferenceBuild.Release12_0, CertRbs.Kept(_)) =>
        this
      case (ReferenceBuild.Release11_1 | ReferenceBuild.Release11_2, CertRbs.Kept(_)) |
          (ReferenceBuild.Leios | ReferenceBuild.Release12_0, CertRbs.Unkept) =>
        new Announced(
          candidate,
          disorder,
          blocks,
          offset,
          breaks,
          points,
          CertRbs.of(build, candidate.headers, _ => CertRb.Unrevealed),
          derivation
        )

    /** The headers of `hashes`, oldest first, with what a request for their blocks holds of them
      * ([[FetchCoordinator.Matching]]): what validating each revealed of its block's certificate,
      * where the candidate keeps it, read in the same pass over the candidate; nothing where it
      * keeps none.
      */
    def selected(hashes: Set[Bytes]): (Vector[Header], FetchCoordinator.Matching) =
      certRbs match
        case CertRbs.Unkept =>
          (candidate.headers.filter(h => hashes(h.hash)), FetchCoordinator.Matching.Uncertified)
        case CertRbs.Kept(values) =>
          val (headers, held) = candidate.headers.iterator
            .zip(values.iterator)
            .foldLeft((Vector.empty[Header], Map.empty[Bytes, CertRb])) {
              case ((headers, held), (h, c)) =>
                if hashes(h.hash) then (headers :+ h, held.updated(h.hash, c))
                else (headers, held)
            }
          (headers, FetchCoordinator.Matching.Validated(held))

    /** The candidate after `header`, of which validating it revealed `certRb`, rolls forward and
      * the window keeps the newest `retained` headers (at least one): the oldest it drops leave,
      * and the last of them becomes the base, as `Peer` keeps its candidate. The points that left:
      * the old base and every dropped header but the last. `certRb` is read only where the
      * candidate keeps the values ([[CertRbs.Kept]]).
      */
    def forward(header: Header, certRb: => CertRb, retained: Int): Announced.Step =
      val headers = candidate.headers
      val grown = new Announced(
        candidate.copy(headers = headers :+ header),
        disorder + headers.lastOption.fold(0)(last => Announced.disordered(last, header)),
        blocks :+ Announced.sized(header),
        offset,
        headers.lastOption.fold(breaks)(last =>
          if Announced.extendsHeader(header, last) then breaks
          else breaks + (offset + headers.size)
        ),
        Announced.counted(points, header.point),
        certRbs.appended(certRb),
        Derivation.Carried
      )
      grown.dropOldest((headers.size + 1 - retained.max(1)).max(0))

    /** The candidate from `anchor` on, as the header gate trims its history to our chain's anchor
      * ([[xyz.kd5ujc.scarab.consensus.HeaderChain.trimmedTo]]), but never past `published`, the
      * newest point published to the session's consumer: from the first header at either point,
      * which becomes the base. A candidate that does not hold both points, or whose base is one of
      * them, is kept. Only the headers that leave are looked at.
      */
    def trimmedTo(anchor: Point, published: Point): Announced.Step =
      if !points.contains(anchor) || !points.contains(published) ||
        candidate.base == anchor || candidate.base == published
      then Announced.Step.Moved(this, Vector.empty)
      else
        dropOldest(
          candidate.headers.indexWhere(h => h.point == anchor || h.point == published) + 1
        )

    /** The candidate without its oldest `dropping` headers (at most all of them), the last of them
      * becoming the base: the points that left are the old base and every dropped header but the
      * last.
      */
    private def dropOldest(dropping: Int): Announced.Step =
      val headers = candidate.headers
      val count = dropping.min(headers.size)
      if count <= 0 then Announced.Step.Moved(this, Vector.empty)
      else
        val dropped = headers.take(count)
        val left = candidate.base +: dropped.dropRight(1).map(_.point)
        val moved = offset + count
        // positions count from a first header that keeps moving: they are counted again from the
        // current first one before they could grow without bound
        val kept = breaks.rangeFrom(moved + 1)
        val (first, positions) =
          if moved < Announced.Rebase then (moved, kept) else (0L, kept.map(_ - moved))
        Announced.Step.Moved(
          new Announced(
            ChainSelection
              .Candidate(dropped.lastOption.fold(candidate.base)(_.point), headers.drop(count)),
            disorder - (0 until count).iterator
              .filter(_ + 1 < headers.size)
              .map(j => Announced.disordered(headers(j), headers(j + 1)))
              .sum,
            blocks.drop(count),
            first,
            positions,
            left.foldLeft(points)(Announced.uncounted),
            certRbs.drop(count),
            Derivation.Carried
          ),
          left
        )

    /** The candidate after a rollback to `point`: back to the base or to the first header at
      * `point`, the headers after it leaving; a point it does not hold starts the candidate again
      * there, empty, as `ChainSelection.Candidate.rollback` and `Peer` do.
      */
    def backward(point: Point): Announced.Step =
      val headers = candidate.headers
      val at =
        if point == candidate.base then Some(-1)
        else
          // a point that is not the base occurs only in headers, as often as it is counted: the
          // first of them is found from the tip, so that only the headers the rollback removes and
          // the occurrences after the first are looked at
          points.get(point).map(occurrences => Announced.first(headers, point, occurrences))
      at.fold[Announced.Step](
        Announced.Step.Reset(
          Announced.scanned(ChainSelection.Candidate(point, Vector.empty), certRbs.emptied)
        )
      ) { i =>
        val kept = i + 1
        val removed = headers.drop(kept)
        Announced.Step.Moved(
          new Announced(
            candidate.copy(headers = headers.take(kept)),
            disorder - (kept.max(1) until headers.size).iterator
              .map(j => Announced.disordered(headers(j - 1), headers(j)))
              .sum,
            blocks.take(kept),
            offset,
            breaks.rangeUntil(offset + kept),
            removed.iterator.map(_.point).foldLeft(points)(Announced.uncounted),
            certRbs.take(kept),
            Derivation.Carried
          ),
          removed.map(_.point)
        )
      }

    /** The fragments of the headers `spans` select (each cut to the candidate), in their order, as
      * `fragmentsOf` makes them from those headers: one for each run in which every header extends
      * the one before. A run is cut where a header does not extend its predecessor in the
      * candidate, and a span joins the fragment before it when its first header extends that
      * fragment's last. The fragments' headers are slices of the sized headers, not built again.
      */
    def fragments(spans: Vector[Span]): Vector[BlockFetchPolicy.Fragment] =
      val headers = candidate.headers
      spans
        .foldLeft((Vector.empty[BlockFetchPolicy.Fragment], Option.empty[Int])) {
          case ((done, last), whole) =>
            val span = Span(whole.from.max(0), whole.until.min(headers.size))
            if span.from >= span.until then (done, last)
            else
              val cuts = breaks
                .range(offset + span.from + 1, offset + span.until)
                .iterator
                .map(p => (p - offset).toInt)
                .toVector
              val pieces = (span.from +: cuts).lazyZip(cuts :+ span.until).map { (from, until) =>
                BlockFetchPolicy.Fragment(headers(from).predecessor, blocks.slice(from, until))
              }
              val joins = last.exists(l => Announced.extendsHeader(headers(span.from), headers(l)))
              val merged = (done.lastOption, pieces.headOption) match
                case (Some(previous), Some(next)) if joins =>
                  done.dropRight(1) :+ previous.copy(headers = previous.headers ++ next.headers)
                case _ => done ++ pieces.take(1)
              (merged ++ pieces.drop(1), Some(span.until - 1))
        }
        ._1

  object Announced:
    /** How far the first header's position moves before positions are counted from it again. */
    private[node] val Rebase: Long = 1L << 20

    /** The index of the first of `occurrences` headers at `point`, searched from the tip. */
    private def first(headers: Vector[Header], point: Point, occurrences: Int): Int =
      // `i` starts at the last index and only decreases, and is never read below zero
      @tailrec def go(i: Int, seen: Int): Int =
        if i < 0 then -1
        else if headers(i).point != point then go(i - 1, seen)
        else if seen + 1 == occurrences then i
        else go(i - 1, seen + 1)
      go(headers.size - 1, 0)

    /** The index of `candidate` under `build`, from a scan of the whole of it, with what validating
      * each header revealed as `certRbOf` has it (the session's header history; nothing for a
      * candidate no header gate checked) where the build keeps it ([[CertRbs.of]]).
      */
    def of(
        candidate: ChainSelection.Candidate,
        build: ReferenceBuild,
        certRbOf: Bytes => CertRb = _ => CertRb.Unrevealed
    ): Announced =
      scanned(candidate, CertRbs.of(build, candidate.headers, certRbOf))

    /** The index of `candidate` from a scan of the whole of it, with `certRbs` for its headers. */
    private def scanned(candidate: ChainSelection.Candidate, certRbs: CertRbs): Announced =
      val headers = candidate.headers
      new Announced(
        candidate,
        headers.lazyZip(headers.drop(1)).count((a, b) => disordered(a, b) == 1),
        headers.map(sized),
        0L,
        TreeSet.from(
          (1 until headers.size)
            .filterNot(j => extendsHeader(headers(j), headers(j - 1)))
            .map(_.toLong)
        ),
        headers.iterator.map(_.point).foldLeft(counted(Map.empty, candidate.base))(counted),
        certRbs,
        Derivation.Scanned
      )

    /** What one rolled forward or rolled back header did to an [[Announced]]. */
    enum Step:
      /** The index after the step, and the points that stopped being retained by it. */
      case Moved(next: Announced, left: Vector[Point])

      /** A rollback to a point the candidate did not hold: the candidate starts again there. */
      case Reset(next: Announced)

      def announced: Announced = this match
        case Moved(next, _) => next
        case Reset(next)    => next

    /** 1 when `b` after `a` breaks the order of slots (or either has no slot), else 0, as the check
      * of [[Announced.of]] counts them.
      */
    private def disordered(a: Header, b: Header): Int =
      (slotOf(a.point), slotOf(b.point)) match
        case (Some(x), Some(y)) if x <= y => 0
        case _                            => 1

    private def extendsHeader(header: Header, previous: Header): Boolean =
      header.predecessor.contains(previous.hash)

    private def sized(header: Header): BlockFetchPolicy.Header =
      BlockFetchPolicy.Header(header.hash, header.slot, FetchCoordinator.estimatedBytes(header))

    private def counted(points: Map[Point, Int], point: Point): Map[Point, Int] =
      points.updatedWith(point)(n => Some(n.fold(1)(_ + 1)))

    private def uncounted(points: Map[Point, Int], point: Point): Map[Point, Int] =
      points.updatedWith(point)(_.filter(_ > 1).map(_ - 1))

  final case class Selection(
      intersection: Point,
      suffix: Vector[Header],
      missing: Vector[Vector[Header]]
  ):
    def headers: Vector[Header] = missing.flatten

  /** What stages 1 and 2 find of a candidate against the selected chain, which no fetched block
    * changes: for a plausible candidate, its intersection with the count of its headers up to it;
    * none for one that is not plausible.
    */
  final case class Weighed(plausible: Option[(Point, Int)])

  /** A candidate is plausible when its tip is preferred to ours and it intersects our chain. The
    * tip is weighed first, so that a candidate we do not prefer (a peer behind us, or on a fork we
    * would not take) is not searched for its intersection.
    */
  def weigh(
      tiebreaker: ChainSelection.Tiebreaker,
      selected: Selected,
      announced: Announced
  ): Weighed =
    val local = selected.local
    val preferred = announced.candidate.headers.lastOption.exists { tip =>
      if local.blocks.isEmpty then tip.point != local.anchor
      else ChainSelection.prefersCandidate(tiebreaker, local.tipView, SelectView.of(tip))
    }
    Weighed(if preferred then intersection(selected, announced) else None)

  /** Stages 1–3 for Praos from a candidate's weighing: the runs of its suffix whose blocks are not
    * fetched.
    */
  def chosen(
      weighed: Weighed,
      announced: Announced,
      alreadyFetched: Header => Boolean
  ): Either[Refusal, Vector[Span]] =
    weighed.plausible
      .toRight(Refusal.ChainNotPlausible)
      .map((_, count) => missing(announced, count, alreadyFetched))
      .filterOrElse(_.nonEmpty, Refusal.AlreadyFetched)

  /** Stages 1 and 2 for Genesis, which selects from the plausible suffix before removing fetched
    * blocks (Decision/Genesis.hs): the whole suffix.
    */
  def plausibleSuffix(weighed: Weighed, announced: Announced): Either[Refusal, Vector[Span]] =
    weighed.plausible
      .toRight(Refusal.ChainNotPlausible)
      .map((_, count) =>
        Vector(Span(count, announced.candidate.headers.size)).filter(s => s.from < s.until)
      )

  /** The runs of the candidate's headers from position `from` whose blocks are not fetched. Only
    * fetched blocks split the suffix after an intersection: the intersection is the last header on
    * the selected chain at or before the scan's start, and no header after that start is on it (its
    * slot is past the selection's newest, or the scan started at the tip).
    */
  def missing(
      announced: Announced,
      from: Int,
      alreadyFetched: Header => Boolean
  ): Vector[Span] =
    val headers = announced.candidate.headers
    def closed(done: Vector[Span], start: Int, at: Int): Vector[Span] =
      if start < at then done :+ Span(start, at) else done
    @tailrec def go(i: Int, start: Int, done: Vector[Span]): Vector[Span] =
      if i >= headers.size then closed(done, start, i)
      else if alreadyFetched(headers(i)) then go(i + 1, i + 1, closed(done, start, i))
      else go(i + 1, start, done)
    go(from, from, Vector.empty)

  /** The combined native boundary declines a detached chain at the plausibility stage first. */
  /** @param alreadyFetched
    *   Whether a header's block is downloaded outside the selected chain; the selected chain's own
    *   blocks always count as fetched.
    */
  def select(
      tiebreaker: ChainSelection.Tiebreaker,
      selected: Selected,
      announced: Announced,
      alreadyFetched: Header => Boolean = _ => false
  ): Either[Refusal, Selection] =
    val weighed = weigh(tiebreaker, selected, announced)
    val headers = announced.candidate.headers
    weighed.plausible.toRight(Refusal.ChainNotPlausible).flatMap { (point, count) =>
      Some(missing(announced, count, alreadyFetched))
        .filter(_.nonEmpty)
        .toRight(Refusal.AlreadyFetched)
        .map(spans =>
          Selection(point, headers.drop(count), spans.map(s => headers.slice(s.from, s.until)))
        )
    }

  /** Empty current fragments are anchored at an immutable block. A strict extension is plausible
    * even when a Byron boundary header repeats that anchor's chain difficulty.
    */
  def plausible(
      tiebreaker: ChainSelection.Tiebreaker,
      selected: Selected,
      announced: Announced
  ): Boolean = weigh(tiebreaker, selected, announced).plausible.isDefined

  /** Latest common point, bounded by the selected immutable anchor. */
  def suffix(
      selected: Selected,
      announced: Announced
  ): Either[Refusal, (Point, Vector[Header])] =
    intersection(selected, announced).toRight(Refusal.IntersectionTooDeep).map { (point, count) =>
      (point, announced.candidate.headers.drop(count))
    }

  /** The newest header of the candidate on the selected chain. No point of the selected chain is
    * past its newest slot, so when the candidate's slots never decrease the newest header on the
    * selected chain is at or before the last header within that slot: found by halving, and the
    * scan back starts there instead of at the candidate's tip (issue 810: a dynamo far ahead of the
    * selection was scanned whole, for each peer, at every decision). A candidate of unchecked order
    * is scanned from its tip.
    */
  private def intersection(selected: Selected, announced: Announced): Option[(Point, Int)] =
    val candidate = announced.candidate
    val headers = candidate.headers
    val start = announced.order match
      case SlotOrder.NonDecreasing => selected.newestSlot.fold(-1)(lastWithin(headers, _))
      case SlotOrder.Unchecked     => headers.size - 1
    lastHeld(selected, headers, start) match
      case -1 => Option.when(selected.holds(candidate.base))(candidate.base -> 0)
      case i  => Some(headers(i).point -> (i + 1))

  /** The index of the last header at or before `from` that is on the selected chain, or -1. */
  @tailrec
  private def lastHeld(selected: Selected, headers: Vector[Header], from: Int): Int =
    if from < 0 then -1
    else if selected.holds(headers(from).point) then from
    else lastHeld(selected, headers, from - 1)

  /** The index of the last header whose slot is at most `bound`, or -1: by halving, for headers
    * whose slots never decrease.
    */
  private def lastWithin(headers: Vector[Header], bound: BigInt): Int =
    @tailrec
    def go(low: Int, high: Int): Int =
      // invariant: every index below `low` is within `bound`, every index from `high` on is past it
      if low >= high then low - 1
      else
        val middle = (low + high) >>> 1
        if slotOf(headers(middle).point).exists(_ <= bound) then go(middle + 1, high)
        else go(low, middle)
    go(0, headers.size)
