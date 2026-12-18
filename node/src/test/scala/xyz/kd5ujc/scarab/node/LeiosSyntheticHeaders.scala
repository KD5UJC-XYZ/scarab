// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node

import java.nio.file.Path
import scala.jdk.CollectionConverters.*
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.consensus.leios.AnnouncingHeader
import xyz.kd5ujc.scarab.ledger.{EbAnnouncement, LeiosExtension, LeiosHeader}
import xyz.kd5ujc.scarab.protocol.{EbHash, HfcHeader}

/** Announcing headers made from the public Leios testnet's announcing header 64849
  * (`fixtures/leios/testnet/headers-notable.tsv`, provenance in its README): the same header at
  * another slot, by another pool's key, announcing another endorser block, with bytes and a hash of
  * its own, which nothing decodes or verifies. A relay passes a header's bytes on unread, so these
  * stand for as many headers as a test needs.
  */
object LeiosSyntheticHeaders:
  /** An announcement: its header's id, slot, pool, endorser block and size. */
  final case class Announced(id: Int, slot: BigInt, pool: Int, eb: Int, size: BigInt)

  /** The fixture's announcing header. */
  lazy val base: LeiosHeader =
    val source = Path.of("fixtures/leios/testnet/headers-notable.tsv")
    val envelope = java.nio.file.Files
      .readAllLines(source)
      .asScala
      .filter(l => l.nonEmpty && !l.startsWith("#"))
      .map(_.split('\t'))
      .collectFirst { case cols if cols(0) == "announcing" => cols(5) }
      .toRight("no announcing header")
      .flatMap(hex => Bytes.fromHex(hex).left.map(_.message))
    envelope.flatMap(HfcHeader.decode(_).left.map(_.toString)) match
      case Right(HfcHeader.Dijkstra(raw)) =>
        LeiosHeader.decode(raw).fold(e => throw new AssertionError(e.message), identity)
      case other => throw new AssertionError(s"unexpected header: $other")

  /** 32 bytes naming `n` under `tag`. */
  def tagged(tag: Int, n: Int): Bytes =
    Bytes.fromArray(
      Array.tabulate[Byte](32)(i =>
        if i == 0 then tag.toByte else if i < 28 then 0.toByte else (n >>> (8 * (31 - i))).toByte
      )
    )

  def ebHash(n: Int): EbHash = EbHash.fromBytes(tagged(0x40, n))

  /** The header of `a`: its body holds no certificate. */
  def header(a: Announced): LeiosHeader =
    base.copy(
      raw = tagged(0x10, a.id),
      hash = tagged(0x20, a.id),
      slot = a.slot,
      issuerVkey = tagged(0x30, a.pool),
      leios = base.leios.copy(extension =
        LeiosExtension.Present(
          blockBodyContainsLeiosCert = false,
          announcement = Some(EbAnnouncement(ebHash(a.eb), a.size.toLong))
        )
      )
    )

  def announcing(a: Announced): AnnouncingHeader =
    AnnouncingHeader
      .of(header(a))
      .getOrElse(throw new AssertionError("the header announces nothing"))
