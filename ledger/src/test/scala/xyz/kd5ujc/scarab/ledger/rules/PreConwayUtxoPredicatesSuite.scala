// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.rules

import cats.data.{Chain, NonEmptyList, NonEmptySet}
import munit.FunSuite
import io.circe.parser.parse
import java.nio.file.{Files, Path}
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.ledger.*
import xyz.kd5ujc.scarab.ledger.byron.{ByronAddress, ByronCbor}
import xyz.kd5ujc.scarab.ledger.state.*
import xyz.kd5ujc.scarab.ledger.era.{
  AdaValue,
  EraUtxoRun,
  MultiAssetValue,
  PParams,
  StoredTxOut,
  TxOut as EraTxOut
}
import xyz.kd5ujc.scarab.ledger.era.conway.{ConwayPParams, ConwayTestKit, ConwayUTxO}
import xyz.kd5ujc.scarab.ledger.era.rules.{
  AllegraUtxoPredFailure,
  AlonzoUtxoPredFailure,
  AlonzoUtxosPredFailure,
  AlonzoUtxowPredFailure,
  BabbageUtxo,
  BabbageUtxoPredFailure,
  BabbageUtxowPredFailure,
  ConwayUtxoPredFailure,
  ShelleyLedgerPredFailure as L,
  ShelleyUtxoPredFailure,
  ShelleyUtxowPredFailure,
  TagMismatchDescription,
  UtxoPredFailure
}
import xyz.kd5ujc.scarab.protocol.{Era, ReferenceBuild}
import xyz.kd5ujc.scarab.plutus.ExUnits

/** Alonzo/Rules/Utxo.hs:551-571 and Babbage/Rules/Utxo.hs:392-412 at f649f975: bootstrap
  * attributes, output networks and collateral count are phase-1 predicates, independent of
  * redeemers and the phase-2 validity flag. These tests put each transaction, signed, to its era's
  * LEDGER as the pool judges it, from Shelley to Babbage, and run Conway's UTXO predicates on the
  * era types (`babbageUtxoValidation`); a transaction flagged invalid with no script to fail is
  * also refused by UTXOS after them.
  */
