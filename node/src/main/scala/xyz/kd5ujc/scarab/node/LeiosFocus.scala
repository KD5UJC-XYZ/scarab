// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node

import cats.Eq
import cats.effect.Async
import cats.effect.std.AtomicCell
import cats.syntax.all.*
import fs2.Stream
import scala.collection.immutable.SortedMap
import xyz.kd5ujc.scarab.consensus.leios.{
  AnnouncementFields,
  ElId,
  LeiosOutstanding,
  LeiosValidClaims
}

/** The Recovery Path (`leiosFetchCertificateFocuser`, `MiniProtocol/LeiosFetch/Kernel.hs:613-641`
  * of ouroboros-consensus d6856cd1): each change of the ChainDB's certified claims
  * ([[LeiosValidClaims]], recorded by [[LeiosClaimCheck]]) moves the focus of each election whose
  * certified endorser block is new or changed onto that endorser block
  * ([[LeiosOutstanding.focusCertifiedEb]]), which lists it to fetch, and wakes the decision loop.
  *
  * This is how a node comes to fetch an endorser block it saw no announcement of: one announced by
  * a block on its selection since before it started, whose header never rolls forward again, or a
  * second announcement of an election already focused elsewhere. The peers' offers of it are
  * recorded already ([[LeiosChainSync]]'s certifying roll-forwards); the focus lets the decision
  * act on them.
  */
object LeiosFocus:
  /** `Map.differenceWith (\new old -> if new == old then Nothing else Just new) certified
    * lastCertified`: the certified endorser blocks of `now` that `last` did not hold, or held for
    * another endorser block.
    */
  def arrived(
      last: SortedMap[ElId, AnnouncementFields],
      now: SortedMap[ElId, AnnouncementFields]
  ): Vector[AnnouncementFields] =
    now.iterator.collect { case (el, fields) if !last.get(el).contains(fields) => fields }.toVector

  /** The loop over `claims`, each change of their fingerprint ([[LeiosValidClaims.revision]]) a
    * pass (`blockUntilChanged` from fingerprint 0), for as long as the stream runs: what
    * [[arrived]] folds into `outstanding`, and the decision woken after every pass (`tryPutMVar
    * getLeiosReady ()`). The empty claims of the start and a pruning are no pass; claims recorded
    * before the loop starts are its first.
    */
  def run[F[_]: Async, P](
      claims: Stream[F, LeiosValidClaims],
      outstanding: AtomicCell[F, LeiosOutstanding[P]],
      wake: F[Unit]
  ): F[Unit] =
    claims
      .filter(_.revision != 0L)
      .changesBy(_.revision)(using Eq.fromUniversalEquals)
      .evalScan(SortedMap.empty[ElId, AnnouncementFields]) { (last, now) =>
        val certified = now.certifiedEbs
        outstanding
          .update(o =>
            arrived(last, certified)
              .foldLeft(o)((acc, fields) => acc.focusCertifiedEb(fields.election, fields.ebHash))
          )
          .productR(wake)
          .as(certified)
      }
      .compile
      .drain
