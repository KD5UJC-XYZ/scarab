// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.crypto.bls

/** The BLS side of the Leios values a suite of BLS votes reads: a committee, a vote's signature, a
  * certificate's, failing the suite where it is of the other scheme.
  */
object BlsOnly:
  def committee(c: VotingCommittee): Committee = c match
    case b: Committee      => b
    case f: FnDsaCommittee => munit.Assertions.fail(s"an FN-DSA-512 committee of ${f.size} seats")

  def signature(v: Vote): Signature = v.signature match
    case VoteSignature.Bls(s) => s
    case VoteSignature.Pq(o)  => munit.Assertions.fail(s"an FN-DSA-512 vote signature $o")

  def signature(c: Certificate): Signature = c.signature match
    case CertificateSignature.Bls(s) => s
    case CertificateSignature.Pq(o)  => munit.Assertions.fail(s"a vote list $o")
