// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.era

import io.circe.{ACursor, Json}
import io.circe.parser.parse
import java.nio.file.{Files, Path}
import munit.FunSuite
import scala.collection.immutable.SortedMap
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.consensus.state.MirrorStep
import xyz.kd5ujc.scarab.ledger.{Address, Ptr, TxIn, TxOut as StoredOut, Value as StoredValue}
import xyz.kd5ujc.scarab.ledger.rules.{EraNes, ShelleyInstantStakeOps}
import xyz.kd5ujc.scarab.ledger.state.{
  Allegra,
  CompactCoin,
  EraTag,
  InstantStake,
  Mary,
  Shelley,
  Credential,
  KeyHash,
  NewEpochState,
  ShelleyBasedEra,
  ShelleyInstantStake,
  Staking
}
import xyz.kd5ujc.scarab.ledger.state.given_Order_Ptr
import xyz.kd5ujc.scarab.node.read.ErasStates
import xyz.kd5ujc.scarab.protocol.Era

/** Shelley's, Allegra's and Mary's instant stake through their `EraStake` instances (Shelley's
  * functions, `eras/shelley/impl/src/Cardano/Ledger/Shelley/State/Stake.hs:97-145`,
  * `eras/allegra/impl/src/Cardano/Ledger/Allegra/State/Stake.hs:18-23`,
  * `eras/mary/impl/src/Cardano/Ledger/Mary/State/Stake.hs:18-23`, cardano-ledger f649f975) against
  * the reference's own results and the flat path's (`ShelleyInstantStakeOps`), as
  * `AlonzoStakeSuite` holds Alonzo's:
  *
  *   - the 32 cases of `fixtures/reference/instant-stake`, half of them on pointer addresses, the
  *     produced outputs added and the consumed ones deleted, against the result the released
  *     functions gave under Shelley's output;
  *   - every block of the era-walking capture ([[ErasStates]]) between two states of each era,
  *     against the stake after it, which the flat path made.
  */
