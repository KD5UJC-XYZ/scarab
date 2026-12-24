// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.storage

import xyz.kd5ujc.scarab.codec.DomainError
import cats.effect.{Ref, Resource, Sync}
import cats.mtl.Raise
import cats.mtl.syntax.all.*
import cats.syntax.all.*
import fs2.io.file.Path
import fs2.Stream
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.ledger.StorageError
import xyz.kd5ujc.scarab.ledger.{ByteStrings, TxIn, TxOut, Utxo}

/** The backing store of the UTxO set: the state of the set at the newest immutable block, which is
  * everything older than the last `k` blocks. The volatile part is not here; it lives in the ledger
  * states themselves as [[Utxo]] diffs, so a rollback never reaches the store.
  *
  * The set is read by key (the read set of a block, fetched before the pure rules run) and written
  * in batches (the changes of the blocks that just became immutable). A store is "at" the stamp of
  * its last batch; a checkpoint is a durable copy of it at that moment, kept next to a ledger
  * snapshot so that both restore to the same block.
  */
trait UtxoReadView[F[_]]:
  /** The entries of `keys` the store holds (absent keys are simply missing from the result). */
  def read(keys: Iterable[TxIn])(using cats.mtl.Raise[F, StorageError]): F[Map[TxIn, TxOut]]

  /** The immutable backing generation observed by this view. */
  def stamp(using Raise[F, StorageError]): F[Long]

  /** Every entry (tools and tests; a disk store streams it into memory, so only for small sets). */
  def all(using cats.mtl.Raise[F, StorageError]): F[Map[TxIn, TxOut]]

  /** The entries whose output satisfies `keep`, in one pass over the set (the redeem outputs the
    * block that enters Allegra returns to the reserves, `Epoch.entersAllegra`).
    */
  def select(keep: TxOut => Boolean)(using cats.mtl.Raise[F, StorageError]): F[Map[TxIn, TxOut]]

  /** The entries whose output pays to one of `addresses` (the ledger's address bytes), in one pass
    * that does not decode the outputs it passes over (`GetUTxOByAddress`); the same entries as
    * `select(out => addresses(out.address.raw))`.
    */
  def selectAddresses(addresses: Set[Bytes])(using
      cats.mtl.Raise[F, StorageError]
  ): F[Map[TxIn, TxOut]]

/** A query view whose failures are values while its native snapshot is held. A typed `Raise`
  * encoded as `EitherT` is a successful effect to cats-effect Resource, so it cannot be allowed to
  * short-circuit a finalizer inside a held pinned view.
  */
trait UtxoPinnedReadView[F[_]]:
  def stamp: Long
  def read(keys: Iterable[TxIn]): F[Either[StorageError, Map[TxIn, TxOut]]]
  def all: F[Either[StorageError, Map[TxIn, TxOut]]]
  def select(keep: TxOut => Boolean): F[Either[StorageError, Map[TxIn, TxOut]]]
  def selectAddresses(addresses: Set[Bytes]): F[Either[StorageError, Map[TxIn, TxOut]]]

