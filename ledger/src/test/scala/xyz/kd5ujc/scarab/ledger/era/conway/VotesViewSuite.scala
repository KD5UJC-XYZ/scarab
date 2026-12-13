// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.era.conway

import cats.Eq
import munit.ScalaCheckSuite
import org.scalacheck.Gen
import org.scalacheck.Prop.forAll
import org.scalacheck.rng.Seed
import scala.collection.immutable.{HashMap, SortedMap}
import xyz.kd5ujc.scarab.codec.{Bytes, Rational}
import xyz.kd5ujc.scarab.ledger.{
  Committee,
  Credential as FlatCredential,
  DRepVotingThresholds,
  GovAction,
  GovActionId,
  GovActionState as FlatGovActionState,
  PoolVotingThresholds,
  PrevIds,
  Proposal,
  Proposals as FlatProposals,
  RewardAccount,
  StoredProposals,
  TestLedger,
  Vote
}
import xyz.kd5ujc.scarab.ledger.era.Proposals
import xyz.kd5ujc.scarab.ledger.rules.{ConwayPulser, Convert, RewardPulserFixture}
import xyz.kd5ujc.scarab.ledger.state.*
import xyz.kd5ujc.scarab.ledger.state.conwayProposalsEq

/** The read-only views of the era's vote maps the node's flat record of Conway's proposals holds
  * ([[VotesView]], the Optimisation approved 2026-12-11): each is the immutable `Map` of its
  * entries with the flat keys (equal both ways, of the same hash, equal by cats' `Eq`, of the same
  * size, each entry once), looks a key up as that `Map` does (a key of another length than its
  * role's held by none, a key's credential and a script's of one hash two keys), gives that `Map`
  * with an entry added or removed, and gives back the typed map it views to a reader of its role
  * only. The record of the proposals reads back into the proposals it was made of, and so do the
  * proposals EPOCH leaves after enacting and expiring actions (`proposalsApplyEnactment`); the
  * record compares as the record of the same entries in plain maps does, and the flat pulser and
  * its RATIFY give on it what they give on the record drawn in plain maps, one vote of a DRep or a
  * pool deciding an action as there (`ConwayPulser.freshOver`).
  */