class PreConwayUtxoPredicatesSuite extends FunSuite:
  private val alice = TestLedger.key()
  private val funds = BigInt(10000000)
  private val fee = BigInt(200)
  private val input = TestLedger.txIn(0)
  private val collateral = Vector.tabulate(4)(n => TestLedger.txIn(n + 1))
  private val utxo = Utxo.fromMap(
    (input +: collateral).map(_ -> TestLedger.out(alice.address(), funds)).toMap
  )

  private def bootstrap(size: Int, magic: Option[Long], derivation: Boolean = false): Address =
    val payload = Bytes(Vector.fill(size)(2.toByte))
    val attribute = if derivation then ByronCbor.bytes(payload) else payload
    // the reference reads the attributes in strictly ascending key order
    val fields = (
      Vector((if derivation then 1 else 5) -> ByronCbor.bytes(attribute)) ++
        magic.toVector.map(m => 2 -> ByronCbor.bytes(ByronCbor.uint(m)))
    ).sortBy(_._1).map((key, value) => ByronCbor.uint(key) ++ value)
    val attributes = ByronCbor.of(0xa0 + fields.size) ++ fields.foldLeft(Bytes.empty)(_ ++ _)
    val key = Bytes(Vector.fill(64)(1.toByte))
    val body = ByronCbor.concat(
      ByronCbor.of(0x83),
      ByronCbor.bytes(ByronAddress.rootOf(ByronAddress.VerKey, key, attributes)),
      attributes,
      ByronCbor.uint(ByronAddress.VerKey)
    )
    val raw = ByronCbor.concat(
      ByronCbor.of(0x82, 0xd8, 0x18),
      ByronCbor.bytes(body),
      ByronCbor.uint(ByronCbor.crc32(body))
    )
    Address.decode(raw).fold(e => fail(e.toString), identity)

  private def transaction(
      outputs: Vector[TxOut],
      coll: Vector[TxIn] = Vector.empty,
      returned: Option[TxOut] = None,
      isValid: Boolean = true
  ): TestLedger.BuiltTx =
    // with a time to live, which Shelley's body requires
    TestLedger.tx(
      TestLedger.body(
        "pre-conway-utxo",
        Vector(input),
        outputs,
        fee,
        ttl = Some(TestLedger.env.slot + 1000),
        collateral = coll,
        collateralReturn = returned
      ),
      Vector(alice),
      isValid = isValid
    )

  /** Conway's UTXO predicates on the era types (`babbageUtxoValidation`) on `tx`, the UTxO set
    * `held`, with the parameters `pp`, under `ctx`: its failures in its order, or none.
    */
  private def conwayUtxo(
      tx: ConwayTestKit.Built,
      pp: ProtocolParams,
      held: Map[TxIn, TxOut],
      ctx: TxEnv
  ): Option[List[ConwayUtxoPredFailure[Conway]]] =
    val params = PParams[Conway](ConwayPParams.fromStored(pp).fold(e => fail(e.toString), identity))
    val cert = Empty.ledgerState[Conway](pp).cert
    Test
      .failures(
        BabbageUtxo.babbageUtxoValidation[Conway](
          xyz.kd5ujc.scarab.ledger.era.rules.UtxoEnv(ctx.slot, params, cert),
          ConwayUTxO.fromStored(held).fold(e => fail(e.toString), identity),
          tx.typed,
          ConwayTestKit.contextOf(ctx)
        )
      )
      .map(_.toChain.toList)

  // ---- the eras before Conway, through their LEDGER as the pool judges a submitted transaction

  /** What a case expects of an era: its failures at its own types, written out apart from the
    * rules, and their lift into its LEDGER's.
    */
  private trait Fam[E <: EraTag]:
    def name: String
    def major: Int
    def ledger(u: UtxoPredFailure[E]): L[E]

    /** The attributes' failure of `outs` under `build`: from Allegra under 11.1 `OutputTooBigUTxO`
      * (Alonzo's with sizes 0 and 0, `Allegra/Rules/Utxo.hs:374-387`, `Alonzo/Rules/Utxo.hs:749`,
      * cardano-ledger f649f975), Shelley's own otherwise.
      */
    def attrs(build: ReferenceBuild, outs: NonEmptyList[EraTxOut[E]]): UtxoPredFailure[E]
    def wrongNetwork(n: Network, addresses: NonEmptySet[Address]): UtxoPredFailure[E]

  private trait EarlyFam[E <: EraTag] extends Fam[E]:
    def notConserved(consumed: BigInt, produced: BigInt): UtxoPredFailure[E]
    def tooSmall(outs: NonEmptyList[EraTxOut[E]]): UtxoPredFailure[E]

  private trait AlonzoFam[E <: EraTag] extends Fam[E]:
    def tooBig(outs: NonEmptyList[(Int, Int, EraTxOut[E])]): UtxoPredFailure[E]
    def tooManyCollateral(count: Long, max: Long): UtxoPredFailure[E]
    def exUnitsTooBig(units: ExUnits, max: ExUnits): UtxoPredFailure[E]

    /** UTXOS's refusal of a transaction flagged invalid whose scripts, none, pass. */
    def passedUnexpectedly: L[E]

    /** The era's `updateUTxOState` of `tx` from `state`, the certificate state empty. */
    def updated(
        pp: era.PParams[E],
        tx: era.Tx[era.TxLevel.Top, E],
        state: UTxOState[E]
    ): UTxOState[E]

  private type UpdateIn[E <: EraTag] =
    [A] =>> RuleT[Nothing, era.rules.UtxoStateDefect, Chain[era.rules.AlonzoUtxoEvent[E]], A]

  /** `program`, a change of the UTxO state told nothing outside, run to its end. */
  private def ran[E <: EraTag](program: UpdateIn[E][UTxOState[E]]): UTxOState[E] =
    Judgment.judge(program, RuleT.Policy.Accumulate)(TestLedger.globals, Chain.empty) match
      case Right(Right((_, next))) => next
      case other                   => fail(s"the change of the state: $other")

  private def tellIn[E <: EraTag]: cats.mtl.Tell[UpdateIn[E], Chain[era.rules.AlonzoUtxoEvent[E]]] =
    import RuleT.given
    new cats.mtl.Tell[UpdateIn[E], Chain[era.rules.AlonzoUtxoEvent[E]]]:
      val functor: cats.Functor[UpdateIn[E]] = summon[cats.Monad[UpdateIn[E]]]
      def tell(l: Chain[era.rules.AlonzoUtxoEvent[E]]): UpdateIn[E][Unit] =
        summon[cats.mtl.Stateful[UpdateIn[E], Chain[era.rules.AlonzoUtxoEvent[E]]]].modify(_ ++ l)

  private given addressOrder: cats.Order[Address] = cats.Order.by(_.raw.hex)

  private def w16(n: Long): Unsigned[Unsigned.Width.W16] =
    Unsigned.from[Unsigned.Width.W16](BigInt(n)).getOrElse(fail(s"$n is no Word16"))

  private def addresses(as: Address*): NonEmptySet[Address] = NonEmptySet.of(as.head, as.tail*)

  private val shelleyFam: EarlyFam[Shelley] = new EarlyFam[Shelley]:
    val name = "Shelley"
    val major = 2
    def ledger(u: UtxoPredFailure[Shelley]) =
      L.UtxowFailure[Shelley](ShelleyUtxowPredFailure.UtxoFailure(u))
    def attrs(build: ReferenceBuild, outs: NonEmptyList[EraTxOut[Shelley]]) =
      ShelleyUtxoPredFailure.OutputBootAddrAttrsTooBig(outs)
    def wrongNetwork(n: Network, as: NonEmptySet[Address]) =
      ShelleyUtxoPredFailure.WrongNetwork(n, as)
    def notConserved(c: BigInt, p: BigInt) =
      ShelleyUtxoPredFailure.ValueNotConservedUTxO(era.Mismatch(AdaValue(c), AdaValue(p)))
    def tooSmall(outs: NonEmptyList[EraTxOut[Shelley]]) =
      ShelleyUtxoPredFailure.OutputTooSmallUTxO(outs)

  private val allegraFam: EarlyFam[Allegra] = new EarlyFam[Allegra]:
    val name = "Allegra"
    val major = 3
    def ledger(u: UtxoPredFailure[Allegra]) =
      L.UtxowFailure[Allegra](ShelleyUtxowPredFailure.UtxoFailure(u))
    def attrs(build: ReferenceBuild, outs: NonEmptyList[EraTxOut[Allegra]]) = build match
      case ReferenceBuild.Release11_1 => AllegraUtxoPredFailure.OutputTooBigUTxO(outs)
      case ReferenceBuild.Release11_2 | ReferenceBuild.Leios | ReferenceBuild.Release12_0 =>
        AllegraUtxoPredFailure.OutputBootAddrAttrsTooBig(outs)
    def wrongNetwork(n: Network, as: NonEmptySet[Address]) =
      AllegraUtxoPredFailure.WrongNetwork(n, as)
    def notConserved(c: BigInt, p: BigInt) =
      AllegraUtxoPredFailure.ValueNotConservedUTxO(era.Mismatch(AdaValue(c), AdaValue(p)))
    def tooSmall(outs: NonEmptyList[EraTxOut[Allegra]]) =
      AllegraUtxoPredFailure.OutputTooSmallUTxO(outs)

  private val maryFam: EarlyFam[Mary] = new EarlyFam[Mary]:
    val name = "Mary"
    val major = 4
    def ledger(u: UtxoPredFailure[Mary]) =
      L.UtxowFailure[Mary](ShelleyUtxowPredFailure.UtxoFailure(u))
    def attrs(build: ReferenceBuild, outs: NonEmptyList[EraTxOut[Mary]]) = build match
      case ReferenceBuild.Release11_1 => AllegraUtxoPredFailure.OutputTooBigUTxO(outs)
      case ReferenceBuild.Release11_2 | ReferenceBuild.Leios | ReferenceBuild.Release12_0 =>
        AllegraUtxoPredFailure.OutputBootAddrAttrsTooBig(outs)
    def wrongNetwork(n: Network, as: NonEmptySet[Address]) =
      AllegraUtxoPredFailure.WrongNetwork(n, as)
    def notConserved(c: BigInt, p: BigInt) =
      AllegraUtxoPredFailure.ValueNotConservedUTxO(
        era.Mismatch(MultiAssetValue.ofAda(c), MultiAssetValue.ofAda(p))
      )
    def tooSmall(outs: NonEmptyList[EraTxOut[Mary]]) =
      AllegraUtxoPredFailure.OutputTooSmallUTxO(outs)

  private def mismatch[E <: EraTag] =
    AlonzoUtxosPredFailure.ValidationTagMismatch[E](
      era.IsPhase2Valid.Phase2Invalid,
      TagMismatchDescription.PassedUnexpectedly
    )

  private val alonzoFam: AlonzoFam[Alonzo] = new AlonzoFam[Alonzo]:
    val name = "Alonzo"
    val major = 5
    def ledger(u: UtxoPredFailure[Alonzo]) =
      L.UtxowFailure[Alonzo](
        AlonzoUtxowPredFailure.ShelleyInAlonzoUtxowPredFailure(
          ShelleyUtxowPredFailure.UtxoFailure(u)
        )
      )
    def attrs(build: ReferenceBuild, outs: NonEmptyList[EraTxOut[Alonzo]]) = build match
      case ReferenceBuild.Release11_1 => AlonzoUtxoPredFailure.OutputTooBigUTxO(outs.map((0, 0, _)))
      case ReferenceBuild.Release11_2 | ReferenceBuild.Leios | ReferenceBuild.Release12_0 =>
        AlonzoUtxoPredFailure.OutputBootAddrAttrsTooBig(outs)
    def wrongNetwork(n: Network, as: NonEmptySet[Address]) =
      AlonzoUtxoPredFailure.WrongNetwork(n, as)
    def tooBig(outs: NonEmptyList[(Int, Int, EraTxOut[Alonzo])]) =
      AlonzoUtxoPredFailure.OutputTooBigUTxO(outs)
    def tooManyCollateral(count: Long, max: Long) =
      AlonzoUtxoPredFailure.TooManyCollateralInputs(
        era.Mismatch(w16(count), w16(max))
      )
    def exUnitsTooBig(units: ExUnits, max: ExUnits) =
      AlonzoUtxoPredFailure.ExUnitsTooBigUTxO(era.Mismatch(units, max))
    def passedUnexpectedly = ledger(AlonzoUtxoPredFailure.UtxosFailure(mismatch[Alonzo]))
    def updated(
        pp: era.PParams[Alonzo],
        tx: era.Tx[era.TxLevel.Top, Alonzo],
        state: UTxOState[Alonzo]
    ) =
      import RuleT.given
      given cats.mtl.Tell[UpdateIn[Alonzo], Chain[era.rules.AlonzoUtxoEvent[Alonzo]]] =
        tellIn[Alonzo]
      ran(
        era.rules.AlonzoUtxo
          .updateUTxOState[UpdateIn[Alonzo], Alonzo](pp, Empty.certState[Alonzo], tx, state)
      )

  private val babbageFam: AlonzoFam[Babbage] = new AlonzoFam[Babbage]:
    val name = "Babbage"
    val major = 7
    private def in(a: AlonzoUtxoPredFailure[Babbage]): UtxoPredFailure[Babbage] =
      BabbageUtxoPredFailure.AlonzoInBabbageUtxoPredFailure(a)
    def ledger(u: UtxoPredFailure[Babbage]) =
      L.UtxowFailure[Babbage](BabbageUtxowPredFailure.UtxoFailure(u))
    def attrs(build: ReferenceBuild, outs: NonEmptyList[EraTxOut[Babbage]]) = in(build match
      case ReferenceBuild.Release11_1 => AlonzoUtxoPredFailure.OutputTooBigUTxO(outs.map((0, 0, _)))
      case ReferenceBuild.Release11_2 | ReferenceBuild.Leios | ReferenceBuild.Release12_0 =>
        AlonzoUtxoPredFailure.OutputBootAddrAttrsTooBig(outs))
    def wrongNetwork(n: Network, as: NonEmptySet[Address]) =
      in(AlonzoUtxoPredFailure.WrongNetwork(n, as))
    def tooBig(outs: NonEmptyList[(Int, Int, EraTxOut[Babbage])]) =
      in(AlonzoUtxoPredFailure.OutputTooBigUTxO(outs))
    def tooManyCollateral(count: Long, max: Long) =
      in(
        AlonzoUtxoPredFailure.TooManyCollateralInputs(
          era.Mismatch(w16(count), w16(max))
        )
      )
    def exUnitsTooBig(units: ExUnits, max: ExUnits) =
      in(AlonzoUtxoPredFailure.ExUnitsTooBigUTxO(era.Mismatch(units, max)))
    def passedUnexpectedly = ledger(in(AlonzoUtxoPredFailure.UtxosFailure(mismatch[Babbage])))
    def updated(
        pp: era.PParams[Babbage],
        tx: era.Tx[era.TxLevel.Top, Babbage],
        state: UTxOState[Babbage]
    ) =
      import RuleT.given
      given cats.mtl.Tell[UpdateIn[Babbage], Chain[era.rules.AlonzoUtxoEvent[Babbage]]] =
        tellIn[Babbage]
      ran(
        BabbageUtxo
          .updateUTxOState[UpdateIn[Babbage], Babbage](pp, Empty.certState[Babbage], tx, state)
      )

  /** The era's LEDGER on `tx` signed by alice, as the pool judges it ([[era.PreConwayPool]]), from
    * a ledger holding [[utxo]], under the parameters of `pp` with no fee to pay (the cases' fee is
    * not their bytes'), on `network` and under `build`: its failures, or none; and the transaction
    * the era's decoder read.
    */
  private def judge[E <: EraTag](
      tx: TestLedger.BuiltTx,
      pp: ProtocolParams,
      network: Int = 0,
      build: ReferenceBuild = ReferenceBuild.Release11_1
  )(using
      o: era.PreConwayPool.Of[E],
      sbe: ShelleyBasedEra[E]
  ): (Vector[L[E]], era.Tx[era.TxLevel.Top, E]) =
    val free = pp.copy(minFeeA = 0, minFeeB = 0)
    val parts = era.PreConwayPool.partsOf[E](tx, Vector(alice))
    val decoded = o.decode(parts).fold(e => fail(s"$e"), identity)
    val verdict = era.PreConwayPool.judge[E](
      Build.funded(Build.nes[E](5, free), utxo.toMap),
      free,
      parts,
      TestLedger.env.copy(network = network, referenceBuild = build)
    )
    (verdict.fold(identity, _ => Vector.empty), decoded)

  /** The outputs of the body the era's decoder read, in their order. */
  private def outs[E <: EraTag](tx: era.Tx[era.TxLevel.Top, E])(using
      t: era.EraTx[E]
  ): Vector[EraTxOut[E]] =
    t.bodyOf.outputs[era.TxLevel.Top](t.body[era.TxLevel.Top](tx)(using t.bodyOf.top))(using
      t.bodyOf.top
    )

  private def nel[A](as: Vector[A]): NonEmptyList[A] =
    NonEmptyList.fromList(as.toList).getOrElse(fail("none"))

  private def cases[E <: EraTag](f: AlonzoFam[E])(using
      era.PreConwayPool.Of[E],
      ShelleyBasedEra[E],
      era.EraTx[E]
  ): Unit =
    val name = f.name
    val major = f.major
    val pp = TestLedger.params(major)
    // UTXO's predicates' failures; where none fails, a transaction flagged invalid whose scripts,
    // none, pass is refused by UTXOS
    def flag(valid: Boolean, failures: Vector[L[E]] = Vector.empty): Vector[L[E]] =
      if failures.nonEmpty || valid then failures else Vector(f.passedUnexpectedly)
    def paying(address: Address, isValid: Boolean) =
      transaction(Vector(TestLedger.out(address, funds - fee)), isValid = isValid)

    // Babbage's UTXO runs `validateTooManyCollateralInputs` (`Babbage/Rules/Utxo.hs:412`), Alonzo's
    // does in 12.0 (`Alonzo/Rules/Utxo.hs:575`, cardano-ledger 89d02d31; `Alonzo/Imp/UtxoSpec.hs:
    // 79-96`) and not before it (`Alonzo/Rules/Utxo.hs:570-572`, cardano-ledger f649f975)
    test(s"$name: collateral count is checked from Babbage, without redeemers, either flag") {
      for valid <- Vector(true, false) do
        val tx = transaction(
          Vector(TestLedger.out(alice.address(), funds - fee)),
          collateral,
          isValid = valid
        )
        assert(tx.witnesses.redeemers.isEmpty)
        val counted =
          if major >= 7 then Vector(f.ledger(f.tooManyCollateral(4, 3))) else Vector.empty
        assertEquals(judge[E](tx, pp)._1, flag(valid, counted))
        assertEquals(judge[E](tx, pp, build = ReferenceBuild.Leios)._1, flag(valid, counted))
        val node12 = ReferenceBuild.Release12_0
        assertEquals(
          judge[E](tx, pp, build = node12)._1,
          flag(valid, Vector(f.ledger(f.tooManyCollateral(4, 3))))
        )
        val three = tx.copy(body = tx.body.copy(collateral = collateral.take(3)))
        assertEquals(judge[E](three, pp)._1, flag(valid))
        assertEquals(judge[E](three, pp, build = node12)._1, flag(valid))
    }

    test(s"$name: crafted: 12.0 counts the collateral after it checks the units") {
      // a crafted case, not a reference recording: `validateExUnitsTooBigUTxO`, then
      // `validateTooManyCollateralInputs` (`Alonzo/Rules/Utxo.hs:572-575`, cardano-ledger
      // 89d02d31), on one transaction that fails both
      val units = pp.maxTxExUnits.copy(mem = pp.maxTxExUnits.mem + 1)
      val base = transaction(
        Vector(TestLedger.out(alice.address(), funds - fee)),
        collateral,
        isValid = true
      )
      val tx = base.copy(witnesses =
        base.witnesses.copy(redeemers = Vector(Redeemer(0, 0, Bytes(Vector(0x01.toByte)), units)))
      )
      val both = Vector(
        f.ledger(f.exUnitsTooBig(units, pp.maxTxExUnits)),
        f.ledger(f.tooManyCollateral(4, 3))
      )
      val judged = judge[E](tx, pp, build = ReferenceBuild.Release12_0)._1
      assertEquals(judged.filter(both.contains), both, judged.mkString("\n"))
    }

    test(s"$name: bootstrap attribute payloads allow 64 bytes and refuse 65") {
      for valid <- Vector(true, false); derivation <- Vector(false, true) do
        assertEquals(
          judge[E](paying(bootstrap(64, Some(42), derivation), valid), pp)._1,
          flag(valid)
        )
        val tx = paying(bootstrap(65, Some(42), derivation), valid)
        val original = tx.body.raw
        val (failures, read) = judge[E](tx, pp)
        assertEquals(
          failures,
          flag(valid, Vector(f.ledger(f.attrs(ReferenceBuild.Release11_1, nel(outs(read))))))
        )
        assertEquals(tx.body.raw, original)
    }

    test(s"$name: bootstrap network is mainnet without magic and testnet with any magic") {
      for valid <- Vector(true, false) do
        for magic <- Vector(1L, 42L) do
          val tx = paying(bootstrap(0, Some(magic)), valid)
          assertEquals(judge[E](tx, pp)._1, flag(valid))
          assertEquals(
            judge[E](tx, pp, network = 1)._1,
            flag(
              valid,
              Vector(
                f.ledger(f.wrongNetwork(Network.Mainnet, addresses(tx.body.outputs.head.address)))
              )
            )
          )
        val tx = paying(bootstrap(0, None), valid)
        assertEquals(judge[E](tx, pp, network = 1)._1, flag(valid))
        assertEquals(
          judge[E](tx, pp)._1,
          flag(
            valid,
            Vector(
              f.ledger(f.wrongNetwork(Network.Testnet, addresses(tx.body.outputs.head.address)))
            )
          )
        )
    }

    // the reference reports a rule's failures in reverse of the order it recorded them, a
    // sub-rule's block reversed again at each level (`Extended.hs:708,720-722`, cardano-ledger
    // f649f975; `Judgment.flatten`): UTXO's, two levels below LEDGER, last recorded first
    test(s"$name: bootstrap attributes precede the combined output-network failure") {
      val big = TestLedger.out(bootstrap(65, None), funds / 2)
      val wrong = TestLedger.out(alice.address(1), funds / 2 - fee)
      val (failures, read) = judge[E](transaction(Vector(big, wrong)), pp)
      assertEquals(
        failures,
        Vector(
          f.ledger(f.wrongNetwork(Network.Testnet, addresses(big.address, wrong.address))),
          f.ledger(f.attrs(ReferenceBuild.Release11_1, NonEmptyList.one(outs(read).head)))
        )
      )
      val byron = big.copy(address = bootstrap(64, None))
      assertEquals(
        judge[E](transaction(Vector(byron, wrong)), pp)._1,
        Vector(f.ledger(f.wrongNetwork(Network.Testnet, addresses(byron.address, wrong.address))))
      )
    }

    // the value sizes and the bootstrap attributes are two tests (`Alonzo/Rules/Utxo.hs:548-551`,
    // `Babbage/Rules/Utxo.hs:389-392`, cardano-ledger f649f975), so two `OutputTooBigUTxO`
    // failures: the first with the sizes and the last output first, the second with sizes 0 and 0
    // and the outputs in their order
    test(s"$name: bootstrap attributes are a second OutputTooBigUTxO after the value sizes") {
      val big = TestLedger.out(bootstrap(65, Some(42)), funds / 2)
      val other = TestLedger.out(bootstrap(66, Some(42)), funds / 2 - fee)
      val (failures, read) = judge[E](transaction(Vector(big, other)), pp.copy(maxValueSize = 1))
      val Vector(b, o) = outs(read): @unchecked
      def size(out: TxOut) = out.value.serializedSize
      assertEquals(
        failures,
        Vector(
          f.ledger(f.attrs(ReferenceBuild.Release11_1, NonEmptyList.of(b, o))),
          f.ledger(f.tooBig(NonEmptyList.of((size(other), 1, o), (size(big), 1, b))))
        )
      )
    }

  private def semantic[E <: EraTag](f: AlonzoFam[E])(using
      o: era.PreConwayPool.Of[E],
      sbe: ShelleyBasedEra[E],
      t: era.EraTx[E],
      b: era.AlonzoEraTxBody[E],
      stake: InstantStake[E] =:= ShelleyInstantStake,
      gov: EmptyGov[E]
  ): Unit =
    test(s"${f.name}: semantic collateral inputs count and pay once, preserving original bytes") {
      val major = f.major
      val pp = TestLedger.params(major)
      val rows =
        parse(Files.readString(Path.of("fixtures/reference/pre-conway-utxo/predicates.json")))
          .fold(e => fail(e.message), identity)
          .asArray
          .getOrElse(fail("reference array"))
      val row = rows
        .find(_.hcursor.get[String]("name").contains(s"$major-semantic-duplicate-collateral"))
        .getOrElse(fail("semantic collateral fixture"))
      def read[A: io.circe.Decoder](field: String): A =
        row.hcursor.get[A](field).fold(e => fail(e.message), identity)
      val raw = Bytes.fromHex(read[String]("body")).fold(e => fail(e.toString), identity)
      // flagged invalid, with a redeemer of no script, which only the collateral's checks read
      val tx = o
        .decode(
          Block.Transaction(
            raw,
            era.babbage.BabbageTestKit.witnessSet(
              Vector.empty,
              redeemers = Vector(Redeemer(0, 0, Bytes(Vector(0x01.toByte)), ExUnits.zero))
            ),
            None,
            isValid = false
          )
        )
        .fold(e => fail(s"$e"), identity)
      val body = t.body[era.TxLevel.Top](tx)(using t.bodyOf.top)
      // the four encodings of one input are one element once decoded, as in the reference's Set
      val held = b.collateralInputs(body)
      assertEquals(held.size, read[Int]("collateralCount"))
      val outputs = EraDecodeRef
        .bodyOutputs(raw, if major == 5 then Era.Alonzo else Era.Babbage)
        .fold(e => fail(e.toString), _._3)
      val out = outputs.head.copy(address = alice.baseAddress(alice))
      val inputs = Utxo.fromMap(held.toVector.map(_ -> out).toMap)
      val empty = Empty.ledgerState[E](pp).utxo
      val staked = ShelleyInstantStakeOps
        .update(stake(empty.instantStake), Vector(out), Vector.empty)
        .fold(e => fail(e.toString), identity)
      val initial = empty.copy[E](utxo = UtxoTables(inputs), instantStake = stake.flip(staked))
      val next = f.updated(o.params(pp).fold(e => fail(s"$e"), identity), tx, initial)
      // the collateral is spent once and paid once as the fees
      assertEquals(next.utxo.utxo.size, 0)
      assertEquals(next.fees.value, read[BigInt]("collateralCoin"))
      assertEquals(stake(next.instantStake), stake(empty.instantStake))
      // the era's decoder kept the four encodings as they arrived: the body it read hashes to the
      // original bytes' hash
      assertEquals(
        t.bodyOf.id[era.TxLevel.Top](body)(using t.bodyOf.top),
        xyz.kd5ujc.scarab.crypto.Blake2b.hash256.hash(raw)
      )
    }

  /** Babbage's collateral return, as its decoder read it, if the body has one. */
  private def collateralReturn(tx: era.Tx[era.TxLevel.Top, Babbage]): Option[EraTxOut[Babbage]] =
    val t = era.EraTx.babbage
    era.EraTxBody.babbage.collateralReturn(t.body[era.TxLevel.Top](tx)(using t.bodyOf.top))

  /** Babbage's collateral return, as its decoder read it. */
  private def collateralReturnOf(
      tx: era.Tx[era.TxLevel.Top, Babbage]
  ): NonEmptyList[EraTxOut[Babbage]] =
    val t = era.EraTx.babbage
    NonEmptyList
      .fromList(
        era.EraTxBody.babbage
          .collateralReturn(t.body[era.TxLevel.Top](tx)(using t.bodyOf.top))
          .toList
      )
      .getOrElse(fail("no collateral return"))

  // UTXO's predicates fail, so UTXOS does not judge the flag
  test("Babbage: collateral return participates in bootstrap attribute and network checks") {
    val pp = TestLedger.params(7)
    val ordinary = Vector(TestLedger.out(alice.address(), funds - fee))
    for valid <- Vector(true, false) do
      val big = TestLedger.out(bootstrap(65, Some(42)), funds)
      val (failures, read) =
        judge[Babbage](transaction(ordinary, returned = Some(big), isValid = valid), pp)
      assertEquals(
        failures,
        Vector(
          babbageFam.ledger(babbageFam.attrs(ReferenceBuild.Release11_1, collateralReturnOf(read)))
        )
      )
      val wrong = TestLedger.out(bootstrap(64, None), funds)
      assertEquals(
        judge[Babbage](transaction(ordinary, returned = Some(wrong), isValid = valid), pp)._1,
        Vector(
          babbageFam.ledger(babbageFam.wrongNetwork(Network.Testnet, addresses(wrong.address)))
        )
      )
  }

  private def earlyCases[E <: EraTag](f: EarlyFam[E])(using
      era.PreConwayPool.Of[E],
      ShelleyBasedEra[E],
      era.EraTx[E]
  ): Unit =
    val name = f.name
    val pp = TestLedger.params(f.major)

    test(s"$name: signed LEDGER admission allows 64 bootstrap attribute bytes and refuses 65") {
      for derivation <- Vector(false, true) do
        val allowed =
          transaction(Vector(TestLedger.out(bootstrap(64, Some(42), derivation), funds - fee)))
        assertEquals(judge[E](allowed, pp)._1, Vector.empty)
        val tx =
          transaction(Vector(TestLedger.out(bootstrap(65, Some(42), derivation), funds - fee)))
        val original = tx.body.raw
        val (failures, read) = judge[E](tx, pp)
        assertEquals(
          failures,
          Vector(f.ledger(f.attrs(ReferenceBuild.Release11_1, nel(outs(read)))))
        )
        assertEquals(tx.body.raw, original)
    }

    // every failure of UTXO, recorded as network, value conservation, attributes
    // (`Shelley/Rules/Utxo.hs:381-397`, `Allegra/Rules/Utxo.hs:190-214`, cardano-ledger f649f975),
    // reported last recorded first (`Extended.hs:708,720-722`; `Judgment.flatten`)
    test(s"$name: bootstrap network precedes value conservation and attribute-size failures") {
      val out = TestLedger.out(bootstrap(65, None), funds - fee - 1)
      val (failures, read) = judge[E](transaction(Vector(out)), pp)
      val attrs = f.ledger(f.attrs(ReferenceBuild.Release11_1, nel(outs(read))))
      val conserved = f.ledger(f.notConserved(funds, funds - 1))
      val network = f.ledger(f.wrongNetwork(Network.Testnet, addresses(out.address)))
      assertEquals(failures, Vector(attrs, conserved, network))
      assertEquals(judge[E](transaction(Vector(out)), pp, network = 1)._1, Vector(attrs, conserved))
      val balanced = transaction(Vector(out.copy(value = Value.coin(funds - fee))))
      val (balancedFailures, balancedRead) = judge[E](balanced, pp, network = 1)
      assertEquals(
        balancedFailures,
        Vector(f.ledger(f.attrs(ReferenceBuild.Release11_1, nel(outs(balancedRead)))))
      )
      val allowed = transaction(Vector(TestLedger.out(bootstrap(64, None), funds - fee)))
      assertEquals(judge[E](allowed, pp, network = 1)._1, Vector.empty)
    }

    test(s"$name: minimum output precedes bootstrap attribute size") {
      val big = TestLedger.out(bootstrap(65, Some(42)), 1)
      val change = TestLedger.out(alice.address(), funds - fee - 1)
      val (failures, read) = judge[E](transaction(Vector(big, change)), pp)
      val first = NonEmptyList.one(outs(read).head)
      // recorded the minimum first, reported last
      assertEquals(
        failures,
        Vector(f.ledger(f.attrs(ReferenceBuild.Release11_1, first)), f.ledger(f.tooSmall(first)))
      )
    }

  test("bootstrap attributes over 64 bytes: the failure of each era under each build (#832)") {
    val tx = transaction(Vector(TestLedger.out(bootstrap(65, Some(42)), funds - fee)))
    def env(build: ReferenceBuild) = TestLedger.env.copy(referenceBuild = build)
    // Conway's on the era types, of the same transaction written with its true bytes
    val conwayTx = ConwayTestKit.tx(
      ConwayTestKit
        .Body(
          Vector(input),
          Vector(ConwayTestKit.out(tx.body.outputs.head.address, funds - fee)),
          fee
        ),
      Vector(alice)
    )
    def conway(build: ReferenceBuild) =
      // no fee per byte: the transaction pays the fee of the others, whose size is not its bytes'
      conwayUtxo(conwayTx, TestLedger.params(9).copy(minFeeA = 0), utxo.toMap, env(build))
    val conwayOuts = nel(outs[Conway](conwayTx.typed)(using era.EraTx.conway))
    // each era judged at its usual version, then Shelley and Allegra each at the other's: the
    // injection follows the era (`Allegra/Rules/Utxo.hs:374-387`, cardano-ledger f649f975), and a
    // chain whose eras are set by epoch keeps its genesis version across a hard fork
    def at[E <: EraTag](f: Fam[E], major: Int, build: ReferenceBuild)(using
        era.PreConwayPool.Of[E],
        ShelleyBasedEra[E],
        era.EraTx[E]
    ): Unit =
      val (failures, read) = judge[E](tx, TestLedger.params(major), build = build)
      assertEquals(
        failures,
        Vector(f.ledger(f.attrs(build, nel(outs(read))))),
        s"$build ${f.name} $major"
      )
    ReferenceBuild.values.foreach { build =>
      at(shelleyFam, 2, build)
      at(allegraFam, 3, build)
      at(maryFam, 4, build)
      at(alonzoFam, 5, build)
      at(babbageFam, 7, build)
      at(shelleyFam, 3, build)
      at(allegraFam, 2, build)
      // 11.1 injects Shelley's failure as `OutputTooBigUTxO` from Allegra, Conway's too
      // (`Conway/Rules/Utxo.hs:426`, cardano-ledger f649f975); 11.2 and the Leios build keep it
      assertEquals(
        conway(build),
        Some(List(build match
          case ReferenceBuild.Release11_1 =>
            ConwayUtxoPredFailure.OutputTooBigUTxO[Conway](conwayOuts.map((0, 0, _)))
          case ReferenceBuild.Release11_2 | ReferenceBuild.Leios | ReferenceBuild.Release12_0 =>
            ConwayUtxoPredFailure.OutputBootAddrAttrsTooBig[Conway](conwayOuts))),
        s"$build Conway 9"
      )
    }
  }

  earlyCases(shelleyFam)
  earlyCases(allegraFam)
  earlyCases(maryFam)
  cases(alonzoFam)
  cases(babbageFam)
  semantic(alonzoFam)
  semantic(babbageFam)

  test("Conway collateral predicates and failed-phase2 accounting share decoded set semantics") {
    val rows =
      parse(Files.readString(Path.of("fixtures/reference/pre-conway-utxo/predicates.json")))
        .fold(e => fail(e.message), identity)
        .asArray
        .getOrElse(fail("reference array"))
    val row = rows
      .find(_.hcursor.get[String]("name").contains("5-semantic-duplicate-collateral"))
      .getOrElse(fail("semantic collateral fixture"))
    def read[A: io.circe.Decoder](field: String): A =
      row.hcursor.get[A](field).fold(e => fail(e.message), identity)
    assertEquals(row.hcursor.downField("conwayCollateral").get[Boolean]("accepted"), Right(true))
    val raw = Bytes.fromHex(read[String]("body")).fold(e => fail(e.toString), identity)
    // The reference Conway API takes the same decoded Set, not these pre-Conway wire bytes.
    val body = era.alonzo.AlonzoTxBody
      .decode(raw, xyz.kd5ujc.scarab.protocol.StateLayout.Node11_1)
      .fold(e => fail(e.toString), identity)
    val outputs = EraDecodeRef
      .bodyOutputs(raw, Era.Alonzo)
      .fold(e => fail(e.toString), _._3)
    val pp = TestLedger.params(9)
    val empty = Empty.ledgerState[Conway](pp)
    val out = outputs.head.copy(address = alice.baseAddress(alice))
    val coll = body.collateralInputs.toVector.map(_ -> out).toMap
    val inputs = Utxo.fromMap(
      coll + (body.spendInputs.head -> out.copy(value =
        Value.coin(out.value.coin + body.fee.value)
      ))
    )
    for valid <- Vector(true, false); redeemers <- Vector(false, true) do
      import ConwayTestKit.Cb.*
      // the body's decoded fields written as Conway's, its collateral the decoded set; a
      // redeemer `[0, 0]` of no script, which only the collateral's checks read
      val tx = ConwayTestKit.tx(
        ConwayTestKit.Body(
          body.spendInputs.toVector,
          outputs.map(o => ConwayTestKit.out(o.address, o.value.coin)),
          body.fee.value,
          collateral = body.collateralInputs.toVector.distinct
        ),
        Vector.empty,
        isValid = valid,
        redeemers =
          Option.when(redeemers)(map(arr(uint(0), uint(0)) -> arr(uint(0), arr(uint(0), uint(0)))))
      )
      // no fee per byte: the body pays the fee it was recorded with, for a size not its Conway bytes'
      assertEquals(conwayUtxo(tx, pp.copy(minFeeA = 0), inputs.toMap, TestLedger.env), None)
      // the collateral's lovelace, as Babbage's rule Conway runs sums it over the decoded set
      // (`collAdaBalance`); a transaction with no redeemer pays none, as its UTXOS judges it
      if redeemers then
        val conway = xyz.kd5ujc.scarab.ledger.era.EraTx.conway
        val collateralUtxo = xyz.kd5ujc.scarab.ledger.era.UTxOs
          .fromStored[Conway](coll)
          .fold(e => fail(e.toString), identity)
        assertEquals(
          xyz.kd5ujc.scarab.ledger.era.rules.BabbageUtxo.collAdaBalance[Conway](
            conway
              .body[xyz.kd5ujc.scarab.ledger.era.TxLevel.Top](tx.typed)(using conway.bodyOf.top),
            collateralUtxo.unUTxO
          ),
          read[BigInt]("collateralCoin")
        )
      if !valid && redeemers then
        val stake = InstantStakeOps
          .update(empty.utxo.instantStake, Vector(out), Vector.empty)
          .fold(e => fail(e.toString), identity)
        val initial =
          empty.utxo.copy[Conway](utxo = UtxoTables(Utxo.fromMap(coll)), instantStake = stake)
        val (next, _) = EraUtxoRun.update(tx.typed, pp, empty.cert, initial)
        assertEquals(next.utxo.utxo.size, 0)
        assertEquals(next.fees.value, read[BigInt]("collateralCoin"))
        assertEquals(next.instantStake, empty.utxo.instantStake)
      assertEquals(body.raw, raw)
  }

  test("the original bodies match the executed Haskell predicates in both eras") {
    val rows =
      parse(Files.readString(Path.of("fixtures/reference/pre-conway-utxo/predicates.json")))
        .fold(e => fail(e.message), identity)
        .asArray
        .getOrElse(fail("reference array"))
    assertEquals(rows.size, 32)
    rows.foreach { row =>
      val c = row.hcursor
      def read[A: io.circe.Decoder](field: String): A =
        c.get[A](field).fold(e => fail(e.message), identity)
      def passed(field: String) = c
        .downField(field)
        .get[Boolean]("accepted")
        .fold(e => fail(e.message), identity)
      val major = read[Int]("protocolMajor")
      val raw = Bytes.fromHex(read[String]("body")).fold(e => fail(e.toString), identity)
      val (bodyId, bodyIns, bodyOuts, bodyColl, bodyRet, bodyFee, bodyRaw) =
        if major == 5 then
          val b = era.alonzo.AlonzoTxBody
            .decode(raw, xyz.kd5ujc.scarab.protocol.StateLayout.Node11_1)
            .fold(e => fail(e.toString), identity)
          (
            b.id,
            b.spendInputs.toVector,
            b.outputs.map(era.alonzo.AlonzoTxOut.toStored),
            b.collateralInputs.toVector,
            Option.empty[TxOut],
            b.fee.value,
            b.raw
          )
        else
          val b = era.babbage.BabbageTxBody
            .decode(raw, xyz.kd5ujc.scarab.protocol.StateLayout.Node11_1)
            .fold(e => fail(e.toString), identity)
          (
            b.id,
            b.spendInputs.toVector,
            b.outputs.map(o => era.babbage.BabbageTxOut.toStored(o.value)),
            b.collateralInputs.toVector,
            b.collateralReturn.map(o => era.babbage.BabbageTxOut.toStored(o.value)),
            b.fee.value,
            b.raw
          )
      val outputs = bodyOuts ++ bodyRet.toVector
      val bootstrap = outputs.map(out =>
        out.address.kind match
          case Address.Kind.Byron(_) =>
            ByronAddress
              .decode(out.address.raw)
              .fold(e => fail(e.toString), address => Some(address))
          case _ => None
      )
      val network = read[Int]("network")
      val wrong = outputs
        .zip(bootstrap)
        .filter((out, byron) =>
          out.address.kind match
            case Address.Kind.Shelley(n, _, _, _) => n != network
            case _                                => byron.exists(_.network != network)
        )
        .map(_._1.address)
      assertEquals(bodyIns.size, 1)
      val spent = bodyOuts.map(_.value.coin).sum + bodyFee
      val held = bodyColl.map(_ -> TestLedger.out(alice.address(), funds)).toMap +
        (bodyIns.head -> TestLedger.out(alice.address(), spent))
      val parts = Block.Transaction(
        raw,
        era.babbage.BabbageTestKit.witnessSet(Vector(alice.witness(bodyId))),
        None,
        isValid = true
      )
      // every failing predicate, in the order of the rule, reported last recorded first
      // (`Judgment.flatten`); Alonzo's UTXO does not count the collateral inputs
      // (`Alonzo/Rules/Utxo.hs:570-572`, cardano-ledger f649f975), Babbage's does last; both eras
      // inject the attributes failure
      def check[E <: EraTag](
          f: AlonzoFam[E],
          readOuts: era.Tx[era.TxLevel.Top, E] => Vector[EraTxOut[E]]
      )(using
          o: era.PreConwayPool.Of[E],
          sbe: ShelleyBasedEra[E]
      ): Unit =
        val tx = o.decode(parts).fold(e => fail(s"$e"), identity)
        val eraOuts = readOuts(tx)
        val big = eraOuts.zip(bootstrap).collect { case (o, Some(b)) if b.attributesSize > 64 => o }
        val expected = Vector(
          Option.when(!passed("attributes"))(f.attrs(ReferenceBuild.Release11_1, nel(big))),
          Option.when(!passed("addresses"))(
            f.wrongNetwork(
              Network.of(BigInt(network)).getOrElse(fail("network")),
              addresses(wrong*)
            )
          ),
          Option.when(major >= 7 && !passed("collateral"))(
            f.tooManyCollateral(bodyColl.toSet.size.toLong, 3)
          )
        ).flatten.map(f.ledger).reverse
        val free = TestLedger.params(major).copy(minFeeA = 0, minFeeB = 0)
        val actual = era.PreConwayPool
          .judge[E](
            Build.funded(Build.nes[E](5, free), held),
            free,
            parts,
            TestLedger.env.copy(network = network)
          )
          .fold(identity, _ => Vector.empty)
        assertEquals(actual, expected, read[String]("name"))
      if major == 5 then check(alonzoFam, outs[Alonzo](_))
      else check(babbageFam, tx => outs[Babbage](tx) ++ collateralReturn(tx).toVector)
      assertEquals(bodyRaw, raw)
    }
  }
