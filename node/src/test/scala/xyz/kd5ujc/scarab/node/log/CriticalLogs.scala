// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node.log

import cats.Applicative

/** The test doubles of [[CriticalLog]], built here, in the log's package (ADR 0029): each passes
  * the law of `LogNeverWaitsSuite`.
  */
object CriticalLogs:
  /** The critical log that drops every line. */
  def none[F[_]: Applicative]: CriticalLog[F] =
    new CriticalLog(
      Log.none[F],
      new Log.Accounted[F]:
        def offer[A](line: Line)(queued: A, dropped: Log.Dropped => A): F[A] =
          Applicative[F].pure(queued)
    )
