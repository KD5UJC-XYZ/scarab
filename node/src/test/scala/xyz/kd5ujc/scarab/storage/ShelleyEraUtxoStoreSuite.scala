// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.storage

import cats.effect.{IO, Resource}
import cats.mtl.Handle
import cats.syntax.all.*
import fs2.io.file.{Files, Path}
import munit.CatsEffectSuite
import xyz.kd5ujc.scarab.consensus.state.{MirrorState, MirrorStep}
import xyz.kd5ujc.scarab.ledger.{Block, NodeError, TxIn, TxOut}
import xyz.kd5ujc.scarab.node.MirrorRules
import xyz.kd5ujc.scarab.node.read.ErasStates
import xyz.kd5ujc.scarab.protocol.Era

/** The UTxO changes of Shelley, Allegra and Mary blocks applied by their era rules (#85, stage 5's
  * switch) reach the node's UTxO store as the in-memory replay holds them, and come back from a
  * checkpoint of it: the era-walking capture (`fixtures/eras`) applied by `MirrorRules` over a
  * store (`MemoryUtxoStore`, and `RocksUtxoStore`, the node's), every state written to the store
  * and its diff trimmed after each block (`UtxoBacking`), as the node does once a block is
  * immutable.
  *
  *   - After every block of the three eras the store alone (the state's diff trimmed to nothing)
  *     holds the set the in-memory replay of the same blocks holds (`ErasStates`, no store), and is
  *     at the block's number. The era run stamps a block's changes with its number
  *     (`MirrorRules.bbodyState`); the store is written the changes stamped after its own number
  *     (`Utxo.changesSince`). A change stamped with an earlier block's number is not written and is
  *     lost when the diff is trimmed, so the set differs; one stamped with a later block's number
  *     is written but moves the store past the block, so its number differs.
  *   - At the first block with a transaction of each era the store is checkpointed, the checkpoint
  *     restored into a fresh store of the same kind, and the fresh store holds the same set at the
  *     same number, as a restart from a snapshot of that block finds it.
  */
class ShelleyEraUtxoStoreSuite extends CatsEffectSuite:
  private val setup = ErasStates.setup
  private val samples = ErasStates.samples
  private val raws = ErasStates.raws
  private val preAlonzo = Set(Era.Shelley, Era.Allegra, Era.Mary)
  private val last = samples.lastIndexWhere(s => preAlonzo.contains(s.era))

  /** The first block with a transaction of each of the three eras. */
  private val restored: Set[Int] =
    preAlonzo.map(era =>
      ErasStates.blocks.indexWhere {
        case b: Block.Shelley => b.era == era && b.transactions.nonEmpty
        case _                => false
      }
    )

  private def utxoOf(m: MirrorState): Map[TxIn, TxOut] =
    MirrorStep.utxoOf(m).getOrElse(fail("no UTxO set")).toMap

  /** A kind of store: a fresh one in a directory of its own. */
  private final case class Kind(
      name: String,
      fresh: Path => cats.mtl.Raise[IO, NodeError] ?=> Resource[IO, UtxoStore[IO]]
  )

  private def raising[A](io: cats.mtl.Raise[IO, NodeError] ?=> IO[A]): IO[A] =
    Handle
      .allow[NodeError](io)
      .rescue(e => IO.raiseError(new AssertionError(e.message)))

  private val kinds: Vector[Kind] = Vector(
    Kind("memory", _ => Resource.eval(MemoryUtxoStore[IO])),
    Kind("RocksDB", dir => RocksUtxoStore.resource[IO](dir))
  )

  /** The store's set and number, and those of a fresh store restored from its checkpoint. */
  private def checkedRestore(kind: Kind, store: UtxoStore[IO], dir: Path, i: Int)(using
      cats.mtl.Raise[IO, NodeError]
  ): IO[Unit] =
    kind.fresh(dir / s"fresh-$i").use { fresh =>
      for
        _ <- store.checkpoint(dir / s"checkpoint-$i")
        found <- fresh.restore(dir / s"checkpoint-$i")
        stored <- fresh.all
        at <- fresh.flushed
      yield
        assert(found, s"${kind.name} block $i: no checkpoint")
        assertEquals(stored, utxoOf(samples(i).mirror), s"${kind.name} block $i: the restored set")
        assertEquals(at, ErasStates.blocks(i).header.blockNo.toLong, s"${kind.name} block $i")
    }

  kinds.foreach { kind =>
    test(
      s"every Shelley, Allegra and Mary block's UTxO changes reach the ${kind.name} store and come back"
    ) {
      raising {
        Files[IO].tempDirectory.use { dir =>
          kind.fresh(dir / "live").use { store =>
            val backing = new UtxoBacking[IO, MirrorState](store, dir / "checkpoints")
            val rules = MirrorRules[IO](
              setup.praos,
              setup.globals,
              setup.byronRules,
              setup.handOver,
              setup.byronHistory,
              xyz.kd5ujc.scarab.plutus.PlutusBackend.default,
              utxoStore = Some(store)
            )
            (0 to last).toList
              .foldLeftM((setup.mirrorStart, 0, 0)) { case ((state, n, r), i) =>
                for
                  next <- rules.apply(state, ErasStates.blocks(i).header, raws(i))
                  _ <- backing.advance(next)
                  settled <- backing.settled(next)
                  compared <- ErasStates.blocks(i) match
                    case b: Block.Shelley if preAlonzo.contains(b.era) =>
                      val utxo = MirrorStep.utxoOf(settled).getOrElse(fail(s"block $i: no set"))
                      for
                        stored <- store.all
                        at <- store.flushed
                        _ <- checkedRestore(kind, store, dir, i).whenA(restored.contains(i))
                      yield
                        assert(utxo.diff.isEmpty, s"block $i: the diff is not trimmed")
                        assertEquals(at, b.header.blockNo.toLong, s"block $i: the store's block")
                        assertEquals(stored, utxoOf(samples(i).mirror), s"block $i: the stored set")
                        (n + 1, r + (if restored.contains(i) then 1 else 0))
                    case _ => IO.pure((n, r))
                yield (settled, compared._1, compared._2)
              }
              .map((_, n, r) => (n, r))
          }
        }
      }.map(counts =>
        assertEquals(counts, (298, 3), "the capture's Shelley, Allegra and Mary blocks, restores")
      )
    }
  }
