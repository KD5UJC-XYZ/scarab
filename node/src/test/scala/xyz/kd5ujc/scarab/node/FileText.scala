// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node

import io.circe.Json
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path}
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.ledger.{ConfigError, LedgerRelay}
import xyz.kd5ujc.scarab.ledger.json.{AesonFile, NativeJson}
import xyz.kd5ujc.scarab.network.selection.LedgerPeerSnapshot
import xyz.kd5ujc.scarab.protocol.ReferenceBuild

/** The readers of a file's bytes, given the file as text (its UTF-8 bytes). */
object FileText:
  def utf8(text: String): Bytes = Bytes.fromArray(text.getBytes(UTF_8))

  /** A genesis file's value as the node reads it ([[AesonFile]]), or the refusal, input after the
    * value included.
    */
  def genesisJson(path: Path): Either[NativeJson.DecodeError, Json] =
    AesonFile.read(Bytes.fromArray(Files.readAllBytes(path))).flatMap(r => r.finish(r.json))

  def parseTopology(text: String): Either[ConfigError, Topology] = Topology.parse(utf8(text))

  def decodeSnapshot(text: String)(using
      ReferenceBuild
  ): PeerSnapshot.Result[LedgerPeerSnapshot[LedgerRelay]] =
    PeerSnapshot.decode(utf8(text))
