// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node

import xyz.kd5ujc.scarab.node.log.NodeEvent
import xyz.kd5ujc.scarab.node.read.ChainRead
import xyz.kd5ujc.scarab.ledger.{Header, StorageError}
import xyz.kd5ujc.scarab.protocol.Era
import cats.effect.{Clock, Sync}
import cats.mtl.{Handle, Raise}
import cats.syntax.all.*
import io.circe.Json
import io.circe.syntax.*
import java.io.IOException
import java.math.BigInteger
import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path, StandardCopyOption}
import java.security.MessageDigest
import scala.annotation.tailrec
import xyz.kd5ujc.scarab.ledger.{Utxo, TxIn, TxOut}
import xyz.kd5ujc.scarab.ledger.state.{MirrorError, WithOrigin}
import xyz.kd5ujc.scarab.storage.{FileNumber, UtxoStore}

/** Ledger-state digests for the db-analyser comparison (`follow --dump-state <dir>`, roadmap K1).
  *
  * The `/state` projection ([[Projection]]) is too large to write at every epoch boundary of a long
  * chain, so each object with more than [[Threshold]] fields is replaced by a digest of its
  * entries: the entry count, the sum modulo 2^256 of the SHA-256 of each entry's canonical text,
  * and the same sum per bucket of the first nibble of the SHA-256 of the key (to narrow a
  * difference down). The sum does not depend on the order, so the UTxO set is hashed as it streams
  * out of the store. The Python side (`scripts/oracle/digest.py`) computes the same digests from
  * the reference node's ledger state, so both must keep the exact definitions below:
  *
  *   - canonical text of a value: compact JSON, object keys sorted by code point, no whitespace;
  *   - entry text: key, a NUL character, canonical text of the value, in UTF-8.
  */
