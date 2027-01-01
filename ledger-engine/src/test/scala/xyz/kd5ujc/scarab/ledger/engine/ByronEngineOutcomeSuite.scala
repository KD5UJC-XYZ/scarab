// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.engine

import munit.FunSuite
import xyz.kd5ujc.scarab.codec.{Bytes, Cbor}
import xyz.kd5ujc.scarab.crypto.witness.{VerificationError, WitnessInputError}
import xyz.kd5ujc.scarab.ledger.{LedgerDecodeError, PreprodDeepTx, ProviderDefect}
import xyz.kd5ujc.scarab.ledger.byron.{
  ByronCbor,
  ByronError,
  ByronLedger,
  ByronLedgerState,
  ByronOut,
  ByronPayload,
  ByronSig,
  TxFeePolicy
}
import xyz.kd5ujc.scarab.ledger.state.SlotNo

/** Where the Byron engine has no session or no verdict: never a refusal the reference does not
  * have.
  */
class ByronEngineOutcomeSuite extends FunSuite:
  private def ok[A](result: Either[Any, A]): A =
    result.fold(e => fail(e.toString), identity)

  private val config = ByronVectors.config
  private val genesis: ByronLedgerState = ok(ByronLedger.initial(config))
  private val context = ok(ByronContext.of(config))

  private def slotNo(slot: BigInt): SlotNo = ok(SlotNo.fromBigInt(slot))

  private def payload(name: String): (BigInt, Bytes) =
    ByronVectors.cases
      .collectFirst { case c if c.name == name && c.from.isEmpty => c.slot -> c.payload }
      .getOrElse(fail(s"no case $name on the genesis state"))

  /** The state after each accepted case, and the genesis state. */
  private val states: Map[Option[String], ByronLedgerState] =
    ByronVectors.cases.foldLeft(Map(Option.empty[String] -> genesis))((known, c) =>
      (c.answer, known.get(c.from)) match
        case (ByronVectors.Answer.Accepted(_, _, after), Some(from)) =>
          known.updated(Some(c.name), after.on(from))
        case _ => known
    )

  /** One accepted payload of each kind on the genesis state. */
  private val accepted: Vector[(String, BigInt, Bytes)] =
    ByronVectors.cases
      .filter(c =>
        c.from.isEmpty && (c.answer match
          case ByronVectors.Answer.Accepted(_, _, _) => true
          case _                                     => false)
      )
      .map(c => (c.name, c.slot, c.payload))
      .distinctBy(_._3.value(1))

  /** The verdict on each payload of [[accepted]], and on a vote, with `verifier`. */
  private def verdictsWith(
      verifier: ByronSig.Verifier
  ): Vector[(String, Either[NoVerdict, ByronVerdict])] =
    val broken = ok(ByronContext.of(config.copy(signatures = verifier)))
    assertEquals(accepted.map(_._3.value(1).toInt).sorted, Vector(0, 1, 2))
    val vote = ByronVectors.cases.find(_.name == "vote").getOrElse(fail("no vote"))
    val cases = accepted.map((name, slot, raw) => (name, genesis, slot, raw)) :+
      ("vote", states(vote.from), vote.slot, vote.payload)
    cases.map((name, state, slot, raw) =>
      name -> ByronEngine.submit(ok(ByronSession.at(state, slotNo(slot), broken)), raw)
    )

  test("a failing signature provider is no verdict, whatever the payload") {
    val failure = VerificationError.ImplementationFailure(new IllegalStateException("broken"))
    verdictsWith((_, _, _) => Left(failure)).foreach((name, verdict) =>
      assertEquals(
        verdict,
        Left(NoVerdict.Defect(RuleDefect.ByronProvider(ProviderDefect.Ed25519(failure)))),
        name
      )
    )
  }

  test("a verifier that calls a checked signature malformed is no verdict") {
    val input = WitnessInputError.MalformedSignatureLength(63)
    verdictsWith((_, _, _) => Left(input)).foreach((name, verdict) =>
      assertEquals(
        verdict,
        Left(NoVerdict.Defect(RuleDefect.ByronProvider(ProviderDefect.Ed25519(input)))),
        name
      )
    )
  }

  test("a verifier that throws is no verdict") {
    val thrown = new IllegalStateException("broken")
    verdictsWith((_, _, _) => throw thrown).foreach((name, verdict) =>
      assertEquals(verdict, Left(NoVerdict.Thrown(thrown)), name)
    )
  }

  test("a stored output whose address does not decode is no verdict") {
    val (slot, raw) = payload("payment")
    val broken =
      genesis.copy(utxo = genesis.utxo.map((i, o) => i -> ByronOut(ByronCbor.of(0x00), o.value)))
    ByronEngine.submit(ok(ByronSession.at(broken, slotNo(slot), context)), raw) match
      case Left(NoVerdict.Defect(RuleDefect.InByron(ByronError.Decode(_)))) => ()
      case other                                                            => fail(other.toString)
  }

  test(
    "a fee no parameters of the reference have is no verdict, and one that overflows a refusal"
  ) {
    val (slot, raw) = payload("payment")
    val nano = BigInt(10).pow(9)
    def verdict(fixed: BigInt) =
      val params = genesis.update.adoptedParams.copy(txFeePolicy = TxFeePolicy(fixed * nano, nano))
      val state = genesis.copy(update = genesis.update.copy(adoptedParams = params))
      ByronEngine.submit(ok(ByronSession.at(state, slotNo(slot), context)), raw)
    verdict(ByronLedger.MaxLovelace + 1) match
      case Left(
            NoVerdict.Defect(
              RuleDefect.InByron(ByronError.FeeCalculation(TxFeePolicy.Error.SummandOutOfRange(_)))
            )
          ) =>
        ()
      case other => fail(other.toString)
    verdict(ByronLedger.MaxLovelace) match
      case Right(
            ByronVerdict.Refused(
              _,
              ByronFailure.Payment(ByronError.FeeCalculation(TxFeePolicy.Error.Overflow(_)))
            )
          ) =>
        ()
      case other => fail(other.toString)
  }

  test("a count the bytes cannot hold is malformed, as the reference refuses its head") {
    val session = ok(ByronSession.at(genesis, slotNo(1), context))
    // a list of 2^31, then a map and a byte string of as much
    Vector(
      ByronCbor.of(0x9a, 0x80, 0, 0, 0),
      ByronCbor.of(0x82, 0x00, 0xba, 0x80, 0, 0, 0),
      ByronCbor.of(0x82, 0x5a, 0x80, 0, 0, 0)
    ).foreach { raw =>
      Vector(ByronEngine.submit(session, raw), ByronEngine.inBlock(session, raw)).foreach {
        case Right(ByronVerdict.Malformed(_)) => ()
        case verdict                          => fail(s"${raw.hex}: $verdict")
      }
    }
  }

  test("bytes nested however deep are malformed, on a small stack too") {
    val session = ok(ByronSession.at(genesis, slotNo(1), context))
    val nested = Bytes.fromArray(Array.fill[Byte](200000)(0x81.toByte)) ++ ByronCbor.of(0x00)
    val payload = ByronCbor.of(0x82, 0x00) ++ nested
    PreprodDeepTx
      .onSmallStack(
        Vector(ByronEngine.submit(session, payload), ByronEngine.inBlock(session, nested))
      )
      .foreach {
        case Right(ByronVerdict.Malformed(_)) => ()
        case verdict                          => fail(verdict.toString)
      }
  }

  test("an exhausted stack of the reader is no verdict, reported or thrown") {
    val exhausted = LedgerDecodeError.Syntax(Cbor.Error.StackExhausted)
    def read(result: => Either[ByronPayload.Unread, Unit]) =
      ByronEngine.read(result)(_ => fail("judged"))
    Vector(
      read(Left(ByronPayload.Unread.Refused(exhausted))),
      read(Left(ByronPayload.Unread.Admitted(exhausted))),
      read(throw new StackOverflowError)
    ).foreach(assertEquals(_, Left(NoVerdict.Unreadable(ReaderLimit.Stack))))
  }

  test("a session is at the state's last slot or after it") {
    val state = genesis.copy(lastSlot = 30)
    assertEquals(
      ByronSession.at(state, slotNo(29), context).left.map(identity),
      Left(ByronSessionError.BeforeState(slotNo(29), 30))
    )
    val once = ok(ByronSession.at(state, slotNo(30), context))
    assertEquals(once.slot, slotNo(30))
  }

  test("the greatest slot has a session") {
    val greatest = (BigInt(1) << 64) - 1
    assertEquals(ok(ByronSession.at(genesis, slotNo(greatest), context)).slot, slotNo(greatest))
  }

  test("a genesis the reference panics on, or cannot hold, has no context") {
    val keys = (0 to 255).toVector.map(i => ByronCbor.of(i) ++ Bytes.fromArray(new Array[Byte](27)))
    def of(genesisKeys: Vector[Bytes], k: BigInt) = ByronContext
      .of(config.copy(genesis = config.genesis.copy(genesisKeys = genesisKeys, securityParam = k)))
      .map(_ => ())
    assertEquals(of(keys, 2), Left(ByronContextError.GenesisKeys(256)))
    assertEquals(of(keys.take(255), 2), Right(()))
    assertEquals(of(keys, 0), Left(ByronContextError.EmptyEpochs))
    def ofMagic(magic: Long) = ByronContext
      .of(config.copy(genesis = config.genesis.copy(protocolMagic = magic)))
      .map(_ => ())
    assertEquals(ofMagic(0xffffffffL), Right(()))
    assertEquals(ofMagic(0x100000000L), Left(ByronContextError.ProtocolMagic(0x100000000L)))
    assertEquals(ofMagic(-1), Left(ByronContextError.ProtocolMagic(-1)))
    val past = BigInt(1) << 64
    assertEquals(of(keys.take(1), past - 1), Right(()))
    assertEquals(of(keys.take(1), past), Left(ByronContextError.SecurityParameter(past)))
    // the reference's genesis keys are a set
    assertEquals(of(keys.take(255) ++ keys.take(1), 2), Right(()))
  }

  test("a genesis key given twice counts once towards the votes that confirm") {
    val vote = ByronVectors.cases.find(_.name == "vote").getOrElse(fail("no vote"))
    def confirmed(genesisKeys: Vector[Bytes]): Int =
      val c =
        ok(ByronContext.of(config.copy(genesis = config.genesis.copy(genesisKeys = genesisKeys))))
      val session = ok(ByronSession.at(states(vote.from), slotNo(vote.slot), c))
      ok(ByronEngine.submit(session, vote.payload)) match
        case ByronVerdict.Accepted(next, _) => next.state.update.confirmed.size
        case other                          => fail(other.toString)
    val keys = config.genesis.genesisKeys
    // one vote confirms with three keys, and would not with six
    assertEquals((keys.size, confirmed(keys), confirmed(keys ++ keys)), (3, 1, 1))
  }

  test("an accepted payload leaves a session at the same slot, that judges the next") {
    val (slot, raw) = payload("payment")
    ok(ByronEngine.submit(ok(ByronSession.at(genesis, slotNo(slot), context)), raw)) match
      case ByronVerdict.Accepted(next, _) =>
        ok(ByronEngine.submit(next, raw)) match
          case ByronVerdict.Refused(_, ByronFailure.Payment(ByronError.MissingInput(_))) => ()
          case other => fail(other.toString)
      case other => fail(other.toString)
  }
