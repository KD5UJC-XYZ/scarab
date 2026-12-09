// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger

import xyz.kd5ujc.scarab.ledger.state.Network
import xyz.kd5ujc.scarab.codec.Rational
import xyz.kd5ujc.scarab.plutus.ExUnits
import java.security.{KeyPair, KeyPairGenerator, Signature}
import xyz.kd5ujc.scarab.crypto.Blake2b
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.ledger.rules.Globals
import xyz.kd5ujc.scarab.ledger.state.ShelleyBasedEra

/** Builders for ledger rule tests: parameters per era, funded states, keys that really sign, and
  * transactions assembled as values (no CBOR).
  */
object TestLedger:
  final case class Key(pair: KeyPair):
    val vkey: Bytes = Bytes.fromArray(pair.getPublic.getEncoded.takeRight(32))
    val hash: Bytes = Blake2b.hash224.hash(vkey)
    def sign(message: Bytes): Bytes =
      val s = Signature.getInstance("Ed25519")
      s.initSign(pair.getPrivate)
      s.update(message.toArray)
      Bytes.fromArray(s.sign())
    def witness(id: Bytes): (Bytes, Bytes) = vkey -> sign(id)
    def credential: Credential = Credential.Key(hash)
    def address(network: Int = 0): Address =
      Address.decode(Bytes(((0x60 | network).toByte) +: hash.value)).toOption.get
    def baseAddress(stake: Key, network: Int = 0): Address =
      Address
        .decode(Bytes(((0x00 | network).toByte) +: (hash.value ++ stake.hash.value)))
        .toOption
        .get

  def key(): Key = Key(KeyPairGenerator.getInstance("Ed25519").generateKeyPair())

  /** The key whose 32-byte seed is `seed` repeated: the same key on every run, for a test whose
    * expected values are recorded.
    */
  def key(seed: Byte): Key =
    val fixed = new java.security.SecureRandom:
      override def nextBytes(bytes: Array[Byte]): Unit = java.util.Arrays.fill(bytes, seed)
    val generator = KeyPairGenerator.getInstance("Ed25519")
    generator.initialize(java.security.spec.NamedParameterSpec.ED25519, fixed)
    Key(generator.generateKeyPair())

  /** A Conway parameter update of fields given by key and their encoded values, read by the Conway
    * decoder; a field it refuses fails the test.
    */
  def conwayUpdateOf(fields: (Int, Bytes)*): ConwayParamUpdate =
    ConwayParamUpdate
      .fromEncoded(fields.toVector.map((k, v) => BigInt(k) -> v))
      .fold(e => munit.Assertions.fail(s"Conway update: ${e.message}"), identity)

  /** A Conway parameter update of unsigned integer fields, each value in its shortest encoding. */
  def conwayUpdate(fields: (Int, BigInt)*): ConwayParamUpdate =
    conwayUpdateOf(fields.map((k, v) => k -> uintBytes(v))*)

  /** The shortest encoding of an unsigned integer. */
  def uintBytes(v: BigInt): Bytes =
    xyz.kd5ujc.scarab.codec.Cbor
      .encode(xyz.kd5ujc.scarab.codec.Value.UInt(v))
      .fold(e => munit.Assertions.fail(s"uint $v: ${e.message}"), identity)

  /** The era that runs at a protocol major version on the public networks, each era at its usual
    * version (Alonzo 5 and 6, Babbage 7 and 8, Conway 9 to 11, Dijkstra 12): the era of a case
    * recorded on one of them, or of a test written against the version alone. Tests of an era at
    * another version pass their era independently.
    */
  def usualEra(protocolMajor: Int): ShelleyBasedEra[?] =
    if protocolMajor <= 2 then ShelleyBasedEra.SShelley
    else if protocolMajor == 3 then ShelleyBasedEra.SAllegra
    else if protocolMajor == 4 then ShelleyBasedEra.SMary
    else if protocolMajor <= 6 then ShelleyBasedEra.SAlonzo
    else if protocolMajor <= 8 then ShelleyBasedEra.SBabbage
    else if protocolMajor <= 11 then ShelleyBasedEra.SConway
    else ShelleyBasedEra.SDijkstra

  def params(protocolMajor: Int): ProtocolParams =
    // none before Babbage (the mirror holds none)
    ProtocolParams(
      minFeeA = 1,
      minFeeB = 100,
      maxTxSize = 16384,
      maxBlockBodySize = 65536,
      maxValueSize = 5000,
      coinsPerUTxOByte = if protocolMajor >= 7 then 4310 else 0,
      keyDeposit = 2000000,
      poolDeposit = 500000000,
      eMax = 18,
      nOpt = 3,
      a0 = Rational(3, 10),
      rho = Rational(3, 1000),
      tau = Rational(1, 5),
      minPoolCost = 0,
      protocolMajor = protocolMajor,
      drepDeposit = 0,
      drepActivity = 0,
      govActionDeposit = 0,
      govActionLifetime = 0,
      minFeeRefScriptCostPerByte = Rational.zero,
      minUTxOValue = 1000000,
      coinsPerUTxOWord = 34482,
      priceMem = Rational(577, 10000),
      priceSteps = Rational(721, 10000000),
      maxTxExUnits = ExUnits(10000000, 10000000000L),
      maxBlockExUnits = ExUnits(50000000, 40000000000L),
      collateralPercentage = 150,
      maxCollateralInputs = 3,
      costModels = Map(0 -> Vector(1, 2, 3), 1 -> Vector(4, 5, 6, 7))
    )

  /** The Alonzo genesis's upgrade of the rule tests ([[LedgerGlobals.alonzo]]): the one whose
    * upgrade of Mary's parameters gives the Alonzo fields of [[params]] (the cost per word, the
    * prices, the units, the largest value and the collateral), its PlutusV1 cost model language 0's
    * of [[params]]. A Mary state of [[params]] enters Alonzo with those fields, and with language
    * 0's cost model only.
    */
  val alonzoUpgrade: era.alonzo.UpgradeAlonzoPParams[era.Identity] =
    val stored = params(5)
    (for
      pp <- era.alonzo.AlonzoPParams.fromStored(stored).left.map(e => s"$e")
      v1 <- era.CostModel
        .lookupCostModel[era.Language.PlutusV1](pp.costModels)
        .toRight("no PlutusV1 cost model")
    yield era.alonzo.UpgradeAlonzoPParams[era.Identity](
      pp.coinsPerUTxOWord,
      v1,
      pp.prices,
      pp.maxTxExUnits.unOrdExUnits,
      pp.maxBlockExUnits.unOrdExUnits,
      pp.maxValSize,
      pp.collateralPercentage,
      pp.maxCollateralInputs
    )).fold(why => sys.error(s"the test parameters' Alonzo fields: $why"), identity)

  val Supply: BigInt = 45000000000000000L

  /** The era history the rule tests run in: epochs of 100 slots, one second each, k = 2, f = 1/2.
    */
  val geometry: EpochGeometry =
    EpochGeometry
      .checked(
        java.time.Instant.EPOCH,
        1000L,
        TestGeometry.slots(100L),
        TestGeometry.k(2),
        TestGeometry.f("0.5")
      )
      .fold(e => sys.error(e.message), identity)

  /** The constants of the rules over [[geometry]]. */
  val globals: Globals =
    Globals(
      LedgerGlobals(
        Supply,
        100,
        Rational(1, 2),
        network = Network.Testnet,
        systemStart = xyz.kd5ujc.scarab.ledger.SystemStart(java.time.Instant.EPOCH),
        updateQuorum = xyz.kd5ujc.scarab.ledger.state.Word64.fromUnsigned(2L),
        alonzo = alonzoUpgrade,
        kes = xyz.kd5ujc.scarab.ledger.KesParameters.Mainnet
      ),
      geometry
    )

  def txIn(n: Int): TxIn = TxIn(Blake2b.hash256.hash(Bytes(Vector(n.toByte))), 0)

  val env: TxEnv =
    TxEnv(
      slot = 1000,
      epoch = 5,
      network = 0,
      firstSlotNextEpoch = 5000,
      stabilityWindow = 100,
      updateQuorum = xyz.kd5ujc.scarab.ledger.state.Word64.fromUnsigned(2L),
      clock = Some(PosixClock.Total(slot => slot * 1000 + 1596059091000L)),
      evaluator = xyz.kd5ujc.scarab.plutus.ScarabEvaluator.default,
      decoder = xyz.kd5ujc.scarab.plutus.ScarabEvaluator.defaultDecoder
    )

  /** An evaluator whose verdict is fixed: every script succeeds or every script fails. */
  def scripted(succeeds: Boolean): xyz.kd5ujc.scarab.plutus.ScriptEvaluator[cats.Id] =
    _ =>
      if succeeds then xyz.kd5ujc.scarab.plutus.EvalResult.Success(ExUnits(1, 1), Vector.empty)
      else
        xyz.kd5ujc.scarab.plutus.EvalResult
          .Failure(
            xyz.kd5ujc.scarab.plutus.EvalFailure.Script(
              xyz.kd5ujc.scarab.plutus.ScriptFailure.Uplc(
                xyz.kd5ujc.scarab.uplc.ledger.EvaluationError.InvalidReturnValue,
                Vector.empty
              )
            ),
            ExUnits(1, 1),
            Vector.empty
          )

  /** An evaluator that runs `underlying` and counts the scripts it is asked to run, by outcome:
    * what a test asserts of the scripts a rule evaluated, which the evaluator's interface returns
    * one result at a time.
    */
  final class Counting(underlying: xyz.kd5ujc.scarab.plutus.ScriptEvaluator[cats.Id])
      extends xyz.kd5ujc.scarab.plutus.ScriptEvaluator[cats.Id]:
    private val succeeded = java.util.concurrent.atomic.AtomicLong(0)
    private val failed = java.util.concurrent.atomic.AtomicLong(0)
    def evaluate(
        request: xyz.kd5ujc.scarab.plutus.EvalRequest
    ): xyz.kd5ujc.scarab.plutus.EvalResult =
      val result = underlying.evaluate(request)
      val _ = result match
        case xyz.kd5ujc.scarab.plutus.EvalResult.Success(_, _)    => succeeded.incrementAndGet()
        case xyz.kd5ujc.scarab.plutus.EvalResult.Failure(_, _, _) => failed.incrementAndGet()
      result

    /** The scripts run so far that succeeded, and those that failed. */
    def counts: (Long, Long) = (succeeded.get, failed.get)

  enum Pot:
    case Reserves, Treasury

  enum Cert:
    case Register(credential: Credential, deposit: Option[BigInt])
    case Unregister(credential: Credential, refund: Option[BigInt])
    case Delegate(
        credential: Credential,
        pool: Option[Bytes],
        drep: Option[DRep],
        deposit: Option[BigInt]
    )
    case RegisterPool(params: PoolParams)
    case RetirePool(pool: Bytes, epoch: BigInt)
    case GenesisDelegate(genesis: Bytes, delegate: Bytes, vrf: Bytes)
    case MoveRewards(pot: Pot, transfer: Either[BigInt, Map[Credential, BigInt]])
    case CommitteeAuthorize(cold: Credential, hot: Credential)
    case CommitteeResign(cold: Credential, anchor: Option[Anchor])
    case RegisterDRep(credential: Credential, deposit: BigInt, anchor: Option[Anchor])
    case UnregisterDRep(credential: Credential, refund: BigInt)
    case UpdateDRep(credential: Credential, anchor: Option[Anchor])

  final case class Witnesses(
      vkeys: Vector[(Bytes, Bytes)] = Vector.empty,
      scripts: Vector[Script] = Vector.empty,
      datums: Vector[Bytes] = Vector.empty,
      redeemers: Vector[Redeemer] = Vector.empty,
      raw: Option[Bytes] = None,
      datumsRaw: Option[Bytes] = None,
      redeemersRaw: Option[Bytes] = None,
      bootstrap: Vector[BootstrapWitness] = Vector.empty
  )

  object Witnesses:
    val empty: Witnesses = Witnesses()

  final case class Body(
      raw: Bytes,
      inputs: Vector[TxIn],
      outputs: Vector[TxOut],
      fee: BigInt,
      ttl: Option[BigInt] = None,
      validityStart: Option[BigInt] = None,
      certificates: Vector[Cert] = Vector.empty,
      withdrawals: Map[RewardAccount, xyz.kd5ujc.scarab.ledger.state.Coin] = Map.empty,
      mint: Map[Bytes, Map[Bytes, BigInt]] = Map.empty,
      collateral: Vector[TxIn] = Vector.empty,
      requiredSigners: Vector[Bytes] = Vector.empty,
      networkId: Option[BigInt] = None,
      referenceInputs: Vector[TxIn] = Vector.empty,
      scriptDataHash: Option[Bytes] = None,
      hasGovernance: Boolean = false,
      donation: BigInt = 0,
      update: Option[Update] = None,
      votes: Vector[(Voter, Vector[(GovActionId, VotingProcedure)])] = Vector.empty,
      proposals: Vector[Proposal] = Vector.empty,
      currentTreasury: Option[BigInt] = None,
      collateralReturn: Option[TxOut] = None,
      totalCollateral: Option[BigInt] = None,
      auxDataHash: Option[Bytes] = None
  ):
    val id: Bytes = Blake2b.hash256.hash(raw)

  final case class BuiltTx(
      body: Body,
      witnesses: Witnesses,
      size: Long,
      isValid: Boolean,
      auxiliary: Option[Bytes]
  )

  def body(
      id: String,
      inputs: Vector[TxIn],
      outputs: Vector[TxOut],
      fee: BigInt,
      certificates: Vector[Cert] = Vector.empty,
      withdrawals: Map[RewardAccount, BigInt] = Map.empty,
      mint: Map[Bytes, Map[Bytes, BigInt]] = Map.empty,
      ttl: Option[BigInt] = None,
      validityStart: Option[BigInt] = None,
      collateral: Vector[TxIn] = Vector.empty,
      scriptDataHash: Option[Bytes] = None,
      update: Option[Update] = None,
      votes: Vector[(Voter, Vector[(GovActionId, Vote)])] = Vector.empty,
      proposals: Vector[Proposal] = Vector.empty,
      donation: BigInt = 0,
      currentTreasury: Option[BigInt] = None,
      referenceInputs: Vector[TxIn] = Vector.empty,
      requiredSigners: Vector[Bytes] = Vector.empty,
      collateralReturn: Option[TxOut] = None
  ): Body =
    Body(
      raw = Bytes(id.getBytes.toVector),
      inputs = inputs,
      outputs = outputs,
      fee = fee,
      ttl = ttl,
      validityStart = validityStart,
      certificates = certificates,
      withdrawals = withdrawals.view.mapValues(xyz.kd5ujc.scarab.ledger.state.Coin(_)).toMap,
      mint = mint,
      collateral = collateral,
      requiredSigners = requiredSigners,
      networkId = None,
      referenceInputs = referenceInputs,
      scriptDataHash = scriptDataHash,
      hasGovernance = votes.nonEmpty || proposals.nonEmpty,
      donation = donation,
      update = update,
      votes = votes.map { case (voter, ballots) =>
        voter -> ballots.map { case (id, vote) => id -> VotingProcedure(vote, None) }
      },
      proposals = proposals,
      currentTreasury = currentTreasury,
      collateralReturn = collateralReturn
    )

  /** A transaction signed by `signers`; its size is fixed so fees are easy to state. */
  def tx(
      b: Body,
      signers: Vector[Key],
      witnesses: TestLedger.Witnesses = TestLedger.Witnesses.empty,
      isValid: Boolean = true
  ): BuiltTx =
    BuiltTx(
      b,
      witnesses.copy(vkeys = signers.map(_.witness(b.id)) ++ witnesses.vkeys),
      size = 100,
      isValid = isValid,
      auxiliary = None
    )

  def out(address: Address, coin: BigInt): TxOut = TxOut(address, Value.coin(coin))
