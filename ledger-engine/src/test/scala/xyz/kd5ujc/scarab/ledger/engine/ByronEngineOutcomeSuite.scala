// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.engine

import munit.FunSuite
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.crypto.witness.VerificationError
import xyz.kd5ujc.scarab.ledger.ProviderDefect
import xyz.kd5ujc.scarab.ledger.byron.{
  ByronCbor,
  ByronError,
  ByronLedger,
  ByronLedgerState,
  ByronOut,
  ByronSig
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

  test("a failing signature provider is no verdict, whatever the payload") {
    val failure = VerificationError.ImplementationFailure(new IllegalStateException("broken"))
    val failing: ByronSig.Verifier = (_, _, _) => Left(failure)
    val broken = ok(ByronContext.of(config.copy(signatures = failing)))
    // every kind but a vote, which needs a proposal first
    assertEquals(accepted.map(_._3.value(1).toInt).sorted, Vector(0, 1, 2))
    accepted.foreach { (name, slot, raw) =>
      assertEquals(
        ByronEngine.submit(ok(ByronSession.at(genesis, slotNo(slot), broken)), raw),
        Left(NoVerdict.Defect(RuleDefect.ByronProvider(ProviderDefect.Ed25519(failure)))),
        name
      )
    }
  }

  test("a verifier that throws is no verdict") {
    val thrown = new IllegalStateException("broken")
    val throwing: ByronSig.Verifier = (_, _, _) => throw thrown
    val broken = ok(ByronContext.of(config.copy(signatures = throwing)))
    accepted.foreach { (name, slot, raw) =>
      assertEquals(
        ByronEngine.submit(ok(ByronSession.at(genesis, slotNo(slot), broken)), raw),
        Left(NoVerdict.Thrown(thrown)),
        name
      )
    }
  }

  test("a stored output whose address does not decode is no verdict") {
    val (slot, raw) = payload("payment")
    val broken =
      genesis.copy(utxo = genesis.utxo.map((i, o) => i -> ByronOut(ByronCbor.of(0x00), o.value)))
    ByronEngine.submit(ok(ByronSession.at(broken, slotNo(slot), context)), raw) match
      case Left(NoVerdict.Defect(RuleDefect.InByron(ByronError.Decode(_)))) => ()
      case other                                                            => fail(other.toString)
  }

  test("a session is at the state's last slot or after it, and ticking twice is ticking once") {
    val state = genesis.copy(lastSlot = 30)
    assertEquals(
      ByronSession.at(state, slotNo(29), context).left.map(identity),
      Left(ByronSessionError.BeforeState(slotNo(29), 30))
    )
    val once = ok(ByronSession.at(state, slotNo(30), context))
    val later = ok(ByronSession.at(state, slotNo(47), context))
    assertEquals(once.slot, slotNo(30))
    assertEquals(ok(ByronSession.at(later.state, slotNo(47), context)).state, later.state)
  }

  test("the greatest slot has a session") {
    val greatest = (BigInt(1) << 64) - 1
    assertEquals(ok(ByronSession.at(genesis, slotNo(greatest), context)).slot, slotNo(greatest))
  }

  test("a genesis the reference panics on has no context") {
    val keys = (0 to 255).toVector.map(i => ByronCbor.of(i) ++ Bytes.fromArray(new Array[Byte](27)))
    def of(genesisKeys: Vector[Bytes], k: BigInt) = ByronContext
      .of(config.copy(genesis = config.genesis.copy(genesisKeys = genesisKeys, securityParam = k)))
      .map(_ => ())
    assertEquals(of(keys, 2), Left(ByronContextError.GenesisKeys(256)))
    assertEquals(of(keys.take(255), 2), Right(()))
    assertEquals(of(keys, 0), Left(ByronContextError.EmptyEpochs))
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