trait UtxoStore[F[_]] extends UtxoReadView[F]:
  /** Apply the batch atomically (`None` deletes) and move the store to `stamp`. */
  def write(changes: Iterable[(TxIn, Option[TxOut])], stamp: Long)(using
      Raise[F, StorageError]
  ): F[Unit]

  /** The stamp of the last batch (`-1` for a store nothing was written to). */
  def flushed(using Raise[F, StorageError]): F[Long]

  /** The read set of a block: the entries of `keys` the store holds, where `keys` are inputs of the
    * block that `utxo`, the set of the state it is applied to, does not decide (`utxo.missing`).
    * The answer is always `read(keys)` 's. A store that read some of the keys ahead, while earlier
    * blocks were applied, may give those from what it read where `utxo` shows that they cannot have
    * changed since (the node's `ReadAheadStore`); this one reads them all now.
    */
  def readFor(
      @scala.annotation.unused utxo: Utxo,
      keys: scala.collection.immutable.SortedSet[TxIn]
  )(using
      Raise[F, StorageError]
  ): F[Map[TxIn, TxOut]] = read(keys)

  /** A stable, resource-scoped view of the current backing generation. It reads what it pinned
    * across later batches and a [[reset]]. Where a [[restore]], or the release of the store, while
    * it is held replaces or releases the store's storage, each later read that reaches the storage
    * fails with [[StorageError.UtxoStoreClosed]] (a read of no key reaches none).
    */
  def readView: Resource[F, Either[StorageError, UtxoPinnedReadView[F]]]

  /** Every entry folded into `zero`, without collecting them (the state digests of `--dump-state`).
    */
  def scan[A](zero: A)(step: (A, TxIn, TxOut) => A)(using cats.mtl.Raise[F, StorageError]): F[A]

  /** Every entry in ascending Haskell table-key order, without collecting a disk-backed set. The
    * caller holds the store offline for a consistent snapshot export.
    */
  def entries(using cats.mtl.Raise[F, StorageError]): Stream[F, (TxIn, TxOut)]

  /** Number of entries. */
  def size(using cats.mtl.Raise[F, StorageError]): F[Long]

  /** Durable copy of the current contents in `dir` (created; must not exist). */
  def checkpoint(dir: Path)(using Raise[F, StorageError]): F[Unit]

  /** Verify the contents of a checkpoint in `dir` that [[CheckpointDigest]] does not hash (for
    * RocksDB, the table files' block checksums), returning a [[StorageError.UtxoCheckpoint]] when
    * damaged and raising [[StorageError.Io]] on an OS or library failure. Stores whose checkpoint
    * files are wholly hashed by [[CheckpointDigest]] succeed without reopening the directory.
    */
  def verifyCheckpoint(dir: Path)(using Raise[F, StorageError]): F[Either[StorageError, Unit]]

  /** Make the store equal to the checkpoint in `dir`; `false` if there is none. */
  def restore(dir: Path)(using cats.mtl.Raise[F, StorageError]): F[Boolean]

  /** Forget everything (a fresh store at stamp -1). */
  def reset(using cats.mtl.Raise[F, StorageError]): F[Unit]

  /** Which on-disk checkpoint backend this store reads and writes, if any. */
  def backend: Option[UtxoStore.Backend] = None

  /** Native memory the store holds, in bytes by name (RocksDB: table readers, memtables, block
    * cache); empty for the memory store. For the memory report only.
    */
  def memory(using cats.mtl.Raise[F, StorageError]): F[Map[String, Long]]

