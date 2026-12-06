// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node.mempool

import xyz.kd5ujc.scarab.node.mempool.FlatEntries.tx
import xyz.kd5ujc.scarab.node.assertions.Assertions
import cats.effect.IO
import io.circe.parser.parse
import java.nio.file.{Files, Path}
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.crypto.Blake2b
import xyz.kd5ujc.scarab.ledger.*
import xyz.kd5ujc.scarab.ledger.state.{Build, Conway}
import xyz.kd5ujc.scarab.node.forge.BlockBuilder

/** `WhetherToIntervene` of the reference: a transaction from a peer is held with the `is_valid` its
  * scripts call for, one from a local client is judged as it came. The transactions are the four
  * recorded `raw-dst` boundary cases (a script that passes or fails, each claimed valid or invalid;
  * `fixtures/reference/plutus-boundaries`) over a Conway ledger that holds their inputs.
  */
class MempoolInterventionSuite
    extends xyz.kd5ujc.scarab.network.FailsOnUncaught
    with xyz.kd5ujc.scarab.ledger.FlatRulesRecorded:
  protected def recordingName: String = "mempool-intervention.jsonl"
  private given Assertions[IO] = Assertions.noop[IO]
  private given cats.mtl.Raise[IO, StorageError] with
    def functor = cats.Functor[IO]
    def raise[E <: StorageError, A](error: E): IO[A] = IO(fail(error.message))

  private given cats.mtl.Raise[IO, xyz.kd5ujc.scarab.network.NetworkError] with
    def functor = cats.effect.IO.asyncForIO
    def raise[E <: xyz.kd5ujc.scarab.network.NetworkError, A](error: E): IO[A] =
      IO(fail(error.message))

  private val mempoolEnv = TxKit.env

  /** A recorded case, its parts as received and the ledger that holds what it reads. */
  private final case class Case(plutus: PlutusCase, parts: Block.Transaction):
    val ledger: ConwayPoolLedger =
      val funds = plutus.spent ++ plutus.references ++ plutus.collateral
      ConwayPools.of(Build.funded(Build.nes[Conway](5, plutus.params), funds))
    val tipSlot: BigInt = plutus.slot - 1
    def raw(flag: Boolean): Bytes = Tx.envelope(parts.copy(isValid = flag))

    /** `[body, witnesses, auxiliary_data / nil]`, without the flag (#699), definite or not. */
    def unflagged(indefinite: Boolean): Bytes =
      val aux = parts.auxiliaryData.getOrElse(Bytes.fromArray(Array(0xf6.toByte)))
      val items = parts.body ++ parts.witnesses ++ aux
      if indefinite then
        Bytes.fromArray(Array(0x9f.toByte)) ++ items ++ Bytes.fromArray(Array(0xff.toByte))
      else Bytes.fromArray(Array(0x83.toByte)) ++ items
    def pool: MempoolState = MempoolState.empty(Right(ledger), tipSlot, None)

  private def hex(j: io.circe.Json, field: String): Option[Bytes] =
    j.hcursor
      .get[Option[String]](field)
      .fold(e => fail(e.message), identity)
      .map(h => Bytes.fromHex(h).fold(e => fail(e.message), identity))

  private val cases: Map[String, Case] =
    parse(
      Files.readString(
        Path.of("fixtures/reference/plutus-boundaries/transactions/conway-pv10.json")
      )
    )
      .fold(e => fail(e.message), identity)
      .asArray
      .getOrElse(fail("the boundary fixture is not an array"))
      .map { j =>
        val plutus = PlutusCase.fromJson(j)
        val body = hex(j, "body").getOrElse(fail("a case has no body"))
        val witnesses = hex(j, "witnesses").getOrElse(fail("a case has no witnesses"))
        plutus.name -> Case(
          plutus,
          Block.Transaction(body, witnesses, hex(j, "auxiliary"), plutus.tx.isValid)
        )
      }
      .toMap

  private def scenario(name: String): Case = cases.getOrElse(name, fail(s"no case $name"))

  private def admitted(c: Case, flag: Boolean, source: Source): Entry =
    c.pool
      .add(c.raw(flag), mempoolEnv, source)
      .fold(r => fail(s"refused: ${r.message}"), _._2)

  private def admittedAs(c: Case, raw: Bytes, source: Source): Entry =
    c.pool.add(raw, mempoolEnv, source).fold(r => fail(s"refused: ${r.message}"), _._2)

  private def flagByte(raw: Bytes): Option[Byte] = raw.lift(raw.size - 2)

  /** The refusal of a flag its scripts contradict, UTXOS's `ValidationTagMismatch` of the flag
    * `flag` alone: an earlier era's, in the flat form, or Conway's.
    */
  /** Babbage's single UTXOS `ValidationTagMismatch` claiming `flag`, under Babbage's UTXOW's own
    * UTXO failure, of an era refusal before Conway.
    */
  private def earlierTagMismatch[E <: xyz.kd5ujc.scarab.ledger.state.EraTag](
      refusal: EarlierRefusal[E],
      flag: Boolean
  ): Boolean =
    import era.rules.*
    def utxos(u: AlonzoUtxoPredFailure[xyz.kd5ujc.scarab.ledger.state.Babbage]): Boolean =
      u match
        case AlonzoUtxoPredFailure.UtxosFailure(
              AlonzoUtxosPredFailure.ValidationTagMismatch(claimed, _)
            ) =>
          claimed == era.IsPhase2Valid.of(flag)
        case _ => false
    def babbage(f: ShelleyLedgerPredFailure[xyz.kd5ujc.scarab.ledger.state.Babbage]): Boolean =
      f match
        case ShelleyLedgerPredFailure.UtxowFailure(w) =>
          babbageUtxow(w)
        case _ => false
    def babbageUtxow(
        w: BabbageUtxowPredFailure[xyz.kd5ujc.scarab.ledger.state.Babbage]
    ): Boolean =
      w match
        case BabbageUtxowPredFailure.UtxoFailure(u) => babbageUtxo(u)
        case _                                      => false
    def babbageUtxo(u: BabbageUtxoPredFailure[xyz.kd5ujc.scarab.ledger.state.Babbage]): Boolean =
      u match
        case BabbageUtxoPredFailure.AlonzoInBabbageUtxoPredFailure(a) => utxos(a)
        case _                                                        => false
    refusal.era match
      case LedgerMempoolEra.SBabbage => babbage(refusal.failures.head)
      case _                         => false

  private def tagMismatch(flag: Boolean): PartialFunction[Any, Boolean] =
    case Left(
          Rejection.Ledger(
            LedgerFailure.Rejected.Single(
              _,
              PredicateFailure.Utxow(
                UtxowFailure.Utxo(UtxoFailure.Utxos(UtxosFailure.ValidationTagMismatch(`flag`, _)))
              )
            )
          )
        ) =>
      true
    case Left(Rejection.EarlierRefused(_, refusal)) if refusal.failures.length == 1 =>
      earlierTagMismatch(refusal, flag)
    case Left(Rejection.ConwayRefused(_, failures)) if failures.length == 1 =>
      failures.head match
        case era.rules.ConwayLedgerPredFailure.ConwayUtxowFailure(
              era.rules.ConwayUtxowPredFailure.UtxoFailure(
                era.rules.ConwayUtxoPredFailure.UtxosFailure(
                  era.rules.ConwayUtxosPredFailure.ValidationTagMismatch(claimed, _)
                )
              )
            ) =>
          claimed == era.IsPhase2Valid.of(flag)
        case _ => false

  private val failing = scenario("raw-dst-fail-valid-true")
  private val passing = scenario("raw-dst-pass-valid-false")

  test(
    "a remote transaction claiming valid whose script fails is held as invalid, flag byte only"
  ) {
    val received = failing.raw(true)
    val entry = admitted(failing, true, Source.Remote)
    assert(!entry.tx.isValid, "the held transaction must carry is_valid = false")
    assertEquals(flagByte(entry.raw), Some(0xf4.toByte))
    assertEquals(entry.raw, failing.raw(false))
    assertEquals(entry.raw.size, received.size)
    val differing = (0 until received.size).filter(i => received.lift(i) != entry.raw.lift(i))
    assertEquals(differing, Vector(received.size - 2))
    assertEquals(entry.id, Blake2b.hash256.hash(failing.parts.body))
    assertEquals(entry.size, received.size)
  }

  test("a remote transaction claiming invalid whose scripts pass is held as valid") {
    val entry = admitted(passing, false, Source.Remote)
    assert(entry.tx.isValid, "the held transaction must carry is_valid = true")
    assertEquals(entry.raw, passing.raw(true))
    assertEquals(entry.id, Blake2b.hash256.hash(passing.parts.body))
  }

  test("a remote transaction whose flag agrees with its scripts is held as received") {
    val ok = scenario("raw-dst-pass-valid-true")
    val bad = scenario("raw-dst-fail-valid-false")
    assertEquals(admitted(ok, true, Source.Remote).raw, ok.raw(true))
    assertEquals(admitted(bad, false, Source.Remote).raw, bad.raw(false))
    assert(!admitted(bad, false, Source.Remote).tx.isValid)
  }

  test("a local transaction with a wrong flag is refused as before") {
    val wrongTrue = failing.pool.add(failing.raw(true), mempoolEnv, Source.Local)
    val wrongFalse = passing.pool.add(passing.raw(false), mempoolEnv, Source.Local)
    assert(tagMismatch(true).applyOrElse(wrongTrue, _ => false), wrongTrue.toString)
    assert(tagMismatch(false).applyOrElse(wrongFalse, _ => false), wrongFalse.toString)
  }

  test(
    "a transaction without its flag is held as valid and relayed with it, as the reference does"
  ) {
    // `decodeRecordNamed "AlonzoTx"` reads a third item that is not a boolean as the auxiliary
    // data of a valid transaction (`Alonzo/Tx.hs:532-553`, cardano-ledger f649f975); the node
    // relays the transaction it holds, `toCBORForMempoolSubmission`: four items, the flag written
    // (#699)
    val ok = scenario("raw-dst-pass-valid-true")
    for indefinite <- List(false, true) do
      val received = ok.unflagged(indefinite)
      val entry = ok.pool
        .add(received, mempoolEnv, Source.Local)
        .fold(r => fail(s"refused: ${r.message}"), _._2)
      assert(entry.tx.isValid)
      assertEquals(entry.id, Blake2b.hash256.hash(ok.parts.body))
      assertEquals(entry.raw, ok.raw(true))
      assertEquals(entry.size, received.size + (if indefinite then 0 else 1))
      val piece = BlockBuilder.piece(entry.conwayAdmitted)
      assertEquals(
        (piece.body, piece.witnesses, piece.aux, piece.valid),
        (ok.parts.body, ok.parts.witnesses, ok.parts.auxiliaryData, true)
      )
  }

  test(
    "a transaction without its flag whose script fails: a peer's is held invalid, a client's refused"
  ) {
    val entry = admittedAs(failing, failing.unflagged(false), Source.Remote)
    assert(!entry.tx.isValid)
    assertEquals(entry.raw, failing.raw(false))
    val local = failing.pool.add(failing.unflagged(false), mempoolEnv, Source.Local)
    assert(tagMismatch(true).applyOrElse(local, _ => false), local.toString)
  }

  test("a transaction in an indefinite list is relayed in the definite list of four") {
    val ok = scenario("raw-dst-pass-valid-true")
    val definite = ok.raw(true)
    // `9f` + the four items + `ff`
    val received = Bytes.fromArray(Array(0x9f.toByte)) ++ definite.drop(1) ++
      Bytes.fromArray(Array(0xff.toByte))
    assertEquals(admittedAs(ok, received, Source.Remote).raw, definite)
  }

  test("a flipped transaction survives a tip change and is listed as invalid by the forger") {
    val held = failing.pool
      .add(failing.raw(true), mempoolEnv, Source.Remote)
      .fold(r => fail(r.message), _._1)
    val (synced, dropped) = held
      .sync(Right(failing.ledger), failing.tipSlot, mempoolEnv)
    assertEquals(dropped, Vector.empty)
    assertEquals(synced.entries.map(_.raw), held.entries.map(_.raw))
    assertEquals(synced.entries.map(_.tx.isValid), Vector(false))
    val entry = synced.entries.head
    val piece = BlockBuilder.piece(entry.conwayAdmitted)
    assert(!piece.valid)
    assertEquals(piece.body, failing.parts.body)
    assertEquals(piece.witnesses, failing.parts.witnesses)
    assertEquals(piece.aux, failing.parts.auxiliaryData)
    // an invalid_transactions list of one index, the first transaction: [0]
    assertEquals(
      BlockBuilder.body(Vector(piece)).invalid,
      Bytes.fromArray(Array(0x81, 0x00).map(_.toByte))
    )
    val (chosen, withheld) = failing.ledger.selected(
      synced.entries,
      failing.tipSlot + 1,
      mempoolEnv,
      BlockBuilder.Limits(65536, xyz.kd5ujc.scarab.plutus.ExUnits(14000000, 10000000000L))
    )
    assertEquals(withheld, Vector.empty)
    assertEquals(chosen.map(_.admitted.read.id), Vector(entry.id))
    // the block takes it as held, with the flag of its verdict
    assertEquals(chosen.map(h => BlockBuilder.piece(h.admitted)), Vector(piece))
  }

  test(
    "a peer's transactions enter through the remote path and a local client's through the local one"
  ) {
    for
      pool <- Mempool.create[IO](
        Right(failing.ledger),
        failing.tipSlot,
        mempoolEnv,
        None,
        MempoolEvents.none[IO]
      )
      sink = pool.sink(f => IO(fail(s"unexpected fatal: $f")))
      local <- pool.add(failing.raw(true), Source.Local)
      _ <- sink.submit(
        Vector(
          xyz.kd5ujc.scarab.protocol.TxSubmission2
            .EraTx(xyz.kd5ujc.scarab.protocol.Era.Conway, failing.raw(true))
        )
      )
      held <- pool.snapshot
    yield
      assert(tagMismatch(true).applyOrElse(local, _ => false), local.toString)
      assertEquals(held.entries.map(_.tx.isValid), Vector(false))
  }

  test(
    "a held transaction is applied again without its static checks: no script is evaluated or " +
      "decoded and no signature verified (reapplyTx)"
  ) {
    val ok = scenario("raw-dst-pass-valid-true")
    val evaluated = new java.util.concurrent.atomic.AtomicInteger(0)
    val decoded = new java.util.concurrent.atomic.AtomicInteger(0)
    val verified = new java.util.concurrent.atomic.AtomicInteger(0)
    val evaluator: xyz.kd5ujc.scarab.plutus.ScriptEvaluator[cats.Id] = request =>
      evaluated.incrementAndGet()
      xyz.kd5ujc.scarab.plutus.ScarabEvaluator.default.evaluate(request)
    val decoder: xyz.kd5ujc.scarab.plutus.ScriptDecoder[cats.Id] = (language, pv, script) =>
      decoded.incrementAndGet()
      xyz.kd5ujc.scarab.plutus.ScarabEvaluator.defaultDecoder.validate(language, pv, script)
    val verdicts = new Verdicts:
      export Verdicts.Direct.{keyHash, opCert, praosVrf, takePrepared, tpraosVrf}
      def witness(vkey: Bytes, signature: Bytes, message: Bytes) =
        verified.incrementAndGet()
        Verdicts.Direct.witness(vkey, signature, message)
    val counted = mempoolEnv.copy(evaluator = evaluator, decoder = decoder, verdicts = verdicts)
    def counts = (evaluated.get, decoded.get, verified.get)
    val held = ok.pool
      .add(ok.raw(true), counted, Source.Local)
      .fold(r => fail(r.message), _._1)
    val admitted = counts
    assert(admitted._1 > 0 && admitted._2 > 0 && admitted._3 > 0, admitted.toString)
    val (synced, dropped) = held
      .sync(Right(ok.ledger), ok.tipSlot, counted)
    assertEquals(dropped, Vector.empty)
    assertEquals(synced.entries.map(_.id), held.entries.map(_.id))
    val (kept, _) = synced
      .remove(Set.empty, counted)
    assertEquals(kept.entries.map(_.id), held.entries.map(_.id))
    val (chosen, withheld) = ok.ledger.selected(
      synced.entries,
      ok.tipSlot + 1,
      counted,
      BlockBuilder.Limits(65536, xyz.kd5ujc.scarab.plutus.ExUnits(14000000, 10000000000L))
    )
    assertEquals(withheld, Vector.empty)
    assertEquals(chosen.map(_.admitted.read.id), held.entries.map(_.id))
    assertEquals(counts, admitted)
  }

  // Before Conway: a Babbage transaction of preview whose PlutusV2 script fails (its budget is
  // exceeded), which the chain holds with is_valid false. `applyAlonzoBasedTx` corrects a peer's
  // claim from Alonzo on (`Shelley/Eras.hs:190-269`, ouroboros-consensus 82ecba32).
  private val babbage: (PlutusCase, Block.Transaction) =
    val j = parse(Files.readString(Path.of("fixtures/preview/plutus/slot1156258-842a18e8.json")))
      .fold(e => fail(e.message), identity)
    val plutus = PlutusCase.fromJson(j)
    val body = hex(j, "body").getOrElse(fail("no body"))
    val witnesses = hex(j, "witnesses").getOrElse(fail("no witnesses"))
    plutus -> Block.Transaction(body, witnesses, hex(j, "auxiliary"), plutus.tx.isValid)

  recordedTest(
    "max-ex-units",
    "Babbage: a transaction over the maximum execution units is refused by the era's measure, nested as the reference nests it"
  ) {
    val (plutus, parts) = babbage
    assert(!parts.isValid, "the case is a failing script")
    given xyz.kd5ujc.scarab.ledger.state.ShelleyBasedEra[xyz.kd5ujc.scarab.ledger.state.Babbage] =
      xyz.kd5ujc.scarab.ledger.state.ShelleyBasedEra.SBabbage
    // the fixture does not record its collateral output: 10 ada at the signer's enterprise address,
    // which pays the declared total collateral of 3 ada with the 7 ada it returns
    import xyz.kd5ujc.scarab.ledger.given
    val collateral = Map(
      TxIn(
        Bytes
          .fromHex("3af629a5cd75f76d0cc21172e1193b85f199ca78e837c3965d77d7d6bc90206b")
          .fold(e => fail(e.message), identity),
        0
      ) -> TxOut
        .fromBytes(
          Bytes
            .fromHex("82581d60b114288c766cc00730c7fb00ff8b955b575ba9011c6d87d2e720ff421a00989680")
            .fold(e => fail(e.message), identity)
        )
        .fold(e => fail(e.toString), identity)
    )
    val funds = plutus.spent ++ plutus.references ++ collateral
    val nes =
      Build.funded(
        Build.nes[xyz.kd5ujc.scarab.ledger.state.Babbage](
          5,
          plutus.params.copy(maxTxExUnits = xyz.kd5ujc.scarab.plutus.ExUnits(1, 1))
        ),
        funds
      )
    val ledger = EarlierPools.ledger(
      xyz.kd5ujc.scarab.ledger.era.rules.LedgerMempoolEra.SBabbage,
      nes
    )
    val pool = MempoolState.empty(Right(ledger), plutus.slot - 1, None)
    val raw = EraInjection.envelope(parts, xyz.kd5ujc.scarab.protocol.Era.Babbage)
    val submitted = Submission(xyz.kd5ujc.scarab.protocol.Era.Babbage.index, raw)
    val reply = pool.add(submitted, mempoolEnv, Source.Local) match
      case Left(r @ Rejection.EarlierRefused(_, _)) =>
        LocalSubmission
          .reasonItem(r, Some(xyz.kd5ujc.scarab.protocol.Era.Babbage))
          .fold(e => fail(e.message), _.hex)
      case other => fail(s"not refused by the measure: $other")
    // `ExUnitsTooBigUTxO BabbageEra` (`Shelley/Ledger/Mempool.hs`, ouroboros-consensus 82ecba32):
    // LEDGER's UTXOW 0, Babbage's UTXOW's Alonzo's 1, Alonzo's UTXOW's Shelley's 0, Shelley's UTXOW's
    // UTXO 4, Babbage's UTXO's Alonzo's 1, Alonzo's UTXO 15; the flat pool wrote it under Babbage's
    // UTXOW's own UTXO failure, 2, the mismatch the same
    val era = "8182058182008201820082048201820f"
    val flat = "81820581820082028201820f"
    assert(reply.startsWith(era), reply)
    val flatReply = FlatPool.admit[xyz.kd5ujc.scarab.ledger.state.Babbage](
      raw,
      xyz.kd5ujc.scarab.protocol.Era.Babbage,
      mempoolEnv,
      ledger,
      ledger.account,
      ledger.ls,
      plutus.slot - 1
    ) match
      case Left(Left(failures)) =>
        xyz.kd5ujc.scarab.node.ntc.PreConwayFailureCbor
          .applyTxError(xyz.kd5ujc.scarab.protocol.Era.Babbage, failures.toChain.toVector)
          .fold(e => fail(e.message), _.map(_.hex).getOrElse(fail("no flat bytes")))
      case other => fail(s"the flat pool did not refuse it: $other")
    assertEquals(flatReply, flat + reply.stripPrefix(era))
    recordedAs("babbage", Vector("B:" + xyz.kd5ujc.scarab.ledger.FlatRecording.digest(reply)))
  }

  test(
    "Babbage: a remote transaction claiming valid whose script fails is held as invalid; a local one is refused"
  ) {
    val (plutus, parts) = babbage
    assert(!parts.isValid, "the case is a failing script")
    given xyz.kd5ujc.scarab.ledger.state.ShelleyBasedEra[xyz.kd5ujc.scarab.ledger.state.Babbage] =
      xyz.kd5ujc.scarab.ledger.state.ShelleyBasedEra.SBabbage
    // the fixture does not record its collateral output: 10 ada at the signer's enterprise address,
    // which pays the declared total collateral of 3 ada with the 7 ada it returns
    import xyz.kd5ujc.scarab.ledger.given
    val collateral = Map(
      TxIn(
        Bytes
          .fromHex("3af629a5cd75f76d0cc21172e1193b85f199ca78e837c3965d77d7d6bc90206b")
          .fold(e => fail(e.message), identity),
        0
      ) -> TxOut
        .fromBytes(
          Bytes
            .fromHex("82581d60b114288c766cc00730c7fb00ff8b955b575ba9011c6d87d2e720ff421a00989680")
            .fold(e => fail(e.message), identity)
        )
        .fold(e => fail(e.toString), identity)
    )
    val funds = plutus.spent ++ plutus.references ++ collateral
    val nes =
      Build.funded(Build.nes[xyz.kd5ujc.scarab.ledger.state.Babbage](5, plutus.params), funds)
    val ledger = EarlierPools.ledger(
      xyz.kd5ujc.scarab.ledger.era.rules.LedgerMempoolEra.SBabbage,
      nes
    )
    val pool = MempoolState.empty(Right(ledger), plutus.slot - 1, None)
    val claimed = Submission(
      xyz.kd5ujc.scarab.protocol.Era.Babbage.index,
      EraInjection.envelope(parts.copy(isValid = true), xyz.kd5ujc.scarab.protocol.Era.Babbage)
    )
    val entry =
      pool.add(claimed, mempoolEnv, Source.Remote).fold(r => fail(s"refused: ${r.message}"), _._2)
    assert(!entry.tx.isValid, "the held transaction must carry is_valid = false")
    assertEquals(entry.raw, EraInjection.envelope(parts, xyz.kd5ujc.scarab.protocol.Era.Babbage))
    assert(
      tagMismatch(true)
        .applyOrElse(pool.add(claimed, mempoolEnv, Source.Local).map(_ => ()), _ => false),
      "a local client's claim is judged as it came"
    )
  }
