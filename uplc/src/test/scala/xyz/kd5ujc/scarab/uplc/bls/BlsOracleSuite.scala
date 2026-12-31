// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.uplc.bls

import io.circe.Json
import io.circe.parser.parse
import java.nio.file.{Files, Path}
import xyz.kd5ujc.scarab.uplc.DefaultFun
import xyz.kd5ujc.scarab.uplc.DefaultFun.*

/** The BLS12-381 corpus of `directory` ([[BlsCorpus]]) with the reference's answers, through the
  * production operations, and through [[WrongBls]], which the comparison must tell apart.
  */
abstract class BlsOracleGate(directory: Path) extends munit.FunSuite:
  override val munitTimeout = scala.concurrent.duration.Duration(10, "min")

  private lazy val answered = BlsReplay.answered(directory)

  private val Builtins: Set[DefaultFun] = Set(
    Bls12_381_G1_add,
    Bls12_381_G1_neg,
    Bls12_381_G1_scalarMul,
    Bls12_381_G1_equal,
    Bls12_381_G1_compress,
    Bls12_381_G1_uncompress,
    Bls12_381_G1_hashToGroup,
    Bls12_381_G1_multiScalarMul,
    Bls12_381_G2_add,
    Bls12_381_G2_neg,
    Bls12_381_G2_scalarMul,
    Bls12_381_G2_equal,
    Bls12_381_G2_compress,
    Bls12_381_G2_uncompress,
    Bls12_381_G2_hashToGroup,
    Bls12_381_G2_multiScalarMul,
    Bls12_381_millerLoop,
    Bls12_381_mulMlResult,
    Bls12_381_finalVerify
  )

  test("the requests are the ones the generator gives") {
    val manifest: Json =
      parse(Files.readString(directory.resolve("corpus.json"))).fold(throw _, identity)
    def field(name: String): Long =
      manifest.hcursor.get[Long](name).fold(throw _, identity)
    assertEquals(field("namedCases"), BlsEdgeCases.all.size.toLong)
    val generated = BlsCorpus.requests(field("seed"), field("randomCases").toInt).linesIterator
    val recorded = Files.readString(directory.resolve("requests.jsonl")).linesIterator
    val differ = recorded.zipAll(generated, "", "").zipWithIndex.collect {
      case ((r, g), i) if r != g => s"line ${i + 1}: ${r.take(200)} but ${g.take(200)}"
    }
    assertEquals(differ.take(5).toVector, Vector.empty[String])
  }

  test("scarab answers every case as the reference does") {
    val differences = BlsReplay.differences(ScarabBls, answered)
    println(s"BLS12-381 oracle: ${answered.size} cases, ${differences.size} differences")
    assertEquals(differences.take(40), Vector.empty[String])
  }

  test("the reference gives the named cases the answers the mathematics gives") {
    val answers = answered.map((c, a) => c.id -> a).toMap
    val known = BlsEdgeCases.all.count(_.intent.isDefined)
    println(s"BLS12-381 oracle: $known of ${BlsEdgeCases.all.size} named cases have a known answer")
    val differ = BlsEdgeCases.all.flatMap(c =>
      c.intent.filterNot(answers.get(c.query.id).contains).map(i => s"${c.query.id}: $i")
    )
    assertEquals(differ.take(40), Vector.empty[String])
  }

  test("named and random cases each run every builtin to an answer, with every refusal") {
    val (random, named) = answered.partition(_._1.id.startsWith("random/"))
    Vector("named" -> named, "random" -> random).foreach { (kind, cases) =>
      val run = cases.collect { case (c, BlsAnswer.Point(_) | BlsAnswer.Verdict(_)) =>
        BlsCorpus.builtins(c.query)
      }
      assertEquals(Builtins -- run.flatten, Set.empty[DefaultFun], kind)
      val refusals = cases.collect { case (_, BlsAnswer.Refused(refusal)) => refusal }.toSet
      assertEquals(BlsRefusal.values.toSet -- refusals, Set.empty[BlsRefusal], kind)
      val verdicts = cases.collect {
        case (BlsCase(_, BlsQuery.Equal(group, _, _)), BlsAnswer.Verdict(v)) =>
          (group.toString, v)
        case (BlsCase(_, BlsQuery.FinalVerify(_, _)), BlsAnswer.Verdict(v)) => ("pairing", v)
      }
      val expected =
        for
          of <- Set("G1", "G2", "pairing")
          v <- Set(true, false)
        yield (of, v)
      assertEquals(expected -- verdicts, Set.empty[(String, Boolean)], kind)
    }
  }

  test("a library that is wrong in one operation is told apart") {
    val unseen = WrongBls.all.filter { wrong =>
      val cases = answered.filter((c, _) => BlsCorpus.builtins(c.query)(wrong.operation))
      BlsReplay.disagreements(wrong.backend, cases).isEmpty
    }
    assertEquals(unseen.map(_.backend.name), Vector.empty[String])
  }

/** `fixtures/reference/plutus-bls`: the answers of the pinned Haskell modules. */
final class BlsOracleSuite extends BlsOracleGate(BlsReplay.Directory)
