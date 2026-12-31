// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node.mempool

import xyz.kd5ujc.scarab.ledger.EraDefaultReaders.*
import xyz.kd5ujc.scarab.node.EraDefaultNode.*
import xyz.kd5ujc.scarab.consensus.leios.VersionWord16
import xyz.kd5ujc.scarab.ledger.era.Version
import cats.data.{NonEmptyChain, NonEmptyVector}
import cats.effect.IO
import cats.mtl.{Handle, Raise}
import cats.syntax.all.*
import io.circe.parser
import org.scalacheck.Gen
import org.scalacheck.rng.Seed
import java.nio.file.{Files, Path}
import scala.concurrent.duration.*
import scala.jdk.CollectionConverters.*
import xyz.kd5ujc.scarab.codec.{Bytes, Rational, Value}
import xyz.kd5ujc.scarab.consensus.BlockRef
import xyz.kd5ujc.scarab.consensus.state.{MirrorState, MirrorStep}
import xyz.kd5ujc.scarab.ledger.{
  Block,
  ConwayGenesis,
  Credential,
  DecodeField,
  LedgerDecodeError,
  GovActionId,
  MempoolProblem,
  RewardAccount,
  Header,
  LeiosBlock,
  NodeError,
  ProtocolParams,
  StorageError
}
import xyz.kd5ujc.scarab.ledger.{TxIn, TxOut}
import xyz.kd5ujc.scarab.ledger.dijkstra.DijkstraTxIn as FlatTxIn
import xyz.kd5ujc.scarab.ledger.era.dijkstra.DijkstraTx as EraDijkstraTx
import xyz.kd5ujc.scarab.ledger.era.{
  BothLevels,
  ConwayGovState as EraConwayGovState,
  EraTx,
  EraTxBody,
  GovStateRecord,
  Proposals as EraProposals,
  IsPhase2Valid,
  PParams,
  StoredTxOut,
  TxLevel,
  ValidityInterval
}
import xyz.kd5ujc.scarab.ledger.era.rules.{
  ConwayUtxosPredFailure,
  DijkstraLedgerPredFailure,
  DijkstraMempoolPredFailure,
  DijkstraUtxoPredFailure,
  DijkstraUtxowPredFailure,
  TagMismatchDescription
}
import xyz.kd5ujc.scarab.ledger.rules.{EraNes, Globals, Hfc}
import xyz.kd5ujc.scarab.ledger.era.conway.ConwayProposals
import xyz.kd5ujc.scarab.ledger.state.{
  Dijkstra,
  LeiosCommittee,
  LeiosSeat,
  NewEpochState,
  ShelleyBasedEra,
  SlotNo,
  SnapShots
}
import xyz.kd5ujc.scarab.ledger.era.Mismatch
import xyz.kd5ujc.scarab.storage.haskell.state.{LeiosStateCodecs, Versions}
import xyz.kd5ujc.scarab.network.LocalTxMonitorServer.TxMeasure
import xyz.kd5ujc.scarab.network.{DiffTime, LocalTxSubmissionServer}
import xyz.kd5ujc.scarab.node.assertions.Assertions
import xyz.kd5ujc.scarab.node.forge.{BlockBuilder, DijkstraSnapshots, ForgedLeiosEb, SnapshotFor}
import xyz.kd5ujc.scarab.node.read.ChainRead.given
import xyz.kd5ujc.scarab.node.ntc.{ContextErrorTags, DijkstraFailureCbor}
import xyz.kd5ujc.scarab.node.read.ConwayView
import xyz.kd5ujc.scarab.node.{MirrorDijkstra, MirrorRules, NodeSetup}
import xyz.kd5ujc.scarab.plutus.{ExUnits, PlutusBackend}
import xyz.kd5ujc.scarab.crypto.Blake2b
import xyz.kd5ujc.scarab.protocol.{Era, LeiosFetch, ReferenceBuild}
import xyz.kd5ujc.scarab.codec.Cbor
import xyz.kd5ujc.scarab.protocol.ProtocolError

/** The pool's Dijkstra ledger under the Leios build (#54): the devnet's recorded Dijkstra
  * transaction (`fixtures/dijkstra-devnet-w49/transaction.json`, the transaction of its block 40)
  * admitted against the state the reference's chain had before that block, the reference's refusals
  * of a duplicate and of an altered transaction, the measures' limits and the capacity at their
  * boundaries, the EB reference capacity, the release builds' pool, revalidation at the next tip,
  * the forger's snapshot of the pool through the node's [[DijkstraSnapshots.ofPool]], and the
  * transaction as LocalTxSubmission, TxSubmission2 and LocalTxMonitor take and show it.
  *
  * The public testnet's state (`fixtures/leios/state/testnet-2168639`) is not used: its UTxO set is
  * not published, so none of its transactions' inputs are in it.
  */
