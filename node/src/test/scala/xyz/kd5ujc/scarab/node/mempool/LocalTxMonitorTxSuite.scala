// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node.mempool

import xyz.kd5ujc.scarab.ledger.EraDefaultReaders.*
import xyz.kd5ujc.scarab.node.EraDefaultNode.*
import xyz.kd5ujc.scarab.codec.{Bytes, Cbor, Value}
import xyz.kd5ujc.scarab.ledger.era.IsPhase2Valid
import xyz.kd5ujc.scarab.ledger.era.dijkstra.DijkstraTx
import xyz.kd5ujc.scarab.ledger.byron.ByronTransport
import xyz.kd5ujc.scarab.node.mempool.LocalMonitor.MonitorTx
import xyz.kd5ujc.scarab.node.mempool.LocalMonitor.MonitorTx.SubmissionEra
import xyz.kd5ujc.scarab.protocol.{Era, ReferenceBuild}

/** What `ReplyNextTx` carries of a held transaction (`LocalTxMonitorTx`, rc-2026w51): the cases of
  * the reference's `Test.Consensus.Shelley.LocalTxMonitorTx` (ouroboros-consensus ee9649b0
  * `ouroboros-consensus-cardano/test/shelley-test/Test/Consensus/Shelley/LocalTxMonitorTx.hs:59-110`)
  * on the reference's own example transactions, the `GenTx_<era>` goldens of
  * `ouroboros-consensus-cardano/golden/cardano/QueryVersion3/CardanoNodeToClientVersion19` at
  * ee9649b0 (`Examples.exampleGenTx`, which the reference's cases read), written out byte for byte
  * below.
  */
