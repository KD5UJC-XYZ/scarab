// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.consensus.engine

import munit.FunSuite
import xyz.kd5ujc.scarab.codec.Cbor
import xyz.kd5ujc.scarab.crypto.kes.Sum6Kes
import xyz.kd5ujc.scarab.crypto.vrf.{PraosLeaderThreshold as Leader, PraosVrfCertificate as Vrf}
import xyz.kd5ujc.scarab.crypto.vrf.StrictDraft03
import xyz.kd5ujc.scarab.crypto.opcert.OperationalCertificate
import xyz.kd5ujc.scarab.ledger.{
  ChainError,
  DecodeField,
  EnvelopeError,
  HeaderError,
  HeaderProtocolKind,
  HeaderStructureProblem,
  LedgerDecodeError,
  OCertError,
  PraosError,
  TPraosError
}
import xyz.kd5ujc.scarab.ledger.state.VocabError
import xyz.kd5ujc.scarab.protocol.Era

/** Which of the rules' failures are the reference's refusals and which are this build's own. */
class OutcomesSuite extends FunSuite:
  import HeaderKit.bytes

  private val id = bytes(1, 28)
  private val vocabulary = VocabError.Zero(VocabError.Kind.SlotNo)

  private def refused(error: HeaderError): Unit =
    assert(Outcomes.refusal(error).isRight, s"$error")

  private def own(error: HeaderError): Unit =
    assertEquals(
      Outcomes.refusal(error),
      Left(NoVerdict.Defect(RuleDefect.OwnProblem(error)))
    )

  private val certificateRefusals = Vector(
    OCertError.KesPeriodOutsideWindow(0, 1, 62),
    OCertError.KesSignatureRejected,
    OCertError.OpCertSignatureRejected,
    OCertError.NoCounter(id),
    OCertError.CounterTooSmall(1, 0),
    OCertError.CounterOutOfRange(0, 2)
  )

  private val certificateDefects = Vector(
    OCertError.KesFailure(Sum6Kes.Failure.MessageTooLarge(1)),
    OCertError.OpCertFailure(OperationalCertificate.Failure.MissingColdKey)
  )

  private val vrfRefusals = Vector(
    Vrf.Result.ProofRejected(StrictDraft03.Rejection.ChallengeMismatch),
    Vrf.Result.OutputMismatch,
    Vrf.Result.Malformed(Vrf.Failure.ClaimedOutputLength(63))
  )

  private val vrfDefects = Vector(
    Vrf.Result.Malformed(Vrf.Failure.Envelope(StrictDraft03.EnvelopeError.MissingProof)),
    Vrf.Result.Malformed(Vrf.Failure.NonceHashLength(1)),
    Vrf.Result.PrimitiveContractViolation(None),
    Vrf.Result.InternalFailure(IllegalStateException())
  )

  test("the envelope") {
    refused(HeaderError.Structure(HeaderStructureProblem.BlockNumber(1, 2)))
    refused(HeaderError.Structure(HeaderStructureProblem.SlotNumber(1, 2)))
    refused(HeaderError.Structure(HeaderStructureProblem.PreviousHash(None, Some(id))))
    refused(HeaderError.Envelope(EnvelopeError.ObsoleteNode(12, 11)))
    own(HeaderError.Structure(HeaderStructureProblem.EpochPrecedes(0, 1)))
    own(HeaderError.Structure(HeaderStructureProblem.MissingByronLedger))
    own(HeaderError.Structure(HeaderStructureProblem.UnexpectedBoundarySlot(0, 1)))
    own(
      HeaderError.Structure(
        HeaderStructureProblem.HeaderProtocolMismatch(Era.Conway, HeaderProtocolKind.PBft)
      )
    )
  }

  test("a number or a slot after the last of 64 bits is no refusal: the reference has none") {
    val last = BigInt(2).pow(64) - 1
    def of(problem: HeaderStructureProblem) = Outcomes.refusal(HeaderError.Structure(problem))
    assertEquals(
      of(HeaderStructureProblem.BlockNumber(3, last + 1)),
      Left(NoVerdict.OutOfRange(WideQuantity.NextBlockNumber, last + 1))
    )
    assertEquals(
      of(HeaderStructureProblem.SlotNumber(3, last + 1)),
      Left(NoVerdict.OutOfRange(WideQuantity.NextSlot, last + 1))
    )
    refused(HeaderError.Structure(HeaderStructureProblem.BlockNumber(3, last)))
    refused(HeaderError.Structure(HeaderStructureProblem.SlotNumber(3, last)))
  }

  test("Praos") {
    (certificateRefusals.map(PraosError.OCert(_)) ++ vrfRefusals.map(PraosError.VrfRejected(_)) ++
      Vector(
        PraosError.IssuerWithoutStake(id),
        PraosError.UnregisteredPool(id),
        PraosError.VrfKeyMismatch(id, id, Set.empty),
        PraosError.NotElected(1, Leader.Decision.Ineligible),
        PraosError.NotElected(1, Leader.Decision.IterationLimit)
      )).foreach(e => refused(HeaderError.Praos(e)))
    (certificateDefects.map(PraosError.OCert(_)) ++ vrfDefects.map(PraosError.VrfRejected(_)) ++
      Vector(
        PraosError.WrongState(Era.Conway),
        PraosError.Vocabulary(vocabulary),
        PraosError.VrfInput(Vrf.Failure.MissingSlot),
        PraosError.LeaderThreshold(Leader.Error.MissingVrfOutput)
      )).foreach(e => own(HeaderError.Praos(e)))
  }

  test("TPraos") {
    (certificateRefusals.map(TPraosError.OCert(_)) ++ vrfRefusals.map(TPraosError.BadNonceVrf(_)) ++
      vrfRefusals.map(TPraosError.BadLeaderVrf(_)) ++
      Vector(
        TPraosError.VrfKeyUnknown(id),
        TPraosError.VrfKeyWrong(id),
        TPraosError.LeaderValueTooBig(1),
        TPraosError.NotActiveOverlaySlot(1),
        TPraosError.UnknownGenesisKey(id),
        TPraosError.WrongGenesisColdKey(id, id),
        TPraosError.WrongGenesisVrfKey(id, id)
      )).foreach(e => refused(HeaderError.TPraos(e)))
    (certificateDefects.map(TPraosError.OCert(_)) ++ vrfDefects.map(TPraosError.BadNonceVrf(_)) ++
      vrfDefects.map(TPraosError.BadLeaderVrf(_)) ++
      Vector(
        TPraosError.WrongState(Era.Mary),
        TPraosError.Vocabulary(vocabulary),
        TPraosError.LeaderThreshold(Leader.Error.MissingVrfOutput)
      )).foreach(e => own(HeaderError.TPraos(e)))
  }

  test("bytes this build could not read are malformed, unless a limit of its reader is why") {
    def syntax(e: Cbor.Error) =
      Outcomes.unread(ChainError.Decode(DecodeField.Header, LedgerDecodeError.Syntax(e)))
    assertEquals(
      syntax(Cbor.Error.StackExhausted),
      Left(NoVerdict.Unreadable(Cbor.Error.StackExhausted))
    )
    assertEquals(
      syntax(Cbor.Error.DepthLimitExceeded),
      Left(NoVerdict.Unreadable(Cbor.Error.DepthLimitExceeded))
    )
    Vector(Cbor.Error.UnexpectedEnd, Cbor.Error.TrailingBytes).foreach(e =>
      assertEquals(
        syntax(e),
        Right(
          HeaderVerdict.Malformed(
            ChainError.Decode(DecodeField.Header, LedgerDecodeError.Syntax(e))
          )
        )
      )
    )
  }
