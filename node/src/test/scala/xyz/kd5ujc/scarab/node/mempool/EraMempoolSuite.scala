// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node.mempool

import cats.effect.{IO, Ref, Resource}
import cats.mtl.Handle
import cats.mtl.syntax.all.*
import cats.syntax.all.*
import scala.concurrent.duration.*
import xyz.kd5ujc.scarab.node.EraDefaultNode
import xyz.kd5ujc.scarab.ledger.{NodeError, StorageError, UtxoStoreClosure}
import xyz.kd5ujc.scarab.node.assertions.Assertions
import xyz.kd5ujc.scarab.protocol.{
  ChainSync,
  NetworkError,
  ProtocolError,
  TxSubmission2,
  TxSubmission2Engine
}
import xyz.kd5ujc.scarab.protocol.TxSubmission2.{EraTx, EraTxId}
import xyz.kd5ujc.scarab.codec.{Bytes, Cbor}
import xyz.kd5ujc.scarab.crypto.Blake2b
import xyz.kd5ujc.scarab.crypto.bls.BlsFixtures
import xyz.kd5ujc.scarab.ledger.{
  Block,
  DecodeField,
  DecodeSite,
  LedgerDecodeError,
  TestLedger,
  TxEnvelope,
  TxIn,
  Utxo
}
import xyz.kd5ujc.scarab.ledger.rules.{EraNes, NativeRules}
import xyz.kd5ujc.scarab.ledger.era.rules.LedgerMempoolEra
import xyz.kd5ujc.scarab.node.mempool.EarlierPools.{entry, readOf}
import xyz.kd5ujc.scarab.ledger.state.{
  FuturePParams,
  Allegra,
  Alonzo,
  Babbage,
  EraTag,
  Mary,
  Shelley,
  NewEpochState,
  PoolDistr,
  ShelleyBasedEra,
  SnapShots
}
import xyz.kd5ujc.scarab.network.Peers.{linked, typed}
import xyz.kd5ujc.scarab.network.{
  Bearer,
  LocalTxSubmissionServer,
  Mux,
  TxSubmissionClient,
  TxSubmissionServer,
  recvPrefix
}
import xyz.kd5ujc.scarab.network.LocalTxMonitorServer.TxMeasure
import xyz.kd5ujc.scarab.node.MirrorRules
import xyz.kd5ujc.scarab.node.read.ConwayView
import xyz.kd5ujc.scarab.consensus.BlockRef
import xyz.kd5ujc.scarab.consensus.state.MirrorState
import xyz.kd5ujc.scarab.plutus.PlutusBackend
import xyz.kd5ujc.scarab.protocol.{Era, ReferenceBuild, StateLayout, TxSubmission2Fixtures}
import xyz.kd5ujc.scarab.storage.{MemoryUtxoStore, UtxoStore}

import TestLedger.{out, txIn}
import TxKit.{ada, alice, bob, bstr, head, withParams}

/** The mempool in every Shelley-based era (#934): it holds transactions of the era of its ledger,
  * lists them under that era, and takes a transaction of another era as the selected reference
  * build does ([[EraInjection]]): cardano-node 11.1.3 translates an earlier one forward through
  * each era and refuses a later one, 11.2.1 and the Leios build decode one of any other era in the
  * ledger's. The refusals of each era's rules, through this same path, are checked byte for byte
  * against the reference's in `ReferenceRefusalSuite`.
  */
