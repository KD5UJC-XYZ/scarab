// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.crypto.bls

import java.nio.file.{Files, Path}
import supranational.blst.{P1_Affine, P2_Affine}
import xyz.kd5ujc.scarab.codec.Bytes

/** Loading of the committed vectors and construction of test keys. */
object BlsFixtures:
  val dir: Path = Path.of("fixtures", "leios", "bls")

  def hex(s: String): Bytes = Bytes.fromHex(s).fold(e => throw new AssertionError(e), identity)

  def right[E, A](e: Either[E, A]): A =
    e.fold(err => throw new AssertionError(err.toString), identity)

  /** A key given in the compressed form an earlier build wrote (96 bytes). */
  def compressedKey(b: Bytes): VerificationKey =
    right(MinSig.guard(new P2_Affine(b.toArray)).flatMap(VerificationKey.of))

  /** A proof given in the compressed form an earlier build wrote (48 bytes). */
  def compressedProof(b: Bytes): ProofOfPossession =
    right(MinSig.guard(new P1_Affine(b.toArray)).flatMap(ProofOfPossession.of))

  /** The compressed form of a proof (48 bytes), which release 11.2 reads at a pool registration. */
  def compressed(proof: ProofOfPossession): Bytes = Bytes.wrap(proof.point.compress())

  /** Throwaway keys from the Leios proto-devnet (public upstream): name, key, key bytes, proof. The
    * file holds the compressed forms the proto-devnet's cardano-cli wrote.
    */
  final case class DevnetPool(
      name: String,
      sk: SecretKey,
      vk: VerificationKey,
      pop: ProofOfPossession
  )

  lazy val devnetPools: Vector[DevnetPool] =
    Files
      .readString(dir.resolve("devnet-pools.tsv"))
      .linesIterator
      .filterNot(_.startsWith("#"))
      .filter(_.nonEmpty)
      .map { line =>
        val p = line.split("\t", -1)
        DevnetPool(
          p(0),
          right(SecretKey.fromBytes(hex(p(1)))),
          compressedKey(hex(p(2))),
          compressedProof(hex(p(3)))
        )
      }
      .toVector

  /** Eight lines of cardano-base's serde vectors, in the order of its README. */
  lazy val serde: Vector[Bytes] =
    Files
      .readString(dir.resolve("cardano-base-serde-test-vectors"))
      .linesIterator
      .filter(_.nonEmpty)
      .map(hex)
      .toVector

  def seed(n: Int): Seed =
    right(Seed.fromBytes(Bytes.wrap(Array.tabulate[Byte](32)(i => (n + i * 7).toByte))))

  def key(n: Int): (SecretKey, VerificationKey) =
    val sk = right(SecretKey.generate(seed(n)))
    (sk, right(VerificationKey.derive(sk)))

  def rbHash(n: Int): RbHash =
    RbHash.fromBytes(Bytes.wrap(Array.tabulate[Byte](32)(i => (n * 31 + i).toByte))).get
end BlsFixtures
