// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.consensus.engine

import munit.FunSuite
import xyz.kd5ujc.scarab.codec.{Bytes, Rational}
import xyz.kd5ujc.scarab.consensus.BlockRef
import xyz.kd5ujc.scarab.consensus.state.{ChainDepState, Word32}
import xyz.kd5ujc.scarab.crypto.vrf.PraosVrfCertificate as Vrf
import xyz.kd5ujc.scarab.ledger.{
  EpochGeometry,
  GenDelegPair,
  PoolDistribution,
  PraosError,
  ProtocolParams,
  ProviderDefect,
  TPraosError,
  TestGeometry,
  Verdicts
}
import xyz.kd5ujc.scarab.consensus.LedgerForecast
import xyz.kd5ujc.scarab.ledger.rules.Globals
import xyz.kd5ujc.scarab.ledger.state.{Conway, EpochNo, EraTag, ShelleyBasedEra, SlotNo, WithOrigin}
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

  test("a pool with stake and no key, or a key and no stake, is the ledger's fault") {
    def judged[E <: EraTag](net: Net[E], change: PoolDistribution => PoolDistribution) =
      net.origin.extend(
        net.anchor(None, l => l.copy(pools = change(l.pools))),
        one.signed(net.era, net.fields(net.origin, 1))
      )
    def check[E <: EraTag](net: Net[E]): Unit =
      val incomplete = NoVerdict.Anchor(AnchorError.IncompletePool(one.id))
      assertEquals(noVerdict(judged(net, p => p.copy(vrf = p.vrf - one.id))), incomplete)
      assertEquals(noVerdict(judged(net, p => p.copy(stake = p.stake - one.id))), incomplete)
      // a pool the ledger does not have at all is the header's
      assert(
        judged(net, p => p.copy(stake = p.stake - one.id, vrf = p.vrf - one.id))
          .exists { case HeaderVerdict.Refused(_) => true; case _ => false }
      )
    check(Net(ShelleyBasedEra.SMary))
    check(net)
    // Praos looks for the counter first, which an issuer has after its first block
    val chain = net.grow(net.origin, one, 1)
    def later(change: PoolDistribution => PoolDistribution) =
      chain.extend(
        net.anchor(chain.tip, l => l.copy(pools = change(l.pools))),
        one.signed(net.era, net.fields(chain, 2))
      )
    assertEquals(
      noVerdict(later(p => p.copy(stake = p.stake - one.id))),
      NoVerdict.Anchor(AnchorError.IncompletePool(one.id))
    )
    assertEquals(
      refusal(later(p => p.copy(stake = p.stake - one.id, vrf = p.vrf - one.id))),
      HeaderRefusal.Praos(PraosError.IssuerWithoutStake(one.id))
    )
  }

  test("an active overlay slot of a ledger without genesis delegations") {
    val shelley = Net(ShelleyBasedEra.SShelley, geometry("0.5"))
    def judged(slot: Int) = shelley.origin.extend(
      shelley.anchor(None, l => l.copy(params = l.params.copy(d = Rational(1)))),
      one.signed(shelley.era, shelley.fields(shelley.origin, slot))
    )
    assertEquals(
      noVerdict(judged(2)),
      NoVerdict.Anchor(AnchorError.NoGenesisDelegations(2))
    )
    assertEquals(
      refusal(judged(3)),
      HeaderRefusal.TPraos(TPraosError.NotActiveOverlaySlot(3))
    )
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

  private val last = BigInt(2).pow(64) - 1

  /** A candidate at `slot` of a chain with this geometry, and its next header at `next`. */
  private def late(
      geometry: EpochGeometry,
      slot: BigInt,
      next: BigInt,
      number: BigInt = 1,
      named: Option[BigInt] = None
  ) =
    val far = Net(ShelleyBasedEra.SConway, geometry)
    val block = BlockRef(slot, bytes(8, 32), number)
    val state = Checkpoint.origin(far.context, genesisHash) match
      case Checkpoint.Origin(ChainState.Shelley(ChainDepState.Praos(praos), first)) =>
        ChainState.Shelley(
          ChainDepState.Praos(praos.copy(lastSlot = WithOrigin.At(right(SlotNo.fromBigInt(slot))))),
          first
        )
      case other => fail(s"$other")
    val start = right(Selection.start(far.context, Checkpoint.At(block, Era.Conway, state)))
    val chain = right(start.forkAt(block.point))
    // the number after the last does not fit a header, which then has any other
    val fields = far.fields(chain, next)
    chain.extend(
      far.anchor(Some(block)),
      one.signed(
        far.era,
        fields.copy(blockNo = named.getOrElse(if number == last then 0 else number + 1))
      )
    )

  test("what the reference computes in 64 bits, where it does not fit") {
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
    // the third epoch of three eighths of the range ends past it
    val eighth = BigInt(2).pow(61)
    val long = near.copy(epochLength = TestGeometry.slots((eighth * 3).toLong))
    assertEquals(
      noVerdict(late(long, eighth * 6 + 1, eighth * 6 + 2)),
      NoVerdict.OutOfRange(WideQuantity.NextEpoch, eighth * 9)
    )
    // a slot before the ledger's, whose parent has the last slot
    assertEquals(
      noVerdict(late(near, last, last - 1)),
      NoVerdict.OutOfRange(WideQuantity.NextSlot, last + 1)
    )
    assertEquals(
      noVerdict(late(near, 100, 101, number = last)),
      NoVerdict.OutOfRange(WideQuantity.NextBlockNumber, last + 1)
    )
    // and a wrong number is refused before the slot's successor is needed
    assertEquals(
      refusal(late(near, last, last - 1, named = Some(7))),
      HeaderRefusal.BlockNumber(7, 2)
    )
    // well inside, the same chain goes on
    valid(late(near, last - 1000, last - 999))
  }
