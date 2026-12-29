// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger

import cats.Order
import cats.data.{NonEmptyList, NonEmptySet}
import io.circe.Json
import io.circe.syntax.*
import java.nio.file.Path
import munit.FunSuite
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.ledger.era.{CollectError, ConwayDelegCert, Delegatee, Mismatch}
import xyz.kd5ujc.scarab.ledger.era.Relation.{RelEQ, RelGTEQ}
import xyz.kd5ujc.scarab.ledger.era.conway.ConwayTxCert
import xyz.kd5ujc.scarab.ledger.era.rules.{
  ConwayCertPredFailure,
  ConwayCertsPredFailure,
  ConwayDelegPredFailure,
  ConwayGovCertPredFailure,
  ConwayGovPredFailure,
  ConwayLedgerPredFailure,
  ConwayUtxoPredFailure,
  ConwayUtxosPredFailure,
  ConwayUtxowPredFailure
}
import xyz.kd5ujc.scarab.ledger.state.{
  Coin,
  Conway,
  Credential as StateCredential,
  DRep,
  KeyHash,
  StakePool,
  Staking
}
import xyz.kd5ujc.scarab.plutus.{PlutusBackend, PlutusLanguage}

class LedgerRulesSuite extends FunSuite:
  import LedgerRulesSuite.{*, given}

  private val backend = PlutusBackend.default

  private def judge(fixture: Json, documents: Map[String, String] = Documents): LedgerRulesVerdict =
    LedgerRulesRun.judge("fixture.json", fixture.noSpaces, documents.get, backend)

  private def result(verdict: LedgerRulesVerdict): Option[String] =
    LedgerRulesCase("00036", "fixture.json", verdict).result

  private def withState(state: Json): Json =
    SimpleTransfer.mapObject(_.add("initial_state", state))

  private def withParams(overrides: (String, Json)*): Json =
    SimpleTransfer.mapObject(
      _.add(
        "protocol_parameters",
        Json.obj("$ref" -> ParamsRef.asJson, "$override" -> Json.obj(overrides*))
      )
    )

  test("the corpus's simple transfer is accepted by the mempool's decoder and rules") {
    val verdict = judge(SimpleTransfer)
    assertEquals(verdict, LedgerRulesVerdict.Accepted)
    assertEquals(result(verdict), Some("pass"))
  }

  test("a transaction none of whose inputs is unspent is BadInputsUTxO, as the harness names it") {
    val verdict = judge(withState(Json.obj("utxo" -> Json.arr())))
    val failures = verdict match
      case LedgerRulesVerdict.Refused(fs, _, FailureContext(true, _)) => fs
      case other => fail(s"not refused: $other")
    assertEquals(failures, Vector(mempool(MempoolProblem.AllInputsSpent)))
    assertEquals(result(verdict), Some("BadInputsUTxO"))
  }

  test("an $override replaces the referenced document's key") {
    val verdict = judge(withParams("max_transaction_size" -> 100.asJson))
    val names = LedgerRulesCase("00036", "fixture.json", verdict).names
    assert(names.contains(ReportName.MaxTxSizeUTxO), s"names: $names")
  }

  test("a fixture that sets a constant of the Conway ledger has no verdict") {
    judge(withParams("max_reference_scripts_size" -> 50.asJson)) match
      case LedgerRulesVerdict.Unjudged(NoVerdict.Fixture(FixtureError.Unsupported(_))) => ()
      case other => fail(s"judged: $other")
  }

  test("a $ref that no documents root holds leaves the fixture without a verdict or a result") {
    val verdict = judge(SimpleTransfer, Documents - ParamsRef)
    assertEquals(
      verdict,
      LedgerRulesVerdict.Unjudged(NoVerdict.Fixture(FixtureError.Reference(ParamsRef)))
    )
    assertEquals(result(verdict), None)
  }

  /** The era history with `epoch_size_slots` set to `size`. */
  private def withEpochSize(size: BigInt): Map[String, String] =
    Documents.updated(
      EraRef,
      io.circe.parser
        .parse(Documents(EraRef))
        .fold(e => fail(e.message), identity)
        .hcursor
        .downField("eras")
        .downArray
        .downField("params")
        .withFocus(_.mapObject(_.add("epoch_size_slots", size.asJson)))
        .top
        .getOrElse(fail("no era history"))
        .noSpaces
    )

  test("an epoch size is an EpochSize, a Word64, over its whole unsigned range (#1552)") {
    val geometry = (size: BigInt) =>
      for
        fixture <- LedgerRulesFixture.read(
          "fixture.json",
          SimpleTransfer.noSpaces,
          withEpochSize(size).get
        )
        built <- LedgerRulesState.build(fixture, backend)
      yield built.judging.globals.geometry.epochSize
    Vector(BigInt(2).pow(63), BigInt(2).pow(64) - 1).foreach(size =>
      assertEquals(geometry(size), Right(size), size.toString)
    )
    Vector(BigInt(2).pow(64), BigInt(-1)).foreach(size =>
      assert(
        geometry(size) match {
          case Left(FixtureError.Unsupported(_)) => true
          case _                                 => false
        },
        size.toString
      )
    )
  }

  test("the clock of an open-ended era ends at the start of the epoch after the point's") {
    val context = for
      fixture <- LedgerRulesFixture.read("fixture.json", SimpleTransfer.noSpaces, Documents.get)
      built <- LedgerRulesState.build(fixture, backend)
    yield built
    val clock = context.map(_.clock) match
      case Right(c) => c
      case other    => fail(s"no clock: $other")
    assertEquals(clock.posix(431999), Right(BigInt(431999000)))
    assert(
      clock.posix(432000) match {
        case Left(TranslationError.PastHorizon(_, _)) => true
        case _                                        => false
      },
      "slot 432000 is past the horizon"
    )
  }

  private def refusalNames(id: String): Vector[ReportName] =
    val (state, tx) = Unregistered(id)
    LedgerRulesCase(id, "fixture.json", judge(fixture(state, tx))).names

  private val unregisteredNames = Set(
    ReportName.StakeKeyNotRegistered,
    ReportName.StakeCredentialInvalidPoolDelegation,
    ReportName.StakeCredentialInvalidVoteDelegation
  )

  test("an unregistered credential's refusal is named by the certificate that refused it") {
    val expected = Vector(
      "00290" -> ReportName.StakeKeyNotRegistered,
      "00291" -> ReportName.StakeKeyNotRegistered,
      "00286" -> ReportName.StakeCredentialInvalidPoolDelegation,
      "00287" -> ReportName.StakeCredentialInvalidVoteDelegation,
      "00288" -> ReportName.StakeCredentialInvalidVoteDelegation,
      "00100" -> ReportName.StakeCredentialInvalidPoolDelegation
    )
    expected.foreach { (id, name) =>
      val names = refusalNames(id)
      assertEquals(names.filter(unregisteredNames), Vector(name), s"$id: $names")
    }
  }

  test("a certificate's kind: unregistrations and delegations, not their registering forms") {
    val c = Staked
    val pool = poolKey
    val drep = DRep.DRepAlwaysAbstain
    def deleg(d: ConwayDelegCert) = CertificateKind.of(ConwayTxCert.ConwayTxCertDeleg(d))
    assertEquals(
      deleg(ConwayDelegCert.ConwayUnRegCert(c, None)),
      Some(CertificateKind.Unregistration)
    )
    assertEquals(
      deleg(ConwayDelegCert.ConwayUnRegCert(c, Some(Coin(2)))),
      Some(CertificateKind.Unregistration)
    )
    assertEquals(
      deleg(ConwayDelegCert.ConwayDelegCert(c, Delegatee.DelegStake(pool))),
      Some(CertificateKind.PoolDelegation)
    )
    assertEquals(
      deleg(ConwayDelegCert.ConwayDelegCert(c, Delegatee.DelegVote(drep))),
      Some(CertificateKind.VoteDelegation)
    )
    assertEquals(
      deleg(ConwayDelegCert.ConwayDelegCert(c, Delegatee.DelegStakeVote(pool, drep))),
      Some(CertificateKind.PoolAndVoteDelegation)
    )
    assertEquals(
      deleg(ConwayDelegCert.ConwayRegDelegCert(c, Delegatee.DelegStakeVote(pool, drep), Coin(2))),
      None
    )
    assertEquals(deleg(ConwayDelegCert.ConwayRegCert(c, None)), None)
    assertEquals(
      CertificateKind.PoolAndVoteDelegation.name,
      ReportName.StakeCredentialInvalidVoteDelegation
    )
  }

  test("an unregistered credential's refusal with no attributed certificate has no name") {
    val failure = ConwayLedgerPredFailure.ConwayCertsFailure[Conway](
      ConwayCertsPredFailure.CertFailure(
        ConwayCertPredFailure.DelegFailure(
          ConwayDelegPredFailure.StakeKeyNotRegisteredDELEG[Conway](Staked)
        )
      )
    )
    assertEquals(LedgerRulesNames.of(failure, NoContext), Vector.empty)
    assertEquals(
      LedgerRulesNames.of(
        failure,
        FailureContext(true, Map(Staked -> CertificateKind.VoteDelegation))
      ),
      Vector(ReportName.StakeCredentialInvalidVoteDelegation)
    )
  }

  test("a vote the mempool alone refuses is judged by LEDGER, which runs the scripts") {
    val (state, tx) = UnelectedVote
    val admitted = judge(fixture(state, tx))
    admitted match
      case LedgerRulesVerdict.Refused(Vector(), Vector(dropped), _) =>
        assert(LedgerRulesNames.mempoolOnly(dropped), s"dropped: $dropped")
      case other => fail(s"not judged by LEDGER: $other")
    assertEquals(result(admitted), Some("pass"))
    // the same transaction claiming that its scripts fail: it has none, so they pass, and the
    // claim is refused (`ValidationTagMismatch`), which only the evaluation of phase two finds
    val claimedInvalid = judge(fixture(state, tx.stripSuffix("f5f6") + "f4f6"))
    assertEquals(result(claimedInvalid), Some("ValidationTagMismatch"))
  }

  test("the harness's renamings: inputs, collect errors, refunds and unelected voters") {
    val spent = mempool(MempoolProblem.AllInputsSpent)
    assertEquals(
      LedgerRulesNames.of(spent, NoContext.copy(hasInputs = false)),
      Vector(ReportName.InputSetEmptyUTxO)
    )
    val noModel = collected(CollectError.NoCostModel[Conway](PlutusLanguage.V3))
    assertEquals(
      LedgerRulesNames.of(noModel, NoContext),
      Vector(ReportName.MissingCostModel)
    )
    val refund =
      ConwayLedgerPredFailure.ConwayCertsFailure[Conway](
        ConwayCertsPredFailure.CertFailure(
          ConwayCertPredFailure.GovCertFailure(
            ConwayGovCertPredFailure
              .ConwayDRepIncorrectRefund[Conway](Mismatch[RelEQ, Coin](Coin(1), Coin(2)))
          )
        )
      )
    assertEquals(
      LedgerRulesNames.of(refund, NoContext),
      Vector(ReportName.IncorrectDepositDRep)
    )
    val unelected = ConwayLedgerPredFailure.ConwayGovFailure[Conway](
      ConwayGovPredFailure.UnelectedCommitteeVoters(NonEmptyList.one(Credential.Key(Hash28)))
    )
    assertEquals(
      LedgerRulesNames.of(unelected, NoContext),
      Vector(ReportName.VotersDoNotExist)
    )
    val witnesses = utxow(ConwayUtxowPredFailure.MissingVKeyWitnessesUTXOW(NonEmptySet.one(Hash28)))
    assertEquals(
      LedgerRulesNames.of(witnesses, NoContext),
      Vector(ReportName.MissingVerificationKeyWitnessesUTXOW)
    )
  }

  test(
    "the result is the first failure the schema names, and LEDGER's acceptance after a refusal only the mempool makes is a pass"
  ) {
    val unnamed = collected(CollectError.NoWitness[Conway](Hash28))
    val value = utxo(ConwayUtxoPredFailure.InputSetEmptyUTxO())
    def refused(fs: LedgerRulesNames.Failure*) =
      result(LedgerRulesVerdict.Refused(fs.toVector, Vector.empty, NoContext))
    assertEquals(refused(unnamed, fee, value), Some("FeeTooSmallUTxO"))
    assertEquals(refused(unnamed), None)
    assertEquals(
      refused(utxow(ConwayUtxowPredFailure.InvalidMetadata())),
      Some("InvalidMetadata"),
      "a name the fixtures expect and the site's schema leaves out"
    )
    val unelected = mempool(MempoolProblem.UnelectedCommittee(Vector.empty))
    assert(LedgerRulesNames.mempoolOnly(unelected))
    assertEquals(
      result(LedgerRulesVerdict.Refused(Vector.empty, Vector(unelected), NoContext)),
      Some("pass")
    )
  }

  private def collected(error: CollectError[Conway]) =
    utxo(
      ConwayUtxoPredFailure.UtxosFailure(
        ConwayUtxosPredFailure.CollectErrors(NonEmptyList.one(error))
      )
    )

  private val fee =
    utxo(ConwayUtxoPredFailure.FeeTooSmallUTxO(Mismatch[RelGTEQ, Coin](Coin(1), Coin(2))))
  private val noInputs = utxo(ConwayUtxoPredFailure.InputSetEmptyUTxO())

  private def selected(
      verdict: LedgerRulesVerdict,
      expected: ReportName,
      selection: Selection = Selection.ExpectedInFailures
  ): LedgerRulesCase =
    LedgerRulesCase("00001", "a.json", verdict, Some(expected), selection)

  private val twoFailures =
    LedgerRulesVerdict.Refused(Vector(fee, noInputs), Vector.empty, NoContext)

  test("a refusal names the expected failure when Scarab raised it among others") {
    val c = selected(twoFailures, ReportName.InputSetEmptyUTxO)
    assertEquals(c.result, Some("InputSetEmptyUTxO"))
    assertEquals(c.chosen.map(_._2), Some(Selection.ExpectedInFailures))
    assertEquals(c.names, Vector(ReportName.FeeTooSmallUTxO, ReportName.InputSetEmptyUTxO))
    val first = selected(twoFailures, ReportName.InputSetEmptyUTxO, Selection.First)
    assertEquals(first.result, Some("FeeTooSmallUTxO"))
    assertEquals(first.chosen.map(_._2), Some(Selection.First))
  }

  test("a refusal that did not raise the expected name, or raised it first, names its first") {
    val notRaised = selected(twoFailures, ReportName.MaxTxSizeUTxO)
    assertEquals(notRaised.result, Some("FeeTooSmallUTxO"))
    assertEquals(notRaised.chosen.map(_._2), Some(Selection.First))
    val raisedFirst = selected(twoFailures, ReportName.FeeTooSmallUTxO)
    assertEquals(raisedFirst.result, Some("FeeTooSmallUTxO"))
    assertEquals(raisedFirst.chosen.map(_._2), Some(Selection.First))
  }

  test("a pass expected to fail is a pass") {
    assertEquals(
      selected(LedgerRulesVerdict.Accepted, ReportName.FeeTooSmallUTxO).result,
      Some("pass")
    )
    val unelected = mempool(MempoolProblem.UnelectedCommittee(Vector.empty))
    val admitted = LedgerRulesVerdict.Refused(Vector.empty, Vector(unelected), NoContext)
    assertEquals(selected(admitted, ReportName.VotersDoNotExist).result, Some("pass"))
    assertEquals(selected(admitted, ReportName.VotersDoNotExist).chosen, None)
  }

  test("a fixture's expectation: a pass, a decoding failure or a predicate") {
    def expectation(expected: Json) =
      LedgerRulesFixture.expectation(
        "f.json",
        SimpleTransfer.mapObject(_.add("expected", expected)).noSpaces
      )
    assertEquals(expectation("Pass".asJson), Right(FixtureExpectation.Pass))
    assertEquals(
      expectation(Json.obj("decoding_failure" -> true.asJson)),
      Right(FixtureExpectation.DecodingFailure)
    )
    val predicate =
      Json.obj("predicate" -> "ValidationTagMismatch".asJson, "description" -> "x".asJson)
    assertEquals(
      expectation(predicate).map(_.refusal),
      Right(Some(ReportName.ValidationTagMismatch))
    )
    assertEquals(
      expectation(Json.obj("predicate" -> "PoolMetadataHashTooBig".asJson)).map(_.refusal),
      Right(Some(ReportName.PoolMetadataHashTooBig))
    )
    assertEquals(
      expectation(Json.obj("predicate" -> "NoSuchPredicate".asJson)).map(_.refusal),
      Right(None)
    )
    assert(expectation(Json.obj()) match {
      case Left(FixtureError.Field(_, _)) => true
      case _                              => false
    })
  }

  test("the report has the schema's fields and leaves out a fixture without a result") {
    val cases = Vector(
      LedgerRulesCase("00001", "a.json", LedgerRulesVerdict.Accepted),
      LedgerRulesCase(
        "00002",
        "b.json",
        LedgerRulesVerdict.Unjudged(NoVerdict.Fixture(FixtureError.Reference("x")))
      ),
      LedgerRulesCase(
        "00003",
        "c.json",
        LedgerRulesVerdict.Malformed(
          TransactionDecodeProblem.Ledger(
            LedgerDecodeError.ArrayLength(DecodeField.Transaction, 4, 2)
          )
        )
      )
    )
    val report =
      LedgerRulesMain.report(cases, "2026-11-14T00:00:00Z", Some(Commit), Selection.First)
    val c = report.hcursor
    assertEquals(c.get[String]("version"), Right("1"))
    assertEquals(c.get[String]("scenario"), Right("ledger-rules"))
    assertEquals(c.get[String]("dataset_commit"), Right(Commit))
    assertEquals(c.downField("implementation").get[String]("name"), Right("scarab"))
    assertEquals(c.get[String]("selection"), Right("first"))
    assertEquals(
      c.get[Vector[Json]]("scenarios"),
      Right(
        Vector(
          Json.obj("id" -> "00001".asJson, "result" -> "pass".asJson),
          Json.obj("id" -> "00003".asJson, "result" -> "DecodingFailure".asJson)
        )
      )
    )
    assertEquals(
      LedgerRulesMain
        .report(cases, "t", None, Selection.Default)
        .hcursor
        .downField("dataset_commit")
        .succeeded,
      false
    )
  }

  test("the arguments: three paths, known options once, a full commit id") {
    val paths = List("s", "d", "r.json")
    assert(LedgerRulesMain.config(paths).isRight)
    assertEquals(
      LedgerRulesMain.config(paths ++ List("--dataset-commit", "abc")),
      Left(LedgerRulesMain.Error.Commit("abc"))
    )
    assert(LedgerRulesMain.config(paths ++ List("--unknown", "x")) match {
      case Left(LedgerRulesMain.Error.Arguments(_)) => true
      case _                                        => false
    })
    assert(LedgerRulesMain.config(paths ++ List("--sidecar", "a", "--sidecar", "b")) match {
      case Left(LedgerRulesMain.Error.Arguments(_)) => true
      case _                                        => false
    })
    assert(LedgerRulesMain.config(List("s", "d")) match {
      case Left(LedgerRulesMain.Error.Arguments(_)) => true
      case _                                        => false
    })
    assert(LedgerRulesMain.config(paths ++ List("--plutus-vm", "scarab")) match {
      case Left(LedgerRulesMain.Error.Arguments(_)) => true
      case _                                        => false
    })
    assertEquals(
      LedgerRulesMain.config(paths).map(_.selection),
      Right(Selection.ExpectedInFailures)
    )
    assertEquals(
      LedgerRulesMain.config(paths ++ List("--select", "first")).map(_.selection),
      Right(Selection.First)
    )
    assertEquals(
      LedgerRulesMain.config(paths ++ List("--select", "last")),
      Left(LedgerRulesMain.Error.Select("last"))
    )
  }

  private def expecting(fixture: Json, expected: Json): Json =
    fixture.mapObject(_.add("expected", expected))

  private def predicate(name: String): Json = Json.obj("predicate" -> name.asJson)

  /** Fixture files judged by every case of [[Selection]]: a refusal whose expected failure is the
    * second of two Scarab raised, a refusal of one failure, a refusal of a transaction expected to
    * pass, a refusal none of whose failures the schema names, and a pass.
    */
  private val SelectionCorpus: Vector[(String, Json)] = Vector(
    "00001-fail-later.json" -> expecting(
      withParams("max_transaction_size" -> 100.asJson, "min_fee_constant" -> 1000000.asJson),
      predicate("MaxTxSizeUTxO")
    ),
    "00002-fail-singleton.json" -> expecting(
      withState(Json.obj("utxo" -> Json.arr())),
      predicate("BadInputsUTxO")
    ),
    "00003-pass-refused.json" -> expecting(
      withState(Json.obj("utxo" -> Json.arr())),
      "Pass".asJson
    ),
    "00004-fail-unnamed.json" -> expecting(
      fixture(UnregisteredTwice, Unregistered("00100")._2),
      predicate("StakeCredentialInvalidPoolDelegation")
    ),
    "00005-pass.json" -> SimpleTransfer
  )

  /** The files a run with `options` writes for `fixtures`, through the wiring of
    * [[LedgerRulesMain]] with the configuration its arguments parse to.
    */
  private def run(fixtures: Vector[(String, Json)], options: String*): Map[Path, Json] =
    val config = LedgerRulesMain
      .config(List("scenarios", "documents", "report.json") ++ options)
      .fold(e => fail(e.message), identity)
    val corpus = LedgerRulesMain.Corpus(
      fixtures.flatMap((file, json) => LedgerRulesCase.id(file).map((_, file, json.noSpaces))),
      Documents
    )
    val cases = LedgerRulesMain.judged(config, corpus)
    LedgerRulesMain.written(config, cases, "2026-11-14T00:00:00Z").toMap

  private def file(files: Map[Path, Json], name: String): Json =
    files.getOrElse(Path.of(name), fail(s"no $name among ${files.keySet}"))

  private def results(report: Json): Vector[(String, String)] =
    report.hcursor
      .get[Vector[Json]]("scenarios")
      .fold(e => fail(e.getMessage), identity)
      .map(e =>
        e.hcursor.get[String]("id").getOrElse("") -> e.hcursor.get[String]("result").getOrElse("")
      )

  private def sidecarCases(sidecar: Json): Vector[io.circe.ACursor] =
    sidecar.hcursor
      .get[Vector[Json]]("cases")
      .fold(e => fail(e.getMessage), identity)
      .map(_.hcursor)

  test(
    "a run names a refusal by the expected failure among Scarab's, unless --select first, and its report says which"
  ) {
    val expected = run(SelectionCorpus)
    assertEquals(expected.keySet, Set(Path.of("report.json")), "no sidecar without --sidecar")
    val expectedReport = file(expected, "report.json")
    assertEquals(expectedReport.hcursor.get[String]("selection"), Right("expected-in-failures"))
    assertEquals(
      results(expectedReport),
      Vector(
        "00001" -> "MaxTxSizeUTxO",
        "00002" -> "BadInputsUTxO",
        "00003" -> "BadInputsUTxO",
        "00005" -> "pass"
      ),
      "expected-in-failures, the default"
    )
    val firstReport = file(run(SelectionCorpus, "--select", "first"), "report.json")
    assertEquals(firstReport.hcursor.get[String]("selection"), Right("first"))
    assertEquals(
      results(firstReport),
      Vector(
        "00001" -> "FeeTooSmallUTxO",
        "00002" -> "BadInputsUTxO",
        "00003" -> "BadInputsUTxO",
        "00005" -> "pass"
      ),
      "first"
    )
  }

  test("the sidecar records the run's selection, and the rule that chose each name") {
    def sidecar(options: String*): Json =
      file(run(SelectionCorpus, ("--sidecar" +: "sidecar.json" +: options)*), "sidecar.json")
    def selectedBy(sidecar: Json): Vector[(String, Option[String])] =
      sidecarCases(sidecar).map(c =>
        c.get[String]("id").getOrElse("") -> c.get[Option[String]]("selected").toOption.flatten
      )
    val expected = sidecar()
    assertEquals(expected.hcursor.get[String]("selection"), Right("expected-in-failures"))
    assertEquals(
      selectedBy(expected),
      Vector(
        "00001" -> Some("expected-in-failures"),
        "00002" -> Some("first"),
        "00003" -> Some("first"),
        "00004" -> None,
        "00005" -> None
      )
    )
    val cases = sidecarCases(expected)
    assertEquals(
      cases.map(_.get[Vector[String]]("names").getOrElse(Vector.empty)),
      Vector(
        Vector("FeeTooSmallUTxO", "MaxTxSizeUTxO"),
        Vector("BadInputsUTxO"),
        Vector("BadInputsUTxO"),
        Vector.empty,
        Vector.empty
      ),
      "every name of every failure, in the reference's order"
    )
    val unnamed = cases(3)
    assertEquals(unnamed.get[String]("verdict"), Right("refused"))
    assertEquals(unnamed.get[Option[String]]("result"), Right(None))
    assertEquals(
      unnamed.downField("failures").as[Vector[Json]].map(_.size),
      Right(2),
      "both certificates refuse the credential"
    )
    val first = sidecar("--select", "first")
    assertEquals(first.hcursor.get[String]("selection"), Right("first"))
    assertEquals(
      selectedBy(first),
      Vector(
        "00001" -> Some("first"),
        "00002" -> Some("first"),
        "00003" -> Some("first"),
        "00004" -> None,
        "00005" -> None
      )
    )
  }

  test("the report names are the schema's 80 and the 4 its fixtures add, each once") {
    assertEquals(ReportName.values.length, 84)
    assertEquals(ReportName.values.map(_.toString).distinct.length, 84)
  }

  test("a fixture file's id is its first five digits") {
    assertEquals(LedgerRulesCase.id("00036-pass-simple-transfer.json"), Some("00036"))
    assertEquals(LedgerRulesCase.id("schema.json"), None)
    assertEquals(LedgerRulesCase.id("0003-x.json"), None)
  }

