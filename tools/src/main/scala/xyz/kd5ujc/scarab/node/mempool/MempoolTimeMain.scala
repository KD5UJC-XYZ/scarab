// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node.mempool

import cats.effect.{ExitCode, IO, IOApp, Ref}
import cats.syntax.all.*
import com.sun.management.ThreadMXBean
import io.circe.Json
import io.circe.syntax.*
import java.lang.management.ManagementFactory
import java.util.concurrent.atomic.AtomicReference
import scala.collection.immutable.SortedSet
import scala.jdk.CollectionConverters.*
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.consensus.Scheduling
import xyz.kd5ujc.scarab.crypto.Blake2b
import xyz.kd5ujc.scarab.ledger.{StorageError, TestLedger, TxIn}
import xyz.kd5ujc.scarab.ledger.era.{EraTx, PParams, ScriptIntegrity, TxLevel}
import xyz.kd5ujc.scarab.ledger.era.conway.{ConwayImp, ConwayPParams, ConwayScriptedBlocks}
import xyz.kd5ujc.scarab.ledger.era.conway.ConwayImp.{B, Built, Out, Purpose, Spec, TestScript}
import xyz.kd5ujc.scarab.ledger.state.{Build, Conway, NewEpochState, ShelleyBasedEra}
import xyz.kd5ujc.scarab.node.ParallelPlutus
import xyz.kd5ujc.scarab.node.assertions.Assertions
import xyz.kd5ujc.scarab.plutus.{ExUnits, PlutusBackend, PlutusLanguage}
import xyz.kd5ujc.scarab.uplc.{
  BuiltinBudget,
  Constant,
  DefaultUni,
  PlutusLanguage as UplcLanguage,
  PlutusRelease,
  Program,
  ProgramVersion,
  Term
}
import xyz.kd5ujc.scarab.uplc.oracle.ScriptWriter
import xyz.kd5ujc.scarab.uplc.text.UplcParser

/** How long the mempool takes to validate valid transactions near the protocol's limits, against
  * its time limits ([[MempoolTimeouts]]), alone and beside block application under sustained load
  * (#1403). Each transaction is offered as a peer's to a pool of its own through [[Mempool.add]],
  * with the node's timing ([[Timing.interruptible]]), the node's limits and a Plutus backend made
  * for it as the node makes its own, whose program cache is therefore empty.
  *
  * `java ... MempoolTimeMain <warm-up rounds> <rounds> <load> [builtin shape ...]` on
  * `tools/runtimeClasspathFile` 's class path, from the checkout's root. The load is `none`, or
  * `blocks`: blocks that fill a block's units, applied one after the other without a pause by the
  * era's rules on the node's CPU pool ([[Scheduling]]) and its script workers ([[ParallelPlutus]]).
  * Each builtin shape ([[xyz.kd5ujc.scarab.uplc.BuiltinBudgetShapes]]) adds a transaction whose
  * script spends the whole budget on it. A round offers every transaction once.
  *
  * With no load, also two blocks that reference nearly 1 MiB of distinct scripts and spend the
  * block's units: on hashing to G2, and on the division of Plutus V2 (#1215).
  *
  * One JSON object a line: for each transaction its size, the bytes of the scripts it references
  * and, per round, the time the mempool counts against its limits (`took`) and what it is made of:
  * until the validation's thread began (`before`, all of it when the limit passed first), the
  * thread's CPU time (`cpu`), the time the thread was in the validation without running, its waits
  * for a CPU and for collections (`waited`), and until the fiber resumed (`after`); and the whole
  * of [[Mempool.add]] (`add`), which also measures the transaction before the limited step.
  */