object UtxoStore:
  /** On-disk checkpoint format of a [[UtxoStore]] implementation. */
  enum Backend derives CanEqual:
    case Memory, RocksDb

  /** Flush the diff of an immutable state: write every change the store does not have yet. The
    * store is then at the state's block, also when its newest blocks changed nothing, so a snapshot
    * of that block is settled (`utxo.flushed == utxo.stamp`): the reference writes a snapshot's
    * state and tables from one immutable state (ouroboros-consensus 82ecba32
    * `Storage/LedgerDB/V2.hs` 379-383, `Storage/LedgerDB/V2/InMemory.hs` 216-219).
    */
  def advance[F[_]: Sync](store: UtxoStore[F], utxo: Utxo)(using Raise[F, StorageError]): F[Unit] =
    store.flushed.flatMap { at =>
      if utxo.stamp <= at && !utxo.diff.exists(_._2.stamp > at) then Sync[F].unit
      else
        // One walk of the diff for both: the changes to write and the newest stamp among them,
        // which is the state's block or older (stamps only grow along a chain).
        val (changes, newest) = utxo.changesSince(at)
        store.write(changes, math.max(newest, utxo.stamp))
    }

  /** `utxo` with the entries of `ins` it does not decide fetched from the store into its read set,
    * so the pure rules see them: the mempool and the forger read the ledger the way the block path
    * does. Without a store the set is already complete.
    */
  def complete[F[_]: Sync](store: Option[UtxoReadView[F]], utxo: Utxo, ins: Iterable[TxIn])(using
      cats.mtl.Raise[F, StorageError]
  ): F[Utxo] =
    store.fold(Sync[F].pure(utxo)) { s =>
      val wanted = utxo.missing(ins)
      if wanted.isEmpty then Sync[F].pure(utxo) else s.read(wanted).map(utxo.withResident)
    }

  /** `utxo`, the set of a state that has just entered Dijkstra, with every stored output it does
    * not decide and that the translation encodes anew (a native reference script,
    * [[xyz.kd5ujc.scarab.ledger.rules.Translate.reencodedInDijkstra]]) upgraded
    * ([[xyz.kd5ujc.scarab.ledger.rules.Translate.upgradeTxOut]]), found in one pass over the store.
    * The tick's translation upgraded the outputs the state decided
    * ([[xyz.kd5ujc.scarab.ledger.rules.Translate.upgradeUtxo]]), so together every output of the
    * set is upgraded, as the reference's default backend does on the first block of the era
    * (ouroboros-consensus 2416493b `upgradeTables`, `HardFork/Combinator/Ledger.hs:1250-1287`). The
    * upgrades are changes at the state's stamp, the crossing block's, and replace the store's
    * copies when that block becomes immutable. An output the state decides is not touched: one a
    * Dijkstra transaction created keeps its bytes.
    */
  def enteredDijkstra[F[_]: cats.Functor](store: UtxoReadView[F], utxo: Utxo)(using
      cats.mtl.Raise[F, StorageError]
  ): F[Utxo] =
    store
      .select(xyz.kd5ujc.scarab.ledger.rules.Translate.reencodedInDijkstra)
      .map { stored =>
        // read first, so that each replacement debits the stored output it replaces
        val fresh = stored -- utxo.diff.keys -- utxo.resident.keys
        fresh.foldLeft(utxo.withResident(fresh)) { case (u, (in, out)) =>
          u.updated(in, xyz.kd5ujc.scarab.ledger.rules.Translate.upgradeTxOut(out))
        }
      }

  /** The complete set as of `utxo`: the backing store with the state's changes on top. */
  def materialize[F[_]: Sync](store: UtxoReadView[F], utxo: Utxo)(using
      cats.mtl.Raise[F, StorageError]
  ): F[Map[TxIn, TxOut]] =
    store.all.map { stored =>
      (stored ++ utxo.diff.collect { case (in, Utxo.Change(Some(out), _)) => in -> out }) --
        utxo.diff.collect { case (in, Utxo.Change(None, _)) => in }
    }

  /** The entries of `utxo` 's set whose output satisfies `keep`: one pass over the backing store
    * that keeps only those (a query for one address does not hold the whole set in memory), with
    * the state's changes on top.
    */
  def materializeWhere[F[_]: Sync](
      store: UtxoReadView[F],
      utxo: Utxo,
      keep: TxOut => Boolean
  )(using cats.mtl.Raise[F, StorageError]): F[Map[TxIn, TxOut]] =
    store.select(keep).map { stored =>
      (stored -- utxo.diff.keys) ++ utxo.diff.collect {
        case (in, Utxo.Change(Some(out), _)) if keep(out) => in -> out
      }
    }

  /** [[materializeWhere]] for the outputs that pay to one of `addresses`: the store passes over the
    * others without decoding them, which is what makes a wallet's query fast on a large set.
    */
  def materializeAddresses[F[_]: Sync](
      store: UtxoReadView[F],
      utxo: Utxo,
      addresses: Set[Bytes]
  )(using cats.mtl.Raise[F, StorageError]): F[Map[TxIn, TxOut]] =
    store.selectAddresses(addresses).map { stored =>
      (stored -- utxo.diff.keys) ++ utxo.diff.collect {
        case (in, Utxo.Change(Some(out), _)) if addresses(out.address.raw) => in -> out
      }
    }

  def materializePinned[F[_]: Sync](
      store: UtxoPinnedReadView[F],
      utxo: Utxo
  ): F[Either[StorageError, Map[TxIn, TxOut]]] =
    store.all.map(_.map { stored =>
      (stored ++ utxo.diff.collect { case (in, Utxo.Change(Some(out), _)) => in -> out }) --
        utxo.diff.collect { case (in, Utxo.Change(None, _)) => in }
    })

  def materializePinnedAddresses[F[_]: Sync](
      store: UtxoPinnedReadView[F],
      utxo: Utxo,
      addresses: Set[Bytes]
  ): F[Either[StorageError, Map[TxIn, TxOut]]] =
    store
      .selectAddresses(addresses)
      .map(_.map { stored =>
        (stored -- utxo.diff.keys) ++ utxo.diff.collect {
          case (in, Utxo.Change(Some(out), _)) if addresses(out.address.raw) => in -> out
        }
      })

  /** Value encoding shared by the stores: the original CBOR when it round-trips, else the codec. */
  object Coding:
    enum ValueError extends DomainError:
      case Empty
      case Cbor(cause: xyz.kd5ujc.scarab.ledger.LedgerDecodeError)
      case Binary(cause: xyz.kd5ujc.scarab.codec.BinaryError)
    final case class EntryError(input: TxIn, cause: ValueError) extends DomainError
    import NodeCodecs.given

    // A stored output is read in any form of byte string an earlier build accepted and stored, so
    // the store keeps reading what it wrote (ADR 0006); blocks are read under their era's policy.
    private given ByteStrings = ByteStrings.Chunked

    def encodeValue(out: TxOut): Array[Byte] =
      if out.raw.size > 0 && TxOut.fromBytes(out.raw) == Right(out) then
        val a = new Array[Byte](out.raw.size + 1)
        a(0) = 1
        out.raw.copyTo(a, 1)
        a
      else
        val body = Codec.encode(out)
        val a = new Array[Byte](body.length + 1)
        System.arraycopy(body, 0, a, 1, body.length)
        a

    def decodeValue(bytes: Array[Byte]): Either[ValueError, TxOut] =
      if bytes.isEmpty then Left(ValueError.Empty)
      else if bytes(0) == 1 then
        TxOut
          .fromBytes(Bytes.wrap(java.util.Arrays.copyOfRange(bytes, 1, bytes.length)))
          .leftMap(ValueError.Cbor(_))
      else
        Codec
          .decode[TxOut](java.util.Arrays.copyOfRange(bytes, 1, bytes.length))
          .leftMap(ValueError.Binary(_))

    /** Where the address of an encoded output lies, read from the head of its CBOR without decoding
      * the rest: `(offset, length)` in `bytes`, or `None` when the head is not one of the two
      * output forms in definite-length, short-header shape (the caller then decodes the output). An
      * output is `[address, value, ...]` or a map whose first entry is `0: address`.
      */
    def addressSpan(bytes: Array[Byte]): Option[(Int, Int)] =
      // bytes(0) is the codec tag; the CBOR starts at 1.
      def at(i: Int): Int = if i < bytes.length then bytes(i) & 0xff else -1
      val open = at(1)
      val start = (open >> 5, open & 0x1f) match
        case (4, n) if n == 2 || n == 3  => 2 // array(2|3): the address is its first item
        case (5, n) if n >= 1 && n <= 23 => if at(2) == 0 then 3 else -1 // map: first key is 0
        case _                           => -1
      if bytes.length == 0 || bytes(0) != 1 || start < 0 then None
      else
        val head = at(start)
        if head >> 5 != 2 then None
        else
          (head & 0x1f) match
            case n if n < 24              => Some((start + 1, n))
            case 24 if at(start + 1) >= 0 => Some((start + 2, at(start + 1)))
            case 25 if at(start + 2) >= 0 =>
              Some((start + 3, (at(start + 1) << 8) | at(start + 2)))
            case _ => None

    /** Whether the encoded output may pay to one of `addresses`: a sound over-approximation, so the
      * output is decoded only when `true`. The address in the output may carry bytes the ledger's
      * address drops (an era reads it cut), so the test is "starts with", and a pointer address
      * (its pointer is normalised on decoding) is always a candidate.
      */
    def mayPayTo(bytes: Array[Byte], addresses: Array[Array[Byte]]): Boolean =
      addressSpan(bytes).forall { case (offset, length) =>
        offset + length > bytes.length || length == 0 ||
        isPointer(bytes(offset)) ||
        addresses.exists(a =>
          a.length <= length && java.util.Arrays
            .equals(bytes, offset, offset + a.length, a, 0, a.length)
        )
      }

    private def isPointer(header: Byte): Boolean =
      val kind = (header & 0xff) >> 4
      kind == 4 || kind == 5

    /** `id[32] | index` as a big-endian u16, the key of the Haskell node's UTxO-HD tables (`TxIn =
      * txid ++ be16 ix`); an index that does not fit cannot exist in a set.
      */
    def encodeKey(in: TxIn): Option[Array[Byte]] =
      if in.id.size != 32 || in.index < 0 || in.index > 0xffff then None
      else
        val k = new Array[Byte](34)
        in.id.copyTo(k, 0)
        val i = in.index.toInt
        k(32) = (i >>> 8).toByte
        k(33) = i.toByte
        Some(k)

    def decodeKey(k: Array[Byte]): TxIn =
      val i = ((k(32) & 0xff) << 8) | (k(33) & 0xff)
      TxIn(Bytes.wrap(java.util.Arrays.copyOfRange(k, 0, 32)), BigInt(i))

