// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node

import cats.data.NonEmptyList
import cats.effect.{Resource, Sync}
import cats.mtl.Raise
import cats.syntax.all.*
import java.net.URI
import java.nio.file.{FileSystem, FileSystems, Files, Path}
import java.security.CodeSource
import java.time.LocalDate
import xyz.kd5ujc.scarab.ledger.{ConfigError, ConfigProblem}
import xyz.kd5ujc.scarab.protocol.ReferenceBuild

/** A public network whose official configuration files are built into the node, for `follow
  * --network` (#1635): an Improvement under REF-4, approved by the owner on 2026-12-04.
  * cardano-node always takes the files; given them with `--config` and `--topology`, this node
  * reads exactly what `--network` reads, the same way.
  */
enum OfficialNetwork derives CanEqual:
  case Preview, Preprod, Mainnet

  /** The network's name: the value of `--network`, and the directory of its files on the
    * environment pages and in the node.
    */
  def label: String = this match
    case Preview => "preview"
    case Preprod => "preprod"
    case Mainnet => "mainnet"

/** One official file built into the node: its name, and the SHA-256 of its bytes, in hexadecimal as
  * `sha256sum` prints it.
  */
final case class PinnedFile(name: String, sha256: String)

/** Where `--network` reads a network's official files: their directory, in the node's JAR or beside
  * its classes. Nothing is copied or written; the files are read where they are built in, by the
  * readers of the files `--config` and `--topology` name.
  */
final case class OfficialFiles(network: OfficialNetwork, directory: Path):
  /** The configuration `build` 's node reads: the envelope of format 5 for cardano-node 12.0.0,
    * which names the Dijkstra genesis it requires, else the flat one.
    */
  def config(build: ReferenceBuild): Path = directory.resolve(build match
    case ReferenceBuild.Release11_1 | ReferenceBuild.Release11_2 | ReferenceBuild.Leios =>
      "config.json"
    case ReferenceBuild.Release12_0 => "config-12.0.json")
  def topology: Path = directory.resolve("topology.json")

/** The revision of [[OfficialNetwork.Repository]] a configuration is from, and the day it was
  * fetched.
  */
final case class OfficialSource(revision: String, retrieved: LocalDate)

