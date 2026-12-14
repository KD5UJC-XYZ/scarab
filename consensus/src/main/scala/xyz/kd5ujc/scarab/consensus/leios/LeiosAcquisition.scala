// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.consensus.leios

import scala.concurrent.duration.FiniteDuration
import xyz.kd5ujc.scarab.protocol.EbPoint

/** Where an acquired endorser block's body came from (`AcquiredFrom`, `Leios/Acquisitions.hs:57-64`
  * of ouroboros-consensus d6856cd1).
  */
enum AcquiredFrom derives CanEqual:
  /** The node forged it. */
  case Forged

  /** The node fetched it; the onset of its slot if an announcement gave one. */
  case Fetched(onset: Option[FiniteDuration])

/** Something the fetch logic acquired at a point, emitted at most once per point and only once the
  * store holds it (`LeiosAcquisition`, `Leios/Acquisitions.hs:40-54` of ouroboros-consensus
  * d6856cd1). It may name a point whose writes the store dropped for being too old: what reads one
  * must accept that the store does not hold it.
  */
enum LeiosAcquisition derives CanEqual:
  /** The node holds the body: its size, the sum of the sizes of the transactions it lists, and
    * whether the node forged or fetched it.
    */
  case Eb(point: EbPoint, size: BytesSize, closure: BigInt, from: AcquiredFrom)

  /** The node holds the body and every transaction it lists. */
  case EbTxs(point: EbPoint)
