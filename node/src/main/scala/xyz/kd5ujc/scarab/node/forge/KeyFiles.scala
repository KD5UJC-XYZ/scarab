// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node.forge

import cats.syntax.all.*
import io.circe.{Json, JsonObject}
import java.nio.ByteBuffer
import java.nio.charset.{MalformedInputException, StandardCharsets}
import java.nio.file.{Files, Path}
import scala.util.control.Exception.allCatch
import xyz.kd5ujc.scarab.crypto.Blake2b
import xyz.kd5ujc.scarab.consensus.leios.VotingKey
import xyz.kd5ujc.scarab.crypto.bls.{BlsError, SecretKey}
import xyz.kd5ujc.scarab.codec.{Bytes, Cbor, Value}
import xyz.kd5ujc.scarab.crypto.kes.Sum6KesSigning
import xyz.kd5ujc.scarab.ledger.{
  EnvelopeField,
  ForgeError,
  ForgeKeyProblem,
  Header,
  KeyCborProblem,
  KeyEnvelopeType,
  KeyFieldProblem,
  KeyHexProblem,
  KeyJsonFault,
  KeyJsonProblem,
  KeyShape
}
import xyz.kd5ujc.scarab.ledger.json.{AesonFile, JsonKind, NativeJson}
import xyz.kd5ujc.scarab.crypto.opcert.OperationalCertificate
import xyz.kd5ujc.scarab.crypto.secret.{KeyText, Public}
import xyz.kd5ujc.scarab.crypto.vrf.Draft03Prover

/** The part of a pool's credentials that rotation replaces as a unit: the KES signing key, the
  * operational certificate that names its verification key, and the cold verification key that
  * signed the certificate. `kesFile` is the file the KES key was read from, its path resolved
  * ([[KesFiles.resolved]]), to which it is written back; none for a key made in memory.
  */
final case class HotCredentials(
    kes: Sum6KesSigning.SigningKey,
    opCert: Header.OpCert,
    coldVkey: Bytes,
    kesFile: Option[Path] = None
)

/** The credentials of a block-producing pool: the VRF signing key, the KES signing key (at period 0
  * as `cardano-cli` writes it, or at the period this node last evolved and wrote it, see
  * [[KesFiles]]), the operational certificate and the cold verification key that issued it, and the
  * Leios voting keys of `--shelley-bls-key` (`praosCanBeLeaderSignKeyBLS`, cardano-node b004fe0c
  * `Cardano/Node/Protocol/Shelley.hs:303-322`), none without the flag. The KES key is mutable:
  * forging evolves it. `kesFile` is [[HotCredentials.kesFile]].
  */
final case class PoolCredentials(
    vrf: Draft03Prover.SigningKey,
    kes: Sum6KesSigning.SigningKey,
    opCert: Header.OpCert,
    coldVkey: Bytes,
    voting: Vector[VotingKey] = Vector.empty,
    kesFile: Option[Path] = None
):
  def hot: HotCredentials = HotCredentials(kes, opCert, coldVkey, kesFile)

  def withHot(h: HotCredentials): PoolCredentials =
    copy(kes = h.kes, opCert = h.opCert, coldVkey = h.coldVkey, kesFile = h.kesFile)

  /** The pool id: Blake2b-224 of the cold verification key. */
  lazy val poolId: Bytes = Blake2b.hash224.hash(coldVkey)

  /** The VRF key hash a pool registration carries. */
  lazy val vrfKeyHash: Bytes = Blake2b.hash256.hash(vrf.publicKey)

object PoolCredentials:
  /** Do the keys belong together: the certificate names this KES key and is signed by the cold key.
    */
  def check(c: PoolCredentials): Either[ForgeError, Unit] =
    for
      _ <- Either.cond(
        c.kes.verificationKey == c.opCert.hotVkey,
        (),
        ForgeError.KesKeyNotCertified(c.opCert.hotVkey, c.kes.verificationKey)
      )
      verdict <- OperationalCertificate
        .verify(c.coldVkey, c.opCert.hotVkey, c.opCert.sequence, c.opCert.kesPeriod, c.opCert.sigma)
        .leftMap(ForgeError.CertificateFailure(_))
      _ <- Either.cond(
        verdict == OperationalCertificate.Result.OperationalCertificateSignatureVerified,
        (),
        ForgeError.CertificateSignatureRejected
      )
    yield ()