/** The UTxO set in memory: tests, the devnet and `follow` without `--db`. Checkpoints are files
  * written with the snapshot codec, so a node with a database but no disk store still restarts.
  */
final class MemoryUtxoStore[F[_]: Sync] private (state: Ref[F, MemoryUtxoStore.Contents])
    extends UtxoStore[F]:
  import MemoryUtxoStore.Contents
  private val F = Sync[F]

  def read(keys: Iterable[TxIn])(using cats.mtl.Raise[F, StorageError]): F[Map[TxIn, TxOut]] =
    state.get.map(c => keys.iterator.flatMap(k => c.entries.get(k).map(k -> _)).toMap)

  def write(changes: Iterable[(TxIn, Option[TxOut])], stamp: Long)(using
      Raise[F, StorageError]
  ): F[Unit] =
    state.update { c =>
      val next = changes.foldLeft(c.entries) {
        case (m, (in, Some(out))) => m.updated(in, out.copy(raw = out.raw.compact))
        case (m, (in, None))      => m - in
      }
      Contents(next, math.max(c.stamp, stamp))
    }

  def flushed(using Raise[F, StorageError]): F[Long] = state.get.map(_.stamp)
  def stamp(using Raise[F, StorageError]): F[Long] = flushed
  def readView: Resource[F, Either[StorageError, UtxoPinnedReadView[F]]] =
    Resource.eval(state.get).map { captured =>
      Right(new UtxoPinnedReadView[F]:
        val stamp = captured.stamp
        def read(keys: Iterable[TxIn]) =
          F.pure(Right(keys.iterator.flatMap(k => captured.entries.get(k).map(k -> _)).toMap))
        def all = F.pure(Right(captured.entries))
        def select(keep: TxOut => Boolean) =
          F.pure(Right(captured.entries.filter((_, out) => keep(out))))
        def selectAddresses(addresses: Set[Bytes]) =
          select(out => addresses(out.address.raw)))
    }
  def all(using cats.mtl.Raise[F, StorageError]): F[Map[TxIn, TxOut]] = state.get.map(_.entries)
  def select(keep: TxOut => Boolean)(using cats.mtl.Raise[F, StorageError]): F[Map[TxIn, TxOut]] =
    state.get.map(_.entries.filter((_, out) => keep(out)))
  def selectAddresses(addresses: Set[Bytes])(using
      cats.mtl.Raise[F, StorageError]
  ): F[Map[TxIn, TxOut]] =
    select(out => addresses(out.address.raw))
  def scan[A](zero: A)(step: (A, TxIn, TxOut) => A)(using cats.mtl.Raise[F, StorageError]): F[A] =
    state.get.map(_.entries.foldLeft(zero) { case (acc, (k, v)) => step(acc, k, v) })
  def entries(using cats.mtl.Raise[F, StorageError]): Stream[F, (TxIn, TxOut)] =
    Stream
      .eval(state.get)
      .flatMap(c =>
        Stream.emits(c.entries.toVector.sortBy { (in, _) =>
          (in.id, in.index)
        })
      )
  def size(using cats.mtl.Raise[F, StorageError]): F[Long] = state.get.map(_.entries.size.toLong)
  def verifyCheckpoint(dir: Path)(using Raise[F, StorageError]): F[Either[StorageError, Unit]] =
    F.pure(Right(()))
  def reset(using cats.mtl.Raise[F, StorageError]): F[Unit] = state.set(Contents(Map.empty, -1))
  override def backend: Option[UtxoStore.Backend] = Some(UtxoStore.Backend.Memory)
  def memory(using cats.mtl.Raise[F, StorageError]): F[Map[String, Long]] = F.pure(Map.empty)

  private def guard[A](what: String)(fa: => A)(using Raise[F, StorageError]): F[A] =
    F.blocking(fa).attempt.flatMap {
      case Right(a) => F.pure(a)
      case Left(e)  => StorageError.Io(what, e).raise[F, A]
    }

  /** Written through [[AtomicFile.replaceStreaming]] (a temporary file, fsync, rename and fsync of
    * the directory), so `utxo.bin` is durable before [[UtxoBacking.checkpoint]] digests it and the
    * snapshot that binds it is written. That caller gives each anchor a fresh directory; a torn
    * file would be refused by the digest at admission ([[CheckpointDigest]]), and its snapshot with
    * it. The reference writes its in-memory tables without an fsync (ouroboros-consensus 82ecba32
    * `Storage/LedgerDB/V2/InMemory.hs` 216-224); forcing them is an owner-approved deviation,
    * recorded in #474 (2026-10-27).
    */
  def checkpoint(dir: Path)(using Raise[F, StorageError]): F[Unit] =
    state.get.flatMap { c =>
      guard(dir.toString)(java.nio.file.Files.createDirectories(dir.toNioPath)) *>
        AtomicFile.replaceStreaming[F](dir / "utxo.bin") { os =>
          F.blocking {
            val out = Out(os)
            import NodeCodecs.given
            Codec[Map[TxIn, TxOut]].write(out, c.entries)
            out.fixed64(c.stamp)
            out.flush()
          }
        }
    }

  def restore(dir: Path)(using cats.mtl.Raise[F, StorageError]): F[Boolean] =
    val file = dir.toNioPath.resolve("utxo.bin")
    F.blocking(java.nio.file.Files.exists(file)).flatMap {
      case false => F.pure(false)
      case true =>
        val input = Resource.fromAutoCloseable(
          F.blocking(new java.io.BufferedInputStream(java.nio.file.Files.newInputStream(file)))
        )
        AtomicFile
          .guarding(file.toString)(input.use { is =>
            F.blocking {
              val in = In(is, java.nio.file.Files.size(file))
              import NodeCodecs.given
              for
                entries <- Codec[Map[TxIn, TxOut]].read(in)
                stamp <- in.fixed64()
              yield Contents(entries, stamp)
            }
          })
          .flatMap(
            _.leftMap(e => StorageError.Corrupt(file.toString, e))
              .fold(_.raise[F, Boolean], c => state.set(c).as(true))
          )
    }

object MemoryUtxoStore:
  final case class Contents(entries: Map[TxIn, TxOut], stamp: Long)

  def apply[F[_]: Sync]: F[MemoryUtxoStore[F]] =
    Ref.of[F, Contents](Contents(Map.empty, -1)).map(new MemoryUtxoStore[F](_))
