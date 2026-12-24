// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.network

import cats.syntax.all.*
import cats.effect.IO

import ProtocolResults.{Control, Entry, Result, Snapshot, Temperature}

/** The first/all completion reads and retained results of PeerStateActions at c45735a5. */
class ProtocolResultsSuite extends FailsOnUncaught:
  private val error = NetworkError.Timeout(Protocols.BlockFetch, "streaming")

  test("first-to-finish gives established results precedence over hot results") {
    for
      results <- ProtocolResults.create[IO, Unit]
      hot <- results.startHot(transactions = true)
      established <- results.start(Protocols.KeepAlive, Temperature.Established)
      _ <- hot.blockFetch.complete(Left(error))
      _ <- established.complete(Right(()))
      snapshot <- results.snapshot
    yield assertEquals(
      snapshot.first,
      Some((Protocols.KeepAlive, Temperature.Established, Right(())))
    )
  }

  test("retry follows selection: an inactive lower-number handle masks the rest of that bundle") {
    val entries = Map(
      Protocols.ChainSync -> Entry(Temperature.Hot, 1, Result.NotRunning(Right(()))),
      Protocols.BlockFetch -> Entry(Temperature.Hot, 1, Result.Errored(error))
    )
    val snapshot = Snapshot[IO, Unit](entries, Map.empty, IO.unit)
    assertEquals(snapshot.first, None)
    assertEquals(
      snapshot
        .copy(entries =
          entries.updated(Protocols.ChainSync, Entry(Temperature.Hot, 1, Result.Running))
        )
        .first,
      Some((Protocols.BlockFetch, Temperature.Hot, Left(error)))
    )
  }

  test("all-results waits for the last running application and retains its error") {
    for
      results <- ProtocolResults.create[IO, Unit]
      hot <- results.startHot(transactions = false)
      _ <- hot.chainSync.complete(Right(()))
      before <- results.snapshot
      _ <- hot.blockFetch.complete(Left(error))
      all <- results.awaitAll(Set(Temperature.Hot))
    yield
      assertEquals(before.entries(Protocols.BlockFetch).result, Result.Running)
      assertEquals(
        all,
        ProtocolResults.LastToFinish.SomeErrored(
          cats.data.NonEmptyVector.one(
            ProtocolResults.MiniProtocolFailure(Protocols.BlockFetch, error)
          )
        )
      )
  }

  test("retiring keeps completed values but does not produce another hot completion") {
    for
      results <- ProtocolResults.create[IO, Unit]
      hot <- results.startHot(transactions = false)
      _ <- hot.chainSync.complete(Right(()))
      _ <- hot.blockFetch.complete(Right(()))
      _ <- results.terminateHot
      _ <- results.awaitAll(Set(Temperature.Hot))
      _ <- results.retireHot
      snapshot <- results.snapshot
    yield
      assertEquals(snapshot.first, None)
      assert(snapshot.entries.values.forall(_.result == Result.NotRunning(Right(()))))
      assertEquals(snapshot.controls(Temperature.Hot), Control.Terminate)
      assertEquals(snapshot.controls(Temperature.Warm), Control.Continue)
  }

  test("a late result from an earlier activation cannot finish a replacement protocol") {
    for
      results <- ProtocolResults.create[IO, Unit]
      old <- results.startHot(transactions = false)
      _ <- results.activateHot
      fresh <- results.startHot(transactions = false)
      _ <- old.chainSync.complete(Left(error))
      _ <- old.blockFetch.complete(Right(()))
      before <- results.snapshot
      _ <- fresh.blockFetch.complete(Right(()))
      after <- results.snapshot
    yield
      assertEquals(before.first, None)
      assertEquals(before.entries.values.map(_.generation).toSet.size, 1)
      assertEquals(after.first, Some((Protocols.BlockFetch, Temperature.Hot, Right(()))))
      assertEquals(after.controls(Temperature.Warm), Control.Quiesce)
  }

  test("retained typed values are replaced with the entire next hot bundle") {
    final case class ApplicationReturn(sequence: BigInt, context: Vector[Int])
    val returned = ApplicationReturn(BigInt(42), Vector(3, 7))
    for
      results <- ProtocolResults.create[IO, ApplicationReturn]
      old <- results.startHot(transactions = true)
      _ <- old.chainSync.complete(Right(returned))
      _ <- old.blockFetch.complete(Right(returned))
      _ <- old.transactions.fold(IO.unit)(_.complete(Right(returned)))
      _ <- results.retireHot
      retained <- results.snapshot
      _ <- results.startHot(transactions = false)
      fresh <- results.snapshot
    yield
      assertEquals(retained.entries(Protocols.ChainSync).result, Result.NotRunning(Right(returned)))
      assertEquals(fresh.entries.keySet, Set(Protocols.ChainSync, Protocols.BlockFetch))
      assertEquals(fresh.first, None)
  }

  test("all-results preserves every failing protocol and its original typed cause") {
    val other = NetworkError.BearerClosed(NetworkError.Closure.PeerClosed)
    for
      results <- ProtocolResults.create[IO, Unit]
      hot <- results.startHot(transactions = false)
      _ <- hot.chainSync.complete(Left(other))
      _ <- hot.blockFetch.complete(Left(error))
      all <- results.awaitAll(Set(Temperature.Hot))
    yield assertEquals(
      all,
      ProtocolResults.LastToFinish.SomeErrored(
        cats.data.NonEmptyVector.of(
          ProtocolResults.MiniProtocolFailure(Protocols.ChainSync, other),
          ProtocolResults.MiniProtocolFailure(Protocols.BlockFetch, error)
        )
      )
    )
  }

  test("starting a prepared bundle cannot revive a terminate control") {
    for
      results <- ProtocolResults.create[IO, Unit]
      _ <- results.activateHot
      _ <- results.terminateAll
      _ <- results.startHot(transactions = false)
      snapshot <- results.snapshot
      _ <- results.awaitTermination(Temperature.Hot)
    yield assertEquals(snapshot.controls.values.toSet, Set(Control.Terminate))
  }

  test("closing combines failures in hot, warm, established order before protocol number") {
    val warmError = NetworkError.Timeout(Protocols.PeerSharing, "busy")
    val establishedError = NetworkError.Timeout(Protocols.KeepAlive, "client")
    for
      results <- ProtocolResults.create[IO, Unit]
      hot <- results.startHot(transactions = false)
      warm <- results.start(Protocols.PeerSharing, Temperature.Warm)
      established <- results.start(Protocols.KeepAlive, Temperature.Established)
      _ <- hot.chainSync.complete(Left(error))
      _ <- hot.blockFetch.complete(Left(error))
      _ <- warm.complete(Left(warmError))
      _ <- established.complete(Left(establishedError))
      all <- results.awaitAll(Temperature.values.toSet)
    yield assertEquals(
      all,
      ProtocolResults.LastToFinish.SomeErrored(
        cats.data.NonEmptyVector.of(
          ProtocolResults.MiniProtocolFailure(Protocols.ChainSync, error),
          ProtocolResults.MiniProtocolFailure(Protocols.BlockFetch, error),
          ProtocolResults.MiniProtocolFailure(Protocols.PeerSharing, warmError),
          ProtocolResults.MiniProtocolFailure(Protocols.KeepAlive, establishedError)
        )
      )
    )
  }

  test("LeiosFetch is told to stop before LeiosNotify, whichever registered first") {
    def told(registered: Vector[LeiosClient]): IO[Vector[LeiosClient]] =
      for
        results <- ProtocolResults.create[IO, Unit]
        seen <- cats.effect.Ref.of[IO, Vector[LeiosClient]](Vector.empty)
        _ <- results.activateHot
        _ <- registered
          .traverse_(client => results.onHotStop(client, seen.update(_ :+ client)))
          .surround(results.terminateHot)
        order <- seen.get
      yield order
    val order = Vector(LeiosClient.Fetch, LeiosClient.Notify)
    (told(order), told(order.reverse)).mapN { (one, other) =>
      assertEquals(one, order)
      assertEquals(other, order)
    }
  }

  // the hot protocols are all told by one write (`PeerStateActions.hs:994-1005` at
  // ouroboros-network b658ab88), so none is told, and ends, before another
  test("a LeiosNotify that registers while LeiosFetch is being told waits for its turn")(
    Settled(settle =>
      for
        results <- ProtocolResults.create[IO, Unit]
        seen <- cats.effect.Ref.of[IO, Vector[LeiosClient]](Vector.empty)
        gate <- cats.effect.Deferred[IO, Unit]
        told = (client: LeiosClient) => seen.update(_ :+ client)
        _ <- results.activateHot
        // LeiosFetch's stop is held
        fetch = results.onHotStop(LeiosClient.Fetch, gate.get *> told(LeiosClient.Fetch))
        observed <- fetch.surround(
          for
            telling <- results.terminateHot.start
            _ <- settle
            late = results.onHotStop(LeiosClient.Notify, told(LeiosClient.Notify))
            registering <- late.surround(IO.never[Unit]).start
            _ <- settle
            held <- (seen.get, results.control(Temperature.Hot)).tupled
            _ <- gate.complete(())
            _ <- telling.joinWithNever
            _ <- settle
            after <- (seen.get, results.control(Temperature.Hot)).tupled
            _ <- registering.cancel
          yield (held, after)
        )
      yield assertEquals(
        observed,
        (
          (Vector.empty, Control.Continue),
          (Vector(LeiosClient.Fetch, LeiosClient.Notify), Control.Terminate)
        )
      )
    )
  )

  test("a stop that registers others does not wait for itself")(
    Settled(_ =>
      for
        results <- ProtocolResults.create[IO, Unit]
        seen <- cats.effect.Ref.of[IO, Vector[LeiosClient]](Vector.empty)
        told = (client: LeiosClient) => seen.update(_ :+ client)
        _ <- results.activateHot
        registers = LeiosClient.values.toVector.reverse
          .traverse_(client => results.onHotStop(client, told(client)).allocated.void)
        _ <- results.onHotStop(LeiosClient.Fetch, registers).surround(results.terminateHot)
        order <- seen.get
      yield assertEquals(order, Vector(LeiosClient.Fetch, LeiosClient.Notify))
    )
  )

  test("a stop that fails, and a caller cancelled meanwhile, leave the other stops told")(
    Settled(settle =>
      for
        results <- ProtocolResults.create[IO, Unit]
        seen <- cats.effect.Ref.of[IO, Vector[LeiosClient]](Vector.empty)
        gate <- cats.effect.Deferred[IO, Unit]
        failure = new IllegalStateException("the stop fails")
        _ <- results.activateHot
        outcome <- (
          results.onHotStop(LeiosClient.Fetch, gate.get *> IO.raiseError(failure)),
          results.onHotStop(LeiosClient.Notify, seen.update(_ :+ LeiosClient.Notify))
        ).tupled.surround(
          for
            telling <- results.terminateHot.attempt.start
            _ <- settle
            cancelling <- telling.cancel.start
            _ <- settle
            _ <- gate.complete(())
            _ <- cancelling.joinWithNever
            order <- seen.get
            control <- results.control(Temperature.Hot)
          yield (order, control)
        )
      yield assertEquals(outcome, (Vector(LeiosClient.Notify), Control.Terminate))
    )
  )

  test("a hot stop runs before the control message says Terminate, once, and at once if late") {
    for
      results <- ProtocolResults.create[IO, Unit]
      seen <- cats.effect.Ref.of[IO, Vector[Control]](Vector.empty)
      record = results.control(Temperature.Hot).flatMap(c => seen.update(_ :+ c))
      _ <- results.activateHot
      outcome <- results
        .onHotStop(LeiosClient.Fetch, record)
        .surround(
          results.terminateHot *> results.terminateAll *> seen.get
        )
      // registered once the hot protocols were told to stop: it runs at once
      late <- results.onHotStop(LeiosClient.Fetch, record).use_ *> seen.get
      // a new activation's stop waits for its own Terminate
      _ <- results.activateHot
      fresh <- results.onHotStop(LeiosClient.Fetch, record).use_ *> seen.get
    yield
      assertEquals(outcome, Vector(Control.Continue))
      assertEquals(late, Vector(Control.Continue, Control.Terminate))
      assertEquals(fresh, late)
  }
