// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.era.conway

import java.lang.management.ManagementFactory
import java.nio.file.{Files, Path}
import scala.jdk.CollectionConverters.*
import xyz.kd5ujc.scarab.codec.{Bytes, Cbor}
import xyz.kd5ujc.scarab.ledger.{Block, DetachedRecords, LedgerDecodeError, TxEnvelope}
import xyz.kd5ujc.scarab.ledger.era.EraTxError
import xyz.kd5ujc.scarab.node.mempool.ConwayRead
import xyz.kd5ujc.scarab.protocol.{Era, StateLayout}

/** Development tool: what reading Conway transactions into the era's types costs in block form
  * ([[ConwayTx.decode]]), mempool envelope form ([[ConwayTx.fromEnvelope]]), and the node's pool
  * route (`DetachedRecords` + `ConwayRead.fromNode`).
  *
  * `tools/runMain xyz.kd5ujc.scarab.ledger.era.conway.ConwayDecodeBench [rounds] [warm-up]
  * [copies]` from the checkout's root (40 rounds, 20 warm-up rounds and 8 copies when not given).
  * Not a gate.
  */
@SuppressWarnings(
  Array("org.wartremover.warts.Var", "org.wartremover.warts.While", "org.wartremover.warts.Null")
)
object ConwayDecodeBench:
  private val bean = ManagementFactory.getThreadMXBean.asInstanceOf[com.sun.management.ThreadMXBean]
  @volatile private var sink: AnyRef = null

  private final case class Sample(ns: Long, bytes: Long)

  private val layout = StateLayout.Node11_1

  private def hexLines(path: String): Vector[Bytes] =
    Files
      .readAllLines(Path.of(path))
      .asScala
      .toVector
      .map(_.trim.split("\\s+").last)
      .filter(h => h.nonEmpty && !h.startsWith("8200") && !h.startsWith("8201"))
      .flatMap(Bytes.fromHex(_).toOption)

  private def transactions: Vector[Block.Transaction] =
    val blocks = Vector(
      "fixtures/eras/blocks.hex",
      "fixtures/preview/conway.hex",
      "fixtures/preview/conway-governance.hex",
      "fixtures/preview/duplicate-redeemer-conway.hex"
    ).flatMap(hexLines)
      .flatMap(Block.decodeShelley(_).toOption)
      .collect {
        case b: Block.Shelley if b.era == Era.Conway => b.transactions
      }
      .flatten
    val preprod = Files
      .list(Path.of("fixtures/preprod"))
      .iterator()
      .asScala
      .map(_.toString)
      .filter(p => p.contains("/tx-") && p.endsWith(".hex"))
      .toVector
      .sorted
      .flatMap(p => Bytes.fromHex(Files.readString(Path.of(p)).trim).toOption)
      .flatMap(raw => ConwayTx.fromEnvelope(raw, layout).toOption.map(_ => raw))
      .flatMap(raw =>
        Cbor
          .decode(raw)
          .toOption
          .flatMap(TxEnvelope.parts(_, Era.Conway).toOption)
      )
    blocks ++ preprod

  private val blockDecode: Block.Transaction => AnyRef = ConwayTx.decode(_, layout)
  private val mempoolEnvelope: Bytes => AnyRef = ConwayTx.fromEnvelope(_, layout)

  private val poolDecode: Bytes => AnyRef = raw =>
    val detached = DetachedRecords.mayHold(raw)
    DetachedRecords
      .read(raw, Cbor.Limits.Unbounded, DetachedRecords.Shapes.transaction(Era.Conway))(e =>
        EraTxError.Decode(LedgerDecodeError.Syntax(e))
      )(ConwayRead.fromNode(_, layout, detached).left.map(_._2))

  private def run[A](inputs: Vector[A])(f: A => AnyRef): Sample =
    val before = bean.getCurrentThreadAllocatedBytes
    val t0 = System.nanoTime()
    var j = 0
    while j < inputs.size do
      sink = f(inputs(j))
      j += 1
    Sample(System.nanoTime() - t0, bean.getCurrentThreadAllocatedBytes - before)

  private def median(xs: Seq[Double]): Double =
    val s = xs.sorted
    if s.size % 2 == 1 then s(s.size / 2)
    else (s(s.size / 2 - 1) + s(s.size / 2)) / 2

  private def report(name: String, samples: Seq[Sample]): Unit =
    val ms = samples.map(_.ns / 1e6)
    println(
      f"RESULT $name%-22s median ${median(ms)}%8.2f ms  range ${ms.min}%8.2f to ${ms.max}%8.2f ms  allocated ${median(samples.map(_.bytes.toDouble)) / 1e6}%8.1f MB"
    )

  def main(args: Array[String]): Unit =
    val rounds = args.lift(0).flatMap(_.toIntOption).getOrElse(40)
    val warmUp = args.lift(1).flatMap(_.toIntOption).getOrElse(20)
    val copies = args.lift(2).flatMap(_.toIntOption).getOrElse(8)
    val txs = transactions
    val parts = Vector.fill(copies)(txs).flatten
    val wholes = parts.map(TxEnvelope.envelope)
    val refused = txs.count(t => ConwayTx.decode(t, layout).isLeft)
    val bytes = txs.map(_.size).sum
    println(
      s"transactions: ${txs.size}, $bytes bytes, timed ${parts.size} a round in each form; $refused refused"
    )
    println(
      s"jvm ${System.getProperty("java.vm.version")}, processors ${Runtime.getRuntime.availableProcessors}, rounds $rounds, warm-up $warmUp"
    )
    def round(): (Sample, Sample, Sample) =
      (
        run(parts)(blockDecode),
        run(wholes)(mempoolEnvelope),
        run(wholes)(poolDecode)
      )
    (0 until warmUp).foreach(_ => round())
    val samples = (0 until rounds).map(_ => round())
    report("block", samples.map(_._1))
    report("mempool", samples.map(_._2))
    report("pool route", samples.map(_._3))
    if sink == null then println("no result")
