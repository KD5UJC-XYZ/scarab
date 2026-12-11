// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node

import cats.effect.{Ref, Sync}
import cats.syntax.all.*
import java.lang.management.{ManagementFactory, MemoryType}
import java.nio.file.{Files, Path}
import scala.jdk.CollectionConverters.*
import xyz.kd5ujc.scarab.node.ProcessText.{Generation, Work}

/** What the process has used: the reference's `ResourceStats` (cardano-node 11.1.3,
  * `trace-resources` 0.2.4, `Cardano/Logging/Resources/Types.hs` and `Linux.hs`), which it traces
  * as `Resources` once a second. Times are in hundredths of a second since the process began, sizes
  * in bytes.
  *
  * The process's own figures are the kernel's, so they mean what the reference's mean: `centiCpu`,
  * `residentBytes`, `threads`, `readBytes`, `writtenBytes` and `centiBlockIo`. Those of the managed
  * heap are the JVM's nearest to GHC's, for one node's course over a run and not for a comparison
  * of the two runtimes, as the benchmarking team's specification says of them (`Resources`, tier R;
  * cardano-node f96cc4d3 `bench/perf-observables-spec/perf-observables-spec.typ`).
  */
final case class ResourceStats(
    centiCpu: Long,
    centiGc: Long,
    centiMutator: Long,
    majorCollections: Long,
    minorCollections: Long,
    allocatedBytes: Long,
    liveBytes: Long,
    heapBytes: Long,
    residentBytes: Long,
    centiBlockIo: Long,
    readBytes: Long,
    writtenBytes: Long,
    threads: Long
)

object ResourceStats:
  /** What a sampler keeps between two samples: the work of each thread it has seen, so that a name
    * is read once per thread, and the highest times it gave, which never go back although the
    * process's files are read one after the other.
    */
  private final case class Seen(threads: Map[Long, Work], centiGc: Long, centiMutator: Long)

  /** Reads `/proc` and the JVM's beans; none where the kernel has no such files. A reading takes
    * three small files, one more for each collector thread, and no safepoint.
    */
  final class Sampler[F[_]: Sync] private[ResourceStats] (seen: Ref[F, Seen]):
    def sample: F[Option[ResourceStats]] =
      for
        before <- seen.get
        read <- Sync[F].blocking(reading(before))
        _ <- read.traverse_((after, _) => seen.set(after))
      yield read.map(_._2)

  object Sampler:
    def create[F[_]: Sync]: F[Sampler[F]] =
      Ref.of[F, Seen](Seen(Map.empty, 0L, 0L)).map(new Sampler(_))

  private val self = Path.of("/proc/self")

  // a thread may end between the listing and the reading of its files
  private def text(path: Path): Option[String] =
    Either.catchOnly[java.io.IOException](Files.readString(path)).toOption

  private def threadIds: List[Long] =
    Option(self.resolve("task").toFile.list).toList.flatMap(_.toList).flatMap(_.toLongOption)

  private def reading(before: Seen): Option[(Seen, ResourceStats)] =
    def stat(thread: Long) =
      text(self.resolve(s"task/$thread/stat")).flatMap(ProcessText.Stat.parse)
    val (known, unknown) = threadIds.partition(before.threads.contains)
    val fresh = unknown.flatMap(id => stat(id).map(id -> _)).toMap
    val works =
      known.map(id => id -> before.threads(id)).toMap ++ fresh.fmap(s => Work.named(s.name))
    val collecting = works
      .collect { case (id, Work.Collector) => id }
      .toList
      .flatMap(id => fresh.get(id).orElse(stat(id)))
      .map(_.centiCpu)
      .sum
    (
      text(self.resolve("stat")).flatMap(ProcessText.Stat.parse),
      text(self.resolve("status")),
      text(self.resolve("io"))
    ).mapN { (process, status, io) =>
      val centiGc = collecting.max(before.centiGc)
      val centiMutator = (process.centiCpu - centiGc).max(before.centiMutator)
      val heap = ManagementFactory.getMemoryPoolMXBeans.asScala.toList
        .filter(_.getType == MemoryType.HEAP)
      val collections = ManagementFactory.getGarbageCollectorMXBeans.asScala.toList
      def counted(generation: Generation) =
        collections
          .filter(c => Generation.collectedBy(c.getName).contains(generation))
          .map(_.getCollectionCount.max(0L))
          .sum
      Seen(works, centiGc, centiMutator) -> ResourceStats(
        centiCpu = process.centiCpu,
        centiGc = centiGc,
        centiMutator = centiMutator,
        majorCollections = counted(Generation.Old),
        minorCollections = counted(Generation.Young),
        allocatedBytes = ManagementFactory.getThreadMXBean match
          case threads: com.sun.management.ThreadMXBean =>
            threads.getTotalThreadAllocatedBytes.max(0L)
          case _ => 0L
        ,
        liveBytes = heap.flatMap(p => Option(p.getCollectionUsage)).map(_.getUsed).sum,
        heapBytes = ManagementFactory.getMemoryMXBean.getHeapMemoryUsage.getCommitted,
        residentBytes = ProcessText.valueOf(status, "VmRSS").fold(0L)(_ * 1024),
        centiBlockIo = process.centiBlockIo,
        readBytes = ProcessText.valueOf(io, "read_bytes").getOrElse(0L),
        writtenBytes = ProcessText.valueOf(io, "write_bytes").getOrElse(0L),
        threads = ProcessText.valueOf(status, "Threads").getOrElse(0L)
      )
    }
