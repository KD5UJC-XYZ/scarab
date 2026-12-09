// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.rules

import munit.FunSuite
import xyz.kd5ujc.scarab.codec.{Bytes, Cbor, Rational, Value as CborValue}
import xyz.kd5ujc.scarab.ledger.*
import xyz.kd5ujc.scarab.ledger.era.rules.{PoolPredFailure, ShelleyPoolPredFailure}
import xyz.kd5ujc.scarab.ledger.state.*

/** Released f649f975 POOL (`Shelley/Rules/Pool.hs:228-262`, `Shelley/SoftForks.hs:14`), on the era
  * types. A pool's metadata that does not read as one is no era value: the era decoders refuse it
  * where they read the certificate.
  */
class PoolMetadataPredicateSuite extends FunSuite:
  private val owner = TestLedger.key()
  private def metadata(size: Int, urlSize: Int = 1): Bytes =
    Cbor
      .encode(
        CborValue.Arr(
          Vector(
            xyz.kd5ujc.scarab.codec.Node(CborValue.Text("u" * urlSize), Bytes.empty),
            xyz.kd5ujc.scarab.codec
              .Node(CborValue.ByteString(Bytes(Vector.fill(size)(1.toByte))), Bytes.empty)
          )
        )
      )
      .fold(e => fail(e.toString), identity)

  private def params(size: Int): PoolParams = PoolParams(
    owner.hash,
    Bytes(Vector.fill(32)(2.toByte)),
    0,
    1,
    Rational.zero,
    RewardAccount(0, owner.credential),
    Set(owner.hash),
    Bytes.empty,
    Some(metadata(size))
  )
  private val initial = Empty.ledgerState[Conway](TestLedger.params(10)).cert.pState
  private val pool = KeyHash.fromBytes[StakePool](owner.hash).fold(e => fail(s"$e"), identity)

  /** POOL of one era on the era types (Shelley's, which every era runs), its failures in their own
    * type.
    */
  private abstract class EraPool:
    type E <: EraTag
    def name: String
    def run(
        pp: ProtocolParams,
        p: PoolParams,
        state: PState
    ): Either[List[ShelleyPoolPredFailure[E]], PState]

  private def eraPool[E0 <: EraTag](
      n: String,
      params: ProtocolParams => Either[?, era.PParams[E0]]
  )(using
      era.EraPParams[E0],
      era.rules.InjectPool[E0],
      PoolPredFailure[E0] =:= ShelleyPoolPredFailure[E0]
  ): EraPool { type E = E0 } = new EraPool:
    type E = E0
    val name = n
    def run(pp: ProtocolParams, p: PoolParams, state: PState) =
      val env = era.rules.PoolEnv[E0](
        EpochNo.fromBigInt(5).fold(e => fail(s"$e"), identity),
        params(pp).fold(e => fail(s"parameters: $e"), identity)
      )
      era.EraCertsRun.poolIn[E0](
        TestLedger.globals,
        env,
        state,
        era.PoolCert.RegPool(Build.stakePoolParams(p))
      ) match
        case Left(defect) => fail(s"$name: a defect $defect")
        case Right(Left(failures)) =>
          Left(
            failures.toChain.toList.map(summon[PoolPredFailure[E0] =:= ShelleyPoolPredFailure[E0]])
          )
        case Right(Right((after, _))) => Right(after)

  private def shelleyLike[E0 <: EraTag](n: String)(using
      g: era.ShelleyGovStateRecord[E0],
      p: era.EraPParams[E0],
      i: era.rules.InjectPool[E0],
      ev: PoolPredFailure[E0] =:= ShelleyPoolPredFailure[E0]
  ) = eraPool[E0](n, g.pparams(_))

  private val shelley = shelleyLike[Shelley]("Shelley")
  private val allegra = shelleyLike[Allegra]("Allegra")
  private val mary = shelleyLike[Mary]("Mary")
  private val alonzo = shelleyLike[Alonzo]("Alonzo")
  private val babbage = shelleyLike[Babbage]("Babbage")
  private val conway = eraPool[Conway](
    "Conway",
    pp => era.conway.ConwayPParams.fromStored(pp).map(era.PParams[Conway](_))
  )

  /** The era whose usual version is `major`. */
  private def eraOf(major: Int): EraPool = major match
    case 2     => shelley
    case 3     => allegra
    case 4     => mary
    case 5 | 6 => alonzo
    case 7 | 8 => babbage
    case _     => conway

  test("only the metadata hash, rather than the encoded URL and metadata, is bounded") {
    for size <- Vector(0, 31, 32) do
      val p = params(size).copy(metadata = Some(metadata(size, 64)))
      assert(p.metadata.exists(_.size > 32))
      val state =
        conway.run(TestLedger.params(10), p, initial).fold(e => fail(e.toString), identity)
      assertEquals(state.stakePools.values.toVector.map(_.metadata), Vector(p.metadata))
    assert(conway.run(TestLedger.params(10), params(33).copy(metadata = None), initial).isRight)
  }

  test("metadata hashes over 32 are accepted through 4.0, refused from 4.1") {
    for major <- Vector(2, 3, 4, 5, 7, 9, 10, 11); minor <- Vector(0, 1) do
      val pp = TestLedger.params(major).copy(protocolMinor = minor)
      val e = eraOf(major)
      val result = e.run(pp, params(33), initial)
      if major < 4 || (major == 4 && minor == 0) then
        assert(result.isRight, s"${e.name} $major.$minor")
      else
        assertEquals(
          result,
          Left(List(ShelleyPoolPredFailure.PoolMedataHashTooBig[e.E](pool, 33))),
          s"${e.name} $major.$minor"
        )
  }

  test("metadata refusal applies to re-registration and leaves pools, future and VRFs unchanged") {
    val pp = TestLedger.params(11)
    val state = conway.run(pp, params(32), initial).fold(e => fail(e.toString), identity)
    val original = state
    for size <- Vector(33, 64, 256) do
      assertEquals(
        conway.run(pp, params(size), state),
        Left(List(ShelleyPoolPredFailure.PoolMedataHashTooBig[Conway](pool, size)))
      )
      assertEquals(state, original)
    val next = conway.run(pp, params(31), state).fold(e => fail(e.toString), identity)
    assertEquals(
      next.future.values.toVector.map(_.metadata.map(_.bytes)),
      Vector(Some(metadata(31)))
    )
  }

  // POOL records the network, the metadata and the cost in that order (`Shelley/Rules/Pool.hs:
  // 228-262`, cardano-ledger f649f975) and the reference reports them last recorded first
  // (`Extended.hs:708`; `Judgment.flatten`)
  test("malformed metadata is the decoder's typed refusal, not a size predicate's") {
    // `[url, hash]` read as an array of two (`PoolMetadata`'s decoder); an empty array is no
    // metadata, which no era's decoder reads
    val registration = TestLedger.tx(
      TestLedger.body(
        "metadata",
        Vector(TestLedger.txIn(1)),
        Vector(TestLedger.out(owner.address(), 5)),
        1,
        ttl = Some(9),
        certificates = Vector(
          TestLedger.Cert
            .RegisterPool(params(33).copy(metadata = Some(Bytes(Vector(0x80.toByte)))))
        )
      ),
      Vector.empty
    )
    val refused = Left(
      xyz.kd5ujc.scarab.ledger.era.EraTxError
        .Decode(LedgerDecodeError.ArrayLength(DecodeField.PoolMetadata, 2, 0))
    )
    def read[E <: EraTag](using o: xyz.kd5ujc.scarab.ledger.era.PreConwayPool.Of[E]) =
      o.decode(xyz.kd5ujc.scarab.ledger.era.PreConwayPool.partsOf[E](registration, Vector.empty))
        .map(_ => ())
    assertEquals(read[Shelley], refused)
    assertEquals(read[Babbage], refused)
  }

  test("network, metadata and cost are each refused for a multiply invalid registration") {
    val pp = TestLedger.params(11).copy(minPoolCost = 10)
    val p = params(33).copy(cost = 0)
    val tooBig = ShelleyPoolPredFailure.PoolMedataHashTooBig[Conway](pool, 33)
    val cost =
      ShelleyPoolPredFailure.StakePoolCostTooLowPOOL[Conway](era.Mismatch(Coin(0), Coin(10)))
    assertEquals(conway.run(pp, p, initial), Left(List(cost, tooBig)))
    val wrong = p.copy(rewardAccount = p.rewardAccount.copy(network = 1))
    assertEquals(
      conway.run(pp, wrong, initial),
      Left(
        List(
          cost,
          tooBig,
          ShelleyPoolPredFailure
            .WrongNetworkPOOL[Conway](era.Mismatch(Network.Mainnet, Network.Testnet), pool)
        )
      )
    )
  }

  test("signed LEDGER admission enforces metadata before spending inputs or paying pool deposits") {
    // Conway's LEDGER on the era types, on transactions with true bytes
    // ([[era.conway.ConwayTestKit.ledger]])
    import xyz.kd5ujc.scarab.ledger.era.conway.ConwayTestKit
    val pp = TestLedger.params(10)
    val input = TestLedger.txIn(89)
    val funds = BigInt(1000000000)
    val funded =
      NativeRules.stateUnder[Conway](pp, Vector(input -> ConwayTestKit.out(owner.address(), funds)))
    val fee = ConwayTestKit.maxFee(pp)
    def transaction(size: Int) = ConwayTestKit.tx(
      ConwayTestKit.Body(
        Vector(input),
        Vector(ConwayTestKit.out(owner.address(), funds - pp.poolDeposit - fee)),
        fee,
        certificates = Vector(TestLedger.Cert.RegisterPool(params(size)))
      ),
      Vector(owner)
    )
    def admit(tx: ConwayTestKit.Built) = ConwayTestKit.ledger(funded, tx, TestLedger.env)
    val bad = transaction(33)
    val original = bad.parts
    assertEquals(
      admit(bad),
      Left(
        Vector(
          ConwayTestKit.Fails.pool(
            era.rules.ShelleyPoolPredFailure.PoolMedataHashTooBig(
              Convert.keyHash[StakePool](owner.hash).fold(e => fail(s"$e"), identity),
              33
            )
          )
        )
      )
    )
    assertEquals(bad.parts, original)
    val accepted = admit(transaction(32)).fold(e => fail(s"refused: $e"), _.es.ls)
    assertEquals(accepted.utxo.deposited.value, pp.poolDeposit)
    assertEquals(accepted.utxo.fees.value, fee)
    assert(!accepted.utxo.utxo.utxo.contains(input))
    assertEquals(accepted.cert.pState.stakePools.size, 1)
  }
