// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.conformance

import cats.syntax.all.*
import scala.collection.immutable.{SortedMap, SortedSet}
import xyz.kd5ujc.scarab.codec.{Bytes, DomainError, Rational}
import xyz.kd5ujc.scarab.ledger.{
  Committee,
  DRepVotingThresholds,
  LedgerDecodeError,
  PoolVotingThresholds,
  ProtocolParams
}
import xyz.kd5ujc.scarab.ledger.conformance.SpecCertificates as S
import xyz.kd5ujc.scarab.ledger.era.{
  ConwayDelegCert,
  ConwayGovCert,
  Delegatee,
  PParams,
  PParamsError,
  PoolCert
}
import xyz.kd5ujc.scarab.ledger.era.conway.{ConwayPParams, ConwayTxCert}
import xyz.kd5ujc.scarab.ledger.rules.Convert
import xyz.kd5ujc.scarab.ledger.state.{
  AccountAddress,
  AccountId,
  Coin,
  CommitteeAuthorization,
  CommitteeState,
  CompactCoin,
  Conway,
  ConwayAccountState,
  ConwayAccounts,
  ConwayCertState,
  Credential,
  DRep,
  DRepRole,
  DRepState,
  DState,
  Empty,
  EpochNo,
  KeyHash,
  KeyRole,
  Network,
  PState,
  PoolBlsKey,
  PoolParamsBlsKey,
  ScriptHash,
  Sorted,
  StakePool,
  StakePoolParams,
  StakePoolState,
  Staking,
  UnitInterval,
  VRFVerKeyHash,
  VState,
  VocabError
}

/** The realisation of the dataset's spec-shaped values ([[SpecCertificates]]) in Scarab's Conway
  * era types, and its inverse on the states, the projection of a Scarab state onto what the spec
  * state records. Where the dataset's own Haskell replay (`app/Verification/Certificates.hs` and
  * `Common.hs` of r2rationality/cardano-ledger-dataset) makes a choice the same way, this follows
  * it; where it differs, the difference is named here and does not reach what the certificate rules
  * observe.
  *
  *   - A numeric identifier `n` of a key hash, a script hash, a pool or a VRF key is the hash of
  *     its width made of the byte `n`, for `n` from 0 to 255: the replay's `hashAt`
  *     (`Common.hs:86-89`, cardano-ledger-dataset f8ee225f), which it uses for script hashes
  *     (`cred`, `Common.hs:112-115`), VRF keys (`pool`, `Certificates.hs:34-39`) and transaction
  *     ids (`txIdAt`, `Common.hs:139-140`). The replay takes a key hash from a fixture signing key
  *     (`key` and `fixtureHashes`, `Common.hs:101-105`) because its transaction rules check
  *     signatures; the certificate rules compare key hashes only for equality and order, and the
  *     order is not written (the dataset sorts by encoded identifier). One identifier is one hash
  *     in every key role, as the replay's `key` is.
  *   - A pool has no relays, no metadata and its reward account on the test network, and a
  *     registered pool holds the parameters' pool deposit (`pool`, `poolState`,
  *     `Certificates.hs:34-39`, `:67-69`).
  *   - An account holds the parameters' key deposit, and DRep the parameters' DRep deposit with no
  *     anchor (`readD`, `drep`, `Certificates.hs:76-86`). The delegators of each pool and DRep are
  *     the accounts delegating to it (`withDelegators`, `:96-103`). A delegation of a credential
  *     with no account (no `dsRewards` entry) has nowhere to be held: unsupported, where the replay
  *     drops it.
  *   - The committee is the environment's cold credentials, each expiring at epoch 10, with the
  *     threshold 1/2, and no committee proposals (`committee`, `Certificates.hs:150`).
  *   - The certificates are mapped as the replay's `certificate` (`Certificates.hs:47-63`): a `Reg`
  *     of deposit 0 has no deposit, a `Delegate` of deposit 0 is a delegation and otherwise a
  *     registration with delegation, a `Regdrep` of deposit 0 is an update, and a `Ccreghot` with
  *     no hot key is a resignation. The replay drops a `Regdrep` 's anchor; so that two different
  *     certificates are never realised as one, only the anchor every DRep certificate of the
  *     dataset at f8ee225f carries, [[FixtureAnchor]], is taken, and any other is unsupported.
  *   - The parameters are the replay's (`readParams`, `Common.hs:167-174`, cardano-ledger-dataset
  *     f8ee225f), whose pattern admits one profile and fails on any other: protocol version 10.0,
  *     reference script limits 12 and 16 with the stride 5 and the multiplier 6/5, the minimum UTxO
  *     value 0, and cost models only as `[language, []]` for the three languages. A parameter
  *     record outside it is unsupported before it is converted, since Scarab's record has no place
  *     for some of those fields. The minimum pool cost, which the spec does not have, is 0 (the
  *     parameters' default).
  */
