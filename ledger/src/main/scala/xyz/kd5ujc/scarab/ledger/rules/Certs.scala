// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.rules

import scala.collection.immutable.{SortedMap, SortedSet}
import xyz.kd5ujc.scarab.ledger.state.*

// The pure changes certificates make to the certificate state (`CertOps`), which Shelley's DELEG
// and the genesis injection (`GenesisStart`) make, and what a delegation delegates to
// (`Delegatee`). Conway's CERTS, CERT, DELEG, POOL and GOVCERT are the era rules'
// (`era/rules/Certs.scala`, `conwayCertsTransition`,
// `eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Certs.hs:203-246`, cardano-ledger f649f975).

/** `Delegatee` (`Conway/TxCert.hs`): what a delegation certificate delegates to. */
enum Delegatee:
  case Stake(pool: KeyHash[StakePool])
  case Vote(drep: DRep)
  case StakeVote(pool: KeyHash[StakePool], drep: DRep)

  def stakePool: Option[KeyHash[StakePool]] = this match
    case Stake(p)        => Some(p)
    case Vote(_)         => None
    case StakeVote(p, _) => Some(p)

  def votedDRep: Option[DRep] = this match
    case Stake(_)        => None
    case Vote(d)         => Some(d)
    case StakeVote(_, d) => Some(d)

/** The pure changes the certificates make to the Conway certificate state, each the Haskell
  * function of the same name (cited), so that the rules read as the reference does and the changes
  * are tested apart from the rules.
  */
object CertOps:
  private val zeroCoin: CompactCoin = CompactCoin.fromUnsigned(0L)

  /** `dRepToCred`: the credential of a DRep that has one (a registered one, not the two
    * predefined).
    */
  def dRepCredential(d: DRep): Option[Credential[DRepRole]] = d match
    case DRep.DRepKeyHash(h)    => Some(Credential.KeyHashObj[DRepRole](h))
    case DRep.DRepScriptHash(h) => Some(Credential.ScriptHashObj[DRepRole](h))
    case DRep.DRepAlwaysAbstain | DRep.DRepAlwaysNoConfidence => None

  /** `registerConwayAccount` (`Conway/State/Account.hs:306`): a new account with no balance; a
    * delegatee given at the registration is in the account (the delegators' sets are
    * [[delegate]]'s).
    */
  def register(
      s: ConwayCertState,
      c: Credential[Staking],
      deposit: CompactCoin,
      delegatee: Option[Delegatee]
  ): ConwayCertState =
    CertLens.accounts.modify(
      _.updated(
        c,
        ConwayAccountState(
          zeroCoin,
          deposit,
          delegatee.flatMap(_.stakePool),
          delegatee.flatMap(_.votedDRep)
        )
      )
    )(s)

  /** `unDelegReDelegStakePool` (`State/CertState.hs:281`): the account `c`, whose state before was
    * `account`, stops delegating to the pool it did and (if `next` is a pool) delegates to that
    * one; no change where the pool is the same.
    */
  def reDelegatePool(
      s: PState,
      c: Credential[Staking],
      account: ConwayAccountState,
      next: Option[KeyHash[StakePool]]
  ): PState = reDelegatePool(s, c, account.pool, next)

  /** [[reDelegatePool]] for the account of any era, which is the pool it delegates to that matters
    * (Shelley's DELEG runs the same function, `Shelley/Rules/Deleg.hs`).
    */
  def reDelegatePool(
      s: PState,
      c: Credential[Staking],
      current: Option[KeyHash[StakePool]],
      next: Option[KeyHash[StakePool]]
  ): PState =
    def adjust(
        pools: SortedMap[KeyHash[StakePool], StakePoolState],
        pool: KeyHash[StakePool],
        f: SortedSet[Credential[Staking]] => SortedSet[Credential[Staking]]
    ) = pools.updatedWith(pool)(_.map(StakePoolState.delegators.modify(f)))
    def addNew(pools: SortedMap[KeyHash[StakePool], StakePoolState]) =
      next.fold(pools)(adjust(pools, _, _ + c))
    PState.stakePools.modify { pools =>
      current match
        case Some(pool) if next.contains(pool) => pools
        case Some(pool)                        => addNew(adjust(pools, pool, _ - c))
        case None                              => addNew(pools)
    }(s)

  /** `unDelegReDelegDRep` (`Conway/State/VState.hs:120`): the same for the DRep. */
  def reDelegateDRep(
      s: VState,
      c: Credential[Staking],
      account: ConwayAccountState,
      next: Option[DRep]
  ): VState =
    def adjust(
        dreps: SortedMap[Credential[DRepRole], DRepState],
        drep: Credential[DRepRole],
        f: SortedSet[Credential[Staking]] => SortedSet[Credential[Staking]]
    ) = dreps.updatedWith(drep)(_.map(DRepState.delegators.modify(f)))
    def addNew(dreps: SortedMap[Credential[DRepRole], DRepState]) =
      next.flatMap(dRepCredential).fold(dreps)(adjust(dreps, _, _ + c))
    VState.dreps.modify { dreps =>
      account.drep.flatMap(d => dRepCredential(d).map(d -> _)) match
        case Some((current, _)) if next.contains(current) => dreps
        case Some((_, credential)) => addNew(adjust(dreps, credential, _ - c))
        case None                  => addNew(dreps)
    }(s)

  /** `processDelegationInternal` (`Deleg.hs:320`): `c` delegates to `delegatee`, the old
    * delegations cleaned up. `current` is the account as it was (none for a registration in the
    * same certificate); `preserveIncorrect` keeps the behaviour of the bootstrap phase, where a
    * DRep delegation did not remove the old DRep's reverse delegation (`#4772`).
    */
  def delegate(
      s: ConwayCertState,
      c: Credential[Staking],
      current: Option[ConwayAccountState],
      delegatee: Delegatee,
      preserveIncorrect: Boolean
  ): ConwayCertState =
    val withPool = delegatee.stakePool.fold(s) { pool =>
      val moved = CertLens.accounts.modify(
        _.updatedWith(c)(_.map(ConwayAccountState.pool.replace(Some(pool))))
      )(s)
      // With no current account, add only the new reverse delegation.
      current.fold(
        ConwayCertState.pState.modify(
          PState.stakePools.modify(
            _.updatedWith(pool)(_.map(StakePoolState.delegators.modify(_ + c)))
          )
        )(moved)
      )(account => ConwayCertState.pState.modify(reDelegatePool(_, c, account, Some(pool)))(moved))
    }
    delegatee.votedDRep.fold(withPool) { drep =>
      val moved =
        CertLens.accounts.modify(
          _.updatedWith(c)(_.map(ConwayAccountState.drep.replace(Some(drep))))
        )(withPool)
      dRepCredential(drep) match
        case Some(credential) if current.isEmpty || preserveIncorrect =>
          CertLens.dreps.modify(
            _.updatedWith(credential)(_.map(DRepState.delegators.modify(_ + c)))
          )(moved)
        case _ =>
          current.fold(moved)(account =>
            ConwayCertState.vState.modify(reDelegateDRep(_, c, account, Some(drep)))(moved)
          )
    }

  /** `unregisterConwayAccount` and the two un-delegations (`Deleg.hs:240-272`). */
  def unregister(
      s: ConwayCertState,
      c: Credential[Staking],
      account: ConwayAccountState
  ): ConwayCertState =
    val removed = CertLens.accounts.modify(_ - c)(s)
    val reDRep = ConwayCertState.vState.modify(reDelegateDRep(_, c, account, None))(removed)
    ConwayCertState.pState.modify(reDelegatePool(_, c, account, None))(reDRep)
