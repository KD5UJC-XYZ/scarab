// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node.ntc

import xyz.kd5ujc.scarab.ledger.era.FlatRuleCells
import cats.syntax.all.*
import java.nio.file.Path
import munit.FunSuite
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.ledger.rules.{EraNes, Sts, Tick}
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
import xyz.kd5ujc.scarab.node.mempool.{LocalSubmission, MempoolState, PoolLedger, Source}

/** The pre-Conway mempool on the era rules held to the flat one it replaced (#85, stage 5, slice
  * 12), on every case of the reference-refusal corpus of an era from Shelley to Babbage
  * (`fixtures/reference/refusals`), the transactions the reference admitted before a case among
  * them: each submission put through the node's pool ([[MempoolState.add]], the era's LEDGER on the
  * era's types, [[EarlierPoolLedger]]), each admission's ledger state the next one's.
  *
  * Each admission leaves the ledger state the flat path the pool ran before left (the era's first
  * measure on the flat transaction, then the flat LEDGER), as recorded before the flat rules were
  * deleted (`fixtures/pre-conway-flat-rules`, once the two agreed). The case's refusal by the era
  * ([[LedgerFailureCbor]]) is the reference's, byte for byte, on every case
  * ([[ReferenceRefusalSuite]] holds the same of the node's answer).
  */
class EarlierMempoolDifferentialSuite
    extends FunSuite
    with xyz.kd5ujc.scarab.ledger.FlatRulesRecorded:
  import ReferenceRefusalSuite.*

  protected def recordingName: String = "earlier-mempool.jsonl"

  private val loaded = load(Path.of("fixtures/reference/refusals"))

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
          s"${c.path}/${rc.label}: the era mempool gives the flat one's states and the reference's refusal"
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
            Vector(outcome match
              case Side.Accepted       => "A"
              case Side.Refused(bytes) => FlatRuleCells.bytes(bytes)
              case Side.Unjudged(what) => FlatRuleCells.value(what))
          )
          outcome match
            case Side.Refused(Some(era)) =>
              assertEquals(era.hex, rc.reason.hex, s"$key: the era's bytes are the reference's")
            case other => fail(s"$key: $other")
        }
      }

  /** The case `rc` of era `E` through the pool: each item before it admitted, the ledger state
    * after each as recorded, then the case's own answer.
    */
  private def compared[E <: EraTag](c: Corpus, rc: RefusalCase)(using
      sbe: ShelleyBasedEra[E]
  ): Side =
    val at = recorded[E](c, rc, c.build).fold(p => fail(p.show), identity)
    val env = at.env
    val slot = SlotNo.fromBigInt(rc.tipSlot + 1).fold(e => fail(s"$e"), identity)
    val ticked = Sts(Tick.sts[E])(env.rules, (), at.nes, slot).fold(f => fail(f.show), identity)
    val base = PoolLedger
      .of(EraNes.InEra(sbe, ticked), c.build, xyz.kd5ujc.scarab.ledger.state.LeiosVoteKeys.Bls)
      .fold(f => fail(s"$f"), _.fold(u => fail(s"$u"), identity))
    val era = rc.era.wire
    val start = MempoolState.empty(Right(base), rc.tipSlot, None)
    val pool = rc.before.zipWithIndex.foldLeft(start) { case (pool, (raw, index)) =>
      val submission = LocalSubmission.unwrap(raw).fold(r => fail(r.message), identity)
      pool.add(submission, env, Source.Local) match
        case Right((next, _)) =>
          recordedAs(s"item $index", Vector(FlatRuleCells.value(stateOf(next))))
          next
        case Left(rejection) => fail(s"${rc.label}: item $index before the case: $rejection")
    }
    val submission = LocalSubmission.unwrap(rc.item).fold(r => fail(r.message), identity)
    pool.add(submission, env, Source.Local) match
      case Right(_) => Side.Accepted
      case Left(rejection) =>
        LocalSubmission
          .reasonItem(rejection, Some(era))
          .fold(e => Side.Unjudged(e.message), b => Side.Refused(Some(b)))

  /** The ledger state of the pool's ledger after its transactions, before Conway. */
  private def stateOf(pool: MempoolState): Option[Any] = pool.current match
    case Right(l: xyz.kd5ujc.scarab.node.mempool.EarlierPoolLedger[?]) => Some(l.ls)
    case _                                                             => None