object SpecRealisation:

  /** A spec value Scarab's types cannot hold, or that the replay's realisation does not define. */
  enum Unsupported extends DomainError:
    case OutsideAlphabet(id: BigInt)
    case CoinRange(value: BigInt)
    case EpochRange(value: BigInt)
    case Margin(margin: Rational)
    case UnregisteredDelegation(credential: S.Credential)
    case NoDelegatee
    case UnknownNetwork(value: BigInt)
    case ScriptPoolVoter(credential: S.Credential)
    case CostModels(languages: Vector[BigInt])
    case RefScriptCostMultiplier(value: Rational)
    case ProtocolVersion(major: BigInt, minor: BigInt)
    case Profile(field: ProfileField, value: BigInt)
    case DRepAnchor(anchor: S.Anchor)
    case Vocab(cause: VocabError)
    case Params(cause: PParamsError)
    case Thresholds(cause: LedgerDecodeError)

    def message: String = this match
      case OutsideAlphabet(id) => s"the identifier $id is outside the fixture alphabet 0 to 255"
      case CoinRange(v)        => s"the coin $v does not fit a Word64"
      case EpochRange(v)       => s"the epoch $v does not fit a Word64"
      case Margin(m)           => s"the margin $m is not in the unit interval"
      case UnregisteredDelegation(c) =>
        s"a delegation of $c, which has no account (no dsRewards entry), has nowhere to be held"
      case NoDelegatee => "a delegation with neither a pool nor a DRep has no Conway certificate"
      case UnknownNetwork(v)  => s"the network $v is neither 0 nor 1"
      case ScriptPoolVoter(c) => s"a stake pool voter with the script credential $c"
      case CostModels(ls) =>
        s"cost models for the languages ${ls.mkString(", ")}, not the profile's 0, 1 and 2"
      case RefScriptCostMultiplier(v) =>
        s"the reference script cost multiplier $v, not the profile's 6/5"
      case ProtocolVersion(major, minor) =>
        s"the protocol version $major.$minor, not the profile's 10.0"
      case Profile(field, v) => s"${field.label} $v, not the profile's ${field.profile}"
      case DRepAnchor(a) =>
        s"the DRep anchor (${a.url}, ${a.hash}), not the fixture's (${FixtureAnchor.url}, ${FixtureAnchor.hash})"
      case Vocab(cause)      => s"outside the vocabulary: $cause"
      case Params(cause)     => s"the parameters: $cause"
      case Thresholds(cause) => s"the voting thresholds: $cause"

  /** A parameter the replay's profile fixes (`readParams`, `Common.hs:167-174`,
    * cardano-ledger-dataset f8ee225f), and its value there.
    */
  enum ProfileField(val label: String, val profile: BigInt):
    case MaxRefScriptSizePerTx
        extends ProfileField("the reference script limit of a transaction", 12)
    case MaxRefScriptSizePerBlock extends ProfileField("the reference script limit of a block", 16)
    case RefScriptCostStride extends ProfileField("the reference script cost stride", 5)
    case MinUTxOValue extends ProfileField("the minimum UTxO value", 0)

    def of(p: S.ProtocolParameters): BigInt = this match
      case MaxRefScriptSizePerTx    => p.maxRefScriptSizePerTx
      case MaxRefScriptSizePerBlock => p.maxRefScriptSizePerBlock
      case RefScriptCostStride      => p.refScriptCostStride
      case MinUTxOValue             => p.minUTxOValue

  /** The anchor of every `Regdrep` of the dataset at f8ee225f, which the replay drops. */
  val FixtureAnchor: S.Anchor = S.Anchor("urn:fixture", 12)

  /** A Scarab value the spec has no place for: a hash that is no identifier's. */
  enum Unwritable extends DomainError:
    case NotAnIdentifier(hash: Bytes)

    def message: String = this match
      case NotAnIdentifier(h) => s"the hash ${h.hex} is no identifier's"

  type Realised[A] = Either[Unsupported, A]
  type Written[A] = Either[Unwritable, A]

  // ---- identifiers

  /** The hash `hashAt width n`: `width` bytes of `n`. */
  def hashAt(width: Int, id: BigInt): Realised[Bytes] =
    Either.cond(
      id >= 0 && id < 256,
      Bytes.wrap(Array.fill(width)(id.toByte)),
      Unsupported.OutsideAlphabet(id)
    )

  /** The identifier of a hash made by [[hashAt]]: every byte the same. */
  def identifier(hash: Bytes): Written[BigInt] =
    val a = hash.toArray
    a.headOption
      .filter(h => a.forall(_ == h))
      .map(h => BigInt(h & 0xff))
      .toRight(Unwritable.NotAnIdentifier(hash))

  private def vocab[A](r: Either[VocabError, A]): Realised[A] = r.leftMap(Unsupported.Vocab(_))

  def keyHash[R <: KeyRole](id: BigInt): Realised[KeyHash[R]] =
    hashAt(28, id).flatMap(b => vocab(KeyHash.fromBytes[R](b)))

  def credential[R <: KeyRole](c: S.Credential): Realised[Credential[R]] = c match
    case S.Credential.KeyHashObj(id) => keyHash[R](id).map(Credential.KeyHashObj(_))
    case S.Credential.ScriptObj(id) =>
      hashAt(28, id).flatMap(b => vocab(ScriptHash.fromBytes(b))).map(Credential.ScriptHashObj(_))

  def credentialBack[R <: KeyRole](c: Credential[R]): Written[S.Credential] = c match
    case Credential.KeyHashObj(h)    => identifier(h.bytes).map(S.Credential.KeyHashObj(_))
    case Credential.ScriptHashObj(h) => identifier(h.bytes).map(S.Credential.ScriptObj(_))

  /** A coin of the wire's `Word64`. */
  def compact(n: BigInt): Realised[CompactCoin] =
    CompactCoin.fromBigInt(n).leftMap(_ => Unsupported.CoinRange(n))

  def epoch(n: BigInt): Realised[EpochNo] =
    EpochNo.fromBigInt(n).leftMap(_ => Unsupported.EpochRange(n))

  def network(n: BigInt): Realised[Network] = Network.of(n).toRight(Unsupported.UnknownNetwork(n))

  def drep(v: S.VoteDelegation): Realised[DRep] = v match
    case S.VoteDelegation.VDelegCredential(S.Credential.KeyHashObj(id)) =>
      keyHash[DRepRole](id).map(DRep.DRepKeyHash(_))
    case S.VoteDelegation.VDelegCredential(S.Credential.ScriptObj(id)) =>
      hashAt(28, id).flatMap(b => vocab(ScriptHash.fromBytes(b))).map(DRep.DRepScriptHash(_))
    case S.VoteDelegation.VDelegAbstain      => Right(DRep.DRepAlwaysAbstain)
    case S.VoteDelegation.VDelegNoConfidence => Right(DRep.DRepAlwaysNoConfidence)

  def drepBack(d: DRep): Written[S.VoteDelegation] = d match
    case DRep.DRepKeyHash(h) =>
      identifier(h.bytes).map(id => S.VoteDelegation.VDelegCredential(S.Credential.KeyHashObj(id)))
    case DRep.DRepScriptHash(h) =>
      identifier(h.bytes).map(id => S.VoteDelegation.VDelegCredential(S.Credential.ScriptObj(id)))
    case DRep.DRepAlwaysAbstain      => Right(S.VoteDelegation.VDelegAbstain)
    case DRep.DRepAlwaysNoConfidence => Right(S.VoteDelegation.VDelegNoConfidence)

  // ---- parameters

  /** `readParams` (`Common.hs:164-207`, cardano-ledger-dataset f8ee225f) over Scarab's record of
    * the parameters, on the replay's profile only.
    */
  def pparams(p: S.ProtocolParameters): Realised[PParams[Conway]] =
    val languages = Vector(BigInt(0), BigInt(1), BigInt(2))
    for
      _ <- Either.cond(
        p.pv == S.ProtocolVersion(10, 0),
        (),
        Unsupported.ProtocolVersion(p.pv.major, p.pv.minor)
      )
      _ <- ProfileField.values.toList.traverse_(f =>
        Either.cond(f.of(p) == f.profile, (), Unsupported.Profile(f, f.of(p)))
      )
      _ <- Either.cond(
        p.costModelLanguages == languages,
        (),
        Unsupported.CostModels(p.costModelLanguages)
      )
      _ <- Either.cond(
        p.refScriptCostMultiplier == Rational(6, 5),
        (),
        Unsupported.RefScriptCostMultiplier(p.refScriptCostMultiplier)
      )
      drep <- DRepVotingThresholds.fromVector(p.drepThresholds).leftMap(Unsupported.Thresholds(_))
      pool <- (p.poolThresholds match
        case Vector(q1, q2a, q2b, q4, q5) => Right(PoolVotingThresholds(q1, q2a, q2b, q4, q5))
        case other =>
          Left(
            Unsupported.Thresholds(
              LedgerDecodeError.ArrayLength(
                xyz.kd5ujc.scarab.ledger.DecodeField.PoolVotingThresholds,
                5,
                other.size
              )
            )
          )
      )
      stored = ProtocolParams.empty.copy(
        minFeeA = p.a,
        minFeeB = p.b,
        maxTxSize = p.maxTxSize,
        maxBlockBodySize = p.maxBlockSize,
        maxValueSize = p.maxValSize,
        coinsPerUTxOByte = p.coinsPerUTxOByte,
        keyDeposit = p.keyDeposit,
        poolDeposit = p.poolDeposit,
        eMax = p.eMax,
        nOpt = p.nOpt,
        a0 = p.a0,
        rho = p.monetaryExpansion,
        tau = p.treasuryCut,
        minPoolCost = 0,
        protocolMajor = p.pv.major,
        protocolMinor = p.pv.minor,
        drepDeposit = p.drepDeposit,
        drepActivity = p.drepActivity,
        govActionDeposit = p.govActionDeposit,
        govActionLifetime = p.govActionLifetime,
        minFeeRefScriptCostPerByte = p.minFeeRefScriptCoinsPerByte,
        maxBlockHeaderSize = p.maxHeaderSize,
        minUTxOValue = p.minUTxOValue,
        maxTxExUnits = xyz.kd5ujc.scarab.plutus.ExUnits(p.maxTxExUnits.mem, p.maxTxExUnits.steps),
        maxBlockExUnits =
          xyz.kd5ujc.scarab.plutus.ExUnits(p.maxBlockExUnits.mem, p.maxBlockExUnits.steps),
        collateralPercentage = p.collateralPercentage,
        maxCollateralInputs = p.maxCollateralInputs,
        poolVotingThresholds = pool,
        drepVotingThresholds = drep,
        committeeMinSize = p.ccMinSize,
        committeeMaxTermLength = p.ccMaxTermLength,
        maxRefScriptSizePerBlock = p.maxRefScriptSizePerBlock,
        maxRefScriptSizePerTx = p.maxRefScriptSizePerTx,
        refScriptCostStride = p.refScriptCostStride,
        refScriptCostMultiplier = p.refScriptCostMultiplier
      )
      conway <- ConwayPParams.fromStored(stored).leftMap(Unsupported.Params(_))
    yield PParams[Conway](conway)

  /** The deposits the realisation gives what the spec state holds without one. */
  final case class Deposits(key: CompactCoin, pool: CompactCoin, drep: CompactCoin)

  def deposits(p: S.ProtocolParameters): Realised[Deposits] =
    (compact(p.keyDeposit), compact(p.poolDeposit), compact(p.drepDeposit)).mapN(Deposits.apply)

  // ---- pools

  /** `pool` (`Certificates.hs:34-39`, cardano-ledger-dataset f8ee225f): the parameters of pool
    * `id`.
    */
  def poolParams(id: BigInt, p: S.PoolParameters): Realised[StakePoolParams] =
    for
      pool <- keyHash[StakePool](id)
      vrf <- hashAt(32, id).flatMap(b => vocab(VRFVerKeyHash.fromBytes(b)))
      margin <- UnitInterval.boundRational(p.margin).toRight(Unsupported.Margin(p.margin))
      account <- credential[Staking](p.rewardAccount)
      owners <- p.owners.toList.traverse(keyHash[Staking])
    yield StakePoolParams(
      pool,
      vrf,
      PoolParamsBlsKey.Node11_1,
      Coin(p.pledge),
      Coin(p.cost),
      margin,
      AccountAddress(Network.Testnet, AccountId(account)),
      Sorted.set(owners),
      Bytes.empty,
      None
    )

  private def poolBack(
      owners: SortedSet[KeyHash[Staking]],
      cost: Coin,
      margin: Rational,
      pledge: Coin,
      account: Credential[Staking]
  ): Written[S.PoolParameters] =
    (owners.toList.traverse(o => identifier(o.bytes)), credentialBack(account)).mapN((os, acc) =>
      S.PoolParameters(os.toSet, Coin.value(cost), margin, Coin.value(pledge), acc)
    )

  def poolParamsBack(p: StakePoolParams): Written[S.PoolParameters] =
    poolBack(p.owners, p.cost, p.margin.rational, p.pledge, p.accountAddress.id.credential)

  def poolStateBack(p: StakePoolState): Written[S.PoolParameters] =
    poolBack(p.owners, p.cost, p.margin, p.pledge, p.accountId)

  /** `poolState` (`Certificates.hs:67-69`, cardano-ledger-dataset f8ee225f): the registered pools,
    * each with the pool deposit and the delegators `delegators` gives it.
    */
  def registeredPools(
      pools: Map[BigInt, S.PoolParameters],
      deposit: CompactCoin,
      delegators: KeyHash[StakePool] => SortedSet[Credential[Staking]]
  ): Realised[SortedMap[KeyHash[StakePool], StakePoolState]] =
    pools.toList
      .traverse((id, p) =>
        poolParams(id, p).flatMap(params =>
          vocab(Convert.poolState(params, PoolBlsKey.Node11_1, deposit, delegators(params.id)))
            .map(params.id -> _)
        )
      )
      .map(Sorted.map(_))

  // ---- states

  /** The accounts of `readD` (`Certificates.hs:76-83`, cardano-ledger-dataset f8ee225f): one per
    * `dsRewards` entry, with the key deposit and its delegations.
    */
  def accounts(d: S.DelegState, keyDeposit: CompactCoin): Realised[ConwayAccounts] =
    val orphan = (d.stakeDelegs.keySet ++ d.voteDelegs.keySet).filterNot(d.rewards.contains)
    for
      _ <- orphan.headOption.map(Unsupported.UnregisteredDelegation(_)).toLeft(())
      states <- d.rewards.toList.traverse { (c, balance) =>
        (
          credential[Staking](c),
          compact(balance),
          d.stakeDelegs.get(c).traverse(keyHash[StakePool]),
          d.voteDelegs.get(c).traverse(drep)
        ).mapN((cred, b, pool, dr) => cred -> ConwayAccountState(b, keyDeposit, pool, dr))
      }
    yield ConwayAccounts(Sorted.map(states))

  private def dState(accounts: ConwayAccounts): DState[ConwayAccounts] =
    Empty.certState[Conway].dState.copy(accounts = accounts)

  /** The delegators of pool `pool` among `accounts` (`withDelegators`, `Certificates.hs:96-103`,
    * cardano-ledger-dataset f8ee225f).
    */
  def poolDelegators(accounts: ConwayAccounts)(pool: KeyHash[StakePool]): SortedSet[
    Credential[Staking]
  ] =
    Sorted.set(accounts.states.collect { case (c, a) if a.pool.exists(_ == pool) => c })

  /** The delegators of the DRep `cred` among `accounts`. */
  def drepDelegators(accounts: ConwayAccounts)(cred: Credential[DRepRole]): SortedSet[
    Credential[Staking]
  ] =
    val target = cred match
      case Credential.KeyHashObj(h)    => DRep.DRepKeyHash(h)
      case Credential.ScriptHashObj(h) => DRep.DRepScriptHash(h)
    Sorted.set(accounts.states.collect {
      case (c, a) if a.drep.exists(d => cats.Order[DRep].eqv(d, target)) => c
    })

  /** `readP` (`Certificates.hs:71-74`, cardano-ledger-dataset f8ee225f): the registered pools,
    * their future parameters and the retirements; no VRF key hashes, as the replay's `def` has
    * none.
    */
  def pState(
      p: S.PoolState,
      poolDeposit: CompactCoin,
      delegators: KeyHash[StakePool] => SortedSet[Credential[Staking]]
  ): Realised[PState] =
    for
      pools <- registeredPools(p.pools, poolDeposit, delegators)
      future <- p.futurePools.toList.traverse((id, params) =>
        poolParams(id, params).map(pp => pp.id -> pp)
      )
      retiring <- p.retiring.toList.traverse((id, e) => (keyHash[StakePool](id), epoch(e)).tupled)
    yield Empty.pState.copy(
      stakePools = pools,
      future = Sorted.map(future),
      retiring = Sorted.map(retiring)
    )

  /** The DReps of `readCS` and `drep` (`Certificates.hs:85-94`, cardano-ledger-dataset f8ee225f):
    * each expiring at its epoch, with the DRep deposit, no anchor and the delegators of `accounts`.
    */
  def dreps(
      expiries: Map[S.Credential, BigInt],
      drepDeposit: CompactCoin,
      accounts: ConwayAccounts
  ): Realised[SortedMap[Credential[DRepRole], DRepState]] =
    expiries.toList
      .traverse((c, e) =>
        (credential[DRepRole](c), epoch(e)).mapN((cred, ex) =>
          cred -> DRepState(ex, None, drepDeposit, drepDelegators(accounts)(cred))
        )
      )
      .map(Sorted.map(_))

  def vState(
      g: S.GovCertState,
      drepDeposit: CompactCoin,
      accounts: ConwayAccounts
  ): Realised[VState] =
    for
      ds <- dreps(g.dreps, drepDeposit, accounts)
      hot <- g.ccHotKeys.toList.traverse((cold, h) =>
        (
          credential[xyz.kd5ujc.scarab.ledger.state.ColdCommittee](cold),
          h.traverse(credential[xyz.kd5ujc.scarab.ledger.state.HotCommittee])
        ).mapN((c, hh) =>
          c -> hh.fold(CommitteeAuthorization.CommitteeMemberResigned(None))(
            CommitteeAuthorization.CommitteeHotCredential(_)
          )
        )
      )
    yield VState(ds, CommitteeState(Sorted.map(hot)), EpochNo.fromUnsigned(0L))

  /** `readCS` (`Certificates.hs:88-94`, cardano-ledger-dataset f8ee225f) with `withDelegators`. */
  def certState(c: S.CertState, d: Deposits): Realised[ConwayCertState] =
    for
      accts <- accounts(c.d, d.key)
      ps <- pState(c.p, d.pool, poolDelegators(accts))
      vs <- vState(c.g, d.drep, accts)
    yield ConwayCertState(vs, ps, dState(accts))

  /** The state DELEG runs on (`delegState`, `Certificates.hs:151-154`, cardano-ledger-dataset
    * f8ee225f): the deleg state's accounts, the environment's pools, and its delegatees as DReps
    * expiring at epoch 2.
    */
  def delegCertState(
      d: S.DelegState,
      env: S.DelegEnv,
      deps: Deposits
  ): Realised[(ConwayCertState, SortedMap[KeyHash[StakePool], StakePoolState])] =
    for
      accts <- accounts(d, deps.key)
      pools <- registeredPools(env.pools, deps.pool, poolDelegators(accts))
      ds <- dreps(env.delegatees.map(_ -> BigInt(2)).toMap, deps.drep, accts)
    yield
      val empty = Empty.certState[Conway]
      (
        ConwayCertState(
          empty.vState.copy(dreps = ds),
          empty.pState.copy(stakePools = pools),
          dState(accts)
        ),
        pools
      )

  /** The pool state POOL runs on (`readP`): no accounts, so no delegators. */
  def poolPState(p: S.PoolState, deps: Deposits): Realised[PState] =
    pState(p, deps.pool, _ => Sorted.emptySet[Credential[Staking]])

  // ---- inverse

  /** `writeD` (`Certificates.hs:110-115`, cardano-ledger-dataset f8ee225f). */
  def delegStateBack(d: DState[ConwayAccounts]): Written[S.DelegState] =
    d.accounts.states.toList
      .traverse { (c, a) =>
        (
          credentialBack(c),
          a.pool.traverse(p => identifier(p.bytes)),
          a.drep.traverse(drepBack)
        ).mapN((cred, pool, dr) => (cred, Coin.value(a.balance.toCoin), pool, dr))
      }
      .map(rows =>
        S.DelegState(
          rows.flatMap((c, _, _, dr) => dr.map(c -> _)).toMap,
          rows.flatMap((c, _, p, _) => p.map(c -> _)).toMap,
          rows.map((c, b, _, _) => c -> b).toMap
        )
      )

  /** `writeP` (`Certificates.hs:105-108`, cardano-ledger-dataset f8ee225f). */
  def poolStateBack(p: PState): Written[S.PoolState] =
    (
      p.stakePools.toList.traverse((k, v) => (identifier(k.bytes), poolStateBack(v)).tupled),
      p.future.toList.traverse((k, v) => (identifier(k.bytes), poolParamsBack(v)).tupled),
      p.retiring.toList.traverse((k, e) => identifier(k.bytes).map(_ -> e.toBigInt))
    ).mapN((pools, future, retiring) => S.PoolState(pools.toMap, future.toMap, retiring.toMap))

  private val Modulus = BigInt(1) << 64

  /** The governance part of `writeCS` (`Certificates.hs:117-124`, cardano-ledger-dataset f8ee225f):
    * each DRep's expiry with the dormant epochs added in `Word64` arithmetic (`binOpEpochNo (+)`),
    * and each committee member's hot key, none when it resigned.
    */
  def govCertStateBack(v: VState): Written[S.GovCertState] =
    val dormant = v.numDormantEpochs.toBigInt
    (
      v.dreps.toList.traverse((c, d) =>
        credentialBack(c).map(_ -> (d.expiry.toBigInt + dormant).mod(Modulus))
      ),
      v.committeeState.creds.toList.traverse((cold, auth) =>
        (
          credentialBack(cold),
          auth match
            case CommitteeAuthorization.CommitteeHotCredential(h)  => credentialBack(h).map(Some(_))
            case CommitteeAuthorization.CommitteeMemberResigned(_) => Right(None)
        ).tupled
      )
    ).mapN((ds, hot) => S.GovCertState(ds.toMap, hot.toMap))

  /** `writeCS` (`Certificates.hs:117-124`, cardano-ledger-dataset f8ee225f). */
  def certStateBack(c: ConwayCertState): Written[S.CertState] =
    (delegStateBack(c.dState), poolStateBack(c.pState), govCertStateBack(c.vState))
      .mapN(S.CertState.apply)

  // ---- environment and certificates

  /** The committee of the environment (`Certificates.hs:150`, cardano-ledger-dataset f8ee225f): its
    * cold credentials, each until epoch 10, with the threshold 1/2.
    */
  def committee(cold: Set[S.Credential]): Realised[Committee] =
    cold.toList
      .traverse(c =>
        credential[xyz.kd5ujc.scarab.ledger.state.ColdCommittee](c)
          .map(cc => Convert.back(cc) -> BigInt(10))
      )
      .map(members => Committee(members.toMap, Rational(1, 2)))

  /** `certificate` (`Certificates.hs:47-63`, cardano-ledger-dataset f8ee225f). */
  def certificate(c: S.Certificate): Realised[ConwayTxCert] = c match
    case S.Certificate.Reg(cred, d) =>
      credential[Staking](cred).map(sc =>
        ConwayTxCert.ConwayTxCertDeleg(
          ConwayDelegCert.ConwayRegCert(sc, Option.when(d != 0)(Coin(d)))
        )
      )
    case S.Certificate.Dereg(cred, d) =>
      credential[Staking](cred).map(sc =>
        ConwayTxCert.ConwayTxCertDeleg(ConwayDelegCert.ConwayUnRegCert(sc, d.map(Coin(_))))
      )
    case S.Certificate.Delegate(cred, vote, pool, d) =>
      for
        sc <- credential[Staking](cred)
        p <- pool.traverse(keyHash[StakePool])
        v <- vote.traverse(drep)
        delegatee <- Delegatee.mkDelegatee(p, v).toRight(Unsupported.NoDelegatee)
      yield ConwayTxCert.ConwayTxCertDeleg(
        if d == 0 then ConwayDelegCert.ConwayDelegCert(sc, delegatee)
        else ConwayDelegCert.ConwayRegDelegCert(sc, delegatee, Coin(d))
      )
    case S.Certificate.Regpool(id, params) =>
      poolParams(id, params).map(p => ConwayTxCert.ConwayTxCertPool(PoolCert.RegPool(p)))
    case S.Certificate.Retirepool(id, e) =>
      (keyHash[StakePool](id), epoch(e)).mapN((p, ep) =>
        ConwayTxCert.ConwayTxCertPool(PoolCert.RetirePool(p, ep))
      )
    case S.Certificate.Regdrep(cred, d, a) =>
      for
        _ <- Either.cond(a == FixtureAnchor, (), Unsupported.DRepAnchor(a))
        dc <- credential[DRepRole](cred)
      yield ConwayTxCert.ConwayTxCertGov(
        if d == 0 then ConwayGovCert.ConwayUpdateDRep(dc, None)
        else ConwayGovCert.ConwayRegDRep(dc, Coin(d), None)
      )
    case S.Certificate.Deregdrep(cred, d) =>
      credential[DRepRole](cred).map(dc =>
        ConwayTxCert.ConwayTxCertGov(ConwayGovCert.ConwayUnRegDRep(dc, Coin(d)))
      )
    case S.Certificate.Ccreghot(cold, None) =>
      credential[xyz.kd5ujc.scarab.ledger.state.ColdCommittee](cold).map(c =>
        ConwayTxCert.ConwayTxCertGov(ConwayGovCert.ConwayResignCommitteeColdKey(c, None))
      )
    case S.Certificate.Ccreghot(cold, Some(hot)) =>
      (
        credential[xyz.kd5ujc.scarab.ledger.state.ColdCommittee](cold),
        credential[xyz.kd5ujc.scarab.ledger.state.HotCommittee](hot)
      ).mapN((c, h) => ConwayTxCert.ConwayTxCertGov(ConwayGovCert.ConwayAuthCommitteeHotKey(c, h)))
