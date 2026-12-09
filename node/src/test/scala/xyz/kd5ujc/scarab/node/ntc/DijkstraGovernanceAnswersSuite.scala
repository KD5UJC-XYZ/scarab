// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node.ntc

import xyz.kd5ujc.scarab.ledger.era.{
  ConwayGovState as EraConwayGovState,
  FuturePParams as EraFuturePParams
}
import cats.data.NonEmptyVector
import java.nio.file.{Files, Path}
import munit.FunSuite
import xyz.kd5ujc.scarab.codec.{Bytes, Cbor, Node, Value}
import xyz.kd5ujc.scarab.consensus.{BlockRef, ConsensusExtras}
import xyz.kd5ujc.scarab.consensus.state.{
  EraSummary,
  MirrorClock,
  MirrorProvenance,
  Placement,
  ProtocolState
}
import xyz.kd5ujc.scarab.ledger.{PlutusStats, Utxo}
import xyz.kd5ujc.scarab.ledger.rules.EraLedger
import xyz.kd5ujc.scarab.ledger.state.{Dijkstra, NewEpochState, ShelleyBasedEra, SlotNo, WithOrigin}
import xyz.kd5ujc.scarab.node.NodeSetup
import xyz.kd5ujc.scarab.node.read.{ChainRead, InEra, MirrorEraRead, Read}
import xyz.kd5ujc.scarab.node.read.ChainRead.given
import xyz.kd5ujc.scarab.protocol.{Era, NtcVersion, StateLayout}
import xyz.kd5ujc.scarab.protocol.ChainSync.Point
import xyz.kd5ujc.scarab.storage.haskell.state.{HaskellState, LeiosStateCodecs, Params}

/** The answers of a Dijkstra state's parameters, governance state and ratify state (#826), asked of
  * the two Dijkstra states the Leios build wrote (`fixtures/leios/state`): the devnet's first
  * Dijkstra epoch and the public testnet's at epoch 100.
  *
  * The expected bytes are the reference's own: each answer is `toCBOR` (`toEraCBOR @DijkstraEra`,
  * version 12) of a part of the state (`encodeShelleyResult`, `Shelley/Ledger/Query.hs:935, 953,
  * 961-962`, ouroboros-consensus 2416493b), and the build wrote the state with the same encoders at
  * the same version (`toCBOR shelleyLedgerState`, `Shelley/Ledger/Ledger.hs:885-903`), so the part
  * is where the state file holds it: the governance state, its current parameters, its pulser's
  * ratify state and, as `Maybe`, its future parameters (`encodeMaybe`,
  * `Encoding/Encoder.hs:318-321`, cardano-ledger 9df9f98c). Each is inside `[result]`, the
  * hard-fork combinator's answer of the current era (`encodeEitherMismatch`,
  * `HardFork/Combinator/Serialisation/Common.hs:546-550`).
  *
  * Neither state holds future parameters (both answer `[]`), so an answer of held ones is checked
  * on each state with its current parameters set as its future ones: `[params]`, the reference's
  * bytes of the current parameters inside the `Maybe`.
  *
  * Under the Leios build each is answered at every node-to-client version alike (that build has no
  * legacy parameters encoding); under the 11.1 build none is, as its Dijkstra state is not read or
  * written yet.
  */
