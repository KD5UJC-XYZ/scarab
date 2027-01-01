// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.engine

import cats.data.NonEmptyVector
import cats.syntax.all.*
import io.circe.{Decoder, HCursor, parser}
import java.nio.file.{Files, Path}
import java.util.zip.GZIPInputStream
import munit.Assertions.fail
import scala.io.Source
import scala.util.Using
import xyz.kd5ujc.scarab.codec.{Bytes, Cbor, Node, Value}
import xyz.kd5ujc.scarab.ledger.{Horizon, TxIn, Utxo}
import xyz.kd5ujc.scarab.ledger.mempack.{MultiAssetForm, TxOutMemPack}
import xyz.kd5ujc.scarab.ledger.rules.Globals
import xyz.kd5ujc.scarab.ledger.state.{Dijkstra, NewEpochState, ShelleyBasedEra, SlotNo, UtxoTables}
import xyz.kd5ujc.scarab.node.NodeSetup
import xyz.kd5ujc.scarab.protocol.{ReferenceBuild, StateLayout}
import xyz.kd5ujc.scarab.storage.haskell.state.{
  HaskellState,
  LedgerFileCodecs,
  LeiosStateCodecs,
  Node12StateCodecs
}

/** `fixtures/reference/dijkstra-mempool`: what the ledgers of the two builds that enter Dijkstra
  * answer on a transaction as a client submits it and as a block holds it.
  */
