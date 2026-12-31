// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.consensus.engine

import munit.FunSuite
import xyz.kd5ujc.scarab.consensus.{ForkTrigger, HardForkConfig, LedgerForecast}
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.crypto.vrf.PraosVrfCertificate as Vrf
import xyz.kd5ujc.scarab.ledger.{EnvelopeError, PoolDistribution, TestGeometry, Verdicts}
import xyz.kd5ujc.scarab.consensus.state.Word32
import xyz.kd5ujc.scarab.ledger.state.{
  Build,
  Conway,
  EpochNo,
  EraTag,
  FuturePParams,
  ShelleyBasedEra
}
import xyz.kd5ujc.scarab.ledger.rules.EraNes
import xyz.kd5ujc.scarab.protocol.Era

/** How far a ledger reaches, what comes first at its edges, and which era it forecasts. */
class ForecastSuite extends FunSuite:
  import HeaderKit.*

  // every slot is active, so the window is of 15 slots
  private val net = Net(ShelleyBasedEra.SConway)

  private def after(chain: Candidate) = chain.tip

  test("the origin's ledger reaches the slots before its window's end, exclusively") {
    def at(slot: Int) =
      net.origin.extend(net.anchor(None), one.signed(net.era, net.fields(net.origin, slot)))
    valid(at(0))
    valid(at(14))
    assertEquals(noVerdict(at(15)), NoVerdict.BeyondForecast(15, 15))
  }

  test("a ledger behind the parent gives the same verdict, up to the last slot of its range") {
    val anchor = net.grow(net.origin, one, 1)
    val chain = net.grow(anchor, one, 5, 10)
    def from(tip: Candidate, slot: Int) =
      chain.extend(net.anchor(after(tip)), one.signed(net.era, net.fields(chain, slot)))
    val expected = valid(from(chain, 16))
    val behind = valid(from(anchor, 16))
    assertEquals(behind.tip, expected.tip)
    assertEquals(
      right(behind.checkpoint(Points.of(behind.tip))),
      right(expected.checkpoint(Points.of(expected.tip)))
    )
    // 1 + 1 + 15
    assertEquals(noVerdict(from(anchor, 17)), NoVerdict.BeyondForecast(17, 17))
    valid(from(chain, 17))
  }

  test("a wrong number comes before a stale slot, and the range before both") {
    val anchor = net.grow(net.origin, one, 1)
    val chain = net.grow(anchor, one, 10)
    def header(slot: Int) =
      one.signed(net.era, net.fields(chain, slot).copy(blockNo = 7))
    assertEquals(
      refusal(chain.extend(net.anchor(after(anchor)), header(5))),
      HeaderRefusal.BlockNumber(7, 2)
    )
    assertEquals(
      noVerdict(chain.extend(net.anchor(after(anchor)), header(17))),
      NoVerdict.BeyondForecast(17, 17)
    )
  }

  test("a slot before the ledger's is refused by the envelope") {
    val chain = net.grow(net.origin, one, 10)
    def judged(change: Boolean) =
      val fields = net.fields(chain, 5)
      chain.extend(
        net.anchor(after(chain)),
        one.signed(net.era, if change then fields.copy(blockNo = 7) else fields)
      )
    assertEquals(refusal(judged(change = false)), HeaderRefusal.SlotNumber(5, 11))
    assertEquals(refusal(judged(change = true)), HeaderRefusal.BlockNumber(7, 1))
  }

  test("a ledger can be in an earlier epoch than its block, and in no later one") {
    val chain = net.grow(net.origin, one, 14, 29, 44, 59, 74, 89, 104)
    def in(epoch: Long) =
      chain.extend(
        net.anchor(after(chain), _.copy(epoch = EpochNo.fromUnsigned(epoch))),
        one.signed(net.era, net.fields(chain, 105))
      )
    valid(in(0))
    valid(in(1))
    assertEquals(noVerdict(in(2)), NoVerdict.Anchor(AnchorError.LaterEpoch(2, 1)))
  }

  test("a Conway header two major versions ahead of the ledger is valid") {
    val fields = net.fields(net.origin, 1)
    assertEquals(net.params.protocolMajor, BigInt(9))
    valid(
      net.origin.extend(
        net.anchor(None),
        one.signed(net.era, fields.copy(protocolVersion = (BigInt(11), BigInt(0))))
      )
    )
  }

  test("two eras configured to start together: a forecast from before both enters the first") {
    val both = HardForkConfig.fromEpochs(Map(Era.Allegra -> BigInt(1), Era.Mary -> BigInt(1)))
    val shelley = Net(ShelleyBasedEra.SShelley, forks = Some(both))
    val chain = shelley.grow(shelley.origin, one, 14, 29, 44, 59, 74, 89, 99)
    def of(era: Era) =
      chain.extend(
        shelley.anchor(after(chain)),
        one.signed(era, shelley.fields(chain, 100, in = era))
      )
    assertEquals(valid(of(Era.Allegra)).tip.map(_.slot), Some(BigInt(100)))
    assertEquals(
      refusal(of(Era.Mary)),
      HeaderRefusal.Envelope(EnvelopeError.WrongEra(Era.Mary, Era.Allegra, 1, 2))
    )
  }

  /** The crypto module's verifiers, but for TPraos's proofs of the pool `two`. */
  private val throwing: Verdicts = new Verdicts:
    export Verdicts.Direct.{keyHash, opCert, praosVrf, takePrepared, witness}
    def tpraosVrf(alpha: Bytes, vkey: Bytes, proof: Bytes, output: Bytes): Vrf.Result =
      if vkey == two.vrfKey then throw IllegalStateException("broken")
      else Verdicts.Direct.tpraosVrf(alpha, vkey, proof, output)

  /** On epochs of 10 slots, where a forecast reaches 15: the era of `next` from epoch 1 and `third`
    * from epoch 2, a block of each, and the first era's ledger, which still reaches slot 23 and
    * forecasts the second era there.
    */
  private def behind[A <: EraTag, B <: EraTag](
      first: ShelleyBasedEra[A],
      next: ShelleyBasedEra[B],
      third: Era,
      last: Pool
  ): Unit =
    val second = EraNes.eraOf(next)
    val earlier =
      Era.values.filter(e => e != Era.Byron && e != Era.Shelley && e.ordinal < second.ordinal)
    val forks = HardForkConfig.fromEpochs(
      earlier.map(_ -> BigInt(0)).toMap ++ Map(second -> BigInt(1), third -> BigInt(2))
    )
    val short = geometry().copy(epochLength = TestGeometry.slots(10))
    val net = Net(first, short, forks = Some(forks), verdicts = throwing)
    val later = Net(next, short, forks = Some(forks), verdicts = throwing)
    val origin = net.grow(net.origin, one, 8)
    val old = net.anchor(after(origin))
    val entered =
      valid(origin.extend(old, one.signed(second, net.fields(origin, 10, in = second))))
    val further = valid(
      entered.extend(
        later.anchor(after(entered)),
        one.signed(third, net.fields(entered, 20, in = third))
      )
    )
    // the reference checks the envelope before it reads the state
    refusal(further.extend(old, one.signed(third, net.fields(further, 21, in = third)))) match
      case HeaderRefusal.Envelope(EnvelopeError.WrongEra(of, expected, _, _)) =>
        assertEquals((of, expected), (third, second))
      case other => fail(s"$other")
    // proved with the nonce after `entered`: a state cannot be taken back to the second era
    val tip = after(further).getOrElse(fail("no block"))
    val fields = net
      .fields(entered, 21, last, in = second)
      .copy(blockNo = tip.blockNo + 1, prevHash = Some(tip.hash))
    assertEquals(
      noVerdict(further.extend(old, last.signed(second, fields))),
      NoVerdict.Anchor(AnchorError.BehindParent(second, third))
    )
    // but what the ledger itself throws stays its own
    val cause = IllegalStateException("broken")
    val under = net.ledger(after(origin))
    val broken = new LedgerForecast[A]:
      export under.{definiteUpdateMajor, epoch, era, forecastParams, genDelegsAt}
      def leaderPools(nextEpoch: Boolean): PoolDistribution = throw cause
    val unread = LedgerAnchor.Shelley(after(origin), broken, Word32.fromUnsigned(0))
    assertEquals(
      noVerdict(further.extend(unread, last.signed(second, fields))),
      NoVerdict.Thrown(cause)
    )

  test("a ledger whose forecast is in an era before the parent's gives no verdict") {
    behind(ShelleyBasedEra.SShelley, ShelleyBasedEra.SAllegra, Era.Mary, one)
    // nor does a verifier that throws hide it
    behind(ShelleyBasedEra.SShelley, ShelleyBasedEra.SAllegra, Era.Mary, two)
    // the parent's state is Praos's and the forecast's era runs TPraos
    behind(ShelleyBasedEra.SMary, ShelleyBasedEra.SAlonzo, Era.Babbage, one)
  }

  /** `chain` in the last slot of epoch 0, whose definite update is to `major`. */
  private def update[E <: EraTag](
      net: Net[E],
      next: Era,
      blocks: Int
  ): Either[NoVerdict, HeaderVerdict] =
    val major = BigInt(HardForkConfig.eraProtVerLow(next))
    val chain = net.grow(net.origin, one, 14, 29, 44, 59, 74, 89, 99)
    chain.extend(
      net.anchor(after(chain), _.copy(definiteUpdateMajor = Some(major)), afterVoting = blocks),
      one.signed(next, net.fields(chain, 100, in = next))
    )

  test("an era entered by version needs k blocks after the voting deadline") {
    val alonzo = Net(ShelleyBasedEra.SAlonzo)
    assertEquals(alonzo.context.forks.triggers(Era.Babbage), ForkTrigger.AtVersion(7))
    valid(update(alonzo, Era.Babbage, blocks = 5))
    assertEquals(
      refusal(update(alonzo, Era.Babbage, blocks = 4)),
      HeaderRefusal.Envelope(EnvelopeError.WrongEra(Era.Babbage, Era.Alonzo, 1, 5))
    )
    valid(update(Net(ShelleyBasedEra.SBabbage), Era.Conway, blocks = 5))
  }

  test("a potential update's limits count only from the next epoch's slot of no return") {
    // an anchor in epoch 0 reaches the last 30 slots of epoch 1 only from the epoch's own block, the
    // first after an epoch without blocks, which leaves the ledger behind
    val chain = net.grow(net.origin, one, 14, 29, 44, 59, 74, 89, 99, 114, 129, 144, 159)
    val before = Build.nes[Conway](0, net.params)
    val larger = net.params.copy(maxBlockBodySize = 90000)
    val gov =
      before.es.ls.utxo.gov.copy(futurePParams = FuturePParams.PotentialPParamsUpdate(Some(larger)))
    val state = before.copy(
      es = before.es.copy(ls = before.es.ls.copy[Conway](utxo = before.es.ls.utxo.copy(gov = gov)))
    )
    // the state's own distribution has no pool: the limits are read before it
    def judged(slot: Int) = chain.extend(
      LedgerAnchor.ofState(chain.tip, ShelleyBasedEra.SConway, state, Word32.fromUnsigned(0)),
      one.signed(net.era, net.fields(chain, slot).copy(bodySize = 80000))
    )
    assertEquals(
      refusal(judged(169)),
      HeaderRefusal.Envelope(EnvelopeError.BlockSizeTooLarge(80000, 65536))
    )
    refusal(judged(170)) match
      case HeaderRefusal.Praos(_) => ()
      case other                  => fail(s"$other")
  }
