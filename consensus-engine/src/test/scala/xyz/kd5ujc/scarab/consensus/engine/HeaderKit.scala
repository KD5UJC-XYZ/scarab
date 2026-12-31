// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.consensus.engine

import java.time.Instant
import munit.Assertions.fail
import xyz.kd5ujc.scarab.codec.{Bytes, Rational}
import xyz.kd5ujc.scarab.consensus.{BlockRef, HardForkConfig, LedgerForecast, Praos, TPraos}
import xyz.kd5ujc.scarab.consensus.state.Word32
import xyz.kd5ujc.scarab.crypto.Blake2b
import xyz.kd5ujc.scarab.crypto.kes.Sum6KesSigning
import xyz.kd5ujc.scarab.crypto.vrf.{Draft03Prover, PraosVrfCertificate}
import xyz.kd5ujc.scarab.ledger.{
  EpochGeometry,
  GenDelegPair,
  Header,
  HeaderBodyEncoding,
  HeaderVrf,
  KesParameters,
  LedgerGlobals,
  PoolDistribution,
  ProtocolParams,
  SystemStart,
  TestGeometry,
  TestLedger,
  Verdicts,
  VrfCert
}
import xyz.kd5ujc.scarab.ledger.rules.{EraNes, Globals}
import xyz.kd5ujc.scarab.ledger.state.{Coin, EpochNo, EraTag, Hash32, Network, ShelleyBasedEra}
import xyz.kd5ujc.scarab.protocol.{Era, ReferenceBuild}

/** Headers that pools really forge and sign, in any Shelley-based era, on the ledgers a test gives.
  */
