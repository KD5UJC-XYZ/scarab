// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.era.rules

import java.nio.file.{Files, Path}
import cats.{Id, Monad}
import cats.data.NonEmptyChain
import cats.mtl.{Raise, Stateful}
import cats.syntax.all.*
import munit.FunSuite
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.ledger.{TestLedger, Utxo, Verdicts}
import xyz.kd5ujc.scarab.ledger.era.{
  Block,
  DecodedBlock,
  EraBlockBody,
  EraBlockHeader,
  Mismatch,
  PParams,
  ShelleyBlockBody,
  ShelleyGovState,
  ShelleyGovStateRecord,
  StoredTxOut,
  TPraosEraBlockHeader
}
import xyz.kd5ujc.scarab.ledger.era.conway.ConwayImp
import xyz.kd5ujc.scarab.ledger.era.shelley.ShelleyPParams
import xyz.kd5ujc.scarab.ledger.rules.{Judge, RuleT}
import xyz.kd5ujc.scarab.ledger.state.{
  Allegra,
  BlockIssuer,
  BlocksMade,
  ChainAccountState,
  Coin,
  EraTag,
  GovState,
  Hash32,
  KeyHash,
  LedgerState,
  LedgerStateGen,
  Mary,
  Shelley,
  ShelleyGovState as StoredShelleyGovState,
  SlotNo,
  UTxOState,
  UtxoTables
}
import xyz.kd5ujc.scarab.plutus.{ScarabEvaluator, ScriptDecoder}
import xyz.kd5ujc.scarab.protocol.StateLayout

/** The block run of the eras whose BBODY is Shelley's ([[ShelleyBbodyBlockRun]], #85), before that
  * BBODY is written: its era's rules here are a stub ([[ShelleyBbodyBlockRunSuite.Stub]]). What it
  * holds: Shelley, Allegra and Mary each get a run, and one with nothing of phase 2 (no observer,
  * no evaluator, no counters, no body program), while no era from Alonzo on gets one; and the run
  * on a block holds the governance state of the node's record as the eras from Alonzo on do, read
  * and written back over it, every failure accumulated, a defect after a failure a refusal.
  */
