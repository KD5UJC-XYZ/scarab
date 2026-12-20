// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node

import com.comcast.ip4s.{IpAddress, Ipv4Address, Ipv6Address}
import java.nio.charset.StandardCharsets
import scala.annotation.tailrec

/** `readMaybe :: String -> Maybe IP` of iproute-1.7.15, as the reference tells a relay's address
  * from a domain (`toRelayAccessPoint`, `ouroboros-network/api/lib/Ouroboros/Network/
  * PeerSelection/RelayAccessPoint.hs:78-82` at ouroboros-network c45735a5 and 2f1c154f, `:80-84` at
  * 4646039f, and the peer snapshot's `:202-206` and `:297-301` at c45735a5 and 2f1c154f, `:219-223`
  * and `:314-318` at 4646039f): cardano-node 11.1.3, 11.2.1 and b9c1dbea all link iproute-1.7.15
  * and its parser library appar-0.1.8, as each release binary's unit ids name them, so the reader
  * is the same under every build.
  *
  * The text is read as the reference reads it, `BSC.unpack (encodeUtf8 address)`: one character per
  * byte of its UTF-8. `readsPrec` is `parseIP` (`Data/IP/Addr.hs:468-482`): the IPv4 parser on the
  * whole text, and when it fails the IPv6 parser on the whole text. `readMaybe` then takes the
  * address only when what follows it is white space (`isSpace`) to the end. The parsers are
  * transcribed from `Data/IP/Addr.hs:513-640` over the combinators of appar-0.1.8
  * (`Text/Appar/Parser.hs`), whose semantics they keep: a parser that fails reports how far it got,
  * and `p <|> q` runs `q` from there, not from where `p` started, unless `p` is under `try`. So
  * `1.2.3.4.`, `01.2.3.4`, `+1.2.3.4` and `fe80::1%eth0` are not addresses, and `" 1.2.3.4 "` and
  * `::1:` are.
  */
