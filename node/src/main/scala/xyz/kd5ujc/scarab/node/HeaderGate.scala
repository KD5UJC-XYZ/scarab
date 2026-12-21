// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node

import xyz.kd5ujc.scarab.consensus.{BlockRef, ChainSelection, Compute, SelectView, VolatileChain}
import xyz.kd5ujc.scarab.ledger.{GenesisInternalProblem, Header, PeerError, VerificationDefect}
import cats.Applicative
import cats.effect.{Async, Ref}
import cats.mtl.{Ask, Handle, Raise, Stateful, Tell}
import cats.mtl.syntax.all.*
import cats.syntax.all.*
import cats.effect.syntax.all.*
import xyz.kd5ujc.scarab.network.genesis.LimitOnPatience
import xyz.kd5ujc.scarab.protocol.ChainSync
import xyz.kd5ujc.scarab.consensus.{HeaderChain, HeaderRules}
import xyz.kd5ujc.scarab.consensus.leios.{CertRb, LeiosView}
import xyz.kd5ujc.scarab.consensus.HeaderRules.Outcome
import scala.concurrent.duration.*

/** The headers one peer session has announced, validated in order before any block is fetched (G6).
  * A header that breaks a rule raises [[PeerError.InvalidHeader]]: the session ends, the peer is
  * disconnected, and none of the blocks of the batch is requested.
  */
trait HeaderGate[F[_]]:
  /** Validate the instructions of one ChainSync batch, in order. */
  def accept(batch: Vector[SyncEvent])(using Raise[F, PeerError]): F[Unit]

  def acceptOrRestart(
      batch: Vector[SyncEvent]
  )(using Raise[F, PeerError], cats.Functor[F]): F[HeaderGate.Acceptance] =
    accept(batch).as(HeaderGate.Acceptance.Accepted)

  def forecastTime(@scala.annotation.unused header: Header)(using
      F: Applicative[F]
  ): F[Option[HeaderGate.TimeForecast]] = F.pure(None)

  def canonicalTiming: Boolean = false

  def prepareHeader(@scala.annotation.unused header: Header)(using
      F: Applicative[F],
      @scala.annotation.unused errors: Raise[F, PeerError]
  ): F[HeaderGate.Acceptance] = F.pure(HeaderGate.Acceptance.Accepted)

  /** How the headers so far were established. */
  def counts: F[HeaderGate.Counts]

  def snapshot(using F: Applicative[F]): F[Option[HeaderChain[NodeHeaderState]]] = F.pure(None)

  def intersectionSelection(using F: Applicative[F]): F[Option[ChainSelection.Local]] = F.pure(None)

  /** A wait for our chain's next change after this call, for a session that waits while no header
    * of it is being checked; none when the gate does not follow our chain.
    */
  def ourChainChanged(using F: Applicative[F]): F[Option[F[Unit]]] = F.pure(None)

  /** Follow our chain while no header of the session is being checked, as the reference's ChainSync
    * client does whenever our chain changes (`intersectsWithCurrentChain`, ouroboros-consensus
    * 82ecba329 MiniProtocol/ChainSync/Client.hs 942-992): the history is trimmed to the anchor of
    * our current selection, which it is published with from then on, unless it no longer passes
    * through that anchor.
    */
  def followOurChain(using F: Applicative[F]): F[HeaderGate.Following] =
    F.pure(HeaderGate.Following.Unchanged)

object HeaderGate:
  /** What [[HeaderGate.followOurChain]] found. */
  enum Following:
    /** Nothing to drop: the history already starts at our anchor, or the gate follows no chain. */
    case Unchanged

    /** The history now starts at our new anchor. */
    case Trimmed

    /** The history, up to `tip`, does not pass through our anchor (the reference's
      * `NoLongerIntersects`): the session drains and finds a new intersection.
      */
    case NoLongerIntersects(tip: ChainSync.Point)

  /** A gate that can take the validated headers of a Genesis jump as its own (`graft`): a gate of
    * the node's own header check ([[HeaderCheck.forNodeChain]]), which is what a Genesis node is
    * built with ([[HeaderCheck.Grafting]]).
    */
  trait Grafting[F[_]] extends HeaderGate[F]:
    def graft(
        snapshot: HeaderChain[NodeHeaderState],
        point: ChainSync.Point,
        selection: ChainSelection.Local
    ): F[Either[HeaderCheck.GraftError, Unit]]

  /** A gate that forwards everything to `inner`: the base of a gate that adds to it. */
  private[node] abstract class Forwarding[F[_]](inner: HeaderGate[F]) extends HeaderGate[F]:
    def accept(batch: Vector[SyncEvent])(using Raise[F, PeerError]): F[Unit] = inner.accept(batch)

    override def acceptOrRestart(
        batch: Vector[SyncEvent]
    )(using Raise[F, PeerError], cats.Functor[F]): F[HeaderGate.Acceptance] =
      inner.acceptOrRestart(batch)

    override def forecastTime(header: Header)(using
        Applicative[F]
    ): F[Option[HeaderGate.TimeForecast]] = inner.forecastTime(header)

    override def canonicalTiming: Boolean = inner.canonicalTiming

    override def prepareHeader(header: Header)(using
        Applicative[F],
        Raise[F, PeerError]
    ): F[HeaderGate.Acceptance] = inner.prepareHeader(header)

    def counts: F[HeaderGate.Counts] = inner.counts

    override def snapshot(using Applicative[F]): F[Option[HeaderChain[NodeHeaderState]]] =
      inner.snapshot

    override def intersectionSelection(using Applicative[F]): F[Option[ChainSelection.Local]] =
      inner.intersectionSelection

    override def ourChainChanged(using Applicative[F]): F[Option[F[Unit]]] = inner.ourChainChanged

    override def followOurChain(using Applicative[F]): F[HeaderGate.Following] =
      inner.followOurChain

  enum TimeForecast:
    case Known(onsetPicos: BigInt)
    case Invalid(error: xyz.kd5ujc.scarab.ledger.HeaderError)
    case Refused(problem: PeerError.GenesisProblem)
    case Restart(point: ChainSync.Point)

  enum Acceptance:
    case Accepted
    case Restart(point: ChainSync.Point)
    case End(point: ChainSync.Point)

  /** `validated` headers passed every header rule, `waited` of them after waiting for our chain to
    * advance past the forecast horizon. Every header is validated header-first, as in the
    * reference, so `unchecked` stays 0; it is kept because the `headersChecked` log event and the
    * unchecked-headers metric report it.
    */
  final case class Counts(validated: Long, unchecked: Long, waited: Long)

  def none[F[_]: Applicative]: HeaderGate[F] = new HeaderGate[F]:
    def accept(batch: Vector[SyncEvent])(using Raise[F, PeerError]) = Applicative[F].unit
    def counts = Applicative[F].pure(Counts(0, 0, 0))

