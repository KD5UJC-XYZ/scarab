// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node.ntc

import cats.effect.{Ref, Resource, Sync}
import cats.effect.syntax.all.*
import cats.effect.std.Mutex
import cats.syntax.all.*
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.protocol.{NtcVersion, StateLayout}
import xyz.kd5ujc.scarab.protocol.ChainSync.Point
import xyz.kd5ujc.scarab.protocol.LocalStateQuery.{Failure, Target}
import xyz.kd5ujc.scarab.network.LocalStateQueryServer
import xyz.kd5ujc.scarab.network.LocalStateQueryServer.Refusal
import xyz.kd5ujc.scarab.consensus.VolatileChain
import xyz.kd5ujc.scarab.node.log.{Log, NodeEvent}
import xyz.kd5ujc.scarab.node.read.ChainRead
import xyz.kd5ujc.scarab.ledger.{TxIn, TxOut}
import xyz.kd5ujc.scarab.storage.{UtxoPinnedReadView, UtxoStore}
import xyz.kd5ujc.scarab.ledger.StorageError

/** The LocalStateQuery interpreter over the node's volatile chain: acquiring takes the ledger state
  * retained for a point (the tip, the immutable tip or one of the last `k` blocks) and each query
  * is answered against that state alone. The UTxO queries (in every Shelley-based era) combine the
  * retained ledger overlay with a resource-scoped read view of the backing generation captured
  * under the chain publication gate, so later advances and rollbacks cannot change an acquired
  * answer.
  */
