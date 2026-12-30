// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node

import cats.effect.{IO, Resource}
import fs2.io.file.{Files as Fs2Files, Path as Fs2Path}
import java.nio.file.{Files, Path}
import scala.jdk.CollectionConverters.*
import scala.util.Using
import xyz.kd5ujc.scarab.network.selection.{ConsensusMode, LedgerPeerSnapshot}
import xyz.kd5ujc.scarab.node.log.{EventKind, Severity, Threshold}
import xyz.kd5ujc.scarab.protocol.ReferenceBuild

/** The configuration, topology and peer snapshot cardano-node 11.2.4 publishes for each network, as
  * its operator gives them to the `11.2` build (#1002): `cardano-node-11.2.4-configuration/README.md`
  * says where they are from.
  */
class PublishedConfigurationSuite extends munit.CatsEffectSuite:
  private val build = ReferenceBuild.Release11_2
  private val networks = Vector("mainnet" -> 764824073L, "preprod" -> 1L, "preview" -> 2L)
  private val published =
    Path.of("node/src/test/resources/upstream/cardano-node-11.2.4-configuration")
  private val builtIn = Path.of("node/src/main/resources/xyz/kd5ujc/scarab/node/networks")

  private def copy(from: Path, to: Path): Unit =
    Using.resource(Files.list(from))(_.iterator.asScala.toList).foreach { file =>
      val target = to.resolve(file.getFileName)
      if Files.notExists(target) then Files.copy(file, target)
    }

  /** A directory with the network's published files, and the genesis files they name. */
  private def release(network: String): Resource[IO, Path] =
    Resource
      .make(IO.blocking(Files.createTempDirectory("published")))(dir =>
        Fs2Files[IO].deleteRecursively(Fs2Path.fromNioPath(dir))
      )
      .evalTap(dir =>
        IO.blocking {
          copy(published.resolve(network), dir)
          copy(builtIn.resolve(network), dir)
        }
      )

  private def options(dir: Path): Main.Options =
    Main
      .parse(
        List(
          "follow",
          "--reference-build",
          build.name,
          "--config",
          dir.resolve("config.json").toString,
          "--topology",
          dir.resolve("topology.json").toString
        )
      )
      .fold(e => fail(e.message), identity)

  networks.foreach { (network, magic) =>
    test(s"the 11.2 build starts on the files 11.2.4 publishes for $network") {
      release(network).use { dir =>
        for
          started <- IO.blocking(
            Main.configured(options(dir)).fold(e => fail(e.message), identity)
          )
          (completed, setup, topology) = started
          config = dir.resolve("config.json")
          bytes <- IO.blocking(Files.readAllBytes(config))
          tracing <- Main
            .envelopeTracing(build, config, bytes)
            .getOrElse(fail("not read as an envelope"))
        yield
          assertEquals(setup.identity.magic, magic)
          assertEquals(setup.config.settings.consensusMode, ConsensusMode.GenesisMode)
          assert(topology.exists(_.useLedgerAfterSlot.isEnabled), topology)
          completed.snapshot match
            case SnapshotUse.Loaded(LedgerPeerSnapshot.V23(_, of, pools)) =>
              assertEquals(of, magic)
              assert(pools.nonEmpty)
            case other => fail(s"the snapshot was not loaded: $other")
          assertEquals(
            tracing.map(_(EventKind.StartLeadershipCheck)),
            Right(Threshold.AtLeast(Severity.Info))
          )
          // what the start reports of the files as not used
          assertEquals(
            setup.config.settings.unsupported,
            List("LedgerDB: recognised but unused")
          )
      }
    }
  }
