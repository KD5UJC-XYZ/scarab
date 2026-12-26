// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.era.dijkstra

import java.time.Instant
import munit.FunSuite
import xyz.kd5ujc.scarab.ledger.EraDefaultReaders.*
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.ledger as flat
import xyz.kd5ujc.scarab.ledger.dijkstra.DijkstraTxIn
import xyz.kd5ujc.scarab.ledger.era.*
import xyz.kd5ujc.scarab.ledger.era.Relation.*
import xyz.kd5ujc.scarab.ledger.era.dijkstra.DijkstraCorpus.*
import xyz.kd5ujc.scarab.ledger.era.rules.*
import xyz.kd5ujc.scarab.ledger.rules.Globals
import xyz.kd5ujc.scarab.ledger.state.{
  ChainAccountState,
  Coin,
  Dijkstra,
  EpochNo,
  Network,
  SlotNo,
  TxIx,
  UtxoTables
}
import xyz.kd5ujc.scarab.plutus.ScarabEvaluator
import xyz.kd5ujc.scarab.protocol.{EbHash, LeiosTxHash, ReferenceBuild}

/** The application of a certified endorser block's closure (`era.rules.DijkstraClosure`;
  * `applyLeiosClosure` and `resolveLeiosClosure`, ouroboros-consensus 2416493b
  * `Shelley/Ledger/Leios.hs:167-252`), on the endorser blocks' transactions the public testnet's
  * chain recorded (`fixtures/reference/leios-testnet-chain-contexts`):
  *   - the closure's lookup: none is the typed defect `Missing`, the first transaction that does
  *     not decode, trailing bytes among them, `TxUndecodable` with its hash, and a whole closure
  *     each transaction in order, as the block decoder reads it;
  *   - the environment: the slot of the tip of the state before the certifying block, zero at the
  *     origin, no epoch and the least index for every transaction (`mkMempoolEnv`);
  *   - each of the 111 endorser-block transactions applied as a closure to a state holding only the
  *     outputs it spends, with no predicate checked and no script evaluated, though the context
  *     given validates every check: no failure, its inputs spent and its outputs created; the
  *     sample's five transactions of one endorser block, a prefix of its closure, the same as each
  *     applied in turn with the ledger state and the proposals handed on, and their bytes the sum
  *     of their sizes;
  *   - each of them applied alone with an annotation whose every member but the transaction and its
  *     sub-transactions fails the test when read: none is read, and the state after is the one the
  *     made annotation leaves; the control, LEDGER checking every predicate, reads them;
  *   - the closure's order on built transactions: a chain transaction's proposal, an output paid
  *     and then spent by the next, from a state holding only the outputs from outside the closure,
  *     and the reverse order leaving the output; a transaction flagged invalid (crafted: every
  *     recorded one is flagged valid) spends its collateral and creates its return, not its body;
  *   - the four whose validity interval ends before the slot of the ranking block that certifies
  *     their endorser block apply at the endorser block's slot, the tip of the state before that
  *     block; the control: LEDGER with every check refuses each at the ranking block's slot as
  *     outside its validity interval, and not at the endorser block's;
  *   - the slot's epoch is the one the closure is applied in: a proposal the closure makes expires
  *     by the epoch of the tip's slot, not the next epoch's;
  *   - the endorser block applied without validation (`applyEndorserBlockNoValidation`,
  *     cardano-ledger 2db03976 `Dijkstra/Block.hs:149-171`): the sample's transactions change the
  *     state as the closure above did and the announcement is marked applied; none announced, and
  *     each failure of the references (size limit, hash, size, applied before) in order, the slot
  *     unchecked, are the node's defect; the references read as `EbReferences` decodes them.
  *
  * Incomplete (CNF-2):
  *   - `EbSpec` 's cases under validation (cardano-ledger 2db03976): the EB rule here runs only
  *     without validation, as consensus applies a certified endorser block; its slot check and
  *     EBLEDGERS's limits are not judged;
  *   - the recorded endorser blocks' transactions have no sub-transactions, so a sub-transaction's
  *     members are shown unread on none;
  *   - no recording holds a whole closure with the state before its certifying block, so the state
  *     after one is checked against its parts, not against the reference's; that is the offline
  *     replay's (#54);
  *   - a whole endorser block's closure: the fixture is a sample of transactions with redeemers and
  *     records no endorser block's transaction list; its five of the endorser block at slot 300692
  *     are the first five of that block's transactions (39, as the recorded endorser block lists
  *     them, which no fixture holds).
  */
