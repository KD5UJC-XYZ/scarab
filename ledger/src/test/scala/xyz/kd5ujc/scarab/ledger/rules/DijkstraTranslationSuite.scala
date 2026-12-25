// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.rules

import io.circe.{Json, parser}
import java.nio.file.{Files, Path}
import munit.FunSuite
import xyz.kd5ujc.scarab.codec.{Bytes, Rational}
import xyz.kd5ujc.scarab.ledger as node
import xyz.kd5ujc.scarab.ledger.{
  Address,
  ByteStrings,
  CborRead,
  DecoderVersion,
  PoolParams,
  ProtocolParams,
  RewardAccount,
  ScriptKind,
  TxIn,
  TxOut
}
import xyz.kd5ujc.scarab.ledger.GenesisState.InjectionSource
import xyz.kd5ujc.scarab.ledger.dijkstra.DijkstraFixture
import xyz.kd5ujc.scarab.ledger.era.conway.ConwayProposals
import xyz.kd5ujc.scarab.ledger.era.dijkstra.DijkstraProposals
import xyz.kd5ujc.scarab.ledger.era.{
  ConwayGovState as EraConwayGovState,
  DRepPulsingState as EraDRepPulsingState,
  FuturePParams as EraFuturePParams,
  GovStateReadError,
  GovStateRecord,
  PParams,
  Proposals as EraProposals,
  StoredGovError
}
import xyz.kd5ujc.scarab.ledger.state.*
import xyz.kd5ujc.scarab.ledger.state.StateAssertions.assertSame
import xyz.kd5ujc.scarab.protocol.{DijkstraNotYet, Era, ReferenceBuild}

/** The translation of a Conway new-epoch state into Dijkstra (`TranslateEra DijkstraEra`,
  * cardano-ledger 9df9f98c `eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Translation.hs`):
  * [[Translate.conwayToDijkstra]]. The outputs are checked on the cases of
  * `fixtures/reference/dijkstra-translation` against w49's `upgradeTxOut`, which keeps every
  * output's bytes (#1691); the other parts with what the reference's translation does to each
  * field.
  */
