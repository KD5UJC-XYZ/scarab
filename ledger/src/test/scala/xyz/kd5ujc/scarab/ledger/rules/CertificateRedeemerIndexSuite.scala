// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.rules

import munit.FunSuite
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.ledger.*
import xyz.kd5ujc.scarab.ledger.era.PreConwayPool
import xyz.kd5ujc.scarab.ledger.era.rules.ShelleyLedgerPredFailure
import xyz.kd5ujc.scarab.ledger.state.{Alonzo, Babbage, EraTag, ShelleyBasedEra}
import xyz.kd5ujc.scarab.protocol.Era

/** The scripts a transaction needs and the redeemers its UTXOW asks for (cardano-ledger f649f975).
  * Before Conway a certificate that occurs again takes the redeemer index of its first occurrence
  * (`getAlonzoScriptsNeeded`, `Alonzo/UTxO.hs:318-361`, which Babbage uses, `Babbage/UTxO.hs:52`);
  * from Conway each certificate has its own position (`getConwayScriptsNeeded`,
  * `Conway/UTxO.hs:62-80`). UTXOW asks for exactly the redeemers of those purposes
  * (`hasExactSetOfRedeemers`, `Alonzo/Rules/Utxow.hs:239-262`), and lists the missing ones in the
  * order of the scripts needed: spending, withdrawing, certifying, minting, voting, proposing.
  *
  * Alonzo's and Babbage's cases (a repeated certificate with one redeemer, with two and with none;
  * two distinct certificates with one redeemer; a redeemer missing for every purpose) are the
  * reference node's answers, put to the era LEDGER as the pool judges them and held to the
  * reference's refusal bytes (`RedeemerIndexReferenceSuite`, `alonzo-*` and `babbage-*`;
  * `MissingRedeemersRefusalSuite` for Babbage's every purpose). Conway's pool judges by its era
  * rules: its distinct certificates and its missing redeemers of every purpose are held to the
  * reference node's answers through them (`RedeemerIndexReferenceSuite`). The two transactions
  * Alonzo and Babbage accept are held here too, by the scripts the evaluator is asked to run.
  */
