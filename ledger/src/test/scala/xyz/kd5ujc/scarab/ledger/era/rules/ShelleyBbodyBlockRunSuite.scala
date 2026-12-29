// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.era.rules

import java.nio.file.{Files, Path}
import cats.{Id, Monad}
import cats.data.NonEmptyChain
import cats.mtl.{Raise, Stateful}
import cats.syntax.all.*
import munit.FunSuite
import xyz.kd5ujc.scarab.ledger.EraDefaultReaders.*
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.ledger.{TestLedger, TxOut as FlatTxOut, Utxo, Verdicts}
import xyz.kd5ujc.scarab.ledger.era.{
  Block,
  DecodedBlock,
  EraBlockBody,
  EraBlockHeader,
  EraTxError,
  Mismatch,
  PParams,
  ShelleyBlockBody,
  ShelleyGovState,
  ShelleyGovStateRecord,
  StoredTxOut,
  TPraosEraBlockHeader,
  TxOut,
  Value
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
import xyz.kd5ujc.scarab.protocol.{ReferenceBuild, StateLayout}

/** The block run of the eras whose BBODY is Shelley's ([[ShelleyBbodyBlockRun]], #85), before that
  * BBODY is written: its era's rules here are a stub ([[ShelleyBbodyBlockRunSuite.Stub]]). What it
  * holds: Shelley, Allegra and Mary each get a run, and one with nothing of phase 2 (no observer,
  * no evaluator, no counters, no body program), while no era from Alonzo on gets one; and the run
  * on a block holds the governance state of the node's record as the eras from Alonzo on do, read
  * where a rule first reads it and written back over it, the stored outputs read into the era once,
  * every failure accumulated in order, a defect after a failure a refusal; and the era witness is
  * sealed.
  */
class ShelleyBbodyBlockRunSuite extends FunSuite:
  import ShelleyBbodyBlockRunSuite.*

  test("Shelley's bbodyTransition is only at the eras whose BBODY is Shelley's") {
    // every other argument given: the era's evidence alone is resolved (`EraRule "BBODY" era ~
    // BBODY era`, `Shelley/Rules/Bbody.hs:210`, cardano-ledger f649f975)
    assert(
      scala.compiletime.testing.typeChecks(
        "ShelleyBbody.bbodyTransition[cats.Id, Unit, Shelley](???, ???)(???)(using ???, ???, ???, ???, ???, ???, ???, ???, ???)"
      )
    )
    assert(
      scala.compiletime.testing.typeChecks(
        "ShelleyBbody.bbodyTransition[cats.Id, Unit, Mary](???, ???)(???)(using ???, ???, ???, ???, ???, ???, ???, ???, ???)"
      )
    )
    assert(
      !scala.compiletime.testing.typeChecks(
        "ShelleyBbody.bbodyTransition[cats.Id, Unit, xyz.kd5ujc.scarab.ledger.state.Alonzo](???, ???)(???)(using ???, ???, ???, ???, ???, ???, ???, ???, ???)"
      )
    )
  }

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
    // and their defects have no case of their own for a script with no verdict (a defect of the
    // rules below is carried whole, `ShelleyRuleDefect.Ledger`)
    assert(!scala.compiletime.testing.typeChecks("ShelleyRuleDefect.Unavailable"))
    assert(!scala.compiletime.testing.typeChecks("ShelleyRuleDefect.ScriptUnavailable"))
    assert(scala.compiletime.testing.typeChecks("AlonzoRuleDefect.Unavailable"))
    assert(scala.compiletime.testing.typeChecks("AlonzoRuleDefect.ScriptUnavailable"))
    assertEquals(List(shelley, allegra, mary).size, 3)
  }

  test("the era witness is sealed: no instance for an era from Alonzo on can be written here") {
    // a control: the same instance of an open class of the same shape is written here
    assert(
      scala.compiletime.testing.typeChecks(
        "new Open[xyz.kd5ujc.scarab.ledger.state.Alonzo] { def injectShelley(build: ReferenceBuild): InjectShelleyUtxoFailure[xyz.kd5ujc.scarab.ledger.state.Alonzo] = ??? }"
      )
    )
    assert(
      !scala.compiletime.testing.typeChecks(
        "new ShelleyBbodyEra[xyz.kd5ujc.scarab.ledger.state.Alonzo] { def injectShelley(build: ReferenceBuild): InjectShelleyUtxoFailure[xyz.kd5ujc.scarab.ledger.state.Alonzo] = ??? }"
      )
    )
  }

  test("a block whose rules read nothing is admitted with the state as it was") {
    val state = start
    assertEquals(run(Act.Nothing, state), Right(Right(state)))
  }

  test("a record the era cannot read is read only where a rule reads it, and then is the defect") {
    val state = unreadable
    // never read: admitted with the record as it was
    assertEquals(run(Act.Nothing, state), Right(Right(state)))
    // read at the rules' first `get`: the defect, with no failure before it
    run(Act.Gets, state) match
      case Left(ShelleyRuleDefect.GovStateRead(_)) => ()
      case other                                   => fail(s"not the record's defect: $other")
  }

  test(
    "the governance state the rules hold is read from the node's record and written back over it"
  ) {
    val state = start
    val base = record(state.ls.utxo.gov)
    // read and kept: written back as it was read
    assertEquals(applied(run(Act.Holds(identity), state)).ls, state.ls)
    // read and changed: the previous parameters' Shelley fields written over the record's
    val other = PParams[Shelley](
      ShelleyPParams
        .fromStored(TestLedger.params(2).copy(minFeeA = 77))
        .fold(e => fail(s"$e"), identity)
    )
    val after = record(applied(run(Act.Holds(_.copy(sgsPrevPParams = other)), state)).ls.utxo.gov)
    assertEquals(after.prevPParams.minFeeA, BigInt(77))
    assertEquals(after.prevPParams.protocolMajor, BigInt(2))
    assertNotEquals(base.prevPParams.minFeeA, BigInt(77))
    assertEquals(after.curPParams, base.curPParams)
    assertEquals(after.futurePParams, base.futurePParams)
    assertEquals(after.curProposals, base.curProposals)
    assertEquals(after.futureProposals, base.futureProposals)
  }

  test("a stored output is read into the era once a run, and again where the set holds another") {
    // the stub records a failure for each check of what it read that does not hold
    // (`Act.ReadsOutputs`); the era's reader counts the outputs read: the first output once,
    // though asked for twice, and its replacement once
    val reads = new java.util.concurrent.atomic.AtomicInteger(0)
    val counting: StoredTxOut[Shelley] = new StoredTxOut[Shelley]:
      def toStored(out: TxOut[Shelley]): FlatTxOut = StoredTxOut.shelley.toStored(out)
      def storedValue(value: Value[Shelley]): xyz.kd5ujc.scarab.ledger.Value =
        StoredTxOut.shelley.storedValue(value)
      private[ledger] def fromStored(out: FlatTxOut): Either[EraTxError, TxOut[Shelley]] =
        reads.incrementAndGet()
        StoredTxOut.shelley.fromStored(out)
    assertEquals(run(Act.ReadsOutputs, start)(using counting), Right(Right(start)))
    assertEquals(reads.get(), 2)
  }

  test(
    "every failure is a refusal, in the reference's order; a defect after a failure refuses on it; a defect alone is none"
  ) {
    val state = start
    // recorded `wrong` then `other` at the root, reported in the reference's order: each put in
    // front of the root's list (`Extended.hs:708`, cardano-ledger f649f975), which is returned as
    // it is (`:610-622`; `Judgment.flatten`)
    assertEquals(run(Act.Fails, state), Right(Left(NonEmptyChain(other, wrong) -> None)))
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
    case Gets
    case Holds(change: ShelleyGovState[Shelley] => ShelleyGovState[Shelley])
    case ReadsOutputs
    case Fails
    case FailsThenDefect
    case Defect

  val wrong: ShelleyBbodyPredFailure[Shelley] =
    ShelleyBbodyPredFailure.WrongBlockBodySizeBBODY(Mismatch(1L, 2L))

  val other: ShelleyBbodyPredFailure[Shelley] =
    ShelleyBbodyPredFailure.WrongBlockBodySizeBBODY(Mismatch(3L, 4L))

  /** A check of `Act.ReadsOutputs` that did not hold, by its number. */
  def unheld(check: Long): ShelleyBbodyPredFailure[Shelley] =
    ShelleyBbodyPredFailure.WrongBlockBodySizeBBODY(Mismatch(-check, -check))

  /** A class of the era witness's shape that is not sealed: the control of the sealing test. */
  trait Open[E <: EraTag]:
    def injectShelley(build: ReferenceBuild): InjectShelleyUtxoFailure[E]

  private val owner = TestLedger.key()
  private val input = TestLedger.txIn(7)
  private val first = TestLedger.out(owner.address(), 1000000)
  private val replacement = TestLedger.out(owner.address(), 2000000)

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
  final class Stub(act: Act)(using StoredTxOut[Shelley]) extends ShelleyBbodyBlockRun[Shelley]:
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
        case Act.Gets    => summon[Stateful[F, ShelleyGovState[Shelley]]].get.void
        case Act.Holds(change) =>
          val held = summon[Stateful[F, ShelleyGovState[Shelley]]]
          held.get.flatMap(g => held.set(change(g)))
        case Act.ReadsOutputs =>
          // the same stored output read twice is the same era output, read once; another
          // output at the same input is read again, as the era reads it
          val outputs = summon[StoredOutputs[F, Shelley]]
          for
            once <- outputs.read(Map(input -> first))
            again <- outputs.read(Map(input -> first))
            replaced <- outputs.read(Map(input -> replacement))
            expected = (
              StoredTxOut.shelley.fromStored(first).toOption,
              StoredTxOut.shelley.fromStored(replacement).toOption
            )
            checks = List(
              1L -> (expected._1.isDefined && once.unUTxO.get(input) == expected._1),
              2L -> (again.unUTxO.get(input) == once.unUTxO.get(input)),
              3L -> (expected._2.isDefined && replaced.unUTxO.get(input) == expected._2),
              4L -> (expected._1 != expected._2)
            )
            _ <- checks.traverse_((n, held) =>
              if held then Monad[F].unit else judge.fail(unheld(n))
            )
          yield ()
        case Act.Fails           => judge.fail(wrong) *> judge.fail(other)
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

  /** [[start]] with a record of the governance state whose current parameters Shelley's do not
    * read: a block header size past a `Word16`.
    */
  def unreadable: ShelleyBbodyState[Shelley] =
    val gov = LedgerStateGen.shelleyGov
    ShelleyBbodyState
      .ls[Shelley]
      .andThen(LedgerState.utxo[Shelley])
      .andThen(UTxOState.gov[Shelley])
      .replace(gov.copy(curPParams = gov.curPParams.copy(maxBlockHeaderSize = BigInt(1) << 20)))(
        start
      )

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
        ),
        None
      ),
      BlocksMade.empty
    )

  def run(act: Act, state: ShelleyBbodyState[Shelley])(using
      StoredTxOut[Shelley]
  ): Seen =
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
