// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.rules

import cats.Show
import cats.derived.*
import scala.annotation.tailrec
import cats.syntax.all.*
import io.circe.Json
import xyz.kd5ujc.scarab.codec.{Bytes, DomainError}
import xyz.kd5ujc.scarab.ledger as node
import xyz.kd5ujc.scarab.ledger.{
  ConfigError,
  ConfigProblem,
  GenesisFieldError,
  GenesisFile,
  GenesisPoolFields,
  GenesisState,
  Ptr
}
import xyz.kd5ujc.scarab.ledger.GenesisState.{FundAddress, InjectionData, InjectionSource}
import xyz.kd5ujc.scarab.ledger.byron.ByronOut
import xyz.kd5ujc.scarab.ledger.era.{CostModels, PParams, THKD}
import xyz.kd5ujc.scarab.ledger.json.{FromJson, JsonKind}
import xyz.kd5ujc.scarab.ledger.state.*
import xyz.kd5ujc.scarab.protocol.{Era, ReferenceBuild, StateLayout}

/** Why the ledger state of a chain whose first era is Shelley-based cannot be made from its
  * genesis. Each case is a refusal of the reference's own construction (cardano-ledger f649f975):
  * the injections throw `InjectionNotAllowedOnMainnet` (`Shelley/Transition.hs:252`), a staking
  * injection to a pool that is not registered is its `delegationInvariantMsg` error
  * (`Shelley/Transition.hs:298`, `Conway/Transition.hs:217`) and an initial fund already in the
  * UTxO set its `mergeUtxoNoOverlap` error (`Shelley/Transition.hs:700-710`).
  */
enum GenesisStartError extends DomainError derives Show:
  /** A value of the genesis does not fit its type in the state (a hash of another length, a compact
    * coin outside the unsigned 64-bit range).
    */
  case Vocab(cause: VocabError)

  /** The translation of the state into a later era refused (`TranslateEra`). */
  case Translation(cause: TickFailure)

  /** `InjectionNotAllowedOnMainnet`: a chain on mainnet does not start in a Shelley-based era. */
  case InjectionNotAllowedOnMainnet

  case ConflictingSources(name: String)
  case UnsupportedFile(name: String, segments: Vector[String], hash: Hash32)

  /** `delegationInvariantMsg`: the staking injection delegates to a pool it does not register. */
  case DelegationToUnregisteredPool(staking: KeyHash[Staking], pool: KeyHash[StakePool])

  /** `mergeUtxoNoOverlap`: an initial fund's pseudo input is already in the UTxO set. */
  case InitialFundInUtxo(input: node.TxIn)

  /** The era the chain starts in is not reached by the translations from Shelley. */
  case UnreachableEra(era: Era)

  /** A parameter of the genesis does not fit the era's type (Dijkstra's cost models,
    * [[xyz.kd5ujc.scarab.ledger.era.PParamsError]]).
    */
  case Parameters(cause: xyz.kd5ujc.scarab.ledger.era.PParamsError)

  /** A part of the Dijkstra era this build does not implement yet. */
  case NotYet(part: xyz.kd5ujc.scarab.protocol.DijkstraNotYet)

  /** The set snapshot's Leios committee could not be selected from the seeded mark
    * ([[LeiosCommitteeSelection.ofMark]]); a state the reference cannot hold.
    */
  case LeiosCommittee(cause: LeiosCommitteeError)

object GenesisStartError:
  private given Show[node.TxIn] = Show.fromToString
  private given Show[Era] = Show.fromToString
  private given Show[xyz.kd5ujc.scarab.protocol.DijkstraNotYet] = Show.fromToString
  private given Show[LeiosCommitteeError] = Show.fromToString
  private given Show[xyz.kd5ujc.scarab.ledger.era.PParamsError] = Show.fromToString

/** What the genesis files inject into the state of the era a chain starts in: the
  * `TransitionConfig` data of the reference that is only for test networks (`tcInitialFundsL`,
  * `tcInitialStakingL`, Conway's `tcInitialDRepsL` and `tcDelegsL`). Parsed legacy and extra
  * sources remain separate until `resolveInjectionSource` at the native transition boundary
  * (`Shelley/Transition.hs:496-517`). An embedded `ListMap` retains the JSON key order from aeson's
  * key map (`Data/ListMap.hs:109-125`), including distinct spellings that decode to the same
  * address. Parsing validates unused sources too; it does not construct outputs.
  *
  * @param mainnet
  *   the Shelley genesis `networkId` is `Mainnet` (`tcNetworkIDG`)
  * @param initialFunds
  *   the ordered `ListMap Addr Coin`; outputs are constructed only during guarded injection
  * @param stakePools
  *   `staking.pools` / `stakePools`, each with the voting key the build reads ([[GenesisPool]])
  * @param stakeCredentials
  *   `staking.stake` / `stakeCredentials`: each staking key with the pool it delegates to
  * @param initialDReps
  *   the Conway genesis `initialDReps`, whose JSON never holds delegators (`DRep.hs:213-221`)
  * @param delegs
  *   the Conway genesis `delegs`
  * @param costModels
  *   the Alonzo genesis `extraConfig.costModels`, by language index
  *   ([[node.ProtocolParams.injectedCostModels]])
  */
/** A stake pool of the genesis: its parameters as the 11.1 `StakePoolParams` holds them, and the
  * voting key the Leios build's `StakePoolParams` adds (`sppBlsKey`, cardano-ledger 9df9f98c
  * `State/StakePool.hs:479`, read as `.:? "blsKey" .!= SNothing`, `:604-619`).
  */
final case class GenesisPool(params: node.PoolParams, blsKey: PoolParamsBlsKey)