object ReadIp:
  /** The address `text` is, when the reference's `readMaybe` reads one. */
  def readMaybe(text: String): Option[IpAddress] =
    read(text.getBytes(StandardCharsets.UTF_8).toList.map(b => (b & 0xff).toChar))

  /** The address `text` is, read by its characters: `readMaybe (Text.unpack t)`, as cardano-node
    * reads an address of its own (`FromJSON NodeHostIPAddress`,
    * `cardano-node/src/Cardano/Node/Configuration/NodeAddress.hs:133-140`, cardano-node 11.2.4).
    */
  def readCharacters(text: String): Option[IpAddress] = read(text.toList)

  private def read(input: List[Char]): Option[IpAddress] =
    val parsed = ip4.run(input) match
      case (Some(ip), rest) => Some((ip: IpAddress) -> rest)
      case (None, _) =>
        ip6.run(input) match
          case (Some(ip), rest) => Some((ip: IpAddress) -> rest)
          case (None, _)        => None
    parsed.collect { case (ip, rest) if rest.forall(isSpace) => ip }

  /** `isSpace` of GHC's `Data.Char`, which `readMaybe` 's `skipSpaces` skips: the space, the five
    * controls from tab to carriage return, the no-break space, and above 0xff the characters of the
    * category `Space`.
    */
  private def isSpace(c: Char): Boolean =
    c == ' ' || (c >= '\t' && c <= '\r') || c == '\u00a0' ||
      (c > '\u00ff' && Character.getType(c) == Character.SPACE_SEPARATOR)

  /** The four octets `ip4'` reads, each from 0 to 255. */
  private final case class Octets(a: Int, b: Int, c: Int, d: Int):
    def ipv4: Ipv4Address = Ipv4Address.fromBytes(a, b, c, d)

  /** `toIPv6` (`:304-312`): eight groups of 16 bits, as `format` and `check` leave them. */
  private def toIpv6(groups: List[Int]): Ipv6Address =
    Ipv6Address.fromBigInt(groups.foldLeft(BigInt(0))((n, group) => (n << 16) | (group & 0xffff)))

  /** appar-0.1.8's `MkParser String`: the remaining input, and the result or none. */
  private final case class P[A](run: List[Char] => (Option[A], List[Char])):
    def flatMap[B](f: A => P[B]): P[B] = P { in =>
      run(in) match
        case (None, rest)    => (None, rest)
        case (Some(a), rest) => f(a).run(rest)
    }

    def map[B](f: A => B): P[B] = flatMap(a => P.pure(f(a)))

    /** `mplus`: the second parser from where the first one failed. */
    def <|>(q: => P[A]): P[A] = P { in =>
      run(in) match
        case (None, rest) => q.run(rest)
        case done         => done
    }

    def *>[B](q: => P[B]): P[B] = flatMap(_ => q)
    def <*[B](q: => P[B]): P[A] = flatMap(a => q.map(_ => a))

  private object P:
    def pure[A](a: A): P[A] = P(in => (Some(a), in))
    def fail[A]: P[A] = P(in => (None, in))
    def when(condition: Boolean): P[Unit] = if condition then fail else pure(())

    def satisfy(predicate: Char => Boolean): P[Char] = P {
      case c :: rest if predicate(c) => (Some(c), rest)
      case in                        => (None, in)
    }

    def char(c: Char): P[Char] = satisfy(_ == c)

    /** `try`: a failure consumes nothing. */
    def attempt[A](p: P[A]): P[A] = P { in =>
      p.run(in) match
        case (None, _) => (None, in)
        case done      => done
    }

    /** `many`: `some p <|> pure []`, a loop. */
    def many[A](p: P[A]): P[List[A]] = P { in =>
      @tailrec def loop(found: List[A], at: List[Char]): (Option[List[A]], List[Char]) =
        p.run(at) match
          case (Some(a), rest) => loop(a :: found, rest)
          case (None, rest)    => (Some(found.reverse), rest)
      loop(Nil, in)
    }

    def some[A](p: P[A]): P[List[A]] = p.flatMap(a => many(p).map(a :: _))
    def option[A](default: A, p: P[A]): P[A] = p <|> pure(default)
    def sepBy1[A, B](p: P[A], sep: P[B]): P[List[A]] = p.flatMap(a => many(sep *> p).map(a :: _))

    /** `manyTill p end = [] <$ end <|> (:) <$> p <*> manyTill p end`, a loop. */
    def manyTill[A, B](p: P[A], end: P[B]): P[List[A]] = P { in =>
      @tailrec def loop(found: List[A], at: List[Char]): (Option[List[A]], List[Char]) =
        end.run(at) match
          case (Some(_), rest) => (Some(found.reverse), rest)
          case (None, rest) =>
            p.run(rest) match
              case (Some(a), next) => loop(a :: found, next)
              case (None, next)    => (None, next)
      loop(Nil, in)
    }

  import P.*

  private def digitValue(c: Char): Int = Character.digit(c, 16)
  private def isDigit(c: Char): Boolean = c >= '0' && c <= '9'
  private def isHexDigit(c: Char): Boolean =
    isDigit(c) || (c >= 'a' && c <= 'f') || (c >= 'A' && c <= 'F')

  /** `octet` (`:513-521`): `0`, or a digit from 1 and more digits, at most 255. */
  private val octet: P[Int] =
    char('0').map(_ => 0) <|> satisfy(c => c >= '1' && c <= '9')
      .flatMap(first => many(satisfy(isDigit)).map(first :: _))
      .flatMap { digits =>
        digits
          .foldLeft(Option(0))((n, d) => n.map(_ * 10 + digitValue(d)).filter(_ <= 255))
          .fold(fail[Int])(pure)
      }

  /** `skipSpaces` (`:540-541`): spaces only. */
  private val skipSpaces: P[Unit] = many(char(' ')).map(_ => ())

  /** `termination` (`:543-546`): the end of the input. */
  private val termination: P[Unit] = P { in =>
    if in.isEmpty then (Some(()), Nil) else (None, in)
  }

  /** `ip4'` (`:526-538`). */
  private def ip4Fields(checkTermination: Boolean): P[Octets] =
    for
      a0 <- octet
      _ <- char('.')
      a1 <- octet
      _ <- char('.')
      a2 <- octet
      _ <- char('.')
      a3 <- octet
      _ <- if checkTermination then skipSpaces *> termination else pure(())
    yield Octets(a0, a1, a2, a3)

  /** `ip4` (`:523-524`). */
  private val ip4: P[Ipv4Address] = skipSpaces *> ip4Fields(true).map(_.ipv4)

  /** `hex` (`:553-561`): one to four hex digits. */
  private val hex: P[Int] =
    some(satisfy(isHexDigit)).flatMap(digits =>
      when(digits.lengthIs > 4) *> pure(digits.foldLeft(0)((n, d) => n * 16 + digitValue(d)))
    )

  /** `colon2` (`:563-564`). */
  private val colon2: P[Unit] = char(':') *> char(':').map(_ => ())

  /** `format` (`:566-575`): the groups around `::`, with the zeros it stands for. */
  private def format(before: List[Int], after: List[Int]): P[List[Int]] =
    val missing = 8 - before.length - after.length
    when(before.lengthIs > 7) *> when(after.lengthIs > 7) *> when(missing <= 0) *>
      pure(before ++ List.fill(missing)(0) ++ after)

  private def check(groups: List[Int]): P[Unit] = when(groups.lengthIs != 8)

  private val hexColon: P[List[Int]] = sepBy1(hex, char(':'))
  private val hexColon2: P[List[Int]] = manyTill(hex <* char(':'), char(':'))
  private val beforeEmbedded: P[List[Int]] = many(attempt(hex <* char(':')))

  private def ip4ToIp6(octets: Octets): List[Int] =
    List((octets.a << 8) | octets.b, (octets.c << 8) | octets.d)

  /** `ip4Embedded'` (`:607-640`): an IPv6 address whose last 32 bits are written as IPv4. */
  private def ip4Embedded(checkTermination: Boolean): P[List[Int]] =
    attempt(
      for
        _ <- colon2
        bs <- beforeEmbedded
        embedded <- ip4Fields(checkTermination)
        groups <- format(Nil, bs ++ ip4ToIp6(embedded))
      yield groups
    ) <|> attempt(
      for
        bs1 <- manyTill(attempt(hex <* char(':')), char(':'))
        bs2 <- option(Nil, beforeEmbedded)
        embedded <- ip4Fields(checkTermination)
        groups <- format(bs1, bs2 ++ ip4ToIp6(embedded))
      yield groups
    ) <|> attempt(
      for
        bs <- beforeEmbedded
        embedded <- ip4Fields(checkTermination)
        rs = bs ++ ip4ToIp6(embedded)
        _ <- check(rs)
      yield rs
    )

  /** `ip6` (`:577-602`): `ip6' True`. */
  private val ip6: P[Ipv6Address] =
    skipSpaces *> (
      ip4Embedded(true) <|>
        (for
          _ <- colon2
          bs <- option(Nil, hexColon)
          groups <- format(Nil, bs)
        yield groups) <|>
        attempt(hexColon.flatMap(rs => check(rs) *> pure(rs))) <|>
        (for
          bs1 <- hexColon2
          bs2 <- option(Nil, hexColon)
          groups <- format(bs1, bs2)
        yield groups)
    ).map(toIpv6)
