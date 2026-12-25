// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.network.egress

/** The equal-byte floor for credited tiers (ouroboros-network b658ab88,
  * `network-mux/src/Network/Mux/Egress/Floor.hs`).
  */
object EgressFloor:
  enum Class:
    case Partner, Pool, Stranger

  def forTier(tier: Int): Option[Class] = tier match
    case 1 => Some(Class.Partner)
    case 2 => Some(Class.Pool)
    case 3 => Some(Class.Stranger)
    case _ => None

  /** The latest start of a grant, each class's finish, and how far behind that start a class that
    * was idle may begin: the gap between a bearer's grant and its next request, during which its
    * class may be empty, costs the class nothing.
    */
  final case class State(virtual: BigInt, finish: Map[Class, BigInt], bank: BigInt):
    private def start(cl: Class): BigInt = (virtual - bank).max(finish.getOrElse(cl, BigInt(0)))

    def pick[A](heads: Map[Class, A]): Option[(Class, A)] =
      heads.minByOption((cl, _) => (start(cl), cl.ordinal))

    def granted(cl: Class, bytes: Int): State =
      val at = start(cl)
      copy(virtual = virtual.max(at), finish = finish.updated(cl, at + bytes))

  /** A floor with nothing granted, and a bank of `bank` bytes. */
  def empty(bank: Int): State = State(0, Map.empty, bank)