class DijkstraGovernanceAnswersSuite extends FunSuite:
  private val setup: NodeSetup = NtcGolden.setup

  private final case class Native(nes: NewEpochState[Dijkstra])
  private given ChainRead[Native] with
    extension (native: Native)
      def provenance: MirrorProvenance = MirrorProvenance.complete
      def era: Era = Era.Dijkstra
      def ledgerEpoch: BigInt = native.nes.epoch.toBigInt
      def tipSlot: WithOrigin[SlotNo] = WithOrigin.Origin
      // These queries read the ledger state only; the genesis state's stands in for the rest.
      def protocol: ProtocolState = setup.mirrorStart.protocol
      def afterVoting: Long = 0L
      def consensus: ConsensusExtras = setup.mirrorStart.consensus
      def plutus: PlutusStats = PlutusStats.zero
      def utxo: Utxo = native.nes.es.ls.utxo.utxo.utxo
      def summary(placement: Placement): NonEmptyVector[EraSummary] =
        MirrorClock.interpreter(setup.mirrorStart, placement)
      def ledger(at: Option[BlockRef]): Read[Option[InEra]] =
        Right(
          Some(
            InEra.Of(
              ShelleyBasedEra.SDijkstra,
              new MirrorEraRead(native.nes)(using ShelleyBasedEra.SDijkstra)
            )
          )
        )

  private val leios = NtcGolden.queryEnv.copy(reference =
    xyz.kd5ujc.scarab.storage.haskell.state.ReferenceLayout
      .of(xyz.kd5ujc.scarab.protocol.ReferenceBuild.Leios)
      .fold(e => fail(e.message), identity)
  )
  private val eleven = NtcGolden.queryEnv.copy(reference =
    xyz.kd5ujc.scarab.storage.haskell.state.ReferenceLayout.Release11_1
  )

  private def items(n: Node): Vector[Node] = n.value match
    case Value.Arr(xs) => xs
    case other         => fail(s"not an array: $other")

  private def at(n: Node, path: Int*): Node = path.foldLeft(n)((m, i) => items(m)(i))

  /** A captured state: the Dijkstra `NewEpochState` read from it, and the reference's bytes of each
    * answer, taken from where the state holds them.
    */
  private final case class Captured(
      name: String,
      nes: NewEpochState[Dijkstra],
      gov: Bytes,
      current: Bytes,
      ratify: Bytes,
      future: Bytes
  )

  private def captured(name: String): Captured =
    val raw = Bytes.wrap(Files.readAllBytes(Path.of(s"fixtures/leios/state/$name/state")))
    val root = Cbor.decode(raw, HaskellState.limits).fold(e => fail(e.toString), identity)
    // `[1, [ledger, header, Peras]]`, the ledger's telescope at its eighth era, Dijkstra:
    // `[start, [2, [tip, NewEpochState, transition, cumulative transaction bytes]]]`
    val nes = at(root, 1, 0, 7, 1, 1, 1)
    val state = LeiosStateCodecs
      .newEpochState[Dijkstra]
      .decode(nes)
      .fold(e => fail(s"$name: ${e.render}"), identity)
    // the epoch state's ledger state's `UTxOState`, its governance state: `[proposals, committee,
    // constitution, current, previous, future, [snapshot, ratify state]]`
    val gov = at(nes, 3, 1, 1, 3)
    // `FuturePParams`: `[0]`, `[1, params]` or `[2, [params?]]`, the answer `Maybe` of it
    val future = items(at(gov, 5)) match
      case Vector(_)                                    => CborOut.build(_.array(0))
      case Vector(tag, p) if tag.value == Value.UInt(1) => CborOut.build(_.array(1).raw(p.original))
      case Vector(tag, m) if tag.value == Value.UInt(2) => m.original
      case other                                        => fail(s"$name: future parameters $other")
    Captured(name, state, gov.original, at(gov, 3).original, at(gov, 6, 1).original, future)

  private val states = Vector("dijkstra-203", "testnet-2168639").map(captured)

  private def asked(env: QueryEnv, c: Captured, q: BlockQuery[Dijkstra, ?], v: NtcVersion) =
    QueryAnswers.answerOrWhy(
      env,
      QueryView(Point.Origin, None, Native(c.nes)),
      Map.empty,
      NtcQuery.IfCurrent(ShelleyBasedEra.SDijkstra, q),
      v
    )

  private def result(plain: Bytes): Bytes = CborOut.build(_.array(1).raw(plain))

  /** What `GetCBOR` answers about a result: `#6.24(bytes)` around it. */
  private def wrapped(plain: Bytes): Bytes = CborOut.build(_.array(1).tag(24).bytes(plain))

  private val versions = NtcVersion.values.toVector

  test("the Leios build answers each with the reference's bytes, at every node-to-client version") {
    states.foreach { c =>
      val expected = Vector(
        BlockQuery.GetCurrentPParams[Dijkstra]() -> c.current,
        BlockQuery.GetGovState[Dijkstra]() -> c.gov,
        BlockQuery.GetRatifyState[Dijkstra]() -> c.ratify,
        BlockQuery.GetFuturePParams[Dijkstra]() -> c.future
      )
      for
        v <- versions
        (q, bytes) <- expected
      do
        assertEquals(asked(leios, c, q, v), Right(result(bytes)), s"${c.name} $q at ${v.number}")
        assertEquals(
          asked(leios, c, BlockQuery.GetCBOR(q), v),
          Right(wrapped(bytes)),
          s"${c.name} GetCBOR $q at ${v.number}"
        )
    }
  }

  test("the answered parameters are Dijkstra's 54, the state's current ones") {
    val codec = Params.codecIn(StateLayout.Leios, ShelleyBasedEra.SDijkstra)
    states.foreach { c =>
      val answer = asked(leios, c, BlockQuery.GetCurrentPParams(), NtcVersion.V16)
        .fold(e => fail(s"${c.name}: $e"), identity)
      val params = at(Cbor.decode(answer).fold(e => fail(e.toString), identity), 0)
      assertEquals(items(params).size, 54, c.name)
      assertEquals(
        codec.decode(params).map(_ == EraLedger.curPParams(c.nes.es.ls.utxo.gov)),
        Right(true),
        c.name
      )
    }
  }

  test("future parameters a state holds are answered as `Just` Dijkstra's parameters") {
    states.foreach { c =>
      val gov: EraConwayGovState[Dijkstra] = c.nes.es.ls.utxo.gov
      Vector(
        EraFuturePParams.DefinitePParamsUpdate(gov.cgsCurPParams),
        EraFuturePParams.PotentialPParamsUpdate(Some(gov.cgsCurPParams))
      ).foreach { future =>
        val ls = c.nes.es.ls
        val utxo = ls.utxo.copy[Dijkstra](gov = gov.copy(cgsFuturePParams = future))
        val held =
          c.nes.copy[Dijkstra](es = c.nes.es.copy[Dijkstra](ls = ls.copy[Dijkstra](utxo = utxo)))
        assertEquals(
          asked(leios, c.copy(nes = held), BlockQuery.GetFuturePParams(), NtcVersion.V23),
          Right(result(CborOut.build(_.array(1).raw(c.current)))),
          s"${c.name} $future"
        )
      }
    }
  }

  test("the 11.1 build answers none of them for a Dijkstra state") {
    states.foreach { c =>
      for
        v <- versions
        q <- Vector(
          BlockQuery.GetCurrentPParams[Dijkstra](),
          BlockQuery.GetGovState[Dijkstra](),
          BlockQuery.GetRatifyState[Dijkstra](),
          BlockQuery.GetFuturePParams[Dijkstra]()
        )
      do
        assertEquals(asked(eleven, c, q, v), Left(Unanswered.Unsupported), s"${c.name} $q")
        assertEquals(
          asked(eleven, c, BlockQuery.GetCBOR(q), v),
          Left(Unanswered.Unsupported),
          s"${c.name} GetCBOR $q"
        )
    }
  }

  test("the other queries of Conway's governance are still not answered in Dijkstra") {
    states.foreach { c =>
      Vector[BlockQuery[Dijkstra, ?]](
        BlockQuery.GetConstitution(),
        BlockQuery.GetProposals(Set.empty),
        BlockQuery.GetDRepState(Set.empty),
        BlockQuery.GetDRepStakeDistr(Set.empty)
      ).foreach { q =>
        assertEquals(
          asked(leios, c, q, NtcVersion.V23),
          Left(Unanswered.Unsupported),
          s"${c.name} $q"
        )
      }
    }
  }
