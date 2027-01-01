// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.engine

import munit.FunSuite
import xyz.kd5ujc.scarab.codec.{Bytes, Cbor}
import xyz.kd5ujc.scarab.ledger.byron.{
  ApplicationNameError,
  ByronError,
  ByronLedger,
  ByronLedgerState,
  ByronPayload,
  SoftwareVersionError,
  SystemTagError,
  TxFeePolicy,
  UpdateError
}
import xyz.kd5ujc.scarab.ledger.state.SlotNo

/** [[ByronEngine.submit]] answers what the released ledger's `applyMempoolPayload` answers on the
  * payload encoded again, as a node submits it: the same canonical bytes and id, the same verdict,
  * the rule's same error and, for an accepted payload, the same outputs, delegation and update
  * state ([[ByronVectors]]).
  */
class ByronEngineReferenceSuite extends FunSuite:
  import ByronVectors.{Answer, Case}

  private val context =
    ByronContext.of(ByronVectors.config).fold(e => fail(e.message), identity)

  private val genesis: ByronLedgerState =
    ByronLedger.initial(ByronVectors.config).fold(e => fail(e.toString), identity)

  /** The state after each accepted case, its outputs, delegation and update state the reference's,
    * and the two it starts from.
    */
  private val states: Map[Option[String], ByronLedgerState] =
    ByronVectors.cases.foldLeft(
      Map[Option[String], ByronLedgerState](
        None -> genesis,
        Some("greatest") -> ByronVectors.greatest.on(genesis)
      )
    )((known, c) =>
      c.answer match
        case Answer.Accepted(_, _, after) => known.updated(Some(c.name), after.on(known(c.from)))
        case Answer.Refused(_, _, _) | Answer.Malformed => known
    )

  /** The session of a case, which starts from the state as the oracle does: after an earlier
    * submission that state was ticked before, which [[ByronSession.at]] asks of no caller. Those
    * cases compare the rules on one more state and say nothing of a session's life.
    */
  private def session(c: Case): ByronSession =
    val slot = SlotNo.fromBigInt(c.slot).fold(e => fail(e.toString), identity)
    ByronSession
      .at(states(c.from), slot, context)
      .fold(e => fail(s"${c.name}: ${e.message}"), identity)

  /** The constructor the reference's error has, with the operation and the overflow of a sum. */
  private def nameOf(failure: ByronFailure): String = failure match
    case ByronFailure.Payment(e)     => nameOf(e)
    case ByronFailure.Certificate(e) => e.productPrefix
    case ByronFailure.Proposal(e)    => nameOf(e)
    case ByronFailure.Vote(e) =>
      e match
        case UpdateError.VotingProposalNotRegistered(_) => "VotingProposalNotRegistered"
        case UpdateError.VoterNotDelegate(_)            => "VotingVoterNotDelegate"
        case UpdateError.VoteAlreadyCast(_)             => "VotingVoteAlreadyCast"
        case UpdateError.InvalidSignature               => "VotingInvalidSignature"
        case other                                      => fail(s"not a vote's: $other")

  private def nameOf(error: ByronError): String =
    import ByronError.{AttributeOwner, LovelaceContext}
    error match
      case ByronError.TxTooLarge(_, _)           => "TxValidationTxTooLarge"
      case ByronError.MissingInput(_)            => "UTxOMissingInput"
      case ByronError.OverlappingOutputs         => "UTxOOverlappingUnion"
      case ByronError.WrongSignature(_)          => "TxValidationWitnessWrongSignature"
      case ByronError.WrongKey(_)                => "TxValidationWitnessWrongKey"
      case ByronError.FeeTooSmall(_, _)          => "TxValidationFeeTooSmall"
      case ByronError.NetworkMagicMismatch(_, _) => "TxValidationNetworkMagicMismatch"
      case ByronError.UnknownAttributes(AttributeOwner.Address) =>
        "TxValidationUnknownAddressAttributes"
      case ByronError.UnknownAttributes(AttributeOwner.Transaction) =>
        "TxValidationUnknownAttributes"
      case ByronError.LovelaceOutOfRange(LovelaceContext.Fee) => "Lovelace Fee LovelaceUnderflow"
      case ByronError.LovelaceOutOfRange(LovelaceContext.OutputBalance) =>
        "Lovelace Output Balance LovelaceTooLarge"
      case ByronError.LovelaceOutOfRange(LovelaceContext.InputBalance) =>
        "Lovelace Input Balance LovelaceTooLarge"
      case other => fail(s"not a payment's in the fixture: $other")

  private def nameOf(error: UpdateError): String = error match
    case UpdateError.SystemTagError(SystemTagError.TooLong(_))  => "SystemTagTooLong"
    case UpdateError.SystemTagError(SystemTagError.NotAscii(_)) => "SystemTagNotAscii"
    case UpdateError.SoftwareVersionError(SoftwareVersionError.ApplicationName(e)) =>
      e match
        case ApplicationNameError.TooLong(_)  => "ApplicationNameTooLong"
        case ApplicationNameError.NotAscii(_) => "ApplicationNameNotAscii"
    case other => other.productPrefix

  private def canonical(payload: Bytes, name: String): Bytes =
    ByronPayload.submitted(payload).fold(e => fail(s"$name: $e"), _.canonical)

  test("a fee's coefficient below zero is read as it is written, in one word or in more") {
    val least = -(BigInt(2).pow(64)) - 1
    Vector("20" -> BigInt(-1), "c349010000000000000000" -> least).foreach { (coefficient, value) =>
      val fee = s"8205$coefficient"
      val size = f"${0x40 + fee.length / 2}%02x"
      val update = s"8e${"8101" * 11}8183010203818200d818$size${fee}8101"
      val read = Bytes
        .fromHex(update)
        .toOption
        .flatMap(Cbor.decode(_, Cbor.Limits.Unbounded).toOption)
        .flatMap(ByronVectors.parameters)
      assertEquals(read.map(_.txFeePolicy), Some(TxFeePolicy(5, value)))
    }
  }

  test("the genesis state is the reference's") {
    assertEquals(ByronVectors.origin.on(genesis), genesis)
  }

  ByronVectors.cases.foreach { c =>
    test(s"${c.name}") {
      val start = session(c)
      (ByronEngine.submit(start, c.payload), c.answer) match
        case (Right(ByronVerdict.Malformed(_)), Answer.Malformed) => ()
        case (Right(ByronVerdict.Refused(id, failure)), Answer.Refused(bytes, expected, error)) =>
          assertEquals(canonical(c.payload, c.name), bytes)
          assertEquals(id, expected)
          assertEquals(nameOf(failure), error)
        case (Right(ByronVerdict.Accepted(next, id)), Answer.Accepted(bytes, expected, _)) =>
          assertEquals(canonical(c.payload, c.name), bytes)
          assertEquals(id, expected)
          assertEquals(next.state, states(Some(c.name)))
          assertEquals(next.slot, start.slot)
        case (verdict, answer) => fail(s"$verdict where the reference has $answer")
    }
  }

  test("a payload with one longer head is read where the reference reads it, to the same bytes") {
    val cases = ByronVectors.cases.map(c => c.name -> c).toMap
    val original = cases.view.mapValues(_.payload)
    assertEquals(ByronVectors.widened.size, 134)
    ByronVectors.widened.foreach { w =>
      val name = s"${w.of}, head ${w.head}"
      (ByronPayload.submitted(w.payload(original(w.of))), w.sameAsOf) match
        case (Left(ByronPayload.Unread.Refused(_)), None) => ()
        case (Right(s), Some(same)) =>
          assertEquals(s.canonical == canonical(original(w.of), w.of), same, name)
          // so it gets the original's verdict, under its id
          val start = session(cases(w.of))
          (
            ByronEngine.submit(start, w.payload(original(w.of))),
            ByronEngine.submit(start, original(w.of))
          ) match
            case (Right(a: ByronVerdict.Accepted), Right(b: ByronVerdict.Accepted)) =>
              assertEquals((a.id, a.next.state), (b.id, b.next.state), name)
            case (Right(a: ByronVerdict.Refused), Right(b: ByronVerdict.Refused)) =>
              assertEquals(a, b, name)
            case verdicts => fail(s"$name: $verdicts")
        case (read, expected) => fail(s"$name: $read where the reference has $expected")
    }
  }

  test("a block's payment is judged on the block's bytes, and leaves the reference's outputs") {
    val payments = ByronVectors.blockPayments
    val slot = SlotNo.fromUnsigned(0)
    val start = ByronSession
      .at(genesis.copy(utxo = payments.funds), slot, context)
      .fold(e => fail(e.message), identity)
    assertEquals(payments.cases.count(_.spend.isDefined), 45)
    payments.cases.foreach { c =>
      (ByronEngine.inBlock(start, c.tx), c.spend) match
        case (Right(ByronVerdict.Accepted(next, id)), Some(spend)) =>
          assertEquals(next.state, genesis.copy(utxo = payments.after), c.name)
          // the id of the bytes received, which the later payment names
          assertEquals(ByronVectors.firstSpent(spend), Some(id), c.name)
        case (Right(ByronVerdict.Malformed(_)), None) => ()
        case (verdict, _)                             => fail(s"${c.name}: $verdict")
    }
  }
