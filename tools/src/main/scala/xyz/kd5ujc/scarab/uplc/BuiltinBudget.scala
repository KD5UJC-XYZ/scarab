// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.uplc

import cats.effect.{ExitCode, IO, Resource}
import cats.syntax.all.*
import com.sun.management.{GarbageCollectorMXBean, ThreadMXBean}
import io.circe.Json
import io.circe.syntax.*
import java.lang.management.ManagementFactory
import java.util.concurrent.{Callable, ConcurrentHashMap, ExecutorService, Executors, FutureTask}
import java.util.concurrent.atomic.AtomicBoolean
import scala.jdk.CollectionConverters.*
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.uplc.BuiltinBudgetShapes.{Results, Shape}
import xyz.kd5ujc.scarab.uplc.cost.{DefaultCostModels, ExBudget}
import xyz.kd5ujc.scarab.uplc.oracle.{ProfileContext, ScriptWriter, Verdict}
import xyz.kd5ujc.scarab.uplc.text.UplcParser

/** The modes of [[BuiltinTimeMain]] that spend the limits of a transaction and of a block on one
  * builtin (#1403), each printing one JSON object a line.
  *
  * `budget <warm-up passes> <passes> [name ...]`: for each shape of [[BuiltinBudgetShapes]] (those
  * of the names or builtins given, or all) the program that repeats it as often as a transaction's
  * limits allow and then succeeds, the units it spends, and per pass its time, its thread's CPU
  * time and what its thread allocated; and the time of a block filled with such programs, one after
  * the other and on four threads ([[BlockThreads]]). A pass runs every shape once, so a shape's
  * runs are spread over the whole measurement and the JIT compiles for the mixture. The first pass
  * is reported apart; it is not a first run, since finding the number of repetitions runs one of
  * them, then two, then the program itself.
  *
  * `heap [name ...]`: the most heap a program holds, for the program that drops each result and the
  * one that holds them all, and the most a block of the latter holds on [[BlockThreads]] threads:
  * the largest heap in use after any of [[HeapSamples]] full collections, forced at places spread
  * over the runs, less the heap in use before.
  *
  * `export [name ...]`: the transaction's programs as requests for the reference's timer.
  */
