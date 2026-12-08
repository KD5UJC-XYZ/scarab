// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.consensus

import xyz.kd5ujc.scarab.ledger.{
  PraosError,
  LeaderCheck,
  Nonce,
  OCertRules,
  PoolDistribution,
  StakeView
}
import xyz.kd5ujc.scarab.ledger.state.{
  BlockIssuer,
  EraTag,
  KeyHash,
  SlotNo,
  VocabError,
  Word64,
  WithOrigin
}
import xyz.kd5ujc.scarab.consensus.state.{ChainDepState, PraosState, ProtocolState, TPraosState}
import xyz.kd5ujc.scarab.protocol.Era
import cats.syntax.all.*
import xyz.kd5ujc.scarab.crypto.Blake2b
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.ledger.{EpochGeometry, PraosHeader, ProviderDefect}
import xyz.kd5ujc.scarab.ledger.OCertRules.refusedAs
import xyz.kd5ujc.scarab.crypto.vrf.{PraosLeaderThreshold as Leader, PraosVrfCertificate as Vrf}

/** @param verdicts
  *   Where the rules get signature verdicts from (see [[xyz.kd5ujc.scarab.ledger.Verdicts]]).
  */
final case class PraosConfig(
    geometry: EpochGeometry,
    slotsPerKesPeriod: BigInt,
    maxKesEvolutions: BigInt,
    activeSlotsCoeff: Leader.Fraction,
    forks: HardForkConfig = HardForkConfig.default,
    verdicts: xyz.kd5ujc.scarab.ledger.Verdicts = xyz.kd5ujc.scarab.ledger.Verdicts.Direct,
    checkpoints: HeaderCheckpoints = HeaderCheckpoints.empty
)