object MempoolTimeMain extends IOApp with munit.Assertions:
  private given ShelleyBasedEra[Conway] = ShelleyBasedEra.SConway
  private given EraTx.conway.bodyOf.Level[TxLevel.Top] = EraTx.conway.bodyOf.top
  private given Assertions[IO] = Assertions.noop[IO]
  private given cats.mtl.Raise[IO, StorageError] with
    def functor = cats.Functor[IO]
    def raise[E <: StorageError, A](error: E): IO[A] =
      IO.raiseError(new IllegalStateException(error.message))

  /** What runs beside the validations. */
  enum Load:
    case Idle, Blocks

  final case class Options(warmUp: Int, rounds: Int, load: Load, shapes: List[String])

  private def options(args: List[String]): Option[Options] = args match
    case warmUp :: rounds :: load :: shapes =>
      (
        warmUp.toIntOption.filter(_ >= 0),
        rounds.toIntOption.filter(_ > 0),
        Map("none" -> Load.Idle, "blocks" -> Load.Blocks).get(load)
      ).mapN(Options(_, _, _, shapes))
    case _ => None

  // ---- the ledger ----

  private val Major = 11
  private val txUnits =
    ExUnits(
      BigInt(BuiltinBudget.transaction.memory.toLong),
      BigInt(BuiltinBudget.transaction.cpu.toLong)
    )
  private val blockUnits =
    ExUnits(BigInt(BuiltinBudget.block.memory.toLong), BigInt(BuiltinBudget.block.cpu.toLong))

  /** The Imp's models, Plutus V2's the default one of the protocol: the Imp's lacks builtins. */
  private val costModels: Map[Int, Vector[BigInt]] =
    val v2 = UplcLanguage.V2
    ConwayImp.testingCostModels.updated(v2.id, BuiltinBudget.costModel(v2).map(BigInt(_)))

  /** The Imp's parameters, whose transaction size (16,384 bytes) and reference scripts (200 KiB a
    * transaction) are mainnet's, with the units [[BuiltinBudget]] spends.
    */
  private val stored =
    ConwayImp
      .stored(Major)
      .copy(maxTxExUnits = txUnits, maxBlockExUnits = blockUnits, costModels = costModels)
  private val params: PParams[Conway] =
    PParams[Conway](ConwayPParams.fromStored(stored).fold(e => fail(s"$e"), identity))

  private val payer = TestLedger.key(0x61.toByte)
  private val payee = TestLedger.key(0x62.toByte)
  private val Ada = BigInt(1000000)

  /** The `i` th input of a case, whose `group` no other case has: one state funds them all. */
  private def input(group: Int, i: Int): TxIn =
    TxIn(Bytes(Vector.fill(30)(0x5a.toByte) :+ group.toByte :+ (i / 256).toByte), i % 256)

  // ---- the transactions ----

  /** A transaction, the outputs it needs and the bytes of the scripts it references. */
  private final case class Case(
      name: String,
      tx: Built,
      funds: Vector[(TxIn, Out)],
      referenced: Int = 0
  ):
    val raw: Bytes = rawOf(tx)

  private def rawOf(t: Built): Bytes =
    ConwayImp.array(
      Vector(
        t.body,
        t.wits,
        Bytes.fromArray(Array(0xf5.toByte)),
        Bytes.fromArray(Array(0xf6.toByte))
      )
    )

  private def pays(coin: BigInt): Out = Out(ConwayImp.keyAddress(payer), coin)

  private def simple(
      name: String,
      spec: Spec,
      signers: Vector[TestLedger.Key],
      funds: Vector[(TxIn, Out)]
  ): Case =
    Case(name, ConwayImp.encode(spec, signers), funds)

  private def payment(
      name: String,
      group: Int,
      inputs: Int,
      outputs: Int,
      signers: Int
  ): Case =
    val ins = Vector.tabulate(inputs)(input(group, _))
    val fee = 2 * Ada
    val total = Ada * 5000
    val each = (total - fee) / outputs
    val outs = Vector.fill(outputs)(Out(ConwayImp.keyAddress(payee), each))
    val change = total - fee - each * outputs
    simple(
      name,
      Spec(
        inputs = SortedSet.from(ins),
        outputs = outs.updated(0, outs.head.copy(coin = each + change)),
        fee = fee
      ),
      payer +: Vector.fill(signers - 1)(TestLedger.key()),
      ins.zipWithIndex.map((in, i) =>
        in -> pays(if i == 0 then total - Ada * 2 * (inputs - 1) else Ada * 2)
      )
    )

  /** The transaction signed again with the hash of its scripts' language views and redeemers. */
  private def scripted(
      name: String,
      spec0: Spec,
      funds: Vector[(TxIn, Out)],
      language: PlutusLanguage = PlutusLanguage.V3
  ): Case =
    // the transaction's own, so that no two of a block depend on each other
    val collateral = TxIn(Blake2b.hash256.hash(spec0.inputs.head.id), 0)
    val spec = spec0.copy(collateral = SortedSet(collateral))
    val integrity = ScriptIntegrity
      .mkScriptIntegrity[Conway, TxLevel.Top](
        params,
        ConwayImp.encode(spec, Vector.empty).era,
        Set(language)
      )
      .map(ScriptIntegrity.hashScriptIntegrity(_))
    simple(
      name,
      spec.copy(integrity = integrity),
      Vector(payer),
      funds :+ (collateral -> pays(Ada * 100))
    )

  private val token = Bytes.fromArray("t".getBytes(java.nio.charset.StandardCharsets.US_ASCII))

  /** The `n` th mint whose policy is `script`, declaring `units`, a transaction's by default. */
  private def minting(
      name: String,
      script: Bytes,
      language: PlutusLanguage,
      n: Int = 0,
      units: ExUnits = txUnits
  ): Case =
    val policy = B.scriptHash(ConwayImp.tagOf(language), script)
    val assets = B.cmap(B.bytes(token) -> B.uint(1))
    val in = input(2, n)
    scripted(
      name,
      Spec(
        inputs = SortedSet(in),
        outputs = Vector(pays(Ada * 90).copy(assets = Some(B.cmap(B.bytes(policy) -> assets)))),
        fee = Ada * 10,
        mint = Some(policy -> assets),
        redeemers = Map(Purpose.Minting(policy) -> (B.uint(0), units)),
        plutusScripts = Map(policy -> TestScript(language, script, B.uint(0), None))
      ),
      Vector(in -> pays(Ada * 100)),
      language
    )

  private def script(text: String): Bytes =
    UplcParser.program(text).fold(e => fail(s"$e"), ScriptWriter.script(_))

  /** A script of about 16,000 bytes that succeeds at once and holds a list of pairs of pairs of
    * empty lists, five bits each, the most heap and decoding time per byte of the shapes of
    * performance section 59; `variant` elements fewer, for distinct scripts. It drops its context
    * and the list, and its result is the unit.
    */
  private def amplifying(variant: Int): Bytes =
    val empty = list(DefaultUni.Bool, Vector.empty)
    val pair = Constant.Pair(empty, empty)
    val element = Constant.Pair(pair, pair)
    val held = list(element.typeOf, Vector.fill(25000 - variant)(element))
    ScriptWriter.script(
      Program(
        ProgramVersion.V1_1_0,
        Term.lam(Term.app(Term.lam(Term.constant(Constant.Unit)), Term.constant(held)))
      )
    )

  private def list(elements: DefaultUni, items: Vector[Constant]): Constant =
    Constant.List.of(elements, items).fold(e => fail(s"$e"), identity)

  /** `n` outputs at the addresses of `scripts`, in turn, spent with the scripts by reference. */
  private def spending(
      name: String,
      group: Int,
      n: Int,
      scripts: Vector[Bytes],
      units: Int => ExUnits
  ): Case =
    val tag = ConwayImp.tagOf(PlutusLanguage.V3)
    val references = scripts.zipWithIndex.map((s, i) =>
      input(group, 256 + i) -> pays(Ada * 100).copy(refScript = Some(tag -> B.bytes(s)))
    )
    val hashes = scripts.map(B.scriptHash(tag, _))
    val spent = Vector.tabulate(n)(i =>
      input(group, 1024 + i) -> Out(ConwayImp.scriptAddress(hashes(i % hashes.size)), Ada * 30)
    )
    val fee = Ada * 30
    scripted(
      name,
      Spec(
        inputs = SortedSet.from(spent.map(_._1)),
        outputs = Vector(pays(Ada * 30 * n - fee)),
        fee = fee,
        refInputs = SortedSet.from(references.map(_._1)),
        redeemers = spent.zipWithIndex.map { case ((in, _), i) =>
          (Purpose.Spending(in): Purpose) -> (B.uint(0), units(i))
        }.toMap
      ),
      references ++ spent
    ).copy(referenced = scripts.map(_.size).sum)

  /** More than a script that drops its context and returns spends. */
  private val small = ExUnits(BigInt(1000), BigInt(200000L))

  /** Spends [[Large]] outputs by as many distinct reference scripts of [[amplifying]], the most
    * bytes of them a transaction may reference, and one with each script of `more`, which gets the
    * units the others leave, less those of [[Large]] small scripts twice more, so that a block of
    * two such transactions and three without `more` declares no more units than it may.
    */
  private def referencing(name: String, group: Int, more: Option[Bytes]): Case =
    val scripts = Vector.tabulate(Large)(i => amplifying(group * Large + i)) ++ more
    spending(name, group, scripts.size, scripts, i => if i < Large then small else rest)

  private val Large = 12

  /** What two transactions of a block may each spend when sixty small scripts run beside them. */
  private lazy val rest: ExUnits =
    ExUnits(txUnits.mem - small.mem * Large * 3, txUnits.steps - small.steps * Large * 3)

  /** A V3 script that spends the units on hashing to G2, the slowest builtin for its price until
    * #1215.
    */
  private lazy val hashing: Bytes = BuiltinBudget.policy("bls12_381_G2_hashToGroup 1 byte")._2

  /** A V2 script that spends the units on the slowest division for its price (performance section
    * 79). Its memory is a transaction's whole limit, its steps four fifths of one.
    */
  private lazy val dividing: Bytes =
    BuiltinBudget.policy("modInteger 1537 words by 2 words [V2]")._2

  private def cases(shapes: List[String]): Vector[Case] =
    val succeeds = script("(program 1.0.0 (lam c (con unit ())))")
    Vector(
      payment("a payment", 10, 1, 2, 1),
      payment("158 signatures", 11, 1, 1, 158),
      payment("430 inputs of one key", 12, 430, 1, 1),
      payment("390 outputs", 13, 1, 390, 1),
      spending("300 spends of one small script", 14, 300, Vector(succeeds), _ => small),
      referencing("12 reference scripts of 16,000 bytes", 15, None),
      referencing("12 reference scripts and G2 hashing", 16, Some(hashing))
    ) ++ (MachineSteps +: shapes).map(builtin)

  /** A mint whose policy spends the transaction's units on the builtin of `shape`. */
  private def builtin(shape: String): Case =
    val (language, script) = BuiltinBudget.policy(shape)
    minting(shape, script, languages(language))

  private val languages: Map[UplcLanguage, PlutusLanguage] = Map(
    UplcLanguage.V1 -> PlutusLanguage.V1,
    UplcLanguage.V2 -> PlutusLanguage.V2,
    UplcLanguage.V3 -> PlutusLanguage.V3
  )

  /** The shape whose units go to the machine's own steps, a builtin that does next to nothing. */
  private val MachineSteps = "chooseUnit"

  // ---- the validation, timed in its parts ----

  private final case class Parts(
      took: Long,
      before: Long,
      cpu: Long,
      waited: Long,
      after: Long,
      cut: Boolean
  )

  private val threads = ManagementFactory.getThreadMXBean.asInstanceOf[ThreadMXBean]

  /** The node's timing with the validation's thread read at both its ends (FUN-2 (e)). */
  private def split(into: Ref[IO, Vector[Parts]]): Timing[IO] = new Timing[IO]:
    private val node = Timing.interruptible[IO]
    def within[A](limit: MempoolTimeouts.HardLimit)(validate: => A): IO[Timed[A]] =
      IO(AtomicReference(Option.empty[(Long, Long, Long)])).flatMap { inside =>
        for
          before <- IO(System.nanoTime())
          timed <- node.within(limit) {
            val cpu = threads.getCurrentThreadCpuTime
            val began = System.nanoTime()
            try validate
            finally
              val ended = System.nanoTime()
              inside.set(Some((began, ended, threads.getCurrentThreadCpuTime - cpu)))
          }
          after <- IO(System.nanoTime())
          // cut off before its thread began: the whole time went before
          (began, ended, cpu) = inside.get.getOrElse((after, after, 0L))
          (took, cut) = timed match
            case Timed.Done(_, t) => (t, false)
            case Timed.Cut(t)     => (t, true)
          _ <- into.update(
            _ :+ Parts(took.toNanos, began - before, cpu, ended - began - cpu, after - ended, cut)
          )
        yield timed
      }

  private enum Answer:
    case Held, TooSlow, Cut

  private final case class Sample(parts: Parts, add: Long, answer: Answer)

  private def offered(
      c: Case,
      env: MempoolEnv,
      ledger: ConwayPoolLedger,
      enforced: Boolean
  ): IO[Sample] =
    for
      backend <- IO(fresh())
      parts <- Ref.of[IO, Vector[Parts]](Vector.empty)
      pool <- Mempool.create[IO](
        Right(ledger),
        1000,
        env.copy(evaluator = backend.interruptible, decoder = backend.decoder),
        None,
        MempoolEvents.none[IO],
        timeouts = Option.when(enforced)(MempoolTimeouts.default),
        timing = Some(split(parts))
      )
      began <- IO.monotonic
      answer <- pool.add(c.raw, Source.Remote)
      ended <- IO.monotonic
      held <- pool.snapshot
      seen <- parts.get
    yield
      val outcome = answer match
        case Right(_) =>
          assertEquals(held.entries.map(_.raw), Vector(c.raw), s"${c.name}: held as another")
          Answer.Held
        case Left(Rejection.TooSlow(_, _, _, _)) => Answer.TooSlow
        case Left(Rejection.TimedOut(_))         => Answer.Cut
        case Left(other)                         => fail(s"${c.name}: ${other.message.take(600)}")
      Sample(
        seen.lastOption.getOrElse(fail(s"${c.name}: not validated")),
        (ended - began).toNanos,
        outcome
      )

  // ---- block application ----

  /** Blocks that fill a block's units with machine steps and with `builtins`, applied until the
    * fiber is cancelled, each application's time kept.
    */
  private def applying(
      scheduling: Scheduling[IO],
      scripts: Vector[Bytes],
      times: Ref[IO, Vector[Long]]
  ): IO[Nothing] =
    // two transactions that spend their steps spend the block's
    val blocks = scripts.map(s => ConwayScriptedBlocks.declaring(2, s, txUnits))
    ParallelPlutus.create[IO](ParallelPlutus.Workers.default).flatMap { plutus =>
      blocks
        .traverse_(b =>
          scheduling.compute
            .within(applied(b, PlutusBackend.default, plutus))
            .timed
            .flatMap((took, _) => times.update(_ :+ took.toNanos))
        )
        .foreverM
    }

  /** `rounds` while `load` runs, which never ends of itself: its failure is the measurement's. */
  private[mempool] def beside[A](load: IO[Nothing])(rounds: IO[A]): IO[A] =
    load.race(rounds).map(_.merge)

  /** The transactions of a block near two of its limits, 1 MiB of reference scripts and its units,
    * which [[hashing]] spends.
    */
  private lazy val referencingBlockTxs: Vector[Case] =
    Vector.tabulate(5)(i => referencing(s"$i", 20 + i, Option.when(i < 2)(hashing)))

  /** As many distinct reference scripts, of a few elements fewer, and two mints of [[dividing]]. */
  private lazy val dividingBlockTxs: Vector[Case] =
    Vector.tabulate(5)(i => referencing(s"$i", 30 + i, None)) ++
      Vector.tabulate(2)(i =>
        minting(
          s"division $i",
          dividing,
          PlutusLanguage.V2,
          1 + i,
          rest.copy(mem = txUnits.mem)
        )
      )

  /** The block of `txs`, run by the era's rules with a backend whose caches are empty: the time of
    * the whole body, its scripts one after the other, as the node runs a block whose transactions
    * depend on each other or declare few steps (`Phase2.pays`), and on the node's workers.
    */
  private def referencingBlock(
      txs: Vector[Case],
      rounds: Int
  ): IO[(Vector[Long], Vector[Long])] =
    val state = Build.funded[Conway](
      Build.nes[Conway](0L, stored),
      txs.map(c => ConwayImp.outputs(c.funds*)).reduce(_ ++ _)
    )
    val block = ConwayScriptedBlocks.Scripted(
      ConwayImp.blockOf(Major, txs.map(_.tx)),
      state.es.ls,
      txs.map(_.tx.id)
    )
    def timed(workers: ParallelPlutus.Workers): IO[Long] =
      for
        plutus <- ParallelPlutus.create[IO](workers)
        backend <- IO(fresh())
        took <- applied(block, backend, plutus).timed.map(_._1.toNanos)
      yield took
    (
      timed(ParallelPlutus.Workers.sequential).replicateA(rounds).map(_.toVector),
      timed(ParallelPlutus.Workers.default).replicateA(rounds).map(_.toVector)
    ).tupled

  /** The run of a block the rules must accept. */
  private def applied(
      block: ConwayScriptedBlocks.Scripted,
      backend: PlutusBackend,
      plutus: ParallelPlutus[IO]
  ): IO[Unit] =
    IO(block.programWith(backend.evaluator, backend.decoder, pp = params))
      .flatMap(plutus(_))
      .map {
        case Right(Right(_))      => ()
        case Right(Left(refusal)) => fail(s"a block is refused: $refusal".take(600))
        case Left(defect)         => fail(s"a block's run has a defect: $defect".take(600))
      }

  /** The node's backend, its caches empty. */
  private def fresh(): PlutusBackend =
    PlutusBackend.forHeap(Runtime.getRuntime.maxMemory, PlutusRelease.Plutus1_71)

  private def collections: Long =
    ManagementFactory.getGarbageCollectorMXBeans.asScala.map(_.getCollectionTime).sum

  private def measured(o: Options): IO[Unit] =
    val all = cases(o.shapes)
    val nes: NewEpochState[Conway] = Build.funded[Conway](
      Build.nes[Conway](0L, stored),
      all.map(c => ConwayImp.outputs(c.funds*)).reduce(_ ++ _)
    )
    val ledger = ConwayPools.of(nes)
    val backend = PlutusBackend.default
    val env = MempoolEnv(
      ConwayImp.globals.ledger,
      ConwayImp.globals.geometry,
      backend.interruptible,
      backend.decoder
    )
    val heavy = (MachineSteps +: o.shapes)
      .map(BuiltinBudget.policy(_))
      .collect { case (UplcLanguage.V3, script) => script }
      .toVector
    def round(enforced: Boolean): IO[Vector[Sample]] =
      all.traverse(offered(_, env, ledger, enforced))
    Scheduling.resource[IO](Runtime.getRuntime.availableProcessors()).use { scheduling =>
      for
        // every transaction is valid: held with no limit on its time
        first <- round(enforced = false)
        _ <- IO(assert(first.forall(_.answer == Answer.Held)))
        times <- Ref.of[IO, Vector[Long]](Vector.empty)
        load = o.load match
          case Load.Idle   => IO.never[Nothing]
          case Load.Blocks => applying(scheduling, heavy, times)
        rounds =
          for
            _ <- round(enforced = true).replicateA_(o.warmUp)
            _ <- times.set(Vector.empty)
            collected <- IO(collections)
            took <- round(enforced = true).replicateA(o.rounds).timed
            after <- IO(collections)
            blocks <- times.get
          yield (took._1, took._2.toVector, after - collected, blocks)
        rows <- beside(load)(rounds)
        (elapsed, samples, collected, blocks) = rows
        large <- o.load match
          case Load.Idle =>
            (
              referencingBlock(referencingBlockTxs, o.rounds),
              referencingBlock(dividingBlockTxs, o.rounds)
            ).tupled.map(Some(_))
          case Load.Blocks => IO.none
        _ <- all.zipWithIndex
          .traverse_((c, i) => IO.println(row(c, o.load, first(i), samples.map(_(i))).noSpaces))
        _ <- IO.println(
          Json
            .obj(
              "load" -> o.load.toString.asJson,
              "processors" -> Runtime.getRuntime.availableProcessors().asJson,
              "elapsedMillis" -> elapsed.toMillis.asJson,
              "collectionMillis" -> collected.asJson,
              "blocksApplied" -> blocks.size.asJson,
              "blockNanos" -> blocks.asJson,
              "referencingBlockScriptBytes" ->
                large.map(_ => referencingBlockTxs.map(_.referenced).sum).asJson,
              "referencingBlockSerial" -> large.map(_._1._1).asJson,
              "referencingBlockParallel" -> large.map(_._1._2).asJson,
              "dividingBlockScriptBytes" ->
                large.map(_ => dividingBlockTxs.map(_.referenced).sum).asJson,
              "dividingBlockSerial" -> large.map(_._2._1).asJson,
              "dividingBlockParallel" -> large.map(_._2._2).asJson
            )
            .noSpaces
        )
      yield ()
    }

  private def row(c: Case, load: Load, cold: Sample, samples: Vector[Sample]): Json =
    def of(f: Sample => Long) = samples.map(f).asJson
    Json.obj(
      "name" -> c.name.asJson,
      "load" -> load.toString.asJson,
      "bytes" -> c.raw.size.asJson,
      "referencedScriptBytes" -> c.referenced.asJson,
      "firstTook" -> cold.parts.took.asJson,
      "took" -> of(_.parts.took),
      "before" -> of(_.parts.before),
      "cpu" -> of(_.parts.cpu),
      "waited" -> of(_.parts.waited),
      "after" -> of(_.parts.after),
      "add" -> of(_.add),
      "tooSlow" -> samples.count(_.answer == Answer.TooSlow).asJson,
      "cut" -> samples.count(_.answer == Answer.Cut).asJson
    )

  def run(args: List[String]): IO[ExitCode] =
    options(args).fold(
      IO.println("usage: MempoolTimeMain <warm-up rounds> <rounds> none|blocks [builtin shape ...]")
        .as(ExitCode(2))
    )(measured(_).as(ExitCode.Success))
