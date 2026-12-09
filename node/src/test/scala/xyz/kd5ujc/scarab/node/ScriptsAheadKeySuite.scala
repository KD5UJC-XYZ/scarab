// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node

import cats.Id
import java.util.concurrent.atomic.AtomicInteger
import munit.ScalaCheckSuite
import org.scalacheck.Gen
import org.scalacheck.Prop.*
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.ledger.{
  Phase2,
  PosixClock,
  PreparedBlockFixture,
  ProtocolParams,
  TestLedger,
  TxIn,
  TxOut
}
import xyz.kd5ujc.scarab.ledger.era.{
  AlonzoEraPParams,
  AlonzoStAnnTx,
  ContextInputs,
  ContextsAhead,
  CostModels,
  EraBlockBody,
  EraTx,
  Identity,
  KeptContexts,
  PParams,
  PlutusWithContext,
  PreConwayPool,
  TxLevel,
  UTxOs,
  Version
}
import xyz.kd5ujc.scarab.ledger.era.babbage.{BabbagePParams, BabbageTx}
import xyz.kd5ujc.scarab.ledger.era.conway.{ConwayImp, ConwayScriptedBlocks, ConwayUTxO}
import xyz.kd5ujc.scarab.ledger.state.{Babbage, Conway, ShelleyBasedEra}
import xyz.kd5ujc.scarab.plutus.{ExUnits, ScriptEvaluator}
import xyz.kd5ujc.scarab.protocol.StateLayout

/** The collections of scripts made ahead of the rules and the rules' taking of them (#1499): a kept
  * collection is taken only where it is the collection the rules would make, by construction, so
  * whatever is kept, what the rules get is their own collection. For both Babbage's and Conway's
  * contexts the key is everything the collection reads: the version, the outputs, the transaction,
  * the scripts used as resolved and the cost models, and the clock's answers to the slots it asks
  * for. Each part changed alone is not taken, and properties check that for any changes the rules
  * get their own collection. (The flat rules' own collections, `Phase2.Kept`, went with the flat
  * rules, #85.)
  */
