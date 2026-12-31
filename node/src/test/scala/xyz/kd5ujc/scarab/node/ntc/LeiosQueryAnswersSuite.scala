// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node.ntc

import cats.data.NonEmptyVector
import io.circe.{ACursor, Json, parser}
import java.nio.file.{Files, Path}
import java.security.MessageDigest
import munit.FunSuite
import xyz.kd5ujc.scarab.codec.{Bytes, Cbor, Node, Value}
import xyz.kd5ujc.scarab.consensus.{BlockRef, ConsensusExtras}
import xyz.kd5ujc.scarab.consensus.state.{
  EraLedgerState,
  EraSummary,
  MirrorClock,
  MirrorProvenance,
  Placement,
  ProtocolState
}
import xyz.kd5ujc.scarab.ledger.{PlutusStats, PoolParams, RewardAccount, Utxo}
import xyz.kd5ujc.scarab.ledger.rules.EraLedger
import xyz.kd5ujc.scarab.ledger.state.{
  AccountAddress,
  AccountId,
  BlsKey,
  Build,
  Dijkstra,
  EpochInterval,
  EraTag,
  Network,
  NewEpochState,
  PoolParamsBlsKey,
  ShelleyBasedEra,
  SlotNo,
  Sorted,
  StakePoolParams,
  UnitInterval,
  WithOrigin,
  addInterval
}
import xyz.kd5ujc.scarab.node.NodeSetup
import xyz.kd5ujc.scarab.node.read.{ChainRead, EraRead, InEra, MirrorEraRead, Read}
import xyz.kd5ujc.scarab.node.read.ChainRead.given
import xyz.kd5ujc.scarab.protocol.{Era, NtcVersion, NtcVersionTable, ReferenceBuild, StateLayout}
import xyz.kd5ujc.scarab.protocol.ChainSync.Point
import xyz.kd5ujc.scarab.models.runtime.ConstraintViolation
import xyz.kd5ujc.scarab.storage.haskell.state.{
  HaskellLedgerFile,
  HaskellState,
  LedgerFileEra,
  LeiosStateCodecs,
  Node12StateCodecs,
  ReferenceLayout,
  StateNotWritable,
  Versions
}

/** The answers of the Leios build's two queries, `GetStakePoolState` (40) and `GetLeiosCommittee`
  * (41), asked under that build at node-to-client version 23 of the three states it wrote
  * (`fixtures/leios/state-w49`: Conway's last devnet state, Dijkstra's first, and the public
  * testnet's at epoch 23), against the bytes the build's own ledger code writes for each
  * (`fixtures/reference/leios-ntc-queries-w49`, oracle `scripts/oracle/leios-ntc-queries`):
  * `queryStakePoolState` and `queryLeiosCommittee` written with `toEraCBOR @era` (cardano-ledger
  * 7e72138b `Api/State/Query.hs:551-660, 989-1026`; ouroboros-consensus d6856cd1
  * `Shelley/Ledger/Query.hs:453-456, 953-954`). Each is inside `[result]`, the hard-fork
  * combinator's answer of the current era (`encodeEitherMismatch`,
  * `HardFork/Combinator/Serialisation/Common.hs:546-550`), which the oracle does not run.
  *
  * To exercise retirements and future parameters the oracle derives a state from each: its smallest
  * pool P retiring at the next epoch, with its current parameters as its future ones
  * (`stakePoolStateToStakePoolParams Testnet`, the networks of the captures). Here the same state
  * is built. The future parameters omit the BLS key because the proof of possession cannot be
  * reconstructed from the pool state.
  */
