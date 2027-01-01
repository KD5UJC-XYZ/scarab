// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.engine

import cats.syntax.all.*
import java.util.Base64
import munit.FunSuite
import xyz.kd5ujc.scarab.codec.{Bytes, Cbor, Node, Value}
import xyz.kd5ujc.scarab.ledger.state.TxIx
import xyz.kd5ujc.scarab.node.ntc.{ContextErrorTags, DijkstraFailureCbor}

/** [[LedgerEngine]] answers on every case of [[DijkstraVectors]] what the ledger of each build
  * answers: the same bytes malformed, the same failures in the same order as the ledger encodes
  * them (but the text of a failed PlutusV4 script, [[unprinted]]), and the same whole state after.
  */
class DijkstraEngineReferenceSuite extends FunSuite:
  import DijkstraVectors.{Answer, Case, Group, Judged, WholeState}

  /** The name cabal gave a package where the text of a slot past the horizon has it: the oracle's
    * build and the node's release name theirs differently, by a hash or by the place it was built.
    */
  private val package_ = raw"""(srcLocPackage = "[a-z-]+-[0-9.]+)-[0-9A-Za-z]+""".r

  /** The text of each failed PlutusV4 script in `n`: the second of the three fields of its
    * description, of which the third is the Base64 of `[version, [language, script], …]`. The
    * ledger prints the script's context there, and the node has no printer for V4's yet (#796). The
    * engine's answer has the cause and the context itself, whose bytes are the third field.
    */
  private def unprinted(n: Node): Vector[Bytes] = n.value match
    case Value.Arr(fields @ Vector(_, text, context)) =>
      (text.value, context.value) match
        case (Value.Text(_), Value.ByteString(encoded))
            if encoded.size > 32 && Base64.getDecoder.decode(encoded.toArray)(3) == 3 =>
          Vector(text.original)
        case _ => fields.flatMap(unprinted)
    case Value.Arr(fields)   => fields.flatMap(unprinted)
    case Value.Tag(_, inner) => unprinted(inner)
    case _                   => Vector.empty

  /** `bytes` in hex, without the texts of [[unprinted]]; or, with a slot past the horizon, as
    * Latin-1, which keeps each byte, without the packages' hashes and without the length of the
    * text that has them.
    */
  private def comparable(bytes: Bytes): String =
    val text = new String(bytes.toArray, "ISO-8859-1")
    if text.contains("PastHorizon {") then
      package_.replaceAllIn(text, "$1").replaceAll("(?s)\u0079..PastHorizon", "PastHorizon")
    else
      unprinted(DijkstraVectors.right(Cbor.decode(bytes, Cbor.Limits.Unbounded)))
        .foldLeft(bytes.hex)((hex, text) => hex.replace(text.hex, "(text)"))

  /** What the engine answers, in the form of the fixture. */
  private def answer(of: Judged)(
      verdict: Either[NoVerdict, TxVerdict]
  ): Either[String, (String, Vector[String])] =
    given ContextErrorTags = ContextErrorTags.of(of.build)
    verdict.leftMap(_.toString).flatMap {
      case TxVerdict.Accepted(next, _) =>
        val after = next.state(EngineEra.InDijkstra).getOrElse(fail("another era"))
        Right(accepted(of.written(after)))
      case TxVerdict.Malformed(_) => Right(("malformed", Vector.empty))
      case TxVerdict.Refused(Failures.DijkstraMempool(failures)) =>
        DijkstraFailureCbor
          .applyTxError(failures)
          // `[[7, failures]]`, of which the ledger writes the failures
          .bimap(_.toString, bytes => ("refused", Vector(comparable(Bytes(bytes.value.drop(3))))))
      case TxVerdict.Refused(Failures.DijkstraLedger(failures)) =>
        failures.toChain.toVector
          .traverse(DijkstraFailureCbor.ledger(_))
          .bimap(_.toString, bytes => ("refused", bytes.map(comparable)))
      case TxVerdict.Refused(other) => fail(s"another era's failures: $other")
    }

  /** The state but its outputs, then each output with its input. */
  private def accepted(state: WholeState): (String, Vector[String]) =
    val outputs = state.outputs.toVector.map((in, out) => s"${in.hex} ${out.hex}").sorted
    ("accepted", state.withoutOutputs.hex +: outputs)

  private def expected(group: Group)(answer: Answer): (String, Vector[String]) = answer match
    case Answer.Accepted(after)   => accepted(WholeState.of(after.on(group.state)))
    case Answer.Refused(failures) => ("refused", failures.map(comparable))
    case Answer.Malformed         => ("malformed", Vector.empty)

  /** Where the two are not the same, in a line. */
  private def difference(
      found: Either[String, (String, Vector[String])],
      wanted: (String, Vector[String])
  ): Option[String] = found match
    case Right(same) if same == wanted => None
    case Left(none)                    => Some(s"no verdict (${none.take(600)}), not ${wanted._1}")
    case Right((kind, parts)) =>
      val at = parts.mkString("|").zip(wanted._2.mkString("|")).indexWhere(_ != _)
      def near(xs: Vector[String]) = xs.mkString("|").slice(at - 40, at + 200)
      Some(s"$kind ${near(parts)}\n      not ${wanted._1} ${near(wanted._2)}")

  Judged.values.foreach { of =>
    def compared(entry: String)(
        judge: (Group, Case) => Either[NoVerdict, TxVerdict],
        wanted: Case => Answer
    ): Unit =
      test(s"${of.build.name}: $entry") {
        assertEquals(of.groups.map(_.cases.size), Vector(215, 2))
        val differing = for
          group <- of.groups
          c <- group.cases
          line <- difference(answer(of)(judge(group, c)), expected(group)(wanted(c)))
        yield s"${c.name}: $line"
        assert(differing.isEmpty, differing.mkString(s"${differing.size} differ:\n", "\n", ""))
      }

    compared("a submission")((g, c) => LedgerEngine.submit(g.session, c.submission), _.submitted)
    compared("a transaction of a block")(
      (g, c) => LedgerEngine.inBlock(g.session, c.block, TxIx.minBound),
      _.inBlock
    )
  }
