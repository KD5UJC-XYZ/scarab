// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node

import munit.FunSuite
import xyz.kd5ujc.scarab.ledger.{ConfigProblem, TopologyNumberField}
import xyz.kd5ujc.scarab.ledger.json.{JsonKind, NumberError, Scientific}
import xyz.kd5ujc.scarab.network.selection.{AfterSlot, UseLedgerPeers}

/** The topology's numbers read as `FromJSON (NetworkTopology UseBootstrapPeers PeerTrustable)`
  * reads them (#1552). The instances are the same at the three network revisions the builds link,
  * ouroboros-network c45735a5 (11.1), 4646039f (11.2) and 2f1c154f (Leios), and none bounds an
  * exponent (`withBoundedScientific`), so the topology reads the same under every build:
  *   - the valencies, `HotValency` and `WarmValency`, an `Int` each
  *     (`State/LocalRootPeers.hs:78-87`; `OrphanInstances.hs:147-158, 274-281` at c45735a5), with
  *     `o .: "valency" <|> o .: "hotValency"` and `o .:? "warmValency" .!= WarmValency v`;
  *   - `useLedgerAfterSlot`, any JSON number compared with 0 and `floor` ed into a `SlotNo`
  *     (`OrphanInstances.hs:214, 249-256` at c45735a5);
  *   - a relay's `port`, `parseMaybe (o .: "port")` of an `Int`, without which the relay is an SRV
  *     name (`RelayAccessPoint.hs:64-85` at c45735a5).
  *
  * Before #1552 they were read through Circe, which reads a number written as a string, refuses an
  * exponent past 2^64 that aeson wraps, and held a valency as a 32-bit `Int`.
  */
