// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger

import io.circe.parser.parse
import java.nio.file.{Files, Path}
import munit.FunSuite
import scala.jdk.CollectionConverters.*
import xyz.kd5ujc.scarab.ledger.state.*
import xyz.kd5ujc.scarab.plutus.ScarabEvaluator

/** The Plutus V1 script context against the reference node, case by case.
  *
  * The JSON files in `fixtures/reference/v1-context` hold transactions that `devnet.py v1-context`
  * built and submitted to the reference node (a Haskell cluster, one file per era and protocol
  * version, see `fixtures/reference/README.md`): each with the outputs it reads and what the
  * reference did with it, accepted into a block or refused with its predicate failure. Every case
  * is replayed here at three levels, and the node must decide as the reference did:
  *
  *   - phase 2 (`Phase2.evaluate`): the context of each script is built, or the translation error
  *     the reference names comes out, then the scripts run;
  *   - the transaction rule of the era (LEDGER) over a ledger holding the outputs the case reads;
  *   - the block rule (BBODY) over a block of the transaction: Conway's here, Alonzo's and
  *     Babbage's in the node's `AlonzoBbodySuite` and `BabbageBbodySuite`.
  *
  * Most refusals are matched by containment, not as a whole list: the recorded reference texts are
  * cut at 1,500 characters, so the suite reads from them the one cause they name (the
  * validation-tag mismatch, or the translation error and its source) and requires the Scala rules
  * to give exactly that failure. For those cases it does not check that the reference listed no
  * other failure, nor the encoded reason. The refused `context-errors` submissions are the
  * exception: each records the reference's raw `ApplyTxErr`, and `ContextRefusalReasonSuite` in the
  * node module compares it with the encoded Scala refusal byte for byte. #434 tracks the same for
  * the cases that keep no raw reason (register entry `v1context-refusal-membership`).
  */
