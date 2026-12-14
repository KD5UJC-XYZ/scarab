// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node

import cats.effect.{IO, Ref}
import cats.syntax.all.*
import java.time.Instant
import scala.concurrent.duration.*
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.consensus.leios.{AcquiredFrom, BytesSize, LeiosAcquisition}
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

  test("a body acquired credits its closure, and its closure acquired later nothing more") {
    W49ObservationTimes.replay(Vector(22.seconds, 22.seconds + 1.millisecond)) { at =>
      val hash = EbHash.fromBytes(Bytes(Vector.fill(32)(7.toByte)))
      def acquired(n: Int, closure: Int, from: AcquiredFrom) =
        val point = EbPoint(Word64.clamped(n), hash)
        Vector(
          LeiosAcquisition.Eb(point, BytesSize.wrap(9), closure, from),
          LeiosAcquisition.EbTxs(point)
        )
      for
        meter <- W49FreshBytes
          .create[IO](ReferenceBuild.Egress.W49, None, Instant.EPOCH, IO.pure(90112))
          .map(_.getOrElse(fail("missing W49 meter")))
        _ <- at(22.seconds)
        // the same hash at two points is two endorser blocks
        _ <- acquired(2, 33, AcquiredFrom.Fetched(Some(2.seconds))).traverse_(meter.acquired)
        _ <- acquired(3, 40, AcquiredFrom.Fetched(Some(2.seconds))).traverse_(meter.acquired)
        _ <- at(22.seconds + 1.millisecond)
        _ <- acquired(4, 5000, AcquiredFrom.Fetched(Some(2.seconds))).traverse_(meter.acquired)
        _ <- acquired(5, 100, AcquiredFrom.Forged).traverse_(meter.acquired)
        reading <- meter.read
      yield assertEquals(reading.fresh, BigInt(173))
    }
  }

  test("each origin agrees with the native closure-credit vector including a future onset") {
    W49ObservationTimes.replay(Vector(22.seconds)) { at =>
      val hash = EbHash.fromBytes(Bytes(Vector.fill(32)(3.toByte)))
      val sources = Vector(
        AcquiredFrom.Forged,
        AcquiredFrom.Fetched(None),
        AcquiredFrom.Fetched(Some(2.seconds)),
        AcquiredFrom.Fetched(Some(2.seconds - 1.nanosecond)),
        AcquiredFrom.Fetched(Some(23.seconds))
      )
      for
        _ <- at(22.seconds)
        readings <- sources.zipWithIndex.traverse { case (from, i) =>
          val point = EbPoint(Word64.clamped(i), hash)
          for
            on <- W49FreshBytes
              .create[IO](ReferenceBuild.Egress.W49, None, Instant.EPOCH, IO.pure(90112))
            meter = on.getOrElse(fail("missing W49 meter"))
            _ <- meter.acquired(LeiosAcquisition.Eb(point, BytesSize.wrap(9), 33, from))
            reading <- meter.read
          yield reading.fresh
        }
      yield assertEquals(readings, Vector[BigInt](33, 0, 33, 0, 33))
    }
  }
