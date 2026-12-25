// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.storage.haskell.state

import io.circe.{Json, parser}
import munit.FunSuite
import scala.io.Source
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.ledger.rules.{EraNes, RewardPulserFixture, Rewards}
import xyz.kd5ujc.scarab.ledger.state.*
import xyz.kd5ujc.scarab.ledger.state.StateAssertions.assertSame

/** Complete encoded results of the unchanged released Haskell API, including likelihoods. */
class RewardOracleSuite extends FunSuite:
  import HaskellStateCodecs.pulsingRewUpdate
  import RewardOracleCases.Operation
  given ProtVer = Versions.eraLow(ShelleyBasedEra.SConway)

  private def load(name: String, corpus: String = "rewards-1.19.0.1"): Vector[Json] =
    val stream = Option(getClass.getClassLoader.getResourceAsStream(s"$corpus/$name.gz"))
      .getOrElse(fail(s"missing oracle resource $name"))
    val source = Source.fromInputStream(new java.util.zip.GZIPInputStream(stream))
    val text =
      try source.mkString
      finally source.close()
    parser.parse(text).flatMap(_.as[Vector[Json]]).fold(e => fail(e.toString), identity)

  private def field[A: io.circe.Decoder](json: Json, name: String): A =
    json.hcursor.get[A](name).fold(e => fail(e.toString), identity)

  private def readState(json: Json, name: String): PulsingRewUpdate =
    val bytes = Bytes.fromHex(field[String](json, name)).fold(e => fail(e.toString), identity)
    pulsingRewUpdate.decodeBytes(bytes, HaskellState.limits).fold(e => fail(e.render), identity)

  test("oracle inputs remain bound to the exact shared deterministic fixtures") {
    assertEquals(
      Json.arr(RewardOracleCases.inputs.map(RewardOracleCases.json)*),
      Json.arr(load("inputs.json")*)
    )
  }

  test("start, every pulse and completion match the unchanged released Haskell API") {
    compare(RewardOracleCases.inputs, load("results.json"))
  }

  test("new local likelihoods and decayed history match complete native Haskell states") {
    val corpus = "reward-likelihood-1.19.0.1"
    assertEquals(
      Json.arr(RewardLikelihoodCases.inputs.map(RewardOracleCases.json)*),
      Json.arr(load("inputs.json", corpus)*)
    )
    compare(RewardLikelihoodCases.inputs, load("results.json", corpus))
  }

  private def compare(inputs: Vector[RewardOracleCases.Input], reference: Vector[Json]): Unit =
    assertEquals(reference.size, inputs.size)
    inputs.zip(reference).foreach { (input, expected) =>
      assertEquals(field[String](expected, "name"), input.name)
      val initial = input.state match
        case None => input.pending.getOrElse(fail("missing imported state"))
        case Some(i: EraNes.InEra[e]) =>
          given ShelleyBasedEra[e] = i.era
          Rewards
            .start(i.nes.es, i.nes.bprev, RewardPulserFixture.globals, i.nes.epoch.toBigInt)
            .fold(e => fail(e.toString), identity)
      def equal(got: PulsingRewUpdate, want: PulsingRewUpdate): Unit =
        assertEquals(
          pulsingRewUpdate.write(got).fold(e => fail(e.toString), identity),
          pulsingRewUpdate.write(want).fold(e => fail(e.toString), identity),
          input.name
        )
      equal(initial, readState(expected, "initial"))
      val transitions = field[Vector[Json]](expected, "transitions")
      assertEquals(transitions.size, input.operations.size)
      input.operations.zip(transitions).foldLeft(initial) { case (previous, (operation, row)) =>
        val got = (operation match
          case Operation.Pulse    => Rewards.pulse(previous)
          case Operation.Complete => Rewards.complete(previous).map(PulsingRewUpdate.Complete(_))
        )
          .fold(e => fail(e.toString), identity)
        equal(got, readState(row, "state"))
        got match
          case PulsingRewUpdate.Pulsing(_, pulser) =>
            val event = Wire
              .mapOf(HaskellStateCodecs.credential[Staking], HaskellStateCodecs.rewardSet)
              .write(pulser.answer.recent)
              .fold(e => fail(e.toString), identity)
            assertEquals(event.hex, field[String](row, "event"), input.name)
          case _ => ()
        got
      }
    }

  test("typed pending state round trips the Haskell layout and resumes the captured prefix") {
    val row = load("results.json")
      .find(j => field[String](j, "name") == "conway-v10")
      .getOrElse(fail("no case"))
    val initial = readState(row, "initial")
    val bytes = pulsingRewUpdate.write(initial).fold(e => fail(e.toString), identity)
    val resumed =
      pulsingRewUpdate.decodeBytes(bytes, HaskellState.limits).fold(e => fail(e.render), identity)
    def right[A](e: Either[VocabError, A]): A = e.fold(e => fail(e.toString), identity)
    assertSame(right(Rewards.pulse(resumed)), right(Rewards.pulse(initial)))
    assertSame(right(Rewards.complete(resumed)), right(Rewards.complete(initial)))
  }

  test("codec-valid imported zero relative stake returns a typed failure when resumed") {
    val row = load("results.json")
      .find(j => field[String](j, "name") == "conway-v10")
      .getOrElse(fail("no Conway case"))
    val invalid = readState(row, "initial") match
      case PulsingRewUpdate.Pulsing(snapshot, p) =>
        val free = p.free.copy(pools =
          p.free.pools.transform((_, info) =>
            info.copy(
              relativeStake = xyz.kd5ujc.scarab.codec.Rational.zero,
              pot = RewardPulserFixture.coin(info.snapshot.cost.value + 1)
            )
          )
        )
        PulsingRewUpdate.Pulsing(snapshot, p.copy(free = free))
      case _ => fail("expected pending reference state")
    val encoded = pulsingRewUpdate.write(invalid).fold(e => fail(e.toString), identity)
    val imported = pulsingRewUpdate
      .decodeBytes(encoded, HaskellState.limits)
      .fold(e => fail(e.render), identity)
    assertEquals(
      Rewards.complete(imported),
      Left(VocabError.InvalidRewardRelativeStake(xyz.kd5ujc.scarab.codec.Rational.zero))
    )
  }
