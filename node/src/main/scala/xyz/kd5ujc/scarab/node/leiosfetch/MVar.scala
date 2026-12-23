// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node.leiosfetch

import cats.effect.kernel.Async
import cats.effect.std.AtomicCell

/** A value whose every use takes its lock, a read too: the reference's `StrictMVar` as the fetch
  * uses it (`lfcOutstanding`, ouroboros-consensus ee9649b0
  * `MiniProtocol/LeiosFetch/Client/Replies.hs:256-291`), where `readMVar` waits for a `modifyMVar`
  * in progress. `AtomicCell.get` does not: it gives the value from before a change that has already
  * told others what it does, so this type has none.
  *
  * A change must not use the value it holds: it would wait for itself.
  */
opaque type MVar[F[_], A] = AtomicCell[F, A]

object MVar:
  /** `newMVar`. */
  def of[F[_]: Async, A](initial: A): F[MVar[F, A]] = AtomicCell[F].of(initial)

  extension [F[_], A](held: MVar[F, A])
    /** `readMVar`: the value once no change is in progress. */
    def read: F[A] = held.modify(a => (a, a))

    /** `modifyMVar_`, of a pure change. */
    def update(f: A => A): F[Unit] = held.update(f)

    /** `modifyMVar`, of a pure change. */
    def modify[B](f: A => (A, B)): F[B] = held.modify(f)

    /** `modifyMVar_`. */
    def evalUpdate(f: A => F[A]): F[Unit] = held.evalUpdate(f)

    /** `modifyMVar`. */
    def evalModify[B](f: A => F[(A, B)]): F[B] = held.evalModify(f)