/** Makes a [[HeaderGate]] for a session that has found its intersection with our chain. */
trait HeaderCheck[F[_]]:
  def start(intersection: ChainSync.Point): F[HeaderGate[F]]

  /** Capture the offered fragment and its header states before sending FindIntersect (`Client.hs`
    * 1065–1148), so a concurrent local fork cannot erase a valid offered point.
    */
  def capture(using F: Applicative[F]): F[Option[HeaderCheck.Captured[F]]] = F.pure(None)

  def withPatience(patience: LimitOnPatience[F]): HeaderCheck[F] = this

  /** This check with `invariant` told an invariant of the Genesis code that does not hold on the
    * session's chain, in place of the node-wide one: the connection's own, which ends that
    * connection (issue 567, H7).
    */
  def withInvariant(invariant: GenesisInternalProblem => F[Unit]): HeaderCheck[F] = this

  def observed(observer: HeaderCheck.Event => F[Unit]): HeaderCheck[F] = this

  /** This check, its gates handing each header they validate, and each jump they graft, to `leios`
    * ([[LeiosChainSync]]), as the Leios build's ChainSync client does; a check without header-first
    * validation hands nothing. Every check says what it does with it, so that no wrapper drops it.
    */
  def withLeios(leios: LeiosChainSync[F]): HeaderCheck[F]

