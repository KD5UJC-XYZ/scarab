// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node.ntc

import java.nio.file.{Files, Path}
import java.nio.charset.StandardCharsets.UTF_8
import java.security.MessageDigest
import io.circe.{Json, JsonObject}
import io.circe.parser.parse
import java.util.zip.GZIPInputStream
import scala.io.Source
import scala.jdk.CollectionConverters.*
import scala.util.Using
import xyz.kd5ujc.scarab.codec.{Bytes, Cbor, Node}
import xyz.kd5ujc.scarab.consensus.state.MirrorState
import xyz.kd5ujc.scarab.ledger.{Block, Header}
import xyz.kd5ujc.scarab.node.{MirrorSteps, NodeSetup}
import xyz.kd5ujc.scarab.node.read.ChainRead.given
import xyz.kd5ujc.scarab.models.runtime.{Codec, Decoded, DecodeError}
import xyz.kd5ujc.scarab.protocol.{
  CardanoBlockFetch,
  ChainSync,
  Era,
  NtNHeader,
  NtcVersion,
  ReferenceBuild,
  StateLayout
}
import xyz.kd5ujc.scarab.storage.haskell.state.{
  Envelope,
  HaskellLedgerFile,
  HaskellState,
  LeiosStateCodecs,
  ReferenceLayout
}

