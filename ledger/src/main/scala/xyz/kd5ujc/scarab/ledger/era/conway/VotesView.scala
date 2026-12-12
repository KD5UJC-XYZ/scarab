// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.era.conway

import scala.collection.immutable.{AbstractMap, SortedMap}
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.ledger.{Credential as FlatCredential, Vote}
import xyz.kd5ujc.scarab.ledger.rules.Convert
import xyz.kd5ujc.scarab.ledger.state.{Credential, DRepRole, HotCommittee, KeyHash, StakePool}

/** The votes of one voter role of an action's state as the era holds them (`gasCommitteeVotes`,
  * `gasDRepVotes`, `gasStakePoolVotes`), keyed by the role's voter: what a [[VotesView]] reads, and
  * the flat key `K` it is read by.
  */
enum RoleVotes[K]:
  case Committee(votes: SortedMap[Credential[HotCommittee], Vote]) extends RoleVotes[FlatCredential]
  case DRep(votes: SortedMap[Credential[DRepRole], Vote]) extends RoleVotes[FlatCredential]
  case Pool(votes: SortedMap[KeyHash[StakePool], Vote]) extends RoleVotes[Bytes]

/** One role's votes of an era's action state, read as the node's flat record of the action holds
  * them (`Map[Credential, Vote]`, `Map[Bytes, Vote]`): glue, the Optimisation (REF-6) approved
  * 2026-12-11, by which the flat governance record the pulser reads holds read-only views of the
  * typed vote maps rather than copies of them. A flat key is read into the role's voter
  * ([[Convert.credential]], [[KeyHash.fromBytes]]) to be looked up, so a key of another length than
  * the role's is held by none; the entries are given back each with its flat key
  * ([[Convert.back]]), in the order of the typed map. An update gives an immutable `Map` of the
  * same entries with the change. Equal, and of the same hash, as an immutable `Map` of the same
  * entries is, and shown as the `Map` of them built in the view's order is. The typed map is given
  * back whole to a reader of the same role ([[VotesView.committeeOf]], [[VotesView.drepOf]],
  * [[VotesView.poolOf]]).
  */
final class VotesView[K] private (val held: RoleVotes[K]) extends AbstractMap[K, Vote]:
  def get(key: K): Option[Vote] = held match
    case RoleVotes.Committee(votes) =>
      Convert.credential[HotCommittee](key).toOption.flatMap(votes.get)
    case RoleVotes.DRep(votes) => Convert.credential[DRepRole](key).toOption.flatMap(votes.get)
    case RoleVotes.Pool(votes) => KeyHash.fromBytes[StakePool](key).toOption.flatMap(votes.get)

  def iterator: Iterator[(K, Vote)] = held match
    case RoleVotes.Committee(votes) => votes.iterator.map((c, v) => Convert.back(c) -> v)
    case RoleVotes.DRep(votes)      => votes.iterator.map((c, v) => Convert.back(c) -> v)
    case RoleVotes.Pool(votes)      => votes.iterator.map((k, v) => k.bytes -> v)

  override def size: Int = held match
    case RoleVotes.Committee(votes) => votes.size
    case RoleVotes.DRep(votes)      => votes.size
    case RoleVotes.Pool(votes)      => votes.size

  override def knownSize: Int = size

  override def isEmpty: Boolean = held match
    case RoleVotes.Committee(votes) => votes.isEmpty
    case RoleVotes.DRep(votes)      => votes.isEmpty
    case RoleVotes.Pool(votes)      => votes.isEmpty

  override def contains(key: K): Boolean = get(key).isDefined

  def updated[V1 >: Vote](key: K, value: V1): Map[K, V1] = materialised.updated(key, value)

  def removed(key: K): Map[K, Vote] = materialised.removed(key)

  override def toString: String = materialised.toString

  /** The entries as an immutable `Map`, built in the view's order. */
  private def materialised: Map[K, Vote] = Map.from(iterator)

object VotesView:
  /** The committee's votes `votes` as the flat record holds them. */
  def committee(votes: SortedMap[Credential[HotCommittee], Vote]): Map[FlatCredential, Vote] =
    new VotesView(RoleVotes.Committee(votes))

  /** The DReps' votes `votes` as the flat record holds them. */
  def drep(votes: SortedMap[Credential[DRepRole], Vote]): Map[FlatCredential, Vote] =
    new VotesView(RoleVotes.DRep(votes))

  /** The pools' votes `votes` as the flat record holds them. */
  def pool(votes: SortedMap[KeyHash[StakePool], Vote]): Map[Bytes, Vote] =
    new VotesView(RoleVotes.Pool(votes))

  /** The committee's typed votes, if `m` is a view of them. */
  def committeeOf(m: Map[FlatCredential, Vote]): Option[SortedMap[Credential[HotCommittee], Vote]] =
    m match
      case view: VotesView[?] =>
        view.held match
          case RoleVotes.Committee(votes)            => Some(votes)
          case RoleVotes.DRep(_) | RoleVotes.Pool(_) => None
      case _ => None

  /** The DReps' typed votes, if `m` is a view of them. */
  def drepOf(m: Map[FlatCredential, Vote]): Option[SortedMap[Credential[DRepRole], Vote]] =
    m match
      case view: VotesView[?] =>
        view.held match
          case RoleVotes.DRep(votes)                      => Some(votes)
          case RoleVotes.Committee(_) | RoleVotes.Pool(_) => None
      case _ => None

  /** The pools' typed votes, if `m` is a view of them. */
  def poolOf(m: Map[Bytes, Vote]): Option[SortedMap[KeyHash[StakePool], Vote]] =
    m match
      case view: VotesView[?] =>
        view.held match
          case RoleVotes.Pool(votes) => Some(votes)
      case _ => None
