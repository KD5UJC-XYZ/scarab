// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node

import cats.effect.IO
import munit.CatsEffectSuite
import scala.concurrent.duration.*
import xyz.kd5ujc.scarab.ledger.EraDefaultReaders.*
import xyz.kd5ujc.scarab.codec.{Bytes, Cbor, CollidingBytes, Node, Value as CborValue}
import xyz.kd5ujc.scarab.ledger.*
import xyz.kd5ujc.scarab.ledger.byron.ByronTransport
import xyz.kd5ujc.scarab.ledger.era.EraBlockBody
import xyz.kd5ujc.scarab.ledger.era.dijkstra.{DijkstraBlock, DijkstraTxWits}
import xyz.kd5ujc.scarab.ledger.era.rules.{
  ConwayLedgerPredFailure,
  ConwayUtxoPredFailure,
  ConwayUtxowPredFailure
}
import xyz.kd5ujc.scarab.node.mempool.{Rejection, Source, TxKit}
import xyz.kd5ujc.scarab.node.ntc.NtcQuery
import xyz.kd5ujc.scarab.protocol.{Era, NtcVersion, StateLayout}

import SharedHashCodeInputs.*

/** What a peer or a local client sends costs the same whatever the hash codes of the byte strings
  * in it: the decoders find repeats by sorting, as the reference's `Set.fromList` and
  * `Map.fromList` do, the era types hold the maps and sets they read at sorted types, as the
  * reference's `Map` and `Set` are ordered, and the rules sum the values a transaction spends in
  * sorted maps. Every input here holds byte strings of one `Bytes.hashCode`, which a hash set or
  * map holds in one bucket, so each check would cost the square of their count.
  *
  * The bound is wall-clock time read from `Clock[IO]`. On a loaded 24-core host each operation took
  * under 50 ms on these inputs, and from 12 seconds to a minute where it was quadratic, so a bound
  * of 3 s leaves a margin of over 50 times for the operations as they are and of several times for
  * a quadratic one, which grows by four for each doubling of the input.
  */
