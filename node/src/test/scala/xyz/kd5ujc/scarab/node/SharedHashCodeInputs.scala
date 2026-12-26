// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node

import java.nio.file.{Files, Path}
import munit.Assertions.fail
import xyz.kd5ujc.scarab.ledger.EraDefaultReaders.*
import xyz.kd5ujc.scarab.codec.{Bytes, Cbor, Value as CborValue}
import xyz.kd5ujc.scarab.crypto.Blake2b
import xyz.kd5ujc.scarab.ledger.*
import xyz.kd5ujc.scarab.ledger.rules.NativeRules
import xyz.kd5ujc.scarab.ledger.state.Conway
import xyz.kd5ujc.scarab.node.mempool.{ConwayPools, MempoolState, TxKit}
import xyz.kd5ujc.scarab.node.ntc.CborOut
import xyz.kd5ujc.scarab.protocol.Era

/** Inputs whose byte strings are drawn from `strings` (`CollidingBytes.of` for strings of one hash
  * code, `CollidingBytes.random` for the control), for [[SharedHashCodeSuite]] and the measurement
  * in `tools` (`SharedHashCodeBench`).
  */
object SharedHashCodeInputs:
  type Strings = (Int, Int) => Vector[Bytes]

  /** The first block of `era` among the fixtures of the era walk (`fixtures/eras/blocks.hex`). */
  private def eraRaw(era: Era): Bytes = Files
    .readString(Path.of("fixtures/eras/blocks.hex"))
    .linesIterator
    .filter(_.nonEmpty)
    .map(line => Bytes.fromHex(line).fold(e => fail(e.message), identity))
    .find(raw => Block.decode(raw, BigInt(50)).exists(_.era == era))
    .getOrElse(fail(s"no $era block among the fixtures"))

  lazy val conwayRaw: Bytes = eraRaw(Era.Conway)

  lazy val conway: Block =
    Block.decode(conwayRaw, BigInt(50)).fold(e => fail(e.message), identity)

  /** The items of the block `[era, [header, ...]]` encoded as `raw`. */
  private def blockParts(raw: Bytes): Vector[xyz.kd5ujc.scarab.codec.Node] =
    Cbor.decode(raw, Cbor.Limits.Unbounded).fold(e => fail(e.message), identity).value match
      case CborValue.Arr(Vector(_, block)) =>
        block.value match
          case CborValue.Arr(items) => items
          case other                => fail(s"expected the block's parts, got $other")
      case other => fail(s"expected [era, block], got $other")

  /** One input, `[[id, 0]]`. */
  private val oneInput: CborOut => Unit =
    _.array(1).array(2).bytes(Bytes(Vector.fill(32)(1.toByte))).uint(0)

  /** The fixture block `block` (Conway's by default) with its header kept and its body replaced by
    * one transaction, its inputs `inputs`, its witness set `witnesses` and the auxiliary data
    * `auxiliary`; a block of an era from Alonzo also has its list of invalid transactions, empty.
    */
  private def forged(
      witnesses: CborOut => Unit,
      auxiliary: CborOut => Unit,
      fields: Vector[CborOut => Unit] = Vector.empty,
      outputs: CborOut => Unit = w =>
        w.array(1).array(2).bytes(Bytes(0x61.toByte +: Vector.fill(28)(7.toByte))).uint(1000000),
      inputs: CborOut => Unit = oneInput,
      block: Bytes = conwayRaw,
      invalid: Boolean = true
  ): Bytes =
    val parts = blockParts(block)
    val body = CborOut.build { w =>
      // `{0: inputs, 1: outputs, 2: 200000}` and `fields`
      w.array(1).map(3 + fields.size)
      w.uint(0)
      inputs(w)
      w.uint(1)
      outputs(w)
      w.uint(2).uint(200000)
      fields.foreach(_(w))
      w.array(1)
      witnesses(w)
      auxiliary(w)
      if invalid then w.array(0): Unit
    }
    block.take(parts(1).offset) ++ body

  /** A fetched body of one transaction whose witness set holds `n` datums of seven bytes. */
  def datumsBody(strings: Strings, n: Int): Bytes =
    val datums = strings(n, 7)
    forged(w => { w.map(1).uint(4).array(datums.size); datums.foreach(w.bytes) }, _.map(0))

  /** A fetched body whose auxiliary data map has `n` keys, byte strings of seven bytes. */
  def auxiliaryKeysBody(strings: Strings, n: Int): Bytes =
    val keys = strings(n, 7)
    forged(_.map(0), w => { w.map(keys.size); keys.foreach(k => w.bytes(k).uint(0)) })

  /** `n` integers in the range of `Int64`, `(h << 32) | (h ^ c)` for `h` from 1: `Long.hashCode`,
    * and so a `BigInt` 's, is `c` for each.
    */
  def collidingIntegers(n: Int): Vector[BigInt] =
    val c = 0x5a5a5a5a
    Vector.tabulate(n)(i => BigInt(((i + 1).toLong << 32) | ((i + 1) ^ c).toLong))

  /** A fetched Babbage body (read at Babbage's decoder version, 7) whose auxiliary data map has `n`
    * keys, integers of one hash code in ascending order, none the index of a transaction.
    */
  def auxiliaryIndicesBody(n: Int): Bytes =
    val keys = collidingIntegers(n)
    forged(
      _.map(0),
      w => { w.map(keys.size); keys.foreach(k => w.uint(k).uint(0)) },
      block = eraRaw(Era.Babbage)
    )

  /** `n` system tags of one `String.hashCode` in ascending order: the bits of each one's index,
    * most significant first, written as the blocks "Aa" and "BB", whose hash codes are equal.
    */
  def collidingTags(n: Int): Vector[String] =
    Vector.tabulate(n)(i =>
      (15 to 0 by -1).map(b => if ((i >> b) & 1) == 0 then "Aa" else "BB").mkString
    )

  /** A Byron main body and its extra data (as `ByronTransportSuite` builds them: no transactions,
    * an SSC certificates payload, no delegations), whose one update proposal's installer metadata
    * names `tags`, each with an installer hash.
    */
  def byronUpdateBody(tags: Vector[String]): (Bytes, Bytes) =
    val indefiniteEmpty = Bytes(Vector(0x9f.toByte, 0xff.toByte))
    val body = CborOut.build { w =>
      w.array(4).raw(indefiniteEmpty)
      w.array(2).uint(3).tag(258).array(1).array(4)
      w.bytes(Bytes.empty).uint(0).bytes(Bytes.empty).bytes(Bytes.empty)
      w.raw(indefiniteEmpty)
      w.array(2).array(1).array(7)
      w.array(3).uint(0).uint(0).uint(0)
      w.array(14)
      (1 to 14).foreach(_ => w.array(0))
      w.array(2).text("").uint(0)
      w.map(tags.size)
      tags.foreach { t =>
        w.text(t).array(4).bytes(Bytes.empty).bytes(Bytes(Vector.fill(32)(7.toByte)))
        w.bytes(Bytes.empty).bytes(Bytes.empty)
      }
      w.map(0).bytes(Bytes(Vector.fill(64)(0.toByte))).bytes(Bytes(Vector.fill(64)(0.toByte)))
      w.raw(indefiniteEmpty)
    }
    (body, CborOut.build(_.array(1).map(0)))

  /** A fetched body whose transaction registers `n` stake credentials, a fixed prefix and seven
    * bytes each (Conway's certificates, an ordered set, key 4).
    */
  def certificatesBody(strings: Strings, n: Int): Bytes =
    val hashes = strings(n, 7).map(Bytes(Vector.fill(21)(4.toByte)) ++ _)
    forged(
      _.map(0),
      _.map(0),
      Vector(w => {
        w.uint(4).array(hashes.size);
        hashes.foreach(h => w.array(2).uint(0).array(2).uint(0).bytes(h))
      })
    )

  /** A fetched body whose transaction proposes `n` information actions, each returning its deposit
    * to its own reward account, a fixed prefix and seven bytes (Conway's proposals, key 20).
    */
  def proposalsBody(strings: Strings, n: Int): Bytes =
    val accounts = strings(n, 7).map(s => Bytes(0xe0.toByte +: Vector.fill(21)(4.toByte)) ++ s)
    forged(
      _.map(0),
      _.map(0),
      Vector(w => {
        w.uint(20).array(accounts.size)
        accounts.foreach(a =>
          w.array(4).uint(1000).bytes(a).array(1).uint(6)
          w.array(2).text("u").bytes(Bytes(Vector.fill(32)(2.toByte)))
        )
      })
    )

  /** A fetched body whose transaction has `outputs` outputs, each of one policy and 1,480 names of
    * seven bytes, as many as a value may hold and still compact (`44 * 1480 + 28 <= 65535`).
    */
  def outputsBody(strings: Strings, outputs: Int): Bytes =
    val names = strings(1480, 7)
    val policy = Bytes(Vector.fill(28)(9.toByte))
    val address = Bytes(0x61.toByte +: Vector.fill(28)(7.toByte))
    forged(
      _.map(0),
      _.map(0),
      outputs = w => {
        w.array(outputs)
        (1 to outputs).foreach { _ =>
          w.array(2).bytes(address).array(2).uint(2000000).map(1).bytes(policy).map(names.size)
          names.foreach(d => w.bytes(d).uint(1))
        }
      }
    )

  /** A mint field of one policy and `n` names of seven bytes. */
  def mint(strings: Strings, n: Int, quantity: Int = 1): Bytes =
    val names = strings(n, 7)
    CborOut.build { w =>
      w.map(1).bytes(Bytes(Vector.fill(28)(9.toByte))).map(names.size)
      names.foreach(d => w.bytes(d).uint(quantity))
    }

  /** A mint field of `n` policies, a fixed prefix and seven bytes, each with no names. */
  def emptyPolicies(strings: Strings, n: Int): Bytes =
    val policies = strings(n, 7).map(Bytes(Vector.fill(21)(9.toByte)) ++ _)
    CborOut.build { w =>
      w.map(policies.size)
      policies.foreach(p => w.bytes(p).map(0))
    }

  /** `n` inputs whose ids are a fixed prefix and seven bytes. */
  def inputs(strings: Strings, n: Int): Vector[TxIn] =
    strings(n, 7).map(d => TxIn(Bytes(Vector.fill(25)(3.toByte)) ++ d, 0))

  /** A pool over a ledger whose `inputs` outputs hold 550 names each (a value of under 5,000 bytes,
    * as `maxValueSize` allows), and a transaction that spends them all and does not balance.
    */
  def unbalanced(strings: Strings, inputs: Int): (MempoolState, Bytes) =
    import TxKit.{alice, bob, ada}
    val policy = Bytes(Vector.fill(28)(9.toByte))
    val funds = strings(inputs * 550, 7).grouped(550).toVector.zipWithIndex.map { (names, i) =>
      TxIn(Blake2b.hash256.hash(Bytes(Vector((i >> 8).toByte, i.toByte))), 0) ->
        TxOut(alice.address(), Value(30 * ada, Map(policy -> names.map(_ -> BigInt(1)).toMap)))
    }
    val ledger = ConwayPools.of(NativeRules.stateIn[Conway](10, funds))
    val (raw, _) =
      TxKit.tx(
        funds.map(_._1),
        Vector(bob.address() -> (30 * ada * inputs - ada)),
        ada,
        Vector(alice)
      )
    (MempoolState.empty(Right(ledger), 1000, None), raw)

  /** A transaction as a peer relays it, `[body, {4: [* datum]}, true, null]`, whose witness set
    * holds `n` datums of six bytes: 9,300 of them make 65,192 bytes, under the 65,536 a reply's
    * transaction may take.
    */
  def relayed(strings: Strings, n: Int): Bytes =
    CborOut.build { w =>
      w.array(4).map(3)
      w.uint(0).array(1).array(2).bytes(Bytes(Vector.fill(32)(1.toByte))).uint(0)
      w.uint(1).array(1).array(2).bytes(Bytes(0x61.toByte +: Vector.fill(28)(7.toByte)))
      w.uint(99000000)
      w.uint(2).uint(1000000)
      val datums = strings(n, 6)
      w.map(1).uint(4).array(datums.size)
      datums.foreach(w.bytes)
      w.bool(true).nul
    }

  /** A Dijkstra witness set of `n` vkey witnesses, keys of a fixed prefix and seven bytes, one
    * signature: `{0: [* [vkey, signature]]}`.
    */
  def dijkstraWitnesses(strings: Strings, n: Int): Bytes =
    val keys = strings(n, 7).map(Bytes(Vector.fill(25)(6.toByte)) ++ _)
    CborOut.build { w =>
      w.map(1).uint(0).array(keys.size)
      keys.foreach(k => w.array(2).bytes(k).bytes(Bytes(Vector.fill(64)(8.toByte))))
    }

  /** `n` key hashes of 28 bytes, in ascending order, as a set argument is written. */
  private def keyHashes(strings: Strings, n: Int): Vector[Bytes] =
    strings(n, 7).map(Bytes(Vector.fill(21)(5.toByte)) ++ _).sorted

  /** Conway's `GetStakePoolParams` of `n` pools: `[0,[0,[6,[17, #6.258([* keyhash])]]]]`. */
  def poolsQuery(strings: Strings, n: Int): Bytes =
    val ids = keyHashes(strings, n)
    CborOut.build { w =>
      w.array(2).uint(0).array(2).uint(0).array(2).uint(6).array(2).uint(17).set(ids.size)
      ids.foreach(w.bytes)
    }

  /** Conway's `GetFilteredDelegationsAndRewardAccounts` of `n` key credentials. */
  def accountsQuery(strings: Strings, n: Int): Bytes =
    val ids = keyHashes(strings, n)
    CborOut.build { w =>
      w.array(2).uint(0).array(2).uint(0).array(2).uint(6).array(2).uint(10).array(ids.size)
      ids.foreach(h => w.array(2).uint(0).bytes(h))
    }

  /** A field of a body: its key and its value. */
  type Field = CborOut => Unit

  /** `n` reward accounts of a key hash on the test network: the header `0xe0`, a fixed prefix and
    * seven bytes.
    */
  private def accounts(strings: Strings, n: Int): Vector[Bytes] =
    strings(n, 7).map(s => Bytes(0xe0.toByte +: Vector.fill(21)(4.toByte)) ++ s)

  /** `n` key hashes of 28 bytes, a fixed prefix and seven bytes. */
  private def hashes(strings: Strings, n: Int): Vector[Bytes] =
    strings(n, 7).map(Bytes(Vector.fill(21)(5.toByte)) ++ _)

  /** A map of `n` accounts, each to the unsigned integer 1 (a coin, or an exact balance). */
  private def accountMap(key: Int)(strings: Strings, n: Int): Field = w =>
    val as = accounts(strings, n)
    w.uint(key).map(as.size)
    as.foreach(a => w.bytes(a).uint(1))

  /** Key 5: withdrawals from `n` accounts. */
  def withdrawals(strings: Strings, n: Int): Field = accountMap(5)(strings, n)

  /** Key 24 of a Dijkstra body: `n` required guards, key credentials, each without a datum. */
  def requiredGuards(strings: Strings, n: Int): Field = w =>
    val hs = hashes(strings, n)
    w.uint(24).map(hs.size)
    hs.foreach(h => w.array(2).uint(0).bytes(h).nul)

  /** Key 25 of a Dijkstra body: direct deposits into `n` accounts. */
  def directDeposits(strings: Strings, n: Int): Field = accountMap(25)(strings, n)

  /** Key 26 of a Dijkstra body: the balance intervals of `n` accounts, each an exact balance. */
  def balanceIntervals(strings: Strings, n: Int): Field = accountMap(26)(strings, n)

  /** Key 27 of a Dijkstra top-level body: the starting balance intervals of `n` accounts. */
  def startingBalanceIntervals(strings: Strings, n: Int): Field = accountMap(27)(strings, n)

  /** Key 20: one proposal of the action `action`, returning its deposit to a fixed account. */
  private def proposal(action: Field): Field = w =>
    w.uint(20).array(1).array(4).uint(1000)
    w.bytes(Bytes(0xe0.toByte +: Vector.fill(28)(3.toByte)))
    action(w)
    w.array(2).text("u").bytes(Bytes(Vector.fill(32)(2.toByte)))

  /** A proposal to withdraw from the treasury to `n` accounts, `[2, {account: coin}, null]`. */
  def treasuryWithdrawals(strings: Strings, n: Int): Field = proposal { w =>
    val as = accounts(strings, n)
    w.array(3).uint(2).map(as.size)
    as.foreach(a => w.bytes(a).uint(1))
    w.nul
  }

  /** A proposal to remove `n` members, key credentials, from the committee, `[4, null, [*
    * credential], {}, 1/2]`.
    */
  def committeeRemoved(strings: Strings, n: Int): Field = proposal { w =>
    val hs = hashes(strings, n)
    w.array(5).uint(4).nul.array(hs.size)
    hs.foreach(h => w.array(2).uint(0).bytes(h))
    w.map(0).tag(30).array(2).uint(1).uint(2)
  }

  /** A proposal to add `n` members, key credentials, to the committee, `[4, null, [], {credential:
    * epoch}, 1/2]`.
    */
  def committeeAdded(strings: Strings, n: Int): Field = proposal { w =>
    val hs = hashes(strings, n)
    w.array(5).uint(4).nul.array(0).map(hs.size)
    hs.foreach(h => w.array(2).uint(0).bytes(h).uint(100))
    w.tag(30).array(2).uint(1).uint(2)
  }

  /** The first block of the public Leios testnet (`fixtures/leios/testnet`), a Dijkstra block of
    * tag 8.
    */
  private lazy val leiosRaw: Bytes = Files
    .readString(Path.of("fixtures/leios/testnet/blocks-rc-2026w44.tsv"))
    .linesIterator
    .map(_.split('\t'))
    .find(_.headOption.contains("block-0"))
    .map(p => Bytes.fromHex(p(5)).fold(e => fail(e.message), identity))
    .getOrElse(fail("no block-0 among the Leios testnet's blocks"))

  /** A block of tag 8 (Dijkstra), the testnet's header kept and its body `[[tx], null, null]`: one
    * transaction `[body, {}, null, true]` whose body is `{0: [[id, 0]], 1: [], 2: 200000}` and
    * `fields`.
    */
  def dijkstraBlock(fields: Field*): Bytes = dijkstraSpending(oneInput, fields)

  /** A block of tag 8 as [[dijkstraBlock]], its one transaction spending `n` inputs, their ids a
    * fixed prefix and seven bytes.
    */
  def dijkstraInputsBlock(strings: Strings, n: Int): Bytes =
    val ids = inputs(strings, n)
    dijkstraSpending(
      w => {
        w.array(ids.size)
        ids.foreach(i => w.array(2).bytes(i.id).uint(0))
      },
      Vector.empty
    )

  private def dijkstraSpending(spent: Field, fields: Seq[Field]): Bytes =
    val parts = blockParts(leiosRaw)
    val body = CborOut.build { w =>
      w.array(3).array(1).array(4).map(3 + fields.size)
      w.uint(0)
      spent(w)
      w.uint(1).array(0)
      w.uint(2).uint(200000)
      fields.foreach(_(w))
      w.map(0).nul.bool(true)
      w.nul.nul
    }
    leiosRaw.take(parts(1).offset) ++ body

  /** A pool over a Conway ledger of one output, and a transaction as a peer relays it,
    * `[body, {}, true, null]`, whose body is `{0: [[id, 0]], 1: [[address, 1000000]], 2: 200000}`
    * and `fields`.
    */
  def conwayPoolTx(fields: Field*): (MempoolState, Bytes) =
    val raw = CborOut.build { w =>
      w.array(4).map(3 + fields.size)
      w.uint(0)
      oneInput(w)
      w.uint(1).array(1).array(2).bytes(Bytes(0x61.toByte +: Vector.fill(28)(7.toByte)))
      w.uint(1000000)
      w.uint(2).uint(200000)
      fields.foreach(_(w))
      w.map(0).bool(true).nul
    }
    (MempoolState.empty(Right(TxKit.ledger(1)), 1000, None), raw)

  /** A fetched block of `era` (from Alonzo, its list of invalid transactions empty) whose one
    * transaction spends `n` inputs, their ids a fixed prefix and seven bytes.
    */
  def inputsBody(strings: Strings, n: Int, era: Era): Bytes =
    val ids = inputs(strings, n)
    forged(
      _.map(0),
      _.map(0),
      inputs = w => {
        w.array(ids.size)
        ids.foreach(i => w.array(2).bytes(i.id).uint(0))
      },
      block = eraRaw(era),
      invalid = era.index >= Era.Alonzo.index
    )

  /** A fetched Alonzo block whose transaction moves instantaneous rewards from the reserves to `n`
    * key credentials (key 4, `[6, [0, {credential: delta}]]`).
    */
  def mirBody(strings: Strings, n: Int): Bytes =
    val hs = hashes(strings, n)
    forged(
      _.map(0),
      _.map(0),
      Vector(w => {
        w.uint(4).array(1).array(2).uint(6).array(2).uint(0).map(hs.size)
        hs.foreach(h => w.array(2).uint(0).bytes(h).uint(1))
      }),
      block = eraRaw(Era.Alonzo)
    )

  /** A fetched Alonzo block whose transaction proposes, for `n` genesis key hashes, an update of
    * the minimum fee's coefficient (key 6, `[{hash: {0: 1}}, 10]`).
    */
  def updateBody(strings: Strings, n: Int): Bytes =
    val hs = hashes(strings, n)
    forged(
      _.map(0),
      _.map(0),
      Vector(w => {
        w.uint(6).array(2).map(hs.size)
        hs.foreach(h => w.bytes(h).map(1).uint(0).uint(1))
        w.uint(10)
      }),
      block = eraRaw(Era.Alonzo)
    )