class DijkstraClosureSuite extends FunSuite:
  private given xyz.kd5ujc.scarab.ledger.ByteStrings =
    xyz.kd5ujc.scarab.ledger.dijkstra.V12.byteStrings(
      xyz.kd5ujc.scarab.protocol.ReferenceBuild.Leios
    )
  private given BothLevels[TxLevel.Top] = BothLevels.Top
  private val tx = EraTx.dijkstra
  private val bodies = EraTxBody.dijkstra

  private def ok[A](e: Either[?, A]): A = e.fold(v => fail(s"$v"), identity)

  private val fixture = json("fixtures/reference/leios-testnet-chain-contexts/cases.json")
  private lazy val epochSize: BigInt =
    fixture.hcursor.get[BigInt]("epochSize").fold(e => fail(e.message), identity)

  private lazy val globals: Globals =
    flat.TestLedger.globals.copy(
      ledger = flat.TestLedger.globals.ledger.copy(referenceBuild = ReferenceBuild.Leios),
      geometry = flat.EpochGeometry
        .checked(
          Instant.EPOCH,
          1000L,
          flat.TestGeometry.slots(epochSize.toLong),
          flat.TestGeometry.k(2),
          flat.TestGeometry.f("0.5")
        )
        .fold(e => fail(e.message), identity)
    )

  private lazy val history: flat.Horizon =
    val params = flat.Horizon.Params(epochSize, 1000, BigInt(10).pow(9), BigInt(10).pow(9))
    flat.Horizon
      .History(
        xyz.kd5ujc.scarab.protocol.StateLayout.Leios,
        Vector.empty,
        flat.Horizon.Edge(0, 0, 0),
        params,
        Some(params)
      )
      .at(flat.Horizon.Transition.Unknown(Some(BigInt(0))))

  private def context(validation: flat.TxEnv.Validation) =
    DijkstraUtxoContext(
      Network.Testnet,
      xyz.kd5ujc.scarab.ledger.SystemStart(java.time.Instant.EPOCH),
      history,
      validation
    )

  private lazy val start =
    xyz.kd5ujc.scarab.ledger.state.Build.dijkstra(EpochNo.fromUnsigned(0L), testnetStored).es.ls

  private val noProposals: Proposals[Dijkstra] =
    Proposals.empty[Dijkstra](GovRelation[Option](None, None, None, None))

  private val account = ChainAccountState(Coin(0), Coin(0))

  /** An endorser block's recorded transaction, the slots it is recorded at and its outputs. */
  private final case class Recorded(
      name: String,
      slot: BigInt,
      ebSlot: BigInt,
      raw: Bytes,
      tx: DijkstraTx[TxLevel.Top],
      utxo: UTxO[Dijkstra]
  )

  private lazy val endorsed: Vector[Recorded] =
    chainContextCases.filter(c => str(c, "source") == "eb").map { c =>
      val raw = hex(str(c, "bytes"))
      def num(name: String): BigInt =
        c.hcursor.get[BigInt](name).fold(e => fail(e.message), identity)
      Recorded(
        str(c, "name"),
        num("slot"),
        num("ebSlot"),
        raw,
        ok(DijkstraTx.inBlock(node(raw))),
        UTxO[Dijkstra](
          c.hcursor
            .get[Vector[(String, String)]]("utxo")
            .fold(e => fail(e.message), identity)
            .map((i, o) =>
              txIn(ok(DijkstraTxIn.decode(node(hex(i))))) -> ok(
                DijkstraTxOut.decode(node(hex(o)))
              )
            )
            .toMap
        )
      )
    }

  private def holding(utxo: UTxO[Dijkstra]) =
    start.copy[Dijkstra](utxo =
      start.utxo.copy[Dijkstra](
        utxo = UtxoTables(
          flat.Utxo(utxo.unUTxO.view.mapValues(StoredTxOut.dijkstra.toStored).toMap)
        ),
        instantStake = ok(EraStake.dijkstra.addInstantStake(utxo, start.utxo.instantStake))
      )
    )

  /** An evaluator that fails the test when a script is evaluated. */
  private val refusing: xyz.kd5ujc.scarab.plutus.ScriptEvaluator[cats.Id] =
    request => fail(s"a script was evaluated: $request")

  private def applied(
      txs: Vector[DijkstraTx[TxLevel.Top]],
      utxo: UTxO[Dijkstra],
      tip: BigInt
  ) =
    DijkstraBbodyRun.closure(
      globals,
      DijkstraClosure.mkMempoolEnv(tip, testnetPParams, account),
      txs,
      context(flat.TxEnv.Validation.All),
      holding(utxo),
      noProposals,
      refusing,
      flat.Verdicts.Direct,
      ScarabEvaluator.defaultDecoder,
      slot => Right(slot * 1000)
    )

  // ---- the closure's lookup ---------------------------------------------------------------------------

  private val eb = EbHash.fromBytes(Bytes.fromArray(Array.fill(32)(7)))
  private def txHash(n: Int) = LeiosTxHash.fromBytes(Bytes.fromArray(Array.fill(32)(n.toByte)))

  test("a closure the store does not hold is the typed defect, never an empty closure") {
    assertEquals(
      DijkstraClosure.resolveLeiosClosure(eb, None),
      Left(LeiosClosureDefect.Missing(eb))
    )
    // a complete closure of no transaction is one
    assertEquals(DijkstraClosure.resolveLeiosClosure(eb, Some(Vector.empty)), Right(Vector.empty))
  }

  test("a closure's transactions read in its order, the first that does not decode the defect") {
    val txs = endorsed.take(3)
    val stored = txs.zipWithIndex.map((r, i) => txHash(i) -> r.raw)
    val read = ok(DijkstraClosure.resolveLeiosClosure(eb, Some(stored)))
    assertEquals(read.map(_._1), stored.map(_._1))
    assertEquals(
      read.map((_, t) => bodies.id[TxLevel.Top](tx.body(t))),
      txs.map(r => bodies.id[TxLevel.Top](tx.body(r.tx)))
    )
    // a transaction as a client submits it, without the block form's flag, is not one; nor are bytes
    // with another item after the transaction (`decodeFullAnnotator`); the first stops the rest
    val truncated = txs(1).raw.slice(0, txs(1).raw.size - 1)
    val trailing = txs(2).raw ++ Bytes.fromArray(Array(0xf6.toByte))
    // the cause is kept: the truncated one ends before its flag, the other has a byte after it
    Vector(
      truncated -> xyz.kd5ujc.scarab.codec.Cbor.Error.UnexpectedEnd,
      trailing -> xyz.kd5ujc.scarab.codec.Cbor.Error.TrailingBytes
    ).foreach { (bad, cause) =>
      val broken = stored.updated(1, txHash(1) -> bad).updated(2, txHash(2) -> bad)
      assertEquals(
        DijkstraClosure.resolveLeiosClosure(eb, Some(broken)),
        Left(
          LeiosClosureDefect.TxUndecodable(
            eb,
            txHash(1),
            EraTxError.Decode(flat.LedgerDecodeError.Syntax(cause))
          )
        )
      )
    }
  }

  test(
    "a closure's transaction reads as the build reads one alone, and as the block decoder reads it"
  ) {
    // each transaction case of the Leios build's corpus (`decodeDijkstraTopTxInBlock` alone at
    // version 12, the testnet's own and synthetic ones): the build's verdict, and an accepted one
    // the value the era's reader of a block's transaction gives
    val txCases = leiosCorpus.filter(c => str(c, "kind") == "tx")
    assert(txCases.size > 500, s"${txCases.size}")
    txCases.foreach { c =>
      val raw = hex(str(c, "bytes"))
      val accepted = c.hcursor.get[Boolean]("accepted").fold(e => fail(e.message), identity)
      DijkstraClosure.deserializeTxForLeios(raw) match
        case Right(t) =>
          assert(accepted, str(c, "name"))
          assertEquals(t, ok(DijkstraTx.inBlock(node(raw))), str(c, "name"))
        case Left(_) => assert(!accepted, str(c, "name"))
    }
    assert(txCases.exists(c => c.hcursor.get[Boolean]("accepted").contains(false)))
    // and every transaction of the chain's sample, endorser blocks' and ranking blocks'
    chainContextCases.foreach { c =>
      val raw = hex(str(c, "bytes"))
      assertEquals(
        ok(DijkstraClosure.deserializeTxForLeios(raw)),
        ok(DijkstraTx.inBlock(node(raw)))
      )
    }
  }

  // ---- the environment ------------------------------------------------------------------------------

  test(
    "every transaction of a closure is applied at the tip's slot, with no epoch and the least index"
  ) {
    assertEquals(DijkstraClosure.tipSlot(None), BigInt(0))
    assertEquals(DijkstraClosure.tipSlot(Some(SlotNo.fromUnsigned(300692L))), BigInt(300692))
    val env = DijkstraClosure.mkMempoolEnv(BigInt(300692), testnetPParams, account)
    assertEquals(env.ledgerSlotNo, BigInt(300692))
    assertEquals(env.ledgerEpochNo, None)
    assertEquals(env.ledgerIx.index, TxIx.minBound.index)
    assertEquals(env.ledgerIx.index, 0)
    assertEquals(env.ledgerAccount, account)
  }

  // ---- application ----------------------------------------------------------------------------------

  test(
    "each endorser-block transaction applies as a closure with no predicate checked, as its parts say"
  ) {
    assertEquals(endorsed.size, 111)
    // the context given validates every check, and the closure is applied without them: UTXOS
    // evaluates no script (`when2Phase`, labelled static), though most of these have redeemers
    assert(
      endorsed.count(r => tx.witsOf.rdmrsTxWits(tx.wits(r.tx)).entries.nonEmpty) > 50
    )
    // the control: LEDGER with every check reaches the evaluator on some of them (on a state with
    // no certificate state, those whose other checks pass)
    def evaluated(r: Recorded): Boolean =
      try
        DijkstraLedgerRun.ledger(
          globals,
          LedgerEnv[Dijkstra](r.ebSlot, None, TxIx.minBound, testnetPParams, account),
          DijkstraStAnnTx.mkDijkstraStAnnTopTx(
            slot => Right(slot * 1000),
            testnetPParams,
            r.utxo,
            Map.empty,
            r.tx
          ),
          context(flat.TxEnv.Validation.All),
          holding(r.utxo),
          noProposals,
          refusing,
          flat.Verdicts.Direct,
          ScarabEvaluator.defaultDecoder
        )
        false
      catch case _: munit.FailException => true
    assert(endorsed.exists(evaluated))
    endorsed.foreach { r =>
      // a state holding only the outputs the transaction spends: under `ValidateNone` neither the
      // empty certificate state nor the missing proposals' accounts nor the slot refuse anything
      val (after, _, _) = applied(Vector(r.tx), r.utxo, r.ebSlot) match
        case Right(Right(after)) => after
        case other               => fail(s"${r.name}: $other")
      val left = after.ls.utxo.utxo.utxo
      val body = tx.body(r.tx)
      bodies
        .inputs[TxLevel.Top](body)
        .foreach(in => assert(left.get(in).isEmpty, s"${r.name}: $in"))
      val created = UTxOs.txouts[Dijkstra, TxLevel.Top](body).unUTxO
      assert(created.nonEmpty, r.name)
      created.foreach((in, out) =>
        assertEquals(left.get(in), Some(StoredTxOut.dijkstra.toStored(out)), r.name)
      )
    }
  }

  test("a closure's transaction reads none of its annotation's members but its sub-transactions") {
    // under `ValidateNone` no predicate's condition is evaluated (`Extended.hs:715-720`,
    // cardano-ledger 9df9f98c), so no member a predicate reads is made: here each is one that
    // fails the test when read, and the state after is the one the made annotation leaves
    def unreadTop(top: DijkstraStAnnTx.TopTx) = DijkstraBbodyRun.unreadMembers(top, fail(_))
    def made(u: UTxO[Dijkstra], t: DijkstraTx[TxLevel.Top]) =
      DijkstraStAnnTx.mkDijkstraStAnnTopTx(
        slot => Right(slot * 1000),
        testnetPParams,
        u,
        Map.empty,
        t
      )
    def run(
        r: Recorded,
        annotate: (UTxO[Dijkstra], DijkstraTx[TxLevel.Top]) => DijkstraStAnnTx.TopTx
    ) =
      DijkstraBbodyRun.unchecked(
        globals,
        DijkstraClosure.mkMempoolEnv(r.ebSlot, testnetPParams, account),
        r.tx,
        annotate,
        context(flat.TxEnv.Validation.All),
        holding(r.utxo),
        noProposals,
        refusing,
        flat.Verdicts.Direct,
        ScarabEvaluator.defaultDecoder
      )
    endorsed.foreach { r =>
      val expected = run(r, made)
      assert(expected.exists(_.isRight), s"${r.name}: $expected")
      assertEquals(run(r, (u, t) => unreadTop(made(u, t))), expected, r.name)
    }
    // the control: LEDGER with every predicate checked reads them
    val r = endorsed.head
    intercept[munit.FailException](
      DijkstraLedgerRun.ledger(
        globals,
        DijkstraClosure.mkMempoolEnv(r.ebSlot, testnetPParams, account),
        unreadTop(made(r.utxo, r.tx)),
        context(flat.TxEnv.Validation.NonStatic),
        holding(r.utxo),
        noProposals,
        refusing,
        flat.Verdicts.Direct,
        ScarabEvaluator.defaultDecoder
      )
    )
  }

  /** The closure `txs` applied at `tip` to `state` and `proposals` with the node's evaluator: the
    * ledger state and the proposals after.
    */
  private def appliedFrom(
      txs: Vector[DijkstraTx[TxLevel.Top]],
      state: xyz.kd5ujc.scarab.ledger.state.LedgerState[Dijkstra],
      proposals: Proposals[Dijkstra],
      tip: BigInt
  ): (xyz.kd5ujc.scarab.ledger.state.LedgerState[Dijkstra], Proposals[Dijkstra]) =
    DijkstraBbodyRun.closure(
      globals,
      DijkstraClosure.mkMempoolEnv(tip, testnetPParams, account),
      txs,
      context(flat.TxEnv.Validation.All),
      state,
      proposals,
      ScarabEvaluator.default,
      flat.Verdicts.Direct,
      ScarabEvaluator.defaultDecoder,
      slot => Right(slot * 1000)
    ) match
      case Right(Right((after, p, _))) => (after.ls, p)
      case other                       => fail(s"$other")

  /** The closure `txs` applied one transaction at a time, the ledger state and the proposals each
    * leaves handed to the next.
    */
  private def oneByOne(
      txs: Vector[DijkstraTx[TxLevel.Top]],
      state: xyz.kd5ujc.scarab.ledger.state.LedgerState[Dijkstra],
      tip: BigInt
  ) =
    txs.foldLeft((state, noProposals))((s, t) => appliedFrom(Vector(t), s._1, s._2, tip))

  test(
    "the sample's five transactions of an endorser block, a prefix of its closure, apply in turn"
  ) {
    // the endorser block of the sample with the most transactions (at slot 300692, certified at
    // 300749): the sample holds the first five of its transactions, a prefix of its closure; no
    // fixture records the whole (CNF-2)
    val (_, block) = endorsed.groupBy(r => (r.ebSlot, r.slot)).maxBy(_._2.size)
    assertEquals(block.size, 5)
    assertEquals((block.head.ebSlot, block.head.slot), (BigInt(300692), BigInt(300749)))
    val utxo = UTxO[Dijkstra](block.flatMap(_.utxo.unUTxO).toMap)
    val tip = block.head.ebSlot
    assertEquals(
      appliedFrom(block.map(_.tx), holding(utxo), noProposals, tip),
      oneByOne(block.map(_.tx), holding(utxo), tip)
    )
  }

  private val B = DijkstraImpBatch
  private lazy val payer = flat.TestLedger.key()
  private def paid(coin: BigInt) = B.out(B.keyAddress(payer), coin)

  test(
    "a closure is applied in its order: an output a transaction creates is there for the next to spend"
  ) {
    // a chain transaction that makes a proposal, then a transaction that pays an output, then one
    // that spends it; the state holds only the outputs from outside the closure
    val (proposing, proposingUtxo) = proposingCase
    val external = B.fresh(0x71)
    val producerBody =
      B.body(
        0 -> B.set(external.node),
        1 -> B.arr(paid(5000000), paid(3000000)),
        2 -> B.uint(2000000)
      )
    val producer = B.topTx(producerBody, B.witnesses(producerBody, Vector(payer)))
    val intermediate = B.In(B.id(producerBody), 0)
    val spenderBody =
      B.body(0 -> B.set(intermediate.node), 1 -> B.arr(paid(4000000)), 2 -> B.uint(1000000))
    val spender = B.topTx(spenderBody, B.witnesses(spenderBody, Vector(payer)))
    val seeded = UTxO[Dijkstra](
      proposingUtxo.unUTxO ++ B.utxo(external -> paid(10000000)).unUTxO
    )
    val tip = BigInt(300692)
    def keyOf(in: B.In) = B.utxo(in -> paid(0)).unUTxO.keys.head
    def held(ls: xyz.kd5ujc.scarab.ledger.state.LedgerState[Dijkstra], in: B.In) =
      ls.utxo.utxo.utxo.get(keyOf(in)).isDefined
    // the producer alone creates the intermediate output
    val (afterProducer, _) = appliedFrom(Vector(producer), holding(seeded), noProposals, tip)
    assert(held(afterProducer, intermediate))
    assert(!held(afterProducer, external))
    // the three in order: the intermediate output created, then spent; the spender's output there
    val closure = Vector(proposing, producer, spender)
    val (after, proposals) = appliedFrom(closure, holding(seeded), noProposals, tip)
    assert(!held(after, external))
    assert(!held(after, intermediate))
    assert(held(after, B.In(B.id(spenderBody), 0)))
    assert(Proposals.proposalsActionsMap(proposals).nonEmpty)
    // the same as each applied in turn, the ledger state and the proposals both handed on
    assertEquals((after, proposals), oneByOne(closure, holding(seeded), tip))
    // the control: in the reverse order the spender finds nothing to spend, and the intermediate
    // output the producer creates after it is left
    val (reversed, _) = appliedFrom(closure.reverse, holding(seeded), noProposals, tip)
    assert(held(reversed, intermediate))
    assertNotEquals(reversed, after)
  }

  test("a closure's transaction flagged invalid spends its collateral and creates its return") {
    // all the recorded ones are flagged valid; this one is crafted: its body's input stays, its
    // output is not created, the collateral is spent and the return created at the index after the
    // outputs (`collOuts`)
    val (input, collateral) = (B.fresh(0x72), B.fresh(0x73))
    val body = B.body(
      0 -> B.set(input.node),
      1 -> B.arr(paid(4000000)),
      2 -> B.uint(1000000),
      13 -> B.set(collateral.node),
      16 -> paid(3000000)
    )
    val invalid = B.topTx(body, B.witnesses(body, Vector(payer)), valid = false)
    val utxo = B.utxo(input -> paid(5000000), collateral -> paid(4000000))
    val (after, _) = appliedFrom(Vector(invalid), holding(utxo), noProposals, BigInt(300692))
    val left = after.utxo.utxo.utxo
    def keyOf(in: B.In) = B.utxo(in -> paid(0)).unUTxO.keys.head
    assert(left.get(keyOf(input)).isDefined)
    assert(left.get(keyOf(collateral)).isEmpty)
    assert(left.get(keyOf(B.In(B.id(body), 0))).isEmpty)
    assertEquals(
      left.get(keyOf(B.In(B.id(body), 1))),
      Some(StoredTxOut.dijkstra.toStored(B.utxo(B.fresh(0) -> paid(3000000)).unUTxO.values.head))
    )
  }

  // ---- the regression: the slot of the state before the certifying block -----------------------------

  private def outsideValidity(f: LedgerPredFailure[Dijkstra]): Boolean = f match
    case DijkstraLedgerPredFailure.DijkstraUtxowFailure(
          DijkstraUtxowPredFailure.UtxoFailure(
            DijkstraUtxoPredFailure.OutsideValidityIntervalUTxO(_, _)
          )
        ) =>
      true
    case _ => false

  test("the four transactions whose validity ends before their certifying block's slot apply") {
    val late =
      endorsed.filter(r => bodies.vldt[TxLevel.Top](r.tx.body).invalidHereafter.exists(_ <= r.slot))
    assertEquals(late.size, 4)
    late.foreach { r =>
      // applied at the endorser block's slot, the tip of the state before the certifying block
      applied(Vector(r.tx), r.utxo, r.ebSlot) match
        case Right(Right(_)) => ()
        case other           => fail(s"${r.name}: $other")
      // the control: LEDGER with every check refuses it as outside its validity interval at the
      // certifying block's slot, which validating at that slot would split from the chain on, and
      // not at the endorser block's
      def judged(at: BigInt) =
        DijkstraLedgerRun.ledger(
          globals,
          LedgerEnv[Dijkstra](at, None, TxIx.minBound, testnetPParams, account),
          DijkstraStAnnTx.mkDijkstraStAnnTopTx(
            slot => Right(slot * 1000),
            testnetPParams,
            r.utxo,
            Map.empty,
            r.tx
          ),
          context(flat.TxEnv.Validation.All),
          holding(r.utxo),
          noProposals,
          ScarabEvaluator.default,
          flat.Verdicts.Direct,
          ScarabEvaluator.defaultDecoder
        ) match
          case Right(Left(fs)) => fs.toChain.toVector
          case Right(Right(_)) => Vector.empty
          case Left(defect)    => fail(s"${r.name}: $defect")
      assert(judged(r.slot).exists(outsideValidity), r.name)
      assert(!judged(r.ebSlot).exists(outsideValidity), r.name)
    }
  }

  /** The sample's first transaction that makes a proposal, with the outputs it spends. */
  private lazy val proposingCase: (DijkstraTx[TxLevel.Top], UTxO[Dijkstra]) =
    val (t, c) = chainContextCases
      .map(c => ok(DijkstraTx.inBlock(node(hex(str(c, "bytes"))))) -> c)
      .find((t, _) => bodies.proposalProcedures[TxLevel.Top](t.body).toVector.nonEmpty)
      .getOrElse(fail("no proposal in the sample"))
    val utxo = UTxO[Dijkstra](
      c.hcursor
        .get[Vector[(String, String)]]("utxo")
        .fold(e => fail(e.message), identity)
        .map((i, o) =>
          txIn(ok(DijkstraTxIn.decode(node(hex(i))))) -> ok(DijkstraTxOut.decode(node(hex(o))))
        )
        .toMap
    )
    (t, utxo)

  // ---- the slot's epoch ---------------------------------------------------------------------------

  test(
    "a proposal of a closure expires by the epoch of the tip's slot, not the certifying block's"
  ) {
    val (t, utxo) = proposingCase
    // the tip in the last slot of an epoch, and the certifying block in the first of the next: the
    // closure is applied in the tip's epoch (`Leios.hs:237`, ouroboros-consensus 2416493b), the
    // block after its tick
    val epoch = BigInt(5)
    val lastSlot = globals.firstSlot(epoch + 1) - 1
    def expiries(at: BigInt) = applied(Vector(t), utxo, at) match
      case Right(Right((_, proposals, _))) =>
        Proposals.proposalsActionsMap(proposals).values.map(_.gasExpiresAfter.toBigInt).toSet
      case other => fail(s"$other")
    // the parameters are the stored ones read into the era (`testnetPParams`)
    val lifetime = testnetStored.govActionLifetime
    assertEquals(expiries(lastSlot), Set(epoch + lifetime))
    assertEquals(expiries(lastSlot + 1), Set(epoch + 1 + lifetime))
  }

  // ---- the endorser block applied without validation (cardano-ledger 2db03976, `Dijkstra/Block.hs`)

  private def cborNode(v: xyz.kd5ujc.scarab.codec.Value) =
    xyz.kd5ujc.scarab.codec.Node(v, Bytes.empty)

  /** The references of `txs` as a canonical map of each one's hash to its size. */
  private def referencesBytes(txs: Vector[(Bytes, Long)]): Bytes =
    ok(
      xyz.kd5ujc.scarab.codec.Cbor.encode(
        xyz.kd5ujc.scarab.codec.Value.Map(
          txs.map((h, n) =>
            cborNode(xyz.kd5ujc.scarab.codec.Value.ByteString(h)) ->
              cborNode(xyz.kd5ujc.scarab.codec.Value.UInt(BigInt(n)))
          )
        )
      )
    )

  /** The endorser block of `records`, each transaction's reference the hash of its bytes. */
  private def endorserBlockOf(records: Vector[Recorded]): EndorserBlock =
    EndorserBlock(
      ok(
        EbReferences.decode(
          referencesBytes(
            records.map(r =>
              xyz.kd5ujc.scarab.crypto.Blake2b.hash256.hash(r.raw) -> r.raw.size.toLong
            )
          )
        )
      ),
      records.map(_.tx)
    )

  private val headerHash = ok(
    xyz.kd5ujc.scarab.ledger.state.Hash32.fromBytes(Bytes.fromArray(Array.fill(32)(4)))
  )

  private def announcementOf(eb: EndorserBlock, slot: BigInt, applied: Boolean = false) =
    xyz.kd5ujc.scarab.ledger.state.EbAnnouncement(
      flat.EbAnnouncement(eb.references.hash, eb.references.originalBytesSize),
      SlotNo.fromUnsigned(slot.toLong),
      headerHash,
      isApplied = applied
    )

  private def appliedEb(
      eb: EndorserBlock,
      state: xyz.kd5ujc.scarab.ledger.state.LedgerState[Dijkstra],
      tip: BigInt,
      pp: PParams[Dijkstra] = testnetPParams
  ) =
    DijkstraBlockRun.endorserBlock(
      globals,
      SlotNo.fromUnsigned(tip.toLong),
      pp,
      account,
      eb,
      context(flat.TxEnv.Validation.All),
      state,
      noProposals,
      refusing,
      flat.Verdicts.Direct,
      ScarabEvaluator.defaultDecoder,
      slot => Right(slot * 1000)
    )

  private lazy val sampleBlock: Vector[Recorded] =
    endorsed.groupBy(r => (r.ebSlot, r.slot)).maxBy(_._2.size)._2

  test("an announced endorser block applies as rc-2026w47's closure did, and is marked applied") {
    val utxo = UTxO[Dijkstra](sampleBlock.flatMap(_.utxo.unUTxO).toMap)
    val tip = sampleBlock.head.ebSlot
    val eb = endorserBlockOf(sampleBlock)
    val before = holding(utxo).copy[Dijkstra](lastEbAnnouncement = Some(announcementOf(eb, tip)))
    val (ls, proposals) = ok(ok(appliedEb(eb, before, tip)))
    // the transactions' effect: the closure application's, which recorded no announcement
    val (closure, closureProposals, _) = ok(ok(applied(sampleBlock.map(_.tx), utxo, tip)))
    assertEquals(
      (ls.copy[Dijkstra](lastEbAnnouncement = None), proposals),
      (closure.ls, closureProposals)
    )
    // the announcement marked applied (`ebIsAppliedL .~ True`, `Eb.hs:226-229`, cardano-ledger 2db03976)
    assertEquals(ls.lastEbAnnouncement, Some(announcementOf(eb, tip, applied = true)))
  }

  test(
    "an endorser block applied without validation where none was announced is the node's defect"
  ) {
    val eb = endorserBlockOf(sampleBlock.take(1))
    assertEquals(
      appliedEb(eb, start, sampleBlock.head.ebSlot),
      Left(
        DijkstraRuleDefect.EndorserBlock(
          InvalidEndorserBlockReferences(
            cats.data.NonEmptyChain.one(EbPredFailure.EbWasNotAnnouncedInEB(eb.references.hash))
          )
        )
      )
    )
  }

  test(
    "every failure of the references is the defect, in the reference's order, the slot unchecked"
  ) {
    val eb = endorserBlockOf(sampleBlock.take(2))
    val size = eb.references.originalBytesSize
    val otherHash = EbHash.fromBytes(Bytes.fromArray(Array.fill(32)(9)))
    // another hash and size announced, applied before, in another slot than the last tick's
    val announced = xyz.kd5ujc.scarab.ledger.state.EbAnnouncement(
      flat.EbAnnouncement(otherHash, size + 1),
      SlotNo.fromUnsigned(5L),
      headerHash,
      isApplied = true
    )
    val dp = DijkstraEraPParams.dijkstra
    val small = PParams
      .lensHKD[Dijkstra]
      .andThen(dp.hkdMaxEndorserBlockReferencesSizeL[Identity])
      .replace(flat.Unsigned.wrapping[flat.Unsigned.Width.W32](BigInt(size - 1)))(testnetPParams)
    assertEquals(
      appliedEb(eb, start.copy[Dijkstra](lastEbAnnouncement = Some(announced)), BigInt(77), small),
      Left(
        DijkstraRuleDefect.EndorserBlock(
          InvalidEndorserBlockReferences(
            cats.data.NonEmptyChain(
              EbPredFailure.EbReferencesSizeTooBigInEB(Mismatch[RelLTEQ, Long](size, size - 1)),
              EbPredFailure.EbAnnouncementHashMismatchInEB(
                Mismatch[RelEQ, EbHash](eb.references.hash, otherHash)
              ),
              EbPredFailure.EbAnnouncementSizeMismatchInEB(Mismatch[RelEQ, Long](size, size + 1)),
              EbPredFailure.EbAlreadyAppliedInEB(otherHash)
            )
          )
        )
      )
    )
    // at the limit, the right hash and size, not applied: it applies, whatever the slot
    val limit = PParams
      .lensHKD[Dijkstra]
      .andThen(dp.hkdMaxEndorserBlockReferencesSizeL[Identity])
      .replace(flat.Unsigned.wrapping[flat.Unsigned.Width.W32](BigInt(size)))(testnetPParams)
    val utxo = UTxO[Dijkstra](sampleBlock.take(2).flatMap(_.utxo.unUTxO).toMap)
    assert(
      appliedEb(
        eb,
        holding(utxo).copy[Dijkstra](lastEbAnnouncement = Some(announcementOf(eb, BigInt(5)))),
        sampleBlock.head.ebSlot,
        limit
      ).exists(_.isRight)
    )
  }

  test("EbReferences read as a non-empty map of 32-byte hashes to Word32 sizes, no hash twice") {
    val h1 = Bytes.fromArray(Array.fill(32)(1))
    val h2 = Bytes.fromArray(Array.fill(32)(2))
    val definite = referencesBytes(Vector(h1 -> 10L, h2 -> 20L))
    val read = ok(EbReferences.decode(definite))
    assertEquals(read.txRefs.toVector.map(_._1.bytes), Vector(h1, h2))
    assertEquals(read.originalBytesSize, definite.size.toLong)
    assertEquals(read.hash.bytes, xyz.kd5ujc.scarab.crypto.Blake2b.hash256.hash(definite))
    // the order is the map's, not the hashes'
    assertEquals(
      ok(EbReferences.decode(referencesBytes(Vector(h2 -> 20L, h1 -> 10L)))).txRefs.toVector
        .map(_._1.bytes),
      Vector(h2, h1)
    )
    // an indefinite map: the same references, its own bytes' hash
    val indefinite =
      Bytes.fromArray(Array(0xbf.toByte)) ++ definite.drop(1) ++ Bytes.fromArray(Array(0xff.toByte))
    val readIndefinite = ok(EbReferences.decode(indefinite))
    assertEquals(readIndefinite.txRefs, read.txRefs)
    assertNotEquals(readIndefinite.hash, read.hash)
    // refused: empty, a hash twice, a hash of 31 bytes, a size past a Word32, rc-2026w47's list form
    assert(EbReferences.decode(referencesBytes(Vector.empty)).isLeft)
    assert(EbReferences.decode(referencesBytes(Vector(h1 -> 10L, h1 -> 20L))).isLeft)
    assert(EbReferences.decode(referencesBytes(Vector(h1.drop(1) -> 10L))).isLeft)
    assert(EbReferences.decode(referencesBytes(Vector(h1 -> 0x100000000L))).isLeft)
    val asList = ok(
      xyz.kd5ujc.scarab.codec.Cbor.encode(
        xyz.kd5ujc.scarab.codec.Value.Arr(
          Vector(
            cborNode(
              xyz.kd5ujc.scarab.codec.Value.Arr(
                Vector(
                  cborNode(xyz.kd5ujc.scarab.codec.Value.ByteString(h1)),
                  cborNode(xyz.kd5ujc.scarab.codec.Value.UInt(BigInt(10)))
                )
              )
            )
          )
        )
      )
    )
    assert(EbReferences.decode(asList).isLeft)
  }

  test("EbReferences hold 65,535 transactions, and 12.0 refuses one more") {
    // `ebReferenceEntries maxTxsPerBlock` and one more (`Dijkstra/Binary/Golden.hs:622-631`,
    // cardano-ledger 89d02d31 `eras/dijkstra/impl/testlib/Test/Cardano/Ledger`)
    import xyz.kd5ujc.scarab.protocol.ReferenceBuild
    // written by hand, past the test encoder's own limit: a map of `count` hashes, each of a
    // transaction of 100 bytes
    def entries(count: Int, hashOf: Int => Int = identity): Bytes =
      val out = java.nio.ByteBuffer.allocate(5 + count * 36)
      val _ = out.put(0xba.toByte).putInt(count)
      (0 until count).foreach { i =>
        val hash = java.nio.ByteBuffer.allocate(32).putInt(hashOf(i)).array
        val _ = out.put(0x58.toByte).put(32.toByte).put(hash).put(0x18.toByte).put(100.toByte)
      }
      Bytes.fromArray(out.array)
    val most = entries(65535)
    val more = entries(65536)
    def read(build: ReferenceBuild, bytes: Bytes) =
      EbReferences.decode(bytes, build).map(_.txRefs.length)
    assertEquals(read(ReferenceBuild.Release12_0, most), Right(65535))
    assertEquals(
      read(ReferenceBuild.Release12_0, more),
      Left(xyz.kd5ujc.scarab.ledger.LedgerDecodeError.TransactionCount(65536, 65535))
    )
    assertEquals(read(ReferenceBuild.Leios, more), Right(65536))
    // crafted, not a reference recording: one too many, the last a duplicate of the first, is
    // refused for the duplicate, which the map's decoder meets before the count is checked
    // (`decCBOR`, then `guardMaxTxsPerBlock`, `Dijkstra/Block/Endorser.hs:75-79`,
    // cardano-ledger 89d02d31)
    assertEquals(
      read(ReferenceBuild.Release12_0, entries(65536, i => if i == 65535 then 0 else i)),
      Left(
        xyz.kd5ujc.scarab.ledger.LedgerDecodeError
          .DuplicateKey(xyz.kd5ujc.scarab.ledger.DecodeField.EndorserBlockReferences)
      )
    )
    // no reference at all is refused for being empty, as before
    assertEquals(
      read(ReferenceBuild.Release12_0, referencesBytes(Vector.empty)),
      EbReferences.decode(referencesBytes(Vector.empty)).map(_.txRefs.length)
    )
  }

  // ---- validated EB and EBLEDGERS rules (cardano-ledger 8261c3ff, `EbSpec.hs`) --------------------

  private def validatedEb(
      eb: EndorserBlock,
      state: xyz.kd5ujc.scarab.ledger.state.LedgerState[Dijkstra],
      tip: BigInt,
      pp: PParams[Dijkstra] = testnetPParams,
      evaluator: xyz.kd5ujc.scarab.plutus.ScriptEvaluator[cats.Id] = ScarabEvaluator.default,
      validation: flat.TxEnv.Validation = flat.TxEnv.Validation.All
  ) =
    DijkstraBlockRun.applyEndorserBlock(
      globals,
      SlotNo.fromUnsigned(tip.toLong),
      pp,
      account,
      eb,
      context(validation),
      state,
      noProposals,
      evaluator,
      flat.Verdicts.Direct,
      ScarabEvaluator.defaultDecoder,
      slot => Right(slot * 1000)
    )

  private def mapEbReferences(
      eb: EndorserBlock
  )(f: Vector[(Bytes, Long)] => Vector[(Bytes, Long)]): EndorserBlock =
    val mapped = f(eb.references.txRefs.toVector.map((h, sz) => h.bytes -> sz.value.toLong))
    eb.copy(references = ok(EbReferences.decode(referencesBytes(mapped))))

  private def modifyEbReferenceAt(
      eb: EndorserBlock,
      idx: Int
  )(f: (Bytes, Long) => (Bytes, Long)): EndorserBlock =
    mapEbReferences(eb)(_.zipWithIndex.map { case (ref, i) =>
      if i == idx then f(ref._1, ref._2) else ref
    })

  private def w32(n: Long): flat.Unsigned[flat.Unsigned.Width.W32] =
    flat.Unsigned.wrapping[flat.Unsigned.Width.W32](BigInt(n))

  /** `makeSimpleEb` (`EbSpec.hs:176-178`, cardano-ledger 8261c3ff): `count` signed transactions
    * that pass every LEDGER predicate cleanly under `ValidateAll`, paired with the UTxO they spend.
    */
  private def makeSimpleEb(count: Int): (EndorserBlock, UTxO[Dijkstra]) =
    val entries = Vector.tabulate(count) { i =>
      val input = B.fresh(0x80 + i)
      val body = B.body(
        0 -> B.set(input.node),
        1 -> B.arr(paid(4000000 - i * 1000)),
        2 -> B.uint(1000000 + i * 1000)
      )
      val built = B.topTx(body, B.witnesses(body, Vector(payer)))
      val raw = DijkstraTx.forBlockInclusion(built)
      val decoded = ok(DijkstraClosure.deserializeTxForLeios(raw))
      (decoded, input -> paid(5000000))
    }
    val txs = entries.map(_._1)
    val refs = ok(
      EbReferences.decode(
        referencesBytes(
          txs.map(t =>
            DijkstraTx.hashAnnotated(t).bytes -> DijkstraTx.originalBytesSize32(t).value.toLong
          )
        )
      )
    )
    (EndorserBlock(refs, txs), B.utxo(entries.map(_._2)*))

  test("validated EB produces the same state as applyEndorserBlockNoValidation") {
    val (eb, utxo) = makeSimpleEb(4)
    val tip = BigInt(300692)
    val before = holding(utxo).copy[Dijkstra](lastEbAnnouncement = Some(announcementOf(eb, tip)))
    val noVal = ok(ok(appliedEb(eb, before, tip)))
    val withVal = ok(ok(validatedEb(eb, before, tip)))
    assertEquals(withVal, noVal)
    assertEquals(withVal._1.lastEbAnnouncement, Some(announcementOf(eb, tip, applied = true)))
  }

  test("EBLEDGERS fails when an EB transaction does not match the hash of its reference") {
    val (eb, utxo) = makeSimpleEb(4)
    val tip = BigInt(300692)
    val idx = 2
    val targetTx = eb.transactions(idx)
    val txIx = TxIx.txIxFromIntegral(idx).getOrElse(fail(s"bad txIx $idx"))
    val wrongHash = LeiosTxHash.fromBytes(Bytes.fromArray(Array.fill(32)(0xab.toByte)))
    val tampered = modifyEbReferenceAt(eb, idx)((_, sz) => (wrongHash.bytes, sz))
    val before =
      holding(utxo).copy[Dijkstra](lastEbAnnouncement = Some(announcementOf(tampered, tip)))
    assertEquals(
      ok(validatedEb(tampered, before, tip)),
      Left(
        cats.data.NonEmptyChain.one(
          EbPredFailure.EbLedgersFailure(
            EbLedgersPredFailure.EbLedgersEbTxHashMismatch(
              txIx,
              Mismatch[RelEQ, LeiosTxHash](DijkstraTx.hashAnnotated(targetTx), wrongHash)
            )
          )
        )
      )
    )
  }

  test("EBLEDGERS fails when an EB transaction does not match the size of its reference") {
    val (eb, utxo) = makeSimpleEb(4)
    val tip = BigInt(300692)
    val idx = 1
    val targetTx = eb.transactions(idx)
    val txIx = TxIx.txIxFromIntegral(idx).getOrElse(fail(s"bad txIx $idx"))
    val actualSize = DijkstraTx.originalBytesSize32(targetTx)
    val wrongSize = w32(actualSize.value.toLong + 1L)
    val tampered = modifyEbReferenceAt(eb, idx)((h, _) => (h, wrongSize.value.toLong))
    val before =
      holding(utxo).copy[Dijkstra](lastEbAnnouncement = Some(announcementOf(tampered, tip)))
    assertEquals(
      ok(validatedEb(tampered, before, tip)),
      Left(
        cats.data.NonEmptyChain.one(
          EbPredFailure.EbLedgersFailure(
            EbLedgersPredFailure.EbLedgersEbTxSizeMismatch(
              txIx,
              Mismatch[RelEQ, flat.Unsigned[flat.Unsigned.Width.W32]](actualSize, wrongSize)
            )
          )
        )
      )
    )
  }

  test("EBLEDGERS fails when the EB transactions do not match the number of references") {
    val (eb, utxo) = makeSimpleEb(4)
    val tip = BigInt(300692)
    val n = eb.transactions.size

    // fewer references than transactions (EbSpec.hs:366-376, cardano-ledger 8261c3ff)
    val fewerRefs = mapEbReferences(eb)(_.take(n - 1))
    val beforeFewer =
      holding(utxo).copy[Dijkstra](lastEbAnnouncement = Some(announcementOf(fewerRefs, tip)))
    assertEquals(
      ok(validatedEb(fewerRefs, beforeFewer, tip, evaluator = refusing)),
      Left(
        cats.data.NonEmptyChain.one(
          EbPredFailure.EbLedgersFailure(
            EbLedgersPredFailure.EbLedgersEbTxsCountMismatch(
              Mismatch[RelEQ, Long](n.toLong, (n - 1).toLong)
            )
          )
        )
      )
    )

    // more references than transactions: count check still stops before per-tx checks
    val fewerTxs = eb.copy(transactions = eb.transactions.drop(1))
    val beforeMore =
      holding(utxo).copy[Dijkstra](lastEbAnnouncement = Some(announcementOf(fewerTxs, tip)))
    assertEquals(
      ok(validatedEb(fewerTxs, beforeMore, tip, evaluator = refusing)),
      Left(
        cats.data.NonEmptyChain.one(
          EbPredFailure.EbLedgersFailure(
            EbLedgersPredFailure.EbLedgersEbTxsCountMismatch(
              Mismatch[RelEQ, Long]((n - 1).toLong, n.toLong)
            )
          )
        )
      )
    )
  }

  test("EBLEDGERS reports hash then size mismatch on a transaction and stops before the next") {
    val (eb, utxo) = makeSimpleEb(4)
    val tip = BigInt(300692)
    val tx0 = eb.transactions(0)
    val ix0 = TxIx.minBound
    val wrongHash0 = LeiosTxHash.fromBytes(Bytes.fromArray(Array.fill(32)(0x11.toByte)))
    val wrongHash1 = LeiosTxHash.fromBytes(Bytes.fromArray(Array.fill(32)(0x22.toByte)))
    val actualSize0 = DijkstraTx.originalBytesSize32(tx0)
    val wrongSize0 = w32(actualSize0.value.toLong + 5L)
    val tampered = modifyEbReferenceAt(
      modifyEbReferenceAt(eb, 0)((_, _) => (wrongHash0.bytes, wrongSize0.value.toLong)),
      1
    )((_, sz) => (wrongHash1.bytes, sz + 7L))
    val before =
      holding(utxo).copy[Dijkstra](lastEbAnnouncement = Some(announcementOf(tampered, tip)))
    assertEquals(
      ok(validatedEb(tampered, before, tip)),
      Left(
        cats.data.NonEmptyChain(
          EbPredFailure.EbLedgersFailure(
            EbLedgersPredFailure.EbLedgersEbTxHashMismatch(
              ix0,
              Mismatch[RelEQ, LeiosTxHash](DijkstraTx.hashAnnotated(tx0), wrongHash0)
            )
          ),
          EbPredFailure.EbLedgersFailure(
            EbLedgersPredFailure.EbLedgersEbTxSizeMismatch(
              ix0,
              Mismatch[RelEQ, flat.Unsigned[flat.Unsigned.Width.W32]](actualSize0, wrongSize0)
            )
          )
        )
      )
    )
  }

  test(
    "EBLEDGERS hashes and sizes each transaction by its original decoded bytes, indefinite outer list included"
  ) {
    val (singleEb, utxo) = makeSimpleEb(1)
    val definite = DijkstraTx.originalBytes(singleEb.transactions.head)
    assertEquals(definite.byteOr(0)(0.toByte)(identity), 0x84.toByte)
    val indefinite =
      Bytes.fromArray(Array(0x9f.toByte)) ++ definite.drop(1) ++ Bytes.fromArray(Array(0xff.toByte))
    val indefTx = ok(DijkstraClosure.deserializeTxForLeios(indefinite))
    val defHash = LeiosTxHash.fromBytes(xyz.kd5ujc.scarab.crypto.Blake2b.hash256.hash(definite))
    val indefHash = LeiosTxHash.fromBytes(xyz.kd5ujc.scarab.crypto.Blake2b.hash256.hash(indefinite))
    assertNotEquals(defHash, indefHash)
    assertEquals(DijkstraTx.hashAnnotated(indefTx), indefHash)
    assertEquals(DijkstraTx.originalBytesSize32(indefTx), w32(indefinite.size.toLong))

    val tip = BigInt(300692)
    val matchingRefs =
      ok(EbReferences.decode(referencesBytes(Vector(indefHash.bytes -> indefinite.size.toLong))))
    val matchingEb = EndorserBlock(matchingRefs, Vector(indefTx))
    val beforeMatch =
      holding(utxo).copy[Dijkstra](lastEbAnnouncement = Some(announcementOf(matchingEb, tip)))
    assert(ok(validatedEb(matchingEb, beforeMatch, tip)).isRight)

    val defRefs =
      ok(EbReferences.decode(referencesBytes(Vector(defHash.bytes -> definite.size.toLong))))
    val mismatchedEb = EndorserBlock(defRefs, Vector(indefTx))
    val beforeMismatch =
      holding(utxo).copy[Dijkstra](lastEbAnnouncement = Some(announcementOf(mismatchedEb, tip)))
    assertEquals(
      ok(validatedEb(mismatchedEb, beforeMismatch, tip)),
      Left(
        cats.data.NonEmptyChain(
          EbPredFailure.EbLedgersFailure(
            EbLedgersPredFailure.EbLedgersEbTxHashMismatch(
              TxIx.minBound,
              Mismatch[RelEQ, LeiosTxHash](indefHash, defHash)
            )
          ),
          EbPredFailure.EbLedgersFailure(
            EbLedgersPredFailure.EbLedgersEbTxSizeMismatch(
              TxIx.minBound,
              Mismatch[RelEQ, flat.Unsigned[flat.Unsigned.Width.W32]](
                w32(indefinite.size.toLong),
                w32(definite.size.toLong)
              )
            )
          )
        )
      )
    )
  }

  test(
    "EBLEDGERS enforces maxEndorserBlockTxsSize and stops at the first exceeding tx, only with validation"
  ) {
    val (eb, utxo) = makeSimpleEb(4)
    val tip = BigInt(300692)
    val before = holding(utxo).copy[Dijkstra](lastEbAnnouncement = Some(announcementOf(eb, tip)))
    val firstSize = DijkstraTx.originalBytesSize32(eb.transactions.head)
    val dp = DijkstraEraPParams.dijkstra
    val zeroLimit = PParams
      .lensHKD[Dijkstra]
      .andThen(dp.hkdMaxEndorserBlockTxsSizeL[Identity])
      .replace(w32(0L))(testnetPParams)
    assertEquals(
      ok(validatedEb(eb, before, tip, pp = zeroLimit)),
      Left(
        cats.data.NonEmptyChain.one(
          EbPredFailure.EbLedgersFailure(
            EbLedgersPredFailure.EbLedgersEbTxsSizeTooBig(
              Mismatch[RelLTEQ, flat.Unsigned[flat.Unsigned.Width.W32]](firstSize, w32(0L))
            )
          )
        )
      )
    )
    val withoutVal = ok(ok(appliedEb(eb, before, tip, pp = zeroLimit)))
    val withRoom = ok(ok(appliedEb(eb, before, tip)))
    assertEquals(withoutVal, withRoom)
  }

  test("EB enforces announcement slot under ValidateAll and ignores it under ValidateNone") {
    val utxo = UTxO[Dijkstra](sampleBlock.take(1).flatMap(_.utxo.unUTxO).toMap)
    val tip = sampleBlock.head.ebSlot
    val eb = endorserBlockOf(sampleBlock.take(1))
    val otherSlot = SlotNo.fromUnsigned((tip + 1).toLong)
    val announced = announcementOf(eb, tip + 1)
    val before = holding(utxo).copy[Dijkstra](lastEbAnnouncement = Some(announced))
    assertEquals(
      ok(validatedEb(eb, before, tip, evaluator = refusing)),
      Left(
        cats.data.NonEmptyChain.one(
          EbPredFailure.EbAnnouncementSlotMismatchInEB(
            Mismatch[RelEQ, SlotNo](SlotNo.fromUnsigned(tip.toLong), otherSlot)
          )
        )
      )
    )
    assert(ok(appliedEb(eb, before, tip)).isRight)
  }

  test("applyEndorserBlock enforces static ledger checks even when context requests NonStatic") {
    val input = B.fresh(0x91)
    val metaHash = Bytes.fromArray(Array.fill(32)(0x55.toByte))
    val body = B.body(
      0 -> B.set(input.node),
      1 -> B.arr(paid(4000000)),
      2 -> B.uint(1000000),
      7 -> B.bytes(metaHash)
    )
    // body declares an auxiliary data hash without attaching auxiliary data: a static UTXOW check
    // (`validateMetadata`, `Dijkstra/Rules/Utxow.hs:304-318`, cardano-ledger 8261c3ff)
    val built = B.topTx(body, B.witnesses(body, Vector(payer)))
    val tx = ok(DijkstraClosure.deserializeTxForLeios(DijkstraTx.forBlockInclusion(built)))
    val refs = ok(
      EbReferences.decode(
        referencesBytes(
          Vector(
            DijkstraTx.hashAnnotated(tx).bytes -> DijkstraTx.originalBytesSize32(tx).value.toLong
          )
        )
      )
    )
    val eb = EndorserBlock(refs, Vector(tx))
    val utxo = B.utxo(input -> paid(5000000))
    val tip = BigInt(300692)
    val before = holding(utxo).copy[Dijkstra](lastEbAnnouncement = Some(announcementOf(eb, tip)))
    val refused = ok(validatedEb(eb, before, tip, validation = flat.TxEnv.Validation.NonStatic))
    assert(
      refused.left.exists(_.toChain.toVector.exists {
        case EbPredFailure.EbLedgersFailure(
              EbLedgersPredFailure.EbLedgersLedgerFailure(
                DijkstraLedgerPredFailure.DijkstraUtxowFailure(
                  DijkstraUtxowPredFailure.MissingTxMetadata(_)
                )
              )
            ) =>
          true
        case _ => false
      }),
      s"expected MissingTxMetadata under NonStatic context, got: $refused"
    )
    assert(ok(appliedEb(eb, before, tip)).isRight)
  }

  test(
    "EbLedgersPredFailure and EbPredFailure CBOR match cardano-ledger 8261c3ff tags and shapes"
  ) {
    given DecodeAt = DecodeAt(
      flat.DecoderVersion.of(xyz.kd5ujc.scarab.protocol.Era.Dijkstra),
      flat.DecodeField.EbLedgersPredFailure
    )
    def unsupported[A](name: String): A => Encoding = _ => fail(s"unexpected $name encode")
    def rejectSub(
        tag: Int
    ): xyz.kd5ujc.scarab.codec.Node => Either[flat.LedgerDecodeError, Nothing] =
      _ =>
        Left(
          flat.LedgerDecodeError.UnknownTag(flat.DecodeField.DijkstraLedgerPredFailure, BigInt(tag))
        )

    def encLedger(f: LedgerPredFailure[Dijkstra]): Encoding =
      DijkstraLedgerPredFailure.encodeWith(f)(
        unsupported("Utxow"),
        unsupported("Entities"),
        unsupported("Gov"),
        unsupported("SubLedgers")
      )
    def decLedger(
        n: xyz.kd5ujc.scarab.codec.Node
    )(using DecodeAt): Either[flat.LedgerDecodeError, LedgerPredFailure[Dijkstra]] =
      DijkstraLedgerPredFailure.decodeWith[Dijkstra](n)(
        rejectSub(1),
        rejectSub(2),
        rejectSub(3),
        rejectSub(6)
      )
    def encEbLedgers(f: EbLedgersPredFailure[Dijkstra]): Encoding =
      EbLedgersPredFailure.encodeWith(f)(encLedger)
    def decEbLedgers(
        n: xyz.kd5ujc.scarab.codec.Node
    )(using DecodeAt): Either[flat.LedgerDecodeError, EbLedgersPredFailure[Dijkstra]] =
      EbLedgersPredFailure.decodeWith[Dijkstra](n)(decLedger)
    def encEb(f: EbPredFailure[Dijkstra]): Encoding =
      EbPredFailure.encodeWith(f)(encEbLedgers)
    def decEb(
        n: xyz.kd5ujc.scarab.codec.Node
    )(using DecodeAt): Either[flat.LedgerDecodeError, EbPredFailure[Dijkstra]] =
      EbPredFailure.decodeWith[Dijkstra](n)(decEbLedgers)

    val refScriptsFailure = DijkstraLedgerPredFailure.DijkstraTxRefScriptsSizeTooBig[Dijkstra](
      Mismatch[RelLTEQ, Long](10L, 5L)
    )
    val treasuryFailure = DijkstraLedgerPredFailure.DijkstraTreasuryValueMismatch[Dijkstra](
      Mismatch[RelEQ, Coin](Coin(100), Coin(200))
    )
    val h1 = LeiosTxHash.fromBytes(Bytes.fromArray(Array.fill(32)(0xaa.toByte)))
    val h2 = LeiosTxHash.fromBytes(Bytes.fromArray(Array.fill(32)(0xbb.toByte)))
    val ebH1 = EbHash.fromBytes(Bytes.fromArray(Array.fill(32)(0xcc.toByte)))
    val ebH2 = EbHash.fromBytes(Bytes.fromArray(Array.fill(32)(0xdd.toByte)))
    val ix = TxIx.txIxFromIntegral(7).getOrElse(fail("bad ix"))

    // Nested DijkstraLedgerPredFailure goldens (`Dijkstra/Rules/Ledger.hs:252-278`, cardano-ledger 8261c3ff)
    val nestedCases: Vector[(EbLedgersPredFailure[Dijkstra], String)] = Vector(
      (
        EbLedgersPredFailure.EbLedgersLedgerFailure[Dijkstra](refScriptsFailure),
        "82008205820a05"
      ),
      (
        EbLedgersPredFailure.EbLedgersLedgerFailure[Dijkstra](treasuryFailure),
        "8200820482186418c8"
      )
    )
    nestedCases.foreach { (failure, expectedHex) =>
      val encoded = encEbLedgers(failure).bytes
      assertEquals(encoded.hex, expectedHex)
      val node = ok(xyz.kd5ujc.scarab.codec.Cbor.decode(encoded))
      assertEquals(decEbLedgers(node), Right(failure))
      val wrapped: EbPredFailure[Dijkstra] = EbPredFailure.EbLedgersFailure(failure)
      val wrappedBytes = encEb(wrapped).bytes
      assertEquals(wrappedBytes.hex, "8200" + expectedHex)
      assertEquals(decEb(ok(xyz.kd5ujc.scarab.codec.Cbor.decode(wrappedBytes))), Right(wrapped))
    }

    // Concrete production codecs for EBLEDGERS tags 1..6 (`NonLedger`) needing no nested ledger codec
    val ownEbLedgersCases: Vector[(Int, EbLedgersPredFailure.NonLedger[Dijkstra], String)] = Vector(
      (
        1,
        EbLedgersPredFailure.EbLedgersEbTxsSizeTooBig[Dijkstra](Mismatch(w32(100L), w32(50L))),
        "82018218641832"
      ),
      (
        2,
        EbLedgersPredFailure.EbLedgersEbExUnitsTooBig[Dijkstra](
          Mismatch(
            xyz.kd5ujc.scarab.plutus.ExUnits(BigInt(10), BigInt(20)),
            xyz.kd5ujc.scarab.plutus.ExUnits(BigInt(5), BigInt(15))
          )
        ),
        "820282820a1482050f"
      ),
      (
        3,
        EbLedgersPredFailure.EbLedgersEbRefScriptsSizeTooBig[Dijkstra](Mismatch(12L, 8L)),
        "8203820c08"
      ),
      (
        4,
        EbLedgersPredFailure.EbLedgersEbTxsCountMismatch[Dijkstra](Mismatch(5L, 4L)),
        "8204820504"
      ),
      (
        5,
        EbLedgersPredFailure.EbLedgersEbTxHashMismatch[Dijkstra](ix, Mismatch(h1, h2)),
        "82058207825820" + "aa" * 32 + "5820" + "bb" * 32
      ),
      (
        6,
        EbLedgersPredFailure
          .EbLedgersEbTxSizeMismatch[Dijkstra](ix, Mismatch(w32(200L), w32(201L))),
        "820682078218c818c9"
      )
    )
    ownEbLedgersCases.foreach { (tag, failure, expectedHex) =>
      val encoded = EncCBOR[EbLedgersPredFailure.NonLedger[Dijkstra]].encCBOR(failure).bytes
      assertEquals(encoded.hex, expectedHex, s"tag $tag")
      assertEquals(encEbLedgers(failure).bytes, encoded, s"encodeWith tag $tag")
      val node = ok(xyz.kd5ujc.scarab.codec.Cbor.decode(encoded))
      assertEquals(
        DecCBOR[EbLedgersPredFailure.NonLedger[Dijkstra]].decCBOR(node),
        Right(failure),
        s"NonLedger roundtrip tag $tag"
      )
      assertEquals(decEbLedgers(node), Right(failure), s"decodeWith roundtrip tag $tag")
      val wrapped: EbPredFailure[Dijkstra] = EbPredFailure.EbLedgersFailure(failure)
      val wrappedBytes = encEb(wrapped).bytes
      val wrappedNode = ok(xyz.kd5ujc.scarab.codec.Cbor.decode(wrappedBytes))
      assertEquals(decEb(wrappedNode), Right(wrapped), s"EB wrap tag $tag")
    }

    // Concrete production codecs for EB tags 1..6 (`NonLedgers`)
    val ownEbCases: Vector[(Int, EbPredFailure.NonLedgers[Dijkstra], String)] = Vector(
      (1, EbPredFailure.EbWasNotAnnouncedInEB[Dijkstra](ebH1), "82015820" + "cc" * 32),
      (
        2,
        EbPredFailure.EbReferencesSizeTooBigInEB[Dijkstra](Mismatch(100L, 50L)),
        "82028218641832"
      ),
      (
        3,
        EbPredFailure.EbAnnouncementSlotMismatchInEB[Dijkstra](
          Mismatch(SlotNo.fromUnsigned(10L), SlotNo.fromUnsigned(11L))
        ),
        "8203820a0b"
      ),
      (
        4,
        EbPredFailure.EbAnnouncementHashMismatchInEB[Dijkstra](Mismatch(ebH1, ebH2)),
        "8204825820" + "cc" * 32 + "5820" + "dd" * 32
      ),
      (5, EbPredFailure.EbAnnouncementSizeMismatchInEB[Dijkstra](Mismatch(12L, 14L)), "8205820c0e"),
      (6, EbPredFailure.EbAlreadyAppliedInEB[Dijkstra](ebH2), "82065820" + "dd" * 32)
    )
    ownEbCases.foreach { (tag, failure, expectedHex) =>
      val encoded = EncCBOR[EbPredFailure.NonLedgers[Dijkstra]].encCBOR(failure).bytes
      assertEquals(encoded.hex, expectedHex, s"EB tag $tag")
      assertEquals(encEb(failure).bytes, encoded, s"EB encodeWith tag $tag")
      val node = ok(xyz.kd5ujc.scarab.codec.Cbor.decode(encoded))
      assertEquals(
        DecCBOR[EbPredFailure.NonLedgers[Dijkstra]].decCBOR(node),
        Right(failure),
        s"EB NonLedgers roundtrip tag $tag"
      )
      assertEquals(decEb(node), Right(failure), s"EB decodeWith roundtrip tag $tag")
    }

    // EbTxsCountMismatch / EbTxHashMismatch / EbTxSizeMismatch standalone record encodings
    val countMismatchBytes = EbLedgersPredFailure.encodeTxsCountMismatch(Mismatch(5L, 4L)).bytes
    assertEquals(countMismatchBytes.hex, "820504")
    assertEquals(
      EbLedgersPredFailure.decodeTxsCountMismatch(
        ok(xyz.kd5ujc.scarab.codec.Cbor.decode(countMismatchBytes))
      ),
      Right(Mismatch[RelEQ, Long](5L, 4L))
    )
    val hashMismatchBytes = EbLedgersPredFailure.encodeTxHashMismatch(ix, Mismatch(h1, h2)).bytes
    assertEquals(hashMismatchBytes.hex, "8207825820" + "aa" * 32 + "5820" + "bb" * 32)
    assertEquals(
      EbLedgersPredFailure.decodeTxHashMismatch(
        ok(xyz.kd5ujc.scarab.codec.Cbor.decode(hashMismatchBytes))
      ),
      Right((ix, Mismatch[RelEQ, LeiosTxHash](h1, h2)))
    )
    val sizeMismatchBytes =
      EbLedgersPredFailure.encodeTxSizeMismatch(ix, Mismatch(w32(200L), w32(201L))).bytes
    assertEquals(sizeMismatchBytes.hex, "82078218c818c9")
    assertEquals(
      EbLedgersPredFailure.decodeTxSizeMismatch(
        ok(xyz.kd5ujc.scarab.codec.Cbor.decode(sizeMismatchBytes))
      ),
      Right((ix, Mismatch[RelEQ, flat.Unsigned[flat.Unsigned.Width.W32]](w32(200L), w32(201L))))
    )

    // `RecD Mismatch` refuses an indefinite-length inner array (`BaseTypes.hs:868-873`,
    // `Decoding/Coders.hs:478-502`, cardano-ledger 8261c3ff), while `decodeRecordNamed` and
    // `Summands` accept indefinite-length outer arrays around a definite inner `Mismatch`
    val indefInnerCount = ok(xyz.kd5ujc.scarab.codec.Cbor.decode(ok(Bytes.fromHex("82049f0504ff"))))
    assert(DecCBOR[EbLedgersPredFailure.NonLedger[Dijkstra]].decCBOR(indefInnerCount).isLeft)
    val indefInnerEb = ok(xyz.kd5ujc.scarab.codec.Cbor.decode(ok(Bytes.fromHex("82059f0c0eff"))))
    assert(DecCBOR[EbPredFailure.NonLedgers[Dijkstra]].decCBOR(indefInnerEb).isLeft)
    val indefInnerLedger =
      ok(xyz.kd5ujc.scarab.codec.Cbor.decode(ok(Bytes.fromHex("820082059f0a05ff"))))
    assert(decEbLedgers(indefInnerLedger).isLeft)
    val indefOuterDefInner = ok(
      xyz.kd5ujc.scarab.codec.Cbor.decode(
        ok(Bytes.fromHex("9f059f07825820" + "aa" * 32 + "5820" + "bb" * 32 + "ffff"))
      )
    )
    val expectedIndefOuter: EbLedgersPredFailure.NonLedger[Dijkstra] =
      EbLedgersPredFailure.EbLedgersEbTxHashMismatch[Dijkstra](ix, Mismatch(h1, h2))
    assertEquals(
      DecCBOR[EbLedgersPredFailure.NonLedger[Dijkstra]].decCBOR(indefOuterDefInner),
      Right(expectedIndefOuter)
    )

    // Pinned hash decoders require definite-length 32-byte strings (`Decoding/DecCBOR.hs:556-562`,
    // `Decoding/Decoder.hs:341-346`, cardano-ledger 8261c3ff): a chunked 32-byte hash is refused
    val chunked32 = "5f50" + "aa" * 16 + "50" + "aa" * 16 + "ff"
    val chunkedTxHash = ok(
      xyz.kd5ujc.scarab.codec.Cbor.decode(
        ok(Bytes.fromHex("8205820782" + chunked32 + "5820" + "bb" * 32))
      )
    )
    assert(DecCBOR[EbLedgersPredFailure.NonLedger[Dijkstra]].decCBOR(chunkedTxHash).isLeft)
    val chunkedEbHash =
      ok(xyz.kd5ujc.scarab.codec.Cbor.decode(ok(Bytes.fromHex("8201" + chunked32))))
    assert(DecCBOR[EbPredFailure.NonLedgers[Dijkstra]].decCBOR(chunkedEbHash).isLeft)

    // Invalid tag, wrong arity, out-of-range TxIx, and wrong hash length are refused
    val badTag = ok(xyz.kd5ujc.scarab.codec.Cbor.decode(ok(Bytes.fromHex("820700"))))
    assertEquals(
      decEbLedgers(badTag),
      Left(flat.LedgerDecodeError.UnknownTag(flat.DecodeField.EbLedgersPredFailure, BigInt(7)))
    )
    val badLen = ok(xyz.kd5ujc.scarab.codec.Cbor.decode(ok(Bytes.fromHex("830482050400"))))
    assertEquals(
      decEbLedgers(badLen),
      Left(flat.LedgerDecodeError.ArrayLength(flat.DecodeField.EbLedgersPredFailure, 2, 3))
    )
    val badTxIx =
      ok(xyz.kd5ujc.scarab.codec.Cbor.decode(ok(Bytes.fromHex("8206821a00010000820102"))))
    assert(decEbLedgers(badTxIx).isLeft)
    val badHash = ok(xyz.kd5ujc.scarab.codec.Cbor.decode(ok(Bytes.fromHex("820582008241aa41bb"))))
    assert(decEbLedgers(badHash).isLeft)

    // Detached `RecD Mismatch` encodings (`9f ff <supplied> <expected>`, `BaseTypes.hs:868-873`,
    // `Decoding/Coders.hs:478-502`, cardano-ledger 8261c3ff) decode through `DetachedRecords`
    val detachedEbLedgersCases: Vector[(String, EbLedgersPredFailure.NonLedger[Dijkstra], String)] =
      Vector(
        (
          "tag 1 TxsSizeTooBig",
          EbLedgersPredFailure.EbLedgersEbTxsSizeTooBig[Dijkstra](Mismatch(w32(100L), w32(50L))),
          "82019fff18641832"
        ),
        (
          "tag 2 ExUnitsTooBig",
          EbLedgersPredFailure.EbLedgersEbExUnitsTooBig[Dijkstra](
            Mismatch(
              xyz.kd5ujc.scarab.plutus.ExUnits(BigInt(10), BigInt(20)),
              xyz.kd5ujc.scarab.plutus.ExUnits(BigInt(5), BigInt(15))
            )
          ),
          "82029fff820a1482050f"
        ),
        (
          "tag 3 RefScriptsSizeTooBig",
          EbLedgersPredFailure.EbLedgersEbRefScriptsSizeTooBig[Dijkstra](Mismatch(12L, 8L)),
          "82039fff0c08"
        ),
        (
          "tag 4 TxsCountMismatch (definite outer)",
          EbLedgersPredFailure.EbLedgersEbTxsCountMismatch[Dijkstra](Mismatch(5L, 4L)),
          "82049fff0504"
        ),
        (
          "tag 4 TxsCountMismatch (indefinite outer)",
          EbLedgersPredFailure.EbLedgersEbTxsCountMismatch[Dijkstra](Mismatch(5L, 4L)),
          "9f049fff0504ff"
        ),
        (
          "tag 5 TxHashMismatch",
          EbLedgersPredFailure.EbLedgersEbTxHashMismatch[Dijkstra](ix, Mismatch(h1, h2)),
          "820582079fff5820" + "aa" * 32 + "5820" + "bb" * 32
        ),
        (
          "tag 6 TxSizeMismatch (indefinite outer)",
          EbLedgersPredFailure
            .EbLedgersEbTxSizeMismatch[Dijkstra](ix, Mismatch(w32(200L), w32(201L))),
          "9f069f079fff18c818c9ffff"
        )
      )
    detachedEbLedgersCases.foreach { (label, expected, rawHex) =>
      assertEquals(
        EbLedgersPredFailure.decodeNonLedgerBytes[Dijkstra](ok(Bytes.fromHex(rawHex))),
        Right(expected),
        label
      )
    }

    val detachedEbCases: Vector[(String, EbPredFailure.NonLedgers[Dijkstra], String)] = Vector(
      (
        "EB tag 2 ReferencesSizeTooBig",
        EbPredFailure.EbReferencesSizeTooBigInEB[Dijkstra](Mismatch(100L, 50L)),
        "82029fff18641832"
      ),
      (
        "EB tag 3 AnnouncementSlotMismatch",
        EbPredFailure.EbAnnouncementSlotMismatchInEB[Dijkstra](
          Mismatch(SlotNo.fromUnsigned(10L), SlotNo.fromUnsigned(11L))
        ),
        "82039fff0a0b"
      ),
      (
        "EB tag 4 AnnouncementHashMismatch",
        EbPredFailure.EbAnnouncementHashMismatchInEB[Dijkstra](Mismatch(ebH1, ebH2)),
        "82049fff5820" + "cc" * 32 + "5820" + "dd" * 32
      ),
      (
        "EB tag 5 AnnouncementSizeMismatch",
        EbPredFailure.EbAnnouncementSizeMismatchInEB[Dijkstra](Mismatch(12L, 14L)),
        "82059fff0c0e"
      )
    )
    detachedEbCases.foreach { (label, expected, rawHex) =>
      assertEquals(
        EbPredFailure.decodeNonLedgersBytes[Dijkstra](ok(Bytes.fromHex(rawHex))),
        Right(expected),
        label
      )
    }

    // Detached Mismatch inside nested EB -> EBLEDGERS -> LEDGER (tags 4 and 5)
    assertEquals(
      DijkstraLedgerPredFailure.decodeBytesWith[Dijkstra](ok(Bytes.fromHex("82049fff186418c8")))(
        rejectSub(1),
        rejectSub(2),
        rejectSub(3),
        rejectSub(6)
      ),
      Right(treasuryFailure)
    )
    assertEquals(
      EbPredFailure.decodeBytesWith[Dijkstra](ok(Bytes.fromHex("8200820082059fff0a05")))(
        decEbLedgers
      ),
      Right(
        EbPredFailure.EbLedgersFailure[Dijkstra](
          EbLedgersPredFailure.EbLedgersLedgerFailure[Dijkstra](refScriptsFailure)
        )
      )
    )
    assertEquals(
      EbPredFailure.decodeBytesWith[Dijkstra](ok(Bytes.fromHex("8200820082049fff186418c8")))(
        decEbLedgers
      ),
      Right(
        EbPredFailure.EbLedgersFailure[Dijkstra](
          EbLedgersPredFailure.EbLedgersLedgerFailure[Dijkstra](treasuryFailure)
        )
      )
    )

    // Non-empty indefinite Mismatch (`9f 05 04 ff`) is still refused through the byte-level decoders
    assert(
      EbLedgersPredFailure.decodeNonLedgerBytes[Dijkstra](ok(Bytes.fromHex("82049f0504ff"))).isLeft
    )
    assert(EbPredFailure.decodeNonLedgersBytes[Dijkstra](ok(Bytes.fromHex("82059f0c0eff"))).isLeft)
    assert(
      EbPredFailure
        .decodeBytesWith[Dijkstra](ok(Bytes.fromHex("8200820082059f0a05ff")))(decEbLedgers)
        .isLeft
    )
  }