final case class GenesisInjections(
    mainnet: Boolean,
    initialFunds: InjectionSource[(FundAddress, Coin)],
    stakePools: InjectionSource[(KeyHash[StakePool], GenesisPool)],
    stakeCredentials: InjectionSource[(KeyHash[Staking], KeyHash[StakePool])],
    initialDReps: InjectionSource[(Credential[DRepRole], DRepState)],
    delegs: InjectionSource[(Credential[Staking], Delegatee)],
    costModels: Map[Int, Vector[BigInt]]
)

object GenesisInjections:
  /** An initial fund's `Coin`, whose `FromJSON` is `Integer` 's (`Coin.hs:93-101`, cardano-ledger
    * f649f975), without compaction or string coercion, read as the build's aeson reads it
    * ([[FromJson.integer]]), in the legacy map (`sgInitialFunds`, `Shelley/Genesis.hs:321`) and in
    * the embedded injection (`secInitialFunds :: InjectionData Addr Coin`, `:214-215, 833-847`); a
    * refusal is at the field's path, as [[node.GenesisSchema]] gives it.
    */
  private def coin(at: Vector[String])(j: Json)(using ReferenceBuild): Either[ConfigError, Coin] =
    FromJson
      .integer(j)
      .bimap(
        e =>
          ConfigError(
            ConfigProblem.GenesisField(GenesisFile.Shelley, at, GenesisFieldError.Number(e))
          ),
        Coin(_)
      )

  private def vocab[A](e: Either[VocabError, A]): Either[ConfigError, A] =
    e.leftMap(v => ConfigError(ConfigProblem.GenesisStart(GenesisStartError.Vocab(v))))

  private def field(context: String, name: String)(e: io.circe.DecodingFailure): ConfigError =
    ConfigError(ConfigProblem.JsonField(context, name, e))

  /** `Delegatee` from its JSON (`Conway/TxCert.hs:398-406`): a `poolId`, a `dRep`, or both. */
  private def delegatee(j: Json): Either[ConfigError, Delegatee] =
    val c = j.hcursor
    for
      poolId <- c
        .downField("poolId")
        .as[Option[String]]
        .leftMap(field("genesis delegation", "poolId"))
      dRep <- c.downField("dRep").as[Option[String]].leftMap(field("genesis delegation", "dRep"))
      pool <- poolId.traverse(h =>
        GenesisState.hex28(h).flatMap(b => vocab(KeyHash.fromBytes[StakePool](b)))
      )
      drep <- dRep.traverse(d => GenesisState.drep(d).flatMap(n => vocab(Convert.drep(n))))
      result <- (pool, drep) match
        case (Some(p), None)    => Right(Delegatee.Stake(p))
        case (None, Some(d))    => Right(Delegatee.Vote(d))
        case (Some(p), Some(d)) => Right(Delegatee.StakeVote(p, d))
        case (None, None) =>
          Left(ConfigError(ConfigProblem.MissingField("genesis delegation", "dRep")))
    yield result

  /** `DRepState` from its JSON (`DRep.hs:213-221`, the same at cardano-ledger f649f975, 29a7d656
    * and 9df9f98c), at the path `at` of the Conway genesis: an object whose `expiry`, an `EpochNo`
    * (cardano-base c1e1ed8d `cardano-slotting/src/Cardano/Slotting/Slot.hs:135-138`), and
    * `deposit`, a `CompactForm Coin` (`Coin.hs:148-150`, cardano-ledger f649f975), are both
    * `Word64` newtypes, read by `parseBoundedIntegral` ([[FromJson.word64]]: any notation of a
    * whole number in `0 .. 2^64 - 1`, on aeson's machine-width exponent, under every build); then
    * the anchor, and no delegators.
    */
  private def drepState(at: Vector[String])(j: Json): Either[ConfigError, DRepState] =
    def refused(path: Vector[String])(cause: GenesisFieldError) =
      ConfigError(ConfigProblem.GenesisField(GenesisFile.Conway, path, cause))
    def word(c: io.circe.HCursor, name: String) =
      c.downField(name)
        .focus
        .toRight(GenesisFieldError.Missing)
        .flatMap(FromJson.word64(_).leftMap(GenesisFieldError.Number(_)))
        .leftMap(refused(at :+ name))
    for
      c <- j.asObject
        .map(_ => j.hcursor)
        .toRight(refused(at)(GenesisFieldError.Kind(JsonKind.Object, JsonKind.of(j))))
      expiry <- word(c, "expiry")
      anchor <- c.downField("anchor").focus.filterNot(_.isNull).traverse { a =>
        (
          GenesisState.get[String](a.hcursor, "url"),
          GenesisState
            .get[String](a.hcursor, "dataHash")
            .flatMap(h => Bytes.fromHex(h).leftMap(e => ConfigError(ConfigProblem.Hex(e))))
            // a `SafeHash AnchorData`, of 32 bytes (`BaseTypes.hs:1013-1017`, cardano-ledger f649f975)
            .flatMap(h => vocab(Hash32.fromBytes(h)).map(_.bytes))
        ).mapN(node.Anchor(_, _))
      }
      deposit <- word(c, "deposit")
    yield DRepState(
      EpochNo.fromUnsigned(expiry.bits),
      anchor,
      CompactCoin.fromUnsigned(deposit.bits),
      Sorted.emptySet[Credential[Staking]]
    )

  /** The key of a DRep credential as the genesis writes it (`keyHash-` or `scriptHash-` and the
    * hash), for the path of a refusal.
    */
  private def drepKeyText(key: Credential[DRepRole]): String = key match
    case Credential.KeyHashObj(h)    => s"keyHash-${h.bytes.hex}"
    case Credential.ScriptHashObj(h) => s"scriptHash-${h.bytes.hex}"

  /** The injections of the Shelley genesis file, and the network they are refused on. */
  final case class OfShelley(
      mainnet: Boolean,
      initialFunds: InjectionSource[(FundAddress, Coin)],
      stakePools: InjectionSource[(KeyHash[StakePool], GenesisPool)],
      stakeCredentials: InjectionSource[(KeyHash[Staking], KeyHash[StakePool])]
  )

  /** The injections of the Conway genesis file. */
  final case class OfConway(
      initialDReps: InjectionSource[(Credential[DRepRole], DRepState)],
      delegs: InjectionSource[(Credential[Staking], Delegatee)]
  )

  /** The injections of the files, the cost models those of the Alonzo genesis file
    * ([[node.ProtocolParams.injectedCostModels]]).
    */
  def of(
      shelley: OfShelley,
      costModels: Map[Int, Vector[BigInt]],
      conway: OfConway
  ): GenesisInjections =
    GenesisInjections(
      shelley.mainnet,
      shelley.initialFunds,
      shelley.stakePools,
      shelley.stakeCredentials,
      conway.initialDReps,
      conway.delegs,
      costModels
    )

  /** Parse every supplied source before era selection, including sources a Byron start ignores,
    * file by file in the reference's order ([[shelley]], the Alonzo cost models, [[conway]]).
    */
  def read(layout: StateLayout)(files: GenesisState.Files)(using
      ReferenceBuild
  ): Either[ConfigError, GenesisInjections] =
    for
      fromShelley <- shelley(layout)(files.shelley)
      costModels <- node.ProtocolParams.injectedCostModels(files.alonzo)
      fromConway <- conway(files.conway)
    yield of(fromShelley, costModels, fromConway)

  private def poolKey(k: String): Either[ConfigError, KeyHash[StakePool]] =
    GenesisState.hex28(k).flatMap(b => vocab(KeyHash.fromBytes[StakePool](b)))

  /** The Shelley genesis file's sources. Legacy and extra objects retain the native parse order
    * (`Shelley/Genesis.hs:511-513,526-531`, cardano-ledger f649f975); resolving conflicting sources
    * is a later transition operation. The pools are read as the build of `layout` reads them
    * ([[GenesisPoolFields.blsKey]]).
    */
  def shelley(layout: StateLayout)(json: Json)(using
      ReferenceBuild
  ): Either[ConfigError, OfShelley] =
    def stakeKey(k: String) =
      GenesisState.hex28(k).flatMap(b => vocab(KeyHash.fromBytes[Staking](b)))
    def poolValue(key: KeyHash[StakePool], j: Json) =
      (GenesisState.pool(key.bytes.hex, j).map(_._2), GenesisPoolFields.blsKey(layout, j))
        .mapN(GenesisPool(_, _))
    def fundValue(at: Vector[String])(key: FundAddress, j: Json) =
      coin(at :+ key.canonicalBytes.hex)(j)
    def stakeValue(key: KeyHash[Staking], j: Json) =
      val _ = key
      j.as[String].leftMap(field("genesis injection", "stakeCredentials")).flatMap(poolKey)
    val s = json.hcursor
    for
      network <- GenesisState.networkId(s)
      funds <- GenesisState.entries(
        s.downField("initialFunds"),
        "initialFunds",
        GenesisState.address,
        fundValue(Vector("initialFunds"))
      )
      staking <- GenesisState.optionalObject(s.downField("staking"), "staking")
      stakingCursor = Json.fromJsonObject(staking.getOrElse(io.circe.JsonObject.empty)).hcursor
      poolEntries <- GenesisState.entries(
        stakingCursor.downField("pools"),
        "pools",
        poolKey,
        poolValue,
        optional = staking.isEmpty
      )
      stake <- GenesisState.entries(
        stakingCursor.downField("stake"),
        "stake",
        stakeKey,
        stakeValue,
        optional = staking.isEmpty
      )
      extra <- GenesisState.optionalObject(s.downField("extraConfig"), "extraConfig")
      fundsExtra <- GenesisState.injection(
        extra,
        "initialFunds",
        GenesisState.address,
        fundValue(Vector("extraConfig", "initialFunds", "data"))
      )
      poolsExtra <- GenesisState.injection(extra, "stakePools", poolKey, poolValue)
      stakeExtra <- GenesisState.injection(extra, "stakeCredentials", stakeKey, stakeValue)
    yield OfShelley(
      network == Network.Mainnet,
      InjectionSource(funds, fundsExtra),
      InjectionSource(poolEntries, poolsExtra),
      InjectionSource(stake, stakeExtra)
    )

  /** The Conway genesis file's sources, in the native parse order (`Conway/Genesis.hs:156-164`,
    * cardano-ledger f649f975).
    */
  def conway(json: Json): Either[ConfigError, OfConway] =
    def drepValue(at: Vector[String])(key: Credential[DRepRole], j: Json) =
      drepState(at :+ drepKeyText(key))(j)
    def delegValue(key: Credential[Staking], j: Json) =
      val _ = key
      delegatee(j)
    def drepKey(k: String) =
      GenesisState.credential(k).flatMap(n => vocab(Convert.credential[DRepRole](n)))
    def delegKey(k: String) =
      GenesisState.credential(k).flatMap(n => vocab(Convert.credential[Staking](n)))
    val c = json.hcursor
    for
      delegs <- GenesisState.entries(
        c.downField("delegs"),
        "delegs",
        delegKey,
        delegValue,
        optional = true
      )
      dreps <- GenesisState.entries(
        c.downField("initialDReps"),
        "initialDReps",
        drepKey,
        drepValue(Vector("initialDReps")),
        optional = true
      )
      extra <- GenesisState.optionalObject(c.downField("extraConfig"), "extraConfig")
      delegsExtra <- GenesisState.injection(extra, "delegs", delegKey, delegValue)
      drepsExtra <- GenesisState.injection(
        extra,
        "initialDReps",
        drepKey,
        drepValue(Vector("extraConfig", "initialDReps", "data"))
      )
    yield OfConway(InjectionSource(dreps, drepsExtra), InjectionSource(delegs, delegsExtra))

