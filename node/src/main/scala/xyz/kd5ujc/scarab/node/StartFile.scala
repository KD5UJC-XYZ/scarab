// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node

import cats.syntax.all.*
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.crypto.Blake2b
import xyz.kd5ujc.scarab.ledger.{ByronGenesis, ByronGenesisFile, ConfigError, ConfigProblem}
import xyz.kd5ujc.scarab.ledger.json.CanonicalJson

/** A file the configuration names, read once: its bytes, whose blake2b-256 is `hash` and is the
  * hash the configuration lists for it, if it lists one. Only [[StartFile.read]] makes one, so a
  * reader that takes a `StartFile` decodes the bytes that were checked, as `readGenesisAny` and
  * `readCheckpointsMap` hash and decode one `content` (cardano-node 11.2.4
  * `cardano-node/src/Cardano/Node/Protocol/Shelley.hs:122-138`, `Checkpoints.hs:59-76`).
  */
final class StartFile private (val name: String, val bytes: Bytes, val hash: Bytes)

object StartFile:
  /** The bytes of the file of a name, none if there is no such file. */
  type Source = String => Option[Array[Byte]]

  /** The file `name`, which must exist and have the hash `expected`, when one is listed. */
  def read(
      source: Source
  )(role: String, name: String, expected: Option[Bytes]): Either[ConfigError, StartFile] =
    for
      bytes <- content(source)(role, name)
      hash = Blake2b.hash256.hash(bytes)
      _ <- checked(role, name, expected, hash)
    yield StartFile(name, bytes, hash)

  /** The Byron genesis of the file `name`, read once: its canonical JSON and the genesis it holds,
    * whose hash is the one the configuration lists, if it lists one.
    */
  final class Byron private[StartFile] (val canonical: CanonicalJson, val genesis: ByronGenesis)

  /** The Byron genesis, whose hash is of its canonical JSON: `readGenesis` reads it whole before it
    * compares the hash (cardano-node 11.1.3
    * `cardano-node/src/Cardano/Node/Protocol/Byron.hs:91-95`), so a genesis the schema refuses is
    * refused for that.
    */
  def byron(source: Source)(name: String, expected: Option[Bytes]): Either[ConfigError, Byron] =
    for
      bytes <- content(source)("Byron", name)
      read <- ByronGenesisFile.read(bytes)
      (canonical, hash) = read
      genesis <- ByronGenesisFile.fromJson(canonical, hash, None)
      _ <- checked("Byron", name, expected, hash)
    yield Byron(canonical, genesis)

  private def content(source: Source)(role: String, name: String): Either[ConfigError, Bytes] =
    source(name)
      .map(Bytes.fromArray)
      .toRight(ConfigError(ConfigProblem.FileMissing(role, name)))

  private def checked(
      role: String,
      name: String,
      expected: Option[Bytes],
      actual: Bytes
  ): Either[ConfigError, Unit] =
    expected.traverse_(want =>
      Either.cond(
        actual == want,
        (),
        ConfigError(ConfigProblem.GenesisHashMismatch(role, name, want.hex, actual.hex))
      )
    )

/** The files a node starts from, each read once and its hash checked ([[StartFile]]). */
final case class StartFiles(
    byron: StartFile.Byron,
    shelley: StartFile,
    alonzo: StartFile,
    conway: StartFile,
    dijkstra: Option[StartFile],
    checkpoints: Option[StartFile]
)

object StartFiles:
  /** The files `config` names: the four genesis files must exist, and so must the Dijkstra genesis
    * and the checkpoints file when it names them.
    */
  def read(config: NodeConfig, source: StartFile.Source): Either[ConfigError, StartFiles] =
    val files = config.files
    val hashes = config.hashes
    val file = StartFile.read(source)
    for
      byron <- StartFile.byron(source)(files.byron, hashes.byron)
      shelley <- file("Shelley", files.shelley, hashes.shelley)
      alonzo <- file("Alonzo", files.alonzo, hashes.alonzo)
      conway <- file("Conway", files.conway, hashes.conway)
      dijkstra <- files.dijkstra.traverse(file("Dijkstra", _, hashes.dijkstra))
      checkpoints <- files.checkpoints.traverse(file("Checkpoints", _, hashes.checkpoints))
    yield StartFiles(byron, shelley, alonzo, conway, dijkstra, checkpoints)