/** Praos header validation and chain-dependent state evolution. */
object Praos:
  /** Epoch transition: the new epoch nonce mixes the frozen candidate with the last block's lab
    * (and, for TPraos, the protocol parameters' extra entropy); Praos2's also clears the
    * announcement and takes no extra entropy ([[Praos2.State.newEpoch]]). The state is first put in
    * the protocol of `era` ([[ProtocolState.in]]).
    */
  def tick(
      state: ProtocolState,
      era: Era,
      epoch: BigInt,
      extraEntropy: Nonce = Nonce.Neutral
  ): ProtocolState =
    val s = state.in(era)
    if epoch <= s.epoch then s
    else
      val extras = s.extras.copy(epoch = epoch)
      s.dep match
        case ChainDepState.Praos(p) =>
          ProtocolState(
            ChainDepState.Praos(tickPraos(p)),
            extras
          )
        case ChainDepState.TPraos(t) =>
          val previous = t.chainDep.tickn.epochNonce
          ProtocolState(
            ChainDepState.TPraos(tickTPraos(t, extraEntropy)),
            extras.copy(previousEpochNonce = previous)
          )
        case ChainDepState.Praos2(p) =>
          ProtocolState(ChainDepState.Praos2(Praos2.State.newEpoch(p)), extras)
        case ChainDepState.PBft(_) => s

  /** Advance a typed [[PraosState]] across an epoch boundary (`tickChainDepState`,
    * `Protocol/Praos.hs:451-463`, ouroboros-consensus 82ecba32).
    */
  def tickPraos(state: PraosState): PraosState =
    state.copy(
      epochNonce = state.candidateNonce.combine(state.lastEpochBlockNonce),
      lastEpochBlockNonce = state.labNonce,
      previousEpochNonce = state.epochNonce
    )

  /** Advance a typed [[TPraosState]] across an epoch boundary. */
  def tickTPraos(state: TPraosState, extraEntropy: Nonce = Nonce.Neutral): TPraosState =
    val dep = state.chainDep
    state.copy(chainDep =
      dep.copy(tickn =
        dep.tickn.copy(
          epochNonce =
            dep.protocol.candidateNonce.combine(dep.tickn.prevHashNonce).combine(extraEntropy),
          prevHashNonce = dep.labNonce
        )
      )
    )

  /** Validate `header` against typed `state` (already ticked to its epoch) and return the updated
    * [[PraosState]]. `header` and `eraConfig` share the same era parameter `E`.
    */
  def update[E <: EraTag](
      state: PraosState,
      header: PraosHeader[E],
      pools: PoolDistribution,
      config: PraosConfig
  )(using eraConfig: EraConsensusConfig[E]): Either[PraosError | ProviderDefect, PraosState] =
    validate(state, header, StakeView.Known(pools), config).map(_._1)

  /** As [[update]], also reporting how leadership was established. With an unknown stake view every
    * cryptographic check runs but the leader threshold is reported as unchecked. A crypto provider
    * that fails is a [[ProviderDefect]] beside the refusals, never a [[PraosError]].
    */
  def validate[E <: EraTag](
      state: PraosState,
      header: PraosHeader[E],
      stake: StakeView,
      config: PraosConfig
  )(using
      eraConfig: EraConsensusConfig[E]
  ): Either[PraosError | ProviderDefect, (PraosState, LeaderCheck)] =
    val window = eraConfig.candidateNonceWindow(config.geometry)
    updatePraos(state, header, stake, config, window.windowValue.toBigInt)

  /** The issuer of a header, as the key of the operational certificate counters. */
  private[consensus] def issuerKey(vkey: Bytes): Either[VocabError, KeyHash[BlockIssuer]] =
    KeyHash.fromBytes[BlockIssuer](Blake2b.hash224.hash(vkey))

  /** The slot of a header, as the last slot of the chain-dependent state. */
  private[consensus] def slotOf(slot: BigInt): Either[VocabError, WithOrigin[SlotNo]] =
    SlotNo.fromBigInt(slot).map(WithOrigin.At(_))

  /** The sequence number of an operational certificate, as a counter. */
  private[consensus] def counterOf(sequence: BigInt): Either[VocabError, Word64] =
    Word64.fromBigInt(VocabError.Kind.OcertCounter, sequence)

  private def updatePraos[E <: EraTag](
      state: PraosState,
      header: PraosHeader[E],
      stakeView: StakeView,
      config: PraosConfig,
      window: BigInt
  ): Either[PraosError | ProviderDefect, (PraosState, LeaderCheck)] =
    val pool = Blake2b.hash224.hash(header.issuerVkey)
    val distributed = stakeView match
      case StakeView.Known(pools)      => pools.stake.contains(pool)
      case StakeView.Unknown(registry) => registry.contains(pool)
    for
      issuer <- issuerKey(header.issuerVkey).leftMap(PraosError.Vocabulary(_))
      lastSlot <- slotOf(header.slot).leftMap(PraosError.Vocabulary(_))
      sequence <- counterOf(header.opCert.sequence).leftMap(PraosError.Vocabulary(_))
      // The certificate, its KES signature and its counter come before the VRF checks, as in the
      // reference (ouroboros-consensus 82ecba32 `Protocol/Praos.hs` 481–486): a header that fails
      // both is refused for its certificate, and the VRF verifier is not asked about it.
      _ <- config.verdicts
        .opCert(header.header, config.slotsPerKesPeriod, config.maxKesEvolutions)
        .refusedAs(PraosError.OCert(_))
      _ <- OCertRules
        // an issuer without a counter may start at 0 if its pool is in the stake distribution
        // (`currentIssueNo`, `Protocol/Praos.hs` 658–665)
        .checkCounter(
          state.ocertCounters.get(issuer).map(_.toBigInt),
          pool,
          header.opCert.sequence,
          known = distributed,
          bounded = true
        )
        .leftMap(PraosError.OCert(_))
      verified <- verifyVrf(header, stakeView, state.epochNonce, config)
      (output, leader) = verified
    yield
      val evolving = state.evolvingNonce.combine(nonceValue(output))
      val nextEpoch = config.geometry.firstSlot(config.geometry.epochOf(header.slot) + 1)
      state.copy(
        lastSlot = lastSlot,
        evolvingNonce = evolving,
        candidateNonce =
          if header.slot + window < nextEpoch then evolving
          else state.candidateNonce,
        labNonce = header.prevHash.fold(Nonce.Neutral)(Nonce.Hash(_)),
        ocertCounters = state.ocertCounters.updated(issuer, sequence)
      ) -> leader

  /** Shared VRF checks, after the protocol's certificate checks. Praos2 delegates the same rules
    * (`PolyPraos.hs:811-840`, consensus 2416493b), with its own ticked epoch nonce and ledger view.
    */
  private[consensus] def verifyVrf[E <: EraTag](
      header: PraosHeader[E],
      stakeView: StakeView,
      epochNonce: Nonce,
      config: PraosConfig
  ): Either[PraosError | ProviderDefect, (Bytes, LeaderCheck)] =
    val pool = Blake2b.hash224.hash(header.issuerVkey)
    val vrfHash = Blake2b.hash256.hash(header.vrfVkey)
    for
      registered <- stakeView match
        case StakeView.Known(pools) =>
          for
            stake <- pools.stake
              .get(pool)
              .toRight(PraosError.IssuerWithoutStake(pool))
            registeredVrf <- pools.vrf
              .get(pool)
              .toRight(PraosError.UnregisteredPool(pool))
            _ <- Either.cond(
              vrfHash == registeredVrf,
              (),
              PraosError.VrfKeyMismatch(pool, vrfHash, Set(registeredVrf))
            )
          yield Some(stake -> pools.total)
        case StakeView.Unknown(registry) =>
          for
            keys <- registry.get(pool).toRight(PraosError.UnregisteredPool(pool))
            _ <- Either.cond(
              keys.contains(vrfHash),
              (),
              PraosError.VrfKeyMismatch(pool, vrfHash, keys)
            )
          yield None
      result <- verifyVrfWithStake(
        header,
        epochNonce,
        config,
        registered.map { (stake, total) => Leader.Fraction.checked(stake, total) }
      )
    yield result

  /** Proof and threshold checks after registration. A fraction-conversion error is landed only
    * after proof verification, preserving the existing Praos refusal order.
    */
  private[consensus] def verifyVrfWithStake[E <: EraTag](
      header: PraosHeader[E],
      epochNonce: Nonce,
      config: PraosConfig,
      stake: Option[Either[Leader.Error, Leader.Fraction]]
  ): Either[PraosError | ProviderDefect, (Bytes, LeaderCheck)] =
    val vrf = header.vrfCert
    for
      input <- ProviderDefect.vrfInput(vrfInput(epochNonce, header.slot))(
        PraosError.VrfInput(_)
      )
      output <- ProviderDefect.vrf(
        config.verdicts.praosVrf(input, header.vrfVkey, vrf.proof, vrf.output)
      )(PraosError.VrfRejected(_))
      leader <- stake match
        case Some(fractionResult) =>
          for
            value <- Leader.leaderValue(output).leftMap(PraosError.LeaderThreshold(_))
            fraction <- fractionResult.leftMap(PraosError.LeaderThreshold(_))
            decision <- Leader
              .check(value, fraction, config.activeSlotsCoeff)
              .leftMap(PraosError.LeaderThreshold(_))
            _ <- Either.cond(
              decision == Leader.Decision.Eligible,
              (),
              PraosError.NotElected(header.slot, decision)
            )
          yield LeaderCheck.Threshold
        case None => Right(LeaderCheck.Unchecked(LeaderCheck.UncheckedReason.StakeUnknown))
    yield output -> leader

  /** The VRF input of a slot under an epoch nonce. */
  def vrfInput(epochNonce: Nonce, slot: BigInt): Either[Vrf.Failure, Vrf.Input] =
    for
      nonce <- epochNonce match
        case Nonce.Neutral => Right(Vrf.NeutralNonce)
        case Nonce.Hash(b) => Vrf.Hash32.fromBytes(b)
      s <- Vrf.Slot.fromBigInt(slot)
      input <- Vrf.Input.create(s, nonce)
    yield input

  /** A block's nonce contribution: the doubly hashed "N"-prefixed VRF output. */
  def nonceValue(output: Bytes): Nonce =
    Nonce.Hash(
      Blake2b.hash256.hash(Blake2b.hash256.hash(Bytes(Vector(0x4e.toByte) ++ output.value)))
    )
