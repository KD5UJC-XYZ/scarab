// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.fuzz

import cats.syntax.all.*
import java.nio.file.{Files, Path}
import xyz.kd5ujc.scarab.ledger.EraDefaultReaders.*
import xyz.kd5ujc.scarab.codec.{Bytes, Cbor, Node, Value}
import xyz.kd5ujc.scarab.protocol.{Era, NtNHeader, StateLayout}
import xyz.kd5ujc.scarab.ledger.{Block, DetachedRecords, ReferenceCorpus, TxEnvelope}
import xyz.kd5ujc.scarab.ledger.byron.ByronBody
import xyz.kd5ujc.scarab.ledger.era.EraTxBody
import xyz.kd5ujc.scarab.ledger.era.allegra.AllegraTxBody
import xyz.kd5ujc.scarab.ledger.era.alonzo.{AlonzoTxBody, AlonzoTxCert}
import xyz.kd5ujc.scarab.ledger.era.babbage.{BabbageTxBody, BabbageTxCert}
import xyz.kd5ujc.scarab.ledger.era.conway.ConwayTxBody
import xyz.kd5ujc.scarab.ledger.era.mary.MaryTxBody
import xyz.kd5ujc.scarab.ledger.era.shelley.ShelleyTxBody
import scala.jdk.CollectionConverters.*
import scala.util.Random
import xyz.kd5ujc.scarab.models.gen.{CddlSampler, Config, Generator, QName}

/** The seeds the mutations start from: committed fixtures, and valid CBOR sampled from the pinned
  * CDDL.
  */
