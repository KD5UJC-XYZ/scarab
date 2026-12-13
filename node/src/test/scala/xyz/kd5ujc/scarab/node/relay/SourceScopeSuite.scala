// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node.relay

import cats.effect.{Deferred, IO, Ref, Resource}
import cats.mtl.Raise
import cats.mtl.syntax.all.*
import fs2.Stream
import scala.concurrent.duration.*
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.consensus.BlockRef
import xyz.kd5ujc.scarab.ledger.StorageError
import xyz.kd5ujc.scarab.network.{BlockFetchServer, FailsOnUncaught}
import xyz.kd5ujc.scarab.node.{Fatal, NodeScope, StorageBoundary}
import xyz.kd5ujc.scarab.protocol.ChainSync.Point
import xyz.kd5ujc.scarab.storage.ImmutableStore

class SourceScopeSuite extends FailsOnUncaught:
  import RelayKit.*

  private def store(
      getBody: Point => Raise[IO, StorageError] ?=> IO[Option[Bytes]],
      streamBody: Raise[IO, StorageError] ?=> Stream[IO, ImmutableStore.Stored],
      newest: Option[BlockRef] = None
  ): ImmutableStore[IO] = new ImmutableStore[IO]:
    def append(ref: BlockRef, raw: Bytes)(using Raise[IO, StorageError]) = IO.unit
    def sync(using Raise[IO, StorageError]) = IO.unit
    def tip(using Raise[IO, StorageError]) = IO.pure(newest)
    def get(point: Point)(using Raise[IO, StorageError]) = getBody(point)
    // the index entry of the block `getBody` gives, numbered as RelayKit numbers it
    def refOf(point: Point.Block)(using Raise[IO, StorageError]) =
      getBody(point).map(_.map(raw => ref(raw.value.head & 0xff)))
    def pointsAtSlot(slot: BigInt)(using Raise[IO, StorageError]) = IO.pure(Vector.empty)
    def pointAtOrAfterSlot(slot: BigInt)(using Raise[IO, StorageError]) = IO.pure(None)
    def byBlockNo(n: BigInt)(using Raise[IO, StorageError]) = IO.pure(None)
    def stream(after: Point)(using Raise[IO, StorageError]) = streamBody

  test("relay cursor owns its storage scope after opening scope ends and closes on cancellation") {
    val cause = new java.io.IOException("read failed")
    val error = StorageError.Io("immutable", cause)
    for
      reported <- Deferred[IO, Fatal]
      server <- NodeScope.resource.use { _ =>
        ChainServer.open[IO](
          Some(store(_ => error.raise[IO, Option[Bytes]], Stream.empty)),
          None,
          headerOf,
          failure => reported.complete(failure).void,
          ChainServer.Held.none
        )
      }
      _ <- server.source.use { source =>
        source.intersect(Vector(ref(1).point)).background.use { _ =>
          for
            failure <- reported.get.timeout(3.seconds)
            count <- server.activeFollowers
          yield
            assertEquals(failure, Fatal.Storage(error))
            assertEquals(count, 1)
        }
      }
      remaining <- server.activeFollowers
    yield assertEquals(remaining, 0)
  }

  test("BlockFetch keeps the storage stream scope alive after range creation and releases it") {
    val error = StorageError.Missing("stream tail")
    for
      reported <- Deferred[IO, Fatal]
      released <- Ref.of[IO, Boolean](false)
      seen <- Ref.of[IO, Vector[Bytes]](Vector.empty)
      server <- ChainServer.open[IO](
        Some(
          store(
            point => IO.pure(Some(if point == ref(1).point then raw(1) else raw(3))),
            Stream.resource(Resource.make(IO.unit)(_ => released.set(true))).flatMap { _ =>
              Stream.emit(ImmutableStore.Stored(ref(2), raw(2))) ++
                Stream.eval(error.raise[IO, ImmutableStore.Stored])
            },
            Some(ref(3))
          )
        ),
        None,
        headerOf,
        failure => reported.complete(failure).void,
        ChainServer.Held.none
      )
      // the range is made and pulled in one scope of the network capability, in the background
      pulled = xyz.kd5ujc.scarab.network.Peers.typed(
        server.blocks.range(ref(1).point, ref(3).point).flatMap {
          case Right(blocks) =>
            blocks
              .evalMap {
                case BlockFetchServer.IteratorResult.Block(_, raw) => seen.update(_ :+ raw)
                case _                                             => IO.unit
              }
              .compile
              .drain
          case Left(unknown) => IO(fail(s"expected a batch, got $unknown"))
        }
      )
      _ <- pulled.background.use { _ =>
        for
          failure <- reported.get.timeout(3.seconds)
          closed <- released.get
          values <- seen.get
        yield
          assertEquals(failure, Fatal.Storage(error))
          assert(closed)
          assertEquals(values, Vector(raw(1), raw(2)))
      }
    yield ()
  }

  // issue 567: an exception that is not a storage failure is the serving connection's
  test(
    "strict stream construction defects reach the stream's consumer with their cause, not the node"
  ) {
    val cause = new IllegalStateException("stream construction")
    for
      reported <- Deferred[IO, Fatal]
      result <- StorageBoundary
        .stream[IO, Unit](failure => reported.complete(failure).void) {
          throw cause
        }
        .compile
        .drain
        .attempt
      stopped <- reported.tryGet
    yield
      assertEquals(result, Left(cause))
      assertEquals(stopped, None)
  }
