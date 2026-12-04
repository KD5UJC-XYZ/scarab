// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.era.rules

import cats.{Eval, Id, Monad}
import cats.data.Chain
import cats.mtl.{Ask, Raise, Stateful, Tell}
import cats.syntax.all.*
import scala.annotation.unused
import xyz.kd5ujc.scarab.crypto.bls.Committee
import xyz.kd5ujc.scarab.ledger.{
  LedgerDefect,
  LedgerFailure,
  LeiosCertificationDefect,
  Nonce,
  TranslationError,
  Verdicts
}
import xyz.kd5ujc.scarab.ledger.era.*
import xyz.kd5ujc.scarab.ledger.era.dijkstra.{DijkstraEraPParams, Milliseconds32}
import xyz.kd5ujc.scarab.ledger.rules.{Globals, Judge, Sts, Test, focus}
import xyz.kd5ujc.scarab.ledger.state.{
  ChainAccountState,
  Dijkstra,
  EbAnnouncement,
  EpochNo,
  LeiosCommittee,
  NewEpochState,
  SnapShots,
  UnitInterval
}
import xyz.kd5ujc.scarab.plutus.{ScriptDecoder, ScriptEvaluator}

// BBODY of Dijkstra as the Leios build writes it (cardano-ledger 2db03976,
// `eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Rules/Bbody.hs`), with the predicates of
// Shelley's, Alonzo's and Conway's BBODY it runs (`Bbody.scala`): the body's size and hash against
// its header's, the header's highest supported major version, LEDGERS, the block's execution units
// and reference scripts, its Peras certificate, its Leios certificate (LEIOSCERT,
// `DijkstraLeiosCert.scala`), the announcement its header makes recorded, and the block counted for
// its issuer.

/** `BbodyEnv` of Dijkstra (`Dijkstra/Rules/Bbody.hs:103-107`, cardano-ledger 2db03976, bd3b8ec11):
  * the parameters in force, the chain's account and the Leios committee
  * ([[LeiosCertEnv.leiosCommittee]]: decoded where LEIOSCERT checks a signature, or the defect of
  * its decoding).
  */
final case class DijkstraBbodyEnv(
    bbodyPp: PParams[Dijkstra],
    bbodyAccount: ChainAccountState,
    leiosCommittee: Eval[Either[LeiosCertificationDefect, Committee]]
)

object DijkstraBbodyEnv:
  /** The environment of the parameters, the account and a seated committee, decoded where LEIOSCERT
    * reads it ([[DijkstraLeiosCert.committee]]), once.
    */
  def of(
      pp: PParams[Dijkstra],
      account: ChainAccountState,
      seated: Either[LeiosCertificationDefect, LeiosCommittee]
  ): DijkstraBbodyEnv =
    DijkstraBbodyEnv(pp, account, Eval.later(seated.flatMap(DijkstraLeiosCert.committee)))

