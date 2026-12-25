// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.scalus.ledger

import cats.syntax.all.*
import io.circe.{Decoder, Json}
import io.circe.parser.parse
import java.nio.file.{Files, Path}
import munit.FunSuite
import scalus.cardano.address.Network as ScalusNetwork
import scalus.cardano.ledger.{
  CertState as ScalusCertState,
  Coin as ScalusCoin,
  DatumOption,
  LedgerToPlutusTranslation,
  MajorProtocolVersion,
  RedeemerTag,
  SlotConfig,
  Transaction as ScalusTransaction,
  TransactionException,
  TransactionInput as ScalusTxIn,
  TransactionOutput as ScalusTxOut
}
import scalus.cardano.ledger.rules.{
  Context as ScalusContext,
  ExactSetOfRedeemersValidator,
  State as ScalusState,
  UtxoEnv as ScalusUtxoEnv
}
import scalus.uplc.builtin.Data.toData
import xyz.kd5ujc.scarab.codec.{Bytes, Cbor, Node, Value}
import xyz.kd5ujc.scarab.ledger.{Block, PlutusCase, ReferenceRequests, TxIn, TxOut, testByteStrings}
import xyz.kd5ujc.scarab.ledger.era.{
  AlonzoEraPParams,
  AlonzoEraUTxO,
  AlonzoPlutusEvaluate,
  CollectError,
  PParams,
  TxLevel,
  UTxO,
  UTxOs
}
import xyz.kd5ujc.scarab.ledger.era.conway.{ConwayPParams, ConwayPlutusPurpose, ConwayTx}
import xyz.kd5ujc.scarab.ledger.state.Conway
import xyz.kd5ujc.scarab.plutus.PlutusLanguage
import xyz.kd5ujc.scarab.plutus.scalus.{ScalusDataBridge, ScalusNativeCrypto}
import xyz.kd5ujc.scarab.protocol.StateLayout
import xyz.kd5ujc.scarab.uplc.builtin.core.DataSerialisation

/** Three-way Conway script-context cross-check over all Conway transactions in
  * `fixtures/reference/recorded-contexts/contexts.json` (recorded Preview and preprod Conway
  * transactions plus multi-voter Conway probes): compares Scarab's
  * `AlonzoPlutusEvaluate.collectPlutusScriptsWithContext[Conway]`, Scalus's
  * `LedgerToPlutusTranslation.getScriptContextV1/V2/V3`, and the pinned Haskell reference goldens
  * byte-for-byte (`serialiseData` / SHA-256).
  */
