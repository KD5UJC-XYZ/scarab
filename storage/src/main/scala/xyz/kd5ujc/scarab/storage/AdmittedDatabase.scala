// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.storage

import cats.effect.{Async, Sync}
import cats.mtl.Raise
import cats.mtl.syntax.all.*
import cats.syntax.all.*
import fs2.io.file.Path
import java.nio.file.{Files, LinkOption, Path as JPath}
import scala.util.Using
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.ledger.{
  Block,
  FirstImmutableProblem,
  NetworkIdentity,
  StorageError,
  StoredNetworkIdentity
}
import xyz.kd5ujc.scarab.protocol.ReferenceBuild

/** A database directory that a build was admitted to: the only way to write into one. The chain
  * database ([[ChainStorage.open]]), the node's stores beside it and the publication of an imported
  * snapshot ([[LedgerSnapshotImport.publish]]) take this value and no path, and it is made once per
  * start, by [[AdmittedDatabase.Checked.record]], before any of them writes. So no opener judges a
  * directory again, by the files that the same start has made in it. Its `dir` is the directory
  * itself, with every link of the path that was given resolved. The caller holds the ownership of
  * the directory ([[DatabaseOwnership]]) for as long as it uses the value.
  *
  * @param admission
  *   What was recorded of the network's identity.
  * @param migrated
  *   The identity file as it was rewritten in the current format, for the open to log.
  * @param adopted
  *   The identity whose Dijkstra genesis the database adopted, for the open to log.
  */
final class AdmittedDatabase private (
    val dir: Path,
    val request: AdmittedDatabase.Request,
    val admission: NetworkIdentityFile.Admission,
    val migrated: List[Migrated],
    val adopted: Option[NetworkIdentity]
)

