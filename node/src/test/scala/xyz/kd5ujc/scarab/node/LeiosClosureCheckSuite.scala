// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node

import cats.effect.IO
import cats.mtl.{Handle, Raise}
import cats.data.{NonEmptyList, NonEmptySet}
import cats.syntax.all.*
import io.circe.parser
import java.nio.file.{Files, Path}
import scala.jdk.CollectionConverters.*
import xyz.kd5ujc.scarab.ledger.EraDefaultReaders.*
import xyz.kd5ujc.scarab.node.EraDefaultNode.*
import xyz.kd5ujc.scarab.codec.{Bytes, Value}
import xyz.kd5ujc.scarab.consensus.BlockRef
import xyz.kd5ujc.scarab.consensus.leios.{EbClosureVerdict, WhetherContinue}
import xyz.kd5ujc.scarab.consensus.state.{MirrorState, MirrorStep}
import xyz.kd5ujc.scarab.ledger.{Block, Header, NodeError, StorageError, TxEnv, WitnessCheck}
import xyz.kd5ujc.scarab.ledger.era.{EraTx, IsPhase2Valid, Tx, TxLevel}
import xyz.kd5ujc.scarab.ledger.era.dijkstra.{DijkstraContextError, DijkstraCorpus, DijkstraTx}
import xyz.kd5ujc.scarab.ledger.era.conway.ConwayContextError
import xyz.kd5ujc.scarab.ledger.era.{
  AlonzoContextError,
  BabbageContextError,
  CollectError,
  Mismatch,
  MultiAssetValue,
  Value as EraValue
}
import xyz.kd5ujc.scarab.ledger.era.Relation.RelEQ
import xyz.kd5ujc.scarab.ledger.era.rules.{
  ConwayUtxosPredFailure,
  DijkstraClosure,
  EbPredFailure,
  DijkstraLedgerPredFailure,
  DijkstraUtxoPredFailure,
  DijkstraUtxowPredFailure,
  ShelleyUtxow
}
import xyz.kd5ujc.scarab.ledger.state.{Dijkstra, NewEpochState, SlotNo}
import xyz.kd5ujc.scarab.node.mempool.{DijkstraPoolEnv, DijkstraRead, MempoolEnv, Rejection}
import xyz.kd5ujc.scarab.plutus.PlutusBackend
import xyz.kd5ujc.scarab.protocol.{EbHash, EbPoint, Era, LeiosTxHash, ReferenceBuild}
import xyz.kd5ujc.scarab.protocol.LeiosWord.Word64
import xyz.kd5ujc.scarab.storage.MemoryUtxoStore
import xyz.kd5ujc.scarab.ledger.{EpochGeometry, TestGeometry, Utxo}
import xyz.kd5ujc.scarab.ledger.era.{
  BothLevels,
  ConwayEraAccounts,
  CostModels,
  EraCertState,
  EraPParams,
  EraStake,
  EraTxBody,
  GovAction,
  GovRelation,
  Identity,
  PParams,
  Proposals,
  StoredTxOut,
  UTxO
}
import xyz.kd5ujc.scarab.ledger.rules.Convert
import xyz.kd5ujc.scarab.ledger.state.{
  Accounts,
  Build,
  Coin,
  CompactCoin,
  DState,
  EpochNo,
  UtxoTables
}
import xyz.kd5ujc.scarab.node.mempool.DijkstraState
import xyz.kd5ujc.scarab.plutus.PlutusLanguage

/** The closure check a voter runs before it votes (`validateEbClosure`, ouroboros-consensus
  * 2416493b `LeiosVoting.hs:446-565`), on the devnet's recorded Dijkstra transaction
  * (`fixtures/dijkstra-devnet-w49`, the transaction of its block 40) as an endorser block's closure
  * on the state before that block, its tip the announcing block: it applies, ticked to the tip's
  * own slot; a closure that spends its inputs twice, an altered transaction and a transaction whose
  * validity flag its scripts contradict (`Intervene`) are refused with the ledger's refusal, as the
  * reference's `EbClosureInvalid`; a missing or undecodable closure is no verdict
  * (`EbClosureUnreadable`).
  */