/** Original W49 consensus network and disk examples, and ledger-tip answers for their headers. */
class W49ConsensusGoldenSuite extends munit.FunSuite:
  private def hex(s: String): Bytes = Bytes.fromHex(s).fold(e => fail(e.message), identity)

  private def readRows(name: String): Vector[(String, Bytes)] =
    val file = Path.of("fixtures/reference/consensus-w49-goldens", name)
    Using.resource(
      Source.fromInputStream(new GZIPInputStream(Files.newInputStream(file)), "UTF-8")
    ) {
      _.getLines()
        .drop(1)
        .map { line =>
          val cols = line.split('\t')
          cols(0) -> hex(cols(1))
        }
        .toVector
    }

  private val rows = readRows("blocks-headers-tips.tsv.gz")
  private val byPath = rows.toMap
  private val build = ReferenceBuild.Leios
  private val epochSlots = BigInt(21600)
  private val tips = rows.collect {
    case (path, raw) if path.startsWith("cardano/") && path.contains("/Result_") =>
      path.split('/').last.split('_')(1) -> raw
  }.toMap

  private def verifyPoint(h: Header): Unit =
    if h.era == Era.Byron then
      val kind = if h.isBoundary then "EBB" else "regular"
      val raw = byPath(s"cardano/CardanoNodeToNodeVersion2/SerialisedHeader_Byron_$kind")
      val wire = NtNHeader.codec.decode(raw).fold(e => fail(e.toString), identity)
      val original = Header.fromNtN(wire, epochSlots, build).fold(e => fail(e.message), identity)
      assertEquals(h.point, original.point)
    else
      val point = ChainSync.encodePoint(h.point).fold(e => fail(e.toString), identity)
      assertEquals(hex("81") ++ point, tips(h.era.toString))

  test(
    "W49 serialized blocks and headers retain their exact wire bytes and produce the reference ledger tip"
  ) {
    val cases = rows.filterNot(_._1.contains("/Result_"))
    assertEquals(cases.size, 63)
    cases.foreach { (path, raw) =>
      val name = path.split('/').last
      if name.contains("Header") then
        val full =
          if path.startsWith("shelley/") then hex("8201") ++ raw
          else if path.startsWith("byron/") then hex("8200") ++ raw
          else raw
        val n = NtNHeader.codec.decode(full).fold(e => fail(s"$path: $e"), identity)
        assertEquals(NtNHeader.codec.encode(n), Right(full), path)
        val h =
          Header.fromNtN(n, epochSlots, build).fold(e => fail(s"$path: ${e.message}"), identity)
        verifyPoint(h)
      else
        val block =
          if path.contains("/disk/") then raw
          else
            val codec = CardanoBlockFetch.payloadCodec()
            val decoded = codec.decode(raw).fold(e => fail(s"$path: $e"), identity)
            assertEquals(codec.encode(decoded), Right(raw), path)
            decoded.bytes
        val full = if path.startsWith("shelley/") then hex("8202") ++ block else block
        val decoded =
          Block.decode(full, epochSlots, build).fold(e => fail(s"$path: ${e.message}"), identity)
        verifyPoint(decoded.header)
    }
  }

  // The w51 files of version 24 (CardanoNodeToClientVersion20, ShelleyNodeToClientVersion16) are byte-identical
  // to these of version 23, so the same answers are asked in sessions at both versions (#1810).
  test("GetLedgerTip on V23 and V24 emits the reference answer for each acquired era") {
    val states = W49ConsensusGoldenSuite.statesByEra(this)
    val env = NtcGolden.queryEnv.copy(reference = ReferenceLayout.of(build))
    val results = rows.filter(_._1.contains("/Result_"))
    assertEquals(results.size, 8)
    for
      version <- Vector(NtcVersion.V23, NtcVersion.V24)
      (path, raw) <- results
    do
      val single = path.startsWith("shelley/")
      val name = if single then "Shelley" else path.split('/').last.split('_')(1)
      val era = Era.valueOf(name)
      val headerPath = s"cardano/CardanoNodeToNodeVersion2/Header_$name"
      val header = NtNHeader.codec.decode(byPath(headerPath)).fold(e => fail(e.toString), identity)
      val h = Header.fromNtN(header, epochSlots, build).fold(e => fail(e.message), identity)
      assertEquals(h.era, era)
      val ask = NtcQuery
        .decode(hex(f"8200820082${era.index}%02x8100"), StateLayout.Leios, version)
        .fold(e => fail(e.toString), identity)
      val answer = QueryAnswers.answerOrWhy(
        env,
        QueryView(h.point, Some(h.blockNo), states(era)),
        Map.empty,
        ask,
        version
      )
      assertEquals(answer, Right(if single then hex("81") ++ raw else raw), s"$version $path")
  }

  private def roundTrip[A](codec: Codec[A], original: Bytes): Unit =
    val state =
      codec.decodeBytes(original, HaskellState.limits).fold(e => fail(e.toString), identity)
    assertEquals(codec.write(state), Right(original))

  private def embeddedUtxo[A](result: Decoded[A]): Unit =
    val failure = result.swap.toOption.getOrElse(fail("expected a populated inline UTxO refusal"))
    assertEquals(
      failure.kind,
      DecodeError.Kind.Unsupported("UTxO entries in the state file (they are in tables)")
    )
    assertEquals(failure.path.takeRight(2), List("utxo", "utxo"))

  private def ledgerState[A](codec: Codec[A], raw: Bytes, era: Era): Unit =
    if era == Era.Byron then roundTrip(codec, raw)
    else embeddedUtxo(codec.decodeBytes(raw, HaskellState.limits))

  private def fields(n: Node, count: Int): Vector[Node] =
    val a = n.items.fold(fail("expected array"))(_.toVector)
    assertEquals(a.size, count)
    a

  private def checkSingleExt(raw: Bytes, era: Era): Unit =
    val parts =
      fields(Cbor.decode(raw, HaskellState.limits).fold(e => fail(e.message), identity), 3)
    ledgerState(LeiosStateCodecs.ledgerFileEra(era), parts(0).original, era)
    val header = fields(parts(1), 2)
    if era == Era.Byron then
      val tip = fields(header(0), 1).head.original
      roundTrip(LeiosStateCodecs.annTip, hex("8200") ++ tip)
    else assertEquals(header(0).original, hex("80"))
    roundTrip(LeiosStateCodecs.chainDepStateOf(era), header(1).original)
    roundTrip(LeiosStateCodecs.perasState, parts(2).original)

  private val disk = readRows("disk-states.tsv.gz")

  test("all 30 changed W49 disk examples are present") {
    assertEquals(disk.size, 30)
  }

  disk.foreach { (path, raw) =>
    test(path) {
      val parts = path.split('/')
      val kind = parts.last.takeWhile(_ != '_')
      if parts(0) == "cardano" then
        val era = Era.valueOf(parts.last.split('_')(1))
        kind match
          case "LedgerState" =>
            ledgerState(
              Envelope.telescope(StateLayout.Leios, LeiosStateCodecs.ledgerFileEra),
              raw,
              era
            )
          case "ChainDepState" =>
            roundTrip(Envelope.telescope(StateLayout.Leios, LeiosStateCodecs.chainDepStateOf), raw)
          case "ExtLedgerState" =>
            // W49 writes the same encodeDiskExtLedgerState payload inside a version-2 snapshot.
            val withVersion = hex("8202") ++ raw
            val decoded = HaskellLedgerFile.decode(withVersion, StateLayout.Leios)
            if era == Era.Byron then
              val file = decoded.fold(e => fail(e.toString), identity)
              assertEquals(file.era, era)
              assertEquals(HaskellLedgerFile.encode(file, StateLayout.Leios), Right(withVersion))
            else embeddedUtxo(decoded)
          case other => fail(s"unexpected HFC disk example $other")
      else
        val era = if parts(0) == "byron" then Era.Byron else Era.Shelley
        kind match
          case "LedgerState"    => ledgerState(LeiosStateCodecs.ledgerFileEra(era), raw, era)
          case "ChainDepState"  => roundTrip(LeiosStateCodecs.chainDepStateOf(era), raw)
          case "ExtLedgerState" => checkSingleExt(raw, era)
          case other            => fail(s"unexpected single-era disk example $other")
    }
  }

  // the examples of rc-2026w51 (ouroboros-consensus ee9649b0) are these bytes, unchanged
  test("DebugChainDepState answers each era's example state in the example's own bytes") {
    val states = W49ConsensusGoldenSuite.statesByEra(this)
    val env = NtcGolden.queryEnv.copy(reference = ReferenceLayout.of(build))
    val telescope = Envelope.telescope(StateLayout.Leios, LeiosStateCodecs.chainDepStateOf)
    Era.values.toVector.filter(_ != Era.Byron).foreach { era =>
      val raw = disk.toMap.apply(s"cardano/disk/ChainDepState_$era")
      val dep =
        telescope.decodeBytes(raw, HaskellState.limits).fold(e => fail(e.toString), identity)
      val held = states(era)
      val state =
        held.copy(ext = held.ext.copy(headerState = held.ext.headerState.copy(chainDep = dep)))
      // the telescope's last item is `[start of the era, the era's state]`
      val item = Cbor.decode(raw, HaskellState.limits).fold(e => fail(e.message), identity)
      val expected = fields(fields(item, era.index + 1).last, 2)(1).original
      val h = Header
        .fromNtN(
          NtNHeader.codec
            .decode(byPath(s"cardano/CardanoNodeToNodeVersion2/Header_$era"))
            .fold(e => fail(e.toString), identity),
          epochSlots,
          build
        )
        .fold(e => fail(e.message), identity)
      val ask = NtcQuery
        .decode(hex(f"8200820082${era.index}%02x810d"), StateLayout.Leios, NtcVersion.V24)
        .fold(e => fail(e.toString), identity)
      val answer = QueryAnswers.answerOrWhy(
        env,
        QueryView(h.point, Some(h.blockNo), state),
        Map.empty,
        ask,
        NtcVersion.V24
      )
      assertEquals(answer, Right(hex("81") ++ expected), era.toString)
    }
  }

  private val genesis = Path.of("fixtures/dijkstra-devnet-w49/genesis")

  private def jsonFile(name: String): Json =
    parse(Files.readString(genesis.resolve(name))).fold(e => fail(e.message), identity)

  private def ledgerConfig(config: JsonObject => JsonObject, dijkstra: Option[Json]): Node =
    val setup = NodeSetup
      .fromFiles(build) { name =>
        if name == "config.json" then
          Some(
            jsonFile(name)
              .mapObject(o => config(o.remove("DijkstraGenesisHash")))
              .noSpaces
              .getBytes(UTF_8)
          )
        else if name == "dijkstra-genesis.json" then dijkstra.map(_.noSpaces.getBytes(UTF_8))
        else
          Option.when(Files.exists(genesis.resolve(name)))(
            Files.readAllBytes(genesis.resolve(name))
          )
      }
      .fold(e => fail(e.message), identity)
    val encoded = setup.ledgerConfig.fold(e => fail(e.message), _.at(NtcVersion.LatestReleased))
    Cbor.decode(encoded, HaskellState.limits).fold(e => fail(e.message), identity)

  private def child(n: Node, indices: Int*): Node =
    indices.foldLeft(n)((p, i) =>
      p.items.flatMap(_.drop(i).nextOption()).getOrElse(fail(s"no child $i"))
    )

  test(
    "W49 DebugLedgerConfig carries the published Dijkstra genesis and the configured transition"
  ) {
    // exampleDijkstraGenesis, cardano-ledger 7e72138b Dijkstra/Examples.hs:184-218, differs from
    // the private devnet in these limits and Peras values. Both use the same 369 V4 cost parameters.
    val sample = jsonFile("dijkstra-genesis.json").deepMerge(parse("""{
      "maxEndorserBlockReferencesSize": 100000, "maxEndorserBlockTxsSize": 1000000,
      "maxRefScriptSizePerEndorserBlock": 4194304, "perasMinCandidateBlockAge": 90,
      "perasHealingFactor": 0.5, "perasCertBoost": 15, "perasTargetCommitteeSize": 800,
      "perasBootstrapRound": 0, "perasQuorumThresholdSafetyMargin": 0.05
    }""").fold(e => fail(e.message), identity))
    val actual = ledgerConfig(identity, Some(sample))
    val raw =
      Files.readAllBytes(Path.of("fixtures/reference/consensus-w49-goldens/ledger-config.cbor"))
    val original =
      Cbor.decode(Bytes.fromArray(raw), HaskellState.limits).fold(e => fail(e.message), identity)
    assertEquals(child(actual, 1, 7, 11).original, child(original, 1, 7, 11).original)
    assertEquals(child(actual, 1, 6, 12).original, hex("820101"))
    assertEquals(child(actual, 1, 7, 12).original, hex("8102"))
    // the shape's parameters: a fifth item, the Peras round length, in Dijkstra only
    val items =
      (0 to 7).toVector.map(i => (n: Node) => child(n, 0, i).items.fold(0)(_.toVector.size))
    assertEquals(items.map(_(actual)), Vector.fill(7)(4) :+ 5)
    assertEquals(items.map(_(actual)), items.map(_(original)))
    assertEquals(child(actual, 0, 7, 4).original, child(original, 0, 7, 4).original)
  }

  test(
    "W49 DebugLedgerConfig with no Dijkstra genesis uses the node's own default model and version trigger"
  ) {
    val actual =
      ledgerConfig(_.remove("DijkstraGenesisFile").remove("TestDijkstraHardForkAtEpoch"), None)
    val pp = fields(child(actual, 1, 7, 11, 0), 24)
    val model = fields(pp(6), 233)
    val digest = MessageDigest.getInstance("SHA-256").digest(pp(6).original.toArray)
    assertEquals(
      Bytes.fromArray(digest),
      hex("ba9af1dc5e0a534049ca07dc2a4a3ce6838dde7a1ca3620ab059bc7558c830c9")
    )
    assertEquals(model.last.original, hex("01"))
    assertEquals(pp(4).original, hex("f6"))
    assertEquals(pp(20).original, hex("80"))
    assertEquals(child(actual, 1, 6, 12).original, hex("82000c"))
  }