object HeaderCheck:
  /** Version and wait share the selected-chain publication cell; changes between sampling and
    * waiting remain observable even when a forecast waits without a patience deadline.
    */
  trait Changes[F[_]]:
    def revision: F[Long]
    def changed(after: Long): F[Long]

  final case class Captured[F[_]](
      points: Vector[ChainSync.Point],
      start: ChainSync.Point => F[HeaderGate[F]],
      heights: Map[ChainSync.Point, Option[BigInt]]
  )

  private[node] final case class Canonical[F[_], S, H](
      timing: HeaderRules.Timing[S, H],
      selection: F[ChainSelection.Local],
      invariant: GenesisInternalProblem => F[Unit],
      changes: Option[Changes[F]] = None
  )

  private enum Reintersection:
    case Lost(point: ChainSync.Point)
    case End(point: ChainSync.Point)

  enum GraftError:
    case MissingPoint(point: ChainSync.Point)
    case MissingSelection(point: ChainSync.Point)
    case MissingState(point: ChainSync.Point)

  /** What validating `header`, which extends `history`, revealed of its block's certificate
    * ([[NodeHeaderRules.certRbInfo]]): of the node's header states only, which `witness` names, and
    * unrevealed for any other or where the state before the header is not known.
    */
  private[node] def certRbOf[H](
      witness: Option[H =:= NodeHeaderState],
      header: Header,
      history: HeaderChain[H],
      previous: Option[H],
      next: H
  ): CertRb =
    (witness, previous).tupled.fold(CertRb.Unrevealed) { (node, before) =>
      val view = node(next) match
        case NodeHeaderState.Shelley(_, _, _, _, leiosView) => leiosView
        case _: NodeHeaderState.Byron                       => LeiosView.WithoutLeios
      val slot = history.tipPoint match
        case ChainSync.Point.Block(slot, _) => Some(slot.value)
        case ChainSync.Point.Origin         => None
      NodeHeaderRules.certRbInfo(header, slot, view, node(before))
    }

  enum Event:
    case Validated(header: Header)
    case RolledBack(point: ChainSync.Point)

  /** No header-first validation: every block is checked when it is applied (tests, tools). */
  def none[F[_]: Applicative]: HeaderCheck[F] = new HeaderCheck[F]:
    def start(intersection: ChainSync.Point) = Applicative[F].pure(HeaderGate.none[F])
    def withLeios(leios: LeiosChainSync[F]): HeaderCheck[F] = this

  /** Every production header-first session uses the same canonical all-era state. Genesis also
    * shares these states across accepted CSJ jumps. The equality witness is supplied by the
    * compiler; arbitrary test state types cannot be recovered with an erased cast or installed as a
    * different protocol's state.
    */
  def forNodeChain[F[_]: Async, S](
      rules: HeaderRules[S, NodeHeaderState] & HeaderRules.Timing[S, NodeHeaderState],
      compute: Compute[F],
      retained: Int,
      poll: FiniteDuration = 20.millis,
      warm: Option[(Vector[Header], NodeHeaderState) => F[Unit]] = None,
      observe: Option[HeaderGate.Counts => F[Unit]] = None,
      added: Option[HeaderGate.Counts => F[Unit]] = None,
      changes: Option[Changes[F]] = None
  )(using
      Stateful[F, VolatileChain[S]],
      Ask[F, ChainSelection.Local],
      Tell[F, GenesisInternalProblem]
  ): Grafting[F] =
    NodeChain(
      ChainCheck(
        rules,
        compute,
        warm,
        poll,
        retained,
        observe,
        added,
        None,
        None,
        Some(summon[NodeHeaderState =:= NodeHeaderState]),
        Some(
          Canonical(
            rules,
            Ask[F, ChainSelection.Local].ask,
            problem => Tell[F, GenesisInternalProblem].tell(problem),
            changes
          )
        )
      )
    )

  /** Canonical Genesis sessions use the same header rules and forecast as Praos sessions. */
  def forGenesisChain[F[_]: Async, S](
      rules: HeaderRules[S, NodeHeaderState] & HeaderRules.Timing[S, NodeHeaderState],
      compute: Compute[F],
      retained: Int,
      poll: FiniteDuration = 20.millis,
      warm: Option[(Vector[Header], NodeHeaderState) => F[Unit]] = None,
      observe: Option[HeaderGate.Counts => F[Unit]] = None,
      added: Option[HeaderGate.Counts => F[Unit]] = None,
      changes: Option[Changes[F]] = None
  )(using
      Stateful[F, VolatileChain[S]],
      Ask[F, ChainSelection.Local],
      Tell[F, GenesisInternalProblem]
  ): Grafting[F] =
    forNodeChain(rules, compute, retained, poll, warm, observe, added, changes)

  /** Header-first validation against the node's own chain.
    *
    * @param warm
    *   called with the headers of a batch and the header state before them, to verify their
    *   signatures in parallel ahead of the sequential rules (see [[VerificationCache.warmHeaders]])
    * @param observe
    *   called with the running counts of the session after every batch
    * @param added
    *   called after every batch with what that batch added to the counts: the sessions of several
    *   peers (and a reconnection) each count from zero, so a total over the node is the sum of
    *   these
    */
  def forChain[F[_]: Async, S, H](
      rules: HeaderRules[S, H],
      compute: Compute[F],
      warm: Option[(Vector[Header], H) => F[Unit]] = None,
      poll: FiniteDuration = 20.millis,
      retained: Int = 4096,
      observe: Option[HeaderGate.Counts => F[Unit]] = None,
      added: Option[HeaderGate.Counts => F[Unit]] = None,
      patience: Option[LimitOnPatience[F]] = None,
      publication: Option[Event => F[Unit]] = None,
      stateWitness: Option[H =:= NodeHeaderState] = None,
      canonical: Option[Canonical[F, S, H]] = None
  )(using
      Stateful[F, VolatileChain[S]]
  ): HeaderCheck[F] =
    ChainCheck(
      rules,
      compute,
      warm,
      poll,
      retained,
      observe,
      added,
      patience,
      publication,
      stateWitness,
      canonical
    )

  /** A check that can graft ([[HeaderGate.Grafting]]): the node's own ([[forNodeChain]]), which a
    * Genesis node is built with, so that every gate of a Genesis session can take a jump's headers.
    * The session holds the gate it starts and hands it to the jump it accepts, as the reference's
    * ChainSync client applies a jump to its own state (consensus 82ecba329
    * ChainSync/Client.hs:1307–1380, `offerJump`).
    */
  trait Grafting[F[_]] extends HeaderCheck[F]:
    def startGrafting(intersection: ChainSync.Point): F[HeaderGate.Grafting[F]]

    /** As [[capture]], with gates that graft. */
    def captureGrafting(using Applicative[F]): F[Option[GraftingCaptured[F]]]

    override def withPatience(patience: LimitOnPatience[F]): Grafting[F] = this
    override def withInvariant(invariant: GenesisInternalProblem => F[Unit]): Grafting[F] = this
    override def observed(observer: Event => F[Unit]): Grafting[F] = this
    def withLeios(leios: LeiosChainSync[F]): Grafting[F]

  /** [[Captured]], whose gates graft. */
  final case class GraftingCaptured[F[_]](
      points: Vector[ChainSync.Point],
      start: ChainSync.Point => F[HeaderGate.Grafting[F]],
      heights: Map[ChainSync.Point, Option[BigInt]]
  )

  /** The grafting front of [[forNodeChain]]: each gate of `inner` grafts. */
  private final class NodeChain[F[_]: Async, S](inner: ChainCheck[F, S, NodeHeaderState])
      extends Grafting[F]:
    private def front(gate: ChainGate[F, NodeHeaderState]): HeaderGate.Grafting[F] =
      new HeaderGate.Forwarding[F](gate) with HeaderGate.Grafting[F]:
        def graft(
            snapshot: HeaderChain[NodeHeaderState],
            point: ChainSync.Point,
            selection: ChainSelection.Local
        ): F[Either[GraftError, Unit]] =
          gate.graftWith(summon[NodeHeaderState =:= NodeHeaderState])(snapshot, point, selection)

    def startGrafting(intersection: ChainSync.Point): F[HeaderGate.Grafting[F]] =
      inner.startGate(intersection).map(front)

    def start(intersection: ChainSync.Point): F[HeaderGate[F]] = startGrafting(intersection).widen

    override def capture(using Applicative[F]): F[Option[Captured[F]]] =
      inner
        .captureWith(gate => Async[F].pure[HeaderGate[F]](front(gate)))
        .map(_.map((points, start, heights) => Captured(points, start, heights)))

    def captureGrafting(using Applicative[F]): F[Option[GraftingCaptured[F]]] =
      inner
        .captureWith(gate => Async[F].pure(front(gate)))
        .map(_.map((points, start, heights) => GraftingCaptured(points, start, heights)))

    override def withPatience(patience: LimitOnPatience[F]): NodeChain[F, S] =
      NodeChain(inner.withPatience(patience))

    override def withInvariant(invariant: GenesisInternalProblem => F[Unit]): NodeChain[F, S] =
      NodeChain(inner.withInvariant(invariant))

    override def withLeios(leios: LeiosChainSync[F]): NodeChain[F, S] =
      NodeChain(inner.withLeios(leios))

    override def observed(observer: Event => F[Unit]): NodeChain[F, S] =
      NodeChain(inner.observed(observer))

  /** A gate of [[forChain]]. It grafts once its caller knows that its header state is the node's
    * ([[NodeChain]]); a check of another state has nothing to graft.
    */
  private trait ChainGate[F[_], H] extends HeaderGate[F]:
    def graftWith(equality: H =:= NodeHeaderState)(
        snapshot: HeaderChain[NodeHeaderState],
        point: ChainSync.Point,
        selection: ChainSelection.Local
    ): F[Either[GraftError, Unit]]

  /** [[forChain]]'s check, whose gates are [[ChainGate]]s. */
  private final class ChainCheck[F[_]: Async, S, H](
      rules: HeaderRules[S, H],
      compute: Compute[F],
      warm: Option[(Vector[Header], H) => F[Unit]],
      poll: FiniteDuration,
      retained: Int,
      observe: Option[HeaderGate.Counts => F[Unit]],
      added: Option[HeaderGate.Counts => F[Unit]],
      patience: Option[LimitOnPatience[F]],
      publication: Option[Event => F[Unit]],
      stateWitness: Option[H =:= NodeHeaderState],
      canonical: Option[Canonical[F, S, H]],
      leios: Option[LeiosChainSync[F]] = None
  )(using
      chain: Stateful[F, VolatileChain[S]]
  ) extends HeaderCheck[F]:
    private val F = Async[F]
    private val timing = canonical.map(_.timing)

    private def revision: F[Option[Long]] = canonical.flatMap(_.changes).traverse(_.revision)

    private def waitForChange(version: Option[Long]): F[Unit] =
      (canonical.flatMap(_.changes), version) match
        case (Some(changes), Some(seen)) => changes.changed(seen).void
        case _                           => F.sleep(poll)

    private def awaitSample[A](sample: F[Either[Unit, A]]): F[A] =
      F.tailRecM(()) { _ =>
        revision.flatMap { version =>
          sample.flatMap {
            case Left(_) => waitForChange(version).as(Left(()))
            case done    => F.pure(done)
          }
        }
      }

    private def coherentCurrent: F[(VolatileChain[S], Option[ChainSelection.Local])] =
      canonical.fold(chain.get.map(_ -> Option.empty[ChainSelection.Local])) { context =>
        awaitSample {
          (chain.get, context.selection).tupled.map { (current, selected) =>
            if selected.anchor != current.anchor.point || selected.blocks.map(
                _.point
              ) != current.blocks.map(_._1.point)
            then Left(())
            else Right(current -> Some(selected))
          }
        }
      }

    override def withPatience(value: LimitOnPatience[F]): ChainCheck[F, S, H] =
      ChainCheck(
        rules,
        compute,
        warm,
        poll,
        retained,
        observe,
        added,
        Some(value),
        publication,
        stateWitness,
        canonical,
        leios
      )

    override def withInvariant(invariant: GenesisInternalProblem => F[Unit]): ChainCheck[F, S, H] =
      ChainCheck(
        rules,
        compute,
        warm,
        poll,
        retained,
        observe,
        added,
        patience,
        publication,
        stateWitness,
        canonical.map(_.copy(invariant = invariant)),
        leios
      )

    override def withLeios(hook: LeiosChainSync[F]): ChainCheck[F, S, H] =
      ChainCheck(
        rules,
        compute,
        warm,
        poll,
        retained,
        observe,
        added,
        patience,
        publication,
        stateWitness,
        canonical,
        Some(hook)
      )

    override def observed(observer: Event => F[Unit]): ChainCheck[F, S, H] =
      ChainCheck(
        rules,
        compute,
        warm,
        poll,
        retained,
        observe,
        added,
        patience,
        Some(event => publication.traverse_(_(event)) *> observer(event)),
        stateWitness,
        canonical,
        leios
      )

    override def capture(using Applicative[F]): F[Option[Captured[F]]] =
      captureWith(gate => F.pure[HeaderGate[F]](gate))
        .map(_.map((points, start, heights) => Captured(points, start, heights)))

    /** [[capture]]'s points, a start of a gate at a point found from them, given to `front`, and
      * the points' heights.
      */
    def captureWith[G](front: ChainGate[F, H] => F[G]): F[
      Option[
        (Vector[ChainSync.Point], ChainSync.Point => F[G], Map[ChainSync.Point, Option[BigInt]])
      ]
    ] =
      canonical.traverse(_ =>
        coherentCurrent.map { pair =>
          val current = pair._1
          (
            current.blocks.reverse.map(_._1.point) :+ current.anchor.point,
            (point: ChainSync.Point) => startAt(pair, point).flatMap(front),
            (current.anchor.block.toVector ++ current.blocks.map(_._1))
              .map(block => block.point -> Option(block.blockNo))
              .toMap
              .updated(ChainSync.Point.Origin, None)
          )
        }
      )

    def start(intersection: ChainSync.Point): F[HeaderGate[F]] = startGate(intersection).widen

    def startGate(intersection: ChainSync.Point): F[ChainGate[F, H]] =
      coherentCurrent.flatMap(pair => startAt(pair, intersection))

    private def startAt(
        pair: (VolatileChain[S], Option[ChainSelection.Local]),
        intersection: ChainSync.Point
    ): F[ChainGate[F, H]] =
      val (current, selected) = pair
      for
        based <- F.pure(current.rollback(intersection).toOption)
        defView = (point: ChainSync.Point, state: S) =>
          selected.flatMap { s =>
            (if point == s.anchor then Some(s.anchorView)
             else s.blocks.find(_.point == point).map(_.view))
              .flatMap(view => timing.map(t => HeaderChain.TipView(view, t.tiebreaker(state))))
          }
        localPrefix =
          if stateWitness.isEmpty then Vector.empty
          else
            based.toVector.flatMap { c =>
              val known = HeaderChain.Known(
                c.anchor.point,
                Some(rules.at(c.anchor.state)),
                defView(c.anchor.point, c.anchor.state)
              ) +:
                c.blocks.map((ref, state) =>
                  HeaderChain.Known(ref.point, Some(rules.at(state)), defView(ref.point, state))
                )
              known.dropRight(1)
            }
        initial = HeaderChain
          .at[H](intersection, based.map(c => rules.at(c.state)))
          .copy(prefix = localPrefix, baseView = based.flatMap(c => defView(intersection, c.state)))
        _ <- canonical.traverse_ { context =>
          val missing = (initial.prefix
            .collectFirst { case k if k.view.isEmpty => k.point })
            .orElse(Option.when(initial.baseView.isEmpty)(initial.base))
          missing.traverse_(point =>
            context.invariant(GenesisInternalProblem.HeaderSelectionUnavailable(point)) *> F
              .never[Unit]
          )
        }
        state <- Ref.of[F, HeaderChain[H]](initial)
        tally <- Ref.of[F, HeaderGate.Counts](HeaderGate.Counts(0, 0, 0))
        prepared <- Ref.of[F, Option[(Header, ChainSync.Point, H, () => Outcome[H])]](None)
        knownSelection <- Ref.of[F, Option[ChainSelection.Local]](selected)
      yield gate(state, tally, prepared, knownSelection)

    private def invalid[A](header: Header, error: xyz.kd5ujc.scarab.ledger.HeaderError)(using
        Raise[F, PeerError]
    ): F[A] =
      PeerError.InvalidHeader(header.point, error).raise[F, A]

    private def protocol[A](reason: PeerError.ProtocolFailure)(using Raise[F, PeerError]): F[A] =
      PeerError.Protocol(reason).raise[F, A]

    private def gate(
        state: Ref[F, HeaderChain[H]],
        tally: Ref[F, HeaderGate.Counts],
        prepared: Ref[F, Option[(Header, ChainSync.Point, H, () => Outcome[H])]],
        knownSelection: Ref[F, Option[ChainSelection.Local]]
    ): ChainGate[F, H] =
      new ChainGate[F, H]:
        def counts = tally.get

        private def sparse(
            hc: HeaderChain[H],
            selected: Option[ChainSelection.Local]
        ): F[Option[PeerError.GenesisProblem]] =
          canonical
            .traverse { context =>
              val view = hc.entries.lastOption
                .map(e =>
                  HeaderChain
                    .TipView(SelectView.of(e.header), ChainSelection.tiebreakerFor(e.header.era))
                )
                .orElse(hc.baseView)
                .orElse(
                  Option.when(hc.tipPoint == ChainSync.Point.Origin)(
                    HeaderChain.TipView(
                      SelectView(-1, 0, None, 0, None),
                      ChainSelection.Tiebreaker.Unrestricted
                    )
                  )
                )
              view.fold(
                context.invariant(GenesisInternalProblem.HeaderSelectionUnavailable(hc.tipPoint)) *>
                  F.never[Option[PeerError.GenesisProblem]]
              ) { candidate =>
                F.pure(selected.flatMap { ours =>
                  Option.unless(
                    ChainSelection
                      .prefersCandidate(candidate.tiebreaker, ours.tipView, candidate.value)
                  )(
                    PeerError.GenesisProblem.CandidateTooSparse(
                      hc.intersectionPoint(ours).getOrElse(hc.base),
                      ours.blocks.lastOption.fold(ours.anchor)(_.point),
                      hc.tipPoint
                    )
                  )
                })
              }
            }
            .map(_.flatten)

        override val canonicalTiming: Boolean = canonical.nonEmpty

        override def prepareHeader(
            header: Header
        )(using Applicative[F], Raise[F, PeerError]): F[HeaderGate.Acceptance] =
          canonical.fold(F.pure(HeaderGate.Acceptance.Accepted)) { context =>
            def sample: F[Either[Unit, HeaderGate.Acceptance]] =
              (state.get, coherentCurrent).tupled.flatMap { (hc, snapshot) =>
                val (current, selected) = snapshot
                val parent = hc.tipState.orElse(appliedState(current, hc))
                if !hc.withinFragmentBounds(current.anchor.point) then
                  F.pure(Right(HeaderGate.Acceptance.Restart(hc.tipPoint)))
                else
                  (parent, anchorOf(current, hc)) match
                    case (_, None) => F.pure(Right(HeaderGate.Acceptance.Restart(hc.tipPoint)))
                    case (None, _) => F.pure(Left(()))
                    case (Some(previous), Some((anchor, tip))) =>
                      F.delay(context.timing.prepareValidation(anchor, tip, previous, header))
                        .flatMap {
                          case HeaderRules.Prepared.Unknown(_) =>
                            sparse(hc, selected).flatMap {
                              case Some(problem) =>
                                PeerError
                                  .Genesis(problem)
                                  .raise[F, Either[Unit, HeaderGate.Acceptance]]
                              case None => F.pure(Left(()))
                            }
                          case ready =>
                            knownSelection.set(selected) *> prepared
                              .set(Some((header, hc.tipPoint, previous, () => ready.result)))
                              .as(Right(HeaderGate.Acceptance.Accepted))
                        }
              }
            state.get.flatMap { hc =>
              prepared.get.flatMap {
                case Some((h, parent, _, _)) if h == header && parent == hc.tipPoint =>
                  F.pure(HeaderGate.Acceptance.Accepted)
                case _ =>
                  val checkTime = awaitSample(sample)
                  patience.fold(checkTime)(p =>
                    (p.setPaused(LimitOnPatience.PauseReason.Forecast, true) *> checkTime)
                      .guarantee(p.setPaused(LimitOnPatience.PauseReason.Forecast, false))
                  )
              }
            }
          }

        override def forecastTime(header: Header)(using
            Applicative[F]
        ): F[Option[HeaderGate.TimeForecast]] =
          timing.traverse { time =>
            def sample: F[Either[Unit, HeaderGate.TimeForecast]] =
              (state.get, coherentCurrent).tupled.flatMap { (hc, snapshot) =>
                val (current, selected) = snapshot
                val parent = hc.tipState.orElse(appliedState(current, hc))
                if !hc.withinFragmentBounds(current.anchor.point) then
                  F.pure(Right(HeaderGate.TimeForecast.Restart(hc.tipPoint)))
                else
                  (parent, anchorOf(current, hc)) match
                    case (_, None) => F.pure(Right(HeaderGate.TimeForecast.Restart(hc.tipPoint)))
                    case (None, _) => F.pure(Left(()))
                    case (Some(previous), Some((anchor, tip))) =>
                      F.delay(time.forecastTime(anchor, tip, previous, header)).flatMap {
                        case HeaderRules.TimeForecast.Known(onset) =>
                          F.pure(Right(HeaderGate.TimeForecast.Known(onset)))
                        case HeaderRules.TimeForecast.Invalid(error) =>
                          F.pure(Right(HeaderGate.TimeForecast.Invalid(error)))
                        case HeaderRules.TimeForecast.Unknown(_) =>
                          sparse(hc, selected).map {
                            case Some(problem) => Right(HeaderGate.TimeForecast.Refused(problem))
                            case None          => Left(())
                          }
                      }
              }
            val waiting = awaitSample(sample)
            patience.fold(waiting)(p =>
              (p.setPaused(LimitOnPatience.PauseReason.Forecast, true) *> waiting)
                .guarantee(p.setPaused(LimitOnPatience.PauseReason.Forecast, false))
            )
          }

        // the history itself, seen at the node's header state through the witness: mapping it
        // through the witness would copy every entry at each snapshot, which Genesis takes for
        // each header of each session (issue 810)
        override def snapshot(using Applicative[F]): F[Option[HeaderChain[NodeHeaderState]]] =
          state.get.map(history =>
            stateWitness.map(equality => equality.substituteCo[HeaderChain](history))
          )

        override def intersectionSelection(using Applicative[F]): F[Option[ChainSelection.Local]] =
          knownSelection.get

        // a gate built without a change source waits as its forecast waits do, by its poll
        override def ourChainChanged(using Applicative[F]): F[Option[F[Unit]]] =
          canonical.traverse(_ => revision.map(waitForChange))

        // History and selection change as one checkpoint, as `record` keeps them, and no header is
        // prepared against the selection they replace. The session calls this only between headers
        // (Peer's capacity wait), so no `record` runs meanwhile.
        override def followOurChain(using Applicative[F]): F[HeaderGate.Following] =
          // the committed selection alone, read once: its anchor is both where the history must
          // pass and where it is trimmed to
          canonical.fold(F.pure(HeaderGate.Following.Unchanged)) { context =>
            (context.selection, state.get).tupled.flatMap { (ours, hc) =>
              if !hc.withinFragmentBounds(ours.anchor) then
                F.pure(HeaderGate.Following.NoLongerIntersects(hc.tipPoint))
              else
                val trimmed = hc.trimmedTo(ours.anchor)
                if trimmed eq hc then
                  knownSelection.set(Some(ours)).as(HeaderGate.Following.Unchanged)
                else
                  F.uncancelable(_ =>
                    state.set(trimmed) *> knownSelection.set(Some(ours)) *> prepared.set(None)
                  ).as(HeaderGate.Following.Trimmed)
            }
          }

        def graftWith(equality: H =:= NodeHeaderState)(
            snapshot: HeaderChain[NodeHeaderState],
            point: ChainSync.Point,
            selection: ChainSelection.Local
        ): F[Either[GraftError, Unit]] =
          snapshot.rollback(point) match
            case None => F.pure(Left(GraftError.MissingPoint(point)))
            case Some(prefix) if prefix.baseState.isEmpty =>
              F.pure(Left(GraftError.MissingState(prefix.base)))
            case Some(prefix) if prefix.prefix.exists(_.state.isEmpty) =>
              F.pure(
                Left(
                  GraftError.MissingState(
                    prefix.prefix.find(_.state.isEmpty).fold(prefix.base)(_.point)
                  )
                )
              )
            case Some(prefix) if prefix.entries.exists(_.state.isEmpty) =>
              F.pure(
                Left(
                  GraftError.MissingState(
                    prefix.entries.find(_.state.isEmpty).fold(prefix.base)(_.header.point)
                  )
                )
              )
            case Some(prefix) if prefix.base != ChainSync.Point.Origin && prefix.baseView.isEmpty =>
              F.pure(Left(GraftError.MissingSelection(prefix.base)))
            case Some(prefix)
                if prefix.prefix
                  .exists(k => k.point != ChainSync.Point.Origin && k.view.isEmpty) =>
              F.pure(
                Left(
                  GraftError.MissingSelection(
                    prefix.prefix
                      .find(k => k.point != ChainSync.Point.Origin && k.view.isEmpty)
                      .fold(prefix.base)(_.point)
                  )
                )
              )
            case Some(prefix) =>
              val restored = equality.flip.substituteCo[HeaderChain](prefix)
              F.uncancelable(_ =>
                state.set(restored) *> knownSelection.set(Some(selection)) *> prepared.set(None)
              ).as(Right(()))

        def accept(batch: Vector[SyncEvent])(using Raise[F, PeerError]): F[Unit] =
          Handle.allow[Reintersection](acceptChecked(batch)).rescue {
            case Reintersection.Lost(point) =>
              PeerError.Diverged(PeerError.Divergence.DetachedCandidate(point)).raise[F, Unit]
            case Reintersection.End(point) =>
              PeerError.RolledBackPastIntersection(point).raise[F, Unit]
          }

        override def acceptOrRestart(batch: Vector[SyncEvent])(using
            Raise[F, PeerError],
            cats.Functor[F]
        ): F[HeaderGate.Acceptance] =
          Handle
            .allow[Reintersection](
              acceptChecked(batch).as[HeaderGate.Acceptance](HeaderGate.Acceptance.Accepted)
            )
            .rescue {
              case Reintersection.Lost(point) =>
                F.pure(HeaderGate.Acceptance.Restart(point))
              case Reintersection.End(point) => F.pure(HeaderGate.Acceptance.End(point))
            }

        private def acceptChecked(batch: Vector[SyncEvent])(using
            Raise[F, PeerError],
            Raise[F, Reintersection]
        ): F[Unit] =
          // The signatures of the leading headers are verified in parallel first; the rules below
          // then find the verdicts ready.
          val leading = batch
            .takeWhile {
              case _: SyncEvent.RollForward => true
              case _                        => false
            }
            .collect { case SyncEvent.RollForward(h, _) => h }
          tally.get.flatMap(before =>
            compute.within(
              state.get
                .flatMap(hc => hc.tipState.traverse_(h => warm.traverse_(_(leading, h))))
                .whenA(leading.sizeIs > 1) *>
                batch.traverse_ {
                  case SyncEvent.RollBackward(point, _) =>
                    rollback(point) *> publication.traverse_(_(Event.RolledBack(point)))
                  case SyncEvent.RollForward(header, _) => forward(header)
                }
            ) *> tally.get.flatMap(c =>
              observe.traverse_(_(c)) *>
                added.traverse_(
                  _(
                    HeaderGate.Counts(
                      c.validated - before.validated,
                      c.unchecked - before.unchecked,
                      c.waited - before.waited
                    )
                  )
                )
            )
          )

        /** The candidate chain returns to `point`: a header of ours or of the peer's. */
        private def rollback(
            point: ChainSync.Point
        )(using Raise[F, Reintersection]): F[Unit] =
          state.get.flatMap { hc =>
            hc.rollback(point) match
              case Some(back) =>
                state.set(back)
              case None if canonical.nonEmpty =>
                // The reference ends this session after draining; a new local fork must not
                // synthesize header states for a rollback outside the captured candidate.
                Raise[F, Reintersection].raise(Reintersection.End(point))
              case None =>
                // before the join point: the peer's chain below it is ours while it is retained
                chain.get.flatMap { current =>
                  current.rollback(point) match
                    case Right(c) =>
                      state.set(HeaderChain.at(point, Some(rules.at(c.state))))
                    case Left(_) =>
                      // Follower.session reports a rollback outside our chain
                      state.set(HeaderChain.at[H](point, None))
                }
          }

        private def forward(
            header: Header
        )(using Raise[F, PeerError], Raise[F, Reintersection]): F[Unit] =
          prepareHeader(header)
            .flatMap {
              case HeaderGate.Acceptance.Accepted => resolve(header, waited = false)
              case HeaderGate.Acceptance.Restart(point) =>
                Raise[F, Reintersection].raise(Reintersection.Lost(point))
              case HeaderGate.Acceptance.End(point) =>
                Raise[F, Reintersection].raise(Reintersection.End(point))
            }
            .flatMap { case (outcome, waited, predecessor) =>
              outcome match
                case Outcome.Valid(next) =>
                  record(header, next, predecessor) *> tally.update(c =>
                    c.copy(
                      validated = c.validated + 1,
                      waited = c.waited + (if waited then 1 else 0)
                    )
                  ) *> patience.traverse_(_.validated(header.blockNo)) *>
                    publication.traverse_(_(Event.Validated(header))) *>
                    // the roll-forward's Leios handling, with the header state as of its
                    // predecessor (`leiosMsgRollForwardCallback`, ouroboros-consensus 2416493b
                    // `MiniProtocol/ChainSync/Client.hs` 1576-1586)
                    (leios, stateWitness, predecessor).tupled.traverse_((hook, equality, before) =>
                      hook.rolledForward(header, equality(before))
                    )
                case Outcome.Invalid(error) => invalid(header, error)
                // no verdict on the header: this peer's session ends, through this fiber's own `Raise`
                case Outcome.Unverifiable(defect) =>
                  PeerError
                    .Unverifiable(
                      VerificationDefect(header.point, VerificationDefect.Site.Header, defect)
                    )
                    .raise[F, Unit]
                case Outcome.Later(_) =>
                  protocol(PeerError.ProtocolProblem.HeaderValidationDidNotSettle)
                // no verdict for a defect of our own: this peer's session ends, the peer uncharged
                case Outcome.Undecided(defect) =>
                  PeerError.HeaderUndecided(header.point, defect).raise[F, Unit]
            }

        /** Append a validated header, trimmed to the anchor of the selection published with this
          * history ([[knownSelection]], the one the header's validation was prepared against), as
          * the reference trims its candidate to our chain's anchor whenever our chain changes
          * ([[HeaderChain.trimmedTo]]). History and selection stay one checkpoint: a newer anchor
          * read here could pass the point the published selection still shares with the peer.
          *
          * The header is kept with what checking its block's certificate takes, found as it is
          * validated, from the history's head (its predecessor), the state `previous` before it and
          * the view of `next`, the state after it (`checkValid`'s `validatedHdr`,
          * ouroboros-consensus ee9649b0 `MiniProtocol/ChainSync/Client.hs` 1978-1991): what the
          * block is matched with when it arrives, however the history moves meanwhile.
          */
        private def record(header: Header, next: H, previous: Option[H])(using
            Raise[F, PeerError]
        ): F[Unit] =
          (state.get, knownSelection.get).tupled.flatMap((hc, selection) =>
            hc.extend(
              header,
              Some(next),
              HeaderCheck.certRbOf(stateWitness, header, hc, previous, next)
            ).fold(
              _ =>
                protocol[Unit](
                  PeerError.ProtocolProblem.HeaderDoesNotExtend(header.point, hc.tipPoint)
                ),
              g =>
                state.set(
                  selection.fold(g.pruned(retained))(s => g.pruned(retained).trimmedTo(s.anchor))
                )
            )
          )

        /** Check `header`; when the ledger view cannot be forecast yet, wait for the node's chain
          * to advance ([[wait]]). `waited`: this check follows a wait.
          */
        private def resolve(
            header: Header,
            waited: Boolean
        )(using
            Raise[F, PeerError],
            Raise[F, Reintersection]
        ): F[(Outcome[H], Boolean, Option[H])] =
          (state.get, prepared.getAndSet(None)).tupled.flatMap {
            case (hc, Some((h, parent, previous, run))) if h == header && parent == hc.tipPoint =>
              if hc.canExtend(header) then F.delay(run()).map((_, waited, Some(previous)))
              else
                protocol(PeerError.ProtocolProblem.HeaderDoesNotExtend(header.point, hc.tipPoint))
            case _ => resolveFresh(header, waited)
          }

        private def resolveFresh(
            header: Header,
            waited: Boolean
        )(using
            Raise[F, PeerError],
            Raise[F, Reintersection]
        ): F[(Outcome[H], Boolean, Option[H])] =
          for
            version <- revision
            hc <- state.get
            snapshot <- coherentCurrent
            (current, selected) = snapshot
            result <-
              if !hc.canExtend(header) then
                protocol[(Outcome[H], Boolean, Option[H])](
                  PeerError.ProtocolProblem.HeaderDoesNotExtend(header.point, hc.tipPoint)
                )
              else
                val tipState = hc.tipState.orElse(appliedState(current, hc))
                val anchor = anchorOf(current, hc)
                (tipState, anchor) match
                  case (Some(prev), Some((anchorState, tip))) =>
                    F.delay(rules.validate(anchorState, tip, prev, header)).flatMap {
                      case Outcome.Later(_) => wait(header, waited, hc, selected, version)
                      case other            => F.pure((other, waited, Some(prev)))
                    }
                  // the parent's header state is not known until our chain applies it
                  case (None, Some(_)) => wait(header, waited, hc, selected, version)
                  case (_, None) =>
                    Raise[F, Reintersection].raise(Reintersection.Lost(hc.tipPoint))
          yield result

        /** The header state at the parent when the node has applied the parent. */
        private def appliedState(current: VolatileChain[S], hc: HeaderChain[H]): Option[H] =
          hc.tipPoint match
            case p if current.tip == p => Some(rules.at(current.state))
            case p                     => current.rollback(p).toOption.map(c => rules.at(c.state))

        /** The newest ledger state of ours that lies on the candidate chain. */
        private def anchorOf(
            current: VolatileChain[S],
            hc: HeaderChain[H]
        ): Option[(S, Option[BlockRef])] =
          val selected = current.blocks.reverseIterator.collectFirst {
            case (ref, state) if hc.contains(ref.hash) || hc.base == ref.point => (state, Some(ref))
          }
          selected.orElse {
            Option.when(
              hc.withinFragmentBounds(current.anchor.point)
            )(current.anchor.state -> current.anchor.block)
          }

        /** Wait for our chain to change, then check `header` again, as the reference's ChainSync
          * client waits when the header is beyond the forecast range of the ledger at the
          * intersection: until our chain and the intersection have advanced far enough
          * (ouroboros-consensus 82ecba329, `MiniProtocol/ChainSync/Client.hs` 1861-1878). The
          * patience bucket is paused for the whole wait, from the first time the header waits until
          * it is checked (`checkTime` and `pauseBucket`, 1719-1733 and 1880-1889). `waited`: this
          * header has waited before, inside the pause already taken.
          */
        private def wait(
            header: Header,
            waited: Boolean,
            hc: HeaderChain[H],
            selected: Option[ChainSelection.Local],
            version: Option[Long]
        )(using
            Raise[F, PeerError],
            Raise[F, Reintersection]
        ): F[(Outcome[H], Boolean, Option[H])] =
          sparse(hc, selected).flatMap {
            case Some(problem) =>
              PeerError.Genesis(problem).raise[F, (Outcome[H], Boolean, Option[H])]
            case None =>
              val waiting = waitForChange(version) *> resolve(header, waited = true)
              patience
                .filter(_ => !waited)
                .fold(waiting)(p =>
                  (p.setPaused(LimitOnPatience.PauseReason.Forecast, true) *> waiting)
                    .guarantee(p.setPaused(LimitOnPatience.PauseReason.Forecast, false))
                )
          }