object DijkstraVectors:
  given ShelleyBasedEra[Dijkstra] = ShelleyBasedEra.SDijkstra

  /** A build that enters the era, with its file and the codecs of its state. */
  enum Judged(val build: ReferenceBuild, file: String, val codecs: LedgerFileCodecs):
    case Leios extends Judged(ReferenceBuild.Leios, "leios", LeiosStateCodecs)
    case Release12 extends Judged(ReferenceBuild.Release12_0, "release-12.0", Node12StateCodecs)

    private val form = MultiAssetForm.of(StateLayout.of(build))

    /** The state a file of the fixture holds, its outputs read as the ledger packs them. */
    def state(raw: Bytes): NewEpochState[Dijkstra] =
      val whole = WholeState.of(raw)
      val rest = right(
        codecs
          .newEpochState[Dijkstra]
          .decodeBytes(whole.withoutOutputs, HaskellState.limits)
          .leftMap(_.render)
      )
      val outputs =
        whole.outputs.map((in, out) => input(in) -> right(TxOutMemPack.decode[Dijkstra](out, form)))
      val ls = rest.es.ls
      rest.copy[Dijkstra](es =
        rest.es.copy[Dijkstra](ls =
          ls.copy[Dijkstra](utxo = ls.utxo.copy[Dijkstra](utxo = UtxoTables(Utxo(outputs))))
        )
      )

    /** `state` as the fixture has one. */
    def written(state: NewEpochState[Dijkstra]): WholeState =
      WholeState(
        right(codecs.newEpochState[Dijkstra].write(state)),
        state.es.ls.utxo.utxo.utxo.toMap.map((in, out) =>
          packed(in) -> right(TxOutMemPack.encode[Dijkstra](out, form))
        )
      )

    lazy val groups: Vector[Group] = read(this, fixtures.resolve(s"$file.jsonl.gz"))

  /** The state after where it differs from the one before: the bytes kept from that one's start,
    * those between, and the bytes kept from its end.
    */
  final case class Splice(head: Int, middle: Bytes, tail: Int):
    def on(before: Bytes): Bytes =
      Bytes(before.value.take(head) ++ middle.value ++ before.value.takeRight(tail))

  /** A `NewEpochState` in two parts: its bytes with no outputs, and the outputs by their inputs,
    * both packed (`encodeMap encodeMemPack encodeMemPack`, `LedgerState/Types.hs:262`,
    * cardano-ledger 8261c3ff).
    */
  final case class WholeState(withoutOutputs: Bytes, outputs: Map[Bytes, Bytes])

  object WholeState:
    /** Where the outputs are: the epoch state, the ledger state, its UTxO state, its first field.
      */
    private val path = Vector(4, 1, 1, 0)

    def of(raw: Bytes): WholeState =
      val root = right(Cbor.decode(raw, HaskellState.limits))
      // every list on the way has a head of one byte
      val (node, start) = path.foldLeft((root, 0)) { case ((list, at), i) =>
        val fields = items(list)
        (fields(i), at + 1 + fields.take(i).map(_.original.size).sum)
      }
      val outputs = node.value match
        case Value.Map(pairs) => pairs.map((in, out) => bytes(in) -> bytes(out)).toMap
        case other            => fail(s"no outputs: $other")
      val rest = raw.value
      WholeState(
        Bytes(rest.take(start) ++ Vector(0xa0.toByte) ++ rest.drop(start + node.original.size)),
        outputs
      )

  /** `TxIn` packed: the id and the index, little endian. */
  private def packed(in: TxIn): Bytes =
    Bytes(in.id.value ++ Vector(in.index.toByte, (in.index >> 8).toByte))

  private def input(raw: Bytes): TxIn =
    val at = raw.value.drop(32).map(_ & 0xff)
    TxIn(Bytes(raw.value.take(32)), at(0) + (at(1) << 8))

  enum Answer:
    case Accepted(after: Splice)
    case Refused(failures: Vector[Bytes])
    case Malformed

  final case class Case(
      name: String,
      submission: Bytes,
      block: Bytes,
      submitted: Answer,
      inBlock: Answer
  )

  /** The cases that start from one state. */
  final case class Group(
      slot: SlotNo,
      history: Horizon,
      state: Bytes,
      session: Session,
      cases: Vector[Case]
  )

  private val fixtures = Path.of("fixtures/reference/dijkstra-mempool")
  private val genesis = Path.of("fixtures/reference/dijkstra-epoch-w49/image-genesis")

  def right[E, A](e: Either[E, A]): A = e.fold(x => fail(x.toString), identity)

  private def items(n: Node): Vector[Node] = n.value match
    case Value.Arr(xs) => xs
    case other         => fail(s"not a list: $other")

  private def bytes(n: Node): Bytes = n.value match
    case Value.ByteString(b) => b
    case other               => fail(s"not bytes: $other")

  /** What the node of `build` takes from the genesis files of the cases. */
  def setup(build: ReferenceBuild): NodeSetup = right(NodeSetup.fromDirectory(build)(genesis))

  def globals(build: ReferenceBuild): Globals =
    val node = setup(build)
    Globals(node.globals, node.geometry)

  private given Decoder[Bytes] = Decoder[String].emap(Bytes.fromHex(_).leftMap(_.toString))

  private given Decoder[Splice] = Decoder[(Int, Bytes, Int)].map(Splice(_, _, _))

  private def accepted(c: HCursor) = c.get[Splice]("accepted").map(Answer.Accepted(_))

  private given Decoder[Answer] = Decoder.instance(c =>
    accepted(c)
      .orElse(c.get[Vector[Bytes]]("refused").map(Answer.Refused(_)))
      .orElse(c.get[String]("malformed").as(Answer.Malformed))
  )

  private given Decoder[Case] = Decoder.instance(c =>
    for
      name <- c.get[String]("name")
      submission <- c.get[Bytes]("submission")
      block <- c.get[Bytes]("block")
      submitted <- c.get[Answer]("submitted")
      answer = c.downField("inBlock")
      inBlock <- (answer.get[String]("accepted").toOption, submitted) match
        case (Some("same"), accepted: Answer.Accepted) => Right(accepted)
        case _                                         => answer.as[Answer]
    yield Case(name, submission, block, submitted, inBlock)
  )

  /** A group's line, without its cases. */
  private final case class Start(slot: BigInt, history: Bytes, state: Bytes) derives Decoder

  private def read(of: Judged, file: Path): Vector[Group] =
    val lines = Using.resource(GZIPInputStream(Files.newInputStream(file)))(in =>
      Source.fromInputStream(in, "UTF-8").getLines().map(l => right(parser.parse(l))).toVector
    )
    val context = globals(of.build)
    lines
      .foldLeft(Vector.empty[(Start, Vector[Case])])((groups, line) =>
        line
          .as[Start]
          .fold(
            _ =>
              val (start, cases) = groups.lastOption.getOrElse(fail("a case before any state"))
              groups.init :+ (start -> (cases :+ right(line.as[Case])))
            ,
            start => groups :+ (start -> Vector.empty)
          )
      )
      .map { (start, cases) =>
        val slot = right(SlotNo.fromBigInt(start.slot))
        val history = horizon(StateLayout.of(of.build), start.history)
        val state = of.state(start.state)
        val session = right(
          Session
            .at(EngineEra.InDijkstra, state, slot, LedgerContext.of(context, history))
            .leftMap(_.message)
        )
        Group(slot, history, start.state, session, cases)
      }

  /** `Serialise (Interpreter xs)`: the eras, each `[start, end, parameters]` (`Summary.hs:526-601`
    * and `EraParams.hs:253-279`, ouroboros-consensus ee9649b0).
    */
  private def horizon(layout: StateLayout, raw: Bytes): Horizon =
    def number(n: Node): BigInt = n.value match
      case Value.UInt(i) => i
      case other         => fail(s"not a number: $other")
    def edge(n: Node) = items(n).map(number) match
      case Vector(time, slot, epoch, round) => Horizon.Edge(time, slot, epoch, round)
      case other                            => fail(s"not a bound: $other")
    def params(n: Node) =
      val xs = items(n)
      Horizon.Params(
        number(xs(0)),
        number(xs(1)),
        number(items(xs(2))(1)),
        number(xs(3)),
        xs.lift(4).map(number)
      )
    val eras = items(right(Cbor.decode(raw, Cbor.Limits.Unbounded)))
      .map(items)
      .map(xs => Horizon.Era(edge(xs(0)), Some(edge(xs(1))), params(xs(2))))
    Horizon(layout, NonEmptyVector.fromVector(eras).getOrElse(fail("no era")))
