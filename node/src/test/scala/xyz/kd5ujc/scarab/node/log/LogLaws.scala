// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node.log

import scala.concurrent.duration.Duration
import cats.effect.{IO, Resource}
import cats.effect.testkit.TestControl
import cats.syntax.all.*

/** The law every interpreter of [[Log]] passes (ADR 0028; ADR 0029 relies on it): under
  * `TestControl`, with every sink it writes to stalled, `tell` completes, and in no virtual time. A
  * `tell` that waited for a stalled sink would never complete, which `TestControl` reports as a
  * program that does not end.
  */
object LogLaws:
  /** The law for the interpreter `log` opens, over `lines`: what it took, which must be nothing.
    */
  def tellNeverWaits(log: Resource[IO, Log[IO]], lines: List[Line]): IO[Duration] =
    TestControl.executeEmbed(
      log.use(l =>
        IO.monotonic.flatMap(start => lines.traverse_(l.tell) *> IO.monotonic.map(_ - start))
      )
    )

  /** The same law for the `offer` of a [[Log.Accounted]]. */
  def offerNeverWaits(log: Resource[IO, Log.Accounted[IO]], lines: List[Line]): IO[Duration] =
    TestControl.executeEmbed(
      log.use(l =>
        IO.monotonic.flatMap(start =>
          lines.traverse_(line => l.offer(line)((), _ => ())) *> IO.monotonic.map(_ - start)
        )
      )
    )

  /** The same law for the `tell` of a [[CriticalLog]]: what it took, and what an `offer` of `probe`
    * gives after the tells, the sinks that drop it or none, which shows whether the tells reached
    * the sinks' queues.
    */
  def criticalTellNeverWaits(
      log: Resource[IO, CriticalLog[IO]],
      lines: List[Line],
      probe: Line
  ): IO[(Duration, Option[Log.Dropped])] =
    TestControl.executeEmbed(
      log.use(l =>
        IO.monotonic.flatMap(start =>
          lines.traverse_(l.tell) *> IO.monotonic
            .map(_ - start)
            .product(l.offer(probe)(none[Log.Dropped], Some(_)))
        )
      )
    )

  /** The same law for the `offer` of a [[CriticalLog]]: what it took, and what each offer gave, the
    * sinks that dropped the line or none.
    */
  def criticalOfferNeverWaits(
      log: Resource[IO, CriticalLog[IO]],
      lines: List[Line]
  ): IO[(Duration, List[Option[Log.Dropped]])] =
    TestControl.executeEmbed(
      log.use(l =>
        IO.monotonic.flatMap(start =>
          lines
            .traverse(line => l.offer(line)(none[Log.Dropped], Some(_)))
            .flatMap(offered => IO.monotonic.map(end => (end - start, offered)))
        )
      )
    )
