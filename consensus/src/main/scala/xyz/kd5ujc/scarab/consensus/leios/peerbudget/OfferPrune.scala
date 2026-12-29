// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.consensus.leios.peerbudget

import scala.collection.immutable.SortedMap
import xyz.kd5ujc.scarab.consensus.leios.{OfferedHalves, PeerOffer}
import xyz.kd5ujc.scarab.protocol.EbPoint

/** What of a peer's offer of a point can no longer help (`OfferPrune`, ouroboros-consensus ea09ca5b
  * `MiniProtocol/LeiosFetch/Decision.hs:200-207`). The offers are read in one step and pruned in a
  * later one, and a closure offer may merge into a body offer between them, so the whole offer goes
  * only where no closure offer could help either.
  */
enum OfferPrune derives CanEqual:
  /** `PruneOffer`: the whole offer. */
  case Offer

  /** `PruneOfferedBody`: its body half, and the whole offer unless it offers the closure. */
  case OfferedBody

object OfferPrune:
  /** `pruneOffers` (`Decision.hs:210-219` at ea09ca5b). */
  def prune(
      prunes: collection.Map[EbPoint, OfferPrune],
      offers: SortedMap[EbPoint, PeerOffer]
  ): SortedMap[EbPoint, PeerOffer] =
    prunes.foldLeft(offers) {
      case (acc, (point, OfferPrune.Offer)) => acc - point
      case (acc, (point, OfferPrune.OfferedBody)) =>
        acc.updatedWith(point)(_.flatMap { offer =>
          offer.offered match
            case OfferedHalves.Body(_) => None
            case OfferedHalves.Closure => Some(offer)
            case OfferedHalves.BodyAndClosure(_) =>
              Some(offer.copy(offered = OfferedHalves.Closure))
        })
    }
