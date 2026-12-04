// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node

import cats.Applicative
import cats.effect.{IO, Ref, Resource}
import cats.mtl.{Handle, Tell}
import cats.syntax.all.*
import java.nio.file.{Files, Path}
import java.security.MessageDigest
import java.util.zip.{ZipEntry, ZipOutputStream}
import scala.jdk.CollectionConverters.*
import xyz.kd5ujc.scarab.ledger.{ConfigError, ConfigProblem}
import xyz.kd5ujc.scarab.network.FailsOnUncaught
import xyz.kd5ujc.scarab.network.selection.LedgerPeerSnapshot
import xyz.kd5ujc.scarab.node.log.{Line, Log}
import xyz.kd5ujc.scarab.protocol.ReferenceBuild

/** `follow --network` (#1635): the flag's parsing, the official files built into the node, read
  * through the same paths as the node reads them, and the same files read from a JAR.
  */
class OfficialNetworkSuite extends FailsOnUncaught:
  private val temporary = fs2.io.file.Files.forAsync[IO].tempDirectory.map(_.toNioPath)

  private def parsed(args: String*): Main.Options =
    Main.parse("follow" :: args.toList).fold(error => fail(error.message), identity)

  /** The problem `args` are refused for, without the usage text. */
  private def refused(args: String*): ConfigProblem =
    Main.parse("follow" :: args.toList) match
      case Left(ConfigError(ConfigProblem.WithUsage(cause, _))) => cause
      case Left(ConfigError(cause))                             => cause
      case Right(_)                                             => fail(s"accepted: $args")

  /** `body` given a `Raise` of configuration errors, a raised one failing the test. */
  private def admitted[A](body: Handle[IO, ConfigError] ?=> IO[A]): IO[A] =
    Handle.allow[ConfigError](body).rescue(error => IO(fail(error.message)))

  private def sha256(file: Path): String =
    MessageDigest
      .getInstance("SHA-256")
      .digest(Files.readAllBytes(file))
      .map(b => f"${b & 0xff}%02x")
      .mkString

  private def names(directory: Path): Set[String] =
    Files.list(directory).iterator.asScala.map(_.getFileName.toString).toSet

  private val magic = Map(
    OfficialNetwork.Preview -> 2L,
    OfficialNetwork.Preprod -> 1L,
    OfficialNetwork.Mainnet -> 764824073L
  )

  test("--network takes each official network's name, and names no file itself") {
    OfficialNetwork.values.foreach { network =>
      val options = parsed("--network", network.label)
      assertEquals(options.network, Some(network))
      assertEquals(
        (options.configFile, options.topologyFile, options.genesisDir),
        (None, None, None)
      )
      assertEquals(options.peers, Nil)
    }
    assertEquals(OfficialNetwork.byName.keySet, Set("preview", "preprod", "mainnet"))
  }

  test("--network is refused with a file it replaces, and for a name it does not know") {
    List(
      List("--config", "c.json") -> Set("--config"),
      List("--topology", "t.json") -> Set("--topology"),
      List("--genesis-dir", "g") -> Set("--genesis-dir"),
      List("--config", "c.json", "--topology", "t.json", "--genesis-dir", "g") ->
        Set("--config", "--topology", "--genesis-dir")
    ).foreach { (files, others) =>
      assertEquals(
        refused(("--network" :: "preview" :: files)*),
        ConfigProblem.ExclusiveFlags("--network", others)
      )
    }
    assertEquals(refused("--network", "testnet"), ConfigProblem.FlagValue("network", "testnet"))
    assertEquals(refused("--network", "Preview"), ConfigProblem.FlagValue("network", "Preview"))
  }

  test("--network stands for the configuration and the topology, and --peer may join it") {
    val options = parsed("--network", "mainnet", "--peer", "127.0.0.1:3001")
    assertEquals(options.peers.map(_.toString), List("127.0.0.1:3001"))
    assertEquals(
      refused("--peer", "127.0.0.1:3001"),
      ConfigProblem.RequiredOneOf(Set("--genesis-dir", "--config", "--network"))
    )
    assertEquals(
      refused("--config", "c.json"),
      ConfigProblem.RequiredOneOf(Set("--peer", "--topology", "--network"))
    )
    // the official files are named once they are open (`Main.official`); before, there is no setup
    assertEquals(
      Main.nodeSetup(options).left.map(_.problem),
      Left(ConfigProblem.RequiredOneOf(Set("--config", "--genesis-dir", "--network")))
    )
  }

  test("without --network the options are not changed") {
    val options = parsed("--config", "c.json", "--topology", "t.json")
    admitted(Main.official(options).use(IO.pure)).map(assertEquals(_, options))
  }

  test("each built-in set holds exactly its pinned files, byte for byte") {
    OfficialNetwork.values.toList.traverse_ { network =>
      admitted(OfficialNetwork.files[IO](network).use { files =>
        IO.blocking {
          val pins = OfficialNetwork.pinned(network).toList
          assertEquals(names(files.directory), pins.map(_.name).toSet, network.label)
          pins.foreach(pin =>
            assertEquals(sha256(files.directory.resolve(pin.name)), pin.sha256, pin.name)
          )
        }
      })
    }
  }

  test(
    "each built-in set starts as its --config and --topology would: hashes verified, snapshot loaded"
  ) {
    OfficialNetwork.values.toList.traverse_ { network =>
      admitted(Main.official(parsed("--network", network.label)).use { options =>
        IO.blocking {
          assert(options.configFile.exists(_.endsWith("config.json")), network.label)
          assert(options.topologyFile.exists(_.endsWith("topology.json")), network.label)
          val (completed, setup, topology) =
            Main.configured(options).fold(e => fail(s"${network.label}: ${e.message}"), identity)
          assertEquals(setup.identity.magic, magic(network), network.label)
          assertEquals(topology.flatMap(_.peerSnapshotFile), Some("peer-snapshot.json"))
          // the official files run in GenesisMode, where a snapshot that cannot be read stops the
          // start: it is the one the topology names, of this network
          completed.snapshot match
            case SnapshotUse.Loaded(LedgerPeerSnapshot.V23(_, snapshotMagic, pools)) =>
              assertEquals(snapshotMagic, magic(network), network.label)
              assert(pools.nonEmpty, network.label)
            case other => fail(s"${network.label}: the snapshot was not loaded: $other")
          // `--network` takes no default from the files for --db, --local-socket or
          // --mempool-bytes, as --config would from these keys: a refresh that adds one fails here
          val settings = setup.config.settings
          assertEquals(
            (settings.databasePath, settings.socketPath, settings.mempoolCapacityBytes),
            (None, None, None),
            network.label
          )
          assertEquals((completed.db, completed.localSocket), (None, None), network.label)
          // no configKeysIgnored warning: the files are read as the reference reads --config
          assertEquals(Main.ignoredKeysReported(options, setup), None, network.label)
        }
      })
    }
  }

  test("each built-in set is the network the repository's own copies of its genesis describe") {
    OfficialNetwork.values.toList.traverse_ { network =>
      admitted(OfficialNetwork.files[IO](network).use { files =>
        IO.blocking {
          val builtIn = NodeSetup
            .fromConfigFile(ReferenceBuild.Default)(files.config)
            .fold(e => fail(e.message), identity)
          val fixture = NodeSetup
            .fromConfigFile(ReferenceBuild.Default)(
              Path.of("fixtures", network.label, "genesis", "config.json")
            )
            .fold(e => fail(e.message), identity)
          assertEquals(builtIn.identity, fixture.identity, network.label)
        }
      })
    }
  }

  /** A JAR at `jar` holding the built-in sets as the node's JAR holds them. */
  private def packed(jar: Path, classes: Path): IO[Unit] =
    val root = classes.resolve("xyz/kd5ujc/scarab/node/networks")
    Resource.fromAutoCloseable(IO.blocking(ZipOutputStream(Files.newOutputStream(jar)))).use {
      out =>
        IO.blocking(Files.walk(root).iterator.asScala.filter(Files.isRegularFile(_)).toList)
          .flatMap(_.traverse_ { file =>
            IO.blocking {
              out.putNextEntry(ZipEntry(classes.relativize(file).toString))
              out.write(Files.readAllBytes(file))
              out.closeEntry()
            }
          })
    }

  private def collecting(lines: Ref[IO, Vector[Line]]): Log[IO] = new Tell[IO, Line]:
    def functor = Applicative[IO]
    def tell(line: Line) = lines.update(_ :+ line)

  test("in a JAR, the same files are read, and a SIGHUP reads the topology and snapshot again") {
    temporary.use { scratch =>
      val classes =
        Path.of(classOf[OfficialFiles].getProtectionDomain.getCodeSource.getLocation.toURI)
      val jar = scratch.resolve("node.jar")
      packed(jar, classes) *>
        admitted(OfficialNetwork.at[IO](jar, OfficialNetwork.Preview).use { files =>
          for
            _ <- IO(assertNotEquals(files.directory.getFileSystem, classes.getFileSystem))
            _ <- IO.blocking(
              OfficialNetwork
                .pinned(OfficialNetwork.Preview)
                .toList
                .foreach(pin =>
                  assertEquals(sha256(files.directory.resolve(pin.name)), pin.sha256, pin.name)
                )
            )
            requested = parsed("--network", "preview")
              .copy(configFile = Some(files.config), topologyFile = Some(files.topology))
            started <- IO.blocking(
              Main.configured(requested).fold(e => fail(e.message), identity)
            )
            (completed, setup, _) = started
            roots = completed.roots.getOrElse(fail("no roots"))
            _ <- IO(assert(completed.snapshot.snapshot.isDefined, "the snapshot was loaded"))
            network <- Ref.of[IO, Main.NetworkConfig](
              Main.NetworkConfig(roots, completed.snapshot.snapshot)
            )
            installed <- Ref.of[IO, Vector[PeerNetwork.Roots]](Vector.empty)
            written <- Ref.of[IO, Vector[Boolean]](Vector.empty)
            lines <- Ref.of[IO, Vector[Line]](Vector.empty)
            outcome <- Main.reloadNetwork(
              requested,
              Nil,
              setup,
              SnapshotPhase.Runtime,
              network,
              r => installed.update(_ :+ r),
              w => written.update(_ :+ w.isDefined)
            )(using collecting(lines))
            _ <- IO(assertEquals(outcome, Main.NetworkReload.Completed))
            _ <- installed.get.map(r => assertEquals(r, Vector(roots)))
            _ <- written.get.map(assertEquals(_, Vector(true)))
          yield ()
        })
    }
  }