final class ConwayScriptContextCrossCheckSuite extends FunSuite:
  private val root = Path.of("fixtures/reference/recorded-contexts")

  override def beforeAll(): Unit =
    super.beforeAll()
    ScalusNativeCrypto.ensureVerified().fold(e => fail(e.message), _ => ())

  private val rows: Vector[Json] =
    parse(Files.readString(root.resolve("contexts.json")))
      .fold(e => fail(e.message), identity)
      .asArray
      .getOrElse(fail("contexts.json is not an array"))

  private def field[A: Decoder](j: Json, name: String): A =
    j.hcursor.get[A](name).fold(e => fail(s"$name: ${e.getMessage}"), identity)

  private def hex(text: String): Bytes = Bytes.fromHex(text).fold(e => fail(e.toString), identity)

  private def cbor(bytes: Bytes): Node = Cbor.decode(bytes).fold(e => fail(e.toString), identity)

  private def encodeTx(parts: Block.Transaction): Bytes =
    val header = Array(0x84.toByte)
    val flag = Array(if parts.isValid then 0xf5.toByte else 0xf4.toByte)
    val aux = parts.auxiliaryData.fold(Array(0xf6.toByte))(_.toArray)
    Bytes.wrap(header ++ parts.body.toArray ++ parts.witnesses.toArray ++ flag ++ aux)

  private final case class ConwayCase(
      name: String,
      protocolMajor: Int,
      txBytes: Bytes,
      utxo: Map[TxIn, TxOut],
      slotConfig: SlotConfig,
      scarabTx: ConwayTx,
      params: xyz.kd5ujc.scarab.ledger.ProtocolParams,
      posix: BigInt => Either[xyz.kd5ujc.scarab.ledger.TranslationError, BigInt]
  )

  private def loadConway(row: Json): ConwayCase =
    val name = field[String](row, "name")
    val prov = field[Json](row, "provenance")
    val pv = field[Int](row, "protocolMajor")
    field[String](prov, "kind") match
      case "recorded-chain-transaction" =>
        val path = Path.of(field[String](prov, "sourcePath"))
        val c = PlutusCase.load(path)
        val tx =
          ConwayTx.decode(c.parts, StateLayout.Node11_1).fold(e => fail(e.toString), identity)
        val sortedClock = c.clock.toList.sortBy(_._1)
        val slotConfig = sortedClock match
          case Nil => SlotConfig.preview
          case (s1, t1) :: Nil =>
            SlotConfig(zeroTime = t1.toLong, zeroSlot = s1.toLong, slotLength = 1000L)
          case (s1, t1) :: rest =>
            val (s2, t2) = rest.lastOption.getOrElse((s1 + 1, t1 + 1000))
            val slotLen = if s2 > s1 then ((t2 - t1) / (s2 - s1)).toLong else 1000L
            SlotConfig(zeroTime = t1.toLong, zeroSlot = s1.toLong, slotLength = slotLen)
        ConwayCase(
          name,
          pv,
          encodeTx(c.parts),
          c.spent ++ c.references,
          slotConfig,
          tx,
          c.params,
          c.posix
        )
      case "api-only-derived-transaction" =>
        val rawTx = hex(field[String](row, "transaction"))
        val parts = cbor(rawTx).value match
          case Value.Arr(Vector(body, witnesses, flag, auxiliary)) =>
            val valid = flag.value match
              case Value.Bool(value) => value
              case other             => fail(s"not a validity flag: $other")
            Block.Transaction(
              body.original,
              witnesses.original,
              Option.unless(auxiliary.value == Value.Null)(auxiliary.original),
              valid
            )
          case other => fail(s"not a complete transaction: $other")
        val utxo = field[Vector[Json]](row, "utxo").map { entry =>
          TxIn
            .decode(cbor(hex(field[String](entry, "input"))))
            .fold(e => fail(e.toString), identity) ->
            TxOut
              .fromBytes(hex(field[String](entry, "output")))
              .fold(e => fail(e.toString), identity)
        }.toMap
        val models = field[Map[String, Vector[String]]](row, "costModels")
          .map((language, values) => language.toInt -> values.map(BigInt(_)))
        val start = BigInt(field[Int](row, "systemStartSeconds")) * 1000
        val length = BigInt(field[Int](row, "slotLengthMilliseconds"))
        val tx = ConwayTx.decode(parts, StateLayout.Node11_1).fold(e => fail(e.toString), identity)
        ConwayCase(
          name,
          pv,
          rawTx,
          utxo,
          SlotConfig(zeroTime = start.toLong, zeroSlot = 0L, slotLength = length.toLong),
          tx,
          xyz.kd5ujc.scarab.ledger.TestLedger.params(pv).copy(costModels = models),
          slot => Right(start + slot * length)
        )
      case other => fail(s"unknown case kind: $other")

  private def spendingDatumFor(
      tx: ScalusTransaction,
      utxos: Map[ScalusTxIn, ScalusTxOut],
      redeemerIndex: Int
  ): Option[scalus.uplc.builtin.Data] =
    val inputs = tx.body.value.inputs.toSet.toSeq.sorted
    inputs.lift(redeemerIndex).flatMap(utxos.get).flatMap { out =>
      out.datumOption.flatMap {
        case DatumOption.Inline(data) => Some(data)
        case DatumOption.Hash(hash) =>
          tx.witnessSet.plutusData.value.toMap.get(hash).map(_.value)
      }
    }

  private def toScalusRedeemerKey(
      purpose: ConwayPlutusPurpose[xyz.kd5ujc.scarab.ledger.era.AsIxItem]
  ): (RedeemerTag, Int) = purpose match
    case ConwayPlutusPurpose.ConwaySpending(a)    => (RedeemerTag.Spend, a.ix.value.toInt)
    case ConwayPlutusPurpose.ConwayMinting(a)     => (RedeemerTag.Mint, a.ix.value.toInt)
    case ConwayPlutusPurpose.ConwayCertifying(a)  => (RedeemerTag.Cert, a.ix.value.toInt)
    case ConwayPlutusPurpose.ConwayWithdrawing(a) => (RedeemerTag.Reward, a.ix.value.toInt)
    case ConwayPlutusPurpose.ConwayVoting(a)      => (RedeemerTag.Voting, a.ix.value.toInt)
    case ConwayPlutusPurpose.ConwayProposing(a)   => (RedeemerTag.Proposing, a.ix.value.toInt)

  private def usedPurposesOf(
      pp: PParams[Conway],
      utxo: UTxO[Conway],
      tx: ConwayTx
  ): Vector[ConwayPlutusPurpose[xyz.kd5ujc.scarab.ledger.era.AsIxItem]] =
    val p = summon[AlonzoEraPParams[Conway]]
    val u = summon[AlonzoEraUTxO[Conway]]
    val top = u.txOf.bodyOf.top
    val protVer = p.ppProtocolVersionL.get(pp)
    val (_, used) = AlonzoPlutusEvaluate.resolveNeededPlutusScriptsWithPurpose[Conway](
      protVer,
      u.getScriptsProvided(utxo, tx),
      u.getScriptsNeeded[TxLevel.Top](utxo, u.txOf.body[TxLevel.Top](tx)(using top))(using top),
      Map.empty
    )
    used.toVector.map(_._1)

  test(
    "three-way Conway script-context parity across all recorded Preview, preprod and voter cases"
  ) {
    val conwayRows = rows.filter(r =>
      field[String](r, "era") == "Conway" && field[Boolean](field[Json](r, "oracle"), "collected")
    )
    assert(conwayRows.nonEmpty, "expected recorded Conway cases")

    var totalScripts = 0
    var scarabMatches = 0
    var scalusMatches = 0

    for row <- conwayRows do
      val c = loadConway(row)
      val pp = PParams[Conway](
        ConwayPParams.fromStored(c.params).fold(e => fail(e.toString), identity)
      )
      val utxo = UTxOs.fromStored[Conway](c.utxo).fold(e => fail(s"$e"), identity)
      val usedPurposes = usedPurposesOf(pp, utxo, c.scarabTx)
      val scarabReqs = AlonzoPlutusEvaluate
        .collectPlutusScriptsWithContext[Conway](c.posix, pp, c.scarabTx, utxo)
        .fold(e => fail(s"Scarab failed to collect ${c.name}: $e"), identity)
        .toVector
        .map(xyz.kd5ujc.scarab.ledger.era.PlutusWithContext.evalRequest)

      val expectedScripts = field[Vector[Json]](field[Json](row, "oracle"), "scripts")
      assertEquals(scarabReqs.size, expectedScripts.size, s"script count for ${c.name}")
      assertEquals(usedPurposes.size, expectedScripts.size, s"purpose count for ${c.name}")

      val scalusTx = ScalusLedgerBridge
        .decodeScalusTx(c.txBytes)
        .fold(e => fail(s"Scalus tx decode failed on ${c.name}: ${e.message}"), identity)
      val scalusUtxos = c.utxo.toVector
        .traverse { (in, out) =>
          (ScalusLedgerBridge.toScalusTxIn(in), ScalusLedgerBridge.toScalusTxOut(out)).tupled
        }
        .fold(e => fail(s"Scalus UTxO bridge failed on ${c.name}: ${e.message}"), _.toMap)
      val scalusRedeemersByKey: Map[(RedeemerTag, Int), scalus.cardano.ledger.Redeemer] =
        scalusTx.witnessSet.redeemers
          .map(_.value.toSeq.map(r => (r.tag, r.index) -> r).toMap)
          .getOrElse(Map.empty)
      val mpv = MajorProtocolVersion(c.protocolMajor)

      for (((scReq, expJson), purpose), idx) <-
          scarabReqs.zip(expectedScripts).zip(usedPurposes.reverse).zipWithIndex
      do
        totalScripts += 1
        val ref = ReferenceRequests.reference(expJson)
        ReferenceRequests.sameRequest(scReq, ref, s"${c.name}[$idx]")
        scarabMatches += 1

        val key = toScalusRedeemerKey(purpose)
        val redeemer = scalusRedeemersByKey.getOrElse(
          key,
          fail(s"${c.name}[$idx]: missing Scalus redeemer for pointer $key")
        )
        val scalusData = scReq.language match
          case PlutusLanguage.V1 =>
            LedgerToPlutusTranslation
              .getScriptContextV1(redeemer, scalusTx, scalusUtxos, c.slotConfig, mpv)
              .toData
          case PlutusLanguage.V2 =>
            LedgerToPlutusTranslation
              .getScriptContextV2(redeemer, scalusTx, scalusUtxos, c.slotConfig, mpv)
              .toData
          case PlutusLanguage.V3 | PlutusLanguage.V4 =>
            val datum =
              if redeemer.tag == RedeemerTag.Spend then
                spendingDatumFor(scalusTx, scalusUtxos, redeemer.index)
              else None
            LedgerToPlutusTranslation
              .getScriptContextV3(redeemer, datum, scalusTx, scalusUtxos, c.slotConfig, mpv)
              .toData
        val scalusCtxDigest = ReferenceRequests.sha256(
          DataSerialisation.serialise(ScalusDataBridge.fromScalus(scalusData))
        )
        val ctxArg = scReq.args.lastOption.getOrElse(fail(s"${c.name}[$idx]: empty Plutus args"))
        val scCtxDigest = ReferenceRequests.sha256(DataSerialisation.serialise(ctxArg))
        assertEquals(
          scalusCtxDigest,
          scCtxDigest,
          s"${c.name}[$idx] (${scReq.language}, pointer=$key, PV ${c.protocolMajor}): Scalus ScriptContext digest differs from Haskell/Scarab"
        )
        scalusMatches += 1

    println(
      s"Conway recorded script contexts (${conwayRows.size} txs, $totalScripts scripts): " +
        s"scarab=$scarabMatches/$totalScripts, scalus=$scalusMatches/$totalScripts (exact pointer-matched)"
    )
    assertEquals(scarabMatches, totalScripts, "Scarab must match 100% of Haskell Conway contexts")
    assertEquals(
      scalusMatches,
      totalScripts,
      s"Scalus LedgerToPlutusTranslation must match all $totalScripts recorded Conway script contexts"
    )
  }

  test("three-way Conway collection refusal on recorded NoRedeemer voter cases") {
    val uncollectedConway = rows.filter(r =>
      field[String](r, "era") == "Conway" && !field[Boolean](field[Json](r, "oracle"), "collected")
    )
    assertEquals(uncollectedConway.size, 2, "expected 2 uncollected Conway voter NoRedeemer cases")

    for row <- uncollectedConway do
      val c = loadConway(row)
      val expectedKinds = field[Vector[String]](field[Json](row, "oracle"), "failureKinds")
      val pp = PParams[Conway](
        ConwayPParams.fromStored(c.params).fold(e => fail(e.toString), identity)
      )
      val utxo = UTxOs.fromStored[Conway](c.utxo).fold(e => fail(s"$e"), identity)

      val scarabErrs = AlonzoPlutusEvaluate
        .collectPlutusScriptsWithContext[Conway](c.posix, pp, c.scarabTx, utxo) match
        case Left(errs) => errs.toList
        case Right(ok)  => fail(s"${c.name}: expected Scarab CollectError, got ${ok.size} scripts")
      val scarabKinds = scarabErrs.map {
        case CollectError.NoRedeemer(_)     => "NoRedeemer"
        case CollectError.NoWitness(_)      => "NoWitness"
        case CollectError.NoCostModel(_)    => "NoCostModel"
        case CollectError.BadTranslation(_) => "BadTranslation"
      }
      assertEquals(scarabKinds, expectedKinds.toList, s"Scarab CollectError kinds for ${c.name}")

      // Exercise Scalus's own ExactSetOfRedeemersValidator and assert the fixture-pinned
      // missing voting-redeemer pointer(s) directly (independent of Scalus's tx decoding).
      val expectedMissing: Set[(RedeemerTag, Int)] = c.name match
        case "voters/transaction-order-indices" =>
          Set((RedeemerTag.Voting, 0))
        case "voters/canonical-order-indices" =>
          Set((RedeemerTag.Voting, 0), (RedeemerTag.Voting, 2))
        case other =>
          fail(s"unexpected uncollected Conway voter fixture: $other")
      assertEquals(
        expectedMissing.size,
        expectedKinds.size,
        s"fixture-pinned missing-redeemer count for ${c.name}"
      )

      val scalusTx = ScalusLedgerBridge
        .decodeScalusTx(c.txBytes)
        .fold(e => fail(s"Scalus tx decode failed on ${c.name}: ${e.message}"), identity)
      val scalusUtxos = c.utxo.toVector
        .traverse { (in, out) =>
          (ScalusLedgerBridge.toScalusTxIn(in), ScalusLedgerBridge.toScalusTxOut(out)).tupled
        }
        .fold(e => fail(s"Scalus UTxO bridge failed on ${c.name}: ${e.message}"), _.toMap)
      val scalusPp = ScalusLedgerBridge
        .toScalusProtocolParams(c.params)
        .fold(e => fail(s"Scalus PParams conversion failed on ${c.name}: ${e.message}"), identity)
      val sCtx = ScalusContext(
        env = ScalusUtxoEnv(
          slot = 0L,
          params = scalusPp,
          certState = ScalusCertState.empty,
          network = ScalusNetwork.Testnet,
          treasury = ScalusCoin.zero
        ),
        slotConfig = c.slotConfig
      )
      val sState = ScalusState(utxos = scalusUtxos)

      ExactSetOfRedeemersValidator.validate(sCtx, sState, scalusTx) match
        case Left(ex: TransactionException.ExactSetOfRedeemersException) =>
          assertEquals(
            ex.missingRedeemers,
            expectedMissing,
            s"Scalus ExactSetOfRedeemersValidator missingRedeemers for ${c.name}"
          )
        case other =>
          fail(
            s"${c.name}: expected Scalus ExactSetOfRedeemersValidator to refuse with ExactSetOfRedeemersException, got $other"
          )
  }
