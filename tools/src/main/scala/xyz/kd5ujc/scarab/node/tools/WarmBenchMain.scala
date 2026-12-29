// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node.tools

import xyz.kd5ujc.scarab.protocol.{Era, ReferenceBuild}
import cats.effect.IO
import cats.effect.unsafe.implicits.global
import java.lang.management.ManagementFactory
import java.nio.file.{Files, Path}
import scala.jdk.CollectionConverters.*
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.ledger.{Block, Verdicts}
import xyz.kd5ujc.scarab.ledger.era.{AlonzoEraTx, EraTx, Tx as EraLevelTx, TxLevel}
import xyz.kd5ujc.scarab.ledger.era.allegra.AllegraTx
import xyz.kd5ujc.scarab.ledger.era.alonzo.AlonzoTx
import xyz.kd5ujc.scarab.ledger.era.babbage.BabbageTx
import xyz.kd5ujc.scarab.ledger.era.conway.ConwayTx
import xyz.kd5ujc.scarab.ledger.era.mary.MaryTx
import xyz.kd5ujc.scarab.ledger.era.shelley.ShelleyTx
import xyz.kd5ujc.scarab.ledger.state.EraTag
import xyz.kd5ujc.scarab.node.{NodeSetup, VerificationCache}
import xyz.kd5ujc.scarab.plutus.ExUnits

/** Development tool (issue 125): the throughput of [[VerificationCache.warm]] on captured blocks.
  *
  * `WarmBenchMain <blocks.hex> <batch size> <blocks> [<concurrent batches>]` warms the first
  * `<blocks>` blocks of the file in batches of `<batch size>` (a range a peer fetched), with the
  * given number of batches in flight at once (the follower prepares each fetched range as it
  * arrives), against a fresh cache, after one warm-up pass. Prints blocks per second and the
  * process CPU time over the wall time (cores used). The VRF checks are not warmed (they need the
  * epoch nonce of the rules); witnesses and operational certificates are.
  *
  * It also prints what the blocks hold (transactions, distinct witnesses, Plutus scripts, bytes per
  * block), how many witness verifications `warm` computed (and skipped) against the number the
  * rules look up, and the serial cost of one verification (issue 147).
  */
