// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.network

import cats.effect.{IO, Ref}
import cats.syntax.all.*
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import scala.concurrent.duration.*
import scala.util.Using
import xyz.kd5ujc.scarab.network.egress.*
import xyz.kd5ujc.scarab.protocol.Mux.Direction

/** Production bucket transitions and concurrent grants compared to unmodified network-mux 7732e7ec
  * running in IOSim. The fixture README identifies the separately extracted Cardano lane policy.
  */
class UpstreamW49EgressSuite extends FailsOnUncaught:
  private def recorded(name: String, sha256: String): Vector[Vector[String]] =
    val file = s"/upstream/w49-egress/$name"
    val input = Option(getClass.getResourceAsStream(file)).getOrElse(fail(s"missing $file"))
    val bytes = Using.resource(input)(_.readAllBytes())
    val digest =
      MessageDigest.getInstance("SHA-256").digest(bytes).map(b => f"${b & 255}%02x").mkString
    assertEquals(digest, sha256)
    new String(bytes, StandardCharsets.UTF_8).linesIterator
      .filterNot(_.startsWith("#"))
      .map(_.split("\t", -1).toVector)
      .toVector

  private lazy val rows =
    recorded("cases.tsv", "2d695cab2151d8937b6c2c45e8b0a5aa548198f3efa5e29bcb8171ef710ebf28")

  test(
    "the bucket's grant, sleep, direct charge and rate-change times match the native picoseconds"
  ):
    val cases = rows.filter(_.head == "token")
    assertEquals(cases.size, 10)
    cases.foreach { r =>
      val bucket = EgressBucket.State(r(1).toDouble, r(2).toInt, BigInt(r(3)))
      val now = BigInt(r(4))
      val request = r(5).toInt
      val time = BigInt(r(8))
      val expected = r(7) match
        case "ready"   => EgressBucket.Grant.Ready(time)
        case "waiting" => EgressBucket.Grant.NotReady(time)
        case other     => fail(s"unknown grant $other")
      assertEquals(bucket.grantAt(now, request), expected, r.toString)
      assertEquals(now + EgressBucket.picos(EgressBucket.waitFor(now, time)), BigInt(r(9)))
      assertEquals(bucket.charged(now, request).full, BigInt(r(10)))
      assertEquals(bucket.atRate(now, r(6).toDouble).full, BigInt(r(11)))
    }

  test("the floor of rc-2026w51 picks the same classes at the same virtual times, with its bank"):
    val cases =
      recorded("floor-w51.tsv", "8953cdb8059ccc055dd4d894cfe2f2504c1147c79a6de8548fdf9a1c2abfc7be")
    assertEquals(cases.size, 24)
    cases.foreach { r =>
      val steps = r(1).split(",").toVector.map { step =>
        val Array(tiers, bytes) = step.split(":"): @unchecked
        (tiers.split("\\+").toVector.map(_.toInt), bytes.toInt)
      }
      val (_, picks) = steps.mapAccumulate(EgressFloor.empty(r(0).toInt)) {
        case (state, (tiers, bytes)) =>
          val heads = tiers.flatMap(t => EgressFloor.forTier(t).map(_ -> t)).toMap
          val (cl, tier) = state.pick(heads).getOrElse(fail(s"nobody waits: $r"))
          val next = state.granted(cl, bytes)
          (next, s"$tier@${next.virtual}")
      }
      assertEquals(picks, r(2).split(",").toVector, s"bank ${r(0)}")
    }

  test("queue keys match the native seeded deal, period boundary and turn-taking tiers"):
    val cases = rows.filter(_.head == "rank")
    assertEquals(cases.size, 21)
    cases.foreach { r =>
      val rotation = EgressBucket.Rotation(r(1).toLong, r(2).toLong.micros, r(3).toInt)
      assertEquals(
        EgressBucket.queueRank(Some(rotation), r(4).toLong, r(5).toInt, r(6).toLong.micros),
        r(7).toLong
      )
    }

  test("both directions of each W49 node-to-node protocol choose the native lane and credit quota"):
    val cases = rows.filter(_.head == "lane")
    assertEquals(cases.size, 18)
    cases.foreach { r =>
      val protocol = r(1).toInt
      val direction = r(2) match
        case "InitiatorDir" => Direction.Initiator
        case "ResponderDir" => Direction.Responder
        case other          => fail(s"unknown direction $other")
      assertEquals(W49EgressPolicy.lane(protocol, direction), EgressLane.valueOf(r(3)))
      assertEquals(W49EgressPolicy.uncharged(protocol), r(4).toBoolean)
    }

  private final case class Worker(
      tier: Int,
      lane: EgressLane,
      start: FiniteDuration,
      sizes: Vector[Int]
  )
  private def worker(text: String): Worker = text.split(",", -1).toList match
    case tier :: lane :: start :: sizes :: Nil =>
      val writer = lane match
        case "budget" => EgressLane.Scheduled
        case "slice"  => EgressLane.Slice
        case other    => fail(s"unknown worker lane $other")
      Worker(tier.toInt, writer, start.toLong.micros, sizes.split("\\+").toVector.map(_.toInt))
    case _ => fail(s"invalid worker $text")

  test("the same competing bearers receive native grant sources, order, bytes and virtual times"):
    val cases = rows.filter(_.head == "workload")
    assertEquals(cases.size, 6)
    cases.traverse_ { r =>
      val rate = r(2).toDouble
      val cap = r(3).toInt
      val debt = r(4).toInt
      val config = W49EgressBudget.Config(rate, cap, None, r(5).toDouble, r(6).toDouble / rate)
      val workers = r(7).split(";").toVector.map(worker)
      val expected = r(8).split(";").toVector
      W49ObservationTimes.replay(workers.map(_.start)) { at =>
        for
          origin <- IO.monotonic
          budget <- W49EgressBudget.create[IO](config)
          grants <- Ref.of[IO, Vector[String]](Vector.empty)
          _ <- workers.zipWithIndex
            .traverse { (w, i) =>
              budget.register(
                _ => IO.pure(w.tier),
                (_, _, _) => IO.unit,
                event =>
                  grants.update(
                    _ :+ s"$i,${EgressBucket.picos(event.at - origin)},${event.bytes},From${event.source}"
                  )
              )
            }
            .use { handles =>
              IO.monotonic.flatMap(handles.head.afterWrite(EgressLane.Direct, debt, _)) *>
                handles.zip(workers).parTraverse_ { (handle, w) =>
                  at(w.start) *> w.sizes.traverse_ { size =>
                    handle.beforeWrite(
                      w.lane,
                      size,
                      Map(3 -> size),
                      Duration.Zero,
                      Duration.Zero
                    ) *>
                      IO.monotonic.flatMap(handle.afterWrite(w.lane, size, _))
                  }
                }
            }
          observed <- grants.get
        yield assertEquals(observed, expected, r(1))
      }
    }