class ShelleyBbodyBlockRunSuite extends FunSuite:
  import ShelleyBbodyBlockRunSuite.*

  test(
    "Shelley, Allegra and Mary get a block run with no phase 2; the eras from Alonzo on do not"
  ) {
    val shelley = Bare[Shelley]()
    val allegra = Bare[Allegra]()
    val mary = Bare[Mary]()
    // controls: the names resolve here, so the absences below are of the members and instances alone
    assert(scala.compiletime.testing.typeChecks("Bare[Mary]()"))
    assert(scala.compiletime.testing.typeChecks("summon[ShelleyBbodyEra[Allegra]]"))
    assert(scala.compiletime.testing.typeChecks("ConwayBlockRun.phase2"))
    assert(scala.compiletime.testing.typeChecks("ConwayBlockRun.Observing"))
    assert(scala.compiletime.testing.typeChecks("(??? : ConwayBlockRun.Applied).plutus"))
    assert(scala.compiletime.testing.typeChecks("(??? : ConwayBlockRun.Body).prepare"))
    assert(scala.compiletime.testing.typeChecks("(??? : shelley.Applied).state"))
    assert(scala.compiletime.testing.typeChecks("(??? : allegra.Applied).state"))
    assert(scala.compiletime.testing.typeChecks("(??? : mary.Applied).state"))
    assert(
      scala.compiletime.testing.typeChecks(
        "ConwayBlockRun.program[Unit](???, ???, ???, ???, ???, ???, ???, ???, ???, ???, ???, ???)(using ???, ???)"
      )
    )
    assert(
      scala.compiletime.testing.typeChecks(
        "summon[EraBlockBody[xyz.kd5ujc.scarab.ledger.state.Alonzo]]"
      )
    )
    assert(
      scala.compiletime.testing.typeChecks(
        "summon[EraBlockBody[xyz.kd5ujc.scarab.ledger.state.Conway]]"
      )
    )
    // no instance, and so no run, for an era whose BBODY is Alonzo's or Conway's
    assert(
      !scala.compiletime.testing.typeChecks(
        "summon[ShelleyBbodyEra[xyz.kd5ujc.scarab.ledger.state.Alonzo]]"
      )
    )
    assert(
      !scala.compiletime.testing.typeChecks(
        "summon[ShelleyBbodyEra[xyz.kd5ujc.scarab.ledger.state.Conway]]"
      )
    )
    assert(!scala.compiletime.testing.typeChecks("Bare[xyz.kd5ujc.scarab.ledger.state.Alonzo]()"))
    // nothing of phase 2 at any of the three: no observations, no counters, no body program
    assert(!scala.compiletime.testing.typeChecks("shelley.phase2"))
    assert(!scala.compiletime.testing.typeChecks("allegra.Observing"))
    assert(
      !scala.compiletime.testing.typeChecks(
        "mary.program[Unit](???, ???, ???, ???, ???, ???, ???, ???, ???, ???, ???, ???)(using ???, ???)"
      )
    )
    assert(!scala.compiletime.testing.typeChecks("(??? : shelley.Applied).plutus"))
    assert(!scala.compiletime.testing.typeChecks("(??? : mary.Body)"))
    // and their defects hold no script with no verdict
    assert(!scala.compiletime.testing.typeChecks("ShelleyRuleDefect.Unavailable"))
    assert(scala.compiletime.testing.typeChecks("AlonzoRuleDefect.Unavailable"))
    assertEquals(List(shelley, allegra, mary).size, 3)
  }

  test("a block whose rules read nothing is admitted with the state as it was") {
    val state = start
    assertEquals(run(Act.Nothing, state), Right(Right(state)))
  }

  test(
    "the governance state the rules hold is read from the node's record and written back over it"
  ) {
    val state = start
    val base = record(state.ls.utxo.gov)
    // read and kept: written back as it was read
    assertEquals(applied(run(Act.Holds(identity), state)).ls, state.ls)
    // read and changed: written back over the record it was read from
    val other = PParams[Shelley](
      ShelleyPParams.fromStored(TestLedger.params(3)).fold(e => fail(s"$e"), identity)
    )
    val change: ShelleyGovState[Shelley] => ShelleyGovState[Shelley] =
      _.copy(sgsPrevPParams = other)
    val held = ShelleyGovStateRecord.fromStored[Shelley](base).fold(e => fail(s"$e"), identity)
    val after = applied(run(Act.Holds(change), state))
    assertEquals(
      record(after.ls.utxo.gov),
      ShelleyGovStateRecord.toStored[Shelley](change(held), base, TestLedger.globals.quorum)
    )
    assertNotEquals(record(after.ls.utxo.gov), base)
    assertEquals(after.blocksMade, state.blocksMade)
  }

  test(
    "every failure is a refusal; a defect after a failure refuses on it; a defect alone is none"
  ) {
    val state = start
    assertEquals(run(Act.Fails, state), Right(Left(NonEmptyChain(wrong, wrong) -> None)))
    assertEquals(
      run(Act.FailsThenDefect, state),
      Right(Left(NonEmptyChain.one(wrong) -> Some(ShelleyRuleDefect.UtxoState(defect))))
    )
    assertEquals(run(Act.Defect, state), Left(ShelleyRuleDefect.UtxoState(defect)))
  }