object StateDump:
  /** Objects with more fields than this are digested. */
  val Threshold = 64
  // Format tag written into the dump files (the digest definition above is unchanged; dumps written
  // before the rename say `csl-state-digest-1` and are the same format).
  val Format = "scarab-state-digest-1"

  /** Canonical text of a JSON value (numbers are integers here: ledger quantities). The walk keeps
    * what is still to write on a list, so a deeply nested value does not use the thread's stack.
    */
  def canon(j: Json): String =
    enum Piece:
      case Text(text: String)
      case Value(value: Json)
    // the items of a container, a comma between each two
    def separated(items: List[List[Piece]]): List[Piece] =
      items.zipWithIndex.flatMap((pieces, i) =>
        if i == 0 then pieces else Piece.Text(",") :: pieces
      )
    def opened(x: Json): List[Piece] = x.fold(
      List(Piece.Text("null")),
      b => List(Piece.Text(b.toString)),
      n => List(Piece.Text(n.toString)),
      s => List(Piece.Text(Json.fromString(s).noSpaces)),
      a =>
        (Piece.Text("[") :: separated(a.toList.map(e => List(Piece.Value(e))))) :+ Piece.Text("]"),
      o =>
        val fields = o.toList
          .sortBy(_._1)
          .map((k, v) => List(Piece.Text(Json.fromString(k).noSpaces + ":"), Piece.Value(v)))
        (Piece.Text("{") :: separated(fields)) :+ Piece.Text("}")
    )
    // the text written so far, newest first
    @tailrec def go(todo: List[Piece], out: List[String]): String = todo match
      case Nil                      => out.reverse.mkString
      case Piece.Text(text) :: rest => go(rest, text :: out)
      case Piece.Value(x) :: rest   => go(opened(x) ::: rest, out)
    go(List(Piece.Value(j)), Nil)

  /** The digest of a map, accumulated entry by entry: how many entries and the sum of their hashes
    * modulo 2^256, in all and in 16 buckets by the first byte of the hash of the key.
    */
  final case class Digest(count: Long, sum: BigInteger, buckets: Vector[(Long, BigInteger)]):
    def add(key: String, canonValue: String): Digest =
      val sha = Digest.sha.get()
      val k = key.getBytes(StandardCharsets.UTF_8)
      val bucket = sha.digest(k)(0) & 0x0f
      sha.update(k)
      sha.update(0.toByte)
      val h = new BigInteger(1, sha.digest(canonValue.getBytes(StandardCharsets.UTF_8)))
      val (n, total) = buckets.lift(bucket).getOrElse((0L, BigInteger.ZERO))
      Digest(
        count + 1,
        sum.add(h).mod(Digest.Modulus),
        buckets.updated(bucket, (n + 1, total.add(h).mod(Digest.Modulus)))
      )

    def json: Json = Json.obj(
      "count" -> count.asJson,
      "digest" -> Digest.hex(sum).asJson,
      "buckets" -> buckets.map((n, total) => s"$n:${Digest.hex(total)}").asJson
    )

  object Digest:
    val empty: Digest = Digest(0L, BigInteger.ZERO, Vector.fill(16)((0L, BigInteger.ZERO)))
    private val Modulus = BigInteger.ONE.shiftLeft(256)
    // one SHA-256 instance a thread: a dump adds millions of entries
    private val sha = ThreadLocal.withInitial(() => MessageDigest.getInstance("SHA-256"))
    private def hex(b: BigInteger): String = String.format("%064x", b)

  /** Every object with more than [[Threshold]] fields replaced by its digest. */
  def reduce(j: Json): Json =
    j.fold(
      j,
      _ => j,
      _ => j,
      _ => j,
      a => Json.fromValues(a.map(reduce)),
      o =>
        if o.size > Threshold then
          o.toIterable.foldLeft(Digest.empty)((d, entry) => d.add(entry._1, canon(entry._2))).json
        else Json.fromFields(o.toIterable.map((k, v) => k -> reduce(v)))
    )

  /** Digest of the whole UTxO set: the store's entries the state's diff does not decide, then the
    * diff's live entries.
    */
  def utxoDigest[F[_]: Sync](store: Option[UtxoStore[F]], utxo: Utxo)(using
      cats.mtl.Raise[F, xyz.kd5ujc.scarab.ledger.StorageError]
  ): F[Json] =
    def add(d: Digest, in: TxIn, out: TxOut): Digest =
      d.add(in.render, canon(Projection.txOut(out)))
    val stored = store.fold(Sync[F].pure(Digest.empty))(
      _.scan(Digest.empty)((d, in, out) => if utxo.diff.contains(in) then d else add(d, in, out))
    )
    stored.map(d =>
      utxo.diff.foldLeft(d) { case (acc, (in, c)) => c.out.fold(acc)(add(acc, in, _)) }.json
    )

  /** Like [[utxoDigest]], capturing non-fatal diagnostic failures inside the `scan` callback as
    * values so a backing store's exception boundary (such as RocksDB's `guardE`) only reports real
    * database `StorageError` s and never misclassifies a dumper defect as one.
    */
  private def utxoDigestChecked[F[_]: Sync](store: Option[UtxoStore[F]], utxo: Utxo)(using
      Raise[F, StorageError]
  ): F[Either[Throwable, Json]] =
    def add(d: Digest, in: TxIn, out: TxOut): Either[Throwable, Digest] =
      Either.catchNonFatal(d.add(in.render, canon(Projection.txOut(out))))
    val empty: Either[Throwable, Digest] = Right(Digest.empty)
    val stored = store.fold(Sync[F].pure(empty))(
      _.scan(empty)((acc, in, out) =>
        acc.flatMap(d => if utxo.diff.contains(in) then Right(d) else add(d, in, out))
      )
    )
    stored.map(
      _.flatMap(d =>
        utxo.diff
          .foldLeft(Right(d): Either[Throwable, Digest]) { case (acc, (in, c)) =>
            acc.flatMap(cur => c.out.fold(Right(cur): Either[Throwable, Digest])(add(cur, in, _)))
          }
          .map(_.json)
      )
    )

  /** When to write a digest. */
  enum Targets:
    /** At the first block of every `every` -th epoch (counted by epoch number): a block that takes
      * a Shelley-based state into a later epoch. The block that ends Byron is not one; the state it
      * is applied to is Byron's.
      */
    case EpochBoundaries(every: Long)

    /** At the first block with a slot at or after each listed slot (what `db-analyser
      * --store-ledger` stores): a Shelley-based block whose slot is at or after the target, applied
      * to a state whose tip is before it. A target met by a Byron block gets no digest.
      */
    case Slots(slots: List[BigInt])

  object Targets:
    def parse(text: String): Option[Targets] =
      if text == "epoch-boundaries" then Some(EpochBoundaries(1))
      else if text.startsWith("epoch-boundaries/") then
        text.drop("epoch-boundaries/".length).toLongOption.filter(_ > 0).map(EpochBoundaries(_))
      else
        val parts = text.split(',').toList.map(_.trim)
        val slots = parts.flatMap(p => scala.util.Try(BigInt(p)).toOption)
        if parts.nonEmpty && slots.sizeIs == parts.size then Some(Slots(slots.sorted)) else None

  /** Why a ledger-state digest was not written (`--dump-state`): its file could not be written
    * (`Write`), or the dumper failed otherwise (`Dumper`, a defect of this diagnostic). None
    * changes a block's verdict or adoption.
    */
  enum Failure:
    case Write(file: Path, cause: IOException)
    case Dumper(cause: Throwable)

  private enum Outcome:
    case Exists
    case Refused(error: MirrorError)
    case Written(millis: Long)
    case Failed(failure: Failure)

  /** The hook the follower runs after each block. */
  final class Dumper[F[_]: Sync, S] private (
      dir: Path,
      targets: Targets,
      store: Option[UtxoStore[F]],
      emit: NodeEvent => F[Unit],
      full: Boolean
  )(using read: ChainRead[S]):
    /** After the block of `header` took `before` to `s`. An epoch boundary or a slot target is
      * decided from the two states, so a block that replaces a rolled-back block that was due is
      * due as well, and the first block after a restart is due only for what it crosses.
      */
    def afterBlock(header: Header, before: S, s: S)(using
        Raise[F, StorageError]
    ): F[Unit] = header match
      case h: Header.Shelley =>
        val epoch = s.ledgerEpoch
        val due = targets match
          case Targets.EpochBoundaries(every) =>
            every > 0 && before.era != Era.Byron && before.ledgerEpoch < epoch &&
            epoch % every == 0
          case Targets.Slots(slots) =>
            val after: BigInt => Boolean = before.tipSlot match
              case WithOrigin.Origin  => _ => true
              case WithOrigin.At(tip) => _ > tip.toBigInt
            slots.exists(t => after(t) && t <= h.slot)
        write(h, epoch, s).whenA(due)
      case _ => Sync[F].unit

    private def write(h: Header.Shelley, epoch: BigInt, s: S)(using
        storage: Raise[F, StorageError]
    ): F[Unit] =
      // Keep `StorageError` from reading the backing UTxO store distinct from diagnostic dump
      // failures: a backing-store error is raised to stop the node, while a write or dumper
      // failure is logged and dropped so `--dump-state` never stalls block adoption (#1158).
      Sync[F]
        .defer(
          Handle
            .allow[StorageError]((scope: Handle[F, StorageError]) ?=>
              perform(h, s)(using scope).map(Right(_): Either[StorageError, Outcome])
            )
            .rescue(error => Sync[F].pure(Left(error): Either[StorageError, Outcome]))
        )
        .attempt
        .flatMap {
          case Right(Left(error))           => storage.raise(error)
          case Right(Right(Outcome.Exists)) => Sync[F].unit
          case Right(Right(Outcome.Refused(refused))) =>
            emit(NodeEvent.StateDumpRefused(h.slot, h.hash, epoch, refused.show))
          case Right(Right(Outcome.Written(millis))) =>
            emit(NodeEvent.StateDumped(h.slot, h.hash, epoch, millis))
          case Right(Right(Outcome.Failed(failure))) =>
            emit(NodeEvent.StateDumpNotWritten(h.slot, h.hash, epoch, failure))
          case Left(cause) =>
            emit(NodeEvent.StateDumpNotWritten(h.slot, h.hash, epoch, Failure.Dumper(cause)))
        }

    private def perform(h: Header.Shelley, s: S)(using
        Raise[F, StorageError]
    ): F[Outcome] =
      val base = s"${FileNumber.padded(h.slot.toLong, 12)}-${h.hash.hex}"
      val file = dir.resolve(s"$base.json")
      val fullFile = dir.resolve(s"$base.full")
      Sync[F]
        .blocking((Files.isRegularFile(file), !full || Files.isRegularFile(fullFile)))
        .flatMap {
          case (true, true) => Sync[F].pure(Outcome.Exists)
          case (jsonDone, fullDone) =>
            for
              started <- Clock[F].monotonic
              digestResult <-
                if jsonDone then Sync[F].pure(Right(()): Either[Outcome, Unit])
                else writeDigest(h, s, file)
              outcome <- digestResult match
                case Left(stopped) => Sync[F].pure(stopped)
                case Right(()) =>
                  if fullDone then
                    Clock[F].monotonic
                      .map(ended => Outcome.Written((ended - started).toMillis))
                  else
                    writeFull(h, s, fullFile).flatMap {
                      case Left(failure) => Sync[F].pure(Outcome.Failed(failure))
                      case Right(()) =>
                        Clock[F].monotonic
                          .map(ended => Outcome.Written((ended - started).toMillis))
                    }
            yield outcome
        }

    private def writeDigest(h: Header.Shelley, s: S, file: Path)(using
        Raise[F, StorageError]
    ): F[Either[Outcome, Unit]] =
      utxoDigestChecked(store, s.utxo).flatMap {
        case Left(cause) => Sync[F].pure(Left(Outcome.Failed(Failure.Dumper(cause))))
        case Right(utxo) =>
          Sync[F].delay(Projection.node(h.point, s, Utxo.empty)).flatMap {
            case Left(refused) => Sync[F].pure(Left(Outcome.Refused(refused)))
            case Right(projection) =>
              for
                body <- Sync[F].delay(
                  reduce(projection)
                    .deepMerge(Json.obj("utxo" -> utxo, "format" -> Format.asJson))
                )
                written <- writeAtomic(file, body.noSpaces)
              yield written.leftMap(Outcome.Failed(_))
          }
      }

    private def writeAtomic(target: Path, text: String): F[Either[Failure, Unit]] =
      Sync[F].blocking {
        Either
          .catchOnly[IOException] {
            Files.createDirectories(dir)
            Files.createTempFile(dir, s".${target.getFileName.toString}.", ".tmp")
          }
          .flatMap { tmp =>
            Either.catchOnly[IOException] {
              Files.writeString(tmp, text)
              Files.move(tmp, target, StandardCopyOption.ATOMIC_MOVE)
            } match
              case Right(_) => Right(())
              case Left(cause) =>
                Either.catchNonFatal(Files.deleteIfExists(tmp)).fold(_ => (), _ => ())
                Left(cause)
          }
          .leftMap(Failure.Write(target, _))
      }

    // drill-down: the whole projection, UTxO included (small states only)
    private def writeFull(h: Header.Shelley, s: S, fullFile: Path)(using
        Raise[F, StorageError]
    ): F[Either[Failure, Unit]] =
      for
        all <- store.fold(Sync[F].pure(s.utxo))(st =>
          UtxoStore.materialize(st, s.utxo).map(Utxo.fromMap)
        )
        projected <- Sync[F].delay(Projection.node(h.point, s, all))
        result <- projected match
          case Left(_)      => Sync[F].pure(Right(()))
          case Right(whole) => writeAtomic(fullFile, whole.noSpaces)
      yield result

  object Dumper:
    def create[F[_]: Sync, S: ChainRead](
        dir: Path,
        targets: Targets,
        store: Option[UtxoStore[F]],
        emit: NodeEvent => F[Unit],
        full: Boolean = false
    ): F[Dumper[F, S]] =
      Sync[F].pure(new Dumper[F, S](dir, targets, store, emit, full))