object AdmittedDatabase:
  /** The file that a record of the identity fills before it is renamed ([[AtomicFile]]). */
  private def identityTemporary(dir: JPath): JPath =
    dir.resolve(s"${NetworkIdentityFile.FileName}.tmp")

  /** [[identityTemporary]], if a record that was cut short left it in `dir`. */
  private def unfinishedIdentity(dir: JPath): Option[JPath] =
    Some(identityTemporary(dir)).filter(Files.isRegularFile(_, LinkOption.NOFOLLOW_LINKS))

  /** Remove [[identityTemporary]], a file or a link, so that the next record makes the file anew:
    * it can be another database's identity, by a link or in a hard-linked copy, which a write would
    * change.
    */
  private def discardUnfinished[F[_]: Sync](dir: Path)(using Raise[F, StorageError]): F[Unit] =
    AtomicFile.guard[F, Unit](dir.toString)(
      Some(identityTemporary(dir.toNioPath))
        .filter(file =>
          Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) || Files.isSymbolicLink(file)
        )
        .foreach(Files.delete)
    )

  /** Who asks for the database.
    *
    * @param identity
    *   The network the database must belong to; none: not recorded or checked (tests). 12.0 is not
    *   admitted with a network that names no Dijkstra genesis; with none it is.
    * @param byronEpochSlots
    *   10k of the Byron genesis, to place Byron blocks on the slot axis when blocks are decoded.
    * @param confirmLegacy
    *   Explicit operator acknowledgement for adopting an incomplete or missing identity, or the
    *   Dijkstra genesis of 12.0 in a database that holds data and records none.
    */
  final case class Request(
      identity: Option[NetworkIdentity],
      byronEpochSlots: BigInt,
      referenceBuild: ReferenceBuild,
      confirmLegacy: Boolean = false,
      chunkSlots: Long = FileImmutableStore.DefaultChunkSlots
  )

  /** A directory whose files admit `request`, nothing of it written yet ([[check]]). */
  final class Checked private[AdmittedDatabase] (
      val dir: Path,
      val request: Request,
      val admission: NetworkIdentityFile.Admission
  ):
    /** Record the identity the check decided on. 12.0 also records its Dijkstra genesis here,
      * before any store writes a file, as data beside an identity without one is another build's;
      * the other builds bind theirs as the chain database opens ([[ChainStorage.open]]).
      */
    def record[F[_]: Sync](using Raise[F, StorageError]): F[AdmittedDatabase] =
      discardUnfinished[F](dir) *>
        request.identity.traverse_(NetworkIdentityFile.admit[F](dir, _, admission)) *>
        (request.referenceBuild match
          case ReferenceBuild.Release11_1 | ReferenceBuild.Release11_2 | ReferenceBuild.Leios =>
            Sync[F].pure(new AdmittedDatabase(dir, request, admission, Nil, None))
          case ReferenceBuild.Release12_0 =>
            bind[F](dir, request).map(new AdmittedDatabase(dir, request, admission, _, _)))

  /** The identity file in the current format and with the configured Dijkstra genesis; what was
    * rewritten and what adopted. Nothing is written where it is both already.
    */
  private[storage] def bind[F[_]: Sync](dir: Path, request: Request)(using
      Raise[F, StorageError]
  ): F[(List[Migrated], Option[NetworkIdentity])] =
    for
      migrated <- NetworkIdentityFile.migrate[F](dir, request.identity)
      adopted <- request.identity.flatTraverse(NetworkIdentityFile.adoptDijkstra[F](dir, _))
    yield (migrated, adopted)

  /** Whether an open as `expected` would write its Dijkstra genesis into the identity `stored`,
    * which records none ([[NetworkIdentityFile.adoptDijkstra]], [[NetworkIdentityFile.migrate]]).
    * An identity of before V6 is not: it has the operator's confirmation, or no admission.
    */
  private def adoptsBinding(stored: StoredNetworkIdentity, expected: NetworkIdentity): Boolean =
    stored match
      case StoredNetworkIdentity.Complete(found, _)   => found.adopts(expected)
      case StoredNetworkIdentity.BeforeDijkstra(_, _) => expected.dijkstraGenesis.isDefined
      case StoredNetworkIdentity.Legacy(_, _)         => false

  /** Read-only checks of the identity, the build and the formats of the database in `asked`: every
    * refusal is raised here, before anything is written. The links of the path are resolved here,
    * as the directory's ownership resolves them ([[DatabaseOwnership.resolve]]), and the admitted
    * value carries the directory itself, so that all who use it use the one that was judged and is
    * owned.
    */
  def check[F[_]: Async](asked: Path, request: Request)(using
      Raise[F, StorageError]
  ): F[Checked] =
    DatabaseOwnership.resolve[F](asked).flatMap(checkResolved[F](_, request))

  private def checkResolved[F[_]: Async](dir: Path, request: Request)(using
      Raise[F, StorageError]
  ): F[Checked] =
    import request.{byronEpochSlots, chunkSlots, confirmLegacy, identity, referenceBuild}
    val F = Async[F]
    // a first record of the identity that was cut short leaves its temporary file, which is no data
    def populated: F[Boolean] =
      AtomicFile.guard[F, Boolean](dir.toString) {
        val root = dir.toNioPath
        val unfinished = unfinishedIdentity(root)
        if !Files.exists(root) then false
        else
          Using.resource(Files.walk(root))(
            _.skip(1)
              .filter(!unfinished.contains(_))
              .findAny()
              .isPresent
          )
      }
    // 12.0 tells its databases by the Dijkstra genesis they record, so a network it records names one
    def bindable: F[Unit] = referenceBuild match
      case ReferenceBuild.Release11_1 | ReferenceBuild.Release11_2 | ReferenceBuild.Leios => F.unit
      case ReferenceBuild.Release12_0 =>
        F.whenA(identity.exists(_.dijkstraGenesis.isEmpty))(
          StorageError.DijkstraGenesisNotConfigured(referenceBuild).raise[F, Unit]
        )
    // 12.0 records its Dijkstra genesis before it opens a store, so a store beside an identity
    // without one is another build's, which the binding would lock out of its own database. The
    // stores are looked into on the operator's confirmation too: none that cannot be read is opened.
    // Whether the genesis will be recorded.
    def adoption(expected: NetworkIdentity): F[Boolean] = referenceBuild match
      case ReferenceBuild.Release11_1 | ReferenceBuild.Release11_2 | ReferenceBuild.Leios =>
        F.pure(false)
      case ReferenceBuild.Release12_0 =>
        for
          adopts <- NetworkIdentityFile.read[F](dir).map(_.exists(adoptsBinding(_, expected)))
          holdsData <- DatabasePlace.anyHolds[F](dir)
          _ <- F.whenA(adopts && holdsData && !confirmLegacy)(
            StorageError
              .DijkstraBindingNeedsConfirmation(dir.toString, referenceBuild)
              .raise[F, Unit]
          )
        yield adopts
    def validateFirstPredecessor(expected: NetworkIdentity): F[Unit] =
      FileImmutableStore.firstBlockReadOnly[F](DatabasePlace.Immutable.in(dir)).flatMap {
        case None => F.unit
        case Some(raw) =>
          Block.decode(raw, byronEpochSlots, referenceBuild) match
            case Left(error) =>
              StorageError.FirstImmutable(FirstImmutableProblem.BlockDecode(error)).raise[F, Unit]
            case Right(block) if block.header.prevHash == expected.byronGenesis => F.unit
            case Right(block) =>
              def show(h: Option[Bytes]) = h.fold("no predecessor (genesis)")(_.hex)
              StorageError
                .ForeignChain(show(block.header.prevHash), show(expected.byronGenesis))
                .raise[F, Unit]
      }
    // A database whose identity is about to be written has to have whole indexes, as nothing of it
    // may change if the open then refuses it; for 12.0, whose record locks other builds out, every
    // chunk has to have one. 12.0 reads the versions of its own database's files too, and leaves what
    // a crash cut short to the open, which recovers it.
    def immutableFormats(recording: Boolean): F[Unit] =
      val immutable = DatabasePlace.Immutable.in(dir)
      referenceBuild match
        case ReferenceBuild.Release11_1 | ReferenceBuild.Release11_2 | ReferenceBuild.Leios =>
          F.whenA(recording)(FileImmutableStore.preflightReadOnly[F](immutable, chunkSlots))
        case ReferenceBuild.Release12_0 =>
          if recording then FileImmutableStore.indexedReadOnly[F](immutable, chunkSlots)
          else FileImmutableStore.versionsReadOnly[F](immutable, chunkSlots)
    // the node refuses a linked UTxO store as it clears it, which is after 12.0 records its genesis
    def utxoToClear(recording: Boolean): F[Unit] = referenceBuild match
      case ReferenceBuild.Release11_1 | ReferenceBuild.Release11_2 | ReferenceBuild.Leios => F.unit
      case ReferenceBuild.Release12_0 =>
        F.whenA(recording)(
          F.blocking(DatabasePlace.liveUtxo(dir)).flatMap(_.fold(_.raise[F, Unit], _ => F.unit))
        )
    val leios = DatabasePlace.Leios.in(dir)
    given Raise[F, LeiosStoreError] = LeiosBackground.lifted[F]
    // no store is made behind a link, which is refused before anything is written, and before the
    // stores are looked into, where a link to nothing is an error of another kind
    def endorserBlocksLink: F[Unit] = referenceBuild match
      case ReferenceBuild.Release11_1 | ReferenceBuild.Release11_2 => F.unit
      case ReferenceBuild.Leios | ReferenceBuild.Release12_0 =>
        RocksLeiosStore.linkAdmissible[F](leios)
    // the node and the import refuse a store of another format as they open it, which is after 12.0
    // records its genesis
    def endorserBlocks(recording: Boolean): F[Unit] = referenceBuild match
      case ReferenceBuild.Release11_1 | ReferenceBuild.Release11_2 | ReferenceBuild.Leios => F.unit
      case ReferenceBuild.Release12_0 =>
        F.whenA(recording)(RocksLeiosStore.admissible[F](leios))
    for
      _ <- bindable
      hasData <- populated
      admission <- identity.fold(F.pure(NetworkIdentityFile.Admission.Unchanged))(
        NetworkIdentityFile.preflight[F](dir, _, hasData, confirmLegacy)
      )
      _ <- admission match
        case NetworkIdentityFile.Admission.AdoptMissing =>
          identity.traverse_(validateFirstPredecessor)
        case _ => F.unit
      // a database written under another build is refused here, before any store is opened and
      // before the format check reads any file past its header (#1969)
      _ <- SnapshotBuild.admit[F](DatabasePlace.Snapshots.in(dir), referenceBuild)
      _ <- endorserBlocksLink
      adopts <- identity.fold(F.pure(false))(adoption)
      _ <- SnapshotMigration.preflight[F](DatabasePlace.Snapshots.in(dir))
      recording = adopts || admission != NetworkIdentityFile.Admission.Unchanged
      _ <- immutableFormats(recording)
      _ <- utxoToClear(recording)
      _ <- endorserBlocks(recording)
    yield new Checked(dir, request, admission)

  /** [[check]], then [[Checked.record]], for a caller that has nothing to refuse in between. */
  def admit[F[_]: Async](dir: Path, request: Request)(using
      Raise[F, StorageError]
  ): F[AdmittedDatabase] = check[F](dir, request).flatMap(_.record[F])
