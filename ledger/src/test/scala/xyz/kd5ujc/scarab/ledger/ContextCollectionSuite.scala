// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger

import munit.FunSuite
import xyz.kd5ujc.scarab.codec.{Bytes, Value as CborValue}
import xyz.kd5ujc.scarab.crypto.Blake2b
import xyz.kd5ujc.scarab.ledger.era.{
  AlonzoContextError,
  AlonzoPlutusEvaluate,
  BabbageContextError,
  CollectError as EraCollectError,
  EraPlutusTxInfo,
  EraTxBody,
  LedgerLevelTxInfo,
  LedgerTxInfo,
  PParams,
  ProtVer,
  TxLevel,
  UTxO,
  Version
}
import xyz.kd5ujc.scarab.ledger.era.conway.{
  ConwayContextError,
  ConwayPParams,
  ConwayPlutusPurpose,
  ConwayTestKit,
  ConwayTx,
  ConwayTxOut,
  ConwayUTxO
}
import xyz.kd5ujc.scarab.ledger.state.Conway
import xyz.kd5ujc.scarab.plutus.PlutusLanguage
import xyz.kd5ujc.scarab.protocol.StateLayout

class ContextCollectionSuite extends FunSuite:
  import ContextReferenceCases.{all, field, hex}

  private def pvOf(major: Int): ProtVer =
    ProtVer(
      Version.mkVersion(BigInt(major)).getOrElse(fail(s"major $major")),
      Unsigned.lit[Unsigned.Width.W32](0)
    )

  all.foreach { recorded =>
    test(s"${recorded.name}: reference collection verdict, count and request order") {
      recorded.eraCollect match
        case Right(pwcs) =>
          assert(recorded.collected, recorded.oracle.toString)
          val hashes = pwcs.map { pwc =>
            val request = era.PlutusWithContext.evalRequest(pwc)
            val hash = Blake2b.hash224.hash(
              Bytes(Vector((request.language.id + 1).toByte)) ++ request.script
            )
            s"ScriptHash \"${hash.hex}\""
          }
          assertEquals(hashes.toVector, field[Vector[String]](recorded.oracle, "scriptHashes"))
        case Left(errors) =>
          assert(!recorded.collected)
          val expected = CborRead
            .decode(hex(field[String](recorded.oracle, "collectErrorsCbor")))
            .fold(e => fail(e.toString), identity)
            .value match
            case CborValue.Arr(items) => items.size
            case _                    => fail("not reference collection errors")
          assertEquals(errors.length, expected)
      val flippedParts = recorded.parts.copy(isValid = !recorded.parts.isValid)
      val flippedTx = ConwayTx
        .decode(flippedParts, StateLayout.Node11_1)
        .fold(e => fail(e.toString), identity)
      val pp = PParams[Conway](
        ConwayPParams.fromStored(recorded.params).fold(e => fail(e.toString), identity)
      )
      val utxo = ConwayUTxO.fromStored(recorded.known).fold(e => fail(e.toString), identity)
      assertEquals(
        recorded.eraCollect,
        AlonzoPlutusEvaluate.collectPlutusScriptsWithContext[Conway](
          slot => Right(slot * 100),
          pp,
          flippedTx,
          utxo
        )
      )
    }
  }

  test("V2 and V3 reject rather than discard an unresolved redeemer-map pointer") {
    Vector(PlutusLanguage.V2, PlutusLanguage.V3).foreach { language =>
      val recorded = all
        .find(_.name == s"api-v${language.id + 1}-extra-redeemer-pointer")
        .getOrElse(fail("no pointer oracle case"))
      val utxo = ConwayUTxO.fromStored(recorded.known).fold(e => fail(e.toString), identity)
      val lti = LedgerTxInfo[TxLevel.Top, Conway](
        pvOf(10),
        slot => Right(slot),
        utxo,
        recorded.tx,
        Nil,
        LedgerLevelTxInfo.LedgerTopTxInfo(Map.empty)
      )
      val res = (language match
        case PlutusLanguage.V2 =>
          EraPlutusTxInfo.conwayPlutusV2.toPlutusTxInfo(lti).unPlutusTxInfoResult
        case PlutusLanguage.V3 =>
          EraPlutusTxInfo.conwayPlutusV3.toPlutusTxInfo(lti).unPlutusTxInfoResult
        case _ => fail("unexpected language")
      ).map(_ => ())
      res match
        case Left(
              ConwayContextError.BabbageContextError(
                BabbageContextError.RedeemerPointerPointsToNothing(ptr)
              )
            ) =>
          assertEquals(ptr.tag, 1)
          assertEquals(ptr.ix.value, BigInt(99))
        case other => fail(s"unexpected result: $other")
    }
  }

  test(
    "a nonempty voting anchor survives transaction decoding without changing original body bytes"
  ) {
    val recorded = all.find(_.name == "api-v1-votes-with-anchor").getOrElse(fail("no anchor case"))
    val procedures =
      recorded.tx.body.votingProcedures.unVotingProcedures.values.flatMap(_.values).toVector
    assertEquals(
      procedures,
      Vector(
        VotingProcedure(
          Vote.Yes,
          Some(Anchor("https://example.invalid/vote", Bytes(Vector.fill(32)(0x33.toByte))))
        )
      )
    )
    assert(
      recorded.eraCollect match {
        case Left(errors) =>
          errors.head match
            case EraCollectError.BadTranslation(
                  ConwayContextError.BabbageContextError(
                    BabbageContextError.AlonzoContextError(
                      AlonzoContextError.Undecodable(_, _)
                    )
                  )
                ) | EraCollectError.BadTranslation(_) =>
              true
            case _ => false
        case _ => false
      }
    )
    given EraTxBody.conway.Level[TxLevel.Top] = EraTxBody.conway.top
    assertEquals(
      EraTxBody.conway.id[TxLevel.Top](recorded.tx.body),
      Blake2b.hash256.hash(recorded.tx.body.raw)
    )
  }

  test("twenty thousand missing redeemers collect and render on a 256 KiB stack") {
    import ConwayTestKit.Cb.*
    val recorded =
      all.find(_.name == "api-collect-none").getOrElse(fail("no missing-redeemer case"))
    val policy = recorded.tx.body.mint.keySet.toVector.headOption
      .getOrElse(fail("no mint"))
    val scriptHash = policy
    val address =
      Address.decode(Bytes(Vector(0x70.toByte)) ++ scriptHash).fold(e => fail(e.toString), identity)
    val output = TestLedger.out(address, 1000000)
    val typedOut = ConwayTxOut.fromStored(output).fold(e => fail(e.toString), identity)
    given EraTxBody.conway.Level[TxLevel.Top] = EraTxBody.conway.top
    val txId = EraTxBody.conway.id[TxLevel.Top](recorded.tx.body)
    val inputs = Vector.tabulate(20000)(i => TxIn(txId, BigInt(i)))
    val bodyCbor = map(
      uint(0) -> set(inputs.map(i => arr(bytes(i.id), uint(i.index)))),
      uint(1) -> arr(),
      uint(2) -> uint(0)
    )
    val tx = ConwayTx
      .decode(
        Block.Transaction(bodyCbor, recorded.parts.witnesses, None, isValid = true),
        StateLayout.Node11_1
      )
      .fold(e => fail(e.toString), identity)
    val pp = PParams[Conway](
      ConwayPParams.fromStored(recorded.params).fold(e => fail(e.toString), identity)
    )
    val utxo = UTxO[Conway](inputs.map(_ -> typedOut).toMap)
    PreprodDeepTx.onSmallStack {
      val result = AlonzoPlutusEvaluate.collectPlutusScriptsWithContext[Conway](
        slot => Right(slot),
        pp,
        tx,
        utxo
      )
      val errors = result.swap.fold(_ => fail("collector unexpectedly succeeded"), identity)
      assertEquals(errors.length, 20000)
      val spent = errors.toList.toVector.map {
        case EraCollectError.NoRedeemer(p) =>
          p match
            case ConwayPlutusPurpose.ConwaySpending(a) => a.item
            case other                                 => fail(s"unexpected purpose: $other")
        case other => fail(s"unexpected error: $other")
      }
      assertEquals(spent.head, inputs(19999))
      assertEquals(spent.last, inputs(0))
    }
  }
