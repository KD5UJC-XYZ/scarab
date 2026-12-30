// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.storage

import cats.effect.IO
import cats.mtl.{Ask, Handle}
import fs2.io.file.Path
import java.nio.file.Files as JFiles
import munit.CatsEffectSuite
import scala.jdk.CollectionConverters.*
import scala.util.Using
import xyz.kd5ujc.scarab.consensus.state.{ConsensusMirrorEnv, MirrorState}
import xyz.kd5ujc.scarab.ledger.NodeError
import xyz.kd5ujc.scarab.node.{GsmRunner, MirrorRules, NodeSetup, ReceivedBlockRecovery}
import xyz.kd5ujc.scarab.protocol.ReferenceBuild
import xyz.kd5ujc.scarab.storage.haskell.state.ReferenceLayout

import StorageTestKit.*

/** The names under which a database directory keeps its stores, and those of its marker files: a
  * node that looks for another name starts from an empty store beside the old one.
  */
class DatabaseLayoutGoldenSuite extends CatsEffectSuite:
  private val setup: NodeSetup = NodeSetup
    .fromDirectory(ReferenceBuild.Default)(java.nio.file.Path.of("fixtures/eras/genesis"))
    .fold(e => fail(e.message), identity)
  private given Ask[IO, ConsensusMirrorEnv] = Ask.const(setup.mirrorEnv())
  private given SnapshotFormat[IO, MirrorState] =
    SnapshotV10.format[IO](SnapshotCheck.Full, ReferenceLayout.Release11_1)

  /** Every path below `dir`, relative to it. */
  private def tree(dir: Path): IO[Set[String]] = IO.blocking {
    val root = dir.toNioPath
    Using.resource(JFiles.walk(root))(
      _.iterator.asScala
        .filter(_ != root)
        .map(root.relativize(_).iterator.asScala.mkString("/"))
        .toSet
    )
  }

  test("the chain's stores: what an opened, empty database directory holds") {
    val epochSlots = setup.geometry.byron.epochSlots
    tempDir.use { dir =>
      Handle
        .allow[NodeError] {
          val rules = MirrorRules[IO](
            setup.praos,
            setup.globals,
            setup.byronRules,
            setup.handOver,
            setup.byronHistory,
            xyz.kd5ujc.scarab.plutus.PlutusBackend.default
          )
          StorageTestKit
            .opened[IO, MirrorState](
              dir,
              StorageTestKit.Opening(
                snapshotPolicy = SnapshotPolicy.EverySlots(100),
                keepSnapshots = 2,
                chunkSlots = 100,
                byronEpochSlots = epochSlots,
                progressEvery = 100,
                referenceBuild = ReferenceBuild.Release11_1
              ),
              rules,
              setup.mirrorStart,
              _ => IO.unit,
              StateBacking.none[IO, MirrorState],
              _ => IO.unit
            )(ReceivedBlockRecovery.startUp(epochSlots, ReferenceBuild.Release11_1))
            .use_
        }
        .rescue(e => IO(fail(e.message))) *> tree(dir).map(
        assertEquals(
          _,
          Set(
            "immutable",
            "immutable/format",
            "received",
            "received/00000000.log",
            "snapshots",
            "volatile",
            "volatile/00000000.log"
          )
        )
      )
    }
  }

  test("the sizes of the files a node writes by default, in slots and in blocks") {
    val request = AdmittedDatabase.Request(
      None,
      setup.geometry.byron.epochSlots,
      ReferenceBuild.Release11_1
    )
    val config = ChainStorage.Config(snapshotPolicy = SnapshotPolicy.EverySlots(100))
    assertEquals(
      (request.chunkSlots, config.volatileFileBlocks, config.receivedFileBlocks),
      (21600L, 512, 1000)
    )
  }

  test("the marker files: the network's identity and the caught-up mark") {
    assertEquals(NetworkIdentityFile.FileName, "network-identity")
    tempDir.use { dir =>
      GsmRunner.Marker.file[IO](dir.toNioPath).set(true) *>
        tree(dir).map(assertEquals(_, Set("CaughtUpMarker")))
    }
  }
