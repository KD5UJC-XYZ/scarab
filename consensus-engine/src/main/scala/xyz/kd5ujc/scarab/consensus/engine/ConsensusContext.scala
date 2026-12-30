// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.consensus.engine

import cats.syntax.all.*
import xyz.kd5ujc.scarab.codec.{Bytes, Rational, WordedError}
import xyz.kd5ujc.scarab.consensus.{HardForkConfig, HeaderCheckpoints, PraosConfig}
import xyz.kd5ujc.scarab.consensus.state.Word32
import xyz.kd5ujc.scarab.crypto.vrf.PraosLeaderThreshold as Leader
import xyz.kd5ujc.scarab.ledger.{EpochGeometry, LedgerGlobals, Verdicts}
import xyz.kd5ujc.scarab.ledger.state.{EpochNo, Word64}
import xyz.kd5ujc.scarab.protocol.ReferenceBuild

/** Why a configuration is not one the engine judges headers by. */
enum ContextError extends WordedError:
  /** A build whose headers the engine does not judge yet: the one of the Leios testnet and 12.0. */
  case BuildNotYet(build: ReferenceBuild)

  /** The highest major protocol version is not the one the releases advertise. With their
    * experimental hard forks they advertise 12 and judge a TPraos header by it, which the engine
    * does not follow yet.
    */
  case MajorVersion(configured: Int, released: Int)

  /** Fewer than one block can be rolled back. */
  case RollbackLimit(blocks: Int)

  /** Shelley's security parameter does not fit in 32 bits, where the reference narrows it to the
    * width of the blocks it counts after the voting deadline (`shelleyTransition`,
    * `Shelley/ShelleyHFC.hs`, ouroboros-consensus 82ecba32).
    */
  case SecurityParameter(k: BigInt)

  /** An epoch of no slots. */
  case EmptyEpochs

  /** An epoch of 2^63 slots or more. The reference computes a slot's place in TPraos's overlay
    * schedule in a signed 64-bit number (`Overlay.hs:259-267`, cardano-ledger f649f975), which
    * wraps there.
    */
  case LongEpochs(slots: BigInt)

  /** A KES period of no slots. */
  case EmptyKesPeriods

  /** The leader check has no threshold for the active slot coefficient. */
  case ActiveSlots(cause: Leader.Error)

  /** Twice the stability window does not fit in 64 bits. The reference wraps there and Scarab
    * computes exactly ([[EpochGeometry.slotOfNoReturn]]), so a forecast could take other parameters
    * than the reference's.
    */
  case StabilityWindow(slots: BigInt)

  /** The hash of a configured checkpoint is not of 32 bytes. */
  case CheckpointWidth(blockNo: BigInt, hash: Bytes)

  /** A constant of the globals is not the geometry's. */
  case Contradiction(constant: SharedConstant, globals: Rational, geometry: Rational)

  def message: String = this match
    case BuildNotYet(build) =>
      s"the headers of the reference build ${build.name} are not judged yet"
    case MajorVersion(configured, released) =>
      s"the highest major protocol version is $configured, and the releases advertise $released"
    case RollbackLimit(blocks)   => s"a rollback limit of $blocks blocks is below 1"
    case SecurityParameter(k)    => s"the security parameter $k does not fit in 32 bits"
    case EmptyEpochs             => "an epoch has no slots"
    case LongEpochs(slots)       => s"an epoch of $slots slots exceeds a signed 64-bit number"
    case EmptyKesPeriods         => "a KES period has no slots"
    case ActiveSlots(cause)      => cause.message
    case StabilityWindow(window) => s"twice the stability window of $window slots exceeds 64 bits"
    case CheckpointWidth(blockNo, hash) =>
      s"the checkpoint of block $blockNo has a hash of ${hash.size} bytes, not 32"
    case Contradiction(constant, globals, geometry) =>
      s"$constant is $globals in the globals and $geometry in the geometry"

/** What the globals and the geometry both say. */
enum SharedConstant:
  case EpochLength, ActiveSlots, StabilityWindow, FirstShelleyEpoch

/** The configuration the header rules and the comparison of chains read, made by
  * [[ConsensusContext.of]]. A candidate belongs to the context of its selection.
  *
  * @param rollbackLimit
  *   the most blocks a selection keeps after its immutable tip, so the most a switch can roll back
  */
