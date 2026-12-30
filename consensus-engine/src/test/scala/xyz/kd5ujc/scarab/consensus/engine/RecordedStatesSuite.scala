// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.consensus.engine

import io.circe.parser
import java.nio.file.{Files, Path}
import munit.FunSuite
import xyz.kd5ujc.scarab.codec.{Bytes, Cbor}
import xyz.kd5ujc.scarab.consensus.state.ChainDepState
import xyz.kd5ujc.scarab.protocol.Era
import xyz.kd5ujc.scarab.storage.haskell.state.HaskellStateCodecs

/** The engine against the chain-dependent states cardano-node 11.1.3 answered along an era-walking
  * chain (`fixtures/chain-dep`): from the first recorded state, over the headers alone, to each of
  * the others, compared as the reference encodes them.
  */
class RecordedStatesSuite extends FunSuite:
  import HeaderKit.right

  private lazy val chain =
    Recorded("fixtures/chain-dep/genesis", "fixtures/chain-dep/blocks.hex", limit = 5)

  /** The recorded answers by the hash of their block: `[state]`, of which the state is kept. */
  private lazy val answers: Map[Bytes, Bytes] =
    right(
      parser
        .parse(Files.readString(Path.of("fixtures/chain-dep/answers.json")))
        .flatMap(_.as[Vector[Map[String, io.circe.Json]]])
    ).map { entry =>
      def hex(key: String) = right(Bytes.fromHex(entry(key).asString.getOrElse(fail(key))))
      val answer = hex("answer")
      assertEquals(answer.value.head, 0x81.toByte)
      hex("hash") -> Bytes(answer.value.tail)
    }.toMap

  private def read(era: Era, state: Bytes): ChainDepState =
    right(HaskellStateCodecs.chainDepStateOf(era).decode(right(Cbor.decode(state))))

  private def written(era: Era, checkpoint: Checkpoint): Bytes = checkpoint match
    case Checkpoint.At(_, _, ChainState.Shelley(dep, _)) =>
      right(HaskellStateCodecs.chainDepStateOf(era).write(dep))
    case Checkpoint.Origin(_) => fail("at the origin")

  /** A selection at `step`, from the state the reference recorded there. */
  private def recorded(step: Recorded#Step): Selection = right(
    Selection.start(
      chain.context,
      Checkpoint.At(
        step.ref,
        step.header.era,
        ChainState.Shelley(read(step.header.era, answers(step.ref.hash)), None)
      )
    )
  )

  private def agrees(selection: Selection, step: Recorded#Step): Unit =
    assertEquals(selection.tip, Some(step.ref))
    answers
      .get(step.ref.hash)
      .foreach(answer =>
        assertEquals(
          written(
            step.header.era,
            right(selection.checkpoint(Points.of(selection.tip)))
          ).hex,
          answer.hex,
          s"${step.header.era} slot ${step.ref.slot}"
        )
      )

  test("the capture is the whole one, and its first recorded state is the first Shelley block's") {
    assertEquals(chain.steps.size, 789)
    assertEquals(chain.shelley.size, 740)
    assertEquals(answers.size, 43)
    assertEquals(answers.keySet -- chain.shelley.map(_.ref.hash), Set.empty[Bytes])
    assert(answers.contains(chain.shelley.head.ref.hash))
  }

  test("739 headers from the first recorded state: all valid, with the 42 others on the way") {
    val first = chain.shelley.head
    val rest = chain.shelley.tail
    val followed = Recorded.follow(recorded(first), Vector(first.anchor), rest, lag = 0)
    assertEquals(followed.size, 739)
    assertEquals(rest.count(s => answers.contains(s.ref.hash)), 42)
    followed.zip(rest).foreach(agrees)
  }

  // a state the caller has from the reference is complete: none but the first needs the engine's own
  test("from each recorded state to the next") {
    val at = chain.shelley.indices.filter(i => answers.contains(chain.shelley(i).ref.hash))
    at.zip(at.tail).foreach { (from, to) =>
      val start = chain.shelley(from)
      val steps = chain.shelley.slice(from + 1, to + 1)
      val end = Recorded.follow(recorded(start), Vector(start.anchor), steps, lag = 0).last
      agrees(end, chain.shelley(to))
    }
  }
