// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.engine

import io.circe.{Decoder, parser}
import java.nio.file.{Files, Path}
import munit.FunSuite
import xyz.kd5ujc.scarab.codec.{Bytes, Node}
import xyz.kd5ujc.scarab.ledger.{Block, ByronGenesisFile, CborRead, DecodeField, TxIn}
import xyz.kd5ujc.scarab.ledger.byron.{
  ByronBody,
  ByronCbor,
  ByronLedger,
  ByronLedgerState,
  ByronOut,
  ByronPayload
}
import xyz.kd5ujc.scarab.ledger.EraDefaultReaders.*
import xyz.kd5ujc.scarab.ledger.state.SlotNo

/** The engine on what public chains hold: the payments of recorded mainnet blocks (`inBlock`), and
  * preprod's update proposals and votes as submissions, block by block from its genesis (`submit`).
  */
class ByronEngineRecordedSuite extends FunSuite:
  private def ok[A](result: Either[Any, A]): A =
    result.fold(e => fail(e.toString), identity)

  private def file(path: String): Bytes = Bytes.fromArray(Files.readAllBytes(Path.of(path)))

  /** The Byron blocks of a file, each with its size. */
  private def blocks(path: String, epochSlots: BigInt): Vector[(Block.Byron, Int)] =
    Files
      .readString(Path.of(path))
      .linesIterator
      .filter(_.nonEmpty)
      .map(l => ok(Bytes.fromHex(l)))
      .map(raw => ok(Block.decode(raw, epochSlots)) -> raw.size)
      .toVector
      .collect { case (b: Block.Byron, size) => b -> size }

  private def configOf(genesis: String, requiresNetworkMagic: Boolean): ByronLedger.Config =
    ByronLedger.Config(ok(ByronGenesisFile.parse(file(genesis), None)), requiresNetworkMagic)

  private def at(state: ByronLedgerState, slot: BigInt, context: ByronContext): ByronSession =
    ok(ByronSession.at(state, ok(SlotNo.fromBigInt(slot)), context))

  private def items(node: Node): Vector[Node] = ok(CborRead.array(node, DecodeField.ByronBody))

  private given Decoder[Bytes] = Decoder.decodeString.emap(Bytes.fromHex(_).left.map(_.toString))
  private given Decoder[(TxIn, ByronOut)] =
    Decoder.forProduct4[(TxIn, ByronOut), Bytes, BigInt, Bytes, BigInt](
      "txid",
      "index",
      "address",
      "lovelace"
    )((id, index, address, value) => TxIn(id, index) -> ByronOut(address, value))

  /** The recorded blocks that have payments, with the outputs an explorer reports they spend. */
  private val mainnet = Vector(
    "byron-tx-blocks.hex" -> "byron-tx-inputs.json",
    "byron-large-address-block.hex" -> "byron-large-address-inputs.json",
    "byron-tx-c1092b9c-block.hex" -> "byron-tx-c1092b9c-inputs.json"
  )

  test("the payments of recorded mainnet blocks are accepted, with the outputs after them") {
    val config = configOf("fixtures/mainnet/byron-genesis-trimmed.json", false)
    val context = ok(ByronContext.of(config))
    val origin = ok(ByronLedger.initial(config))
    // an update of the chain's raised the limit before the large payment
    val params = origin.update.adoptedParams.copy(maxTxSize = 65536)
    val accepted = mainnet.flatMap { (blockFile, inputFile) =>
      val inputs =
        ok(
          parser.decode[Vector[(TxIn, ByronOut)]](
            Files.readString(Path.of("fixtures/mainnet", inputFile))
          )
        ).toMap
      blocks(s"fixtures/mainnet/$blockFile", config.epochSlots).flatMap { (block, _) =>
        val start = at(
          origin.copy(
            utxo = origin.utxo ++ inputs,
            update = origin.update.copy(adoptedParams = params)
          ),
          block.header.slot,
          context
        )
        val txs = ok(ByronBody.decode(block.body)).txs
        // the explorer's outputs are those of the payments the fixture is of
        txs.filter(_.tx.inputs.forall(start.state.utxo.contains)).map { tx =>
          ok(ByronEngine.inBlock(start, tx.raw)) match
            case ByronVerdict.Accepted(next, id) =>
              assertEquals(id, tx.tx.id)
              assertEquals(
                next.state.utxo,
                start.state.utxo -- tx.tx.inputs ++
                  tx.tx.outputs.zipWithIndex.map((o, ix) => TxIn(id, ix) -> o)
              )
              // the bytes are canonical already
              val submitted = ByronCbor.of(0x82, 0x00) ++ tx.raw
              assertEquals(ok(ByronPayload.submitted(submitted)).canonical, submitted)
              ok(ByronEngine.submit(start, submitted)) match
                case ByronVerdict.Accepted(same, _) => assertEquals(same.state, next.state)
                case other                          => fail(s"$id: $other")
            case other => fail(s"${tx.tx.id.hex}: $other")
          tx.tx.id
        }
      }
    }
    assertEquals(accepted.distinct.size, 6)
  }

  test("preprod's proposals and votes, submitted at their slots, leave what its blocks leave") {
    val config = configOf("fixtures/preprod/genesis/byron-genesis.json", true)
    val (last, submitted) = proposalsAndVotes(config)
    assertEquals(submitted.count(_._2 == 2), 2)
    assertEquals(submitted.count(_._2 == 3), 14)
    assert(last.update.adoptedVersion.major > 0, last.update.adoptedVersion.toString)
    // the keys are a set, so one given twice needs no more votes in either path
    val keys = config.genesis.genesisKeys
    val twice = config.copy(genesis = config.genesis.copy(genesisKeys = keys ++ keys))
    assertEquals(proposalsAndVotes(twice), (last, submitted))
  }

  /** Preprod's Byron blocks applied from the genesis, the proposals and votes of each submitted
    * before it and compared with what it leaves: the last state, and the slot and kind of each.
    */
  private def proposalsAndVotes(
      config: ByronLedger.Config
  ): (ByronLedgerState, Vector[(BigInt, Int)]) =
    val context = ok(ByronContext.of(config))
    val chain = blocks("fixtures/preprod/blocks.hex", config.epochSlots)
    chain.foldLeft((ok(ByronLedger.initial(config)), Vector.empty[(BigInt, Int)])) {
      case ((state, seen), (block, size)) =>
        val slot = block.header.slot
        val session = at(state, slot, context)
        if block.header.isBoundary then
          (ok(ByronLedger.applyBoundary(session.state, block.header, size)), seen)
        else
          val body = ok(ByronBody.decode(block.body))
          val update = items(items(ok(CborRead.decode(block.body)))(3))
          val payloads = items(update(0)).map(2 -> _) ++ items(update(1)).map(3 -> _)
          val end = payloads.foldLeft(session) { case (s, (kind, node)) =>
            val payload = ByronCbor.of(0x82, kind) ++ node.original
            assertEquals(ok(ByronPayload.submitted(payload)).canonical, payload)
            ok(ByronEngine.submit(s, payload)) match
              case ByronVerdict.Accepted(next, _) => next
              case other                          => fail(s"slot $slot: $other")
          }
          val after =
            ok(
              ByronLedger.applyMain(config, session.state, block.header, size, body)
            )
          if payloads.nonEmpty then
            // the block also endorses, and moves confirmed software to the application versions
            assertEquals(end.state.update.votes, after.update.votes, s"slot $slot")
            assertEquals(end.state.update.confirmed, after.update.confirmed, s"slot $slot")
            assertEquals(
              end.state.update.registeredProtocol,
              after.update.registeredProtocol,
              s"slot $slot"
            )
            assertEquals(
              end.state.update.registrationSlot,
              after.update.registrationSlot,
              s"slot $slot"
            )
          (after, seen ++ payloads.map((kind, _) => slot -> kind))
    }

  test("preprod's genesis certificates are refused as submissions: their epoch is taken") {
    val config = configOf("fixtures/preprod/genesis/byron-genesis.json", true)
    val context = ok(ByronContext.of(config))
    val state = ok(ByronLedger.initial(config))
    def refusals(slot: BigInt) = config.genesis.delegations.map { d =>
      val payload = ByronCbor.of(0x82, 0x01, 0x84) ++ ByronCbor.uint(d.epoch) ++
        ByronCbor.of(0x58, 0x40) ++ d.issuer ++ ByronCbor.of(0x58, 0x40) ++ d.delegate ++
        ByronCbor.of(0x58, 0x40) ++ d.cert
      ok(ByronEngine.submit(at(state, slot, context), payload)) match
        case ByronVerdict.Refused(_, ByronFailure.Certificate(e)) => e.productPrefix
        case other                                                => fail(other.toString)
    }
    assertEquals(refusals(0).toSet, Set("MultipleDelegationsForEpoch"))
    assertEquals(refusals(2 * config.epochSlots).toSet, Set("WrongEpoch"))
  }
