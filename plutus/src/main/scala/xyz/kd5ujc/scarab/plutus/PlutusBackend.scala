// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.plutus

import cats.Id
import xyz.kd5ujc.scarab.crypto.pq.PqPlutusBuiltins
import xyz.kd5ujc.scarab.uplc.PlutusRelease

/** The evaluator and the script decoder, which share their caches: what the node's rules, its
  * mempool and its forger evaluate and admit scripts with. Every one of them takes it explicitly.
  *
  * @param interruptible
  *   the evaluator as the mempool's admission runs it: one that stops, with no verdict, once the
  *   thread it runs on is interrupted, so that the admission's hard time limit ends it
  *   ([[ScarabEvaluator.interruptible]]); on a thread nothing interrupts, it is `evaluator`
  */
final case class PlutusBackend(
    evaluator: ScriptEvaluator[Id],
    decoder: ScriptDecoder[Id],
    interruptible: ScriptEvaluator[Id]
)

object PlutusBackend:
  /** The shared interpreter of Scarab's own evaluator ([[ScarabEvaluator]]), of plutus 1.71.0.0
    * (the mainnet lineage's release), its program cache not sized for a heap: the tools' and the
    * suites' backend. Lazy, so that a node, which builds its own ([[forHeap]]), never makes it.
    */
  lazy val default: PlutusBackend =
    PlutusBackend(
      ScarabEvaluator.default,
      ScarabEvaluator.defaultDecoder,
      ScarabEvaluator.interruptible
    )

  /** A backend of `release` whose program cache is not sized for a heap: [[default]] for plutus
    * 1.71.0.0, a fresh interpreter for another release. For the tools and the suites of a build
    * that links another release.
    */
  def forRelease(release: PlutusRelease): PlutusBackend = release match
    case PlutusRelease.Plutus1_71 => default
    case PlutusRelease.Plutus1_72 | PlutusRelease.Plutus1_73 =>
      of(ScarabEvaluator.Interpreter()(using release, PqPlutusBuiltins.Closed))

  /** The node's backend for a maximum heap of `maxHeap` bytes, of the plutus release of the build
    * it mirrors and the Plutus builtins of its network: an interpreter of Scarab's own evaluator of
    * its own, whose program cache is bounded by the heap ([[ScarabEvaluator.programs]]), as
    * evaluator, decoder and interruptible evaluator.
    */
  def forHeap(maxHeap: Long, release: PlutusRelease, builtins: PqPlutusBuiltins): PlutusBackend =
    of(ScarabEvaluator.Interpreter(ScarabEvaluator.programs(maxHeap))(using release, builtins))

  private def of(interpreter: ScarabEvaluator.Interpreter): PlutusBackend =
    PlutusBackend(interpreter, interpreter, ScarabEvaluator.interruptible(interpreter))
