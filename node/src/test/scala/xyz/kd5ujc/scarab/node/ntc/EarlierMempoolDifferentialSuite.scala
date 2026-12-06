// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node.ntc

import cats.syntax.all.*
import java.nio.file.Path
import munit.FunSuite
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.ledger.rules.{EraNes, PreConway, Sts, Tick}
import xyz.kd5ujc.scarab.ledger.state.{
  Allegra,
  Alonzo,
  Babbage,
  EraTag,
  Mary,
  Shelley,
  ShelleyBasedEra,
  SlotNo
}
import xyz.kd5ujc.scarab.node.mempool.{FlatPool, LocalSubmission, MempoolState, PoolLedger, Source}

/** The pre-Conway mempool on the era rules against the flat one it replaced (#85, stage 5, slice
  * 12), on every case of the reference-refusal corpus of an era from Shelley to Babbage
  * (`fixtures/reference/refusals`), the transactions the reference admitted before a case among
  * them: each submission put through the node's pool ([[MempoolState.add]], the era's LEDGER on the
  * era's types, [[EarlierPoolLedger]]) and through the flat path the pool ran before (the era's
  * first measure on the flat transaction, then the flat LEDGER, `rules.ShelleyLedger`, from the
  * same state, at the same environment), each admission's ledger state the next one's.
  *
  * Both must give the same verdict on every submission and leave the same ledger state after every
  * admission. Where both refuse, the era's refusal ([[LedgerFailureCbor]]) is the reference's, byte
  * for byte, on every case ([[ReferenceRefusalSuite]] holds the same of the node's answer); the
  * flat encoder's ([[PreConwayFailureCbor]]) must give the same bytes but where it is named
  * ([[flatDiffers]]), the era's then matching the reference and the flat one not.
  */
class EarlierMempoolDifferentialSuite
    extends FunSuite
    with xyz.kd5ujc.scarab.ledger.FlatRulesRecorded:
  import ReferenceRefusalSuite.*

  protected def recordingName: String = "earlier-mempool.jsonl"

  private val loaded = load(Path.of("fixtures/reference/refusals"))

  /** The cases where the flat encoder's bytes are not the reference's, and the era encoder's are:
    * none known yet.
    */
  private val flatDiffers: Set[String] = Set.empty

  private enum Side:
    case Accepted
    case Refused(bytes: Option[Bytes])
    case Unjudged(what: String)

  loaded match
    case Left(problem) => test("the refusal corpus reads")(fail(problem.show))
    case Right(corpus) =>
      val earlier =
        corpus.corpora.flatMap(c => c.cases.filter(_.era != RefusalEra.Conway).map(c -> _))
      test("the corpus holds cases of every era from Shelley to Babbage") {
        assertEquals(
          earlier.map(_._2.era).toSet,
          Set(
            RefusalEra.Shelley,
            RefusalEra.Allegra,
            RefusalEra.Mary,
            RefusalEra.Alonzo,
            RefusalEra.Babbage
          )
        )
      }
      earlier.foreach { (c, rc) =>
        recordedTest(
          s"${c.path}/${rc.label}",
          s"${c.path}/${rc.label}: the era mempool and the flat one agree"
        ) {
          val outcome = rc.era match
            case RefusalEra.Shelley => compared[Shelley](c, rc)
            case RefusalEra.Allegra => compared[Allegra](c, rc)
            case RefusalEra.Mary    => compared[Mary](c, rc)
            case RefusalEra.Alonzo  => compared[Alonzo](c, rc)
            case RefusalEra.Babbage => compared[Babbage](c, rc)
            case RefusalEra.Conway  => fail("a Conway case")
          val key = s"${c.path}/${rc.label}"
          recordedAs(
            "case",
            Vector(outcome._1 match
              case Side.Accepted       => "A"
              case Side.Refused(bytes) => xyz.kd5ujc.scarab.ledger.era.FlatRuleCells.bytes(bytes)
              case Side.Unjudged(what) => xyz.kd5ujc.scarab.ledger.era.FlatRuleCells.value(what))
          )
          outcome match
            case (Side.Refused(Some(era)), Side.Refused(flat)) =>
              assertEquals(era.hex, rc.reason.hex, s"$key: the era's bytes are the reference's")
              if flatDiffers(key) then assertNotEquals(flat.map(_.hex), Some(rc.reason.hex), key)
              else assertEquals(flat.map(_.hex), Some(rc.reason.hex), key)
            case other => fail(s"$key: $other")
        }
      }

  /** The case `rc` of era `E` through both paths: each item before it admitted by both, with the
    * same ledger state after each, then the case's own answers.
    */
  private def compared[E <: EraTag](c: Corpus, rc: RefusalCase)(using
      pre: PreConway[E]
  ): (Side, Side) =
    given ShelleyBasedEra[E] = pre.era
    val at = recorded[E](c, rc, c.build).fold(p => fail(p.show), identity)
    val env = at.env
    val slot = SlotNo.fromBigInt(rc.tipSlot + 1).fold(e => fail(s"$e"), identity)
    val ticked = Sts(Tick.sts[E])(env.rules, (), at.nes, slot).fold(f => fail(f.show), identity)
    val base = PoolLedger
      .of(EraNes.InEra(pre.era, ticked), c.build)
      .fold(f => fail(s"$f"), _.fold(u => fail(s"$u"), identity))
    val era = rc.era.wire
    val start = (MempoolState.empty(Right(base), rc.tipSlot, None), ticked.es.ls)
    val (pool, flatState) = rc.before.zipWithIndex.foldLeft(start) {
      case ((pool, flatState), (raw, index)) =>
        val submission = LocalSubmission.unwrap(raw).fold(r => fail(r.message), identity)
        val eraSide = pool.add(submission, env, Source.Local)
        val flatSide = FlatPool
          .admit[E](submission.raw, era, env, base, ticked.es.chainAccount, flatState, rc.tipSlot)
        (eraSide, flatSide) match
          case (Right((next, _)), Right(after)) =>
            assertEquals(
              FlatPool.stateOf(next),
              Some(after),
              s"${rc.label}: the state after item $index"
            )
            recordedAs(
              s"item $index",
              Vector(xyz.kd5ujc.scarab.ledger.era.FlatRuleCells.value(FlatPool.stateOf(next)))
            )
            (next, after)
          case other => fail(s"${rc.label}: item $index before the case: $other")
    }
    val submission = LocalSubmission.unwrap(rc.item).fold(r => fail(r.message), identity)
    val eraSide = pool.add(submission, env, Source.Local) match
      case Right(_) => Side.Accepted
      case Left(rejection) =>
        LocalSubmission
          .reasonItem(rejection, Some(era))
          .fold(e => Side.Unjudged(e.message), b => Side.Refused(Some(b)))
    val flatSide =
      FlatPool.admit[E](
        submission.raw,
        era,
        env,
        base,
        ticked.es.chainAccount,
        flatState,
        rc.tipSlot
      ) match
        case Right(_) => Side.Accepted
        case Left(Left(failures)) =>
          Side.Refused(
            PreConwayFailureCbor.applyTxError(era, failures.toList.toVector).toOption.flatten
          )
        case Left(Right(failure)) => Side.Unjudged(failure.message)
    (eraSide, flatSide)
