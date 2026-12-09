// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger

import io.circe.parser
import java.nio.file.{Files, Path}
import xyz.kd5ujc.scarab.codec.{Bytes, Cbor, Value as C}
import xyz.kd5ujc.scarab.protocol.StateLayout
import xyz.kd5ujc.scarab.ledger.Block
import munit.FunSuite
import cats.data.NonEmptySet
import xyz.kd5ujc.scarab.ledger.era.IsPhase2Valid
import xyz.kd5ujc.scarab.ledger.era.conway.{ConwayTestKit, ConwayTx}
import xyz.kd5ujc.scarab.ledger.era.rules.ConwayUtxowPredFailure
import xyz.kd5ujc.scarab.ledger.state.{Build, Coin, Conway, ConwayNewEpochState, NewEpochState}

import TestLedger.*

/** Preprod tx 0c22edee (block 3,158,876, slot 83,038,792, epoch 196, Conway) spends two Byron
  * outputs whose address root equals the hash of the vkey of its one vkey witness. The ledger puts
  * a Byron input's root into the set of needed key hashes (`bootstrapKeyHash`) and compares it with
  * the hashes of the vkey witnesses and the roots of the bootstrap witnesses together, so the vkey
  * witness satisfies it. The first preprod sync of the Scala node stopped here, demanding a
  * bootstrap witness (`MissingBootstrapWitnessesUTXOW`).
  */
class PreprodByronKeyWitnessSuite extends FunSuite:
  private val ada = BigInt(1000000)
  private val dir = Path.of("fixtures/preprod")

  private def hex(s: String): Bytes = Bytes.fromHex(s).toOption.get

  private val tx: ConwayTx =
    val root = Cbor.decode(hex(Files.readString(dir.resolve("tx-0c22edee.hex")).trim)).toOption.get
    root.value match
      case C.Arr(xs) =>
        val block = Block.Transaction(xs(0).original, xs(1).original, None, true)
        ConwayTx.decode(block, StateLayout.Node11_1).fold(e => fail(e.toString), identity)
      case other => fail(s"not a transaction: $other")

  private val inputs: Map[TxIn, TxOut] =
    val json = parser.parse(Files.readString(dir.resolve("tx-0c22edee-inputs.json"))).toOption.get
    json.hcursor
      .downField("inputs")
      .focus
      .get
      .asArray
      .get
      .map { e =>
        val c = e.hcursor
        val addr = hex(c.get[String]("address").toOption.get)
        val lovelace = c.get[String]("lovelace").toOption.get.toLong
        // legacy output `[address, coin]`
        val raw = Bytes(
          Vector(0x82, 0x58, addr.size).map(_.toByte) ++ addr.value ++
            Vector(0x1a, lovelace >> 24, lovelace >> 16, lovelace >> 8, lovelace).map(_.toByte)
        )
        TxIn(hex(c.get[String]("txHash").toOption.get), BigInt(c.get[Int]("index").toOption.get)) ->
          TxOut.fromBytes(raw).fold(e => fail(e.toString), identity)
      }
      .toMap

  /** The Byron address root both inputs pay to. */
  private val root: Bytes = Bytes
    .fromHex("533bcb8dad5fc8049f5d43974bdc21d637f5b73d6120237303ca6843")
    .fold(e => fail(e.toString), identity)

  /** A Conway ledger at epoch 196 with the preprod fee parameters and the two outputs, the reserves
    * making up the rest of the supply.
    */
  private val world: NewEpochState[Conway] =
    val params = TestLedger.params(10).copy(minFeeA = 44, minFeeB = 155381, keyDeposit = 2 * ada)
    val nes = Build.funded(Build.nes[Conway](196, params), inputs)
    val reserves = Coin(Supply - nes.es.ls.utxo.utxo.utxo.coin)
    ConwayNewEpochState.reserves.replace(reserves)(nes)

  private val conwayEnv = env.copy(slot = 83038792, epoch = 196)

  /** Conway's LEDGER on the era types ([[ConwayTestKit.ledger]]) on `t`. */
  private def judged(t: ConwayTestKit.Built) = ConwayTestKit.ledger(world, t, conwayEnv)

  /** The refusal of a transaction whose Byron inputs no witness covers: the root is the key hash
    * that has no witness.
    */
  private def missingRoot(t: ConwayTestKit.Built): Unit =
    given cats.Order[Bytes] = cats.Order.fromOrdering
    assertEquals(
      judged(t),
      Left(
        Vector(
          ConwayTestKit.Fails.utxow(
            ConwayUtxowPredFailure.MissingVKeyWitnessesUTXOW(NonEmptySet.one(root))
          )
        )
      )
    )

  test("the fixture is the recorded transaction: two Byron inputs, one vkey witness") {
    given era.EraTxBody.conway.Level[era.TxLevel.Top] = era.EraTxBody.conway.top
    assertEquals(
      era.EraTxBody.conway.id[era.TxLevel.Top](tx.body).hex,
      "0c22edee0ffd7c8f32d2fe4da1f144e9ef78dfb51e1678d5198493a83d6cf8ec"
    )
    assertEquals(era.EraTxBody.conway.inputs[era.TxLevel.Top](tx.body).size, 2)
    assertEquals(tx.wits.vkeys.size, 1)
    assert(tx.wits.bootstrap.isEmpty)
    val roots = inputs.values.map(_.address.kind).toSet
    assertEquals(roots.size, 1)
    roots.head match
      case Address.Kind.Byron(root) =>
        assertEquals(root, this.root)
        assertEquals(
          xyz.kd5ujc.scarab.crypto.Blake2b.hash224.hash(tx.wits.vkeys.head.vkey),
          root
        )
      case other => fail(s"not Byron: $other")
  }

  test("a vkey witness whose key hashes to the Byron address root spends the Byron output") {
    judged(ConwayTestKit.built(tx)).fold(f => fail(s"refused: $f"), _ => ())
  }

  test("no witness for the Byron root is refused, as a missing key hash witness") {
    missingRoot(ConwayTestKit.withVKeys(tx, Vector.empty))
  }

  test("a valid witness of another key does not spend the Byron output") {
    val other = key()
    // the recorded witness set with the key and the signature of another key in their places, so
    // that the transaction keeps its size and its fee
    val w = tx.wits.vkeys.head
    val (vkey, signature) = (w.vkey, w.signature)
    given era.EraTxBody.conway.Level[era.TxLevel.Top] = era.EraTxBody.conway.top
    val (otherKey, otherSignature) =
      other.witness(era.EraTxBody.conway.id[era.TxLevel.Top](tx.body))
    val recorded = tx.wits.raw.value
    def replaced(in: Vector[Byte], from: Bytes, to: Bytes): Vector[Byte] =
      val at = in.indexOfSlice(from.value)
      assert(at >= 0, s"${from.hex} is not in the witness set")
      in.patch(at, to.value, from.size)
    val witnesses = Bytes(replaced(replaced(recorded, vkey, otherKey), signature, otherSignature))
    missingRoot(
      ConwayTestKit.read(
        Block.Transaction(
          tx.body.raw,
          witnesses,
          tx.auxData.map(_.raw),
          tx.isValid == IsPhase2Valid.Phase2Valid
        )
      )
    )
  }
