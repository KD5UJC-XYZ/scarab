### Fixed (Leios, #1678)

- Under the Leios build the node offers the endorser blocks it forges or acquires to its LeiosNotify peers as
  rc-2026w49 does: with no lead from the immutable tip (`LeiosMinOfferLead` is no key of the node's, any value
  ignored), and only while the announcement at the offer's point is still relayed, at most
  `maxAnnouncementAgeSend` (5 minutes) after its slot began. Before, every fresh offer was suppressed on a network
  whose immutable tip trails by less than the default lead of 3,600 slots, as the public Leios testnet's does, so
  no endorser block the node forged was ever offered, fetched or voted on by another node.
- The announcement of a header the node's ChainSync accepts, or its forge builds, is relayed only while at most
  `maxAnnouncementAgeSend` old, as one received over LeiosNotify already was and as rc-2026w49 relays on every
  path. Before, a node catching up relayed old announcements, which an rc-2026w49 peer answers by disconnecting.
- A vote is relayed over LeiosNotify only until the end of its window, as rc-2026w49's relay log keeps it, so a vote
  the node counts or casts late is not sent to a peer that would disconnect the node for it.
- An endorser block's body and closure are offered only at the point they were fetched or forged for, as rc-2026w49
  fetches and offers each point on its own. The store keeps one body per hash, and the node offered it also at
  another point of the same hash, held to that slot's bound unchecked, which a peer refuses where the bound fell.
