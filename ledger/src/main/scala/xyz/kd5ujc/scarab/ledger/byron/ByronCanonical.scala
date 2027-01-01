// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.byron

import java.nio.charset.StandardCharsets.UTF_8
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.crypto.Blake2b
import xyz.kd5ujc.scarab.ledger.TxIn

import ByronCbor.{bytes, concat, uint}

/** Byron values as the reference encodes them at `byronProtVer`, whatever bytes they were read
  * from: the `EncCBOR` instances of cardano-ledger f649f975, whose lists are of indefinite length
  * and whose maps are definite below version 2.
  */
private[byron] object ByronCanonical:
  /** An output at its address encoded again. [[output]] alone makes one. */
  opaque type Output <: ByronOut = ByronOut

  def output(destination: ByronAddress, value: BigInt): Output =
    ByronOut(destination.canonical, value)

  /** `Tx` (`UTxO/Tx.hs:102-108`, cardano-ledger f649f975). */
  def transaction(
      inputs: Vector[TxIn],
      outputs: Vector[Output],
      attributes: Vector[(BigInt, Bytes)]
  ): Bytes =
    array(
      list(inputs.map(input)),
      list(outputs.map(txOut)),
      ByronAddress.canonicalAttributes(attributes)
    )

  /** `ATxAux` (`UTxO/TxAux.hs:99-100`, cardano-ledger f649f975) of an encoded [[transaction]]. */
  def payment(transaction: Bytes, witnesses: Vector[ByronWitness]): Bytes =
    array(transaction, array(witnesses.map(witness)*))

  /** `TxIn` (`UTxO/Tx.hs:164-169`, cardano-ledger f649f975): `[0, #6.24(bytes .cbor [id, index])]`.
    */
  private def input(in: TxIn): Bytes =
    array(uint(0), nested(array(bytes(in.id), uint(in.index))))

  /** `TxOut` (`UTxO/Tx.hs:204-206`, cardano-ledger f649f975). */
  private def txOut(out: Output): Bytes = array(out.address, uint(out.value))

  private def witness(w: ByronWitness): Bytes = w match
    case ByronWitness.VerKey(key, signature) =>
      array(uint(0), nested(array(bytes(key), bytes(signature))))
    case ByronWitness.Redeem(key, signature) =>
      array(uint(2), nested(array(bytes(key), bytes(signature))))

  /** `ACertificate` (`Delegation/Certificate.hs`). */
  def certificate(c: ByronCert): Bytes =
    array(uint(c.epoch), bytes(c.issuer), bytes(c.delegate), bytes(c.signature))

  /** `AVote` (`Update/Vote.hs`), whose decision is written `true` and is not kept. */
  def vote(v: ByronVote): Bytes =
    array(bytes(v.voter), bytes(v.proposalId), ByronCbor.of(0xf5), bytes(v.signature))

  /** `AProposal` (`Update/Proposal.hs`). */
  def proposal(p: ByronProposal): Bytes =
    array(
      array(uint(p.version.major), uint(p.version.minor), uint(p.version.alt)),
      parameters(p.update),
      array(text(p.softwareName), uint(p.softwareNumber)),
      metadata(p.metadata),
      ByronCbor.mapHead(0),
      bytes(p.issuer),
      bytes(p.signature)
    )

  /** `Map SystemTag InstallerHash`, its keys in the order of `Text`, which is that of UTF-8. */
  private def metadata(tags: Map[String, Bytes]): Bytes =
    val entries =
      tags.toVector.map((tag, hash) => Bytes.fromArray(tag.getBytes(UTF_8)) -> hash).sortBy(_._1)
    concat(
      ByronCbor.mapHead(entries.size) +:
        entries.flatMap((tag, hash) => Vector(ByronCbor.text(tag), installerHash(hash)))*
    )

  /** What an `InstallerHash` writes for the three hashes it does not keep (`hashRaw "\NUL"`,
    * `Update/InstallerHash.hs:48-56`, cardano-ledger f649f975).
    */
  private val NoHash: Bytes = bytes(Blake2b.hash256.hash(ByronCbor.of(0)))

  private def installerHash(hash: Bytes): Bytes = array(NoHash, bytes(hash), NoHash, NoHash)

  /** `ProtocolParametersUpdate` (`Update/ProtocolParametersUpdate.hs`): a `Maybe` is a list of none
    * or one.
    */
  private def parameters(u: ByronParamsUpdate): Bytes =
    def maybe[A](value: Option[A])(write: A => Bytes): Bytes = array(value.map(write).toVector*)
    array(
      maybe(u.scriptVersion)(uint),
      maybe(u.slotDurationMs)(ByronInteger.encode),
      maybe(u.maxBlockSize)(ByronInteger.encode),
      maybe(u.maxHeaderSize)(ByronInteger.encode),
      maybe(u.maxTxSize)(ByronInteger.encode),
      maybe(u.maxProposalSize)(ByronInteger.encode),
      maybe(u.mpcThd)(uint),
      maybe(u.heavyDelThd)(uint),
      maybe(u.updateVoteThd)(uint),
      maybe(u.updateProposalThd)(uint),
      maybe(u.updateProposalTtl)(uint),
      maybe(u.softforkRule)(r => array(uint(r.initThd), uint(r.minThd), uint(r.thdDecrement))),
      maybe(u.txFeePolicy)(feePolicy),
      maybe(u.unlockStakeEpoch)(uint)
    )

  /** `TxFeePolicy` (`Common/TxFeePolicy.hs`): both coefficients in billionths of a lovelace, the
    * summand rounded to whole lovelace when it was read ([[TxFeePolicy.fromNano]]).
    */
  private def feePolicy(fee: TxFeePolicy): Bytes =
    array(
      uint(0),
      nested(
        array(ByronInteger.encode(fee.summandNano), ByronInteger.encode(fee.multiplierNano))
      )
    )

  private def text(value: String): Bytes = ByronCbor.text(Bytes.fromArray(value.getBytes(UTF_8)))

  private def array(items: Bytes*): Bytes = concat(ByronCbor.arrayHead(items.size) +: items*)

  /** A list below version 2, of indefinite length. */
  private def list(items: Vector[Bytes]): Bytes =
    concat((ByronCbor.of(0x9f) +: items) :+ ByronCbor.of(0xff)*)

  /** `#6.24(bytes .cbor item)`. */
  private def nested(item: Bytes): Bytes = ByronCbor.of(0xd8, 0x18) ++ bytes(item)
