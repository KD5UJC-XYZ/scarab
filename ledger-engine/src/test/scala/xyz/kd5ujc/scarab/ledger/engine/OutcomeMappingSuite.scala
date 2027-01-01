// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.engine

import cats.data.{NonEmptyChain, NonEmptyList}
import munit.FunSuite
import xyz.kd5ujc.scarab.codec.{Bytes, Cbor}
import xyz.kd5ujc.scarab.ledger.{
  DecodeField,
  LedgerDecodeError,
  LedgerFailure,
  MempoolProblem,
  NativeScript,
  TransactionDecodeProblem,
  TranslationError,
  TxDefect
}
import xyz.kd5ujc.scarab.ledger.era.{
  AlonzoContextError,
  BabbageContextError,
  CollectError,
  EraTxError,
  SubmittedTx
}
import xyz.kd5ujc.scarab.ledger.era.conway.ConwayContextError
import xyz.kd5ujc.scarab.ledger.era.rules.*
import xyz.kd5ujc.scarab.ledger.state.{Alonzo, Babbage, Conway, EraTag}

/** The outcomes no transaction of the other suites reaches, by the mapping itself. A context always
  * brings an era history and a session's reader always brings the era's types, so these are the
  * mapping's own cases, not transactions'.
  */
class OutcomeMappingSuite extends FunSuite:
  private val id = Bytes(Vector.fill(32)(1.toByte))
  private val other = Bytes(Vector.fill(32)(2.toByte))

  private def past[E <: EraTag](cause: TranslationError): AlonzoContextError[E] =
    AlonzoContextError.TimeTranslationPastHorizon[E](cause)

  private def alonzo(e: AlonzoContextError[Alonzo]): Either[NoVerdict, TxVerdict] =
    Refusal.earlier(
      LedgerMempoolEra.SAlonzo,
      NonEmptyChain.one(
        ShelleyLedgerPredFailure.UtxowFailure[Alonzo](
          AlonzoUtxowPredFailure.ShelleyInAlonzoUtxowPredFailure(
            ShelleyUtxowPredFailure.UtxoFailure(
              AlonzoUtxoPredFailure.UtxosFailure(
                AlonzoUtxosPredFailure.CollectErrors(
                  NonEmptyList.one(CollectError.BadTranslation[Alonzo](e))
                )
              )
            )
          )
        )
      )
    )

  private def babbage(e: AlonzoContextError[Babbage]): Either[NoVerdict, TxVerdict] =
    Refusal.earlier(
      LedgerMempoolEra.SBabbage,
      NonEmptyChain.one(
        ShelleyLedgerPredFailure.UtxowFailure[Babbage](
          BabbageUtxowPredFailure.UtxoFailure(
            BabbageUtxoPredFailure.AlonzoInBabbageUtxoPredFailure(
              AlonzoUtxoPredFailure.UtxosFailure(
                AlonzoUtxosPredFailure.CollectErrors(
                  NonEmptyList.one(
                    CollectError.BadTranslation[Babbage](BabbageContextError.AlonzoContextError(e))
                  )
                )
              )
            )
          )
        )
      )
    )

  /** With a failure of the reference's beside it, which does not make the list a refusal. */
  private def conway(e: AlonzoContextError[Conway]): Either[NoVerdict, TxVerdict] =
    Refusal.conway(
      NonEmptyChain.of(
        ConwayLedgerPredFailure.ConwayMempoolFailure[Conway](MempoolProblem.AllInputsSpent),
        ConwayLedgerPredFailure.ConwayUtxowFailure[Conway](
          ConwayUtxowPredFailure.UtxoFailure(
            ConwayUtxoPredFailure.UtxosFailure(
              ConwayUtxosPredFailure.CollectErrors(
                NonEmptyList.one(
                  CollectError.BadTranslation[Conway](
                    ConwayContextError.BabbageContextError(
                      BabbageContextError.AlonzoContextError(e)
                    )
                  )
                )
              )
            )
          )
        )
      )
    )

  test("a history or a clock that does not answer is an incomplete context in each era") {
    def check(judge: TranslationError => Either[NoVerdict, TxVerdict]): Unit =
      assertEquals(
        judge(TranslationError.NoEraHistory),
        Left(NoVerdict.Incomplete(IncompleteContext.NoEraHistory))
      )
      assertEquals(
        judge(TranslationError.NoClockSample(7)),
        Left(NoVerdict.Incomplete(IncompleteContext.NoClockSample(7)))
      )
    check(e => alonzo(past(e)))
    check(e => babbage(past(e)))
    check(e => conway(past(e)))
  }

  test("a context error of the reference's own is a refusal in each era") {
    val input = xyz.kd5ujc.scarab.ledger.TestLedger.txIn(1)
    Vector(
      alonzo(AlonzoContextError.TranslationLogicMissingInput(input)),
      babbage(AlonzoContextError.TranslationLogicMissingInput(input)),
      conway(AlonzoContextError.TranslationLogicMissingInput(input))
    ).foreach {
      case Right(TxVerdict.Refused(_)) => ()
      case o                           => fail(s"$o")
    }
  }

  test("MEMPOOL's own two failures are refusals, and the pool's are not") {
    def recorded(p: MempoolProblem) =
      NonEmptyChain.one(ConwayLedgerPredFailure.ConwayMempoolFailure[Conway](p))
    def mempool(p: MempoolProblem) = Refusal.conway(recorded(p))
    Vector(MempoolProblem.AllInputsSpent, MempoolProblem.UnelectedCommittee(Vector.empty)).foreach {
      p =>
        assertEquals(mempool(p), Right(TxVerdict.Refused(Failures.InConway(recorded(p)))))
    }
    val malformed =
      MempoolProblem.Malformed(TransactionDecodeProblem.Syntax(Cbor.Error.UnexpectedEnd))
    assertEquals(mempool(malformed), Left(NoVerdict.Defect(RuleDefect.Mempool(malformed))))
  }

  test("what the rules find undecodable is the transaction's own, or a defect") {
    val found = TxDefect.PoolMetadata(LedgerDecodeError.Empty(DecodeField.Transaction))
    val limit =
      TxDefect.PoolMetadata(LedgerDecodeError.Syntax(Cbor.Error.StackExhausted))
    def both(of: Bytes, d: TxDefect): Vector[Either[NoVerdict, TxVerdict]] =
      val cause = LedgerFailure.Undecodable(of, d)
      Vector(
        Refusal.earlierDefect(id, LedgerMempoolDefect.Ledger(cause)),
        Refusal.conwayDefect(id, ConwayRuleDefect.Ledger(cause))
      )
    both(id, found).foreach(
      assertEquals(_, Right(TxVerdict.Malformed(MalformedTx.Inadmissible(id, found))))
    )
    both(id, limit).foreach(assertEquals(_, Left(NoVerdict.Unreadable(ReaderLimit.Stack))))
    both(other, found).foreach {
      case Left(NoVerdict.Defect(_)) => ()
      case o                         => fail(s"$o")
    }
  }

  test("a projection failure keeps the body's id, and says nothing of the transaction") {
    for cause <- Vector(EraTxError.ScriptsReadAgain, EraTxError.NoDelegatee) do
      for of <- Vector(Some(id), None) do
        assertEquals(
          Reading.unread(SubmittedTx.Unread.InEra(of, cause)),
          Left(NoVerdict.Projection(of, cause))
        )
  }

  test("a limit of the reader is no verdict, however deep the decoder reports it") {
    def inEra(e: LedgerDecodeError) =
      Reading.unread(SubmittedTx.Unread.InEra(Some(id), EraTxError.Decode(e)))
    val stack = LedgerDecodeError.Syntax(Cbor.Error.StackExhausted)
    val script = LedgerDecodeError.NativeScript(NativeScript.DecodeError.Malformed(stack))
    Vector(
      Reading.unread(SubmittedTx.Unread.Syntax(Cbor.Error.StackExhausted)),
      inEra(stack),
      inEra(LedgerDecodeError.Transaction(id, script))
    ).foreach(assertEquals(_, Left(NoVerdict.Unreadable(ReaderLimit.Stack))))
    assertEquals(
      Reading.unread(SubmittedTx.Unread.Syntax(Cbor.Error.DepthLimitExceeded)),
      Left(NoVerdict.Unreadable(ReaderLimit.Budget(Cbor.Error.DepthLimitExceeded)))
    )
    // more items, pairs or bytes declared than any input holds
    Vector(
      Cbor.Error.ItemLimitExceeded,
      Cbor.Error.MapPairLimitExceeded,
      Cbor.Error.StringLimitExceeded
    ).foreach(e =>
      assertEquals(
        Reading.unread(SubmittedTx.Unread.Syntax(e)),
        Right(TxVerdict.Malformed(MalformedTx.Undecodable(TransactionDecodeProblem.Syntax(e))))
      )
    )
    val misplaced = Cbor.Error.DetachedRecord(7)
    Vector(
      Reading.unread(SubmittedTx.Unread.Syntax(misplaced)),
      inEra(LedgerDecodeError.Syntax(misplaced))
    ).foreach(assertEquals(_, Left(NoVerdict.Unreadable(ReaderLimit.DetachedRecord(7)))))
    val cut = LedgerDecodeError.Syntax(Cbor.Error.UnexpectedEnd)
    assertEquals(
      inEra(cut),
      Right(TxVerdict.Malformed(MalformedTx.Undecodable(TransactionDecodeProblem.Ledger(cut))))
    )
  }
