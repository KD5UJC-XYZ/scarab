// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.protocol

import xyz.kd5ujc.scarab.codec.Bytes

import Handshake.Term

/** The `show` of cborg's `Term` that the reference's handshake refusals print
  * ([[HandshakeTermShow]]): the derived `Show` of each constructor, with `showsPrec 11` of its
  * arguments, and ghc's `show` of strings, bytes and floating point numbers.
  */
class HandshakeTermShowSuite extends munit.FunSuite:
  import HandshakeTermShow.term

  private def bytes(bs: Int*): Bytes = Bytes(bs.toVector.map(_.toByte))
  private def double(x: Double): Term =
    Term.FloatBits(8, BigInt(java.lang.Double.doubleToRawLongBits(x)))

  test("integers: TInt within an Int, negative ones in parentheses, TInteger past it") {
    assertEquals(term(Term.Integer(5)), "TInt 5")
    assertEquals(term(Term.Integer(-5)), "TInt (-5)")
    assertEquals(term(Term.Integer(BigInt(Long.MaxValue))), s"TInt ${Long.MaxValue}")
    assertEquals(term(Term.Integer(BigInt(2).pow(64))), "TInteger 18446744073709551616")
    assertEquals(term(Term.Integer(-BigInt(2).pow(64))), "TInteger (-18446744073709551616)")
    // a bignum's tag is read as an integer (cborg's `decodeTerm`)
    assertEquals(term(Term.Tag(2, Term.ByteString(bytes(1, 0)))), "TInteger 256")
    assertEquals(term(Term.Tag(3, Term.ByteString(bytes(1, 0)))), "TInteger (-257)")
  }

  test("lists, maps and tags, definite and indefinite, nested arguments in parentheses") {
    assertEquals(
      term(Term.Arr(Vector(Term.Integer(1), Term.Bool(true)))),
      "TList [TInt 1,TBool True]"
    )
    assertEquals(term(Term.Arr(Vector(Term.Integer(-1)), definite = false)), "TListI [TInt (-1)]")
    assertEquals(term(Term.Arr(Vector.empty)), "TList []")
    assertEquals(
      term(Term.Map(Vector(Term.Integer(1) -> Term.Text("a")))),
      "TMap [(TInt 1,TString \"a\")]"
    )
    assertEquals(term(Term.Map(Vector.empty, definite = false)), "TMapI []")
    assertEquals(term(Term.Tag(1, Term.Integer(-1))), "TTagged 1 (TInt (-1))")
    assertEquals(
      term(Term.Tag(24, Term.ByteString(bytes(1, 0x41)))),
      "TTagged 24 (TBytes \"\\SOHA\")"
    )
    assertEquals(term(Term.Tag(9, Term.Simple(22))), "TTagged 9 TNull")
  }

  test("strings and bytes as ghc shows them, chunked ones joined") {
    assertEquals(term(Term.Text("a\"b\\")), "TString \"a\\\"b\\\\\"")
    assertEquals(term(Term.TextChunks(Vector("ab", "c"))), "TStringI \"abc\"")
    assertEquals(term(Term.ByteString(bytes(0xff, 0x31))), "TBytes \"\\255\\&1\"")
    assertEquals(term(Term.ByteChunks(Vector(bytes(0x0e), bytes(0x48)))), "TBytesI \"\\SO\\&H\"")
  }

  test("simple values and floating point numbers as showFloat writes them") {
    assertEquals(term(Term.Simple(22)), "TNull")
    assertEquals(term(Term.Simple(99)), "TSimple 99")
    assertEquals(term(double(1.5)), "TDouble 1.5")
    assertEquals(term(double(0.1)), "TDouble 0.1")
    assertEquals(term(double(100.0)), "TDouble 100.0")
    assertEquals(term(double(1234567.0)), "TDouble 1234567.0")
    assertEquals(term(double(12345678.0)), "TDouble 1.2345678e7")
    assertEquals(term(double(0.001)), "TDouble 1.0e-3")
    assertEquals(term(double(-0.1)), "TDouble (-0.1)")
    assertEquals(term(double(0.0)), "TDouble 0.0")
    assertEquals(term(double(-0.0)), "TDouble (-0.0)")
    assertEquals(term(double(Double.NaN)), "TDouble NaN")
    assertEquals(term(double(Double.NegativeInfinity)), "TDouble (-Infinity)")
    assertEquals(
      term(Term.FloatBits(4, BigInt(java.lang.Float.floatToRawIntBits(0.1f)))),
      "TFloat 0.1"
    )
    // binary16 1.5 is 0x3e00
    assertEquals(term(Term.FloatBits(2, BigInt(0x3e00))), "THalf 1.5")
    // ghc's `floatToDigits`, not the JDK's digits: one digit where the JDK writes two, and its
    // exclusive bounds where the JDK finds a shorter decimal
    assertEquals(term(double(java.lang.Double.MIN_VALUE)), "TDouble 5.0e-324")
    assertEquals(term(double(1e23)), "TDouble 9.999999999999999e22")
    assertEquals(term(double(Double.MaxValue)), "TDouble 1.7976931348623157e308")
    assertEquals(term(double(123.456)), "TDouble 123.456")
    assertEquals(term(double(Math.pow(2, -24))), "TDouble 5.960464477539063e-8")
    assertEquals(
      term(Term.FloatBits(4, BigInt(java.lang.Float.floatToRawIntBits(java.lang.Float.MIN_VALUE)))),
      "TFloat 1.0e-45"
    )
  }

  test("a term as deep as a handshake message allows renders on a small stack") {
    val deep = (1 to 5760).foldLeft(Term.Integer(0): Term)((t, _) => Term.Arr(Vector(t)))
    val outcome = new java.util.concurrent.CompletableFuture[String]()
    val thread = new Thread(
      null,
      () =>
        try outcome.complete(term(Term.Tag(1, deep)))
        catch case cause: Throwable => outcome.completeExceptionally(cause)
        ()
      ,
      "term-show-small-stack",
      256 * 1024
    )
    thread.start()
    thread.join()
    val shown = outcome.join()
    assert(shown.startsWith("TTagged 1 (TList [TList [TList ["), shown.take(40))
    assert(shown.endsWith("TInt 0" + "]" * 5760 + ")"), shown.takeRight(20))
  }
