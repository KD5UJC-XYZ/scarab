// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger

import cats.syntax.all.*
import java.nio.file.Path
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.ledger.era.{
  EraPlutusTxInfo,
  LedgerLevelTxInfo,
  LedgerTxInfo,
  ProtVer,
  TxLevel,
  UTxO,
  Version
}
import xyz.kd5ujc.scarab.ledger.era.conway.{ConwayTestKit, ConwayTx, ConwayTxOut}
import xyz.kd5ujc.scarab.ledger.state.Conway
import xyz.kd5ujc.scarab.plutus.*
import xyz.kd5ujc.scarab.protocol.StateLayout
import munit.FunSuite

/** The stack-safety rule of ADR 0011 for width: the number of inputs, outputs and elements of a
  * collection never costs stack. Every test runs on a 256 KiB stack.
  */
class WideTxStackSuite extends FunSuite:
  private val c = PlutusCase.load(Path.of("fixtures/preprod/plutus/tx-c70243bb.json"))
  private val flatOut = ConwayTestKit.out(
    Address
      .decode(Bytes.fromHex("60" + "11" * 28).fold(e => fail(s"$e"), identity))
      .fold(e => fail(s"$e"), identity),
    BigInt(2000000)
  )
  private val typedOut = ConwayTxOut.fromStored(flatOut).fold(e => fail(s"$e"), identity)

  private def wide(n: Int): (ConwayTx, UTxO[Conway]) =
    import ConwayTestKit.Cb.*
    val ins =
      Vector.tabulate(n)(i => TxIn(Bytes(Vector.fill[Byte](32)((i % 251).toByte)), BigInt(i)))
    val inputsCbor = set(ins.map(i => arr(bytes(i.id), uint(i.index))))
    val outputsCbor = arr(Vector.fill(n)(flatOut.raw)*)
    val bodyCbor = map(
      uint(0) -> inputsCbor,
      uint(1) -> outputsCbor,
      uint(2) -> uint(0)
    )
    val parts = Block.Transaction(bodyCbor, map(), None, isValid = true)
    val tx = ConwayTx.decode(parts, StateLayout.Node11_1).fold(e => fail(s"$e"), identity)
    (tx, UTxO[Conway](ins.map(_ -> typedOut).toMap))

  private val pv = ProtVer(
    Version.mkVersion(BigInt(c.protocolMajor)).getOrElse(fail("major")),
    Unsigned.lit[Unsigned.Width.W32](0)
  )

  Vector(
    PlutusLanguage.V1 -> ((lti: LedgerTxInfo[TxLevel.Top, Conway]) =>
      EraPlutusTxInfo.conwayPlutusV1.toPlutusTxInfo(lti).unPlutusTxInfoResult
    ),
    PlutusLanguage.V2 -> ((lti: LedgerTxInfo[TxLevel.Top, Conway]) =>
      EraPlutusTxInfo.conwayPlutusV2.toPlutusTxInfo(lti).unPlutusTxInfoResult
    ),
    PlutusLanguage.V3 -> ((lti: LedgerTxInfo[TxLevel.Top, Conway]) =>
      EraPlutusTxInfo.conwayPlutusV3.toPlutusTxInfo(lti).unPlutusTxInfoResult
    )
  ).foreach { (language, translate) =>
    test(s"the $language transaction information of 5,000 inputs and 5,000 outputs") {
      val (tx, spent) = wide(5000)
      val lti = LedgerTxInfo[TxLevel.Top, Conway](
        pv,
        c.posix,
        spent,
        tx,
        Nil,
        LedgerLevelTxInfo.LedgerTopTxInfo(Map.empty)
      )
      val info = PreprodDeepTx.onSmallStack(translate(lti))
      assert(info.isRight, info.left.toOption.map(_.toString))
    }
  }

  test("traversals over 100,000 elements in Either and Option, the shape of the decoders") {
    val xs = Vector.range(0, 100000)
    PreprodDeepTx.onSmallStack {
      assertEquals(
        xs.traverse(i => Right(i): Either[LedgerDecodeError, Int])
          .map(_.size),
        Right(xs.size)
      )
      assertEquals(
        xs.traverse_(i => Right(i): Either[LedgerDecodeError, Int]),
        Right(())
      )
      assertEquals(
        xs.flatTraverse(i => Right(Vector(i)): Either[LedgerDecodeError, Vector[Int]]).map(_.size),
        Right(xs.size)
      )
      assertEquals(
        xs.foldLeftM(0)((a, i) => Right(a + i): Either[LedgerDecodeError, Int]),
        Right(xs.sum)
      )
      assertEquals(xs.traverse(i => Some(i): Option[Int]).map(_.size), Some(xs.size))
    }
  }
