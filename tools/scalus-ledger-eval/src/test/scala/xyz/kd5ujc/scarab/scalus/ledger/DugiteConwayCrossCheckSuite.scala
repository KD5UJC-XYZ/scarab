// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.scalus.ledger

import cats.syntax.all.*
import java.nio.file.Path
import java.time.Instant
import munit.FunSuite
import scalus.cardano.ledger.SlotConfig
import scalus.cardano.ledger.rules.Context as ScalusContext
import xyz.kd5ujc.scarab.codec.{Bytes, Cbor, Node, Rational, Value}
import xyz.kd5ujc.scarab.ledger.{
  Block,
  EpochGeometry,
  KesParameters,
  LedgerGlobals,
  PosixClock,
  ProtocolParams,
  SystemStart,
  TestLedger,
  TxEnv,
  TxIn,
  TxOut,
  Utxo
}
import xyz.kd5ujc.scarab.ledger.mempack.TxOutMemPack
import xyz.kd5ujc.scarab.ledger.era.conway.{ConwayTestKit, ConwayTx}
import xyz.kd5ujc.scarab.ledger.rules.{Globals, NewEpoch, RuleT, Sts}
import xyz.kd5ujc.scarab.ledger.state.{
  Build,
  ChainAccountState,
  Coin,
  Conway,
  EpochNo,
  LedgerState,
  Network,
  NewEpochState,
  NonZero,
  PositiveUnitInterval,
  ShelleyBasedEra,
  UtxoTables,
  Word64
}
import xyz.kd5ujc.scarab.plutus.PlutusBackend
import xyz.kd5ujc.scarab.plutus.scalus.ScalusNativeCrypto
import xyz.kd5ujc.scarab.protocol.StateLayout
import xyz.kd5ujc.scarab.storage.haskell.state.{HaskellState, HaskellStateCodecs, Params, Versions}

/** Three-way Conway PV 11 cross-check over all 1,465 Apache-2.0 Dugite conformance vectors
  * (`fixtures/dugite-conway/`: 932 `LEDGER` transitions + 533 `NEWEPOCH` transitions from
  * `cardano-ledger` `a88b60bd`, `cardano-ledger-conway` 1.23.0.0).
  *
  * Every vector is decoded from the original Haskell CBOR dump and evaluated by BOTH Scarab's
  * Conway rules and Scalus's `scalus-cardano-ledger` against the dumped Haskell `st_out`, recording
  * exact counts and categorized diffs without silently skipping any case.
  */