object ShelleyBbodyBlockRunSuite extends munit.Assertions:
  /** What the stub's rules do: nothing; read the governance state and set it changed by `change`;
    * fail twice; fail and then raise a defect; raise a defect.
    */
  enum Act:
    case Nothing
    case Holds(change: ShelleyGovState[Shelley] => ShelleyGovState[Shelley])
    case Fails
    case FailsThenDefect
    case Defect

  val wrong: ShelleyBbodyPredFailure[Shelley] =
    ShelleyBbodyPredFailure.WrongBlockBodySizeBBODY(Mismatch(1L, 2L))

  val defect: UtxoStateDefect =
    UtxoStateDefect.Vocab(SlotNo.fromBigInt(BigInt(-1)).fold(identity, s => fail(s"slot $s")))

  /** A run of era `E` whose BBODY does nothing, which slice 10b's Shelley BBODY takes the place of:
    * a run at the era exists with no more than its BBODY given.
    */
  final class Bare[E <: EraTag]()(using
      ShelleyBbodyEra[E],
      ShelleyGovStateRecord[E],
      StoredTxOut[E],
      GovState[E] =:= StoredShelleyGovState
  ) extends ShelleyBbodyBlockRun[E]:
    import RuleT.given

    protected def eraBbody[H](
        env: BbodyEnv[E],
        block: Block[H, E],
        context: UtxoContext[E],
        verdicts: Verdicts,
        decoder: ScriptDecoder[Id]
    )(using h: EraBlockHeader[H, E], header: TPraosEraBlockHeader[H, E]): F[Unit] = Monad[F].unit

  /** Shelley's run with `act` as its BBODY. */
  final class Stub(act: Act) extends ShelleyBbodyBlockRun[Shelley]:
    import RuleT.given

    protected def eraBbody[H](
        env: BbodyEnv[Shelley],
        block: Block[H, Shelley],
        context: UtxoContext[Shelley],
        verdicts: Verdicts,
        decoder: ScriptDecoder[Id]
    )(using
        h: EraBlockHeader[H, Shelley],
        header: TPraosEraBlockHeader[H, Shelley]
    ): F[Unit] =
      val raise = summon[Raise[F, UtxoStateDefect]].raise[UtxoStateDefect, Unit](defect)
      val judge = summon[Judge[F, ShelleyBbodyPredFailure[Shelley]]]
      act match
        case Act.Nothing => Monad[F].unit
        case Act.Holds(change) =>
          val held = summon[Stateful[F, ShelleyGovState[Shelley]]]
          held.get.flatMap(g => held.set(change(g)))
        case Act.Fails           => judge.fail(wrong) *> judge.fail(wrong)
        case Act.FailsThenDefect => judge.fail(wrong) *> raise
        case Act.Defect          => raise

    /** The run's result, its refusal as its failures and the defect that stopped it, if one did. */
    def seen(result: Result): Seen = result.map(
      _.bimap(
        {
          case Refusal.Failed(failures)          => failures -> None
          case Refusal.Stopped(failures, defect) => failures -> Some(defect)
        },
        _.state
      )
    )

  type Seen = Either[
    ShelleyRuleDefect,
    Either[
      (NonEmptyChain[ShelleyBbodyPredFailure[Shelley]], Option[ShelleyRuleDefect]),
      ShelleyBbodyState[Shelley]
    ]
  ]

  def record(g: GovState[Shelley]): StoredShelleyGovState = g

  /** The first Shelley block of the era chain's recorded blocks, whose body the stub never reads.
    */
  private lazy val block: Block[Unit, Shelley] =
    val body = Files
      .readString(Path.of("fixtures/eras/blocks.hex"))
      .linesIterator
      .map(_.trim.split("\\s+").last)
      .filter(h => h.nonEmpty && !h.startsWith("8200") && !h.startsWith("8201"))
      .map(h => Bytes.fromHex(h).fold(e => fail(e.toString), identity))
      .flatMap(raw =>
        DecodedBlock.decode(raw) match
          case Right(Right(d)) => ShelleyBlockBody.shelleyOf(d, StateLayout.Node11_1).toOption
          case _               => None
      )
      .nextOption()
      .getOrElse(fail("no Shelley block"))
    Block[Unit, Shelley]((), body)

  private given EraBlockHeader[Unit, Shelley] with
    def blockIssuerBlockHeader(b: Block[Unit, Shelley]): KeyHash[BlockIssuer] =
      KeyHash
        .fromBytes[BlockIssuer](Bytes(Vector.fill(28)(0.toByte)))
        .fold(e => fail(s"$e"), identity)
    def blockBodySizeBlockHeader(b: Block[Unit, Shelley]): Long = 0L
    def blockBodyHashBlockHeader(b: Block[Unit, Shelley]): Hash32 =
      EraBlockBody.shelley.hashBlockBody(b.blockBody)
    def slotNoBlockHeader(b: Block[Unit, Shelley]): SlotNo = SlotNo.fromUnsigned(0L)

  private given TPraosEraBlockHeader[Unit, Shelley] with {}

  /** BBODY's state of an empty Shelley ledger state, its record of the governance state the test
    * ledger's, which Shelley's parameters read.
    */
  def start: ShelleyBbodyState[Shelley] =
    ShelleyBbodyState[Shelley](
      LedgerState[Shelley](
        LedgerStateGen.shelleyCert,
        UTxOState[Shelley](
          UtxoTables(Utxo.empty),
          Coin.zero,
          Coin.zero,
          LedgerStateGen.shelleyGov,
          LedgerStateGen.shelleyInstant,
          Coin.zero
        )
      ),
      BlocksMade.empty
    )

  def run(act: Act, state: ShelleyBbodyState[Shelley]): Seen =
    val stub = Stub(act)
    stub.seen(
      stub.bbody[Unit](
        TestLedger.globals,
        BbodyEnv[Shelley](
          PParams[Shelley](
            ShelleyPParams.fromStored(TestLedger.params(2)).fold(e => fail(s"$e"), identity)
          ),
          ChainAccountState(Coin.zero, Coin.zero)
        ),
        block,
        TestLedger.globals.systemStart,
        ConwayImp.horizon,
        state,
        Verdicts.Direct,
        ScarabEvaluator.defaultDecoder
      )
    )

  def applied(seen: Seen): ShelleyBbodyState[Shelley] = seen match
    case Right(Right(state)) => state
    case other               => fail(s"not admitted: $other")
