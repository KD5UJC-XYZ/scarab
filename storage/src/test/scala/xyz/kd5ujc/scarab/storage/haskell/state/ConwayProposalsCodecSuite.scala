// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.storage.haskell.state

import java.nio.file.{Files, Path}
import munit.ScalaCheckSuite
import org.scalacheck.Gen
import org.scalacheck.Prop.forAll
import org.scalacheck.rng.Seed
import xyz.kd5ujc.scarab.codec.{Bytes, Cbor, Node, Value}
import xyz.kd5ujc.scarab.ledger.{
  Credential,
  GovAction,
  GovActionId,
  GovActionState,
  GovActions,
  PrevIds,
  Proposal,
  Proposals,
  Purposeful,
  RewardAccount,
  Vote
}
import xyz.kd5ujc.scarab.ledger.era.{
  ConwayGovState as EraConwayGovState,
  ProposalProcedure,
  Proposals as EraProposals,
  ProposalsReadError
}
import xyz.kd5ujc.scarab.ledger.era.conway.ConwayProposals
import xyz.kd5ujc.scarab.ledger.era.dijkstra.DijkstraProposals
import xyz.kd5ujc.scarab.ledger.rules.Convert
import xyz.kd5ujc.scarab.ledger.state.{Conway, Dijkstra, ProtVer, ShelleyBasedEra, Word64}
import xyz.kd5ujc.scarab.models.runtime.{Codec, DecodeError}

import DecodeError.Kind
import NodeOrders.given
import Wire.imap

/** Conway's proposals in the Haskell state's encoding ([[NodeTypeCodecs.conwayProposals]]), which
  * Conway's governance state holds as the era's: the proposals read from a flat store are written
  * to what that store was written to by the node's flat record ([[flatRecord]], a copy of that
  * writer), at each version a Conway state is written at, by the reference's and the native
  * snapshot's codecs of both layouts, for stores of actions of every purpose under roots, with the
  * votes of each role, voters of both credential kinds, several votes to an action and ids in
  * another order than the one they were proposed in, and 23 and 24 actions and votes of each role,
  * on either side of the ledger's switch to indefinite framing; the writer's bounds are the flat
  * writer's; and those bytes read back into the same proposals. Dijkstra's governance state, whose
  * writer now writes its vote maps through the same views, writes its proposals as it did
  * ([[flatDijkstraRecord]]). A native snapshot's proposals are read as written and then built as
  * `mkProposals` builds them (`Proposals.hs:338-354`, cardano-ledger f649f975), so an action that
  * attaches to nothing, or an id recorded twice, is refused.
  */
