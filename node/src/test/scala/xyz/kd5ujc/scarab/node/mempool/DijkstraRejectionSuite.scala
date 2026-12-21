// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node.mempool

import cats.data.{NonEmptyChain, NonEmptySet}
import munit.FunSuite
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.ledger.{MempoolProblem, TxIn}
import xyz.kd5ujc.scarab.ledger.era.{Mismatch, MultiAssetValue}
import xyz.kd5ujc.scarab.ledger.era.rules.*
import xyz.kd5ujc.scarab.ledger.state.{Coin, Dijkstra}
import xyz.kd5ujc.scarab.network.LocalTxSubmissionServer
import xyz.kd5ujc.scarab.protocol.Era
import xyz.kd5ujc.scarab.storage.haskell.state.NodeOrders.given

/** A Dijkstra transaction its MEMPOOL refused is answered with `MsgRejectTx` and the reason, the
  * hard-fork combinator's `ApplyTxErr` of Dijkstra's `ApplyTxError` (#1597): the reasons below are
  * the three refusals of the Musashi stress run of 2026-12-01 the Leios relay answered, each in the
  * shape the reference's `Show` of the relay's answer gives, written by hand from the `EncCBOR`
  * instances at the pins (`[[7, [mempool failures]]]`, the era's index 7; MEMPOOL's `LedgerFailure`
  * `[1, _]`, `Dijkstra/Rules/Mempool.hs:118-122`, LEDGER's UTXOW `[1, _]`, `Ledger.hs:254-261`,
  * UTXOW's UTXO `[0, _]`, `Utxow.hs:392-414`, cardano-ledger 8261c3ff; the hard-fork wrapper,
  * `encodeEitherMismatch`, `HardFork/Combinator/Serialisation/Common.hs`, ouroboros-consensus
  * ee9649b0). The Leios build's own bytes of such refusals are compared on a devnet by the
  * `leios-traffic --follow` scenario.
  */
