// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger

import io.circe.parser.parse
import java.nio.file.{Files, Path}
import munit.FunSuite
import scala.jdk.CollectionConverters.*
import xyz.kd5ujc.scarab.codec.{Bytes, Cbor, Node, Value as CborValue}
import xyz.kd5ujc.scarab.crypto.Blake2b
import xyz.kd5ujc.scarab.protocol.Era

/** UTXOW refuses a witness datum that is neither required by a spent Plutus input nor the hash of a
  * datum in an output or reference input: `NotAllowedSupplementalDatums` (`missingRequiredDatums`,
  * `Alonzo/Rules/Utxow.hs`; supplemental hashes in `Alonzo/UTxO.hs` and `Babbage/UTxO.hs`). The
  * base transaction is the actual reference submission of a Plutus V1 spend with its datum in the
  * witness set (`fixtures/reference/spending-datum/conway-pv10.json`, mode `supplied-witness`); the
  * reference's own refusals that carry the failure (`no-witness-spend-*`) are byte-equal in
  * `PlutusFailureReferenceSuite`.
  */
class SupplementalDatumSuite extends FunSuite:
  private val base: PlutusCase =
    parse(Files.readString(Path.of("fixtures/reference/spending-datum/conway-pv10.json")))
      .fold(error => fail(error.message), identity)
      .asArray
      .getOrElse(fail("not an array"))
      .find(_.hcursor.downField("datumCase").get[String]("mode") == Right("supplied-witness"))
      .map(PlutusCase.fromJson)
      .getOrElse(fail("no supplied-witness case"))

  private def datum(n: Int): Bytes = Bytes.fromArray(Array[Byte](n.toByte))
  private def hashOf(d: Bytes): Bytes = Blake2b.hash256.hash(d)

  private val baseTx = base.conwayTx
  private val spent = baseTx.body.spendInputs.toVector.map(in => in -> base.spent(in)).toMap
  private val template =
    EraDecodeRef
      .bodyOutputs(base.parts.body, Era.Conway)
      .fold(e => fail(e.toString), _._3)
      .headOption
      .getOrElse(fail("no output"))

  private def node(v: CborValue): Node = Node(v, Bytes.empty)
  private def decoded(bytes: Bytes): Node = Cbor.decode(bytes).fold(e => fail(e.toString), identity)

  /** The base transaction's parts, as Conway's decoder reads them. */
  private val baseParts = base.parts

  /** `parts` with the base's witness datums and `extra` after them. */
  private def withWitnessDatums(parts: Block.Transaction, extra: Bytes*): Block.Transaction =
    era.EraTxChecks.withWitnesses(
      parts,
      4 -> Some(
        CborValue.Arr(
          (era.EraTxWits.conway
            .datsTxWits(baseTx.wits)
            .datums
            .values
            .toVector
            .map(_.originalBytes) ++ extra).map(decoded)
        )
      )
    )

  /** An output at the base's first output's address, of two ada, with the datum option `datum`
    * (`[0, hash]` or `[1, #6.24(data)]`).
    */
  private def output(datum: CborValue): CborValue =
    CborValue.Map(
      Vector(
        node(CborValue.UInt(0)) -> node(CborValue.ByteString(template.address.raw)),
        node(CborValue.UInt(1)) -> node(CborValue.UInt(2000000)),
        node(CborValue.UInt(2)) -> node(datum)
      )
    )

  private def hashOption(h: Bytes): CborValue =
    CborValue.Arr(Vector(node(CborValue.UInt(0)), node(CborValue.ByteString(h))))

  private def inlineOption(d: Bytes): CborValue =
    CborValue.Arr(
      Vector(node(CborValue.UInt(1)), node(CborValue.Tag(24, node(CborValue.ByteString(d)))))
    )

  /** `parts` with `extra` after the body's outputs. */
  private def withOutput(parts: Block.Transaction, extra: CborValue): Block.Transaction =
    val outputs = era.EraTxChecks.bodyField(parts, 1) match
      case Some(CborValue.Arr(xs)) => xs
      case other                   => fail(s"not outputs: $other")
    era.EraTxChecks.withBody(parts, 1 -> Some(CborValue.Arr(outputs :+ node(extra))))

  /** `missingRequiredDatums` of Conway's UTXOW on `parts` over the base's spent outputs and
    * `referenced`.
    */
  private def check(parts: Block.Transaction, referenced: Map[TxIn, TxOut] = Map.empty) =
    era.EraTxChecks.datums(Era.Conway, era.EraTxChecks.Read.Parts(parts), spent ++ referenced)

  /** The one failure `NotAllowedSupplementalDatums` of `result`, its unallowed and acceptable
    * hashes.
    */
  private def notAllowed(
      result: Vector[era.rules.AlonzoUtxowPredFailure[?]]
  ): (Set[Bytes], Set[Bytes]) = result match
    case Vector(
          era.rules.AlonzoUtxowPredFailure.NotAllowedSupplementalDatums(unallowed, acceptable)
        ) =>
      (unallowed.toSortedSet.toSet, acceptable)
    case other => fail(s"not one NotAllowedSupplementalDatums: $other")

  test("the reference transaction, whose witness datum is the one an input requires, passes") {
    assertEquals(check(baseParts), Vector.empty)
    assertEquals(
      era.EraTxChecks.redeemers(Era.Conway, era.EraTxChecks.Read.Parts(baseParts), spent),
      Vector.empty
    )
  }

  test("a witness datum that no input requires and no output carries is refused") {
    val extra = datum(1)
    assertEquals(
      notAllowed(check(withWitnessDatums(baseParts, extra))),
      (Set(hashOf(extra)), Set.empty[Bytes])
    )
  }

  test("a supplemental datum whose hash an output carries is allowed") {
    val extra = datum(2)
    val parts = withOutput(withWitnessDatums(baseParts, extra), output(hashOption(hashOf(extra))))
    assertEquals(check(parts), Vector.empty)
  }

  test("the payload partitions the supplemental datums into unallowed and acceptable") {
    val (ok, bad) = (datum(3), datum(4))
    val parts = withOutput(withWitnessDatums(baseParts, ok, bad), output(hashOption(hashOf(ok))))
    assertEquals(notAllowed(check(parts)), (Set(hashOf(bad)), Set(hashOf(ok))))
  }

  test("an inline datum does not make its hash allowed") {
    val extra = datum(5)
    val parts = withOutput(withWitnessDatums(baseParts, extra), output(inlineOption(extra)))
    assertEquals(notAllowed(check(parts)), (Set(hashOf(extra)), Set.empty[Bytes]))
  }

  test("reference inputs and the collateral return allow datums from Babbage, not in Alonzo") {
    // Alonzo's body has neither field: its decoder refuses keys 16 and 18 (AlonzoUtxoSuite, "P1:
    // Babbage's own checks do not compile at Alonzo, and its fields do not decode")
    val h = hashOf(datum(6))
    val withDatum = withWitnessDatums(baseParts, datum(6))
    val refIn = TxIn(Bytes(Vector.fill(32)(6.toByte)), 0)
    val ref = template.copy(raw = Bytes.empty, datum = Datum.Hash(h))
    val referencing = era.EraTxChecks.withBody(
      withDatum,
      18 -> Some(
        CborValue.Arr(
          Vector(
            node(
              CborValue.Arr(
                Vector(node(CborValue.ByteString(refIn.id)), node(CborValue.UInt(refIn.index)))
              )
            )
          )
        )
      )
    )
    val returning = era.EraTxChecks.withBody(withDatum, 16 -> Some(output(hashOption(h))))
    // through Conway's rule: the reference input or the collateral return allows the datum
    // (Babbage's: "Babbage's UTXOW allows a datum whose hash a reference input or the collateral
    // return holds")
    assertEquals(check(referencing, Map(refIn -> ref)), Vector.empty)
    assertEquals(check(returning), Vector.empty)
    assertEquals(notAllowed(check(withDatum)), (Set(h), Set.empty[Bytes]))
  }

  // ---- the reference's own refusals

  private final case class Refused(
      label: String,
      era: Era,
      bytes: Bytes,
      inputs: Vector[TxIn],
      datumHashes: Set[Bytes],
      reason: Node
  )

  private def hex(text: String): Bytes = Bytes.fromHex(text).fold(e => fail(e.message), identity)

  /** The `no-witness-spend-*` submissions the reference node 11.1.3 refused
    * (`fixtures/devnet/refused-raw-plutus.jsonl`, `scripts/devnet/erarefusal.py`): a script spent
    * with its datum in the witnesses and without its script. The datum is then neither required
    * (the script is not provided) nor the hash of an output.
    */
  private lazy val refused: Vector[Refused] =
    Files
      .readAllLines(Path.of("fixtures/devnet/refused-raw-plutus.jsonl"))
      .asScala
      .toVector
      .map(line => parse(line).fold(e => fail(e.message), identity).hcursor)
      .filter(_.get[String]("label").exists(_.contains("-no-witness-spend-")))
      .map { json =>
        def text(key: String) = json.get[String](key).fold(e => fail(e.message), identity)
        val raw = hex(text("tx"))
        val (txEra, inputs, datumHashes) = text("era") match
          case "alonzo" =>
            val t = era.alonzo.AlonzoTx
              .fromEnvelope(raw, xyz.kd5ujc.scarab.protocol.StateLayout.Node11_1)
              .fold(e => fail(e.toString), identity)
            (
              Era.Alonzo,
              era.EraTxBody.alonzo
                .inputs[era.TxLevel.Top](t.body)(using era.EraTxBody.alonzo.top)
                .toVector,
              t.wits.datums.datums.keySet
            )
          case "babbage" =>
            val t = era.babbage.BabbageTx
              .fromEnvelope(raw, xyz.kd5ujc.scarab.protocol.StateLayout.Node11_1)
              .fold(e => fail(e.toString), identity)
            (
              Era.Babbage,
              era.EraTxBody.babbage
                .inputs[era.TxLevel.Top](t.body)(using era.EraTxBody.babbage.top)
                .toVector,
              t.wits.datums.datums.keySet
            )
          case _ =>
            val t = era.conway.ConwayTx
              .fromEnvelope(raw, xyz.kd5ujc.scarab.protocol.StateLayout.Node11_1)
              .fold(e => fail(e.toString), identity)
            (
              Era.Conway,
              era.EraTxBody.conway
                .inputs[era.TxLevel.Top](t.body)(using era.EraTxBody.conway.top)
                .toVector,
              t.wits.datums.datums.keySet
            )
        Refused(
          text("label"),
          txEra,
          raw,
          inputs,
          datumHashes,
          Cbor.decode(hex(text("reason"))).fold(e => fail(s"$e"), identity)
        )
      }

  private def arr(n: Node): Vector[Node] = n.value match
    case CborValue.Arr(xs) => xs
    case _                 => Vector.empty

  private def hashSet(n: Node): Option[Set[Bytes]] = n.value match
    case CborValue.Tag(_, inner) => hashSet(inner)
    case CborValue.Arr(xs) =>
      xs.foldLeft(Option(Set.empty[Bytes])) { (acc, x) =>
        (acc, x.value) match
          case (Some(set), CborValue.ByteString(b)) => Some(set + b)
          case _                                    => None
      }
    case _ => None

  /** The payload of the reference's `NotAllowedSupplementalDatums`: constructor 3 of Alonzo's
    * predicate failures (inside Babbage's wrapper), 12 of Conway's.
    */
  private def recordedPayload(r: Refused): (Set[Bytes], Set[Bytes]) =
    val tag = if r.era == Era.Conway then 12 else 3
    def search(n: Node): Vector[(Set[Bytes], Set[Bytes])] =
      val here = arr(n) match
        case Vector(t, unallowed, acceptable) if t.value == CborValue.UInt(tag) =>
          for u <- hashSet(unallowed); a <- hashSet(acceptable) yield (u, a)
        case _ => None
      here.toVector ++ arr(n).flatMap(search)
    search(r.reason) match
      case Vector(one) => one
      case other => fail(s"${r.label}: ${other.size} supplemental-datum failures in the reason")

  private val recordedScript =
    Blake2b.hash224.hash(Bytes(Vector(1.toByte) ++ hex("46010000222499").value))

  test("the reference refused six transactions with a supplemental datum, two per era") {
    assertEquals(refused.size, 6)
    assertEquals(
      refused.groupBy(_.era).view.mapValues(_.size).toMap,
      Map(Era.Alonzo -> 2, Era.Babbage -> 2, Era.Conway -> 2)
    )
  }

  refused.foreach { r =>
    val pv = r.era match
      case Era.Alonzo  => 5
      case Era.Babbage => 7
      case _           => 9
    test(s"${r.label}: the datum rules produce the reference's payload at protocol $pv") {
      val datums = r.datumHashes
      assertEquals(datums.size, 1)
      // The setup output at index 0 is locked by the script and carries the datum hash; the
      // script itself is not among the witnesses.
      val spent = r.inputs.map { in =>
        val (header, hash) =
          if in.index == 0 then (0x70, recordedScript.value) else (0x60, Vector.fill(28)(1.toByte))
        val address =
          Address.decode(Bytes(header.toByte +: hash)).fold(e => fail(e.toString), identity)
        TxOut(address, Value.coin(10000000)).copy(
          datum = if in.index == 0 then Datum.Hash(datums.head) else Datum.NoDatum
        )
      }
      val expected = recordedPayload(r)
      assertEquals(expected, (datums, Set.empty[Bytes]))
      // the era's UTXOW on the submission its decoder reads
      assertEquals(
        notAllowed(
          era.EraTxChecks.datums(
            r.era,
            era.EraTxChecks.Read.Envelope(r.bytes),
            r.inputs.zip(spent).toMap
          )
        ),
        expected
      )
    }
  }

  test("the datum hash of a key-locked spent input is supplemental, not required") {
    val extra = datum(7)
    val keyOut = TestLedger
      .out(TestLedger.key().address(), 5000000)
      .copy(datum = Datum.Hash(hashOf(extra)))
    // the base's first input alone, spending a key-locked output with the datum's hash, and the
    // datum as the only witness datum
    val first = baseTx.body.spendInputs.headOption.getOrElse(fail("no input"))
    val parts = era.EraTxChecks.withWitnesses(
      era.EraTxChecks.withBody(
        baseParts,
        0 -> Some(
          CborValue.Arr(
            Vector(
              node(
                CborValue.Arr(
                  Vector(node(CborValue.ByteString(first.id)), node(CborValue.UInt(first.index)))
                )
              )
            )
          )
        )
      ),
      4 -> Some(CborValue.Arr(Vector(decoded(extra))))
    )
    assertEquals(
      notAllowed(
        era.EraTxChecks.datums(Era.Conway, era.EraTxChecks.Read.Parts(parts), Map(first -> keyOut))
      ),
      (Set(hashOf(extra)), Set.empty[Bytes])
    )
  }

  test(
    "Babbage's UTXOW allows a datum whose hash a reference input or the collateral return holds"
  ) {
    // a key-locked input, the datum a witness datum: allowed where a reference input's output or the
    // collateral return carries its hash, refused otherwise
    val extra = datum(8)
    val h = hashOf(extra)
    val (in, refIn) = (TestLedger.txIn(1), TestLedger.txIn(2))
    val keyOut = TestLedger.out(TestLedger.key().address(), 5000000)
    val ref = keyOut.copy(datum = Datum.Hash(h))
    val body = era.babbage.BabbageTestKit.flatBody(Vector(in), Vector.empty, 0)
    def babbage(b: TestLedger.Body, outputs: Map[TxIn, TxOut]) =
      era.EraTxChecks.datums(
        Era.Babbage,
        era.EraTxChecks.Read.Parts(
          Block.Transaction(
            era.babbage.BabbageTestKit.body(b),
            era.babbage.BabbageTestKit.witnessSet(Vector.empty, datums = Vector(extra)),
            None,
            isValid = true
          )
        ),
        outputs
      )
    assertEquals(
      babbage(body.copy(referenceInputs = Vector(refIn)), Map(in -> keyOut, refIn -> ref)),
      Vector.empty
    )
    assertEquals(babbage(body.copy(collateralReturn = Some(ref)), Map(in -> keyOut)), Vector.empty)
    assertEquals(notAllowed(babbage(body, Map(in -> keyOut))), (Set(h), Set.empty[Bytes]))
  }
