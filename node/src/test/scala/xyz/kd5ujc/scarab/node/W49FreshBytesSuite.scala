// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node

import cats.effect.{IO, Ref}
import cats.syntax.all.*
import java.time.Instant
import scala.concurrent.duration.*
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.ledger.{EpochGeometry, TestGeometry}
import xyz.kd5ujc.scarab.network.{FailsOnUncaught, W49ObservationTimes}
import xyz.kd5ujc.scarab.protocol.{EbHash, EbPoint, ReferenceBuild}
import xyz.kd5ujc.scarab.protocol.LeiosWord.Word64

/** Test.Consensus.Leios.FreshBytes and Test.Consensus.Cardano.FreshMax, d6856cd1. The native
  * vectors are emitted by scripts/oracle/network-mux/w49-egress/fresh.py.
  */
class W49FreshBytesSuite extends FailsOnUncaught:
  private val geometry = EpochGeometry(
    Instant.EPOCH,
    1000,
    TestGeometry.slots(100),
    TestGeometry.k(5),
    TestGeometry.f("0.5")
  )

  test("only newly adopted slots at most twenty seconds old add bytes across rolls and restarts") {
    W49ObservationTimes.replay(Vector(22.seconds, 47.seconds)) { at =>
      def header(n: Int) =
        FetchTesting.header(n).copy(blockSizeHint = FetchTesting.sizeHint(n * 10))
      for
        cfg <- Ref.of[IO, BigInt](5)
        enabled <- W49FreshBytes
          .create[IO](ReferenceBuild.Egress.W49, Some(1), Instant.EPOCH, cfg.get)
        meter = enabled.getOrElse(fail("missing W49 meter"))
        _ <- at(22.seconds)
        _ <- meter.adopted(Vector(header(1), header(2), header(3)), geometry)
        atBoundary <- meter.read
        _ <- meter.adopted(
          Vector(header(3).copy(blockSizeHint = FetchTesting.sizeHint(900))),
          geometry
        )
        afterFork <- meter.read
        _ <- meter.adopted(Vector.empty, geometry)
        afterEmpty <- meter.read
        _ <- meter.adopted(Vector(header(2), header(3), header(4)), geometry)
        afterExtension <- meter.read
        _ <- at(47.seconds)
        _ <- meter.adopted(Vector(header(6)), geometry)
        _ <- cfg.set(37)
        end <- meter.read
        ordinary <- W49FreshBytes
          .create[IO](ReferenceBuild.Egress.Ordinary, None, Instant.EPOCH, cfg.get)
      yield
        assertEquals(
          Vector(atBoundary, afterFork, afterEmpty, afterExtension, end).map(_.fresh),
          Vector[BigInt](50, 50, 50, 90, 90)
        )
        assertEquals((atBoundary.maximum, end.maximum), (BigInt(5), BigInt(37)))
        assert(ordinary.isEmpty)
    }
  }

  test(
    "an acquired body credits its closure once per point, including forge, onset, seed and pruning"
  ) {
    W49ObservationTimes.replay(Vector(22.seconds, 22.seconds + 1.millisecond)) { at =>
      val hash = EbHash.fromBytes(Bytes(Vector.fill(32)(7.toByte)))
      def p(n: Int) = EbPoint(Word64.clamped(n), hash)
      import W49FreshBytes.Source.*
      for
        meter <- W49FreshBytes
          .create[IO](ReferenceBuild.Egress.W49, None, Instant.EPOCH, IO.pure(90112))
          .map(_.getOrElse(fail("missing W49 meter")))
        _ <- meter.seeded(Vector(p(1)))
        _ <- meter.acquired(p(1), Forged, 1000)
        _ <- meter.announced(p(2), 2.seconds)
        _ <- at(22.seconds)
        _ <- meter.acquired(p(2), Fetched, 33)
        _ <- meter.acquired(p(2), Forged, 33)
        _ <- meter.announced(p(3), 2.seconds)
        _ <- at(22.seconds + 1.millisecond)
        _ <- meter.acquired(p(3), Fetched, 5000)
        _ <- meter.acquired(p(4), Fetched, 5000)
        _ <- meter.announced(p(4), 4.seconds)
        _ <- meter.acquired(p(4), Fetched, 5000)
        _ <- meter.acquired(p(5), Forged, 100)
        _ <- meter.pruned(5)
        _ <- meter.acquired(p(1), Forged, 1000)
        reading <- meter.read
      yield assertEquals(reading.fresh, BigInt(133))
    }
  }

  test("each origin agrees with the native closure-credit vector including a future onset") {
    W49ObservationTimes.replay(Vector(22.seconds)) { at =>
      val hash = EbHash.fromBytes(Bytes(Vector.fill(32)(3.toByte)))
      val sources = Vector(
        (W49FreshBytes.Source.Forged, None),
        (W49FreshBytes.Source.Fetched, None),
        (W49FreshBytes.Source.Fetched, Some(2.seconds)),
        (W49FreshBytes.Source.Fetched, Some(2.seconds - 1.nanosecond)),
        (W49FreshBytes.Source.Fetched, Some(23.seconds))
      )
      for
        _ <- at(22.seconds)
        readings <- sources.zipWithIndex.traverse { case ((source, onset), i) =>
          val point = EbPoint(Word64.clamped(i), hash)
          for
            on <- W49FreshBytes
              .create[IO](ReferenceBuild.Egress.W49, None, Instant.EPOCH, IO.pure(90112))
            meter = on.getOrElse(fail("missing W49 meter"))
            _ <- onset.fold(IO.unit)(t => meter.announced(point, t))
            _ <- meter.acquired(point, source, 33)
            reading <- meter.read
          yield reading.fresh
        }
      yield assertEquals(readings, Vector[BigInt](33, 0, 33, 0, 33))
    }
  }
