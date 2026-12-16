// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.consensus

import cats.effect.{Concurrent, Deferred, Resource}
import cats.effect.kernel.DeferredSource
import cats.effect.syntax.all.*
import cats.syntax.all.*

/** A fiber that lives as long as its resource and only ever ends by failing: a loop such as a
  * watchdog, a timer monitor or a reaper. It ends with a value (FIB-2, ADR 0017): the failure is
  * kept, and its owner raises it again in its own fiber, as the node does with the fatal sink. A
  * fiber started with `background` and voided loses it, and the loop stops unseen (#1160).
  */
object Background:
  /** `body` in a fiber for the life of the resource. The value is completed only if the body fails,
    * with its failure; the release cancels the body, which is not a failure and completes nothing.
    * It stays readable after the release.
    */
  def ending[F[_]: Concurrent](body: F[Nothing]): Resource[F, DeferredSource[F, Throwable]] =
    Resource
      .eval(Deferred[F, Throwable])
      .flatTap(ended => body.void.handleErrorWith(ended.complete(_).void).background)
