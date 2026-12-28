// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.scalus.ledger

import cats.syntax.all.*
import java.io.{BufferedInputStream, ByteArrayOutputStream, InputStream}
import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path}
import java.util.zip.GZIPInputStream
import scala.annotation.tailrec
import scala.util.Using
import xyz.kd5ujc.scarab.codec.DomainError

/** Closed error algebra for `scalus-ledger-eval` fixture reading and cross-check bridging. */
enum EvalProblem extends DomainError:
  case ArchiveIo(path: Path, cause: Throwable)
  case MalformedTar(detail: String)
  case DecodeFailure(what: String, detail: String)
  case BridgeUnsupported(what: String, detail: String)
  case ExecutionError(what: String, cause: Throwable)

  def message: String = this match
    case ArchiveIo(path, cause)       => s"cannot read archive $path: $cause"
    case MalformedTar(detail)         => s"malformed tar archive: $detail"
    case DecodeFailure(what, detail)  => s"decode failed ($what): $detail"
    case BridgeUnsupported(what, why) => s"bridge unsupported ($what): $why"
    case ExecutionError(what, cause)  => s"execution failed ($what): $cause"

/** Minimal pure-JDK USTAR `.tar.gz` reader for Dugite conformance archives (no extra archive
  * dependency required).
  */
object TarGzReader:
  private val BlockSize = 512

  /** Read every regular file entry in a `.tar.gz` archive into `(normalizedPath, bytes)`. */
  def readAll(archive: Path): Either[EvalProblem, Vector[(String, Array[Byte])]] =
    Either
      .catchOnly[Throwable] {
        Using.Manager { use =>
          val raw = use(Files.newInputStream(archive))
          val buf = use(new BufferedInputStream(raw, 65536))
          val gz = use(new GZIPInputStream(buf, 65536))
          readEntries(gz)
        }.get
      }
      .leftMap(EvalProblem.ArchiveIo(archive, _))
      .flatten

  private def readExact(in: InputStream, count: Int): Either[EvalProblem, Option[Array[Byte]]] =
    val out = new Array[Byte](count)
    @tailrec def loop(offset: Int): Either[EvalProblem, Option[Array[Byte]]] =
      if offset >= count then Right(Some(out))
      else
        val n = in.read(out, offset, count - offset)
        if n < 0 then
          if offset == 0 then Right(None)
          else Left(EvalProblem.MalformedTar(s"unexpected EOF after $offset of $count bytes"))
        else loop(offset + n)
    loop(0)

  private def skipExact(in: InputStream, count: Long): Either[EvalProblem, Unit] =
    val buf = new Array[Byte](4096)
    @tailrec def loop(remaining: Long): Either[EvalProblem, Unit] =
      if remaining <= 0L then Right(())
      else
        val want = math.min(remaining, buf.length.toLong).toInt
        val n = in.read(buf, 0, want)
        if n < 0 then Left(EvalProblem.MalformedTar(s"unexpected EOF skipping $remaining bytes"))
        else loop(remaining - n)
    loop(count)

  private def readBytes(in: InputStream, count: Long): Either[EvalProblem, Array[Byte]] =
    if count > Int.MaxValue then
      Left(EvalProblem.MalformedTar(s"entry size $count exceeds Int.MaxValue"))
    else
      val target = count.toInt
      val baos = new ByteArrayOutputStream(target)
      val buf = new Array[Byte](8192)
      @tailrec def loop(remaining: Int): Either[EvalProblem, Array[Byte]] =
        if remaining <= 0 then Right(baos.toByteArray)
        else
          val n = in.read(buf, 0, math.min(remaining, buf.length))
          if n < 0 then Left(EvalProblem.MalformedTar(s"unexpected EOF with $remaining bytes left"))
          else
            baos.write(buf, 0, n)
            loop(remaining - n)
      loop(target)

  private def cString(header: Array[Byte], offset: Int, length: Int): String =
    var end = offset
    val limit = offset + length
    while end < limit && header(end) != 0 do end += 1
    new String(header, offset, end - offset, StandardCharsets.US_ASCII)

  private def parseOctal(header: Array[Byte], offset: Int, length: Int): Either[EvalProblem, Long] =
    val raw = cString(header, offset, length).trim
    if raw.isEmpty then Right(0L)
    else
      Either
        .catchOnly[NumberFormatException](java.lang.Long.parseLong(raw, 8))
        .leftMap(e => EvalProblem.MalformedTar(s"invalid octal size '$raw': ${e.getMessage}"))

  private def isZeroBlock(block: Array[Byte]): Boolean =
    var i = 0
    while i < block.length do
      if block(i) != 0 then return false
      i += 1
    true

  private def readEntries(in: InputStream): Either[EvalProblem, Vector[(String, Array[Byte])]] =
    val acc = Vector.newBuilder[(String, Array[Byte])]
    @tailrec def loop(): Either[EvalProblem, Vector[(String, Array[Byte])]] =
      readExact(in, BlockSize) match
        case Left(err)   => Left(err)
        case Right(None) => Right(acc.result())
        case Right(Some(header)) =>
          if isZeroBlock(header) then Right(acc.result())
          else
            val name = cString(header, 0, 100)
            val prefix = cString(header, 345, 155)
            val fullName = (if prefix.nonEmpty then s"$prefix/$name" else name).stripPrefix("./")
            val typeFlag = header(156).toChar
            parseOctal(header, 124, 12) match
              case Left(err) => Left(err)
              case Right(size) =>
                val padding = (BlockSize - (size % BlockSize)) % BlockSize
                val isRegular = typeFlag == '0' || typeFlag == '\u0000'
                if isRegular then
                  readBytes(in, size).flatMap(data => skipExact(in, padding).as(data)) match
                    case Left(err) => Left(err)
                    case Right(data) =>
                      acc += (fullName -> data)
                      loop()
                else
                  skipExact(in, size + padding) match
                    case Left(err) => Left(err)
                    case Right(()) => loop()
    loop()
