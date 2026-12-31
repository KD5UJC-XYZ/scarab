// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.uplc.bls

import io.circe.Decoder
import io.circe.parser.decode
import io.circe.syntax.*
import java.nio.file.{Files, Path}

import BlsCase.given

/** The corpus ([[BlsCorpus]]) with the reference's answers, replayed through a library. */
object BlsReplay:
  /** Where `requests.jsonl`, `corpus.json` and the reference's `answers.jsonl` are. */
  val Directory: Path = Path.of("fixtures/reference/plutus-bls")

  private[bls] final case class Answered(id: String, answer: BlsAnswer)

  /** A row with any other key, such as an error of the oracle's harness, is no answer. */
  private[bls] given Decoder[Answered] =
    Decoder
      .forProduct2[Answered, String, BlsAnswer]("id", "answer")(Answered(_, _))
      .validate(_.keys.exists(_.toSet == Set("id", "answer")), "keys other than id and answer")

  private def rows[A: Decoder](path: Path): Vector[A] =
    Files.readString(path).linesIterator.map(decode[A](_).fold(throw _, identity)).toVector

  def requests(directory: Path = Directory): Vector[BlsCase] =
    rows[BlsCase](directory.resolve("requests.jsonl"))

  /** Every case with the reference's answer. An answer file that is not one line for each request,
    * in the requests' order, is an error, not a shorter replay.
    */
  def answered(directory: Path = Directory): Vector[(BlsCase, BlsAnswer)] =
    val asked = requests(directory)
    val answers = rows[Answered](directory.resolve("answers.jsonl"))
    val ids = asked.map(_.id)
    if asked.isEmpty || ids.distinct.size != ids.size || answers.map(_.id) != ids then
      throw new IllegalStateException(
        s"$directory: ${answers.size} answers do not have the ids of the ${asked.size} requests"
      )
    asked.zip(answers.map(_.answer))

  /** One line for each case and way of evaluating it ([[BlsBackend.answer]],
    * [[BlsBackend.answerSharing]]) that `backend` answers unlike the reference.
    */
  def differences(backend: BlsBackend, directory: Path = Directory): Vector[String] =
    differences(backend, answered(directory))

  def differences(backend: BlsBackend, cases: Vector[(BlsCase, BlsAnswer)]): Vector[String] =
    disagreements(backend, cases).toVector

  /** The differences one after another, each computed when it is asked for. */
  def disagreements(backend: BlsBackend, cases: Vector[(BlsCase, BlsAnswer)]): Iterator[String] =
    val ways = Vector[(String, BlsQuery => BlsAnswer)](
      "" -> backend.answer,
      " with shared values" -> backend.answerSharing
    )
    for
      (asked, expected) <- cases.iterator
      (way, answer) <- ways.iterator
      got = answer(asked.query)
      if got != expected
    yield s"${asked.id}: ${backend.name}$way gives ${shown(got)}, " +
      s"the reference ${shown(expected)}, for ${asked.query.asJson.noSpaces}"

  private def shown(answer: BlsAnswer): String = answer match
    case BlsAnswer.Point(compressed) => compressed.hex
    case BlsAnswer.Verdict(value)    => value.toString
    case BlsAnswer.Refused(refusal)  => refusal.toString
    case BlsAnswer.Faulted(fault)    => s"a fault (${fault.detail})"