class ConwayProposalsCodecSuite extends ScalaCheckSuite:
  /** The writer of the node's flat record of the proposals as it stood: `encCBOR (roots, props)`
    * (`Proposals.hs:385-388`, cardano-ledger f649f975) over the flat action states.
    */
  private def flatRecord(using ProtVer): Codec[Proposals] =
    Record
      .of[(PrevIds, Vector[GovActionState])](
        (HaskellStateCodecs.prevIds, Wire.seqOf(HaskellStateCodecs.govActionState))
      )
      .imap((roots, actions) => Proposals(actions, roots))(p => (p.roots, p.actions))

  /** A flat store and Conway's proposals read from it. */
  private val stores: Gen[(Proposals, EraProposals[Conway])] =
    StateGen.storedConwayProposals(Gen.choose(0, 8))

  private def version(major: Long): ProtVer = ProtVer(Word64.fromUnsigned(major), Word64.zero)

  private def read[A](codec: Codec[A], bytes: Bytes): Either[DecodeError, A] =
    codec.decodeBytes(bytes, HaskellState.limits)

  /** The codecs of Conway's proposals of each family: the reference's and a native snapshot's, in
    * the 11.1 layout and the Leios build's.
    */
  private def families(using ProtVer): Vector[(String, Codec[EraProposals[Conway]])] =
    Vector(
      "the reference's" -> HaskellStateCodecs.conwayProposals,
      "the Leios reference's" -> LeiosStateCodecs.conwayProposals,
      "a snapshot's" -> NativeStateCodecs.conwayProposals,
      "a Leios snapshot's" -> NativeLeiosStateCodecs.conwayProposals,
      "the 12.0 reference's" -> Node12StateCodecs.conwayProposals,
      "a 12.0 snapshot's" -> NativeNode12StateCodecs.conwayProposals
    )

  Vector(9L, 10L, 11L).foreach { major =>
    given ProtVer = version(major)

    property(s"at version $major Conway's proposals are written as the flat store they read") {
      forAll(stores) { case (store, ps) =>
        val bytes = flatRecord.encodeUnchecked(store)
        families.foreach { (family, codec) =>
          assertEquals(codec.encodeUnchecked(ps), bytes, s"$family bytes")
          assertEquals(
            codec.check(ps),
            flatRecord.check(store),
            s"the bounds $family writer checks"
          )
        }
      }
    }

    property(s"at version $major the bytes of the flat store read back into the proposals") {
      forAll(stores) { case (store, ps) =>
        val bytes = flatRecord.encodeUnchecked(store)
        families.foreach((family, codec) => assertEquals(read(codec, bytes), Right(ps), family))
      }
    }
  }

  /** An action's state whose last item, the epoch it expires after, is a byte string. */
  private type BadExpiry =
    (
        GovActionId,
        Map[Credential, Vote],
        Map[Credential, Vote],
        Map[Bytes, Vote],
        Proposal,
        BigInt,
        Bytes
    )

  private def badExpiry(using ProtVer): Codec[(PrevIds, Vector[BadExpiry])] =
    val c = HaskellStateCodecs
    Record.of[(PrevIds, Vector[BadExpiry])](
      (
        c.prevIds,
        Wire.seqOf(
          Record.of[BadExpiry](
            (
              c.govActionId,
              Wire.sortedMapOf(c.nodeCredential, c.vote),
              Wire.sortedMapOf(c.nodeCredential, c.vote),
              Wire.sortedMapOf(Wire.hash(28), c.vote),
              c.proposal,
              Wire.word(64),
              Wire.hash(28)
            )
          )
        )
      )
    )

  test(
    "a malformed item of an action's state is named in the error's path, as the flat reader names it"
  ) {
    given ProtVer = version(10)
    val bytes = badExpiry.encodeUnchecked(
      (
        PrevIds(),
        Vector(
          (
            GovActionId(Bytes.wrap(Array.fill(32)(1.toByte)), 0),
            Map.empty,
            Map.empty,
            Map.empty,
            Proposal(
              0,
              RewardAccount(0, Credential.Key(Bytes.wrap(Array.fill(28)(9.toByte)))),
              GovAction.Info
            ),
            BigInt(1),
            Bytes.wrap(Array.fill(28)(7.toByte))
          )
        )
      )
    )
    val flat = read(flatRecord, bytes).swap.map(_.deepest.path).toOption
    assert(
      flat.exists(_.lastOption.contains("expiresAfter")),
      s"the flat reader's path: $flat"
    )
    families.foreach { (family, codec) =>
      assertEquals(read(codec, bytes).swap.map(_.deepest.path).toOption, flat, family)
    }
  }

  // ---- the framing of a long sequence of actions and of large vote maps

  /** A store of `n` information actions, the first with `n` votes of each role: the ledger writes a
    * sequence or a map of up to 23 entries with a definite head and a longer one indefinite
    * (`Writer.variableArray`, `Writer.variableMap`).
    */
  private def wide(n: Int): Proposals =
    def hash(i: Int, role: Int) = Bytes.wrap(Array.fill(28)(role.toByte).updated(0, i.toByte))
    val voted = GovActionState(
      id(100),
      (0 until n).map(i => (Credential.Key(hash(i, 1)): Credential) -> Vote.Yes).toMap,
      (0 until n).map(i => (Credential.Script(hash(i, 2)): Credential) -> Vote.No).toMap,
      (0 until n).map(i => hash(i, 3) -> Vote.Abstain).toMap,
      Proposal(0, RewardAccount(0, Credential.Key(hash(0, 4))), GovAction.Info),
      1,
      7
    )
    Proposals(voted +: Vector.tabulate(n - 1)(i => gas(10 + i, GovAction.Info)), PrevIds())

  Vector(23, 24).foreach { n =>
    test(s"$n actions, and $n votes of each role, are written as the flat store and read back") {
      val store = wide(n)
      val ps =
        ConwayProposals.fromStored(store).fold(e => fail(s"the store does not read: $e"), identity)
      Vector(9L, 10L, 11L).foreach { major =>
        given ProtVer = version(major)
        val bytes = flatRecord.encodeUnchecked(store)
        assertEquals(bytes.value.contains(0x9f.toByte), n > 23, s"an indefinite sequence at $major")
        assertEquals(bytes.value.contains(0xbf.toByte), n > 23, s"indefinite vote maps at $major")
        families.foreach { (family, codec) =>
          val written = codec.encodeUnchecked(ps)
          assertEquals(written, bytes, s"$family bytes at version $major")
          val back = read(codec, written)
          assertEquals(back, Right(ps), s"$family reading at version $major")
          assertEquals(back.map(codec.encodeUnchecked), Right(bytes), s"$family again at $major")
        }
      }
    }
  }

  // ---- Dijkstra's proposals, whose writer shares the views

  private type FlatDijkstraAction = (
      GovActionId,
      Map[Credential, Vote],
      Map[Credential, Vote],
      Map[Bytes, Vote],
      ProposalProcedure[Dijkstra],
      BigInt,
      BigInt
  )

  /** The writer of Dijkstra's proposals as it stood: each action's vote maps as plain maps of the
    * flat keys (`Convert.back`, a pool's hash), written in key order.
    */
  private def flatDijkstraRecord(using
      ProtVer
  ): Codec[(PrevIds, Vector[FlatDijkstraAction])] =
    val c = LeiosStateCodecs
    Record.of[(PrevIds, Vector[FlatDijkstraAction])](
      (
        c.prevIds,
        Wire.seqOf(
          Record.of[FlatDijkstraAction](
            (
              c.govActionId,
              Wire.sortedMapOf(c.nodeCredential, c.vote),
              Wire.sortedMapOf(c.nodeCredential, c.vote),
              Wire.sortedMapOf(Wire.hash(28), c.vote),
              c.dijkstraProposal,
              Wire.word(64),
              Wire.word(64)
            )
          )
        )
      )
    )

  private def flatDijkstra(ps: EraProposals[Dijkstra]): (PrevIds, Vector[FlatDijkstraAction]) =
    (
      ConwayProposals.prevIds(EraProposals.toPrevGovActionIds(ps.pRoots)),
      ps.pProps.toVector.map(gas =>
        (
          gas.gasId,
          gas.gasCommitteeVotes.iterator.map((k, v) => Convert.back(k) -> v).toMap,
          gas.gasDRepVotes.iterator.map((k, v) => Convert.back(k) -> v).toMap,
          gas.gasStakePoolVotes.iterator.map((k, v) => k.bytes -> v).toMap,
          gas.gasProposalProcedure,
          gas.gasProposedIn.toBigInt,
          gas.gasExpiresAfter.toBigInt
        )
      )
    )

  /** The governance state's items as written: the proposals are the first. */
  private val items: Codec[(Bytes, Bytes, Bytes, Bytes, Bytes, Bytes, Bytes)] =
    val raw = LeiosStateCodecs.rawItem
    Record.of[(Bytes, Bytes, Bytes, Bytes, Bytes, Bytes, Bytes)](
      (raw, raw, raw, raw, raw, raw, raw)
    )

  private val dijkstraVersion: ProtVer = Versions.eraLow(ShelleyBasedEra.SDijkstra)

  /** The governance state of the Leios build's recorded Dijkstra state at slot 207
    * (`fixtures/leios/state-w49/dijkstra-207`, as `DijkstraPParamsStateSuite` reads it): `[2,
    * [ledger, header, Peras]]`, the ledger's eighth era, its epoch state's ledger state's
    * `UTxOState` 's fourth item.
    */
  private lazy val dijkstraGov: EraConwayGovState[Dijkstra] =
    def items(n: Node): Vector[Node] = n.value match
      case Value.Arr(xs) => xs
      case other         => fail(s"not an array: $other")
    val bytes = Files.readAllBytes(Path.of("fixtures/leios/state-w49/dijkstra-207/state"))
    val root =
      Cbor.decode(Bytes.wrap(bytes), HaskellState.limits).fold(e => fail(e.toString), identity)
    val gov = Vector(1, 0, 7, 1, 1, 4, 1, 1, 3).foldLeft(root)((n, i) => items(n)(i))
    LeiosStateCodecs
      .dijkstraGovState(using dijkstraVersion)
      .decode(gov)
      .fold(e => fail(e.render), identity)

  property("Dijkstra's governance state writes its proposals as the flat writer did") {
    given ProtVer = dijkstraVersion
    forAll(stores) { case (store, _) =>
      val ps = DijkstraProposals
        .fromStored(store)
        .fold(e => fail(s"the store does not read as Dijkstra's: $e"), identity)
      val gov = dijkstraGov.copy(cgsProposals = ps)
      val bytes = flatDijkstraRecord.encodeUnchecked(flatDijkstra(ps))
      Vector(
        "the Leios reference's" -> LeiosStateCodecs.dijkstraGovState,
        "a Leios snapshot's" -> NativeLeiosStateCodecs.dijkstraGovState
      ).foreach { (family, codec) =>
        val written = read(items, codec.encodeUnchecked(gov)).map(_._1)
        assertEquals(written, Right(bytes), s"$family proposals")
      }
    }
  }

  /** What a store reaches: the purpose of each action, a root, the votes of each role, voters of
    * each credential kind, two or more votes to an action, and ids out of the order proposed.
    */
  private enum Role derives CanEqual:
    case Committee, DRep, Pool

  private enum Reached derives CanEqual:
    case Purpose(p: Option[Purposeful])
    case Votes(role: Role)
    case SeveralVotes(role: Role)
    case KeyVoter(role: Role)
    case ScriptVoter(role: Role)
    case Root, IdsOutOfOrder

  private def reached(store: Proposals): Set[Reached] =
    val ids = store.actions.map(_.id)
    val roots = store.roots
    val sizes = store.actions.flatMap(g =>
      Vector(
        Role.Committee -> g.committeeVotes.size,
        Role.DRep -> g.drepVotes.size,
        Role.Pool -> g.poolVotes.size
      )
    )
    val voters = store.actions.flatMap(g =>
      g.committeeVotes.keys.map(Role.Committee -> _) ++ g.drepVotes.keys.map(Role.DRep -> _)
    )
    store.actions.map(g => Reached.Purpose(GovActions.lineage(g.action).map(_._1))).toSet ++
      sizes.collect { case (role, n) if n > 0 => Reached.Votes(role) } ++
      sizes.collect { case (role, n) if n > 1 => Reached.SeveralVotes(role) } ++
      voters.map {
        case (role, Credential.Key(_))    => Reached.KeyVoter(role)
        case (role, Credential.Script(_)) => Reached.ScriptVoter(role)
      } ++
      Vector(
        Option.when(
          Vector(roots.paramUpdate, roots.hardFork, roots.committee, roots.constitution)
            .exists(_.nonEmpty)
        )(Reached.Root),
        Option.when(ids != ids.sorted)(Reached.IdsOutOfOrder)
      ).flatten

  test(
    "the stores reach each purpose, roots, votes of each role and kind, and ids out of order"
  ) {
    val draws = 300
    val counts = (0 until draws)
      .flatMap(n => reached(stores.pureApply(Gen.Parameters.default, Seed(n.toLong))._1))
      .groupMapReduce(identity)(_ => 1)(_ + _)
    val voterKinds = Vector(Role.Committee, Role.DRep)
      .flatMap(r => Vector(Reached.KeyVoter(r), Reached.ScriptVoter(r)))
    val expected = Vector(Reached.Root, Reached.IdsOutOfOrder, Reached.Purpose(None)) ++
      Purposeful.values.toVector.map(p => Reached.Purpose(Some(p))) ++
      Role.values.toVector.flatMap(r => Vector(Reached.Votes(r), Reached.SeveralVotes(r))) ++
      voterKinds
    val rare = expected.filter(r => counts.getOrElse(r, 0) < draws / 20)
    assertEquals(rare, Vector.empty[Reached], s"the counts in $draws draws: $counts")
  }

  // ---- a native snapshot's proposals, read as written and built by mkProposals

  private def id(n: Int) = GovActionId(Bytes.wrap(Array.fill(32)(n.toByte)), 0)

  private def gas(n: Int, action: GovAction, proposedIn: Int = 1) =
    GovActionState(
      id(n),
      Map.empty,
      Map.empty,
      Map.empty,
      Proposal(0, RewardAccount(0, Credential.Key(Bytes.wrap(Array.fill(28)(9.toByte)))), action),
      proposedIn,
      proposedIn + 6
    )

  private def hardFork(previous: Option[Int]) = GovAction.HardFork(previous.map(id), 10, 0)

  private val roots = PrevIds(hardFork = Some(id(1)))

  private def written(actions: Vector[GovActionState]): Bytes =
    given ProtVer = version(9)
    flatRecord.encodeUnchecked(Proposals(actions, roots))

  private def asWritten(actions: GovActionState*): Either[Kind, EraProposals[Conway]] =
    given ProtVer = version(9)
    read(NativeStateCodecs.conwayProposals, written(actions.toVector)).left.map(_.kind)

  private def refused(cause: ProposalsReadError): Either[Kind, EraProposals[Conway]] =
    Left(Kind.Domain(EraGovReadError.Action(cause)))

  private val first = gas(3, hardFork(Some(1)))
  private val second = gas(4, hardFork(Some(3)))

  test("a native snapshot's proposals attached to their trees are read as written") {
    val chain = Vector(gas(2, GovAction.Info), first, second)
    assertEquals(asWritten(chain*).map(ConwayProposals.toStored(_).actions), Right(chain))
  }

  test("a native snapshot's action that attaches to nothing is refused, typed") {
    assertEquals(
      asWritten(second, first),
      refused(ProposalsReadError.Unattached(id(4))),
      "a child before its parent"
    )
    assertEquals(
      asWritten(gas(5, hardFork(Some(9)))),
      refused(ProposalsReadError.Unattached(id(5))),
      "a parent nowhere"
    )
    assertEquals(
      asWritten(first, gas(6, GovAction.NoConfidence(Some(id(3))))),
      refused(ProposalsReadError.Unattached(id(6))),
      "a parent of another tree"
    )
  }

  test(
    "a native snapshot recording one id twice is refused, typed; the reference keeps the first"
  ) {
    val again = gas(3, hardFork(Some(1)), proposedIn = 2)
    assertEquals(
      asWritten(first, again, second),
      refused(ProposalsReadError.Malformed(Vector(id(3), id(3), id(4)), Vector(id(3), id(4))))
    )
    given ProtVer = version(9)
    assertEquals(
      read(HaskellStateCodecs.conwayProposals, written(Vector(first, again, second)))
        .map(ConwayProposals.toStored(_).actions),
      Right(Vector(first, second)),
      "the reference's reading"
    )
    // 12.0 refuses it in its own file too (`Proposals.hs:404-412`, cardano-ledger 89d02d31)
    val whole = read(Node12StateCodecs.conwayProposals, written(Vector(first, second)))
    assertEquals(whole.map(ConwayProposals.toStored(_).actions), Right(Vector(first, second)))
    assertEquals(
      read(Node12StateCodecs.conwayProposals, written(Vector(first, again, second))).left
        .map(_.kind),
      read(NativeStateCodecs.conwayProposals, written(Vector(first, again, second))).left
        .map(_.kind),
      "the 12.0 reference's reading"
    )
    assert(
      read(Node12StateCodecs.conwayProposals, written(Vector(first, again, second))).isLeft
    )
  }
