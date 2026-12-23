// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.crypto.pq.jvm

import cats.effect.{ExitCode, IO, IOApp}
import cats.syntax.all.*
import io.circe.{Json, parser}
import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path}
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.crypto.Blake2b
import xyz.kd5ujc.scarab.crypto.pq.{PqKesKey, PqKesScheme}

/** Development tool: signatures and key files the JVM makes for the two ML-DSA-44 KES schemes
  * ([[JvmKesKey]] over [[KesLeafSigner.MlDsa44]]), for gouroboros v0.227.4 to verify: the generator
  * of `fixtures/pq/gouroboros-mldsa-kes` reads the file in its `verify` mode.
  *
  * `tools/runMain xyz.kd5ujc.scarab.crypto.pq.jvm.MlDsaKesCrossCheck <out.json>`
  *
  * For each scheme, three keys from seeds the vectors do not use (Blake2b-256 of a label and the
  * index), each signing a message of its own at every one of the 64 periods: the signature, which
  * gouroboros must accept, at its period and, at the periods 0, 1, 31, 32 and 63, with the key file
  * the key writes there, which gouroboros must read as a key of the scheme at that period with that
  * root that signs the same bytes; and, refused, the signature at the next period, under the next
  * key's root, and with its last byte flipped. It prints the number of cases.
  */
object MlDsaKesCrossCheck extends IOApp:
  private val schemes = Vector(
    PqKesScheme.Sum6MlDsa44 -> "sum6-ml-dsa-44",
    PqKesScheme.HashedCompactSum6MlDsa44 -> "hashed-compact-sum6-ml-dsa-44"
  )
  private val withFiles = Set(0, 1, 31, 32, 63)

  private def seed(index: Int): Bytes =
    Blake2b.hash256.hash(Bytes.wrap(s"scarab ml-dsa kes cross-check $index".getBytes("UTF-8")))

  private def message(index: Int, period: Int): Bytes =
    Bytes.wrap(s"scarab ml-dsa kes cross-check key $index period $period".getBytes("UTF-8"))

  private def got[E, A](what: String)(result: Either[E, A]): IO[A] =
    result.fold(e => IO.raiseError(new IllegalStateException(s"$what: $e")), IO.pure)

  private def flipped(signature: Bytes): Bytes =
    val in = signature.toArray
    Bytes.wrap(in.updated(in.length - 1, (in(in.length - 1) ^ 0x01).toByte))

  private def made(
      name: String,
      root: Bytes,
      period: Int,
      message: Bytes,
      signature: Bytes,
      keyFile: Option[Bytes],
      expected: String
  ): Json =
    Json.obj(
      "scheme" -> Json.fromString(name),
      "root" -> Json.fromString(root.hex),
      "period" -> Json.fromInt(period),
      "message" -> Json.fromString(message.hex),
      "signature" -> Json.fromString(signature.hex),
      "key_file_cbor" -> Json.fromString(keyFile.fold("")(_.hex)),
      "expected" -> Json.fromString(expected)
    )

  /** The `cborHex` of the key file `key` writes. */
  private def keyFile(key: JvmKesKey): IO[Bytes] =
    IO.blocking(key.envelope { buffer =>
      val out = new Array[Byte](buffer.remaining)
      buffer.get(out)
      new String(out, StandardCharsets.UTF_8)
    }).flatMap(text =>
      got("the key file")(
        parser
          .parse(text)
          .flatMap(_.hcursor.get[String]("cborHex"))
          .leftMap(_.toString)
          .flatMap(Bytes.fromHex(_).leftMap(_.toString))
      )
    )

  /** The cases of key `index` of `scheme`, `next` the root of another key. */
  private def cases(
      leaf: FnDsaLeafSigner,
      scheme: PqKesScheme,
      name: String,
      index: Int,
      next: Bytes
  ): IO[Vector[Json]] =
    IO.blocking(JvmKesKey.generated(new JvmCalls, leaf, scheme, seed(index)))
      .flatMap(got("the key"))
      .flatMap { key =>
        val root = key.verificationKey
        (0 until PqKesKey.Periods).toVector.flatTraverse { period =>
          val m = message(index, period)
          for
            signature <- IO.blocking(key.sign(m)).flatMap(got(s"the signature at $period"))
            file <- if withFiles(period) then keyFile(key).map(Some(_)) else IO.pure(None)
            _ <- IO
              .blocking(key.evolveTo(period + 1))
              .flatMap(got(s"the evolution from $period"))
              .whenA(period + 1 < PqKesKey.Periods)
          yield Vector(
            made(name, root, period, m, signature, file, "valid"),
            made(name, next, period, m, signature, None, "invalid"),
            made(name, root, period, m, flipped(signature), None, "invalid")
          ) ++ Option
            .when(period + 1 < PqKesKey.Periods)(
              made(name, root, period + 1, m, signature, None, "invalid")
            )
            .toVector
        }
      }

  def run(args: List[String]): IO[ExitCode] =
    args match
      case out :: Nil =>
        for
          leaf <- FnDsaLeafSigner.Jvm.make[IO]
          all <- schemes.flatTraverse { (scheme, name) =>
            (0 until 3).toVector.flatTraverse { index =>
              got("the next key")(
                JvmKesKey.generated(new JvmCalls, leaf, scheme, seed((index + 1) % 3))
              ).flatMap(next => cases(leaf, scheme, name, index, next.verificationKey))
            }
          }
          _ <- IO.blocking(
            Files.writeString(
              Path.of(out),
              Json.obj("cases" -> Json.fromValues(all)).spaces2,
              StandardCharsets.UTF_8
            )
          )
          _ <- IO.println(s"${all.size} cases written to $out")
        yield ExitCode.Success
      case _ =>
        IO.println("usage: MlDsaKesCrossCheck <out.json>").as(ExitCode(2))