object WarmBenchMain:
  /** The witness check as it was before issue 147 (canonical encodings by compressing, the result
    * compared by compressing), to time the present one against in the same JVM.
    */
  private def before(key: Bytes, signature: Bytes, message: Bytes): Boolean =
    import com.weavechain.curve25519.{CompressedEdwardsY, EdwardsPoint, Scalar}
    import scala.jdk.OptionConverters.*
    def point(bytes: Array[Byte]) =
      new CompressedEdwardsY(bytes.clone())
        .decompress()
        .toScala
        .filter(r => java.util.Arrays.equals(r.compress().toByteArray, bytes) && !r.isSmallOrder)
    val k = key.toArray
    val sig = signature.toArray
    val r = sig.take(32)
    (for
      a <- point(k)
      _ <- point(r)
      sc <- Scalar.fromCanonicalBytes(sig.drop(32)).toScala
    yield
      val digest = java.security.MessageDigest.getInstance("SHA-512")
      digest.update(r)
      digest.update(k)
      digest.update(message.toArray)
      val h = Scalar.fromBytesModOrderWide(digest.digest())
      val check = EdwardsPoint.vartimeDoubleScalarMultiplyBasepoint(h, a.negate(), sc)
      java.util.Arrays.equals(check.compress().toByteArray, r)
    ).contains(true)

  def main(args: Array[String]): Unit =
    val file = Path.of(args(0))
    val batch = args(1).toInt
    val total = args(2).toInt
    val inFlight = args.lift(3).fold(1)(_.toInt)
    val setup = NodeSetup
      .fromDirectory(ReferenceBuild.Default)(Path.of("fixtures/eras/genesis"))
      .fold(e => sys.error(e.message), identity)
    val praos = setup.praos.copy(slotsPerKesPeriod = BigInt(129600), maxKesEvolutions = BigInt(62))
    val raws = Files
      .readAllLines(file)
      .asScala
      .iterator
      .filter(_.nonEmpty)
      .take(total)
      .map(l => Bytes.fromHex(l).fold(e => sys.error(e.message), identity))
      .toVector
    val batches = raws.grouped(batch).toVector
    final case class TxSummary(
        id: Bytes,
        witnesses: Vector[(Bytes, Bytes)],
        redeemerCount: Int,
        exUnits: ExUnits
    )
    def summarize[E <: EraTag](tx: EraLevelTx[TxLevel.Top, E])(using x: EraTx[E]): TxSummary =
      given x.bodyOf.Level[TxLevel.Top] = x.bodyOf.top
      val id = x.bodyOf.id[TxLevel.Top](x.body[TxLevel.Top](tx))
      val wits = x.wits[TxLevel.Top](tx)
      val keys = x.witsOf.addrTxWits(wits).toVector.map(w => w.vkey -> w.signature) ++
        x.witsOf.bootAddrTxWits(wits).map(w => w.vkey -> w.signature)
      val (redeemers, units) = x match
        case a: AlonzoEraTx[E] =>
          given a.bodyOf.Level[TxLevel.Top] = a.bodyOf.top
          (
            a.witsOf.rdmrsTxWits(a.wits[TxLevel.Top](tx)).entries.size,
            a.getTotalExUnits[TxLevel.Top](tx)
          )
        case _ => (0, ExUnits.zero)
      TxSummary(id, keys, redeemers, units)
    def decodeSummary(t: Block.Transaction, era: Era): Option[TxSummary] = era match
      case Era.Shelley =>
        ShelleyTx
          .decode(t, setup.layout)
          .toOption
          .map(summarize[xyz.kd5ujc.scarab.ledger.state.Shelley](_)(using EraTx.shelley))
      case Era.Allegra =>
        AllegraTx
          .decode(t, setup.layout)
          .toOption
          .map(summarize[xyz.kd5ujc.scarab.ledger.state.Allegra](_)(using EraTx.allegra))
      case Era.Mary =>
        MaryTx
          .decode(t, setup.layout)
          .toOption
          .map(summarize[xyz.kd5ujc.scarab.ledger.state.Mary](_)(using EraTx.mary))
      case Era.Alonzo =>
        AlonzoTx
          .decode(t, setup.layout)
          .toOption
          .map(summarize[xyz.kd5ujc.scarab.ledger.state.Alonzo](_)(using EraTx.alonzo))
      case Era.Babbage =>
        BabbageTx
          .decode(t, setup.layout)
          .toOption
          .map(summarize[xyz.kd5ujc.scarab.ledger.state.Babbage](_)(using EraTx.babbage))
      case Era.Conway =>
        ConwayTx
          .decode(t, setup.layout)
          .toOption
          .map(summarize[xyz.kd5ujc.scarab.ledger.state.Conway](_)(using EraTx.conway))
      case Era.Byron | Era.Dijkstra => None
    val decoded = raws.flatMap(r =>
      Block.decodeShelley(r, ReferenceBuild.Release11_1).toOption.collect { case b: Block.Shelley =>
        (b, b.transactions.map(decodeSummary(_, b.era)))
      }
    )
    val txs = decoded.flatMap(_._2.flatten)
    val triples = decoded.map(p =>
      p._2.flatten.flatMap { tx =>
        tx.witnesses.map((vk, sig) => (vk, sig, tx.id))
      }.distinct
    )
    val witnessCount = triples.map(_.size).sum
    val distinctKeys = triples.flatten.map(_._1).distinct.size
    println(
      f"blocks=${raws.size} bytes/block=${raws.map(_.size).sum / raws.size.max(1)} txs/block=${txs.size.toDouble / raws.size.max(1)}%.1f " +
        f"witnesses/block=${witnessCount.toDouble / raws.size.max(1)}%.1f distinctVkeys=$distinctKeys " +
        f"redeemers/block=${txs.map(_.redeemerCount).sum.toDouble / raws.size.max(1)}%.1f " +
        f"plutusTxs/block=${txs.count(_.redeemerCount > 0).toDouble / raws.size.max(1)}%.1f " +
        f"exUnitsSteps/block=${txs.map(_.exUnits.steps.toDouble).sum / raws.size.max(1) / 1e9}%.2fG " +
        f"exUnitsMem/block=${txs.map(_.exUnits.mem.toDouble).sum / raws.size.max(1) / 1e6}%.2fM " +
        f"maxWitnesses/block=${triples.map(_.size).maxOption.getOrElse(0)}"
    )
    locally {
      val sample = triples.flatten.take(2000)
      sample.foreach((a, b, c) => Verdicts.Direct.witness(a, b, c): Unit) // JIT
      val t = System.nanoTime
      sample.foreach((a, b, c) => Verdicts.Direct.witness(a, b, c): Unit)
      println(
        f"serial verification: ${(System.nanoTime - t) / 1e3 / sample.size.max(1)}%.1f us each"
      )
      // the previous verifier against this one, alternating, same JVM, same inputs
      sample.foreach((a, b, c) => before(a, b, c): Unit) // JIT
      val (oldNs, newNs) = (0 until 4).foldLeft((0L, 0L)) { case ((o, n), _) =>
        val t1 = System.nanoTime
        sample.foreach((a, b, c) => before(a, b, c): Unit)
        val t2 = System.nanoTime
        sample.foreach((a, b, c) => Verdicts.Direct.witness(a, b, c): Unit)
        val t3 = System.nanoTime
        (o + t2 - t1, n + t3 - t2)
      }
      val verdictsAgree =
        sample.forall((a, b, c) => Right(before(a, b, c)) == Verdicts.Direct.witness(a, b, c))
      println(
        f"alternating: before ${oldNs / 4e3 / sample.size.max(1)}%.1f us, now ${newNs / 4e3 / sample.size.max(1)}%.1f us each, verdicts agree: $verdictsAgree"
      )
      val mx = ManagementFactory.getThreadMXBean.asInstanceOf[com.sun.management.ThreadMXBean]
      val a0 = mx.getThreadAllocatedBytes(Thread.currentThread.threadId)
      sample.foreach((a, b, c) => Verdicts.Direct.witness(a, b, c): Unit)
      println(
        s"allocation: ${(mx.getThreadAllocatedBytes(Thread.currentThread.threadId) - a0) / sample.size.max(1)} bytes per verification"
      )
      // what the header side costs per block: the operational certificate with its KES signature,
      // and the two VRF proofs of a TPraos header (a wrong alpha costs the same as a right one)
      val headers = decoded.map(_._1.header).take(200)
      def perHeader(f: => Unit): Double =
        val t0 = System.nanoTime
        f
        (System.nanoTime - t0) / 1e3 / headers.size.max(1)
      def opCerts(): Unit =
        headers.foreach(h => Verdicts.Direct.opCert(h, BigInt(129600), BigInt(62)): Unit)
      opCerts() // JIT
      println(f"operational certificate + KES: ${perHeader(opCerts())}%.1f us per header")
      val alpha = Bytes.fromArray(Array.fill[Byte](32)(7))
      def vrfs(): Unit =
        headers.foreach { h =>
          val certs = h.vrf match
            case xyz.kd5ujc.scarab.ledger.HeaderVrf.TPraos(n, l) => Vector(n, l)
            case xyz.kd5ujc.scarab.ledger.HeaderVrf.Praos(r)     => Vector(r)
          certs.foreach(c => Verdicts.Direct.tpraosVrf(alpha, h.vrfVkey, c.proof, c.output): Unit)
        }
      vrfs() // JIT
      println(f"VRF proofs of a header: ${perHeader(vrfs())}%.1f us per header")
    }
    val cpus = Runtime.getRuntime.availableProcessors
    val os = ManagementFactory.getOperatingSystemMXBean
      .asInstanceOf[com.sun.management.OperatingSystemMXBean]
    def run(): (Double, Double) =
      val cache = VerificationCache.unsafe(cpus, layout = setup.layout)
      val cpu0 = os.getProcessCpuTime
      val t0 = System.nanoTime
      fs2.Stream
        .emits(batches)
        .covary[IO]
        .parEvalMapUnordered(inFlight)(b => cache.warm[IO](b, praos, cpus))
        .compile
        .drain
        .unsafeRunSync()
      val wall = (System.nanoTime - t0) / 1e9
      val cpu = (os.getProcessCpuTime - cpu0) / 1e9
      // the rules look up every witness once
      triples.flatten.foreach((a, b, c) => cache.witness(a, b, c): Unit)
      println(
        s"  warm computed ${cache.warmedStats} (skipped/total), rules lookups hit ${cache.witnessStats}"
      )
      cache.shutdown()
      (raws.size / wall, cpu / wall)
    run(): Unit // warm-up: JIT, tables
    val (rate, cores) = run()
    println(
      f"cpus=$cpus batch=$batch inFlight=$inFlight blocks=${raws.size} blocks/s=$rate%.1f cores=$cores%.2f"
    )
