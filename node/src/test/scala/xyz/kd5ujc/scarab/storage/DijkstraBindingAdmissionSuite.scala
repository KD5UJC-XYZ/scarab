// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.storage

import xyz.kd5ujc.scarab.protocol.ReferenceBuild
import cats.effect.IO
import cats.mtl.Handle
import cats.syntax.all.*
import fs2.io.file.Path
import java.nio.charset.StandardCharsets
import java.nio.file.Files as JFiles
import munit.CatsEffectSuite
import xyz.kd5ujc.scarab.ledger.StorageError
import xyz.kd5ujc.scarab.node.NodeSetup

import StorageTestKit.*

/** Which builds adopt the configured Dijkstra genesis into an identity that records none
  * ([[AdmittedDatabase]], #1979): 12.0, which records it in every database it makes, only into a
  * database that holds nothing else, or on the operator's confirmation.
  */
class DijkstraBindingAdmissionSuite extends CatsEffectSuite:
  private val setup = NodeSetup
    .fromConfigFile(ReferenceBuild.Default)(
      java.nio.file.Path.of("fixtures/dijkstra-devnet/genesis/config.json")
    )
    .fold(e => fail(e.message), identity)
  private val v6 = JFiles.readString(
    java.nio.file.Path.of("fixtures/network-identity-v6/network-identity"),
    StandardCharsets.UTF_8
  )

  private def attempt[A](body: Handle[IO, StorageError] ?=> IO[A]): IO[Either[StorageError, A]] =
    Handle
      .allow[StorageError](body.map(_.asRight[StorageError]))
      .rescue(e => IO.pure(e.asLeft[A]))

  private def seeded(dir: Path, text: String): IO[Unit] =
    IO.blocking(JFiles.writeString((dir / NetworkIdentityFile.FileName).toNioPath, text)).void

  private def text(dir: Path): IO[String] =
    IO.blocking(JFiles.readString((dir / NetworkIdentityFile.FileName).toNioPath))

  test("12.0 adopts no Dijkstra genesis into a database that holds data, the other builds do") {
    val none = setup.identity.copy(dijkstraGenesis = None).render
    def preflighted(dir: Path, build: ReferenceBuild, confirm: Boolean = false) =
      attempt(
        StorageTestKit.checked(
          dir,
          Some(setup.identity),
          confirmLegacy = confirm,
          referenceBuild = build
        )
      )
    List("a V9 file recording none" -> none, "a V6 file" -> v6).traverse_ { (what, recorded) =>
      tempDir.use { dir =>
        for
          _ <- seeded(dir, recorded)
          // an identity alone: no data of any build's
          alone <- preflighted(dir, ReferenceBuild.Release12_0)
          // what an interrupted write of the identity leaves
          _ <- IO.blocking(
            JFiles.write((dir / s"${NetworkIdentityFile.FileName}.tmp").toNioPath, Array[Byte](1))
          )
          interrupted <- preflighted(dir, ReferenceBuild.Release12_0)
          _ <- IO.blocking {
            JFiles.createDirectory((dir / "volatile").toNioPath)
            JFiles.write((dir / "volatile" / "00000000.log").toNioPath, Array[Byte](1, 2, 3))
          }
          results <- ReferenceBuild.values.toList.traverse(b => preflighted(dir, b).tupleLeft(b))
          confirmed <- preflighted(dir, ReferenceBuild.Release12_0, confirm = true)
          left <- text(dir)
          _ <- seeded(dir, setup.identity.render)
          bound <- preflighted(dir, ReferenceBuild.Release12_0)
        yield
          val admitted = Right(NetworkIdentityFile.Admission.Unchanged)
          assertEquals((alone, interrupted), (admitted, admitted), what)
          results.foreach {
            case (build @ ReferenceBuild.Release12_0, result) =>
              assertEquals(
                result,
                Left(StorageError.DijkstraBindingNeedsConfirmation(dir.toString, build)),
                what
              )
            case (build, result) => assertEquals(result, admitted, s"$what, ${build.name}")
          }
          assertEquals(confirmed, admitted, what)
          assertEquals(left, recorded, what)
          assertEquals(bound, admitted, what)
      }
    }
  }

  test("12.0 has recorded its Dijkstra genesis once it is admitted, the other builds have not") {
    val none = setup.identity.copy(dijkstraGenesis = None).render
    List("a V9 file recording none" -> none, "a V6 file" -> v6).traverse_ { (what, recorded) =>
      ReferenceBuild.values.toList.traverse_ { build =>
        tempDir.use { dir =>
          for
            _ <- seeded(dir, recorded)
            admitted <- attempt(
              AdmittedDatabase.admit[IO](
                dir,
                AdmittedDatabase.Request(Some(setup.identity), BigInt(0), build)
              )
            )
            left <- text(dir)
          yield
            val clue = s"$what, ${build.name}"
            assert(admitted.isRight, clue)
            assertEquals(
              left,
              if build == ReferenceBuild.Release12_0 then setup.identity.render else recorded,
              clue
            )
        }
      }
    }
  }
