// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.crypto.vrf

import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.crypto.pq.PqVrfKey

/** Why a VRF signing key refused: the failure of the classical key or of the post-quantum one. */
type VrfSigningFailure = Draft03Prover.Failure | PqVrfKey.Failure

/** The output of a VRF input and the way to the proof that certifies it, made when it is asked for:
  * a classical key computes its output alone and proves on demand; a LaV key has no output without
  * a proof, so its evaluation holds the proof already ([[VrfSigningKey.evaluation]]).
  */
final case class VrfEvaluation(
    output: Bytes,
    proved: () => Either[VrfSigningFailure, Draft03Prover.Proved]
)

/** The VRF signing key of a block producer, of whichever scheme its network uses: the classical
  * draft-03 key ([[Draft03Prover.SigningKey]]) or the LaV key of Dingo's prototype ([[PqVrfKey]]).
  */
trait VrfSigningKey:
  /** The verification key as a header carries it. */
  def publicKey: Bytes

  /** The secret as the key's file holds it: a copy its caller owns, which nothing erases. */
  def toBytes: Bytes

  /** The proof of `alpha` and the output it certifies. A LaV proof is randomised: the forger asks
    * for it inside its effect.
    */
  def prove(alpha: Bytes): Either[VrfSigningFailure, Draft03Prover.Proved]

  /** The output of `alpha`, which is a function of the key and `alpha` in both schemes. */
  def output(alpha: Bytes): Either[VrfSigningFailure, Bytes]

  /** The output of `alpha` with its proof to come: one computation of the key where the output
    * cannot be had without the proof.
    */
  def evaluation(alpha: Bytes): Either[VrfSigningFailure, VrfEvaluation] =
    output(alpha).map(VrfEvaluation(_, () => prove(alpha)))

  /** Whether `other` is the same key of the same scheme; false once either is forgotten. */
  def sameKey(other: VrfSigningKey): Boolean

  /** Erase the secret; a forgotten key proves nothing more. */
  def forget(): Unit