final class DugiteConwayCrossCheckSuite extends FunSuite:
  override val munitTimeout = scala.concurrent.duration.Duration(10, "min")

  private val ledgerArchive = Path.of("fixtures/dugite-conway/ledger-vectors-pv11.tar.gz")
  private val newEpochArchive = Path.of("fixtures/dugite-conway/newepoch-vectors.tar.gz")

  /** Imp test genesis clock (shelley testlib `ImpTest.hs:821-831`, cardano-ledger a88b60bd): start
    * 2017-09-23T21:44:51Z, slot length 1,000 ms, epoch length 4,320 slots, security parameter
    * `k = 108`, active slots coeff `f = 1/5` (stability window `3k/f = 1,620`), Testnet.
    */
  private val impStart: Instant = Instant.parse("2017-09-23T21:44:51Z")
  private val impEpochLength: Long = 4320L
  private val impSlotLengthMillis: Long = 1000L
  private val impSecurityParam: Long = 108L
  private val impStabilityWindow: BigInt = BigInt(impSecurityParam) * 3 * 5

  private val impGlobals: Globals =
    val active = PositiveUnitInterval
      .fromRational(Rational(1, 5))
      .fold(e => throw new IllegalStateException(e.toString), identity)
    val secParam = NonZero
      .from(Word64.fromUnsigned(impSecurityParam))
      .fold(e => throw new IllegalStateException(e.toString), identity)
    Globals(
      LedgerGlobals(
        maxSupply = BigInt("45000000000000000"),
        epochLength = BigInt(impEpochLength),
        activeSlotsCoeff = Rational(1, 5),
        network = Network.Testnet,
        systemStart = SystemStart(impStart),
        stabilityWindow = impStabilityWindow,
        alonzo = TestLedger.alonzoUpgrade,
        kes = KesParameters.Mainnet
      ),
      EpochGeometry(
        systemStart = impStart,
        slotLengthMillis = impSlotLengthMillis,
        epochLength = Word64.fromUnsigned(impEpochLength),
        securityParam = secParam,
        activeSlotsCoeff = active
      )
    )

  override def beforeAll(): Unit =
    super.beforeAll()
    ScalusNativeCrypto.ensureVerified().fold(e => fail(e.message), _ => ())

  private final case class DugiteLedgerEnv(
      slot: BigInt,
      epoch: Option[BigInt],
      txIx: Int,
      params: ProtocolParams,
      treasury: BigInt,
      reserves: BigInt
  )

  private def decodeInt(value: Value): Either[EvalProblem, BigInt] = value match
    case Value.UInt(n) => Right(n)
    case Value.NInt(n) => Right(n)
    case other         => Left(EvalProblem.DecodeFailure("int", s"expected int, got $other"))

  private def decodeLedgerEnv(bytes: Array[Byte]): Either[EvalProblem, DugiteLedgerEnv] =
    val raw = Bytes.wrap(bytes)
    Cbor
      .decode(raw, HaskellState.limits)
      .leftMap(e => EvalProblem.DecodeFailure("LedgerEnv.cbor", e.toString))
      .flatMap { node =>
        node.value match
          case Value.Arr(Vector(slotN, epochN, txIxN, ppN, acctN)) =>
            for
              slot <- decodeInt(slotN.value)
              epoch <- epochN.value match
                case Value.Arr(Vector())    => Right(None)
                case Value.Arr(Vector(epN)) => decodeInt(epN.value).map(Some(_))
                case other =>
                  Left(EvalProblem.DecodeFailure("LedgerEnv.epoch", s"unexpected $other"))
              txIx <- decodeInt(txIxN.value).map(_.toInt)
              pp <- Params
                .codec(ShelleyBasedEra.SConway)
                .decodeBytes(ppN.original, HaskellState.limits)
                .leftMap(e => EvalProblem.DecodeFailure("LedgerEnv.pparams", e.toString))
              (treasury, reserves) <- acctN.value match
                case Value.Arr(Vector(tN, rN)) => (decodeInt(tN.value), decodeInt(rN.value)).tupled
                case other =>
                  Left(EvalProblem.DecodeFailure("LedgerEnv.account", s"unexpected $other"))
            yield DugiteLedgerEnv(slot, epoch, txIx, pp, treasury, reserves)
          case other =>
            Left(EvalProblem.DecodeFailure("LedgerEnv", s"expected 5-array, got $other"))
      }

  private val EmptyMapBytes: Array[Byte] = Array(0xa0.toByte)

  private def concatArrays(parts: Vector[Array[Byte]]): Array[Byte] =
    val total = parts.map(_.length).sum
    val out = new Array[Byte](total)
    var pos = 0
    for p <- parts do
      System.arraycopy(p, 0, out, pos, p.length)
      pos += p.length
    out

  private def reencodeArray(headByte: Byte, elems: Vector[Array[Byte]]): Array[Byte] =
    concatArrays(Array(headByte) +: elems)

  private def decodeMemPackUtxoMap(node: Node): Either[EvalProblem, Map[TxIn, TxOut]] =
    given ShelleyBasedEra[Conway] = ShelleyBasedEra.SConway
    node.value match
      case Value.Map(pairs) =>
        pairs
          .traverse { (kNode, vNode) =>
            for
              kBytes <- kNode.value match
                case Value.ByteString(b) if b.size == 34 => Right(b)
                case other =>
                  Left(
                    EvalProblem
                      .DecodeFailure("UTxO.key", s"expected 34-byte MemPack TxIn, got $other")
                  )
              txIx <- kBytes
                .littleEndian(32, 2)
                .toRight(EvalProblem.DecodeFailure("UTxO.key.ix", "truncated TxIn index"))
              txIn = TxIn(kBytes.slice(0, 32).compact, BigInt(txIx))
              vBytes <- vNode.value match
                case Value.ByteString(b) => Right(b)
                case other =>
                  Left(
                    EvalProblem
                      .DecodeFailure("UTxO.val", s"expected MemPack TxOut bytes, got $other")
                  )
              txOut <- TxOutMemPack
                .decode[Conway](vBytes)
                .leftMap(e => EvalProblem.DecodeFailure("UTxO.val", e.toString))
            yield txIn -> txOut
          }
          .map(_.toMap)
      case other =>
        Left(EvalProblem.DecodeFailure("UTxO", s"expected map, got $other"))

  private def stripUtxoFromLedgerState(
      node: Node
  ): Either[EvalProblem, (Array[Byte], Map[TxIn, TxOut])] =
    node.value match
      case Value.Arr(Vector(certNode, utxoStateNode)) =>
        utxoStateNode.value match
          case Value.Arr(utxoFields) if utxoFields.size == 6 =>
            decodeMemPackUtxoMap(utxoFields(0)).map { utxos =>
              val strippedUtxoState = reencodeArray(
                0x86.toByte,
                EmptyMapBytes +: utxoFields.drop(1).map(_.original.toArray)
              )
              val strippedLs = reencodeArray(
                0x82.toByte,
                Vector(certNode.original.toArray, strippedUtxoState)
              )
              (strippedLs, utxos)
            }
          case other =>
            Left(EvalProblem.DecodeFailure("UTxOState", s"expected 6-array, got $other"))
      case other =>
        Left(EvalProblem.DecodeFailure("LedgerState", s"expected 2-array, got $other"))

  private def decodeScarabLedgerState(
      bytes: Array[Byte]
  ): Either[EvalProblem, LedgerState[Conway]] =
    given ShelleyBasedEra[Conway] = ShelleyBasedEra.SConway
    given xyz.kd5ujc.scarab.ledger.state.ProtVer = Versions.eraLow(ShelleyBasedEra.SConway)
    for
      node <- Cbor
        .decode(Bytes.wrap(bytes), HaskellState.limits)
        .leftMap(e => EvalProblem.DecodeFailure("LedgerState.cbor", e.toString))
      (stripped, utxos) <- stripUtxoFromLedgerState(node)
      ls <- HaskellStateCodecs
        .ledgerState[Conway]
        .decodeBytes(Bytes.wrap(stripped), HaskellState.limits)
        .leftMap(e => EvalProblem.DecodeFailure("LedgerState[Conway]", e.toString))
    yield ls.copy(utxo = ls.utxo.copy(utxo = UtxoTables(Utxo.fromMap(utxos))))

  private def decodeScarabNewEpochState(
      bytes: Array[Byte]
  ): Either[EvalProblem, NewEpochState[Conway]] =
    for
      node <- Cbor
        .decode(Bytes.wrap(bytes), HaskellState.limits)
        .leftMap(e => EvalProblem.DecodeFailure("NewEpochState.cbor", e.toString))
      (stripped, utxos) <- node.value match
        case Value.Arr(nesFields) if nesFields.size == 7 =>
          nesFields(3).value match
            case Value.Arr(esFields) if esFields.size == 4 =>
              stripUtxoFromLedgerState(esFields(1)).map { (strippedLs, utxos) =>
                val strippedEs = reencodeArray(
                  0x84.toByte,
                  Vector(
                    esFields(0).original.toArray,
                    strippedLs,
                    esFields(2).original.toArray,
                    esFields(3).original.toArray
                  )
                )
                val strippedNes = reencodeArray(
                  0x87.toByte,
                  Vector(
                    nesFields(0).original.toArray,
                    nesFields(1).original.toArray,
                    nesFields(2).original.toArray,
                    strippedEs,
                    nesFields(4).original.toArray,
                    nesFields(5).original.toArray,
                    nesFields(6).original.toArray
                  )
                )
                (strippedNes, utxos)
              }
            case other =>
              Left(EvalProblem.DecodeFailure("EpochState", s"expected 4-array, got $other"))
        case other =>
          Left(EvalProblem.DecodeFailure("NewEpochState", s"expected 7-array, got $other"))
      nes <- HaskellState
        .decode[Conway](Bytes.wrap(stripped))
        .leftMap(e => EvalProblem.DecodeFailure("NewEpochState[Conway]", e.toString))
    yield nes.copy(es =
      nes.es.copy(ls =
        nes.es.ls.copy(utxo = nes.es.ls.utxo.copy(utxo = UtxoTables(Utxo.fromMap(utxos))))
      )
    )

  private def decodeScarabTx(bytes: Array[Byte]): Either[EvalProblem, ConwayTx] =
    val raw = Bytes.wrap(bytes)
    Cbor
      .decode(raw, HaskellState.limits)
      .leftMap(e => EvalProblem.DecodeFailure("Tx.cbor", e.toString))
      .flatMap { node =>
        node.value match
          case Value.Arr(Vector(body, witnesses, flag, aux)) =>
            val valid = flag.value match
              case Value.Bool(b) => Right(b)
              case other         => Left(EvalProblem.DecodeFailure("Tx.isValid", s"got $other"))
            valid.flatMap { isValid =>
              val parts = Block.Transaction(
                body.original,
                witnesses.original,
                Option.unless(aux.value == Value.Null)(aux.original),
                isValid
              )
              ConwayTx
                .decode(parts, StateLayout.Node11_1)
                .leftMap(e => EvalProblem.DecodeFailure("ConwayTx", e.toString))
            }
          case other =>
            Left(EvalProblem.DecodeFailure("Tx", s"expected 4-array, got $other"))
      }

  private val impSlotConfig: SlotConfig = SlotConfig(
    zeroTime = impStart.toEpochMilli,
    zeroSlot = 0L,
    slotLength = impSlotLengthMillis,
    epochLength = impEpochLength,
    zeroEpoch = 0L
  )

  private def ledgerStateToScalus(
      env: DugiteLedgerEnv,
      ls: LedgerState[Conway]
  ): Either[EvalProblem, (ScalusContext, scalus.cardano.ledger.rules.State)] =
    ScalusLedgerBridge.fromLedgerState(
      slot = env.slot,
      params = env.params,
      ledger = ls,
      treasury = env.treasury,
      network = Network.Testnet,
      slotConfig = impSlotConfig
    )

  test("Dugite Conway PV 11 LEDGER (932 transitions): three-way Scarab vs Scalus vs Haskell") {
    val entries = TarGzReader.readAll(ledgerArchive).fold(e => fail(e.message), identity)
    val grouped = entries
      .flatMap { (path, bytes) =>
        path.split('/') match
          case Array("LEDGER", caseName, file) if file.startsWith("conformance_dump_") =>
            Some((caseName, file.stripPrefix("conformance_dump_").stripSuffix(".cbor"), bytes))
          case _ => None
      }
      .groupBy(_._1)
      .view
      .mapValues(_.map((_, k, b) => k -> b).toMap)
      .toVector
      .sortBy(_._1.stripPrefix("test_").toIntOption.getOrElse(Int.MaxValue))

    assertEquals(grouped.size, 932, "expected 932 Dugite LEDGER cases")

    var expectedAccepted = 0
    var expectedRejected = 0
    var scarabDecoded = 0
    var scarabDecodeErrors = 0
    var scarabVerdictMatch = 0
    var scarabPostStateMatch = 0
    var scalusBridged = 0
    var scalusBridgeErrors = 0
    var scalusAcceptedMatched = 0
    var scalusVerdictMatch = 0
    var scalusFullPostStateMatch = 0
    var scalusPostStateExclStakeMatch = 0
    var scalusStakeDistOnlyDiff = 0
    var bothVerdictAgree = 0
    val scarabDecodeErrCases = scala.collection.mutable.Map.empty[String, String]
    val scalusBridgeErrCases = scala.collection.mutable.Map.empty[String, EvalProblem]
    val sampleScarabDiffs = scala.collection.mutable.ArrayBuffer.empty[String]
    val sampleScalusDiffs = scala.collection.mutable.ArrayBuffer.empty[String]

    for (name, files) <- grouped do
      val envBytes = files("env")
      val stBytes = files("st")
      val sigBytes = files("sig")
      val stOutOpt = files.get("st_out")
      val haskellAccepts = stOutOpt.isDefined
      if haskellAccepts then expectedAccepted += 1 else expectedRejected += 1

      val decoded = for
        env <- decodeLedgerEnv(envBytes)
        ls <- decodeScarabLedgerState(stBytes)
        tx <- decodeScarabTx(sigBytes)
        stOut <- stOutOpt.traverse(decodeScarabLedgerState)
      yield (env, ls, tx, stOut)

      decoded match
        case Left(err) =>
          scarabDecodeErrors += 1
          scarabDecodeErrCases(name) = err.message
          if sampleScarabDiffs.size < 10 then
            val _ = sampleScarabDiffs += s"$name decode: ${err.message}"
        case Right((env, ls, tx, stOut)) =>
          scarabDecoded += 1
          // Run Scarab Conway LEDGER
          val epochNum = env.epoch.getOrElse(env.slot / impEpochLength)
          val baseNes = Build.nes[Conway](epochNum.toLong, env.params)
          val nes = baseNes.copy(
            es = baseNes.es.copy(
              chainAccount = ChainAccountState(Coin(env.treasury), Coin(env.reserves)),
              ls = ls
            )
          )
          val txEnv = TxEnv(
            slot = env.slot,
            epoch = epochNum,
            network = 0,
            firstSlotNextEpoch = (epochNum + 1) * impEpochLength,
            stabilityWindow = impGlobals.ledger.stabilityWindow,
            txIndex = env.txIx,
            clock = Some(
              PosixClock.Total(s => BigInt(impStart.toEpochMilli) + s * BigInt(impSlotLengthMillis))
            ),
            evaluator = PlutusBackend.default.evaluator,
            decoder = PlutusBackend.default.decoder
          )
          val scarabOutcome = Either.catchOnly[Throwable](
            ConwayTestKit.eraLedger(nes, tx, txEnv, RuleT.Policy.Accumulate)
          )
          val scarabAccepted = scarabOutcome match
            case Right(Right(Right((afterLs, _)))) =>
              if haskellAccepts then
                scarabVerdictMatch += 1
                val postOk = stOut.exists(exp =>
                  afterLs.utxo.utxo.utxo.toMap == exp.utxo.utxo.utxo.toMap &&
                    afterLs.utxo.fees == exp.utxo.fees &&
                    afterLs.utxo.deposited == exp.utxo.deposited &&
                    afterLs.utxo.gov == exp.utxo.gov &&
                    afterLs.utxo.instantStake == exp.utxo.instantStake &&
                    afterLs.utxo.donation == exp.utxo.donation &&
                    afterLs.cert == exp.cert &&
                    afterLs.lastEbAnnouncement == exp.lastEbAnnouncement
                )
                if postOk then scarabPostStateMatch += 1
                else if sampleScarabDiffs.size < 10 then
                  val detail = stOut.fold("missing st_out")(exp =>
                    s"utxoMapEq=${afterLs.utxo.utxo.utxo.toMap == exp.utxo.utxo.utxo.toMap}, " +
                      s"feesEq=${afterLs.utxo.fees == exp.utxo.fees}, " +
                      s"depEq=${afterLs.utxo.deposited == exp.utxo.deposited}, " +
                      s"govEq=${afterLs.utxo.gov == exp.utxo.gov}, " +
                      s"stakeEq=${afterLs.utxo.instantStake == exp.utxo.instantStake}, " +
                      s"donEq=${afterLs.utxo.donation == exp.utxo.donation}, " +
                      s"certEq=${afterLs.cert == exp.cert}, " +
                      s"ebEq=${afterLs.lastEbAnnouncement == exp.lastEbAnnouncement}"
                  )
                  val _ = sampleScarabDiffs += s"$name scarab full LedgerState mismatch ($detail)"
              else if sampleScarabDiffs.size < 10 then
                val _ = sampleScarabDiffs += s"$name scarab accepted rejected tx"
              true
            case Right(Right(Left(failures))) =>
              if !haskellAccepts then scarabVerdictMatch += 1
              else if sampleScarabDiffs.size < 10 then
                val _ =
                  sampleScarabDiffs += s"$name scarab rejected accepted tx: ${failures.toChain.toVector.headOption}"
              false
            case other =>
              if sampleScarabDiffs.size < 10 then
                val _ = sampleScarabDiffs += s"$name scarab defect: $other"
              false

          // Run Scalus CardanoMutator.transitAll (skipping bridge only if unsupported e.g. Word64 overflow)
          val scalusRun = for
            (sCtx, sState) <- ledgerStateToScalus(env, ls)
            sTx <- ScalusLedgerBridge.decodeScalusTx(Bytes.wrap(sigBytes))
            res <- ScalusLedgerBridge.runScalusTransitAll(sCtx, sState, sTx)
          yield (sState, res)

          scalusRun match
            case Left(err) =>
              scalusBridgeErrors += 1
              scalusBridgeErrCases(name) = err
              if sampleScalusDiffs.size < 10 then
                val _ = sampleScalusDiffs += s"$name scalus bridge/exec: ${err.message}"
            case Right((beforeScalus, Right(afterScalus))) =>
              scalusBridged += 1
              if haskellAccepts then
                scalusAcceptedMatched += 1
                scalusVerdictMatch += 1
                val expectedScalus = stOut.traverse(exp => ledgerStateToScalus(env, exp).map(_._2))
                expectedScalus match
                  case Right(Some(expS)) =>
                    val fullEq = afterScalus == expS
                    val exclStakeEq =
                      afterScalus.copy(stakeDistribution = expS.stakeDistribution) == expS
                    if fullEq then scalusFullPostStateMatch += 1
                    if exclStakeEq then scalusPostStateExclStakeMatch += 1
                    if !fullEq && exclStakeEq &&
                      afterScalus.stakeDistribution == beforeScalus.stakeDistribution
                    then scalusStakeDistOnlyDiff += 1
                    else if !fullEq && sampleScalusDiffs.size < 10 then
                      val detail =
                        s"utxos=${afterScalus.utxos == expS.utxos}, " +
                          s"fees=${afterScalus.fees == expS.fees}, " +
                          s"dep=${afterScalus.deposited == expS.deposited}, " +
                          s"don=${afterScalus.donation == expS.donation}, " +
                          s"dstate=${afterScalus.certState.dstate == expS.certState.dstate}, " +
                          s"vstate=${afterScalus.certState.vstate == expS.certState.vstate}, " +
                          s"pstate.pools=${afterScalus.certState.pstate.stakePools == expS.certState.pstate.stakePools}, " +
                          s"pstate.future=${afterScalus.certState.pstate.futureStakePoolParams == expS.certState.pstate.futureStakePoolParams}, " +
                          s"pstate.retiring=${afterScalus.certState.pstate.retiring == expS.certState.pstate.retiring}, " +
                          s"pstate.deposits=${afterScalus.certState.pstate.deposits == expS.certState.pstate.deposits}, " +
                          s"pstate.vrf=${afterScalus.certState.pstate.vrfKeyHashes == expS.certState.pstate.vrfKeyHashes}, " +
                          s"gov=${afterScalus.govState == expS.govState}, " +
                          s"stakeDist=${afterScalus.stakeDistribution == expS.stakeDistribution}"
                      val _ = sampleScalusDiffs += s"$name scalus post-state mismatch ($detail)"
                  case other =>
                    if sampleScalusDiffs.size < 10 then
                      val _ =
                        sampleScalusDiffs += s"$name scalus expected bridge failed: $other"
              else if sampleScalusDiffs.size < 10 then
                val _ = sampleScalusDiffs += s"$name scalus accepted rejected tx"
              if scarabAccepted then bothVerdictAgree += 1
            case Right((_, Left(preds))) =>
              scalusBridged += 1
              if !haskellAccepts then scalusVerdictMatch += 1
              else if sampleScalusDiffs.size < 10 then
                val _ = sampleScalusDiffs += s"$name scalus rejected accepted tx: ${preds.take(3)}"
              if !scarabAccepted then bothVerdictAgree += 1

    println(
      s"Dugite Conway PV11 LEDGER (932: $expectedAccepted accepted, $expectedRejected rejected): " +
        s"scarab decoded=$scarabDecoded/932 (decodeErr=$scarabDecodeErrors), " +
        s"verdictMatch=$scarabVerdictMatch/$scarabDecoded, postStateMatch=$scarabPostStateMatch; " +
        s"scalus bridged=$scalusBridged/$scarabDecoded (bridgeErr=$scalusBridgeErrors), " +
        s"verdictMatch=$scalusVerdictMatch/$scalusBridged, " +
        s"fullPostStateMatch=$scalusFullPostStateMatch/$scalusAcceptedMatched, " +
        s"exclStakePostStateMatch=$scalusPostStateExclStakeMatch/$scalusAcceptedMatched, " +
        s"stakeDistOnlyDiff=$scalusStakeDistOnlyDiff; " +
        s"pairwiseAgree=$bothVerdictAgree/$scalusBridged"
    )
    sampleScarabDiffs.foreach(d => println(s"  scarab diff: $d"))
    sampleScalusDiffs.foreach(d => println(s"  scalus diff: $d"))
    // Pin exact identities and causes of known decode gaps so a new defect can never replace one.
    assertEquals(
      scarabDecodeErrCases.keySet,
      Set("test_5970", "test_5974"),
      s"unexpected Scarab decode errors: $scarabDecodeErrCases"
    )
    scarabDecodeErrCases.values.foreach(msg =>
      assert(
        msg.contains("NumberOutOfRange(major,13,0,12)"),
        s"unexpected Scarab decode cause: $msg"
      )
    )
    assertEquals(
      scarabDecoded,
      930,
      "Scarab decodes 930/932 Dugite PV 11 LEDGER cases (2 are PV 13)"
    )
    assertEquals(
      scarabVerdictMatch,
      scarabDecoded,
      "Scarab must match 100% of decoded Haskell verdicts"
    )
    assertEquals(
      scarabPostStateMatch,
      839,
      "Scarab must match 100% of accepted Haskell full LedgerState"
    )
    assertEquals(
      scalusBridgeErrCases.keySet,
      Set("test_5223", "test_5224", "test_5225", "test_5968"),
      s"unexpected Scalus bridge/decode errors: $scalusBridgeErrCases"
    )
    for k <- Set("test_5223", "test_5224", "test_5225") do
      scalusBridgeErrCases(k) match
        case EvalProblem.DecodeFailure("ProposalProcedure", msg) =>
          assert(
            msg.contains("Expected Long but got OverLong"),
            s"unexpected cause for $k: $msg"
          )
        case other =>
          fail(s"expected ProposalProcedure DecodeFailure for $k, got $other")
    scalusBridgeErrCases("test_5968") match
      case EvalProblem.DecodeFailure("ScalusTransaction", msg) =>
        assert(
          msg.contains("Expected Int but got Long"),
          s"unexpected cause for test_5968: $msg"
        )
      case other =>
        fail(s"expected ScalusTransaction DecodeFailure for test_5968, got $other")
    assertEquals(
      scalusBridged,
      926,
      "Scalus bridges 926/930 decoded Dugite LEDGER cases"
    )
    assertEquals(
      scalusVerdictMatch,
      scalusBridged,
      "Scalus must match 100% of bridged Haskell verdicts"
    )
    assertEquals(
      scalusPostStateExclStakeMatch,
      scalusAcceptedMatched,
      "Scalus must match complete post-state modulo stakeDistribution on all 836 bridged accepted cases"
    )
    assertEquals(
      scalusFullPostStateMatch,
      287,
      "Scalus complete rules.State matches Haskell on the 287 transitions where stakeDistribution is unchanged"
    )
    assertEquals(
      scalusStakeDistOnlyDiff,
      549,
      "Scalus CardanoMutator.transitAll leaves stakeDistribution unchanged on all 549 transitions where Haskell updates instantStake"
    )
    assertEquals(
      scalusFullPostStateMatch + scalusStakeDistOnlyDiff,
      scalusAcceptedMatched,
      "Every Scalus post-state divergence must be accounted for"
    )
    assertEquals(
      bothVerdictAgree,
      scalusBridged,
      "Scarab and Scalus must agree on 100% of bridged verdicts"
    )
  }

  test("Dugite Conway PV 11 NEWEPOCH (533 transitions): Scarab NewEpoch vs Haskell st_out") {
    val entries = TarGzReader.readAll(newEpochArchive).fold(e => fail(e.message), identity)
    val grouped = entries
      .flatMap { (path, bytes) =>
        path.split('/') match
          case Array("newepoch", "NEWEPOCH", caseName, file)
              if file.startsWith("conformance_dump_") =>
            Some((caseName, file.stripPrefix("conformance_dump_").stripSuffix(".cbor"), bytes))
          case _ => None
      }
      .groupBy(_._1)
      .view
      .mapValues(_.map((_, k, b) => k -> b).toMap)
      .toVector
      .sortBy(_._1.stripPrefix("test_").toIntOption.getOrElse(Int.MaxValue))

    assertEquals(grouped.size, 533, "expected 533 Dugite NEWEPOCH cases")

    var decodedCount = 0
    var decodeErrors = 0
    var scarabRunOk = 0
    var scarabEpochAccountMatch = 0
    var scarabExactMatch = 0
    val sampleDiffs = scala.collection.mutable.ArrayBuffer.empty[String]

    for (name, files) <- grouped do
      val sigBytes = files("sig")
      val stBytes = files("st")
      val stOutBytes = files("st_out")
      val decoded = for
        sigNode <- Cbor
          .decode(Bytes.wrap(sigBytes), HaskellState.limits)
          .leftMap(e => EvalProblem.DecodeFailure("sig", e.toString))
        boundaryInt <- decodeInt(sigNode.value)
        boundary <- EpochNo
          .fromBigInt(boundaryInt)
          .leftMap(e => EvalProblem.DecodeFailure("boundary", e.toString))
        before <- decodeScarabNewEpochState(stBytes)
        expected <- decodeScarabNewEpochState(stOutBytes)
      yield (boundary, before, expected)

      decoded match
        case Left(err) =>
          decodeErrors += 1
          if sampleDiffs.size < 10 then
            val _ = sampleDiffs += s"$name decode: ${err.message}"
        case Right((boundary, before, expected)) =>
          decodedCount += 1
          Sts(NewEpoch.sts[Conway])(impGlobals, (), before, boundary) match
            case Left(err) =>
              if sampleDiffs.size < 10 then
                val _ = sampleDiffs += s"$name scarab NewEpoch error: $err"
            case Right(after) =>
              scarabRunOk += 1
              val coreMatch =
                after.epoch == expected.epoch &&
                  after.bprev == expected.bprev &&
                  after.bcur == expected.bcur &&
                  after.es.chainAccount == expected.es.chainAccount &&
                  after.es.ls.utxo.deposited == expected.es.ls.utxo.deposited &&
                  after.es.ls.utxo.fees == expected.es.ls.utxo.fees &&
                  after.es.ls.utxo.utxo.utxo.toMap.size == expected.es.ls.utxo.utxo.utxo.toMap.size
              if coreMatch then scarabEpochAccountMatch += 1
              else if sampleDiffs.size < 10 then
                val _ = sampleDiffs +=
                  s"$name core diff: got(ep=${after.epoch}, acct=${after.es.chainAccount}, dep=${after.es.ls.utxo.deposited}, fees=${after.es.ls.utxo.fees}) vs exp(ep=${expected.epoch}, acct=${expected.es.chainAccount}, dep=${expected.es.ls.utxo.deposited}, fees=${expected.es.ls.utxo.fees})"
              if after == expected then scarabExactMatch += 1

    println(
      s"Dugite Conway PV11 NEWEPOCH (533): decoded=$decodedCount/533 (decodeErr=$decodeErrors), " +
        s"scarabRunOk=$scarabRunOk/$decodedCount, coreMatch=$scarabEpochAccountMatch/$decodedCount, " +
        s"exactFullStateMatch=$scarabExactMatch/$decodedCount"
    )
    sampleDiffs.foreach(d => println(s"  newepoch diff: $d"))
    assertEquals(decodedCount, 533, "Scarab must decode all 533 Dugite NEWEPOCH cases")
    assertEquals(scarabRunOk, 533, "Scarab NewEpoch must run all 533 Dugite NEWEPOCH cases")
    assertEquals(
      scarabEpochAccountMatch,
      533,
      "Scarab NewEpoch core fields must match all 533 Haskell st_out"
    )
    assertEquals(
      scarabExactMatch,
      533,
      "Scarab NewEpoch full state must match all 533 Haskell st_out"
    )
  }
