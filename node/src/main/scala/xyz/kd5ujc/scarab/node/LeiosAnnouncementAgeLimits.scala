// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node

import xyz.kd5ujc.scarab.codec.DomainError
import xyz.kd5ujc.scarab.network.DiffTime
import scala.concurrent.duration.*

/** How old an announcement may be, from its slot's onset, to be relayed and to be accepted
  * (`LeiosAnnouncementAgeLimits`, ouroboros-consensus ee9649b0
  * `Ouroboros/Consensus/MiniProtocol/LeiosNotify/Client/Announcements/Validation.hs:401-480`):
  * `send` is `maxAnnouncementAgeSend`, past which the node neither relays an announcement nor
  * offers at its point, and `receive` is `maxAnnouncementAgeRecv`, past which it disconnects the
  * peer that relays one (`ErrTooOld`). Both bounds are inclusive. `send` is not negative and
  * `receive` exceeds it: [[LeiosAnnouncementAgeLimits.of]] makes no other.
  */
final case class LeiosAnnouncementAgeLimits private (send: DiffTime, receive: DiffTime):
  /** Whether what concerns an announcement `age` old is relayed. */
  def relays(age: FiniteDuration): Boolean = LeiosAnnouncementAgeLimits.within(age, send)

  /** Whether a peer may relay an announcement `age` old to the node. */
  def accepts(age: FiniteDuration): Boolean = LeiosAnnouncementAgeLimits.within(age, receive)

  /** Until when what concerns an announcement is relayed, its slot having begun at `onsetPicos`,
    * both in picoseconds since the Unix epoch.
    */
  def relayedUntil(onsetPicos: BigInt): BigInt = onsetPicos + send.toPicoseconds

object LeiosAnnouncementAgeLimits:
  /** Why a pair of limits is refused (`InvalidLeiosAnnouncementAgeLimits`), its message the
    * reference's, the `show` of it (`parseLeiosAnnouncementAgeLimits`).
    */
  enum Invalid extends DomainError:
    case NegativeSend(send: DiffTime)
    case ReceiveNotAboveSend(send: DiffTime, receive: DiffTime)

    def message: String = this match
      case NegativeSend(send) => s"NegativeAnnouncementAgeSend ${show(send)}"
      case ReceiveNotAboveSend(send, receive) =>
        s"AnnouncementAgeRecvNotAboveSend ${show(send)} ${show(receive)}"

  /** `defaultLeiosAnnouncementAgeLimits`: five minutes to relay an announcement, ten to accept one.
    */
  val Default: LeiosAnnouncementAgeLimits =
    new LeiosAnnouncementAgeLimits(DiffTime.of(300.seconds), DiffTime.of(600.seconds))

  /** `mkLeiosAnnouncementAgeLimits`, its checks in the reference's order. */
  def of(send: DiffTime, receive: DiffTime): Either[Invalid, LeiosAnnouncementAgeLimits] =
    if send.toPicoseconds < 0 then Left(Invalid.NegativeSend(send))
    else if receive.toPicoseconds <= send.toPicoseconds then
      Left(Invalid.ReceiveNotAboveSend(send, receive))
    else Right(new LeiosAnnouncementAgeLimits(send, receive))

  private def within(age: FiniteDuration, limit: DiffTime): Boolean =
    DiffTime.of(age).toPicoseconds <= limit.toPicoseconds

  /** `show` of a `NominalDiffTime`: `showFixed True`, then `s` (time 1.12.2
    * `Data/Time/Clock/Internal/NominalDiffTime.hs:58-59`).
    */
  private[node] def show(d: DiffTime): String =
    s"${BigDecimal(d.toPicoseconds, 12).bigDecimal.stripTrailingZeros.toPlainString}s"
