// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.storage

import scala.util.Using
import xyz.kd5ujc.scarab.codec.DomainError
import cats.effect.Async
import cats.mtl.Raise
import cats.mtl.syntax.all.*
import cats.syntax.all.*
import fs2.io.file.Path
import java.nio.file.{Files, StandardOpenOption}
import java.nio.ByteBuffer
import java.util.zip.CRC32
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.consensus.BlockRef
import xyz.kd5ujc.scarab.ledger.{Block, NetworkIdentity, StorageError}
import xyz.kd5ujc.scarab.protocol.{Era, ReferenceBuild}

/** Read-only check for an offline import: the database admits the build and holds the block at the
  * snapshot's point. What it returns is the caller's to record just before it publishes
  * ([[AdmittedDatabase.Checked.record]]). Opening the ordinary ImmutableStore would migrate and
  * recover files; a refused snapshot must not perform either operation. The block at the point is
  * read as `build`, the snapshot's, reads one.
  */
private[storage] object SnapshotPoint:
  def check[F[_]: Async](
      db: Path,
      identity: NetworkIdentity,
      anchor: BlockRef,
      era: Era,
      byronEpochSlots: BigInt,
      build: ReferenceBuild
  )(using Raise[F, StorageError]): F[AdmittedDatabase.Checked] =
    val F = Async[F]
    val root = DatabasePlace.Immutable.in(db)
    val slots = FileImmutableStore.DefaultChunkSlots
    def corrupt[E <: DomainError](detail: E): StorageError =
      StorageError.Corrupt("snapshot immutable point", detail)
    for
      recorded <- NetworkIdentityFile.verify[F](db, identity)
      _ <- F.unlessA(recorded)(
        StorageError
          .Missing("database network-identity; import immutable blocks first")
          .raise[F, Unit]
      )
      admitted <- AdmittedDatabase.check[F](
        db,
        AdmittedDatabase.Request(Some(identity), byronEpochSlots, build)
      )
      checked <- AtomicFile.guard[F, Either[StorageError, Unit]](root.toString) {
        val format = new String(Files.readAllBytes((root / "format").toNioPath), "UTF-8").trim
        val expected = s"${FileImmutableStore.FormatText} chunkSlots=$slots"
        if format != expected then
          Left(StorageError.VersionMismatch(root.toString, format, expected))
        else
          val chunk = anchor.slot / slots
          val stem = FileNumber.padded(chunk, 5)
          val index = (root / s"$stem.index").toNioPath
          val size = Files.size(index)
          val header = FileImmutableStore.HeaderSize
          val width = FileImmutableStore.EntrySize
          if size < header || size > header + (slots + 1) * width || (size - header) % width != 0
          then Left(corrupt(SnapshotReadError.IndexLength(size)))
          else
            val bytes = Files.readAllBytes(index)
            if !bytes.take(header).sameElements(FileImmutableStore.IndexMagic) then
              Left(corrupt(SnapshotReadError.IndexMagic))
            else
              FileImmutableStore
                .entries(bytes)
                .find(_.ref == anchor)
                .toRight(
                  StorageError.Missing(
                    s"snapshot point ${anchor.slot}/${anchor.hash.hex} in immutable chunks"
                  )
                )
                .flatMap { entry =>
                  val data = (root / s"$stem.chunk").toNioPath
                  // The block decoder itself bounds input to 2,500,000 bytes (Block.scala).
                  if entry.offset < 0 || entry.length <= 0 || entry.length > 2500000 || entry.end < entry.offset || entry.end > Files
                      .size(data)
                  then Left(corrupt(SnapshotReadError.PointOutsideData))
                  else
                    val buffer = ByteBuffer.allocate(entry.length)
                    val complete =
                      Using.resource(
                        java.nio.channels.FileChannel.open(data, StandardOpenOption.READ)
                      ) { channel =>
                        @annotation.tailrec
                        def read(at: Long): Boolean =
                          if !buffer.hasRemaining then true
                          else
                            val n = channel.read(buffer, at)
                            n > 0 && read(at + n)
                        read(entry.offset)
                      }
                    if !complete then Left(corrupt(SnapshotReadError.TruncatedBlock))
                    else
                      val raw = buffer.array()
                      val crc = new CRC32()
                      crc.update(raw)
                      for
                        _ <- Either.cond(
                          crc.getValue.toInt == entry.crc,
                          (),
                          corrupt(SnapshotReadError.BlockChecksum)
                        )
                        block <- Block
                          .decode(Bytes.wrap(raw), byronEpochSlots, build)
                          .leftMap(e => corrupt(e))
                        h = block.header
                        _ <- Either.cond(
                          BlockRef(
                            h.slot,
                            h.hash,
                            h.blockNo,
                            h.isBoundary
                          ) == anchor && block.era == era,
                          (),
                          corrupt(SnapshotReadError.BlockAnchorMismatch)
                        )
                      yield ()
                }
      }
      _ <- checked.fold(_.raise[F, Unit], F.pure)
    yield admitted