/** BBODY of Dijkstra (`Dijkstra/Rules/Bbody.hs`, cardano-ledger 2db03976). */
object DijkstraBbody:
  /** `validatePerasCert` (`Dijkstra/BlockBody/Internal.hs:242-248`, cardano-ledger 2db03976): the
    * build's placeholder, which refuses every certificate, so that no block carries one.
    */
  def validatePerasCert(@unused nonce: Nonce, @unused cert: PerasCert): Boolean = false

  private val bb = EraBlockBody.dijkstra
  private val p = ConwayEraPParams.dijkstra
  private given BothLevels[TxLevel.Top] = BothLevels.Top
  private val dp = DijkstraEraPParams.dijkstra

  private def param[A](lens: monocle.Lens[PParamsHKD[Identity, Dijkstra], A])(
      pp: PParams[Dijkstra]
  ): A = PParams.lensHKD[Dijkstra].andThen(lens).get(pp)

  /** `ppLeiosQuorumStakeThresholdL` (`Dijkstra/PParams.hs`, cardano-ledger 2db03976). */
  def leiosQuorumStakeThreshold(pp: PParams[Dijkstra]): UnitInterval =
    param(dp.hkdLeiosQuorumStakeThresholdL[Identity])(pp)

  /** `ppLeiosAnnouncementPeriodLengthL`. */
  def leiosAnnouncementPeriodLength(pp: PParams[Dijkstra]): Milliseconds32 =
    param(dp.hkdLeiosAnnouncementPeriodLengthL[Identity])(pp)

  /** `ppLeiosVotePeriodLengthL`. */
  def leiosVotePeriodLength(pp: PParams[Dijkstra]): Milliseconds32 =
    param(dp.hkdLeiosVotePeriodLengthL[Identity])(pp)

  /** `ppLeiosDiffusionPeriodLengthL`. */
  def leiosDiffusionPeriodLength(pp: PParams[Dijkstra]): Milliseconds32 =
    param(dp.hkdLeiosDiffusionPeriodLengthL[Identity])(pp)

  /** The committee of the set snapshot (`esSnapshotsL . ssStakeSetL . ssLeiosCommitteeL`), the one
    * the Leios layout's snapshots hold; the 11.1 layout holds none, and its Dijkstra state is none
    * the Leios build holds ([[LeiosCertificationDefect.CommitteeOfNode11_1]]).
    */
  def setCommittee(nes: NewEpochState[Dijkstra]): Either[LeiosCertificationDefect, LeiosCommittee] =
    nes.es.snapshots.layout match
      case SnapShots.Layout.Leios(_, _, _, set) => Right(set)
      case SnapShots.Layout.Node11_1 => Left(LeiosCertificationDefect.CommitteeOfNode11_1)

  /** `mkDijkstraBlockEnv` (`Cardano/Ledger/Dijkstra.hs:131-140`, cardano-ledger 2db03976, 552221cf7
    * and 88b6fb0c6): BBODY's environment of a state, the one the block is ticked to: its current
    * parameters, its chain account and its set snapshot's committee ([[setCommittee]]), decoded
    * where LEIOSCERT reads it ([[DijkstraLeiosCert.committee]]). A caller that keeps committees
    * decoded gives its own instead.
    */
  def mkDijkstraBlockEnv(nes: NewEpochState[Dijkstra]): DijkstraBbodyEnv =
    DijkstraBbodyEnv.of(nes.es.ls.utxo.gov.cgsCurPParams, nes.es.chainAccount, setCommittee(nes))

  /** `dijkstraBbodyTransition` (`Dijkstra/Rules/Bbody.hs:416-504`, cardano-ledger 2db03976), every
    * failure recorded and injected into BBODY's ([[InjectBbodyFailure]]), in the reference's order:
    *   - the body's size and hash against its header's;
    *   - the header's highest supported major version at least the parameters' major
    *     (`HeaderProtVerTooLow`, `:428-438`);
    *   - LEDGERS (`:446-452`), with the header's slot and its epoch (`slotToEpochBoundary`,
    *     `Slot.hs:93-97`), the parameters and the chain's account, on the ledger state and the
    *     proposals, its failures and events embedded ([[EmbedLedgersInBbody]]);
    *   - the block's execution units within `maxBlockExUnits` (`:454`);
    *   - the block's reference scripts within `maxRefScriptSizePerBlock` (`:456`), counted as
    *     rc-2026w49 counts them: each transaction's batch, its sub-transactions' included, against
    *     the UTxO set LEDGER judges it on (cardano-ledger cf400247, 84ffad3686 and 24a556573b,
    *     [[DijkstraLedgers.ledgersTransition]]), where 2db03976 counted the top levels' against the
    *     set before LEDGERS and the outputs before each transaction. The reference checks it, and
    *     the execution units, in LEDGERS after each transaction, which refuses the same blocks with
    *     its own failures (`TooManyExUnits`, `BodyRefScriptsSizeTooBig` of
    *     `ConwayLedgersPredFailure`, `Conway/Rules/Ledgers.hs:66-73`), and after the Peras and
    *     Leios checks (d2f3a10505): those failures, their order and LEDGERS stopping at the first
    *     failing transaction (e818d77ecb) are not mirrored;
    *   - a Peras certificate, against the header's previous nonce (`:458-462`);
    *   - the Leios certificate (`:464-488`, cardano-ledger 295d9c750, 835d2863b, f332c8262): none
    *     where the header says the body holds none (`LeiosCertMissing`); with one, no transaction
    *     beside it (`LeiosCertBlockBodyHasTxs`), then, only if nothing was recorded so far, the
    *     announcement of the ledger state before LEDGERS (`LeiosCertWithoutEbAnnouncement`), its
    *     endorser block applied (`LeiosCertEbNotApplied`) and LEIOSCERT on it
    *     ([[DijkstraLeiosCert.leiosCertTransition]]), its failures embedded (`LeiosCertFailure`);
    *
    * then, on the state LEDGERS left, the announcement the header makes recorded, unapplied, with
    * the header's slot and hash, none where it makes none (`lsLastEbAnnouncementL`, `:490-502`,
    * e30fe1606), and the block counted for its issuer (`incrBlocks`, `:504`).
    *
    * The signal is the reference's `LeiosBbodySignal`: a block whose header `H` has the two header
    * classes. The epoch of the slot is `Globals` ' geometry's; one outside `EpochNo` is raised
    * ([[LedgerFailure.Vocab]]), and LEDGERS raises its own defects.
    */
  def dijkstraBbodyTransition[F[_]: Monad, H](
      env: DijkstraBbodyEnv,
      block: Block[H, Dijkstra],
      context: DijkstraUtxoContext,
      verdicts: Verdicts,
      decoder: ScriptDecoder[Id],
      slotToPOSIXTime: BigInt => Either[TranslationError, BigInt]
  )(using
      h: EraBlockHeader[H, Dijkstra],
      l: LeiosEraBlockHeader[H, Dijkstra],
      ask: Ask[F, Globals],
      state: Stateful[F, ShelleyBbodyState[Dijkstra]],
      proposals: Stateful[F, Proposals[Dijkstra]],
      judge: Judge[F, BbodyPredFailure[Dijkstra]],
      events: Tell[F, Chain[BbodyEvent[Dijkstra]]],
      evaluator: ScriptEvaluator[F],
      unavailable: Raise[F, ScriptVerdictUnavailable],
      stateDefect: Raise[F, UtxoStateDefect],
      defect: Raise[F, LedgerDefect],
      poolDefect: Raise[F, PoolDefect],
      govDefect: Raise[F, GovDefect],
      leiosDefect: Raise[F, LeiosCertificationDefect],
      deferral: Phase2Deferral[F, Dijkstra]
  ): F[Unit] =
    val embed = EmbedLedgersInBbody.dijkstra
    val pp = env.bbodyPp
    val protVer = p.ppProtocolVersionL.get(pp)
    val blockBody = block.blockBody
    val txs = bb.txSeqBlockBody(blockBody)
    def test[A](check: Test[A])(using inject: InjectBbodyFailure[A, Dijkstra]): F[Unit] =
      Sts.runTest[F, BbodyPredFailure[Dijkstra]](check.leftMap(_.map(inject.injectFailure)))
    val curProtVerMajor = protVer.pvMajor.getVersion32
    val bhviHighestSupportedMajorVersion =
      l.versionInfoBlockHeader(block).bhviHighestSupportedMajorVersion
    val bhSlot = h.slotNoBlockHeader(block)
    for
      _ <- test(ShelleyBbody.validateBlockBodySize(block, protVer))
      _ <- test(ShelleyBbody.validateBlockBodyHash(block))
      _ <- test(
        Test.failureUnless(
          bhviHighestSupportedMajorVersion.value >= curProtVerMajor.value,
          new DijkstraBbodyPredFailure.HeaderProtVerTooLow[Dijkstra](
            Mismatch(bhviHighestSupportedMajorVersion, curProtVerMajor)
          )
        )
      )
      globals <- ask.ask[Globals]
      epoch = globals.epochOf(bhSlot.toBigInt)
      firstSlot = globals.firstSlot(epoch)
      curEpoch <- Sts.lift[F, LedgerDefect, EpochNo](
        EpochNo.fromBigInt(epoch).leftMap(LedgerFailure.Vocab(_))
      )
      before <- state.get
      ls = before.ls
      refScripts <- judge.nest(
        DijkstraLedgers.ledgersTransition[F](
          LedgersEnv[Dijkstra](bhSlot.toBigInt, curEpoch, pp, env.bbodyAccount),
          txs,
          context,
          verdicts,
          decoder,
          slotToPOSIXTime
        )(using
          summon[Monad[F]],
          ask,
          state.focus(ShelleyBbodyState.ls[Dijkstra]),
          proposals,
          judge.contramap(embed.wrapFailed),
          told(events)(embed.wrapEvent),
          evaluator,
          unavailable,
          stateDefect,
          defect,
          poolDefect,
          govDefect,
          deferral
        )
      )
      _ <- test(
        AlonzoBbody
          .validateExUnits[Dijkstra](txs, AlonzoEraPParams.ppMaxBlockExUnitsL.get(pp).units)
      )
      // the block's reference scripts as rc-2026w49 counts them ([[DijkstraLedgers.ledgersTransition]])
      maxRefScripts = p.ppMaxRefScriptSizePerBlockG.get(pp).value.toLong
      _ <- test(
        Test.failureUnless(
          refScripts <= maxRefScripts,
          new DijkstraBbodyPredFailure.BodyRefScriptsSizeTooBig[Dijkstra](
            Mismatch(refScripts, maxRefScripts)
          )
        )
      )
      _ <- bb
        .perasCertBlockBody(blockBody)
        .fold(Monad[F].unit) { cert =>
          val nonce = l.prevNonceBlockHeader(block)
          test(
            Test.failureUnless(
              validatePerasCert(nonce, cert),
              new DijkstraBbodyPredFailure.PerasCertValidationFailed[Dijkstra](cert, nonce)
            )
          )
        }
      _ <- bb.leiosCertBlockBody(blockBody) match
        case None =>
          test(
            Test.failureUnless(
              !l.blockBodyContainsLeiosCertBlockHeader(block),
              DijkstraBbodyPredFailure.LeiosCertMissing[Dijkstra]()
            )
          )
        case Some(cert) =>
          for
            _ <- test(
              Test.failureUnless(
                txs.isEmpty,
                DijkstraBbodyPredFailure.LeiosCertBlockBodyHasTxs[Dijkstra]()
              )
            )
            _ <- Sts.whenFailureFree[F, BbodyPredFailure[Dijkstra]](
              ls.lastEbAnnouncement match
                case None =>
                  Sts.failBecause[F, BbodyPredFailure[Dijkstra]](
                    DijkstraBbodyPredFailure.LeiosCertWithoutEbAnnouncement[Dijkstra]()
                  )
                case Some(announcement) =>
                  for
                    _ <- test(
                      Test.failureUnless(
                        announcement.isApplied,
                        DijkstraBbodyPredFailure.LeiosCertEbNotApplied[Dijkstra]()
                      )
                    )
                    _ <- judge.nest(
                      DijkstraLeiosCert.leiosCertTransition[F](
                        LeiosCertEnv(
                          bhSlot,
                          announcement.slotNo,
                          announcement.announcedInBlockHeader,
                          env.leiosCommittee,
                          leiosQuorumStakeThreshold(pp),
                          leiosAnnouncementPeriodLength(pp),
                          leiosVotePeriodLength(pp),
                          leiosDiffusionPeriodLength(pp)
                        ),
                        cert.certificate
                      )(using
                        summon[Monad[F]],
                        ask,
                        judge.contramap(InjectBbodyFailure.dijkstraLeiosCert.injectFailure),
                        leiosDefect
                      )
                    )
                  yield ()
            )
          yield ()
      // a block that announces nothing removes any announcement before it
      recorded = l
        .ebReferencesAnnouncementBlockHeader(block)
        .map(announced =>
          EbAnnouncement(announced, bhSlot, l.blockHeaderHashBlockHeader(block), isApplied = false)
        )
      _ <- state.modify(s =>
        s.copy(
          ls = s.ls.copy(lastEbAnnouncement = recorded),
          blocksMade = ShelleyBbody.incrBlocks(block, firstSlot, p.ppDG.get(pp), s.blocksMade)
        )
      )
    yield ()
