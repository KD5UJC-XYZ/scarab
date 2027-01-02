// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.crypto.bls

import io.circe.{Decoder, Json, parser}
import java.nio.file.{Files, Path}
import xyz.kd5ujc.scarab.codec.Bytes

/** The vectors of `fixtures/pq/dingo-fndsa-votes`, written by Dingo's own FN-DSA-512 vote code
  * (`ledger/leios/pq.go` at dingo 679bebd, `fixtures/pq/README.md` has their provenance): voting
  * keys from public seeds, signatures of fixed entropy, registrations, votes with their LeiosNotify
  * offer, certificates of three committees, and Dingo's verdicts on edited vote lists and key
  * registrations. Signatures other than the fixed-entropy ones are randomised, as Dingo signs: they
  * are verified, never compared.
  */
object DingoFnDsaVoteVectors:
  final case class Key(name: String, seed: Bytes, publicKey: Bytes)

  final case class Fixed(
      name: String,
      domain: String,
      seed: Bytes,
      entropy: Bytes,
      message: Bytes,
      signature: Bytes
  )

  final case class Registration(name: String, seed: Bytes, publicKey: Bytes, proof: Bytes)

  final case class VoteCase(
      seed: Bytes,
      publicKey: Bytes,
      voter: Int,
      rbHash: Bytes,
      signature: Bytes,
      voteCbor: Bytes,
      offer: Bytes
  )

  final case class Voter(voter: Int, seed: Bytes, signature: Bytes)

  final case class CertificateCase(
      committeeSize: Int,
      rbHash: Bytes,
      signers: Bytes,
      voteList: Bytes,
      voters: Vector[Voter],
      cbor: Bytes,
      overHash: Boolean,
      overCbor: Boolean
  )

  /** A vote-list case: Dingo's verdict before the list is read, the voters `decodePQVoteList` reads
    * (none where it refuses) and, where it reads them, whether `verifyPQVotes` accepts.
    */
  final case class ListCase(
      name: String,
      signers: Bytes,
      list: Bytes,
      prefiltered: Boolean,
      decoded: Option[Vector[Int]],
      verifies: Option[Boolean]
  ):
    def accepted: Boolean = !prefiltered && verifies.contains(true)

  final case class KeyCase(name: String, publicKey: Bytes, proof: Bytes, accepted: Boolean)

  private def orThrow[E, A](e: Either[E, A]): A =
    e.fold(error => throw new IllegalStateException(error.toString), identity)

  private val document: Json =
    orThrow(parser.parse(Files.readString(Path.of("fixtures/pq/dingo-fndsa-votes/vectors.json"))))

  private def get[A: Decoder](j: Json, name: String): A = orThrow(j.hcursor.get[A](name))
  private def hex(j: Json, name: String): Bytes = orThrow(Bytes.fromHex(get[String](j, name)))
  private def all(name: String): Vector[Json] = get[Vector[Json]](document, name)

  val voteDomain: Bytes = hex(get[Json](document, "provenance"), "voteDomain")
  val keyProofDomain: Bytes = hex(get[Json](document, "provenance"), "keyProofDomain")

  val keys: Vector[Key] =
    all("keys").map(j => Key(get[String](j, "name"), hex(j, "seed"), hex(j, "publicKey")))

  val fixed: Vector[Fixed] = all("deterministicSignatures").map(j =>
    Fixed(
      get[String](j, "name"),
      get[String](j, "domain"),
      hex(j, "seed"),
      hex(j, "entropy"),
      hex(j, "message"),
      hex(j, "signature")
    )
  )

  val registrations: Vector[Registration] = all("registrations").map(j =>
    Registration(
      get[String](j, "name"),
      hex(j, "seed"),
      hex(j, "publicKey"),
      hex(j, "possessionProof")
    )
  )

  val votes: Vector[VoteCase] = all("votes").map(j =>
    VoteCase(
      hex(j, "seed"),
      hex(j, "publicKey"),
      get[Int](j, "voterId"),
      hex(j, "rbHash"),
      hex(j, "signature"),
      hex(j, "voteCbor"),
      hex(j, "offerMessageCbor")
    )
  )

  /** Whether the certificate verifies over message `index` of `PrototypeCertificateMessages`: 0 the
    * bare hash, 1 its CBOR encoding.
    */
  private def over(j: Json, index: Int): Boolean =
    get[Vector[Json]](j, "validates")
      .find(v => get[Int](v, "index") == index)
      .fold(throw new IllegalStateException(s"no verdict over message $index"))(v =>
        get[Boolean](v, "verifies")
      )

  val certificates: Vector[CertificateCase] = all("certificates").map(j =>
    CertificateCase(
      get[Int](j, "committeeSize"),
      hex(j, "rbHash"),
      hex(j, "signers"),
      hex(j, "voteList"),
      get[Vector[Json]](j, "voters").map(v =>
        Voter(get[Int](v, "voterId"), hex(v, "seed"), hex(v, "signature"))
      ),
      hex(j, "dijkstraCertificateCbor"),
      over(j, 0),
      over(j, 1)
    )
  )

  val listCases: Vector[ListCase] = all("voteListCases").map { j =>
    val pre = get[Json](j, "prefilter")
    val accepted = get[Boolean](j, "accepted")
    ListCase(
      get[String](j, "name"),
      hex(j, "signers"),
      hex(j, "list"),
      get[String](pre, "validateLeiosSignature").nonEmpty ||
        get[String](pre, "validateSignerBitfield").nonEmpty,
      Option.when(accepted)(get[Vector[Int]](j, "decodedVoters")),
      get[Option[Json]](j, "verifyOverBareRbHash").map(v => get[Boolean](v, "verifies"))
    )
  }

  val keyCases: Vector[KeyCase] = all("keyCases").map(j =>
    KeyCase(
      get[String](j, "name"),
      hex(j, "publicKey"),
      hex(j, "possessionProof"),
      get[Boolean](j, "accepted")
    )
  )

  /** The seed of seat `i`'s key in the certificates and the vote-list cases: 32 bytes of `i`. */
  def seatSeed(i: Int): Bytes = Bytes.wrap(Array.fill[Byte](32)(i.toByte))
