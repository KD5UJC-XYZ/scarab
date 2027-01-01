// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.engine

import java.util.Base64
import munit.FunSuite
import xyz.kd5ujc.scarab.codec.{Bytes, Cbor, Node, Value}
import xyz.kd5ujc.scarab.consensus.state.{MirrorClock, Placement}
import xyz.kd5ujc.scarab.ledger.era.IsPhase2Valid
import xyz.kd5ujc.scarab.ledger.era.rules.{
  DijkstraLedgerPredFailure,
  DijkstraMempoolPredFailure,
  EntitiesPredFailure
}
import xyz.kd5ujc.scarab.ledger.state.TxIx
import xyz.kd5ujc.scarab.node.ntc.{ContextErrorTags, DijkstraFailureCbor}
import xyz.kd5ujc.scarab.protocol.{Era, ReferenceBuild}

/** [[LedgerEngine]] answers on every case of [[DijkstraVectors]] what the ledger of each build
  * answers: the same bytes malformed, the same failures in the same order as the ledger encodes
  * them, but for two texts ([[reworded]]), and the same flag and whole state after.
  */
class DijkstraEngineReferenceSuite extends FunSuite:
  import DijkstraVectors.{Answer, Case, Group, Judged, WholeState, right}

  /** The name cabal gave a package where the text of a slot past the horizon has it: the oracle's
    * build and the node's release name theirs differently, by a hash or by the place it was built.
    */
  private val package_ = raw"""(srcLocPackage = "[a-z-]+-[0-9.]+)-[0-9A-Za-z]+""".r

  /** The texts in `n` that are compared otherwise than whole, as encoded, each with what is
    * compared in its place: of a slot past the horizon the text without the packages' hashes, and
    * of a failed PlutusV4 script the cause. That text is the second of the three fields of the
    * script's description, of which the third is the Base64 of `[version, [language, script], …]`.
    * The ledger prints the script's context there, and the node has no printer for V4's yet (#796).
    * The engine's answer has the context itself, whose bytes are the third field.
    */
  private def reworded(n: Node): Vector[(Bytes, String)] = n.value match
    case Value.Arr(fields @ Vector(_, text, context)) =>
      (text.value, context.value) match
        case (Value.Text(shown), Value.ByteString(encoded))
            if encoded.size > 32 && Base64.getDecoder.decode(encoded.toArray)(3) == 3 =>
          Vector(written(text) -> causeOf(shown))
        case _ => fields.flatMap(reworded)
    case Value.Arr(fields)   => fields.flatMap(reworded)
    case Value.Tag(_, inner) => reworded(inner)
    case Value.Text(shown) if shown.contains("PastHorizon {") =>
      Vector(written(n) -> s"(${package_.replaceAllIn(shown, "$1")})")
    case _ => Vector.empty

  /** The bytes of a text that is not compared whole, which have to be the ones the ledger writes
    * for it: of a definite length, in the fewest bytes.
    */
  private def written(text: Node): Bytes =
    assertEquals(text.original, right(Cbor.encode(text.value, Cbor.Limits.Unbounded)))
    text.original

  /** `bytes`, which are one item of CBOR, in hex but for the texts of [[reworded]]. */
  private def comparable(bytes: Bytes): String =
    reworded(right(Cbor.decode(bytes, Cbor.Limits.Unbounded)))
      .foldLeft(bytes.hex) { case (hex, (text, instead)) => hex.replace(text.hex, instead) }

  /** The term that the ledger's text has as the cause of a failure, `error` or a builtin. */
  private val causedBy = raw"(?m)^Caused by: (\w+)$$".r

  /** The division by zero of the one case that fails in a builtin, in the node's own text. The
    * ledger's text has the builtin and not its error, so any other error here is a difference.
    */
  private val dividedByZero = raw"CekError Builtin DivideInteger DivisionByZero(?:; trace: .*)?".r

  /** The ledger's sentence for `error` and for a failed builtin, which the term after it tells
    * apart (`CekEvaluationFailure`, `Cek/Internal.hs:689-690`, plutus 1.73.0.0, 88917934).
    */
  private val evaluationFailed = "The machine terminated because of an error, either from a " +
    "built-in function or from an explicit use of 'error'."

  /** Why the script failed, by the ledger's text or by the node's own. */
  private def causeOf(shown: String): String = shown match
    case "CekError ErrorTerm"        => "(error)"
    case "execution budget exceeded" => "(budget)"
    case dividedByZero()             => "(divideinteger)"
    case ledgers =>
      causedBy.findFirstMatchIn(ledgers).map(_.group(1).toLowerCase) match
        case Some(term) if ledgers.contains(evaluationFailed)           => s"($term)"
        case None if ledgers.contains("due to overspending the budget") => "(budget)"
        case _ => fail(s"another cause: $shown")

  /** What the engine answers, in the form of the fixture. */
  private def answer(of: Judged)(
      verdict: Either[NoVerdict, TxVerdict]
  ): Either[NoVerdict, (String, Vector[String])] =
    given ContextErrorTags = ContextErrorTags.of(of.build)
    verdict.map {
      case TxVerdict.Accepted(next, flag) =>
        accepted(of.written(next.state(EngineEra.InDijkstra).getOrElse(fail("another era"))), flag)
      case TxVerdict.Malformed(_)                                => ("malformed", Vector.empty)
      case TxVerdict.Refused(Failures.DijkstraMempool(failures)) =>
        // `[[7, failures]]`, of which the ledger writes the failures
        val sent = right(DijkstraFailureCbor.applyTxError(failures))
        ("refused", Vector(comparable(Bytes(sent.value.drop(3)))))
      case TxVerdict.Refused(Failures.DijkstraLedger(failures)) =>
        (
          "refused",
          failures.toChain.toVector.map(f => comparable(right(DijkstraFailureCbor.ledger(f))))
        )
      case TxVerdict.Refused(other) => fail(s"another era's failures: $other")
    }

  /** The build whose name for a legacy withdrawal of a part each failure of `verdict` has. */
  private def legacyPart(verdict: TxVerdict): Vector[ReferenceBuild] =
    val failures = verdict match
      case TxVerdict.Refused(Failures.DijkstraLedger(all)) => all.toChain.toVector
      case TxVerdict.Refused(Failures.DijkstraMempool(all)) =>
        all.toChain.toVector.collect { case DijkstraMempoolPredFailure.LedgerFailure(e) => e }
      case other => fail(s"$other")
    failures.collect { case DijkstraLedgerPredFailure.DijkstraEntitiesFailure(e) => e }.collect {
      case EntitiesPredFailure.WithdrawalAmountsInexactInLegacyMode(_) => ReferenceBuild.Leios
      case EntitiesPredFailure.WithdrawalPositiveNonDrainingAmountsInLegacyMode(_) =>
        ReferenceBuild.Release12_0
    }

  /** The flag, the state but its outputs, then each output with its input. */
  private def accepted(state: WholeState, flag: IsPhase2Valid): (String, Vector[String]) =
    val outputs = state.outputs.toVector.map((in, out) => s"${in.hex} ${out.hex}").sorted
    ("accepted", flag.toString +: state.withoutOutputs.hex +: outputs)

  /** The flag of a transaction in a block is the last of its four fields. */
  private def flagOf(block: Bytes): IsPhase2Valid =
    right(Cbor.decode(block, Cbor.Limits.Unbounded)).value match
      case Value.Arr(Vector(_, _, _, flag)) =>
        flag.value match
          case Value.Bool(true)  => IsPhase2Valid.Phase2Valid
          case Value.Bool(false) => IsPhase2Valid.Phase2Invalid
          case other             => fail(s"no flag: $other")
      case other => fail(s"no transaction of a block: $other")

  private def expected(group: Group, flag: => IsPhase2Valid)(
      answer: Answer
  ): (String, Vector[String]) = answer match
    case Answer.Accepted(after)   => accepted(WholeState.of(after.on(group.state)), flag)
    case Answer.Refused(failures) => ("refused", failures.map(comparable))
    case Answer.Malformed         => ("malformed", Vector.empty)

  /** Where the two are not the same, in a line. */
  private def difference(
      found: Either[NoVerdict, (String, Vector[String])],
      wanted: (String, Vector[String])
  ): Option[String] = found match
    case Right(same) if same == wanted => None
    case Left(none) => Some(s"no verdict (${none.toString.take(600)}), not ${wanted._1}")
    case Right((kind, parts)) =>
      val at = parts.mkString("|").zip(wanted._2.mkString("|")).indexWhere(_ != _)
      def near(xs: Vector[String]) = xs.mkString("|").slice(at - 40, at + 200)
      Some(s"$kind ${near(parts)}\n      not ${wanted._1} ${near(wanted._2)}")

  Judged.values.foreach { of =>
    test(s"${of.build.name}: the node gives the rules the same era history") {
      val node = DijkstraVectors.setup(of.build)
      val placement = Placement(node.geometry, node.byronHistory, node.praos.forks)
      of.groups.foreach(group =>
        assertEquals(
          MirrorClock.horizon(node.mirrorStart, placement, Era.Dijkstra, group.slot.toBigInt),
          group.history
        )
      )
    }

    def compared(entry: String)(
        judge: (Group, Case) => Either[NoVerdict, TxVerdict],
        wanted: Case => Answer,
        flag: Case => IsPhase2Valid
    ): Unit =
      test(s"${of.build.name}: $entry") {
        assertEquals(of.groups.map(_.cases.size), Vector(234, 4))
        val differing = for
          group <- of.groups
          c <- group.cases
          line <- difference(answer(of)(judge(group, c)), expected(group, flag(c))(wanted(c)))
        yield s"${c.name}: $line"
        assert(differing.isEmpty, differing.mkString(s"${differing.size} differ:\n", "\n", ""))
      }

    // the two builds' constructors have one encoding, so the comparison does not tell them apart
    test(s"${of.build.name}: a legacy withdrawal of a part is refused by the build's own name") {
      val refused = for
        group <- of.groups
        c <- group.cases if c.name == "v3-withdraws-a-part"
        verdict <- Vector(
          LedgerEngine.submit(group.session, c.submission),
          LedgerEngine.inBlock(group.session, c.block, TxIx.minBound)
        )
      yield legacyPart(right(verdict))
      assertEquals(refused, Vector.fill(2)(Vector(of.build)))
    }

    // a submission has no flag of its own but true
    compared("a submission")(
      (g, c) => LedgerEngine.submit(g.session, c.submission),
      _.submitted,
      _ => IsPhase2Valid.Phase2Valid
    )
    compared("a transaction of a block")(
      (g, c) => LedgerEngine.inBlock(g.session, c.block, TxIx.minBound),
      _.inBlock,
      c => flagOf(c.block)
    )
  }
