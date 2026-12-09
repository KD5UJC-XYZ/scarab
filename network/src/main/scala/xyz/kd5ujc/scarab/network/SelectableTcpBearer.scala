// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.network

import cats.effect.{Async, Resource}
import cats.effect.std.Mutex
import cats.syntax.all.*
import fs2.{Chunk, Stream}
import java.nio.ByteBuffer
import java.nio.channels.{SelectionKey, Selector, SocketChannel}

/** Socket.hs at 7732e7ec waits for POLLOUT before requesting a grant. Each selector has a single
  * waiter. A short write waits independently of the next lane's grant request.
  */
private[network] object SelectableTcpBearer:
  private def readiness[F[_]](channel: SocketChannel, interest: Int)(using
      F: Async[F]
  ): Resource[F, F[Unit]] =
    Resource.fromAutoCloseable(F.blocking(Selector.open())).evalMap { selector =>
      F.blocking(channel.register(selector, interest)) *> Mutex[F].map { lock =>
        val wait = F.tailRecM(()) { _ =>
          F.interruptibleMany(selector.select()).flatMap { count =>
            F.delay(selector.selectedKeys().clear()).as(Either.cond(count > 0, (), ()))
          }
        }
        lock.lock.surround(wait)
      }
    }

  def resource[F[_]](channel: SocketChannel, writes: Mutex[F])(using
      F: Async[F]
  ): Resource[F, (Bearer[F], F[Unit])] =
    for
      // The owning TcpStream closes the channel. Restore the original mode after deregistration
      // if the caller keeps the connection open beyond this mux.
      _ <- Resource.make(F.blocking(channel.configureBlocking(false))) { _ =>
        F.blocking { if channel.isOpen then { val _ = channel.configureBlocking(true) } }
      }
      readable <- readiness(channel, SelectionKey.OP_READ)
      writeReady <- readiness(channel, SelectionKey.OP_WRITE)
      gate <- readiness(channel, SelectionKey.OP_WRITE)
    yield
      val stream = new Bearer[F]:
        def reads: Stream[F, Byte] =
          val read = F.delay(ByteBuffer.allocate(65536)).flatMap { buffer =>
            F.tailRecM(()) { _ =>
              F.blocking(channel.read(buffer)).flatMap {
                case 0 => readable.as(Left(()))
                case n => F.pure(Right(Option.when(n > 0)(Chunk.array(buffer.array, 0, n))))
              }
            }
          }
          Stream.repeatEval(read).unNoneTerminate.unchunks

        def write(bytes: Chunk[Byte]): F[Unit] = writes.lock.surround {
          F.delay(bytes.toByteBuffer).flatMap { buffer =>
            F.tailRecM(()) { _ =>
              F.blocking(channel.write(buffer)).flatMap { count =>
                if !buffer.hasRemaining then F.pure(Right(()))
                else writeReady.whenA(count == 0).as(Left(()))
              }
            }
          }
        }

        def close: F[Unit] = F.blocking(channel.shutdownOutput()).void
      stream -> gate
