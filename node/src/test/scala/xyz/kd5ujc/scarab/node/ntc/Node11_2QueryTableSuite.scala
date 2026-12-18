// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node.ntc

import munit.FunSuite
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.ledger.state.{Conway, ShelleyBasedEra}
import xyz.kd5ujc.scarab.protocol.{NtcVersion, StateLayout}
import xyz.kd5ujc.scarab.protocol.LocalStateQuery.QueryPrefix

import NtcQueryPrefix.{Level, Refusal}

/** The ledger queries cardano-node 11.2.4 reads at version 23 ([[QueryTable.Node11_2]]): its
  * `decodeShelleyQuery` (`Shelley/Ledger/Query.hs:810-889`, ouroboros-consensus 88ae3dbc) has no
  * case for tags 4, 5 and 21, fails on `GetLedgerPeerSnapshot` without its peer kind (`:875-877`),
  * and reads every other query as 11.1's (82ecba32 `:944-998`), the Leios build's tags 40 and 41
  * refused.
  */
class Node11_2QueryTableSuite extends FunSuite:
  import BlockQuery.*

  private def hex(s: String): Bytes = Bytes.fromHex(s).fold(e => fail(e.toString), identity)

  /** `[0, [0, [era, q]]]`: a ledger query of `era`. */
  private def inEra(era: QueryEra, q: String): Bytes = hex(f"8200820082${era.index}%02x" + q)

  private def decode(raw: Bytes) = NtcQuery.decode(raw, QueryTable.Node11_2, NtcVersion.V23)

  private val shelleyBased = QueryEra.values.toVector.filter(_ != QueryEra.Byron)

  /** A ledger query's tag as CBOR writes an unsigned integer. */
  private def tagHex(tag: Int): String = if tag < 24 then f"$tag%02x" else f"18$tag%02x"

  test("the 11.2 layout selects this table at version 23, 11.1's at 16 to 22") {
    NtcVersion.All.foreach { v =>
      val expected = if v == NtcVersion.V23 then QueryTable.Node11_2 else QueryTable.Node11_1
      assertEquals(QueryTable.of(StateLayout.Node11_2, v), expected, v.toString)
    }
  }

  test("tags 4, 5 and 21 are refused as unknown, in every era") {
    shelleyBased.foreach { era =>
      Vector(4 -> "8104", 5 -> "8105", 21 -> "821580").foreach { (tag, q) =>
        assertEquals(decode(inEra(era, q)), Left(NtcQuery.Error.UnknownTag("ledger query", tag)))
      }
    }
  }

  test("GetLedgerPeerSnapshot needs its peer kind, and is read with it") {
    shelleyBased.foreach { era =>
      assertEquals(decode(inEra(era, "811822")), Left(NtcQuery.Error.PeerKindRequired))
    }
    assertEquals(
      decode(inEra(QueryEra.Conway, "82182201")),
      Right(
        NtcQuery.IfCurrent(
          ShelleyBasedEra.SConway,
          GetLedgerPeerSnapshot[Conway](LedgerPeerKind.Big)
        )
      )
    )
    assertEquals(
      decode(inEra(QueryEra.Conway, "82182200")),
      Right(
        NtcQuery.IfCurrent(
          ShelleyBasedEra.SConway,
          GetLedgerPeerSnapshot[Conway](LedgerPeerKind.All)
        )
      )
    )
  }

  test(
    "the Leios build's GetStakePoolState and GetLeiosCommittee are refused, as 11.1 refuses them"
  ) {
    shelleyBased.foreach { era =>
      assertEquals(
        decode(inEra(era, "83182880f5")),
        Left(NtcQuery.Error.UnknownTag("ledger query", 40))
      )
      assertEquals(
        decode(inEra(era, "811829")),
        Left(NtcQuery.Error.UnknownTag("ledger query", 41))
      )
    }
  }

  test("inside GetCBOR the table holds too") {
    assertEquals(
      decode(inEra(QueryEra.Conway, "8209" + "8209" + "8104")),
      Left(NtcQuery.Error.UnknownTag("ledger query", 4))
    )
    assertEquals(
      decode(inEra(QueryEra.Conway, "8209" + "811822")),
      Left(NtcQuery.Error.PeerKindRequired)
    )
    assertEquals(
      decode(inEra(QueryEra.Conway, "8209" + "82182201")),
      Right(
        NtcQuery.IfCurrent(
          ShelleyBasedEra.SConway,
          GetCBOR(GetLedgerPeerSnapshot[Conway](LedgerPeerKind.Big))
        )
      )
    )
  }

  test("every other query, in every era, reads as 11.1's decoder reads it") {
    val arguments = Vector("", "80", "00", "f6", "8100", "d9010280")
    val queries = for
      era <- shelleyBased
      tag <- 0 to 45
      args <- arguments.map(Vector(_)) ++ Vector(Vector("80", "f5"), Vector("80", "80", "80"))
      body = args.filter(_.nonEmpty)
      if !Set(4, 5, 21)(tag) && !(tag == 34 && body.isEmpty)
      q = f"${0x81 + body.size}%02x" + tagHex(tag) + body.mkString
      wrapped <- Vector(q, "8209" + q)
    yield (era, wrapped)
    queries.foreach { (era, q) =>
      val raw = inEra(era, q)
      assertEquals(decode(raw), NtcQuery.decode(raw), s"$era $q")
    }
  }

  /** Each ledger query the table reads, whole, with one argument of each that takes any, as
    * `NtcQueryPrefixSuite` builds them (an empty set, tagged where `fromCBOR` reads it; a pool's
    * key hash; a peer kind).
    */
  private val readable: Vector[String] = Vector(
    "8100",
    "8101",
    "8202d9010280",
    "8103",
    "820680",
    "8107",
    "8108",
    "820a80",
    "810b",
    "810c",
    "810d",
    "810e",
    "820f80",
    "8110",
    "8211d9010280",
    "8112",
    "821380",
    "821480",
    "8216d9010280",
    "8117",
    "811818",
    "821819d9010280",
    "82181a80",
    "84181bd9010280d901028080",
    "82181c80",
    "81181d",
    "82181e80",
    "82181f80",
    "811820",
    "811821",
    "82182200",
    "82182201",
    "821823581c" + "ab" * 28,
    "82182480",
    "811825",
    "811826",
    "82182780"
  )

  test("every query the table keeps is read, in Conway and Dijkstra, as 11.1's decoder reads it") {
    for
      era <- Vector(QueryEra.Conway, QueryEra.Dijkstra)
      q <- readable
      wrapped <- Vector(q, "8209" + q)
    do
      val raw = inEra(era, wrapped)
      assert(decode(raw).isRight, s"$era $wrapped: ${decode(raw)}")
      assertEquals(decode(raw), NtcQuery.decode(raw), s"$era $wrapped")
  }

  test("a prefix: the table refuses the removed queries and the Leios build's added ones") {
    def prefix(table: QueryTable, q: String) =
      NtcQueryPrefix.prefix(inEra(QueryEra.Conway, q))(using table)
    Vector(
      "8104" -> (1, 4),
      "8105" -> (1, 5),
      "8215" -> (2, 21),
      "811822" -> (1, 34),
      "831828" -> (3, 40),
      "811829" -> (1, 41)
    ).foreach { case (q, (size, tag)) =>
      assertEquals(
        prefix(QueryTable.Node11_2, q),
        QueryPrefix.Refused(Refusal.Constructor(Level.Ledger, size, tag)),
        q
      )
    }
    Vector("8100", "8103", "8218", "8209" + "8103").foreach { q =>
      assertEquals(prefix(QueryTable.Node11_2, q), prefix(QueryTable.Node11_1, q), q)
    }
    assertEquals(prefix(QueryTable.Node11_2, "8209" + "8104"), prefix(QueryTable.Node11_2, "8104"))
    Vector("821822", "8209" + "821822").foreach { q =>
      assertEquals(prefix(QueryTable.Node11_2, q), QueryPrefix.Short, q)
    }
  }

  test("a session's reader follows the table") {
    assertEquals(
      NtcQuery.readerFor(QueryTable.Node11_2).prefixOf(inEra(QueryEra.Conway, "8104")),
      QueryPrefix.Refused(Refusal.Constructor(Level.Ledger, 1, 4))
    )
  }

  test("the top-level queries read as at version 23 of the other tables") {
    (Vector("8101", "8102", "8103", "8104").map(hex) :+ inEra(QueryEra.Conway, "8100")).foreach {
      raw =>
        assertEquals(
          decode(raw),
          NtcQuery.decode(raw, QueryTable.Node11_1, NtcVersion.V23),
          raw.toString
        )
    }
  }
