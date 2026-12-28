// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node

import cats.effect.Sync
import cats.syntax.all.*
import com.sun.management.HotSpotDiagnosticMXBean
import java.lang.management.ManagementFactory
import xyz.kd5ujc.scarab.node.log.NodeEvent

/** The start-up check that the JVM runs with the JIT workaround of #1521.
  *
  * With `ReduceAllocationMerges` on, its default from JDK 23, C2 can read a field of one of two
  * merged allocations before the store that sets it (JDK-8385993). The read then gives the field's
  * zero value: `null` for a reference, which throws where it is used, and 0 or `false` for a
  * primitive, which gives a wrong result and no exception. The launchers pass the option; a JVM
  * started another way (`java -jar`, `--entrypoint java`) does not have it, and
  * `scripts/check_jit_workaround.py` cannot see that one. The reference node has no such compiler,
  * so this is Scarab's own, and it only informs.
  */
object JitWorkaround:
  /** What an operator puts on the command line, the one list of `scripts/jit_workaround.py`. */
  val Options: List[String] = List("-XX:+UnlockDiagnosticVMOptions", "-XX:-ReduceAllocationMerges")

  /** The first JDK whose C2 reduces nullable merges (JDK-8316991), where the fault begins. There is
    * no last one here: a JDK is trusted without the option only once that is measured (#1524).
    */
  private val FirstAffected = 23

  /** The JVM's own answer about the option. */
  enum Merges:
    /** C2 does not reduce allocation merges. */
    case Off

    /** It does. */
    case On

    /** The JVM does not say. HotSpot hides a diagnostic option that is not unlocked, so it has its
      * default, which is on.
      */
    case Hidden

  final case class Jvm(name: String, version: String, feature: Int, merges: Merges)

  /** The warning, when the JVM is of an affected release and does not have the workaround. */
  def assess(jvm: Jvm): Option[NodeEvent] =
    Option.when(jvm.feature >= FirstAffected && jvm.merges != Merges.Off)(
      NodeEvent.JitWorkaroundMissing(jvm)
    )

  /** The running JVM. The option is read from the JVM and not from its arguments, so a later
    * argument or an environment variable that turns it on again is seen.
    */
  def running[F[_]: Sync]: F[Jvm] = Sync[F].delay(
    Jvm(
      System.getProperty("java.vm.name"),
      Runtime.version.toString,
      Runtime.version.feature,
      Either
        .catchOnly[IllegalArgumentException](
          Option(ManagementFactory.getPlatformMXBean(classOf[HotSpotDiagnosticMXBean]))
            .map(_.getVMOption("ReduceAllocationMerges").getValue)
        )
        .toOption
        .flatten
        .flatMap(_.toBooleanOption)
        .fold(Merges.Hidden)(on => if on then Merges.On else Merges.Off)
    )
  )