class DijkstraMempoolSuite extends xyz.kd5ujc.scarab.network.FailsOnUncaught:
  private given xyz.kd5ujc.scarab.ledger.ByteStrings =
    xyz.kd5ujc.scarab.ledger.ByteStrings.forBuild(
      xyz.kd5ujc.scarab.ledger.DecoderVersion.Dijkstra,
      ReferenceBuild.Leios
    )
  private given Assertions[IO] = Assertions.noop[IO]
  private given Raise[IO, StorageError] with
    def functor = cats.Functor[IO]
    def raise[E <: StorageError, A](error: E): IO[A] = IO(fail(error.message))

  private def hex(s: String): Bytes = Bytes.fromHex(s).fold(e => fail(e.message), identity)

  private val devnet = Path.of("fixtures", "dijkstra-devnet-w49")

  private lazy val setup: NodeSetup =
    NodeSetup
      .fromDirectory(ReferenceBuild.Leios)(devnet.resolve("genesis"))
      .fold(e => fail(e.message), identity)

  private def geometry = setup.praos.geometry

  private def transition = setup.praos.forks.transition(geometry.k)

  /** The devnet chain up to its block 40, which holds its one Dijkstra transaction. */
  private lazy val chain: Vector[(Header, Bytes)] =
    Files
      .readAllLines(devnet.resolve("blocks.tsv"))
      .asScala
      .toVector
      .drop(1)
      .filter(_.nonEmpty)
      .map(_.split('\t'))
      .take(41)
      .map { r =>
        val raw = hex(r(4))
        Block.decode(raw, geometry.byron.epochSlots).fold(e => fail(e.message), _.header) -> raw
      }

  /** The states after each block, the start first: `states(i)` is the state before block `i`. */
  private lazy val states: IO[Vector[MirrorState]] =
    val rules = new MirrorRules[IO](
      setup.praos,
      setup.globals,
      setup.byronRules,
      setup.handOver,
      setup.byronHistory,
      PlutusBackend.default
    )
    chain.foldLeftM(Vector(setup.mirrorStart)) { case (applied, (header, raw)) =>
      Handle
        .allow[NodeError](rules(applied.last, header, raw).map(applied :+ _))
        .rescue(e => IO(fail(s"block ${applied.size - 1}: ${e.message}")))
    }

  private def tipOf(i: Int): BlockRef =
    val h = chain(i)._1
    BlockRef(h.slot, h.hash, h.blockNo)

  /** The transaction the devnet's wallet submitted, in its mempool form. */
  private lazy val submitted: Bytes =
    val json = parser.parse(Files.readString(devnet.resolve("transaction.json")))
    hex(json.flatMap(_.hcursor.get[String]("cborHex")).fold(e => fail(e.getMessage), identity))

  /** Block 40's transaction, as the block holds it. */
  private lazy val inBlock =
    LeiosBlock.decode(chain(40)._2).fold(e => fail(e.message), _.transactions) match
      case Vector(t) => t
      case other     => fail(s"not one transaction: ${other.size}")

  /** Block 40's transaction in the bytes the reference's block holds it in, its block form
    * `[body, wits, aux / null, is_valid]`; checked against its mempool form's parts with the flag
    * `true` (`f5`) appended under a list head of four.
    */
  private lazy val blockForm: Bytes =
    val inner = EraDijkstraTx.originalBytes(inBlock)
    assertEquals(submitted.take(1), hex("83"))
    assertEquals(inner, hex("84") ++ submitted.drop(1) ++ hex("f5"))
    inner

  private def envOf(state: MirrorState, tip: BlockRef): MempoolEnv =
    MempoolEnv(
      setup.globals,
      geometry,
      PlutusBackend.default.evaluator,
      PlutusBackend.default.decoder,
      clock = Some(era => setup.txClock.at(state, era, tip.slot + 1))
    )

  /** The pool's ledger of the chain whose tip is block `i - 1`, of `states(i)`. */
  private def ledgerOf(state: MirrorState, tip: BlockRef): DijkstraLedger =
    PoolLedger.at(state, Some(tip), envOf(state, tip), transition) match
      case Right(Right(d: DijkstraLedger)) => d
      case other                           => fail(s"not a Dijkstra ledger: $other")

  private def nesOf(state: MirrorState): NewEpochState[Dijkstra] =
    MirrorStep
      .nesOf(state)
      .flatMap(MirrorDijkstra.inDijkstra)
      .getOrElse(fail("not in Dijkstra"))

  /** The ledger of `state` 's tip ticked to the slot after it, its parameters in force changed by
    * `f`, under `build`.
    */
  private def withParams(
      state: MirrorState,
      tip: BlockRef,
      build: ReferenceBuild,
      quorate: Boolean = false
  )(
      f: ProtocolParams => ProtocolParams
  ) =
    // the era's parameters changed through the node's flat record of them
    def changedParams(pp: PParams[Dijkstra]): PParams[Dijkstra] =
      GovStateRecord.dijkstra
        .pparams(f(GovStateRecord.view(pp)))
        .fold(e => fail(s"the changed parameters: $e"), identity)
    withNes(state, tip, build)(nes =>
      val ls = nes.es.ls
      val gov = ls.utxo.gov
      val changed = nes.copy[Dijkstra](es =
        nes.es.copy[Dijkstra](ls =
          ls.copy[Dijkstra](utxo =
            ls.utxo.copy[Dijkstra](gov =
              gov.copy(
                cgsCurPParams = changedParams(gov.cgsCurPParams),
                cgsPrevPParams = changedParams(gov.cgsPrevPParams)
              )
            )
          )
        )
      )
      if quorate then quorateOf(changed) else changed
    )

  /** `nes` with its epoch's committee (the set snapshot's) one keyed seat of the whole weight: a
    * committee that can reach any quorum, where the devnet's own first Dijkstra committee has no
    * key.
    */
  private def quorateOf(nes: NewEpochState[Dijkstra]): NewEpochState[Dijkstra] =
    nes.es.snapshots.layout match
      case l: SnapShots.Layout.Leios =>
        nes.copy[Dijkstra](es =
          nes.es.copy[Dijkstra](snapshots =
            nes.es.snapshots.copy(layout =
              l.copy(setCommittee = LeiosCommittee(Vector(seat(Rational.one, keyed = true))))
            )
          )
        )
      case SnapShots.Layout.Node11_1           => fail("a Dijkstra state in the 11.1 layout")
      case SnapShots.Layout.Node11_2(_)        => fail("a Dijkstra state in the 11.2 layout")
      case SnapShots.Layout.Node12(_, _, _, _) => fail("a Dijkstra state in the 12.0 layout")

  /** The ledger of `state` 's tip ticked to the slot after it, its governance state changed by `g`,
    * under `build`.
    */
  private def withGov(state: MirrorState, tip: BlockRef, build: ReferenceBuild)(
      g: EraConwayGovState[Dijkstra] => EraConwayGovState[Dijkstra]
  ) =
    withNes(state, tip, build) { nes =>
      val ls = nes.es.ls
      nes.copy[Dijkstra](es =
        nes.es
          .copy[Dijkstra](ls =
            ls.copy[Dijkstra](utxo = ls.utxo.copy[Dijkstra](gov = g(ls.utxo.gov)))
          )
      )
    }

  /** The pool's ledger of `state` 's new-epoch state changed by `f`, at its tip ticked to the slot
    * after it, under `build`.
    */
  private def withNes(state: MirrorState, tip: BlockRef, build: ReferenceBuild)(
      f: NewEpochState[Dijkstra] => NewEpochState[Dijkstra]
  ) =
    PoolLedger.ticked(
      EraNes.InEra(ShelleyBasedEra.SDijkstra, f(nesOf(state))),
      MirrorStep.afterVotingOf(state),
      Some(tip.slot),
      envOf(state, tip).copy(globals = setup.globals.copy(referenceBuild = build)),
      transition
    )

  private def pool(ledger: PoolLedger, tip: BlockRef, capacity: Option[Long] = None) =
    MempoolState.empty(Right(ledger), tip.slot, capacity.map(TxKit.word32), Some(tip.hash))

  private val dijkstra = Submission(Era.Dijkstra.index, _: Bytes)

  private def refusedOf(r: Rejection) = r match
    case Rejection.DijkstraRefused(_, failures, _) => failures.toChain.toVector
    case other                                     => fail(s"not Dijkstra's refusal: $other")

  private def refusals(r: Either[Rejection, (MempoolState, Entry)]) = r match
    case Left(Rejection.DijkstraRefused(_, failures, _)) => failures.toChain.toVector
    case other                                           => fail(s"not Dijkstra's refusal: $other")

  test("the devnet's Dijkstra transaction is admitted on the state before its block, as recorded") {
    states.map { s =>
      val tip = tipOf(39)
      val env = envOf(s(40), tip)
      val (held, entry) = pool(ledgerOf(s(40), tip), tip)
        .add(dijkstra(submitted), env, Source.Local)
        .fold(r => fail(r.message), identity)
      assertEquals(entry.era, Era.Dijkstra)
      assertEquals(entry.id, inBlock.id)
      // held and relayed in its mempool form, `[body, wits, aux / null]`
      assertEquals(entry.raw, submitted)
      // `txMeasure`: its size plus the per-transaction overhead, no units, no reference script
      assertEquals(Capacity.measure(entry), TxMeasure(submitted.size + 4L, 0, 0, 0L))
      assertEquals(held.used, Capacity.measure(entry))
      // LocalTxMonitor lists it in Dijkstra in its block form, `[body, wits, aux / null, true]`,
      // as rc-2026w51 does (`EraLocalTxMonitorTx DijkstraEra`, ouroboros-consensus ee9649b0
      // `Shelley/Eras.hs:312-314`): the bytes the reference wrote in block 40
      assertEquals(
        LocalMonitor.snapshot(held).txs.map(_.tx),
        Vector(LocalMonitor.wrapTx(Era.Dijkstra, blockForm))
      )
      // held with its flag false, as a peer's whose scripts fail is kept (`DoNotIntervene`'s
      // retry), it is listed with that flag: `f4` last (`LocalTxMonitor/Server.hs:54-63`,
      // ouroboros-consensus ee9649b0)
      val invalid = entry.held match
        case Held.InDijkstra(h) =>
          entry.copy(held =
            Held.InDijkstra(h.copy(read = h.read.withIsValid(IsPhase2Valid.Phase2Invalid)))
          )
        case other => fail(s"not a Dijkstra transaction: $other")
      assertEquals(
        LocalMonitor.snapshot(held.holding(Vector(invalid))).txs.map(_.tx),
        Vector(
          LocalMonitor.wrapTx(Era.Dijkstra, blockForm.take(blockForm.size - 1) ++ hex("f4"))
        )
      )
      // a peer's is applied with its flag valid (`DoNotIntervene`), and is admitted the same
      val (_, remote) = pool(ledgerOf(s(40), tip), tip)
        .add(dijkstra(submitted), env, Source.Remote)
        .fold(r => fail(r.message), identity)
      remote.held match
        case Held.InDijkstra(h) => assertEquals(h.read.isValid, IsPhase2Valid.Phase2Valid)
        case other              => fail(s"not a Dijkstra transaction: $other")
    }
  }

  // `mkEraMkMempoolApplyTxError` of Dijkstra (ouroboros-consensus ea09ca5b `Shelley/Eras.hs:322-323`),
  // which a local client's cut-off validation is refused with (`Mempool/Update.hs:283-292`)
  test("cut off at the hard limit: under 12.0 a client is refused, else its connection ends") {
    states.flatMap { s =>
      val tip = tipOf(39)
      def cutOff(build: ReferenceBuild, source: Source) =
        val env = envOf(s(40), tip)
        // a hard limit of zero cuts off before the validation starts
        for
          pool <- Mempool.create[IO](
            Right(ledgerOf(s(40), tip)),
            tip.slot,
            env.copy(globals = env.globals.copy(referenceBuild = build)),
            None,
            MempoolEvents.none[IO],
            tipHash = Some(tip.hash),
            timeouts = Some(MempoolTimeouts.default.copy(hard = DiffTime.Zero))
          )
          answer <- pool.submit(dijkstra(submitted), source)
          held <- pool.snapshot
        yield
          assertEquals(held.entries, Vector.empty)
          answer match
            case Left(refused @ Refused(Rejection.TooSlow(id, era, took, refusing), _)) =>
              assertEquals((id, era, refusing), (inBlock.id, Era.Dijkstra, build))
              // the reply as the ledger's encoder with 12.0's tags writes it, `[[7, [[2, text]]]]`
              // (`MempoolFailure`, `Dijkstra/Rules/Mempool.hs`, cardano-ledger 89d02d31)
              val problem = MempoolProblem.TooSlow(took, era, id)
              val text = problem.message.getBytes("UTF-8")
              val expected =
                hex("81820781820278") ++ Bytes(Vector(text.length.toByte)) ++ Bytes.wrap(text)
              assertEquals(
                DijkstraFailureCbor.applyTxError(
                  NonEmptyChain.one(DijkstraMempoolPredFailure.MempoolFailure[Dijkstra](problem))
                )(using ContextErrorTags.of(build)),
                Right(expected)
              )
              LocalSubmission.response(refused) match
                case LocalTxSubmissionServer.Response.Rejected(sent) =>
                  assertEquals(sent, expected)
                  "refused"
                case other => fail(other.toString)
            case Left(refused @ Refused(Rejection.TimedOut(_), _)) =>
              LocalSubmission.response(refused) match
                case LocalTxSubmissionServer.Response.Aborted(_) => "ended"
                case other                                       => fail(other.toString)
            case other => fail(s"$build, $source: $other")
      for
        local <- cutOff(ReferenceBuild.Release12_0, Source.Local)
        remote <- cutOff(ReferenceBuild.Release12_0, Source.Remote)
        leios <- cutOff(ReferenceBuild.Leios, Source.Local)
      yield assertEquals((local, remote, leios), ("refused", "ended", "ended"))
    }
  }

  test("admitted on the last Conway tip, ticked into Dijkstra by the hard-fork combinator") {
    states.map { s =>
      // At the last slot of epoch 0 a Conway tip's successor slot is Dijkstra.
      val tip = tipOf(35).copy(slot = BigInt(199))
      assertEquals(MirrorStep.nesOf(s(36)).map(_.toEra), Some(Era.Conway))
      val (_, entry) = pool(ledgerOf(s(36), tip), tip)
        .add(dijkstra(submitted), envOf(s(36), tip), Source.Local)
        .fold(r => fail(r.message), identity)
      assertEquals((entry.era, entry.id), (Era.Dijkstra, inBlock.id))
    }
  }

  test(
    "a duplicate, and the transaction once its block is applied, are refused: all inputs spent"
  ) {
    states.map { s =>
      val tip = tipOf(39)
      val env = envOf(s(40), tip)
      val (held, _) = pool(ledgerOf(s(40), tip), tip)
        .add(dijkstra(submitted), env, Source.Local)
        .fold(r => fail(r.message), identity)
      // MEMPOOL's own check, the only failure (`whenFailureFreeDefault`)
      assertEquals(
        refusals(held.add(dijkstra(submitted), env, Source.Local)),
        Vector(DijkstraMempoolPredFailure.AllInputsAreSpent[Dijkstra]())
      )
      val after = tipOf(40)
      assertEquals(
        refusals(
          pool(ledgerOf(s(41), after), after)
            .add(dijkstra(submitted), envOf(s(41), after), Source.Local)
        ),
        Vector(DijkstraMempoolPredFailure.AllInputsAreSpent[Dijkstra]())
      )
    }
  }

  test("an altered transaction is refused by LEDGER: the witness and the balance, in UTXOW") {
    states.map { s =>
      val tip = tipOf(39)
      // the fee one lovelace more: the body's hash and its balance change, the witness does not
      val fee = hex("021a0002990d")
      val at = submitted.value.indexOfSlice(fee.value)
      assert(at > 0, "the fee field")
      val altered = submitted.take(at) ++ hex("021a0002990e") ++ submitted.drop(at + fee.size)
      val refused =
        pool(ledgerOf(s(40), tip), tip).add(dijkstra(altered), envOf(s(40), tip), Source.Local)
      val failures = refusals(refused)
      def utxow(f: DijkstraMempoolPredFailure[Dijkstra]) = f match
        case DijkstraMempoolPredFailure.LedgerFailure(
              DijkstraLedgerPredFailure.DijkstraUtxowFailure(u)
            ) =>
          Some(u)
        case _ => None
      val inUtxow = failures.flatMap(utxow)
      assertEquals(inUtxow.size, failures.size, s"$failures")
      assert(
        inUtxow.exists {
          case DijkstraUtxowPredFailure.InvalidWitnessesUTXOW(_) => true
          case _                                                 => false
        },
        s"$failures"
      )
      assert(
        inUtxow.exists {
          case DijkstraUtxowPredFailure.UtxoFailure(
                DijkstraUtxoPredFailure.ValueNotConservedUTxO(_)
              ) =>
            true
          case _ => false
        },
        s"$failures"
      )
      // the balance as the log shows it: values of ada alone, with no assets whatever class of map
      // the sums are in
      val balance =
        """ValueNotConservedUTxO\(Mismatch\(Value\((\d+),Map\(\)\),Value\((\d+),Map\(\)\)\)\)""".r
      val shown = refused.left.toOption.map(_.message).getOrElse(fail("not refused"))
      balance.findFirstMatchIn(shown).map(m => BigInt(m.group(2)) - BigInt(m.group(1))) match
        case Some(over) => assertEquals(over, BigInt(1))
        case None       => fail(shown)
    }
  }

  test("maxTxSize at its boundary: the size admitted, a byte less Dijkstra's MaxTxSizeUTxO alone") {
    states.map { s =>
      val tip = tipOf(39)
      val env = envOf(s(40), tip)
      val size = BigInt(submitted.size)
      def at(limit: BigInt) =
        withParams(s(40), tip, ReferenceBuild.Leios)(_.copy(maxTxSize = limit)) match
          case Right(Right(l)) => pool(l, tip).add(dijkstra(submitted), env, Source.Local)
          case other           => fail(s"no ledger: $other")
      assert(at(size).isRight, s"${at(size)}")
      assertEquals(
        refusals(at(size - 1)),
        Vector(
          InjectMempoolFailureOf.utxo(
            DijkstraUtxoPredFailure.MaxTxSizeUTxO[Dijkstra](Mismatch(size, size - 1))
          )
        )
      )
    }
  }

  /** `submitted` with `extra` more key witnesses over its body, by keys of the test's own, `wide`
    * of them with their key's length written in two bytes where one would do: the same body, so the
    * wallet's witness stands, at a size chosen to the byte. The mempool form, of three parts.
    */
  private def witnessedBy(extra: Int, wide: Int): Bytes =
    import xyz.kd5ujc.scarab.ledger.TestLedger
    val parts = Cbor.decode(submitted).fold(e => fail(e.message), _.value) match
      case Value.Arr(items) => items.map(_.original)
      case other            => fail(s"not a transaction: $other")
    val (body, wits, aux) = (parts(0), parts(1), parts(2))
    // `{0: 258([witness])}`, the wallet's one witness after the six bytes that frame it
    assertEquals(wits.take(6), hex("a100d9010281"))
    val id = Blake2b.hash256.hash(body)
    val more = Vector.tabulate(extra) { n =>
      val (vkey, signature) = TestLedger.key().witness(id)
      hex(if n < wide then "82590020" else "825820") ++ vkey ++ hex("5840") ++ signature
    }
    val count =
      Bytes.fromArray(java.nio.ByteBuffer.allocate(2).putShort((extra + 1).toShort).array())
    val witnesses =
      more.foldLeft(hex("a100d9010299") ++ count ++ wits.drop(6))(_ ++ _)
    hex("83") ++ body ++ witnesses ++ aux

  /** A transaction of the mempool form in the form with its validity flag, `[body, witnesses, true,
    * auxiliary data]`, which the reference's mempool decoder also reads
    * (`decodeDijkstraTopTxInMempool`, `Dijkstra/Tx.hs:241-265`, cardano-ledger df9c5805): a byte
    * longer on the wire, and of the same size to the ledger, which counts the three parts and one
    * byte for the list (`sizeTxForFeeCalculation`, `Core.hs:201-208`).
    */
  private def flagged(tx: Bytes): Bytes =
    hex("84") ++ tx.slice(1, tx.size - 1) ++ hex("f5") ++ tx.drop(tx.size - 1)

  test("a relayed transaction of the largest size the parameters allow is read and admitted") {
    import xyz.kd5ujc.scarab.protocol.ChainSync.{DecodeResult, Role}
    import xyz.kd5ujc.scarab.protocol.{TxSubmission2, TxSubmission2Engine}
    states.map { s =>
      val tip = tipOf(39)
      val env = envOf(s(40), tip)
      val limit = BigInt(65536)
      def at(max: BigInt, tx: Bytes) =
        withParams(s(40), tip, ReferenceBuild.Leios)(_.copy(maxTxSize = max, minFeeA = 0)) match
          case Right(Right(l)) => pool(l, tip).add(dijkstra(tx), env, Source.Remote)
          case other           => fail(s"no ledger: $other")
      val codec = TxSubmission2.eraCodec(RelayedTransactions.of(ReferenceBuild.Leios))
      // the reply of a peer that carries the transaction
      def replyOf(tx: Bytes): Bytes =
        val size = Bytes.fromArray(java.nio.ByteBuffer.allocate(4).putInt(tx.size).array())
        hex("82039f82") ++ Bytes(Vector(Era.Dijkstra.index.toByte)) ++ hex("d8185a") ++ size ++
          tx ++ hex("ff")
      // the transaction as a peer's reply carries it
      def relayed(tx: Bytes): Bytes =
        val reply = replyOf(tx)
        codec.decodePrefix(TxSubmission2.State.Txs, Role.Client, reply) match
          case DecodeResult.Decoded(
                TxSubmission2Engine.Message.ReplyTxs(
                  Vector(TxSubmission2.EraTx(Era.Dijkstra, original))
                ),
                consumed
              ) =>
            assertEquals(consumed, reply.size)
            original
          case other => fail(s"the reply is not read: ${other.toString.take(200)}")
      def tooLarge(size: BigInt, max: BigInt) = Vector(
        InjectMempoolFailureOf.utxo(
          DijkstraUtxoPredFailure.MaxTxSizeUTxO[Dijkstra](Mismatch(size, max))
        )
      )
      // 65,536 bytes to the ledger, 65,537 on the wire
      val largest = flagged(witnessedBy(646, 51))
      assertEquals(largest.size, 65537)
      val read = relayed(largest)
      assertEquals(read, largest)
      assert(at(limit, read).isRight, s"${at(limit, read).left.map(_.toString.take(400))}")
      assertEquals(refusals(at(limit - 1, read)), tooLarge(limit, limit - 1))
      // a byte more is read too, and the mempool refuses it with `MaxTxSizeUTxO` alone
      val over = relayed(flagged(witnessedBy(646, 52)))
      assertEquals(over.size, 65538)
      assertEquals(refusals(at(limit, over)), tooLarge(limit + 1, limit))
      // The largest again, its list header written in five bytes where one would do: of the same
      // size to the ledger, which counts one byte for the list, and four bytes longer on the wire.
      // The mempool admits it; the codec's bound, `TxSubmission2.MaxOriginalBytes`, refuses it.
      val wide = hex("9a00000004") ++ largest.drop(1)
      assertEquals(wide.size, 65541)
      assert(at(limit, wide).isRight, s"${at(limit, wide).left.map(_.toString.take(400))}")
      assertEquals(refusals(at(limit - 1, wide)), tooLarge(limit, limit - 1))
      assertEquals(
        codec.decodePrefix(TxSubmission2.State.Txs, Role.Client, replyOf(wide)),
        DecodeResult.Failed(ProtocolError.StringLimitExceeded)
      )
    }
  }

  /** The public testnet's chain transactions with the outputs their inputs spend
    * (`fixtures/reference/leios-testnet-chain-contexts`): each in its mempool form, its block
    * form's parts with the flag left out, and those outputs in the node's record.
    */
  private lazy val testnet: Vector[(DijkstraRead, Vector[(TxIn, TxOut)])] =
    testnetEra.map((r, o, _) => (r, o))

  /** [[testnet]] with the outputs also as Dijkstra's era outputs, as the ledger reads them. */
  private lazy val testnetEra: Vector[
    (DijkstraRead, Vector[(TxIn, TxOut)], xyz.kd5ujc.scarab.ledger.era.UTxO[Dijkstra])
  ] =
    import xyz.kd5ujc.scarab.ledger.era.dijkstra.{DijkstraCorpus, DijkstraTxOut}
    DijkstraCorpus.chainContextCases.map { c =>
      val parts =
        DijkstraCorpus.node(DijkstraCorpus.hex(DijkstraCorpus.str(c, "bytes"))).value match
          case Value.Arr(items) => items.take(3).map(_.original)
          case other            => fail(s"not a transaction: $other")
      val read = DijkstraRead
        .submitted(parts.foldLeft(Bytes.fromArray(Array(0x83.toByte)))(_ ++ _))
        .fold(e => fail(e.toString), identity)
      val outputs = c.hcursor
        .get[Vector[(String, String)]]("utxo")
        .fold(e => fail(e.message), identity)
        .map { (i, o) =>
          val in = FlatTxIn
            .decode(DijkstraCorpus.node(DijkstraCorpus.hex(i)))
            .fold(e => fail(e.toString), x => TxIn(x.id, BigInt(x.index)))
          val out = DijkstraTxOut
            .decode(DijkstraCorpus.node(DijkstraCorpus.hex(o)))
            .fold(e => fail(e.toString), identity)
          in -> out
        }
      (
        read,
        outputs.map((i, o) => i -> StoredTxOut.dijkstra.toStored(o)),
        xyz.kd5ujc.scarab.ledger.era.UTxO[Dijkstra](outputs.toMap)
      )
    }

  private def unitsOf(read: DijkstraRead): ExUnits =
    EraTx.dijkstra.getTotalExUnits[TxLevel.Top](read.tx)(using BothLevels.Top)

  test("maxTxExUnits at its boundary, and both limits refused together, the size first") {
    states.map { s =>
      val tip = tipOf(39)
      val read = testnet.map(_._1).find(r => unitsOf(r).mem > 0).getOrElse(fail("no redeemer"))
      val units = unitsOf(read)
      val size = BigInt(read.size)
      def at(maxTxSize: BigInt, maxTxExUnits: ExUnits) =
        withParams(s(40), tip, ReferenceBuild.Leios)(
          _.copy(maxTxSize = maxTxSize, maxTxExUnits = maxTxExUnits)
        ) match
          case Right(Right(l: DijkstraLedger)) => l.phase1(read, ReferenceBuild.Leios)
          case other                           => fail(s"no Dijkstra ledger: $other")
      assertEquals(at(size, units), Right(TxMeasure(read.size + 4L, units.mem, units.steps, 0L)))
      val under = ExUnits(units.mem - 1, units.steps)
      val tooMuch = InjectMempoolFailureOf.utxo(
        DijkstraUtxoPredFailure.ExUnitsTooBigUTxO[Dijkstra](Mismatch(units, under))
      )
      assertEquals(at(size, under).left.map(refusedOf), Left(Vector(tooMuch)))
      assertEquals(
        at(size - 1, under).left.map(refusedOf),
        Left(
          Vector(
            InjectMempoolFailureOf.utxo(
              DijkstraUtxoPredFailure.MaxTxSizeUTxO[Dijkstra](Mismatch(size, size - 1))
            ),
            tooMuch
          )
        )
      )
    }
  }

  test(
    "maxRefScriptSizePerTx at its boundary, over the reference scripts of the outputs it reads"
  ) {
    states.map { s =>
      val tip = tipOf(39)
      def at(limit: BigInt, read: DijkstraRead, outputs: Vector[(TxIn, TxOut)]) =
        withParams(s(40), tip, ReferenceBuild.Leios)(
          _.copy(maxRefScriptSizePerTx = limit)
        ) match
          case Right(Right(l: DijkstraLedger)) =>
            l.withUtxo(l.utxo ++ outputs).phase2(read, ReferenceBuild.Leios)
          case other => fail(s"no Dijkstra ledger: $other")
      val (read, outputs, size) = testnet.iterator
        .map((r, o) => (r, o, at(BigInt(1) << 24, r, o).fold(e => fail(e.message), identity)))
        .find(_._3 > 0)
        .getOrElse(fail("no transaction reads a reference script"))
      assertEquals(at(BigInt(size), read, outputs), Right(size))
      assertEquals(
        at(BigInt(size - 1), read, outputs).left.map(refusedOf),
        Left(
          Vector(
            DijkstraMempoolPredFailure.LedgerFailure[Dijkstra](
              DijkstraLedgerPredFailure.DijkstraTxRefScriptsSizeTooBig[Dijkstra](
                Mismatch(size, size - 1)
              )
            )
          )
        )
      )
    }
  }

  test(
    "maxRefScriptSizePerTx bounds the reference scripts of the whole batch, its sub-transactions' included"
  ) {
    // rc-2026w50 measures `batchNonDistinctRefScriptsSize` (ouroboros-consensus e77b540d
    // `Shelley/Ledger/Mempool.hs:947`; cardano-ledger df9c5805
    // `Dijkstra/UTxO.hs:371-384`), where rc-2026w49 measured the top level's alone: a limit between
    // the two refuses the batch
    states.map { s =>
      val tip = tipOf(39)
      def ledgerAt(limit: BigInt, outputs: Vector[(TxIn, TxOut)]) =
        withParams(s(40), tip, ReferenceBuild.Leios)(
          _.copy(maxRefScriptSizePerTx = limit)
        ) match
          case Right(Right(l: DijkstraLedger)) => l.withUtxo(l.utxo ++ outputs)
          case other                           => fail(s"no Dijkstra ledger: $other")
      given BothLevels[TxLevel.Top] = BothLevels.Top
      val (read, outputs, batch, top) = testnetEra.iterator
        .map { (r, o, u) =>
          val top = xyz.kd5ujc.scarab.ledger.era.conway.ConwayUTxO
            .txNonDistinctRefScriptsSize[Dijkstra, TxLevel.Top](u, r.tx)(using
              EraTx.dijkstra,
              EraTxBody.dijkstra
            )
          val batch =
            xyz.kd5ujc.scarab.ledger.era.dijkstra.DijkstraUTxO
              .batchNonDistinctRefScriptsSize(u, r.tx)
          (r, o, batch, top)
        }
        .find((_, _, batch, top) => batch > top)
        .getOrElse(fail("no batch whose sub-transactions read a reference script"))
      assertEquals(
        ledgerAt(BigInt(batch), outputs).phase2(read, ReferenceBuild.Leios),
        Right(batch)
      )
      assertEquals(
        ledgerAt(BigInt(batch - 1), outputs).phase2(read, ReferenceBuild.Leios).left.map(refusedOf),
        Left(
          Vector(
            DijkstraMempoolPredFailure.LedgerFailure[Dijkstra](
              DijkstraLedgerPredFailure.DijkstraTxRefScriptsSizeTooBig[Dijkstra](
                Mismatch(batch, batch - 1)
              )
            )
          )
        )
      )
      assert(top <= batch - 1, s"the top level's $top alone fits the limit")
    }
  }

  test(
    "the capacity is a ranking block and, while the committee can certify, an endorser block's reservation; a byte short is full"
  ) {
    states.map { s =>
      val tip = tipOf(39)
      val env = envOf(s(40), tip)
      val ledger = ledgerOf(s(40), tip)
      // the devnet's first Dijkstra committee holds no key (its genesis pools register none), so no
      // endorser block can certify: `computeMempoolCapacity` takes two ranking blocks and nothing more
      val rb = Capacity.dijkstraBlockUnit(ledger.params)
      assertEquals(ledger.reservation, TxMeasure.zero)
      assertEquals(pool(ledger, tip).capacity, rb + rb)
      // the same state with a committee that can certify: two units of a ranking block and an
      // endorser block's reservation
      withParams(s(40), tip, ReferenceBuild.Leios, quorate = true)(identity) match
        case Right(Right(quorate: DijkstraLedger)) =>
          assertEquals(
            pool(quorate, tip).capacity,
            Capacity.ofDijkstra(quorate.params, None)
          )
        case other => fail(s"no ledger: $other")
      val needed = submitted.size + 4L
      // one unit whose bytes are exactly the transaction's measure, or a byte fewer: the ranking
      // block's bytes and the endorser block's split between them
      def unit(bytes: Long) =
        withParams(s(40), tip, ReferenceBuild.Leios, quorate = true)(
          _.copy(
            maxBlockBodySize = BigInt(bytes / 2 + Capacity.FixedBlockBodyOverhead),
            maxEndorserBlockTxsSize = BigInt(bytes - bytes / 2)
          )
        ) match
          case Right(Right(l)) => pool(l, tip, Some(1L))
          case other           => fail(s"no ledger: $other")
      assertEquals(unit(needed).capacity.bytes, needed)
      assert(unit(needed).add(dijkstra(submitted), env, Source.Local).isRight)
      unit(needed - 1).add(dijkstra(submitted), env, Source.Local) match
        case Left(full: Rejection.Full) => assertEquals(full.needed.bytes, needed)
        case other                      => fail(s"not full: $other")
    }
  }

  test(
    "the ticked W49 ledger reserves the EB closure when its reference budget exceeds a fetch message"
  ) {
    states.map { s =>
      val tip = tipOf(36)
      val over = BigInt(LeiosFetch.MaxEbBytes) + 1
      def reservation(quorate: Boolean) =
        withParams(s(37), tip, ReferenceBuild.Leios, quorate = quorate)(
          _.copy(maxEndorserBlockReferencesSize = over)
        ) match
          case Right(Right(ledger: DijkstraLedger)) => ledger.reservation
          case other =>
            fail(s"expected the Dijkstra ledger with reference budget $over, got $other")
      assertEquals(reservation(false), TxMeasure.zero)
      assert(reservation(true).bytes > 0)
    }
  }

  private val blsKey: Bytes = hex("ab" * 192)

  private def seat(weight: Rational, keyed: Boolean): LeiosSeat =
    LeiosSeat(weight, Option.when(keyed)(blsKey))

  test(
    "leiosQuorumPossible: the seats with a key reach the threshold; keyless seats weigh nothing"
  ) {
    val committee = LeiosCommittee(
      Vector(
        seat(Rational(1, 2), keyed = true),
        seat(Rational(1, 4), keyed = false),
        seat(Rational(1, 4), keyed = true)
      )
    )
    // the keyed seats weigh 3/4, exactly the threshold: possible, as `>=` is
    assert(Capacity.quorumPossible(committee, Rational(3, 4)))
    // past the keyed weight, though the whole committee weighs 1: not possible
    assert(!Capacity.quorumPossible(committee, Rational(3, 4) + Rational(1, BigInt(10).pow(18))))
    assert(!Capacity.quorumPossible(committee, Rational(4, 5)))
    // the empty committee reaches a threshold of zero and no other
    assert(Capacity.quorumPossible(LeiosCommittee.empty, Rational.zero))
    assert(!Capacity.quorumPossible(LeiosCommittee.empty, Rational(1, 1000)))
  }

  test(
    "ebCapacityTxMeasure: the protocol's endorser block while the committee can certify, else none"
  ) {
    // Musashi's endorser-block parameters, and its threshold
    val params = ProtocolParams.empty.copy(
      maxBlockBodySize = BigInt(90112),
      leiosQuorumStakeThreshold = Rational(3, 4),
      maxEndorserBlockReferencesSize = BigInt(40000),
      maxEndorserBlockTxsSize = BigInt(260000),
      maxEndorserBlockExUnits = ExUnits(BigInt(720000000), BigInt(200000000000L)),
      maxRefScriptSizePerEndorserBlock = BigInt(4000000)
    )
    val full = Capacity.endorserBlockCapacity(params)
    assertEquals(full.closure.bytes, 260000L)
    // 3/4 with keys: the whole endorser block
    val quorate = LeiosCommittee(
      Vector(seat(Rational(3, 4), keyed = true), seat(Rational(1, 4), keyed = false))
    )
    assertEquals(Capacity.ebCapacityTxMeasure(params, quorate), full)
    // most of the stake keyless, as Musashi's committees before epoch 12: none, references too
    val keyless = LeiosCommittee(
      Vector(seat(Rational(3, 4), keyed = false), seat(Rational(1, 4), keyed = true))
    )
    assertEquals(Capacity.ebCapacityTxMeasure(params, keyless), EbMeasure.zero)
    assertEquals(Capacity.ebCapacityTxMeasure(params, LeiosCommittee.empty), EbMeasure.zero)
    val over = params.copy(maxEndorserBlockReferencesSize = BigInt(LeiosFetch.MaxEbBytes) + 1)
    assertEquals(Capacity.ebCapacityTxMeasure(over, keyless), EbMeasure.zero)
    assertEquals(Capacity.ebCapacityTxMeasure(over, quorate), Capacity.endorserBlockCapacity(over))
  }

  test("11.1 keeps no Dijkstra ledger, and does not read a Dijkstra transaction") {
    states.map { s =>
      val tip = tipOf(39)
      assertEquals(
        withParams(s(40), tip, ReferenceBuild.Release11_1)(identity),
        Right(Left(ConwayView.Unavailable.InEarlier(Era.Dijkstra)))
      )
      assertEquals(
        MempoolState.read(dijkstra(submitted), ReferenceBuild.Release11_1),
        Right(MempoolState.Read.Foreign(Era.Dijkstra.index))
      )
    }
  }

  test("11.2 keeps no Dijkstra ledger, and reads a Dijkstra transaction") {
    states.map { s =>
      val tip = tipOf(39)
      assertEquals(
        withParams(s(40), tip, ReferenceBuild.Release11_2)(identity),
        Right(Left(ConwayView.Unavailable.InEarlier(Era.Dijkstra)))
      )
      assertEquals(
        MempoolState.read(dijkstra(submitted), ReferenceBuild.Release11_2),
        DijkstraRead
          .submitted(submitted, ReferenceBuild.Release11_2)
          .bimap(e => fail(e.toString), r => MempoolState.Read.Decoded(InEra.InDijkstra(r)))
      )
    }
  }

  /** The state's proposals with a proposal of window G's change of keys 47 and 48 (the endorser
    * block's execution units and its reference-script size limit, parameters Dijkstra adds), read
    * by the state's codec of a proposal, attached to the state's root of parameter changes.
    */
  private def withKeys47And48(gov: EraConwayGovState[Dijkstra], epoch: BigInt) =
    val v12 = Versions.eraLow(ShelleyBasedEra.SDijkstra)
    def written[A](e: Either[?, A]): A = e.fold(x => fail(x.toString), identity)
    val account = written(
      LeiosStateCodecs.rewardAccount.write(RewardAccount(0, Credential.Key(hex("0d" * 28))))
    )
    val anchor = written(LeiosStateCodecs.anchor(using v12).write(ConwayGenesis.noAnchor))
    val update = "a2182f821a80befc001b0000008bb2c9700018301a00b71b00"
    val raw = hex("841b000000174876e800" + account.hex + "8400f6" + update + "f6" + anchor.hex)
    val proposal = written(LeiosStateCodecs.dijkstraProposal(using v12).decodeBytes(raw))
    val gas = written(
      ConwayProposals.actionOf[Dijkstra](
        GovActionId(hex("47" * 32), BigInt(0)),
        Map.empty,
        Map.empty,
        Map.empty,
        proposal,
        epoch,
        epoch + 6
      )
    )
    val added = EraProposals
      .proposalsAddAction(gas, gov.cgsProposals)
      .getOrElse(fail("the proposal attaches to the state's root"))
    (gov.copy(cgsProposals = added), gas)

  // the state's governance state is the era's record (#826), so a state whose proposals update
  // parameters Dijkstra adds judges a transaction, and the pool keeps them through it
  test("a state holding a proposal of keys 47 and 48 admits and revalidates a transaction") {
    states.map { s =>
      val tip = tipOf(39)
      val env = envOf(s(40), tip)
      val epoch = nesOf(s(40)).epoch.toBigInt
      val ledger = withGov(s(40), tip, ReferenceBuild.Leios)(withKeys47And48(_, epoch)._1)
      val l = ledger match
        case Right(Right(l: DijkstraLedger)) => l
        case other                           => fail(s"no Dijkstra ledger: $other")
      val (_, gas) = withKeys47And48(nesOf(s(40)).es.ls.utxo.gov, epoch)
      val (held, entry) =
        pool(l, tip)
          .add(dijkstra(submitted), env, Source.Local)
          .fold(r => fail(r.message), identity)
      assertEquals(entry.id, inBlock.id)
      // revalidation at the same tip keeps it, as `reapplyTx` does
      val (same, none) = held.sync(Right(l), tip.slot, env)
      assertEquals(none, Vector.empty)
      assertEquals(same.entries.map(_.ticket), Vector(entry.ticket))
      // the pool's ledger after the transaction, and after revalidation, still holds the proposal
      Vector(held, same).foreach(_.current match
        case Right(d: DijkstraLedger) =>
          assertEquals(
            EraProposals.proposalsLookupId(gas.gasId, d.state.ls.utxo.gov.cgsProposals),
            Some(gas)
          )
        case other => fail(s"no Dijkstra ledger: $other"))
    }
  }

  test("revalidation: kept at the same tip with its ticket, dropped once its block is applied") {
    states.map { s =>
      val tip = tipOf(39)
      val env = envOf(s(40), tip)
      val (held, entry) = pool(ledgerOf(s(40), tip), tip)
        .add(dijkstra(submitted), env, Source.Local)
        .fold(r => fail(r.message), identity)
      // `reapplyTx`, at the same protocol version: the annotation of its admission, kept
      val (same, none) = held.sync(Right(ledgerOf(s(40), tip)), tip.slot, env)
      assertEquals(none, Vector.empty)
      assertEquals(same.entries.map(_.ticket), Vector(entry.ticket))
      val after = tipOf(40)
      val (next, dropped) =
        held.sync(Right(ledgerOf(s(41), after)), after.slot, envOf(s(41), after))
      assertEquals(next.entries, Vector.empty)
      dropped match
        case Vector((e, Rejection.DijkstraRefused(_, failures, _))) =>
          assertEquals(e.id, entry.id)
          assertEquals(
            failures,
            NonEmptyChain.one(DijkstraMempoolPredFailure.AllInputsAreSpent[Dijkstra]())
          )
        case other => fail(s"not dropped as spent: $other")
    }
  }

  test("the Leios index: the forged endorser block's key, kept, then gone with the transaction") {
    states.map { s =>
      val tip = tipOf(39)
      val env = envOf(s(40), tip)
      val empty = pool(ledgerOf(s(40), tip), tip)
      val (held, entry) =
        empty.add(dijkstra(submitted), env, Source.Local).fold(r => fail(r.message), identity)
      val tx = entry.held match
        case Held.InDijkstra(admitted) => admitted.read.tx
        case other                     => fail(s"not held in Dijkstra: $other")
      // the key and bytes are the ones the forger lists and writes (`forgeLeiosEb`), which the
      // reference's index keys by (`leiosTxHashOfGenTx`)
      val forged = ForgedLeiosEb.forge(
        tip.slot + 1,
        VersionWord16.toVersionWord16(Version.lit(12)),
        NonEmptyVector.one(tx)
      )
      val listed = forged.closure.toVector.toMap
      assertEquals(empty.leiosTxIndex, Map.empty)
      assertEquals(held.leiosTxIndex, listed)
      assertEquals(forged.body.transactions.map(_._1).toVector, held.leiosTxIndex.keys.toVector)
      // revalidated at the same tip: kept, with its key
      val (same, _) = held.sync(Right(ledgerOf(s(40), tip)), tip.slot, env)
      assertEquals(same.leiosTxIndex, listed)
      // removed, or dropped once its block is applied: gone from the index with the entry
      assertEquals(held.remove(Set(entry.id), env)._1.leiosTxIndex, Map.empty)
      val after = tipOf(40)
      val (next, _) = held.sync(Right(ledgerOf(s(41), after)), after.slot, envOf(s(41), after))
      assertEquals(next.leiosTxIndex, Map.empty)
    }
  }

  test(
    "the Leios index is the entries' keys after any sequence of adds, removals and revalidations"
  ) {
    enum Step:
      case Add, Remove, Revalidate, Advance
    states.map { s =>
      val tip = tipOf(39)
      val after = tipOf(40)
      val env = envOf(s(40), tip)
      val id = inBlock.id
      def step(state: MempoolState, op: Step): MempoolState = op match
        case Step.Add    => state.add(dijkstra(submitted), env, Source.Local).fold(_ => state, _._1)
        case Step.Remove => state.remove(Set(id), env)._1
        // back to the tip before the transaction's block, where it applies
        case Step.Revalidate => state.sync(Right(ledgerOf(s(40), tip)), tip.slot, env)._1
        // to the tip of its block, where it is spent and dropped
        case Step.Advance =>
          state.sync(Right(ledgerOf(s(41), after)), after.slot, envOf(s(41), after))._1
      val steps = Gen.listOfN(12, Gen.oneOf(Step.values.toVector))
      val start = pool(ledgerOf(s(40), tip), tip)
      val visited = (0L until 64L).toVector.flatMap { seed =>
        val ops = steps.apply(Gen.Parameters.default, Seed(seed)).getOrElse(fail("no sample"))
        ops.scanLeft(start)(step).map(ops -> _)
      }
      visited.foreach { (ops, state) =>
        assertEquals(state.leiosTxIndex, state.entries.flatMap(_.leiosTx).toMap, s"after $ops")
        assertEquals(state.leiosTxIndex.size, state.entries.count(_.era == Era.Dijkstra))
      }
      // the sequences reach both a pool that holds the transaction and one that does not
      assertEquals(visited.map(_._2.leiosTxIndex.size).toSet, Set(0, 1))
    }
  }

  test(
    "a Conway transaction reaches Dijkstra by redecoding: submitted, and held across the crossing"
  ) {
    states.map { s =>
      val conway = Submission(Era.Conway.index, submitted)
      // submitted in Conway to the Dijkstra pool: read in Conway, written in Conway and read again
      // in Dijkstra (`matchTx`, ouroboros-consensus 2416493b `HardFork/Combinator/InjectTxs.hs`)
      val tip = tipOf(39)
      val (_, entry) = pool(ledgerOf(s(40), tip), tip)
        .add(conway, envOf(s(40), tip), Source.Local)
        .fold(r => fail(r.message), identity)
      assertEquals((entry.era, entry.id), (Era.Dijkstra, inBlock.id))
      // held by the Conway pool of the last tip whose next slot is in Conway, then revalidated in
      // Dijkstra
      val (last, before, conwayPool) = (1 to 36).reverseIterator
        .map(i => (i, tipOf(i - 1)))
        .collectFirst(Function.unlift { (i, t) =>
          PoolLedger.at(s(i), Some(t), envOf(s(i), t), transition) match
            case Right(Right(l: ConwayPoolLedger)) => Some((i, t, l))
            case _                                 => None
        })
        .getOrElse(fail("no Conway ledger"))
      val (held, first) = pool(conwayPool, before)
        .add(conway, envOf(s(last), before), Source.Local)
        .fold(r => fail(r.message), identity)
      assertEquals(first.era, Era.Conway)
      val (moved, dropped) = held.sync(Right(ledgerOf(s(40), tip)), tip.slot, envOf(s(40), tip))
      assertEquals(dropped, Vector.empty)
      assertEquals(
        moved.entries.map(e => (e.era, e.id, e.ticket)),
        Vector((Era.Dijkstra, inBlock.id, first.ticket))
      )
      // LocalTxMonitor lists it in Conway's submission form while it is held in Conway, and in its
      // block form once it is held in Dijkstra (`Shelley/Eras.hs:298-300, 312-314`,
      // ouroboros-consensus ee9649b0)
      assertEquals(
        LocalMonitor.snapshot(held).txs.map(_.tx),
        Vector(LocalMonitor.wrapTx(Era.Conway, first.raw))
      )
      assertEquals(
        LocalMonitor.snapshot(moved).txs.map(_.tx),
        Vector(LocalMonitor.wrapTx(Era.Dijkstra, blockForm))
      )
      // a Conway transaction has no key an endorser block lists; brought into Dijkstra, it has
      assertEquals(held.leiosTxIndex, Map.empty)
      assertEquals(moved.leiosTxIndex.keySet, moved.entries.flatMap(_.leiosTx.map(_._1)).toSet)
      assertEquals(moved.leiosTxIndex.size, 1)
    }
  }

  test(
    "the forger's snapshot of the pool: a ranking block with the transaction, or an endorser block"
  ) {
    for
      s <- states
      tip = tipOf(39)
      env = envOf(s(40), tip)
      mempool <- Mempool.create[IO](
        Right(ledgerOf(s(40), tip)),
        tip.slot,
        env,
        None,
        MempoolEvents.none[IO]
      )
      handler = LocalSubmission.handler(mempool, ReferenceBuild.Leios)(f => IO(fail(s"fatal: $f")))
      // LocalTxSubmission takes it: `[7, #6.24(tx)]`
      answer <- handler(LocalMonitor.wrapTx(Era.Dijkstra, submitted))
      _ = assertEquals(answer, LocalTxSubmissionServer.Response.Accepted)
      slot = chain(40)._1.slot
      ticked = Hfc
        .tick(Globals(setup.globals, geometry), transition)(
          MirrorStep.nesOf(s(40)).getOrElse(fail("no ledger")),
          MirrorStep.afterVotingOf(s(40)),
          SlotNo.fromBigInt(slot).fold(e => fail(e.toString), identity)
        )
        .map(MirrorDijkstra.inDijkstra)
        .fold(e => fail(e.toString), _.getOrElse(fail("not in Dijkstra")))
      snapshots <- DijkstraSnapshots.ofPool[IO](mempool, None, IO.pure(env))
      snapshot <- snapshots
        .forSlot(
          ticked,
          Some(tip.hash),
          slot,
          setup.txClock.at(s(40), Era.Dijkstra, slot),
          unhurried
        )
    yield
      assertEquals(snapshot.withheld, Map.empty)
      assertEquals(snapshot.held.map(_.tx.id), Vector(inBlock.id))
      // the block form the forger writes is the one block 40 holds
      assertEquals(
        snapshot.held.map(h => EraDijkstraTx.forBlockInclusion(h.tx)),
        Vector(EraDijkstraTx.forBlockInclusion(inBlock))
      )
      assertEquals(snapshot.held.map(_.measure), Vector(TxMeasure(submitted.size + 4L, 0, 0, 0L)))
      val params = ledgerOf(s(40), tip).params
      val eb = Capacity.endorserBlockCapacity(params)
      val ranking = BlockBuilder.partition(snapshot, Capacity.dijkstraBlockUnit(params), eb)
      assertEquals(ranking.ranking.transactions.map(_.id), Vector(inBlock.id))
      assertEquals(ranking.endorsing(slot, VersionWord16.toVersionWord16(Version.lit(12))), None)
      // the body the forger builds of the snapshot is block 40's: its hash the header commits to
      val recorded = LeiosBlock.decode(chain(40)._2).fold(e => fail(e.message), identity)
      assertEquals(
        Blake2b.hash256.hash(
          xyz.kd5ujc.scarab.ledger.LeiosBlockBody(ranking.ranking.transactions, None, None).encode
        ),
        recorded.bodyHash
      )
      // a ranking block that takes nothing leaves it to the endorser block it announces
      val endorsing = BlockBuilder.partition(snapshot, TxMeasure.zero, eb)
      assertEquals(endorsing.ranking.transactions, Vector.empty)
      assertEquals(endorsing.endorsedTransactions.map(_.id), Vector(inBlock.id))
      assert(endorsing.endorsing(slot, VersionWord16.toVersionWord16(Version.lit(12))).isDefined)
  }

  /** Room and time for the whole pool. */
  private val unhurried: SnapshotFor.Limits =
    SnapshotFor.Limits(TxMeasure(Long.MaxValue, 0, 0, Long.MaxValue), EbMeasure.zero, 1.hour)

  /** The state of the chain at block 39 ticked to `slot`, Dijkstra's. */
  private def tickedAt(state: MirrorState, slot: BigInt): NewEpochState[Dijkstra] =
    Hfc
      .tick(Globals(setup.globals, geometry), transition)(
        MirrorStep.nesOf(state).getOrElse(fail("no ledger")),
        MirrorStep.afterVotingOf(state),
        SlotNo.fromBigInt(slot).fold(e => fail(e.toString), identity)
      )
      .map(MirrorDijkstra.inDijkstra)
      .fold(e => fail(e.toString), _.getOrElse(fail("not in Dijkstra")))

  test("SlotRange: a validity interval's slots, half open, and the intersection of two") {
    val window = SlotRange.validity(ValidityInterval(Some(5), Some(10)))
    assertEquals((4 to 11).filter(i => window.contains(i)).toVector, (5 to 9).toVector)
    assertEquals(SlotRange.validity(ValidityInterval(None, None)), SlotRange.any)
    assertEquals(window |+| SlotRange(7, None), SlotRange(7, Some(10)))
    assertEquals(window |+| SlotRange(0, Some(8)), SlotRange(5, Some(8)))
    assertEquals(window |+| SlotRange.any, window)
  }

  test(
    "the forger's snapshot at the pool's tip is reapplied at its slot: the one its own reads would make"
  ) {
    for
      s <- states
      tip = tipOf(39)
      env = envOf(s(40), tip)
      mempool <- Mempool.create[IO](
        Right(ledgerOf(s(40), tip)),
        tip.slot,
        env,
        None,
        MempoolEvents.none[IO],
        tipHash = Some(tip.hash)
      )
      _ <- mempool
        .submit(dijkstra(submitted), Source.Local)
        .map(_.fold(r => fail(r.rejection.message), identity))
      pool <- mempool.snapshot
      snapshots <- DijkstraSnapshots.ofPool[IO](mempool, None, IO.pure(env))
      // the slot after the tip, which the pool judged its transaction at, the next, and block 40's
      compared <- Vector(tip.slot + 1, tip.slot + 2, chain(40)._1.slot).traverse { slot =>
        val ticked = tickedAt(s(40), slot)
        val clock = setup.txClock.at(s(40), Era.Dijkstra, slot)
        (
          snapshots.forSlot(ticked, Some(tip.hash), slot, clock, unhurried),
          snapshots.forSlot(ticked, None, slot, clock, unhurried)
        ).mapN((cached, fresh) => (slot, cached, fresh))
      }
    yield
      val epoch = ledgerOf(s(40), tip).epoch
      val tx = pool.entries.map(_.held) match
        case Vector(Held.InDijkstra(admitted)) => admitted.read.tx
        case other                             => fail(s"not one Dijkstra transaction: $other")
      // the devnet's transaction has no sub-transaction: its range is its own interval
      val bodies = EraTxBody.dijkstra
      given BothLevels[TxLevel.Top] = BothLevels.Top
      assertEquals(bodies.subTransactions(tx.body).toVector, Vector.empty)
      val range = SlotRange.dijkstraTx(tx)
      assertEquals(range, SlotRange.validity(bodies.vldt(tx.body)))
      val epochSlots = SlotRange.epoch(env.geometry, epoch)
      compared.foreach { (slot, cached, fresh) =>
        assertEquals(cached, fresh, s"slot $slot")
        assertEquals(cached.held.map(_.tx.id), Vector(inBlock.id))
      }
      assert((range |+| epochSlots).contains(tip.slot + 2))
  }

  test(
    "TxSubmission2's Leios reader reads a Dijkstra transaction; LocalTxSubmission answers its refusal"
  ) {
    states.map { s =>
      val leios = RelayedTransactions.of(ReferenceBuild.Leios)
      val body = inBlock.body.raw
      assertEquals(leios.read(submitted, Era.Dijkstra), Right(body))
      assertEquals(leios.body(submitted, Era.Dijkstra), Right(body))
      val bodyMap = Cbor.decode(body).fold(e => fail(e.message), _.value)
      assertEquals(
        leios.read(submitted.drop(1), Era.Dijkstra),
        Left(
          ProtocolError.UndecodableTransaction(
            LedgerDecodeError.Expected(
              DecodeField.Transaction,
              LedgerDecodeError.Shape.Array,
              bodyMap
            )
          )
        )
      )
      assertEquals(
        leios.read(submitted ++ Bytes(Vector(0.toByte)), Era.Dijkstra),
        Left(ProtocolError.Codec(Cbor.Error.TrailingBytes))
      )
      // another era's body is read as the release builds read it
      assertEquals(
        leios.body(submitted, Era.Conway),
        relayed.body(submitted, Era.Conway)
      )
      // Dijkstra's refusal is answered with its reason, Dijkstra's `ApplyTxError` (#1597)
      val tip = tipOf(40)
      val refused = pool(ledgerOf(s(41), tip), tip)
        .add(dijkstra(submitted), envOf(s(41), tip), Source.Local)
        .fold(identity, _ => fail("admitted"))
      val failures = refused match
        case Rejection.DijkstraRefused(_, fs, _) => fs
        case other                               => fail(s"not refused by Dijkstra's rules: $other")
      assertEquals(
        LocalSubmission.response(Refused(refused, Some(Era.Dijkstra))),
        LocalTxSubmissionServer.Response.Rejected(
          DijkstraFailureCbor
            .applyTxError(failures)(using
              ContextErrorTags.of(ReferenceBuild.Leios)
            )
            .fold(e => fail(s"no encoding: $e"), identity)
        )
      )
    }
  }

  test("isIncorrectClaimedFlag: UTXOS's tag mismatch alone, whatever the flag it names") {
    val mismatch = DijkstraMempoolPredFailure.LedgerFailure[Dijkstra](
      DijkstraLedgerPredFailure.DijkstraUtxowFailure[Dijkstra](
        DijkstraUtxowPredFailure.UtxoFailure[Dijkstra](
          DijkstraUtxoPredFailure.UtxosFailure[Dijkstra](
            ConwayUtxosPredFailure.ValidationTagMismatch[Dijkstra](
              IsPhase2Valid.Phase2Invalid,
              TagMismatchDescription.PassedUnexpectedly
            )
          )
        )
      )
    )
    assert(DijkstraState.isIncorrectClaimedFlag(NonEmptyChain.one(mismatch)))
    assert(
      !DijkstraState.isIncorrectClaimedFlag(
        NonEmptyChain(mismatch, DijkstraMempoolPredFailure.AllInputsAreSpent[Dijkstra]())
      )
    )
  }

  test("the phase-two flag set: the id kept, the block form's last byte the flag") {
    val read = DijkstraRead.submitted(submitted).fold(e => fail(e.toString), identity)
    val invalid = read.withIsValid(IsPhase2Valid.Phase2Invalid)
    assertEquals(invalid.id, read.id)
    assertEquals(invalid.isValid, IsPhase2Valid.Phase2Invalid)
    val (valid, flipped) =
      (EraDijkstraTx.forBlockInclusion(read.tx), EraDijkstraTx.forBlockInclusion(invalid.tx))
    assertEquals(flipped.take(flipped.size - 1), valid.take(valid.size - 1))
    assertEquals(
      (valid.drop(valid.size - 1), flipped.drop(flipped.size - 1)),
      (hex("f5"), hex("f4"))
    )
    // the mempool form omits the flag
    assertEquals(invalid.raw, read.raw)
  }

/** Dijkstra's injection of UTXO's failures into MEMPOOL's, for the assertions. */
private object InjectMempoolFailureOf:
  def utxo(f: DijkstraUtxoPredFailure[Dijkstra]): DijkstraMempoolPredFailure[Dijkstra] =
    xyz.kd5ujc.scarab.ledger.era.rules.InjectMempoolFailure.dijkstraUtxo.injectFailure(f)
