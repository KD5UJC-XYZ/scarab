// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node.log

import xyz.kd5ujc.scarab.node.lane.NonWaiting

/** The log of a critical component ([ADR
  * 0029](../../../../../../../../../docs/adr/0029-lanes-the-critical-path-never-waits.md)): a
  * nominal type, not an alias of an open trait, as [[Log]] is (`Tell[F, Line]`, which a stalled
  * test logger also is). Its constructor is private to this package, so its only values are the log
  * of a [[LogRouter.Router]], whose `tell` and `offer` never wait on a sink (ADR 0028, the law of
  * `LogNeverWaitsSuite`), and, in the tests, the doubles of `CriticalLogs`.
  */
final class CriticalLog[F[_]] private[log] (log: Log[F], accounted: Log.Accounted[F])
    extends NonWaiting:
  def tell(line: Line): F[Unit] = log.tell(line)

  def offer[A](line: Line)(queued: A, dropped: Log.Dropped => A): F[A] =
    accounted.offer(line)(queued, dropped)
