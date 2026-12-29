// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.era.dijkstra

import cats.{Id, Monad}
import cats.syntax.all.*
import cats.data.{NonEmptyList, NonEmptySet}
import scala.collection.immutable.SortedSet
import xyz.kd5ujc.scarab.ledger.EraDefaultReaders.*
import xyz.kd5ujc.scarab.codec.{Bytes, Node, Value}
import xyz.kd5ujc.scarab.crypto.Blake2b
import xyz.kd5ujc.scarab.ledger as flat
import xyz.kd5ujc.scarab.ledger.Unsigned.Width.W32
import xyz.kd5ujc.scarab.ledger.{Nonce, Unsigned}
import xyz.kd5ujc.scarab.ledger.era.*
import xyz.kd5ujc.scarab.ledger.era.Relation.*
import xyz.kd5ujc.scarab.ledger.era.dijkstra.DijkstraCorpus.*
import xyz.kd5ujc.scarab.ledger.era.rules.*
import xyz.kd5ujc.scarab.ledger.rules.Globals
import xyz.kd5ujc.scarab.ledger.state.{
  BlocksMade,
  ChainAccountState,
  Coin,
  Dijkstra,
  EpochNo,
  Hash32,
  LedgerState,
  LeiosCommittee,
  Network,
  TxIx,
  UtxoTables
}
import xyz.kd5ujc.scarab.plutus.{EvalFailure, EvalResult, ExUnits, PlutusLanguage, ScarabEvaluator}
import xyz.kd5ujc.scarab.uplc.ledger.EvaluationError
import xyz.kd5ujc.scarab.protocol.ReferenceBuild

/** The reference's BBODY cases that run for Dijkstra (`eras/dijkstra/impl/testlib/Test/Cardano/
  * Ledger/Dijkstra/Imp.hs`, cardano-ledger 9df9f98c, which runs Conway's driver and so Alonzo's and
  * Shelley's, each `withImpInitEachEraVersion`, at Dijkstra's one version, 12), each with its exact
  * expectation, on blocks made only by `DijkstraBlock.decode` of bytes whose header commits to its
  * body, the transactions built as the Imp's fixups leave them (`DijkstraImpBatch`: real CBOR, real
  * signatures, the reference's script binaries checked by hash), every check run and every script
  * evaluated:
  *   - Shelley's (`Shelley/Imp/BbodySpec.hs`): a header's declared size and hash past its body's,
  *     and a block holding its transaction twice, refused by LEDGERS with at least the inputs as
  *     bad (`:28`, `:43`, `:58`);
  *   - Alonzo's (`Alonzo/Imp/BbodySpec.hs`): for each of Dijkstra's four languages, a block
  *     admitted with a phase-2-invalid and a valid transaction of each script purpose (spending,
  *     minting, withdrawing, certifying), each invalid one first refused flagged valid with exactly
  *     its script's failure, on the script stake credential registered before it (`:49`, which runs
  *     for Dijkstra: `disableInConformanceIt` is an `it`, `Shelley/ImpTest.hs:880-888`); the
  *     block's execution units past `maxBlockExUnits`, each script spend after the transaction
  *     producing its collateral, as the block records them (`:96`, as cardano-ledger cf400247
  *     writes it: the block's limit shrunk to the transaction's, two spends, LEDGERS's
  *     `TooManyExUnits`);
  *   - Conway's: the block's reference scripts past `maxRefScriptSizePerBlock`, held before the
  *     block and created in it, LEDGERS's failure since cardano-ledger cf400247
  *     (`Conway/Imp/LedgersSpec.hs:32`, `:76`; `BbodySpec.hs:43`, `:86` at 9df9f98c); and, of
  *     `Conway/Imp/BbodySpec.hs` at 9df9f98c, which cf400247 removes with the function, the
  *     function `totalRefScriptSizeInBlock` on a block's transactions as they are applied, and on
  *     every prefix of them before (`:122`), and with a collateral return holding the script, its
  *     transaction first refused flagged valid with exactly its script's failure (`:195`);
  *   - Dijkstra's (`Dijkstra/Imp/BbodySpec.hs`): a Peras certificate and a header's highest major
  *     version below the parameters' (`:25`, `:38`).
  *
  * The parameters are the testnet's genesis files' with the chain's cost models, so the values the
  * cases compute from them (the units, the limits) are those parameters', but for `:49`, which runs
  * at the Imp's units (`impUnits`): at the testnet's the same block is refused for them. A
  * transaction the Imp's fixups fund from its root output is funded from an input of its own, but
  * for the last of `:122`, which spends the output its root spend leaves, as the Imp's root then
  * is.
  *
  * What the cases bind of the block's reference scripts: on the function, the accumulation of the
  * block's outputs from version 11, a valid transaction's outputs and an invalid one's collateral
  * return (`:122`, `:195`), which a mutant without it, or with the two kinds of outputs swapped,
  * fails; through BBODY, `:86` refuses only the set before LEDGERS without the accumulation, and a
  * crafted case, the rule's reading of the pinned source rather than a reference recording, binds
  * the set before LEDGERS (`Dijkstra/Rules/Bbody.hs:394`): a block that spends an output holding a
  * reference script and then reads it, which a mutant reading the set after LEDGERS refuses for
  * LEDGERS's failure alone, without the reference scripts'. Two things the function does that
  * Dijkstra cannot show:
  *   - the version boundary: Dijkstra's version is never below 12 (`ProtVerLow DijkstraEra = 12`,
  *     `libs/cardano-ledger-core/internal/Cardano/Ledger/Internal/Definition/Era.hs:137-141`, and a
  *     version only follows its own, `pvCanFollow`, `Shelley/PParams.hs:332-340`), so the branch to
  *     10 is unreachable in the era; it is to be bound by Conway's BBODY on the era types (#85),
  *     which runs at 10 and 11, and the function at those versions is checked here as `:122` and
  *     `:195` give it;
  *   - the union's bias, the set's own entry kept, but for the edge listed below: an output's key
  *     is its body's id with an index, below the outputs' count for `txouts` and at it for
  *     `collOuts` (`mkCollateralTxIn`, `Babbage/Collateral.hs:52-60`), so a key both in the set and
  *     among a transaction's outputs, a transaction the block repeats or the chain applied before,
  *     holds the output that body gives it either way.
  *
  * Incomplete (CNF-2):
  *   - the union's bias at the edge of `mkCollateralTxIn`: a body of 65,536 outputs or more puts
  *     its collateral return at `maxBound`, the key of its 65,536th output, so the same body
  *     applied valid and then invalid shows the bias. Its outputs' encoding alone is past the
  *     testnet's transactions (16,384 bytes) and block bodies (90,112: `chainChecks` bounds the
  *     size a header declares, `eras/shelley/impl/src/Cardano/Ledger/Chain.hs:65-80`, and BBODY
  *     holds the body to it), and no case builds one;
  *   - the draws, each fixed (#85,
  *     https://github.com/KD5UJC-XYZ/scarab/issues/85#issuecomment-7064531535): of `:49`, the valid
  *     transactions at the top level, not nested in a sub-transaction, the other of V4's two
  *     (`dijkstraTopTxFromAnyLevel`, `Dijkstra/ImpTest.hs:118-131`), which is not run, and the
  *     minted token's name and one token; of the transactions without scripts that Shelley's `:28`
  *     and `:43` and Dijkstra's `:25` and `:38` submit (`submitAnyTx_`), the top level, where the
  *     pin, with no script context, also draws the transaction nested in a sub-transaction, which
  *     is not run; the payer's address where the Imp draws a fresh key's (`freshKeyAddr_`,
  *     `freshKeyAddrNoPtr_`); the fees and amounts, fixed and not the fixups' (`fixupTxOuts` draws
  *     an amount before `ensureMinCoinTxOut`, and `fixupFees` derives the change from the root's
  *     balance): what the cases show is that their fixed fees and outputs satisfy the ledger's
  *     minima where LEDGER applies them. The refusals flagged valid (`:49`, `:195`) are compared by
  *     each failing script's machine error and trace and the request it ran, as `EraUtxosSuite`
  *     compares them: the machine's failure holds terms, equal only as the same object.
  */
