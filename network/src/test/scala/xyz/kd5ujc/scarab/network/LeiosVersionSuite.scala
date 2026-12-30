// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.network

import cats.effect.{Deferred, IO, Resource}
import cats.effect.testkit.TestControl
import cats.mtl.Raise
import cats.syntax.all.*
import scala.concurrent.duration.*
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.protocol.{
  ChainSync,
  ChainSyncFixtures,
  Handshake,
  LeiosNotify,
  NtnVersion,
  ReferenceBuild,
  TxSubmission2,
  TxSubmission2Fixtures
}

import Peers.*

/** The Leios mini-protocols a connection has, by the version its handshake agreed on
  * (`versionHasLeios` and `leiosProtocols`, `Ouroboros/Consensus/Network/NodeToNode.hs:1693-1714`
  * of ouroboros-consensus ee9649b0 and `:1669-1690` of ea09ca5b): the Leios build and 12.0 have
  * them from version 16, on both sides.
  */
class LeiosVersionSuite extends FailsOnUncaught:
  private given LeiosNotify.AnnouncementReader = _ => Right(())
  private val magic = 42L
  private val both = Set(Protocols.LeiosNotify, Protocols.LeiosFetch)

  test("the versions each build's connections have the Leios mini-protocols at") {
    val versions = Vector(13, 14, 15, 16, 17, 18)
    def at(bundle: HotBundle): Vector[Int] =
      versions.filter(v => bundle.leiosAt(v) == LeiosProtocols.NotifyAndFetch)
    assertEquals(at(HotBundle.Release), Vector.empty)
    assertEquals(at(HotBundle.Leios), Vector(16, 17))
    assertEquals(at(HotBundle.Node12), Vector(16, 17))
    assertEquals(LeiosProtocols.Absent.numbers, Set.empty[Int])
    assertEquals(LeiosProtocols.NotifyAndFetch.numbers, both)
    // the multiplexer has the channels before the version is known
    assertEquals(
      HotBundle.values.toVector.map(b => b -> b.protocols),
      Vector(
        HotBundle.Release -> Set.empty[Int],
        HotBundle.Release11_2 -> Set.empty[Int],
        HotBundle.Leios -> both,
        HotBundle.Node12 -> both
      )
    )
    // without an endorser-block store 11.2 keeps its own handshake
    assertEquals(
      ReferenceBuild.values.toVector.map(b => b -> HotBundle.withoutLeios(b)),
      Vector(
        ReferenceBuild.Release11_1 -> HotBundle.Release,
        ReferenceBuild.Release11_2 -> HotBundle.Release11_2,
        ReferenceBuild.Leios -> HotBundle.Release,
        ReferenceBuild.Release12_0 -> HotBundle.Release
      )
    )
  }

  private val handlers: ServerHandlers[IO, Bytes] = ServerHandlers(
    ChainSyncFixtures.rawItem,
    Resource.pure(new ChainSyncServer.Source[IO, Bytes]:
      def intersect(points: Vector[ChainSync.Point]) = IO.pure(Left(ChainSync.Tip.Origin))
      def poll = IO.pure(None)
      def await = IO.never[ChainSyncServer.Update[Bytes]]),
    Peers.blocksOf((_, _) => IO.pure(Peers.answer(None))),
    new TxSubmissionServer.Sink[IO]:
      def reader = TxSubmission2Fixtures.structural
      def known(id: Bytes) = IO.pure(false)
      def submit(originals: Vector[TxSubmission2.EraTx])(using Raise[IO, NetworkError]) =
        IO.pure(0)
  )

  /** What a peer gets that starts both Leios mini-protocols whatever version it agreed on, over one
    * bearer with an acceptor of `bundle`, both offering up to `max`: the version, what `use` makes
    * of its multiplexer, and how the acceptor's connection ends.
    */
  private def started[A](bundle: HotBundle, max: NtnVersion)(
      use: (Mux[IO], IO[ConnectionEnd]) => Raise[IO, NetworkError] ?=> IO[A]
  ): IO[Either[NetworkError, (Int, A)]] =
    TestControl.executeEmbed(typed {
      Resource
        .eval(Bearer.inMemory[IO]())
        .flatMap { (ours, theirs) =>
          typed(
            Served.accept(
              theirs,
              magic,
              handlers,
              NodeToNodeServer.Settings(bundle = bundle, maxVersion = max)
            )
          ).flatMap(end => IO.fromEither(end.leftMap(e => new AssertionError(e.toString))))
            .background
            .product(
              Mux.handshakeResource(
                ours,
                NodeToNodeServer.protocols(HotBundle.Leios),
                Mux.Config()
              )
            )
        }
        .use { (accepted, mux) =>
          for
            handshake <- mux.channel(Protocols.Handshake)
            agreed <- HandshakeClient.run(
              handshake,
              Handshake.nodeToNodeOffers(max, Handshake.Data(magic)),
              Handshake.DefaultPhaseTimeout,
              HotBundle.Leios.suite
            )
            _ <- mux.installApplication(
              NodeToNodeServer.applicationProtocols(false, LeiosProtocols.NotifyAndFetch),
              Set.empty
            )
            seen <- use(mux, accepted.flatMap(_.embedNever))
          yield (agreed.version, seen)
        }
    })

  /** Whether the acceptor serves a LeiosNotify client that quits at once, and does not end the
    * connection instead.
    */
  private def quits(
      bundle: HotBundle,
      max: NtnVersion
  ): IO[Either[NetworkError, (Int, Boolean)]] =
    started(bundle, max)((mux, _) =>
      mux
        .channel(Protocols.LeiosNotify, Mux.Role.Initiator)
        .flatMap(channel => IO.race(typed(LeiosNotifyClient[IO](channel).quit), mux.closed))
        .map(_.left.exists(_.isRight))
    )

  test("the Leios build serves LeiosNotify from version 16 and ends the connection at version 15") {
    Vector(NtnVersion.V15, NtnVersion.V16, NtnVersion.V17)
      .traverse(quits(HotBundle.Leios, _))
      .map(seen =>
        assertEquals(seen, Vector(Right((15, false)), Right((16, true)), Right((17, true))))
      )
  }

  test("the 12.0 build serves LeiosNotify at version 16 and ends the connection at version 15") {
    Vector(NtnVersion.V15, NtnVersion.V16)
      .traverse(quits(HotBundle.Node12, _))
      .map(seen => assertEquals(seen, Vector(Right((15, false)), Right((16, true)))))
  }

  test("an SDU of a Leios mini-protocol ends a connection that does not have them") {
    def over(bundle: HotBundle, protocol: Int): IO[Either[NetworkError, (Int, ConnectionEnd)]] =
      started(bundle, NtnVersion.V15)((mux, ended) =>
        mux
          .channel(protocol, Mux.Role.Initiator)
          .flatMap(_.send(Bytes(Vector[Byte](0x81.toByte, 0)))) *>
          ended
      )
    (HotBundle.values.toVector, both.toVector)
      .mapN((bundle, protocol) =>
        over(bundle, protocol).map(seen =>
          assertEquals(
            seen,
            Right(
              (
                15,
                ConnectionEnd.Failed(
                  NetworkError.IllegalTransition(
                    protocol,
                    NetworkError.RuntimeViolation.UnexpectedProtocol(protocol)
                  )
                )
              )
            ),
            bundle.toString
          )
        )
      )
      .sequence_
  }

  test("a peer of a release and the Leios build stay connected, whoever dials") {
    // the connection's version and Leios mini-protocols once it is hot, and whether it is still open
    // a minute later
    def over(
        dialler: HotBundle,
        acceptor: HotBundle
    ): IO[(Option[(Int, LeiosProtocols)], Boolean)] =
      for
        hot <- Deferred[IO, (Int, LeiosProtocols)]
        control <- TestControl.execute(typed {
          Resource
            .eval(Bearer.inMemory[IO]())
            .flatMap { (ours, theirs) =>
              typed(
                Served.accept(
                  theirs,
                  magic,
                  handlers,
                  NodeToNodeServer.Settings(bundle = acceptor, maxVersion = NtnVersion.V15)
                )
              ).void.background *> NodeToNode.warmOver[IO, Bytes](
                ours,
                magic,
                ChainSyncFixtures.rawItem,
                NodeToNode.Settings(bundle = dialler, maxVersion = NtnVersion.V15),
                Some(handlers)
              )
            }
            .use(warm =>
              warm.activate().surround(hot.complete((warm.version, warm.leios)) *> warm.mux.closed)
            )
        })
        _ <- control.tickFor(1.minute)
        agreed <- hot.tryGet
        ended <- control.results
      yield (agreed, ended.isEmpty)
    (over(HotBundle.Leios, HotBundle.Release), over(HotBundle.Release, HotBundle.Leios)).tupled
      .map((dialled, accepted) =>
        val stays = (Some((15, LeiosProtocols.Absent)), true)
        assertEquals((dialled, accepted), (stays, stays))
      )
  }
