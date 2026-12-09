// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger

import cats.data.{NonEmptyList, NonEmptyVector}
import cats.syntax.all.*
import java.nio.file.Files
import munit.FunSuite
import scala.jdk.CollectionConverters.*
import xyz.kd5ujc.scarab.ledger.era.{
  AlonzoContextError,
  AlonzoEraUTxO,
  AsItem,
  AsIxItem,
  BabbageContextError,
  CollectError as EraCollectError,
  EraTx,
  EraTxBody,
  TxLevel,
  UTxO
}
import xyz.kd5ujc.scarab.ledger.era.conway.{
  ConwayContextError,
  ConwayPlutusPurpose,
  ConwayTx,
  ConwayUTxO
}
import xyz.kd5ujc.scarab.ledger.era.rules.ConwayPhase2
import xyz.kd5ujc.scarab.ledger.state.{Conway, ShelleyBasedEra}
import xyz.kd5ujc.scarab.node.ntc.FlatRecordings
import xyz.kd5ujc.scarab.node.tools.PlutusCases
import xyz.kd5ujc.scarab.plutus.PlutusLanguage
import xyz.kd5ujc.scarab.protocol.StateLayout

/** The case files `--plutus-cases` writes of a Conway transaction, from the era's observation
  * (`ConwayPhase2.Observation`, `PlutusCases.observeConway`, #85), are those the flat observation
  * of the same transaction writes (`Phase2.Observation`, `PlutusCases.observe`), byte for byte, on
  * every recorded Plutus case Conway's decoder reads (`fixtures/preview/plutus`, 40 of its 45):
  * with their scripts evaluated, and with their collection failed, each failure the era's
  * collection names given as the flat collection names it (`ConwayPhase2.storedErrors`) from the
  * flat transaction read on its own. The era observation's case files are also held to their bytes
  * as recorded before the flat Conway UTXO, UTXOW and UTXOS were deleted
  * (`fixtures/conway-flat-refusals/plutus-case-files.jsonl`, #85's item 7152417866), so that the
  * failures' text the case files carry stays the flat collection's.
  */