class V1ContextSuite extends FunSuite:
  /** What the reference did with a case. */
  private final case class Verdict(accepted: Boolean, text: String):
    /** The context error the reference's refusal names, if it names one. */
    def translation(c: PlutusCase): Option[TranslationError] = V1ContextRefusal.translation(c, text)

    /** The refusal is a disagreement between the validity flag and the outcome of the scripts. */
    def mismatch: Boolean = !accepted && V1ContextRefusal.mismatch(text)

  private final case class Recorded(file: String, plutus: PlutusCase, verdict: Verdict)

  // The same transaction/ledger/block harness also checks the executed binary-DST controls.
  private val directories = Vector(
    Path.of("fixtures/reference/v1-context"),
    Path.of("fixtures/reference/context-errors/submissions"),
    Path.of("fixtures/reference/plutus-boundaries/transactions")
  )

  private val recorded: Vector[Recorded] =
    directories.flatMap { directory =>
      // committed fixtures: a missing directory fails rather than leaving no cases to run
      if !Files.isDirectory(directory) then fail(s"missing committed fixture directory $directory")
      else
        Files
          .list(directory)
          .iterator
          .asScala
          .filter(_.toString.endsWith(".json"))
          .toVector
          .sortBy(_.getFileName.toString)
          .flatMap { path =>
            val cases =
              parse(Files.readString(path)).toOption.flatMap(_.asArray).getOrElse(Vector.empty)
            cases.map { j =>
              val reference = j.hcursor.downField("reference")
              Recorded(
                path.toString,
                PlutusCase.fromJson(j),
                Verdict(
                  reference.get[Boolean]("accepted").toOption.get,
                  reference.get[String]("error").toOption.get
                )
              )
            }
          }
    }

  test("the fixtures cover every era and both verdicts") {
    assert(recorded.nonEmpty, "no recorded cases")
    val eras = recorded.map(_.plutus.protocolMajor).toSet
    assert(Set(7, 8, 9, 10).subsetOf(eras), s"protocol versions covered: $eras")
    assert(recorded.exists(_.verdict.accepted) && recorded.exists(!_.verdict.accepted))
    assert(recorded.exists(r => !r.plutus.parts.isValid))
  }

  private def utxoOf(c: PlutusCase): Map[TxIn, TxOut] = c.spent ++ c.references ++ c.collateral

  // ---- level 1: phase 2 ------------------------------------------------------------------------
  recorded.foreach { r =>
    val c = r.plutus
    test(s"${r.file}: ${c.name}: phase 2 does what the reference did") {
      def runEra[E <: EraTag](
          pp: era.PParams[E],
          tx: era.Tx[era.TxLevel.Top, E],
          asFlat: era.ContextError[E] => TranslationError
      )(using
          era.AlonzoEraPParams[E],
          era.AlonzoEraTx[E],
          era.AlonzoEraUTxO[E],
          era.AlonzoEraScript[E],
          era.EraPlutusContext[E],
          era.ScriptsNeeded[E] =:= era.AlonzoScriptsNeeded[E],
          era.StoredTxOut[E]
      ): Either[cats.data.NonEmptyVector[TranslationError], Boolean] =
        val utxo = era.UTxOs.fromStored[E](c.spent ++ c.references).fold(e => fail(s"$e"), identity)
        era.AlonzoPlutusEvaluate
          .collectPlutusScriptsWithContext[E](c.posix, pp, tx, utxo) match
          case Left(es) =>
            Left(
              cats.data
                .NonEmptyVector(
                  es.head,
                  es.tail.toVector
                )
                .map {
                  case era.CollectError.BadTranslation(err) => asFlat(err)
                  case other => fail(s"unexpected collect error: $other")
                }
            )
          case Right(pwcs) =>
            given xyz.kd5ujc.scarab.plutus.ScriptEvaluator[cats.Id] = ScarabEvaluator.default
            given cats.mtl.Raise[cats.Id, era.ScriptVerdictUnavailable] =
              new cats.mtl.Raise[cats.Id, era.ScriptVerdictUnavailable]:
                def functor: cats.Functor[cats.Id] = cats.Functor[cats.Id]
                def raise[E2 <: era.ScriptVerdictUnavailable, A](e: E2): cats.Id[A] =
                  fail(s"unavailable: $e")
            val passed = era.PlutusEvaluation.evalPlutusScripts[cats.Id](pwcs) match
              case era.ScriptResult.Passes(_)   => true
              case era.ScriptResult.Fails(_, _) => false
            Right(passed)
      val outcome =
        if c.protocolMajor >= 9 then
          val pp = era.PParams[Conway](
            era.conway.ConwayPParams.fromStored(c.params).fold(e => fail(s"$e"), identity)
          )
          runEra[Conway](
            pp,
            c.conwayTx,
            e =>
              era.EraLedgerRun
                .flatCollect(era.CollectError.BadTranslation(e))
                .getOrElse(fail(s"unexpected error: $e"))
          )
        else if c.protocolMajor >= 7 then
          val pp = era.PParams[Babbage](
            era.babbage.BabbagePParams.fromStored(c.params).fold(e => fail(s"$e"), identity)
          )
          runEra[Babbage](pp, c.babbageTx, era.babbage.BabbageTestKit.flatContextError)
        else
          val pp = era.PParams[Alonzo](
            era.alonzo.AlonzoPParams.fromStored(c.params).fold(e => fail(s"$e"), identity)
          )
          runEra[Alonzo](pp, c.alonzoTx, era.alonzo.AlonzoTestKit.flatContextError)
      r.verdict.translation(c) match
        case Some(error) =>
          assertEquals(
            outcome,
            Left(cats.data.NonEmptyVector.one(error))
          )
        // the reference accepts a transaction whose flag agrees with the scripts' outcome
        case None => assertEquals(outcome, Right(r.verdict.accepted == c.parts.isValid))
    }
  }

  // ---- level 2: the transaction rule ---------------------------------------------------------------
  /** The refusal the reference gave, as Conway's era LEDGER gives it: its failures in the
    * reference's order. A translation's failure is compared through the projection of the era's
    * collection error onto the translation error the fixture names (`EraLedgerRun.flatCollect`).
    */
  private def eraRefusalOf(
      c: PlutusCase,
      r: Verdict,
      failures: Vector[era.rules.LedgerPredFailure[Conway]]
  ): Unit =
    import era.rules.{
      ConwayLedgerPredFailure as L,
      ConwayUtxoPredFailure as U,
      ConwayUtxosPredFailure as S,
      ConwayUtxowPredFailure as W
    }
    r.translation(c) match
      case Some(error) =>
        // one level at a time, each at Conway's types
        val utxow: Option[W[Conway]] = failures match
          case Vector(L.ConwayUtxowFailure(w)) => Some(w)
          case _                               => None
        val utxo: Option[U[Conway]] = utxow.collect { case W.UtxoFailure(u) => u }
        val utxos: Option[S[Conway]] = utxo.collect { case U.UtxosFailure(f) => f }
        utxos match
          case Some(S.CollectErrors(es)) if es.tail.isEmpty =>
            val collected: era.CollectError[Conway] = es.head
            assertEquals(
              era.EraLedgerRun.flatCollect(collected),
              Some(error)
            )
          case _ => fail(s"not the reference's translation refusal: $failures")
      case None =>
        assert(r.mismatch, r.text)
        failures match
          case Vector(
                L.ConwayUtxowFailure(
                  W.UtxoFailure(U.UtxosFailure(S.ValidationTagMismatch(flag, _)))
                )
              ) =>
            assertEquals(flag == era.IsPhase2Valid.Phase2Valid, c.parts.isValid)
          case other => fail(s"not a validation tag mismatch: $other")

  /** The refusal the reference gave, as the era LEDGER of Alonzo or Babbage gives it: UTXOS's
    * failure alone, one level at a time at the era's types, then its collection's one translation
    * error, projected onto the error the fixture names by the era's own projection
    * (`AlonzoTestKit.flatContextError`, `BabbageTestKit.flatContextError`), or its tag mismatch.
    */
  private def preConwayRefusalOf(
      c: PlutusCase,
      r: Verdict,
      utxos: Option[
        Either[era.rules.AlonzoUtxosPredFailure[Alonzo], era.rules.AlonzoUtxosPredFailure[Babbage]]
      ]
  ): Unit =
    import era.rules.AlonzoUtxosPredFailure as S
    r.translation(c) match
      case Some(error) =>
        val translated: Option[TranslationError] = utxos match
          case Some(Left(S.CollectErrors(es))) if es.tail.isEmpty  => alonzoTranslation(es.head)
          case Some(Right(S.CollectErrors(es))) if es.tail.isEmpty => babbageTranslation(es.head)
          case _                                                   => None
        assertEquals(translated, Some(error), s"not the reference's translation refusal: $utxos")
      case None =>
        assert(r.mismatch, r.text)
        val flag = utxos match
          case Some(Left(S.ValidationTagMismatch(f, _)))  => f
          case Some(Right(S.ValidationTagMismatch(f, _))) => f
          case other => fail(s"not a validation tag mismatch: $other")
        assertEquals(flag == era.IsPhase2Valid.Phase2Valid, c.parts.isValid)

  private def alonzoTranslation(e: era.CollectError[Alonzo]): Option[TranslationError] = e match
    case era.CollectError.BadTranslation(cause) =>
      Some(era.alonzo.AlonzoTestKit.flatContextError(cause))
    case _ => None

  private def babbageTranslation(e: era.CollectError[Babbage]): Option[TranslationError] = e match
    case era.CollectError.BadTranslation(cause) =>
      Some(era.babbage.BabbageTestKit.flatContextError(cause))
    case _ => None

  /** UTXOS's failure in Alonzo's refusal, if it is the refusal's one failure. */
  private def alonzoUtxos(
      failures: Vector[era.rules.ShelleyLedgerPredFailure[Alonzo]]
  ): Option[era.rules.AlonzoUtxosPredFailure[Alonzo]] =
    import era.rules.{AlonzoUtxoPredFailure as U, ShelleyLedgerPredFailure as L}
    def utxow(w: era.rules.AlonzoUtxowPredFailure[Alonzo]) = w match
      case era.rules.AlonzoUtxowPredFailure.ShelleyInAlonzoUtxowPredFailure(f) => shelleyW(f)
      case _                                                                   => None
    def shelleyW(w: era.rules.ShelleyUtxowPredFailure[Alonzo]) = w match
      case era.rules.ShelleyUtxowPredFailure.UtxoFailure(u) => utxo(u)
      case _                                                => None
    def utxo(u: U[Alonzo]) = u match
      case U.UtxosFailure(f) => Some(f)
      case _                 => None
    failures match
      case Vector(L.UtxowFailure(w)) => utxow(w)
      case _                         => None

  /** UTXOS's failure in Babbage's refusal, if it is the refusal's one failure. */
  private def babbageUtxos(
      failures: Vector[era.rules.ShelleyLedgerPredFailure[Babbage]]
  ): Option[era.rules.AlonzoUtxosPredFailure[Babbage]] =
    import era.rules.{
      AlonzoUtxoPredFailure as A,
      BabbageUtxoPredFailure as U,
      ShelleyLedgerPredFailure as L
    }
    def utxow(w: era.rules.BabbageUtxowPredFailure[Babbage]) = w match
      case era.rules.BabbageUtxowPredFailure.UtxoFailure(u) => utxo(u)
      case _                                                => None
    def utxo(u: U[Babbage]) = u match
      case U.AlonzoInBabbageUtxoPredFailure(a) => alonzo(a)
      case _                                   => None
    def alonzo(a: A[Babbage]) = a match
      case A.UtxosFailure(f) => Some(f)
      case _                 => None
    failures match
      case Vector(L.UtxowFailure(w)) => utxow(w)
      case _                         => None

  /** The era LEDGER of Alonzo or Babbage on the case's transaction as the pool judges it
    * ([[era.PreConwayPool.judge]]), read by the era's decoder from its original parts, from a
    * ledger holding the outputs the case reads: its failures, or the state after it.
    */
  private def preConwayTx[E <: EraTag](c: PlutusCase)(using
      ShelleyBasedEra[E],
      era.PreConwayPool.Of[E]
  ): Either[Vector[era.rules.ShelleyLedgerPredFailure[E]], LedgerState[E]] =
    era.PreConwayPool
      .judge[E](
        Build.funded(Build.nes[E](5, c.params), utxoOf(c)),
        c.params,
        c.parts
      )
      .map(_._1)

  /** Conway's era LEDGER on the case's transaction, read by Conway's decoder from its original
    * parts.
    */
  private def conwayTx(c: PlutusCase) =
    val nes = Build.funded(Build.nes[Conway](5, c.params), utxoOf(c))
    era.conway.ConwayTestKit.eraVerdict(nes, c.conwayTx, TestLedger.env)

  recorded.foreach { r =>
    val c = r.plutus
    test(s"${r.file}: ${c.name}: the transaction rule of the era does what the reference did") {
      if c.protocolMajor >= 9 then
        conwayTx(c) match
          case Right(_) =>
            assert(
              r.verdict.accepted,
              s"the node accepts what the reference refused: ${r.verdict.text}"
            )
          case Left(failures) =>
            assert(!r.verdict.accepted, s"the node refuses what the reference accepted: $failures")
            eraRefusalOf(c, r.verdict, failures)
      else
        val utxos: Either[Option[
          Either[era.rules.AlonzoUtxosPredFailure[Alonzo], era.rules.AlonzoUtxosPredFailure[
            Babbage
          ]]
        ], LedgerState[?]] =
          if c.protocolMajor >= 7 then
            preConwayTx[Babbage](c).left.map(fs => babbageUtxos(fs).map(u => Right(u)))
          else preConwayTx[Alonzo](c).left.map(fs => alonzoUtxos(fs).map(u => Left(u)))
        utxos match
          case Right(_) =>
            assert(
              r.verdict.accepted,
              s"the node accepts what the reference refused: ${r.verdict.text}"
            )
          case Left(failure) =>
            assert(!r.verdict.accepted, s"the node refuses what the reference accepted: $failure")
            preConwayRefusalOf(c, r.verdict, failure)
    }
  }

  // ---- level 3: a block ---------------------------------------------------------------------------

  // the blocks of the Alonzo and Babbage cases are the era runs' in the node's
  // `AlonzoBbodySuite` and `BabbageBbodySuite` (`PreConwayBbodySuite`), each accepted or refused
  // as the reference did
  recorded.filter(_.plutus.protocolMajor >= 9).foreach { r =>
    val c = r.plutus
    test(
      s"${r.file}: ${c.name}: a block of the transaction is accepted or refused as the reference did"
    ) {
      // a block of the transaction on Conway's era run, as the node applies Conway blocks, its
      // refusal the reference's, as the era LEDGER gives it
      val nes = Build.funded(Build.nes[Conway](5, c.params), utxoOf(c))
      era.conway.ConwayTestKit.eraBbody(nes, c.conwayTx, TestLedger.env) match
        case Right(_) => assert(r.verdict.accepted, "accepted a block the reference refused")
        case Left(failures) =>
          assert(!r.verdict.accepted, s"refused a block the reference accepted: $failures")
          eraRefusalOf(c, r.verdict, era.conway.ConwayTestKit.ledgersFailures(failures))
    }
  }