object StateQuerySource:
  def apply[F[_]: Sync, S: ChainRead](
      chain: Ref[F, VolatileChain[S]],
      env: F[QueryEnv],
      store: UtxoStore[F],
      chainGate: Mutex[F],
      layout: StateLayout,
      version: NtcVersion = NtcVersion.LatestReleased
  )(using Log[F]): LocalStateQueryServer.Source[F, StorageError] =
    new LocalStateQueryServer.Source[F, StorageError]:
      override def forVersion(agreed: NtcVersion): LocalStateQueryServer.Source[F, StorageError] =
        StateQuerySource(chain, env, store, chainGate, layout, agreed)

      def queries = NtcQuery.readerFor(QueryTable.of(layout, version))

      def acquire(
          target: Target
      ): Resource[
        F,
        Either[
          LocalStateQueryServer.AcquireFailure[StorageError],
          LocalStateQueryServer.Session[F, StorageError]
        ]
      ] =
        Resource
          .makeFull[
            F,
            (
                Either[
                  LocalStateQueryServer.AcquireFailure[StorageError],
                  LocalStateQueryServer.Session[F, StorageError]
                ],
                Option[F[Unit]]
            )
          ] { poll =>
            poll(chainGate.lock.allocated).flatMap { case (_, unlock) =>
              lockCapture(store, target, chain, version, env).guarantee(unlock)
            }
          } { case (_, finalizer) => finalizer.fold(Sync[F].unit)(identity) }
          .map(_._1)

      private def lockCapture(
          store: UtxoStore[F],
          target: Target,
          chain: Ref[F, VolatileChain[S]],
          version: NtcVersion,
          env: F[QueryEnv]
      ): F[
        (
            Either[
              LocalStateQueryServer.AcquireFailure[StorageError],
              LocalStateQueryServer.Session[F, StorageError]
            ],
            Option[F[Unit]]
        )
      ] =
        chain.get.flatMap { current =>
          select(current, target) match
            case Left(failure) =>
              Sync[F].pure(
                Left(LocalStateQueryServer.AcquireFailure.Rejected(failure)) -> Option
                  .empty[F[Unit]]
              )
            case Right(view) =>
              // the UTxO queries read the backing store, pinned at the acquired point, in every
              // Shelley-based era; a Byron state answers none of them
              if view.era == xyz.kd5ujc.scarab.protocol.Era.Byron then
                Sync[F].pure(Right(session(view, None, version, env)) -> Option.empty[F[Unit]])
              else
                val oldest = view.utxo.flushed
                val newest = view.blockNo.getOrElse(BigInt(-1))
                store.readView.allocated
                  .map { case (captured, release) =>
                    val result = captured match
                      case Left(error) =>
                        Left(LocalStateQueryServer.AcquireFailure.Backend(error))
                      case Right(pinned) =>
                        val stamp = pinned.stamp
                        if BigInt(stamp) >= BigInt(oldest) && BigInt(stamp) <= newest then
                          Right(session(view, Some(pinned), version, env))
                        else
                          Left(
                            LocalStateQueryServer.AcquireFailure.Incoherent(
                              view.point,
                              oldest,
                              stamp,
                              newest
                            )
                          )
                    result -> Some(release)
                  }
        }

      private def select(c: VolatileChain[S], target: Target): Either[Failure, QueryView[S]] =
        def tipView = QueryView(c.tip, c.tipRef.map(_.blockNo), c.state)
        target match
          case Target.VolatileTip => Right(tipView)
          case Target.ImmutableTip =>
            Right(QueryView(c.anchor.point, c.anchor.blockNo, c.anchor.state))
          case Target.Specific(point) =>
            if point == c.anchor.point then
              Right(QueryView(point, c.anchor.blockNo, c.anchor.state))
            else
              c.blocks
                .collectFirst {
                  case (ref, state) if ref.point == point =>
                    QueryView(point, Some(ref.blockNo), state)
                }
                .toRight {
                  (point, c.anchor.point) match
                    case (Point.Block(slot, _), Point.Block(anchorSlot, _))
                        if slot.value < anchorSlot.value =>
                      Failure.PointTooOld
                    case (Point.Origin, _) => Failure.PointTooOld
                    case _                 => Failure.PointNotOnChain
                }

      private def session(
          view: QueryView[S],
          pinned: Option[UtxoPinnedReadView[F]],
          version: NtcVersion,
          env: F[QueryEnv]
      ): LocalStateQueryServer.Session[F, StorageError] =
        new LocalStateQueryServer.Session[F, StorageError]:
          def answer(raw: Bytes): F[Either[StorageError, Either[Refusal, Bytes]]] =
            NtcQuery.decode(raw, layout, version) match
              case Left(error) =>
                Sync[F].pure(Right(Left(Refusal.Undecodable(error, raw.hex.take(80)))))
              case Right(query) =>
                val shown = NtcQuery.describe(query)
                for
                  e <- env
                  entries <- fetch(view, pinned, query)
                  answer <- entries match
                    case Left(error) => Sync[F].pure(Left(error))
                    case Right(values) =>
                      Sync[F]
                        .delay(QueryAnswers.answered(e, view, values, query, version))
                        .attempt
                        .flatMap {
                          // a debug state written in an older layout than the node holds it in is
                          // logged as it is handed over to be sent: its bytes have no place to say so
                          case Right(Right(answered)) =>
                            answered.rewritten
                              .traverse_(r => Log[F].emit(NodeEvent.DebugStateInOlderLayout(r)))
                              .as(Right(Right(answered.bytes)))
                          case Right(Left(why)) => Sync[F].pure(Right(Left(refusal(shown, why))))
                          case Left(error) =>
                            Sync[F].pure(Right(Left(Refusal.Defect(shown, error))))
                        }
                yield answer

      /** The refusal of a query that has no answer. */
      private def refusal(shown: String, why: Unanswered): Refusal = why match
        case Unanswered.Unsupported                    => Refusal.Unsupported(shown)
        case Unanswered.Refused(error)                 => Refusal.Unwritable(shown, error)
        case error @ Unanswered.UnwritableState(_)     => Refusal.Unwritable(shown, error)
        case error @ Unanswered.StoredRelays(_)        => Refusal.Unwritable(shown, error)
        case Unanswered.UnwritableLedgerConfig(error)  => Refusal.Unwritable(shown, error)
        case Unanswered.UnwritableGenesisConfig(error) => Refusal.Unwritable(shown, error)
        case Unanswered.UnselectableCommittee(error)   => Refusal.Unwritable(shown, error)
        case Unanswered.UnreadablePoolMetadata(error)  => Refusal.Unwritable(shown, error)
        case Unanswered.InvalidPParams(error)          => Refusal.Unwritable(shown, error)
        case Unanswered.Unwritable                     => Refusal.OutOfRange(shown)

      private def fetch(
          view: QueryView[S],
          pinned: Option[UtxoPinnedReadView[F]],
          query: NtcQuery
      ): F[Either[StorageError, Map[TxIn, TxOut]]] =
        QueryAnswers.utxoNeeds(view, query) match
          case QueryAnswers.UtxoNeeds.Nothing => Sync[F].pure(Right(Map.empty))
          case QueryAnswers.UtxoNeeds.Whole =>
            pinned.fold(Sync[F].pure(Right(Map.empty[TxIn, TxOut])))(
              UtxoStore.materializePinned(_, view.utxo)
            )
          case QueryAnswers.UtxoNeeds.Addresses(addresses) =>
            pinned.fold(Sync[F].pure(Right(Map.empty[TxIn, TxOut])))(
              UtxoStore.materializePinnedAddresses(_, view.utxo, addresses)
            )
          case QueryAnswers.UtxoNeeds.Inputs(inputs) =>
            pinned.fold(Sync[F].pure(Right(Map.empty[TxIn, TxOut])))(backing =>
              val missing = view.utxo.missing(inputs)
              if missing.isEmpty then
                Sync[F].pure(
                  Right(inputs.iterator.flatMap(i => view.utxo.get(i).map(i -> _)).toMap)
                )
              else
                backing
                  .read(missing)
                  .map(_.map { fetched =>
                    val complete = view.utxo.withResident(fetched)
                    inputs.iterator.flatMap(i => complete.get(i).map(i -> _)).toMap
                  })
            )
