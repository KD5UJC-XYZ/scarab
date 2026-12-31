// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.consensus.engine

import munit.FunSuite
import xyz.kd5ujc.scarab.codec.Rational
import xyz.kd5ujc.scarab.consensus.{BlockRef, HardForkConfig, HeaderCheckpoints}
import xyz.kd5ujc.scarab.consensus.state.{ChainDepState, PBftState, ProtocolState}
import xyz.kd5ujc.scarab.ledger.{
  ByronSpan,
  EpochGeometry,
  KesParameters,
  LedgerGlobals,
  TestGeometry
}
import xyz.kd5ujc.scarab.ledger.state.{EpochNo, SlotNo, WithOrigin, Word64}
import xyz.kd5ujc.scarab.protocol.{Era, ReferenceBuild}

/** What [[ConsensusContext.of]] and [[Selection.start]] refuse. */
class ContextSuite extends FunSuite:
  import HeaderKit.*

  private def context(
      of: EpochGeometry = geometry(),
      change: LedgerGlobals => LedgerGlobals = identity,
      forks: HardForkConfig = startingIn(Era.Conway),
      limit: Int = 5
  ): Either[ContextError, ConsensusContext] =
    ConsensusContext.of(change(globals(of)), of, forks, limit)

  private def refused(result: Either[ContextError, ConsensusContext]): ContextError =
    result.fold(identity, _ => fail("a context"))

  test("the builds of the mainnet releases, and no other yet") {
    ReferenceBuild.values.foreach { build =>
      val made = context(change = _.copy(referenceBuild = build))
      build match
        case ReferenceBuild.Release11_1 | ReferenceBuild.Release11_2 => assert(made.isRight)
        case ReferenceBuild.Leios | ReferenceBuild.Release12_0 =>
          assertEquals(refused(made), ContextError.BuildNotYet(build))
    }
    assertEquals(
      refused(context(forks = startingIn(Era.Conway).copy(maxMajorProtVer = 12))),
      ContextError.MajorVersion(12, 11)
    )
  }

  test("constants no chain has") {
    assertEquals(refused(context(limit = 0)), ContextError.RollbackLimit(0))
    val k = BigInt(2).pow(32)
    def withK(n: BigInt) = geometry().copy(securityParam = TestGeometry.k(n.toLong))
    assertEquals(refused(context(withK(k))), ContextError.SecurityParameter(k))
    assert(context(withK(k - 1)).isRight)
    assertEquals(
      refused(context(geometry().copy(epochLength = TestGeometry.slots(0)))),
      ContextError.EmptyEpochs
    )
    val long = BigInt(2).pow(63) + 1
    assertEquals(
      refused(context(geometry().copy(epochLength = TestGeometry.slots(long.toLong)))),
      ContextError.LongEpochs(long)
    )
    assert(context(geometry().copy(epochLength = TestGeometry.slots((long - 1).toLong))).isRight)
    assertEquals(
      refused(context(change = _.copy(kes = KesParameters(Word64.fromUnsigned(62), Word64.zero)))),
      ContextError.EmptyKesPeriods
    )
    def window(slots: BigInt) = geometry().copy(
      securityParam = TestGeometry.k(1),
      activeSlotsCoeff = TestGeometry.f(Rational(3, slots))
    )
    val half = BigInt(2).pow(63)
    assertEquals(refused(context(window(half))), ContextError.StabilityWindow(half))
  }

  test("a configured checkpoint whose hash is none") {
    val made = ConsensusContext.of(
      globals(geometry()),
      geometry(),
      startingIn(Era.Conway),
      5,
      HeaderCheckpoints(Map(BigInt(1) -> bytes(1, 32), BigInt(2) -> bytes(1, 31)))
    )
    assertEquals(refused(made), ContextError.CheckpointWidth(2, bytes(1, 31)))
  }

  test("a constant of the globals that is not the geometry's") {
    def contradiction(change: LedgerGlobals => LedgerGlobals) =
      refused(context(change = change)) match
        case ContextError.Contradiction(constant, _, _) => constant
        case other                                      => fail(s"$other")
    assertEquals(contradiction(_.copy(epochLength = 99)), SharedConstant.EpochLength)
    assertEquals(
      contradiction(_.copy(activeSlotsCoeff = Rational(1, 2))),
      SharedConstant.ActiveSlots
    )
    assertEquals(contradiction(_.copy(stabilityWindow = 14)), SharedConstant.StabilityWindow)
    assertEquals(contradiction(_.copy(firstEpoch = 1)), SharedConstant.FirstShelleyEpoch)
  }

  private val conway = right(context())

  private def praos(era: Era, slot: Option[Long]): ChainDepState =
    val last =
      slot.fold[WithOrigin[SlotNo]](WithOrigin.Origin)(s => WithOrigin.At(SlotNo.fromUnsigned(s)))
    ProtocolState.initial(era, genesisHash.bytes).dep match
      case ChainDepState.Praos(p)  => ChainDepState.Praos(p.copy(lastSlot = last))
      case ChainDepState.TPraos(p) => ChainDepState.TPraos(p.copy(lastSlot = last))
      case other                   => fail(s"$other")

  private def state(era: Era, slot: Option[Long], first: Option[Long] = None): ChainState =
    ChainState.Shelley(praos(era, slot), first.map(EpochNo.fromUnsigned))

  private val block = BlockRef(10, bytes(1, 32), 4)

  private def start(
      checkpoint: Checkpoint,
      of: ConsensusContext = conway
  ): Either[StartError, Option[BlockRef]] = Selection.start(of, checkpoint).map(_.tip)

  test("a state with a nonce that is none") {
    val short = bytes(1, 31)
    Vector(Era.Mary, Era.Conway).foreach { era =>
      val state = ChainState.Shelley(ProtocolState.initial(era, short).dep, None)
      assertEquals(
        start(Checkpoint.Origin(state), right(context(forks = startingIn(era)))),
        Left(StartError.NonceWidth(short))
      )
    }
  }

  test("a block with the state after it, and Origin with none") {
    assertEquals(
      start(Checkpoint.At(block, Era.Conway, state(Era.Conway, Some(10)))),
      Right(Some(block))
    )
    assertEquals(start(Checkpoint.Origin(state(Era.Conway, None))), Right(None))
    // the first epoch may be said where it is configured, and must then be the configured one
    assertEquals(
      start(Checkpoint.Origin(state(Era.Conway, None, Some(0)))),
      Right(None)
    )
    assertEquals(
      start(Checkpoint.Origin(state(Era.Conway, None, Some(1)))),
      Left(StartError.OtherFirstShelleyEpoch(EpochNo.fromUnsigned(1), 0))
    )
  }

  test("a block that is none, or not of a Shelley-based era") {
    def at(other: BlockRef) = start(Checkpoint.At(other, Era.Conway, state(Era.Conway, Some(10))))
    Vector(
      block.copy(slot = BigInt(2).pow(64)),
      block.copy(slot = -1),
      block.copy(blockNo = BigInt(2).pow(64)),
      block.copy(hash = bytes(1, 31))
    ).foreach(other => assertEquals(at(other), Left(StartError.BlockWidth(other))))
    val boundary = block.copy(boundary = true)
    assertEquals(at(boundary), Left(StartError.Boundary(boundary)))
    Vector(Era.Byron, Era.Dijkstra).foreach(era =>
      assertEquals(
        start(Checkpoint.At(block, era, state(Era.Conway, Some(10)))),
        Left(StartError.EraNotYet(era))
      )
    )
  }

  test("a state of another protocol or of another slot") {
    def in(era: Era, dep: ChainDepState) =
      start(Checkpoint.At(block, era, ChainState.Shelley(dep, None)))
    val tpraos = praos(Era.Mary, Some(10))
    val pbft = ChainDepState.PBft(PBftState.ofWindow(Vector.empty))
    assertEquals(in(Era.Conway, tpraos), Left(StartError.OtherProtocol(Era.Conway, tpraos)))
    assertEquals(in(Era.Conway, pbft), Left(StartError.OtherProtocol(Era.Conway, pbft)))
    assertEquals(in(Era.Mary, tpraos), Right(Some(block)))
    assertEquals(
      in(Era.Conway, praos(Era.Conway, Some(9))),
      Left(StartError.OtherLastSlot(WithOrigin.At(SlotNo.fromUnsigned(9)), Some(10)))
    )
    assertEquals(
      in(Era.Conway, praos(Era.Conway, None)),
      Left(StartError.OtherLastSlot(WithOrigin.Origin, Some(10)))
    )
    assertEquals(
      start(Checkpoint.Origin(state(Era.Conway, Some(0)))),
      Left(StartError.OtherLastSlot(WithOrigin.At(SlotNo.fromUnsigned(0)), None))
    )
  }

  test("the slots of a Byron span, configured or learned") {
    val fixed = geometry().copy(byron = ByronSpan(2, 50, 20000))
    val known = right(context(fixed))
    val first = fixed.firstShelleySlot
    assertEquals(first, BigInt(100))
    assertEquals(
      start(Checkpoint.Origin(state(Era.Conway, None)), known),
      Left(StartError.InByron(None, first))
    )
    assertEquals(
      start(Checkpoint.At(block, Era.Conway, state(Era.Conway, Some(10))), known),
      Left(StartError.InByron(Some(10), first))
    )
  }
