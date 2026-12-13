// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node.tools

import cats.effect.{ExitCode, IO, IOApp}
import cats.mtl.Handle
import cats.syntax.all.*
import fs2.io.file.Path
import io.circe.Json
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.protocol.LeiosWord.Word64
import xyz.kd5ujc.scarab.protocol.{EbHash, EbPoint}
import xyz.kd5ujc.scarab.storage.{LeiosStore, LeiosStoreError, LeiosStoreLocks, RocksLeiosStore}

/** Development tool, not part of the node: `xyz.kd5ujc.scarab.node.tools.LeiosStoreCheckMain`.
  *
  * `--db <dir> --points <slot>:<hex>[,<slot>:<hex>...]`: opens the endorser-block store of a
  * stopped node's database directory (`<dir>/leios`, as `follow --db` keeps it under the Leios
  * build) and prints, for each endorser block's point, its announcing block's slot and its hash,
  * one JSON line: whether the store holds its body (`lookupEbBody`), and the number of transactions
  * of its closure when the closure is complete (`lookupEbClosure`), else null.
  * `devnet.py leios-traffic --follow` asks it for the endorser blocks the reference chain
  * announces, to judge that the node fetched each certified one's closure into its own store (#73).
  */
object LeiosStoreCheckMain extends IOApp:
  private val Usage =
    "usage: LeiosStoreCheckMain --db <dir> --points <slot>:<hex>[,<slot>:<hex>...]"

  private enum Problem:
    case Arguments
    case Point(text: String)
    case Hash(text: String, cause: Bytes.HexError)
    case Store(cause: LeiosStoreError)
    def message: String = this match
      case Arguments         => Usage
      case Point(text)       => s"not a slot and an endorser-block hash: $text"
      case Hash(text, cause) => s"not an endorser-block hash: $text (${cause.message})"
      case Store(cause)      => cause.message

  private def point(text: String): Either[Problem, EbPoint] =
    // the limit keeps trailing empty fields, so that a colon too many is refused
    text.split(":", -1) match
      case Array(slot, hash) =>
        (
          Option
            .when(slot.nonEmpty && slot.forall(c => c >= '0' && c <= '9'))(BigInt(slot))
            .flatMap(Word64.from(_).toOption)
            .toRight(Problem.Point(text)),
          Bytes.fromHex(hash).bimap(Problem.Hash(hash, _), EbHash.fromBytes)
        ).mapN(EbPoint(_, _))
      case _ => Left(Problem.Point(text))

  private def parse(args: List[String]): Either[Problem, (Path, List[EbPoint])] =
    args match
      case "--db" :: db :: "--points" :: points :: Nil =>
        points.split(',').toList.filter(_.nonEmpty).traverse(point).map(Path(db) -> _)
      case _ => Left(Problem.Arguments)

  private def line(store: LeiosStore[IO], point: EbPoint)(using
      cats.mtl.Raise[IO, LeiosStoreError]
  ): IO[Json] =
    (store.lookupEbBody(point), store.lookupEbClosure(point)).mapN((body, closure) =>
      Json.obj(
        "slot" -> Json.fromBigInt(point.slot.toBigInt),
        "hash" -> Json.fromString(point.hash.bytes.hex),
        "body" -> Json.fromBoolean(body.isDefined),
        "closureTxs" -> closure.fold(Json.Null)(txs => Json.fromInt(txs.size))
      )
    )

  def run(args: List[String]): IO[ExitCode] =
    parse(args) match
      case Left(problem) => IO.println(problem.message).as(ExitCode(2))
      case Right((db, points)) =>
        Handle
          .allow[LeiosStoreError](
            LeiosStoreLocks
              .make[IO]
              .flatMap(locks =>
                RocksLeiosStore
                  .resource[IO](db / "leios", locks)
                  .use(store =>
                    points.traverse_(p => line(store, p).flatMap(j => IO.println(j.noSpaces)))
                  )
              )
              .as(ExitCode.Success)
          )
          .rescue(e =>
            IO.println(Json.obj("error" -> Json.fromString(Problem.Store(e).message)).noSpaces)
              .as(ExitCode.Error)
          )
