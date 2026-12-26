// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node

import java.io.ByteArrayInputStream
import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path}
import java.util.zip.GZIPInputStream
import xyz.kd5ujc.scarab.ledger.EraDefaultReaders.*
import xyz.kd5ujc.scarab.codec.{Bytes, Cbor, Node, Value}
import xyz.kd5ujc.scarab.ledger.{ByteStrings, DecoderVersion, TxIn, Utxo}
import xyz.kd5ujc.scarab.ledger.dijkstra.DijkstraTxIn
import xyz.kd5ujc.scarab.ledger.era.{EraStake, StoredTxOut, UTxO}
import xyz.kd5ujc.scarab.ledger.era.dijkstra.{DijkstraCorpus, DijkstraTxOut}
import xyz.kd5ujc.scarab.ledger.state.{Dijkstra, NewEpochState, UtxoTables}
import xyz.kd5ujc.scarab.node.mempool.{DijkstraPoolEnv, MempoolEnv}
import xyz.kd5ujc.scarab.plutus.PlutusBackend
import xyz.kd5ujc.scarab.protocol.{EbHash, EbPoint, LeiosTxHash, ReferenceBuild}
import xyz.kd5ujc.scarab.protocol.LeiosWord.Word64
import xyz.kd5ujc.scarab.storage.LeiosEb
import xyz.kd5ujc.scarab.storage.haskell.state.{HaskellState, LeiosStateCodecs}

/** A cross-release payment replay. The 323 key-witnessed transactions and their 345 external inputs
  * come from W44 endorser block 1,455,869. Apply those same transaction bytes to a W49 test context
  * using the parameters from public block 24,189, substituting the captured spent outputs for its
  * UTxO. This tests W49 handling of historical payment traffic. The EB point and adoption belong to
  * the W44 chain.
  */
object RecordedLeiosClosure extends munit.Assertions:
  private given ByteStrings = ByteStrings.forBuild(DecoderVersion.Dijkstra, ReferenceBuild.Leios)
  private def right[E, A](e: Either[E, A]): A = e.fold(x => fail(x.toString), identity)

  private val testnet = Path.of("fixtures", "leios", "testnet")

  private def gunzipped(name: String): Vector[Vector[String]] =
    new String(
      new GZIPInputStream(new ByteArrayInputStream(Files.readAllBytes(testnet.resolve(name))))
        .readAllBytes(),
      StandardCharsets.US_ASCII
    ).linesIterator.map(_.split('\t').toVector).toVector

  private lazy val ebRows = gunzipped("eb-1455869.tsv.gz")

  /** The endorser block's point as the store held it. */
  lazy val point: EbPoint =
    ebRows.collectFirst { case Vector("point", s, h, _) =>
      EbPoint(Word64.clamped(BigInt(s)), EbHash.fromBytes(DijkstraCorpus.hex(h)))
    }.get

  /** The closure as the store returns it (`lookupEbClosure`): each transaction's hash and bytes, in
    * the body's order.
    */
  lazy val stored: Vector[(LeiosTxHash, Bytes)] =
    ebRows.collect { case Vector("tx", _, t) =>
      val raw = DijkstraCorpus.hex(t)
      LeiosEb.hashTx(raw) -> raw
    }

  /** The outputs the closure spends from before it, as the chain made them. */
  lazy val spent: Vector[(TxIn, DijkstraTxOut)] =
    gunzipped("eb-1455869-utxo.tsv.gz").collect { case Vector("utxo", i, o) =>
      DijkstraTxIn
        .decode(DijkstraCorpus.node(DijkstraCorpus.hex(i)))
        .fold(e => fail(e.toString), DijkstraCorpus.txIn) ->
        DijkstraTxOut
          .decode(DijkstraCorpus.node(DijkstraCorpus.hex(o)))
          .fold(e => fail(e.toString), identity)
    }

  /** The node's setup of the testnet's configuration. */
  lazy val setup: NodeSetup =
    val dir = Path.of("fixtures/leios/testnet-w49/config")
    val config = right(
      NodeConfig
        .parse(ReferenceBuild.Leios)(Files.readString(dir.resolve("config.json")), true)
        .left
        .map(_.message)
    )
    right(
      RecordedLeiosSetup.assemble(config, dir)
    )

  private def items(n: Node): Vector[Node] = n.value match
    case Value.Arr(xs) => xs
    case other         => fail(s"not an array: $other")

  /** The testnet's state of slot 505,431: the extended state's ledger telescope at its eighth era,
    * `[start, [tip, NewEpochState, transition, bytes]]`.
    */
  lazy val recordedState: NewEpochState[Dijkstra] =
    val raw =
      Bytes.wrap(Files.readAllBytes(Path.of("fixtures/leios/state-w49/testnet-505431/state")))
    val root = right(Cbor.decode(raw, HaskellState.limits))
    val nes = Vector(1, 0, 7, 1, 1).foldLeft(root)((n, i) => items(n)(i))
    right(LeiosStateCodecs.newEpochState[Dijkstra].decode(nes).left.map(_.render))

  /** The recorded state with the spent outputs its UTxO set, their stake its instant stake. */
  lazy val seeded: NewEpochState[Dijkstra] =
    val ls = recordedState.es.ls
    val utxo = UTxO[Dijkstra](spent.toMap)
    val seededLs = ls.copy[Dijkstra](utxo =
      ls.utxo.copy[Dijkstra](
        utxo = UtxoTables(Utxo(spent.map((i, o) => i -> StoredTxOut.dijkstra.toStored(o)).toMap)),
        instantStake = right(EraStake.dijkstra.addInstantStake(utxo, ls.utxo.instantStake))
      )
    )
    recordedState.copy[Dijkstra](es = recordedState.es.copy[Dijkstra](ls = seededLs))

  /** The slot the closure is applied at: the one after the state's. */
  val slot: BigInt = BigInt(505432)

  /** The pool's environment at [[slot]]. */
  lazy val env: DijkstraPoolEnv =
    DijkstraPoolEnv.of(
      MempoolEnv(
        setup.globals,
        setup.geometry,
        PlutusBackend.default.evaluator,
        PlutusBackend.default.decoder
      ),
      slot
    )
