// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node.tools

import cats.effect.{ExitCode, IO, IOApp}
import cats.syntax.all.*
import io.circe.Json
import java.nio.file.{Files, Path}
import java.util.Arrays
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.protocol.StateLayout
import xyz.kd5ujc.scarab.storage.haskell.state.HaskellLedgerFile

/** Hand-run: reads each reference `state` file given in the Leios build's layout, writes it again
  * and compares the bytes, as the layout suites do on their fixtures. One JSON line per file:
  * whether it was read (or the decode error), its era, and whether the bytes written are the bytes
  * read. Exits non-zero when any file is not read or not written back byte for byte. Used to check
  * the layout against state files a reference node of the Leios build wrote (#1573):
  * `... LeiosStateRoundTripMain <ledger>/<slot>/state ...`.
  */
object LeiosStateRoundTripMain extends IOApp:
  def run(args: List[String]): IO[ExitCode] =
    args.traverse(one).map(ok => if ok.forall(identity) then ExitCode.Success else ExitCode.Error)

  private def one(path: String): IO[Boolean] =
    IO.blocking(Bytes.wrap(Files.readAllBytes(Path.of(path)))).flatMap { bytes =>
      val (ok, line) = HaskellLedgerFile.decode(bytes, StateLayout.Leios) match
        case Left(e) =>
          (
            false,
            Json.obj(
              "file" -> Json.fromString(path),
              "read" -> Json.False,
              "error" -> Json.fromString(e.render)
            )
          )
        case Right(file) =>
          HaskellLedgerFile.encode(file, StateLayout.Leios) match
            case Left(e) =>
              (
                false,
                Json.obj(
                  "file" -> Json.fromString(path),
                  "read" -> Json.True,
                  "era" -> Json.fromString(file.era.toString),
                  "written" -> Json.False,
                  "error" -> Json.fromString(e.toString)
                )
              )
            case Right(out) =>
              val same = Arrays.equals(out.toArray, bytes.toArray)
              (
                same,
                Json.obj(
                  "file" -> Json.fromString(path),
                  "read" -> Json.True,
                  "era" -> Json.fromString(file.era.toString),
                  "sameBytes" -> Json.fromBoolean(same),
                  "bytes" -> Json.fromInt(bytes.size),
                  "written" -> Json.fromInt(out.size)
                )
              )
      IO.println(line.noSpaces).as(ok)
    }
