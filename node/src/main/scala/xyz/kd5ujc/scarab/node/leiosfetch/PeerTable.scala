// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node.leiosfetch

import cats.Order
import cats.syntax.all.*
import scala.collection.immutable.SortedMap
import xyz.kd5ujc.scarab.consensus.leios.fetch.RuntimeError
import xyz.kd5ujc.scarab.node.LeiosPeerLifetimeId

/** The upstream peers a fetch assigns requests to, with what it holds of each, `V` (`lfkPeers` and
  * `lfkNextLifetimeId`, `Kernel.hs:173-178` at ee9649b0, and `Kernel.hs:154-159` at ea09ca5b).
  *
  * A peer is `registered` until the first of its mini-protocols ends. Those still running keep what
  * the fetch holds of it, as the reference's keep its variables, which nothing but they read: it is
  * `retired` until the last of them ends.
  *
  * @param users
  *   how many mini-protocols of each run; the reference counts none, as its collector frees what
  *   the last one leaves
  */
final case class PeerTable[P, V <: AnyRef] private (
    registered: SortedMap[P, V],
    retired: Map[P, V],
    users: Map[P, Int],
    next: Long
):
  /** The registration `existing` finds, or a new one holding `fresh`, under the key `key` makes of
    * its number; one more user of it either way (`register`, `Kernel.hs:331-352` at ee9649b0, and
    * `Kernel.hs:265-284` at ea09ca5b).
    */
  def register(
      existing: SortedMap[P, V] => Option[P],
      key: Long => P,
      fresh: V
  ): Either[RuntimeError, (PeerTable[P, V], P)] =
    existing(registered)
      .fold(
        Either.cond(
          next < Long.MaxValue,
          (copy(registered = registered.updated(key(next), fresh), next = next + 1), key(next)),
          RuntimeError.OrdinalExhausted
        )
      )(id => Right((this, id)))
      .map((table, id) =>
        (table.copy(users = table.users.updatedWith(id)(_.fold(1)(_ + 1).some)), id)
      )

  /** One user of the peer ended: it is not registered from now on, and forgotten with its last
    * user.
    */
  def unregister(id: P): PeerTable[P, V] =
    val left = users.get(id).map(_ - 1).filter(_ > 0)
    copy(
      registered = registered - id,
      retired = left.fold(retired - id)(_ =>
        registered.get(id).fold(retired)(peer => retired.updated(id, peer))
      ),
      users = left.fold(users - id)(users.updated(id, _))
    )

  /** What is held of the peer, registered still or not. */
  def get(id: P): Option[V] = registered.get(id).orElse(retired.get(id))

  /** The peer's record replaced, wherever it is; this very table where it is the same one. */
  def replaced(id: P, peer: V): PeerTable[P, V] =
    if get(id).exists(_ eq peer) then this
    else if registered.contains(id) then copy(registered = registered.updated(id, peer))
    else if retired.contains(id) then copy(retired = retired.updated(id, peer))
    else this

  /** Every registered peer's record changed. */
  def transformed(change: V => V): PeerTable[P, V] =
    copy(registered = registered.transform((_, peer) => change(peer)))

object PeerTable:
  def empty[P: Order, V <: AnyRef]: PeerTable[P, V] =
    given Ordering[P] = Order[P].toOrdering
    PeerTable(SortedMap.empty, Map.empty, Map.empty, 0L)

  /** The peer's registration, if it has one: they order by their peer first (`Map.lookupGE`,
    * `Kernel.hs:341-345` at ee9649b0, and `Kernel.hs:276-278` at ea09ca5b).
    */
  def existing[Q, V](peer: Q)(peers: SortedMap[LeiosPeerLifetimeId[Q], V])(using
      order: Order[Q]
  ): Option[LeiosPeerLifetimeId[Q]] =
    peers.minAfter(LeiosPeerLifetimeId(peer, 0L)).map(_._1).filter(id => order.eqv(id.peer, peer))