/** The cardano-cli text envelopes: `{"type": ..., "description": ..., "cborHex": ...}` whose
  * `cborHex` is the CBOR encoding of the payload.
  *
  * The VRF, KES and BLS signing keys are read from their files as bytes ([[KeyText]]): a flat
  * envelope of the expected type is read in place, and its key decoded and copied out of storage
  * that is zeroed once the key is made, so that no `String`, `Json` or `Bytes` holds a copy of it.
  * An envelope that is not flat is read as text, by the readers below that take a text, with the
  * results and failures they always had.
  */
object KeyFiles:
  val VrfSigningKeyType: String = KeyEnvelopeType.VrfSigningKey.text
  val KesSigningKeyType: String = KeyEnvelopeType.KesSigningKey.text
  val OpCertType: String = KeyEnvelopeType.OperationalCertificate.text

  /** The envelope type `cardano-cli dijkstra node key-gen-BLS` writes for a BLS signing key
    * (cardano-cli 11.3.1.0 of cardano-node b004fe0c, the Leios testnet's release).
    */
  val BlsSigningKeyType: String = KeyEnvelopeType.BlsSigningKey.text

  /** The type and the decoded CBOR of an envelope's bytes, read as `decodeTextEnvelopeJSON` reads
    * them, with aeson's `eitherDecodeStrict'` at `TextEnvelope`: the value, its fields, the hex of
    * `cborHex` among them, then the check for input after the value (cardano-keys 112953f2 and
    * 0250d360 `cardano-keys/src/Cardano/Keys/Serialise/TextEnvelope.hs:107-115, 268-270`, and
    * cardano-api 11.6.0.0, cardano-node 11.1.3's). The type and the CBOR are checked after that.
    * What a refusal holds is [[ForgeKeyProblem]]'s to say: none of the file.
    */
  private def envelope(file: String, bytes: Bytes): Either[ForgeError, (String, Bytes)] =
    AesonFile
      .decodeStrict(bytes)(fields)(syntax(bytes))
      .leftMap(ForgeError.KeyFile(file, _))

  // `FromJSON TextEnvelope`, but for the `description` that instance requires
  private def fields(json: Json): Either[ForgeKeyProblem, (String, Bytes)] =
    for
      members <- json.asObject.toRight(
        ForgeKeyProblem.Json(KeyJsonProblem.NotAnEnvelope(JsonKind.of(json)))
      )
      typ <- string(members, EnvelopeField.Type)
      hex <- string(members, EnvelopeField.CborHex)
      raw <- Bytes.fromHex(hex).leftMap(e => ForgeKeyProblem.Hex(KeyHexProblem.of(e)))
    yield (typ, raw)

  private def string(members: JsonObject, field: EnvelopeField): Either[ForgeKeyProblem, String] =
    members(field.key)
      .toRight(KeyFieldProblem.Missing)
      .flatMap(value => value.asString.toRight(KeyFieldProblem.NotString(JsonKind.of(value))))
      .leftMap(ForgeKeyProblem.Field(field, _))

  private def syntax(bytes: Bytes)(e: NativeJson.DecodeError): ForgeKeyProblem =
    ForgeKeyProblem.Json(e match
      case NativeJson.DecodeError.Syntax(error) =>
        KeyJsonProblem.Syntax(
          KeyJsonFault.of(error),
          NativeJson.faultAt(bytes).getOrElse(bytes.size)
        )
      case NativeJson.DecodeError.TrailingGarbage => KeyJsonProblem.TrailingInput)

  private def utf8(text: String): Bytes = Bytes.wrap(text.getBytes(StandardCharsets.UTF_8))

  private def expect(
      file: String,
      text: String,
      typ: KeyEnvelopeType
  ): Either[ForgeError, Bytes] =
    envelope(file, utf8(text)).flatMap((found, raw) => ofType(file, typ, found).as(raw))

  private def ofType(
      file: String,
      typ: KeyEnvelopeType,
      found: String
  ): Either[ForgeError, Unit] =
    Either.cond(found == typ.text, (), wrongType(file, typ, found))

  private def wrongType(file: String, typ: KeyEnvelopeType, found: String): ForgeError =
    ForgeError.KeyFile(
      file,
      ForgeKeyProblem.EnvelopeType(typ, KeyEnvelopeType.values.find(_.text == found))
    )

  private def cbor(file: String, raw: Bytes): Either[ForgeError, Value] =
    Cbor
      .decode(raw)
      .bimap(e => ForgeError.KeyFile(file, ForgeKeyProblem.Cbor(KeyCborProblem.of(e))), _.value)

  private def byteString(file: String, raw: Bytes): Either[ForgeError, Bytes] =
    cbor(file, raw).flatMap {
      case Value.ByteString(b) => Right(b)
      case other =>
        Left(ForgeError.KeyFile(file, ForgeKeyProblem.ExpectedByteString(KeyShape.of(other))))
    }

  /** The VRF key of the file `file`, read as bytes. */
  def vrfSigningKey(file: Path): Either[ForgeError, Draft03Prover.SigningKey] =
    vrfSigningKeyRead(file.toString, KeyText.file(file)).leftMap(unreadable(file.toString)).flatten

  /** The VRF key of the envelope `source` gives, named `file`: none if its bytes cannot be read. */
  private[forge] def vrfSigningKeyRead(
      file: String,
      source: KeyText.Source
  ): Either[Throwable, Either[ForgeError, Draft03Prover.SigningKey]] =
    keyRead(file, source, KeyEnvelopeType.VrfSigningKey)(
      Draft03Prover.SigningKey.fromPayload,
      e => ForgeError.KeyFile(file, ForgeKeyProblem.Vrf(e)),
      vrfSigningKey(file, _)
    )

  /** The VRF key of an envelope's text. */
  private[forge] def vrfSigningKey(
      file: String,
      text: String
  ): Either[ForgeError, Draft03Prover.SigningKey] =
    for
      raw <- expect(file, text, KeyEnvelopeType.VrfSigningKey)
      payload <- byteString(file, raw)
      key <- Draft03Prover.SigningKey
        .fromBytes(payload)
        .leftMap(e => ForgeError.KeyFile(file, ForgeKeyProblem.Vrf(e)))
    yield key

  /** The voting keys of `--shelley-bls-key` (`readBlsSigningKeys` and `parseBlsJson`, cardano-node
    * 644be620 `Cardano/Node/Protocol/Shelley.hs:326-338`): a JSON array of text envelopes, or one
    * text envelope, each a BLS signing key. The file is JSON to its end before an envelope is read,
    * every envelope is read before the type of one is checked, and the first element that is no
    * envelope is refused for its own fault. An empty array is no key, so the node does not vote.
    * When one of them is refused, the keys made of the others are erased.
    */
  def blsSigningKeys(file: String, bytes: Bytes): Either[ForgeError, Vector[SecretKey]] =
    blsSigningKeysWith(file, bytes)(SecretKey.fromBytes)

  /** [[blsSigningKeys]] with each key made by `make`, a seam for the suites. */
  private[forge] def blsSigningKeysWith(file: String, bytes: Bytes)(
      make: Bytes => Either[BlsError, SecretKey]
  ): Either[ForgeError, Vector[SecretKey]] =
    for
      read <- AesonFile
        .decodeStrict(bytes)(_.asRight[ForgeKeyProblem])(syntax(bytes))
        .flatMap(envelopes)
        .leftMap(ForgeError.KeyFile(file, _))
      keys <- madeInTurn(read, (key: SecretKey) => key.forget())((typ, raw) =>
        blsSigningKey(file, typ, raw, make)
      )
    yield keys

  // `parseBlsJson`
  private def envelopes(json: Json): Either[ForgeKeyProblem, Vector[(String, Bytes)]] =
    JsonKind.of(json) match
      case JsonKind.Object => fields(json).map(Vector(_))
      case JsonKind.Array  => json.asArray.orEmpty.traverse(fields)
      case found @ (JsonKind.String | JsonKind.Number | JsonKind.Boolean | JsonKind.Null) =>
        Left(ForgeKeyProblem.Json(KeyJsonProblem.NotEnvelopes(found)))

  private def blsSigningKey(
      file: String,
      typ: String,
      raw: Bytes,
      make: Bytes => Either[BlsError, SecretKey]
  ): Either[ForgeError, SecretKey] =
    for
      _ <- ofType(file, KeyEnvelopeType.BlsSigningKey, typ)
      payload <- byteString(file, raw)
      // `decodeFixedSized` is `decodeBytes`, which takes a definite string only (cardano-base
      // 0e095885 `cardano-binary/src/Cardano/Binary/FixedSizeCodec.hs:51-52`)
      _ <- Either.cond(
        !raw.headOption.contains(IndefiniteByteString),
        (),
        indefinite(file)
      )
      key <- make(payload).leftMap(e => ForgeError.KeyFile(file, ForgeKeyProblem.Bls(e)))
    yield key

  private def indefinite(file: String): ForgeError =
    ForgeError.KeyFile(file, ForgeKeyProblem.Cbor(KeyCborProblem.IndefiniteString))

  // the head of a CBOR byte string of indefinite length
  private val IndefiniteByteString = 0x5f.toByte

  /** The voting keys of the file `source` gives, named `file`: none if its bytes cannot be read.
    * Flat envelopes are read in place ([[KeyText.readSeveral]]), any other file by
    * [[blsSigningKeys]], with its results and refusals.
    */
  private[forge] def blsSigningKeysRead(
      file: String,
      source: KeyText.Source
  ): Either[Throwable, Either[ForgeError, Vector[SecretKey]]] =
    KeyText.readSeveral(source, KeyEnvelopeType.BlsSigningKey.text)(
      SecretKey.fromPayload,
      _.forget()
    ) match
      case KeyText.Several.Unreadable(cause) => Left(cause)
      case KeyText.Several.Other(bytes)      => Right(blsSigningKeys(file, bytes))
      case KeyText.Several.Each(read) =>
        Right(
          allOrNone(read.map {
            case KeyText.Envelope.Payload(made) =>
              made.leftMap(e => ForgeError.KeyFile(file, ForgeKeyProblem.Bls(e)))
            case KeyText.Envelope.WrongType(found) =>
              Left(wrongType(file, KeyEnvelopeType.BlsSigningKey, found))
            case KeyText.Envelope.IndefiniteString => Left(indefinite(file))
          })(_.forget())
        )

  /** Every key of `made`, or the first failure, with the keys made beside it erased. */
  private def allOrNone[K](made: Vector[Either[ForgeError, K]])(
      forget: K => Unit
  ): Either[ForgeError, Vector[K]] =
    made.sequence.leftMap { refused =>
      made.foreach(_.foreach(forget))
      refused
    }

  /** A key of each of `from`, made by `make` one after the other, or the first failure: the keys
    * made before it are erased, also when `make` throws.
    */
  private[node] def madeInTurn[E, A, K](from: Vector[A], forget: K => Unit)(
      make: A => Either[E, K]
  ): Either[E, Vector[K]] =
    from.foldM(Vector.empty[K])((made, next) =>
      erasing(() => made.foreach(forget), make(next).map(made :+ _))(_ => true)
    )

  /** The voting keys of a `--shelley-bls-key` file, each with its verification key. A failure to
    * read the file (`BS.readFile`, `Cardano/Node/Protocol/Shelley.hs:332`, cardano-node b004fe0c),
    * which is the reference's `CredentialsReadError`, is [[ForgeKeyProblem.Io]], and nothing else
    * is.
    */
  def loadBlsSigningKeys(file: Path): Either[ForgeError, Vector[VotingKey]] =
    loadBlsSigningKeysWith(file, VotingKey.of)

  /** [[loadBlsSigningKeys]] with the verification key of each derived by `derive`, a seam for the
    * suites.
    */
  private[forge] def loadBlsSigningKeysWith(
      file: Path,
      derive: SecretKey => Either[BlsError, VotingKey]
  ): Either[ForgeError, Vector[VotingKey]] =
    val name = file.toString
    blsSigningKeysRead(name, KeyText.file(file))
      .leftMap(unreadable(name))
      .flatten
      .flatMap(secrets =>
        // a key whose verification key cannot be derived leaves none of them behind, also where
        // the native library throws what is no value of its binding's (a `LinkageError`)
        erasing(
          () => secrets.foreach(_.forget()),
          secrets.traverse(derive).leftMap(e => ForgeError.KeyFile(name, ForgeKeyProblem.Bls(e)))
        )(_ => true)
      )

  /** The KES key as `cardano-cli node key-gen-KES` writes it (the 608-byte period-0 key), or as
    * [[KesFiles]] writes it back after evolving (the same envelope; the period is read off the
    * key), read as bytes.
    */
  def kesSigningKey(file: Path): Either[ForgeError, Sum6KesSigning.SigningKey] =
    kesSigningKeyRead(file.toString, KeyText.file(file)).leftMap(unreadable(file.toString)).flatten

  /** The KES key of the envelope `source` gives, named `file`: none if its bytes cannot be read. */
  private[forge] def kesSigningKeyRead(
      file: String,
      source: KeyText.Source
  ): Either[Throwable, Either[ForgeError, Sum6KesSigning.SigningKey]] =
    keyRead(file, source, KeyEnvelopeType.KesSigningKey)(
      Sum6KesSigning.fromEvolvedPayload,
      ForgeError.KesKey(file, _),
      kesSigningKey(file, _)
    )

  /** The KES key of an envelope's text. */
  private[forge] def kesSigningKey(
      file: String,
      text: String
  ): Either[ForgeError, Sum6KesSigning.SigningKey] =
    for
      raw <- expect(file, text, KeyEnvelopeType.KesSigningKey)
      payload <- byteString(file, raw)
      key <- Sum6KesSigning
        .fromEvolved(payload)
        .leftMap(ForgeError.KesKey(file, _))
    yield key

  /** The text of a KES key file, the cardano-cli envelope around the key at its current period,
    * handed to `use` in native memory that is zeroed when `use` ends; its bytes are those circe's
    * `spaces2` printed of `{"type", "description", "cborHex"}` before (`KeyFilesBytesSuite`).
    */
  def kesEnvelope[A](key: Sum6KesSigning.SigningKey)(use: ByteBuffer => A): A =
    KeyText.written(KesSigningKeyType, KesDescription, Sum6KesSigning.KeyBytes, key.payloadIn(_))(
      use
    )

  private val KesDescription = "KES Signing Key"

  /** What [[KeyText.read]] found in the envelope of a key: the key, made by `make` from the read's
    * buffer, which it copies what it keeps from and the read then zeroes; or the failure the
    * readers of an envelope's text give, through `text` when the byte reader does not take it;
    * outside, a failure to read it.
    */
  private def keyRead[F: Public, K: Public](
      file: String,
      source: KeyText.Source,
      typ: KeyEnvelopeType
  )(
      make: Array[Byte] => Either[F, K],
      failure: F => ForgeError,
      text: String => Either[ForgeError, K]
  ): Either[Throwable, Either[ForgeError, K]] =
    KeyText.read(source, typ.text)(make) match
      case KeyText.Read.Unreadable(cause) => Left(cause)
      case KeyText.Read.NotUtf8(cause) =>
        Right(Left(ForgeError.KeyFile(file, ForgeKeyProblem.NotUtf8(cause))))
      case KeyText.Read.Payload(made)    => Right(made.leftMap(failure))
      case KeyText.Read.WrongType(found) => Right(Left(wrongType(file, typ, found)))
      case KeyText.Read.Other(envelope)  => Right(text(envelope))

  private def unreadable(file: String)(cause: Throwable): ForgeError =
    ForgeError.KeyFile(file, ForgeKeyProblem.Io(cause))

  /** `[[hotVkey, sequence, kesPeriod, sigma], coldVkey]`. */
  def opCert(file: String, text: String): Either[ForgeError, (Header.OpCert, Bytes)] =
    def bad(reason: ForgeKeyProblem) = ForgeError.KeyFile(file, reason)
    for
      raw <- expect(file, text, KeyEnvelopeType.OperationalCertificate)
      root <- cbor(file, raw)
      outer <- root match
        case Value.Arr(xs) if xs.sizeIs == 2 => Right(xs)
        case _ => Left(bad(ForgeKeyProblem.CertificateEnvelope(KeyShape.of(root))))
      parts <- outer(0).value match
        case Value.Arr(xs) if xs.sizeIs == 4 => Right(xs)
        case _ => Left(bad(ForgeKeyProblem.CertificateFields(KeyShape.of(outer(0).value))))
      hot <- fixed(parts(0).value, 32, bad)
      sequence <- uint(parts(1).value, bad)
      period <- uint(parts(2).value, bad)
      sigma <- fixed(parts(3).value, 64, bad)
      cold <- fixed(outer(1).value, 32, bad)
    yield (Header.OpCert(hot, sequence, period, sigma), cold)

  private def fixed(
      v: Value,
      size: Int,
      bad: ForgeKeyProblem => ForgeError
  ): Either[ForgeError, Bytes] =
    v match
      case Value.ByteString(b) if b.size == size => Right(b)
      case _ => Left(bad(ForgeKeyProblem.FixedBytes(size, KeyShape.of(v))))

  private def uint(v: Value, bad: ForgeKeyProblem => ForgeError): Either[ForgeError, BigInt] =
    v match
      case Value.UInt(n) => Right(n)
      case _             => Left(bad(ForgeKeyProblem.UnsignedInteger(KeyShape.of(v))))

  /** The text of a file, or why it is none: bytes that are not UTF-8, which are the file's content
    * (`NotUtf8`), or a failure to read it (`Io`).
    */
  private[forge] def read(p: Path): Either[ForgeError, String] =
    Either
      .catchNonFatal(Files.readString(p))
      .leftMap {
        case malformed: MalformedInputException =>
          ForgeError.KeyFile(p.toString, ForgeKeyProblem.NotUtf8(malformed))
        case other => ForgeError.KeyFile(p.toString, ForgeKeyProblem.Io(other))
      }

  /** Load and cross-check the three files of a pool (a KES key left half-replaced by a crash is put
    * right first, see [[KesFiles.recover]]).
    */
  def load(
      vrfFile: Path,
      kesFile: Path,
      opCertFile: Path,
      blsFile: Option[Path] = None
  ): Either[ForgeError, PoolCredentials] =
    loadWith(vrfFile, kesFile, opCertFile, blsFile, KesFiles.readHot)

  /** [[load]] with the KES key and certificate read by `readHot` and the voting keys by
    * `readVoting`, a seam for the suites.
    */
  private[forge] def loadWith(
      vrfFile: Path,
      kesFile: Path,
      opCertFile: Path,
      blsFile: Option[Path],
      readHot: (Path, Path) => Either[ForgeError, HotCredentials],
      readVoting: Path => Either[ForgeError, Vector[VotingKey]] = loadBlsSigningKeys(_)
  ): Either[ForgeError, PoolCredentials] =
    vrfSigningKey(vrfFile).flatMap { vrf =>
      erasedUnless(
        vrf,
        for
          // the voting keys after the VRF key and before the KES key and the certificate, as
          // `readLeaderCredentialsSingleton` reads them (`Cardano/Node/Protocol/Shelley.hs:187-201`,
          // cardano-node b004fe0c)
          keys <- blsFile.traverse(readVoting).map(_.getOrElse(Vector.empty))
          credentials <- erasedUnless(
            keys,
            for
              hot <- readHot(kesFile, opCertFile)
              credentials = PoolCredentials(
                vrf,
                hot.kes,
                hot.opCert,
                hot.coldVkey,
                keys,
                hot.kesFile
              )
              // credentials that do not belong together are not taken: their KES key is erased too
              _ <- erasedUnless(hot.kes, PoolCredentials.check(credentials))(_ => true)
            yield credentials
          )(_ => true)
        yield credentials
      )(_ => true)
    }

  /** `result`, computed with the VRF key `vrf` read for it, which nothing else holds: the key is
    * erased unless `result` is a value that `keeps` it, so that credentials that are not taken
    * leave no copy of its seed. A computation that throws, whatever it throws, erases the key too,
    * and its `Throwable` is passed on as it came (ERR-4); that is the reason for the suppression.
    */
  private[forge] def erasedUnless[A](
      vrf: Draft03Prover.SigningKey,
      result: => Either[ForgeError, A]
  )(
      keeps: A => Boolean
  ): Either[ForgeError, A] =
    erasing(() => vrf.forget(), result)(keeps)

  /** [[erasedUnless]] for a KES key read for `result`: erased unless `result` keeps it. */
  private[forge] def erasedUnless[A](
      kes: Sum6KesSigning.SigningKey,
      result: => Either[ForgeError, A]
  )(
      keeps: A => Boolean
  ): Either[ForgeError, A] =
    erasing(() => kes.forget(), result)(keeps)

  /** [[erasedUnless]] for the voting keys read for `result`: erased unless `result` keeps them. */
  private[forge] def erasedUnless[A](
      voting: Vector[VotingKey],
      result: => Either[ForgeError, A]
  )(
      keeps: A => Boolean
  ): Either[ForgeError, A] =
    erasing(() => voting.foreach(_.forget()), result)(keeps)

  @SuppressWarnings(Array("org.wartremover.warts.Throw"))
  private def erasing[E, A](forget: () => Unit, result: => Either[E, A])(
      keeps: A => Boolean
  ): Either[E, A] =
    allCatch.either(result) match
      case Right(computed) =>
        if !computed.exists(keeps) then forget()
        computed
      case Left(thrown) =>
        forget()
        throw thrown