class ScriptsAheadKeySuite extends ScalaCheckSuite:
  import ScriptsAheadSuite.{block, counting}

  // ---- Babbage's contexts (major 8, Plutus V2 spending) ------------------------------------

  private final case class BabbageSpec(
      tx: TestLedger.BuiltTx,
      outputs: Map[TxIn, TxOut],
      pp: ProtocolParams
  ):
    def inputs: ContextInputs[Babbage] =
      val decoded = BabbageTx
        .decode(PreConwayPool.parts(tx, Vector.empty), StateLayout.Node11_1)
        .fold(e => fail(s"Babbage tx not decoded: $e"), identity)
      val params = PParams[Babbage](
        BabbagePParams.fromStored(pp).getOrElse(fail("Babbage params not read"))
      )
      val utxo = UTxOs.fromStored[Babbage](outputs).getOrElse(fail("Babbage outputs not read"))
      AlonzoStAnnTx.resolve[Babbage](params, utxo, Map.empty, decoded).inputs

  private val babbageTx = PreparedBlockFixture.bounded(0)
  private val babbageClock =
    PosixClock.total(TestLedger.globals.systemStart, TestLedger.globals.geometry)
  private val babbagePosix: Phase2.Posix = slot => babbageClock.posix(slot)
  private val babbageFound: Map[TxIn, TxOut] =
    (babbageTx.body.inputs ++ babbageTx.body.referenceInputs)
      .map(in => in -> ScriptsAheadSuite.tipOutputs(in).getOrElse(fail(s"no output for $in")))
      .toMap
  private val babbageSpentIn = babbageTx.body.inputs.head
  private val babbageBase = BabbageSpec(babbageTx, babbageFound, PreparedBlockFixture.params)
  private val babbageBaseInputs = babbageBase.inputs
  private val babbageBaseRequests =
    babbageBaseInputs.collect(babbagePosix).map(_.map(PlutusWithContext.evalRequest))

  private val babbageChanges: Vector[(String, BabbageSpec => BabbageSpec, Phase2.Posix)] =
    Vector(
      (
        "transaction",
        s => s.copy(tx = s.tx.copy(body = s.tx.body.copy(fee = s.tx.body.fee + 1))),
        babbagePosix
      ),
      (
        "redeemer",
        s =>
          s.copy(tx =
            s.tx.copy(witnesses =
              s.tx.witnesses
                .copy(redeemers = s.tx.witnesses.redeemers.map(_.copy(data = Bytes(Vector(1)))))
            )
          ),
        babbagePosix
      ),
      ("protocol version", s => s.copy(pp = s.pp.copy(protocolMajor = 7)), babbagePosix),
      (
        "cost models",
        s =>
          s.copy(pp =
            s.pp.copy(costModels =
              s.pp.costModels.map((k, v) =>
                k -> v.updated(0, v.headOption.getOrElse(BigInt(0)) + 1)
              )
            )
          ),
        babbagePosix
      ),
      (
        "scripts",
        s => s.copy(tx = s.tx.copy(witnesses = s.tx.witnesses.copy(scripts = Vector.empty))),
        babbagePosix
      ),
      (
        "spent output",
        s =>
          s.copy(outputs =
            s.outputs.updatedWith(babbageSpentIn)(
              _.map(out => out.copy(value = out.value.copy(coin = out.value.coin + 1)))
            )
          ),
        babbagePosix
      ),
      (
        "reference outputs",
        s => s.copy(outputs = s.outputs.updated(TxIn(block(9), 0), babbageFound(babbageSpentIn))),
        babbagePosix
      ),
      ("era history", identity, slot => babbageClock.posix(slot).map(_ + 1000))
    )

  /** Whether `got` holds the exact `EvalRequest` objects kept in `kept` (per-request identity, so a
    * copied list carrying the kept requests still counts as reuse).
    */
  private def reusedRequests[E <: xyz.kd5ujc.scarab.ledger.state.EraTag](
      kept: KeptContexts[E],
      got: Either[?, List[PlutusWithContext]]
  ): Boolean =
    got.toOption.exists(rs =>
      rs.sizeIs == kept.scripts.size &&
        rs.zip(kept.scripts)
          .forall((a, b) => PlutusWithContext.evalRequest(a) eq PlutusWithContext.evalRequest(b))
    )

  private def babbageHolding: (KeptContexts[Babbage], ContextsAhead[Babbage], AtomicInteger) =
    val kept =
      KeptContexts
        .of(babbageBaseInputs, babbagePosix)
        .getOrElse(fail("Babbage V2 fixture did not collect"))
    val looked = new AtomicInteger()
    val ahead = new ContextsAhead[Babbage]:
      def contexts(inputs: ContextInputs[Babbage]): Option[KeptContexts[Babbage]] =
        val _ = looked.incrementAndGet()
        Some(kept)
    (kept, ahead, looked)

  test(
    "Babbage: kept contexts are taken for their own inputs and clock, their requests themselves"
  ) {
    val (kept, ahead, looked) = babbageHolding
    assertEquals(kept.asked.map(_._1), Vector(BigInt(5000)))
    val again = babbageBase.inputs
    val got = ContextInputs.collected(again, babbagePosix, ahead)
    assertEquals(got.map(_.map(PlutusWithContext.evalRequest)), babbageBaseRequests)
    assert(looked.get > 0, "ahead.contexts was not consulted")
    assert(reusedRequests(kept, got))
  }

  babbageChanges.foreach { (part, change, clocked) =>
    test(s"Babbage: kept contexts are not taken where $part differs") {
      val (kept, ahead, looked) = babbageHolding
      val other = change(babbageBase).inputs
      val got = ContextInputs.collected(other, clocked, ahead)
      val gotRequests = got.map(_.map(PlutusWithContext.evalRequest))
      val freshRequests = other.collect(clocked).map(_.map(PlutusWithContext.evalRequest))
      assertEquals(gotRequests, freshRequests)
      // removing the script witness resolves no Plutus scripts (empty-collection coverage:
      // `ContextInputs.collected` short-circuits before calling `ahead.contexts`)
      if part == "scripts" then assertEquals(freshRequests, Right(Nil))
      else
        assert(looked.get > 0, s"$part did not consult ahead.contexts")
        assert(freshRequests.toOption.exists(_.nonEmpty), s"$part produced no request")
      // this transaction has no reference input, so an extra output in the UTxO map is compared
      // by the key without altering the collected request
      if part != "reference outputs" then
        assertNotEquals(gotRequests, babbageBaseRequests, s"$part did not alter the request")
      assert(!reusedRequests(kept, got), s"taken for another $part")
    }
  }

  test(
    "Babbage: a clock that answers otherwise only for slots the collection does not ask: taken"
  ) {
    val (kept, ahead, looked) = babbageHolding
    val apart: Phase2.Posix = slot =>
      if slot == BigInt(5000) then babbageClock.posix(slot)
      else babbageClock.posix(slot).map(_ + 1)
    val got = ContextInputs.collected(babbageBaseInputs, apart, ahead)
    assertEquals(
      got.map(_.map(PlutusWithContext.evalRequest)),
      babbageBaseInputs.collect(apart).map(_.map(PlutusWithContext.evalRequest))
    )
    assert(looked.get > 0, "ahead.contexts was not consulted")
    assert(reusedRequests(kept, got))
  }

  property("whatever Babbage contexts are kept, the rules get the collection of their own inputs") {
    val (kept, ahead, _) = babbageHolding
    forAll(Gen.someOf(babbageChanges.indices)) { picked =>
      val chosen = picked.toVector.sorted.map(babbageChanges(_))
      val other = chosen.foldLeft(babbageBase)((s, c) => c._2(s)).inputs
      val clocked = chosen.find(_._1 == "era history").fold(babbagePosix)(_._3)
      val got = ContextInputs.collected(other, clocked, ahead)
      val taken = reusedRequests(kept, got)
      (got.map(_.map(PlutusWithContext.evalRequest)) ==
        other.collect(clocked).map(_.map(PlutusWithContext.evalRequest))) :|
        "the rules' own collection" &&
        (taken == chosen.isEmpty) :| "taken only where nothing changed"
    }
  }

  // ---- Conway's contexts -------------------------------------------------------------------

  private given EraTx.conway.bodyOf.Level[TxLevel.Top] = EraTx.conway.bodyOf.top

  test("a Conway block's contexts and scripts made ahead are found, to the same result") {
    // each transaction spends an input and takes a collateral input of its own
    val scripted = ConwayScriptedBlocks.honest(3, 20)
    val txs = EraBlockBody.conway.txSeqBlockBody(ConwayImp.decoded(scripted.raw).blockBody)
    val stored = scripted.state.utxo.utxo.utxo
    val underlying: ScriptEvaluator[Id] = xyz.kd5ujc.scarab.plutus.ScarabEvaluator.pure
    val results = ScriptsAhead.Results.create(ScriptsAhead.Bounds)
    // collected as the speculator collects them, from the stored outputs it reads
    val collections = txs.map(e =>
      ScriptsAheadEras
        .eraCollection[Conway](ConwayScriptedBlocks.params, ConwayImp.slotToPosix, e, stored.get)
        .getOrElse(fail("not collected"))
    )
    assertEquals(results.collected(block(1), collections), 3)
    collections
      .flatMap(_.requests)
      .foreach(r => assert(results.put(block(1), r, underlying.evaluate(r))))
    val calls = new AtomicInteger()
    val ahead = ConwayImp
      .programAhead(scripted.raw, scripted.state, ConwayScriptedBlocks.params)(
        results.evaluator(counting(underlying, calls)),
        None,
        results.ahead.conway
      )
      .serial
    val base = scripted.program(underlying).serial
    assertEquals(ahead.toString, base.toString)
    assertEquals(calls.get, 0)
    assertEquals(results.collectionCounts, ScriptsAhead.Collections(3, 0, 3, 3))
    assertEquals(results.counts, ScriptsAhead.Counts(3, 0, 0))
  }

  /** The first transaction of `scripted` 's block, its outputs read from its state, and what its
    * contexts are collected from on `outputs` (its own by default).
    */
  private final case class Read(scripted: ConwayScriptedBlocks.Scripted):
    val tx = EraBlockBody.conway.txSeqBlockBody(ConwayImp.decoded(scripted.raw).blockBody).head
    private val t = EraTx.conway
    val found: Map[TxIn, xyz.kd5ujc.scarab.ledger.TxOut] =
      val stored = scripted.state.utxo.utxo.utxo
      t.bodyOf
        .allInputs(t.body[TxLevel.Top](tx))
        .iterator
        .flatMap(in => stored.get(in).map(in -> _))
        .toMap
    def inputs(
        outputs: Map[TxIn, xyz.kd5ujc.scarab.ledger.TxOut] = found,
        pp: PParams[Conway] = ConwayScriptedBlocks.params
    ) =
      AlonzoStAnnTx
        .resolve[Conway](
          pp,
          ConwayUTxO.fromStored(outputs).getOrElse(fail("outputs not read")),
          Map.empty,
          tx
        )
        .inputs

  test("Conway's contexts kept are not taken for other outputs, transaction or clock answers") {
    val script = xyz.kd5ujc.scarab.ledger.era.PlutusLoop.script(20)
    val units = ConwayScriptedBlocks.spent(script)
    val own = Read(ConwayScriptedBlocks.declaring(1, script, units, ttl = Some(5000)))
    val kept = KeptContexts.of(own.inputs(), ConwayImp.slotToPosix).getOrElse(fail("not collected"))
    // its validity interval ends at slot 5,000: the contexts ask the clock there
    assertEquals(kept.asked.map(_._1), Vector(BigInt(5000)))
    assert(kept.answers(own.inputs(), ConwayImp.slotToPosix), "its own inputs")
    val (in0, out0) = own.found.head
    val moved = own.inputs(
      own.found.updated(in0, out0.copy(value = out0.value.copy(coin = out0.value.coin + 1)))
    )
    assert(!kept.answers(moved, ConwayImp.slotToPosix), "another output taken")
    // the same script spending the same outputs, its redeemer declaring other units
    val other =
      Read(ConwayScriptedBlocks.declaring(1, script, units + ExUnits(1, 1), ttl = Some(5000)))
    assert(!kept.answers(other.inputs(), ConwayImp.slotToPosix), "another transaction taken")
    // the parameters' protocol version and cost models, each changed alone
    val p = summon[AlonzoEraPParams[Conway]]
    val params = ConwayScriptedBlocks.params
    val version = p.ppProtocolVersionL.modify(v =>
      v.copy(pvMajor = if v.pvMajor == Version.lit(10) then Version.lit(11) else Version.lit(10))
    )(params)
    assert(!kept.answers(own.inputs(pp = version), ConwayImp.slotToPosix), "another version taken")
    val costs =
      PParams.lensHKD[Conway].andThen(p.hkdCostModelsL[Identity]).replace(CostModels.empty)(params)
    assert(!kept.answers(own.inputs(pp = costs), ConwayImp.slotToPosix), "other cost models taken")
    val shifted: Phase2.Posix = s => ConwayImp.slotToPosix(s).map(_ + 1)
    assert(!kept.answers(own.inputs(), shifted), "another clock's answer taken")
    assertNotEquals(
      own.inputs().collect(shifted).map(_.map(PlutusWithContext.evalRequest)),
      own.inputs().collect(ConwayImp.slotToPosix).map(_.map(PlutusWithContext.evalRequest))
    )
    // answers only for the slot it asked are compared
    val apart: Phase2.Posix = s =>
      if s == BigInt(5000) then ConwayImp.slotToPosix(s) else ConwayImp.slotToPosix(s).map(_ + 1)
    assert(kept.answers(own.inputs(), apart))
  }

  property(
    "whatever Conway's contexts are kept, the rules get the collection of their own inputs"
  ) {
    val script = xyz.kd5ujc.scarab.ledger.era.PlutusLoop.script(20)
    val units = ConwayScriptedBlocks.spent(script)
    val own = Read(ConwayScriptedBlocks.declaring(1, script, units, ttl = Some(5000)))
    val other =
      Read(ConwayScriptedBlocks.declaring(1, script, units + ExUnits(1, 1), ttl = Some(5000)))
    val kept = KeptContexts.of(own.inputs(), ConwayImp.slotToPosix).getOrElse(fail("not collected"))
    // the contexts kept offered to the rules for any transaction: the key is the rules' own
    // comparison (`ContextInputs.collected`)
    val ahead = new xyz.kd5ujc.scarab.ledger.era.ContextsAhead[Conway]:
      def contexts(
          inputs: xyz.kd5ujc.scarab.ledger.era.ContextInputs[Conway]
      ): Option[KeptContexts[Conway]] = Some(kept)
    val (in0, out0) = own.found.head
    val moved =
      own.found.updated(in0, out0.copy(value = out0.value.copy(coin = out0.value.coin + 1)))
    val p = summon[AlonzoEraPParams[Conway]]
    val version: PParams[Conway] => PParams[Conway] = p.ppProtocolVersionL.modify(v =>
      v.copy(pvMajor = if v.pvMajor == Version.lit(10) then Version.lit(11) else Version.lit(10))
    )
    val costs: PParams[Conway] => PParams[Conway] =
      PParams.lensHKD[Conway].andThen(p.hkdCostModelsL[Identity]).replace(CostModels.empty)
    val shifted: Phase2.Posix = s => ConwayImp.slotToPosix(s).map(_ + 1)
    // each part of the key: the outputs, the transaction, the version, the cost models, the clock
    forAll(Gen.someOf(0 to 4)) { picked =>
      val changed = picked.toSet
      val read = if changed(1) then other else own
      val params0 = ConwayScriptedBlocks.params
      val params1 = if changed(2) then version(params0) else params0
      val inputs = read.inputs(
        outputs = if changed(0) then moved else own.found,
        pp = if changed(3) then costs(params1) else params1
      )
      val clocked = if changed(4) then shifted else ConwayImp.slotToPosix
      val got = xyz.kd5ujc.scarab.ledger.era.ContextInputs.collected(inputs, clocked, ahead)
      val taken = got.toOption.exists(_ eq kept.scripts)
      (got.map(_.map(PlutusWithContext.evalRequest)) ==
        inputs.collect(clocked).map(_.map(PlutusWithContext.evalRequest))) :|
        "the rules' own collection" &&
        (taken == changed.isEmpty) :| "taken only where nothing changed"
    }
  }

  test("Conway's contexts kept ask their clock nothing once made, their requests made with them") {
    val calls = new AtomicInteger()
    def counted(clock: Phase2.Posix): Phase2.Posix = slot =>
      val _ = calls.incrementAndGet()
      clock(slot)
    val script = xyz.kd5ujc.scarab.ledger.era.PlutusLoop.script(20)
    val own = Read(
      ConwayScriptedBlocks.declaring(1, script, ConwayScriptedBlocks.spent(script), Some(5000))
    )
    val conway =
      KeptContexts.of(own.inputs(), counted(ConwayImp.slotToPosix)).getOrElse(fail("not collected"))
    val conwayAsked = calls.get
    assertEquals(conwayAsked, conway.asked.size)
    // every request the rules would evaluate, made: the clock is not asked again
    conway.scripts.foreach(pwc => assert(PlutusWithContext.evalRequest(pwc).args.nonEmpty))
    assertEquals(calls.get, conwayAsked)
    // and the request is the one made, each time it is asked for
    conway.scripts.foreach(pwc =>
      assert(PlutusWithContext.evalRequest(pwc) eq PlutusWithContext.evalRequest(pwc))
    )
  }