class SharedHashCodeSuite extends CatsEffectSuite:
  override val munitIOTimeout: Duration = 10.minutes

  private val bound = 3.seconds
  private val n = 40000
  private val colliding: Strings = CollidingBytes.of
  // 72 bytes each in a Byron body, so under the 2,000,000 bytes of mainnet's `maxBlockSize`
  private val byronTags = 27000

  private def within[A](body: => A): IO[A] =
    IO(body).timed.flatMap { (took, result) =>
      IO(assert(took < bound, s"took ${took.toMillis} ms, more than ${bound.toMillis} ms"))
        .as(result)
    }

  test("a fetched body whose witness datums share one hash code is refused by its body hash") {
    val raw = datumsBody(colliding, n)
    within(BlockTransport.check(conway.header, raw)).map {
      case Left(BlockTransportError.WrongBodyHash(_, _)) => ()
      case other => fail(s"expected WrongBodyHash, got ${other.left.map(_.productPrefix)}")
    }
  }

  test("a fetched body whose certificates name credentials of one hash code is refused") {
    val raw = certificatesBody(colliding, n)
    within(BlockTransport.check(conway.header, raw)).map {
      case Left(BlockTransportError.WrongBodyHash(_, _)) => ()
      case other => fail(s"expected WrongBodyHash, got ${other.left.map(_.toString.take(200))}")
    }
  }

  test("a fetched body whose proposals name accounts of one hash code is refused") {
    val raw = proposalsBody(colliding, n)
    within(BlockTransport.check(conway.header, raw)).map {
      case Left(BlockTransportError.WrongBodyHash(_, _)) => ()
      case other => fail(s"expected WrongBodyHash, got ${other.left.map(_.toString.take(200))}")
    }
  }

  test("a fetched body whose auxiliary data names byte strings of one hash code is refused") {
    val raw = auxiliaryKeysBody(colliding, 2 * n)
    within(BlockTransport.check(conway.header, raw)).map {
      case Left(
            BlockTransportError.Decode(
              ChainError.Decode(_, LedgerDecodeError.TransactionIndex(CborValue.ByteString(_), 1))
            )
          ) =>
        ()
      case other => fail(s"expected TransactionIndex, got ${other.left.map(_.toString.take(200))}")
    }
  }

  // A block of tag 8 is read by Dijkstra's era decoder whatever the build, before its era, its
  // header and its body hash are compared with the header announced: each map and set of its
  // body is built from what the fetching peer wrote.
  private def dijkstraFetched(name: String)(field: (Strings, Int) => Field): Unit =
    test(s"a fetched Dijkstra block whose $name share one hash code is refused by its era") {
      val raw = dijkstraBlock(field(colliding, n))
      within(Block.decodeShelley(raw)).map {
        case Right(Block.Dijkstra(block)) =>
          assertEquals(
            (block.transactions.size, block.unread.size, block.outsideEra.size),
            (1, 0, 0),
            "the one transaction read in Dijkstra's types"
          )
        case other =>
          fail(s"expected a Dijkstra block, got ${other.left.map(_.toString.take(200))}")
      } *> within(BlockTransport.check(conway.header, raw)).map {
        case Left(BlockTransportError.WrongEra(Era.Conway, Era.Dijkstra)) => ()
        case other => fail(s"expected WrongEra, got ${other.left.map(_.toString.take(200))}")
      }
    }

  dijkstraFetched("withdrawals' accounts")(withdrawals)
  dijkstraFetched("required guards")(requiredGuards)
  dijkstraFetched("direct deposits' accounts")(directDeposits)
  dijkstraFetched("balance intervals' accounts")(balanceIntervals)
  dijkstraFetched("starting balance intervals' accounts")(startingBalanceIntervals)
  dijkstraFetched("treasury withdrawals' accounts")(treasuryWithdrawals)
  dijkstraFetched("committee members removed")(committeeRemoved)
  dijkstraFetched("committee members added")(committeeAdded)

  // A Conway transaction the mempool reads is read by the flat decoder, then again by Conway's era
  // decoder, before its size is compared with the ledger's limit (UTXO's `MaxTxSizeUTxO`, alone).
  // TxSubmission2 bounds a relayed transaction at 65,536 bytes (`TxSubmission2.MaxOriginalBytes`),
  // so these, beyond it, measure the era decoder the mempool reads with, not the relay.
  // The size is Conway's `sizeTxF`, the transaction without its validity flag, one byte less
  // (`sizeAlonzoTxF`, `toCBORForSizeComputation`, `Alonzo/Tx.hs:324-331, 432-443`, and
  // `Conway/Tx.hs:86`, cardano-ledger f649f975).
  private def conwayRelayed(name: String)(field: (Strings, Int) => Field): Unit =
    test(s"a Conway transaction the mempool reads, whose $name share one hash code, is refused") {
      val (pool, raw) = conwayPoolTx(field(colliding, n))
      within(pool.add(raw, TxKit.env, Source.Remote)).map {
        case Left(Rejection.ConwayRefused(_, failures)) =>
          assertEquals(
            failures.toChain.toList.map {
              case ConwayLedgerPredFailure.ConwayUtxowFailure(
                    ConwayUtxowPredFailure.UtxoFailure(ConwayUtxoPredFailure.MaxTxSizeUTxO(m))
                  ) =>
                Some((m.supplied, m.expected))
              case _ => None
            },
            List(Some((BigInt(raw.size - 1), BigInt(16384))))
          )
        case other =>
          fail(s"expected the size refused, got ${other.left.map(_.toString.take(200))}")
      }
    }

  conwayRelayed("withdrawals' accounts")(withdrawals)
  conwayRelayed("treasury withdrawals' accounts")(treasuryWithdrawals)
  conwayRelayed("committee members removed")(committeeRemoved)
  conwayRelayed("committee members added")(committeeAdded)

  // A block's read set: every input of its transactions, before the rules bound the body's size.
  private def readSet(era: Era)(expected: PartialFunction[Prepared, Set[TxIn]]): Unit =
    test(s"the read set of a block of $era whose inputs share one hash code holds each of them") {
      val raw = inputsBody(colliding, n, era)
      within(Prepared.decode(raw, StateLayout.Node11_1).collect(expected)).map(read =>
        assertEquals(read.map(_.size), Some(n))
      )
    }

  readSet(Era.Mary) { case p: Prepared.Mary => p.inputs }
  readSet(Era.Alonzo) { case p: Prepared.Alonzo => p.inputs }
  readSet(Era.Conway) { case p: Prepared.Conway => p.inputs }

  test("an Alonzo block whose instantaneous rewards name credentials of one hash code is read") {
    val raw = mirBody(colliding, n)
    within(Prepared.decode(raw, StateLayout.Node11_1)).map {
      case Some(p: Prepared.Alonzo) =>
        assert(
          p.read.block.isRight,
          s"expected Alonzo's types, got ${p.read.block.left.map(_.toString.take(200))}"
        )
      case other =>
        fail(s"expected the block read into Alonzo's types, got ${other.map(_.toString.take(80))}")
    }
  }

  test("an Alonzo block whose update names genesis keys of one hash code is read") {
    val raw = updateBody(colliding, n)
    within(Prepared.decode(raw, StateLayout.Node11_1)).map {
      case Some(p: Prepared.Alonzo) =>
        assert(
          p.read.block.isRight,
          s"expected Alonzo's types, got ${p.read.block.left.map(_.toString.take(200))}"
        )
      case other =>
        fail(s"expected the block read into Alonzo's types, got ${other.map(_.toString.take(80))}")
    }
  }

  test("the read set of a Dijkstra block whose inputs share one hash code holds each of them") {
    val txs = DijkstraBlock
      .decode(dijkstraInputsBlock(colliding, n))
      .fold(
        e => fail(s"expected a Dijkstra block, got $e"),
        b => EraBlockBody.dijkstra.txSeqBlockBody(b.blockBody)
      )
    within(MirrorDijkstra.blockInputs(txs)).map(read =>
      assertEquals(read.toVector, inputs(colliding, n).sorted)
    )
  }

  // Below decoder version 9 the auxiliary data map keeps the last entry of an index, and each key
  // is an `Int64` until the indices are checked against the bodies. The keys are written in
  // ascending order, so the first refused is the first written and the least.
  test("a fetched Babbage body whose auxiliary data names integers of one hash code is refused") {
    val raw = auxiliaryIndicesBody(n)
    val first = collidingIntegers(n).head
    within(BlockTransport.check(conway.header, raw)).map {
      case Left(
            BlockTransportError.Decode(
              ChainError.Decode(_, LedgerDecodeError.TransactionIndex(CborValue.UInt(key), 1))
            )
          ) if key == first =>
        ()
      case other => fail(s"expected TransactionIndex, got ${other.left.map(_.toString.take(200))}")
    }
  }

  // A fetched Byron body is checked ([[ByronTransport.check]]) before its proof is compared with
  // the header's (`BlockTransport.matches`).
  test("a Byron body whose proposal names installer tags of one hash code passes its check") {
    val (body, extra) = byronUpdateBody(collidingTags(byronTags))
    within(ByronTransport.check(body, extra, boundary = false)).map(assertEquals(_, Right(())))
  }

  test("a value of more names than compact, all of one hash code, is refused by its size") {
    val node: Node = Cbor.decode(mint(colliding, n)).fold(e => fail(e.message), identity)
    within(
      Value.multiasset(node, DecodeField.Mint, signed = true, Value.Decoding.Rejecting)(using
        ByteStrings.Definite
      )
    ).map {
      case Left(LedgerDecodeError.MultiAssetTooBig(_, count, 1)) => assertEquals(count, n)
      case other => fail(s"expected MultiAssetTooBig, got ${other.left.map(_.productPrefix)}")
    }
  }

  test("a pre-Conway mint of names of one hash code, all of quantity zero, is read") {
    val node: Node = Cbor.decode(mint(colliding, n, 0)).fold(e => fail(e.message), identity)
    within(
      Value.multiasset(node, DecodeField.Mint, signed = true, Value.Decoding.Pruning)(using
        ByteStrings.Definite
      )
    ).map(assets => assertEquals(assets, Right(Map.empty[Bytes, Map[Bytes, BigInt]])))
  }

  test("a pre-Conway mint of policies of one hash code, all left empty, is read") {
    val node: Node = Cbor
      .decode(emptyPolicies(colliding, n), Cbor.Limits.Unbounded)
      .fold(e => fail(e.message), identity)
    within(
      Value.multiasset(node, DecodeField.Mint, signed = true, Value.Decoding.Pruning)(using
        ByteStrings.Definite
      )
    ).map(assets => assertEquals(assets, Right(Map.empty[Bytes, Map[Bytes, BigInt]])))
  }

  test("the inputs a client asks for, of one hash code, are found missing from the set") {
    val asked = inputs(colliding, 3 * n / 2)
    within(Utxo.empty.missing(asked)).map(missing => assertEquals(missing.size, asked.size))
  }

  test("an unbalanced transaction spending names of one hash code is refused by the ledger") {
    val (pool, raw) = unbalanced(colliding, 80)
    within(pool.add(raw, TxKit.env, Source.Remote)).map {
      case Left(Rejection.ConwayRefused(_, failures)) =>
        assert(
          failures.exists {
            case ConwayLedgerPredFailure.ConwayUtxowFailure(
                  ConwayUtxowPredFailure.UtxoFailure(ConwayUtxoPredFailure.ValueNotConservedUTxO(_))
                ) =>
              true
            case _ => false
          },
          s"expected the value not to be conserved, got ${failures.map(_.toString.take(80))}"
        )
      case other => fail(s"expected a ledger refusal, got $other")
    }
  }

  test("a Dijkstra witness set of vkeys of one hash code decodes") {
    val node = Cbor
      .decode(dijkstraWitnesses(colliding, n), Cbor.Limits.Unbounded)
      .fold(e => fail(e.message), identity)
    within(DijkstraTxWits.decode(node)).map(w => assertEquals(w.map(_.vkeys.size), Right(n)))
  }

  test("a query for pools by key hashes of one hash code decodes") {
    val raw = poolsQuery(colliding, 3 * n / 2)
    within(NtcQuery.decode(raw, StateLayout.Node11_1, NtcVersion.V23))
      .map(q => assert(q.isRight, q.left.map(_.message)))
  }

  test("a query for accounts by credentials of one hash code decodes") {
    val raw = accountsQuery(colliding, n)
    within(NtcQuery.decode(raw, StateLayout.Node11_1, NtcVersion.V23))
      .map(q => assert(q.isRight, q.left.map(_.message)))
  }
