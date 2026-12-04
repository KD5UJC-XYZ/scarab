// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.storage

import cats.effect.IO
import cats.mtl.Handle
import cats.syntax.all.*
import munit.CatsEffectSuite
import xyz.kd5ujc.scarab.consensus.state.{MirrorState, MirrorStep}
import xyz.kd5ujc.scarab.ledger.{Block, NodeError}
import xyz.kd5ujc.scarab.node.MirrorRules
import xyz.kd5ujc.scarab.node.read.ErasStates
import xyz.kd5ujc.scarab.protocol.Era

/** The UTxO changes of Shelley, Allegra and Mary blocks applied by their era rules (#85, stage 5's
  * switch) reach the node's UTxO store as the in-memory replay holds them: the era-walking capture
  * (`fixtures/eras`) applied by `MirrorRules` over a store (`MemoryUtxoStore`, `UtxoBacking`),
  * every state written to the store and its diff trimmed after each block, as the node does once a
  * block is immutable. After every block of the three eras the store alone (the state's diff
  * trimmed to nothing) holds the set the in-memory replay of the same blocks holds (`ErasStates`,
  * no store), and the store is at the block's number: a change the era run stamps with another
  * block's number (`MirrorRules.bbodyState`) would not be among the changes written
  * (`Utxo.changesSince`) and would be lost when the diff is trimmed.
  */
class ShelleyEraUtxoStoreSuite extends CatsEffectSuite:
  private val setup = ErasStates.setup
  private val samples = ErasStates.samples
  private val raws = ErasStates.raws
  private val preAlonzo = Set(Era.Shelley, Era.Allegra, Era.Mary)
  private val last = samples.lastIndexWhere(s => preAlonzo.contains(s.era))

  private def utxoOf(
      m: MirrorState
  ): Map[xyz.kd5ujc.scarab.ledger.TxIn, xyz.kd5ujc.scarab.ledger.TxOut] =
    MirrorStep.utxoOf(m).getOrElse(fail("no UTxO set")).toMap

  test(
    "every Shelley, Allegra and Mary block's UTxO changes reach the store as the replay holds them"
  ) {
    Handle
      .allow[NodeError] {
        for
          store <- MemoryUtxoStore[IO]
          backing = new UtxoBacking[IO, MirrorState](store, fs2.io.file.Path("unused"))
          rules = MirrorRules[IO](
            setup.praos,
            setup.globals,
            setup.byronRules,
            setup.handOver,
            setup.byronHistory,
            xyz.kd5ujc.scarab.plutus.PlutusBackend.default,
            utxoStore = Some(store)
          )
          checked <- (0 to last).toList.foldLeftM((setup.mirrorStart, 0)) { case ((state, n), i) =>
            for
              next <- rules.apply(state, ErasStates.blocks(i).header, raws(i))
              _ <- backing.advance(next)
              settled <- backing.settled(next)
              compared <- ErasStates.blocks(i) match
                case b: Block.Shelley if preAlonzo.contains(b.era) =>
                  val utxo = MirrorStep.utxoOf(settled).getOrElse(fail(s"block $i: no UTxO set"))
                  for
                    stored <- store.all
                    at <- store.flushed
                  yield
                    assert(utxo.diff.isEmpty, s"block $i: the diff is not trimmed")
                    assertEquals(at, b.header.blockNo.toLong, s"block $i: the store's block")
                    assertEquals(stored, utxoOf(samples(i).mirror), s"block $i: the stored set")
                    n + 1
                case _ => IO.pure(n)
            yield (settled, compared)
          }
        yield checked._2
      }
      .rescue(e => IO.raiseError(new AssertionError(e.message)))
      .map(compared =>
        assertEquals(compared, 298, "the capture's Shelley, Allegra and Mary blocks")
      )
  }