class LeiosQueryAnswersSuite extends FunSuite:
  private val setup: NodeSetup = NtcGolden.setup

  private final case class Native(era: Era, epoch: BigInt, in: InEra, derived: Option[Native])
  private given ChainRead[Native] with
    extension (native: Native)
      def provenance: MirrorProvenance = MirrorProvenance.complete
      def era: Era = native.era
      def ledgerEpoch: BigInt = native.epoch
      def tipSlot: WithOrigin[SlotNo] = WithOrigin.Origin
      def tipBlock: Option[BlockRef] = None
      // These queries read the ledger state only; the genesis state's stands in for the rest.
      def protocol: ProtocolState = setup.mirrorStart.protocol
      def afterVoting: Long = 0L
      def consensus: ConsensusExtras = setup.mirrorStart.consensus
      def plutus: PlutusStats = PlutusStats.zero
      def utxo: Utxo = Utxo.empty
      def summary(placement: Placement): NonEmptyVector[EraSummary] =
        MirrorClock.interpreter(setup.mirrorStart, placement)
      def ledger(at: Option[BlockRef]): Read[Option[InEra]] = Right(Some(native.in))

  private val leios = NtcGolden.queryEnv.copy(reference = ReferenceLayout.of(ReferenceBuild.Leios))

  private def items(n: Node): Vector[Node] = n.value match
    case Value.Arr(xs) => xs
    case other         => fail(s"not an array: $other")

  private def at(n: Node, path: Int*): Node = path.foldLeft(n)((m, i) => items(m)(i))

  private def hex(s: String): Bytes = Bytes.fromHex(s).fold(e => fail(e.toString), identity)

  private def sha256(b: Bytes): String =
    MessageDigest.getInstance("SHA-256").digest(b.toArray).map(x => f"$x%02x").mkString

  /** A captured state, read in the Leios layout: the ledger's telescope at the era's index,
    * `[start, [tip, NewEpochState, transition]]`.
    */
  private def native[E <: EraTag](raw: Bytes, era: ShelleyBasedEra[E], tag: Era): Native =
    val root = Cbor.decode(raw, HaskellState.limits).fold(e => fail(e.toString), identity)
    val nes: NewEpochState[E] = LeiosStateCodecs
      .newEpochState[E](using era)
      .decode(at(root, 1, 0, tag.ordinal, 1, 1))
      .fold(e => fail(e.render), identity)
    def of(n: NewEpochState[E], derived: Option[Native]) =
      Native(tag, n.epoch.toBigInt, InEra.Of(era, new MirrorEraRead(n)(using era)), derived)
    of(nes, retiringWithFuture(nes, era).map(of(_, None)))

  /** The oracle's derived state: the smallest pool retiring at the next epoch, its parameters as
    * read back from its state (`stakePoolStateToStakePoolParams`, `State/StakePool.hs:357-373`,
    * cardano-ledger 7e72138b) on the testnet (network 0) as its future ones.
    */
  private def retiringWithFuture[E <: EraTag](
      nes: NewEpochState[E],
      era: ShelleyBasedEra[E]
  ): Option[NewEpochState[E]] =
    given ShelleyBasedEra[E] = era
    val ls = nes.es.ls
    val p = EraLedger.pState(ls)
    p.stakePools.headOption.map { (id, s) =>
      val params = PoolParams(
        id.bytes,
        s.vrf.bytes,
        s.pledge.value,
        s.cost.value,
        s.margin,
        RewardAccount(0, EraRead.credential(s.accountId)),
        s.owners.iterator.map(_.bytes).toSet,
        s.relays,
        s.metadata
      )
      // `sppBlsKey = SNothing` (`State/StakePool.hs:363`, cardano-ledger 7e72138b), in the state's
      // layout
      val blsKey = PoolParamsBlsKey.certified(s.blsKey.stateLayout)
      val held = p.copy(
        retiring = p.retiring + (id -> nes.epoch.addInterval(EpochInterval.one)),
        future = p.future + (id -> Build.stakePoolParams(params, blsKey))
      )
      nes.copy(es = nes.es.copy(ls = EraLedger.withPState(ls, held)))
    }

  private final case class Case[E <: EraTag](
      label: String,
      query: BlockQuery[E, ?],
      result: Bytes,
      derived: Boolean
  )
  private final case class Captured[E <: EraTag](
      name: String,
      era: ShelleyBasedEra[E],
      state: Native,
      cases: Vector[Case[E]]
  )

  private def str(c: ACursor, field: String): String =
    c.get[String](field).fold(e => fail(s"$field: ${e.message}"), identity)

  private def query[E <: EraTag](c: ACursor): BlockQuery[E, ?] =
    c.get[Int]("tag").toOption match
      case Some(40) =>
        val pools = c.get[Option[Vector[String]]]("poolIds").fold(e => fail(e.message), identity)
        val delegators = c.get[Boolean]("includeDelegators").fold(e => fail(e.message), identity)
        BlockQuery.GetStakePoolState[E](
          pools.map(_.map(hex).toSet),
          if delegators then PoolDelegators.Included else PoolDelegators.Omitted
        )
      case Some(41) => BlockQuery.GetLeiosCommittee[E]()
      case other    => fail(s"unknown case tag $other")

  private val captured: Vector[Captured[?]] =
    Files
      .readAllLines(Path.of("fixtures/reference/leios-ntc-queries-w49/cases.jsonl"))
      .toArray(Array.empty[String])
      .toVector
      .map { line =>
        val json = parser.parse(line).fold(e => fail(e.message), identity)
        val c = json.hcursor
        val name = str(c, "name")
        val raw = Bytes.wrap(Files.readAllBytes(Path.of(s"fixtures/leios/state-w49/$name/state")))
        assertEquals(sha256(raw), str(c, "stateSha256"), s"$name: the input is the oracle's")
        def buildCaptured[E <: EraTag](
            era: ShelleyBasedEra[E],
            state: Native
        ): Captured[E] =
          val cases = c
            .downField("reference")
            .downField("cases")
            .values
            .getOrElse(fail(s"$name: no cases"))
            .toVector
            .zipWithIndex
            .map { (j: Json, i: Int) =>
              val k = j.hcursor
              Case[E](
                s"$name #$i ${str(k, "query")}",
                query[E](k),
                hex(str(k, "result")),
                k.get[String]("derived").isRight
              )
            }
          Captured(name, era, state, cases)
        str(c, "era") match
          case "conway" =>
            buildCaptured(ShelleyBasedEra.SConway, native(raw, ShelleyBasedEra.SConway, Era.Conway))
          case "dijkstra" =>
            buildCaptured(
              ShelleyBasedEra.SDijkstra,
              native(raw, ShelleyBasedEra.SDijkstra, Era.Dijkstra)
            )
          case other => fail(s"$name: era $other")
      }

  private def asked[E <: EraTag](
      c: Captured[E],
      k: Case[E],
      q: BlockQuery[E, ?],
      v: NtcVersion
  ) =
    val state =
      if k.derived then c.state.derived.getOrElse(fail(s"${k.label}: no derived state"))
      else c.state
    QueryAnswers.answerOrWhy(
      leios,
      QueryView(Point.Origin, None, state),
      Map.empty,
      NtcQuery.IfCurrent(c.era, q),
      v
    )

  private def result(plain: Bytes): Bytes = CborOut.build(_.array(1).raw(plain))

  test("the fixture holds the three states the Leios build wrote, both queries of each") {
    assertEquals(captured.map(_.name), Vector("conway-197", "dijkstra-207", "testnet-505431"))
    captured.foreach { c =>
      assertEquals(c.cases.size, 8, c.name)
      assertEquals(c.cases.count(_.derived), 2, c.name)
      assert(c.cases.exists(_.query == BlockQuery.GetLeiosCommittee()), c.name)
    }
    assertEquals(captured.map(_.state.derived.isDefined), Vector(true, true, true))
  }

  /** The cases compared: all of them. */
  private def compared[E <: EraTag](c: Captured[E]): Vector[Case[E]] = c.cases

  test("the Leios build at version 23 answers each with the bytes of the build's ledger code") {
    val checked = captured.flatMap { c =>
      def check[E <: EraTag](cap: Captured[E]): Vector[Case[E]] =
        compared(cap).map { k =>
          assertEquals(
            asked(cap, k, k.query, NtcVersion.V23).map(_.hex),
            Right(result(k.result).hex),
            k.label
          )
          k
        }
      check(c)
    }
    assertEquals(checked.size, 24)
  }

  test("at version 24 each answer is the bytes of version 23 (rc-2026w50's #2572)") {
    // `GetStakePoolState` and `GetLeiosCommittee` are answered from version 24
    // (`blockQueryIsSupportedOnVersion`, ouroboros-consensus ee9649b0
    // `ouroboros-consensus-cardano/src/shelley/Ouroboros/Consensus/Shelley/Ledger/Query.hs:514-515`)
    // and written by the same `toEraCBOR @era` at every version (`:950-951`)
    val checked = captured.flatMap { c =>
      def check[E <: EraTag](cap: Captured[E]): Vector[Case[E]] =
        compared(cap).map { k =>
          assertEquals(
            asked(cap, k, k.query, NtcVersion.V24).map(_.hex),
            Right(result(k.result).hex),
            k.label
          )
          assertEquals(
            asked(cap, k, BlockQuery.GetCBOR(k.query), NtcVersion.V24),
            Right(CborOut.build(_.array(1).tag(24).bytes(k.result))),
            k.label
          )
          k
        }
      check(c)
    }
    assertEquals(checked.size, 24)
  }

  test(
    "GetGenesisConfig under the Leios build: fifteen fields at 23, sixteen at 24 and inside GetCBOR at 23 and 24, fifteen there at 16 to 22"
  ) {
    given ReferenceBuild = leios.referenceBuild
    def genesis(v: NtcVersion): Bytes =
      GenesisConfig.encode(leios.shelleyGenesis, v).fold(e => fail(e.message), identity)
    def arity(b: Bytes): Int = b.headOption.fold(-1)(_ & 0x1f)
    assertEquals((arity(genesis(NtcVersion.V23)), arity(genesis(NtcVersion.V24))), (15, 16))
    val (eleven, newest) = NtcVersionTable.Leios.versions.partition(_.number < 23)
    def check[E <: EraTag](c: Captured[E]): Unit =
      def asked(q: BlockQuery[E, ?], v: NtcVersion) =
        QueryAnswers.answerOrWhy(
          leios,
          QueryView(Point.Origin, None, c.state),
          Map.empty,
          NtcQuery.IfCurrent(c.era, q),
          v
        )
      def inGetCbor(v: NtcVersion) = asked(BlockQuery.GetCBOR(BlockQuery.GetGenesisConfig[E]()), v)
      newest.foreach { v =>
        assertEquals(
          asked(BlockQuery.GetGenesisConfig[E](), v),
          Right(result(genesis(v))),
          s"${c.name} at ${v.number}"
        )
        // `GetCBOR` writes its result at `maxBound`, `ShelleyNodeToClientVersion16`, whatever the
        // session's version (`Shelley/Ledger/Query.hs:370-375`, ouroboros-consensus ee9649b0)
        assertEquals(
          inGetCbor(v),
          Right(CborOut.build(_.array(1).tag(24).bytes(genesis(NtcVersion.V24)))),
          s"${c.name} inside GetCBOR at ${v.number}"
        )
      }
      // at 16 to 22, which the Leios build keeps by the Deviation of #826 with the 11.1 build's
      // answers, `GetCBOR` writes the 11.1 build's newest encoding, fifteen fields, as before
      eleven.foreach { v =>
        assertEquals(
          inGetCbor(v),
          Right(CborOut.build(_.array(1).tag(24).bytes(genesis(NtcVersion.V23)))),
          s"${c.name} inside GetCBOR at ${v.number}"
        )
      }
    captured.foreach(c => check(c))
  }

  /** The new-epoch state the build wrote in a captured state file, as it wrote it: the item of the
    * ledger's telescope that [[native]] reads.
    */
  private def stateItem(name: String, tag: Era, path: Int*): Bytes =
    val raw = Bytes.wrap(Files.readAllBytes(Path.of(s"fixtures/leios/state-w49/$name/state")))
    val root = Cbor.decode(raw, HaskellState.limits).fold(e => fail(e.toString), identity)
    at(at(root, 1, 0, tag.ordinal, 1, 1), path*).original

  private def debugState[E <: EraTag](c: Captured[E], q: BlockQuery[E, ?], env: QueryEnv) =
    QueryAnswers.answerOrWhy(
      env,
      QueryView(Point.Origin, None, c.state),
      Map.empty,
      NtcQuery.IfCurrent(c.era, q),
      NtcVersion.V23
    )

  test(
    "DebugNewEpochState and DebugEpochState under the Leios build: the states the build wrote, byte for byte"
  ) {
    captured.foreach { c =>
      assertEquals(
        debugState(c, BlockQuery.DebugNewEpochState(), leios).map(_.hex),
        Right(result(stateItem(c.name, c.state.era)).hex),
        c.name
      )
      // the epoch state, `nesEs`, the fifth of the layout's seven fields
      assertEquals(
        debugState(c, BlockQuery.DebugEpochState(), leios).map(_.hex),
        Right(result(stateItem(c.name, c.state.era, 4)).hex),
        c.name
      )
    }
  }

  test("the 11.1 layout writes no Dijkstra state, and says which constraint refuses it") {
    val refusal = Left(
      Unanswered.UnwritableState(
        StateNotWritable(
          ConstraintViolation("NewEpochState", "a value of an era this build writes", "Dijkstra")
        )
      )
    )
    captured.filter(_.era == ShelleyBasedEra.SDijkstra).foreach { c =>
      assertEquals(
        debugState(c, BlockQuery.DebugNewEpochState(), NtcGolden.queryEnv),
        refusal,
        c.name
      )
    }
  }

  test("inside GetCBOR each answer is the same bytes under tag 24") {
    captured.foreach { c =>
      def check[E <: EraTag](cap: Captured[E]): Unit =
        compared(cap).foreach { k =>
          assertEquals(
            asked(cap, k, BlockQuery.GetCBOR(k.query), NtcVersion.V23),
            Right(CborOut.build(_.array(1).tag(24).bytes(k.result))),
            k.label
          )
        }
      check(c)
    }
  }

  test("a query of another era is answered with the era mismatch") {
    captured.foreach { c =>
      val other =
        if c.era == ShelleyBasedEra.SConway then
          NtcQuery.IfCurrent(ShelleyBasedEra.SDijkstra, BlockQuery.GetLeiosCommittee())
        else NtcQuery.IfCurrent(ShelleyBasedEra.SConway, BlockQuery.GetLeiosCommittee())
      val answer = QueryAnswers.answerOrWhy(
        leios,
        QueryView(Point.Origin, None, c.state),
        Map.empty,
        other,
        NtcVersion.V23
      )
      assert(
        answer.exists(b => items(Cbor.decode(b).fold(e => fail(e.toString), identity)).size == 2),
        c.name
      )
    }
  }

  test("GetMaxMajorProtocolVersion: the Leios build's 12 at version 23, 11.1's 11 at 16 to 22") {
    val experimental =
      leios.copy(forks = leios.forks.copy(maxMajorProtVer = 12))
    val c = captured.head
    def asked(v: NtcVersion) =
      QueryAnswers.answerOrWhy(
        experimental,
        QueryView(Point.Origin, None, c.state),
        Map.empty,
        NtcQuery.IfCurrent(c.era, BlockQuery.GetMaxMajorProtocolVersion()),
        v
      )
    assertEquals(asked(NtcVersion.V23).map(_.hex), Right(result(Bytes(Vector(0x0c.toByte))).hex))
    NtcVersion.All.filter(_ != NtcVersion.V23).foreach { v =>
      assertEquals(asked(v).map(_.hex), Right(result(Bytes(Vector(0x0b.toByte))).hex), v.toString)
    }
  }

  // ---- the 12.0 build, whose states hold pool parameters of a layout of their own

  private val node12 =
    NtcGolden.queryEnv.copy(reference = ReferenceLayout.of(ReferenceBuild.Release12_0))

  /** The state of a snapshot cardano-node 12.0.0 wrote (`fixtures/haskell-state-12.0`). */
  private def captured12(name: String): EraLedgerState =
    HaskellLedgerFile
      .decode(
        Bytes.wrap(Files.readAllBytes(Path.of(s"fixtures/haskell-state-12.0/$name/state"))),
        StateLayout.Node12
      )
      .fold(e => fail(e.render), identity)
      .ledger
      .state match
      case LedgerFileEra.Mirrored(state) => state
      case other                         => fail(s"$name: $other")

  /** The item a session of the 12.0 build answers `q` with, of `nes`. */
  private def asked12[E <: EraTag](
      nes: NewEpochState[E],
      era: ShelleyBasedEra[E],
      tag: Era,
      q: BlockQuery[E, ?]
  ): Node =
    val state = Native(
      tag,
      nes.epoch.toBigInt,
      InEra.Of(era, new MirrorEraRead(nes)(using era)),
      None
    )
    val answers = Vector(NtcVersion.V23, NtcVersion.V24).map(v =>
      QueryAnswers.answerOrWhy(
        node12,
        QueryView(Point.Origin, None, state),
        Map.empty,
        NtcQuery.IfCurrent(era, q),
        v
      )
    )
    assertEquals(answers.distinct.size, 1, "one answer at both versions")
    val answer = answers(0).fold(e => fail(s"$q: $e"), identity)
    at(Cbor.decode(answer).fold(e => fail(e.toString), identity), 0)

  private def byPool(n: Node): Map[Bytes, Node] = n.value match
    case Value.Map(entries) =>
      entries
        .map((k, v) =>
          k.value match
            case Value.ByteString(id) => id -> v
            case other                => fail(s"not an id: $other")
        )
        .toMap
    case other => fail(s"not a map: $other")

  /** The three queries of the pools' parameters, of a state with `waiting` as its future ones: the
    * registered pools' parameters have nine items, no place for a key
    * (`withStakePoolParamsFlatEncoding`, cardano-ledger 48bf9494 `State/StakePool.hs:796-805`), as
    * the state keeps no proof of possession to give one back; the future ones are the bytes the
    * 12.0 layout writes of them in the state.
    */
  private def answersPools[E <: EraTag](
      nes: NewEpochState[E],
      era: ShelleyBasedEra[E],
      tag: Era
  ): Unit =
    given ShelleyBasedEra[E] = era
    val p = EraLedger.pState(nes.es.ls)
    val ids = p.stakePools.keysIterator.map(_.bytes).toSet
    val waiting = p.future.iterator
      .map((id, params) =>
        id.bytes -> Node12StateCodecs
          .stakePoolParams(using Versions.eraLow(era))
          .write(params)
          .fold(v => fail(v.render), _.hex)
      )
      .toMap
    assert(waiting.nonEmpty)
    def registered(n: Node): Unit =
      val answered = byPool(n)
      assertEquals(answered.keySet, ids)
      answered.values.foreach(params => assertEquals(items(params).size, 9))
    registered(asked12(nes, era, tag, BlockQuery.GetStakePoolParams[E](ids)))
    val poolState = asked12(nes, era, tag, BlockQuery.GetPoolState[E](None))
    registered(at(poolState, 0))
    assertEquals(
      byPool(at(poolState, 1)).map((id, params) => id -> params.original.hex),
      waiting
    )
    val states = byPool(
      asked12(nes, era, tag, BlockQuery.GetStakePoolState[E](None, PoolDelegators.Omitted))
    )
    assertEquals(states.keySet, ids)
    states.foreach((id, result) =>
      assertEquals(
        at(result, 13).original.hex,
        waiting.getOrElse(id, "f6"),
        "the future parameters, or null"
      )
    )

  test("12.0 answers the pools of a Conway state it wrote, two with parameters waiting") {
    captured12("conway-239") match
      case EraLedgerState.InShelleyEra(ShelleyBasedEra.SConway, s) =>
        assertEquals(EraLedger.pState(s.nes.es.ls).future.size, 2)
        answersPools(s.nes, ShelleyBasedEra.SConway, Era.Conway)
      case other => fail(s"not a Conway state: $other")
  }

  test("12.0 answers the pools of a Dijkstra state it wrote, one with a voting key waiting") {
    captured12("dijkstra-1259") match
      case EraLedgerState.InShelleyEra(ShelleyBasedEra.SDijkstra, s) =>
        val p = EraLedger.pState(s.nes.es.ls)
        val (id, pool) =
          p.stakePools.find(_._2.blsKey.held.nonEmpty).getOrElse(fail("no pool with a key"))
        val key = Files
          .readAllLines(Path.of("fixtures/leios/bls/devnet-pools-w49.tsv"))
          .toArray(Array.empty[String])
          .toVector
          .map(_.split('\t').toVector)
          .collectFirst { case Vector("pool1", k, proof) => BlsKey(hex(k), hex(proof)) }
          .getOrElse(fail("no key of pool1"))
        val again = StakePoolParams(
          id,
          pool.vrf,
          PoolParamsBlsKey.Node12(Some(key)),
          pool.pledge,
          pool.cost,
          UnitInterval.zero,
          AccountAddress(Network.Testnet, AccountId(pool.accountId)),
          pool.owners,
          pool.relays,
          None
        )
        val waiting = p.copy(future = Sorted.map(Vector(id -> again)))
        val ls = EraLedger.withPState(s.nes.es.ls, waiting)
        val nes = s.nes.copy(es = s.nes.es.copy(ls = ls))
        answersPools(nes, ShelleyBasedEra.SDijkstra, Era.Dijkstra)
        val future = byPool(
          at(
            asked12(
              nes,
              ShelleyBasedEra.SDijkstra,
              Era.Dijkstra,
              BlockQuery.GetPoolState[Dijkstra](None)
            ),
            1
          )
        )
        assertEquals(future.values.map(items(_).size).toVector, Vector(10), "the key is the third")
      case other => fail(s"not a Dijkstra state: $other")
  }
