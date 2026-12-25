// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node

import cats.effect.{Concurrent, Ref, Resource, Unique}
import cats.syntax.all.*
import xyz.kd5ujc.scarab.consensus.leios.LeiosNotifyPeerState
import xyz.kd5ujc.scarab.protocol.LeiosWord.Word64

/** What each running LeiosNotify client remembers of its peer (`getLeiosNotifyClientStates`,
  * ouroboros-consensus ee9649b0
  * `ouroboros-consensus-diffusion/src/ouroboros-consensus-diffusion/Ouroboros/Consensus/NodeKernel.hs:302`),
  * so that the node prunes the state of a peer that sends nothing too. Each state is pruned in one
  * step of its own.
  */
private[node] final class LeiosNotifyClients[F[_]] private (
    states: Ref[F, Map[Unique.Token, Ref[F, LeiosNotifyPeerState]]]
)(using F: Concurrent[F]):
  /** A client's state, new, held here for as long as the client runs (`withLeiosNotifyClientState`,
    * ouroboros-consensus ee9649b0 `Network/NodeToNode/LeiosNotify.hs:226-241`).
    */
  def client: Resource[F, Ref[F, LeiosNotifyPeerState]] =
    Resource
      .make(
        (F.unique, F.ref(LeiosNotifyPeerState.empty))
          .flatMapN((id, state) => states.update(_.updated(id, state)).as((id, state)))
      )((id, _) => states.update(_ - id))
      .map((_, state) => state)

  /** Everything of an election before the immutable tip's slot forgotten
    * ([[LeiosNotifyPeerState.prunedToImmTip]]).
    */
  def prunedToImmTip(immutableTip: Word64): F[Unit] =
    each(_.prunedToImmTip(Some(immutableTip)))

  /** The votes past their last time to be received at `now` forgotten
    * ([[LeiosNotifyPeerState.prunedVotes]]).
    */
  def prunedVotes(now: BigInt): F[Unit] = each(_.prunedVotes(now))

  /** The state of every client that runs now. */
  def held: F[Vector[LeiosNotifyPeerState]] = states.get.flatMap(_.values.toVector.traverse(_.get))

  private def each(prune: LeiosNotifyPeerState => LeiosNotifyPeerState): F[Unit] =
    states.get.flatMap(_.values.toVector.traverse_(_.update(prune)))

private[node] object LeiosNotifyClients:
  def create[F[_]](using F: Concurrent[F]): F[LeiosNotifyClients[F]] =
    F.ref(Map.empty[Unique.Token, Ref[F, LeiosNotifyPeerState]]).map(new LeiosNotifyClients(_))