class PreAlonzoStakeSuite extends FunSuite:
  private def right[E, A](what: String)(e: Either[E, A]): A =
    e.fold(x => fail(s"$what: $x"), identity)

  /** The era's stake functions over Shelley's instant stake, its outputs read from the store. */
  private def update[E <: EraTag](
      what: String,
      held: ShelleyInstantStake,
      produced: Iterable[(TxIn, StoredOut)],
      consumed: Iterable[(TxIn, StoredOut)]
  )(using
      stake: EraStake[E],
      stored: StoredTxOut[E],
      out: EraTxOut[E],
      ev: InstantStake[E] =:= ShelleyInstantStake
  ): ShelleyInstantStake =
    def utxo(outs: Iterable[(TxIn, StoredOut)]): UTxO[E] =
      UTxO[E](outs.map { (i, o) =>
        val read = right(what)(stored.fromStored(o))
        assertEquals(stored.toStored(read), o, what)
        assertEquals(stored.storedValue(out.value(read)), o.value, what)
        i -> read
      }.toMap)
    val added = right(s"$what add")(stake.addInstantStake(utxo(produced), ev.flip(held)))
    ev(right(s"$what delete")(stake.deleteInstantStake(utxo(consumed), added)))

  /** The flat path's change of the stake (`ShelleyInstantStakeOps.update`). */
  private def flat(
      what: String,
      held: ShelleyInstantStake,
      produced: Iterable[(TxIn, StoredOut)],
      consumed: Iterable[(TxIn, StoredOut)]
  ): ShelleyInstantStake =
    right(s"$what flat")(
      ShelleyInstantStakeOps.update(
        held,
        produced.toVector.sortBy(_._1).map(_._2),
        consumed.toVector.sortBy(_._1).map(_._2)
      )
    )

  // ---- the reference's results

  private val document: Json =
    parse(Files.readString(Path.of("fixtures/reference/instant-stake/results.json")))
      .fold(e => fail(e.message), identity)

  private def field(json: Json, name: String): ACursor = json.hcursor.downField(name)
  private def text(c: ACursor): String = c.as[String].fold(e => fail(e.message), identity)
  private def integer(c: ACursor): BigInt = c.as[BigInt].fold(e => fail(e.message), identity)
  private def array(c: ACursor): Vector[Json] =
    c.as[Vector[Json]].fold(e => fail(e.message), identity)
  private def bytes(c: ACursor): Bytes =
    Bytes.fromHex(text(c)).fold(e => fail(e.toString), identity)

  private def coin(n: BigInt): CompactCoin =
    CompactCoin.fromBigInt(n).fold(e => fail(e.toString), identity)

  private def instantStake(json: Json): ShelleyInstantStake =
    ShelleyInstantStake(
      SortedMap.from(array(field(json, "credentials")).map { entry =>
        val hash = KeyHash.fromBytes[Staking](bytes(field(entry, "keyHash")))
        Credential.KeyHashObj(hash.fold(e => fail(e.toString), identity)) ->
          coin(BigInt(text(field(entry, "coin"))))
      })(using summon[cats.Order[Credential[Staking]]].toOrdering),
      SortedMap.from(array(field(json, "pointers")).map { entry =>
        Ptr(
          integer(field(entry, "slot")),
          integer(field(entry, "txIx")),
          integer(field(entry, "certIx"))
        ) -> coin(BigInt(text(field(entry, "coin"))))
      })(using summon[cats.Order[Ptr]].toOrdering)
    )

  private def outputs(input: Json, side: String): Vector[(TxIn, StoredOut)] =
    array(field(input, side)).map { entry =>
      val address = right("address")(Address.decode(bytes(field(entry, "address"))))
      TxIn(bytes(field(entry, "txId")), integer(field(entry, "index"))) ->
        StoredOut(address, StoredValue.coin(BigInt(text(field(entry, "coin")))))
    }

  private def referenceCases[E <: EraTag](era: String)(using
      EraStake[E],
      StoredTxOut[E],
      EraTxOut[E],
      InstantStake[E] =:= ShelleyInstantStake
  ): Unit =
    test(s"the reference's instant-stake cases, under $era's class, give the reference's results") {
      val rows = array(field(document, "cases"))
      val compared = rows.map { row =>
        val input = row.hcursor.downField("input").focus.getOrElse(fail("input"))
        val name = text(field(input, "name"))
        val held = instantStake(input)
        val expected =
          instantStake(row.hcursor.downField("shelley").focus.getOrElse(fail("shelley")))
        val produced = outputs(input, "produce")
        val consumed = outputs(input, "consume")
        val typed = update[E](name, held, produced, consumed)
        assertEquals(typed, expected, name)
        assertEquals(typed, flat(name, held, produced, consumed), name)
        name
      }
      assertEquals(compared.size, 32)
      assertEquals(compared.count(_.startsWith("pointer:")), 16)
    }

  private def utxoOf(s: ErasStates.Sample): Map[TxIn, StoredOut] =
    MirrorStep.utxoOf(s.mirror).getOrElse(fail("no UTxO")).toMap

  private def walk[E <: EraTag](
      era: Era,
      steps: Int,
      moving: Int,
      access: NewEpochState[E] => ShelleyInstantStake
  )(using
      sbe: ShelleyBasedEra[E],
      stake: EraStake[E],
      stored: StoredTxOut[E],
      out: EraTxOut[E],
      ev: InstantStake[E] =:= ShelleyInstantStake
  ): Unit =
    test(s"each $era block of the era-walking capture changes the stake as the flat path did") {
      val states = ErasStates.samples
        .filter(_.era == era)
        .flatMap(s => MirrorStep.nesOf(s.mirror).map(s -> _))
        .map { case (s, i: EraNes.InEra[e]) =>
          s -> NewEpochState.retype(i.era, sbe)(i.nes).getOrElse(fail(s"not $era"))
        }
      val compared = states.zip(states.drop(1)).map { case ((before, b), (after, a)) =>
        val what = s"block ${after.anchor}"
        val (u0, u1) = (utxoOf(before), utxoOf(after))
        val produced = u1.filter((k, _) => !u0.contains(k))
        val consumed = u0.filter((k, _) => !u1.contains(k))
        val held = access(b)
        val typed = update[E](what, held, produced, consumed)
        assertEquals(typed, access(a), what)
        assertEquals(typed, flat(what, held, produced, consumed), what)
        typed != held
      }
      assertEquals((compared.size, compared.count(identity)), (steps, moving))
    }

  // the capture's 2 Shelley, 1 Allegra and 1 Mary transactions are the blocks that move stake
  referenceCases[Shelley]("Shelley")
  referenceCases[Allegra]("Allegra")
  referenceCases[Mary]("Mary")

  walk[Shelley](Era.Shelley, 99, 2, _.es.ls.utxo.instantStake)
  walk[Allegra](Era.Allegra, 99, 1, _.es.ls.utxo.instantStake)
  walk[Mary](Era.Mary, 97, 1, _.es.ls.utxo.instantStake)
