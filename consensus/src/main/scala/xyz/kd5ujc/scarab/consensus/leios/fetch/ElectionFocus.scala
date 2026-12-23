// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.consensus.leios.fetch

import scala.collection.immutable.SortedMap
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.consensus.leios.ElId
import xyz.kd5ujc.scarab.protocol.{EbHash, EbPoint}

/** How an election came to fetch its endorser block (`ElectionFocus`,
  * `MiniProtocol/LeiosFetch/Decision.hs:253-256` of ouroboros-consensus ee9649b0). A verified
  * certificate can mark the endorser block an election focuses already as certified, without
  * changing its acquisition state. The points of certified focuses are fetched first
  * ([[FetchDecision.priorityTiers]]).
  */
enum ElectionFocus derives CanEqual:
  /** `AnnouncedFocus`: the first announcement of the election. */
  case Announced(hash: EbHash)

  /** `CertifiedFocus`: a verified certificate of the election. */
  case Certified(hash: EbHash)

  /** The endorser block the election fetches. */
  def ebHash: EbHash = this match
    case Announced(hash) => hash
    case Certified(hash) => hash

object ElectionFocus:
  /** `pointFocus` (`Decision.hs:556-568` at ee9649b0): the focus on the point's endorser block
    * among the elections of its slot, a certified one if any is. Elections order by slot first, so
    * a slot's are a range.
    */
  def of(foci: SortedMap[ElId, ElectionFocus], point: EbPoint): Option[ElectionFocus] =
    foci
      .iteratorFrom(ElId(point.slot, Bytes.empty))
      .takeWhile((el, _) => el.slot == point.slot)
      .map((_, focus) => focus)
      .filter(_.ebHash == point.hash)
      .foldLeft(Option.empty[ElectionFocus]) {
        case (None | Some(Announced(_)), focus)  => Some(focus)
        case (certified @ Some(Certified(_)), _) => certified
      }
