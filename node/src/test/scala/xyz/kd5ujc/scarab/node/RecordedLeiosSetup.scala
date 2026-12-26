// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node

import cats.syntax.all.*
import io.circe.parser
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path}
import scala.jdk.CollectionConverters.*
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.crypto.Blake2b
import xyz.kd5ujc.scarab.ledger.{ConfigError, ConfigProblem, GenesisFileHash}
import xyz.kd5ujc.scarab.ledger.dijkstra.RecordedDijkstraGenesis
import xyz.kd5ujc.scarab.protocol.ReferenceBuild

/** The Leios build's setup of a network recorded before the re-cut rc-2026w49, for tests only: the
  * Leios testnet's configuration up to that release (`fixtures/leios/testnet/config`), the recorded
  * Leios states (`fixtures/leios/state/genesis`) and the Dijkstra devnet
  * (`fixtures/dijkstra-devnet/genesis`). The Leios build refuses their Dijkstra genesis since
  * cardano-ledger fa5547e6 and cf400247 ([[RecordedDijkstraGenesis]]).
  *
  * The setup is put together as [[NodeSetup.fromConfigFile]] and [[NodeSetup.fromDirectory]] do,
  * from the files as they are but the Dijkstra genesis, which the build is given as a test-only
  * counterpart of the recorded file ([[counterpart]]): its PlutusV4 model padded with zeros to 369
  * parameters and its multi-asset fee under the new name, with the configuration's
  * `DijkstraGenesisHash` that counterpart's. No network has that file; it exists so the build can
  * set up a recorded network at all, and nothing outside the tests reads it. The setup then carries
  * the recorded file again where it keeps it: its Dijkstra genesis as [[RecordedDijkstraGenesis]]
  * reads it (the recorded model), the recorded configuration and the recorded file's hash in its
  * network identity, so a network that enters Dijkstra by its chain (the devnet, the recorded
  * states) is translated with the recorded model.
  *
  * What keeps the padded values: a network that starts in Dijkstra, the Leios testnet, holds the
  * padded model in its start state's parameters, and every network's ledger-configuration answer
  * ([[NodeSetup.ledgerConfig]]) encodes the counterpart. A suite that checks either against the
  * recorded network is not served by this setup. The files on disk are not changed.
  */