/** The ledger state of a chain whose first era is Shelley-based, made from the genesis as the
  * reference makes it (ouroboros-consensus 82ecba32, `mkInitExtLedgerStateCardano`,
  * `Cardano/Node.hs:933-986`):
  *
  *   1. the Byron ledger of the genesis (`initExtLedgerStateByron`: the Byron genesis UTxO, the
  *      AVVM balances at their redeem addresses and the non-AVVM ones);
  *   1. the hard forks scheduled at the first slot, executed at once (`injectInitialExtLedgerState`
  *      and its `extendToSlot (SlotNo 0)`, `HardFork/Combinator/Embed/Nary.hs:272-328`): Byron to
  *      Shelley (`translateLedgerStateByronToShelleyWrapper`, `CanHardFork.hs:336-366`, here
  *      [[Handover.toShelley]]) and each later era's translation ([[Translate.next]]) up to the era
  *      the chain starts in;
  *   1. the injection of that era (`perEraInjections`, `L.injectIntoTestState` of the era,
  *      [[inject]]).
  *
  * A chain that starts in Byron has no injection (the injection of the Byron era is the identity),
  * and its Shelley state is made when it crosses into Shelley ([[Handover]]).
  */
object GenesisStart:
  private val certIxRange = BigInt(65536)

  /** The new-epoch state of `era` at the start of the chain.
    *
    * @param context
    *   what the Shelley genesis gives the Byron to Shelley translation
    *   (`toFromByronTranslationContext`)
    * @param byronUtxo
    *   the UTxO of the Byron genesis
    */
  def ledger(
      globals: Globals,
      context: FromByron,
      byronUtxo: Map[node.TxIn, ByronOut],
      era: Era,
      injections: GenesisInjections
  ): Either[GenesisStartError, EraNes] =
    for
      epoch <- EpochNo.fromBigInt(globals.ledger.firstEpoch).leftMap(GenesisStartError.Vocab(_))
      // the genesis is built in the build's layout; the 11.2 build's start is seeded by its
      // consensus (`InitialStakeSnapshots`)
      shelley <- Handover
        .toShelley(context, epoch, byronUtxo, StateLayout.of(globals.ledger.referenceBuild))
        .leftMap(GenesisStartError.Translation(_))
      translated <- translateTo(globals, era, EraNes.InEra(ShelleyBasedEra.SShelley, shelley))
      injected <- translated match
        case i: EraNes.InEra[e] =>
          inject[e](globals, injections, i.nes)(using i.era).map(EraNes.InEra(i.era, _))
    yield injected

  /** The translations from the state `from` up to `era` (each `translateLedgerStateWith`). */
  def translateTo(globals: Globals, era: Era, from: EraNes): Either[GenesisStartError, EraNes] =
    @tailrec def go(e: EraNes): Either[GenesisStartError, EraNes] =
      if e.toEra == era then Right(e)
      else
        Translate.next(globals, e) match
          case Left(failure)     => Left(GenesisStartError.Translation(failure))
          case Right(None)       => Left(GenesisStartError.UnreachableEra(era))
          case Right(Some(next)) => go(next)
    go(from)

  /** `injectIntoTestState` of the era (`Shelley/Transition.hs:325`, `Allegra/Transition.hs:25`,
    * `Mary/Transition.hs:26`, `Alonzo/Transition.hs:36-37`, `Babbage/Transition.hs:26-30`,
    * `Conway/Transition.hs:130-132`): `shelleyRegisterInitialFundsThenStaking`
    * (`Shelley/Transition.hs:306-314`) before Conway and `conwayRegisterInitialFundsThenStaking`
    * (`Conway/Transition.hs:157-171`) in it, which also injects the DReps and the vote delegations.
    * From Alonzo the current parameters' cost models are first overridden by the Alonzo genesis
    * ones ([[alonzoInjectCostModels]]).
    */
  def inject[E <: EraTag](globals: Globals, injections: GenesisInjections, nes: NewEpochState[E])(
      using era: ShelleyBasedEra[E]
  ): Either[GenesisStartError, NewEpochState[E]] =
    for
      // Conway resolves its governance sources before the Shelley funds/staking guard
      // (Conway/Transition.hs:166-171); Shelley resolves pools/stake after it (252-260).
      drepsSource <- era match
        case ShelleyBasedEra.SConway | ShelleyBasedEra.SDijkstra =>
          resolve("initialDReps", injections.initialDReps)
        case _ => Right(InjectionData.NoInjection)
      delegsSource <- era match
        case ShelleyBasedEra.SConway | ShelleyBasedEra.SDijkstra =>
          resolve("delegs", injections.delegs)
        case _ => Right(InjectionData.NoInjection)
      _ <- Either.cond(!injections.mainnet, (), GenesisStartError.InjectionNotAllowedOnMainnet)
      poolsSource <- resolve("stakePools", injections.stakePools)
      stakeSource <- resolve("stakeCredentials", injections.stakeCredentials)
      injected <- alonzoInjectCostModels(injections, nes)
      funded <- registerInitialFunds(injections, injected)
      pools <- embedded("stakePools", poolsSource)
      pooled <- injectStakePools(pools, funded)
      stake <- embedded("stakeCredentials", stakeSource)
      staked <- (era match
        case ShelleyBasedEra.SConway =>
          conwayStaked[Conway](stake, pooled, drepsSource, delegsSource)
        case ShelleyBasedEra.SDijkstra =>
          conwayStaked[Dijkstra](stake, pooled, drepsSource, delegsSource)
        case ShelleyBasedEra.SShelley | ShelleyBasedEra.SAllegra | ShelleyBasedEra.SMary |
            ShelleyBasedEra.SAlonzo | ShelleyBasedEra.SBabbage =>
          shelleyStakeCredentials[E](stake, pooled)
      ): Either[GenesisStartError, NewEpochState[E]]
      reset <- resetStakeDistribution(staked)
      seated <- (era match
        case ShelleyBasedEra.SDijkstra => seatInitialLeiosCommittee(globals, reset)
        case ShelleyBasedEra.SShelley | ShelleyBasedEra.SAllegra | ShelleyBasedEra.SMary |
            ShelleyBasedEra.SAlonzo | ShelleyBasedEra.SBabbage | ShelleyBasedEra.SConway =>
          Right(reset)
      ): Either[GenesisStartError, NewEpochState[E]]
    yield seated

  /** `conwayRegisterInitialFundsThenStaking` 's staking (`Conway/Transition.hs:157-171`): the stake
    * credentials, then the genesis DReps and delegations; Dijkstra's injection runs it as Conway's
    * (cardano-ledger 9df9f98c `Dijkstra/Transition.hs:59-62`).
    */
  private def conwayStaked[E <: EraTag](
      stake: Vector[(KeyHash[Staking], KeyHash[StakePool])],
      pooled: NewEpochState[E],
      drepsSource: InjectionData[(Credential[DRepRole], DRepState)],
      delegsSource: InjectionData[(Credential[Staking], Delegatee)]
  )(using
      ShelleyBasedEra[E],
      CertState[E] =:= ConwayCertState
  ): Either[GenesisStartError, NewEpochState[E]] =
    for
      registered <- conwayStakeCredentials(stake, pooled)
      dreps <- embedded("initialDReps", drepsSource)
      delegs <- embedded("delegs", delegsSource)
    yield injectDRepsThenDelegs(dreps, delegs, registered)

  /** Dijkstra's `injectIntoTestState` after Conway's (cardano-ledger 9df9f98c
    * `Dijkstra/Transition.hs:59-62, 80-101`): the VRF key hashes counted again for the pools the
    * genesis registered without POOL (`populateVRFKeyHashes`), and their BLS key hashes collected
    * again (`populateBlsKeyHashes . populateVRFKeyHashes`, `Dijkstra/Transition.hs:58-63` at
    * cardano-ledger 2db03976), and the Leios committee seated on the initial snapshots
    * (`seatInitialLeiosCommittee`): the mark taken again at the state's epoch with the parameters'
    * committee size and the key age the KES constants give, which selects its committee, and the
    * set and go snapshots seeded from it. The state is of the Leios layout; a Dijkstra state of the
    * 11.1 layout is not held.
    */
  private def seatInitialLeiosCommittee(
      globals: Globals,
      nes: NewEpochState[Dijkstra]
  ): Either[GenesisStartError, NewEpochState[Dijkstra]] =
    given ShelleyBasedEra[Dijkstra] = ShelleyBasedEra.SDijkstra
    val ls = nes.es.ls
    // the counts recomputed from nothing, as 9df9f98c's `populateVRFKeyHashes` does
    // (`State/CertState.hs:528-538`), the Leios build's (the only build with Dijkstra)
    val counted = EraLedger.withPState(
      ls,
      PState.populateBlsKeyHashes(Translate.populateVRFKeyHashes(EraLedger.pState(ls)))
    )
    val snapshots = nes.es.snapshots
    snapshots.layout match
      case SnapShots.Layout.Node11_1 | SnapShots.Layout.Node11_2(_) =>
        Left(GenesisStartError.NotYet(xyz.kd5ujc.scarab.protocol.DijkstraNotYet.LedgerState))
      case layout: SnapShots.CommitteeLayout =>
        for
          age <- globals.maxKeyAgeEpochs.leftMap(GenesisStartError.Vocab(_))
          size <- LeiosCommitteeSize
            .fromBigInt(EraLedger.curPParams(ls.utxo.gov).leiosCommitteeSize)
            .leftMap(GenesisStartError.LeiosCommittee(_))
          mark = layout.having(
            nes.epoch,
            BigInt(size.toInt),
            BigInt(age.toLong),
            LeiosCommittee.empty
          )
          committee <- LeiosCommitteeSelection
            .ofMark(snapshots.mark, mark)
            .leftMap(GenesisStartError.LeiosCommittee(_))
        yield nes.copy(es =
          nes.es.copy(
            ls = counted,
            snapshots = snapshots.copy(
              set = snapshots.mark,
              go = snapshots.mark,
              layout = mark.seating(committee)
            )
          )
        )

  /** Source selection is distinct from consumption (`Shelley/Transition.hs:496-517`). */
  private def resolve[A](
      name: String,
      source: InjectionSource[A]
  ): Either[GenesisStartError, InjectionData[A]] =
    source.extra match
      case InjectionData.NoInjection      => Right(InjectionData.Embedded(source.legacy))
      case extra if source.legacy.isEmpty => Right(extra)
      case _                              => Left(GenesisStartError.ConflictingSources(name))

  /** File consumption remains the separately tracked hash-checked reader; a selected file must
    * never become an empty embedded source.
    */
  private def embedded[A](
      name: String,
      source: InjectionData[A]
  ): Either[GenesisStartError, Vector[A]] =
    source match
      case InjectionData.NoInjection       => Right(Vector.empty)
      case InjectionData.Embedded(entries) => Right(entries)
      case InjectionData.FromFile(segments, hash) =>
        Left(GenesisStartError.UnsupportedFile(name, segments, hash))

  /** `alonzoInjectCostModels` (`Alonzo/Transition.hs:47-66`, applied by the Alonzo, Babbage and
    * Conway injections): the injected cost models override the current parameters' models of the
    * same language (`updateCostModels`); the previous parameters keep the translated ones. Before
    * Alonzo there is nothing to override.
    */
  def alonzoInjectCostModels[E <: EraTag](injections: GenesisInjections, nes: NewEpochState[E])(
      using era: ShelleyBasedEra[E]
  ): Either[GenesisStartError, NewEpochState[E]] =
    if injections.costModels.isEmpty then Right(nes)
    else
      val ls = nes.es.ls
      val gov = ls.utxo.gov
      def withGov(next: GovState[E]): NewEpochState[E] =
        withLedger(nes, ls.copy[E](utxo = ls.utxo.copy[E](gov = next)))
      def updateShelley(g: ShelleyGovState): ShelleyGovState =
        g.copy(curPParams =
          g.curPParams.copy(costModels = g.curPParams.costModels ++ injections.costModels)
        )
      era match
        case ShelleyBasedEra.SShelley | ShelleyBasedEra.SAllegra | ShelleyBasedEra.SMary =>
          Right(nes)
        case ShelleyBasedEra.SAlonzo  => Right(withGov(updateShelley(gov)))
        case ShelleyBasedEra.SBabbage => Right(withGov(updateShelley(gov)))
        case ShelleyBasedEra.SConway =>
          Right(
            withGov(
              gov.copy(curPParams =
                gov.curPParams.copy(costModels = gov.curPParams.costModels ++ injections.costModels)
              )
            )
          )
        // `instance AlonzoEraTransition DijkstraEra` (9df9f98c `Dijkstra/Transition.hs:70`)
        case ShelleyBasedEra.SDijkstra =>
          // Dijkstra's record: its own cost models, `updateCostModels` over them
          val pp = gov.cgsCurPParams.hkd
          CostModels
            .from(pp.costModels.unTHKD.models ++ injections.costModels)
            .leftMap(GenesisStartError.Parameters(_))
            .map(models =>
              withGov(
                gov.copy(cgsCurPParams = PParams[Dijkstra](pp.copy(costModels = THKD(models))))
              )
            )

  private def withLedger[E <: EraTag](nes: NewEpochState[E], ls: LedgerState[E]): NewEpochState[E] =
    nes.copy(es = nes.es.copy(ls = ls))

  /** `registerInitialFunds` (`Shelley/Transition.hs:634-710`): the funds are added to the UTxO set,
    * the reserves give up their total, and the instant stake is made again over the whole set.
    */
  def registerInitialFunds[E <: EraTag](
      injections: GenesisInjections,
      nes: NewEpochState[E]
  )(using era: ShelleyBasedEra[E]): Either[GenesisStartError, NewEpochState[E]] =
    def withStake[A <: EraTag](
        nesA: NewEpochState[A],
        next: node.Utxo,
        reserves: Coin,
        stake: InstantStake[A]
    ): NewEpochState[A] =
      val lsA = nesA.es.ls
      val utxoState = lsA.utxo.copy[A](utxo = UtxoTables(next), instantStake = stake)
      val updated = withLedger(nesA, lsA.copy[A](utxo = utxoState))
      updated.copy(es =
        updated.es.copy(chainAccount = updated.es.chainAccount.copy(reserves = reserves))
      )
    val ls = nes.es.ls
    val utxo = ls.utxo.utxo.utxo
    for
      _ <- Either.cond(!injections.mainnet, (), GenesisStartError.InjectionNotAllowedOnMainnet)
      source <- resolve("initialFunds", injections.initialFunds)
      entries <- embedded("initialFunds", source)
      folded <- entries.foldLeftM((Map.empty[node.TxIn, node.TxOut], Coin(0))) {
        case ((entries, total), (address, amount)) =>
          GenesisState.initialOutput(address, amount).leftMap(GenesisStartError.Vocab(_)).map {
            case (input, output) =>
              (entries.updated(input, output), Coin(total.value + amount.value))
          }
      }
      (funds, total) = folded
      _ <- funds
        .collectFirst { case (in, _) if utxo.contains(in) => in }
        .toLeft(())
        .leftMap(GenesisStartError.InitialFundInUtxo(_))
      next = utxo ++ funds
      reserves = Coin(nes.es.chainAccount.reserves.value - total.value)
      outputs = next.valuesIterator.toVector
      updated <- (era match
        case ShelleyBasedEra.SShelley =>
          ShelleyInstantStakeOps
            .update(Empty.instantStake[Shelley], outputs, Nil)
            .map(withStake(nes, next, reserves, _))
        case ShelleyBasedEra.SAllegra =>
          ShelleyInstantStakeOps
            .update(Empty.instantStake[Allegra], outputs, Nil)
            .map(withStake(nes, next, reserves, _))
        case ShelleyBasedEra.SMary =>
          ShelleyInstantStakeOps
            .update(Empty.instantStake[Mary], outputs, Nil)
            .map(withStake(nes, next, reserves, _))
        case ShelleyBasedEra.SAlonzo =>
          ShelleyInstantStakeOps
            .update(Empty.instantStake[Alonzo], outputs, Nil)
            .map(withStake(nes, next, reserves, _))
        case ShelleyBasedEra.SBabbage =>
          ShelleyInstantStakeOps
            .update(Empty.instantStake[Babbage], outputs, Nil)
            .map(withStake(nes, next, reserves, _))
        case ShelleyBasedEra.SConway =>
          InstantStakeOps
            .update(Empty.instantStake[Conway], outputs, Nil)
            .map(withStake(nes, next, reserves, _))
        case ShelleyBasedEra.SDijkstra =>
          InstantStakeOps
            .update(Empty.instantStake[Dijkstra], outputs, Nil)
            .map(withStake(nes, next, reserves, _))
      ).leftMap(GenesisStartError.Vocab(_))
    yield updated

  /** `injectStakePools` (`Shelley/Transition.hs:526-543`): the pools of the genesis, each with the
    * pool deposit of the parameters and no delegator (`mkStakePoolState deposit mempty`), in place
    * of any the state had. In the Leios build a pool's voting key is registered in the state's
    * epoch (`mkStakePoolState (nes ^. nesELL) SNothing`, 9df9f98c `Shelley/Transition.hs:526-548`).
    */
  private def injectStakePools[E <: EraTag](
      pools: Vector[(KeyHash[StakePool], GenesisPool)],
      nes: NewEpochState[E]
  )(using ShelleyBasedEra[E]): Either[GenesisStartError, NewEpochState[E]] =
    val ls = nes.es.ls
    val params = EraLedger.curPParams(ls.utxo.gov)
    (for
      deposit <- CompactCoin.fromBigInt(params.poolDeposit)
      states <- pools.traverse((id, p) =>
        Convert
          .poolState(
            p.params,
            p.blsKey.registered(nes.epoch),
            deposit,
            Sorted.emptySet[Credential[Staking]]
          )
          .map(id -> _)
      )
    yield
      val ps = LedgerState.pState[E].get(ls)
      withLedger(
        nes,
        LedgerState.pState[E].replace(ps.copy(stakePools = Sorted.map(states)))(ls)
      )
    ).leftMap(GenesisStartError.Vocab(_))

  private def keyDeposit[E <: EraTag](nes: NewEpochState[E])(using
      ShelleyBasedEra[E]
  ): Either[GenesisStartError, CompactCoin] =
    CompactCoin
      .fromBigInt(EraLedger.curPParams(nes.es.ls.utxo.gov).keyDeposit)
      .leftMap(GenesisStartError.Vocab(_))

  /** `injectStakeCredentials` of the eras before Conway (`Shelley/Transition.hs:269-304`): each
    * staking key, in turn, is registered with the key deposit and a pointer of its own (slot 0, the
    * transaction and certificate indices of its position) and delegates to its pool, which must be
    * registered.
    */
  private def shelleyStakeCredentials[E <: EraTag](
      stake: Vector[(KeyHash[Staking], KeyHash[StakePool])],
      nes: NewEpochState[E]
  )(using era: ShelleyBasedEra[E]): Either[GenesisStartError, NewEpochState[E]] =
    val ls = nes.es.ls
    val pools = LedgerState.pState[E].get(ls).stakePools
    def register(
        cert: ShelleyCertState,
        deposit: CompactCoin
    ): Either[GenesisStartError, ShelleyCertState] =
      stake.zipWithIndex.foldLeft[Either[GenesisStartError, ShelleyCertState]](Right(cert)) {
        case (acc, ((key, pool), index)) =>
          acc.flatMap { cs =>
            val credential = Credential.KeyHashObj[Staking](key)
            val ptr = Ptr(BigInt(0), BigInt(index) / certIxRange, BigInt(index) % certIxRange)
            Either.cond(
              pools.contains(pool),
              ShelleyCertState.pState.modify(
                CertOps.reDelegatePool(_, credential, None, Some(pool))
              )(
                ShelleyCertLens.states.modify(
                  _.updatedWith(credential)(_.map(_.copy(pool = Some(pool))))
                )(ShelleyCertOps.register(cs, credential, ptr, deposit))
              ),
              GenesisStartError.DelegationToUnregisteredPool(key, pool)
            )
          }
      }
    keyDeposit(nes).flatMap(deposit =>
      era match
        case ShelleyBasedEra.SShelley =>
          register(ls.cert, deposit).map(c => withLedger(nes, ls.copy[Shelley](cert = c)))
        case ShelleyBasedEra.SAllegra =>
          register(ls.cert, deposit).map(c => withLedger(nes, ls.copy[Allegra](cert = c)))
        case ShelleyBasedEra.SMary =>
          register(ls.cert, deposit).map(c => withLedger(nes, ls.copy[Mary](cert = c)))
        case ShelleyBasedEra.SAlonzo =>
          register(ls.cert, deposit).map(c => withLedger(nes, ls.copy[Alonzo](cert = c)))
        case ShelleyBasedEra.SBabbage =>
          register(ls.cert, deposit).map(c => withLedger(nes, ls.copy[Babbage](cert = c)))
        case ShelleyBasedEra.SConway | ShelleyBasedEra.SDijkstra => Right(nes)
    )

  /** `injectStakeCredentials` of Conway (`Conway/Transition.hs:200-223`): each staking key is
    * registered with the key deposit and delegates its stake to its pool (`registerConwayAccount
    * ... (Just (DelegStake pool))`), which must be registered.
    */
  private def conwayStakeCredentials[E <: EraTag](
      stake: Vector[(KeyHash[Staking], KeyHash[StakePool])],
      nes: NewEpochState[E]
  )(using
      ShelleyBasedEra[E],
      CertState[E] =:= ConwayCertState
  ): Either[GenesisStartError, NewEpochState[E]] =
    val certEq = summon[CertState[E] =:= ConwayCertState]
    val cert0 = certEq(nes.es.ls.cert)
    val pools = CertLens.pools.get(cert0)
    keyDeposit(nes).flatMap { deposit =>
      stake
        .foldLeft[Either[GenesisStartError, ConwayCertState]](Right(cert0)) {
          case (acc, (key, pool)) =>
            acc.flatMap { cs =>
              val credential = Credential.KeyHashObj[Staking](key)
              Either.cond(
                pools.contains(pool),
                CertLens.pools.modify(
                  _.updatedWith(pool)(_.map(StakePoolState.delegators.modify(_ + credential)))
                )(CertOps.register(cs, credential, deposit, Some(Delegatee.Stake(pool)))),
                GenesisStartError.DelegationToUnregisteredPool(key, pool)
              )
            }
        }
        .map(c => withLedger(nes, nes.es.ls.copy[E](cert = certEq.flip(c))))
    }

  /** `injectDRepsThenDelegs` (`Conway/Transition.hs:95-119`): the DReps of the genesis in place of
    * any the state had, then each delegation as `processDelegation` makes it
    * (`Conway/Rules/Deleg.hs:305-316`): the account's delegatee set where there is an account, and
    * the reverse delegation added to the pool or the DRep either way.
    */
  private def injectDRepsThenDelegs[E <: EraTag](
      dreps: Vector[(Credential[DRepRole], DRepState)],
      delegs: Vector[(Credential[Staking], Delegatee)],
      nes: NewEpochState[E]
  )(using certEq: CertState[E] =:= ConwayCertState): NewEpochState[E] =
    val withDReps = CertLens.dreps.replace(Sorted.map(dreps))(certEq(nes.es.ls.cert))
    val delegated = delegs.foldLeft(withDReps) { case (cs, (credential, delegatee)) =>
      CertOps.delegate(
        cs,
        credential,
        CertLens.accounts.get(cs).get(credential),
        delegatee,
        preserveIncorrect = false
      )
    }
    withLedger(nes, nes.es.ls.copy[E](cert = certEq.flip(delegated)))

  /** `resetStakeDistribution`: the snapshot of the instant stake and the registrations
    * (`snapShotFromInstantStake`) seeds the stake distribution, so that the injected pools lead
    * from the first epoch. By the layout of the state's snapshots:
    *
    *   - the 11.1 layout (`Shelley/Transition.hs:594-613`) takes it as the mark, and the pool
    *     distribution of the epoch is its own (`calculatePoolDistr`);
    *   - the Leios layout (9df9f98c `Shelley/Transition.hs:598-618`) takes it as the mark, keeping
    *     the mark's epoch and selection parameters (`msSnapShotL`, `State/SnapShots.hs:718-722`),
    *     and as the set and go snapshots (`mkSetSnapShot`, `mkGoSnapShot`). The set snapshot's
    *     committee is the one the mark selects ([[LeiosCommitteeSelection.ofMark]]), and the pool
    *     distribution is the set snapshot's ([[NewEpochState.pd]]);
    *   - the 11.2 layout (29a7d656 `Shelley/Transition.hs:596-614`) takes it as the mark, keeping
    *     the mark's epoch, as 11.1's does; its consensus seeds the set and go snapshots after this
    *     step.
    */
  def resetStakeDistribution[E <: EraTag](nes: NewEpochState[E])(using
      ShelleyBasedEra[E]
  ): Either[GenesisStartError, NewEpochState[E]] =
    val ls = nes.es.ls
    val seed = StakeDistribution.snapshot(
      EraLedger.activeStake(ls),
      LedgerState.pState[E].get(ls).stakePools
    )
    val snapshots = nes.es.snapshots
    def seeded(s: SnapShots, layout: NewEpochState.Layout): NewEpochState[E] =
      nes.copy(es = nes.es.copy(snapshots = s), layout = layout)
    snapshots.layout match
      case SnapShots.Layout.Node11_1 =>
        Right(
          seeded(snapshots.copy(mark = seed), NewEpochState.Layout.Node11_1(PoolDistr.of(seed)))
        )
      // the ledger's own step is 11.1's (cardano-ledger 29a7d656 `Shelley/Transition.hs:596-614`):
      // the mark's snapshot only, its epoch kept; the 11.2 build's consensus then seeds the set and
      // go snapshots by the era's trigger (`seedInitialStakeSnapshots`, ouroboros-consensus
      // 88ae3dbc `Cardano/Node.hs:378-411`), which is its own step
      // (`xyz.kd5ujc.scarab.consensus.state.InitialStakeSnapshots`)
      case SnapShots.Layout.Node11_2(_) =>
        Right(
          seeded(snapshots.copy(mark = seed), NewEpochState.Layout.Node11_2(PoolDistr.of(seed)))
        )
      case leios: SnapShots.CommitteeLayout =>
        // a record update of the state (9df9f98c `Shelley/Transition.hs:598-618`): the slot of the
        // last tick is kept, `minBound` at genesis (cardano-ledger 2db03976
        // `Shelley/Transition.hs:452`)
        val kept = nes.layout match
          case l @ (NewEpochState.Layout.Leios(_) | NewEpochState.Layout.Node12(_)) => l
          case NewEpochState.Layout.Node11_1(_) | NewEpochState.Layout.Node11_2(_) =>
            NewEpochState.Layout.empty(snapshots.layout.stateLayout)
        LeiosCommitteeSelection
          .ofMark(seed, leios)
          .leftMap(GenesisStartError.LeiosCommittee(_))
          .map(committee =>
            seeded(
              snapshots.copy(
                mark = seed,
                set = seed,
                go = seed,
                layout = leios.seating(committee)
              ),
              kept
            )
          )