trait DijkstraBbodyImpCases[F[_]](using F: Monad[F]) extends munit.Assertions:
  private given ReferenceBuild = ReferenceBuild.Leios

  /** A case, run by the suite as its test of `name`. */
  protected def register(name: String)(body: => F[Unit]): Unit

  /** A case that runs no block through `runner`. */
  private def syncTest(name: String)(body: => Unit): Unit = register(name)(F.unit.map(_ => body))
  private given BothLevels[TxLevel.Top] = BothLevels.Top
  private val tx = EraTx.dijkstra
  private val bodies = EraTxBody.dijkstra
  private val B = DijkstraImpBatch

  private def ok[A](e: Either[?, A]): A = e.fold(v => fail(s"$v"), identity)

  // ---- the parameters, the globals and the state -----------------------------------------------------

  private lazy val stored: flat.ProtocolParams =
    def genesis(era: String) = json(s"fixtures/leios/testnet/config/$era-genesis.json")
    flat.dijkstra.DijkstraFixture.genesis.upgrade(
      flat.ProtocolParams
        .fromGenesis(genesis("shelley"), genesis("alonzo"), Some(genesis("conway")))
        .fold(e => fail(e.toString), identity)
    )

  private lazy val pp: PParams[Dijkstra] =
    val languages = PlutusLanguage.values.map(l => s"Plutus$l" -> l).toMap
    val models = json("fixtures/reference/leios-testnet-chain-contexts/cases.json").hcursor
      .get[Map[String, Vector[BigInt]]]("costModels")
      .fold(e => fail(e.message), identity)
      .map((name, values) => languages.getOrElse(name, fail(name)).id -> values)
    PParams
      .lensHKD[Dijkstra]
      .andThen(EraPParams.dijkstra.hkdCostModelsL[Id])
      .replace(CostModels.from(models).fold(e => fail(e.toString), identity))(era(stored))

  private val protVer = EraPParams.dijkstra.ppProtocolVersionL

  private val globals: Globals =
    flat.TestLedger.globals
      .copy(ledger = flat.TestLedger.globals.ledger.copy(referenceBuild = ReferenceBuild.Leios))

  private lazy val history: flat.Horizon =
    val params = flat.Horizon.Params(100, 1000, 30, 30)
    flat.Horizon
      .History(
        xyz.kd5ujc.scarab.protocol.StateLayout.Leios,
        Vector.empty,
        flat.Horizon.Edge(0, 0, 0),
        params,
        Some(params)
      )
      .at(flat.Horizon.Transition.Unknown(Some(BigInt(0))))

  private val context =
    DijkstraUtxoContext(
      Network.Testnet,
      xyz.kd5ujc.scarab.ledger.SystemStart(java.time.Instant.EPOCH),
      history,
      flat.TxEnv.Validation.All
    )

  private lazy val start: LedgerState[Dijkstra] =
    xyz.kd5ujc.scarab.ledger.state.Build.dijkstra(EpochNo.fromUnsigned(0L), stored).es.ls

  /** The ledger state holding exactly the outputs of `utxo`. */
  private def holding(utxo: UTxO[Dijkstra]): LedgerState[Dijkstra] =
    start.copy[Dijkstra](utxo =
      start.utxo.copy[Dijkstra](
        utxo = UtxoTables(
          flat.Utxo(utxo.unUTxO.view.mapValues(StoredTxOut.dijkstra.toStored).toMap)
        ),
        instantStake = ok(EraStake.dijkstra.addInstantStake(utxo, start.utxo.instantStake))
      )
    )

  // ---- transactions as the fixups leave them ---------------------------------------------------------

  private lazy val payer = flat.TestLedger.key()
  private def paid(coin: BigInt): Node = B.out(B.keyAddress(payer), coin)

  /** A transaction as a block holds it: its bytes, and in the era's types. */
  private final case class Built(raw: Bytes, era: DijkstraTx[TxLevel.Top])

  private def built(body: Node, wits: Node, valid: Boolean = true): Built =
    val raw = B.encode(B.arr(body, wits, B.nil, B.leaf(Value.Bool(valid))))
    Built(raw, ok(DijkstraTx.inBlock(node(raw))))

  /** `mkBasicTx mkBasicTxBody` as the fixups leave it: the payer's input `in` of 10 ada spent, a
    * fee of 2 ada and the change to the payer, signed by the payer.
    */
  private def basic(in: B.In): Built =
    val body = B.body(0 -> B.set(in.node), 1 -> B.arr(paid(8000000)), 2 -> B.uint(2000000))
    built(body, B.witnesses(body, Vector(payer)))

  /** `sendCoinTo` of `makeCollateralInput` (`Alonzo/ImpTest.hs:148-153`, cardano-ledger 9df9f98c):
    * 30 ada to the payer, a transaction the Imp records, funded from `in` of 40 ada.
    */
  private def collateralOf(in: B.In): Built =
    val body = B.body(
      0 -> B.set(in.node),
      1 -> B.arr(paid(30000000), paid(8000000)),
      2 -> B.uint(2000000)
    )
    built(body, B.witnesses(body, Vector(payer)))

  /** An output holding `script` of the language tagged `tag` as its reference script. */
  private def refOut(coin: BigInt, tag: Int, script: Node): Node =
    B.cmap(
      B.uint(0) -> B.bytes(B.keyAddress(payer)),
      B.uint(1) -> B.uint(coin),
      B.uint(3) -> B.tagged(24, B.bytes(B.encode(B.arr(B.uint(tag), script))))
    )

  // ---- blocks made from bytes ------------------------------------------------------------------------

  /** The devnet's first Dijkstra block, which has no transaction: its bytes. */
  private lazy val plain: Bytes =
    devnetBlocks
      .map(_._2)
      .find(raw =>
        flat.Block.decodeShelley(raw) match
          case Right(flat.Block.Dijkstra(b)) => b.transactions.isEmpty
          case _                             => false
      )
      .getOrElse(fail("none"))

  private def items(n: Node): Vector[Node] = n.value match
    case Value.Arr(xs) => xs
    case other         => fail(s"not an array: $other")

  private def array(parts: Vector[Bytes]): Bytes =
    val n = parts.size
    val head =
      if n < 24 then Bytes.fromArray(Array((0x80 + n).toByte))
      else if n < 256 then Bytes.fromArray(Array(0x98.toByte, n.toByte))
      else Bytes.fromArray(Array(0x99.toByte, (n >> 8).toByte, n.toByte))
    parts.foldLeft(head)(_ ++ _)

  private def encoded(v: Value): Bytes = B.encode(B.leaf(v))

  /** `t` with only its flag set to `valid` (`isPhase2ValidTxL .~`): every other item the bytes it
    * holds.
    */
  private def withFlag(t: Built, valid: Boolean): Built =
    val raw = array(items(node(t.raw)).map(_.original).updated(3, encoded(Value.Bool(valid))))
    Built(raw, ok(DijkstraTx.inBlock(node(raw))))

  /** The devnet block with its body's parts and its header body's fields as `body` and `header`
    * make them, every other item the bytes it was read as.
    */
  private def crafted(
      body: Vector[Bytes] => Vector[Bytes],
      header: (Vector[Bytes], Bytes) => Vector[Bytes]
  ): Bytes =
    val outer = items(node(plain))
    val inner = items(outer(1))
    val signed = items(inner(0))
    val newBody = array(body(items(inner(1)).map(_.original)))
    val newHeader = array(
      Vector(array(header(items(signed(0)).map(_.original), newBody)), signed(1).original)
    )
    array(Vector(outer(0).original, array(Vector(newHeader, newBody))))

  /** The header the Imp makes for a block (`tryTxsInBlock`, `Shelley/ImpTest.hs:1751-1784`,
    * cardano-ledger 9df9f98c): its body's size and hash (fields 6 and 7), and the version info of
    * the parameters' version, 12 and 0 (field 9).
    */
  private def imp(fields: Vector[Bytes], body: Bytes): Vector[Bytes] =
    fields
      .updated(6, encoded(Value.UInt(BigInt(body.size))))
      .updated(7, encoded(Value.ByteString(Blake2b.hash256.hash(body))))
      .updated(9, array(Vector(encoded(Value.UInt(12)), encoded(Value.UInt(0)))))

  /** A block of `txs`, its header as the Imp makes it and then as `modify` changes it. */
  private def blockOf(
      txs: Vector[Built],
      body: Vector[Bytes] => Vector[Bytes] = identity,
      modify: Vector[Bytes] => Vector[Bytes] = identity
  ): Bytes =
    crafted(
      parts => body(parts.updated(0, array(txs.map(_.raw)))),
      (fields, newBody) => modify(imp(fields, newBody))
    )

  private def run(raw: Bytes, state: LedgerState[Dijkstra], params: PParams[Dijkstra] = pp) =
    DijkstraBbodyRun.bbody(
      globals,
      DijkstraBbodyEnv.of(params, ChainAccountState(Coin(0), Coin(0)), Right(LeiosCommittee.empty)),
      ok(DijkstraBlock.decode(raw)),
      context,
      ShelleyBbodyState[Dijkstra](state, BlocksMade.empty),
      EraGovRun.dijkstraEmpty,
      ScarabEvaluator.default,
      flat.Verdicts.Direct,
      ScarabEvaluator.defaultDecoder,
      slot => Right(slot * 1000)
    )

  /** How a prepared block is run with a number of workers ([[DijkstraPlanned.check]]): on as many
    * threads here, through the node's scheduler in `DijkstraBbodyImpWorkersSuite` (node).
    */
  protected def runner: DijkstraPlanned.Runner[F]

  /** The node's run of the block `raw` (`DijkstraBlockRun.program`), on the context's clock and era
    * history, with `evaluator`: serial, and prepared for the node's bounded parallel evaluation of
    * its scripts, each to the same result ([[DijkstraPlanned.check]]).
    */
  private def nodeChecked(
      raw: Bytes,
      state: LedgerState[Dijkstra],
      params: PParams[Dijkstra],
      evaluator: xyz.kd5ujc.scarab.plutus.ScriptEvaluator[Id]
  ): F[DijkstraPlanned.Checked] =
    val block = ok(DijkstraBlock.decode(raw))
    DijkstraPlanned.check[F](s"block ${block.blockHeader.header.hash.hex}", evaluator, runner)(
      nodeProgram(raw, state, params, _, _)
    )

  /** The node's era run of the block `raw` as a body program, with `evaluator`. */
  private def nodeProgram(
      raw: Bytes,
      state: LedgerState[Dijkstra],
      params: PParams[Dijkstra],
      evaluator: xyz.kd5ujc.scarab.plutus.ScriptEvaluator[Id],
      observer: Option[DijkstraPhase2.Observation => Unit] = None
  ): DijkstraBlockRun.Body =
    DijkstraBlockRun.program(
      globals,
      DijkstraBbodyEnv.of(params, ChainAccountState(Coin(0), Coin(0)), Right(LeiosCommittee.empty)),
      ok(DijkstraBlock.decode(raw)),
      context.systemStart,
      context.epochInfo,
      ShelleyBbodyState[Dijkstra](state, BlocksMade.empty),
      EraGovRun.dijkstraEmpty,
      evaluator,
      flat.Verdicts.Direct,
      ScarabEvaluator.defaultDecoder,
      slot => Right(slot * 1000),
      observer
    )

  /** An evaluator that counts the scripts it is asked to run. */
  private final class CountingEvaluator extends xyz.kd5ujc.scarab.plutus.ScriptEvaluator[Id]:
    private val runs = java.util.concurrent.atomic.AtomicInteger(0)
    def evaluate(request: xyz.kd5ujc.scarab.plutus.EvalRequest): EvalResult =
      val _ = runs.incrementAndGet()
      ScarabEvaluator.default.evaluate(request)
    def count: Int = runs.get

  /** The node's serial run of the block `raw` ([[nodeChecked]]). */
  private def nodeRun(
      raw: Bytes,
      state: LedgerState[Dijkstra],
      params: PParams[Dijkstra],
      evaluator: xyz.kd5ujc.scarab.plutus.ScriptEvaluator[Id]
  ): F[DijkstraBlockRun.Result] = nodeChecked(raw, state, params, evaluator).map(_.serial)

  private def refused(
      raw: Bytes,
      state: LedgerState[Dijkstra],
      params: PParams[Dijkstra] = pp
  ): Vector[BbodyPredFailure[Dijkstra]] =
    run(raw, state, params) match
      case Right(Left(fs)) => fs.toChain.toVector
      case other           => fail(s"not refused: $other")

  private def into[A](f: A)(using i: InjectBbodyFailure[A, Dijkstra]): BbodyPredFailure[Dijkstra] =
    i.injectFailure(f)

  private val (in1, in2) = (B.fresh(0x01), B.fresh(0x02))
  private lazy val funded = B.utxo(in1 -> paid(10000000), in2 -> paid(10000000))

  syncTest("the control: BBODY admits a block of one transaction as the Imp makes it") {
    val raw = blockOf(Vector(basic(in1)))
    run(raw, holding(funded)) match
      case Right(Right(_)) => ()
      case other           => fail(s"not admitted: $other")
  }

  // ---- Shelley's: `Shelley/Imp/BbodySpec.hs` --------------------------------------------------------

  syncTest("WrongBlockBodySizeBBODY (Shelley/Imp/BbodySpec.hs:28)") {
    // `blockBodySizeBlockHeaderL %~ (+ 1)`: supplied the body's size, expected the header's
    val block = ok(DijkstraBlock.decode(blockOf(Vector(basic(in1)))))
    val size = EraBlockBody.dijkstra.blockBodySize(protVer.get(pp), block.blockBody)
    val declared = blockOf(
      Vector(basic(in1)),
      modify = _.updated(6, encoded(Value.UInt(BigInt(size) + 1)))
    )
    assertEquals(
      refused(declared, holding(funded)),
      Vector(
        into(
          new ShelleyBbodyPredFailure.WrongBlockBodySizeBBODY[Dijkstra](Mismatch(size, size + 1))
        )
      )
    )
  }

  syncTest("InvalidBodyHashBBODY (Shelley/Imp/BbodySpec.hs:43)") {
    // `blockBodyHashBlockHeaderL .~ invalidBodyHash`: supplied the body's hash, expected the header's
    val invalid = ok(Hash32.fromBytes(Bytes.fromArray(Array.fill(32)(9.toByte))))
    val raw =
      blockOf(Vector(basic(in1)), modify = _.updated(7, encoded(Value.ByteString(invalid.bytes))))
    val block = ok(DijkstraBlock.decode(raw))
    assertEquals(
      refused(raw, holding(funded)),
      Vector(
        into(
          new ShelleyBbodyPredFailure.InvalidBodyHashBBODY[Dijkstra](
            Mismatch(EraBlockBody.dijkstra.hashBlockBody(block.blockBody), invalid)
          )
        )
      )
    )
  }

  syncTest("LedgersFailure (Shelley/Imp/BbodySpec.hs:58)") {
    // `modifyBlockBody protVer $ txSeqBlockBodyL %~ \txs -> txs <> txs`, the header committing to
    // the body: at least the second copy's inputs as bad (`withTxsInModifiedFailingSubsetBlockM`)
    val once = basic(in1)
    val raw = blockOf(Vector(once, once))
    val block = ok(DijkstraBlock.decode(raw))
    val badInputs = NonEmptySet
      .fromSet(
        SortedSet.from(
          EraBlockBody.dijkstra
            .txSeqBlockBody(block.blockBody)
            .flatMap(t => bodies.inputs[TxLevel.Top](tx.body(t)))
        )
      )
      .getOrElse(fail("no input"))
    val expected = Set(into(new ShelleyUtxoPredFailure.BadInputsUTxO[Dijkstra](badInputs)))
    val failures = refused(raw, holding(funded)).toSet
    assertEquals(failures.intersect(expected), expected)
  }

  // ---- Dijkstra's: `Dijkstra/Imp/BbodySpec.hs` ------------------------------------------------------

  syncTest("PerasCertValidationFailed (Dijkstra/Imp/BbodySpec.hs:25)") {
    // `modifyBlockBody protVer $ perasCertBlockBodyL .~ SJust perasCert`, the header committing to
    // the body; the nonce is the header's previous nonce
    val cert = Bytes.fromArray(Array.fill(4)(1.toByte))
    val raw = blockOf(Vector(basic(in1)), body = _.updated(2, encoded(Value.ByteString(cert))))
    val block = ok(DijkstraBlock.decode(raw))
    val nonce = LeiosEraBlockHeader.dijkstra.prevNonceBlockHeader(block)
    assertEquals(nonce, Nonce.Neutral)
    assertEquals(
      refused(raw, holding(funded)),
      Vector(
        into(DijkstraBbodyPredFailure.PerasCertValidationFailed[Dijkstra](PerasCert(cert), nonce))
      )
    )
  }

  syncTest("HeaderProtVerTooLow (Dijkstra/Imp/BbodySpec.hs:38)") {
    // `bhviHighestSupportedMajorVersion = pred`, the Imp's 12 at the parameters' 12: supplied the
    // header's 11, expected 12
    assertEquals(protVer.get(pp).pvMajor.value, 12)
    val raw = blockOf(
      Vector(basic(in1)),
      modify = _.updated(9, array(Vector(encoded(Value.UInt(11)), encoded(Value.UInt(0)))))
    )
    assertEquals(
      LeiosEraBlockHeader.dijkstra
        .versionInfoBlockHeader(ok(DijkstraBlock.decode(raw)))
        .bhviHighestSupportedMajorVersion,
      Unsigned.lit[W32](11)
    )
    assertEquals(
      refused(raw, holding(funded)),
      Vector(
        into(
          DijkstraBbodyPredFailure.HeaderProtVerTooLow[Dijkstra](
            Mismatch(Unsigned.lit[W32](11), Unsigned.lit[W32](12))
          )
        )
      )
    )
  }

  // ---- Alonzo's: `Alonzo/Imp/BbodySpec.hs:96`, cardano-ledger 9df9f98c, for each language -----------

  /** `alwaysSucceedsWithDatum` of each language, its binary and the hash its comment lists
    * (`libs/cardano-ledger-core/testlib/Test/Cardano/Ledger/Plutus/Examples.hs:109-181`,
    * cardano-ledger 9df9f98c), with its language's tag and its witness set's key.
    */
  private val alwaysSucceedsWithDatum: Vector[(PlutusLanguage, Int, Int, Bytes, Bytes)] = Vector(
    (
      PlutusLanguage.V1,
      1,
      3,
      hex(
        "583d010000333333222222222323253330093370e900118059baa3007300a00214984c8cc01c0040058c018004" +
          "c018dd5000aab9d5744ae6955cf2ba157361"
      ),
      hex("dd9849ea907bc9bd9fc372d5d3e4e252d7a35d3b461c04e25d3b93ef")
    ),
    (
      PlutusLanguage.V2,
      2,
      6,
      hex(
        "583d010000333333222222222323253330093370e900118059baa3007300a00214984c8cc01c0040058c018004" +
          "c018dd5000aab9d5744ae6955cf2ba157361"
      ),
      hex("4f71b097e95d0df74efe265883545be88cd13797b58bee5b0eba9601")
    ),
    (
      PlutusLanguage.V3,
      3,
      7,
      hex(
        "58ab0101009800aab9daba2ab9aaab9eaba1ab9c48888889660026464b30013370e90011804800c4cc00888c8c" +
          "94cd4d6600266e1d2000001891909118010019805000c56600266e1d200200189091000c5900b2016300a00221" +
          "4a22940c030004dd518038009803000c528200e37546a66002446464253001005801c009001180398050011803" +
          "00098029baa0022220012233002300500130080018a4d1326330024901035054350049900501"
      ),
      hex("90a4869bd26787c6e649fbc84b03dfbd7ef4f46fcd619d5931fd0280")
    ),
    (
      PlutusLanguage.V4,
      4,
      8,
      hex(
        "58590102003322232993370e90014800c880094a19900191000a4532600c00328009803800a50024928d280993" +
          "19801a49035054350049a930dd54c9bac001914800c8a400645001006802400a6eb8c024004244440045742ae7" +
          "01"
      ),
      hex("0c764807708e1366d1c9d7f87ab18d57790a1e317abb147b24046c30")
    )
  )

  syncTest("the reference's example scripts hash as their comments list") {
    alwaysSucceedsWithDatum.foreach((lang, tag, _, script, hash) =>
      assertEquals(B.scriptHash(tag, script), hash, s"$lang")
    )
    assertEquals(B.scriptHash(2, purposeIsWellformedNoDatumV2), purposeIsWellformedNoDatumV2Hash)
    assertEquals(purposeIsWellformedNoDatumV2.size, 443)
    assertEquals(B.scriptHash(3, alwaysFailsNoDatumV3), alwaysFailsNoDatumV3Hash)
  }

  alwaysSucceedsWithDatum.foreach { (lang, _, witnessKey, script, hash) =>
    syncTest(s"$lang: enforces ppMaxBlockExUnits (Alonzo/Imp/BbodySpec.hs:96)") {
      // at cardano-ledger cf400247 the block's limit shrunk to the transaction's, "so that two
      // transactions are enough to exceed it" (`:97-100`); then `txCount = 1 + max (bMem `div`
      // tMem) (bSteps `div` tSteps)` transactions, two, each spending an output of the script with
      // the datum 0 (`PlutusArgs (P.I 0) (Just $ P.I 0)`, `Alonzo/ImpTest.hs:404`, cardano-ledger
      // 9df9f98c) and the redeemer `(Data (P.I 0), maxTxUnits)`; LEDGERS refuses the block after
      // the second (`TooManyExUnits`, `Conway/Rules/Ledgers.hs:223-226`, 24a556573b), through
      // `alonzoToConwayBbodyPredFailure` (`Conway/Rules/Bbody.hs:225`)
      val shrunk = AlonzoEraPParams
        .ppMaxBlockExUnitsL[Dijkstra]
        .replace(AlonzoEraPParams.ppMaxTxExUnitsL[Dijkstra].get(pp))(pp)
      val maxBlockUnits = AlonzoEraPParams.ppMaxBlockExUnitsL.get(shrunk).units
      val maxTxUnits = AlonzoEraPParams.ppMaxTxExUnitsL.get(shrunk).units
      val txCount =
        1 + (maxBlockUnits.mem / maxTxUnits.mem).max(maxBlockUnits.steps / maxTxUnits.steps)
      val mismatch = Mismatch[RelLTEQ, ExUnits](
        ExUnits(txCount * maxTxUnits.mem, txCount * maxTxUnits.steps),
        maxBlockUnits
      )
      val datum = B.uint(0)
      val redeemers = B.cmap(
        B.arr(B.uint(0), B.uint(0)) ->
          B.arr(B.uint(0), B.arr(B.uint(maxTxUnits.mem), B.uint(maxTxUnits.steps)))
      )
      // each spend as `submitTx_` leaves it, after the transaction its fixups submit while the block
      // records (`addCollateralInput`, `Alonzo/ImpTest.hs:148-168`, cardano-ledger 9df9f98c;
      // `withTxsInFailingBlock`, `Shelley/ImpTest.hs:1446, 1740-1746`): the collateral's producer
      // (`collateralOf`), then the spend, the script's output first among its inputs (the
      // redeemer's index 0, as `fixupRedeemerIndices` leaves it), the fee's input, the producer's
      // 30 ada as its collateral, the change, the datum, the script and the integrity hash. The
      // state before the block holds the scripts' outputs (`produceScript`, before it) and the
      // inputs that fund the pairs, not the collateral
      val pairs = (0 until txCount.toInt).toVector.map { i =>
        val (scriptIn, feeIn, fund) = (B.fresh(0x10 + i), B.fresh(0x40 + i), B.fresh(0x70 + i))
        val producer = collateralOf(fund)
        def bodyOf(integrity: Bytes) = B.body(
          0 -> B.set(scriptIn.node, feeIn.node),
          1 -> B.arr(paid(12000000)),
          2 -> B.uint(3000000),
          11 -> B.bytes(integrity),
          13 -> B.set(outOf(producer).node)
        )
        def txOf(integrity: Bytes) =
          val body = bodyOf(integrity)
          built(
            body,
            B.witnesses(
              body,
              Vector(payer),
              4 -> B.set(datum),
              5 -> redeemers,
              witnessKey -> B.set(B.bytes(script))
            )
          )
        val integrity = ScriptIntegrity
          .mkScriptIntegrity[Dijkstra, TxLevel.Top](
            pp,
            txOf(Bytes(Vector.fill(32)(0.toByte))).era,
            Set(lang)
          )
          .map(ScriptIntegrity.hashScriptIntegrity(_))
          .getOrElse(fail("no script integrity"))
        val external = B.utxo(
          scriptIn -> B.datumHashOut(B.scriptAddress(hash), 5000000, B.dataHash(datum)),
          feeIn -> paid(10000000),
          fund -> paid(40000000)
        )
        (Vector(producer, txOf(integrity)), external)
      }
      val txs = pairs.flatMap(_._1)
      val utxo = UTxO[Dijkstra](pairs.flatMap(_._2.unUTxO).toMap)
      assertEquals(txCount, BigInt(2))
      assertEquals(txs.size, 2 * txCount.toInt)
      // each admitted by LEDGER in turn, as the Imp submits it (`submitTx_`)
      assertEquals(submitted(txs, utxo).size, txs.size)
      assertEquals(
        refused(blockOf(txs), holding(utxo), shrunk),
        Vector(into(new AlonzoBbodyPredFailure.TooManyExUnits[Dijkstra](mismatch)))
      )
      assertEquals(
        into(new AlonzoBbodyPredFailure.TooManyExUnits[Dijkstra](mismatch)),
        DijkstraBbodyPredFailure.LedgersFailure[Dijkstra](
          ConwayLedgersPredFailure.TooManyExUnits[Dijkstra](mismatch)
        )
      )
    }
  }

  // ---- Alonzo's: `Alonzo/Imp/BbodySpec.hs:49`, cardano-ledger 9df9f98c, for each language -----------

  /** A script of `Examples.hs` (cardano-ledger 9df9f98c): its binary and the hash its comment
    * lists.
    */
  private final case class Example(script: Bytes, hash: Bytes)

  /** The scripts of `:42-45` for one language
    * (`libs/cardano-ledger-core/testlib/Test/Cardano/Ledger/Plutus/Examples.hs`, cardano-ledger
    * 9df9f98c: `alwaysFailsWithDatum` `:264-347`, `alwaysSucceedsNoDatum` `:34-106`,
    * `alwaysFailsNoDatum` `:184-261` and `evenRedeemerNoDatum` `:501-577`), beside
    * `alwaysSucceedsWithDatum` above.
    */
  private final case class EightScripts(
      alwaysFailsWithDatum: Example,
      alwaysSucceedsNoDatum: Example,
      alwaysFailsNoDatum: Example,
      evenRedeemerNoDatum: Example
  )

  private val eightScripts: Map[PlutusLanguage, EightScripts] = Map(
    PlutusLanguage.V1 -> EightScripts(
      alwaysFailsWithDatum = Example(
        hex(
          "58340100003333322222222323253330083370e900118051baa30063009002161498c014004c014dd5000aab" +
            "9d5744ae6955cf2ba101"
        ),
        hex("fb96118db82531c7eec57c892af422fd002d48a5591dc99b9c321685")
      ),
      alwaysSucceedsNoDatum = Example(
        hex(
          "5833010000333332222222323253330073370e900118049baa30053008002161498c010004c010dd5000aab9" +
            "d5744ae6955cf2ba11"
        ),
        hex("38c32b1383b0024ad3c3a4b16996c2542051a5b1615973c252cd831d")
      ),
      alwaysFailsNoDatum = Example(
        hex(
          "5833010000333332222222323253330073370e900118049baa30053008002149858c010004c010dd5000aab9" +
            "d5744ae6955cf2ba11"
        ),
        hex("b92fb32a431f2739c4378eddcfd1372dbe0916d85a7585db109e4126")
      ),
      evenRedeemerNoDatum = Example(
        hex(
          "5845010000333332222222323253330073370e900118049baa3005300800216153330073370e900019b86375" +
            "a00890020a4c2c600800260086ea800555ceaba25734aae795d081"
        ),
        hex("640fd4a96649384fb9406fd251a57c1516200343fb2c3ef669011748")
      )
    ),
    PlutusLanguage.V2 -> EightScripts(
      alwaysFailsWithDatum = Example(
        hex(
          "58340100003333322222222323253330083370e900118051baa30063009002161498c014004c014dd5000aab" +
            "9d5744ae6955cf2ba101"
        ),
        hex("46b9f33a9b0a7a712af70cb8789ae84417ec379017a8c0143e82ded1")
      ),
      alwaysSucceedsNoDatum = Example(
        hex(
          "5833010000333332222222323253330073370e900118049baa30053008002161498c010004c010dd5000aab9" +
            "d5744ae6955cf2ba11"
        ),
        hex("f6f8a9dd4cabbc802d15de6f7f01b55cb6c09eef071671bce6011e8f")
      ),
      alwaysFailsNoDatum = Example(
        hex(
          "5833010000333332222222323253330073370e900118049baa30053008002149858c010004c010dd5000aab9" +
            "d5744ae6955cf2ba11"
        ),
        hex("aeb8c6fdbe38292dc5fe7e121fb655c86cc511dbb5099bc2b3b9a242")
      ),
      evenRedeemerNoDatum = Example(
        hex(
          "5845010000333332222222323253330073370e900118049baa3005300800216153330073370e900019b86375" +
            "a00890020a4c2c600800260086ea800555ceaba25734aae795d081"
        ),
        hex("ebd1eee5f1861bffc28b47255616124539bc483911420667afb7dd3c")
      )
    ),
    PlutusLanguage.V3 -> EightScripts(
      alwaysFailsWithDatum = Example(
        hex(
          "589c0101009800aab9daba2ab9aaab9eaba1ab9c48888889660026466002446464b30013370e90011806000c" +
            "4cc01488c8c94cd4d6600266e1d2000001891909118010019806800c56600266e1d200200189091000c5900e" +
            "201c300d002214a02944c03c004dd518050009804800c528a0143754600e6014004600c002600a6ea800888c" +
            "c008c014004c02000629344c98cc009241035054350049900501"
        ),
        hex("fe6f5484631753d44c197639b874d34bd65b33a590ac7d8c1cd43ca5")
      ),
      alwaysSucceedsNoDatum = Example(
        hex(
          "58ab0101009800aab9daba2ab9aaab9eaba1ab9c48888889660026464b30013370e90011804800c4cc00888c" +
            "8c94cd4d6600266e1d2000001891909118010019805000c56600266e1d200200189091000c5900b2016300a0" +
            "02214a02944c030004dd518038009803000c528a00e37546a66002446464253001005801c009001180398050" +
            "01180300098029baa0022220012233002300500130080018a4d1326330024901035054350049900501"
        ),
        hex("5eeda416cb7ee9cbafbf648b044c5f0cfd3e1f1f4b280f575676432a")
      ),
      alwaysFailsNoDatum = Example(
        hex(
          "589c0101009800aab9daba2ab9aaab9eaba1ab9c48888889660026466002446464b30013370e90011806000c" +
            "4cc01488c8c94cd4d6600266e1d2000001891909118010019806800c56600266e1d200200189091000c5900e" +
            "201c300d002214a22940c03c004dd518050009804800c52820143754600e6014004600c002600a6ea800888c" +
            "c008c014004c02000629344c98cc009241035054350049900501"
        ),
        hex("845624bf0d1f65ac0f5a175bc85c44782dc83d2a9e625bc25e39d8fb")
      ),
      evenRedeemerNoDatum = Example(
        hex(
          "58ae0101009800aab9daba2ab9aaab9eaba1ab9c4888888966002646600244646464b30013370e9001180680" +
            "144cc01888c8c94cd4d6600266e1d2000001891909118010019807000c56600266e1d200200189091000c590" +
            "0f201e300e002214a02600a9318080009baa300b001300a00289800a4c80588cdc3a400066e18dd6801a4008" +
            "6ea8c01cc028008c018004c014dd5001111980118028009804000c5268993198012481035054350049900501"
        ),
        hex("56a2f832a1394e59bffb0ee9ad90fe589e662f11e7e72157e152381d")
      )
    ),
    PlutusLanguage.V4 -> EightScripts(
      alwaysFailsWithDatum = Example(
        hex(
          "584c0102009800aba1ab9cabd84888a64cc00920043758003223293370e90014800c880094a39900191000a4" +
            "532601200328009805000a500249285288375400499319801a49035054350049a931"
        ),
        hex("e990fe3385c5dca656a54ff1f6235038dd9ca748ae02867927c4f94f")
      ),
      alwaysSucceedsNoDatum = Example(
        hex(
          "58590102003322232993370e90014800c880094a39900191000a4532600c00328009803800a5002492852889" +
            "9319801a49035054350049a930dd54c9bac001914800c8a400645001006802400a6eb8c02400424444004574" +
            "2ae701"
        ),
        hex("df3c23786bd8473dcf099b4b34b9d04944701b65d369a53052a2819c")
      ),
      alwaysFailsNoDatum = Example(
        hex(
          "584c0102009800aba1ab9cabd84888a64cc00920043758003223293370e90014800c880094a19900191000a4" +
            "532601200328009805000a50024928d280375400499319801a49035054350049a931"
        ),
        hex("b9b514f0e07b6ab86a525ed4b9af93c812c400bff4d8f0d836ef2b8d")
      ),
      evenRedeemerNoDatum = Example(
        hex(
          "585c01020033222993758003229001914800c88c8ca4cdc3a40052005220024c00526cc8014880052299300d" +
            "00194004c038005280124942600693023370e900019b86375a00c90021baa002132633002491035054350049" +
            "a9315d0ab9c1"
        ),
        hex("ab36086498da558f2d0f7fff31309ced1356feb53a3cf79a8edbe8bc")
      )
    )
  )

  syncTest("the reference's example scripts of `:49` hash as their comments list") {
    alwaysSucceedsWithDatum.foreach((lang, tag, _, _, _) =>
      val s = eightScripts(lang)
      Vector(
        s.alwaysFailsWithDatum,
        s.alwaysSucceedsNoDatum,
        s.alwaysFailsNoDatum,
        s.evenRedeemerNoDatum
      )
        .foreach(e => assertEquals(B.scriptHash(tag, e.script), e.hash, s"$lang"))
    )
  }

  /** The parameters with the Imp's units, 10,000,000 and 10,000,000,000 a transaction and
    * 200,000,000 and 200,000,000,000 a block (`agMaxTxExUnits` and `agMaxBlockExUnits`,
    * `Alonzo/ImpTest.hs:436-445`, cardano-ledger 9df9f98c, which Dijkstra's Imp keeps:
    * `exampleDijkstraGenesis`, `Dijkstra/Examples.hs:176-210`, sets none). `:49` declares the
    * transaction's units four times, which the testnet's block of 20,000,000,000 steps cannot hold.
    */
  private lazy val impUnits: PParams[Dijkstra] =
    def units(mem: BigInt, steps: BigInt) =
      xyz.kd5ujc.scarab.ledger.era.ExUnits.from(ExUnits(mem, steps)).getOrElse(fail("units"))
    AlonzoEraPParams
      .ppMaxBlockExUnitsL[Dijkstra]
      .replace(units(200000000, BigInt(200000000000L)))(
        AlonzoEraPParams
          .ppMaxTxExUnitsL[Dijkstra]
          .replace(units(10000000, BigInt(10000000000L)))(pp)
      )

  /** The scripts of `t` with their contexts on `utxo` (`plutusScriptsWithContextStAnnTx`), each run
    * with the units its redeemer declares: what `evalTxExUnits` and `evalPlutusScriptsWithLogs` run
    * (`fixupRedeemers` and `impScriptPredicateFailure`, `Alonzo/ImpTest.hs:207-244, 485-512`,
    * cardano-ledger 9df9f98c).
    */
  private def evaluated(
      params: PParams[Dijkstra],
      utxo: UTxO[Dijkstra],
      t: Built
  ): Vector[(PlutusWithContext, EvalResult)] =
    val stAnnTx =
      DijkstraStAnnTx.mkDijkstraStAnnTopTx(s => Right(s * 1000), params, utxo, Map.empty, t.era)
    EraUTxO.dijkstra
      .plutusScriptsWithContextStAnnTx[TxLevel.Top](stAnnTx)
      .fold(e => fail(s"$e"), _.toVector)
      .map(pwc => pwc -> ScarabEvaluator.default.evaluate(PlutusWithContext.evalRequest(pwc)))

  /** The redeemer of a transaction's one Plutus purpose `key` and its integrity hash as the fixups
    * leave them (`txWithMaxRedeemers`, `fixupRedeemers`, `fixupPPHash`, `Alonzo/ImpTest.hs:207-260,
    * 322-330`, cardano-ledger 9df9f98c): the redeemer the case gives (`explicit`), kept; else the
    * script's redeemer data with the units the script spends when its redeemer declares the
    * parameters' most units a transaction may use, or those most where it fails; then the integrity
    * hash of `lang` over the parameters. `make` builds the transaction of a redeemer map and a
    * hash.
    */
  private def fixedUp(
      params: PParams[Dijkstra],
      utxo: UTxO[Dijkstra],
      lang: PlutusLanguage,
      key: Node,
      data: Node,
      explicit: Option[(Node, ExUnits)],
      make: (Node, Option[Bytes]) => Built
  ): Built =
    val maxTx = AlonzoEraPParams.ppMaxTxExUnitsL.get(params).units
    def redeemers(d: Node, u: ExUnits) =
      B.cmap(key -> B.arr(d, B.arr(B.uint(u.mem), B.uint(u.steps))))
    val estimated = evaluated(params, utxo, make(redeemers(data, maxTx), None)) match
      case Vector((_, EvalResult.Success(used, _))) => Some(used)
      case Vector((_, _: EvalResult.Failure))       => None
      case other                                    => fail(s"not one script: $other")
    val (d, u) = explicit.getOrElse(data -> estimated.getOrElse(maxTx))
    val integrity = ScriptIntegrity
      .mkScriptIntegrity[Dijkstra, TxLevel.Top](params, make(redeemers(d, u), None).era, Set(lang))
      .map(ScriptIntegrity.hashScriptIntegrity(_))
      .getOrElse(fail("no script integrity"))
    make(redeemers(d, u), Some(integrity))

  /** `impScriptPredicateFailure` (`Alonzo/ImpTest.hs:498-512`, cardano-ledger 9df9f98c) injected
    * into LEDGER (`submitPhase2Invalid`, `:525-541`): the transaction flagged valid refused for the
    * scripts that fail on `utxo`, each described as `scriptFailureToFailureDescription` gives it,
    * through Conway's UTXOS failure (`alonzoToConwayUtxosPredFailure`) and Dijkstra's UTXO, UTXOW
    * and LEDGER.
    */
  private def scriptPredicateFailure(
      params: PParams[Dijkstra],
      utxo: UTxO[Dijkstra],
      t: Built
  ): LedgerPredFailure[Dijkstra] =
    val failures = NonEmptyList
      .fromList(evaluated(params, utxo, t).toList.collect {
        case (pwc, EvalResult.Failure(reason, _, _)) =>
          FailureDescription.scriptFailureToFailureDescription(ScriptFailure(reason, pwc))
      })
      .getOrElse(fail("no script failed"))
    DijkstraLedgerPredFailure.DijkstraUtxowFailure(
      DijkstraUtxowPredFailure.UtxoFailure(
        DijkstraUtxoPredFailure.UtxosFailure(
          ConwayUtxosPredFailure.ValidationTagMismatch[Dijkstra](
            IsPhase2Valid.Phase2Valid,
            TagMismatchDescription.FailedUnexpectedly(failures)
          )
        )
      )
    )

  /** A refusal of UTXOS's for failing scripts, comparable: the flag, and each failure by its
    * machine's error and the script's trace and by the request it ran. The machine's failure holds
    * terms, equal only as the same object (`EraUtxosSuite`'s `Cause`).
    */
  private def comparable(f: LedgerPredFailure[Dijkstra]) = f match
    case DijkstraLedgerPredFailure.DijkstraUtxowFailure(
          DijkstraUtxowPredFailure.UtxoFailure(
            DijkstraUtxoPredFailure.UtxosFailure(
              ConwayUtxosPredFailure.ValidationTagMismatch(
                flag,
                TagMismatchDescription.FailedUnexpectedly(fs)
              )
            )
          )
        ) =>
      flag -> fs.toList.map { case FailureDescription.PlutusFailure(failure, pwc) =>
        val cause = failure match
          case EvalFailure.Script(
                xyz.kd5ujc.scarab.plutus.ScriptFailure.Uplc(EvaluationError.Cek(cek), logs)
              ) =>
            Right(cek.error -> logs)
          case other => Left(other)
        cause -> PlutusWithContext.evalRequest(pwc)
      }
    case other => fail(s"not a refusal of failing scripts: $other")

  private def outOf(t: Built, ix: Int = 0): B.In = B.In(bodies.id[TxLevel.Top](tx.body(t.era)), ix)

  /** The index of `target` among `inputs` as a body orders them, a spending redeemer's. */
  private def spendingIx(target: B.In, inputs: Vector[B.In]): Int =
    def key(i: B.In) = B.utxo(i -> paid(0)).unUTxO.keys.head
    SortedSet.from(inputs.map(key)).toVector.indexOf(key(target))

  alwaysSucceedsWithDatum.foreach { (lang, _, witnessKey, succeedsWithDatum, succeedsHash) =>
    register(s"$lang: succeeds with eight Plutus scripts (Alonzo/Imp/BbodySpec.hs:49)") {
      val s = eightScripts(lang)
      val params = impUnits
      val maxTx = AlonzoEraPParams.ppMaxTxExUnitsL.get(params).units
      val deposit = EraPParams.ppKeyDepositCompactL[Dijkstra].get(params).toBigInt
      val even = s.evenRedeemerNoDatum
      // `ScriptHashObj evenRedeemerNoDatumHash`, and its reward account on the testnet
      val credential = B.arr(B.uint(1), B.bytes(even.hash))
      val accountAddress = Bytes(0xf0.toByte +: even.hash.value)
      // `PlutusArgs`' redeemers (`plutusTestScripts`, `Alonzo/ImpTest.hs:395-420`, cardano-ledger
      // 9df9f98c): 0 for the always succeeding and failing scripts, 2 for `evenRedeemerNoDatum`
      val (zero, one, two) = (B.uint(0), B.uint(1), B.uint(2))
      val datum = zero

      // `produceScript` (`Shelley/ImpTest.hs:2543-2553`, cardano-ledger 9df9f98c): an output of the
      // script with the datum hash `fixupOutputDatums` adds, the change after it
      def produceScript(in: B.In, hash: Bytes): Built =
        val body = B.body(
          0 -> B.set(in.node),
          1 -> B
            .arr(B.datumHashOut(B.scriptAddress(hash), 5000000, B.dataHash(datum)), paid(3000000)),
          2 -> B.uint(2000000)
        )
        built(body, B.witnesses(body, Vector(payer)))
      // a transaction of the case's `fields` as the fixups leave it: its collateral input, the
      // script (`fixupScriptWits`), the datum (`fixupDatums`), the redeemer and integrity hash
      // (`fixedUp`), signed by the payer (`updateAddrTxWits`)
      def plutus(
          utxo: UTxO[Dijkstra],
          fields: Vector[(Int, Node)],
          collateral: B.In,
          script: Bytes,
          datums: Vector[Node],
          key: Node,
          data: Node,
          explicit: Option[(Node, ExUnits)],
          valid: Boolean
      ): Built =
        fixedUp(
          params,
          utxo,
          lang,
          key,
          data,
          explicit,
          (rdmrs, integrity) =>
            val body = B.body(
              (fields ++ Vector(13 -> B.set(collateral.node)) ++
                integrity.map(h => 11 -> B.bytes(h)).toVector).sortBy(_._1)*
            )
            val more = (Option.when(datums.nonEmpty)(4 -> B.set(datums*)).toVector ++
              Vector(5 -> rdmrs, witnessKey -> B.set(B.bytes(script)))).sortBy(_._1)
            built(body, B.witnesses(body, Vector(payer), more*), valid)
        )
      // `mkTokenMintingTx` (`Alonzo/ImpTest.hs:622-637`, cardano-ledger 9df9f98c), its draws fixed:
      // the asset name, one token, and the payer's address
      val name = Bytes.fromArray("eight".getBytes(java.nio.charset.StandardCharsets.US_ASCII))
      def minting(policy: Bytes): (Int, Node) =
        9 -> B.cmap(B.bytes(policy) -> B.cmap(B.bytes(name) -> B.uint(1)))
      def minted(policy: Bytes): Node = B.arr(
        B.bytes(B.keyAddress(payer)),
        B.arr(B.uint(2000000), B.cmap(B.bytes(policy) -> B.cmap(B.bytes(name) -> B.uint(1))))
      )

      // the funds of each transaction, the Imp's root output's part (`addRootTxIn`)
      val fund = (0 until 20).map(fundOf).toVector
      val funding = B.utxo(
        fund.zipWithIndex.map((in, i) =>
          in -> paid(if i >= 2 && i <= 10 then 40000000 else 10000000)
        )*
      )

      // before the block: `registerStakeCredential` of the script's credential, `RegDepositTxCert`
      // with the parameters' deposit (`dijkstraGenRegTxCert`, `Dijkstra/ImpTest.hs:366-375`,
      // cardano-ledger 9df9f98c), which the script witnesses (`getScriptWitnessDijkstraTxCert`,
      // `Dijkstra/TxCert.hs:323-329`)
      val registrationCollateral = collateralOf(fund(10))
      val (afterCollateral, utxo1) = step(holding(funding), funding, registrationCollateral, params)
      val registration = plutus(
        utxo1,
        Vector(
          0 -> B.set(fund(19).node),
          1 -> B.arr(paid(BigInt(5000000) - deposit)),
          2 -> B.uint(5000000),
          4 -> B.set(B.arr(B.uint(7), credential, B.uint(deposit)))
        ),
        outOf(registrationCollateral),
        even.script,
        Vector.empty,
        B.arr(B.uint(2), B.uint(0)),
        two,
        None,
        valid = true
      )
      val (before, utxo2) = step(afterCollateral, utxo1, registration, params)

      // the block, as `withTxsInBlock_` records it: each transaction submitted in turn, the
      // producing and collateral ones among them. A phase-2-invalid one is first refused flagged
      // valid with exactly its scripts' failure, then submitted flagged invalid without fixups
      // (`submitPhase2Invalid`); a valid one is submitted at the top level, the draw
      // `dijkstraTopTxFromAnyLevel` makes for V4 among its two (`Dijkstra/ImpTest.hs:118-131`,
      // cardano-ledger 9df9f98c)
      val failingIn = outOf(produceScript(fund(0), s.alwaysFailsWithDatum.hash))
      val succeedingIn = outOf(produceScript(fund(1), succeedsHash))
      val collaterals = (2 to 9).map(i => collateralOf(fund(i))).toVector
      def spending(in: B.In, fee: B.In, script: Bytes, c: Int)(
          utxo: UTxO[Dijkstra],
          valid: Boolean
      ) =
        plutus(
          utxo,
          Vector(0 -> B.set(in.node, fee.node), 1 -> B.arr(paid(10000000)), 2 -> B.uint(5000000)),
          outOf(collaterals(c)),
          script,
          Vector(datum),
          B.arr(B.uint(0), B.uint(spendingIx(in, Vector(in, fee)))),
          zero,
          None,
          valid
        )
      def mint(policy: Bytes, script: Bytes, fee: B.In, c: Int)(
          utxo: UTxO[Dijkstra],
          valid: Boolean
      ) =
        plutus(
          utxo,
          Vector(
            0 -> B.set(fee.node),
            1 -> B.arr(minted(policy), paid(3000000)),
            2 -> B.uint(5000000),
            minting(policy)
          ),
          outOf(collaterals(c)),
          script,
          Vector.empty,
          B.arr(B.uint(1), B.uint(0)),
          zero,
          None,
          valid
        )
      // `dex i = (Data $ P.I i, maxExUnits)`, at `mkWithdrawingPurpose (AsIx 0)` and
      // `mkCertifyingPurpose (AsIx 0)`
      def withdrawing(i: Node, fee: B.In, c: Int)(utxo: UTxO[Dijkstra], valid: Boolean) =
        plutus(
          utxo,
          Vector(
            0 -> B.set(fee.node),
            1 -> B.arr(paid(5000000)),
            2 -> B.uint(5000000),
            5 -> B.cmap(B.bytes(accountAddress) -> B.uint(0))
          ),
          outOf(collaterals(c)),
          even.script,
          Vector.empty,
          B.arr(B.uint(3), B.uint(0)),
          two,
          Some(i -> maxTx),
          valid
        )
      // `genUnRegTxCert`: `UnRegDepositTxCert` with the account's deposit
      // (`dijkstraGenUnRegTxCert`, `Dijkstra/ImpTest.hs:377-389`, cardano-ledger 9df9f98c),
      // refunded to the change
      def certifying(i: Node, fee: B.In, c: Int)(utxo: UTxO[Dijkstra], valid: Boolean) =
        plutus(
          utxo,
          Vector(
            0 -> B.set(fee.node),
            1 -> B.arr(paid(BigInt(5000000) + deposit)),
            2 -> B.uint(5000000),
            4 -> B.set(B.arr(B.uint(8), credential, B.uint(deposit)))
          ),
          outOf(collaterals(c)),
          even.script,
          Vector.empty,
          B.arr(B.uint(2), B.uint(0)),
          two,
          Some(i -> maxTx),
          valid
        )
      enum Submit:
        case Fixed(t: Built)
        case Phase2Invalid(make: (UTxO[Dijkstra], Boolean) => Built)
        case Valid(make: (UTxO[Dijkstra], Boolean) => Built)
      // "notValidatingTx" and "validatingTx" (`Alonzo/Imp/BbodySpec.hs:54-59`, cardano-ledger
      // 9df9f98c)
      val spends = Vector(
        Submit.Fixed(produceScript(fund(0), s.alwaysFailsWithDatum.hash)),
        Submit.Fixed(collaterals(0)),
        Submit.Phase2Invalid(spending(failingIn, fund(11), s.alwaysFailsWithDatum.script, 0)),
        Submit.Fixed(produceScript(fund(1), succeedsHash)),
        Submit.Fixed(collaterals(1)),
        Submit.Valid(spending(succeedingIn, fund(12), succeedsWithDatum, 1))
      )
      // "notValidatingTxWithMint" and "validatingTxWithMint" (`:61-66`)
      val mints = Vector(
        Submit.Fixed(collaterals(2)),
        Submit.Phase2Invalid(
          mint(s.alwaysFailsNoDatum.hash, s.alwaysFailsNoDatum.script, fund(13), 2)
        ),
        Submit.Fixed(collaterals(3)),
        Submit.Valid(
          mint(s.alwaysSucceedsNoDatum.hash, s.alwaysSucceedsNoDatum.script, fund(14), 3)
        )
      )
      // "notValidatingTxWithWithdrawal" and "validatingTxWithWithdrawal" (`:74-83`)
      val withdrawals = Vector(
        Submit.Fixed(collaterals(4)),
        Submit.Phase2Invalid(withdrawing(one, fund(15), 4)),
        Submit.Fixed(collaterals(5)),
        Submit.Valid(withdrawing(zero, fund(16), 5))
      )
      // "notValidatingTxWithCert" and "validatingTxWithCert" (`:85-94`)
      val certs = Vector(
        Submit.Fixed(collaterals(6)),
        Submit.Phase2Invalid(certifying(one, fund(17), 6)),
        Submit.Fixed(collaterals(7)),
        Submit.Valid(certifying(zero, fund(18), 7))
      )
      val submits = spends ++ mints ++ withdrawals ++ certs
      // each transaction with the UTxO set it is submitted on
      val (_, _, submitted) =
        submits.foldLeft((before, utxo2, Vector.empty[(Built, UTxO[Dijkstra])])) {
          case ((state, utxo, done), submit) =>
            val t = submit match
              case Submit.Fixed(t)    => t
              case Submit.Valid(make) => make(utxo, true)
              case Submit.Phase2Invalid(make) =>
                val flagged = make(utxo, true)
                val refusal = ledgerOn(flagged, state, utxo, params) match
                  case Right(Left(fs)) => fs.toChain.toVector
                  case other           => fail(s"not refused: $other")
                assertEquals(refusal.size, 1, s"$refusal")
                assertEquals(
                  refusal.map(comparable),
                  Vector(comparable(scriptPredicateFailure(params, utxo, flagged)))
                )
                make(utxo, false)
            val (next, nextUtxo) = step(state, utxo, t, params)
            (next, nextUtxo, done :+ (t -> utxo))
        }
      val txs = submitted.map(_._1)
      assertEquals(txs.size, 18)
      // the block of the eighteen, on the state after the registration, admitted
      val admitted = run(blockOf(txs), before, params) match
        case Right(Right((state, proposals, _))) => (state, proposals)
        case other                               => fail(s"not admitted: $other")
      // and by the node's run (`DijkstraBlockRun`), to the same state, its phase-2 counters those of
      // its eight script transactions (#85): four flagged valid whose script passed, four flagged
      // invalid whose script failed, one script each, each with its integrity hash
      // prepared, its eight script transactions are the plan's eight jobs, each landed with the
      // verdict its flag announces, to the serial run's result ([[nodeChecked]])
      nodeChecked(blockOf(txs), before, params, ScarabEvaluator.default).flatMap { checked =>
        assertEquals(checked.jobs, 8)
        checked.serial match
          case Right(Right(applied)) =>
            assertEquals((applied.state, applied.proposals), admitted)
            assertEquals(applied.plutus, flat.PlutusStats(4, 4, 8, 8))
          case other => fail(s"not admitted by the node's run: $other")
        // the script of each, the evaluator giving no verdict on it: the block withheld, the script
        // named by its transaction and the redeemer its witnesses hold
        val reason: EvalFailure.Unsupported = EvalFailure.Unsupported(
          xyz.kd5ujc.scarab.plutus.BackendFailure.BudgetOutOfRange(ExUnits(0, 0))
        )
        val scripted = submitted.filter((t, _) =>
          tx.witsOf.rdmrsTxWits(tx.wits[TxLevel.Top](t.era)).entries.nonEmpty
        )
        assertEquals(scripted.size, 8)
        // observed for the node's phase-2 observer (`--plutus-cases`, #85), serially and at every
        // worker count alike: each script transaction, in the block's order, its one script by its
        // redeemer, passed where it is flagged valid and failed where flagged invalid
        assertEquals(
          checked.observations.map(_.id),
          scripted.map((t, _) => bodies.id[TxLevel.Top](tx.body(t.era)))
        )
        checked.observations.foreach(o =>
          o.outcome match
            case DijkstraPhase2.Outcome.Ran(cats.data.NonEmptyVector(evaluation, Vector())) =>
              evaluation.location match
                case flat.ScriptLocation.Phase2(_) => ()
                case other                         => fail(s"not the top level's: $other")
              assertEquals(evaluation.result.isSuccess, o.transaction.isValid, s"$o")
            case other => fail(s"not one script ran: $other")
        )
        assertEquals(checked.observations.count(_.transaction.isValid), 4)
        scripted.traverse_ { (t, utxo) =>
          val request = evaluated(params, utxo, t) match
            case Vector((pwc, _)) => PlutusWithContext.evalRequest(pwc)
            case other            => fail(s"not one script: $other")
          val redeemer =
            tx.witsOf.rdmrsTxWits(tx.wits[TxLevel.Top](t.era)).entries.toVector match
              case Vector((key, (data, units))) =>
                flat.Redeemer(key.tag, key.ix.value, data.originalBytes, units)
              case other => fail(s"not one redeemer: $other")
          val unjudged: xyz.kd5ujc.scarab.plutus.ScriptEvaluator[Id] = r =>
            if r == request then EvalResult.Failure(reason, ExUnits(0, 0), Vector.empty)
            else ScarabEvaluator.default.evaluate(r)
          nodeChecked(blockOf(txs), before, params, unjudged).map { unavailable =>
            assertEquals(
              unavailable.serial,
              Left(
                DijkstraRuleDefect.Ledger(
                  flat.LedgerFailure.Unavailable(
                    bodies.id[TxLevel.Top](tx.body(t.era)),
                    flat.ScriptLocation.Phase2(redeemer),
                    reason
                  )
                )
              )
            )
            // observed: the script transactions before it as they were (a failure by its reason: a
            // term is equal only as the same object), then it, unavailable
            val at = scripted.indexWhere(_._1 eq t)
            assertEquals(
              DijkstraPlanned.projected(unavailable.observations.dropRight(1)),
              DijkstraPlanned.projected(checked.observations.take(at))
            )
            assertEquals(
              unavailable.observations.lastOption.map(_.outcome),
              Some(
                DijkstraPhase2.Outcome
                  .Unavailable(Vector.empty, flat.ScriptLocation.Phase2(redeemer), request, reason)
              )
            )
          }
        } *> {
          // at the testnet's units the same block is refused for them alone, past its block's
          // steps: by LEDGERS, after the first transaction that brings the block's units past them,
          // the transactions after it not applied (`Conway/Rules/Ledgers.hs:216, 223-226`,
          // cardano-ledger cf400247)
          val maxBlock = AlonzoEraPParams.ppMaxBlockExUnitsL.get(pp).units
          val sums = txs
            .scanLeft(ExUnits.zero)((sum, t) => sum + tx.getTotalExUnits[TxLevel.Top](t.era))
            .tail
          val crossing = sums.indexWhere(!_.fits(maxBlock))
          assert(crossing >= 0 && crossing < txs.size - 1, s"$crossing of ${txs.size}")
          val past = sums(crossing)
          assertEquals(
            refused(blockOf(txs), before),
            Vector(
              into(new AlonzoBbodyPredFailure.TooManyExUnits[Dijkstra](Mismatch(past, maxBlock)))
            )
          )
          // past the block's units, the node's run is never prepared (#85): not worthwhile, and its
          // plan has no job; at every worker count it evaluates exactly the scripts the serial run
          // evaluates, to the serial run's refusal: those of the transactions up to the one past
          // the units, after which LEDGERS stops, fewer than the eight. With the first transaction
          // flagged invalid flagged valid instead, the serial run records its scripts' failure and
          // reaches no later script (`whenFailureFree`), and neither does any worker count
          val upTo = CountingEvaluator()
          val _ = nodeProgram(blockOf(txs.take(crossing + 1)), before, pp, upTo).serial
          val firstInvalid = txs.indexWhere(t => tx.isValid(t.era) == IsPhase2Valid.Phase2Invalid)
          assert(firstInvalid < crossing, s"$firstInvalid $crossing")
          val flipped = txs.updated(firstInvalid, withFlag(txs(firstInvalid), true))
          // the scripts up to the flipped transaction, its own last
          val upToFlipped = CountingEvaluator()
          val _ =
            nodeProgram(blockOf(flipped.take(firstInvalid + 1)), before, pp, upToFlipped).serial
          Vector(txs, flipped).zipWithIndex
            .traverse_ { (block, mismatched) =>
              val raw = blockOf(block)
              val body = nodeProgram(raw, before, pp, ScarabEvaluator.default)
              assert(!body.worthwhile)
              assertEquals(body.prepare.jobs, Vector.empty)
              val serialRuns = CountingEvaluator()
              val serialResult = nodeProgram(raw, before, pp, serialRuns).serial
              // the scripts up to the transaction past the units, or, after the mismatch, those up
              // to the flipped transaction, its scripts' failure the refusal
              if mismatched == 0 then assertEquals(serialRuns.count, upTo.count)
              else
                assertEquals(serialRuns.count, upToFlipped.count)
                assert(upToFlipped.count < upTo.count, s"${upToFlipped.count} ${upTo.count}")
                serialResult match
                  case Right(Left(fs)) =>
                    assert(
                      fs.exists {
                        case DijkstraBbodyPredFailure.LedgersFailure(
                              ConwayLedgersPredFailure.LedgerFailureInLedgers(
                                DijkstraLedgerPredFailure.DijkstraUtxowFailure(
                                  DijkstraUtxowPredFailure.UtxoFailure(
                                    DijkstraUtxoPredFailure.UtxosFailure(
                                      ConwayUtxosPredFailure.ValidationTagMismatch(_, _)
                                    )
                                  )
                                )
                              )
                            ) =>
                          true
                        case _ => false
                      },
                      s"$fs"
                    )
                  case other => fail(s"not refused: $other")
              assert(serialRuns.count < 8, s"${serialRuns.count}")
              DijkstraPlanned.workers.traverse_ { n =>
                val runs = CountingEvaluator()
                runner(nodeProgram(raw, before, pp, runs), n)
                  .map(_ => assertEquals(runs.count, serialRuns.count, s"$n workers"))
              } *>
                // and the result is the serial run's at every worker count
                nodeChecked(raw, before, pp, ScarabEvaluator.default).void
            }
        }
      }
    }
  }

  register(
    "a sub-transaction's script: counted, and named by its batch, its id and its redeemer (#85)"
  ) {
    // a batch whose one sub-transaction spends an output of `alwaysSucceedsWithDatum SPlutusV4`
    // with the datum 0 and the redeemer 0 at the most units a transaction may use, which its own
    // witnesses hold with its own integrity hash; its top level pays the fee and gives the
    // collateral, and runs no script of its own
    val (_, _, witnessKey, script, hash) =
      alwaysSucceedsWithDatum.find(_._1 == PlutusLanguage.V4).getOrElse(fail("no Plutus V4"))
    val params = impUnits
    val maxTx = AlonzoEraPParams.ppMaxTxExUnitsL.get(params).units
    val datum = B.uint(0)
    val (scriptIn, feeIn, collateralIn) = (fundOf(9001), fundOf(9002), fundOf(9003))
    val utxo = B.utxo(
      scriptIn -> B.datumHashOut(B.scriptAddress(hash), 5000000, B.dataHash(datum)),
      feeIn -> paid(10000000),
      collateralIn -> paid(30000000)
    )
    val redeemers = B.cmap(
      B.arr(B.uint(0), B.uint(0)) -> B.arr(datum, B.arr(B.uint(maxTx.mem), B.uint(maxTx.steps)))
    )
    def batchOf(integrity: Option[Bytes]): Built =
      val subBody = B.body(
        (Vector(0 -> B.set(scriptIn.node), 1 -> B.arr(paid(5000000))) ++
          integrity.map(h => 11 -> B.bytes(h)).toVector)*
      )
      val sub = B.arr(
        subBody,
        B.witnesses(
          subBody,
          Vector.empty,
          4 -> B.set(datum),
          5 -> redeemers,
          witnessKey -> B.set(B.bytes(script))
        ),
        B.nil
      )
      val body = B.body(
        0 -> B.set(feeIn.node),
        1 -> B.arr(paid(5000000)),
        2 -> B.uint(5000000),
        13 -> B.set(collateralIn.node),
        23 -> B.set(sub)
      )
      built(body, B.witnesses(body, Vector(payer)))
    def subOf(t: Built): DijkstraTx[TxLevel.Sub] =
      bodies.subTransactions(tx.body(t.era)).toVector match
        case Vector(sub) => sub
        case other       => fail(s"not one sub-transaction: $other")
    val integrity =
      given BothLevels[TxLevel.Sub] = BothLevels.Sub
      ScriptIntegrity
        .mkScriptIntegrity[Dijkstra, TxLevel.Sub](
          params,
          subOf(batchOf(None)),
          Set(PlutusLanguage.V4)
        )
        .map(ScriptIntegrity.hashScriptIntegrity(_))
        .getOrElse(fail("no script integrity"))
    val t = batchOf(Some(integrity))
    val raw = blockOf(Vector(t))
    val state = holding(utxo)
    // admitted, by the node's run to the same state as BBODY's: one batch whose one script passed,
    // and one body, the sub-transaction's, with an integrity hash
    val admitted = run(raw, state, params) match
      case Right(Right((after, proposals, _))) => (after, proposals)
      case other                               => fail(s"not admitted: $other")
    val nodeAdmitted = nodeRun(raw, state, params, ScarabEvaluator.default).map {
      case Right(Right(applied)) =>
        assertEquals((applied.state, applied.proposals), admitted)
        assertEquals(applied.plutus, flat.PlutusStats(1, 0, 1, 1))
      case other => fail(s"not admitted by the node's run: $other")
    }
    // the evaluator giving no verdict on the script: named by the batch's id, the sub-transaction's
    // and the redeemer its witnesses hold
    val request = evaluated(params, utxo, t) match
      case Vector((pwc, _)) => PlutusWithContext.evalRequest(pwc)
      case other            => fail(s"not one script: $other")
    val reason: EvalFailure.Unsupported = EvalFailure.Unsupported(
      xyz.kd5ujc.scarab.plutus.BackendFailure.BudgetOutOfRange(ExUnits(0, 0))
    )
    val unjudged: xyz.kd5ujc.scarab.plutus.ScriptEvaluator[Id] = r =>
      if r == request then EvalResult.Failure(reason, ExUnits(0, 0), Vector.empty)
      else ScarabEvaluator.default.evaluate(r)
    val location = flat.ScriptLocation.SubPhase2(
      bodies.id[TxLevel.Sub](subOf(t).body)(using BothLevels.Sub),
      flat.Redeemer(0, 0, B.encode(datum), maxTx)
    )
    val batchId = bodies.id[TxLevel.Top](tx.body(t.era))
    val unavailableF = nodeChecked(raw, state, params, unjudged)
    // observed for the node's phase-2 observer (`--plutus-cases`, #85), serially and at every
    // worker count alike ([[nodeChecked]]): the batch, by its id and with the bytes the block holds,
    // and its one script, the sub-transaction's Plutus V4 script, by the sub-transaction's id and
    // its redeemer, with the request it was evaluated with; it passed, or, with no verdict, is the
    // one unavailable
    val transaction = flat.Block.Transaction(
      t.era.body.raw,
      t.era.wits.raw,
      t.era.auxData.map(_.raw),
      true
    )
    val observedF = nodeChecked(raw, state, params, ScarabEvaluator.default)
    // with no cost model for Plutus V4 in force, which the integrity hash is made with, UTXOS
    // cannot collect the script: the block refused for it (`CollectErrors`), and the batch
    // observed with the failure, before its scripts, of which none ran
    val noV4 = PParams
      .lensHKD[Dijkstra]
      .andThen(AlonzoEraPParams.dijkstra.hkdCostModelsL[Identity])
      .modify(models =>
        CostModels.from(models.models - PlutusLanguage.V4.id).getOrElse(fail("cost models"))
      )(params)
    val withoutModel =
      given BothLevels[TxLevel.Sub] = BothLevels.Sub
      batchOf(
        ScriptIntegrity
          .mkScriptIntegrity[Dijkstra, TxLevel.Sub](
            noV4,
            subOf(batchOf(None)),
            Set(PlutusLanguage.V4)
          )
          .map(ScriptIntegrity.hashScriptIntegrity(_))
      )
    val uncollectedF =
      nodeChecked(blockOf(Vector(withoutModel)), state, noV4, ScarabEvaluator.default)
    for
      _ <- nodeAdmitted
      unavailable <- unavailableF
      _ = assertEquals(
        unavailable.serial,
        Left(DijkstraRuleDefect.Ledger(flat.LedgerFailure.Unavailable(batchId, location, reason)))
      )
      observed <- observedF
      uncollected <- uncollectedF
    yield
      observed.observations match
        case Vector(
              DijkstraPhase2.Observation(
                `batchId`,
                `transaction`,
                _,
                DijkstraPhase2.Outcome.Ran(cats.data.NonEmptyVector(evaluation, Vector()))
              )
            ) =>
          assertEquals((evaluation.location, evaluation.request), (location, request))
          assertEquals(evaluation.request.language, PlutusLanguage.V4)
          assert(evaluation.result.isSuccess, s"${evaluation.result}")
        case other => fail(s"not the batch's one script: $other")
      assertEquals(
        unavailable.observations.map(o => (o.id, o.transaction, o.outcome)),
        Vector(
          (
            batchId,
            transaction,
            DijkstraPhase2.Outcome.Unavailable(Vector.empty, location, request, reason)
          )
        )
      )
      uncollected.serial match
        case Right(Left(failures)) => assertEquals(failures.length, 1L, s"$failures")
        case other                 => fail(s"not refused: $other")
      assertEquals(
        uncollected.observations.map(o => (o.id, o.outcome)),
        Vector(
          bodies.id[TxLevel.Top](tx.body(withoutModel.era)) -> DijkstraPhase2.Outcome.Uncollected(
            NonEmptyList.one(CollectError.NoCostModel[Dijkstra](PlutusLanguage.V4))
          )
        )
      )
  }

  // ---- the node's prepared run: batches whose scripts read what another batch changes (#85) ---------

  /** A spend of the script output `in`, locked by `script` with the datum 0, with `redeemer`. */
  private final case class ScriptSpend(in: B.In, script: Bytes, redeemer: Node = B.uint(0))

  /** Plutus V4's `alwaysSucceedsWithDatum`, its witness set's key and its hash. */
  private lazy val (v4Key, v4Succeeds, v4SucceedsHash) =
    alwaysSucceedsWithDatum
      .collectFirst { case (PlutusLanguage.V4, _, key, script, hash) => (key, script, hash) }
      .getOrElse(fail("no Plutus V4"))

  private lazy val v4Scripts = eightScripts.getOrElse(PlutusLanguage.V4, fail("no Plutus V4"))

  /** An output of 5 ada locked by the script `hash` with the datum 0. */
  private def locked(hash: Bytes): Node =
    B.datumHashOut(B.scriptAddress(hash), 5000000, B.dataHash(B.uint(0)))

  /** A level's body and witnesses: its key inputs `inputs` and the script outputs `spends` spent,
    * the other fields `rest`, the integrity hash `integrity`, signed by the payer if `signed`; each
    * script's redeemer at a quarter of a transaction's most units, so that a batch's levels fit
    * them together.
    */
  private def level(
      params: PParams[Dijkstra],
      inputs: Vector[B.In],
      spends: Vector[ScriptSpend],
      rest: Vector[(Int, Node)],
      integrity: Option[Bytes],
      signed: Boolean
  ): (Node, Node) =
    val units = AlonzoEraPParams.ppMaxTxExUnitsL.get(params).units
    val all = inputs ++ spends.map(_.in)
    val body = B.body(
      ((0 -> B.set(all.map(_.node)*)) +: (rest ++ integrity.map(h => 11 -> B.bytes(h)).toVector))
        .sortBy(_._1)*
    )
    val scripts =
      if spends.isEmpty then Vector.empty
      else
        Vector(
          4 -> B.set(B.uint(0)),
          5 -> B.cmap(
            spends.map(sp =>
              B.arr(B.uint(0), B.uint(spendingIx(sp.in, all))) ->
                B.arr(sp.redeemer, B.arr(B.uint(units.mem / 4), B.uint(units.steps / 4)))
            )*
          ),
          v4Key -> B.set(spends.map(_.script).distinct.map(B.bytes)*)
        )
    (body, B.witnesses(body, if signed then Vector(payer) else Vector.empty, scripts*))

  /** The one sub-transaction of `t`. */
  private def subOfBatch(t: Built): DijkstraTx[TxLevel.Sub] =
    bodies.subTransactions(tx.body(t.era)).toVector match
      case Vector(sub) => sub
      case other       => fail(s"not one sub-transaction: $other")

  /** A batch: its top level spending the payer's `fee` of 10 ada for a fee of 5 ada, giving
    * `collateral`, spending `spends`, reading `refs`, paying `outputs`, with the sub-transaction
    * `sub` (its key inputs, its script spends, its outputs) if any, flagged `valid`; each level
    * with a redeemer with its own integrity hash, of Plutus V4 at `params`.
    */
  private def batch(
      params: PParams[Dijkstra],
      fee: B.In,
      collateral: B.In,
      spends: Vector[ScriptSpend],
      outputs: Vector[Node],
      refs: Vector[B.In] = Vector.empty,
      sub: Option[(Vector[B.In], Vector[ScriptSpend], Vector[Node])] = None,
      valid: Boolean = true
  ): Built =
    def integrityOf[L <: TxLevel](t: DijkstraTx[L])(using BothLevels[L]): Bytes =
      ScriptIntegrity
        .mkScriptIntegrity[Dijkstra, L](params, t, Set(PlutusLanguage.V4))
        .map(ScriptIntegrity.hashScriptIntegrity(_))
        .getOrElse(fail("no script integrity"))
    def subNode(integrity: Option[Bytes]): Option[Node] = sub.map { (inputs, subSpends, outs) =>
      val (b, w) =
        level(params, inputs, subSpends, Vector(1 -> B.arr(outs*)), integrity, inputs.nonEmpty)
      B.arr(b, w, B.nil)
    }
    def make(subTx: Option[Node], integrity: Option[Bytes]): Built =
      val (b, w) = level(
        params,
        Vector(fee),
        spends,
        Vector(
          1 -> B.arr(outputs*),
          2 -> B.uint(5000000),
          13 -> B.set(collateral.node)
        ) ++ Option.when(refs.nonEmpty)(18 -> B.set(refs.map(_.node)*)).toVector ++
          subTx.map(s => 23 -> B.set(s)).toVector,
        integrity,
        true
      )
      built(b, w, valid)
    val subFinal = sub
      .flatMap { (_, subSpends, _) =>
        if subSpends.isEmpty then subNode(None)
        else
          subNode(
            Some(
              integrityOf[TxLevel.Sub](subOfBatch(make(subNode(None), None)))(using BothLevels.Sub)
            )
          )
      }
      .orElse(subNode(None))
    if spends.isEmpty then make(subFinal, None)
    else make(subFinal, Some(integrityOf[TxLevel.Top](make(subFinal, None).era)))

  /** The id of a batch's one sub-transaction. */
  private def subId(t: Built): Bytes =
    bodies.id[TxLevel.Sub](subOfBatch(t).body)(using BothLevels.Sub)

  /** The block of `txs` on `utxo` at the Imp's units, checked prepared against serial
    * ([[nodeChecked]]) with `evaluator`.
    */
  private def preparedOn(
      utxo: UTxO[Dijkstra],
      txs: Vector[Built],
      evaluator: xyz.kd5ujc.scarab.plutus.ScriptEvaluator[Id] = ScarabEvaluator.default
  ): F[DijkstraPlanned.Checked] =
    nodeChecked(blockOf(txs), holding(utxo), impUnits, evaluator)

  /** The block admitted by the node's run, serial and prepared, to BBODY's state, with `plutus`. */
  private def admittedAs(
      utxo: UTxO[Dijkstra],
      txs: Vector[Built],
      checked: DijkstraPlanned.Checked,
      plutus: flat.PlutusStats
  ): Unit =
    val admitted = run(blockOf(txs), holding(utxo), impUnits) match
      case Right(Right((after, proposals, _))) => (after, proposals)
      case other                               => fail(s"not admitted: $other")
    checked.serial match
      case Right(Right(applied)) =>
        assertEquals((applied.state, applied.proposals), admitted)
        assertEquals(applied.plutus, plutus)
      case other => fail(s"not admitted by the node's run: $other")

  register(
    "prepared: a sub-transaction spends an output an earlier batch's script read as a reference input"
  ) {
    val (s1, r, other) = (fundOf(9101), fundOf(9102), fundOf(9103))
    val (f1, f2, c1, c2) = (fundOf(9111), fundOf(9112), fundOf(9121), fundOf(9122))
    val utxo = B.utxo(
      s1 -> locked(v4SucceedsHash),
      r -> locked(v4SucceedsHash),
      other -> locked(v4SucceedsHash),
      f1 -> paid(10000000),
      f2 -> paid(10000000),
      c1 -> paid(30000000),
      c2 -> paid(30000000)
    )
    // the first batch's script reads `r` (its context's reference inputs); the second's
    // sub-transaction spends `r`, or, the control, another output of the same script
    val reads = batch(
      impUnits,
      f1,
      c1,
      Vector(ScriptSpend(s1, v4Succeeds)),
      Vector(paid(10000000)),
      refs = Vector(r)
    )
    def spending(target: B.In) =
      batch(
        impUnits,
        f2,
        c2,
        Vector.empty,
        Vector(paid(5000000)),
        sub = Some((Vector.empty, Vector(ScriptSpend(target, v4Succeeds)), Vector(paid(5000000))))
      )
    val txs = Vector(reads, spending(r))
    // the spend of what the first's script read waits for it; the control does not
    val ordered = preparedOn(utxo, txs).map { checked =>
      assertEquals(checked.jobs, 2)
      assertEquals(checked.batches, Vector(Vector(0), Vector(1)))
      admittedAs(utxo, txs, checked, flat.PlutusStats(2, 0, 2, 2))
    }
    val control = preparedOn(utxo, Vector(reads, spending(other)))
      .map(c => assertEquals(c.batches, Vector(Vector(0, 1))))
    // the evaluator giving no verdict on the sub-transaction's script, then on the first batch's:
    // each named as the serial run names it, at every worker count ([[DijkstraPlanned.check]])
    val asked = java.util.concurrent.atomic
      .AtomicReference(Vector.empty[xyz.kd5ujc.scarab.plutus.EvalRequest])
    val recording: xyz.kd5ujc.scarab.plutus.ScriptEvaluator[Id] = r0 =>
      val _ = asked.updateAndGet(_ :+ r0)
      ScarabEvaluator.default.evaluate(r0)
    val _ = nodeProgram(blockOf(txs), holding(utxo), impUnits, recording).serial
    val requests = asked.get
    assertEquals(requests.size, 2)
    val reason: EvalFailure.Unsupported = EvalFailure.Unsupported(
      xyz.kd5ujc.scarab.plutus.BackendFailure.BudgetOutOfRange(ExUnits(0, 0))
    )
    def unjudged(
        request: xyz.kd5ujc.scarab.plutus.EvalRequest
    ): xyz.kd5ujc.scarab.plutus.ScriptEvaluator[Id] = r0 =>
      if r0 == request then EvalResult.Failure(reason, ExUnits(0, 0), Vector.empty)
      else ScarabEvaluator.default.evaluate(r0)
    val units = AlonzoEraPParams.ppMaxTxExUnitsL.get(impUnits).units
    val quarter = ExUnits(units.mem / 4, units.steps / 4)
    val subUnjudged = preparedOn(utxo, txs, unjudged(requests(1))).map(c =>
      assertEquals(
        c.serial,
        Left(
          DijkstraRuleDefect.Ledger(
            flat.LedgerFailure.Unavailable(
              bodies.id[TxLevel.Top](tx.body(txs(1).era)),
              flat.ScriptLocation.SubPhase2(
                subId(txs(1)),
                flat.Redeemer(0, 0, B.encode(B.uint(0)), quarter)
              ),
              reason
            )
          )
        )
      )
    )
    val topUnjudged = preparedOn(utxo, txs, unjudged(requests(0))).map(c =>
      assertEquals(
        c.serial,
        Left(
          DijkstraRuleDefect.Ledger(
            flat.LedgerFailure.Unavailable(
              bodies.id[TxLevel.Top](tx.body(txs(0).era)),
              flat.ScriptLocation.Phase2(
                flat.Redeemer(0, spendingIx(s1, Vector(f1, s1)), B.encode(B.uint(0)), quarter)
              ),
              reason
            )
          )
        )
      )
    )
    ordered *> control *> subUnjudged *> topUnjudged
  }

  register(
    "prepared: a batch's script spends an output an earlier batch's sub-transaction creates"
  ) {
    val (s1, k) = (fundOf(9201), fundOf(9202))
    val (f1, f2, c1, c2) = (fundOf(9211), fundOf(9212), fundOf(9221), fundOf(9222))
    val utxo = B.utxo(
      s1 -> locked(v4SucceedsHash),
      k -> paid(5000000),
      f1 -> paid(10000000),
      f2 -> paid(10000000),
      c1 -> paid(30000000),
      c2 -> paid(30000000)
    )
    // the first batch runs a script at its top level, and its sub-transaction makes an output
    // locked by a script; the second spends that output with its script
    val makes = batch(
      impUnits,
      f1,
      c1,
      Vector(ScriptSpend(s1, v4Succeeds)),
      Vector(paid(10000000)),
      sub = Some((Vector(k), Vector.empty, Vector(locked(v4SucceedsHash))))
    )
    val made = B.In(subId(makes), 0)
    val spends = batch(
      impUnits,
      f2,
      c2,
      Vector(ScriptSpend(made, v4Succeeds)),
      Vector(paid(10000000))
    )
    val txs = Vector(makes, spends)
    preparedOn(utxo, txs).map { checked =>
      assertEquals(checked.jobs, 2)
      assertEquals(checked.batches, Vector(Vector(0), Vector(1)))
      admittedAs(utxo, txs, checked, flat.PlutusStats(2, 0, 2, 2))
    }
  }

  register(
    "prepared: a script that fails in the middle of a block, flagged invalid, flagged valid, and one that passes flagged invalid"
  ) {
    val fails = v4Scripts.alwaysFailsWithDatum
    val (s1, s2, s3, s2ok) = (fundOf(9301), fundOf(9302), fundOf(9303), fundOf(9304))
    val fees = Vector(9311, 9312, 9313).map(fundOf)
    val colls = Vector(9321, 9322, 9323).map(fundOf)
    val utxo = B.utxo(
      (Vector(
        s1 -> locked(v4SucceedsHash),
        s2 -> locked(fails.hash),
        s3 -> locked(v4SucceedsHash),
        s2ok -> locked(v4SucceedsHash)
      ) ++ fees.map(_ -> paid(10000000)) ++ colls.map(_ -> paid(30000000)))*
    )
    def spend(i: Int, sp: ScriptSpend, valid: Boolean) =
      batch(impUnits, fees(i), colls(i), Vector(sp), Vector(paid(10000000)), valid = valid)
    val first = spend(0, ScriptSpend(s1, v4Succeeds), true)
    val last = spend(2, ScriptSpend(s3, v4Succeeds), true)
    def block(middle: Built) = Vector(first, middle, last)
    // flagged invalid and failing: the verdict its flag announces, landed; the block admitted,
    // the middle batch's collateral taken
    val invalid = block(spend(1, ScriptSpend(s2, fails.script), false))
    val landed = preparedOn(utxo, invalid).map { agreed =>
      assertEquals(agreed.jobs, 3)
      assertEquals(agreed.batches, Vector(Vector(0, 1, 2)))
      admittedAs(utxo, invalid, agreed, flat.PlutusStats(2, 1, 3, 3))
    }
    // flagged valid and failing, and flagged invalid and passing: not the verdict the flag
    // announces, so the serial run is the plan's result, refused as BBODY refuses it
    Vector(
      block(spend(1, ScriptSpend(s2, fails.script), true)),
      block(spend(1, ScriptSpend(s2ok, v4Succeeds), false))
    ).traverse_ { txs =>
      val bbody = run(blockOf(txs), holding(utxo), impUnits) match
        case Right(Left(fs)) => fs.toChain.toVector
        case other           => fail(s"not refused: $other")
      preparedOn(utxo, txs).map { checked =>
        assertEquals(checked.jobs, 3)
        checked.serial match
          case Right(Left(fs)) => assertEquals(fs.toChain.toVector.size, bbody.size)
          case other           => fail(s"not refused by the node's run: $other")
      }
    }.productL(landed)
  }

  register(
    "prepared: a raw defect of the evaluator, in a job the serial run reaches and in one it never reaches: the serial run's result at every worker count"
  ) {
    val fails = v4Scripts.alwaysFailsWithDatum
    val (s1, s2, s3) = (fundOf(9401), fundOf(9402), fundOf(9403))
    val fees = Vector(9411, 9412, 9413).map(fundOf)
    val colls = Vector(9421, 9422, 9423).map(fundOf)
    val utxo = B.utxo(
      (Vector(s1 -> locked(v4SucceedsHash), s2 -> locked(fails.hash), s3 -> locked(v4SucceedsHash))
        ++ fees.map(_ -> paid(10000000)) ++ colls.map(_ -> paid(30000000)))*
    )
    def spend(i: Int, sp: ScriptSpend, valid: Boolean) =
      batch(impUnits, fees(i), colls(i), Vector(sp), Vector(paid(10000000)), valid = valid)
    val first = spend(0, ScriptSpend(s1, v4Succeeds), true)
    val last = spend(2, ScriptSpend(s3, v4Succeeds), true)
    // the last batch's script ends in a raw defect of the implementation (its context reads only
    // the outputs its own inputs spend, which no earlier batch touches)
    val request = evaluated(impUnits, utxo, last) match
      case Vector((pwc, _)) => PlutusWithContext.evalRequest(pwc)
      case other            => fail(s"not one script: $other")
    val defect = new IllegalStateException("an evaluator defect")
    val defective: xyz.kd5ujc.scarab.plutus.ScriptEvaluator[Id] =
      r => if r == request then throw defect else ScarabEvaluator.default.evaluate(r)
    def bodyOf(
        txs: Vector[Built],
        e: xyz.kd5ujc.scarab.plutus.ScriptEvaluator[Id],
        observer: Option[DijkstraPhase2.Observation => Unit] = None
    ) =
      nodeProgram(blockOf(txs), holding(utxo), impUnits, e, observer)
    // reached: the middle batch's verdict its flag's, so the serial run reaches the last batch's
    // script and raises the very defect; so does every worker count, with no other. Observed, each
    // tells the first two batches, whose scripts ran, and not the last
    val reached = Vector(first, spend(1, ScriptSpend(s2, fails.script), false), last)
    val told = DijkstraPlanned.Observations()
    val serial = scala.util.Try(bodyOf(reached, defective, Some(told.observer)).serial).toEither
    assert(serial.left.exists(_ eq defect), s"$serial")
    assertEquals(
      told.all.map(_.id),
      Vector(first, reached(1)).map(t => bodies.id[TxLevel.Top](tx.body(t.era)))
    )
    val reachedAtWorkers = DijkstraPlanned.workers.traverse_ { n =>
      val again = DijkstraPlanned.Observations()
      runner(bodyOf(reached, defective, Some(again.observer)), n).map { result =>
        assert(result.left.exists(_.cause eq defect), s"$n workers: $result")
        assertEquals(
          DijkstraPlanned.projected(again.all),
          DijkstraPlanned.projected(told.all),
          s"$n workers: the observations"
        )
      }
    }
    // never reached: the middle batch's script fails flagged valid, so the serial run records
    // that failure and runs no later script (`whenFailureFree`): the block is refused, and every
    // worker count, whose plan ran the last job ahead into the defect, comes to that refusal
    val unreached = Vector(first, spend(1, ScriptSpend(s2, fails.script), true), last)
    val shared = DijkstraPlanned.Shared(defective)
    val refusal = bodyOf(unreached, shared).serial
    refusal match
      case Right(Left(_)) => ()
      case other          => fail(s"not refused: $other")
    val unreachedAtWorkers = DijkstraPlanned.workers.traverse_(n =>
      runner(bodyOf(unreached, shared.replaying), n)
        .map(result => DijkstraPlanned.same(s"$n workers", refusal, result))
    )
    val plan = bodyOf(unreached, shared.replaying).prepare
    assertEquals(plan.jobs.size, 3)
    DijkstraPlanned.same(
      "the plan, every job run",
      refusal,
      plan.resolve(plan.batches.flatten.map(plan.execute))
    )
    reachedAtWorkers *> unreachedAtWorkers
  }

  // ---- Conway's: `Conway/Imp/BbodySpec.hs` ----------------------------------------------------------

  /** `purposeIsWellformedNoDatum SPlutusV2`
    * (`libs/cardano-ledger-core/testlib/Test/Cardano/Ledger/Plutus/Examples.hs:656-815`,
    * cardano-ledger 9df9f98c), and the hash its comment lists.
    */
  private val purposeIsWellformedNoDatumV2: Bytes = hex(
    "5901b8010000333333333222222222223233001223232323232533300f3370e90000008a9998079998013a9375c60" +
      "1a601c00a66600800e4444444444440104c2930b0a99980799b87480080045854ccc03ccdc3a40080022a66601e66" +
      "60044002601a601c00a66600800e44444444444400c4c2930b099299980819b874801800854ccc040c04cc004ccc0" +
      "1402088888888888801c98585261323300e0010016323001001223330054bd7011299980999baf301130120090021" +
      "3301500233004004001133004004001001301200422232330010010022330054a0466602466ebcc014010c058004" +
      "928919801801800911299980580088018998011806800980800091119803911919191919191919191999999999998" +
      "069bac00b3758602e0146eb0c05c024dd5980b8041bab30170073758602e00c6eacc05c014c05c010dd6180b8019b" +
      "ab30170023756602e002646a66603466e1d2000301e00112375c60320022c60320026ea8c05cc068004c064004c0" +
      "60004c05c004c058004c054004c050004c04c004c048004c044004c034dd50019baa3008001300737540044466004" +
      "600e0026014002aae755d1aba05744ae6955cf2ba15736aae7d"
  )
  private val purposeIsWellformedNoDatumV2Hash: Bytes =
    hex("331237807ff563e59b696b579604a9f02b6989be5dfdc7a77af409a7")

  /** `alwaysFailsNoDatum SPlutusV3` (`Examples.hs:184-262`, cardano-ledger 9df9f98c), and its hash.
    */
  private val alwaysFailsNoDatumV3: Bytes = hex(
    "589c0101009800aab9daba2ab9aaab9eaba1ab9c48888889660026466002446464b30013370e90011806000c4cc01" +
      "488c8c94cd4d6600266e1d2000001891909118010019806800c56600266e1d200200189091000c5900e201c300d0" +
      "02214a22940c03c004dd518050009804800c52820143754600e6014004600c002600a6ea800888cc008c014004c02" +
      "000629344c98cc009241035054350049900501"
  )
  private val alwaysFailsNoDatumV3Hash: Bytes =
    hex("845624bf0d1f65ac0f5a175bc85c44782dc83d2a9e625bc25e39d8fb")

  /** `genNumAdditionsExceeding sc maxSingle toExceed` (`Conway/Imp/BbodySpec.hs:244-252`,
    * cardano-ledger 9df9f98c) with the largest value its generator allows drawn each time: counts
    * whose multiples of `sc` sum past `toExceed`, each multiple at most `maxSingle`.
    */
  private def genNumAdditionsExceeding(sc: Long, maxSingle: Long, toExceed: Long): Vector[Long] =
    val x = math.min(toExceed / sc, maxSingle / sc)
    Vector.unfold(0L)(tot => Option.when(tot <= toExceed)((x, tot + x * sc)))

  private val maxScriptsPerTx = 100L

  /** The counts of `:53-64`, `:92-101` for the V2 script, and the script's size. */
  private lazy val scriptCounts: (Long, Long, Vector[Long]) =
    val scriptSize = purposeIsWellformedNoDatumV2.size.toLong
    val p = ConwayEraPParams.dijkstra
    val maxRefScriptSizePerTx = p.ppMaxRefScriptSizePerTxG.get(pp).value.toLong
    val maxRefScriptSizePerBlock = p.ppMaxRefScriptSizePerBlockG.get(pp).value.toLong
    val maxSingle = math.min(maxRefScriptSizePerTx, maxScriptsPerTx * scriptSize)
    val counts = genNumAdditionsExceeding(scriptSize, maxSingle, maxRefScriptSizePerBlock)
    // the generator's bounds
    assert(counts.forall(n => n >= 1 && n * scriptSize <= maxSingle), s"$counts")
    assert(counts.sum * scriptSize > maxRefScriptSizePerBlock)
    assert(counts.init.sum * scriptSize <= maxRefScriptSizePerBlock)
    // at the testnet's limits (204,800 a transaction, 1,048,576 a block) and the script's 443 bytes:
    // 24 transactions of 100 references each, 1,063,200 bytes
    assertEquals(counts, Vector.fill(24)(100L))
    (scriptSize, maxRefScriptSizePerBlock, counts)

  /** `produceRefScript` 's transaction (`Babbage/ImpTest.hs:131-159`, cardano-ledger 9df9f98c): an
    * output holding the V2 script, funded from `in`, the change to the payer.
    */
  private def producing(in: B.In): Built =
    val body = B.body(
      0 -> B.set(in.node),
      1 -> B.arr(refOut(5000000, 2, B.bytes(purposeIsWellformedNoDatumV2)), paid(3000000)),
      2 -> B.uint(2000000)
    )
    built(body, B.witnesses(body, Vector(payer)))

  /** A transaction referencing `refIns` (`mkTxWithRefInputs`, `:161-170`) as the fixups leave it:
    * spending `ins`, of `coin` in all, a fee of 3 ada and the change to the payer.
    */
  private def referencing(ins: Vector[B.In], coin: BigInt, refIns: Vector[B.In]): Built =
    val body = B.body(
      0 -> B.set(ins.map(_.node)*),
      1 -> B.arr(paid(coin - 3000000)),
      2 -> B.uint(3000000),
      18 -> B.set(refIns.map(_.node)*)
    )
    built(body, B.witnesses(body, Vector(payer)))

  private def fundOf(i: Int): B.In = B.In(Blake2b.hash256.hash(B.encode(B.uint(i))))

  syncTest("BodyRefScriptsSizeTooBig (Conway/Imp/LedgersSpec.hs:32)") {
    // the reference scripts produced before the block, each transaction of the block spending the
    // 100 ada sent to it before the block (`sendCoinTo addr (Coin 100_000_000)`) and, for the root
    // input `addRootTxIn` adds, an input of its own, and referencing as many of the scripts as its
    // count
    val (scriptSize, maxRefScriptSizePerBlock, counts) = scriptCounts
    val refIns = counts.indices.toVector.map(i =>
      (0 until counts(i).toInt).toVector.map(j => fundOf(1000 * (i + 1) + j))
    )
    val txs = counts.indices.toVector.map(i =>
      referencing(Vector(fundOf(i), fundOf(100 + i)), 110000000, refIns(i))
    )
    val utxo = B.utxo(
      (counts.indices
        .flatMap(i => Vector(fundOf(i) -> paid(100000000), fundOf(100 + i) -> paid(10000000))) ++
        refIns.flatten.map(_ -> refOut(5000000, 2, B.bytes(purposeIsWellformedNoDatumV2))))*
    )
    assertEquals(
      refused(blockOf(txs), holding(utxo)),
      Vector(
        into(
          new ConwayLedgersPredFailure.BodyRefScriptsSizeTooBig[Dijkstra](
            Mismatch(scriptSize * counts.sum, maxRefScriptSizePerBlock)
          )
        )
      )
    )
  }

  syncTest(
    "BodyRefScriptsSizeTooBig with reference scripts in the same block (Conway/Imp/LedgersSpec.hs:76)"
  ) {
    // `whenMajorVersionAtLeast @11`: Dijkstra's one version, 12. Each count's reference scripts
    // produced in the block, each by a transaction of its own, then the transaction referencing
    // them (`mkBasicTx mkBasicTxBody & referenceInputsTxBodyL .~ refIns`), each funded from an
    // input of its own; the state before the block holds none of the scripts
    val (scriptSize, maxRefScriptSizePerBlock, counts) = scriptCounts
    val groups = counts.indices.toVector.map { i =>
      val producers =
        (0 until counts(i).toInt).toVector.map(j => producing(fundOf(1000 * (i + 1) + j)))
      val refIns = producers.map(p => B.In(bodies.id[TxLevel.Top](tx.body(p.era)), 0))
      (producers, referencing(Vector(fundOf(i)), 10000000, refIns))
    }
    val txs = groups.flatMap((producers, consumer) => producers :+ consumer)
    val utxo = B.utxo(
      (counts.indices.map(i => fundOf(i) -> paid(10000000)) ++
        groups.indices.flatMap(i =>
          (0 until counts(i).toInt).map(j => fundOf(1000 * (i + 1) + j) -> paid(10000000))
        ))*
    )
    assertEquals(
      refused(blockOf(txs), holding(utxo)),
      Vector(
        into(
          new ConwayLedgersPredFailure.BodyRefScriptsSizeTooBig[Dijkstra](
            Mismatch(scriptSize * counts.sum, maxRefScriptSizePerBlock)
          )
        )
      )
    )
  }

  syncTest(
    "crafted: the block's reference scripts against the UTxO set each transaction is judged on"
  ) {
    // a crafted case, not a reference recording: the rule as cardano-ledger cf400247 reads it, each
    // transaction's reference scripts against the set LEDGER judges it on (`dsattRefScriptsSize`,
    // `Dijkstra.hs:192`; 84ffad3686), where 2db03976 read the set before LEDGERS. Before the block
    // the output `held` holds the V2 script; the block's tx1 spends it and its later tx2 reads it
    // as a reference input. Against the set before LEDGERS both counted the script; against the set
    // each is judged on only tx1 does, from which tx2's is spent. The limit, one byte below the
    // two, admits one alone
    val scriptSize = purposeIsWellformedNoDatumV2.size.toLong
    val limit = 2 * scriptSize - 1
    val params = PParams
      .lensHKD[Dijkstra]
      .andThen(EraPParams.dijkstra.hkdMaxRefScriptSizePerBlockL[Id])
      .replace(Unsigned.from[Unsigned.Width.W32](BigInt(limit)).getOrElse(fail(s"$limit")))(pp)
    val (held, fee2) = (B.fresh(0x51), B.fresh(0x52))
    val tx1 = basic(held)
    val tx2 = referencing(Vector(fee2), 10000000, Vector(held))
    val utxo = B.utxo(
      held -> refOut(10000000, 2, B.bytes(purposeIsWellformedNoDatumV2)),
      fee2 -> paid(10000000)
    )
    val heldIn = B.utxo(held -> paid(10000000)).unUTxO.keys.head
    // LEDGERS refuses tx2 alone: its reference input is not in the UTxO set tx1 leaves
    // (`SpendInputsOf txTop ∪ RefInputsOf txTop ∪ CollInputsOf txTop ⊆ dom(utxo₀)`,
    // `Dijkstra/Rules/Utxo.hs:350-351`, cardano-ledger 9df9f98c); the reference scripts, one
    // script's bytes, are within the limit
    assertEquals(
      refused(blockOf(Vector(tx1, tx2)), holding(utxo), params),
      Vector(
        into(
          new ShelleyUtxoPredFailure.BadInputsUTxO[Dijkstra](
            NonEmptySet.one(heldIn)(using cats.Order.fromOrdering)
          )
        )
      )
    )
  }

  syncTest("crafted: a sub-transaction's reference scripts count toward the block's") {
    // a crafted case, not a reference recording: the block's reference scripts are each batch's,
    // its sub-transactions' included (`batchNonDistinctRefScriptsSize`, `Dijkstra/UTxO.hs:371-384`,
    // cardano-ledger cf400247; `dsattRefScriptsSize`, `Dijkstra.hs:192`), where 2db03976 counted
    // the top levels' alone (`txNonDistinctRefScriptsSize`, `Conway/UTxO.hs:183-187`). The batch's
    // one sub-transaction reads the output holding the V2 script; its top level reads none. A limit
    // one byte below the script refuses the block
    val scriptSize = purposeIsWellformedNoDatumV2.size.toLong
    val limit = scriptSize - 1
    val params = PParams
      .lensHKD[Dijkstra]
      .andThen(EraPParams.dijkstra.hkdMaxRefScriptSizePerBlockL[Id])
      .replace(Unsigned.from[Unsigned.Width.W32](BigInt(limit)).getOrElse(fail(s"$limit")))(pp)
    val (held, feeIn, subIn) = (B.fresh(0x61), B.fresh(0x62), B.fresh(0x63))
    val utxo = B.utxo(
      held -> refOut(10000000, 2, B.bytes(purposeIsWellformedNoDatumV2)),
      feeIn -> paid(10000000),
      subIn -> paid(10000000)
    )
    val subBody = B.body(
      0 -> B.set(subIn.node),
      1 -> B.arr(paid(10000000)),
      18 -> B.set(held.node)
    )
    val body = B.body(
      0 -> B.set(feeIn.node),
      1 -> B.arr(paid(7000000)),
      2 -> B.uint(3000000),
      23 -> B.set(B.subTx(subBody, Vector(payer)))
    )
    val batch = built(body, B.witnesses(body, Vector(payer)))
    assertEquals(
      refused(blockOf(Vector(batch)), holding(utxo), params),
      Vector(
        into(
          new ConwayLedgersPredFailure.BodyRefScriptsSizeTooBig[Dijkstra](
            Mismatch(scriptSize, limit)
          )
        )
      )
    )
  }

  // ---- `totalRefScriptSizeInBlock` on transactions as they are applied ---------------------------------

  private lazy val slot: BigInt =
    EraBlockHeader.dijkstra.slotNoBlockHeader(ok(DijkstraBlock.decode(plain))).toBigInt

  /** The transactions applied in turn by LEDGER with every check (`submitTx`, `trySubmitTx`,
    * `Shelley/ImpTest.hs:1406-1446`, cardano-ledger 9df9f98c), each admitted: the UTxO set after
    * each, read back from the ledger state.
    */
  private def submitted(txs: Vector[Built], utxo: UTxO[Dijkstra]): Vector[UTxO[Dijkstra]] =
    txs
      .scanLeft((holding(utxo), utxo)) { case ((state, before), t) =>
        step(state, before, t, pp)
      }
      .drop(1)
      .map(_._2)

  /** LEDGER with every check on `t` from `state`, whose UTxO set is `utxo`, at the block's slot. */
  private def ledgerOn(
      t: Built,
      state: LedgerState[Dijkstra],
      utxo: UTxO[Dijkstra],
      params: PParams[Dijkstra]
  ) =
    DijkstraLedgerRun.ledger(
      globals,
      LedgerEnv[Dijkstra](
        slot,
        Some(ok(EpochNo.fromBigInt(globals.epochOf(slot)))),
        TxIx.minBound,
        params,
        ChainAccountState(Coin(0), Coin(0))
      ),
      DijkstraStAnnTx.mkDijkstraStAnnTopTx(s => Right(s * 1000), params, utxo, Map.empty, t.era),
      context,
      state,
      EraGovRun.dijkstraEmpty,
      ScarabEvaluator.default,
      flat.Verdicts.Direct,
      ScarabEvaluator.defaultDecoder
    )

  /** `t` submitted (`submitTx`, `Shelley/ImpTest.hs:1391-1468`, cardano-ledger 9df9f98c): admitted
    * by LEDGER, the state after it, and the UTxO set it leaves, the inputs or the collateral spent
    * and the outputs or the collateral return created, which the state holds.
    */
  private def step(
      state: LedgerState[Dijkstra],
      utxo: UTxO[Dijkstra],
      t: Built,
      params: PParams[Dijkstra]
  ): (LedgerState[Dijkstra], UTxO[Dijkstra]) =
    val after = ledgerOn(t, state, utxo, params) match
      case Right(Right((ls, _, _))) => ls
      case other                    => fail(s"not admitted: $other")
    val body = tx.body(t.era)
    val spent = tx.isValid(t.era) match
      case IsPhase2Valid.Phase2Valid   => bodies.inputs[TxLevel.Top](body)
      case IsPhase2Valid.Phase2Invalid => bodies.collateralInputs(body)
    val created = tx.isValid(t.era) match
      case IsPhase2Valid.Phase2Valid   => UTxOs.txouts[Dijkstra, TxLevel.Top](body)
      case IsPhase2Valid.Phase2Invalid => BabbageUtxo.collOuts[Dijkstra](body)
    val next = UTxO[Dijkstra](utxo.unUTxO.removedAll(spent) ++ created.unUTxO)
    // the set the state holds, read back: every output before or after as `next` has it
    // (`expectTxSuccess`)
    (utxo.unUTxO.keySet ++ created.unUTxO.keySet).foreach(in =>
      assertEquals(
        after.utxo.utxo.utxo.get(in),
        next.unUTxO.get(in).map(StoredTxOut.dijkstra.toStored),
        s"$in"
      )
    )
    (after, next)

  /** `RequireSignature` of a fresh key (`Shelley/Scripts.hs`), its bytes, hash and address. */
  private lazy val scriptKey = flat.TestLedger.key()
  private lazy val native: Node = B.arr(B.uint(0), B.bytes(scriptKey.hash))
  private lazy val nativeHash: Bytes = B.scriptHash(0, B.encode(native))

  private def total(major: Int, txs: Vector[Built], utxo: UTxO[Dijkstra]): Long =
    ConwayBbody.totalRefScriptSizeInBlock[Dijkstra](
      protVer.get(pp).copy(pvMajor = Version.mkVersion(major).getOrElse(fail(s"$major"))),
      txs.map(_.era),
      utxo
    )

  syncTest("totalRefScriptSizeInBlock (Conway/Imp/BbodySpec.hs:122)") {
    // `originalBytesSize` of the native script: its bytes
    val scriptSize = B.encode(native).size.toLong
    assertEquals(scriptSize, 32L)
    val (scriptSpendIn, scriptSpendIn2, rootIn) = (B.fresh(0x21), B.fresh(0x22), B.fresh(0x23))
    val (fee1, fee2, fee3, fee4) = (B.fresh(0x24), B.fresh(0x25), B.fresh(0x26), B.fresh(0x27))
    def producingNative(in: B.In): Built =
      val body = B.body(
        0 -> B.set(in.node),
        1 -> B.arr(refOut(5000000, 0, native), paid(3000000)),
        2 -> B.uint(2000000)
      )
      built(body, B.witnesses(body, Vector(payer)))
    // `submitTxWithRefInputs`: the input and the reference inputs, with an input of its own for the
    // fee, signed by the payer and the script's key
    def spendingWithRefs(in: B.In, fee: B.In, refIns: Vector[B.In]): Built =
      val body = B.body(
        0 -> B.set(in.node, fee.node),
        1 -> B.arr(paid(13000000)),
        2 -> B.uint(2000000),
        18 -> B.set(refIns.map(_.node)*)
      )
      built(body, B.witnesses(body, Vector(payer, scriptKey)))
    val refScriptTx1 = producingNative(fee1)
    val refScriptTx1In = B.In(bodies.id[TxLevel.Top](tx.body(refScriptTx1.era)), 0)
    val refScriptTx2 = producingNative(fee2)
    val refScriptTx2In = B.In(bodies.id[TxLevel.Top](tx.body(refScriptTx2.era)), 0)
    val spendScriptWithRefScriptTx = spendingWithRefs(scriptSpendIn, fee3, Vector(refScriptTx1In))
    val spendScriptWithTwoRefScriptsTx =
      spendingWithRefs(scriptSpendIn2, fee4, Vector(refScriptTx1In, refScriptTx2In))
    val spendRootUtxoTx = referencing(Vector(rootIn), 10000000, Vector(refScriptTx1In))
    // not submitted: applying it would remove the reference script from the UTxO set. `fixupTx`
    // adds the root input, the output `spendRootUtxoTx` leaves (its change, its last output), and
    // balances it, the reference script's output both spent and referenced
    val spendRefScriptTx =
      referencing(Vector(refScriptTx1In, outOf(spendRootUtxoTx)), 12000000, Vector(refScriptTx1In))
    val before = B.utxo(
      scriptSpendIn -> B.out(B.scriptAddress(nativeHash), 5000000),
      scriptSpendIn2 -> B.out(B.scriptAddress(nativeHash), 5000000),
      rootIn -> paid(10000000),
      fee1 -> paid(10000000),
      fee2 -> paid(10000000),
      fee3 -> paid(10000000),
      fee4 -> paid(10000000)
    )
    val applied = Vector(
      refScriptTx1,
      refScriptTx2,
      spendScriptWithRefScriptTx,
      spendScriptWithTwoRefScriptsTx,
      spendRootUtxoTx
    )
    val afters = submitted(applied, before)
    // the sixth balanced on the set the five leave: what it consumes is what it produces
    // (`fixupFees`; `shelleyConsumed`, `produced`, `Shelley/UTxO.hs:111-129`, cardano-ledger
    // 9df9f98c), no deposit refunded and no pool registered
    val spendRefScriptBody = tx.body(spendRefScriptTx.era)
    assertEquals(
      EraUTxO.dijkstra.getConsumedValue[TxLevel.Top](pp, _ => None, afters(4), spendRefScriptBody),
      EraUTxO.dijkstra.getProducedValue(pp, _ => false, spendRefScriptBody)
    )
    // each transaction's size against the UTxO set after it, the last against the set after the five
    val txsWithSizes = Vector(
      (refScriptTx1, 0L, afters(0)),
      (refScriptTx2, 0L, afters(1)),
      (spendScriptWithRefScriptTx, scriptSize, afters(2)),
      (spendScriptWithTwoRefScriptsTx, 2 * scriptSize, afters(3)),
      (spendRootUtxoTx, scriptSize, afters(4)),
      (spendRefScriptTx, scriptSize, afters(4))
    )
    txsWithSizes.foreach((t, size, utxo) => assertEquals(total(12, Vector(t), utxo), size))
    assertEquals(total(12, txsWithSizes.map(_._1), afters(4)), txsWithSizes.map(_._2).sum)
    // on the state before them, restored: each prefix's sum (`isPostV10`, at Dijkstra's 12)
    txsWithSizes.indices.foreach { n =>
      val prefix = txsWithSizes.take(n + 1)
      assertEquals(total(12, prefix.map(_._1), before), prefix.map(_._2).sum, s"$n")
    }
    // the case's formula at the versions Dijkstra's driver does not run (10 and 11, Conway's): 0
    // through 10, the sum from 11
    txsWithSizes.indices.foreach { n =>
      val prefix = txsWithSizes.take(n + 1)
      assertEquals(total(10, prefix.map(_._1), before), 0L, s"$n")
      assertEquals(total(11, prefix.map(_._1), before), prefix.map(_._2).sum, s"$n")
    }
  }

  syncTest("Use a reference script in a collateral output (Conway/Imp/BbodySpec.hs:195)") {
    val scriptSize = B.encode(native).size.toLong
    val (failingPlutusTxIn, feeIn, collateral, scriptTxIn, fee2) =
      (B.fresh(0x31), B.fresh(0x32), B.fresh(0x33), B.fresh(0x34), B.fresh(0x35))
    val before = B.utxo(
      failingPlutusTxIn -> B.out(B.scriptAddress(alwaysFailsNoDatumV3Hash), 5000000),
      feeIn -> paid(10000000),
      collateral -> paid(30000000),
      scriptTxIn -> B.out(B.scriptAddress(nativeHash), 5000000),
      fee2 -> paid(10000000)
    )
    // `submitPhase2Invalid` (`Alonzo/ImpTest.hs:525-542`, cardano-ledger 9df9f98c): spending the
    // output of `alwaysFailsNoDatum SPlutusV3` (no datum, the redeemer 0, its units as `fixedUp`
    // leaves them: the parameters' most a transaction may use, the estimate having failed), its
    // collateral return the output holding the native script. The fixed-up transaction is first
    // refused flagged valid with exactly its script's failure, then submitted with only its flag
    // set invalid
    val flaggedValid = fixedUp(
      pp,
      before,
      PlutusLanguage.V3,
      B.arr(B.uint(0), B.uint(spendingIx(failingPlutusTxIn, Vector(failingPlutusTxIn, feeIn)))),
      B.uint(0),
      None,
      (rdmrs, integrity) =>
        val body = B.body(
          (Vector(
            0 -> B.set(failingPlutusTxIn.node, feeIn.node),
            1 -> B.arr(paid(13000000)),
            2 -> B.uint(2000000),
            13 -> B.set(collateral.node),
            16 -> refOut(25000000, 0, native)
          ) ++ integrity.map(h => 11 -> B.bytes(h)).toVector).sortBy(_._1)*
        )
        built(
          body,
          B.witnesses(body, Vector(payer), 5 -> rdmrs, 7 -> B.set(B.bytes(alwaysFailsNoDatumV3)))
        )
    )
    val maxTx = AlonzoEraPParams.ppMaxTxExUnitsL.get(pp).units
    assertEquals(tx.getTotalExUnits[TxLevel.Top](flaggedValid.era), maxTx)
    val refusal = ledgerOn(flaggedValid, holding(before), before, pp) match
      case Right(Left(fs)) => fs.toChain.toVector
      case other           => fail(s"not refused: $other")
    assertEquals(refusal.size, 1, s"$refusal")
    assertEquals(
      refusal.map(comparable),
      Vector(comparable(scriptPredicateFailure(pp, before, flaggedValid)))
    )
    val createCollateralTx = withFlag(flaggedValid, valid = false)
    assertEquals(tx.isValid(createCollateralTx.era), IsPhase2Valid.Phase2Invalid)
    assertEquals(
      createCollateralTx.raw.value.dropRight(1),
      flaggedValid.raw.value.dropRight(1)
    )
    // `txInAt 1`: the collateral return, after the one output
    val refScriptTxIn = B.In(bodies.id[TxLevel.Top](tx.body(createCollateralTx.era)), 1)
    val useBody = B.body(
      0 -> B.set(scriptTxIn.node, fee2.node),
      1 -> B.arr(paid(13000000)),
      2 -> B.uint(2000000),
      18 -> B.set(refScriptTxIn.node)
    )
    val useCollateralTx = built(useBody, B.witnesses(useBody, Vector(payer, scriptKey)))
    val afters = submitted(Vector(createCollateralTx, useCollateralTx), before)
    assertEquals(total(12, Vector(createCollateralTx), afters(0)), 0L)
    assertEquals(total(12, Vector(createCollateralTx, useCollateralTx), afters(1)), scriptSize)
    // on the state before them, restored (`isPostV10`, at Dijkstra's 12)
    assertEquals(total(12, Vector(createCollateralTx, useCollateralTx), before), scriptSize)
    // the case's formula at Conway's 10 and 11, which Dijkstra's driver does not run
    assertEquals(total(10, Vector(createCollateralTx, useCollateralTx), before), 0L)
    assertEquals(total(11, Vector(createCollateralTx, useCollateralTx), before), scriptSize)
  }