final class ConsensusContext private[engine] (
    val globals: LedgerGlobals,
    val geometry: EpochGeometry,
    val forks: HardForkConfig,
    val rollbackLimit: Int,
    val checkpoints: HeaderCheckpoints,
    val verdicts: Verdicts,
    activeSlots: Leader.Fraction
):
  /** The rules of a chain that enters Shelley at `first`, where the configuration leaves that to be
    * learned.
    */
  private[engine] def rules(first: Option[EpochNo]): ShelleyRules =
    val resolved = first.fold(geometry)(epoch => geometry.resolved(epoch.toBigInt))
    ShelleyRules(
      PraosConfig(
        resolved,
        globals.kes.slotsPerPeriod.toBigInt,
        globals.kes.maxEvolutions.toBigInt,
        activeSlots,
        forks,
        verdicts,
        checkpoints
      ),
      globals.copy(firstEpoch = resolved.firstShelleyEpoch)
    )

/** What the header rules of the Shelley-based eras read, for one first Shelley epoch. */
private[engine] final case class ShelleyRules(config: PraosConfig, globals: LedgerGlobals):
  def geometry: EpochGeometry = config.geometry

object ConsensusContext:
  /** The context of a configuration.
    *
    * Each constant is taken from one place: the epochs and the active slot coefficient from
    * `geometry`, the KES constants and the reference build from `globals`. The system start is in
    * both and is not compared: the ledger's and the hard-fork combinator's can differ.
    *
    * @param forks
    *   with the highest major version the configuration advertises, not one limited to what this
    *   build supports
    * @param rollbackLimit
    *   Byron's security parameter, also on a chain that starts in Shelley. Forecasts and nonces use
    *   Shelley's, which is in `geometry`
    */
  def of(
      globals: LedgerGlobals,
      geometry: EpochGeometry,
      forks: HardForkConfig,
      rollbackLimit: Int,
      checkpoints: HeaderCheckpoints = HeaderCheckpoints.empty,
      verdicts: Verdicts = Verdicts.Direct
  ): Either[ContextError, ConsensusContext] =
    val window = geometry.stabilityWindow.toBigInt
    val coefficient = geometry.activeSlotsCoeff.rational
    for
      _ <- judged(globals.referenceBuild)
      _ <- Either.cond(
        forks.maxMajorProtVer == HardForkConfig.MaxMajorProtVer,
        (),
        ContextError.MajorVersion(forks.maxMajorProtVer, HardForkConfig.MaxMajorProtVer)
      )
      _ <- Either.cond(rollbackLimit >= 1, (), ContextError.RollbackLimit(rollbackLimit))
      _ <- Either.cond(
        geometry.k <= Word32.fromUnsigned(-1).toLong,
        (),
        ContextError.SecurityParameter(geometry.k)
      )
      _ <- Either.cond(geometry.epochSize > 0, (), ContextError.EmptyEpochs)
      _ <- Either.cond(
        geometry.epochSize <= Long.MaxValue,
        (),
        ContextError.LongEpochs(geometry.epochSize)
      )
      _ <- Either.cond(!globals.kes.slotsPerPeriod.isZero, (), ContextError.EmptyKesPeriods)
      active <- Leader.Fraction
        .checked(coefficient.numerator, coefficient.denominator)
        .flatMap(f => Leader.activeSlotLog(f).as(f))
        .leftMap(ContextError.ActiveSlots(_))
      _ <- Either.cond(
        window * 2 <= Word64.max.toBigInt,
        (),
        ContextError.StabilityWindow(window)
      )
      _ <- checkpoints.entries
        .find((_, hash) => hash.size != 32)
        .map(ContextError.CheckpointWidth(_, _))
        .toLeft(())
      _ <- agreeing(
        SharedConstant.EpochLength,
        Rational(globals.epochLength),
        Rational(geometry.epochSize)
      )
      _ <- agreeing(SharedConstant.ActiveSlots, globals.activeSlotsCoeff, coefficient)
      _ <- agreeing(
        SharedConstant.StabilityWindow,
        Rational(globals.stabilityWindow),
        Rational(window)
      )
      // a span to be learned has no first Shelley epoch yet: the chain's state brings it
      _ <-
        if geometry.byron.derived then Right(())
        else
          agreeing(
            SharedConstant.FirstShelleyEpoch,
            Rational(globals.firstEpoch),
            Rational(geometry.firstShelleyEpoch)
          )
    yield ConsensusContext(globals, geometry, forks, rollbackLimit, checkpoints, verdicts, active)

  private def judged(build: ReferenceBuild): Either[ContextError, Unit] = build match
    case ReferenceBuild.Release11_1 | ReferenceBuild.Release11_2 => Right(())
    case ReferenceBuild.Leios | ReferenceBuild.Release12_0 =>
      Left(ContextError.BuildNotYet(build))

  private def agreeing(
      constant: SharedConstant,
      globals: Rational,
      geometry: Rational
  ): Either[ContextError, Unit] =
    Either.cond(
      globals == geometry,
      (),
      ContextError.Contradiction(constant, globals, geometry)
    )
