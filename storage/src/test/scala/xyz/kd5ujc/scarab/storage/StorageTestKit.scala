// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.storage

import cats.effect.{Async, IO, Resource}
import cats.mtl.{Handle, Raise}
import cats.syntax.all.*
import fs2.io.file.{Files, Path}
import java.util.Locale
import xyz.kd5ujc.scarab.crypto.Blake2b
import xyz.kd5ujc.scarab.codec.{Bytes, DomainError}
import xyz.kd5ujc.scarab.consensus.{BlockRef, BlockRules, Compute}
import xyz.kd5ujc.scarab.ledger.{
  ChainError,
  NetworkIdentity,
  StorageError,
  UtxoKeyLayout,
  ValidationError
}
import xyz.kd5ujc.scarab.protocol.ReferenceBuild

/** Helpers shared by the storage suites. */
object StorageTestKit:
  val tempDir: Resource[IO, Path] = Files.forAsync[IO].tempDirectory

  /** The binding a snapshot written now records of the checkpoint in `dir`. */
  def boundTo(dir: Path): CheckpointBinding =
    CheckpointBinding.Bound(UtxoKeyLayout.current, CheckpointDigest.of(dir.toNioPath))

  /** Run a program that may raise a [[StorageError]]. */
  def attempt[A](body: Handle[IO, StorageError] ?=> IO[A]): IO[Either[StorageError, A]] =
    Handle
      .allow[StorageError](body.map(_.asRight[StorageError]))
      .rescue(e => IO.pure(e.asLeft[A]))

  /** Run a program that must not raise. */
  def ok[A](body: Handle[IO, StorageError] ?=> IO[A]): IO[A] =
    attempt(body).flatMap(_.fold(e => IO.raiseError(new AssertionError(e.message)), IO.pure))

  /** A start of the chain database as a suite asks for it: who opens it
    * ([[AdmittedDatabase.Request]]) and how it runs ([[ChainStorage.Config]]).
    */
  final case class Opening(
      snapshotPolicy: SnapshotPolicy,
      byronEpochSlots: BigInt,
      referenceBuild: ReferenceBuild,
      identity: Option[NetworkIdentity] = None,
      adoptLegacyNetworkIdentity: Boolean = false,
      chunkSlots: Long = FileImmutableStore.DefaultChunkSlots,
      keepSnapshots: Int = SnapshotPolicy.ReferenceKeep,
      progressEvery: Int = 20000,
      volatileFileBlocks: Int = 512,
      volatileCollectBlocks: Int = 4096,
      receivedCacheBytes: Long = ReceivedBlocks.DefaultCacheBytes,
      receivedFileBlocks: Int = ReceivedBlocks.DefaultBlocksPerFile,
      receivedCollection: GcSchedule.Params = GcSchedule.Params.Reference
  ):
    def request: AdmittedDatabase.Request = AdmittedDatabase.Request(
      identity,
      byronEpochSlots,
      referenceBuild,
      adoptLegacyNetworkIdentity,
      chunkSlots
    )

    def config: ChainStorage.Config = ChainStorage.Config(
      snapshotPolicy,
      keepSnapshots,
      progressEvery,
      volatileFileBlocks,
      volatileCollectBlocks,
      receivedCacheBytes,
      receivedFileBlocks,
      receivedCollection
    )

  /** [[ChainStorage.open]] of a directory admitted just before, with no store opened in between. */
  def opened[F[_]: Async, S](
      dir: Path,
      opening: Opening,
      rules: BlockRules[F, S],
      initial: S,
      events: StorageEvents[F],
      backing: StateBacking[F, S],
      prepare: Vector[Bytes] => F[Unit],
      compute: Option[Compute[F]] = None,
      snapshotMigration: Option[SnapshotMigration[F]] = None,
      reopen: Option[ChainStorage.Reopen[F, S]] = None,
      leios: Option[LeiosStore[F]] = None,
      beforeCopyStep: Option[ChainStorage.CopyStep => F[Unit]] = None
  )(receivedCheck: ReceivedBlocks.Check)(using
      SnapshotFormat[F, S],
      Raise[F, StorageError],
      Raise[F, ChainError],
      Raise[F, ValidationError]
  ): Resource[F, ChainStorage.Recovered[F, S]] =
    Resource
      .eval(AdmittedDatabase.admit[F](dir, opening.request))
      .flatMap(
        ChainStorage.open[F, S](
          _,
          opening.config,
          rules,
          initial,
          events,
          backing,
          prepare,
          compute,
          snapshotMigration,
          reopen,
          leios,
          beforeCopyStep
        )(receivedCheck)
      )

  /** What the checks of [[AdmittedDatabase.check]] would record of the identity. */
  def checked(
      dir: Path,
      identity: Option[NetworkIdentity],
      confirmLegacy: Boolean = false,
      byronEpochSlots: BigInt = BigInt(0),
      chunkSlots: Long = FileImmutableStore.DefaultChunkSlots,
      referenceBuild: ReferenceBuild
  )(using Raise[IO, StorageError]): IO[NetworkIdentityFile.Admission] =
    AdmittedDatabase
      .check[IO](
        dir,
        AdmittedDatabase
          .Request(identity, byronEpochSlots, referenceBuild, confirmLegacy, chunkSlots)
      )
      .map(_.admission)

  /** The JVM's default locale, and its display and format locales, set to `locale` while the
    * resource is in use and given back on release. The build runs one suite at a time (its
    * `parallelExecution` setting and test tag limit in `build.sbt`), so no other suite runs under
    * it.
    */
  def underLocale(locale: Locale): Resource[IO, Unit] =
    Resource
      .make(IO {
        val saved = (
          Locale.getDefault,
          Locale.getDefault(Locale.Category.DISPLAY),
          Locale.getDefault(Locale.Category.FORMAT)
        )
        Locale.setDefault(locale)
        saved
      }) { (default, display, format) =>
        IO {
          Locale.setDefault(default)
          Locale.setDefault(Locale.Category.DISPLAY, display)
          Locale.setDefault(Locale.Category.FORMAT, format)
        }
      }
      .void

  def hash(i: Int): Bytes = Blake2b.hash256.hash(Bytes(s"block-$i".getBytes.toVector))

  /** Why a synthetic block's body does not decode. */
  enum Undecodable extends DomainError:
    case Body

  /** The body of a synthetic block that does not decode: [[decodes]] refuses it. */
  val undecodable: Bytes = Bytes("undecodable".getBytes.toVector)

  /** The body of a synthetic block that decodes and is corrupt: [[decodes]] refuses it. */
  val corrupt: Bytes = Bytes("corrupt".getBytes.toVector)

  /** The start-up check of a log of synthetic blocks ([[ReceivedBlocks.Check]]): every body decodes
    * but [[undecodable]], as the block its record names, and every body that decodes is sound but
    * [[corrupt]].
    */
  val decodes: ReceivedBlocks.Check = (ref, raw) =>
    if raw == undecodable then
      Left(
        VolatileStore.Refusal.Undecodable(
          StorageError.Corrupt("synthetic block", Undecodable.Body)
        )
      )
    else if raw == corrupt then
      Left(
        VolatileStore.Refusal.Corrupt(
          ref.hash,
          StorageError.Corrupt("synthetic block", Undecodable.Body)
        )
      )
    else Right(())

  /** A synthetic block `i`: slot `i * gap`, number `i`, payload of varying size. */
  def block(i: Int, gap: Int = 3): (BlockRef, Bytes) =
    val payload = Bytes(Vector.tabulate(40 + (i * 37) % 200)(j => (i + j).toByte))
    (BlockRef(BigInt(i) * gap, hash(i), BigInt(i)), payload)