object OfficialNetwork:
  /** `--network`'s values: the table of its parser (`Main.parse`, STR-2). */
  val byName: Map[String, OfficialNetwork] = values.toList.map(n => n.label -> n).toMap

  /** The repository the environment pages publish the official files from
    * (https://book.play.dev.cardano.org/environments.html).
    */
  val Repository: URI = URI.create("https://github.com/input-output-hk/cardano-playground")

  /** The revision of [[Repository]] whose files the built-in copies are, byte for byte, under
    * `static/book.play.dev.cardano.org/environments/<network>/`; they were fetched from the pages
    * on [[Retrieved]]. A release refreshes them
    * (`docs/playbooks/refresh-the-official-network-files.md`).
    */
  val Revision: String = "219434e5926731a4d41ee1a5939842e496ad82ad"
  val Retrieved: LocalDate = LocalDate.of(2026, 12, 4)

  /** The revision and day of the configuration `--network` reads under `build`. That of 12.0 is
    * later: at [[Revision]] the pages had no configuration for cardano-node 12.0.0. This one is for
    * 12.0.1, whose one change is a `minPoolMargin` of 0, not 0.015, in the Dijkstra genesis
    * (cardano-node 3d11801b `cardano-node/ChangeLog.md`), and is on the repository's branch
    * `next-2026-12-22`, which the pages were deployed from. It is `config.json` of
    * `environments/preview`, and for preprod and mainnet of `environments-pre`, with the
    * `dijkstra-genesis.json` beside it; the other files it names are those of the set, which the
    * two revisions publish alike, and the topology and snapshot are the set's.
    */
  def source(build: ReferenceBuild): OfficialSource = build match
    case ReferenceBuild.Release11_1 | ReferenceBuild.Release11_2 | ReferenceBuild.Leios =>
      OfficialSource(Revision, Retrieved)
    case ReferenceBuild.Release12_0 =>
      OfficialSource("a286468ed72397cc90872b298a9aecae5209c339", LocalDate.of(2026, 12, 29))

  /** The Dijkstra genesis of all three networks, the file cardano-node 12.0.1 ships too
    * (`configuration/cardano/mainnet-dijkstra-genesis.json` at 3d11801b).
    */
  private val DijkstraGenesis: PinnedFile =
    PinnedFile(
      "dijkstra-genesis.json",
      "123850e5b261706b0d60cd87f855113b7429349c659868c55da3293218ce484e"
    )

  /** The page the network's official files are published on, which links each of them (they are
    * served from `environments/<network>/`, a directory with no page of its own).
    */
  def page(network: OfficialNetwork): URI =
    URI.create(s"https://book.play.dev.cardano.org/env-${network.label}.html")

  /** Where the sets are, under the root of the node's JAR or classes, one directory per network. */
  private val Directory = "xyz/kd5ujc/scarab/node/networks"

  /** Every file of the network's built-in set, with its digest as fetched: the configuration, the
    * topology, the peer snapshot the topology names, the checkpoints where the configuration names
    * them (Preview and mainnet), and the four genesis files; then what only 12.0 reads, its
    * configuration and the Dijkstra genesis. `OfficialNetworkSuite` checks the files built in
    * against it.
    */
  def pinned(network: OfficialNetwork): NonEmptyList[PinnedFile] = network match
    case Preview =>
      NonEmptyList.of(
        PinnedFile(
          "config.json",
          "b419ad6346f6397686ec012b18fc43462ccd64979bc68c5c612bf05e260d22ba"
        ),
        PinnedFile(
          "topology.json",
          "86730003ad7b160317ac6eb8ed7c1384ef8606625caaa7d810c353f42e1d80a5"
        ),
        PinnedFile(
          "peer-snapshot.json",
          "3889208f2b205c81fa64849542d2d4bfd2ddfe68ee0f1895e78ab15ce7dcafdd"
        ),
        PinnedFile(
          "checkpoints.json",
          "6f1e5d7b7da8bed39fae89aeab3f8d238f9841d9bcd047cc91b6d0e59a676155"
        ),
        PinnedFile(
          "byron-genesis.json",
          "71d2a0844c5b613b7ba30231544e401c836980b92993e6e4f8035b870b8c454d"
        ),
        PinnedFile(
          "shelley-genesis.json",
          "c5ccb45161676718a8c08b1362ec1ef2cee516fd123aecafacf0f3e4625a746a"
        ),
        PinnedFile(
          "alonzo-genesis.json",
          "7333bfafe311589fa09e8bf59a47ec0d85a1959f00748cc0800591d2c7646408"
        ),
        PinnedFile(
          "conway-genesis.json",
          "8084f642f123b534e7a728ce39a475e347edb7cf98383601d1c968df62439c97"
        ),
        PinnedFile(
          "config-12.0.json",
          "8f71bf80066b2a4f4892a7982ed083d542145ddb934e18b16a125bd70e899a14"
        ),
        DijkstraGenesis
      )
    case Preprod =>
      NonEmptyList.of(
        PinnedFile(
          "config.json",
          "9d8b377123f2835b999d2a73c9b9466906deafdbc42b0f16af537bb9922c07c6"
        ),
        PinnedFile(
          "topology.json",
          "af9d10ae4106ce040bb6ead31cd5c680699bae43dd209c56c1aa217527687726"
        ),
        PinnedFile(
          "peer-snapshot.json",
          "fa3b636ef1e1c9f16a1d40ef9aa1486764321320d2db48f2605b571c7f4550b0"
        ),
        PinnedFile(
          "byron-genesis.json",
          "d88fbffdf78daaccfaddf504e95840c73ce527c06fa4140aefb55d3f91c00cef"
        ),
        PinnedFile(
          "shelley-genesis.json",
          "4b9d32c09159c2948e4386ba1f59db5a249a89b43b84dfd8368f465e650095de"
        ),
        PinnedFile(
          "alonzo-genesis.json",
          "7333bfafe311589fa09e8bf59a47ec0d85a1959f00748cc0800591d2c7646408"
        ),
        PinnedFile(
          "conway-genesis.json",
          "c196814fe2e8f36ad1910e5c287184970339657729e7ad4fc354c34e149be3f8"
        ),
        PinnedFile(
          "config-12.0.json",
          "773cc470147b7917cb7ae4385c28067dabe636adc180620979f04e4e608ae67f"
        ),
        DijkstraGenesis
      )
    case Mainnet =>
      NonEmptyList.of(
        PinnedFile(
          "config.json",
          "c8390a9a3821df7e90108da9c809d814024c0dc9c5a4b676c069a0f3ed4f7532"
        ),
        PinnedFile(
          "topology.json",
          "2e1a1ad034e9179a8587d2cb17f9c11cdfcf3fb8b5042b7c90a100981b88b0f5"
        ),
        PinnedFile(
          "peer-snapshot.json",
          "b0503d91d162e9e6b52954d5271dd7fd325e68939c7df1b3828c5c303ca22b7a"
        ),
        PinnedFile(
          "checkpoints.json",
          "59f85d337372f398b0e49a58716d028bed5f123b04b07377c1322bcb6134fcb1"
        ),
        PinnedFile(
          "byron-genesis.json",
          "4f28b3b437b2c4f6ee26cc70964b3a5f1a274b0b3909c31535091c00316c13aa"
        ),
        PinnedFile(
          "shelley-genesis.json",
          "59cd3932c6dd792bc5020ca3336064a8faabde4e4a8dc7d143ff4df6eec36961"
        ),
        PinnedFile(
          "alonzo-genesis.json",
          "7333bfafe311589fa09e8bf59a47ec0d85a1959f00748cc0800591d2c7646408"
        ),
        PinnedFile(
          "conway-genesis.json",
          "0e70fc5317732e178aa2a3c6579e5123573d25525ee11af1261f3c4151fffddb"
        ),
        PinnedFile(
          "config-12.0.json",
          "af2e7fe23782b8cded48cdc6370175d4c4482a389664f8bd0a63e4646cf1d672"
        ),
        DijkstraGenesis
      )

  /** The official files of `network`, open for as long as the resource is in use (a SIGHUP reads
    * the topology and its peer snapshot again): in the JAR the node's classes are in, opened
    * read-only as a file system of its own (`jdk.zipfs`) and closed when the resource is released,
    * or in the directory of its classes (tests, `sbt run`). A location that cannot be found or
    * opened is a [[ConfigError]].
    */
  def files[F[_]](network: OfficialNetwork)(using
      F: Sync[F],
      raise: Raise[F, ConfigError]
  ): Resource[F, OfficialFiles] =
    Resource.eval(codeSource[F].flatMap(location[F](_))).flatMap(at[F](_, network))

  /** The official files of `network` built into `location`: a JAR, or a directory of classes. */
  private[node] def at[F[_]](location: Path, network: OfficialNetwork)(using
      F: Sync[F],
      raise: Raise[F, ConfigError]
  ): Resource[F, OfficialFiles] =
    Resource
      .eval(F.blocking(Files.isDirectory(location)))
      .flatMap(classes =>
        if classes then Resource.pure[F, Path](location)
        else jar[F](location).map(_.getPath("/"))
      )
      .map(root => OfficialFiles(network, root.resolve(Directory).resolve(network.label)))

  /** The JAR at `file` as a file system, read only (`accessMode` `readOnly`, whether or not the
    * file could be written): the `Path` form of `newFileSystem`, which opens one of its own each
    * time, where the `URI` form keeps one per JAR for the whole process.
    */
  private def jar[F[_]](file: Path)(using
      F: Sync[F],
      raise: Raise[F, ConfigError]
  ): Resource[F, FileSystem] =
    Resource.make(
      read(
        file.toString,
        F.blocking(FileSystems.newFileSystem(file, java.util.Map.of("accessMode", "readOnly")))
      )
    )(system => F.blocking(system.close()))

  /** The code source of the node's classes, as their class loader names it: none for a loader that
    * names none.
    */
  private def codeSource[F[_]](using F: Sync[F]): F[Option[CodeSource]] =
    F.delay(Option(classOf[OfficialFiles].getProtectionDomain.getCodeSource))

  /** Where the classes of `source` are: a JAR, or a directory of classes. No code source, or one
    * without a location, is [[ConfigProblem.BuiltInFilesUnlocated]]; a location the JDK cannot make
    * a path of is a [[ConfigProblem.FileRead]] of it.
    */
  private[node] def location[F[_]](source: Option[CodeSource])(using
      F: Sync[F],
      raise: Raise[F, ConfigError]
  ): F[Path] =
    source
      .flatMap(found => Option(found.getLocation))
      .fold(raise.raise[ConfigError, Path](ConfigError(ConfigProblem.BuiltInFilesUnlocated)))(url =>
        read(url.toString, F.delay(Path.of(url.toURI)))
      )

  /** `action` on `where`, what it throws (an `IOException`, a location the JDK cannot make a path
    * of) a [[ConfigProblem.FileRead]] of it.
    */
  private def read[F[_], A](where: String, action: F[A])(using
      F: Sync[F],
      raise: Raise[F, ConfigError]
  ): F[A] =
    action.attempt.flatMap(
      _.fold(
        e => raise.raise[ConfigError, A](ConfigError(ConfigProblem.FileRead(where, e))),
        F.pure
      )
    )