object HeaderKit:
  def right[E, A](result: Either[E, A]): A = result.fold(e => fail(s"$e"), identity)

  def bytes(n: Int, size: Int): Bytes = Bytes(Vector.fill(size)(n.toByte))

  val genesisHash: Hash32 = right(Hash32.fromBytes(Blake2b.hash256.hash(bytes(7, 1))))

  /** Epochs of 100 slots and k = 5. With every slot active the forecast reaches 15 slots. */
  def geometry(activeSlots: String = "1.0"): EpochGeometry =
    TestGeometry(Instant.EPOCH, 1000, 100, 5, activeSlots)

  def globals(of: EpochGeometry): LedgerGlobals = LedgerGlobals(
    TestLedger.Supply,
    of.epochSize,
    of.activeSlotsCoeff.rational,
    network = Network.Testnet,
    systemStart = SystemStart(of.systemStart),
    stabilityWindow = of.stabilityWindow.toBigInt,
    firstEpoch = of.firstShelleyEpoch,
    referenceBuild = ReferenceBuild.Release11_1,
    alonzo = TestLedger.alonzoUpgrade,
    kes = KesParameters.Mainnet
  )

  /** Every era up to `era` entered at the origin, and those after it by version. */
  def startingIn(era: Era): HardForkConfig =
    HardForkConfig.fromEpochs(
      Era.values
        .filter(e => e.ordinal > Era.Shelley.ordinal && e.ordinal <= era.ordinal)
        .map(_ -> BigInt(0))
        .toMap
    )

  /** A pool with its keys: the same ones for the same seed. */
  final class Pool(seed: Int):
    val cold: TestLedger.Key = TestLedger.key(seed.toByte)
    private val kes = right(Sum6KesSigning.generate(bytes(seed, 32)))
    private val vrf = right(Draft03Prover.SigningKey.fromSeed(bytes(seed + 50, 32)))

    def id: Bytes = cold.hash
    def vrfKey: Bytes = vrf.publicKey
    def vrfHash: Bytes = Blake2b.hash256.hash(vrfKey)
    def prove(alpha: Bytes): VrfCert =
      val proved = right(vrf.prove(alpha))
      VrfCert(proved.output, proved.proof)

    /** A certificate of the pool's hot key, signed by its cold key. */
    def certificate(sequence: BigInt, kesPeriod: BigInt = 0): Header.OpCert =
      def be8(n: BigInt) = Vector.tabulate(8)(i => ((n >> (8 * (7 - i))) & 255).toByte)
      val signable = Bytes(kes.verificationKey.value ++ be8(sequence) ++ be8(kesPeriod))
      Header.OpCert(kes.verificationKey, sequence, kesPeriod, cold.sign(signable))

    /** A header of these fields, signed by the hot key in its first period. */
    def signed(era: Era, fields: HeaderBodyEncoding.Fields): EncodedHeader =
      val body = HeaderBodyEncoding.encode(fields)
      encoded(era, body, right(kes.sign(body)))

  /** `[body, signature]`, the signature of 448 bytes. */
  def encoded(era: Era, body: Bytes, signature: Bytes): EncodedHeader =
    assertEquals(signature.size, 448)
    EncodedHeader(
      era,
      Bytes(
        (0x82.toByte +: body.value) ++ Vector(0x59.toByte, 0x01.toByte, 0xc0.toByte) ++
          signature.value
      )
    )

  private def assertEquals(a: Int, b: Int): Unit = munit.Assertions.assertEquals(a, b)

  /** A distribution of these shares of the stake. */
  def distribution(shares: (Pool, Rational)*): PoolDistribution = PoolDistribution(
    shares.map((p, share) => p.id -> PoolDistribution.Stake(share, 1)).toMap,
    shares.map((p, _) => p.id -> p.vrfHash).toMap,
    Coin.oneNonZero
  )

  /** A ledger as the header rules read it, each part as given. */
  final case class Ledger[E <: EraTag](
      era: ShelleyBasedEra[E],
      epoch: EpochNo,
      pools: PoolDistribution,
      params: ProtocolParams,
      definiteUpdateMajor: Option[BigInt] = None,
      delegations: Map[Bytes, GenDelegPair] = Map.empty
  ) extends LedgerForecast[E]:
    def leaderPools(nextEpoch: Boolean): PoolDistribution = pools
    def forecastParams(globals: Globals, slot: BigInt): ProtocolParams = params
    def genDelegsAt(slot: BigInt): Map[Bytes, GenDelegPair] = delegations

  val one: Pool = Pool(1)
  val two: Pool = Pool(2)

  /** A chain that starts in `era`, of two pools with half the stake each. */
  final case class Net[E <: EraTag](
      witness: ShelleyBasedEra[E],
      geometry: EpochGeometry = HeaderKit.geometry(),
      rollbackLimit: Int = 5,
      forks: Option[HardForkConfig] = None,
      pools: PoolDistribution = distribution(one -> Rational(1, 2), two -> Rational(1, 2)),
      verdicts: Verdicts = Verdicts.Direct
  ):
    val era: Era = EraNes.eraOf(witness)
    val params: ProtocolParams = TestLedger.params(HardForkConfig.eraProtVerLow(era))

    val context: ConsensusContext = right(
      ConsensusContext.of(
        globals(geometry),
        geometry,
        forks.getOrElse(startingIn(era)),
        rollbackLimit,
        verdicts = verdicts
      )
    )

    def start: Selection = startOf(genesisHash)

    def startOf(genesis: Hash32): Selection =
      right(Selection.start(context, Checkpoint.origin(context, genesis)))

    def origin: Candidate = right(start.forkAt(Points.of(None)))

    def ledger(tip: Option[BlockRef]): Ledger[E] =
      val epoch = tip.fold(BigInt(0))(t => geometry.epochOf(t.slot))
      Ledger(witness, right(EpochNo.fromBigInt(epoch)), pools, params)

    def anchor(
        tip: Option[BlockRef],
        change: Ledger[E] => Ledger[E] = identity,
        afterVoting: Int = 0
    ): LedgerAnchor =
      LedgerAnchor.Shelley(tip, change(ledger(tip)), Word32.fromUnsigned(afterVoting))

    /** The fields `pool` forges at `slot` on `chain`. */
    def fields(
        chain: Candidate,
        slot: BigInt,
        pool: Pool = one,
        in: Era = era,
        sequence: BigInt = 0
    ): HeaderBodyEncoding.Fields =
      val nonce =
        Praos
          .tick(chain.chain.tip.standing.protocol, in, geometry.epochOf(slot))
          .epochNonce
      val vrf =
        if in.usesTPraos then
          HeaderVrf.TPraos(
            pool.prove(TPraos.seed(TPraos.SeedEta, slot, nonce)),
            pool.prove(TPraos.seed(TPraos.SeedL, slot, nonce))
          )
        else
          HeaderVrf.Praos(
            pool.prove(right(PraosVrfCertificate.alpha(right(Praos.vrfInput(nonce, slot)))))
          )
      HeaderBodyEncoding.Fields(
        blockNo = chain.tip.fold(BigInt(0))(_.blockNo + 1),
        slot = slot,
        prevHash = chain.tip.map(_.hash),
        issuerVkey = pool.cold.vkey,
        vrfVkey = pool.vrfKey,
        vrf = vrf,
        bodySize = 100,
        bodyHash = bytes(9, 32),
        opCert = pool.certificate(sequence, slot / KesParameters.Mainnet.slotsPerPeriod.toBigInt),
        protocolVersion = (BigInt(HardForkConfig.eraProtVerLow(in)), BigInt(0))
      )

    /** `chain` with a block of `pool` in each of `slots`, each judged from the ledger after its
      * parent.
      */
    def grow(chain: Candidate, pool: Pool, slots: BigInt*): Candidate =
      slots.foldLeft(chain)((c, slot) =>
        valid(c.extend(anchor(c.tip), pool.signed(era, fields(c, slot, pool))))
      )

  def valid(verdict: Either[NoVerdict, HeaderVerdict]): Candidate = verdict match
    case Right(HeaderVerdict.Valid(next)) => next
    case other                            => fail(s"not valid: $other")

  def refusal(verdict: Either[NoVerdict, HeaderVerdict]): HeaderRefusal = verdict match
    case Right(HeaderVerdict.Refused(error)) => error
    case other                               => fail(s"not refused: $other")

  def noVerdict(verdict: Either[NoVerdict, HeaderVerdict]): NoVerdict = verdict match
    case Left(why)    => why
    case Right(other) => fail(s"a verdict: $other")
