// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node

import cats.Applicative
import cats.effect.{IO, Ref}
import cats.mtl.{Handle, Tell}
import munit.CatsEffectSuite
import xyz.kd5ujc.scarab.ledger.{NativeLibraryError, NativeLibraryProblem, NodeError}
import xyz.kd5ujc.scarab.node.log.{EventKind, Line, Log}
import xyz.kd5ujc.scarab.plutus.PlutusVm
import xyz.kd5ujc.scarab.plutus.scalus.{NativeCryptoProblem, ScalusNativeCrypto}

/** Fresh-JVM isolation suite started with a synthetic shadowing `libscalus_crypto` on
  * `java.library.path` (`build.sbt`). Proves Option 2b (ADR 0020 amendment of 2026-12-14):
  *   - `--plutus-vm scarab` still starts cleanly without touching `libscalus_crypto`;
  *   - `--plutus-vm scalus` refuses cleanly with a typed
  *     `NativeLibraryError(NativeLibraryProblem.PlutusCrypto(NativeCryptoProblem.Shadowed(...)))`.
  */
final class NodeScalusCryptoShadowedSuite extends CatsEffectSuite:
  private def capture(vm: PlutusVm): IO[(Either[NodeError, Unit], Vector[Line])] =
    Ref.of[IO, Vector[Line]](Vector.empty).flatMap { lines =>
      given Log[IO] = new Tell[IO, Line]:
        def functor = Applicative[IO]
        def tell(line: Line) = lines.update(_ :+ line)
      val outcome = Handle
        .allow[NodeError](Main.nativeLibrary(vm).map(Right(_)))
        .rescue(err => IO.pure(Left(err)))
      outcome.flatMap(res => lines.get.map(res -> _))
    }

  test("shadowed libscalus_crypto does not affect scarab start-up and is refused by scalus") {
    for
      (scarabRes, scarabLines) <- capture(PlutusVm.Scarab)
      _ = assertEquals(scarabRes, Right(()))
      _ = assertEquals(scarabLines.map(_.kind), Vector(EventKind.Blst))
      _ = assert(!ScalusNativeCrypto.available)

      (scalusRes, scalusLines) <- capture(PlutusVm.Scalus)
      _ = assertEquals(scalusLines.map(_.kind), Vector(EventKind.Blst))
      _ = assert(!ScalusNativeCrypto.available)
      _ = scalusRes match
        case Left(
              NativeLibraryError(NativeLibraryProblem.PlutusCrypto(_: NativeCryptoProblem.Shadowed))
            ) =>
          ()
        case other =>
          fail(s"expected NativeLibraryError(PlutusCrypto(Shadowed)), got $other")
    yield ()
  }