class EraMempoolSuite
    extends xyz.kd5ujc.scarab.network.FailsOnUncaught
    with xyz.kd5ujc.scarab.ledger.FlatRulesRecorded:
  protected def recordingName: String = "era-mempool.jsonl"
  private given Assertions[IO] = Assertions.noop[IO]
  private given cats.mtl.Raise[IO, StorageError] with
    def functor = cats.Functor[IO]
    def raise[E <: StorageError, A](error: E): IO[A] = IO(fail(error.message))
  private given cats.mtl.Raise[IO, xyz.kd5ujc.scarab.network.NetworkError] with
    def functor = cats.effect.IO.asyncForIO
    def raise[E <: xyz.kd5ujc.scarab.network.NetworkError, A](error: E): IO[A] =
      IO(fail(error.message))

  private val shelleyBased = Vector(Era.Shelley, Era.Allegra, Era.Mary, Era.Alonzo, Era.Babbage)
  private val eras = shelleyBased :+ Era.Conway

  private val translating = TxKit.env
  private val redecoding =
    TxKit.env.copy(globals = TxKit.env.globals.copy(referenceBuild = ReferenceBuild.Leios))

  private val release11_2 =
    TxKit.env.copy(globals = TxKit.env.globals.copy(referenceBuild = ReferenceBuild.Release11_2))

  /** Alice pays bob from `txIn(i)`, Shelley's body `{0: inputs, 1: outputs, 2: fee, 3: ttl}` with
    * `extra` fields after it, signed by alice, the fields `witnessed` after the signature: the
    * whole transaction as `era` writes it, and the parts.
    */
  private def payment(
      era: Era,
      i: Int = 1,
      extra: Vector[(Int, Vector[Byte])] = Vector.empty,
      forged: Boolean = false,
      paid: BigInt = 99 * ada,
      to: Vector[Byte] = bstr(bob.address().raw),
      witnessed: Vector[(Int, Vector[Byte])] = Vector.empty
  ): (Bytes, Block.Transaction) =
    val body = Bytes(
      head(5, 4 + extra.size) ++
        Vector(0x00.toByte) ++ head(4, 1) ++ head(4, 2) ++ bstr(txIn(i).id) ++ head(0, 0) ++
        Vector(0x01.toByte) ++ head(4, 1) ++ head(4, 2) ++ to ++
        head(0, paid) ++
        Vector(0x02.toByte) ++ head(0, ada) ++
        Vector(0x03.toByte) ++ head(0, 100000) ++
        extra.flatMap((k, v) => head(0, k) ++ v)
    )
    val id = Blake2b.hash256.hash(body)
    val witnesses = Bytes(
      head(5, 1 + witnessed.size) ++ Vector(0x00.toByte) ++ head(4, 1) ++ head(4, 2) ++
        bstr(alice.vkey) ++ bstr(alice.sign(if forged then Blake2b.hash256.hash(id) else id)) ++
        witnessed.flatMap((k, v) => head(0, k) ++ v)
    )
    val parts = Block.Transaction(body, witnesses, None, true)
    (EraInjection.envelope(parts, era), parts)

  /** A Shelley update proposal with no proposals, `[{}, 5]`: read from Shelley to Babbage, and no
    * field of Conway's body.
    */
  private val update: (Int, Vector[Byte]) = 6 -> (head(4, 2) ++ head(5, 0) ++ head(0, 5))

  /** The guards of the top level, one key without a datum: a field Dijkstra's body adds. */
  private val topLevelGuards: (Int, Vector[Byte]) =
    24 -> (head(5, 1) ++ head(4, 2) ++ head(0, 0) ++
      bstr(Bytes(Vector.fill(28)(0.toByte))) ++ Vector(0xf6.toByte))

  private def earlier[E <: EraTag](era: LedgerMempoolEra[E], major: Int)(using
      ShelleyBasedEra[E]
  ): EarlierPoolLedger[E] =
    val nes = NativeRules.stateIn[E](major, (1 to 2).toVector.map(i => txIn(i) -> funds))
    EarlierPools.ledger(era, nes)

  private def funds = out(alice.address(), 100 * ada)

  /** A ledger of `era` with two outputs of 100 ada for alice, at txIn(1) and txIn(2). */
  private def ledger(era: Era): PoolLedger = era match
    case Era.Shelley                           => earlier[Shelley](LedgerMempoolEra.SShelley, 2)
    case Era.Allegra                           => earlier[Allegra](LedgerMempoolEra.SAllegra, 3)
    case Era.Mary                              => earlier[Mary](LedgerMempoolEra.SMary, 4)
    case Era.Alonzo                            => earlier[Alonzo](LedgerMempoolEra.SAlonzo, 5)
    case Era.Babbage                           => earlier[Babbage](LedgerMempoolEra.SBabbage, 7)
    case Era.Conway | Era.Byron | Era.Dijkstra => TxKit.ledger(2)

  private def pool(era: Era): MempoolState = MempoolState.empty(Right(ledger(era)), 1000, None)

  /** [[ledger]] of Conway in the 11.2 layout, as that build's node holds it. */
  private def conway11_2: ConwayPoolLedger =
    val nes = TxKit.native(2)
    TxKit.conway(
      nes.copy(
        es = nes.es.copy(snapshots = SnapShots.emptyOf(StateLayout.Node11_2)),
        layout = NewEpochState.Layout.Node11_2(PoolDistr.empty)
      )
    )

  private def submit(
      era: Era,
      submitted: Era,
      raw: Bytes,
      env: MempoolEnv = translating
  ): Either[Rejection, (MempoolState, Entry)] =
    pool(era).add(Submission(submitted.index, raw), env, Source.Local)

  private def held(result: Either[Rejection, (MempoolState, Entry)]): (MempoolState, Entry) =
    result.fold(r => fail(s"refused: ${r.message}"), identity)

  /** The reply's era mismatch `[[tx era, name], [ledger era, name]]`. */
  private def mismatch(transaction: Era, ledgerEra: Era): String =
    def named(e: Era): String =
      "82" + f"${e.index}%02x" + f"${0x60 + e.toString.length}%02x" +
        e.toString.getBytes("US-ASCII").map(b => f"$b%02x").mkString
    "82" + named(transaction) + named(ledgerEra)

  private def reply(rejection: Rejection, era: Era): String =
    LocalSubmission.reasonItem(rejection, Some(era)).fold(e => fail(e.message), _.hex)

  eras.foreach { era =>
    test(s"$era: a transaction of the ledger's era is held, and listed under the era") {
      val (raw, parts) = payment(era)
      val (state, entry) = held(submit(era, era, raw))
      assertEquals(entry.era, era)
      assertEquals(entry.id, parts.id)
      assertEquals(entry.raw, raw, "held as the era writes it")
      val listed = LocalMonitor.snapshot(state).txs.map(_.tx)
      assertEquals(listed, Vector(LocalMonitor.wrapTx(era, raw)), "NextTx names the era")
      assertEquals(listed.head.value.take(2), Vector(0x82.toByte, era.index.toByte))
    }
  }

  test(
    "a witness provider failure while redecoding an Alonzo ticket for a Babbage block is withheld"
  ) {
    import xyz.kd5ujc.scarab.crypto.witness.VerificationError
    import xyz.kd5ujc.scarab.ledger.{LedgerFailure, PosixClock, ProviderDefect, Verdicts}
    import xyz.kd5ujc.scarab.node.forge.EarlierSnapshots
    val defect = ProviderDefect.Ed25519(
      VerificationError.ImplementationFailure(new IllegalStateException("witness"))
    )
    val broken = new Verdicts:
      export Verdicts.Direct.{opCert, praosVrf, tpraosVrf, keyHash, takePrepared}
      def witness(key: Bytes, signature: Bytes, message: Bytes) = Left(defect)
    val env = translating.copy(globals =
      translating.globals.copy(referenceBuild = ReferenceBuild.Release11_2)
    )
    val (raw, parts) = payment(Era.Alonzo)
    val target = earlier[Babbage](LedgerMempoolEra.SBabbage, 7)
    val clock = PosixClock.total(TestLedger.globals.systemStart, TestLedger.globals.geometry)
    for
      pool <- Mempool.create[IO](Right(ledger(Era.Alonzo)), 1000, env, None, MempoolEvents.none[IO])
      added <- pool.submit(Submission(Era.Alonzo.index, raw), Source.Local)
      selection <- new EarlierSnapshots[IO](pool, None, IO.pure(env.copy(verdicts = broken)))
        .forSlot(target, 1001, clock)
    yield
      assertEquals(added, Right(parts.id))
      assertEquals(selection.transactions, Vector.empty)
      assertEquals(
        selection.withheld.toVector.map((ticket, why) => ticket.id -> why),
        Vector(parts.id -> Rejection.Ledger(LedgerFailure.Unverifiable(parts.id, defect)))
      )
  }

  test("the capacity and the measure have the components of the ledger's era") {
    eras.foreach { era =>
      val (raw, parts) = payment(era)
      val (state, entry) = held(submit(era, era, raw))
      val capacity = state.capacity
      val measure = Capacity.measure(entry)
      era match
        case Era.Shelley | Era.Allegra | Era.Mary =>
          assertEquals(
            (capacity.exUnitsMemory, capacity.exUnitsSteps, capacity.refScriptsBytes),
            (BigInt(0), BigInt(0), 0L),
            s"$era measures bytes alone"
          )
        case Era.Alonzo | Era.Babbage =>
          assert(capacity.exUnitsMemory > 0, s"$era measures execution units")
          assertEquals(capacity.refScriptsBytes, 0L, s"$era has no reference-script measure")
        case _ =>
          assert(capacity.refScriptsBytes > 0, s"$era measures reference scripts")
      val sizeTx = 1 + parts.body.size + parts.witnesses.size + parts.auxiliaryData.fold(1)(_.size)
      assertEquals(measure, TxMeasure(sizeTx + 4, BigInt(0), BigInt(0), 0L))
    }
  }

  shelleyBased.foreach { era =>
    test(s"$era: a transaction of a later era is refused with the era mismatch, under 11.1") {
      val (raw, _) = payment(Era.Conway)
      submit(era, Era.Conway, raw) match
        case Left(rejection) =>
          assertEquals(rejection, Rejection.WrongEra(Era.Conway.index, era))
          assertEquals(reply(rejection, era), mismatch(Era.Conway, era))
        case Right(_) => fail("a later-era transaction was taken")
    }
  }

  eras.foreach { era =>
    test(s"$era: a Byron transaction is not injected") {
      // mainnet's transaction at slot 3,313, as Byron's `MempoolPayload`
      submit(era, Era.Byron, ByronPayloads.payload(0, ByronPayloads.redeemTx.original)) match
        case Left(rejection) =>
          assertEquals(rejection, Rejection.WrongEra(Era.Byron.index, era))
          assertEquals(reply(rejection, era), mismatch(Era.Byron, era))
        case Right(_) => fail("a Byron transaction was taken")
    }
  }

  eras.filter(_ != Era.Shelley).foreach { era =>
    test(s"$era: a Shelley transaction is translated into the era and held there, under 11.1") {
      val (raw, parts) = payment(Era.Shelley)
      val (state, entry) = held(submit(era, Era.Shelley, raw))
      assertEquals(entry.era, era)
      assertEquals(entry.id, parts.id, "the id is the hash of the same body")
      // from Alonzo the record has the flag, which a transaction of Mary or before passes
      assertEquals(entry.raw, EraInjection.envelope(parts, era))
      assertEquals(
        LocalMonitor.snapshot(state).txs.map(_.tx),
        Vector(LocalMonitor.wrapTx(era, entry.raw))
      )
    }
  }

  test("an Alonzo transaction no Conway body reads is refused naming Babbage, under 11.1") {
    // translated into Babbage, which reads the update, and refused by Conway's body
    val (raw, _) = payment(Era.Alonzo, extra = Vector(update))
    submit(Era.Conway, Era.Alonzo, raw) match
      case Left(rejection) =>
        assertEquals(rejection, Rejection.WrongEra(Era.Babbage.index, Era.Conway))
        assertEquals(reply(rejection, Era.Conway), mismatch(Era.Babbage, Era.Conway))
      case Right(_) => fail("Conway took a body with an update proposal")
  }

  test("the same transaction is refused naming Alonzo, under 11.2 and the Leios build") {
    val (raw, _) = payment(Era.Alonzo, extra = Vector(update))
    Vector(release11_2, redecoding).foreach { env =>
      assertEquals(
        submit(Era.Conway, Era.Alonzo, raw, env).left.toOption,
        Some(Rejection.WrongEra(Era.Alonzo.index, Era.Conway))
      )
    }
  }

  test(
    "a later-era transaction whose bytes the ledger's era reads is held, under 11.2 and Leios"
  ) {
    val (raw, parts) = payment(Era.Conway)
    Vector(release11_2, redecoding).foreach { env =>
      val (_, entry) = held(submit(Era.Babbage, Era.Conway, raw, env))
      assertEquals(entry.era, Era.Babbage)
      assertEquals(entry.id, parts.id)
    }
    assertEquals(
      submit(Era.Babbage, Era.Conway, raw, translating).left.toOption,
      Some(Rejection.WrongEra(Era.Conway.index, Era.Babbage)),
      "11.1 does not take it"
    )
  }

  // 11.2 decodes a transaction of a later era again in the ledger's (`matchTx`,
  // `HardFork/Combinator/InjectTxs.hs:215-247`, ouroboros-consensus 88ae3dbc)
  test("a Dijkstra transaction Conway reads is held in Conway under 11.2, and refused under 11.1") {
    val (flagged, parts) = payment(Era.Dijkstra)
    val threeItems =
      Bytes(head(4, 3)) ++ parts.body ++ parts.witnesses ++ Bytes(Vector(0xf6.toByte))
    for
      raw <- Vector(flagged, threeItems)
      source <- Vector(Source.Local, Source.Remote)
    do
      def submitted(env: MempoolEnv, ledger: ConwayPoolLedger) =
        MempoolState
          .empty(Right(ledger), 1000, None)
          .add(Submission(Era.Dijkstra.index, raw), env, source)
      assertEquals(conway11_2.layout, StateLayout.Node11_2)
      val (state, entry) = held(submitted(release11_2, conway11_2))
      assertEquals(entry.era, Era.Conway)
      assertEquals(entry.id, parts.id)
      assertEquals(entry.raw, EraInjection.envelope(parts, Era.Conway), "Conway's form")
      assertEquals(
        LocalMonitor.snapshot(state, ReferenceBuild.Release11_2).txs.map(_.tx),
        Vector(LocalMonitor.wrapTx(Era.Conway, entry.raw))
      )
      assertEquals(
        submitted(translating, TxKit.ledger(2)).left.toOption,
        Some(Rejection.WrongEra(Era.Dijkstra.index, Era.Conway)),
        "11.1 does not take it"
      )
  }

  test("a Dijkstra transaction Conway does not read is refused naming Dijkstra under 11.2") {
    val (raw, _) = payment(Era.Dijkstra, extra = Vector(topLevelGuards))
    Vector(Source.Local, Source.Remote).foreach { source =>
      pool(Era.Conway).add(Submission(Era.Dijkstra.index, raw), release11_2, source) match
        case Left(rejection) =>
          assertEquals(rejection, Rejection.WrongEra(Era.Dijkstra.index, Era.Conway))
          assertEquals(reply(rejection, Era.Conway), mismatch(Era.Dijkstra, Era.Conway))
        case Right(_) => fail("Conway took a body with top-level guards")
    }
  }

  // what 11.2.4's Dijkstra decoder reads and the later builds' refuse (cardano-ledger 29a7d656)
  private val emptyGuards = payment(Era.Dijkstra, extra = Vector(14 -> head(4, 0)))
  private val repeatedRedeemer =
    def entry(n: Int) =
      head(4, 2) ++ head(0, 0) ++ head(0, 0) ++
        head(4, 2) ++ head(0, n) ++ head(4, 2) ++ head(0, n) ++ head(0, n)
    payment(Era.Dijkstra, witnessed = Vector(5 -> (head(5, 2) ++ entry(1) ++ entry(2))))
  private val poolKey =
    val keys = BlsFixtures.devnetPools.head
    val hash = Bytes(Vector.fill(28)(0x50.toByte))
    val registration = head(4, 11) ++ head(0, 3) ++ bstr(hash) ++
      bstr(Bytes(Vector.fill(32)(0x51.toByte))) ++
      head(4, 2) ++ bstr(keys.vk.compressed) ++ bstr(BlsFixtures.compressed(keys.pop)) ++
      head(0, 0) ++ head(0, 0) ++ head(6, 30) ++ head(4, 2) ++ head(0, 0) ++ head(0, 1) ++
      bstr(Bytes(0xe0.toByte +: hash.value)) ++ head(4, 0) ++ head(4, 0) ++ Vector(0xf6.toByte)
    payment(Era.Dijkstra, extra = Vector(4 -> (head(4, 1) ++ registration)))

  test("what only 11.2's Dijkstra decoder reads is judged by Conway, which decodes it again") {
    def refused(raw: Bytes, source: Source) =
      MempoolState
        .empty(Right(conway11_2), 1000, None)
        .add(Submission(Era.Dijkstra.index, raw), release11_2, source)
        .fold(identity, _ => fail("Conway took it"))
    val wrongEra = Rejection.WrongEra(Era.Dijkstra.index, Era.Conway)
    Vector(Source.Local, Source.Remote).foreach { source =>
      // Conway's body takes no empty key 14 (`Conway/TxBody.hs:229-234`, cardano-ledger-conway
      // 8af7a3a9), and its registration has no place for a voting key
      assertEquals(refused(emptyGuards._1, source), wrongEra)
      assertEquals(refused(poolKey._1, source), wrongEra)
      // Conway keeps the last redeemer too, so its rules judge the transaction
      refused(repeatedRedeemer._1, source) match
        case Rejection.ConwayRefused(id, _) => assertEquals(id, repeatedRedeemer._2.id)
        case other                          => fail(s"not Conway's refusal: ${other.message}")
    }
  }

  /** The live session of a peer that sends `sent`, each transaction under its era and id, to a node
    * of `env` whose pool is on `ledger`: how the node's side of it ended, and the ids the pool
    * holds after it.
    */
  private def peerSession(
      env: MempoolEnv,
      ledger: ConwayPoolLedger,
      sent: Vector[(Era, Bytes, Bytes)]
  ): IO[(Either[xyz.kd5ujc.scarab.network.NetworkError, Unit], Vector[Bytes])] =
    val offers = sent.zipWithIndex.map { case ((era, raw, id), n) =>
      TxSubmissionClient.Held(id, raw.size, n + 1L, era) -> raw
    }
    for
      pool <- Mempool
        .create[IO](Right(ledger), 1000, env, None, MempoolEvents.none[IO])
      over <- IO.deferred[Unit]
      source = new TxSubmissionClient.Source[IO]:
        // a peer's own codec: what it sends is its choice
        def reader = TxSubmission2Fixtures.structural
        def after(ticket: Long, max: Int) =
          IO.pure(offers.map(_._1).filter(_.ticket > ticket).take(max))
        def awaitAfter(ticket: Long) =
          IO.whenA(ticket >= offers.size)(over.complete(()) *> IO.never)
        def bodies(requests: Vector[(Bytes, Long)]) = IO.pure(offers.collect {
          case (held, raw) if requests.contains((held.id, held.ticket)) => EraTx(held.era, raw)
        })
      ended <- typed(linked(protocols = Set(4)).use { (client, server) =>
        for
          c <- client.channel(4)
          s <- server.channel(4)
          // a session the server ends is over, whatever the peer still waits for
          served <- typed(
            TxSubmissionClient.run(c, source, Some(TxSubmissionClient.Stop.on(over)))
          ).background
            .surround(
              typed(
                TxSubmissionServer.run(s, pool.sink(failure => IO(fail(s"unexpected: $failure"))))
              )
            )
        yield served
      })
      offered <- pool.source.after(0L, 10)
      node <- IO.fromEither(ended.leftMap(e => new AssertionError(e.message)))
    yield (node, offered.map(_.id))

  private def dijkstra(sent: (Bytes, Block.Transaction)): (Era, Bytes, Bytes) =
    (Era.Dijkstra, sent._1, sent._2.id)

  test("what 11.1's Dijkstra decoder reads too gets the era mismatch, never injected, under 11.1") {
    for
      (raw, _) <- Vector(emptyGuards, repeatedRedeemer)
      source <- Vector(Source.Local, Source.Remote)
    do
      assertEquals(
        MempoolState
          .empty(Right(TxKit.ledger(2)), 1000, None)
          .add(Submission(Era.Dijkstra.index, raw), translating, source)
          .left
          .toOption,
        Some(Rejection.WrongEra(Era.Dijkstra.index, Era.Conway))
      )
  }

  test("a peer's Dijkstra transactions the ledger refuses leave its connection open") {
    // the sink and the protocol the node runs, with a peer that sends the transactions and then one
    // of Conway with an input and so an id of its own: it is held, which only a session that went on
    // does, and the session ends when the peer ends it
    val guarded = payment(Era.Dijkstra, extra = Vector(topLevelGuards))
    val (last, lastParts) = payment(Era.Conway, i = 2)
    val both = Vector(emptyGuards, repeatedRedeemer, guarded)
    Vector(
      (translating, TxKit.ledger(2), both),
      (release11_2, conway11_2, both :+ poolKey)
    ).traverse_ { (env, ledger, sent) =>
      peerSession(env, ledger, sent.map(dijkstra) :+ (Era.Conway, last, lastParts.id))
        .map(assertEquals(_, (Right(()), Vector(lastParts.id)), env.globals.referenceBuild.name))
    }
  }

  test("a peer's registration with a pool's voting key ends the session under 11.1") {
    // `decodeStakePoolParamsFlat` of release 11.1 has no place for the key
    // (`State/StakePool.hs:578-589`, cardano-ledger f649f975)
    // so the payment after it, which the pool would hold, is never taken
    val (last, lastParts) = payment(Era.Conway, i = 2)
    peerSession(
      translating,
      TxKit.ledger(2),
      Vector(dijkstra(poolKey), (Era.Conway, last, lastParts.id))
    ).map((ended, held) =>
      ended match
        case Left(
              xyz.kd5ujc.scarab.network.NetworkError
                .Decode(_, ProtocolError.UndecodableTransaction(_))
            ) =>
          assertEquals(held, Vector.empty)
        case other => fail(s"the session went on: $other")
    )
  }

  /** `store`, whose reads of entries are `reading`'s. */
  private def readBy(store: UtxoStore[IO])(
      reading: Vector[TxIn] => cats.mtl.Raise[IO, StorageError] ?=> IO[
        Map[TxIn, xyz.kd5ujc.scarab.ledger.TxOut]
      ]
  ): UtxoStore[IO] =
    new UtxoStore[IO]:
      export store.{
        write,
        flushed,
        stamp,
        all,
        select,
        selectAddresses,
        scan,
        entries,
        size,
        checkpoint,
        verifyCheckpoint,
        restore,
        reset,
        memory,
        readView
      }
      def read(keys: Iterable[TxIn])(using
          cats.mtl.Raise[IO, StorageError]
      ): IO[Map[TxIn, xyz.kd5ujc.scarab.ledger.TxOut]] =
        reading(keys.toVector)

  // `roforkerReadTables` runs after `txMeasurePhase1`, in which `matchTx` decodes again
  // (`Mempool/Update.hs:207-248`, ouroboros-consensus 88ae3dbc)
  test(
    "a transaction refused before the rules run reads no UTxO entry, one they judge its inputs"
  ) {
    val full = conway11_2
    def admitted(submission: Submission, env: MempoolEnv, ledger: PoolLedger) =
      for
        memory <- MemoryUtxoStore[IO]
        _ <- memory.write(full.utxo.toVector.map((i, o) => i -> Some(o)), 0L)
        reads <- IO.ref(Vector.empty[Vector[TxIn]])
        pool <- Mempool.create[IO](
          Right(ledger.withUtxo(Utxo.empty)),
          1000,
          env,
          None,
          MempoolEvents.none[IO],
          utxoStore = Some(
            readBy(memory)(keys => reads.update(_ :+ keys) *> memory.read(keys))
          )
        )
        _ <- reads.set(Vector.empty)
        out <- pool.submit(submission, Source.Local)
        read <- reads.get
      yield (out, read)
    val (dijkstra, _) = payment(Era.Dijkstra, extra = Vector(topLevelGuards))
    val (alonzo, _) = payment(Era.Alonzo, extra = Vector(update))
    val (conway, conwayParts) = payment(Era.Conway)
    val (again, againParts) = payment(Era.Dijkstra)
    for
      late <- admitted(Submission(Era.Dijkstra.index, dijkstra), release11_2, full)
      early <- admitted(Submission(Era.Alonzo.index, alonzo), release11_2, full)
      large <- admitted(
        Submission(Era.Conway.index, conway),
        release11_2,
        full.withParams(_.copy(maxTxSize = 50))
      )
      own <- admitted(Submission(Era.Conway.index, conway), release11_2, full)
      decodedAgain <- admitted(Submission(Era.Dijkstra.index, again), release11_2, full)
      // 11.1 measures a transaction of a later era as nothing and reads the submitted
      // transaction's inputs before the rules refuse it (`HardFork/Combinator/Mempool.hs:371-377`,
      // `Mempool/Update.hs:237-238`, ouroboros-consensus 82ecba32)
      late11_1 <- admitted(Submission(Era.Conway.index, conway), translating, ledger(Era.Babbage))
      large11_1 <- admitted(
        Submission(Era.Conway.index, conway),
        translating,
        TxKit.ledger(2).withParams(_.copy(maxTxSize = 50))
      )
    yield
      assert(late._1.isLeft)
      assert(early._1.isLeft)
      assert(large._1.isLeft)
      assertEquals(Vector(late, early, large).map(_._2), Vector.fill(3)(Vector.empty))
      assertEquals(own, (Right(conwayParts.id), Vector(Vector(txIn(1)))))
      assertEquals(decodedAgain, (Right(againParts.id), Vector(Vector(txIn(1)))))
      assertEquals(
        late11_1.leftMap(_.leftMap(_.rejection)),
        (Left(Rejection.WrongEra(Era.Conway.index, Era.Babbage)), Vector(Vector(txIn(1))))
      )
      assert(large11_1._1.isLeft)
      assertEquals(large11_1._2, Vector.empty)
  }

  test("a read of the store that fails surfaces for a later-era transaction under 11.1 only") {
    // with a donation, key 22, which Babbage's body has no place for
    val (raw, _) = payment(Era.Conway, extra = Vector(22 -> head(0, 1)))
    val closed = StorageError.UtxoStoreClosed("utxo", UtxoStoreClosure.Released)
    def submitted(env: MempoolEnv): IO[Either[StorageError, Either[Rejection, Bytes]]] =
      for
        memory <- MemoryUtxoStore[IO]
        pool <- Mempool.create[IO](
          Right(ledger(Era.Babbage).withUtxo(Utxo.empty)),
          1000,
          env,
          None,
          MempoolEvents.none[IO],
          utxoStore = Some(readBy(memory)(_ => closed.raise))
        )
        out <- Handle
          .allow[StorageError](
            pool.submit(Submission(Era.Conway.index, raw), Source.Local).map(_.asRight)
          )
          .rescue(error => IO.pure(error.asLeft))
      yield out.map(_.leftMap(_.rejection))
    val refused = Rejection.WrongEra(Era.Conway.index, Era.Babbage)
    for
      translated <- submitted(translating)
      decodedAgain <- submitted(release11_2)
    yield
      assertEquals(translated, Left(closed))
      assertEquals(decodedAgain, Right(Left(refused)))
  }

  test("a Dijkstra transaction is read by the ledger of each build: a chunked address") {
    // `decodeByteArray` takes a chunked string from version 12 at cardano-ledger 29a7d656
    // (`Binary/Decoding/Decoder.hs:1379-1384`), 11.2's, and none at 8261c3ff (`:1383-1384`),
    // Leios's; Conway's versions take none, so 11.2 refuses the transaction for its era only
    val chunked = Vector(0x5f.toByte) ++ bstr(bob.address().raw) ++ Vector(0xff.toByte)
    val (raw, _) = payment(Era.Dijkstra, to = chunked)
    MempoolState.read(Submission(Era.Dijkstra.index, raw), ReferenceBuild.Release11_2) match
      case Right(MempoolState.Read.Decoded(t)) => assertEquals(t.era, Era.Dijkstra)
      case other                               => fail(s"11.2's decoder did not read it: $other")
    assertEquals(
      submit(Era.Conway, Era.Dijkstra, raw, release11_2).left.toOption,
      Some(Rejection.WrongEra(Era.Dijkstra.index, Era.Conway))
    )
    submit(Era.Conway, Era.Dijkstra, raw, redecoding) match
      case Left(Rejection.Malformed(_)) => ()
      case other                        => fail(s"Leios's decoder read it: $other")
  }

  test("a client's Dijkstra transaction its decoder refuses ends the connection under 11.2") {
    val (raw, _) = payment(Era.Dijkstra, extra = Vector(update))
    submit(Era.Conway, Era.Dijkstra, raw, release11_2) match
      case Left(malformed @ Rejection.Malformed(cause)) =>
        assertEquals(
          LocalSubmission.response(Refused(malformed, Some(Era.Conway))),
          LocalTxSubmissionServer.Response.Undecodable(cause)
        )
      case other => fail(s"not malformed: $other")
  }

  test("a peer's Dijkstra transaction its decoder refuses fails the codec under 11.2") {
    // the codec reads a transaction before the pool does, so a peer's never reaches the pool
    val (raw, _) = payment(Era.Dijkstra, extra = Vector(update))
    RelayedTransactions.of(ReferenceBuild.Release11_2).read(raw, Era.Dijkstra) match
      case Left(ProtocolError.UndecodableTransaction(LedgerDecodeError.UnknownKey(_, key))) =>
        assertEquals(key, BigInt(6))
      case other => fail(s"the codec read it: $other")
  }

  test("an earlier-era transaction is held in the ledger's era under every build") {
    val (raw, parts) = payment(Era.Mary)
    Vector(translating, release11_2, redecoding).foreach { env =>
      val (_, entry) = held(submit(Era.Babbage, Era.Mary, raw, env))
      assertEquals(entry.era, Era.Babbage)
      assertEquals(entry.raw, EraInjection.envelope(parts, Era.Babbage))
    }
  }

  /** A pool of `era` holding `raw` of that era. */
  private def holding(era: Era, raw: Bytes): MempoolState =
    held(submit(era, era, raw))._1

  test("held transactions follow the ledger into its next era, with their tickets") {
    Vector(translating, release11_2, redecoding).foreach { env =>
      Vector(Era.Mary -> Era.Alonzo, Era.Babbage -> Era.Conway).foreach { (from, to) =>
        val (raw, parts) = payment(from)
        val before = holding(from, raw)
        val (after, dropped) = before.sync(Right(ledger(to)), 1001, env)
        assertEquals(dropped, Vector.empty, s"$from to $to")
        assertEquals(after.entries.map(_.era), Vector(to))
        assertEquals(after.entries.map(_.ticket), before.entries.map(_.ticket))
        assertEquals(after.entries.map(_.raw), Vector(EraInjection.envelope(parts, to)))
        assertEquals(
          LocalMonitor.snapshot(after).txs.map(_.tx),
          Vector(LocalMonitor.wrapTx(to, EraInjection.envelope(parts, to)))
        )
      }
    }
  }

  test("a held transaction that does not reach the new era leaves the pool with the mismatch") {
    // held in Babbage with an update proposal, which Conway's body has no field for
    val (_, parts) = payment(Era.Babbage, extra = Vector(update))
    val entry = earlier[Babbage](LedgerMempoolEra.SBabbage, 7).entry(parts, 1L, translating, 1000)
    val state = pool(Era.Babbage).holding(Vector(entry), ticket = 2L)
    Vector(translating, release11_2, redecoding).foreach { env =>
      val (after, dropped) = state.sync(Right(ledger(Era.Conway)), 1001, env)
      assertEquals(after.entries, Vector.empty)
      assertEquals(dropped, Vector(entry -> Rejection.WrongEra(Era.Babbage.index, Era.Conway)))
    }
  }

  test("the injection of each build") {
    assertEquals(EraInjection.of(ReferenceBuild.Release11_1), EraInjection.Translate)
    assertEquals(EraInjection.of(ReferenceBuild.Release11_2), EraInjection.Redecode)
    assertEquals(EraInjection.of(ReferenceBuild.Leios), EraInjection.Redecode)
    assertEquals(translating.injection, EraInjection.Translate)
    assertEquals(redecoding.injection, EraInjection.Redecode)
  }

  test("a transaction is written as its era writes it: three items before Alonzo, four from it") {
    val (_, parts) = payment(Era.Shelley)
    Vector(Era.Shelley, Era.Allegra, Era.Mary).foreach(e =>
      assertEquals(EraInjection.envelope(parts, e).value.head, 0x83.toByte)
    )
    Vector(Era.Alonzo, Era.Babbage, Era.Conway).foreach(e =>
      assertEquals(EraInjection.envelope(parts, e), TxEnvelope.envelope(parts))
    )
  }

  // ---- node to node: the hard-fork combinator's GenTx and GenTxId of each era (#934)

  private val codec = TxSubmission2.eraCodec(EraDefaultNode.relayed)

  private def roundTrip(
      state: TxSubmission2.State,
      sender: ChainSync.Role,
      message: TxSubmission2Engine.Message[EraTxId, EraTx]
  ): (Bytes, TxSubmission2Engine.Message[EraTxId, EraTx]) =
    val wire = codec.encode(state, sender, message).fold(e => fail(e.message), identity)
    codec.decodePrefix(state, sender, wire) match
      case ChainSync.DecodeResult.Decoded(decoded, n) if n == wire.size => (wire, decoded)
      case other => fail(s"not decoded whole: $other")

  test("TxSubmission2 carries each era's transaction and id under the era's index") {
    eras.foreach { era =>
      val (raw, parts) = payment(era)
      val id = EraTxId(era, parts.id)
      val (offered, ids) = roundTrip(
        TxSubmission2.State.Ids(true),
        ChainSync.Role.Client,
        TxSubmission2Engine.Message.ReplyIds(Vector(TxSubmission2Engine.Offer(id, 100L)))
      )
      assertEquals(
        ids,
        TxSubmission2Engine.Message.ReplyIds(Vector(TxSubmission2Engine.Offer(id, 100L)))
      )
      assert(
        offered.hex.contains("82" + f"${era.index}%02x" + "5820" + parts.id.hex),
        s"$era: the id is [${era.index}, id]"
      )
      val (sent, txs) = roundTrip(
        TxSubmission2.State.Txs,
        ChainSync.Role.Client,
        TxSubmission2Engine.Message.ReplyTxs(Vector(EraTx(era, raw)))
      )
      assertEquals(txs, TxSubmission2Engine.Message.ReplyTxs(Vector(EraTx(era, raw))))
      assert(
        sent.hex.contains("82" + f"${era.index}%02x" + "d818"),
        s"$era: [${era.index}, #6.24(tx)]"
      )
      assertEquals(codec.bodyId(EraTx(era, raw)), Right(id), s"$era: the id of the body")
    }
  }

  test("a Byron GenTx and a transaction its era does not read end the protocol") {
    val (raw, _) = payment(Era.Conway)
    val byron = TxSubmission2Engine.Message.ReplyTxs(Vector(EraTx(Era.Byron, raw)))
    assert(codec.encode(TxSubmission2.State.Txs, ChainSync.Role.Client, byron) match {
      case Left(ProtocolError.ExpectedShelleyBasedGenTx) => true
      case _                                             => false
    })
    // a Conway body with a Shelley tag: Shelley's record has three items, not four
    val shelley = TxSubmission2Engine.Message.ReplyTxs(Vector(EraTx(Era.Shelley, raw)))
    val wire = TxSubmission2
      .codec(EraDefaultNode.relayed)
      .encode(
        TxSubmission2.State.Txs,
        ChainSync.Role.Client,
        TxSubmission2Engine.Message.ReplyTxs(Vector(raw))
      )
      .fold(e => fail(e.message), identity)
    // the same bytes, the era index 6 written as 1
    val tagged = Bytes(
      wire.value
        .updated(wire.value.indexOfSlice(Vector(0x82, 0x06, 0xd8).map(_.toByte)) + 1, 0x01.toByte)
    )
    codec.decodePrefix(TxSubmission2.State.Txs, ChainSync.Role.Client, tagged) match
      case ChainSync.DecodeResult.Failed(_: ProtocolError) => ()
      case other => fail(s"a Conway transaction read as Shelley's: $other")
    assert(codec.encode(TxSubmission2.State.Txs, ChainSync.Role.Client, shelley) match {
      case Left(ProtocolError.ExpectedConwayTransactionMembers) => true
      case _                                                    => false
    })
  }

  test(
    "the pool offers its peers the transactions of its era, and takes theirs of an earlier era"
  ) {
    val (babbage, babbageParts) = payment(Era.Babbage, i = 1)
    val (mary, maryParts) = payment(Era.Mary, i = 2)
    for
      pool <- Mempool
        .create[IO](Right(ledger(Era.Babbage)), 1000, translating, None, MempoolEvents.none[IO])
      local <- pool.submit(Submission(Era.Babbage.index, babbage), Source.Local)
      sink = pool.sink(failure => IO(fail(s"unexpected fatal: $failure")))
      _ <- sink.submit(Vector(EraTx(Era.Mary, mary)))
      offered <- pool.source.after(0L, 10)
      bodies <- pool.source.bodies(offered.map(h => h.id -> h.ticket)).map(_.map(Some(_)))
    yield
      assertEquals(local, Right(babbageParts.id))
      assertEquals(
        offered.map(h => (h.id, h.era)),
        Vector(babbageParts.id -> Era.Babbage, maryParts.id -> Era.Babbage)
      )
      assertEquals(
        bodies,
        Vector(
          Some(EraTx(Era.Babbage, babbage)),
          Some(EraTx(Era.Babbage, EraInjection.envelope(maryParts, Era.Babbage)))
        )
      )
  }

  shelleyBased.foreach { era =>
    test(s"$era: a held transaction is applied again without the static checks") {
      // a signature over other bytes: the witness check, a static one, refuses it once
      val (_, parts) = payment(era, forged = true)
      ledger(era) match
        // the era's LEDGER on the era's types: `applyTx` with every check, then the held
        // transaction applied again as each build's consensus does
        case l: EarlierPoolLedger[?] =>
          Vector(translating, redecoding).foreach(env => reappliedEarlier(l, parts, env, era))
        // Conway's MEMPOOL on the era's types: `applyTx` with every check, then the held
        // transaction applied again as the build's consensus does
        case c: ConwayPoolLedger =>
          val read = c
            .read(parts)
            .fold(r => fail(r.message), identity)
          val env = ConwayPoolEnv.of(translating, 1001)
          assert(c.admit(read, env, Source.Local).isLeft, s"$era: every check refuses it")
          assert(
            c.reapply(c.heldAsValidated(read, env), env).isRight,
            s"$era: reapplyTx does not verify it"
          )
        case _: DijkstraLedger => fail(s"$era: a Dijkstra ledger")
    }
  }

  /** A transaction of `parts` that every check refuses (its signature over other bytes) is refused
    * by `l` 's `applyTx`, and applied again once held as validated, without the static checks.
    */
  private def reappliedEarlier[E <: EraTag](
      l: EarlierPoolLedger[E],
      parts: Block.Transaction,
      env: MempoolEnv,
      era: Era
  ): Unit =
    val read = l.readOf(parts)
    val judged = EarlierPoolEnv.of(env, 1001, l.era)
    assert(
      l.admit(read, judged, Source.Local) match {
        case Left(Rejection.EarlierRefused(_, _)) => true
        case _                                    => false
      },
      s"$era: every check refuses it"
    )
    assert(
      l.reapply(EarlierPools.heldAsValidated(l)(read, judged), judged).isRight,
      s"$era: reapplying does not verify it"
    )

  /** The pointers of the stake credentials registered in the pool's ledger. */
  private def pointers(s: MempoolState): Set[xyz.kd5ujc.scarab.ledger.Ptr] = s.current match
    case Right(l: EarlierPoolLedger[e]) => ptrs(l)
    case other                          => fail(s"not a ledger before Conway: $other")

  private def ptrs[E <: EraTag](l: EarlierPoolLedger[E]): Set[xyz.kd5ujc.scarab.ledger.Ptr] =
    l.eraOf match
      case LedgerMempoolEra.SShelley => l.ls.cert.dState.accounts.ptrs.keySet.toSet
      case LedgerMempoolEra.SAllegra => l.ls.cert.dState.accounts.ptrs.keySet.toSet
      case LedgerMempoolEra.SMary    => l.ls.cert.dState.accounts.ptrs.keySet.toSet
      case LedgerMempoolEra.SAlonzo  => l.ls.cert.dState.accounts.ptrs.keySet.toSet
      case LedgerMempoolEra.SBabbage => l.ls.cert.dState.accounts.ptrs.keySet.toSet

  /** The ledger state of the pool's ledger after its transactions, before Conway. */
  private def stateOf(pool: MempoolState): Option[Any] = pool.current match
    case Right(l: EarlierPoolLedger[?]) => Some(l.ls)
    case _                              => None

  shelleyBased.foreach { era =>
    test(
      s"$era: a registration held second gets the pointer of transaction index 0, as every held one"
    ) {
      // `mkMempoolEnv` applies every transaction of the mempool at `ledgerIx = minBound`
      // (Shelley/API/Mempool.hs:363-377, cardano-ledger f649f975), and DELEGS makes the pointer of
      // a registration of it (Delegs.hs:194-197)
      val registration =
        4 -> (head(4, 1) ++ head(4, 2) ++ head(0, 0) ++ head(4, 2) ++ head(0, 0) ++
          bstr(Bytes(Vector.fill(28)(0x5a.toByte))))
      val (first, _) = payment(era, i = 1)
      val (second, _) = payment(era, i = 2, extra = Vector(registration), paid = 97 * ada)
      val held = Vector(first, second).foldLeft(pool(era)) { (s, raw) =>
        s.add(Submission(era.index, raw), translating, Source.Local)
          .fold(r => fail(r.message), _._1)
      }
      val expected = Set(xyz.kd5ujc.scarab.ledger.Ptr(BigInt(1001), BigInt(0), BigInt(0)))
      assertEquals(pointers(held), expected, "admitted")
      val (synced, dropped) = held.sync(held.base, 1000, translating)
      assertEquals(dropped, Vector.empty)
      assertEquals(pointers(synced), expected, "revalidated")
      assertEquals(synced.entries.map(_.ticket), Vector(1L, 2L), "the tickets keep their order")
    }
  }

  // ---- the era pool held to the flat one it replaced (#85, stage 5, slice 12), as recorded

  /** A tip early in epoch 5, the epoch of the suite's states and of its update proposal. */
  private val tip: BigInt = translating.geometry.firstSlot(5) + 9

  shelleyBased.foreach { era =>
    recordedTest(
      s"admits-$era",
      s"$era: the era pool admits and revalidates as the flat one did, the ledger state as recorded after each"
    ) {
      // a payment with an update proposal (PPUP reads and writes the governance state, which the
      // pool holds of the node's record and writes back), then one with a stake registration
      val registration =
        4 -> (head(4, 1) ++ head(4, 2) ++ head(0, 0) ++ head(4, 2) ++ head(0, 0) ++
          bstr(Bytes(Vector.fill(28)(0x6b.toByte))))
      val raws = Vector(
        payment(era, i = 1, extra = Vector(update))._1,
        payment(era, i = 2, extra = Vector(registration), paid = 97 * ada)._1
      )
      // judged in the state's epoch, as a pool's ledger ticked to the slot after its tip is: the
      // update proposes for it, and the era's PPUP takes the slot's epoch (`epochFromSlot`) where
      // the flat one took the state's
      val start = MempoolState.empty(Right(ledger(era)), tip, None)
      val (held, eraStates) = raws.foldLeft((start, Vector.empty[Option[Any]])) {
        case ((s, out), raw) =>
          s.add(Submission(era.index, raw), translating, Source.Local) match
            case Right((next, _)) => (next, out :+ stateOf(next))
            case Left(_)          => (s, out :+ None)
      }
      assert(eraStates.forall(_.isDefined), s"$era: both admitted")
      recordedAs(
        s"$era",
        eraStates.map(_.fold("-")(xyz.kd5ujc.scarab.ledger.era.FlatRuleCells.value))
      )
      // revalidated on the same base, under each build: the flat pool reapplied without the static
      // checks
      Vector(translating, redecoding).foreach { env =>
        val (synced, dropped) = held.sync(held.base, tip, env)
        assertEquals(dropped, Vector.empty, s"$era: none dropped")
        recordedAs(
          s"$era revalidated",
          Vector(
            stateOf(synced).fold("-")(xyz.kd5ujc.scarab.ledger.era.FlatRuleCells.value)
          )
        )
      }
    }
  }

  test(
    "a held transaction applied again at a later slot: Alonzo's validated again in full under the Leios build, as its reapplyValidatedTx does"
  ) {
    // held as validated at the slot after `tip` with a signature over other bytes, then applied
    // again at the slot after `tip + 1`: 11.1's `reapplyTx` skips the static checks in every era;
    // `reapplyValidatedTx` (11.2, Leios) does too under the same major version, but Alonzo's
    // `internalReapplyValidatedTx` validates in full at another slot than the validation's
    // (`Alonzo.hs:96-115`, cardano-ledger f649f975), so the witness check refuses it there; the
    // flat pool reapplied every era without the static checks
    shelleyBased.foreach { era =>
      val (_, parts) = payment(era, forged = true)
      val l = ledger(era) match
        case e: EarlierPoolLedger[?] => e
        case other                   => fail(s"not a ledger before Conway: $other")
      val entry = l.entry(parts, 1L, translating, tip)
      val held = MempoolState.empty(Right(l), tip, None).holding(Vector(entry), ticket = 2L)
      val (_, keptByTranslating) = held.sync(Right(l), tip + 1, translating)
      assertEquals(keptByTranslating, Vector.empty, s"$era under 11.1")
      val (_, droppedByLeios) = held.sync(Right(l), tip + 1, redecoding)
      era match
        case Era.Alonzo =>
          assert(
            droppedByLeios.map(_._2) match {
              case Vector(Rejection.EarlierRefused(_, _)) => true
              case _                                      => false
            },
            s"$era under the Leios build: $droppedByLeios"
          )
        case _ => assertEquals(droppedByLeios, Vector.empty, s"$era under the Leios build")
    }
  }

  /** A ledger of `era` as [[ledger]], its maximum transaction size `maxTxSize`. */
  private def small[E <: EraTag](era: LedgerMempoolEra[E], major: Int, maxTxSize: BigInt)(using
      ShelleyBasedEra[E]
  ): EarlierPoolLedger[E] =
    val nes = NativeRules.stateUnder[E](
      TestLedger.params(major).copy(maxTxSize = maxTxSize),
      (1 to 2).toVector.map(i => txIn(i) -> funds)
    )
    EarlierPools.ledger(era, nes)

  shelleyBased.foreach { era =>
    recordedTest(
      s"max-size-$era",
      s"$era: a transaction over the maximum size is refused by the era's measure, as the flat pool refused it (recorded)"
    ) {
      val (raw, _) = payment(era)
      val l: PoolLedger = era match
        case Era.Shelley => small[Shelley](LedgerMempoolEra.SShelley, 2, 50)
        case Era.Allegra => small[Allegra](LedgerMempoolEra.SAllegra, 3, 50)
        case Era.Mary    => small[Mary](LedgerMempoolEra.SMary, 4, 50)
        case Era.Alonzo  => small[Alonzo](LedgerMempoolEra.SAlonzo, 5, 50)
        case Era.Babbage => small[Babbage](LedgerMempoolEra.SBabbage, 7, 50)
        case other       => fail(s"$other")
      val refused = MempoolState
        .empty(Right(l), tip, None)
        .add(Submission(era.index, raw), translating, Source.Local)
      val answered: String = refused match
        case Left(r @ Rejection.EarlierRefused(_, _)) => reply(r, era)
        case other                                    => fail(s"$era: $other")
      recordedAs(s"$era", Vector("B:" + xyz.kd5ujc.scarab.ledger.FlatRecording.digest(answered)))
    }
  }

  test(
    "a Conway transaction kept across a rollback into Babbage keeps its ticket's reference-script charge, and the next submission waits"
  ) {
    // admitted in Conway spending an output with a reference script of `size` bytes (its second
    // measure), then decoded again in Babbage across the rollback (11.2, Leios): the ticket keeps its
    // measure (`Mempool/Impl/Common.hs:517-518`, ouroboros-consensus 808e4005), so the pool, whose
    // Babbage capacity has no reference-script bytes, is over it there and the next submission waits
    // for room (`Mempool/Update.hs:240-248`, ouroboros-consensus 2416493b)
    val size = 1000
    val (scriptOutput, _) = TxKit.tx(
      Vector(txIn(1)),
      Vector(bob.address() -> (99 * ada)),
      ada,
      Vector(alice),
      referenceScript = Some(
        xyz.kd5ujc.scarab.ledger.ScriptKind.PlutusV2 -> Bytes(Vector.fill(size)(1.toByte))
      )
    )
    val script = MempoolState
      .read(
        Submission(Era.Conway.index, scriptOutput),
        ReferenceBuild.Release11_1
      )
      .fold(
        r => fail(r.message),
        {
          case MempoolState.Read.Decoded(InEra.InConway(r)) =>
            xyz.kd5ujc.scarab.ledger.era.StoredTxOut.conway.toStored(r.tx.body.outputs.head.value)
          case other => fail(s"unexpected read: $other")
        }
      )
    val conway = TxKit.ledger(1)
    val withScript = conway.withUtxo(conway.utxo.updated(txIn(50), script))
    val (spend, id) =
      TxKit.tx(Vector(txIn(50)), Vector(alice.address() -> (89 * ada)), 10 * ada, Vector(bob))
    val (held, entry) = MempoolState
      .empty(Right(withScript), tip, None)
      .add(Submission(Era.Conway.index, spend), redecoding, Source.Local)
      .fold(r => fail(r.message), identity)
    assertEquals((entry.id, entry.refScriptBytes), (id, size.toLong))
    given ShelleyBasedEra[Babbage] = ShelleyBasedEra.SBabbage
    val babbage = EarlierPools.ledger(
      LedgerMempoolEra.SBabbage,
      NativeRules.stateIn[Babbage](
        7,
        Vector(txIn(50) -> script) ++ (2 to 3).toVector.map(i => txIn(i) -> funds)
      )
    )
    val (rolledBack, dropped) = held.sync(Right(babbage), tip, redecoding)
    assertEquals(dropped, Vector.empty, "the transaction applies in Babbage")
    assertEquals(
      rolledBack.entries.map(e => (e.era, e.ticket)),
      Vector(Era.Babbage -> entry.ticket)
    )
    // `GetMeasures`: the ticket's charge, over a capacity of no reference-script bytes
    val measured = LocalMonitor.snapshot(rolledBack)
    assertEquals(measured.txs.map(_.measure.refScriptsBytes), Vector(size.toLong))
    assertEquals(measured.capacity.refScriptsBytes, 0L)
    assertEquals(rolledBack.used.refScriptsBytes, size.toLong)
    // the next submission waits for room, in that component
    val (next, _) = payment(Era.Babbage, i = 2)
    rolledBack.add(Submission(Era.Babbage.index, next), redecoding, Source.Local) match
      case Left(full: Rejection.Full) =>
        assertEquals(full.dimension, xyz.kd5ujc.scarab.ledger.CapacityDimension.RefScriptBytes)
      case other => fail(s"not waiting for room: $other")
  }

  // ---- a real hard fork, the two revalidations, and a peer's earlier-era transaction

  test("a hard fork in the tick brings the held transactions into the new era: Babbage to Conway") {
    given ShelleyBasedEra[Babbage] = ShelleyBasedEra.SBabbage
    val nes = NativeRules.stateIn[Babbage](7, (1 to 2).toVector.map(i => txIn(i) -> funds))
    // the definite update of the next boundary is to Conway's version: the chain enters Conway there
    val gov = nes.es.ls.utxo.gov
    val utxo = nes.es.ls.utxo.copy[Babbage](gov =
      gov.copy(futurePParams =
        FuturePParams.DefinitePParamsUpdate(gov.curPParams.copy(protocolMajor = BigInt(9)))
      )
    )
    val forking =
      nes.copy[Babbage](es = nes.es.copy[Babbage](ls = nes.es.ls.copy[Babbage](utxo = utxo)))
    val boundary = translating.geometry.firstSlot(nes.epoch.toBigInt + 1)
    def at(tip: BigInt) =
      PoolLedger
        .ticked(
          EraNes.InEra(ShelleyBasedEra.SBabbage, forking),
          0L,
          Some(tip),
          translating,
          NativeRules.transition
        )
        .fold(f => fail(f.toString), identity)
    val before = at(boundary - 2)
    assertEquals(before.map(_.era), Right(Era.Babbage), "the slot before the boundary")
    val (raw, parts) = payment(Era.Babbage)
    val held = MempoolState
      .empty(before, boundary - 2, None)
      .add(Submission(Era.Babbage.index, raw), translating, Source.Local)
      .fold(r => fail(r.message), _._1)
    val after = at(boundary - 1)
    assertEquals(after.map(_.era), Right(Era.Conway), "the boundary's slot, translated")
    Vector(translating, redecoding).foreach { env =>
      val (moved, dropped) = held.sync(after, boundary - 1, env)
      assertEquals(dropped, Vector.empty)
      assertEquals(
        moved.entries.map(e => (e.id, e.era, e.ticket)),
        Vector((parts.id, Era.Conway, 1L))
      )
      assertEquals(
        LocalMonitor.snapshot(moved).txs.map(_.tx),
        Vector(LocalMonitor.wrapTx(Era.Conway, raw))
      )
    }
  }

  test(
    "a held transaction brought into a new era is applied again without the static checks under 11.1, with every check under the Leios build"
  ) {
    // held in Babbage with a signature over other bytes, as no admission would take it: only the
    // full validation of a re-decoded transaction checks the signature again
    val (_, parts) = payment(Era.Babbage, forged = true)
    val entry = earlier[Babbage](LedgerMempoolEra.SBabbage, 7).entry(parts, 1L, translating, 1000)
    val state = pool(Era.Babbage).holding(Vector(entry), ticket = 2L)
    val (translated, kept) = state.sync(Right(ledger(Era.Conway)), 1000, translating)
    assertEquals(kept, Vector.empty, "11.1 reapplies it: the signature is a static check")
    assertEquals(translated.entries.map(_.era), Vector(Era.Conway))
    // held as validated across the crossing (`translateValidatedTxBabbageToConwayWrapper`), in
    // Conway's types, and applied again without the static checks at the next revalidation
    translated.entries.map(_.held) match
      case Vector(Held.InConway(held)) =>
        assertEquals(held.read.id, entry.id)
        assertEquals(held.validated.tx, held.read.tx)
      case other => fail(s"not held in Conway's types: $other")
    val (again, droppedAgain) = translated.sync(Right(ledger(Era.Conway)), 1000, translating)
    assertEquals((again.entries.map(_.id), droppedAgain), (Vector(entry.id), Vector.empty))
    val (redecoded, dropped) = state.sync(Right(ledger(Era.Conway)), 1000, redecoding)
    assertEquals(redecoded.entries, Vector.empty)
    dropped match
      case Vector(
            (`entry`, Rejection.ConwayRefused(_, _))
          ) =>
        ()
      case other => fail(s"the Leios build must refuse it again: $other")
  }

  test(
    "a peer's transaction of an earlier era reaches a Conway pool, held and offered as Conway's"
  ) {
    val (babbage, parts) = payment(Era.Babbage, i = 1)
    for
      pool <- Mempool
        .create[IO](Right(ledger(Era.Conway)), 1000, translating, None, MempoolEvents.none[IO])
      sink = pool.sink(failure => IO(fail(s"unexpected fatal: $failure")))
      _ <- sink.submit(Vector(EraTx(Era.Babbage, babbage)))
      offered <- pool.source.after(0L, 10)
      body <- pool.source.bodies(offered.map(h => h.id -> h.ticket)).map(_.headOption)
    yield
      assertEquals(offered.map(h => (h.id, h.era)), Vector(parts.id -> Era.Conway))
      assertEquals(body, Some(EraTx(Era.Conway, babbage)))
  }

  test(
    "a peer's transaction keeps the era it is sent in: under 11.1 a Babbage pool holds a Babbage one and refuses a Conway one its era reads"
  ) {
    // the combinator matches a transaction in the era it names before any injection, and one of a
    // later era than the ledger's is a mismatch (`matchPolyTx'`, `HardFork/Combinator/InjectTxs.hs:60-82`,
    // ouroboros-consensus 82ecba32), though Babbage reads these bytes
    val (conway, _) = payment(Era.Conway, i = 1)
    val (babbage, parts) = payment(Era.Babbage, i = 2)
    for
      log <- Ref.of[IO, Vector[MempoolEvent]](Vector.empty)
      pool <- Mempool.create[IO](
        Right(ledger(Era.Babbage)),
        1000,
        translating,
        None,
        event => log.update(_ :+ event)
      )
      sink = pool.sink(failure => IO(fail(s"unexpected fatal: $failure")))
      _ <- sink.submit(Vector(EraTx(Era.Conway, conway), EraTx(Era.Babbage, babbage)))
      offered <- pool.source.after(0L, 10)
      events <- log.get
    yield
      assertEquals(
        offered.map(h => (h.id, h.era)),
        Vector(parts.id -> Era.Babbage),
        "the Babbage one is held and offered as Babbage's"
      )
      assertEquals(
        events.collect { case MempoolEvent.Rejected(_, reason, _, _) => reason },
        Vector(Rejection.WrongEra(Era.Conway.index, Era.Babbage)),
        "the Conway one is refused with the era mismatch"
      )
  }

  import DijkstraRelayCapture.{
    dijkstraChain,
    dijkstraSetup,
    dijkstraSubmitted,
    dijkstraTip,
    dijkstraTxId,
    firstDijkstra,
    paymentBlock,
    recordedId
  }

  private lazy val dijkstraStates: IO[Vector[MirrorState]] =
    val rules = new MirrorRules[IO](
      dijkstraSetup.praos,
      dijkstraSetup.globals,
      dijkstraSetup.byronRules,
      dijkstraSetup.handOver,
      dijkstraSetup.byronHistory,
      PlutusBackend.default
    )
    dijkstraChain.foldLeftM(Vector(dijkstraSetup.mirrorStart)) { case (acc, (hdr, raw)) =>
      Handle
        .allow[NodeError](rules(acc.last, hdr, raw).map(acc :+ _))
        .rescue(e => IO(fail(e.message)))
    }
  private def relayOverWire(
      sender: Mempool[IO],
      receiver: Mempool[IO],
      expected: Vector[Bytes],
      customSource: Option[TxSubmissionClient.Source[IO]] = None,
      customSink: Option[TxSubmissionServer.Sink[IO]] = None
  ): IO[Unit] =
    val fatal: xyz.kd5ujc.scarab.node.Fatal => IO[Unit] =
      f => IO(fail(s"unexpected fatal: $f"))
    val source = customSource.getOrElse(sender.source)
    val sink = customSink.getOrElse(receiver.sink(fatal))
    Resource
      .eval(Bearer.inMemory[IO]())
      .flatMap { (cEnd, sEnd) =>
        (
          Mux.resource(cEnd, Set(4), Mux.Config(role = Mux.Role.Initiator)),
          Mux.resource(sEnd, Set(4), Mux.Config(role = Mux.Role.Responder))
        ).tupled
      }
      .use { (clientMux, serverMux) =>
        for
          c <- Handle
            .allow[NetworkError](clientMux.channel(4))
            .rescue(e => IO.raiseError(RuntimeException(e.message)))
          s <- Handle
            .allow[NetworkError](serverMux.channel(4, Mux.Role.Responder))
            .rescue(e => IO.raiseError(RuntimeException(e.message)))
          _ <- (
            Resource.make(
              Handle
                .allow[NetworkError](TxSubmissionClient.run(c, source))
                .rescue(e => IO.raiseError(RuntimeException(e.message)))
                .start
            )(_.cancel),
            Resource.make(
              Handle
                .allow[NetworkError](TxSubmissionServer.run(s, sink))
                .rescue(e => IO.raiseError(RuntimeException(e.message)))
                .start
            )(_.cancel)
          ).tupled.use { (cFiber, sFiber) =>
            val earlyExit = IO
              .race(cFiber.joinWithNever, sFiber.joinWithNever)
              .flatMap {
                case Left(()) =>
                  IO.raiseError(RuntimeException("TxSubmissionClient exited early"))
                case Right(()) =>
                  IO.raiseError(RuntimeException("TxSubmissionServer exited early"))
              }
            IO.race(
              earlyExit,
              receiver.awaitChange(st => !expected.forall(st.contains)).timeout(5.seconds)
            ).void
          }
        yield ()
      }

  test("Mempool.add with no ledger returns NoLedger rather than guessing Conway") {
    val (raw, _) = payment(Era.Shelley)
    val emptyState = MempoolState.empty(Left(ConwayView.Unavailable.InByron), BigInt(-1), None)
    assertEquals(
      emptyState.add(raw, translating, Source.Local),
      Left(Rejection.NoLedger(ConwayView.Unavailable.InByron))
    )
    assertEquals(
      emptyState.add(Bytes.empty, translating, Source.Local),
      Left(Rejection.NoLedger(ConwayView.Unavailable.InByron))
    )
    for
      pool <- Mempool.create[IO](
        Left(ConwayView.Unavailable.InByron),
        BigInt(-1),
        translating,
        None,
        MempoolEvents.none[IO]
      )
      res <- pool.add(raw, Source.Local)
      emptyRes <- pool.add(Bytes.empty, Source.Local)
    yield
      assertEquals(res, Left(Rejection.NoLedger(ConwayView.Unavailable.InByron)))
      assertEquals(emptyRes, Left(Rejection.NoLedger(ConwayView.Unavailable.InByron)))
  }

  test("TxSubmission2.eraCodec under Leios build carries Dijkstra alongside Shelley..Conway") {
    val leiosReader = RelayedTransactions.of(ReferenceBuild.Leios)
    val leiosCodec = TxSubmission2.eraCodec(leiosReader)
    val etx = EraTx(Era.Dijkstra, dijkstraSubmitted)
    val tid = EraTxId(Era.Dijkstra, dijkstraTxId)
    assertEquals(leiosCodec.bodyId(etx), Right(tid))
    // Production reader enforces pre-Alonzo 3-member envelope framing in Allegra and Mary.
    val fourMember = Bytes(Vector(0x84, 0xa0, 0xa0, 0xf5, 0xf6).map(_.toByte))
    assertEquals(
      leiosReader.body(fourMember, Era.Allegra),
      Left(ProtocolError.ExpectedConwayTransactionMembers)
    )
    assertEquals(
      leiosReader.body(fourMember, Era.Mary),
      Left(ProtocolError.ExpectedConwayTransactionMembers)
    )
    val offerMsg =
      TxSubmission2Engine.Message.ReplyIds(Vector(TxSubmission2Engine.Offer(tid, 500L)))
    val offerWire = leiosCodec
      .encode(TxSubmission2.State.Ids(true), ChainSync.Role.Client, offerMsg)
      .fold(e => fail(e.message), identity)
    assertEquals(
      leiosCodec.decodePrefix(TxSubmission2.State.Ids(true), ChainSync.Role.Client, offerWire),
      ChainSync.DecodeResult.Decoded(offerMsg, offerWire.size)
    )
    val bodyMsg = TxSubmission2Engine.Message.ReplyTxs(Vector(etx))
    val bodyWire = leiosCodec
      .encode(TxSubmission2.State.Txs, ChainSync.Role.Client, bodyMsg)
      .fold(e => fail(e.message), identity)
    assertEquals(
      leiosCodec.decodePrefix(TxSubmission2.State.Txs, ChainSync.Role.Client, bodyWire),
      ChainSync.DecodeResult.Decoded(bodyMsg, bodyWire.size)
    )
    val releaseCodec = TxSubmission2.eraCodec(RelayedTransactions.of(ReferenceBuild.Release11_1))
    Vector(
      ("82039f8201d8184183ff", Cbor.Error.UnexpectedEnd),
      ("82039f8201d81840ff", Cbor.Error.UnexpectedEnd),
      ("82039f8201d8184141ff", Cbor.Error.TruncatedString)
    ).foreach { case (hex, inner) =>
      val expectedIncomplete = ChainSync.DecodeResult.Failed(
        ProtocolError.UndecodableTransaction(ProtocolError.Codec(inner))
      )
      val malformed = Bytes.fromHex(hex).toOption.get
      assertEquals(
        releaseCodec.decodePrefix(TxSubmission2.State.Txs, ChainSync.Role.Client, malformed),
        expectedIncomplete
      )
      val incMalformed = releaseCodec.incremental(TxSubmission2.State.Txs, ChainSync.Role.Client)
      val (mc1, mr1) = incMalformed.resume(incMalformed.initial, malformed.take(malformed.size - 2))
      assertEquals(mr1, ChainSync.DecodeResult.NeedMore)
      assertEquals(
        incMalformed.resume(mc1, malformed)._2,
        expectedIncomplete
      )
    }
  }

  test("Dijkstra replies use the transaction decoder of each reference build") {
    val raw = dijkstraSubmitted
    val tid = EraTxId(Era.Dijkstra, dijkstraTxId)
    assertEquals(tid.id, recordedId)
    val tx = EraTx(Era.Dijkstra, raw)
    val reply = TxSubmission2Engine.Message.ReplyTxs(Vector(tx))
    val leios = RelayedTransactions.of(ReferenceBuild.Leios)
    val wire = TxSubmission2
      .eraCodec(leios)
      .encode(TxSubmission2.State.Txs, ChainSync.Role.Client, reply)
      .fold(e => fail(e.message), identity)
    val body = leios.read(raw, Era.Dijkstra).fold(e => fail(e.message), identity)
    // The same recorded body with a Plutus V4 witness (key 8), which 11.1 does not recognise.
    def hex(s: String) = Bytes.fromHex(s).fold(e => fail(e.message), identity)
    val withV4 = hex("83") ++ body ++ hex("a108d90102814100f6")
    ReferenceBuild.values.foreach { build =>
      val reader = RelayedTransactions.of(build)
      val codec = TxSubmission2.eraCodec(reader)
      assertEquals(codec.bodyId(tx), Right(tid), build.name)
      assertEquals(
        codec.decodePrefix(TxSubmission2.State.Txs, ChainSync.Role.Client, wire),
        ChainSync.DecodeResult.Decoded(reply, wire.size),
        build.name
      )
      val competing = hex("82039f8207d8184584a0a0f4f6ff")
      assertEquals(
        codec.decodePrefix(TxSubmission2.State.Txs, ChainSync.Role.Client, competing),
        ChainSync.DecodeResult.Failed(
          ProtocolError.UndecodableTransaction(
            LedgerDecodeError.MissingKeys(DecodeField.TransactionBody, Set(0, 1, 2))
          )
        ),
        build.name
      )
      // Minimal top and sub bodies, with key 8 in the sub witness and tagged auxiliary data.
      val withAux = hex("83a3008001800200a0d90103a105814100")
      val auxReply = TxSubmission2Engine.Message.ReplyTxs(Vector(EraTx(Era.Dijkstra, withAux)))
      val auxWire = hex("82039f8207d81851") ++ withAux ++ hex("ff")
      assertEquals(
        codec.decodePrefix(TxSubmission2.State.Txs, ChainSync.Role.Client, auxWire),
        ChainSync.DecodeResult.Decoded(auxReply, auxWire.size),
        build.name
      )
      val nested = hex("83a4008001800200178183a200800180a108d90102814100f6a0d90103a105814100")
      val nestedMsg = TxSubmission2Engine.Message.ReplyTxs(Vector(EraTx(Era.Dijkstra, nested)))
      val nestedWire =
        hex("82039f8207d81858") ++ Bytes(Vector(nested.size.toByte)) ++ nested ++ hex("ff")
      val expectedNested = build match
        case ReferenceBuild.Release11_1 =>
          ChainSync.DecodeResult.Failed(
            ProtocolError.UndecodableTransaction(
              LedgerDecodeError.UnknownKey(DecodeField.WitnessSet, 8)
            )
          )
        case _ => ChainSync.DecodeResult.Decoded(nestedMsg, nestedWire.size)
      assertEquals(
        codec.decodePrefix(TxSubmission2.State.Txs, ChainSync.Role.Client, nestedWire),
        expectedNested,
        build.name
      )
      val expected = build match
        case ReferenceBuild.Release11_1 =>
          Left(
            ProtocolError.UndecodableTransaction(
              LedgerDecodeError.UnknownKey(DecodeField.WitnessSet, 8)
            )
          )
        case ReferenceBuild.Release11_2 | ReferenceBuild.Leios | ReferenceBuild.Release12_0 =>
          Right(body)
      assertEquals(reader.read(withV4, Era.Dijkstra), expected, build.name)
    }
  }

  test("Dijkstra metadata chunk and refusal cases from the three native transaction readers") {
    def hex(s: String) = Bytes.fromHex(s).fold(e => fail(e.message), identity)
    val body = hex("a3008001800200")
    val nested = "83a3008001800200a0a1005f5f4100ffff"
    val strictChunk = ProtocolError.Codec(Cbor.Error.InvalidStringChunk)
    val wire = hex("82039f8207d81851" + nested + "ff")
    ReferenceBuild.values.foreach { build =>
      val reader = RelayedTransactions.of(build)
      val codec = TxSubmission2.eraCodec(reader)
      def verdict(input: Bytes) =
        codec.decodePrefix(TxSubmission2.State.Txs, ChainSync.Role.Client, input)
      val tx = EraTx(Era.Dijkstra, hex(nested))
      val reply = TxSubmission2Engine.Message.ReplyTxs(Vector(tx))
      val expected =
        if build == ReferenceBuild.Release11_1 then ChainSync.DecodeResult.Decoded(reply, wire.size)
        else ChainSync.DecodeResult.Failed(strictChunk)
      assertEquals(verdict(wire), expected, build.name)
      if build == ReferenceBuild.Release11_1 then
        assertEquals(reader.read(tx.original, Era.Dijkstra), Right(body))
        assertEquals(
          codec.bodyId(tx),
          Right(
            EraTxId(
              Era.Dijkstra,
              hex("36fdff68dfe3660f1ceea60f018a0fd7a83da13def229108794c397a879b0436")
            )
          )
        )
        // Subtransaction auxiliary bytes contribute to the enclosing transaction's original body hash.
        val innerBody = hex("a4008001800200178183a200800180a0a1005f5f4100ffff")
        val subTx = EraTx(Era.Dijkstra, hex("83") ++ innerBody ++ hex("a0f6"))
        assertEquals(reader.read(subTx.original, Era.Dijkstra), Right(innerBody))
        assertEquals(
          codec.bodyId(subTx),
          Right(
            EraTxId(
              Era.Dijkstra,
              hex("4678057e0464635c89267db33f49acb0d2ca36ca3b4fe77f753c7c1eb19c3c16")
            )
          )
        )
        assertEquals(
          reader.read(hex("83a3008001800200a0a10081a15f5f4100ffff5f5f4101ffff"), Era.Dijkstra),
          Right(body)
        )
        Vector(
          "83a3008001800200a0a1005f5f5f4100ffffff",
          "83a3008001800200a0d90103a105815f5f4100ffff"
        ).foreach(input => assertEquals(reader.read(hex(input), Era.Dijkstra), Left(strictChunk)))
      Vector(
        "82039f8207d8185183a3008001800200a0d90103a106814100ff" -> LedgerDecodeError.UnknownKey(
          DecodeField.AuxiliaryData,
          6
        ),
        "82039f8207d8185183a4008001800200178184a0a0f6f6a0f6ff" -> LedgerDecodeError.MissingKeys(
          DecodeField.TransactionBody,
          Set(0, 1)
        ),
        "82039f8207d8184684a0a0f4f600ff" -> LedgerDecodeError.MissingKeys(
          DecodeField.TransactionBody,
          Set(0, 1, 2)
        )
      ).foreach { (input, cause) =>
        assertEquals(
          verdict(hex(input)),
          ChainSync.DecodeResult.Failed(ProtocolError.UndecodableTransaction(cause)),
          build.name
        )
      }
    }
  }

  test("Dijkstra framing and field errors precede witness annotations on each native build") {
    def hex(s: String) = Bytes.fromHex(s).fold(e => fail(e.message), identity)
    val body = "a3008001800200"
    val duplicate = "a10482182a182a"
    def refused(e: LedgerDecodeError): ProtocolError = ProtocolError.UndecodableTransaction(e)
    val cases = Vector(
      (
        "83" + body + duplicate + "f6",
        refused(LedgerDecodeError.DuplicateElement(DecodeField.Datums))
      ),
      ("83" + body + duplicate + "f600", ProtocolError.Codec(Cbor.Error.TrailingBytes)),
      (
        "83a4008001800200178184a200800180" + duplicate + "f6f6a0f6",
        refused(LedgerDecodeError.ArrayLength(DecodeField.SubTransaction, 3, 4))
      ),
      (
        "83" + body + duplicate + "d90103a106814100",
        refused(LedgerDecodeError.UnknownKey(DecodeField.AuxiliaryData, 6))
      ),
      ("84" + body + duplicate + "f4f6", refused(LedgerDecodeError.InvalidFlagSubmitted))
    )
    ReferenceBuild.values.foreach { build =>
      val codec = TxSubmission2.eraCodec(RelayedTransactions.of(build))
      val annotated = build match
        case ReferenceBuild.Leios | ReferenceBuild.Release12_0       => true
        case ReferenceBuild.Release11_1 | ReferenceBuild.Release11_2 => false
      val first = "83a200800180" + duplicate + "f6"
      def guarded(map: String) = "83a3008001801818" + map + "a0f6"
      val single = "83a40080018002001781"
      val pair = "83a40080018002001782"
      val empty = refused(LedgerDecodeError.Empty(DecodeField.RequiredTopLevelGuards))
      val repeatedGuard = refused(
        LedgerDecodeError.DuplicateElement(
          DecodeField.RequiredTopLevelGuards / DecodeSite.Qualifier.Key
        )
      )
      val datum = refused(LedgerDecodeError.DuplicateElement(DecodeField.Datums))
      val trailing = ProtocolError.Codec(Cbor.Error.TrailingBytes)
      val credential = "8200581c" + "00" * 28 + "f6"
      val top = "83a5008001800200"
      val subField = "1781" + first
      val guardField = "1818a0"
      val guards = Vector(
        (top + subField + guardField + "a0f6", empty),
        (
          top + guardField + subField + "a0f6",
          if annotated then datum else empty
        ),
        (
          pair + first + guarded("a0") + "a0f6",
          if annotated then datum else empty
        ),
        (single + guarded("a0") + "a0f6", empty),
        (
          single + guarded("a0") + "a0f600",
          if annotated then trailing else empty
        ),
        (single + guarded("a2" + credential * 2) + "a0f6", repeatedGuard),
        (
          single + guarded("a2" + credential * 2) + "a0f600",
          if annotated then trailing else repeatedGuard
        )
      )
      (cases ++ guards).foreach { (raw, cause) =>
        val tx = hex(raw)
        val wire = hex("82039f8207d818") ++ Bytes(head(2, tx.size)) ++ tx ++ hex("ff")
        assertEquals(
          codec.decodePrefix(TxSubmission2.State.Txs, ChainSync.Role.Client, wire),
          ChainSync.DecodeResult.Failed(cause),
          build.name
        )
      }
    }
  }

  test("the 11.1 wire reader traverses deeply nested metadata on a small stack") {
    def hex(s: String) = Bytes.fromHex(s).fold(e => fail(e.message), identity)
    val raw =
      hex("83a3008001800200a0a100") ++ Bytes(Vector.fill(12000)(0x81.toByte)) ++ hex("5f5f4100ffff")
    val wire = hex("82039f8207d818") ++ Bytes(head(2, raw.size)) ++ raw ++ hex("ff")
    val codec = TxSubmission2.eraCodec(RelayedTransactions.of(ReferenceBuild.Release11_1))
    val got = xyz.kd5ujc.scarab.ledger.PreprodDeepTx
      .onSmallStack(codec.decodePrefix(TxSubmission2.State.Txs, ChainSync.Role.Client, wire))
    val reply = TxSubmission2Engine.Message.ReplyTxs(Vector(EraTx(Era.Dijkstra, raw)))
    assertEquals(got, ChainSync.DecodeResult.Decoded(reply, wire.size))
  }

  test("end-to-end NtN TxSubmission2 relay admits transactions in every Shelley-based era") {
    dijkstraStates.flatMap { states =>
      val sameEraTests = eras.traverse_ { era =>
        val (raw, parts) = payment(era)
        for
          sender <- Mempool
            .create[IO](Right(ledger(era)), 1000, translating, None, MempoolEvents.none[IO])
          receiver <- Mempool
            .create[IO](Right(ledger(era)), 1000, translating, None, MempoolEvents.none[IO])
          _ <- sender.add(raw, Source.Local).map(r => assertEquals(r, Right(parts.id)))
          _ <- relayOverWire(sender, receiver, Vector(parts.id))
          snap <- receiver.snapshot
        yield
          assertEquals(snap.entries.map(_.era), Vector(era), s"$era relayed era")
          assertEquals(snap.entries.map(_.id), Vector(parts.id), s"$era relayed id")
      }
      val tip = dijkstraTip(paymentBlock - 1)
      val tr = dijkstraSetup.praos.forks.transition(dijkstraSetup.praos.geometry.k)
      val dEnv = MempoolEnv(
        dijkstraSetup.globals,
        dijkstraSetup.praos.geometry,
        PlutusBackend.default.evaluator,
        PlutusBackend.default.decoder,
        clock = Some(era => dijkstraSetup.txClock.at(states(paymentBlock), era, tip.slot + 1))
      )
      val dLedger = PoolLedger.at(states(paymentBlock), Some(tip), dEnv, tr) match
        case Right(Right(l)) => l
        case other           => fail(s"unexpected Dijkstra ledger: $other")
      val dijkstraRelay = for
        sender <- Mempool
          .create[IO](Right(dLedger), tip.slot, dEnv, None, MempoolEvents.none[IO])
        receiver <- Mempool
          .create[IO](Right(dLedger), tip.slot, dEnv, None, MempoolEvents.none[IO])
        _ <- sender
          .add(dijkstraSubmitted, Source.Local)
          .map(r => assertEquals(r, Right(dijkstraTxId)))
        _ <- relayOverWire(sender, receiver, Vector(dijkstraTxId))
        snap <- receiver.snapshot
      yield
        assertEquals(snap.entries.map(_.era), Vector(Era.Dijkstra))
        assertEquals(snap.entries.map(_.id), Vector(dijkstraTxId))

      sameEraTests *> dijkstraRelay
    }
  }

  test(
    "end-to-end NtN TxSubmission2 relays pre-Conway transactions into a Conway pool and deduplicates by hash"
  ) {
    val fatal: xyz.kd5ujc.scarab.node.Fatal => IO[Unit] =
      f => IO(fail(s"unexpected fatal: $f"))
    shelleyBased.traverse_ { from =>
      val (raw1, parts1) = payment(from, i = 1)
      val (raw2, parts2) = payment(from, i = 2)
      for
        sender <- Mempool
          .create[IO](Right(ledger(from)), 1000, translating, None, MempoolEvents.none[IO])
        receiver <- Mempool
          .create[IO](Right(ledger(Era.Conway)), 1000, translating, None, MempoolEvents.none[IO])
        // Pre-populate receiver with raw1 translated to Conway so cross-era known() skips it
        _ <- receiver
          .submit(Submission(from.index, raw1), Source.Local)
          .map(r => assertEquals(r, Right(parts1.id)))
        _ <- sender.add(raw1, Source.Local).map(r => assertEquals(r, Right(parts1.id)))
        _ <- sender.add(raw2, Source.Local).map(r => assertEquals(r, Right(parts2.id)))
        fetchedIds <- Ref.of[IO, Vector[Bytes]](Vector.empty)
        submittedBodies <- Ref.of[IO, Vector[EraTx]](Vector.empty)
        baseSource = sender.source
        spySource = new TxSubmissionClient.Source[IO]:
          def after(ticket: Long, max: Int) = baseSource.after(ticket, max)
          def awaitAfter(ticket: Long) = baseSource.awaitAfter(ticket)
          def bodies(requests: Vector[(Bytes, Long)]) =
            fetchedIds.update(_ ++ requests.map(_._1)) *> baseSource.bodies(requests)
          def reader = baseSource.reader
        baseSink = receiver.sink(fatal)
        spySink = new TxSubmissionServer.Sink[IO]:
          def reader = baseSink.reader
          def known(id: Bytes) = baseSink.known(id)
          def submit(originals: Vector[EraTx])(using cats.mtl.Raise[IO, NetworkError]) =
            submittedBodies.update(_ ++ originals) *> baseSink.submit(originals)
        _ <- relayOverWire(
          sender,
          receiver,
          Vector(parts1.id, parts2.id),
          Some(spySource),
          Some(spySink)
        )
        snap <- receiver.snapshot
        gotFetched <- fetchedIds.get
        gotSubmitted <- submittedBodies.get
      yield
        assertEquals(snap.entries.map(_.era), Vector(Era.Conway, Era.Conway))
        assertEquals(snap.entries.map(_.id), Vector(parts1.id, parts2.id))
        assertEquals(gotFetched, Vector(parts2.id), s"$from known() must suppress fetch of parts1")
        assertEquals(
          gotSubmitted,
          Vector(EraTx(from, raw2)),
          s"$from only unseen transaction crosses wire"
        )
    }
  }

  test(
    "end-to-end NtN TxSubmission2 relays Conway transaction into a Dijkstra pool under Leios build"
  ) {
    dijkstraStates.flatMap { states =>
      val tr = dijkstraSetup.praos.forks.transition(dijkstraSetup.praos.geometry.k)
      def envAt(i: Int, ref: BlockRef) = MempoolEnv(
        dijkstraSetup.globals,
        dijkstraSetup.praos.geometry,
        PlutusBackend.default.evaluator,
        PlutusBackend.default.decoder,
        clock = Some(era => dijkstraSetup.txClock.at(states(i), era, ref.slot + 1))
      )
      val (last, before, conwayPool) = (1 to firstDijkstra).reverseIterator
        .map(i => i -> dijkstraTip(i - 1))
        .collectFirst(Function.unlift { (i, t) =>
          PoolLedger.at(states(i), Some(t), envAt(i, t), tr) match
            case Right(Right(l: ConwayPoolLedger)) => Some((i, t, l))
            case _                                 => None
        })
        .getOrElse(fail("no Conway ledger before Dijkstra crossing"))
      val tip = dijkstraTip(paymentBlock - 1)
      val dEnv = envAt(paymentBlock, tip)
      val dLedger = PoolLedger.at(states(paymentBlock), Some(tip), dEnv, tr) match
        case Right(Right(l)) => l
        case other           => fail(s"unexpected Dijkstra ledger: $other")
      for
        sender <- Mempool.create[IO](
          Right(conwayPool),
          before.slot,
          envAt(last, before),
          None,
          MempoolEvents.none[IO]
        )
        receiver <- Mempool.create[IO](
          Right(dLedger),
          tip.slot,
          dEnv,
          None,
          MempoolEvents.none[IO]
        )
        _ <- sender
          .add(dijkstraSubmitted, Source.Local)
          .map(r => assertEquals(r, Right(dijkstraTxId)))
        _ <- relayOverWire(sender, receiver, Vector(dijkstraTxId))
        snap <- receiver.snapshot
      yield
        assertEquals(snap.entries.map(_.era), Vector(Era.Dijkstra))
        assertEquals(snap.entries.map(_.id), Vector(dijkstraTxId))
    }
  }

  test(
    "TxSubmissionClient serves a surviving ticket across a hard fork and omits a removed ticket after readmission"
  ) {
    val eraWire = TxSubmission2.eraCodec(RelayedTransactions.of(ReferenceBuild.Release11_2))
    def put(
        ch: xyz.kd5ujc.scarab.network.MuxChannel[IO],
        st: TxSubmission2.State,
        msg: TxSubmission2Engine.Message[EraTxId, EraTx]
    ) =
      eraWire
        .encode(st, ChainSync.Role.Server, msg)
        .fold(e => IO.raiseError(RuntimeException(e.message)), ch.send)
    def take(ch: xyz.kd5ujc.scarab.network.MuxChannel[IO], st: TxSubmission2.State) =
      ch.recvPrefix(eraWire.maxMessageBytes(st))(eraWire.decodePrefix(st, ChainSync.Role.Client, _))

    val (babbageRaw, babbageParts) = payment(Era.Babbage, i = 1)
    val (babbageRaw2, babbageParts2) = payment(Era.Babbage, i = 2)
    val (conwayRaw, conwayParts) = payment(Era.Conway, i = 2)

    val forkCase = for
      mempool <- Mempool
        .create[IO](Right(ledger(Era.Babbage)), 1000, translating, None, MempoolEvents.none[IO])
      _ <- mempool.add(babbageRaw, Source.Local).map(r => assertEquals(r, Right(babbageParts.id)))
      _ <- mempool.add(babbageRaw2, Source.Local).map(r => assertEquals(r, Right(babbageParts2.id)))
      batchCalls <- Ref.of[IO, Vector[Vector[(Bytes, Long)]]](Vector.empty)
      baseSource = mempool.source
      ticketedSpy = new TxSubmissionClient.Source[IO]:
        def after(ticket: Long, max: Int) = baseSource.after(ticket, max)
        def awaitAfter(ticket: Long) = baseSource.awaitAfter(ticket)
        def bodies(requests: Vector[(Bytes, Long)]) =
          batchCalls.update(_ :+ requests) *> baseSource.bodies(requests)
        def reader = baseSource.reader
      out <- Resource
        .eval(Bearer.inMemory[IO]())
        .flatMap { (cEnd, sEnd) =>
          (
            Mux.resource(cEnd, Set(4), Mux.Config(role = Mux.Role.Initiator)),
            Mux.resource(sEnd, Set(4), Mux.Config(role = Mux.Role.Responder))
          ).tupled
        }
        .use { (clientMux, serverMux) =>
          for
            c <- Handle
              .allow[NetworkError](clientMux.channel(4))
              .rescue(e => IO.raiseError(RuntimeException(e.message)))
            s <- Handle
              .allow[NetworkError](serverMux.channel(4, Mux.Role.Responder))
              .rescue(e => IO.raiseError(RuntimeException(e.message)))
            reply <- Resource
              .make(
                Handle
                  .allow[NetworkError](TxSubmissionClient.run(c, ticketedSpy))
                  .rescue(e => IO.raiseError(RuntimeException(e.message)))
                  .start
              )(_.cancel)
              .use { cFiber =>
                val talk = for
                  _ <- take(s, TxSubmission2.State.Init)
                  _ <- put(
                    s,
                    TxSubmission2.State.Idle,
                    TxSubmission2Engine.Message.RequestIds(true, 0, 2)
                  )
                  offered <- take(s, TxSubmission2.State.Ids(true))
                  _ <- mempool.sync(Right(ledger(Era.Conway)), 1001)
                  _ <- put(
                    s,
                    TxSubmission2.State.Idle,
                    TxSubmission2Engine.Message.RequestTxs(
                      Vector(
                        EraTxId(Era.Babbage, babbageParts.id),
                        EraTxId(Era.Babbage, babbageParts2.id)
                      )
                    )
                  )
                  bodies <- take(s, TxSubmission2.State.Txs)
                yield (offered, bodies)
                IO.race(
                  cFiber.joinWithNever *> IO.raiseError[Nothing](
                    RuntimeException("TxSubmissionClient exited early")
                  ),
                  talk
                ).map(_.merge)
              }
          yield reply
        }
      calls <- batchCalls.get
    yield
      val (offered, bodies) = out
      val babbageSize =
        TxSubmission2.advertisedSize(babbageRaw.size).fold(e => fail(e.message), identity)
      val babbageSize2 =
        TxSubmission2.advertisedSize(babbageRaw2.size).fold(e => fail(e.message), identity)
      assertEquals(
        offered,
        TxSubmission2Engine.Message.ReplyIds(
          Vector(
            TxSubmission2Engine.Offer(EraTxId(Era.Babbage, babbageParts.id), babbageSize),
            TxSubmission2Engine.Offer(EraTxId(Era.Babbage, babbageParts2.id), babbageSize2)
          )
        )
      )
      assertEquals(
        calls,
        Vector(Vector(babbageParts.id -> 1L, babbageParts2.id -> 2L)),
        "single ReplyTxs resolves all tickets in one snapshot lookup"
      )
      assertEquals(
        bodies,
        TxSubmission2Engine.Message.ReplyTxs(
          Vector(EraTx(Era.Conway, babbageRaw), EraTx(Era.Conway, babbageRaw2))
        )
      )

    val readmitCase = for
      mempool <- Mempool
        .create[IO](Right(ledger(Era.Conway)), 1000, translating, None, MempoolEvents.none[IO])
      _ <- mempool.add(conwayRaw, Source.Local).map(r => assertEquals(r, Right(conwayParts.id)))
      out <- Resource
        .eval(Bearer.inMemory[IO]())
        .flatMap { (cEnd, sEnd) =>
          (
            Mux.resource(cEnd, Set(4), Mux.Config(role = Mux.Role.Initiator)),
            Mux.resource(sEnd, Set(4), Mux.Config(role = Mux.Role.Responder))
          ).tupled
        }
        .use { (clientMux, serverMux) =>
          for
            c <- Handle
              .allow[NetworkError](clientMux.channel(4))
              .rescue(e => IO.raiseError(RuntimeException(e.message)))
            s <- Handle
              .allow[NetworkError](serverMux.channel(4, Mux.Role.Responder))
              .rescue(e => IO.raiseError(RuntimeException(e.message)))
            reply <- Resource
              .make(
                Handle
                  .allow[NetworkError](TxSubmissionClient.run(c, mempool.source))
                  .rescue(e => IO.raiseError(RuntimeException(e.message)))
                  .start
              )(_.cancel)
              .use { cFiber =>
                val talk = for
                  _ <- take(s, TxSubmission2.State.Init)
                  _ <- put(
                    s,
                    TxSubmission2.State.Idle,
                    TxSubmission2Engine.Message.RequestIds(true, 0, 1)
                  )
                  offered1 <- take(s, TxSubmission2.State.Ids(true))
                  // Remove ticket 1 and readmit the same tx hash under ticket 2 before requesting body
                  _ <- mempool.removeTxsEvenIfValid(Set(conwayParts.id))
                  _ <- mempool
                    .add(conwayRaw, Source.Local)
                    .map(r => assertEquals(r, Right(conwayParts.id)))
                  _ <- put(
                    s,
                    TxSubmission2.State.Idle,
                    TxSubmission2Engine.Message.RequestTxs(
                      Vector(EraTxId(Era.Conway, conwayParts.id))
                    )
                  )
                  staleBodies <- take(s, TxSubmission2.State.Txs)
                  _ <- put(
                    s,
                    TxSubmission2.State.Idle,
                    TxSubmission2Engine.Message.RequestIds(true, 1, 1)
                  )
                  offered2 <- take(s, TxSubmission2.State.Ids(true))
                  _ <- put(
                    s,
                    TxSubmission2.State.Idle,
                    TxSubmission2Engine.Message.RequestTxs(
                      Vector(EraTxId(Era.Conway, conwayParts.id))
                    )
                  )
                  freshBodies <- take(s, TxSubmission2.State.Txs)
                yield (offered1, staleBodies, offered2, freshBodies)
                IO.race(
                  cFiber.joinWithNever *> IO.raiseError[Nothing](
                    RuntimeException("TxSubmissionClient exited early")
                  ),
                  talk
                ).map(_.merge)
              }
          yield reply
        }
    yield
      val (offered1, staleBodies, offered2, freshBodies) = out
      val conwaySize =
        TxSubmission2.advertisedSize(conwayRaw.size).fold(e => fail(e.message), identity)
      val expectedOffer = TxSubmission2Engine.Message.ReplyIds(
        Vector(
          TxSubmission2Engine.Offer(EraTxId(Era.Conway, conwayParts.id), conwaySize)
        )
      )
      assertEquals(offered1, expectedOffer)
      assertEquals(staleBodies, TxSubmission2Engine.Message.ReplyTxs(Vector.empty))
      assertEquals(offered2, expectedOffer)
      assertEquals(
        freshBodies,
        TxSubmission2Engine.Message.ReplyTxs(Vector(EraTx(Era.Conway, conwayRaw)))
      )

    forkCase *> readmitCase
  }