class LeiosClosureCheckSuite extends xyz.kd5ujc.scarab.network.FailsOnUncaught:
  private given ReferenceBuild = ReferenceBuild.Leios
  private given xyz.kd5ujc.scarab.ledger.ByteStrings =
    xyz.kd5ujc.scarab.ledger.ByteStrings.forBuild(
      xyz.kd5ujc.scarab.ledger.DecoderVersion.Dijkstra,
      ReferenceBuild.Leios
    )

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

  private lazy val chain: Vector[(Header, Bytes)] =
    Files
      .readAllLines(devnet.resolve("blocks.tsv"))
      .asScala
      .toVector
      .drop(1)
      .filter(_.nonEmpty)
      .map(_.split('\t'))
      .take(40)
      .map { r =>
        val raw = hex(r(4))
        Block.decode(raw, geometry.byron.epochSlots).fold(e => fail(e.message), _.header) -> raw
      }

  /** The state before block 40: block 39 its tip, the announcing block here. */
  private lazy val announcing: IO[MirrorState] =
    val rules = new MirrorRules[IO](
      setup.praos,
      setup.globals,
      setup.byronRules,
      setup.handOver,
      setup.byronHistory,
      PlutusBackend.default
    )
    chain.foldLeftM(setup.mirrorStart) { case (state, (header, raw)) =>
      Handle
        .allow[NodeError](rules(state, header, raw))
        .rescue(e => IO(fail(s"block ${header.blockNo}: ${e.message}")))
    }

  private def tip: BlockRef =
    val h = chain.last._1
    BlockRef(h.slot, h.hash, h.blockNo)

  private def nesOf(state: MirrorState): NewEpochState[Dijkstra] =
    MirrorStep
      .nesOf(state)
      .flatMap(MirrorDijkstra.inDijkstra)
      .getOrElse(fail("not in Dijkstra"))

  /** The announcement of the endorser block whose closure is `closure`: its references' hash and
    * size, as an announcing header names them.
    */
  private def announcementOf(
      closure: Vector[(LeiosTxHash, Bytes)]
  ): xyz.kd5ujc.scarab.ledger.EbAnnouncement =
    val references = EbReferencesOf(closure)
    xyz.kd5ujc.scarab.ledger.EbAnnouncement(
      EbHash.fromBytes(xyz.kd5ujc.scarab.crypto.Blake2b.hash256.hash(references)),
      references.size.toLong
    )

  /** `nes` with the last announcement the announcing block, the tip, made of the endorser block of
    * `closure`, unapplied, as BBODY records one (cardano-ledger 2db03976 `Bbody.hs:490-502`): the
    * state a voter's closure check starts from, whose announcement the rebuilder's first checks
    * read (`mkInitEbReBuilderStateDijkstra`, cardano-ledger 8261c3ff `ReBuilder.hs:231-270`).
    */
  private def announced(
      nes: NewEpochState[Dijkstra],
      closure: Vector[(LeiosTxHash, Bytes)]
  ): NewEpochState[Dijkstra] =
    NewEpochState
      .es[Dijkstra]
      .andThen(xyz.kd5ujc.scarab.ledger.state.EpochState.ls[Dijkstra])
      .andThen(xyz.kd5ujc.scarab.ledger.state.LedgerState.lastEbAnnouncement[Dijkstra])
      .replace(
        Some(
          xyz.kd5ujc.scarab.ledger.state.EbAnnouncement(
            announcementOf(closure),
            SlotNo.fromUnsigned(tip.slot.toLong),
            xyz.kd5ujc.scarab.ledger.state.Hash32
              .fromBytes(tip.hash)
              .fold(e => fail(e.toString), identity),
            isApplied = false
          )
        )
      )(nes)

  /** A closure of the transactions `txs` as an endorser block holds them, each under its own hash,
    * the Blake2b-256 of its bytes, which the rebuilder checks each reference against
    * (`validateClaimedSizeAndHash`: `hashAnnotated tx` against the claimed hash,
    * `ReBuilder.hs:381-387`, cardano-ledger 8261c3ff; [[LeiosClosureCheck.snoc]]).
    */
  private def closureOf(txs: Bytes*): Vector[(LeiosTxHash, Bytes)] =
    txs.toVector.map(b => xyz.kd5ujc.scarab.storage.LeiosEb.hashTx(b) -> b)

  /** The endorser block's point: the announcing block's slot (`announcementLeiosPoint`) and the
    * hash `closure` 's announcement names.
    */
  private def pointOf(closure: Vector[(LeiosTxHash, Bytes)]): EbPoint =
    EbPoint(Word64.fromUnsigned(tip.slot.toLong), announcementOf(closure).hash)

  private def envOf(state: MirrorState): DijkstraPoolEnv =
    DijkstraPoolEnv
      .of(
        MempoolEnv(
          setup.globals,
          geometry,
          PlutusBackend.default.evaluator,
          PlutusBackend.default.decoder
        ),
        tip.slot
      )
      .copy(clock = setup.txClock.at(state, Era.Dijkstra, tip.slot))

  /** The wallet's submitted transaction (`[body, wits, aux / null]`). */
  private lazy val submitted: Bytes =
    val json = parser.parse(Files.readString(devnet.resolve("transaction.json")))
    hex(json.flatMap(_.hcursor.get[String]("cborHex")).fold(e => fail(e.getMessage), identity))

  /** The transaction as an endorser block holds it, `[body, wits, aux / null, valid]`
    * (`decodeDijkstraTopTxInBlock`, the flag last), with the validity flag `valid`.
    */
  private def inBlock(valid: Boolean): Bytes =
    DijkstraCorpus.node(submitted).value match
      case Value.Arr(items) if items.sizeIs == 3 =>
        val parts = items.map(_.original)
        Bytes.fromArray(Array(0x84.toByte)) ++ parts(0) ++ parts(1) ++ parts(2) ++
          Bytes.fromArray(Array((if valid then 0xf5 else 0xf4).toByte))
      case other => fail(s"not a transaction: $other")

  private lazy val tx: Tx[TxLevel.Top, Dijkstra] =
    DijkstraRead.submitted(submitted).fold(e => fail(e.toString), _.tx)

  private def entry(t: Tx[TxLevel.Top, Dijkstra]): (LeiosTxHash, Tx[TxLevel.Top, Dijkstra]) =
    LeiosTxHash.fromBytes(t.id) -> t

  private def checked(
      closure: Vector[Tx[TxLevel.Top, Dijkstra]]
  ): IO[EbClosureVerdict[Rejection | EbRefusal, Nothing]] =
    announcing.map { s =>
      val at = SlotNo.fromBigInt(tip.slot).fold(e => fail(e.toString), identity)
      val state =
        LeiosClosureCheck.ticked(envOf(s).rules, nesOf(s), at).fold(e => fail(e.toString), identity)
      LeiosClosureCheck.applyClosure(closure.map(entry), state, envOf(s))
    }

  /** UTXO's failure of inputs the UTxO set does not hold, under LEDGER's UTXOW. */
  private def spendsMissing(failure: DijkstraLedgerPredFailure[Dijkstra]): Boolean = failure match
    case DijkstraLedgerPredFailure.DijkstraUtxowFailure(
          DijkstraUtxowPredFailure.UtxoFailure(DijkstraUtxoPredFailure.BadInputsUTxO(_))
        ) =>
      true
    case _ => false

  /** LEDGER's refusal of a closure's transaction: its position and the failures in order. */
  private def refused(verdict: EbClosureVerdict[Rejection | EbRefusal, ?]) = verdict match
    case EbClosureVerdict.Invalid(EbRefusal.TxInvalid(index, failures)) =>
      (index, failures.toChain.toVector)
    case other => fail(s"not a refusal of the rules: $other")

  test(
    "a closure of a transaction that applies is valid on the announcing state ticked to its slot"
  ) {
    checked(Vector(tx)).map(v => assertEquals(v, EbClosureVerdict.Valid(0, 1)))
  }

  test("a closure that spends its inputs twice is refused at its second transaction") {
    checked(Vector(tx, tx)).map { v =>
      val (index, failures) = refused(v)
      assertEquals(index, 1)
      assert(failures.exists(spendsMissing), s"$failures")
    }
  }

  test("an altered transaction is refused by the ledger, the closure with it") {
    // the fee one lovelace more: the body's hash and its balance change, the witness does not
    val fee = hex("021a0002990d")
    val at = submitted.value.indexOfSlice(fee.value)
    assert(at > 0, "the fee field")
    val altered = DijkstraRead
      .submitted(submitted.take(at) ++ hex("021a0002990e") ++ submitted.drop(at + fee.size))
      .fold(e => fail(e.toString), _.tx)
    checked(Vector(altered)).map { v =>
      val (index, failures) = refused(v)
      assertEquals(index, 0)
      assert(
        failures.exists {
          case DijkstraLedgerPredFailure.DijkstraUtxowFailure(
                DijkstraUtxowPredFailure.InvalidWitnessesUTXOW(_)
              ) =>
            true
          case _ => false
        },
        s"$failures"
      )
    }
  }

  test("Intervene: a flag the scripts contradict is refused, not applied as collateral-only") {
    // the transaction runs no script, so a declared invalid flag mismatches its evaluation
    val flipped = DijkstraTx.withIsValid(tx, IsPhase2Valid.Phase2Invalid)
    checked(Vector(flipped)).map { v =>
      val (_, failures) = refused(v)
      assert(
        failures.exists {
          case DijkstraLedgerPredFailure.DijkstraUtxowFailure(
                DijkstraUtxowPredFailure.UtxoFailure(
                  DijkstraUtxoPredFailure.UtxosFailure(
                    ConwayUtxosPredFailure.ValidationTagMismatch(_, _)
                  )
                )
              ) =>
            true
          case _ => false
        },
        s"$failures"
      )
    }
  }

  test("the closure is decoded as an endorser block holds it, and applied") {
    val stored = closureOf(inBlock(valid = true))
    val garbled = closureOf(hex("8200"))
    assertEquals(DijkstraClosure.deserializeTxForLeios(stored.head._2).map(_.id), Right(tx.id))
    announcing.flatMap { s =>
      val at = SlotNo.fromBigInt(tip.slot).fold(e => fail(e.toString), identity)
      def stateOf(nes: NewEpochState[Dijkstra]) =
        LeiosClosureCheck.ticked(envOf(s).rules, nes, at).fold(e => fail(e.toString), identity)
      // the endorser block of `closure`, checked on the state that announced it or, `announced`
      // off, on one that announced none
      def lookup(closure: Vector[(LeiosTxHash, Bytes)], announcedIt: Boolean = true) =
        val p = pointOf(closure)
        val from = stateOf(if announcedIt then announced(nesOf(s), closure) else nesOf(s))
        LeiosTxCache
          .create[IO]
          .flatMap(cache =>
            LeiosClosureCheck.validateEbClosure[IO](
              EbReferencesOf(closure),
              closure,
              None,
              cache,
              (_: Vector[WitnessCheck]) => IO.unit,
              p,
              from,
              envOf(s),
              _ => IO.pure(WhetherContinue.ContinueValidating)
            )
          )
      val p = pointOf(stored)
      (
        lookup(stored),
        lookup(garbled),
        lookup(stored, announcedIt = false)
      ).tupled.map { (valid, undecodable, unannounced) =>
        assertEquals(valid, EbClosureVerdict.Valid(0, 1))
        undecodable match
          case EbClosureVerdict.Invalid(EbRefusal.UndecodableTx(txh, _)) =>
            assertEquals(txh, garbled.head._1)
          case other => fail(s"not undecodable: $other")
        // a state that announced no endorser block: the rebuilder's first check refuses it
        // (`EbReBuilderInitNoAnnouncement`, `ReBuilder.hs:242-244`, cardano-ledger 8261c3ff)
        assertEquals(
          unannounced,
          EbClosureVerdict.Invalid(
            EbRefusal.Announcement(EbPredFailure.EbWasNotAnnouncedInEB(p.hash))
          )
        )
      }
    }
  }

  test(
    "the checks warmed for a batch are its own and its sub-transactions', as SUBUTXOW asks them"
  ) {
    val batches = DijkstraCorpus.chainContextCases
      .map(c =>
        DijkstraTx
          .inBlock(DijkstraCorpus.node(DijkstraCorpus.hex(DijkstraCorpus.str(c, "bytes"))))
          .fold(e => fail(e.toString), identity)
      )
      .filter(tx => EraTxBody.dijkstra.subTransactions(tx.body).toVector.nonEmpty)
    assert(batches.nonEmpty, "the recorded chain holds batches")
    val subs = batches.flatMap(tx => EraTxBody.dijkstra.subTransactions(tx.body).toVector)
    val subWitnesses = subs
      .map(sub =>
        ShelleyUtxow.verifiedWitsAsked[Dijkstra, TxLevel.Sub](sub)(using
          EraTx.dijkstra,
          BothLevels.Sub
        )
      )
      .map(_.size)
      .sum
    assert(subWitnesses > 0, "the batches' sub-transactions carry key witnesses")
    VerificationCache.resource[IO](xyz.kd5ujc.scarab.protocol.StateLayout.Leios, 2).use {
      witnesses =>
        batches.traverse_(tx => witnesses.warmWitnesses[IO](LeiosClosureCheck.witnessChecks(tx))) *>
          IO {
            val judged = subs.map(sub =>
              ShelleyUtxow.validateVerifiedWits[Dijkstra, TxLevel.Sub](sub, witnesses)(using
                EraTx.dijkstra,
                BothLevels.Sub
              )
            )
            assert(judged.forall(_.isRight), s"$judged")
            // every sub-transaction witness SUBUTXOW asked for was warmed, none computed in place
            assertEquals(
              (witnesses.witnessStats.hits.sum, witnesses.witnessStats.misses.sum),
              (subWitnesses.toLong, 0L)
            )
          }
    }
  }

  test("the outputs a closure spends are read from the store when the state does not hold them") {
    val stored = closureOf(inBlock(valid = true))
    val p = pointOf(stored)
    announcing.flatMap { s =>
      val at = SlotNo.fromBigInt(tip.slot).fold(e => fail(e.toString), identity)
      val state = LeiosClosureCheck
        .ticked(envOf(s).rules, announced(nesOf(s), stored), at)
        .fold(e => fail(e.toString), identity)
      val inputs = MirrorDijkstra.inputs(Vector(tx))
      val held = state.utxo
      val spent = inputs.iterator.flatMap(i => held.get(i).map(i -> _)).toMap
      assert(spent.nonEmpty, "the transaction's inputs are in the state")
      // the state without the spent outputs, which only the store holds; an absent key is no entry
      val stripped = held.copy(diff = held.diff -- inputs, resident = held.resident -- inputs)
      for
        store <- MemoryUtxoStore[IO]
        _ <- store.write(spent.view.mapValues(Some(_)).toMap, 0L)
        cache <- LeiosTxCache.create[IO]
        withStore <- LeiosClosureCheck.validateEbClosure[IO](
          EbReferencesOf(stored),
          stored,
          Some(store),
          cache,
          (_: Vector[WitnessCheck]) => IO.unit,
          p,
          state.withUtxo(stripped),
          envOf(s),
          _ => IO.pure(WhetherContinue.ContinueValidating)
        )
        fresh <- LeiosTxCache.create[IO]
        without <- LeiosClosureCheck.validateEbClosure[IO](
          EbReferencesOf(stored),
          stored,
          None,
          fresh,
          (_: Vector[WitnessCheck]) => IO.unit,
          p,
          state.withUtxo(stripped),
          envOf(s),
          _ => IO.pure(WhetherContinue.ContinueValidating)
        )
      yield
        assertEquals(withStore, EbClosureVerdict.Valid(0, 1))
        // without the store the state holds none of them: LEDGER's refusal of the missing inputs
        val (index, failures) = refused(without)
        assertEquals(index, 0)
        assert(failures.exists(spendsMissing), s"$failures")
    }
  }

  test("an output on the chain of a transaction the endorser block holds is not there to spend") {
    // the recorded transaction, on the chain already, behind one that spends its output
    announcing.flatMap { s =>
      val input = MirrorDijkstra.inputs(Vector(tx)).head
      val produced = input.copy(id = tx.id)
      val spending =
        hex(inBlock(valid = true).hex.replace(input.id.hex, tx.id.hex))
      val stored = closureOf(spending, inBlock(valid = true))
      val at = SlotNo.fromBigInt(tip.slot).fold(e => fail(e.toString), identity)
      val state = LeiosClosureCheck
        .ticked(envOf(s).rules, announced(nesOf(s), stored), at)
        .fold(e => fail(e.toString), identity)
      val output = state.utxo.get(input).getOrElse(fail("the input is in the state"))
      def verdict(held: Utxo, store: Option[MemoryUtxoStore[IO]]) =
        LeiosTxCache
          .create[IO]
          .flatMap(cache =>
            LeiosClosureCheck.validateEbClosure[IO](
              EbReferencesOf(stored),
              stored,
              store,
              cache,
              (_: Vector[WitnessCheck]) => IO.unit,
              pointOf(stored),
              state.withUtxo(held),
              envOf(s),
              _ => IO.pure(WhetherContinue.ContinueValidating)
            )
          )
      for
        store <- MemoryUtxoStore[IO]
        _ <- store.write(Map(produced -> Some(output)), 0L)
        inStore <- verdict(state.utxo, Some(store))
        inState <- verdict(state.utxo.updated(produced, output), None)
      yield Vector(inStore, inState).foreach { v =>
        val (index, failures) = refused(v)
        assertEquals(index, 0)
        assert(failures.exists(spendsMissing), s"$failures")
      }
    }
  }

  // ---- the walk that is told whether to go on (`go`, ouroboros-consensus ee9649b0
  // `ouroboros-consensus-cardano/src/shelley/Ouroboros/Consensus/Shelley/Leios.hs:273-294`) ------

  /** The walk over `items`, summing them and refusing a negative one with its index, told to stop
    * after the `stopAt` th item it took: how many it told of, and how it ended.
    */
  private def walked(items: Vector[Int], stopAt: Int): (Int, LeiosClosureCheck.Walked[Int, Int]) =
    type S[A] = cats.data.State[Int, A]
    val taken: S[WhetherContinue] = cats.data.State(before =>
      (
        before + 1,
        if before + 1 < stopAt then WhetherContinue.ContinueValidating
        else WhetherContinue.StopValidating
      )
    )
    LeiosClosureCheck
      .walk[S, Int, Int, Int](items, 0)((_, _) => taken)((sum, x, i) =>
        cats.data.State.pure(Either.cond(x >= 0, sum + x, i))
      )
      .run(0)
      .value

  test(
    "the walk tells of each transaction it took, the last too, and stops after it where it is told"
  ) {
    import LeiosClosureCheck.Walked
    assertEquals(walked(Vector(1, 2, 3), Int.MaxValue), (3, Walked.Through(6)))
    // the item told of is among those it stopped with
    assertEquals(walked(Vector(1, 2, 3), 1), (1, Walked.Stopped(1)))
    assertEquals(walked(Vector(1, 2, 3), 2), (2, Walked.Stopped(3)))
    // stopped after the last it is stopped, not through
    assertEquals(walked(Vector(1, 2, 3), 3), (3, Walked.Stopped(6)))
    // a refused one is not told of, whatever the answer would be
    assertEquals(walked(Vector(1, -1, 3), Int.MaxValue), (1, Walked.Refused(1)))
    assertEquals(walked(Vector(-1), 1), (0, Walked.Refused(0)))
    assertEquals(walked(Vector.empty, 0), (0, Walked.Through(0)))
  }

  test("the walk over a long closure runs on a small stack") {
    xyz.kd5ujc.scarab.ledger.PreprodDeepTx.onSmallStack {
      assertEquals(
        walked(Vector.fill(200000)(1), Int.MaxValue),
        (200000, LeiosClosureCheck.Walked.Through(200000))
      )
    }
  }

  test("an empty closure is valid, as `goValidate` 's `[]` is") {
    checked(Vector.empty).map(v => assertEquals(v, EbClosureVerdict.Valid(0, 0)))
  }

  // ---- the testnet's parameter change in a closure -----------------------------------------------

  /** The testnet's endorser-block transaction `e57ccb64…` of block 69322
    * (`fixtures/reference/leios-testnet-chain-contexts`, recorded with the outputs it spends): a
    * parameter change of keys 47 and 48, whose parent is the testnet's first parameter change.
    */
  private lazy val proposalCase: io.circe.Json =
    DijkstraCorpus.chainContextCases
      .find(c => DijkstraCorpus.str(c, "name").startsWith("e57ccb64"))
      .getOrElse(fail("no e57ccb64 in the chain contexts"))

  private lazy val chainFixture: io.circe.Json =
    DijkstraCorpus.json("fixtures/reference/leios-testnet-chain-contexts/cases.json")

  private def field[A: io.circe.Decoder](j: io.circe.Json, name: String): A =
    j.hcursor.get[A](name).fold(e => fail(e.message), identity)

  private lazy val proposalTx: Tx[TxLevel.Top, Dijkstra] =
    DijkstraTx
      .inBlock(DijkstraCorpus.node(DijkstraCorpus.hex(DijkstraCorpus.str(proposalCase, "bytes"))))
      .fold(e => fail(e.toString), identity)

  /** The testnet's parameters of its genesis, with the cost models it ran (the fixture's), as the
    * ledger's own chain suite reads them (`DijkstraLedgerSuite`).
    */
  private lazy val testnetStored: xyz.kd5ujc.scarab.ledger.ProtocolParams =
    def genesis(era: String) =
      DijkstraCorpus.json(s"fixtures/leios/testnet/config/$era-genesis.json")
    xyz.kd5ujc.scarab.ledger.dijkstra.DijkstraFixture.genesis.upgrade(
      xyz.kd5ujc.scarab.ledger.ProtocolParams
        .fromGenesis(genesis("shelley"), genesis("alonzo"), Some(genesis("conway")))
        .fold(e => fail(e.toString), identity)
    )

  private lazy val testnetPp: PParams[Dijkstra] =
    val languages = PlutusLanguage.values.map(l => s"Plutus$l" -> l).toMap
    val models = field[Map[String, Vector[BigInt]]](chainFixture, "costModels")
      .map((name, values) => languages.getOrElse(name, fail(name)).id -> values)
    PParams
      .lensHKD[Dijkstra]
      .andThen(EraPParams.dijkstra.hkdCostModelsL[Identity])
      .replace(CostModels.from(models).fold(e => fail(e.toString), identity))(
        DijkstraCorpus.era(testnetStored)
      )

  private lazy val testnetGeometry: EpochGeometry =
    EpochGeometry
      .checked(
        java.time.Instant.parse(DijkstraCorpus.str(chainFixture, "systemStart")),
        (field[BigInt](chainFixture, "slotLength") * 1000).toLong,
        TestGeometry.slots(field[BigInt](chainFixture, "epochSize").toLong),
        TestGeometry.k(2),
        TestGeometry.f("0.5")
      )
      .fold(e => fail(e.message), identity)

  private lazy val proposalSlot: BigInt = field[BigInt](proposalCase, "slot")

  private lazy val proposalEnv: DijkstraPoolEnv =
    DijkstraPoolEnv.of(
      MempoolEnv(
        setup.globals,
        testnetGeometry,
        PlutusBackend.default.evaluator,
        PlutusBackend.default.decoder
      ),
      proposalSlot
    )

  /** The least state the transaction needs, as the chain suite seeds it: the testnet's genesis
    * state with its parameters, its constitution (whose guardrails script the proposal names), the
    * proposals rooted at the proposal's parent, as when that change was enacted, the proposal's
    * return account registered with 2 ada, and the recorded outputs.
    */
  private lazy val proposalState: DijkstraState =
    val bodies = EraTxBody.dijkstra
    val procedures = bodies.proposalProcedures[TxLevel.Top](proposalTx.body)(using BothLevels.Top)
    val parent = procedures.toVector.flatMap(_.pProcGovAction match
      case GovAction.ParameterChange(parent, _, _) => parent
      case _                                       => None)
    val returns = procedures.toVector.map(p =>
      Convert.accountAddress(p.pProcReturnAddr).fold(e => fail(e.toString), _.id.credential)
    )
    val outputs = field[Vector[(String, String)]](proposalCase, "utxo").map { (i, o) =>
      val in = xyz.kd5ujc.scarab.ledger.dijkstra.DijkstraTxIn
        .decode(DijkstraCorpus.node(DijkstraCorpus.hex(i)))
        .fold(e => fail(e.toString), DijkstraCorpus.txIn)
      in -> xyz.kd5ujc.scarab.ledger.era.dijkstra.DijkstraTxOut
        .decode(DijkstraCorpus.node(DijkstraCorpus.hex(o)))
        .fold(e => fail(e.toString), identity)
    }
    val nes = Build.dijkstra(EpochNo.fromUnsigned(0L), testnetStored)
    val ls = nes.es.ls
    val c = EraCertState.dijkstra
    given ConwayEraAccounts[Dijkstra] = c.accountsOf
    val accountsL = c.certDStateL.andThen(DState.accounts[Accounts[Dijkstra]])
    val deposit = CompactCoin.fromCoin(Coin(2000000)).fold(e => fail(e.toString), identity)
    val cert = returns.foldLeft(ls.cert)((st, cred) =>
      accountsL
        .modify(ConwayEraAccounts.registerConwayAccount[Dijkstra](cred, deposit, None, _))(st)
    )
    val utxo = UTxO[Dijkstra](outputs.toMap)
    val conway = DijkstraCorpus
      .json("fixtures/leios/testnet/config/conway-genesis.json")
      .hcursor
      .downField("constitution")
    val constitution = xyz.kd5ujc.scarab.ledger.Constitution(
      ls.utxo.gov.cgsConstitution.anchor,
      Some(DijkstraCorpus.hex(conway.get[String]("script").fold(e => fail(e.message), identity)))
    )
    val seeded = ls.copy[Dijkstra](
      cert = cert,
      utxo = ls.utxo.copy[Dijkstra](
        utxo = UtxoTables(
          Utxo(outputs.map((i, o) => i -> StoredTxOut.dijkstra.toStored(o)).toMap)
        ),
        instantStake = EraStake.dijkstra
          .addInstantStake(utxo, ls.utxo.instantStake)
          .fold(e => fail(e.toString), identity),
        gov = ls.utxo.gov.copy(
          cgsCurPParams = testnetPp,
          cgsConstitution = constitution,
          cgsProposals =
            Proposals.empty[Dijkstra](GovRelation[Option](parent.headOption, None, None, None))
        )
      )
    )
    DijkstraState.of(nes.copy[Dijkstra](es = nes.es.copy[Dijkstra](ls = seeded)))

  private def heldProposal(state: DijkstraState): Boolean =
    Proposals
      .proposalsActionsMap(state.ls.utxo.gov.cgsProposals)
      .keys
      .exists(_.txId == proposalTx.id)

  test("a closure with the testnet's parameter change of keys 47 and 48 is valid") {
    assert(!heldProposal(proposalState), "the proposal is not held before")
    assertEquals(
      LeiosClosureCheck.applyClosure(Vector(entry(proposalTx)), proposalState, proposalEnv),
      EbClosureVerdict.Valid(0, 1)
    )
  }

  test("the state the closure's next transaction meets holds the accepted proposal") {
    // the closure is folded over this step: each transaction applies to the state the one before
    // it left, its governance state's proposals included (`goValidate`, `LeiosVoting.hs:504-542` at ouroboros-consensus 2416493b)
    val after = proposalState
      .rebuild(proposalTx, proposalEnv, TxEnv.Validation.All)
      .fold(r => fail(r.message), _.fold(fs => fail(s"$fs"), identity))
    assert(heldProposal(after), "the proposal is held after")
    // and a second application on it is LEDGER's refusal at its position, as the re-builder runs
    // LEDGER with no MEMPOOL check of spent inputs first (`snocTxEbReBuilderDijkstra`,
    // `ReBuilder.hs:314-315, 357-359`, cardano-ledger cf400247): its spent input missing from the
    // UTxO set before it and from the set after the sub-transactions, its value not conserved,
    // in full and in the legacy mode, and its scripts' context missing that input
    // (`dijkstraUtxoTransition`, `Dijkstra/Rules/Utxo.hs:350-354, 367-388`), no governance failure
    val spent = EraTxBody.dijkstra
      .inputs[TxLevel.Top](proposalTx.body)(using BothLevels.Top)
      .toVector
    val in = spent match
      case Vector(only) => only
      case other        => fail(s"not one input: $other")
    def utxo(f: DijkstraUtxoPredFailure[Dijkstra]): DijkstraLedgerPredFailure[Dijkstra] =
      DijkstraLedgerPredFailure.DijkstraUtxowFailure(DijkstraUtxowPredFailure.UtxoFailure(f))
    val unbalanced: Mismatch[RelEQ, EraValue[Dijkstra]] =
      Mismatch(MultiAssetValue.ofAda(0), MultiAssetValue.ofAda(43499999459142L))
    given cats.Order[xyz.kd5ujc.scarab.ledger.TxIn] = cats.Order.fromOrdering
    val missing = utxo(DijkstraUtxoPredFailure.BadInputsUTxO(NonEmptySet.one(in)))
    assertEquals(
      refused(
        LeiosClosureCheck
          .applyClosure(Vector(entry(proposalTx), entry(proposalTx)), proposalState, proposalEnv)
      ),
      (
        1,
        Vector(
          missing,
          missing,
          utxo(DijkstraUtxoPredFailure.ValueNotConservedUTxO(unbalanced)),
          utxo(DijkstraUtxoPredFailure.ValueNotConservedInLegacyMode(unbalanced)),
          utxo(
            DijkstraUtxoPredFailure.UtxosFailure(
              ConwayUtxosPredFailure.CollectErrors(
                NonEmptyList.one(
                  CollectError.BadTranslation[Dijkstra](
                    DijkstraContextError.ConwayContextError(
                      ConwayContextError.BabbageContextError(
                        BabbageContextError.AlonzoContextError(
                          AlonzoContextError.TranslationLogicMissingInput(in)
                        )
                      )
                    )
                  )
                )
              )
            )
          )
        )
      )
    )
  }

  test("the size and the re-build read once are the two read apart (#1380, REF-6)") {
    // the read-once Optimisation against the path it stands beside, `batchRefScriptsSize` and
    // `rebuild`, each reading the outputs: a transaction LEDGER accepts, and the same transaction
    // on the state it left, which LEDGER refuses
    def apart(state: DijkstraState, validation: TxEnv.Validation) =
      (
        state.batchRefScriptsSize(proposalTx),
        state.rebuild(proposalTx, proposalEnv, validation)
      ).tupled
    val once = proposalState.rebuildSized(proposalTx, proposalEnv, TxEnv.Validation.All)
    assertEquals(once, apart(proposalState, TxEnv.Validation.All))
    val after = once.fold(r => fail(r.message), _._2.fold(fs => fail(s"$fs"), identity))
    val again = after.rebuildSized(proposalTx, proposalEnv, TxEnv.Validation.NonStatic)
    assert(again.exists(_._2.isLeft), "the second application is refused")
    assertEquals(again, apart(after, TxEnv.Validation.NonStatic))
  }

  test(
    "cached transaction checks its reference before LEDGER reapplication, uncached checks after (ReBuilder.hs:309-330, cardano-ledger 8261c3ff)"
  ) {
    val after = proposalState
      .rebuild(proposalTx, proposalEnv, TxEnv.Validation.All)
      .fold(r => fail(r.message), _.fold(fs => fail(s"$fs"), identity))
    val txHash = DijkstraTx.hashAnnotated(proposalTx)
    val actualSize = DijkstraTx.originalBytesSize32(proposalTx).value.toLong
    val wrongSize = actualSize + 1L
    val roomy = LeiosClosureCheck.EbLimits(
      1L << 20,
      1L << 20,
      xyz.kd5ujc.scarab.plutus.ExUnits(BigInt(1) << 40, BigInt(1) << 40),
      1L << 20
    )
    val rebuild = LeiosClosureCheck.Rebuild(
      Vector(
        txHash -> xyz.kd5ujc.scarab.ledger.Unsigned
          .wrapping[xyz.kd5ujc.scarab.ledger.Unsigned.Width.W32](BigInt(wrongSize))
      ),
      roomy
    )
    val reapplied = LeiosClosureCheck.goValidate(
      Vector((txHash, proposalTx, LeiosClosureCheck.Step.Reapply)),
      after,
      proposalEnv,
      Some(rebuild)
    )
    assertEquals(
      reapplied.verdict,
      EbClosureVerdict.Invalid(EbRefusal.TxSizeMismatch(0, Mismatch(actualSize, wrongSize)))
    )
    val applied = LeiosClosureCheck.goValidate(
      Vector((txHash, proposalTx, LeiosClosureCheck.Step.Apply)),
      after,
      proposalEnv,
      Some(rebuild)
    )
    val (index, failures) = refused(applied.verdict)
    assertEquals(index, 0)
    assert(failures.exists(spendsMissing), s"$failures")
  }

  test("the size and the re-build read once are the two read apart on reference scripts (#1380)") {
    // the same comparison on each testnet transaction of the chain contexts whose spent or read
    // outputs carry a reference script, on the testnet's genesis state holding the outputs it
    // read: the size counts those scripts, and LEDGER's verdict, whatever it is, is the same
    val withScripts = DijkstraCorpus.chainContextCases.filter(c =>
      field[Vector[(String, String)]](c, "utxo").exists((_, o) =>
        xyz.kd5ujc.scarab.ledger.era.dijkstra.DijkstraTxOut
          .decode(DijkstraCorpus.node(DijkstraCorpus.hex(o)))
          .fold(e => fail(e.toString), _.rep.scriptRef.nonEmpty)
      )
    )
    assert(withScripts.nonEmpty, "the chain contexts hold transactions reading reference scripts")
    val sizes = withScripts.map { c =>
      val tx = DijkstraTx
        .inBlock(DijkstraCorpus.node(DijkstraCorpus.hex(DijkstraCorpus.str(c, "bytes"))))
        .fold(e => fail(e.toString), identity)
      val outputs = field[Vector[(String, String)]](c, "utxo").map { (i, o) =>
        xyz.kd5ujc.scarab.ledger.dijkstra.DijkstraTxIn
          .decode(DijkstraCorpus.node(DijkstraCorpus.hex(i)))
          .fold(e => fail(e.toString), DijkstraCorpus.txIn) ->
          StoredTxOut.dijkstra.toStored(
            xyz.kd5ujc.scarab.ledger.era.dijkstra.DijkstraTxOut
              .decode(DijkstraCorpus.node(DijkstraCorpus.hex(o)))
              .fold(e => fail(e.toString), identity)
          )
      }
      val nes = Build.dijkstra(EpochNo.fromUnsigned(0L), testnetStored)
      val ls = nes.es.ls
      val state = DijkstraState.of(
        nes.copy[Dijkstra](es =
          nes.es.copy[Dijkstra](ls =
            ls.copy[Dijkstra](utxo =
              ls.utxo.copy[Dijkstra](
                utxo = UtxoTables(Utxo(outputs.toMap)),
                gov = ls.utxo.gov.copy(cgsCurPParams = testnetPp)
              )
            )
          )
        )
      )
      val env = DijkstraPoolEnv.of(
        MempoolEnv(
          setup.globals,
          testnetGeometry,
          PlutusBackend.default.evaluator,
          PlutusBackend.default.decoder
        ),
        field[BigInt](c, "slot")
      )
      val once = state.rebuildSized(tx, env, TxEnv.Validation.All)
      assertEquals(
        once,
        (state.batchRefScriptsSize(tx), state.rebuild(tx, env, TxEnv.Validation.All)).tupled,
        DijkstraCorpus.str(c, "name")
      )
      once.fold(_ => 0L, _._1)
    }
    assert(sizes.exists(_ > 0L), s"no size counted a reference script: $sizes")
  }

  test("a body or transaction that does not decode is EbInvalid") {
    // `decodeEndorserBlock` of the block the voter read (ouroboros-consensus d6856cd1
    // `ouroboros-consensus-cardano/src/shelley/Ouroboros/Consensus/Shelley/Leios.hs:117-129,
    // 200-202`): the references first, then each transaction, whose `DecoderError` is
    // `InvalidEndorserBlock`, so `EbInvalid`. A body or closure the store lacks never reaches the
    // check: the voter's `validate` tells it (`LeiosVotingRunSuite`)
    val p = EbPoint(Word64.fromUnsigned(proposalSlot.toLong), EbHash.fromBytes(hex("ab" * 32)))
    val txHash = LeiosTxHash.fromBytes(hex("cd" * 32))
    val garbled = Vector(txHash -> hex("8200"))
    def check(refs: Bytes, closure: Vector[(LeiosTxHash, Bytes)]) =
      LeiosTxCache
        .create[IO]
        .flatMap(cache =>
          LeiosClosureCheck.validateEbClosure[IO](
            refs,
            closure,
            None,
            cache,
            (_: Vector[WitnessCheck]) => IO.unit,
            p,
            proposalState,
            proposalEnv,
            _ => IO.pure(WhetherContinue.ContinueValidating)
          )
        )
    (
      check(hex("ff"), garbled),
      check(EbReferencesOf(garbled), garbled)
    ).tupled.map { (badBody, badTx) =>
      badBody match
        case EbClosureVerdict.Invalid(EbRefusal.UndecodableReferences(_)) => ()
        case other => fail(s"not an undecodable body: $other")
      badTx match
        case EbClosureVerdict.Invalid(EbRefusal.UndecodableTx(h, _)) => assertEquals(h, txHash)
        case other => fail(s"not an undecodable transaction: $other")
    }
  }

  test("the voter casts its vote on the closure with the parameter change") {
    import xyz.kd5ujc.scarab.consensus.leios.{AcceptedVote, AddVoteResult, TipCommittee, VoteWindow}
    import xyz.kd5ujc.scarab.crypto.bls.{Committee, RbHash, Seat, SeatId, Vote, Weight}
    import xyz.kd5ujc.scarab.crypto.bls.BlsFixtures.{key, rbHash, right}
    // a throwaway key made here, the committee's one seat
    val k = key(4711)
    val committee = TipCommittee(
      right(
        Committee.honoured(Vector(Seat(Weight(xyz.kd5ujc.scarab.codec.Rational(1)), Some(k._2))))
      ),
      Weight(xyz.kd5ujc.scarab.codec.Rational(3, 4))
    )
    val announcing: RbHash = rbHash(47)
    val p = EbPoint(Word64.fromUnsigned(proposalSlot.toLong), EbHash.fromBytes(rbHash(48).bytes))
    for
      votes <- LeiosVotesSuite.over(IO.pure(Right(Some(committee))), IO.pure(_ => true))
      // the closure applies to the announcing state, so the voter signs and adds its seat's vote
      // (`castVotes`, ouroboros-consensus a65b396b `Ouroboros/Consensus/Leios/Voting.hs:490-503`)
      verdict = LeiosClosureCheck.applyClosure(
        Vector(entry(proposalTx)),
        proposalState,
        proposalEnv
      )
      vote = right(Vote.sign(k._1, right(SeatId.fromInt(0)), announcing))
      answer <- Handle
        .allow[LeiosVotesDefect](
          votes.accepted(
            AcceptedVote(vote, p.slot, committee, VoteWindow(BigInt(0), BigInt(10).pow(30))),
            LeiosVotes.Verified.unread(vote),
            BigInt(0),
            IO.pure(true)
          )
        )
        .rescue(e => IO.raiseError(new AssertionError(e.toString)))
      cert <- votes.certificate(announcing)
    yield
      assertEquals(verdict, EbClosureVerdict.Valid(0, 1))
      assert(answer.isInstanceOf[AddVoteResult.Added], s"$answer")
      assert(cert.isDefined, "the one seat's vote makes the certificate")
  }