class VotesViewSuite extends ScalaCheckSuite:
  import RewardPulserFixture.{bytes, compact, credential, ok, pool}

  given Eq[Vote] = Eq.fromUniversalEquals

  private val vote: Gen[Vote] = Gen.oneOf(Vote.Yes, Vote.No, Vote.Abstain)

  private def keyHash[R <: KeyRole](n: Int): KeyHash[R] = ok(KeyHash.fromBytes[R](bytes(n, 28)))

  /** The credential of role `R` made from `n`: a script's for odd `n`, a key's for even. */
  private def voter[R <: KeyRole](n: Int): Credential[R] =
    if n % 2 == 0 then Credential.KeyHashObj[R](keyHash[R](n))
    else Credential.ScriptHashObj[R](ok(ScriptHash.fromBytes(bytes(n, 28))))

  private def votes[T: cats.Order](key: Int => T): Gen[SortedMap[T, Vote]] =
    Gen
      .choose(0, 6)
      .flatMap(n => Gen.listOfN(n, Gen.zip(Gen.choose(0, 9), vote)))
      .map(es => Sorted.map(es.map((k, v) => key(k) -> v)))

  /** Votes of the voters `key(0)` to `key(3)`, mostly yes: the three that count in the pulser's
    * state ([[state]]) and one that does not.
    */
  private def ballots[T: cats.Order](key: Int => T): Gen[SortedMap[T, Vote]] =
    val leaning = Gen.frequency(3 -> Vote.Yes, 1 -> Vote.No, 1 -> Vote.Abstain)
    Gen
      .choose(0, 4)
      .flatMap(n => Gen.listOfN(n, Gen.zip(Gen.choose(0, 3), leaning)))
      .map(es => Sorted.map(es.map((k, v) => key(k) -> v)))

  private def committeeVotes(base: Int) = votes(n => voter[HotCommittee](base + n))
  private def drepVotes(base: Int) = votes(n => voter[DRepRole](base + n))
  private def poolVotes(base: Int) = votes(n => keyHash[StakePool](base + n))

  // ---- the views, the laws of a `Map`

  /** The laws of the views of one role: `view` of a typed map, `back` its keys as the flat
    * record's, `absent` a flat key none of the typed maps drawn holds, and `wrong` one of another
    * length.
    */
  private def laws[K, T](
      role: String,
      typed: Gen[SortedMap[T, Vote]],
      view: SortedMap[T, Vote] => Map[K, Vote],
      back: T => K,
      absent: K,
      wrong: K,
      unwrap: Map[K, Vote] => Option[SortedMap[T, Vote]]
  ): Unit =
    def plain(t: SortedMap[T, Vote]): Map[K, Vote] =
      HashMap.from(t.iterator.map((k, v) => back(k) -> v))

    property(s"$role: a view is the immutable Map of its entries, both ways and by hash and Eq") {
      forAll(typed) { t =>
        val (v, m) = (view(t), plain(t))
        assertEquals(v, m, "the view equals the Map")
        assertEquals(m, v, "the Map equals the view")
        assertEquals(v.hashCode, m.hashCode, "the hashes")
        assert(Eq[Map[K, Vote]].eqv(v, m), "cats' Eq of the view and the Map")
        assert(Eq[Map[K, Vote]].eqv(m, v), "cats' Eq of the Map and the view")
        assertEquals(v.toString, Map.from(v.iterator).toString, "shown as the Map of its entries")
        t.headOption.foreach { (k, x) =>
          val other = m.updated(back(k), if x == Vote.Yes then Vote.No else Vote.Yes)
          assertNotEquals(v, other, "another vote is another map")
          assert(!Eq[Map[K, Vote]].eqv(v, other), "and so by cats' Eq")
        }
      }
    }

    property(s"$role: get and contains agree with the Map, a key of another length held by none") {
      forAll(typed) { t =>
        val (v, m) = (view(t), plain(t))
        t.foreach { (k, x) =>
          assertEquals(v.get(back(k)), Some(x), s"the vote of $k")
          assert(v.contains(back(k)), s"$k is held")
        }
        Vector(absent, wrong).foreach { k =>
          assertEquals(v.get(k), m.get(k), s"$k")
          assertEquals(v.get(k), None, s"$k is not held")
          assert(!v.contains(k), s"$k is not contained")
        }
      }
    }

    property(s"$role: the size, and each entry once in the typed map's order") {
      forAll(typed) { t =>
        val v = view(t)
        val entries = v.iterator.toVector
        assertEquals(v.size, t.size, "the size")
        assertEquals(v.knownSize, t.size, "the known size")
        assertEquals(v.isEmpty, t.isEmpty, "empty")
        assertEquals(entries, t.toVector.map((k, x) => back(k) -> x), "the entries in order")
        assertEquals(entries.map(_._1).distinct.size, entries.size, "each key once")
      }
    }

    property(s"$role: an update gives the Map of the entries with the change") {
      forAll(typed, vote) { (t, x) =>
        val (v, m) = (view(t), plain(t))
        (t.keysIterator.take(1).map(back).toVector :+ absent).foreach { k =>
          assertEquals(v.updated(k, x), m.updated(k, x), s"$k updated")
          assertEquals(v.removed(k), m.removed(k), s"$k removed")
        }
      }
    }

    property(s"$role: a view gives back the typed map it views, and a plain Map none") {
      forAll(typed) { t =>
        assert(unwrap(view(t)).exists(_ eq t), "the same typed map")
        assertEquals(unwrap(plain(t)), None, "a plain Map is converted")
      }
    }

  laws[FlatCredential, Credential[HotCommittee]](
    "the committee",
    committeeVotes(0),
    VotesView.committee,
    Convert.back,
    Convert.back(voter[HotCommittee](90)),
    FlatCredential.Key(bytes(1, 27)),
    VotesView.committeeOf
  )
  laws[FlatCredential, Credential[DRepRole]](
    "the DReps",
    drepVotes(0),
    VotesView.drep,
    Convert.back,
    Convert.back(voter[DRepRole](91)),
    FlatCredential.Script(bytes(1, 29)),
    VotesView.drepOf
  )
  laws[Bytes, KeyHash[StakePool]](
    "the pools",
    poolVotes(0),
    VotesView.pool,
    _.bytes,
    keyHash[StakePool](92).bytes,
    bytes(1, 32),
    VotesView.poolOf
  )

  property("a view of one role is given back to a reader of that role only") {
    forAll(committeeVotes(0), drepVotes(0)) { (c, d) =>
      assertEquals(VotesView.drepOf(VotesView.committee(c)), None, "the committee's to the DReps'")
      assertEquals(VotesView.committeeOf(VotesView.drep(d)), None, "the DReps' to the committee's")
    }
  }

  /** `c` with its hash as the other kind of credential. */
  private def otherKind[R <: KeyRole](c: Credential[R]): Credential[R] = c match
    case Credential.KeyHashObj(h) => Credential.ScriptHashObj[R](ok(ScriptHash.fromBytes(h.bytes)))
    case Credential.ScriptHashObj(h) => Credential.KeyHashObj[R](ok(KeyHash.fromBytes[R](h.bytes)))

  /** A view of `role` over the credential `n` and, with `both`, the other kind of the same hash. */
  private def ofOneHash[R <: KeyRole](
      role: String,
      view: SortedMap[Credential[R], Vote] => Map[FlatCredential, Vote]
  )(using cats.Order[Credential[R]]): Unit =
    property(s"$role: a key's credential and a script's of one hash are two keys of a view") {
      forAll(Gen.choose(0, 9), vote, vote) { (n, x, y) =>
        val (c, other) = (voter[R](n), otherKind(voter[R](n)))
        val alone = view(Sorted.map(Vector(c -> x)))
        val both = view(Sorted.map(Vector(c -> x, other -> y)))
        assertEquals(alone.get(Convert.back(other)), None, "the other kind, not held")
        assert(!alone.contains(Convert.back(other)), "the other kind, not contained")
        assertEquals(both.size, 2, "both held")
        assertEquals(both.get(Convert.back(c)), Some(x), "the vote of the one")
        assertEquals(both.get(Convert.back(other)), Some(y), "the vote of the other")
      }
    }

  ofOneHash[HotCommittee]("the committee", VotesView.committee)
  ofOneHash[DRepRole]("the DReps", VotesView.drep)

  // ---- the record of the proposals

  private val ids: Gen[Vector[GovActionId]] =
    Gen
      .choose(0, 7)
      .flatMap(n => Gen.listOfN(n, Gen.zip(Gen.choose(0, 250), Gen.choose(0, 3))))
      .map(_.distinctBy(identity).toVector.map((b, i) => GovActionId(bytes(b, 32), BigInt(i))))

  private def account(n: Int): RewardAccount = RewardAccount(0, Convert.back(credential(n)))

  /** The action of `kind`, under `previous` where its purpose has a parent. */
  private def actionOf(kind: Int, previous: Option[GovActionId]): GovAction = kind match
    case 0 => GovAction.ParameterChange(previous, TestLedger.conwayUpdate(16 -> 99), None)
    case 1 => GovAction.HardFork(previous, 11, 0)
    case 2 => GovAction.NoConfidence(previous)
    case 3 =>
      GovAction.UpdateCommittee(
        previous,
        Set(Convert.back(voter[ColdCommittee](40))),
        Map(Convert.back(voter[ColdCommittee](44)) -> BigInt(60)),
        Rational(1, 2)
      )
    case 4 => GovAction.NewConstitution(previous, None)
    case 5 => GovAction.TreasuryWithdrawals(Vector(account(1) -> BigInt(10)), None)
    case _ => GovAction.Info

  /** Conway's proposals: actions of every kind with the votes of each role, under the roots `roots`
    * or earlier actions of their trees, their ids in another order than the one they were proposed
    * in, some expiring after epoch 9 and the others after epoch 12; beside them the flat record
    * they were drawn as, each vote map a plain `Map`, made without the views.
    */
  private def drawnRecord(roots: PrevIds): Gen[(FlatProposals, Proposals[Conway])] =
    ids.flatMap(ids =>
      ids
        .foldLeft(Gen.const(FlatProposals(Vector.empty, roots))) { (acc, id) =>
          for
            record <- acc
            kind <- Gen.choose(0, 6)
            pick <- Gen.choose(0, 7)
            committee <- ballots(n => voter[HotCommittee](50 + n))
            dreps <- ballots(n => voter[DRepRole](60 + n))
            pools <- ballots(n => keyHash[StakePool](n))
            deposit <- Gen.choose(0L, 1000000L)
            returnTo <- Gen.choose(0, 8)
            expiresAfter <- Gen.oneOf(9, 12)
          yield
            val purpose =
              xyz.kd5ujc.scarab.ledger.GovActions.lineage(actionOf(kind, None)).map(_._1)
            val parents = purpose.fold(Vector(Option.empty[GovActionId]))(p =>
              roots.get(p) +: record.actions.collect {
                case g if xyz.kd5ujc.scarab.ledger.GovActions.lineage(g.action).exists(_._1 == p) =>
                  Some(g.id)
              }
            )
            val gas = FlatGovActionState(
              id,
              committee.iterator.map((k, v) => Convert.back(k) -> v).toMap,
              dreps.iterator.map((k, v) => Convert.back(k) -> v).toMap,
              pools.iterator.map((k, v) => k.bytes -> v).toMap,
              Proposal(
                BigInt(deposit),
                account(returnTo),
                actionOf(kind, parents(pick % parents.size))
              ),
              BigInt(8),
              BigInt(expiresAfter)
            )
            record.add(gas).getOrElse(record)
        }
        .map(record => record -> StoredProposals.typed(record))
    )

  /** Conway's proposals drawn by [[drawnRecord]]. */
  private def proposals(roots: PrevIds): Gen[Proposals[Conway]] = drawnRecord(roots).map(_._2)

  private val roots: Gen[PrevIds] =
    val root = Gen.option(Gen.choose(0, 250).map(b => GovActionId(bytes(b, 32), BigInt(9))))
    Gen.zip(root, root, root, root).map(PrevIds(_, _, _, _))

  private val drawn: Gen[Proposals[Conway]] = roots.flatMap(proposals)

  /** Of `ps`, actions EPOCH may enact: the first under each tree's root and the first of no tree,
    * in the order proposed.
    */
  private def enactable(ps: Proposals[Conway]) =
    val roots = ps.pRoots
    val underRoots = Set(
      roots.grPParamUpdate.prChildren.headOption.map(_.unGovPurposeId),
      roots.grHardFork.prChildren.headOption.map(_.unGovPurposeId),
      roots.grCommittee.prChildren.headOption.map(_.unGovPurposeId),
      roots.grConstitution.prChildren.headOption.map(_.unGovPurposeId)
    ).flatten
    val ofNoTree = ConwayProposals
      .toStored(ps)
      .actions
      .find(g => xyz.kd5ujc.scarab.ledger.GovActions.lineage(g.action).isEmpty)
      .map(_.id)
    Proposals
      .proposalsActions(ps)
      .filter(g => underRoots.contains(g.gasId) || ofNoTree.contains(g.gasId))

  property(
    "the proposals EPOCH leaves after enacting and expiring actions read back from their record"
  ) {
    val drawnWithExpiry =
      drawn.flatMap(ps => Gen.someOf(Proposals.proposalsActions(ps).map(_.gasId)).map(ps -> _))
    forAll(drawnWithExpiry) { case (ps, expiring) =>
      val enacted = enactable(ps)
      val expired = expiring.toSet -- enacted.map(_.gasId)
      val (after, _, _, _) = Proposals.proposalsApplyEnactment(enacted, expired, ps)
      assertEquals(ConwayProposals.fromStored(ConwayProposals.toStored(after)), Right(after))
    }
  }

  /** The record `record` with each vote map a plain `Map` of its entries. */
  private def materialised(record: FlatProposals): FlatProposals =
    record.copy(actions =
      record.actions.map(g =>
        g.copy(
          committeeVotes = HashMap.from(g.committeeVotes),
          drepVotes = HashMap.from(g.drepVotes),
          poolVotes = HashMap.from(g.poolVotes)
        )
      )
    )

  property("the record of Conway's proposals reads back into them") {
    forAll(drawn) { ps =>
      assertEquals(ConwayProposals.fromStored(ConwayProposals.toStored(ps)), Right(ps))
    }
  }

  property("the record reads its vote maps back as the typed maps, and a plain record as equal") {
    forAll(drawn) { ps =>
      val record = ConwayProposals.toStored(ps)
      Proposals.proposalsActions(ps).zip(record.actions).foreach { (gas, flat) =>
        assert(VotesView.committeeOf(flat.committeeVotes).exists(_ eq gas.gasCommitteeVotes))
        assert(VotesView.drepOf(flat.drepVotes).exists(_ eq gas.gasDRepVotes))
        assert(VotesView.poolOf(flat.poolVotes).exists(_ eq gas.gasStakePoolVotes))
      }
      assertEquals(ConwayProposals.fromStored(materialised(record)), Right(ps), "a plain record")
    }
  }

  property("the record compares as the record of the same entries in plain maps") {
    forAll(drawn, drawn) { (a, b) =>
      val (ra, rb) = (ConwayProposals.toStored(a), ConwayProposals.toStored(b))
      assertEquals(ra, materialised(ra), "the record and its plain one")
      assertEquals(ra.hashCode, materialised(ra).hashCode, "their hashes")
      assertEquals(
        Eq[Proposals[Conway]].eqv(a, b),
        materialised(ra) == materialised(rb),
        "the governance state's Eq of the proposals"
      )
      assert(Eq[Proposals[Conway]].eqv(a, a), "reflexive")
    }
  }

  // ---- the flat pulser and RATIFY on the views

  private val epoch = 10

  /** A Conway state whose voters of every role count: nine accounts delegating to three pools and
    * three DReps, each of a third of the stake, a committee of three members with hot keys and a
    * threshold of one half, the pools' and the DReps' thresholds one third for every action, and a
    * treasury.
    */
  private val state: EpochState[Conway] =
    val nes = RewardPulserFixture.conway(epoch, accounts = 9, pools = 3)
    val ls = nes.es.ls
    val dreps = Sorted.map(Vector.range(0, 3).map { d =>
      voter[DRepRole](60 + d) -> DRepState(
        EpochNo.fromUnsigned(100L),
        None,
        compact(500),
        Sorted.set(Vector.range(0, 9).filter(_ % 3 == d).map(credential))
      )
    })
    val accounts = ConwayAccounts(ls.cert.dState.accounts.states.transform((c, a) =>
      val n = Vector.range(0, 9).find(credential(_) == c).getOrElse(0)
      a.copy(drep = voter[DRepRole](60 + n % 3) match
        case Credential.KeyHashObj(h)    => Some(DRep.DRepKeyHash(h))
        case Credential.ScriptHashObj(h) => Some(DRep.DRepScriptHash(h)))
    ))
    val members = Vector.range(0, 3).map(n => voter[ColdCommittee](40 + 2 * n))
    val committeeState = CommitteeState(
      Sorted.map(
        members.zipWithIndex.map((c, n) =>
          c -> CommitteeAuthorization.CommitteeHotCredential(voter[HotCommittee](50 + n))
        )
      )
    )
    val cert = ls.cert.copy(
      vState = ls.cert.vState.copy(dreps = dreps, committeeState = committeeState),
      dState = ls.cert.dState.copy(accounts = accounts)
    )
    val third = Rational(1, 3)
    val gov = ls.utxo.gov.copy(
      committee =
        Some(Committee(members.map(c => Convert.back(c) -> BigInt(100)).toMap, Rational(1, 2))),
      curPParams = ls.utxo.gov.curPParams.copy(
        poolVotingThresholds = PoolVotingThresholds(third, third, third, third, third),
        drepVotingThresholds =
          DRepVotingThresholds(third, third, third, third, third, third, third, third, third, third)
      )
    )
    nes.es.copy(ls = ls.copy[Conway](cert = cert, utxo = ls.utxo.copy[Conway](gov = gov)))

  private def pulsed(record: FlatProposals) =
    ConwayPulser.freshOver(
      RewardPulserFixture.globals,
      state,
      EpochNo.fromUnsigned(epoch.toLong),
      record
    )

  property("the flat pulser and its RATIFY give on the views what they give on the plain record") {
    forAll(drawnRecord(PrevIds())) { (plain, ps) =>
      val record = ConwayProposals.toStored(ps)
      val (onViews, onPlain) = (pulsed(record), pulsed(plain))
      assertEquals(onViews, onPlain, "the pulser's snapshot and ratification")
      assertEquals(
        onViews.ratify.enacted.map(_.id),
        onPlain.ratify.enacted.map(_.id),
        "the actions enacted, in order"
      )
      assertEquals(onViews.ratify.expired, onPlain.ratify.expired, "the actions expired")
      assertEquals(
        record.depositsByCredential,
        plain.depositsByCredential,
        "the deposits by credential"
      )
    }
  }

  test(
    "one vote of a DRep or a pool decides a hard fork on the views as on the plain record, and " +
      "an action past its expiry expires"
  ) {
    val hardFork = GovActionId(bytes(1, 32), BigInt(0))
    val info = GovActionId(bytes(2, 32), BigInt(0))
    // two of the three members, one of the three DReps and one of the three pools: each just enough
    def record(drepVote: Vote, poolVote: Vote): FlatProposals =
      FlatProposals(
        Vector(
          FlatGovActionState(
            hardFork,
            Map(
              Convert.back(voter[HotCommittee](50)) -> Vote.Yes,
              Convert.back(voter[HotCommittee](51)) -> Vote.Yes
            ),
            Map(Convert.back(voter[DRepRole](61)) -> drepVote),
            Map(pool(1).bytes -> poolVote),
            Proposal(BigInt(0), account(0), actionOf(1, None)),
            BigInt(8),
            BigInt(12)
          ),
          FlatGovActionState(
            info,
            Map.empty,
            Map.empty,
            Map.empty,
            Proposal(BigInt(0), account(0), GovAction.Info),
            BigInt(8),
            BigInt(9)
          )
        ),
        PrevIds()
      )
    Vector(
      (Vote.Yes, Vote.Yes, Vector(hardFork)),
      (Vote.No, Vote.Yes, Vector.empty),
      (Vote.Yes, Vote.No, Vector.empty)
    ).foreach { (drepVote, poolVote, enacted) =>
      val plain = record(drepVote, poolVote)
      val views = ConwayProposals.toStored(StoredProposals.typed(plain))
      Vector("the views" -> views, "the plain record" -> plain).foreach { (on, r) =>
        val ratify = pulsed(r).ratify
        val votes = s"$on, the DRep voting $drepVote and the pool $poolVote"
        assertEquals(ratify.enacted.map(_.id), enacted, s"$votes: the actions enacted")
        assertEquals(ratify.expired, Set(info), s"$votes: the actions expired")
      }
    }
  }

  test("the pulser's scenarios enact and expire actions and hold votes of each role that count") {
    val draws = 200
    val outcomes = (0 until draws).map { n =>
      val ps = Gen
        .const(PrevIds())
        .flatMap(proposals)
        .pureApply(org.scalacheck.Gen.Parameters.default, Seed(n.toLong))
      val record = ConwayProposals.toStored(ps)
      val ratify = pulsed(record).ratify
      (
        ratify.enacted.nonEmpty,
        record.actions.exists(
          _.committeeVotes.keysIterator.exists(k =>
            Vector.range(0, 3).exists(n => Convert.back(voter[HotCommittee](50 + n)) == k)
          )
        ),
        record.actions.exists(
          _.drepVotes.keysIterator.exists(k =>
            Vector.range(0, 3).exists(n => Convert.back(voter[DRepRole](60 + n)) == k)
          )
        ),
        record.actions.exists(
          _.poolVotes.keysIterator.exists(k => Vector.range(0, 3).exists(n => pool(n).bytes == k))
        ),
        ratify.expired.nonEmpty
      )
    }
    val counts = Vector(
      outcomes.count(_._1),
      outcomes.count(_._2),
      outcomes.count(_._3),
      outcomes.count(_._4),
      outcomes.count(_._5)
    )
    assert(
      counts.forall(_ >= draws / 20),
      s"enacted, committee, DRep, pool votes, expired: $counts"
    )
  }