class CertificateRedeemerIndexSuite extends FunSuite:
  import RedeemerIndexCases.*

  /** The era LEDGER's verdict on the transaction `of` builds, as the pool judges it, at version
    * `major` ([[RedeemerIndexCases.judged]]), with an evaluator that passes every script and counts
    * them: the refusal, or the scripts it ran, by outcome.
    */
  private def runs[E <: EraTag](major: Int)(of: ProtocolParams => Tx)(using
      ShelleyBasedEra[E],
      PreConwayPool.Of[E]
  ): Either[Vector[ShelleyLedgerPredFailure[E]], (Long, Long)] =
    val counting = TestLedger.Counting(TestLedger.scripted(succeeds = true))
    val nes = state[E](major)
    val pp = xyz.kd5ujc.scarab.ledger.rules.EraLedger.curPParams(nes.es.ls.utxo.gov)
    judged[E](nes, pp, ctx.copy(evaluator = counting))(
      PreConwayPool.partsOf[E](of(pp), Vector(alice))
    ).map(_ => counting.counts)

  test("Alonzo and Babbage run the script for each certificate, a repeat on its first redeemer") {
    // each certificate is a purpose, both at index 0 (`Alonzo/UTxO.hs:351-361`, `Babbage/UTxO.hs:52`,
    // cardano-ledger f649f975): the script runs twice, on the one redeemer
    assertEquals(runs[Alonzo](6)(twice[Alonzo](_, Vector(0))), Right((2L, 0L)))
    assertEquals(runs[Babbage](8)(twice[Babbage](_, Vector(0))), Right((2L, 0L)))
  }

  test("Alonzo and Babbage accept distinct certificates with redeemers 0 and 1, running both") {
    assertEquals(runs[Alonzo](6)(distinct[Alonzo](_, Vector(0, 1))), Right((2L, 0L)))
    assertEquals(runs[Babbage](8)(distinct[Babbage](_, Vector(0, 1))), Right((2L, 0L)))
  }

  // ---- a certificate that occurs twice

  test("Conway: a body cannot repeat a certificate, so each certificate has its own index") {
    // `getConwayScriptsNeeded` indexes the certificates by their position in the body's ordered set
    // (`zipAsIxItem`, `Conway/UTxO.hs:78` (f649f975)), which holds no repeat: `decodeOSet`
    // (`Data/OSet/Strict.hs:109-110` (f649f975)) refuses a body that repeats one, and Conway's era
    // types cannot hold one (`OSet`). The body Alonzo and Babbage index the repeat of by its first
    // occurrence is no Conway body. A body `{0: [input], 1: [], 2: 0, 4: [c, c']}` with the stake
    // registrations `c` and `c'` (`[0, [0, key hash]]`):
    def body(certificates: String*): Bytes =
      Bytes
        .fromHex(
          "a4" + "00" + "81" + "825820" + "11" * 32 + "00" + "01" + "80" + "02" + "00" + "04" +
            "82" + certificates.mkString
        )
        .fold(e => fail(e.message), identity)
    def registration(key: Int): String = "8200" + "8200" + "581c" + f"$key%02x" * 28
    def decoded(raw: Bytes) =
      xyz.kd5ujc.scarab.ledger.era.conway.ConwayTxBody
        .decode(raw, xyz.kd5ujc.scarab.protocol.StateLayout.Node11_1)
    assertEquals(
      decoded(body(registration(0x22), registration(0x22))).map(_ => ()),
      Left(
        xyz.kd5ujc.scarab.ledger.era.EraTxError
          .Decode(LedgerDecodeError.DuplicateElement(DecodeField.Certificates))
      )
    )
    // two distinct certificates are read, each at its own position; their redeemers are held to
    // the reference node's answers through Conway's era rules (`RedeemerIndexReferenceSuite`)
    assertEquals(
      decoded(body(registration(0x22), registration(0x33)))
        .map(_.certs.size),
      Right(2)
    )
  }

  // ---- the order of the missing redeemers

  test("Conway lists missing voting and proposing redeemers last (Conway/UTxO.hs:67-73)") {
    // UTXOW's check alone: a transaction with these votes and proposals needs a governance state
    // that LEDGER's other rules would refuse it for first
    val voter = Voter.DRepVoter(credential)
    val proposal =
      Proposal(
        0,
        account,
        GovAction.TreasuryWithdrawals(Vector(account -> BigInt(1)), Some(script.hash))
      )
    val votes =
      Vector(voter -> Vector(GovActionId(Bytes(Vector.fill(32)(0x07.toByte)), 0) -> Vote.Yes))
    val body = TestLedger.body(
      "missing-governance-redeemers",
      Vector(funding, locked),
      Vector.empty,
      fee,
      certificates = Vector(delegation),
      withdrawals = Map(account -> BigInt(0)),
      mint = Map(script.hash -> Map(Bytes(Vector(0x41.toByte)) -> BigInt(1))),
      votes = votes,
      proposals = Vector(proposal)
    )
    // Conway's UTXOW's `hasExactSetOfRedeemers` on the body as Conway's decoder reads it, the script
    // its only witness script and no redeemer
    import xyz.kd5ujc.scarab.ledger.era.EraTxChecks
    val built = xyz.kd5ujc.scarab.ledger.era.conway.ConwayTestKit.tx(
      xyz.kd5ujc.scarab.ledger.era.conway.ConwayTestKit.Body(
        body.inputs,
        body.outputs,
        body.fee,
        certificates = body.certificates,
        withdrawals = Map(account -> BigInt(0)),
        votes = votes,
        proposals = body.proposals,
        mint = body.mint
      ),
      Vector(alice)
    )
    val parts = EraTxChecks.withWitnesses(
      built.parts,
      EraTxChecks.witnessKey(script.kind) -> Some(
        EraTxChecks.scriptList(script.plutus.getOrElse(fail("no script bytes")))
      )
    )
    val governance = Vector(Purpose.Voting(0, voter), Purpose.Proposing(0, proposal))
    // each purpose's item as Conway's decoder read it from this body: the locked input, the policy,
    // the body's one certificate, account, voter and proposal
    import xyz.kd5ujc.scarab.ledger.era.{AsItem, EraTx, TxLevel}
    import xyz.kd5ujc.scarab.ledger.era.conway.{ConwayPlutusPurpose as P, ConwayTx}
    import xyz.kd5ujc.scarab.ledger.state.Withdrawals.unWithdrawals
    val t = EraTx.conway
    val b = t.body[TxLevel.Top](
      ConwayTx
        .decode(parts, xyz.kd5ujc.scarab.protocol.StateLayout.Node11_1)
        .fold(e => fail(s"Conway's decoder: $e"), identity)
    )(using t.bodyOf.top)
    def only[A](what: String, xs: Iterable[A]): A = xs.toList match
      case List(a) => a
      case other   => fail(s"not one $what: $other")
    def item[A](a: A) = AsItem[Unsigned[Unsigned.Width.W32], A](a)
    def expected(tag: Int): P[AsItem] = tag match
      case 0     => P.ConwaySpending(item(locked))
      case 1     => P.ConwayMinting(item(script.hash))
      case 2     => P.ConwayCertifying(item(only("certificate", b.certs.toVector)))
      case 3     => P.ConwayWithdrawing(item(only("account", b.withdrawals.unWithdrawals.keys)))
      case 4     => P.ConwayVoting(item(only("voter", b.votingProcedures.unVotingProcedures.keys)))
      case 5     => P.ConwayProposing(item(only("proposal", b.proposalProcedures.toVector)))
      case other => fail(s"no purpose of tag $other")
    EraTxChecks.redeemers(Era.Conway, EraTxChecks.Read.Parts(parts), Map(locked -> lockedOut)) match
      case Vector(xyz.kd5ujc.scarab.ledger.era.rules.AlonzoUtxowPredFailure.MissingRedeemers(ps)) =>
        // the purposes whole, in order, each with its script's hash
        assertEquals(
          ps.toList.toVector: Vector[(Any, Bytes)],
          (purposes ++ governance).map(p => (expected(p.tag), script.hash)): Vector[(Any, Bytes)]
        )
      case other => fail(s"not the missing redeemers: $other")
  }