class TopologyReadersSuite extends FunSuite:
  private def topology(localRoots: String, extra: String = "") =
    Topology
      .parse(s"""{"localRoots": [$localRoots], "publicRoots": []$extra}""")
      .left
      .map(_.problem)

  private val point = """{"address": "10.0.0.1", "port": 3001}"""

  private def group(fields: String) = s"""{"accessPoints": [$point]$fields}"""

  private def valencies(fields: String) =
    topology(group(fields)).map(_.localRoots.map(g => (g.hotValency, g.warmValency)))

  private def refused(field: TopologyNumberField, cause: NumberError) =
    Left(ConfigProblem.TopologyNumber(field, cause))

  test("valency is read before hotValency, which a valency FromJSON Int refuses falls back to") {
    assertEquals(valencies(""", "valency": 2, "hotValency": 3"""), Right(Vector(2L -> 2L)))
    // a malformed hotValency beside a valency that reads is never read
    assertEquals(valencies(""", "valency": 2, "hotValency": "x""""), Right(Vector(2L -> 2L)))
    Vector("\"2\"", "null", "2.5", "true", "9223372036854775808").foreach(bad =>
      assertEquals(
        valencies(s""", "valency": $bad, "hotValency": 3"""),
        Right(Vector(3L -> 3L)),
        bad
      )
    )
    // the refusal is hotValency's: missing, or its own cause
    assertEquals(valencies(""", "valency": "2""""), Left(ConfigProblem.MissingValency))
    assertEquals(valencies(""), Left(ConfigProblem.MissingValency))
    assertEquals(
      valencies(""", "valency": "2", "hotValency": "3""""),
      refused(TopologyNumberField.HotValency, NumberError.TypeMismatch(JsonKind.String))
    )
    assertEquals(
      valencies(""", "hotValency": null"""),
      refused(TopologyNumberField.HotValency, NumberError.TypeMismatch(JsonKind.Null))
    )
  }

  test("a valency is the reference's 64-bit Int: any sign, any notation, the exponent wrapping") {
    Vector(
      "2" -> 2L,
      "2.0" -> 2L,
      "0.2e1" -> 2L,
      "2e18446744073709551616" -> 2L,
      "-1" -> -1L,
      "0" -> 0L,
      "9223372036854775807" -> Long.MaxValue,
      "-9223372036854775808" -> Long.MinValue
    ).foreach((text, n) =>
      assertEquals(valencies(s""", "hotValency": $text"""), Right(Vector(n -> n)), text)
    )
    assertEquals(
      valencies(""", "hotValency": 9223372036854775808"""),
      refused(
        TopologyNumberField.HotValency,
        NumberError.NotInt(Scientific(BigInt("9223372036854775808"), 0))
      )
    )
    assertEquals(
      valencies(""", "hotValency": 2.5"""),
      refused(TopologyNumberField.HotValency, NumberError.NotInt(Scientific(25, -1)))
    )
  }

  test("warmValency: absent or null is the hot valency; anything else is an Int or refused") {
    assertEquals(valencies(""", "hotValency": 2"""), Right(Vector(2L -> 2L)))
    assertEquals(valencies(""", "hotValency": 2, "warmValency": null"""), Right(Vector(2L -> 2L)))
    assertEquals(
      valencies(""", "hotValency": 2, "warmValency": 5e18446744073709551616"""),
      Right(Vector(2L -> 5L))
    )
    assertEquals(
      valencies(""", "hotValency": 2, "warmValency": "3""""),
      refused(TopologyNumberField.WarmValency, NumberError.TypeMismatch(JsonKind.String))
    )
  }

  private def fitted(fields: String) =
    val parsed = Topology
      .parse(s"""{"localRoots": [${group(fields)}], "publicRoots": []}""")
      .fold(e => fail(e.message), identity)
    val roots = PeerNetwork.roots(Nil, Some(parsed))
    (
      roots.local.map(g => (g.hot, g.warm)),
      xyz.kd5ujc.scarab.network.selection.LocalRoots
        .fromGroups(
          NodeRootProvider.localGroupsFromCache(
            roots.local,
            LocalRootDnsCache.empty[NodeRootProvider.LocalDnsKey, NodeRootProvider.Addr]
          )
        )
        .groups
        .map(g => (g.hot.value, g.warm.value))
    )

  test("valencies beyond 32 bits reach the governor whole, and fromGroups fits them at 64 bits") {
    assertEquals(
      fitted(""", "hotValency": 9223372036854775807"""),
      (List(Long.MaxValue -> Long.MaxValue), Vector(1 -> 1))
    )
    // a negative valency drops the group, as the reference's `w' > 0 && h' > 0` does, however its
    // low 32 bits read
    Vector(
      """, "hotValency": -4294967295""",
      """, "hotValency": -2147483649""",
      """, "hotValency": 1, "warmValency": -4294967295""",
      """, "hotValency": 4294967296, "warmValency": -4294967295"""
    ).foreach(fields => assertEquals(fitted(fields)._2, Vector.empty, fields))
  }

  private def ledger(value: String) =
    topology("", s""", "useLedgerAfterSlot": $value""").map(_.useLedgerAfterSlot)

  private def after(slot: BigInt) = Right(UseLedgerPeers.Use(AfterSlot.After(slot)))

  test("useLedgerAfterSlot: a positive number is after the slot floor makes of it, a Word64") {
    assertEquals(ledger("5"), after(5))
    assertEquals(ledger("5.9"), after(5))
    assertEquals(ledger("0.5"), after(0))
    assertEquals(ledger("1e-999999999"), after(0))
    assertEquals(ledger("5e18446744073709551616"), after(5))
    assertEquals(ledger("18446744073709551615"), after(BigInt("18446744073709551615")))
    assertEquals(ledger("18446744073709551615.9"), after(BigInt("18446744073709551615")))
    assertEquals(ledger("1e19"), after(BigInt("10000000000000000000")))
    assertEquals(ledger("123456789e-5"), after(1234))
  }

  test("useLedgerAfterSlot from 2^64 up, whose floor the reference wraps, is refused") {
    // an Improvement of the silent wrap (REF-2 (c)), as row 23 of #474 makes the port's a refusal;
    // `1e999999999` is compared without expanding the number
    Vector(
      "18446744073709551616" -> Scientific(BigInt("18446744073709551616"), 0),
      "18446744073709551616.5" -> Scientific(BigInt("184467440737095516165"), -1),
      "18446744073709551621" -> Scientific(BigInt("18446744073709551621"), 0),
      "1e20" -> Scientific(1, 20),
      "1e64" -> Scientific(1, 64),
      "1e999999999" -> Scientific(1, 999999999)
    ).foreach((text, value) =>
      assertEquals(
        ledger(text),
        refused(TopologyNumberField.UseLedgerAfterSlot, NumberError.FloorBeyondWord64(value)),
        text
      )
    )
  }

  test("useLedgerAfterSlot: 0 is always, a negative number never, absent or null off") {
    assertEquals(ledger("0"), Right(UseLedgerPeers.Use(AfterSlot.Always)))
    assertEquals(ledger("-0"), Right(UseLedgerPeers.Use(AfterSlot.Always)))
    assertEquals(ledger("0e5"), Right(UseLedgerPeers.Use(AfterSlot.Always)))
    Vector("-1", "-0.5", "-1e999999999", "-1e-999999999").foreach(text =>
      assertEquals(ledger(text), Right(UseLedgerPeers.Disabled), text)
    )
    assertEquals(ledger("null"), Right(UseLedgerPeers.Disabled))
    assertEquals(topology("").map(_.useLedgerAfterSlot), Right(UseLedgerPeers.Disabled))
  }

  test("useLedgerAfterSlot: a value that is not a number is refused, a numeric string among them") {
    Vector(
      "\"5\"" -> JsonKind.String,
      "true" -> JsonKind.Boolean,
      "{}" -> JsonKind.Object,
      "[]" -> JsonKind.Array
    ).foreach((text, kind) =>
      assertEquals(
        ledger(text),
        refused(TopologyNumberField.UseLedgerAfterSlot, NumberError.TypeMismatch(kind)),
        text
      )
    )
  }

  private def relay(point: String) =
    topology(s"""{"accessPoints": [$point], "hotValency": 1}""").map(t =>
      t.localRoots.flatMap(_.accessPoints.map {
        case RelayAccessPoint.Srv(name) => Right(name.value)
        case point                      => Left(point.toString)
      })
    )

  test("a relay's port is an Int; a port FromJSON Int refuses, or none, makes an SRV name") {
    assertEquals(
      relay("""{"address": "10.0.0.1", "port": 3001}"""),
      Right(Vector(Left("10.0.0.1:3001")))
    )
    assertEquals(
      relay("""{"address": "relay.example", "port": 3001e18446744073709551616}"""),
      Right(Vector(Left("relay.example.:3001")))
    )
    assertEquals(
      relay("""{"address": "relay.example", "port": 3001.0}"""),
      Right(Vector(Left("relay.example.:3001")))
    )
    Vector(
      "",
      """, "port": null""",
      """, "port": "3001"""",
      """, "port": 3001.5""",
      """, "port": 9223372036854775808""",
      """, "port": true"""
    )
      .foreach(port =>
        assertEquals(
          relay(s"""{"address": "relay.example"$port}"""),
          Right(Vector(Right("relay.example."))),
          port
        )
      )
    // whatever the address, an IP address among them, as the reference makes it an SRV domain
    assertEquals(
      relay("""{"address": "10.0.0.1", "port": "3001"}"""),
      Right(Vector(Right("10.0.0.1.")))
    )
    // the bootstrap peers are relays too
    assertEquals(
      Topology
        .parse(
          """{"localRoots": [], "publicRoots": [], "bootstrapPeers": [{"address": "boot.example", "port": "3001"}]}"""
        )
        .map(_.bootstrapPeers.toVector.flatten.collect { case RelayAccessPoint.Srv(name) =>
          name.value
        }),
      Right(Vector("boot.example."))
    )
  }

  test("an SRV name is kept as written, a dot appended, even one that is not a valid DNS name") {
    // `RelayAccessSRVDomain (fullyQualified addr)` (`RelayAccessPoint.hs:70-71, 83-85`, c45735a5):
    // the topology loads, and only the name's lookup fails (#1552)
    Vector(
      """{"address": "relay..example", "port": "3001"}""" -> "relay..example.",
      """{"address": "relay..example"}""" -> "relay..example.",
      """{"address": "-bad_name", "port": null}""" -> "-bad_name.",
      """{"address": "srv.example."}""" -> "srv.example.",
      """{"address": ""}""" -> "."
    ).foreach((point, name) => assertEquals(relay(point), Right(Vector(Right(name))), point))
  }

  test(
    "a domain with a port is kept as written, a dot appended, as a local, public or bootstrap root"
  ) {
    // `RelayAccessDomain (fullyQualified address) port` (`RelayAccessPoint.hs:78-85` at
    // c45735a5): no name is refused, and only its lookup fails (#1555)
    val names = Vector(
      "relay..example" -> "relay..example.",
      "relay_1.example" -> "relay_1.example.",
      "-a.example" -> "-a.example.",
      "has space.example" -> "has space.example.",
      ("x" * 64) + ".example" -> (("x" * 64) + ".example."),
      "relay.example." -> "relay.example.",
      "" -> "."
    )
    names.foreach { (written, kept) =>
      val point = s"""{"address": "$written", "port": 3001}"""
      val expected: RelayAccessPoint =
        RelayAccessPoint.Domain(
          DnsName.fullyQualified(written),
          com.comcast.ip4s.Port.fromInt(3001).getOrElse(fail("port"))
        )
      assertEquals(relay(point), Right(Vector(Left(s"$kept:3001"))), written)
      val parsed = Topology
        .parse(
          s"""{"localRoots": [], "publicRoots": [{"accessPoints": [$point]}], "bootstrapPeers": [$point]}"""
        )
        .fold(e => fail(s"$written: ${e.message}"), identity)
      assertEquals(parsed.publicRoots.flatMap(_.accessPoints), Vector(expected), written)
      assertEquals(parsed.bootstrapPeers, Some(Vector(expected)), written)
    }
    // an IP address is an address
    assertEquals(
      relay("""{"address": "10.0.0.1", "port": 3001}"""),
      Right(Vector(Left("10.0.0.1:3001")))
    )
  }

  test("an address is told from a domain as iproute's readMaybe tells them apart (#1558)") {
    // `readMaybe` of iproute-1.7.15's `Read IP` (`toRelayAccessPoint`, `RelayAccessPoint.hs:78-82`
    // at c45735a5), which the three builds link ([[ReadIp]])
    Vector(
      " 10.0.0.1 " -> Left("10.0.0.1:3001"),
      "::ffff:0.0.0.0" -> Left("::ffff:0:0:3001"),
      "10.0.0.1." -> Left("10.0.0.1.:3001"),
      "010.0.0.1" -> Left("010.0.0.1.:3001"),
      "\\t10.0.0.1" -> Left("\t10.0.0.1.:3001"),
      "fe80::1%eth0" -> Left("fe80::1%eth0.:3001"),
      "0.0.0.0." -> Left("0.0.0.0.:3001")
    ).foreach((address, kept) =>
      assertEquals(
        relay(s"""{"address": "$address", "port": 3001}"""),
        Right(Vector(kept)),
        address
      )
    )
    // an unspecified address is refused, with the spaces `readMaybe` reads around it
    Vector("0.0.0.0", " 0.0.0.0 ", "::", "0:0:0:0:0:0:0:0").foreach(address =>
      assert(
        relay(s"""{"address": "$address", "port": 3001}""") match {
          case Left(ConfigProblem.UnspecifiedDestination(_)) => true
          case _                                             => false
        },
        address
      )
    )
  }

  test("an Int port outside 0 to 65535, which the reference wraps into a PortNumber, is refused") {
    Vector("65536", "70000", "-1", "9223372036854775807").foreach(port =>
      assert(
        relay(s"""{"address": "relay.example", "port": $port}""") match {
          case Left(ConfigProblem.TopologyPort(_)) => true
          case _                                   => false
        },
        port
      )
    )
  }

  test("a Producers key, and any key the reference does not read, are ignored; localRoots is not") {
    // `networkTopologyFromJSON` reads only its own keys (`OrphanInstances.hs:205-216` at
    // c45735a5, `:206-217` at 4646039f, `:208-219` at 2f1c154f), the same under every build (#1554)
    val roots =
      s"""{"localRoots": [${group(
          """, "valency": 2"""
        )}], "publicRoots": [], "useLedgerAfterSlot": 5}"""
    val read = Topology.parse(roots)
    assert(read.isRight, read.toString)
    val producers = """"Producers": [{"addr": "127.0.0.1", "port": 3001, "valency": 1}]"""
    Vector(
      producers,
      """"Producers": null""",
      """"Producers": "not even a list"""",
      """"EnableP2P": false""",
      """"comment": {"nested": [1, 2]}""",
      """"localroots": "a key differing by its case""""
    ).foreach(extra => assertEquals(Topology.parse(s"{$extra, ${roots.drop(1)}"), read, extra))
    // without localRoots the file is refused for them, Producers or not, before publicRoots
    def missing(text: String) = Topology.parse(text).left.map(_.problem) match
      case Left(ConfigProblem.JsonField("topology", "localRoots", cause)) =>
        cause.reason == io.circe.DecodingFailure.Reason.MissingField
      case _ => false
    Vector(s"{$producers}", s"""{$producers, "publicRoots": []}""", "{}").foreach(text =>
      assert(missing(text), text)
    )
    // the roots stay required beside Producers
    val noPublicRoots =
      Topology.parse(s"""{$producers, "localRoots": []}""").left.map(_.problem) match
        case Left(ConfigProblem.JsonField("topology", "publicRoots", _)) => true
        case _                                                           => false
    assert(noPublicRoots, "publicRoots is required")
  }