class DijkstraRejectionSuite extends FunSuite:
  private def hex(s: String): Bytes = Bytes.fromHex(s).fold(e => fail(e.message), identity)

  private def utxo(f: DijkstraUtxoPredFailure[Dijkstra]): DijkstraMempoolPredFailure[Dijkstra] =
    utxow(DijkstraUtxowPredFailure.UtxoFailure[Dijkstra](f))

  private def utxow(f: DijkstraUtxowPredFailure[Dijkstra]): DijkstraMempoolPredFailure[Dijkstra] =
    DijkstraMempoolPredFailure.LedgerFailure[Dijkstra](
      DijkstraLedgerPredFailure.DijkstraUtxowFailure[Dijkstra](f)
    )

  private def answer(
      failures: DijkstraMempoolPredFailure[Dijkstra]*
  ): LocalTxSubmissionServer.Response =
    LocalSubmission.response(
      Refused(
        Rejection
          .DijkstraRefused(Bytes.empty, NonEmptyChain.fromSeq(failures).getOrElse(fail("none"))),
        Some(Era.Dijkstra)
      )
    )

  private val input =
    hex("3e43259d4be932b67496172eb0e4e58d9dea060e8229f5200a325a130d8e659e")

  private val script = hex("00" * 28)

  test("a fee too small is answered with the reason (tx 1e0054e6998e39b4)") {
    // [[7, [[1, [1, [0, [5, [1000, 165149]]]]]]]]
    assertEquals(
      answer(utxo(DijkstraUtxoPredFailure.FeeTooSmallUTxO(Mismatch(Coin(1000), Coin(165149))))),
      LocalTxSubmissionServer.Response.Rejected(
        hex("8182078182018201820082058219" + "03e8" + "1a0002851d")
      )
    )
  }

  test("a fee too small is answered with the reference's own bytes of it") {
    // the reason rc-2026w51's node 1 answered on the leios-traffic --follow devnet of 2026-12-21
    // (cardano-node 644be620), the follower's equal to it: [[7, [[1, [1, [0, [5, [1000, 164137]]]]]]]]
    assertEquals(
      answer(utxo(DijkstraUtxoPredFailure.FeeTooSmallUTxO(Mismatch(Coin(1000), Coin(164137))))),
      LocalTxSubmissionServer.Response.Rejected(
        hex("818207818201820182008205821903e81a00028129")
      )
    )
  }

  test("a value not conserved writes a total past 2^64 - 1 as a bignum, not the stored word") {
    // [[7, [[1, [1, [0, [6, [supplied, expected]]]]]]]], `ValueNotConservedUTxO`'s 6 (`Utxo.hs:510-542`),
    // each side `EncCBOR MaryValue` (`Mary/Value.hs:369-377`), its coin `encodeInteger`
    // (`Coin.hs:93-106`), cardano-ledger 8261c3ff: 2^64 is tag 2 around its nine bytes
    val big = BigInt(2).pow(64)
    val policy = hex("01" * 28)
    def value(coin: BigInt, assets: Map[Bytes, Map[Bytes, BigInt]]): MultiAssetValue =
      MultiAssetValue.of(xyz.kd5ujc.scarab.ledger.Value(coin, assets))
    assertEquals(
      answer(
        utxo(
          DijkstraUtxoPredFailure.ValueNotConservedUTxO(
            Mismatch(value(big, Map.empty), value(5, Map(policy -> Map(Bytes.empty -> BigInt(1)))))
          )
        )
      ),
      LocalTxSubmissionServer.Response.Rejected(
        hex(
          "818207818201820182008206" + "82" + "c249" + "01" + "00" * 8 +
            "82" + "05" + "a1" + "581c" + policy.hex + "a1" + "40" + "01"
        )
      )
    )
  }

  test("an input not in the UTxO is answered with the reason (tx 605fa3656dff9a8a)") {
    // [[7, [[1, [1, [0, [1, 258([[id, 10]])]]]]]]]
    assertEquals(
      answer(utxo(DijkstraUtxoPredFailure.BadInputsUTxO(NonEmptySet.one(TxIn(input, 10))))),
      LocalTxSubmissionServer.Response.Rejected(
        hex("818207818201820182008201" + "d90102" + "81" + "825820" + input.hex + "0a")
      )
    )
  }

  test("an extraneous script witness is answered with the reason (tx a770b5bbbe8409b7)") {
    // [[7, [[1, [1, [9, 258([hash])]]]]]]
    assertEquals(
      answer(
        utxow(DijkstraUtxowPredFailure.ExtraneousScriptWitnessesUTXOW(NonEmptySet.one(script)))
      ),
      LocalTxSubmissionServer.Response.Rejected(
        hex("81820781820182018209" + "d90102" + "81" + "581c" + script.hex)
      )
    )
  }

  test("MEMPOOL's own failures: all inputs spent is [3], a mempool failure its text [2, text]") {
    assertEquals(
      answer(DijkstraMempoolPredFailure.AllInputsAreSpent[Dijkstra]()),
      LocalTxSubmissionServer.Response.Rejected(hex("81820781" + "8103"))
    )
    val problem = MempoolProblem.AllInputsSpent
    val text = Bytes(problem.message.getBytes(java.nio.charset.StandardCharsets.UTF_8).toVector)
    val failure = DijkstraMempoolPredFailure.MempoolFailure[Dijkstra](problem)
    answer(failure) match
      case LocalTxSubmissionServer.Response.Rejected(reason) =>
        assertEquals(reason.take(7), hex("81820781" + "820278"))
        assertEquals(reason.drop(8), text)
      case other => fail(s"not a rejection: $other")
  }

  test("each failure of a refusal is written, in its order") {
    val fee = utxo(DijkstraUtxoPredFailure.FeeTooSmallUTxO(Mismatch(Coin(1), Coin(2))))
    assertEquals(
      answer(DijkstraMempoolPredFailure.AllInputsAreSpent[Dijkstra](), fee),
      LocalTxSubmissionServer.Response.Rejected(
        hex("81820782" + "8103" + "82018201820082058201" + "02")
      )
    )
  }

  private def subLedger(
      f: DijkstraSubLedgerPredFailure[Dijkstra]
  ): DijkstraMempoolPredFailure[Dijkstra] =
    DijkstraMempoolPredFailure.LedgerFailure[Dijkstra](
      DijkstraLedgerPredFailure.DijkstraSubLedgersFailure[Dijkstra](
        DijkstraSubLedgersPredFailure.SubLedgerFailure[Dijkstra](f)
      )
    )

  test("a sub-transaction's failure is LEDGER's 6 around SUBLEDGER's, SUBLEDGERS adding no tag") {
    // [[7, [[1, [6, [1, [0, [0, 258([[id, 10]])]]]]]]]]: SUBUTXOW 1, SUBUTXO 0, SubBadInputsUTxO 0
    assertEquals(
      answer(
        subLedger(
          DijkstraSubLedgerPredFailure.SubUtxowFailure[Dijkstra](
            DijkstraSubUtxowPredFailure.SubUtxoFailure[Dijkstra](
              DijkstraSubUtxoPredFailure.SubBadInputsUTxO(NonEmptySet.one(TxIn(input, 10)))
            )
          )
        )
      ),
      LocalTxSubmissionServer.Response.Rejected(
        hex("818207818201820682018200820" + "0" + "d90102" + "81" + "825820" + input.hex + "0a")
      )
    )
    // [[7, [[1, [6, [5, [1, 2]]]]]]]: the treasury's mismatch, `To mm`, under SUBLEDGER's tag 5
    assertEquals(
      answer(
        subLedger(
          DijkstraSubLedgerPredFailure.SubTreasuryValueMismatch[Dijkstra](
            Mismatch(Coin(1), Coin(2))
          )
        )
      ),
      LocalTxSubmissionServer.Response.Rejected(hex("81820781" + "8201820682058201" + "02"))
    )
    // [[7, [[1, [6, [1, [5, h]]]]]]]: SUBUTXOW's own numbering, SubMissingTxMetadata 5
    assertEquals(
      answer(
        subLedger(
          DijkstraSubLedgerPredFailure.SubUtxowFailure[Dijkstra](
            DijkstraSubUtxowPredFailure.SubMissingTxMetadata[Dijkstra](input)
          )
        )
      ),
      LocalTxSubmissionServer.Response.Rejected(
        hex("81820781" + "820182068201820558" + "20" + input.hex)
      )
    )
  }

  private def subEntities(
      f: SubEntitiesPredFailure[Dijkstra]
  ): DijkstraMempoolPredFailure[Dijkstra] =
    subLedger(DijkstraSubLedgerPredFailure.SubEntitiesFailure[Dijkstra](f))

  test("a SUBENTITIES failure is SUBLEDGER's 2 around ENTITIES' tag") {
    // [[7, [[1, [6, [2, [2, {}]]]]]]]: SUBENTITIES' withdrawal accounts missing, tag 2
    // (`SubEntities.hs:143-159`, cardano-ledger 8261c3ff)
    assertEquals(
      answer(subEntities(SubEntitiesPredFailure.SubWithdrawalAccountsMissing[Dijkstra](Map.empty))),
      LocalTxSubmissionServer.Response.Rejected(hex("818207818201820682028202a0"))
    )
  }

  test("a SUBCERTS failure adds no tag, SUBCERT's 1 around DELEG's") {
    // [[7, [[1, [6, [2, [0, [1, [1, 5]]]]]]]]]: SUBENTITIES' 0, SUBCERTS' newtype, SUBCERT's DELEG 1
    // (`SubCert.hs:95-107`, `SubCerts.hs:71-75`), DELEG's incorrect deposit 1 (`Deleg.hs:128-146`),
    // cardano-ledger 8261c3ff
    assertEquals(
      answer(
        subEntities(
          SubEntitiesPredFailure.SubCertsFailure[Dijkstra](
            DijkstraSubCertsPredFailure[Dijkstra](
              DijkstraSubCertPredFailure.SubDelegFailure[Dijkstra](
                DijkstraSubDelegPredFailure[Dijkstra](
                  ConwayDelegPredFailure.IncorrectDepositDELEG[Dijkstra](Coin(5))
                )
              )
            )
          )
        )
      ),
      LocalTxSubmissionServer.Response.Rejected(hex("8182078182018206820282008201820105"))
    )
  }