class LocalTxMonitorTxSuite extends xyz.kd5ujc.scarab.network.FailsOnUncaught:
  private def hex(s: String): Bytes = Bytes.fromHex(s).fold(e => fail(e.message), identity)

  /** The `GenTx_<era>` goldens of Byron to Conway: Byron's `[0, MempoolPayload]`, the others'
    * `[era, #6.24(tx)]`.
    */
  private val genTx: Vector[(SubmissionEra, Bytes)] = Vector(
    SubmissionEra.Byron -> hex(
      "8200820082839f8200d81858258258204ba839c420b3d2bd439530f891cae9a5d4c4d812044630dac72e8e0962fe" +
        "eecc182fff9f8282d818582183581caa5372095aaa680d19d4ca496983a145709c3be18b0d4c83cb7bdc5ea0001a" +
        "32dc988e182fffa0818200d81858858258404b6d7977346c4453453553346653483665744e6f756958657a437945" +
        "6a4b63337447346a61306b466a4f38717a616932365a4d5055454a66457931356f78356b5840688aad857bc7ff30" +
        "fc6862da1be281f420c65271b76ab19782ff40e2955af88819c38e5c79138f28073abae152c882258b4420a0c1c9" +
        "fdd26c98812697fc3e00"
    ),
    SubmissionEra.Shelley -> hex("8201d8185483a4008001800200031bffffffffffffffffa0f6"),
    SubmissionEra.Allegra -> hex("8202d8184a83a3008001800200a0f6"),
    SubmissionEra.Mary -> hex("8203d8184a83a3008001800200a0f6"),
    SubmissionEra.Alonzo -> hex("8204d8184b84a3008001800200a0f5f6"),
    SubmissionEra.Babbage -> hex("8205d8184b84a3008001800200a0f5f6"),
    SubmissionEra.Conway -> hex("8206d8184e84a300d901028001800200a0f5f6")
  )

  private val genTxDijkstra = hex("8207d8184d83a300d901028001800200a0f6")

  /** The transaction inside a `[era, #6.24(tx)]` item, and the era index. */
  private def unwrapped(item: Bytes): (BigInt, Bytes) =
    Cbor.decode(item, Cbor.Limits.Unbounded).fold(e => fail(e.toString), _.value) match
      case Value.Arr(Vector(era, inner)) =>
        (era.value, inner.value) match
          case (Value.UInt(index), Value.Tag(t, payload)) if t == BigInt(24) =>
            payload.value match
              case Value.ByteString(raw) => (index, raw)
              case other                 => fail(s"not a byte string: $other")
          case other => fail(s"not an era-tagged CBOR-in-CBOR item: $other")
      case other => fail(s"not a two-item list: $other")

  /** A transaction in its block form, read as the reference's client reads it
    * (`decodeDijkstraTopTxInBlock`, [[DijkstraTx.inBlock]]).
    */
  private def inBlock(payload: Bytes) =
    val node = Cbor.decode(payload, Cbor.Limits.Unbounded).fold(e => fail(e.toString), identity)
    DijkstraTx.inBlock(node).fold(e => fail(e.toString), identity)

  private def read(era: Era, raw: Bytes): InEra =
    MempoolState.read(Submission(era.index, raw), ReferenceBuild.Leios) match
      case Right(MempoolState.Read.Decoded(t)) => t
      case other                               => fail(s"$era's example is not read: $other")

  private def dijkstraRead: DijkstraRead =
    DijkstraRead.submitted(unwrapped(genTxDijkstra)._2).fold(e => fail(e.toString), identity)

  test("a Dijkstra transaction keeps either phase-2 flag through node-to-client") {
    // the example's mempool form `[body, wits, null]`, and its block form with the flag last, by
    // hand: a list of four, the three parts as they are, then `true` or `false`
    val (index, mempoolForm) = unwrapped(genTxDijkstra)
    assertEquals(index, BigInt(Era.Dijkstra.index))
    assertEquals(mempoolForm.take(1), hex("83"))
    Vector(IsPhase2Valid.Phase2Valid -> "f5", IsPhase2Valid.Phase2Invalid -> "f4").foreach {
      (flag, flagByte) =>
        val tx = dijkstraRead.withIsValid(flag).tx
        val encoded = MonitorTx.Block(tx).encoded
        val blockForm = hex("84") ++ mempoolForm.drop(1) ++ hex(flagByte)
        assertEquals(encoded, LocalMonitor.wrapTx(Era.Dijkstra, blockForm), s"$flag")
        assertEquals(encoded, hex(s"8207d8184e84a300d901028001800200a0f6$flagByte"), s"$flag")
        // decoded as the reference's client decodes it (`decodeDijkstraTopTxInBlock`): the same
        // transaction, with its flag
        val (era, payload) = unwrapped(encoded)
        assertEquals(era, BigInt(Era.Dijkstra.index))
        val decoded = inBlock(payload)
        assertEquals(decoded, tx, s"$flag")
        assertEquals(DijkstraTx.isValid(decoded), flag)
    }
  }

  test("a Dijkstra transaction the pool holds is listed in its block form, not its mempool form") {
    val t = read(Era.Dijkstra, unwrapped(genTxDijkstra)._2)
    assertEquals(MonitorTx.of(t), MonitorTx.Block(dijkstraRead.tx))
    assertEquals(MonitorTx.of(t).encoded, hex("8207d8184e84a300d901028001800200a0f6f5"))
    assertNotEquals(MonitorTx.of(t).encoded, genTxDijkstra)
  }

  test("a Conway transaction is sent with the same bytes as GenTx") {
    val conway =
      genTx.collectFirst { case (SubmissionEra.Conway, item) => item }.getOrElse(fail("no Conway"))
    assertEquals(MonitorTx.of(read(Era.Conway, unwrapped(conway)._2)).encoded, conway)
  }

  /** What a `GenTx` decodes to. */
  private enum DecodedGenTx:
    case Byron(raw: Bytes)
    case Decoded(transaction: InEra)

  /** A `GenTx` decoded as LocalTxSubmission reads it, which must succeed: its era and transaction
    * ([[LocalSubmission.unwrap]]), then Byron's payload read whole by its checker
    * ([[ByronTransport.mempoolPayload]]; Scarab keeps a Byron transaction as its bytes alone, the
    * bytes the reference's annotations hold) and every other era's transaction decoded in its era
    * ([[MempoolState.read]]), as `decodeByronGenTx` and the Shelley-based decoders give the
    * reference test its two `GenTx` values (`LocalTxMonitorTx.hs:74-83`, ouroboros-consensus
    * ee9649b0).
    */
  private def decodedAsGenTx(era: SubmissionEra, item: Bytes): DecodedGenTx =
    LocalSubmission.unwrap(item) match
      case Left(e) => fail(s"$era: not a GenTx: $e")
      case Right(sub) =>
        era match
          case SubmissionEra.Byron =>
            assertEquals(ByronTransport.mempoolPayload(sub.raw), Right(()), s"$era")
            DecodedGenTx.Byron(sub.raw)
          case _ =>
            MempoolState.read(sub, ReferenceBuild.Leios) match
              case Right(MempoolState.Read.Decoded(transaction)) =>
                DecodedGenTx.Decoded(transaction)
              case other => fail(s"$era: not decoded: $other")

  test("pre-Dijkstra monitor replies decode as GenTx: the GenTx bytes, era by era") {
    genTx.foreach { (era, item) =>
      val raw = LocalSubmission.unwrap(item).fold(e => fail(e.toString), _.raw)
      // the monitor's item made apart from its codec (`preDijkstraMonitorTx`): from the pool's
      // reading of the transaction, and Byron's, which the pool does not hold, from its payload
      val monitorTx = era match
        case SubmissionEra.Byron => MonitorTx.Submission(era, raw)
        case _                   => MonitorTx.of(read(era.era, raw))
      assertEquals(monitorTx, MonitorTx.Submission(era, raw), s"$era")
      val bytes = monitorTx.encoded
      assertEquals(bytes, item, s"$era")
      // decoded by the decoder of `GenTx`, as the reference's client decodes it, both decodings
      // succeeding: the same `GenTx` as the golden's
      assertEquals(decodedAsGenTx(era, bytes), decodedAsGenTx(era, item), s"$era")
    }
  }

  test("a Cardano client decodes a Dijkstra transaction's phase-2 flag") {
    val invalid = dijkstraRead.withIsValid(IsPhase2Valid.Phase2Invalid).tx
    val (era, payload) = unwrapped(MonitorTx.Block(invalid).encoded)
    assertEquals(Era.fromIndex(era), Some(Era.Dijkstra))
    val decoded = inBlock(payload)
    assertEquals(DijkstraTx.isValid(decoded), IsPhase2Valid.Phase2Invalid)
  }
