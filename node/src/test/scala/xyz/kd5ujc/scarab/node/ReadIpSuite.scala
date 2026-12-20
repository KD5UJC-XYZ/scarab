// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node

import com.comcast.ip4s.{IpAddress, Ipv4Address, Ipv6Address}
import munit.FunSuite
import xyz.kd5ujc.scarab.protocol.ReferenceBuild

/** [[ReadIp]] against the reference's `readMaybe :: String -> Maybe IP`, iproute-1.7.15 over
  * appar-0.1.8, which cardano-node 11.1.3, 11.2.1 and b9c1dbea all link (#1558). The expected
  * values are what `scripts/oracle/iproute-read/Main.hs` prints for each input, compiled against
  * those units; an address is written as the hex of its bytes.
  */
class ReadIpSuite extends FunSuite:
  private def rendered(ip: IpAddress): String = ip match
    case v4: Ipv4Address => "v4 " + v4.toBytes.map(b => f"${b & 0xff}%02x").mkString
    case v6: Ipv6Address => "v6 " + v6.toBytes.map(b => f"${b & 0xff}%02x").mkString

  /** The input, and what the reference's `readMaybe` reads: an address, or none (a domain). A
    * no-break space after `::` is none: its UTF-8 is read as the two characters C2 and A0, and C2
    * is not white space to `isSpace`.
    */
  private val cases: Vector[(String, Option[String])] =
    Vector(
      "1.2.3.4" -> Some("v4 01020304"),
      " 1.2.3.4" -> Some("v4 01020304"),
      "1.2.3.4 " -> Some("v4 01020304"),
      "  1.2.3.4  " -> Some("v4 01020304"),
      "\t1.2.3.4" -> None,
      "1.2.3.4\t" -> None,
      "1.2.3.4\n" -> None,
      "1.2.3.4." -> None,
      "01.2.3.4" -> None,
      "1.02.3.4" -> None,
      "0.0.0.0" -> Some("v4 00000000"),
      "0.0.0.0." -> None,
      "255.255.255.255" -> Some("v4 ffffffff"),
      "256.1.1.1" -> None,
      "1.2.3" -> None,
      "1.2.3.4.5" -> None,
      "+1.2.3.4" -> None,
      "-0.1.2.3" -> None,
      "1.2.3.04" -> None,
      "1..2.3" -> None,
      "" -> None,
      " " -> None,
      "a.b.c.d" -> None,
      "1.2.3.4:3001" -> None,
      "\uff11.2.3.4" -> None,
      "1.2.3.4\u00a0" -> None,
      "localhost" -> None,
      "relay.example" -> None,
      "1e1.2.3.4" -> None,
      "999.1.1.1" -> None,
      "00.1.2.3" -> None,
      "0.1.2.3" -> Some("v4 00010203"),
      "::" -> Some("v6 00000000000000000000000000000000"),
      "::1" -> Some("v6 00000000000000000000000000000001"),
      "::1:" -> Some("v6 00000000000000000000000000000001"),
      ":1:2:3:4:5:6:7:8" -> Some("v6 00010002000300040005000600070008"),
      "1:2:3:4:5:6:7:8" -> Some("v6 00010002000300040005000600070008"),
      "1:2:3:4:5:6:7:8:9" -> None,
      "1:2:3:4:5:6:7" -> None,
      "1::" -> Some("v6 00010000000000000000000000000000"),
      "1::8" -> Some("v6 00010000000000000000000000000008"),
      "fe80::1" -> Some("v6 fe800000000000000000000000000001"),
      "fe80::1%eth0" -> None,
      "FE80::ABCD" -> Some("v6 fe80000000000000000000000000abcd"),
      "2001:db8::192.0.2.1" -> Some("v6 20010db80000000000000000c0000201"),
      "::ffff:1.2.3.4" -> Some("v6 00000000000000000000ffff01020304"),
      "::ffff:0.0.0.0" -> Some("v6 00000000000000000000ffff00000000"),
      "1:2:3:4:5:6:1.2.3.4" -> Some("v6 00010002000300040005000601020304"),
      "::1.2.3.4" -> Some("v6 00000000000000000000000001020304"),
      "12345::1" -> None,
      "::12345" -> Some("v6 00000000000000000000000000000000"),
      "1:::2" -> None,
      ":::" -> None,
      "1::2::3" -> None,
      " ::1" -> Some("v6 00000000000000000000000000000001"),
      "::1 " -> Some("v6 00000000000000000000000000000001"),
      "::1\t" -> Some("v6 00000000000000000000000000000001"),
      "\t::1" -> None,
      "[::1]" -> None,
      "::1." -> None,
      "::g" -> None,
      "0:0:0:0:0:0:0:0" -> Some("v6 00000000000000000000000000000000"),
      "::0.0.0.0" -> Some("v6 00000000000000000000000000000000"),
      "1:2:3:4:5:6:7::" -> Some("v6 00010002000300040005000600070000"),
      "::2:3:4:5:6:7:8" -> Some("v6 00000002000300040005000600070008"),
      "1::2:3:4:5:6:7:8" -> None,
      "::1\n" -> Some("v6 00000000000000000000000000000001"),
      "1:2::3:4" -> Some("v6 00010002000000000000000000030004"),
      "a:b:c:d:e:f:0:1" -> Some("v6 000a000b000c000d000e000f00000001"),
      "::ffff:1.2.3.4." -> None,
      "2001:db8:11e:c00:aa:bb:192.0.2.1" -> Some("v6 20010db8011e0c0000aa00bbc0000201"),
      "1.2.3.4::" -> None,
      "::1:2" -> Some("v6 00000000000000000000000000010002"),
      "1:2:3:4:5:6:7:8 " -> Some("v6 00010002000300040005000600070008"),
      "1:2:3:4:5:6:7:8:" -> Some("v6 00010002000300040005000600070008"),
      "::1::" -> None,
      ":" -> None,
      "::ffff:01.2.3.4" -> None,
      "1::1.2.3.4" -> Some("v6 00010000000000000000000001020304"),
      "1:2:3:4:5:6:7:1.2.3.4" -> None,
      "::1.2.3.4 " -> Some("v6 00000000000000000000000001020304"),
      "0::" -> Some("v6 00000000000000000000000000000000"),
      "00000::1" -> None,
      "::ffff:256.1.1.1" -> None,
      "1:2:3:4:5::1.2.3.4" -> Some("v6 00010002000300040005000001020304"),
      "\u00a0::1" -> None,
      "::\u00a0" -> None
    )

  test("each input reads as the reference's readMaybe reads it, under every build") {
    // one reader for the three builds: they link the same iproute and appar
    ReferenceBuild.values.foreach { build =>
      cases.foreach { (input, expected) =>
        assertEquals(
          ReadIp.readMaybe(input).map(rendered),
          expected,
          s"${build.name}: ${input.toList}"
        )
      }
    }
  }

  test("an address read by its characters may end in any white space, not only a byte's") {
    Seq("::1\u00a0", "::1\u2003 ", "::1").foreach { input =>
      assertEquals(
        ReadIp.readCharacters(input).map(rendered),
        Some("v6 00000000000000000000000000000001"),
        s"${input.toList}"
      )
    }
    assertEquals(ReadIp.readMaybe("::1\u00a0"), None)
    assertEquals(ReadIp.readCharacters("\u00a0::1"), None)
  }

  test("a long input is read on a small stack") {
    val spaces = " " * 200000
    xyz.kd5ujc.scarab.ledger.PreprodDeepTx.onSmallStack {
      assertEquals(ReadIp.readMaybe(spaces + "1.2.3.4" + spaces).map(rendered), Some("v4 01020304"))
      assertEquals(ReadIp.readMaybe("1:" * 100000), None)
      assertEquals(ReadIp.readMaybe("1" * 200000), None)
    }
  }
