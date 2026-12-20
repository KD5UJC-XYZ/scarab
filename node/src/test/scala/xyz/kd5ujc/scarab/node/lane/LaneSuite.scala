// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node.lane

import cats.Applicative
import cats.effect.IO
import cats.effect.testkit.TestControl
import cats.mtl.Tell
import cats.syntax.all.*
import scala.concurrent.duration.Duration
import xyz.kd5ujc.scarab.node.log.{CriticalLog, CriticalLogs, Line, Log}

/** What the compiler holds of ADR 0029's lanes, and the law of the bounded hand-off. The snippets
  * are compiled outside the log's package, where [[CriticalLog]]'s constructor is private, so that
  * a refusal shows what a critical component's code can reach. Each refusal is checked by its
  * message, and beside it the same snippet with the certified capability compiles, so a refusal for
  * any other reason (a misspelt name) does not pass.
  */
class LaneSuite extends xyz.kd5ujc.scarab.network.FailsOnUncaught:

  /** A logger that never returns: what a critical component must not be given. */
  val stalled: Log[IO] = new Tell[IO, Line]:
    def functor = Applicative[IO]
    def tell(line: Line): IO[Unit] = IO.never

  /** A certified critical log, for the snippets that compile. */
  val certified: CriticalLog[IO] = CriticalLogs.none[IO]

  /** An accounting log that never returns, as the second half of a waiting logger. */
  val stalledAccounted: Log.Accounted[IO] = new Log.Accounted[IO]:
    def offer[A](line: Line)(queued: A, dropped: Log.Dropped => A): IO[A] = IO.never

  test(
    "a critical component given a logger that can wait does not compile; given the critical log, it does"
  ) {
    val waiting = compileErrors(
      """
      def forge[F[_]](using Log.In[Lane.Critical, F]): Unit = ()
      given Log[IO] = stalled
      forge[IO]
      """
    )
    assert(waiting.contains("No given instance"), waiting)
    assert(waiting.contains("CriticalLog"), waiting)
    assertEquals(
      compileErrors(
        """
        def forge[F[_]](using Log.In[Lane.Critical, F]): Unit = ()
        given CriticalLog[IO] = certified
        forge[IO]
        """
      ),
      ""
    )
  }

  test("a serving or background component may be given any log") {
    assertEquals(
      compileErrors(
        """
        def serve[F[_]](using Log.In[Lane.Serving, F]): Unit = ()
        def keep[F[_]](using Log.In[Lane.Background, F]): Unit = ()
        given Log[IO] = stalled
        serve[IO]
        keep[IO]
        """
      ),
      ""
    )
  }

  test("no critical log is made outside the log's package, from a logger that can wait") {
    val made = compileErrors("new CriticalLog[IO](stalled, stalledAccounted)")
    assert(made.contains("constructor CriticalLog cannot be accessed"), made)
  }

  test(
    "a critical component given a hand-off cannot wait on it: there is no offer, only tryOffer"
  ) {
    val offered = compileErrors(
      "def forge(h: Handoff[IO, Int]): IO[Unit] = h.offer(1)"
    )
    assert(offered.contains("value offer is not a member"), offered)
    assertEquals(
      compileErrors("def forge(h: Handoff[IO, Int]): IO[Handoff.Offered] = h.tryOffer(1)"),
      ""
    )
    val opened = compileErrors(
      "def open(q: cats.effect.std.Queue[IO, Int]): Handoff[IO, Int] = new Handoff[IO, Int](q)"
    )
    assert(opened.contains("constructor Handoff cannot be accessed"), opened)
  }

  test(
    "a critical component that takes a hand-off is not given a whole queue; given the hand-off, it compiles"
  ) {
    val whole = compileErrors(
      """
      def forge(h: Handoff[IO, Int]): IO[Handoff.Offered] = h.tryOffer(1)
      def wire(q: cats.effect.std.Queue[IO, Int]) = forge(q)
      """
    )
    assert(
      whole.contains("Required: xyz.kd5ujc.scarab.node.lane.Handoff[cats.effect.IO, Int]"),
      whole
    )
    assertEquals(
      compileErrors(
        """
        def forge(h: Handoff[IO, Int]): IO[Handoff.Offered] = h.tryOffer(1)
        def wire(c: Handoff.Capacity) = Handoff.bounded[IO, Int](c).flatMap((h, _) => forge(h))
        """
      ),
      ""
    )
  }

  test(
    "the law: a hand-off's tryOffer completes in no virtual time while the lower lane takes nothing, and a full queue is Full"
  ) {
    Handoff.Capacity(2) match
      case None => fail("a capacity of 2 is refused")
      case Some(capacity) =>
        TestControl
          .executeEmbed(
            Handoff
              .bounded[IO, Int](capacity)
              .flatMap((handoff, _) =>
                IO.monotonic.flatMap(start =>
                  (1 to 5).toList
                    .traverse(handoff.tryOffer)
                    .flatMap(offered => IO.monotonic.map(end => (end - start, offered)))
                )
              )
          )
          .map((took, offered) =>
            assertEquals(took, Duration.Zero)
            assertEquals(
              offered,
              List(
                Handoff.Offered.Taken,
                Handoff.Offered.Taken,
                Handoff.Offered.Full,
                Handoff.Offered.Full,
                Handoff.Offered.Full
              )
            )
          )
  }

  test("a hand-off holds at least one value") {
    assertEquals(Handoff.Capacity(0), None)
    assertEquals(Handoff.Capacity(-1), None)
    assertEquals(Handoff.Capacity(1).map(_.value), Some(1))
  }