object Corpus extends munit.Assertions:
  /** Hex lines of the committed block fixtures (`[era tag, block]`), Byron to Conway. */
  private val blockFiles = Vector(
    "fixtures/preview/alonzo-first-20.hex",
    "fixtures/preview/alonzo-txs.hex",
    "fixtures/preview/babbage-mint.hex",
    "fixtures/preview/babbage-transition.hex",
    "fixtures/preview/conway-governance.hex",
    "fixtures/preview/conway.hex",
    "fixtures/preview/empty-redeemers.hex",
    "fixtures/preprod/blocks.hex",
    "fixtures/mainnet/byron-main-blocks.hex",
    "fixtures/mainnet/byron-tx-blocks.hex",
    "fixtures/eras/blocks.hex"
  )

  private def lines(file: String): Vector[Array[Byte]] =
    Files
      .readAllLines(Path.of(file))
      .asScala
      .toVector
      .map(_.trim)
      .filter(_.nonEmpty)
      .flatMap(l => Bytes.fromHex(l).toOption.map(_.toArray))

  /** Every committed block, a bounded sample of the 731 era blocks. */
  lazy val blocks: Vector[Array[Byte]] =
    val rnd = new Random(7)
    blockFiles.flatMap { f =>
      val ls = lines(f)
      if ls.size > 80 then rnd.shuffle(ls).take(80) else ls
    }

  /** Mainnet Byron slots per epoch (10 k). */
  val byronEpochSlots: BigInt = BigInt(21600)

  private lazy val decoded: Vector[Block] =
    blocks.flatMap(b => Block.decode(Bytes.fromArray(b), byronEpochSlots).toOption)

  private lazy val shelleyBlocks: Vector[Block.Shelley] = decoded.collect { case b: Block.Shelley =>
    b
  }

  def blocksOf(era: Era): Vector[Array[Byte]] =
    blocks.filter { b =>
      Block.decode(Bytes.fromArray(b), byronEpochSlots).toOption.exists(_.era == era)
    }

  /** Raw headers `[header_body, kes_signature]` of an era. */
  def rawHeaders(era: Era): Vector[Array[Byte]] =
    decoded.filter(_.era == era).collect { case b: Block.Shelley => b.header.raw.toArray }

  /** Node-to-node ChainSync header envelopes `[era, tag24(header)]`. */
  lazy val headerEnvelopes: Vector[Array[Byte]] =
    decoded.flatMap {
      case b: Block.Shelley =>
        NtNHeader.codec.encode(NtNHeader(b.era, b.header.raw, None)).toOption.map(_.toArray)
      case _ => None
    }

  /** The column `column` (hex) of a tab-separated fixture of the Leios testnet. */
  private def leiosColumn(file: String, column: Int): Vector[Array[Byte]] =
    Files
      .readAllLines(Path.of("fixtures", "leios", "testnet", file))
      .asScala
      .toVector
      .filterNot(l => l.startsWith("#") || l.isEmpty)
      .flatMap(l => Bytes.fromHex(l.split('\t')(column)).toOption.map(_.toArray))

  /** Header envelopes `[era, tag24(header)]` of the public Leios testnet (HFC index 6 and 7). */
  lazy val leiosEnvelopes: Vector[Array[Byte]] =
    leiosColumn("headers-notable.tsv", 5) ++ leiosColumn("headers-from-origin.tsv", 4).take(40)

  /** The 12-element Leios headers inside those envelopes. */
  lazy val leiosHeaders: Vector[Array[Byte]] =
    leiosEnvelopes.flatMap { e =>
      xyz.kd5ujc.scarab.protocol.HfcHeader.decode(Bytes.fromArray(e)).toOption.collect {
        case xyz.kd5ujc.scarab.protocol.HfcHeader.Supported(h) => h.raw.toArray
        case xyz.kd5ujc.scarab.protocol.HfcHeader.Dijkstra(r)  => r.toArray
      }
    }

  /** Blocks of tag 7 and 8 of the same chain. */
  lazy val leiosBlocks: Vector[Array[Byte]] = leiosColumn("blocks-rc-2026w44.tsv", 5)

  /** A column (hex) of a tab-separated file of the Conway to Dijkstra devnet chain, header skipped.
    */
  private def dijkstraColumn(file: String, column: Int): Vector[Array[Byte]] =
    Files
      .readAllLines(Path.of("fixtures", "dijkstra-devnet", file))
      .asScala
      .toVector
      .drop(1)
      .filter(_.startsWith("8\t"))
      .flatMap(l => Bytes.fromHex(l.split('\t')(column)).toOption.map(_.toArray))

  /** The Dijkstra blocks `[8, block]` of the devnet chain and the public Leios testnet. */
  lazy val dijkstraBlocks: Vector[Array[Byte]] =
    dijkstraColumn("blocks.tsv", 4) ++ leiosBlocks

  /** The Dijkstra headers of the devnet chain and the Leios testnet. */
  lazy val dijkstraHeaders: Vector[Array[Byte]] = dijkstraColumn("headers.tsv", 4) ++ leiosHeaders

  /** The transactions of the Dijkstra blocks in their block form, `is_valid` last. */
  lazy val dijkstraInBlock: Vector[Array[Byte]] =
    dijkstraBlocks
      .filter(b => xyz.kd5ujc.scarab.ledger.LeiosBlock.decode(Bytes.fromArray(b)).isRight)
      .flatMap(b =>
        xyz.kd5ujc.scarab.ledger.era.dijkstra.DijkstraCorpus
          .blockItems(Bytes.fromArray(b))
          .map(_.toArray)
      )

  /** The devnet's transaction in the mempool form (`transaction.json`) and the block forms. */
  lazy val dijkstraSubmitted: Vector[Array[Byte]] =
    "\"cborHex\"\\s*:\\s*\"([0-9a-f]+)\"".r
      .findFirstMatchIn(
        Files.readString(Path.of("fixtures", "dijkstra-devnet", "transaction.json"))
      )
      .flatMap(m => Bytes.fromHex(m.group(1)).toOption.map(_.toArray))
      .toVector ++ dijkstraInBlock

  /** The Dijkstra transactions of the reference's corpora: every transaction of the Leios build's
    * verdicts (`fixtures/reference/leios-testnet-blocks`, of either verdict), the transactions of
    * the reference's rule cases (`fixtures/reference/dijkstra-rules`), the crossing corpus's
    * mempool forms and the upstream example transaction (`fixtures/reference/dijkstra-tx-w49`).
    */
  lazy val dijkstraRecorded: Vector[Array[Byte]] =
    import xyz.kd5ujc.scarab.ledger.era.dijkstra.DijkstraCorpus as D
    val testnet = D.leiosCorpusRecorded
      .filter(_.hcursor.get[String]("kind").contains("tx"))
      .flatMap(_.hcursor.get[String]("bytes").toOption)
    val rules = D
      .jsonLines("fixtures/reference/dijkstra-rules/cases.jsonl")
      .flatMap(_.hcursor.get[String]("tx").toOption)
    val example =
      Files.readAllBytes(Path.of("fixtures", "reference", "dijkstra-tx-w49", "tx.cbor"))
    ((testnet ++ rules).map(D.hex) ++ D.crossingFormsRecorded).map(_.toArray) :+ example

  /** The bodies and the witness sets of those transactions. */
  def dijkstraParts(index: Int): Vector[Array[Byte]] =
    dijkstraInBlock.flatMap(t =>
      Cbor
        .decode(Bytes.fromArray(t))
        .toOption
        .flatMap(_.value match
          case Value.Arr(xs) => xs.lift(index).map(_.original.toArray)
          case _             => None)
    )

  def txBodies(era: Era): Vector[Array[Byte]] =
    shelleyBlocks.filter(_.era == era).flatMap(_.transactions.map(_.body.toArray)) ++
      lines("fixtures/reference/remaining-predicates/metadata-bodies.hex")
  def txWitnesses(era: Era): Vector[Array[Byte]] =
    shelleyBlocks.filter(_.era == era).flatMap(_.transactions.map(_.witnesses.toArray))
  def txAux(era: Era): Vector[Array[Byte]] =
    shelleyBlocks
      .filter(_.era == era)
      .flatMap(_.transactions.flatMap(_.auxiliaryData.map(_.toArray)))

  /** Whole transactions `[body, witnesses, is_valid, aux]` as a client submits them. */
  lazy val transactions: Vector[Array[Byte]] =
    shelleyBlocks.flatMap { b =>
      b.transactions.map { t =>
        val aux = t.auxiliaryData.fold(Array(0xf6.toByte))(_.toArray)
        Array(0x84.toByte) ++ t.body.toArray ++ t.witnesses.toArray ++
          Array((if t.isValid then 0xf5 else 0xf4).toByte) ++ aux
      }
    }

  /** Byron block bodies, as kept raw in `Block.Byron`. */
  lazy val byronBodies: Vector[Array[Byte]] =
    decoded.collect { case b: Block.Byron => b.body.toArray }

  /** All the small hex fixtures of the network directory (handshake, mux, BlockFetch envelopes). */
  lazy val networkFixtures: Vector[Array[Byte]] =
    val dirs = Vector("fixtures/network", "fixtures/network/block-fetch")
    dirs.flatMap { d =>
      Files
        .list(Path.of(d))
        .iterator()
        .asScala
        .filter(_.toString.endsWith(".hex"))
        .toVector
        .sorted
        .flatMap { p =>
          lines(p.toString)
        }
    }

  /** CBOR shapes that strain a decoder: bignums, nesting, indefinite items, tags, duplicate keys.
    */
  val tricky: Vector[Array[Byte]] =
    Vector(
      "00",
      "1bffffffffffffffff",
      "3bffffffffffffffff",
      "c249010000000000000000",
      "c34900ffffffffffffffff",
      "5f4101410241ffff",
      "7f6161ff",
      "9f9f9f9fffffffff",
      "bf6161bf6161f6ffff",
      "a2616101616102",
      "a1a1a1a1a100",
      "d818430102 03".replace(" ", ""),
      "d90102830102 03".replace(" ", ""),
      "d87982d87980d87a80",
      "d8799fd87980d87a9fffff",
      "82a0a0",
      "8301f5f6",
      "826161a1626263f6",
      "d9d9f700"
    ).map(h => Bytes.fromHex(h).fold(e => throw new IllegalStateException(e.toString), _.toArray))

  // --- CDDL sampling ------------------------------------------------------------------------------

  private val specs = "upstream/ouroboros-network/cardano-diffusion/protocols/cddl/specs"
  private val eraDir = "upstream/cardano-ledger/eras"
  private val eras = Vector("shelley", "allegra", "mary", "alonzo", "babbage", "conway", "dijkstra")

  /** The pinned CDDL of the mini-protocols and the eras, loaded as one schema (not the spike's own
    * configuration, which names fewer modules).
    */
  private val conf: String =
    val network = Vector(
      s"module network.base base $specs/network.base.cddl overrides/network-base.cddl",
      s"module keep-alive ka $specs/keep-alive.cddl",
      s"module peer-sharing-v14 ps $specs/peer-sharing-v14.cddl",
      s"module chain-sync cs $specs/chain-sync.cddl",
      s"module block-fetch bf $specs/block-fetch.cddl",
      s"module tx-submission2 ts $specs/tx-submission2.cddl",
      s"module local-state-query lsq $specs/local-state-query.cddl",
      s"module local-tx-submission lts $specs/local-tx-submission.cddl",
      s"module local-tx-monitor ltm $specs/local-tx-monitor.cddl",
      s"module node-to-node-version-data-v14 v14 $specs/node-to-node-version-data-v14.cddl",
      s"module node-to-node-version-data-v16 v16 $specs/node-to-node-version-data-v16.cddl",
      s"module handshake-node-to-node-v14 hs $specs/handshake-node-to-node-v14.cddl",
      s"module handshake-node-to-client hc $specs/handshake-node-to-client.cddl",
      "module base chain upstream/ouroboros-consensus/ouroboros-consensus-cardano/cddl/base.cddl overrides/base-word16.cddl",
      "module chainsync-header hfc upstream/ouroboros-consensus/ouroboros-consensus-cardano/cddl/node-to-node/chainsync/header.cddl",
      "module header leiosheader upstream/ouroboros-consensus/ouroboros-consensus-cardano/cddl/node-to-node/chainsync/header.cddl",
      "module leios-fetch leiosfetch upstream/cardano-blueprint/src/network/node-to-node/leios-fetch/messages.cddl",
      "module leios-notify leiosnotify upstream/ouroboros-consensus/ouroboros-consensus-cardano/cddl/node-to-node/leiosnotify/leiosNotify.cddl",
      "module byron byron upstream/cardano-ledger/eras/byron/ledger/impl/cddl-spec/byron.cddl"
    )
    val ledger = eras.map { e =>
      val extra =
        if e == "alonzo" || e == "babbage" || e == "conway" then " overrides/bounded-bytes.cddl"
        else ""
      s"module $e $e $eraDir/$e/impl/cddl/data/$e.cddl$extra"
    }
    ("package fuzz" +: (network ++ ledger)).mkString("\n")

  private lazy val sampler: CddlSampler =
    val dir = Path.of("models/src/main/cddl")
    Config
      .parse(conf)
      .flatMap(Generator.load(dir, _))
      .map(new CddlSampler(_))
      .fold(e => fail(e.message), identity)

  /** Every requested CDDL sample is required; schema or sampling defects fail the seed gate. */
  def sampled(rule: String, count: Int = 60, seed: Long = 11): Vector[Array[Byte]] =
    val Array(m, n) = rule.split(":", 2): @unchecked
    val rnd = new Random(seed ^ rule.hashCode)
    Vector
      .fill(count)(())
      .traverse(_ => sampler.sample(QName(m, n), rnd))
      .fold(error => fail(s"$rule: ${error.message}"), identity)

  def sampledEras(rule: String, from: String = "shelley"): Vector[Array[Byte]] =
    eras.dropWhile(_ != from).flatMap(e => sampled(s"$e:$rule", 25)).toVector

  lazy val byronHeaders: Vector[Array[Byte]] =
    decoded.collect { case b: Block.Byron => b.header.raw.toArray }

  /** Byron's `MempoolPayload`, `[constructor, payload]`, of each kind found in the committed Byron
    * main blocks: their transactions (0), the delegation certificate of each header (1; no body of
    * these blocks holds one), and their update proposals (2) and votes (3).
    */
  lazy val byronPayloads: Vector[Array[Byte]] =
    def items(n: Node): Vector[Node] = n.value match
      case Value.Arr(xs) => xs
      case _             => Vector.empty
    def at(n: Node, path: Int*): Vector[Node] =
      path.foldLeft(Vector(n))((ns, i) => ns.flatMap(items(_).lift(i)))
    def payload(constructor: Int, n: Node): Array[Byte] =
      Array(0x82.toByte, constructor.toByte) ++ n.original.toArray
    decoded
      .collect { case b: Block.Byron if !b.header.boundary => b }
      .flatMap { b =>
        val body = Cbor.decode(b.body, Cbor.Limits.Unbounded).toOption.toVector
        val header = Cbor.decode(b.header.raw, Cbor.Limits.Unbounded).toOption.toVector
        body.flatMap(at(_, 0)).flatMap(items).map(payload(0, _)) ++
          header.flatMap(at(_, 3, 3, 1, 0)).map(payload(1, _)) ++
          body.flatMap(at(_, 3, 0)).flatMap(items).map(payload(2, _)) ++
          body.flatMap(at(_, 3, 1)).flatMap(items).map(payload(3, _))
      }
      .distinctBy(_.toVector)
      .take(60)

  /** Original submitted-transaction envelopes: three fields before Alonzo, four from Alonzo. */
  def transactionsOf(era: Era): Vector[Array[Byte]] =
    val reference = era match
      case Era.Shelley | Era.Allegra | Era.Mary =>
        lines(s"fixtures/fuzz/early-era-transactions/${era.toString.toLowerCase}.hex")
      case _ => Vector.empty
    reference ++ shelleyBlocks.filter(_.era == era).flatMap(_.transactions.map(wholeTx(_, era)))

  /** Auxiliary boundary bytes enter the real submitted-transaction decoder, rather than a test-only
    * parser. The enclosing body/witnesses are committed era transaction inputs.
    */
  def auxiliaryTransactions(era: Era): Vector[Array[Byte]] =
    if era.ordinal < Era.Shelley.ordinal then Vector.empty
    else
      val template = transactionsOf(era).headOption
        .flatMap(bytes => asTransaction(Bytes.fromArray(bytes), era))
        .getOrElse(fail(s"no transaction template for $era"))
      val rows = io.circe.parser
        .parse(
          Files.readString(
            Path.of(
              if era.hasInvalidTransactions then
                "fixtures/reference/auxiliary-scripts/auxiliary.json"
              else "fixtures/reference/auxiliary-historical/auxiliary.json"
            )
          )
        )
        .fold(error => fail(error.message), identity)
        .asArray
        .getOrElse(fail("not an array"))
      rows
        .filter(_.hcursor.get[String]("era").toOption.contains(era.toString))
        .filter(_.hcursor.get[String]("mode").forall(_ == "aux"))
        .map { row =>
          val auxiliary = row.hcursor
            .get[String]("auxiliary")
            .fold(error => fail(error.message), identity)
          val raw = Bytes.fromHex(auxiliary).fold(error => fail(error.toString), identity)
          wholeTx(template.copy(auxiliaryData = Some(raw)), era)
        }
        // Seeds that are no longer one envelope (empty or extra bytes, too deep) are `tricky`'s.
        .filter(bytes =>
          asTransaction(Bytes.fromArray(bytes), era).exists(_.auxiliaryData.nonEmpty)
        )

  /** The whole transaction of `era` around `body`: no witnesses, no auxiliary data, valid. */
  def aroundBody(era: Era)(body: Array[Byte]): Array[Byte] =
    wholeTx(
      Block.Transaction(Bytes.fromArray(body), Bytes.fromArray(Array(0xa0.toByte)), None, true),
      era
    )

  private def wholeTx(t: Block.Transaction, era: Era): Array[Byte] =
    val aux = t.auxiliaryData.fold(Array(0xf6.toByte))(_.toArray)
    val head = Array((if era.hasInvalidTransactions then 0x84 else 0x83).toByte)
    val valid =
      if era.hasInvalidTransactions then Array((if t.isValid then 0xf5 else 0xf4).toByte)
      else Array.emptyByteArray
    head ++ t.body.toArray ++ t.witnesses.toArray ++ valid ++ aux

  /** Split the era's submitted-transaction envelope into the parts a block holds; before Alonzo, a
    * transaction that holds detached records as the reference reads it, through the production
    * shape of a whole transaction ([[xyz.kd5ujc.scarab.ledger.DetachedRecords.Shapes.transaction]])
    * and its parts' original bytes ([[xyz.kd5ujc.scarab.ledger.TxEnvelope.parts]]).
    */
  def asTransaction(b: Bytes, era: Era): Option[Block.Transaction] =
    plainTransaction(b, era).orElse(
      Option
        .when(era != Era.Byron && era.ordinal < Era.Alonzo.ordinal)(
          xyz.kd5ujc.scarab.ledger.DetachedRecords
            .read(
              b,
              Cbor.Limits.Unbounded,
              xyz.kd5ujc.scarab.ledger.DetachedRecords.Shapes.transaction(era)
            )(_ => ())(n => TxEnvelope.parts(n, era).left.map(_ => ()))
            .toOption
        )
        .flatten
    )

  /** A whole transaction of `era` split into the parts a block holds, as the node splits a
    * submitted one ([[TxEnvelope.parts]] over [[DetachedRecords.Shapes.transaction]]: every era's
    * envelope, the three-field one from Alonzo on among them, and detached records in every era),
    * else as [[asTransaction]] splits it.
    */
  def blockTransaction(b: Bytes, era: Era): Option[Block.Transaction] =
    DetachedRecords
      .read(b, Cbor.Limits.Unbounded, DetachedRecords.Shapes.transaction(era))(_ => ())(n =>
        TxEnvelope.parts(n, era).left.map(_ => ())
      )
      .toOption
      .orElse(asTransaction(b, era))

  private def plainTransaction(b: Bytes, era: Era): Option[Block.Transaction] =
    def transaction(body: Node, wit: Node, aux: Node, valid: Boolean): Block.Transaction =
      Block.Transaction(
        body.original,
        wit.original,
        aux.value match
          case Value.Null => None
          case _          => Some(aux.original)
        ,
        valid
      )
    Cbor.decode(b).toOption.flatMap { n =>
      n.value match
        case Value.Arr(Vector(body, wit, aux)) if era != Era.Byron && !era.hasInvalidTransactions =>
          Some(transaction(body, wit, aux, true))
        case Value.Arr(Vector(body, wit, valid, aux)) if era.hasInvalidTransactions =>
          valid.value match
            case Value.Bool(v) => Some(transaction(body, wit, aux, v))
            case _             => None
        case _ => None
    }

  /** Addresses of the outputs of the committed transactions (Shelley and Byron). */
  lazy val addresses: Vector[Array[Byte]] =
    val layout = StateLayout.Node11_1
    def outputs[E <: xyz.kd5ujc.scarab.ledger.state.EraTag](
        body: xyz.kd5ujc.scarab.ledger.era.TxBody[xyz.kd5ujc.scarab.ledger.era.TxLevel.Top, E]
    )(using b: EraTxBody[E]): Vector[Array[Byte]] =
      b.outputs[xyz.kd5ujc.scarab.ledger.era.TxLevel.Top](body)(using b.top)
        .map(o => b.outputsOf.address(o).raw.toArray)
    shelleyBlocks
      .flatMap(b => b.transactions.map(t => (b.era, t)))
      .flatMap { (era, t) =>
        era match
          case Era.Shelley =>
            ShelleyTxBody
              .decode(t.body, layout)
              .toOption
              .toVector
              .flatMap(outputs[xyz.kd5ujc.scarab.ledger.state.Shelley](_)(using EraTxBody.shelley))
          case Era.Allegra =>
            AllegraTxBody
              .decode(t.body, layout)
              .toOption
              .toVector
              .flatMap(outputs[xyz.kd5ujc.scarab.ledger.state.Allegra](_)(using EraTxBody.allegra))
          case Era.Mary =>
            MaryTxBody
              .decode(t.body, layout)
              .toOption
              .toVector
              .flatMap(outputs[xyz.kd5ujc.scarab.ledger.state.Mary](_)(using EraTxBody.mary))
          case Era.Alonzo =>
            AlonzoTxBody
              .decode(t.body, layout)
              .toOption
              .toVector
              .flatMap(outputs[xyz.kd5ujc.scarab.ledger.state.Alonzo](_)(using EraTxBody.alonzo))
          case Era.Babbage =>
            BabbageTxBody
              .decode(t.body, layout)
              .toOption
              .toVector
              .flatMap(outputs[xyz.kd5ujc.scarab.ledger.state.Babbage](_)(using EraTxBody.babbage))
          case Era.Conway =>
            ConwayTxBody
              .decode(t.body, layout)
              .toOption
              .toVector
              .flatMap(outputs[xyz.kd5ujc.scarab.ledger.state.Conway](_)(using EraTxBody.conway))
          case Era.Byron | Era.Dijkstra => Vector.empty
      }
      .distinct
      .take(200)

  lazy val byronAddresses: Vector[Array[Byte]] =
    byronBodies
      .flatMap(b => ByronBody.decode(Bytes.fromArray(b)).toOption.toVector.flatMap(_.txs))
      .flatMap(_.tx.outputs.map(_.address.toArray))
      .distinct
      .take(50)

  lazy val plutusData: Vector[Array[Byte]] =
    val chunks = Files
      .readAllLines(Path.of("fixtures/reference/plutus-data-chunks/cases.tsv"))
      .asScala
      .toVector
      .filterNot(_.startsWith("#"))
      .map { line =>
        line.split("\t").toVector match
          case Vector(_, hex, _, _, _) => Bytes.fromHex(hex).fold(e => fail(e.toString), _.toArray)
          case other                   => fail(s"malformed native chunk fixture: $other")
      }
    lines("fixtures/preview/deeply-nested-datum.hex") ++ sampled("conway:plutus_data", 60) ++ chunks

  /** Node-to-client queries in the envelope `cardano-cli` writes: `[0, [0, [6, query]]]`. */
  lazy val ntcQueries: Vector[Array[Byte]] =
    def h(n: Int) = Array((0x58).toByte, n.toByte) ++ Array.fill(n)(0xab.toByte)
    val args = Vector(
      Array.empty[Byte],
      Array(0x80.toByte),
      Array(0x81.toByte, 0x82.toByte, 0x00.toByte) ++ h(28),
      Array(0xd9, 0x01, 0x02, 0x81, 0x82, 0x00).map(_.toByte) ++ h(28),
      h(28),
      Array(0x82.toByte) ++ h(32) ++ Array(0x00.toByte)
    )
    val ledger = for tag <- 0 to 45; a <- args yield
      val body = Array((if a.isEmpty then 0x81 else 0x82).toByte, tag.toByte) ++ a
      Array(0x82, 0x00, 0x82, 0x00, 0x82, 0x06).map(_.toByte) ++ body
    val top = (0 to 4).map(t => Array(0x81.toByte, t.toByte)).toVector
    val hard = (0 to 2).map(t => Array(0x82, 0x00, 0x82, 0x02, 0x81, t).map(_.toByte)).toVector
    ledger.toVector ++ top ++ hard

  // --- the eras before Alonzo: recorded transactions, reference rows and body fields (#85) -------

  /** The committed blocks holding Shelley's, Allegra's and Mary's recorded transactions, read whole
    * rather than sampled: the era walk, the recorded Shelley block with a pool registration, the
    * chain-dependent capture and the recorded Mary block.
    */
  private val earlyEraBlockFiles = Vector(
    "fixtures/eras/blocks.hex",
    "fixtures/mainnet/shelley-pool-network-block.hex",
    "fixtures/chain-dep/blocks.hex",
    "fixtures/mainnet/mary-garbage-address-block.hex"
  )

  /** Every block of `era` the recorded block files above hold, `[era tag, block]`. */
  def recordedBlocks(era: Era): Vector[Array[Byte]] =
    earlyEraBlockFiles
      .flatMap(lines)
      .filter(b => Block.decodeShelley(Bytes.fromArray(b)).toOption.exists(_.era == era))

  /** Every whole transaction of `era` the recorded blocks above hold, and Mary's recorded mainnet
    * transaction with a pointer address, as a client submits them.
    */
  def recordedTransactions(era: Era): Vector[Array[Byte]] =
    val inBlocks = recordedBlocks(era)
      .flatMap(b => Block.decodeShelley(Bytes.fromArray(b)).toOption)
      .collect { case b: Block.Shelley => b }
      .flatMap(_.transactions.map(wholeTx(_, era)))
    val pointer =
      if era == Era.Mary then lines("fixtures/mainnet/mary-pointer-tx-9a47e091.hex")
      else Vector.empty
    inBlocks ++ pointer

  /** The reference's historical auxiliary data of `era`
    * (`fixtures/reference/auxiliary-historical`), paired with its `oracle.decoded` verdict and
    * `protocolMajor`.
    */
  def auxiliaryDataCases(era: Era): Vector[(Array[Byte], Boolean, Int)] =
    io.circe.parser
      .parse(Files.readString(Path.of("fixtures/reference/auxiliary-historical/auxiliary.json")))
      .fold(error => fail(error.message), identity)
      .asArray
      .getOrElse(fail("not an array"))
      .filter(_.hcursor.get[String]("era").toOption.contains(era.toString))
      .filter(_.hcursor.get[String]("mode").toOption.contains("aux"))
      .map { row =>
        val bytes = Bytes
          .fromHex(
            row.hcursor.get[String]("auxiliary").fold(error => fail(error.message), identity)
          )
          .fold(error => fail(error.toString), _.toArray)
        val decoded = row.hcursor
          .downField("oracle")
          .get[Boolean]("decoded")
          .fold(error => fail(error.message), identity)
        val major = row.hcursor
          .get[Int]("protocolMajor")
          .fold(error => fail(error.message), identity)
        (bytes, decoded, major)
      }

  /** The reference's historical auxiliary data of `era`
    * (`fixtures/reference/auxiliary-historical`), each as the bytes the reference read, accepted
    * and refused.
    */
  def auxiliaryData(era: Era): Vector[Array[Byte]] = auxiliaryDataCases(era).map(_._1)

  /** The items of a transaction's parts, `index` 0 its body and 1 its witness set. */
  def transactionParts(txs: Vector[Array[Byte]], index: Int): Vector[Array[Byte]] =
    txs.flatMap(t =>
      Cbor
        .decode(Bytes.fromArray(t))
        .toOption
        .flatMap(_.value match
          case Value.Arr(xs) => xs.lift(index).map(_.original.toArray)
          case _             => None)
    )

  /** Every row of every corpus the ledger's typed loader knows (`ReferenceCorpus.Corpus`), with the
    * reference's verdict, so that the seeds follow its inventory.
    */
  lazy val typedRows: Vector[ReferenceCorpus.Case] =
    ReferenceCorpus.Corpus.values.toVector
      .flatTraverse(ReferenceCorpus.load)
      .fold(e => fail(e.toString), identity)

  /** The rows of `era` and `kind` of [[typedRows]], whatever the reference's verdict. */
  def typedCases(era: Era, kind: ReferenceCorpus.Kind): Vector[ReferenceCorpus.Case] =
    typedRows.filter(r => r.era == era && r.kind == kind)

  // the reference's corpora of rows with a verdict that the typed loader does not read
  private val referenceCaseFiles = Vector(
    "fixtures/reference/recd-detached/cases.jsonl",
    "fixtures/reference/tx-envelope/cases.jsonl",
    "fixtures/reference/bootstrap-duplicates/cases.jsonl",
    "fixtures/reference/bootstrap-chain-codes/cases.jsonl",
    "fixtures/reference/era-decoders/cases.jsonl",
    "fixtures/reference/address-headers/cases.jsonl"
  )

  /** What a row of the reference's corpora is read as. */
  enum CaseKind(val wire: String):
    case Body extends CaseKind("body")
    case Witnesses extends CaseKind("witnesses")
    case Transaction extends CaseKind("transaction")
    case Auxiliary extends CaseKind("auxiliary")
    case BlockBody extends CaseKind("blockbody")

  /** A row of the reference's corpora: its name, its bytes and the reference's verdict. */
  final case class ReferenceCase(name: String, bytes: Array[Byte], accepted: Boolean)

  /** The rows of `era` and `kind` of the reference's corpora the typed loader does not read
    * (`recd-detached`, `tx-envelope`, the bootstrap corpora, `era-decoders`, `address-headers`), a
    * row recorded at another decoder version left out, as `AllegraMaryTxDifferentialSuite` reads
    * them.
    */
  def referenceCases(era: Era, kind: CaseKind): Vector[ReferenceCase] =
    val name = era.toString.toLowerCase
    val version = xyz.kd5ujc.scarab.ledger.DecoderVersion.of(era).value
    referenceCaseFiles.flatMap(f =>
      Files
        .readAllLines(Path.of(f))
        .asScala
        .toVector
        .filter(_.trim.nonEmpty)
        .map(l => io.circe.parser.parse(l).fold(e => fail(s"$f: ${e.message}"), identity))
        .filter(j => j.hcursor.get[String]("era").toOption.contains(name))
        .filter(j => j.hcursor.get[String]("kind").toOption.contains(kind.wire))
        .filter(j => j.hcursor.get[Int]("version").toOption.forall(v => BigInt(v) == version))
        .map(j =>
          ReferenceCase(
            j.hcursor.get[String]("name").fold(e => fail(e.message), identity),
            Bytes
              .fromHex(j.hcursor.get[String]("bytes").fold(e => fail(e.message), identity))
              .fold(e => fail(e.toString), _.toArray),
            j.hcursor.get[Boolean]("accepted").fold(e => fail(e.message), identity)
          )
        )
    )

  /** The reference's recorded block bodies of `era` (its three segments) after the header of a
    * recorded block of the era, as a block `[era tag, [header, bodies, witness sets, auxiliary
    * data]]`, paired with the reference verdict.
    */
  def referenceBlockCases(era: Era, tag: Byte): Vector[ReferenceCase] =
    val header = recordedBlocks(era).headOption
      .flatMap(b => Cbor.decode(Bytes.fromArray(b)).toOption)
      .flatMap(_.value match
        case Value.Arr(Vector(_, block)) =>
          block.value match
            case Value.Arr(xs) => xs.headOption.map(_.original.toArray)
            case _             => None
        case _ => None)
      .getOrElse(fail(s"no recorded $era block"))
    referenceCases(era, CaseKind.BlockBody).map(c =>
      c.copy(bytes = Array(0x82.toByte, tag, 0x84.toByte) ++ header ++ c.bytes)
    )

  def referenceBlocks(era: Era, tag: Byte): Vector[Array[Byte]] =
    referenceBlockCases(era, tag).map(_.bytes)

  /** The value of `key` in each body that holds it, as its bytes. */
  def bodyField(bodies: Vector[Array[Byte]], key: Int): Vector[Array[Byte]] =
    bodies.flatMap(b =>
      Cbor
        .decode(Bytes.fromArray(b))
        .toOption
        .toVector
        .flatMap(_.value match
          case Value.Map(kvs) =>
            kvs.collect { case (k, v) if k.value == Value.UInt(key) => v.original.toArray }
          case _ => Vector.empty)
    )

  /** The value of each output of the bodies (an output's second item), as its bytes. */
  def outputValues(bodies: Vector[Array[Byte]]): Vector[Array[Byte]] =
    bodyField(bodies, 1).flatMap(outs =>
      Cbor
        .decode(Bytes.fromArray(outs))
        .toOption
        .toVector
        .flatMap(_.value match
          case Value.Arr(xs) =>
            xs.flatMap(_.value match
              case Value.Arr(out) => out.lift(1).map(_.original.toArray)
              case _              => None)
          case _ => Vector.empty)
    )

  /** The recorded certificate lists that unregister a stake credential (a certificate of tag 1,
    * which every era from Shelley to Babbage writes alike): the two of mainnet block 7,547,634, the
    * Alonzo block of cardano-node issue 4228 (`fixtures/reference/alonzo-min-fee`, the reference's
    * golden file, with its provenance), each a key hash's, and the one of the recorded Preview
    * transaction at slot 1,528,828 (`fixtures/preview/plutus`), a script's. Each list is taken from
    * a body whose flat reading holds the unregistration.
    */
  lazy val recordedUnregistrations: Vector[Array[Byte]] =
    val block = lines("fixtures/reference/alonzo-min-fee/hex-block-node-issue-4228.cbor")
      .flatMap(b =>
        Block.decodeShelley(Bytes.fromArray(Array(0x82.toByte, 0x05.toByte) ++ b)).toOption
      )
      .collect { case b: Block.Shelley => b.transactions.map(t => (t.body, Era.Alonzo)) }
      .flatten
    val preview = io.circe.parser
      .parse(Files.readString(Path.of("fixtures/preview/plutus/slot1528828-ec8834c3.json")))
      .flatMap(_.hcursor.get[String]("body"))
      .fold(error => fail(error.getMessage), identity)
    val previewBody = Bytes.fromHex(preview).fold(error => fail(error.toString), identity)
    val layout = StateLayout.Node11_1
    (block :+ (previewBody, Era.Babbage))
      .filter((body, era) =>
        era match
          case Era.Alonzo =>
            AlonzoTxBody
              .decode(body, layout)
              .toOption
              .exists(b =>
                EraTxBody.alonzo
                  .certs[xyz.kd5ujc.scarab.ledger.era.TxLevel.Top](b)(using EraTxBody.alonzo.top)
                  .exists(AlonzoTxCert.instance.getUnRegTxCert(_).isDefined)
              )
          case Era.Babbage =>
            BabbageTxBody
              .decode(body, layout)
              .toOption
              .exists(b =>
                EraTxBody.babbage
                  .certs[xyz.kd5ujc.scarab.ledger.era.TxLevel.Top](b)(using EraTxBody.babbage.top)
                  .exists(BabbageTxCert.instance.getUnRegTxCert(_).isDefined)
              )
          case _ => false
      )
      .flatMap((body, _) => bodyField(Vector(body.toArray), 4))
