// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.storage

import scala.collection.immutable.SortedMap
import munit.FunSuite
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.consensus.Praos2
import xyz.kd5ujc.scarab.ledger.state.{BlockIssuer, Hash32, KeyHash, VocabError, Word64}

import NodeCodecs.given

/** The pools' last operational certificates as a snapshot's sidecar holds them
  * ([[SnapshotSidecar.Chain.InShelley]]): the map with entries and without comes back as written,
  * and the empty one is a count alone.
  */
class LastOpCertCodecSuite extends FunSuite:
  private def get[A](e: Either[Any, A]): A = e.fold(why => fail(why.toString), identity)

  private def pool(tag: Int): KeyHash[BlockIssuer] =
    get(KeyHash.fromBytes[BlockIssuer](Bytes(Vector.fill(28)(tag.toByte))))

  private def certificate(tag: Int, period: Long): Praos2.LastOpCert =
    Praos2.LastOpCert(
      get(Hash32.fromBytes(Bytes(Vector.fill(32)(tag.toByte)))),
      get(Word64.fromBigInt(VocabError.Kind.KesPeriod, BigInt(period)))
    )

  private val codec = summon[Codec[Praos2.LastOpCerts]]

  test("the last certificates of pools come back as they were written") {
    val certs: Praos2.LastOpCerts =
      Praos2.LastOpCerts.empty ++ SortedMap(
        pool(3) -> certificate(9, 0),
        pool(1) -> certificate(7, 62),
        pool(2) -> certificate(7, Long.MaxValue)
      )(using cats.Order[KeyHash[BlockIssuer]].toOrdering)
    val written = Codec.encode(certs)(using codec)
    assertEquals(Codec.decode(written)(using codec), Right(certs))
    // 28 bytes of key, 32 of hot key and 8 of period for each pool, with their lengths
    assert(written.length < 3 * (28 + 32 + 8 + 8), written.length)
  }

  test("no certificate, the state of every file written before and of every other protocol") {
    val written = Codec.encode(Praos2.LastOpCerts.empty)(using codec)
    assertEquals(written.length, 1)
    assertEquals(Codec.decode(written)(using codec), Right(Praos2.LastOpCerts.empty))
  }
