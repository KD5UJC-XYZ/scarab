// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node.log

import java.time.Instant
import io.circe.Json
import io.circe.syntax.*
import munit.ScalaCheckSuite
import org.scalacheck.{Gen, Prop}
import xyz.kd5ujc.scarab.codec.HaskellShow
import xyz.kd5ujc.scarab.consensus.FollowerEvent
import xyz.kd5ujc.scarab.ledger.PeerError
import xyz.kd5ujc.scarab.protocol.{Handshake, NetworkError}

/** The human format writes a key or a string value that holds a control (`Cc`), Unicode format
  * (`Cf`), line-separator (`Zl`) or paragraph-separator (`Zp`) code point as base's `show` of a
  * `String` writes it, a key with white space through `show` as well, and every other key or value
  * as before (#1153, #1825). `show` is base 4.18.3.0's, of GHC 9.6.7, the compiler cardano-node
  * 11.2.4 names (`GHC/Show.hs`: `Show Char` 's `showList` 195, `showLitChar` 375-388,
  * `showLitString` 392-401, `protectEsc` 425-428, `asciiTab` 431-437); GHC 9.10.3 has the same
  * definitions (ghc-internal 9.1003.0, the same lines). The table's last cases are GHC 9.10.3's own
  * output (`JsonValueSuite`'s goldens); the others, and the oracle of the properties, are base's
  * definitions read by hand, so they share any misreading with [[HaskellShow]].
  */
