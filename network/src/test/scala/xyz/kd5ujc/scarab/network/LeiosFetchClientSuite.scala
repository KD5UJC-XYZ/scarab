// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.network

import xyz.kd5ujc.scarab.protocol.IncrementalDecoder
import cats.effect.{IO, Ref}
import cats.mtl.Raise
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.protocol.{ChainSync, EbHash, EbPoint, LeiosFetch, LeiosWord}

class LeiosFetchClientSuite extends FailsOnUncaught:
  test("block requests give the receiving driver the native 600010-byte state limit") {
    Peers
      .typed {
        for
          limits <- Ref.of[IO, Vector[Int]](Vector.empty)
          sent <- Ref.of[IO, Vector[Bytes]](Vector.empty)
          raw = Bytes.wrap(
            Array[Byte](
              0x82.toByte,
              2,
              0xd8.toByte,
              0x18,
              0x58,
              0x24,
              0xa1.toByte,
              0x58,
              0x20
            ) ++ Array
              .fill[Byte](32)(1) :+ 0.toByte
          )
          channel = new Peers.ScriptedChannel:
            def protocol = Protocols.LeiosFetch
            def send(message: Bytes)(using Raise[IO, NetworkError]) = sent.update(_ :+ message)
            def flush = IO.unit
            def recv[A](maxBytes: Int)(decoder: IncrementalDecoder[A])(using
                raise: Raise[IO, NetworkError]
            ): IO[A] =
              limits.update(_ :+ maxBytes) *> (decoder.decodePrefix(raw) match
                case ChainSync.DecodeResult.Decoded(value, _) => IO.pure(value)
                case ChainSync.DecodeResult.Failed(error) =>
                  raise.raise[NetworkError, A](NetworkError.IllegalTransition(protocol, error))
                case ChainSync.DecodeResult.NeedMore =>
                  raise.raise[NetworkError, A](NetworkError.Timeout(protocol, "test-prefix")))
          slot <- IO.fromEither(
            LeiosWord.Word64.from(0).left.map(e => new AssertionError(e.toString))
          )
          client = LeiosFetchClient[IO](channel)
          observed <- client.block(EbPoint(slot, EbHash.fromBytes(Bytes.empty)))
          _ <- client.done
          seen <- limits.get
          requests <- sent.get
        yield
          assertEquals(seen, Vector(600010))
          assertEquals(observed.raw, raw)
          assertEquals(
            Right(observed.message),
            LeiosFetch.decodePrefix(LeiosFetch.State.Block, raw).map(_._1)
          )
          assertEquals(requests.size, 2)
          assertEquals(
            LeiosFetch.decodePrefix(LeiosFetch.State.Idle, requests.last).map(_._1),
            Right(LeiosFetch.Message.Done)
          )
      }
      .map(result => assertEquals(result, Right(())))
  }