object LedgerRulesSuite:
  private val Hash28 = Bytes(Vector.fill(28)(7.toByte))

  private given Order[Bytes] = Order.fromOrdering

  private def vocab[A](r: Either[state.VocabError, A]): A =
    r.fold(e => munit.Assertions.fail(s"vocabulary: $e"), identity)

  /** A staking credential and a pool of the bytes [[Hash28]]. */
  private val Staked: StateCredential[Staking] =
    StateCredential.KeyHashObj(vocab(KeyHash.fromBytes[Staking](Hash28)))
  private val poolKey: KeyHash[StakePool] = vocab(KeyHash.fromBytes[StakePool](Hash28))

  private def mempool(problem: MempoolProblem): LedgerRulesNames.Failure =
    ConwayLedgerPredFailure.ConwayMempoolFailure[Conway](problem)

  private def utxow(f: ConwayUtxowPredFailure[Conway]): LedgerRulesNames.Failure =
    ConwayLedgerPredFailure.ConwayUtxowFailure[Conway](f)

  private def utxo(f: ConwayUtxoPredFailure[Conway]): LedgerRulesNames.Failure =
    utxow(ConwayUtxowPredFailure.UtxoFailure(f))
  private val NoContext = FailureContext(hasInputs = true, unregistered = Map.empty)

  /** The key hash of Amaru's public test key `dev-42`, and of the cold credential of the committee
    * member of fixture `00154`, kept apart from the field that names them.
    */
  private val Dev42 = "93c191b1094746961f6f00fba27f3d8eff6a66490baf806d4e179fd8"
  private val ColdMember = "ecc3093b061a9ed426cd9956161fc48d4ed1ac58dc4aaed7e1ce1830"

  /** The simple transfer with another initial state and transaction. */
  private[scarab] def fixture(state: String, tx: String): Json =
    SimpleTransfer.mapObject(o =>
      o.add("initial_state", io.circe.parser.parse(state).getOrElse(Json.Null))
        .add("transaction", tx.asJson)
    )

  private val Dev42Output =
    "a200581d6093c191b1094746961f6f00fba27f3d8eff6a66490baf806d4e179fd8011a004c4b40"

  private def oneInput(input: String, more: String = ""): String =
    s"""{"utxo": [{"input": "$input", "output": "$Dev42Output"}]$more}"""

  /** Fixtures of the corpus (same provenance as [[SimpleTransfer]]) whose transactions refuse an
    * unregistered credential: `00290` and `00291` deregister it (Shelley's and Conway's
    * certificate), `00286` delegates it to a pool, `00287` its vote, `00288` both, and `00100`
    * deregisters a registered one and then delegates it to a pool. Their initial state and
    * transaction, by id.
    */
  private val Unregistered: Map[String, (String, String)] = Map(
    "00290" -> (
      oneInput("825820bbc20ff08205e269352834e5412708a2a452b287bd00f084aef8421760bc8d5200"),
      "84a400d9010281825820bbc20ff08205e269352834e5412708a2a452b287bd00f084aef8421760bc8d52000181a2" +
        "00581d6093c191b1094746961f6f00fba27f3d8eff6a66490baf806d4e179fd8011a00493e00021a00030d4004d9" +
        "01028182018200581c93c191b1094746961f6f00fba27f3d8eff6a66490baf806d4e179fd8a100d9010281825820" +
        "2152f8d19b791d24453242e15f2eab6cb7cffa7b6a5ed30097960e069881db125840c2d76bb6c87295ba5be83e41" +
        "2d5a0216684b3d51c1c5f53d20e0cffd11304248a00a772edae9ad6200a6cef8c1278ca23a50ff204d983ff85b7e" +
        "bfbfe44b3008f5f6"
    ),
    "00291" -> (
      oneInput("8258208b68089fd4e5136a3a73b7983089899e55d855660f48710c035e7a569071f6aa00"),
      "84a400d90102818258208b68089fd4e5136a3a73b7983089899e55d855660f48710c035e7a569071f6aa000181a2" +
        "00581d6093c191b1094746961f6f00fba27f3d8eff6a66490baf806d4e179fd8011a00493e00021a00030d4004d9" +
        "01028183088200581c93c191b1094746961f6f00fba27f3d8eff6a66490baf806d4e179fd81a001e8480a100d901" +
        "02818258202152f8d19b791d24453242e15f2eab6cb7cffa7b6a5ed30097960e069881db125840780f42851f2efc" +
        "7e74f5e41f9f363d134c193cf2d3c630189f631901cfa3068471db5cc692e47d72c9bbd24d0928c064a4bb378f5d" +
        "af6e552212d21fd095ff00f5f6"
    ),
    "00286" -> (
      oneInput(
        "825820d578dd54ab2d4821f55d789d2026cae282eeed91abe253e7444c46e6f567abd100",
        """, "pools": ["4bbe2e054fb148c33693a11ea5e21568a46c74a27d3d2ab92024ccd3"]"""
      ),
      "84a400d9010281825820d578dd54ab2d4821f55d789d2026cae282eeed91abe253e7444c46e6f567abd1000181a2" +
        "00581d6093c191b1094746961f6f00fba27f3d8eff6a66490baf806d4e179fd8011a00493e00021a00030d4004d9" +
        "01028183028200581c93c191b1094746961f6f00fba27f3d8eff6a66490baf806d4e179fd8581c4bbe2e054fb148" +
        "c33693a11ea5e21568a46c74a27d3d2ab92024ccd3a100d90102818258202152f8d19b791d24453242e15f2eab6c" +
        "b7cffa7b6a5ed30097960e069881db125840f98e4dcc995c3d2eac40c80a97df323d1586bacb8a48e249469a0049" +
        "4a2980c6fb77af8c9c732d559968f18b532b2eda9b026dffc6b33c733670176ecb709709f5f6"
    ),
    "00287" -> (
      oneInput("825820efb5b716fc3e32e5b59cd2e5c23f9575195eb171da2348d86ebef6ec9c2a73dc00"),
      "84a400d9010281825820efb5b716fc3e32e5b59cd2e5c23f9575195eb171da2348d86ebef6ec9c2a73dc000181a2" +
        "00581d6093c191b1094746961f6f00fba27f3d8eff6a66490baf806d4e179fd8011a00493e00021a00030d4004d9" +
        "01028183098200581c93c191b1094746961f6f00fba27f3d8eff6a66490baf806d4e179fd88102a100d901028182" +
        "58202152f8d19b791d24453242e15f2eab6cb7cffa7b6a5ed30097960e069881db12584025fee24bb67b7078f2f7" +
        "64e4d76f9cc79a63eeeb6009bfcf76316ea26b6b3a5794dbe23f6371969d348841d95e1f38f8d9d6a23794b3aef9" +
        "3164c09813f18808f5f6"
    ),
    "00288" -> (
      oneInput(
        "82582092e106900d624b3f86b904a0731738b46ac696ccda4970f4fb7728b9cfe7d0f700",
        """, "pools": ["4bbe2e054fb148c33693a11ea5e21568a46c74a27d3d2ab92024ccd3"]"""
      ),
      "84a400d901028182582092e106900d624b3f86b904a0731738b46ac696ccda4970f4fb7728b9cfe7d0f7000181a2" +
        "00581d6093c191b1094746961f6f00fba27f3d8eff6a66490baf806d4e179fd8011a00493e00021a00030d4004d9" +
        "010281840a8200581c93c191b1094746961f6f00fba27f3d8eff6a66490baf806d4e179fd8581c4bbe2e054fb148" +
        "c33693a11ea5e21568a46c74a27d3d2ab92024ccd38102a100d90102818258202152f8d19b791d24453242e15f2e" +
        "ab6cb7cffa7b6a5ed30097960e069881db1258409eeddfec522f5cce390302c732306d194cc3e0f2baae0e4b32da" +
        "d5146d63b02b895982885ba01ccfeb99dc79aa60b3763683f705cc768ac0d26605a1dd85180df5f6"
    ),
    "00100" -> (
      """{"utxo": [{"input": "825820827273a8722791f640b59ba20ba9340cb0398535b36e1957ed8e8dde693976d500",""" +
        """ "output": "bf00581d6093c191b1094746961f6f00fba27f3d8eff6a66490baf806d4e179fd8011a004c4b40ff"}],""" +
        """ "pools": ["deadbeefdeadbeefdeadbeefdeadbeefdeadbeefdeadbeefdeadbeef"],""" +
        s""" "accounts": [{"credential": "8200581c$Dev42",""" +
        """ "deposit": 2000000, "rewards": 0}]}""",
      "84a500d9010281825820827273a8722791f640b59ba20ba9340cb0398535b36e1957ed8e8dde693976d5000181bf" +
        "00581d60a1c146c212acfe02048afbf8d2e5e9c806165934d9935c696f85c3dc011a0067c280ff021a00030d4004" +
        "d901028282018200581c93c191b1094746961f6f00fba27f3d8eff6a66490baf806d4e179fd883028200581c93c1" +
        "91b1094746961f6f00fba27f3d8eff6a66490baf806d4e179fd8581cdeadbeefdeadbeefdeadbeefdeadbeefdead" +
        "beefdeadbeefdeadbeef0f00a100d90102818258202152f8d19b791d24453242e15f2eab6cb7cffa7b6a5ed30097" +
        "960e069881db125840e823f7e5d3af0e0e44b512f197c36a65f4b1e84dd0614eb7fc3baf07aa82b58358ef5549df" +
        "6e1597a55a0a04208b1cf66636ad12daf6c81d6f8ee40ed5bbbf0df5f6"
    )
  )

  /** The initial state of fixture `00100` without the account of its credential, and its input
    * holding 7,000,000, what the transaction produces without the refund of a deposit. The
    * transaction's only failures are then the refusals of the unregistered credential by both of
    * its certificates, an unregistration and a delegation: refused by certificates of two kinds,
    * the credential is named by neither ([[LedgerRulesRun]]).
    */
  private val UnregisteredTwice: String =
    """{"utxo": [{"input": "825820827273a8722791f640b59ba20ba9340cb0398535b36e1957ed8e8dde693976d500",""" +
      """ "output": "bf00581d6093c191b1094746961f6f00fba27f3d8eff6a66490baf806d4e179fd8011a006acfc0ff"}],""" +
      """ "pools": ["deadbeefdeadbeefdeadbeefdeadbeefdeadbeefdeadbeefdeadbeef"]}"""

  /** Fixture `00154` of the corpus (same provenance): a vote by the hot key of a committee member
    * that holds no term, below protocol version 11, so that only the mempool refuses it.
    */
  private[scarab] val UnelectedVote: (String, String) = (
    oneInput(
      "825820e4ab7bd9de7060f2f81fc907132ce2942081ac10b2b9454d53642eb304a64a3800",
      s""", "committee": [{"cold_credential": "8200581c$ColdMember",""" +
        s""" "status": "8200581c$Dev42"}],""" +
        """ "proposals": [[{"transaction_id": "7e2b9d5f1a3c7e5b9d1f3a5c7e9b1d3f5a7c9e1b3d5f7a9c1e3b5d7f9a1c3e5b",""" +
        """ "proposal_index": 0}, "Orphan", 6]]"""
    ),
    "84a500d9010281825820e4ab7bd9de7060f2f81fc907132ce2942081ac10b2b9454d53642eb304a64a38000181a2" +
      "00581d6093c191b1094746961f6f00fba27f3d8eff6a66490baf806d4e179fd8011a00493e00021a00030d400f00" +
      "13a18200581c93c191b1094746961f6f00fba27f3d8eff6a66490baf806d4e179fd8a18258207e2b9d5f1a3c7e5b" +
      "9d1f3a5c7e9b1d3f5a7c9e1b3d5f7a9c1e3b5d7f9a1c3e5b008201f6a100d90102818258202152f8d19b791d2445" +
      "3242e15f2eab6cb7cffa7b6a5ed30097960e069881db125840f46d6100d906cb1424b6f9234fd187090bddf85d04" +
      "53f8f09700cbcdf7491556c325dac760dc35efd1dc234e532e357d413aa35a99c1ba2310ed73caa9306008f5f6"
  )
  private val Commit = "40ba995081b2b066cab497eade9abfbc0e350970"
  private[scarab] val ParamsRef = "common/protocol-parameters/preprod-conway-v10.json"
  private val EraRef = "common/era-history/preprod-conway.json"

  /** Fixture `00036-pass-simple-transfer.json` of the ledger-rules corpus (Amaru
    * `crates/amaru-ledger/tests/data/transaction/scenarios` at 40ba9950, as
    * node-diversity-conformance 9dc68a75 publishes it; Apache-2.0, PRAGMA), without its title and
    * description. Its witness is signed with Amaru's public test key `dev-42`.
    */
  private[scarab] val SimpleTransfer: Json = Json.obj(
    "network" -> "preprod".asJson,
    "era_history" -> Json.obj("$ref" -> EraRef.asJson),
    "protocol_parameters" -> Json.obj("$ref" -> ParamsRef.asJson),
    "initial_state" -> Json.obj(
      "utxo" -> Json.arr(
        Json.obj(
          "input" -> "825820aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa00".asJson,
          "output" -> "a200581d6093c191b1094746961f6f00fba27f3d8eff6a66490baf806d4e179fd8011a004c4b40".asJson
        )
      )
    ),
    "point" -> Json.obj("slot" -> 0.asJson, "transaction_index" -> 0.asJson),
    "transaction" -> ("84a400d9010281825820aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa00" +
      "0181a200581d60c3f9920656fdbfe2842e2c5671e0a2b0c1c84c497d42879de5376d7b011a00493e00021a00030d40" +
      "0f00a100d90102818258202152f8d19b791d24453242e15f2eab6cb7cffa7b6a5ed30097960e069881db12584008" +
      "07969bbf5d777f1ce93897e656ab9ddaa9866b42e59e942497d5ce923ce7e182060ab351a6cc7b3711c3065d7c28" +
      "15638144c92d8ec970dbf4580c54059a08f5f6").asJson,
    "expected" -> "Pass".asJson
  )

  private def ratio(n: Int, d: Int): Json =
    Json.obj("numerator" -> n.asJson, "denominator" -> d.asJson)

  /** The corpus's `preprod-conway-v10.json` without its cost models, which no script of the simple
    * transfer needs, and `preprod-conway.json` (same provenance).
    */
  private[scarab] val Documents: Map[String, String] = Map(
    EraRef -> Json
      .obj(
        "stability_window" -> 129600.asJson,
        "eras" -> Json.arr(
          Json.obj(
            "start" -> Json.obj("time" -> 0.asJson, "slot" -> 0.asJson, "epoch" -> 0.asJson),
            "end" -> Json.Null,
            "params" -> Json.obj(
              "epoch_size_slots" -> 432000.asJson,
              "slot_length" -> 1000.asJson,
              "era_name" -> "Conway".asJson
            )
          )
        )
      )
      .noSpaces,
    ParamsRef -> Json
      .obj(
        "min_fee_coefficient" -> 44.asJson,
        "min_fee_constant" -> 155381.asJson,
        "min_fee_reference_scripts" -> Json.obj(
          "range" -> 25600.asJson,
          "base" -> ratio(15, 1),
          "multiplier" -> ratio(12, 10)
        ),
        "min_utxo_deposit_coefficient" -> 4310.asJson,
        "max_block_body_size" -> 90112.asJson,
        "max_block_header_size" -> 1100.asJson,
        "max_transaction_size" -> 16384.asJson,
        "max_value_size" -> 5000.asJson,
        "max_reference_scripts_size" -> 204800.asJson,
        "stake_credential_deposit" -> 2000000.asJson,
        "stake_pool_deposit" -> 500000000.asJson,
        "stake_pool_retirement_epoch_bound" -> 18.asJson,
        "stake_pool_pledge_influence" -> ratio(3, 10),
        "min_stake_pool_cost" -> 340000000.asJson,
        "desired_number_of_stake_pools" -> 500.asJson,
        "monetary_expansion" -> ratio(3, 1000),
        "treasury_expansion" -> ratio(2, 10),
        "collateral_percentage" -> 150.asJson,
        "max_collateral_inputs" -> 3.asJson,
        "plutus_cost_models" -> Json.obj(),
        "script_execution_prices" -> Json.obj(
          "mem_price" -> ratio(577, 10000),
          "step_price" -> ratio(721, 10000000)
        ),
        "max_execution_units_per_transaction" -> Json.obj(
          "mem" -> 14000000.asJson,
          "steps" -> BigInt("10000000000").asJson
        ),
        "max_execution_units_per_block" -> Json.obj(
          "mem" -> 62000000.asJson,
          "steps" -> BigInt("20000000000").asJson
        ),
        "stake_pool_voting_thresholds" -> Json.obj(
          "motion_no_confidence" -> ratio(51, 100),
          "committee_normal" -> ratio(51, 100),
          "committee_no_confidence" -> ratio(51, 100),
          "hard_fork_initiation" -> ratio(51, 100),
          "security_voting_threshold" -> ratio(51, 100)
        ),
        "delegate_representative_voting_thresholds" -> Json.obj(
          "motion_no_confidence" -> ratio(51, 100),
          "committee_normal" -> ratio(67, 100),
          "committee_no_confidence" -> ratio(67, 100),
          "update_constitution" -> ratio(6, 10),
          "hard_fork_initiation" -> ratio(75, 100),
          "pp_network_group" -> ratio(6, 10),
          "pp_economic_group" -> ratio(67, 100),
          "pp_technical_group" -> ratio(67, 100),
          "pp_governance_group" -> ratio(75, 100),
          "treasury_withdrawal" -> ratio(67, 100)
        ),
        "constitutional_committee_min_size" -> 7.asJson,
        "constitutional_committee_max_term_length" -> 146.asJson,
        "governance_action_lifetime" -> 6.asJson,
        "governance_action_deposit" -> BigInt("100000000000").asJson,
        "delegate_representative_deposit" -> 500000000.asJson,
        "delegate_representative_max_idle_time" -> 20.asJson,
        "version" -> Json.obj("major" -> 10.asJson, "minor" -> 0.asJson)
      )
      .noSpaces
  )