class RenderSuite extends ScalaCheckSuite:
  private val at = Instant.parse("2026-12-16T12:00:00Z")
  private val prefix = s"[$at][Chain.Reconnecting](Warning) reconnecting"

  private def human(fields: (String, Json)*): String =
    Render.human(EventKind.Reconnecting.line(fields*), at)

  private def reason(value: String): String = human("reason" -> value.asJson)

  test(
    "a peer's handshake refusal with a newline and a terminal sequence is one line, without ESC"
  ) {
    val refused = PeerError.Handshake(
      NetworkError.HandshakeRefused(
        NetworkError.HandshakeFailure.Remote(Handshake.Reason.Refused(14, "a\nb\u001b[2J"))
      )
    )
    val line = summon[Traced[Traced.FollowerLine]].line(FollowerEvent.Reconnecting(refused, 1))
    val rendered = Render.human(line, at)
    assertEquals(
      rendered,
      s"""$prefix reason="handshake: handshake refused: Refused(14,a\\nb\\ESC[2J)" attempt=1"""
    )
    assert(!rendered.exists(c => c == '\n' || c == '\u001b'), rendered)
  }

  test(
    "a peer's handshake refusal with Unicode bidi controls and line/paragraph separators writes none raw"
  ) {
    val refused = PeerError.Handshake(
      NetworkError.HandshakeRefused(
        NetworkError.HandshakeFailure.Remote(
          Handshake.Reason.Refused(14, "a\u202eb\u2066c\u2028d\u2029e")
        )
      )
    )
    val line = summon[Traced[Traced.FollowerLine]].line(FollowerEvent.Reconnecting(refused, 1))
    val rendered = Render.human(line, at)
    assertEquals(
      rendered,
      s"""$prefix reason="handshake: handshake refused: Refused(14,a\\8238b\\8294c\\8232d\\8233e)" attempt=1"""
    )
    assert(!rendered.codePoints().anyMatch(needsEscaping(_)), rendered)
  }

  /** Control characters with a named escape, and what base's `show` writes for each. */
  private val named = List(
    "a\nb" -> """"a\nb"""",
    "real\rforged" -> """"real\rforged"""",
    "a\tb" -> """"a\tb"""",
    "\u0007\b\f\u000b" -> """"\a\b\f\v"""",
    "\u0000\u0001\u001f" -> """"\NUL\SOH\US"""",
    "\u001b[31mred\u001b[0m" -> """"\ESC[31mred\ESC[0m"""",
    "a\u007fb" -> """"a\DELb""""
  )

  /** A C1 control is above DEL, so a decimal escape, and `\&` keeps a digit after it apart; `\SO`
    * before `H` would read as `\SOH`, so `\&` keeps them apart too; a C0 control is never written
    * as a number, so a digit after one needs no `\&`.
    */
  private val separated = List(
    "a\u0085b" -> """"a\133b"""",
    "\u009b2J" -> """"\155\&2J"""",
    "\u000eH\u000eI" -> """"\SO\&H\SOI"""",
    "\u00011" -> """"\SOH1""""
  )

  /** In a quoted value, non-ASCII printable characters are escaped too, and so are quotes and
    * backslashes.
    */
  private val others = List(
    "é\n" -> """"\233\n"""",
    "é1\n" -> """"\233\&1\n"""",
    "😀\n" -> """"\128512\n"""",
    "\u001b \"q\" \\" -> """"\ESC \"q\" \\""""
  )

  /** As GHC 9.10.3 printed them (`JsonValueSuite`, `bytesShown` and `valuesShown`). */
  private val printed = List(
    "\u00e51\u000eH\u000eI\"\\'" -> """"\229\&1\SO\&H\SOI\"\\'"""",
    "\u00c81" -> """"\200\&1"""",
    "\uffff9" -> """"\65535\&9"""",
    "\t\n\r\u0007\b\f\u000b" -> """"\t\n\r\a\b\f\v""""
  )

  /** Unicode format (`Cf`, including bidi overrides/isolates and supplementary-plane tags), line
    * separator (`Zl`) and paragraph separator (`Zp`) code points, all above DEL.
    */
  private val unicodeControls = List(
    "a\u202ab\u202ec" -> """"a\8234b\8238c"""",
    "a\u202e1" -> """"a\8238\&1"""",
    "a\u2066b\u2069c" -> """"a\8294b\8297c"""",
    "a\u2028b" -> """"a\8232b"""",
    "a\u2029b" -> """"a\8233b"""",
    "\u00ad\u200f\ufeff" -> """"\173\8207\65279"""",
    s"a${String(Character.toChars(0xe0001))}b" -> """"a\917505b"""",
    s"${String(Character.toChars(0xe0001))}1" -> """"\917505\&1"""",
    s"a${String(Character.toChars(0x1bca0))}b" -> """"a\113824b""""
  )

  private def needsEscaping(cp: Int): Boolean =
    Character.getType(cp) match
      case Character.CONTROL | Character.FORMAT | Character.LINE_SEPARATOR |
          Character.PARAGRAPH_SEPARATOR =>
        true
      case _ => false

  /** Strings, and what base's `show` writes for each; the human format writes the shown form of
    * those with a control, format or separator code point in them.
    */
  private val shown = named ++ separated ++ others ++ printed ++ unicodeControls

  test(
    "HaskellShow.text is base's show, and a value with a control, format or separator code point is written so"
  ) {
    shown.foreach { (value, expected) =>
      assertEquals(HaskellShow.text(value), expected, value)
      val written = if value.codePoints().anyMatch(needsEscaping(_)) then expected else value
      assertEquals(reason(value), s"$prefix reason=$written", value)
    }
  }

  test(
    "a value without a control, format or separator code point is written as it is, spaces, quotes and non-ASCII text included"
  ) {
    assertEquals(
      human(
        "reason" -> "unavailable: connect 127.0.0.1:9: Connection refused".asJson,
        "attempt" -> 2.asJson
      ),
      s"$prefix reason=unavailable: connect 127.0.0.1:9: Connection refused attempt=2"
    )
    assertEquals(
      reason("\"already quoted\" é ✓ 😀 \\"),
      s"$prefix reason=\"already quoted\" é ✓ 😀 \\"
    )
    assertEquals(reason(""), s"$prefix reason=")
  }

  test(
    "a key with white space, a control, a format or a separator code point is quoted through show"
  ) {
    assertEquals(human("current slot" -> 4204.asJson), s"""$prefix "current slot"=4204""")
    // Through show, not JSON as before: the same text for an ASCII key such as Scarab's own, not for
    // one with a character above DEL.
    assertEquals(human("caf\u00e9 id" -> 1.asJson), s"""$prefix "caf\\233 id"=1""")
    assertEquals(human("a\u001bb" -> 1.asJson), s"""$prefix "a\\ESCb"=1""")
    assertEquals(human("a\u202eb" -> 1.asJson), s"""$prefix "a\\8238b"=1""")
    assertEquals(human("a\u2028b" -> 1.asJson), s"""$prefix "a\\8232b"=1""")
    assertEquals(
      human(s"a${String(Character.toChars(0xe0001))}b" -> 1.asJson),
      s"""$prefix "a\\917505b"=1"""
    )
  }

  test("a value that is not a string is compact JSON, its strings escaped as JSON escapes them") {
    assertEquals(
      human("reason" -> Json.obj("text" -> "a\nb\u001b\u0085".asJson)),
      s"""$prefix reason={"text":"a\\nb\\u001b\\u0085"}"""
    )
    // Compact JSON leaves non-ASCII Unicode format/separator code points as UTF-8, unlike
    // top-level string values which go through HaskellShow.text.
    assertEquals(
      human("reason" -> Json.obj("text" -> "a\u202eb\u2028c".asJson)),
      s"""$prefix reason={"text":"a\u202eb\u2028c"}"""
    )
  }

  /** base's definitions, transcribed as they are written: `showLitString` folds from the right, and
    * `protectEsc` looks at the first character of what the rest of the string shows as.
    */
  private val asciiTab =
    Vector(
      "NUL",
      "SOH",
      "STX",
      "ETX",
      "EOT",
      "ENQ",
      "ACK",
      "BEL",
      "BS",
      "HT",
      "LF",
      "VT",
      "FF",
      "CR",
      "SO",
      "SI"
    ) ++
      Vector(
        "DLE",
        "DC1",
        "DC2",
        "DC3",
        "DC4",
        "NAK",
        "SYN",
        "ETB",
        "CAN",
        "EM",
        "SUB",
        "ESC",
        "FS",
        "GS",
        "RS",
        "US"
      )

  private def protectEsc(p: Char => Boolean, f: String, s: String): String =
    f + (if s.headOption.exists(p) then "\\&" + s else s)

  private def showLitChar(c: Int, s: String): String =
    if c > 0x7f then "\\" + protectEsc(_.isDigit, c.toString, s)
    else if c == 0x7f then "\\DEL" + s
    else if c == '\\' then "\\\\" + s
    else if c >= ' ' then c.toChar.toString + s
    else
      c match
        case 0x07 => "\\a" + s
        case 0x08 => "\\b" + s
        case 0x0c => "\\f" + s
        case 0x0a => "\\n" + s
        case 0x0d => "\\r" + s
        case 0x09 => "\\t" + s
        case 0x0b => "\\v" + s
        case 0x0e => protectEsc(_ == 'H', "\\SO", s)
        case _    => "\\" + asciiTab(c) + s

  private def show(value: String): String =
    "\"" + value.codePoints.toArray.foldRight("\"") { (c, s) =>
      if c == '"' then "\\\"" + s else showLitChar(c, s)
    }

  /** base's `read` of a `String` literal, enough to read back what `show` writes. */
  private def read(literal: String): Option[String] =
    val names = (asciiTab.zipWithIndex :+ ("DEL" -> 0x7f)).sortBy(-_._1.length)
    val simple = Map(
      'a' -> 7,
      'b' -> 8,
      'f' -> 12,
      'n' -> 10,
      'r' -> 13,
      't' -> 9,
      'v' -> 11,
      '\\' -> 92,
      '"' -> 34
    )
    def body(rest: String, out: StringBuilder): Option[String] =
      rest.headOption match
        case None      => None
        case Some('"') => Option.when(rest.length == 1)(out.result())
        case Some('\\') if rest.length > 1 =>
          val e = rest.drop(1)
          if e.head == '&' then body(e.drop(1), out)
          else if e.head.isDigit then
            val digits = e.takeWhile(_.isDigit)
            body(e.drop(digits.length), out.appendAll(Character.toChars(digits.toInt)))
          else
            simple.get(e.head) match
              case Some(c) => body(e.drop(1), out.append(c.toChar))
              case None =>
                names.find((name, _) => e.startsWith(name)).flatMap { (name, c) =>
                  body(e.drop(name.length), out.append(c.toChar))
                }
        case Some(_) =>
          val c = rest.codePointAt(0)
          body(rest.drop(Character.charCount(c)), out.appendAll(Character.toChars(c)))
    Option.when(literal.startsWith("\""))(literal.drop(1)).flatMap(body(_, StringBuilder()))

  /** Unicode scalar values, with control characters, Unicode format/separator code points, digits,
    * `H` and non-ASCII characters among them often, non-BMP ones included.
    */
  private val scalars: Gen[String] =
    Gen
      .listOf(
        Gen.frequency(
          3 -> Gen.choose('\u0000', '\u00ff').map(_.toString),
          2 -> Gen.oneOf(
            "\u000e",
            "H",
            "1",
            "\"",
            "\\",
            " ",
            "=",
            "\u202e",
            "\u2066",
            "\u2028",
            "\u2029",
            String(Character.toChars(0xe0001))
          ),
          1 -> Gen
            .choose(0x100, 0x10ffff)
            .filter(c => c < 0xd800 || c > 0xdfff)
            .map(c => String(Character.toChars(c)))
        )
      )
      .map(_.mkString)

  /** Any JVM string: scalar values and, now and then, a lone surrogate. */
  private val text: Gen[String] =
    Gen
      .listOf(Gen.frequency(4 -> scalars, 1 -> Gen.choose('\ud800', '\udfff').map(_.toString)))
      .map(_.mkString)

  property("HaskellShow.text is base's show of the string") {
    Prop.forAll(text)(value => HaskellShow.text(value) == show(value))
  }

  test("a lone surrogate is shown by its code, as a Char of that code is") {
    assertEquals(HaskellShow.text("\ud8001\udc00"), "\"\\55296\\&1\\56320\"")
  }

  property("read of show is the string, for any text of Unicode scalar values") {
    Prop.forAll(scalars)(value => read(HaskellShow.text(value)).contains(value))
  }

  property(
    "a rendered line is its keys and values shown or as they are, with no raw control, format or separator character"
  ) {
    Prop.forAll(text, text) { (key, value) =>
      val rendered = human("reason" -> value.asJson, key -> value.asJson)
      def written(s: String, splits: Int => Boolean) =
        if s.codePoints().anyMatch(splits(_)) then show(s) else s
      val shownValue = written(value, needsEscaping)
      val shownKey = written(key, cp => Character.isWhitespace(cp) || needsEscaping(cp))
      !rendered.codePoints().anyMatch(needsEscaping(_)) &&
      rendered == s"$prefix reason=$shownValue $shownKey=$shownValue"
    }
  }
