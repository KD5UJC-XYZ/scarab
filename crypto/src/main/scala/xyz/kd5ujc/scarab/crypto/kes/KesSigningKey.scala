// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.crypto.kes

import java.nio.ByteBuffer
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.crypto.pq.PqKesKey

/** Why a KES signing key refused: the failure of the classical key or of the post-quantum one. */
type KesSigningFailure = Sum6KesSigning.Failure | PqKesKey.Failure

/** The evolving KES signing key of a block producer, of whichever scheme its network uses: the
  * classical Sum6 key ([[Sum6KesSigning.SigningKey]]) or the post-quantum key of Dingo's prototype
  * ([[PqKesKey]]). It evolves in place and never moves back; a forgotten key refuses.
  */
trait KesSigningKey:
  /** The period this key currently signs for, relative to its certificate's start. */
  def period: Int

  /** The number of periods the scheme has. */
  def periods: Int

  /** The secret key data of the current period, as the key's file holds it: a copy its caller owns,
    * which nothing erases. The node writes the key through [[envelope]] instead.
    */
  def toBytes: Bytes

  /** The 32-byte key an operational certificate names. */
  def verificationKey: Bytes

  /** The signature of `message` for the current period, as a header carries it. A post-quantum
    * signature is randomised: the forger asks for it inside its effect.
    */
  def sign(message: Bytes): Either[KesSigningFailure, Bytes]

  /** Advance to `target` (not before the current period), erasing what cannot be used any more. */
  def evolveTo(target: BigInt): Either[KesSigningFailure, Unit]

  /** A copy with its own storage. */
  def copy: KesSigningKey

  /** Whether `other` is a key of the same scheme holding the same secret material. */
  def sameMaterial(other: KesSigningKey): Boolean

  def isForgotten: Boolean

  /** Erase the whole key. */
  def forget(): Unit

  /** The text of the key's file at its current period, as the tool that made the key writes it,
    * handed to `use` in native memory that is zeroed when `use` ends.
    */
  private[scarab] def envelope[A](use: ByteBuffer => A): A