class DijkstraTranslationSuite extends FunSuite:
  import RewardPulserFixture.*

  private val genesis = DijkstraFixture.genesis
  private val withGenesis =
    globals.copy(ledger = globals.ledger.copy(dijkstra = Some(genesis)))

  private def hex(s: String): Bytes = Bytes.fromHex(s).fold(e => fail(e.toString), identity)

  private val rows: Vector[Json] =
    Files
      .readAllLines(Path.of("fixtures/reference/dijkstra-translation/cases.jsonl"))
      .toArray(Array.empty[String])
      .toVector
      .filter(_.nonEmpty)
      .map(l => parser.parse(l).fold(e => fail(e.message), identity))

  private def string(j: Json, path: String*): String =
    path
      .foldLeft(j.hcursor: io.circe.ACursor)(_.downField(_))
      .as[String]
      .fold(e => fail(s"${path.mkString(".")}: ${e.message}"), identity)

  private def conwayOutput(raw: Bytes): TxOut =
    given ByteStrings = ByteStrings.of(DecoderVersion.of(Era.Conway))
    CborRead
      .decode(raw)
      .flatMap(n =>
        TxOut.decode(
          n,
          Address.Mode.of(Era.Conway),
          TxOut.Forms.of(Era.Conway),
          ScriptKind.newest(Era.Conway)
        )
      )
      .fold(e => fail(e.toString), identity)

  test("the fixture holds every case the reference accepted") {
    assertEquals(rows.size, 19)
    rows.foreach(r =>
      assert(r.hcursor.downField("reference").get[Boolean]("accepted").contains(true), r.noSpaces)
    )
  }

  // The fixture's `dijkstra*` columns are w47's measurement (cardano-ledger 9df9f98c), whose
  // `upgradeTimelock` encoded a native script anew. w49 keeps the script's original bytes
  // (`upgradeNativeScript`, cardano-ledger fa5547e6 `Dijkstra/Scripts.hs:437-446`): on these cases
  // its upgraded output and script are the Conway ones, which its oracle run showed and the fixture's
  // `conway*` columns, unchanged between the two builds, hold. The columns are read for w49 so until
  // the fixture is measured again at w49 (#1691).
  for row <- rows do
    val name = string(row, "name")
    test(s"$name: upgradeTxOut keeps the output, as w49's") {
      val out = conwayOutput(hex(string(row, "txOut")))
      val reference = row.hcursor.downField("reference")
      val upgraded = Translate.upgradeTxOut(out)
      assertEquals(upgraded, out)
      assertEquals(upgraded.raw, hex(string(row, "reference", "conwayTxOut")))
      reference.downField("conwayScript").focus.filterNot(_.isNull).foreach { conway =>
        // the Conway output reads as the reference reads it, and keeps its script in Dijkstra
        val bytes = hex(string(conway, "bytes"))
        assertEquals(out.scriptRef.map(_.hash), Some(hex(string(conway, "hash"))))
        assertEquals(upgraded.scriptRef.map(_.hash), Some(hex(string(conway, "hash"))))
        out.scriptRef.flatMap(_.native).foreach { native =>
          assertEquals(upgraded.referenceScript.flatMap(_.encoding), Some(bytes))
          assertEquals(upgraded.referenceScriptSize, bytes.size.toLong)
          assertEquals(upgraded.scriptRef.flatMap(_.native), Some(native))
        }
      }
    }

  // ---- the pools

  private def vrf(n: Int): VRFVerKeyHash = ok(VRFVerKeyHash.fromBytes(bytes(n, 32)))

  private def reRegistration(p: Int, vrfOf: Int): StakePoolParams =
    Build.stakePoolParams(
      PoolParams(
        pool(p).bytes,
        bytes(vrfOf, 32),
        pledge = 0,
        cost = 340000000,
        margin = Rational(1, 100),
        rewardAccount = RewardAccount(0, node.Credential.Key(bytes(p, 28))),
        owners = Set.empty,
        relays = Bytes.empty,
        metadata = None
      )
    )

  private def count(n: Long): NonZero[Word64] =
    NonZero.from(Word64.fromUnsigned(n)).fold(e => fail(e.toString), identity)

  test(
    "populateVRFKeyHashes counts the pools afresh, a waiting re-registration only for a new key"
  ) {
    // pools 0, 1 and 2 use the VRF keys 0, 1 and 2; pool 0 re-registers with its own key, pool 1
    // with key 2, and pool 9, not registered, with key 9; the map held a stale entry
    val stale = PState(
      Sorted.map(Vector(vrf(7) -> count(3))),
      conway(5, 6, 3).es.ls.cert.pState.stakePools,
      Sorted.map(
        Vector(
          pool(0) -> reRegistration(0, 0),
          pool(1) -> reRegistration(1, 2),
          pool(9) -> reRegistration(9, 9)
        )
      ),
      Sorted.empty,
      Sorted.emptySet[BlsVerKeyHash]
    )
    val counted = Translate.populateVRFKeyHashes(stale)
    assertEquals(
      counted.vrfKeyHashes,
      Sorted.map(
        Vector(vrf(0) -> count(1), vrf(1) -> count(1), vrf(2) -> count(2), vrf(9) -> count(1))
      )
    )
    assertEquals(counted.copy(vrfKeyHashes = stale.vrfKeyHashes), stale)
    // no build's HARDFORK counts this way: 11.1's (f649f975), 11.2's at 11.2.4 and the Leios
    // build's (`oldPopulateVRFKeyHashes`, cardano-ledger-conway 1.24.0.2 8af7a3a9; cardano-ledger
    // 2db03976, e752e5588) count pool 0's re-registration too and add to what the map held
    def hardFork(build: ReferenceBuild) =
      HardFork.populateVRFKeyHashes(build, stale).vrfKeyHashes
    assertEquals(hardFork(ReferenceBuild.Release11_2), hardFork(ReferenceBuild.Release11_1))
    assertEquals(hardFork(ReferenceBuild.Leios), hardFork(ReferenceBuild.Release11_1))
    assertEquals(
      hardFork(ReferenceBuild.Release11_1),
      Sorted.map(
        Vector(
          vrf(0) -> count(2),
          vrf(1) -> count(1),
          vrf(2) -> count(2),
          vrf(7) -> count(3),
          vrf(9) -> count(1)
        )
      )
    )
  }

  test("the translation collects the voting keys of the pools and of their waiting parameters") {
    // `populateBlsKeyHashes . populateVRFKeyHashes` (`Dijkstra/Translation.hs:114-118`,
    // `State/CertState.hs:557-570`, cardano-ledger 2db03976)
    def key(n: Int) = BlsKey(bytes(n, 96), bytes(n, 48))
    val c = before
    val ps = c.es.ls.cert.pState
    val keyed = ps.copy(
      stakePools = ps.stakePools.transform((id, s) =>
        s.copy(blsKey =
          PoolBlsKey.Leios(
            Option.when(id == pool(0))(BlsKeyState(key(1).key, ok(EpochNo.fromBigInt(5))))
          )
        )
      ),
      future = ps.future.transform((_, p) => p.copy(blsKey = PoolParamsBlsKey.Leios(Some(key(2)))))
    )
    assert(ps.future.contains(pool(0)))
    val nes =
      c.copy(es = c.es.copy(ls = c.es.ls.copy[Conway](cert = c.es.ls.cert.copy(pState = keyed))))
    val after = Translate.conwayToDijkstra(withGenesis, nes).fold(e => fail(e.toString), identity)
    assertEquals(
      after.es.ls.cert.pState.blsKeyHashes.toSet,
      Set(BlsKey.hash(key(1)), BlsKey.hash(key(2)))
    )
    // a Conway state holds none
    assertEquals(keyed.blsKeyHashes.toSet, Set.empty[BlsVerKeyHash])
  }

  // ---- the state

  private val nativeOut: TxOut =
    conwayOutput(
      hex(
        rows
          .find(r => string(r, "name") == "refScript/allOf/indefinite-short")
          .map(string(_, "txOut"))
          .getOrElse(fail("no case"))
      )
    )

  private val plainOut: TxOut =
    TxOut(
      Address.decode(hex("61" + "00" * 28)).fold(e => fail(e.toString), identity),
      node.Value(5000000, Map.empty)
    )

  private def actionId(n: Int): node.GovActionId = node.GovActionId(bytes(n, 32), BigInt(n % 3))

  private def flatCredential(n: Int): node.Credential =
    if n % 2 == 0 then node.Credential.Key(bytes(n, 28)) else node.Credential.Script(bytes(n, 28))

  /** The state of the action `n`, `action`, with two votes of each role (a key's and a script's for
    * the committee and the DReps).
    */
  private def proposed(n: Int, action: node.GovAction): node.GovActionState =
    node.GovActionState(
      actionId(n),
      Map(flatCredential(n) -> node.Vote.Yes, flatCredential(n + 1) -> node.Vote.No),
      Map(flatCredential(n + 2) -> node.Vote.Abstain, flatCredential(n + 3) -> node.Vote.Yes),
      Map(bytes(n + 4, 28) -> node.Vote.No, bytes(n + 5, 28) -> node.Vote.Abstain),
      node.Proposal(BigInt(1000 + n), RewardAccount(0, node.Credential.Key(bytes(9, 28))), action),
      BigInt(5),
      BigInt(11)
    )

  /** Conway's proposals: one of every kind, voted on by each role, under roots of the hard fork's
    * and the committee's trees, with a hard fork under another and a committee update under a
    * motion of no confidence.
    */
  private val seeded: EraProposals[Conway] =
    node.StoredProposals.typed(
      Vector(
        proposed(40, node.GovAction.HardFork(Some(actionId(200)), 11, 0)),
        proposed(
          20,
          node.GovAction.ParameterChange(None, node.TestLedger.conwayUpdate(16 -> 99), None)
        ),
        proposed(50, node.GovAction.HardFork(Some(actionId(40)), 12, 0)),
        proposed(60, node.GovAction.NoConfidence(Some(actionId(201)))),
        proposed(
          30,
          node.GovAction.UpdateCommittee(
            Some(actionId(60)),
            Set(node.Credential.Key(bytes(70, 28))),
            Map(node.Credential.Script(bytes(71, 28)) -> BigInt(60)),
            Rational(1, 2)
          )
        ),
        proposed(80, node.GovAction.NewConstitution(None, None)),
        proposed(
          90,
          node.GovAction.TreasuryWithdrawals(
            Vector(RewardAccount(0, node.Credential.Key(bytes(91, 28))) -> BigInt(10)),
            None
          )
        ),
        proposed(100, node.GovAction.Info)
      ),
      node.PrevIds(hardFork = Some(actionId(200)), committee = Some(actionId(201)))
    )

  /** A Conway state with parameters of every kind, proposals of every kind ([[seeded]]), a pool
    * waiting to re-register, a definite update for the next epoch and two outputs, one with a
    * native reference script.
    */
  private def before: NewEpochState[Conway] =
    val c = conway(5, 10, 2)
    val gov = c.es.ls.utxo.gov
    val next = gov.curPParams.copy(minFeeA = 99)
    val enact = gov.drepPulsing.ratify.enact
    val dirty = gov.copy(
      proposals = seeded,
      prevPParams = gov.curPParams.copy(minFeeA = 7),
      futurePParams = FuturePParams.DefinitePParamsUpdate(next),
      drepPulsing = gov.drepPulsing.copy(ratify =
        gov.drepPulsing.ratify.copy(enact = enact.copy(params = next, prevParams = gov.curPParams))
      )
    )
    val utxo = node.Utxo.fromMap(
      Map(TxIn(bytes(1, 32), 0) -> nativeOut, TxIn(bytes(2, 32), 1) -> plainOut)
    )
    val pState =
      c.es.ls.cert.pState.copy(future = Sorted.map(Vector(pool(0) -> reRegistration(0, 0))))
    c.copy(es =
      c.es.copy(ls =
        c.es.ls.copy[Conway](
          cert = c.es.ls.cert.copy(pState = pState),
          utxo = c.es.ls.utxo.copy[Conway](utxo = UtxoTables(utxo), gov = dirty)
        )
      )
    )

  private def translated: NewEpochState[Dijkstra] =
    Translate.conwayToDijkstra(withGenesis, before).fold(e => fail(e.toString), identity)

  /** The fields Dijkstra adds are the genesis values and Conway's are kept, but the PlutusV4 model:
    * the era's parameters are the upgraded record read into Dijkstra's.
    */
  private def upgradedFrom(conway: ProtocolParams, dijkstra: PParams[Dijkstra]): Unit =
    assertEquals(Right(dijkstra), GovStateRecord.dijkstra.pparams(genesis.upgrade(conway)))
    val flat = GovStateRecord.view(dijkstra)
    assertEquals(flat.costModels(3), genesis.plutusV4CostModel.map(BigInt(_)))
    assertEquals(flat.leiosCommitteeSize, genesis.leiosCommitteeSize)
    assertEquals(flat.minFeeA, conway.minFeeA)

  test("every set of parameters is upgraded by the Dijkstra genesis") {
    val (c, d) = (before.es.ls.utxo.gov, translated.es.ls.utxo.gov)
    upgradedFrom(c.curPParams, d.cgsCurPParams)
    upgradedFrom(c.prevPParams, d.cgsPrevPParams)
    (c.futurePParams, d.cgsFuturePParams) match
      case (FuturePParams.DefinitePParamsUpdate(a), EraFuturePParams.DefinitePParamsUpdate(b)) =>
        upgradedFrom(a, b)
      case other => fail(s"the future parameters: $other")
    val (enact, eraEnact) = (c.drepPulsing.ratify.enact, ratifyOf(d).rsEnactState)
    upgradedFrom(enact.params, eraEnact.ensCurPParams)
    upgradedFrom(enact.prevParams, eraEnact.ensPrevPParams)
    assertEquals(
      FuturePParams.map(FuturePParams.PotentialPParamsUpdate(Some(c.curPParams)))(genesis.upgrade),
      FuturePParams.PotentialPParamsUpdate(Some(genesis.upgrade(c.curPParams)))
    )
  }

  private def ratifyOf(g: EraConwayGovState[Dijkstra]) =
    EraDRepPulsingState.extractDRepPulsingState(g.cgsDRepPulsingState)

  // the translated record is read into Dijkstra's, which the ledger state holds: a record that does
  // not read, which only a damaged one gives, is no verdict on a block (`TickFailure.GovRecord`)
  test("a Conway record that does not read into Dijkstra's stops the translation with its cause") {
    val short = node.Credential.Key(Bytes(Vector.fill(27)(1.toByte)))
    val ls = before.es.ls
    val g = ls.utxo.gov
    val pulser = g.drepPulsing
    val damaged = before.copy(es =
      before.es.copy(ls =
        ls.copy[Conway](utxo =
          ls.utxo.copy[Conway](gov =
            g.copy(drepPulsing =
              pulser.copy(ratify =
                pulser.ratify.copy(enact =
                  pulser.ratify.enact.copy(withdrawals = Map(short -> BigInt(1)))
                )
              )
            )
          )
        )
      )
    )
    Translate.conwayToDijkstra(withGenesis, damaged) match
      case Left(TickFailure.GovRecord(StoredGovError.Read(GovStateReadError.Withdrawal(_)))) => ()
      case other => fail(s"not the record's refusal: $other")
  }

  test("the governance, the accounts, the votes, the snapshots and the pots carry over") {
    val (b, a) = (before, translated)
    val c = b.es.ls.utxo.gov
    // Dijkstra's record: what is not a parameter is Conway's, each action read as Dijkstra's
    val d = a.es.ls.utxo.gov
    def actions(flat: Vector[node.GovActionState]) =
      flat.map(g => DijkstraProposals.action(g).fold(e => fail(e.toString), identity))
    assertEquals(
      Right(d.cgsProposals),
      DijkstraProposals.fromStored(xyz.kd5ujc.scarab.ledger.StoredProposals.stored(c.proposals)),
      "the proposals"
    )
    assertEquals(d.cgsCommittee, c.committee)
    assertEquals(d.cgsConstitution, c.constitution)
    val snapshot = d.cgsDRepPulsingState match
      case EraDRepPulsingState.DRComplete(s, _) => s
    val (flatSnapshot, flatRatify) = (c.drepPulsing.snapshot, c.drepPulsing.ratify)
    assertEquals(snapshot.psProposals, actions(flatSnapshot.proposals))
    assertEquals(
      (snapshot.psDRepDistr, snapshot.psDRepState, snapshot.psPoolDistr),
      (flatSnapshot.drepDistr, flatSnapshot.drepState, flatSnapshot.poolDistr)
    )
    assertEquals(ratifyOf(d).rsEnacted, actions(flatRatify.enacted))
    assertEquals(ratifyOf(d).rsEnactState.ensCommittee, flatRatify.enact.committee)
    assertEquals(
      ratifyOf(d).rsEnactState.ensPrevGovActionIds,
      ConwayProposals.roots(flatRatify.enact.prevIds)
    )
    assertEquals(a.es.ls.cert.dState, b.es.ls.cert.dState)
    assertEquals(a.es.ls.cert.vState, b.es.ls.cert.vState)
    assertEquals(
      a.es.ls.cert.pState.copy(vrfKeyHashes = b.es.ls.cert.pState.vrfKeyHashes),
      b.es.ls.cert.pState
    )
    assertEquals(a.es.snapshots, b.es.snapshots)
    assertEquals(a.es.chainAccount, b.es.chainAccount)
    assertEquals(a.es.nonMyopic, b.es.nonMyopic)
    assertEquals(a.es.ls.utxo.instantStake, b.es.ls.utxo.instantStake)
    assertEquals(
      (a.es.ls.utxo.deposited, a.es.ls.utxo.fees, a.es.ls.utxo.donation),
      (b.es.ls.utxo.deposited, b.es.ls.utxo.fees, b.es.ls.utxo.donation)
    )
    assertEquals((a.epoch, a.bprev, a.bcur, a.pd), (b.epoch, b.bprev, b.bcur, b.pd))
    assertSame(a.ru, b.ru)
    // pool 0 re-registers with its own key, which is counted once
    assertEquals(
      a.es.ls.cert.pState.vrfKeyHashes,
      Sorted.map(Vector(vrf(0) -> count(1), vrf(1) -> count(1)))
    )
  }

  // `translateProposals` (`Proposals.hs:246-255`, cardano-ledger 9df9f98c) keeps the roots and the
  // trees and translates each action; `fromConway` rebuilds them with `mkProposals`, which gives the
  // same of a store Conway's proposals already are
  test("Conway's proposals of every kind enter Dijkstra with their votes, roots and trees") {
    val (c, d) = (before.es.ls.utxo.gov.proposals, translated.es.ls.utxo.gov.cgsProposals)
    val (conway, dijkstra) = (EraProposals.proposalsActions(c), EraProposals.proposalsActions(d))
    assertEquals(conway.size, 8, "the actions seeded")
    assert(
      c.pGraph.grHardFork.unPGraph.values.exists(_.peChildren.nonEmpty),
      "a hard fork under another"
    )
    assert(
      c.pGraph.grCommittee.unPGraph.values.exists(_.peChildren.nonEmpty),
      "a committee update under a motion of no confidence"
    )
    assertEquals(
      DijkstraProposals.fromConway(c),
      DijkstraProposals.fromStored(node.StoredProposals.stored(c)),
      "fromConway and the record read as Dijkstra's"
    )
    assertEquals(Right(d), DijkstraProposals.fromConway(c), "the translated state's")
    assertEquals(d.pRoots, c.pRoots, "the roots")
    assertEquals(d.pGraph, c.pGraph, "the trees")
    assertEquals(dijkstra.map(_.gasId), conway.map(_.gasId), "the actions, in order")
    assertEquals(
      dijkstra.map(g => (g.gasCommitteeVotes, g.gasDRepVotes, g.gasStakePoolVotes)),
      conway.map(g => (g.gasCommitteeVotes, g.gasDRepVotes, g.gasStakePoolVotes)),
      "the votes"
    )
    assertEquals(
      dijkstra.map(g => (g.gasDeposit, g.gasReturnAddr, g.gasProposedIn, g.gasExpiresAfter)),
      conway.map(g => (g.gasDeposit, g.gasReturnAddr, g.gasProposedIn, g.gasExpiresAfter)),
      "the deposits, return accounts and epochs"
    )
  }

  test("the UTxO keeps its outputs, a native reference script read in another form too") {
    // w49 keeps a native script's original bytes (`upgradeNativeScript`, cardano-ledger fa5547e6
    // `Dijkstra/Scripts.hs:437-446`); w47 encoded this indefinite list anew (#1691)
    val (b, a) = (before.es.ls.utxo.utxo.utxo, translated.es.ls.utxo.utxo.utxo)
    assertEquals(a.get(TxIn(bytes(1, 32), 0)), Some(nativeOut))
    assertEquals(a.get(TxIn(bytes(2, 32), 1)), Some(plainOut))
    assertEquals((a.coin, a.count, a.stake, a.ptrStake), (b.coin, b.count, b.stake, b.ptrStake))
  }

  test("the next era of Conway is Dijkstra; with no Dijkstra genesis the translation is refused") {
    assertEquals(
      Translate
        .next(withGenesis, EraNes.InEra(ShelleyBasedEra.SConway, before))
        .map(_.map(_.toEra)),
      Right(Some(Era.Dijkstra))
    )
    assertEquals(
      Translate.next(globals, EraNes.InEra(ShelleyBasedEra.SConway, before)),
      Left(TickFailure.NoDijkstraGenesis)
    )
    assertEquals(
      Translate.next(withGenesis, EraNes.InEra(ShelleyBasedEra.SDijkstra, translated)),
      Right(None)
    )
  }

  private val none = GenesisInjections(
    false,
    InjectionSource.legacy(Vector.empty),
    InjectionSource.legacy(Vector.empty),
    InjectionSource.legacy(Vector.empty),
    InjectionSource.legacy(Vector.empty),
    InjectionSource.legacy(Vector.empty),
    Map.empty
  )

  test(
    "Dijkstra's injection of a state of the 11.1 layout is refused: that layout's Dijkstra is not held"
  ) {
    assertEquals(
      GenesisStart.inject(withGenesis, none, translated)(using ShelleyBasedEra.SDijkstra),
      Left(GenesisStartError.NotYet(DijkstraNotYet.LedgerState))
    )
  }
