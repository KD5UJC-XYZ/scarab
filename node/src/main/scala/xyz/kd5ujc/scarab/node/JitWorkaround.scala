// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node

import cats.effect.Sync
import cats.syntax.all.*
import com.sun.management.HotSpotDiagnosticMXBean
import java.lang.management.ManagementFactory
import xyz.kd5ujc.scarab.ledger.{ConfigError, ConfigProblem}
import xyz.kd5ujc.scarab.node.log.NodeEvent

/** The start-up check that the JVM runs with the JIT workaround of #1521.
  *
  * With `ReduceAllocationMerges` on, its default from JDK 23, C2 can read a field of one of two
  * merged allocations before the store that sets it (JDK-8385993). The read then gives the field's
  * zero value: `null` for a reference, which throws where it is used, and 0 or `false` for a
  * primitive, which gives a wrong result and no exception. The launchers pass the option; a JVM
  * started another way (`java -jar`, `--entrypoint java`) does not have it, and
  * `scripts/check_jit_workaround.py` cannot see that one. The reference node has no such compiler,
  * so this is Scarab's own. A JVM known to run without the option is refused, unless the command
  * line says to start all the same (#2013); one that cannot be asked is only warned of.
  */
object JitWorkaround:
  /** What an operator puts on the command line, the one list of `scripts/jit_workaround.py`. */
  val Options: List[String] = List("-XX:+UnlockDiagnosticVMOptions", "-XX:-ReduceAllocationMerges")

  /** The first JDK whose C2 reduces nullable merges (JDK-8316991), where the fault begins. There is
    * no last one here: a JDK is trusted without the option only once that is measured (#1524).
    */
  private val FirstAffected = 23

  /** What the command line asks of the JVM: `--jit-workaround required|optional`. */
  enum Policy:
    /** A JVM known to run without the workaround is refused. */
    case Required

    /** It is warned of, and the node starts. */
    case Optional

  object Policy:
    val byName: Map[String, Policy] = Map("required" -> Required, "optional" -> Optional)

  /** The JVM's own answer about the option, and its name in the log. */
  enum Merges(val label: String):
    /** C2 does not reduce allocation merges. */
    case Off extends Merges("off")

    /** It does. */
    case On extends Merges("on")

    /** HotSpot's diagnostic options are locked, as with a plain `java`. It then hides the value of
      * this one, whose default is on, and the option is taken as missing. (Locked again after it
      * was turned off, or on a HotSpot without C2 or without the option, it looks the same: such a
      * JVM is refused too, and `--jit-workaround optional` is its way in.)
      */
    case Locked extends Merges("locked")

    /** The JVM does not say: it is no HotSpot, an image without the `jdk.management` module, or a
      * HotSpot without the option. The option is taken as missing.
      */
    case NotReported extends Merges("notReported")

  final case class Jvm(name: String, version: String, feature: Int, merges: Merges)

  /** The refusal of a JVM of an affected release that is known to run without the workaround, or
    * the warning, if there is anything to say.
    */
  def assess(jvm: Jvm, policy: Policy): Either[ConfigError, Option[NodeEvent]] =
    def warning = Right(Some(NodeEvent.JitWorkaroundMissing(jvm)))
    if jvm.feature < FirstAffected then Right(None)
    else
      jvm.merges match
        case Merges.Off         => Right(None)
        case Merges.NotReported => warning
        case Merges.On | Merges.Locked =>
          policy match
            case Policy.Optional => warning
            case Policy.Required =>
              Left(ConfigError(ConfigProblem.JitWorkaroundMissing(jvm.name, jvm.version, Options)))

  /** The running JVM. The option is read from the JVM and not from its arguments, so a later
    * argument or an environment variable that turns it on again is seen.
    */
  def running[F[_]: Sync]: F[Jvm] = Sync[F].delay(
    Jvm(
      System.getProperty("java.vm.name"),
      Runtime.version.toString,
      Runtime.version.feature,
      merges(HotSpot.option("ReduceAllocationMerges"), HotSpot.option("UnlockDiagnosticVMOptions"))
    )
  )

  /** What the value of the option says, or, where there is none, that of the switch that unlocks
    * it.
    */
  private[node] def merges(reduces: => Option[String], unlocked: => Option[String]): Merges =
    flag(reduces) match
      case Some(true)                             => Merges.On
      case Some(false)                            => Merges.Off
      case None if flag(unlocked).contains(false) => Merges.Locked
      case None                                   => Merges.NotReported

  /** The value `answer` gives. Not to know refuses no JVM, so a failure of the question may not
    * stop the start: one that is no defect of the JVM's own (an `OutOfMemoryError`) is no answer. A
    * `LinkageError`, which `catchNonFatal` lets through, is what a missing module gives.
    */
  private def flag(answer: => Option[String]): Option[Boolean] =
    Either
      .catchOnly[LinkageError](Either.catchNonFatal(answer).toOption.flatten)
      .toOption
      .flatten
      .flatMap(_.toBooleanOption)

  /** The one place that names a class of the optional module `jdk.management`: an object of its
    * own, so that the class is first looked for inside [[flag]].
    */
  private object HotSpot:
    def option(name: String): Option[String] =
      Option(ManagementFactory.getPlatformMXBean(classOf[HotSpotDiagnosticMXBean]))
        .flatMap(bean => Option(bean.getVMOption(name).getValue))
