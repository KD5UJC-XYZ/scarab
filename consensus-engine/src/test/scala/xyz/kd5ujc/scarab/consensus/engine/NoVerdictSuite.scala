// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.consensus.engine

import munit.FunSuite
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.consensus.BlockRef
import xyz.kd5ujc.scarab.consensus.state.{ChainDepState, Word32}
import xyz.kd5ujc.scarab.crypto.vrf.PraosVrfCertificate as Vrf
import xyz.kd5ujc.scarab.ledger.{
  EpochGeometry,
  GenDelegPair,
  PoolDistribution,
  ProtocolParams,
  ProviderDefect,
  TestGeometry,
  Verdicts
}
import xyz.kd5ujc.scarab.consensus.LedgerForecast
import xyz.kd5ujc.scarab.ledger.rules.Globals
import xyz.kd5ujc.scarab.ledger.state.{Conway, EpochNo, ShelleyBasedEra, SlotNo, WithOrigin}
import xyz.kd5ujc.scarab.protocol.Era

/** What ends without a verdict, each for its own reason and never as a refusal. */
class NoVerdictSuite extends FunSuite:
  import HeaderKit.*

  private val net = Net(ShelleyBasedEra.SConway)
  private val header = one.signed(net.era, net.fields(net.origin, 1))

  test("an era the engine does not judge yet, before its bytes are read") {
    Vector(Era.Byron, Era.Dijkstra).foreach(era =>
      assertEquals(
        noVerdict(net.origin.extend(net.anchor(None), EncodedHeader(era, Bytes.empty))),
        NoVerdict.EraNotYet(era)
      )
    )
  }

  test("a ledger that is not of a block the candidate keeps, or of another era") {
    val chain = net.grow(net.origin, one, 1, 2)
    val tip = chain.tip.getOrElse(fail("no block"))
    val next = one.signed(net.era, net.fields(chain, 3))
    def from(block: Option[BlockRef]) = noVerdict(chain.extend(net.anchor(block), next))
    Vector(
      tip.copy(blockNo = 9),
      tip.copy(slot = 3),
      tip.copy(hash = bytes(1, 32)),
      tip.copy(boundary = true)
    ).foreach(other =>
      assertEquals(from(Some(other)), NoVerdict.Anchor(AnchorError.NotKept(Some(other))))
    )
    val babbage = Net(ShelleyBasedEra.SBabbage)
    assertEquals(
      noVerdict(chain.extend(babbage.anchor(chain.tip), next)),
      NoVerdict.Anchor(AnchorError.OtherEra(Era.Babbage, Era.Conway))
    )
    // a candidate forked after the origin does not have it
    val start = Selection.start(net.context, right(chain.checkpoint(Points.of(chain.tip))))
    val later = right(right(start).forkAt(Points.of(chain.tip)))
    valid(later.extend(net.anchor(chain.tip), next))
    assertEquals(
      noVerdict(later.extend(net.anchor(None), next)),
      NoVerdict.Anchor(AnchorError.NotKept(None))
    )
  }

  private def under(verdicts: Verdicts): Either[NoVerdict, HeaderVerdict] =
    val context = right(
      ConsensusContext.of(
        net.context.globals,
        net.geometry,
        net.context.forks,
        5,
        verdicts = verdicts
      )
    )
    val start = right(Selection.start(context, Checkpoint.origin(context, genesisHash)))
    right(start.forkAt(Points.of(None))).extend(net.anchor(None), header)

  /** The verifiers of the crypto module, the one of Praos's VRF replaced. */
  private def vrf(result: => Vrf.Result): Verdicts = new Verdicts:
    export Verdicts.Direct.{keyHash, opCert, takePrepared, tpraosVrf, witness}
    def praosVrf(input: Vrf.Input, vkey: Bytes, proof: Bytes, output: Bytes): Vrf.Result = result

  test("a library that fails, and one that throws") {
    valid(under(Verdicts.Direct))
    val failed = Vrf.Result.PrimitiveContractViolation(None)
    assertEquals(
      noVerdict(under(vrf(failed))),
      NoVerdict.Provider(ProviderDefect.VrfVerifier(failed))
    )
    Vector(IllegalStateException("broken"), UnsatisfiedLinkError("not there"), StackOverflowError())
      .foreach(cause => assertEquals(noVerdict(under(vrf(throw cause))), NoVerdict.Thrown(cause)))
  }

  test("a ledger that throws") {
    def broken(cause: Throwable): LedgerAnchor =
      val forecast = new LedgerForecast[Conway]:
        val era: ShelleyBasedEra[Conway] = ShelleyBasedEra.SConway
        def epoch: EpochNo = EpochNo.fromUnsigned(0)
        def leaderPools(nextEpoch: Boolean): PoolDistribution = throw cause
        def forecastParams(globals: Globals, slot: BigInt): ProtocolParams = net.params
        def definiteUpdateMajor: Option[BigInt] = None
        def genDelegsAt(slot: BigInt): Map[Bytes, GenDelegPair] = Map.empty
      LedgerAnchor.Shelley(None, forecast, Word32.fromUnsigned(0))
    Vector(IllegalStateException("broken"), StackOverflowError()).foreach(cause =>
      assertEquals(noVerdict(net.origin.extend(broken(cause), header)), NoVerdict.Thrown(cause))
    )
  }

  /** A candidate at `slot` of a chain with this geometry, and its next header at `next`. */
  private def late(geometry: EpochGeometry, slot: BigInt, next: BigInt) =
    val far = Net(ShelleyBasedEra.SConway, geometry)
    val block = BlockRef(slot, bytes(8, 32), 1)
    val state = Checkpoint.origin(far.context, genesisHash) match
      case Checkpoint.Origin(ChainState.Shelley(ChainDepState.Praos(praos), first)) =>
        ChainState.Shelley(
          ChainDepState.Praos(praos.copy(lastSlot = WithOrigin.At(right(SlotNo.fromBigInt(slot))))),
          first
        )
      case other => fail(s"$other")
    val start = right(Selection.start(far.context, Checkpoint.At(block, Era.Conway, state)))
    val chain = right(start.forkAt(block.point))
    chain.extend(far.anchor(Some(block)), one.signed(far.era, far.fields(chain, next)))

  test("what the reference computes in 64 bits, where it does not fit") {
    val last = BigInt(2).pow(64) - 1
    val near = geometry()
    // the forecast reaches 15 slots past the block's and the nonce window 20 past the header's
    assertEquals(
      noVerdict(late(near, last - 15, last - 14)),
      NoVerdict.OutOfRange(WideQuantity.Horizon, last + 1)
    )
    assertEquals(
      noVerdict(late(near, last - 16, last - 15)),
      NoVerdict.OutOfRange(WideQuantity.NonceWindow, last + 5)
    )
    val half = BigInt(2).pow(63)
    val long = near.copy(epochLength = TestGeometry.slots(half.toLong))
    assertEquals(
      noVerdict(late(long, half + 1, half + 2)),
      NoVerdict.OutOfRange(WideQuantity.NextEpoch, last + 1)
    )
    // well inside, the same chain goes on
    valid(late(near, last - 1000, last - 999))
  }
