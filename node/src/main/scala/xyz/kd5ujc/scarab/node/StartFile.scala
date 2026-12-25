// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node

import cats.syntax.all.*
import io.circe.Json
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.consensus.HeaderCheckpoints
import xyz.kd5ujc.scarab.crypto.Blake2b
import xyz.kd5ujc.scarab.ledger.{
  ByronGenesis,
  ByronGenesisFile,
  ConfigError,
  ConfigProblem,
  Genesis,
  GenesisSchema,
  ProtocolParams,
  ShelleyGenesisFields
}
import xyz.kd5ujc.scarab.ledger.dijkstra.DijkstraGenesis
import xyz.kd5ujc.scarab.ledger.json.{AesonFile, CanonicalJson}
import xyz.kd5ujc.scarab.ledger.rules.GenesisInjections
import xyz.kd5ujc.scarab.protocol.{ReferenceBuild, StateLayout}

/** A file the configuration names, read once: its bytes, whose blake2b-256 is `hash` and is the
  * hash the configuration lists for it, if it lists one. Only [[StartFile.read]] makes one, so a
  * reader that takes a `StartFile` decodes the bytes that were checked, as `readGenesisAny` and
  * `readCheckpointsMap` hash and decode one `content` (cardano-node 11.2.4
  * `cardano-node/src/Cardano/Node/Protocol/Shelley.hs:122-138`, `Checkpoints.hs:59-76`).
  */
final class StartFile private (val name: String, val bytes: Bytes, val hash: Bytes):
  /** The file's JSON value and what `decode`, its `FromJSON` instance, reads of it, as
    * `readGenesisAny` reads a genesis with aeson's `eitherDecodeStrict'` (cardano-node 11.1.3
    * `cardano-node/src/Cardano/Node/Protocol/Shelley.hs:141`, 11.2.4 `:137`, 644be620 `:139`): the
    * value first, then the instance, then the check for input after the value.
    */
  def decoded[A](
      decode: Json => Either[ConfigError, A]
  ): Either[ConfigError, StartFile.Decoded[A]] =
    AesonFile.decodeStrict(bytes)(json => decode(json).map(StartFile.Decoded(hash, json, _)))(e =>
      ConfigError(ConfigProblem.AesonSyntax(name, e))
    )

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

  /** A file's decoded value, the JSON it was read from and the hash of the file. Only
    * [[StartFile.decoded]] makes one, so the three are of one checked content.
    */
  final class Decoded[A] private[StartFile] (val hash: Bytes, val json: Json, val value: A)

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

/** The files a node starts from, each read once, its hash checked, and decoded. */
final case class StartFiles(
    byron: StartFile.Byron,
    shelley: StartFile.Decoded[StartFiles.Shelley],
    alonzo: StartFile.Decoded[Map[Int, Vector[BigInt]]],
    conway: StartFile.Decoded[GenesisInjections.OfConway],
    dijkstra: Option[StartFile.Decoded[DijkstraGenesis]],
    checkpoints: HeaderCheckpoints
):
  def injections: GenesisInjections =
    GenesisInjections.of(shelley.value.injections, alonzo.value, conway.value)

object StartFiles:
  /** What the Shelley genesis file is read as. */
  final case class Shelley(fields: ShelleyGenesisFields, injections: GenesisInjections.OfShelley)

  /** The files `config` names, as `build` reads them: the four genesis files must exist, and so
    * must the Dijkstra genesis and the checkpoints file when it names them.
    *
    * Each file is read, its hash checked, and decoded whole before the next is opened (the Byron
    * genesis decoded before its hash is checked, [[StartFile.byron]]), in the reference's order
    * (`mkSomeConsensusProtocolCardano`, cardano-node 11.1.3, 11.2.4, 2d43d1c5 and 644be620
    * `cardano-node/src/Cardano/Node/Protocol/Cardano.hs:112-152`), so of two files with a fault
    * that both nodes refuse while decoding, the one the reference names is refused (#1832). Four
    * checks the reference does not make here come once every file is read, not in this order: the
    * slot length, the epoch length, the KES period's slots ([[ShelleyGenesisFields.genesis]]) and
    * the Byron k ([[NodeSetup.assemble]]).
    */
  def read(build: ReferenceBuild)(
      config: NodeConfig,
      source: StartFile.Source
  ): Either[ConfigError, StartFiles] =
    // the genesis files' numbers are read as `build`'s aeson reads them (`ExponentBounds`)
    given ReferenceBuild = build
    val files = config.files
    val hashes = config.hashes
    val file = StartFile.read(source)
    // the injections' entries and the extra cost models are read by the files' `FromJSON`
    // instances too (`extraConfig`, Shelley's `staking`, Conway's `delegs` and `initialDReps`)
    for
      byron <- StartFile.byron(source)(files.byron, hashes.byron)
      shelley <- file("Shelley", files.shelley, hashes.shelley).flatMap(_.decoded(shelleyGenesis))
      alonzo <- file("Alonzo", files.alonzo, hashes.alonzo).flatMap(
        _.decoded(json => GenesisSchema.alonzo(json) *> ProtocolParams.injectedCostModels(json))
      )
      conway <- file("Conway", files.conway, hashes.conway).flatMap(
        _.decoded(json => GenesisSchema.conway(json) *> GenesisInjections.conway(json))
      )
      dijkstra <- files.dijkstra.traverse(
        file("Dijkstra", _, hashes.dijkstra).flatMap(_.decoded(DijkstraGenesis.read))
      )
      checkpoints <- files.checkpoints.traverse(
        file("Checkpoints", _, hashes.checkpoints).flatMap(CheckpointsFile.read)
      )
    yield StartFiles(
      byron,
      shelley,
      alonzo,
      conway,
      dijkstra,
      checkpoints.getOrElse(HeaderCheckpoints.empty)
    )

  private def shelleyGenesis(json: Json)(using
      build: ReferenceBuild
  ): Either[ConfigError, Shelley] =
    for
      fields <- Genesis.shelleyFields(json)
      _ <- GenesisSchema.shelley(json)
      injections <- GenesisInjections.shelley(StateLayout.of(build))(json)
    yield Shelley(fields, injections)