object RecordedLeiosSetup:
  private val build = ReferenceBuild.Leios

  def fromConfigFile(config: Path): Either[ConfigError, NodeSetup] =
    NodeSetup
      .readConfig(build)(config)
      .flatMap(assemble(_, Option(config.toAbsolutePath.getParent).getOrElse(Path.of("."))))

  def fromDirectory(dir: Path): Either[ConfigError, NodeSetup] = fromFiles(build)(file(dir, _))

  /** [[NodeSetup.fromFiles]] of `build`: under the Leios build, of a recorded network's files, as
    * [[fromDirectory]] reads a directory; under another build, as they are.
    */
  def fromFiles(of: ReferenceBuild)(
      read: String => Option[Array[Byte]]
  ): Either[ConfigError, NodeSetup] =
    of match
      case ReferenceBuild.Leios | ReferenceBuild.Release12_0 =>
        NodeSetup.ConfigNames
          .collectFirst(Function.unlift(read))
          .fold(NodeConfig.parse(build)("{}"))(b => NodeConfig.parse(build)(new String(b, UTF_8)))
          .flatMap(assembleWith(_, read))
      case ReferenceBuild.Release11_1 | ReferenceBuild.Release11_2 => NodeSetup.fromFiles(of)(read)

  /** The test-only replacement for a pre-W49 genesis. A current file keeps its original bytes and
    * hash, including its JSON whitespace, throughout setup.
    */
  private def counterpart(recorded: Array[Byte]): Option[Array[Byte]] =
    parser.parse(new String(recorded, UTF_8)).toOption.flatMap { json =>
      val updated = RecordedDijkstraGenesis.renamedFee(json.mapObject { o =>
        o("plutusV4CostModel")
          .flatMap(_.asArray)
          .filter(_.sizeIs == RecordedDijkstraGenesis.recordedCount)
          .fold(o)(model =>
            o.add(
              "plutusV4CostModel",
              io.circe.Json.fromValues(
                model.padTo(RecordedDijkstraGenesis.leiosCount, io.circe.Json.fromInt(0))
              )
            )
          )
      })
      Option.when(updated != json)(updated.noSpaces.getBytes(UTF_8))
    }

  /** The files of `dir` written into `target`, the Dijkstra genesis as its test-only counterpart
    * and the configuration's `DijkstraGenesisHash`, when it has one, that counterpart's: for a
    * command that reads a configuration file itself. The configuration is `dir` 's first of
    * [[NodeSetup.ConfigNames]]; `target` is returned.
    */
  def counterpartDirectory(dir: Path, target: Path): Path =
    val names = scala.util.Using.resource(Files.list(dir))(
      _.iterator.asScala.filter(Files.isRegularFile(_)).toVector
    )
    val configName = NodeSetup.ConfigNames.find(n => Files.exists(dir.resolve(n)))
    val dijkstra = configName
      .flatMap(n => NodeConfig.parse(build)(Files.readString(dir.resolve(n))).toOption)
      .flatMap(_.files.dijkstra)
    val served = dijkstra.flatMap(file(dir, _)).flatMap(counterpart)
    Files.createDirectories(target)
    names.foreach { source =>
      val name = source.getFileName.toString
      val bytes =
        if dijkstra.contains(name) then served.getOrElse(Files.readAllBytes(source))
        else if configName.contains(name) then
          parser
            .parse(Files.readString(source))
            .toOption
            .flatMap(_.asObject)
            .filter(_.contains("DijkstraGenesisHash"))
            .zip(served)
            .fold(Files.readAllBytes(source))((o, d) =>
              io.circe.Json
                .fromJsonObject(o.add("DijkstraGenesisHash", io.circe.Json.fromString(hash(d).hex)))
                .spaces2
                .getBytes(UTF_8)
            )
        else Files.readAllBytes(source)
      Files.write(target.resolve(name), bytes)
    }
    target

  private def file(dir: Path, name: String): Option[Array[Byte]] =
    Option.when(Files.exists(dir.resolve(name)))(Files.readAllBytes(dir.resolve(name)))

  private def hash(bytes: Array[Byte]): Bytes = Blake2b.hash256.hash(Bytes.fromArray(bytes))

  /** [[NodeSetup.assemble]] of `config`, whose files are in `dir`. */
  def assemble(config: NodeConfig, dir: Path): Either[ConfigError, NodeSetup] =
    assembleWith(config, file(dir, _))

  private def assembleWith(
      config: NodeConfig,
      files: String => Option[Array[Byte]]
  ): Either[ConfigError, NodeSetup] =
    config.files.dijkstra.flatMap(files).flatMap(b => counterpart(b).map(b -> _)) match
      case None                     => NodeSetup.assemble(build)(config, files)
      case Some((recorded, served)) => assembleLegacy(config, files, recorded, served)

  private def assembleLegacy(
      config: NodeConfig,
      files: String => Option[Array[Byte]],
      recorded: Array[Byte],
      served: Array[Byte]
  ): Either[ConfigError, NodeSetup] =
    def read(name: String): Option[Array[Byte]] =
      if config.files.dijkstra.contains(name) then Some(served) else files(name)
    val hashed =
      config.copy(hashes =
        config.hashes.copy(dijkstra = config.hashes.dijkstra.map(_ => hash(served)))
      )
    for
      setup <- NodeSetup.assemble(build)(hashed, read)
      genesis <- parser
        .parse(new String(recorded, UTF_8))
        .leftMap(e => ConfigError(ConfigProblem.JsonSyntax("Dijkstra genesis", e)))
        .flatMap(RecordedDijkstraGenesis.read)
    yield setup
      .copy(
        config = config,
        globals = setup.globals.copy(dijkstra = Some(genesis)),
        identity = setup.identity.copy(dijkstraGenesis = Some(GenesisFileHash(hash(recorded))))
      )
      .mirroring(build)
