// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.network.egress

/** The equal-byte floor for credited tiers (ouroboros-network 7732e7ec, Egress/Floor.hs). */
object EgressFloor:
  enum Class:
    case Partner, Pool, Stranger

  def forTier(tier: Int): Option[Class] = tier match
    case 1 => Some(Class.Partner)
    case 2 => Some(Class.Pool)
    case 3 => Some(Class.Stranger)
    case _ => None

  final case class State(virtual: BigInt, finish: Map[Class, BigInt]):
    private def start(cl: Class): BigInt = virtual.max(finish.getOrElse(cl, BigInt(0)))

    def pick[A](heads: Map[Class, A]): Option[(Class, A)] =
      heads.minByOption((cl, _) => (start(cl), cl.ordinal))

    def granted(cl: Class, bytes: Int): State =
      val at = start(cl)
      State(at, finish.updated(cl, at + bytes))

  val empty: State = State(0, Map.empty)
