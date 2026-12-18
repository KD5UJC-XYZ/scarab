// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger

import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.ledger.{OCertError, OCertRules}
import xyz.kd5ujc.scarab.crypto.vrf.PraosVrfCertificate as Vrf
import xyz.kd5ujc.scarab.crypto.witness.StrictEd25519
import xyz.kd5ujc.scarab.crypto.pq.{PqCrypto, PqObject, PqRefused, PqShim, PqVerifier}
import xyz.kd5ujc.scarab.crypto.vrf.PraosLeaderThreshold

/** One witness signature check the rules ask [[Verdicts.witness]] for: `signature` of `message` (a
  * body's hash) under `vkey`.
  */
final case class WitnessCheck(vkey: Bytes, signature: Bytes, message: Bytes) derives CanEqual

/** The pure read side of signature verification: what the rules ask for. Every method is a function
  * of its arguments; an implementation may remember verdicts ([[VerificationCache]]) but must
  * return exactly what [[Verdicts.Direct]] returns. That is the contract the property test checks.
  */
trait Verdicts:
  /** Whether `signature` is a valid Ed25519 witness of `message` under `vkey`, or the verifier's
    * defect (no verdict, see [[ProviderDefect]]).
    */
  def witness(vkey: Bytes, signature: Bytes, message: Bytes): Either[ProviderDefect, Boolean]

  /** The OCERT signature checks of a header (see [[OCertRules.verifySignatures]]). */
  def opCert(
      header: Header.Shelley,
      slotsPerKesPeriod: BigInt,
      maxKesEvolutions: BigInt
  ): Either[OCertError | ProviderDefect, Unit]

  /** Praos (Babbage and later) VRF verdict, see
    * [[xyz.kd5ujc.scarab.crypto.vrf.PraosVrfCertificate.verify]].
    */
  def praosVrf(input: Vrf.Input, vkey: Bytes, proof: Bytes, output: Bytes): Vrf.Result

  /** TPraos VRF verdict over an already derived alpha. */
  def tpraosVrf(alpha: Bytes, vkey: Bytes, proof: Bytes, output: Bytes): Vrf.Result

  /** The Blake2b-224 hash of a verification key. */
  def keyHash(vkey: Bytes): Bytes

  /** A block decoded ahead of time, if any (taken once). */
  def takePrepared(hash: Bytes): Option[Prepared]

object Verdicts:
  /** No memory: every verdict is computed in place. The default for rules run outside the node
    * (tests, tools, the mempool), and the specification of every other implementation.
    */
  object Direct extends Verdicts:
    def witness(vkey: Bytes, signature: Bytes, message: Bytes): Either[ProviderDefect, Boolean] =
      ProviderDefect.witness(StrictEd25519.verify(vkey, signature, message))

    def opCert(
        header: Header.Shelley,
        slotsPerKesPeriod: BigInt,
        maxKesEvolutions: BigInt
    ): Either[OCertError | ProviderDefect, Unit] =
      OCertRules.verifySignatures(header, slotsPerKesPeriod, maxKesEvolutions)

    def praosVrf(input: Vrf.Input, vkey: Bytes, proof: Bytes, output: Bytes): Vrf.Result =
      Vrf.verify(input, vkey, proof, output)

    def tpraosVrf(alpha: Bytes, vkey: Bytes, proof: Bytes, output: Bytes): Vrf.Result =
      Vrf.verifyAlpha(alpha, vkey, proof, output)

    def keyHash(vkey: Bytes): Bytes = xyz.kd5ujc.scarab.crypto.Blake2b.hash224.hash(vkey)

    def takePrepared(hash: Bytes): Option[Prepared] = None

  /** The verdicts of a network whose post-quantum setting is on, as Dingo's prototype decides them:
    * every key, signature and VRF certificate is an object and a classical one is refused
    * (`ErrLegacyRejected`, gouroboros ab1345fcdf `pqcrypto/config.go:31-35`). On a network whose
    * setting is off, [[Direct]] refuses every object as a value of the wrong size.
    */
  final class PostQuantum(verifier: PqVerifier, setting: PqCrypto.Enabled) extends Verdicts:
    /** `ValidatePQWitnesses` (`ledger/common/pq.go:92-120`): both are objects, of any signature
      * scheme, and the signature verifies. A bootstrap witness, which that function refuses whole,
      * is refused here as a classical key.
      */
    def witness(vkey: Bytes, signature: Bytes, message: Bytes): Either[ProviderDefect, Boolean] =
      PqObject
        .signaturePublicKey(vkey)
        .zip(PqObject.signature(signature))
        .fold[Either[ProviderDefect, Boolean]](Right(false))(_ =>
          ProviderDefect.postQuantum(verifier.verifyObject(vkey, message, signature)).map(_.isRight)
        )

    def opCert(
        header: Header.Shelley,
        slotsPerKesPeriod: BigInt,
        maxKesEvolutions: BigInt
    ): Either[OCertError | ProviderDefect, Unit] =
      OCertRules.verifyPostQuantum(verifier, setting.kes, setting.opCerts)(
        header,
        slotsPerKesPeriod,
        maxKesEvolutions
      )

    /** `verifyPQVrf` (`ledger/verify_block.go:894-923`): a LaV key object, a LaV proof object and
      * an output of 128 bytes, verified over the alpha of Praos with the setup of the network the
      * verifier is bound to.
      */
    def praosVrf(input: Vrf.Input, vkey: Bytes, proof: Bytes, output: Bytes): Vrf.Result =
      val lav = PqObject.vrfPublicKey(vkey).zip(PqObject.vrfProof(proof))
      if lav.isEmpty || output.size != PraosLeaderThreshold.LaVOutputSize then
        Vrf.Result.PostQuantumRefused(PqRefused.NotTheObject)
      else
        Vrf.alpha(input) match
          case Left(Vrf.Failure.InternalFailure(cause)) => Vrf.Result.InternalFailure(cause)
          case Left(error)                              => Vrf.Result.Malformed(error)
          case Right(alpha) =>
            verifier.vrfVerify(vkey, alpha, output, proof) match
              case Right(true)  => Vrf.Result.VerifiedCertificate(output)
              case Right(false) => Vrf.Result.PostQuantumRefused(PqRefused.Rejected)
              case Left(PqShim.Failure.Malformed) =>
                Vrf.Result.PostQuantumRefused(PqRefused.Malformed)
              case Left(
                    f @ (PqShim.Failure.UnexpectedResult(_) | PqShim.Failure.Panicked |
                    PqShim.Failure.Defect(_))
                  ) =>
                Vrf.Result.PostQuantumDefect(f)

    /** A TPraos header is refused (`verifyPQVrf`, `:901-905`). */
    def tpraosVrf(alpha: Bytes, vkey: Bytes, proof: Bytes, output: Bytes): Vrf.Result =
      Vrf.Result.PostQuantumRefused(PqRefused.NotTheObject)

    def keyHash(vkey: Bytes): Bytes = Direct.keyHash(vkey)

    def takePrepared(hash: Bytes): Option[Prepared] = None