object BuiltinBudget:
  /** Mainnet's limits as the repository's other tools take them: a transaction's as `UplcTurboMain`
    * from protocol 11, a block's as `PlutusThresholdBench`.
    */
  val transaction: ExBudget = ExBudget.of(10_000_000_000L, 16_500_000L)
  val block: ExBudget = ExBudget.of(20_000_000_000L, 72_000_000L)

  private val Protocol = ProtocolMajor.VanRossem

  /** The threads the node evaluates a block's scripts on (`ParallelPlutus.Workers.default`). */
  private val BlockThreads = 4
  private val HeapSamples = 60

  /** Of a run, so that the samples fall at places spread over about six runs. */
  private val SampleStep = 0.103

  /** What a transaction's script may take of 16,384 bytes. */
  private val ScriptBytes = 15_800

  private final case class Spent(cpu: Long, memory: Long):
    def of(limit: ExBudget): String =
      f"cpu ${100.0 * cpu / limit.cpu.toLong}%.0f%%, memory ${100.0 * memory / limit.memory.toLong}%.0f%%"

  /** A program whose loop turns as often as a limit allows. */
  private final case class Filled(
      shape: Shape,
      profile: ProfileContext,
      script: Bytes,
      turns: Long,
      spent: Spent
  ):
    val evaluate: () => Unit = () => succeeded(shape, profile, script, transaction): Unit

  private def fail(shape: Shape, reason: String): Nothing =
    throw new IllegalStateException(s"${shape.name}: $reason")

  private def compiled(shape: Shape, turns: Long, results: Results, parameters: Int = 0): Bytes =
    UplcParser
      .program(shape.program(turns, results, parameters))
      .fold(e => fail(shape, e.toString), ScriptWriter.script(_))

  private def succeeded(
      shape: Shape,
      profile: ProfileContext,
      script: Bytes,
      budget: ExBudget
  ): Spent =
    Verdict.evaluate(profile, script, Vector.empty, budget) match
      case Right(Verdict.Ran(xyz.kd5ujc.scarab.uplc.oracle.Outcome.Success, spent, _)) =>
        Spent(spent.cpu.toLong, spent.memory.toLong)
      case other => fail(shape, other.toString.take(200))

  /** The cost model of `language` at the protocol. */
  def costModel(language: PlutusLanguage): Vector[Long] =
    DefaultCostModels.list(language, SemanticsVariant.of(language, Protocol))

  private def profileOf(shape: Shape): ProfileContext =
    Verdict.context(shape.language, Protocol, costModel(shape.language))

  /** Whether `program` succeeds at the protocol, its cost and its size not limited. */
  def succeeds(language: PlutusLanguage, program: String): Boolean =
    val profile = Verdict.context(language, Protocol, costModel(language))
    UplcParser.program(program).exists { parsed =>
      Verdict.evaluate(
        profile,
        ScriptWriter.script(parsed),
        Vector.empty,
        ExBudget.of(1L << 60, 1L << 60)
      ) match
        case Right(Verdict.Ran(xyz.kd5ujc.scarab.uplc.oracle.Outcome.Success, _, _)) => true
        case _                                                                       => false
    }

  /** The program of `shape` with the most turns within `limit`, or none when one turn is over it. A
    * turn costs the same each time, so two short runs give the cost of any number of them.
    */
  private def filled(shape: Shape, results: Results, limit: ExBudget): Option[Filled] =
    val profile = profileOf(shape)
    val ample = ExBudget.of(1L << 60, 1L << 60)
    def spent(turns: Long) = succeeded(shape, profile, compiled(shape, turns, results), ample)
    val one = spent(1)
    val two = spent(2)
    val turns = 1 + ((limit.cpu.toLong - one.cpu).toDouble / (two.cpu - one.cpu))
      .min((limit.memory.toLong - one.memory).toDouble / (two.memory - one.memory))
      .floor
      .toLong
    Option.when(one.cpu <= limit.cpu.toLong && one.memory <= limit.memory.toLong) {
      val script = compiled(shape, turns, results)
      if script.size > ScriptBytes then fail(shape, s"a script of ${script.size} bytes")
      Filled(shape, profile, script, turns, succeeded(shape, profile, script, limit))
    }

  /** What a script spends to take its arguments, two steps each and their memory, and some room. */
  private val ArgumentRoom = Spent(100_000L, 1_000L)

  /** The language and the script of a minting policy that takes its arguments, a Plutus V3 one its
    * context and an earlier one its redeemer and context, and then applies the builtin of the shape
    * named `name` as often as a transaction's limits allow, dropping or holding its `results`.
    */
  def policy(name: String, results: Results = Results.Dropped): (PlutusLanguage, Bytes) =
    val limit = ExBudget.of(
      transaction.cpu.toLong - ArgumentRoom.cpu,
      transaction.memory.toLong - ArgumentRoom.memory
    )
    chosen(List(name))
      .collectFirst { case shape if shape.name == name => shape }
      .flatMap { shape =>
        val parameters = shape.language match
          case PlutusLanguage.V1 | PlutusLanguage.V2 => 2
          case PlutusLanguage.V3 | PlutusLanguage.V4 => 1
        filled(shape, results, limit)
          .map(p => shape.language -> compiled(shape, p.turns, results, parameters))
      }
      .getOrElse(throw new IllegalArgumentException(s"no program of $name fits"))

  /** The programs that fill a block: as many of a transaction's as fit, then what is left. */
  private def blockOf(full: Filled, results: Results): Vector[Filled] =
    val n = (block.cpu.toLong / full.spent.cpu).min(block.memory.toLong / full.spent.memory)
    val left = ExBudget.of(
      (block.cpu.toLong - n * full.spent.cpu).min(transaction.cpu.toLong),
      (block.memory.toLong - n * full.spent.memory).min(transaction.memory.toLong)
    )
    Vector.fill(n.toInt)(full) ++ filled(full.shape, results, left)

  private def chosen(names: List[String]): Vector[Shape] =
    if BuiltinBudgetShapes.missing.nonEmpty then
      throw new IllegalStateException(s"no shape for ${BuiltinBudgetShapes.missing}")
    val wanted = names.toSet
    val shapes = BuiltinBudgetShapes.all
    val unknown = wanted -- shapes.map(_.name) -- shapes.map(_.function.name)
    if unknown.nonEmpty then throw new IllegalArgumentException(s"no shape named $unknown")
    shapes.filter(s => wanted.isEmpty || wanted(s.name) || wanted(s.function.name))

  // ---- time ----

  private val threads = ManagementFactory.getThreadMXBean.asInstanceOf[ThreadMXBean]

  private final case class Timed(nanos: Long, cpu: Long, allocated: Long)

  /** The clocks are read directly around the evaluation (FUN-2 (e)), on the thread that runs it. */
  private def timed(run: => Unit): Timed =
    val allocated = threads.getCurrentThreadAllocatedBytes
    val cpu = threads.getCurrentThreadCpuTime
    val began = System.nanoTime()
    run
    val nanos = System.nanoTime() - began
    Timed(
      nanos,
      threads.getCurrentThreadCpuTime - cpu,
      threads.getCurrentThreadAllocatedBytes - allocated
    )

  private final case class Pass(transaction: Timed, serial: Long, parallel: Long)

  private def pass(full: Filled, all: Vector[Filled], pool: ExecutorService): Pass =
    val one = timed(full.evaluate())
    val serial = timed(all.foreach(_.evaluate()))
    val tasks = all.map(p => (() => p.evaluate()): Callable[Unit])
    val parallel = timed(pool.invokeAll(tasks.asJava).forEach(_.get))
    Pass(one, serial.nanos, parallel.nanos)

  private def collections: Long =
    ManagementFactory.getGarbageCollectorMXBeans.asScala.map(_.getCollectionTime).sum

  private def budget(warmUp: Int, passes: Int, names: List[String]): IO[Unit] =
    val pool = Resource.make(IO(Executors.newFixedThreadPool(BlockThreads)))(p => IO(p.shutdown()))
    pool.use(pool =>
      for
        programs <- IO.blocking(
          chosen(names).map(s => s -> filled(s, Results.Dropped, transaction))
        )
        _ <- programs
          .collect { case (s, None) => s }
          .traverse_(s =>
            IO.println(Json.obj("name" -> s.name.asJson, "fits" -> false.asJson).noSpaces)
          )
        fitting = programs.collect { case (_, Some(p)) => p -> blockOf(p, Results.Dropped) }
        before <- IO(collections)
        runs <- IO.blocking(
          Vector.fill(warmUp + passes)(fitting.map((p, all) => pass(p, all, pool)))
        )
        after <- IO(collections)
        _ <- fitting.zipWithIndex.traverse_ { case ((p, all), i) =>
          IO.println(row(p, all, runs.map(_(i)), warmUp).noSpaces)
        }
        _ <- IO.println(Json.obj("collectionMillis" -> (after - before).asJson).noSpaces)
      yield ()
    )

  private def row(p: Filled, all: Vector[Filled], runs: Vector[Pass], warmUp: Int): Json =
    val kept = runs.drop(warmUp)
    Json.obj(
      "name" -> p.shape.name.asJson,
      "builtin" -> p.shape.function.name.asJson,
      "protocol" -> Protocol.value.asJson,
      "scriptBytes" -> p.script.size.asJson,
      "calls" -> (p.turns * p.shape.calls).asJson,
      "cpu" -> p.spent.cpu.asJson,
      "memory" -> p.spent.memory.asJson,
      "of" -> p.spent.of(transaction).asJson,
      "firstNanos" -> runs.headOption.map(_.transaction.nanos).asJson,
      "nanos" -> kept.map(_.transaction.nanos).asJson,
      "cpuNanos" -> kept.map(_.transaction.cpu).asJson,
      "allocated" -> kept.map(_.transaction.allocated).sorted.apply(kept.size / 2).asJson,
      "blockScripts" -> all.size.asJson,
      "blockCpu" -> all.map(_.spent.cpu).sum.asJson,
      "blockMemory" -> all.map(_.spent.memory).sum.asJson,
      "blockNanos" -> kept.map(_.serial).asJson,
      "blockParallelNanos" -> kept.map(_.parallel).asJson
    )

  // ---- heap ----

  private val heap = ManagementFactory.getMemoryMXBean
  private lazy val full: GarbageCollectorMXBean =
    ManagementFactory.getGarbageCollectorMXBeans.asScala
      .collectFirst {
        case b: GarbageCollectorMXBean if b.getName == "G1 Old Generation" => b
      }
      .getOrElse(throw new IllegalStateException("the heap mode reads G1's full collections"))
  private lazy val heapPools: Set[String] = full.getMemoryPoolNames.toSet

  /** The heap in use at the end of a full collection forced now, as the collector reports it. */
  private def live(): Long =
    heap.gc()
    full.getLastGcInfo.getMemoryUsageAfterGc.asScala.collect {
      case (pool, usage) if heapPools(pool) => usage.getUsed
    }.sum

  /** The most heap in use while `programs` run on [[BlockThreads]] threads, again and again, less
    * that before, over [[HeapSamples]] collections. Each waits until the programs have used
    * [[SampleStep]] of a run's CPU time since the one before: collections forced back to back leave
    * the programs almost no time to advance, and would all fall in the start of a run. A program
    * that fails, at any run, fails the measurement. `inUse` reads the heap in use.
    */
  private[uplc] def held(programs: Vector[() => Unit], inUse: () => Long = () => live()): IO[Long] =
    val tasks = programs.map(p => (() => p()): Callable[Unit]).asJava
    Resource
      .make(IO(Executors.newFixedThreadPool(BlockThreads)))(p => IO(p.shutdown()))
      .use(pool =>
        IO.blocking {
          pool.invokeAll(tasks).forEach(_.get)
          val step = (programs.map(p => timed(p()).cpu).sum * SampleStep).toLong
          val before = Vector.fill(3)(inUse()).min
          // the threads of the pool that run programs
          val workers = ConcurrentHashMap.newKeySet[Long]()
          val running = programs
            .map(p =>
              (() =>
                workers.add(Thread.currentThread.threadId): Unit
                p()
              ): Callable[Unit]
            )
            .asJava
          val stop = AtomicBoolean(false)
          // it ends before it is stopped only if a program fails, and then `get` throws that failure
          val runner =
            FutureTask[Unit](() => while !stop.get do pool.invokeAll(running).forEach(_.get))
          val thread = new Thread(runner)
          thread.start()
          def used: Long = workers.asScala.iterator.map(threads.getThreadCpuTime(_)).sum
          val samples =
            try
              Vector.fill(HeapSamples) {
                val from = used
                while used - from < step do
                  if runner.isDone then runner.get
                  Thread.onSpinWait()
                inUse()
              }
            finally
              stop.set(true)
              thread.join()
          runner.get
          samples.max - before
        }
      )

  private def heaps(names: List[String]): IO[Unit] =
    chosen(names).traverse_(shape =>
      for
        dropped <- IO.blocking(filled(shape, Results.Dropped, transaction))
        holding <- IO.blocking(filled(shape, Results.Held, transaction))
        all <- IO.blocking(holding.map(blockOf(_, Results.Held)))
        one <- dropped.traverse(p => held(Vector(p.evaluate)))
        kept <- holding.traverse(p => held(Vector(p.evaluate)))
        block <- all.traverse(ps => held(ps.map(p => p.evaluate)))
        _ <- IO.println(
          Json
            .obj(
              "name" -> shape.name.asJson,
              "builtin" -> shape.function.name.asJson,
              "droppedBytes" -> one.asJson,
              "heldBytes" -> kept.asJson,
              "blockHeldBytes" -> block.asJson
            )
            .noSpaces
        )
      yield ()
    )

  // ---- requests ----

  /** Every shape's request; the shapes whose program does not succeed are all named at the end. */
  private def exported(names: List[String]): IO[Unit] =
    chosen(names)
      .traverse(request(_).attempt.map(_.left.toOption))
      .map(_.flatten)
      .flatMap(failures =>
        IO.raiseUnless(failures.isEmpty)(
          new IllegalStateException(failures.map(_.getMessage).mkString("\n"))
        )
      )

  private def request(shape: Shape): IO[Unit] =
    IO.blocking(filled(shape, Results.Dropped, transaction))
      .flatMap(
        _.traverse_(p =>
          IO.println(
            Json
              .obj(
                "id" -> shape.name.asJson,
                "language" -> (shape.language.ordinal + 1).asJson,
                "protocol" -> Protocol.value.asJson,
                "script" -> p.script.hex.asJson,
                "costModel" -> costModel(shape.language).asJson,
                "cpu" -> transaction.cpu.toLong.asJson,
                "memory" -> transaction.memory.toLong.asJson,
                "spentCpu" -> p.spent.cpu.asJson,
                "spentMemory" -> p.spent.memory.asJson
              )
              .noSpaces
          )
        )
      )

  /** What the command line asks for. */
  enum Mode:
    case Budget(warmUp: Int, passes: Int, names: List[String])
    case Heap(names: List[String])
    case Export(names: List[String])

  /** The mode `args` name, or none when they name none of these. */
  def mode(args: List[String]): Option[Mode] = args match
    case "budget" :: warmUp :: passes :: names =>
      (warmUp.toIntOption.filter(_ >= 0), passes.toIntOption.filter(_ > 0))
        .mapN(Mode.Budget(_, _, names))
    case "heap" :: names   => Some(Mode.Heap(names))
    case "export" :: names => Some(Mode.Export(names))
    case _                 => None

  def run(mode: Mode): IO[ExitCode] = (mode match
    case Mode.Budget(warmUp, passes, names) => budget(warmUp, passes, names)
    case Mode.Heap(names)                   => heaps(names)
    case Mode.Export(names)                 => exported(names)
  ).as(ExitCode.Success)