object W49ConsensusGoldenSuite:
  /** A state of each Shelley-based era: Shelley to Conway's of the eras capture
    * ([[NtcGolden.statesByBlock]]), and Dijkstra's after the first 37 blocks of the private W49
    * Dijkstra devnet (`fixtures/dijkstra-devnet-w49`), replayed under the Leios build.
    */
  def statesByEra(a: munit.Assertions): Map[Era, MirrorState] =
    val build = ReferenceBuild.Leios
    val dir = Path.of("fixtures/dijkstra-devnet-w49")
    val setup =
      NodeSetup.fromDirectory(build)(dir.resolve("genesis")).fold(e => a.fail(e.message), identity)
    val dijkstra = Files
      .readAllLines(dir.resolve("blocks.tsv"))
      .asScala
      .iterator
      .drop(1)
      .take(37)
      .foldLeft(setup.mirrorStart) { (s, row) =>
        val raw = Bytes.fromHex(row.split('\t')(4)).fold(e => a.fail(e.message), identity)
        val block = Block
          .decode(raw, setup.praos.geometry.byron.epochSlots, build)
          .fold(e => a.fail(e.message), identity)
        MirrorSteps.block(setup, s, block.header, raw).fold(e => a.fail(e.toString), identity)
      }
    NtcGolden.statesByBlock.map((b, s) => b.era -> s).toMap.updated(Era.Dijkstra, dijkstra)
