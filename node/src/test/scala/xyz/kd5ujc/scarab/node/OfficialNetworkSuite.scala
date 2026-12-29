// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node

import cats.Applicative
import cats.effect.{IO, Ref, Resource}
import cats.mtl.{Handle, Tell}
import cats.syntax.all.*
import java.nio.file.{Files, Path}
import java.security.{CodeSource, MessageDigest}
import java.util.zip.{ZipEntry, ZipOutputStream}
import scala.jdk.CollectionConverters.*
import scala.util.Using
import xyz.kd5ujc.scarab.codec.Rational
import xyz.kd5ujc.scarab.ledger.dijkstra.DijkstraGenesis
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
    Using.resource(Files.list(directory))(_.iterator.asScala.map(_.getFileName.toString).toSet)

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

  test("without --network the options are not changed, and nothing is opened") {
    val options = parsed("--config", "c.json", "--topology", "t.json")
    Main
      .official(options, _ => Resource.eval(IO(fail("nothing is opened without --network"))))(
        IO.pure
      )
      .map(assertEquals(_, options))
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
      admitted(Main.official(parsed("--network", network.label), OfficialNetwork.files[IO](_)) {
        options =>
          IO.blocking {
            assert(options.configFile.exists(_.endsWith("config.json")), network.label)
            assert(options.topologyFile.exists(_.endsWith("topology.json")), network.label)
            val (completed, setup, topology) =
              Main.configured(options).fold(e => fail(s"${network.label}: ${e.message}"), identity)
            assertEquals(setup.identity.magic, magic(network), network.label)
            // the snapshot the topology names is one of the pinned files
            val snapshotFile = topology.flatMap(_.peerSnapshotFile).getOrElse(fail("no snapshot"))
            assert(
              OfficialNetwork.pinned(network).exists(_.name == snapshotFile),
              s"${network.label}: $snapshotFile"
            )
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
            .fromConfigFile(ReferenceBuild.Default)(files.config(ReferenceBuild.Default))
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

  test(
    "under 12.0 each built-in set is the same network, from its envelope with the Dijkstra genesis"
  ) {
    val build = ReferenceBuild.Release12_0
    OfficialNetwork.values.toList.traverse_ { network =>
      admitted(OfficialNetwork.files[IO](network).use { files =>
        IO.blocking {
          val setup = NodeSetup
            .fromConfigFile(build)(files.config(build))
            .fold(e => fail(s"${network.label}: ${e.message}"), identity)
          val default = NodeSetup
            .fromConfigFile(ReferenceBuild.Default)(files.config(ReferenceBuild.Default))
            .fold(e => fail(e.message), identity)
          assertEquals(setup.identity.magic, default.identity.magic, network.label)
          assertEquals(setup.config.hashes.byron, default.config.hashes.byron, network.label)
          assertEquals(
            setup.config.files.dijkstra,
            Some("dijkstra-genesis.json"),
            network.label
          )
          // 0.015 until cardano-node 12.0.1
          assertEquals(
            io.circe.parser
              .parse(Files.readString(files.directory.resolve("dijkstra-genesis.json")))
              .fold(e => fail(e.message), DijkstraGenesis.read(_)(using build))
              .map(_.minPoolMargin),
            Right(Rational.zero),
            network.label
          )
          // the envelope of format 5 is 12.0's alone: 11.2's reader is of format 2
          assertEquals(
            NodeSetup
              .readConfig(ReferenceBuild.Release11_2)(files.config(build))
              .left
              .map(_.problem match
                case ConfigProblem.Ancillary(
                      cardanoconfig.Envelope.EnvelopeError.Reader(
                        cardanoconfig.ConfigFile.ConfigFileError.UnsupportedVersion(_, version, _)
                      )
                    ) =>
                  Some(version)
                case _ => None)
              .map(_ => ()),
            Left(Some(5L)),
            network.label
          )
        }
      })
    }
  }

  test("the log names the revision of the configuration the build reads") {
    assertEquals(
      OfficialNetwork.source(ReferenceBuild.Default),
      OfficialSource(OfficialNetwork.Revision, OfficialNetwork.Retrieved)
    )
    assertNotEquals(
      OfficialNetwork.source(ReferenceBuild.Release12_0).revision,
      OfficialNetwork.Revision
    )
  }

  /** A JAR at `jar` holding the built-in sets as the node's JAR holds them. */
  private def packed(jar: Path, classes: Path): IO[Unit] =
    val root = classes.resolve("xyz/kd5ujc/scarab/node/networks")
    Resource.fromAutoCloseable(IO.blocking(ZipOutputStream(Files.newOutputStream(jar)))).use {
      out =>
        IO.blocking(
          Using.resource(Files.walk(root))(
            _.iterator.asScala.filter(Files.isRegularFile(_)).toList
          )
        ).flatMap(_.traverse_ { file =>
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

  test(
    "in a JAR, the same files are read through a read-only file system that stays open for the run, a SIGHUP's reload included, and closes after it"
  ) {
    temporary.use { scratch =>
      val classes =
        Path.of(classOf[OfficialFiles].getProtectionDomain.getCodeSource.getLocation.toURI)
      // a JAR the node could write: the file system is read-only all the same
      val jar = scratch.resolve("node.jar")
      for
        _ <- packed(jar, classes)
        _ <- IO(assert(Files.isWritable(jar)))
        opened <- Ref.of[IO, Option[java.nio.file.FileSystem]](None)
        // the scope `runFollow` runs the node in, `Main.official`'s, with the files in this JAR
        _ <- admitted(
          Main
            .official(parsed("--network", "preview"), OfficialNetwork.at[IO](jar, _)) { requested =>
              val system = requested.configFile.getOrElse(fail("no configuration")).getFileSystem
              for
                _ <- opened.set(Some(system))
                _ <- IO {
                  assertNotEquals(system, classes.getFileSystem)
                  assert(system.isReadOnly)
                }
                _ <- IO.blocking(
                  OfficialNetwork
                    .pinned(OfficialNetwork.Preview)
                    .toList
                    .foreach(pin =>
                      assertEquals(
                        sha256(
                          requested.configFile
                            .getOrElse(fail("no configuration"))
                            .resolveSibling(pin.name)
                        ),
                        pin.sha256,
                        pin.name
                      )
                    )
                )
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
                _ <- IO(assert(system.isOpen, "open while the run reads it"))
              yield ()
            }
        )
        closed <- opened.get
      yield assertEquals(closed.map(_.isOpen), Some(false), "closed once the run is over")
    }
  }

  /** Where `source` locates the node's classes, or the configuration error it is refused with. */
  private def located(source: Option[CodeSource]): IO[Either[ConfigError, Path]] =
    Handle
      .allow[ConfigError](OfficialNetwork.location[IO](source).map(_.asRight[ConfigError]))
      .rescue(error => IO.pure(error.asLeft[Path]))

  test("no code source, or one with no location, is refused as BuiltInFilesUnlocated") {
    val unlocated = Left(ConfigError(ConfigProblem.BuiltInFilesUnlocated))
    val classes = classOf[OfficialFiles].getProtectionDomain.getCodeSource
    for
      _ <- located(None).map(assertEquals(_, unlocated))
      _ <- located(Some(CodeSource(null, null: Array[java.security.cert.Certificate])))
        .map(assertEquals(_, unlocated))
      // the node's own code source is located: the directory of its classes here
      _ <- located(Some(classes))
        .map(assertEquals(_, Right(Path.of(classes.getLocation.toURI))))
    yield ()
  }
