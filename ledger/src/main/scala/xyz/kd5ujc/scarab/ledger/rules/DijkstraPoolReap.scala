// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.rules

import cats.Monad
import cats.mtl.{Ask, Raise, Stateful}
import cats.syntax.all.*
import xyz.kd5ujc.scarab.ledger.era.{ConwayGovState, Proposals}
import xyz.kd5ujc.scarab.ledger.state.{ConwayGovState as _, *}
import xyz.kd5ujc.scarab.protocol.ReferenceBuild

/** What Dijkstra's POOLREAP does with the votes the retiring pools cast on the proposals still
  * pending: the Leios build keeps them (cardano-ledger 8261c3ff `Dijkstra/Rules/PoolReap.hs`),
  * where a pool that registers again has them counted once more; 12.0 removes them
  * (`cleanupProposalsStakePoolVotes`, cardano-ledger 89d02d31 `Dijkstra/Rules/PoolReap.hs:174-178,
  * 189`). Dijkstra is refused under 11.1 and 11.2.
  */
enum RetiredPoolVotes derives CanEqual:
  case Kept, Removed

object RetiredPoolVotes:
  /** The rule of the build `build`. */
  def of(build: ReferenceBuild): RetiredPoolVotes = build match
    case ReferenceBuild.Release11_1 | ReferenceBuild.Release11_2 | ReferenceBuild.Leios => Kept
    case ReferenceBuild.Release12_0                                                     => Removed

/** Dijkstra's POOLREAP (cardano-ledger df9c5805 `Dijkstra/Rules/PoolReap.hs:77-185`,
  * `poolReapTransition`, ledger #6310): Shelley's reap ([[PoolReap.reap]]) with no future
  * parameters taking effect, and its own release of the VRF and BLS key hashes.
  *
  * The pools that retire at the epoch retire in the state they are in: their future parameters are
  * never adopted, so a retiring pool's deposit goes back to the reward account of its active
  * parameters (`spsAccountId`, `:136-148`). The future parameters of every pool are left as they
  * are, for POOLUPDATE to adopt after SNAP ([[DijkstraPoolUpdate]]), which drops those of a pool no
  * longer registered. At cardano-ledger 7e72138b the retiring pools adopted their future parameters
  * here, right before they retired.
  *
  * Every pool releases one reference to each key hash it stops using (`releasedKeys`, `:98-133`): a
  * pool with future parameters its active hash where the future one differs, and a retiring pool
  * the future hash it will never adopt, or its active one where it has no future parameters. The
  * VRF key hashes release one occurrence each (`removeVRFKeyHashOccurrence`), so a hash two pools
  * share keeps the other's reference; the BLS key hashes released are removed from the set.
  * POOLUPDATE then releases nothing. Dijkstra's state is of the Leios build's layout: a pool's
  * state or parameters of the 11.1 layout hold no BLS key hash.
  *
  * From cardano-ledger 89d02d31 (`:174-178, 189`), the 12.0 build's, the rule also removes the
  * retiring pools' votes from the proposals ([[RetiredPoolVotes]]); the state's governance state is
  * the one the epoch rule works on (`DijkstraEpoch`).
  */
object DijkstraPoolReap:
  /** `releasedKeys activeKey futureKey` (`Dijkstra/Rules/PoolReap.hs:104-123`, cardano-ledger
    * df9c5805): of each registered pool, in the order of the pools, its active key where its future
    * parameters carry another, and, where it retires in `retired`, its future parameters' key, or
    * its active one where it has none. Future parameters of a pool not registered release nothing.
    */
  def releasedKeys[K](ps0: PState, retired: Set[KeyHash[StakePool]])(
      activeKey: StakePoolState => K,
      futureKey: StakePoolParams => K
  ): Vector[K] =
    ps0.stakePools.iterator.flatMap { (id, sps) =>
      // a pool neither retiring nor with future parameters releases nothing: its key is not read
      ps0.future.get(id) match
        case None => Option.when(retired(id))(activeKey(sps)).toVector
        case Some(params) =>
          val (active, future) = (activeKey(sps), futureKey(params))
          Option.when(active != future)(active).toVector ++ Option.when(retired(id))(future)
    }.toVector

  private def activeBls(s: StakePoolState): Option[BlsVerKeyHash] =
    s.blsKey.held.map(k => BlsKey.hashKey(k.key))

  private def futureBls(p: StakePoolParams): Option[BlsVerKeyHash] =
    p.blsKey.named.map(BlsKey.hash)

  /** `poolReapTransition` (`Dijkstra/Rules/PoolReap.hs:77-185`, cardano-ledger df9c5805): the reap
    * of the pools as they are ([[PoolReap.reap]]), the future parameters kept, the key hashes
    * released by [[releasedKeys]] of the retirements before the reap (`retiringPoolIds`, `:84-91`),
    * and the retiring pools' votes on the proposals of `st.utxo.gov` as `votes` says.
    */
  def step(
      votes: RetiredPoolVotes,
      epoch: EpochNo,
      st: PoolreapState[Dijkstra]
  ): PoolreapState[Dijkstra] =
    given ShelleyBasedEra[Dijkstra] = ShelleyBasedEra.SDijkstra
    val ps0 = EraLedger.pState(LedgerState[Dijkstra](st.cert, st.utxo, None))
    val retired = ps0.retiring.iterator.collect { case (id, e) if e == epoch => id }.toSet
    val reaped = PoolReap.reap(epoch, st, ps0.stakePools, ps0.future) { _ =>
      (
        PoolReap.removeOccurrences(ps0.vrfKeyHashes, releasedKeys(ps0, retired)(_.vrf, _.vrf)),
        ps0.blsKeyHashes -- releasedKeys(ps0, retired)(activeBls, futureBls).flatten
      )
    }
    votes match
      case RetiredPoolVotes.Kept => reaped
      case RetiredPoolVotes.Removed =>
        reaped.copy(utxo =
          UTxOState
            .gov[Dijkstra]
            .andThen(ConwayGovState.cgsProposalsL[Dijkstra])
            .modify(withoutStakePoolVotes(retired, _))(reaped.utxo)
        )

  /** `cleanupProposalsStakePoolVotes` (`Dijkstra/Rules/PoolReap.hs:174-178`, cardano-ledger
    * 89d02d31): the votes of the pools `retired` removed from every proposal, the proposals not
    * walked where no pool retires.
    */
  private def withoutStakePoolVotes(
      retired: Set[KeyHash[StakePool]],
      proposals: Proposals[Dijkstra]
  ): Proposals[Dijkstra] =
    if retired.isEmpty then proposals
    else
      Proposals.mapProposals[Dijkstra](gas =>
        gas.copy(gasStakePoolVotes = gas.gasStakePoolVotes -- retired)
      )(proposals)

  val sts: Sts[Unit, PoolreapState[Dijkstra], EpochNo, TickFailure] =
    new Sts[Unit, PoolreapState[Dijkstra], EpochNo, TickFailure]:
      def transition[F[_]: Monad](env: Unit, epoch: EpochNo)(using
          ask: Ask[F, Globals],
          st: Stateful[F, PoolreapState[Dijkstra]],
          failures: Raise[F, TickFailure]
      ): F[Unit] =
        Sts
          .globals[F]
          .flatMap(globals =>
            st.modify(step(RetiredPoolVotes.of(globals.ledger.referenceBuild), epoch, _))
          )