class ConwayPlutusCasesSuite extends FunSuite:
  private given ShelleyBasedEra[Conway] = ShelleyBasedEra.SConway
  private val t = EraTx.conway
  private val b = EraTxBody.conway
  private given t.bodyOf.Level[TxLevel.Top] = t.bodyOf.top

  /** A recorded case read by Conway's decoder, judged in a ledger holding its outputs. */
  private final case class Read(
      c: PlutusCase,
      tx: era.Tx[TxLevel.Top, Conway],
      ls: state.LedgerState[Conway]
  )

  private lazy val read: Vector[Read] = PlutusCase.all.flatMap { c =>
    ConwayTx
      .decode(c.parts, StateLayout.Node11_1)
      .toOption
      .map { tx =>
        val ls = state.Build
          .funded(
            state.Build.nes[Conway]((c.slot / PreviewConwayWorld.epochLength).toLong, c.params),
            c.spent ++ c.references ++ c.collateral
          )
          .es
          .ls
        Read(c, tx, ls)
      }
  }

  /** The case files of `observations`, by name, written through `record`, each kind kept. */
  private def cases[O](observations: Vector[O])(
      record: PlutusCases => O => Unit
  ): Map[String, String] =
    val dir = Files.createTempDirectory("conway-plutus-cases")
    try
      val recorder = PlutusCases(dir, perKind = Int.MaxValue, max = Int.MaxValue)
      observations.foreach(record(recorder))
      assertEquals(recorder.failed(), Vector.empty)
      Files
        .list(dir)
        .iterator()
        .asScala
        .map(f => f.getFileName.toString -> Files.readString(f))
        .toMap
    finally
      Files.list(dir).iterator().asScala.foreach(Files.delete)
      Files.delete(dir)

  private val clock: PosixClock = PosixClock.Total(slot => slot * 1000)

  test("every recorded Conway case, evaluated: the era observation writes a case file") {
    val outcome = Phase2.Outcome.Passed(Phase2.Report(Vector.empty))
    val obs =
      read.map(r => ConwayPhase2.observation(r.tx, r.ls, r.c.slot, Some(clock), Right(outcome)))
    val written = cases(obs)(_.observeConway)
    assertEquals(written.size, read.size)
  }

  /** The failures of a collection of `r` 's scripts this suite names, each from what the
    * transaction holds: every context error, a certificate's and a pointer's where the transaction
    * has them, and the votes' and proposals'.
    */
  private def uncollected(
      r: Read
  ): (NonEmptyList[EraCollectError[Conway]], NonEmptyVector[String]) =
    val body = t.body[TxLevel.Top](r.tx)
    val certs = b.certs[TxLevel.Top](body).headOption.map { cert =>
      val rendered = cert match
        case xyz.kd5ujc.scarab.ledger.era.conway.ConwayTxCert
              .ConwayTxCertDeleg(era.ConwayDelegCert.ConwayRegCert(c, dep)) =>
          s"Register(${rules.Convert.back(c)},${dep.map(_.value)})"
        case xyz.kd5ujc.scarab.ledger.era.conway.ConwayTxCert
              .ConwayTxCertDeleg(era.ConwayDelegCert.ConwayUnRegCert(c, ref)) =>
          s"Unregister(${rules.Convert.back(c)},${ref.map(_.value)})"
        case xyz.kd5ujc.scarab.ledger.era.conway.ConwayTxCert
              .ConwayTxCertDeleg(era.ConwayDelegCert.ConwayDelegCert(c, to)) =>
          val (p, d) = to match
            case era.Delegatee.DelegStake(h) => (Some(h.bytes), None)
            case era.Delegatee.DelegVote(v)  => (None, Some(rules.Convert.drepBack(v)))
            case era.Delegatee.DelegStakeVote(h, v) =>
              (Some(h.bytes), Some(rules.Convert.drepBack(v)))
          s"Delegate(${rules.Convert.back(c)},$p,$d,None)"
        case xyz.kd5ujc.scarab.ledger.era.conway.ConwayTxCert.ConwayTxCertDeleg(
              era.ConwayDelegCert.ConwayRegDelegCert(c, to, dep)
            ) =>
          val (p, d) = to match
            case era.Delegatee.DelegStake(h) => (Some(h.bytes), None)
            case era.Delegatee.DelegVote(v)  => (None, Some(rules.Convert.drepBack(v)))
            case era.Delegatee.DelegStakeVote(h, v) =>
              (Some(h.bytes), Some(rules.Convert.drepBack(v)))
          s"Delegate(${rules.Convert.back(c)},$p,$d,${Some(dep.value)})"
        case xyz.kd5ujc.scarab.ledger.era.conway.ConwayTxCert
              .ConwayTxCertPool(era.PoolCert.RegPool(ps)) =>
          s"RegisterPool(${rules.Convert.poolParamsBack(ps)})"
        case xyz.kd5ujc.scarab.ledger.era.conway.ConwayTxCert
              .ConwayTxCertPool(era.PoolCert.RetirePool(h, ep)) =>
          s"RetirePool(${h.bytes},${ep.toBigInt})"
        case xyz.kd5ujc.scarab.ledger.era.conway.ConwayTxCert
              .ConwayTxCertGov(era.ConwayGovCert.ConwayRegDRep(c, dep, a)) =>
          s"RegisterDRep(${rules.Convert.back(c)},${dep.value},$a)"
        case xyz.kd5ujc.scarab.ledger.era.conway.ConwayTxCert
              .ConwayTxCertGov(era.ConwayGovCert.ConwayUnRegDRep(c, ref)) =>
          s"UnregisterDRep(${rules.Convert.back(c)},${ref.value})"
        case xyz.kd5ujc.scarab.ledger.era.conway.ConwayTxCert
              .ConwayTxCertGov(era.ConwayGovCert.ConwayUpdateDRep(c, a)) =>
          s"UpdateDRep(${rules.Convert.back(c)},$a)"
        case xyz.kd5ujc.scarab.ledger.era.conway.ConwayTxCert.ConwayTxCertGov(
              era.ConwayGovCert.ConwayAuthCommitteeHotKey(cold, hot)
            ) =>
          s"CommitteeAuthorize(${rules.Convert.back(cold)},${rules.Convert.back(hot)})"
        case xyz.kd5ujc.scarab.ledger.era.conway.ConwayTxCert.ConwayTxCertGov(
              era.ConwayGovCert.ConwayResignCommitteeColdKey(cold, a)
            ) =>
          s"CommitteeResign(${rules.Convert.back(cold)},$a)"
      EraCollectError.BadTranslation[Conway](
        ConwayContextError.CertificateNotSupported(cert)
      ) -> s"certificate $rendered in this language's script context"
    }
    val votes =
      val vp = b.votingProcedures[TxLevel.Top](body)
      Option.when(vp.unVotingProcedures.nonEmpty)(
        EraCollectError.BadTranslation[Conway](
          ConwayContextError.VotingProceduresFieldNotSupported(vp)
        ) -> TranslationError
          .VotingProceduresFieldNotSupported(
            vp.unVotingProcedures.toVector.map((v, vs) => v -> vs.toVector)
          )
          .message
      )
    val proposals =
      val ps = b.proposalProcedures[TxLevel.Top](body).toVector
      Option.when(ps.nonEmpty)(
        EraCollectError.BadTranslation[Conway](
          ConwayContextError.ProposalProceduresFieldNotSupported(
            b.proposalProcedures[TxLevel.Top](body)
          )
        ) -> TranslationError.ProposalProceduresFieldNotSupported(ps.map(_.read)).message
      )
    def babbage(error: BabbageContextError[Conway]) =
      EraCollectError.BadTranslation[Conway](ConwayContextError.BabbageContextError(error))
    def alonzo(error: AlonzoContextError[Conway]) =
      babbage(BabbageContextError.AlonzoContextError(error))
    val input = b.inputs[TxLevel.Top](body).min
    val pointer = t.witsOf.rdmrsTxWits(t.wits[TxLevel.Top](r.tx)).entries.keys.headOption
    val pairs = Vector(
      EraCollectError.NoCostModel[Conway](PlutusLanguage.V2) ->
        s"no cost model for ${PlutusLanguage.V2}",
      EraCollectError.NoWitness[Conway](r.c.txId) -> s"script ${r.c.txId.hex} is missing",
      alonzo(AlonzoContextError.TranslationLogicMissingInput(input)) ->
        TranslationError.UnresolvedInput(input).message,
      alonzo(AlonzoContextError.TimeTranslationPastHorizon(TranslationError.NoClockSample(9))) ->
        TranslationError.NoClockSample(9).message,
      babbage(BabbageContextError.InlineDatumsNotSupported(TxOutSource.TxOutFromOutput(0))) ->
        TranslationError.InlineDatumsNotSupported(TxOutSource.TxOutFromOutput(0)).message,
      babbage(
        BabbageContextError.ReferenceScriptsNotSupported(TxOutSource.TxOutFromInput(input))
      ) ->
        TranslationError.ReferenceScriptsNotSupported(TxOutSource.TxOutFromInput(input)).message,
      babbage(BabbageContextError.ReferenceInputsNotSupported(b.inputs[TxLevel.Top](body).toSet)) ->
        TranslationError.ReferenceInputsNotSupported(b.inputs[TxLevel.Top](body).toSet).message,
      babbage(BabbageContextError.ByronTxOutInContext(TxOutSource.TxOutFromOutput(1))) ->
        TranslationError.ByronTxOutInContext(TxOutSource.TxOutFromOutput(1)).message,
      EraCollectError.BadTranslation[Conway](
        ConwayContextError.ReferenceInputsNotDisjointFromInputs(NonEmptyVector.one(input))
      ) ->
        TranslationError
          .ReferenceInputsNotDisjointFromInputs(NonEmptyVector.one(input))
          .message,
      EraCollectError.BadTranslation[Conway](
        ConwayContextError.TreasuryDonationFieldNotSupported(state.Coin(7))
      ) -> TranslationError.TreasuryDonationFieldNotSupported(7).message,
      EraCollectError.BadTranslation[Conway](
        ConwayContextError.CurrentTreasuryFieldNotSupported(state.Coin(8))
      ) -> TranslationError.CurrentTreasuryFieldNotSupported(8).message
    ) ++ pointer.map(p =>
      babbage(BabbageContextError.RedeemerPointerPointsToNothing(p)) ->
        TranslationError.RedeemerPointerPointsToNothing(p.tag, p.ix.value).message
    ) ++ certs ++ votes ++ proposals
    val errors = NonEmptyList.fromList(pairs.map(_._1).toList).getOrElse(fail("no failure"))
    val expected = NonEmptyVector.fromVector(pairs.map(_._2)).getOrElse(fail("no failure"))
    (errors, expected)

  test(
    "every recorded Conway case, not collected: the era's failures named in stored form"
  ) {
    val obs = read.map { r =>
      val (errors, expected) = uncollected(r)
      val era = ConwayPhase2.observation(r.tx, r.ls, r.c.slot, Some(clock), Left(errors))
      assertEquals(era.params, r.c.params, r.c.name)
      assertEquals(
        ConwayPhase2.storedErrors(era, errors).toList.map(_.toOption),
        expected.toList.map(Option(_)),
        r.c.name
      )
      era
    }
    val written = cases(obs)(_.observeConway)
    assertEquals(written.size, read.size)
  }

  /** The failures of a collection of `r` 's scripts that name each purpose its scripts need: no
    * redeemer for it, and no context for it, in the order of the purposes; none where its scripts
    * need none.
    */
  private def purposeErrors(r: Read): Option[NonEmptyList[EraCollectError[Conway]]] =
    val u = summon[AlonzoEraUTxO[Conway]]
    val toAsItem = ConwayPlutusPurpose.hoistPlutusPurpose[AsIxItem, AsItem](
      [ix, it] => (a: AsIxItem[ix, it]) => AsIxItem.toAsItem(a)
    )
    val utxo: UTxO[Conway] =
      ConwayUTxO
        .fromStored(r.ls.utxo.utxo.utxo.toMap)
        .fold(e => fail(s"${r.c.name}: $e"), identity)
    val needed = u.getScriptsNeeded[TxLevel.Top](utxo, t.body[TxLevel.Top](r.tx))(using
      u.txOf.bodyOf.top
    )
    val purposes = needed.unAlonzoScriptsNeeded.map((p, _) => toAsItem(p))
    NonEmptyList.fromList(
      purposes.toList.flatMap(p =>
        List(
          EraCollectError.NoRedeemer[Conway](p),
          EraCollectError.BadTranslation[Conway](ConwayContextError.PlutusPurposeNotSupported(p))
        )
      )
    )

  test(
    "every recorded Conway case: every needed purpose has a stored representation"
  ) {
    val u = summon[AlonzoEraUTxO[Conway]]
    read.foreach { r =>
      val era = ConwayPhase2.observation(
        r.tx,
        r.ls,
        r.c.slot,
        None,
        Right(Phase2.Outcome.Passed(Phase2.Report(Vector.empty)))
      )
      val errors = purposeErrors(r)
      val utxo: UTxO[Conway] =
        ConwayUTxO
          .fromStored(r.ls.utxo.utxo.utxo.toMap)
          .fold(e => fail(s"${r.c.name}: $e"), identity)
      val needed = u.getScriptsNeeded[TxLevel.Top](utxo, t.body[TxLevel.Top](r.tx))(using
        u.txOf.bodyOf.top
      )
      val stored = errors.fold(Vector.empty)(ConwayPhase2.storedErrors(era, _).toList.toVector)
      assertEquals(
        stored.count(_.exists(_.startsWith("no redeemer for "))),
        needed.unAlonzoScriptsNeeded.size,
        r.c.name
      )
      assertEquals(
        stored.count(_.exists(_.startsWith("purpose "))),
        needed.unAlonzoScriptsNeeded.size,
        r.c.name
      )
      assertEquals(stored.count(_.isLeft), 0, r.c.name)
    }
  }

  /** The era observations' case files of every recorded case ([[cases]]), each set by its name:
    * with the scripts evaluated (`evaluated/`), with the collection failed by every failure of
    * [[uncollected]] (`uncollected/`), and by those of [[purposeErrors]] (`purposes/`), each case
    * file by `<set>/<its name>`.
    */
  private lazy val eraCaseFiles: Map[String, String] =
    def set(name: String, outcomes: Vector[(Read, ConwayPhase2.Observation)]) =
      cases(outcomes.map(_._2))(_.observeConway).map((file, text) => s"$name/$file" -> text)
    def observed(r: Read, outcome: Either[NonEmptyList[EraCollectError[Conway]], Phase2.Outcome]) =
      r -> ConwayPhase2.observation(r.tx, r.ls, r.c.slot, Some(clock), outcome)
    val passed = Phase2.Outcome.Passed(Phase2.Report(Vector.empty))
    set("evaluated", read.map(observed(_, Right(passed)))) ++
      set("uncollected", read.map(r => observed(r, Left(uncollected(r)._1)))) ++
      set("purposes", read.flatMap(r => purposeErrors(r).map(es => observed(r, Left(es)))))

  test("the era observations' case files are the recorded bytes, every one, each once") {
    // the case files' bytes, recorded before the flat Conway UTXO, UTXOW and UTXOS were deleted,
    // when the flat observation's equalled them (#85's item 7152417866): the failures' text is
    // the flat collection's, through `ConwayPhase2.storedErrors`
    val recorded = FlatRecordings.plutusCaseFiles
    assertEquals(
      eraCaseFiles.view.mapValues(text => FlatRecordings.digest(text.getBytes("UTF-8"))).toMap,
      recorded
    )
    assertEquals(recorded.size, 3 * read.size - read.count(r => purposeErrors(r).isEmpty))
  }

  test(
    "the pinned case files name certificates, purposes of each kind needed, votes and proposals"
  ):
    // the text `ConwayTxCert.toStored` and `ConwayPhase2.storedPurposes` give, which the
    // pin above would otherwise hold of no case
    val texts = eraCaseFiles.toVector
    def named(set: String, what: String) =
      texts.count((file, text) => file.startsWith(s"$set/") && text.contains(what))
    Vector(
      "uncollected" -> "; certificate ",
      "uncollected" -> "voting procedures in a Plutus V1 or V2 script context",
      "uncollected" -> "proposal procedures in a Plutus V1 or V2 script context",
      "purposes" -> "translation no redeemer for Spending(",
      "purposes" -> "; purpose Spending(",
      "purposes" -> "Minting(",
      "purposes" -> "Certifying(",
      "purposes" -> "Rewarding(",
      "purposes" -> "Voting(",
      "purposes" -> "Proposing("
    ).foreach((set, what) => assert(named(set, what) > 0, s"no case file of $set names $what"))
