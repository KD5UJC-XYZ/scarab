// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node

import cats.Order

/** One registration of an upstream peer with the decision loop, from when the first of its
  * mini-protocols registers it until it is unregistered (`LeiosPeerLifetimeId`,
  * `MiniProtocol/LeiosFetch/Kernel.hs:169-183` of ouroboros-consensus d6856cd1). What the fetch
  * logic holds of a peer is keyed by this rather than by the peer, which the peer's later
  * registrations share: an answer taken in while the peer registers again must not act on the new
  * registration. They order by their peer first.
  */
final case class LeiosPeerLifetimeId[P](peer: P, registration: Long) derives CanEqual

object LeiosPeerLifetimeId:
  given [P: Order]: Order[LeiosPeerLifetimeId[P]] =
    Order.whenEqual(Order.by(_.peer), Order.by(_.registration))
