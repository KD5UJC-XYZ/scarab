// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.storage.haskell.state

import munit.ScalaCheckSuite
import org.scalacheck.Gen
import org.scalacheck.Prop.forAll
import org.scalacheck.rng.Seed
import scala.collection.immutable.HashMap
import xyz.kd5ujc.scarab.codec.Bytes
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
  RewardAccount
}
import xyz.kd5ujc.scarab.ledger.era.{Proposals as EraProposals, ProposalsReadError}
import xyz.kd5ujc.scarab.ledger.era.conway.ConwayProposals
import xyz.kd5ujc.scarab.ledger.state.{Conway, ProtVer, Word64}
import xyz.kd5ujc.scarab.models.runtime.{Codec, DecodeError}

import DecodeError.Kind
import Wire.imap

/** Conway's proposals in the Haskell state's encoding ([[NodeTypeCodecs.conwayProposals]]), which
  * Conway's governance state holds as the era's: they are written to what the node's flat record of
  * them was written to ([[flatRecord]], a copy of that writer), at each version a Conway state is
  * written at, by the reference's and the native snapshot's codecs alike, for stores of actions of
  * every purpose under roots, with the votes of each role and their ids in another order than the
  * one they were proposed in; the writer's bounds are the flat writer's; and those bytes read back
  * into the same proposals. A native snapshot's proposals are read as written and then built as
  * `mkProposals` builds them (`Proposals.hs:340-353`, cardano-ledger 9df9f98c), so an action that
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

  /** The record `record` with each vote map a plain `Map` of its entries. */
  private def materialised(record: Proposals): Proposals =
    record.copy(actions =
      record.actions.map(g =>
        g.copy(
          committeeVotes = HashMap.from(g.committeeVotes),
          drepVotes = HashMap.from(g.drepVotes),
          poolVotes = HashMap.from(g.poolVotes)
        )
      )
    )

  private def flat(ps: EraProposals[Conway]): Proposals =
    materialised(ConwayProposals.toStored(ps))

  private val stores: Gen[EraProposals[Conway]] = StateGen.conwayProposals(Gen.choose(0, 8))

  private def version(major: Long): ProtVer = ProtVer(Word64.fromUnsigned(major), Word64.zero)

  private def read[A](codec: Codec[A], bytes: Bytes): Either[DecodeError, A] =
    codec.decodeBytes(bytes, HaskellState.limits)

  Vector(9L, 10L, 11L).foreach { major =>
    given ProtVer = version(major)

    property(s"at version $major Conway's proposals are written as their flat record was") {
      forAll(stores) { ps =>
        val bytes = flatRecord.encodeUnchecked(flat(ps))
        assertEquals(HaskellStateCodecs.conwayProposals.encodeUnchecked(ps), bytes, "the bytes")
        assertEquals(NativeStateCodecs.conwayProposals.encodeUnchecked(ps), bytes, "a snapshot's")
        assertEquals(
          HaskellStateCodecs.conwayProposals.check(ps),
          flatRecord.check(flat(ps)),
          "the bounds the writer checks"
        )
      }
    }

    property(s"at version $major the bytes of the flat record read back into the proposals") {
      forAll(stores) { ps =>
        val bytes = flatRecord.encodeUnchecked(flat(ps))
        assertEquals(read(HaskellStateCodecs.conwayProposals, bytes), Right(ps), "the reference's")
        assertEquals(read(NativeStateCodecs.conwayProposals, bytes), Right(ps), "as written")
      }
    }
  }

  /** What a store reaches: the purpose of each action, a root, the votes of each role, and ids out
    * of the order proposed.
    */
  private enum Reached derives CanEqual:
    case Purpose(p: Option[Purposeful])
    case Root, CommitteeVotes, DRepVotes, PoolVotes, IdsOutOfOrder

  private def reached(ps: EraProposals[Conway]): Set[Reached] =
    val record = ConwayProposals.toStored(ps)
    val ids = record.actions.map(_.id)
    val roots = record.roots
    record.actions.map(g => Reached.Purpose(GovActions.lineage(g.action).map(_._1))).toSet ++
      Vector(
        Option.when(
          Vector(roots.paramUpdate, roots.hardFork, roots.committee, roots.constitution)
            .exists(_.nonEmpty)
        )(Reached.Root),
        Option.when(record.actions.exists(_.committeeVotes.nonEmpty))(Reached.CommitteeVotes),
        Option.when(record.actions.exists(_.drepVotes.nonEmpty))(Reached.DRepVotes),
        Option.when(record.actions.exists(_.poolVotes.nonEmpty))(Reached.PoolVotes),
        Option.when(ids != ids.sorted)(Reached.IdsOutOfOrder)
      ).flatten

  test("the stores reach each purpose, roots, the votes of each role and ids out of order") {
    val draws = 300
    val counts = (0 until draws)
      .flatMap(n => reached(stores.pureApply(Gen.Parameters.default, Seed(n.toLong))))
      .groupMapReduce(identity)(_ => 1)(_ + _)
    val expected = Vector(
      Reached.Root,
      Reached.CommitteeVotes,
      Reached.DRepVotes,
      Reached.PoolVotes,
      Reached.IdsOutOfOrder,
      Reached.Purpose(None)
    ) ++ Purposeful.values.toVector.map(p => Reached.Purpose(Some(p)))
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
  }
