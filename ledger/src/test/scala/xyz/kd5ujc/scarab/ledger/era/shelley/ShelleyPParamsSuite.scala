// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.era.shelley

import munit.ScalaCheckSuite
import org.scalacheck.Gen
import org.scalacheck.Prop.forAll
import xyz.kd5ujc.scarab.codec.{Bytes, Cbor, Node, Value}
import xyz.kd5ujc.scarab.ledger.{
  CborRead,
  DecodeField,
  DecoderVersion,
  DetachedRecords,
  LedgerDecodeError,
  Nonce,
  ParamUpdate,
  ProtocolParams,
  ReferenceCorpus,
  TestLedger,
  TxBody,
  TxChecks,
  TxOut as FlatTxOut,
  Unsigned,
  Update as StoredUpdate
}
import xyz.kd5ujc.scarab.ledger.Unsigned.Width.W32
import xyz.kd5ujc.scarab.ledger.era.*
import xyz.kd5ujc.scarab.ledger.era.allegra.AllegraTxOut
import xyz.kd5ujc.scarab.ledger.era.alonzo.{
  AlonzoPParams,
  DowngradeAlonzoPParams,
  UpgradeAlonzoPParams
}
import xyz.kd5ujc.scarab.ledger.era.babbage.BabbageCbor.*
import xyz.kd5ujc.scarab.ledger.era.mary.MaryTxOut
import xyz.kd5ujc.scarab.ledger.state.{
  Allegra,
  Alonzo,
  Coin,
  CompactCoin,
  EraTag,
  Mary,
  Shelley,
  ShelleyBasedEra
}
import xyz.kd5ujc.scarab.protocol.Era as ProtocolEra

/** The protocol parameters of Shelley, Allegra and Mary as higher-kinded data (`ShelleyPParams f
  * era`), against what the node keeps and applies now: the parameters projected from the stored
  * record and back, an update applied as the flat rule applies it, the descriptions and the ranged
  * classes, the update proposal of a body read the typed way against the flat decoder (generated,
  * the recorded reference corpora and the recorded blocks), the least coin of an output against the
  * flat path's, and Alonzo's upgrade from Mary and downgrade to it.
  */
class ShelleyPParamsSuite extends ScalaCheckSuite with xyz.kd5ujc.scarab.ledger.FlatChecksRecorded:
  protected def recordingName: String = "shelley-pparams.jsonl"
  private def right[E, A](what: String)(e: Either[E, A]): A =
    e.fold(x => fail(s"$what: $x"), identity)

  private def hex(s: String): Bytes = right("hex")(Bytes.fromHex(s))

  /** One of the three eras: its tag of the node, its flat witness, its lowest major and the highest
    * major its update proposes (`succVersion (ProtVerHigh era)`), its instances, and its types of
    * the parameters and an update as the record they are, which only a known era reduces to.
    */
  private final class EraCase[E <: EraTag](
      val era: ProtocolEra,
      val sbe: ShelleyBasedEra[E],
      val low: Int,
      val pp: ShelleyEraPParamsInstance[E],
      tag: Era[E],
      val record: PParams[E] => ShelleyPParams[Identity],
      val ofRecord: ShelleyPParams[Identity] => PParams[E],
      val updateRecord: PParamsUpdate[E] => ShelleyPParams[StrictMaybe]
  ):
    given ShelleyEraPParamsInstance[E] = pp
    given Era[E] = tag
    val version: DecoderVersion = DecoderVersion.of(era)
    val maxMajor: Int = low + 1
    given DecodeAt = DecodeAt(version, DecodeField.ParameterUpdate)

    def params(p: ProtocolParams): PParams[E] =
      ofRecord(right(s"$era parameters")(ShelleyPParams.fromStored(p)))

    def updateOf(fields: Vector[(Int, String)]): PParamsUpdate[E] =
      right("update")(
        CborRead
          .decode(hex(map(fields.map((k, v) => uint(k) -> v))))
          .flatMap(PParamsUpdate.decodePParamsUpdate[E](_))
      )

    /** A body with no input, no output, no fee, no time to live and the update `update`. */
    def body(update: String): Bytes =
      hex("a5" + "0080" + "0180" + "0200" + "0300" + "06" + update)

    def flat(update: String): Either[LedgerDecodeError, StoredUpdate] =
      TxBody.decode(body(update), era).map(_.update.getOrElse(fail("no update")))

    /** The key 6 of the body `raw` read the typed way, if it has one. */
    def typedOf(raw: Bytes): Option[Either[LedgerDecodeError, KeptUpdate[E]]] =
      DetachedRecords.read(
        raw,
        Cbor.Limits.Unbounded,
        DetachedRecords.Shapes.body(era, version)
      )(LedgerDecodeError.Syntax(_))(root =>
        Right(root.value match
          case Value.Map(kvs) =>
            kvs
              .collectFirst { case (k, v) if k.value == Value.UInt(6) => v }
              .map(KeptUpdate.decode[E](_))
          case other => fail(s"not a body: $other"))
      ) match
        case Right(found) => found
        case Left(e)      => Some(Left(e))

    def typed(update: String): Either[LedgerDecodeError, KeptUpdate[E]] =
      typedOf(body(update)).getOrElse(fail("no key 6"))

  private val shelley = EraCase[Shelley](
    ProtocolEra.Shelley,
    ShelleyBasedEra.SShelley,
    2,
    ShelleyEraPParamsShelley,
    Era.shelley,
    _.hkd,
    PParams[Shelley](_),
    _.hkd
  )
  private val allegra = EraCase[Allegra](
    ProtocolEra.Allegra,
    ShelleyBasedEra.SAllegra,
    3,
    ShelleyEraPParamsAllegra,
    Era.allegra,
    _.hkd,
    PParams[Allegra](_),
    _.hkd
  )
  private val mary = EraCase[Mary](
    ProtocolEra.Mary,
    ShelleyBasedEra.SMary,
    4,
    ShelleyEraPParamsMary,
    Era.mary,
    _.hkd,
    PParams[Mary](_),
    _.hkd
  )
  private val eras: Vector[EraCase[?]] = Vector(shelley, allegra, mary)

  // ---- the update values of the three eras: Babbage's generators, with the decentralisation, the
  // extra entropy, a version the era's update takes and the minimum UTxO value

  private val shelleyKeys = ParamUpdate.Keys.ShelleyToMary.keys.toVector.sorted

  private def genShelleyValue(maxMajor: Int)(key: Int): Gen[String] = key match
    case 12 =>
      for d <- Gen.choose(1L, 1000L); n <- Gen.choose(0L, d); w <- genWide yield ratio(n, d, w)
    case 13 =>
      Gen.oneOf(Gen.const("8100"), Gen.choose(0, 255).map(b => "82015820" + f"$b%02x" * 32))
    case 14 =>
      for major <- Gen.choose(0, maxMajor); minor <- Gen.choose(0, 3); w <- genWide
      yield array(Seq(uint(major, w), uint(minor, w)))
    case 15 => for n <- genWord(word64); w <- genWide yield uint(n, w)
    case _  => genValue(key)

  private def genShelleyFields(maxMajor: Int): Gen[Vector[(Int, String)]] =
    for
      chosen <- Gen.someOf(shelleyKeys)
      ordered <- Gen.pick(chosen.size, chosen).map(_.toVector)
      values <- Gen.sequence[Vector[String], String](ordered.map(genShelleyValue(maxMajor)))
    yield ordered.zip(values)

  private def genUpdate(maxMajor: Int): Gen[(String, Vector[Vector[(Int, String)]])] =
    for
      n <- Gen.choose(1, 3)
      updates <- Gen.listOfN(n, genShelleyFields(maxMajor)).map(_.toVector)
      epoch <- Gen.choose(0L, 1000L)
    yield (
      array(
        Seq(
          map(
            updates.zipWithIndex.map((u, i) => genesisKey(i) -> map(u.map((k, v) => uint(k) -> v)))
          ),
          uint(epoch)
        )
      ),
      updates
    )

  private val genEra: Gen[EraCase[?]] = Gen.oneOf(eras)

  // ---- the parameters

  /** The node's parameters of `major` with every field of Shelley's record set apart from its zero:
    * a decentralisation of a half, a hash as the extra entropy and a minimum UTxO value.
    */
  private def stored(major: Int): ProtocolParams =
    TestLedger
      .params(major)
      .copy(
        d = xyz.kd5ujc.scarab.codec.Rational(1, 2),
        extraEntropy = Nonce.Hash(hex("ab" * 32)),
        minPoolCost = 340000000,
        protocolMinor = 1
      )

  test("the stored parameters come back as they were, in each of the three eras"):
    eras.foreach { c =>
      val p = stored(c.low)
      val pp = c.params(p)
      assertEquals(ShelleyPParams.toStored(c.record(pp), p), p, c.era)
      assertEquals(c.pp.ppDG.get(pp).rational, p.d, c.era)
      assertEquals(
        EraPParamsToMary.ppMinUTxOValueCompactL(using c.pp).get(pp).toBigInt,
        p.minUTxOValue,
        c.era
      )
      // written over parameters that hold none of it, and read back
      val other = ProtocolParams.empty.copy(protocolMajor = 9, minUTxOValue = 7, d = p.tau)
      assertEquals(c.params(ShelleyPParams.toStored(c.record(pp), other)), pp, c.era)
    }

  test("a stored field outside its type is refused, with the field and the value"):
    val p = stored(2)
    assertEquals(
      ShelleyPParams.fromStored(p.copy(minUTxOValue = BigInt(1) << 64)),
      Left(PParamsError.OutOfRange(DecodeField.MinUTxOValue, BigInt(1) << 64))
    )
    assertEquals(
      ShelleyPParams.fromStored(p.copy(d = xyz.kd5ujc.scarab.codec.Rational(3, 2))),
      Left(PParamsError.RatioOutOfBounds(DecodeField.D, xyz.kd5ujc.scarab.codec.Rational(3, 2)))
    )

  property("an update applied is the flat rule's, in each of the three eras"):
    forAll(genEra.flatMap(c => genShelleyFields(c.maxMajor).map(c -> _))) { (c, fields) =>
      def check[E <: EraTag](c: EraCase[E]): Unit =
        val p = stored(c.low)
        val applied = c.pp.applyPPUpdates(c.params(p), c.updateOf(fields))
        val flat = ParamUpdate(fields.map((k, v) => k -> hex(v)).toMap)
        assertEquals(
          Right(ShelleyPParams.toStored(c.record(applied), p)),
          ProtocolParams.update(p, flat)(using c.sbe)
        )
      check(c)
    }

  property("an update is its CBOR's, read again"):
    forAll(genEra.flatMap(c => genShelleyFields(c.maxMajor).map(c -> _))) { (c, fields) =>
      def check[E <: EraTag](c: EraCase[E]): Unit =
        import c.given
        val ppu = c.updateOf(fields)
        val bytes = PParamsUpdate.encodePParamsUpdate(ppu)(using c.pp).bytes
        assertEquals(
          PParamsUpdate.decodePParamsUpdate[E](right("cbor")(CborRead.decode(bytes)))(using c.pp),
          Right(ppu)
        )
      check(c)
    }

  test(
    "the record is its CBOR's, and an update of Shelley's ranged fields is written as the reference writes it"
  ):
    import mary.given
    val pp = mary.params(stored(4))
    assertEquals(
      PParams.decodePParams[Mary](right("cbor")(CborRead.decode(PParams.encodePParams(pp).bytes))),
      Right(pp)
    )
    val ppu = PParamsUpdate[Mary](
      ShelleyPParams.emptyUpdate.copy(
        d = UnitInterval.boundRational(xyz.kd5ujc.scarab.codec.Rational(1, 2)),
        extraEntropy = Some(Nonce.Neutral),
        protocolVersion = Some(ProtVer(Version.lit(5), Unsigned.lit[W32](0))),
        minUTxOValue = Some(CompactCoin.fromUnsigned(1000000L))
      )
    )
    // the tags in the order of the descriptions: 12, 13, 14, 15
    assertEquals(
      PParamsUpdate.encodePParamsUpdate(ppu).bytes.hex,
      "a4" + "0c" + "d81e820102" + "0d" + "8100" + "0e" + "820500" + "0f" + "1a000f4240"
    )

  test(
    "the descriptions are the reference's names and tags, in its order, in each of the three eras"
  ):
    val expected = Vector(
      "txFeePerByte" -> 0,
      "txFeeFixed" -> 1,
      "maxBlockBodySize" -> 2,
      "maxTxSize" -> 3,
      "maxBlockHeaderSize" -> 4,
      "stakeAddressDeposit" -> 5,
      "stakePoolDeposit" -> 6,
      "poolRetireMaxEpoch" -> 7,
      "stakePoolTargetNum" -> 8,
      "poolPledgeInfluence" -> 9,
      "monetaryExpansion" -> 10,
      "treasuryCut" -> 11,
      "decentralization" -> 12,
      "extraPraosEntropy" -> 13,
      "protocolVersion" -> 14,
      "minUTxOValue" -> 15,
      "minPoolCost" -> 16
    ).map((n, t) => n -> Some(t))
    eras.foreach { c =>
      assertEquals(
        c.pp.eraPParams.map(d => (d.ppName, d.ppUpdate.map(_.ppuTag.value.toInt))),
        expected,
        c.era
      )
      // the update keys the flat decoder takes in these eras
      assertEquals(c.pp.eraPParams.flatMap(_.ppUpdate.map(_.ppuTag.value.toInt)), shelleyKeys)
    }

  test("the empty parameters are the reference's, at each era's lowest version"):
    eras.foreach { c =>
      val empty = c.pp.emptyPParams
      assertEquals(
        c.pp.ppProtocolVersionL.get(empty),
        ProtVer(Version.mkVersion(c.low).getOrElse(fail("no version")), Unsigned.lit[W32](0)),
        c.era
      )
      assertEquals(c.pp.ppDG.get(empty), UnitInterval.zero, c.era)
      assertEquals(EraPParamsToAlonzo.ppExtraEntropyL(using c.pp).get(empty), Nonce.Neutral)
      assertEquals(EraPParamsToMary.ppMinUTxOValueCompactL(using c.pp).get(empty), CompactCoin.zero)
      assertEquals(EraPParams.ppTxFeeFixedCompactL(using c.pp).get(empty), CompactCoin.zero)
      assertEquals(EraPParams.ppMaxTxSizeL(using c.pp).get(empty).value, BigInt(2048))
      assertEquals(c.updateRecord(c.pp.emptyPParamsUpdate), ShelleyPParams.emptyUpdate)
    }

  test("the ranged classes have exactly their eras"):
    assertEquals(compileErrors("summon[EraPParamsToMary[Shelley]]"), "")
    assertEquals(compileErrors("summon[EraPParamsToMary[Allegra]]"), "")
    assertEquals(compileErrors("summon[EraPParamsToMary[Mary]]"), "")
    assertEquals(compileErrors("summon[EraPParamsToAlonzo[Shelley]]"), "")
    assertEquals(compileErrors("summon[EraPParamsToAlonzo[Mary]]"), "")
    assertEquals(compileErrors("summon[EraPParamsToBabbage[Allegra]]"), "")
    assertEquals(compileErrors("summon[EraPParams[Mary]]"), "")
    assert(compileErrors("summon[EraPParamsToMary[Alonzo]]").nonEmpty)
    assert(compileErrors("summon[AlonzoEraPParams[Mary]]").nonEmpty)
    assert(compileErrors("summon[AlonzoEraPParamsExactAlonzo[Mary]]").nonEmpty)
    assert(compileErrors("summon[BabbageEraPParams[Shelley]]").nonEmpty)
    // the parameters of one era are not another's, though the record is the same
    assert(compileErrors("val p: PParams[Allegra] = shelley.pp.emptyPParams").nonEmpty)

  test("Allegra's and Mary's upgrades keep the record, as the reference's coerce"):
    val pp = shelley.params(stored(2))
    assertEquals(ShelleyPParams.upgradeToAllegra(pp).hkd, pp.hkd)
    assertEquals(
      ShelleyPParams.upgradeToMary(ShelleyPParams.upgradeToAllegra(pp)).hkd,
      pp.hkd
    )
    val ppu = shelley.updateOf(Vector(15 -> uint(7), 0 -> uint(3)))
    assertEquals(
      ShelleyPParams.upgradeUpdateToMary(ShelleyPParams.upgradeUpdateToAllegra(ppu)).hkd,
      ppu.hkd
    )

  // ---- the update proposal of a body

  property(
    "a body's update read the typed way is stored as the flat decoder stores it, byte for byte"
  ):
    forAll(genEra.flatMap(c => genUpdate(c.maxMajor).map(c -> _))) { case (c, (update, fields)) =>
      def check[E <: EraTag](c: EraCase[E]): Unit =
        import c.given
        val stored = right("flat")(c.flat(update))
        val kept = right("typed")(c.typed(update))
        assertEquals(kept.stored, stored)
        assertEquals(
          stored.proposals.toVector.sortBy(_._1.hex).map(_._2.fields),
          fields.map(_.map((k, v) => k -> hex(v)).toMap)
        )
        val back = right("from stored")(KeptUpdate.fromStored[E](stored))
        assertEquals(back.update, kept.update)
        assertEquals(back.stored, stored)
      check(c)
    }

  test(
    "what the flat decoder refuses in the three eras the typed decoder refuses, with the same refusal"
  ):
    def one(fields: (String, String)*): String =
      array(Seq(map(Seq(genesisKey(2) -> map(fields))), uint(3)))
    eras.foreach { c =>
      Vector(
        "a cost per word" -> one(uint(17) -> uint(1)),
        "a major above the era's" -> one(uint(14) -> array(Seq(uint(c.maxMajor + 1), uint(0)))),
        "a neutral nonce of two" -> one(uint(13) -> "820000"),
        "a nonce of tag 2" -> one(uint(13) -> "8102"),
        "a minimum UTxO value past Word64" -> one(uint(15) -> ("c249" + "01" + "00" * 8))
      ).foreach { (what, u) =>
        assert(c.flat(u).isLeft, s"${c.era} $what: flat ${c.flat(u)}")
        assertEquals(
          c.typed(u).left.toOption.flatMap(ReferenceCorpus.Refusal.of),
          c.flat(u).left.toOption.flatMap(ReferenceCorpus.Refusal.of),
          s"${c.era} $what"
        )
      }
      // the era's update reads a major up to one above its own
      assertEquals(
        c.typed(one(uint(14) -> array(Seq(uint(c.maxMajor), uint(0)))))
          .map(_.update.proposals.updates.size),
        Right(1),
        c.era
      )
    }

  test(
    "a stored proposal's extra entropy an earlier build kept is read in the three eras as the flat rule applies it"
  ):
    // the flat suite's cases (`DefiniteBytesReferenceSuite`): a neutral nonce of two fields and a
    // hash in chunks, which a body refuses and a stored update applies
    val hash = hex("5b" * 32)
    val forms = Vector(
      "820000" -> Nonce.Neutral,
      "9f0000ff" -> Nonce.Neutral,
      ("8201" + "5f5820" + "5b" * 32 + "ff") -> Nonce.Hash(hash)
    )
    eras.foreach { c =>
      def check[E <: EraTag](c: EraCase[E]): Unit =
        import c.given
        forms.foreach { (h, expected) =>
          val fields = ParamUpdate(Map(13 -> hex(h)))
          val update = StoredUpdate(Map(hex(genesisKey(1).drop(4)) -> fields), BigInt(3))
          val kept = right(h)(KeptUpdate.fromStored[E](update))
          assertEquals(kept.stored, update, h)
          val ppu = kept.update.proposals.updates.values.headOption.getOrElse(fail("no update"))
          assertEquals(c.updateRecord(ppu).extraEntropy, Some(expected), s"${c.era} $h")
          // applied as the flat rule applies the stored bytes
          val p = stored(c.low)
          assertEquals(
            Right(ShelleyPParams.toStored(c.record(c.pp.applyPPUpdates(c.params(p), ppu)), p)),
            ProtocolParams.update(p, fields)(using c.sbe),
            s"${c.era} $h"
          )
          // a body proposing it is refused
          assert(
            c.typed(array(Seq(map(Seq(genesisKey(1) -> map(Seq(uint(13) -> h)))), uint(3)))).isLeft,
            s"${c.era} $h"
          )
        }
      check(c)
    }

  /** The bodies of the three eras of a reference corpus that hold an update proposal, with the
    * reference's verdict on each.
    */
  private def corpusRows(corpus: ReferenceCorpus.Corpus): Vector[ReferenceCorpus.Case] =
    right(corpus.toString)(ReferenceCorpus.load(corpus)).filter(row =>
      eras.exists(_.era == row.era) && row.kind == ReferenceCorpus.Kind.Body
    )

  private def caseOf(era: ProtocolEra): EraCase[?] =
    eras.find(_.era == era).getOrElse(fail(s"not an era of Shelley's record: $era"))

  test(
    "every update value of the reference corpus gets the reference's verdict, read the typed way"
  ):
    val compared = corpusRows(ReferenceCorpus.Corpus.UpdateValues).map { row =>
      def check[E <: EraTag](c: EraCase[E]): Boolean =
        val typed = c.typedOf(row.raw).getOrElse(fail(s"${row.name}: no update"))
        (row.expect, typed) match
          case (None, Right(kept)) =>
            val flat = right(row.name)(TxBody.decode(row.raw, row.era))
            assertEquals(flat.update, Some(kept.stored), row.name)
            import c.given
            assertEquals(KeptUpdate.fromStored[E](kept.stored).map(_.update), Right(kept.update))
            true
          case (None, Left(e))     => fail(s"${row.name}: the reference accepts this value: $e")
          case (Some(_), Right(_)) => fail(s"${row.name}: the reference refuses: ${row.failure}")
          // the verdict only: the refusal's cause is not always the reference's (for key 13
          // the reference refuses `[2]` as an invalid constructor key and `[1]` as `expected
          // bytes`, where both decoders here give `TaggedArity`), and the corpus's expected case
          // is Scarab's
          case (Some(_), Left(_)) => false
      check(caseOf(row.era))
    }
    // the accepted and the refused values of the three eras, each with the reference's verdict
    assertEquals((compared.count(identity), compared.count(!_)), (90, 150))

  test(
    "every update proposal of the era-forms corpus is read the typed way as the flat decoder reads it"
  ):
    val compared = corpusRows(ReferenceCorpus.Corpus.EraForms).flatMap { row =>
      def check[E <: EraTag](c: EraCase[E]): Option[Boolean] =
        c.typedOf(row.raw).map { typed =>
          (TxBody.decode(row.raw, row.era), typed) match
            case (Right(flat), Right(kept)) =>
              assertEquals(flat.update, Some(kept.stored), row.name)
              true
            case (flat, typed) =>
              assertEquals(typed.isRight, false, s"${row.name}: flat $flat")
              false
        }
      check(caseOf(row.era))
    }
    // the three eras' bodies with an update proposal, each accepted
    assertEquals((compared.count(identity), compared.count(!_)), (3, 0))

  test(
    "the recorded update proposals of the three eras read the typed way as the flat decoder stores them"
  ):
    val files = Vector(
      "fixtures/eras/blocks.hex",
      "fixtures/chain-dep/blocks.hex",
      "fixtures/mainnet/shelley-pool-network-block.hex",
      "fixtures/mainnet/mary-garbage-address-block.hex"
    )
    val compared = EraCorpus
      .shelleyBlocks(files)
      .filter(b => eras.exists(_.era == b.era))
      .flatMap(b => b.transactions.map(b.era -> _))
      .flatMap { (era, t) =>
        def check[E <: EraTag](c: EraCase[E]): Option[(ProtocolEra, Int)] =
          c.typedOf(t.body).map { typed =>
            val kept = right(s"${t.id.hex} typed")(typed)
            val flat = right(s"${t.id.hex} flat")(TxBody.decode(t.body, era))
            assertEquals(flat.update, Some(kept.stored), t.id.hex)
            era -> kept.update.proposals.updates.size
          }
        check(caseOf(era))
      }
    // the era walk's and the chain-dependent capture's proposals, one in each era, by their three
    // delegates
    val walk = Vector(ProtocolEra.Shelley, ProtocolEra.Allegra, ProtocolEra.Mary).map(_ -> 3)
    assertEquals(compared, walk ++ walk)

  // ---- the least coin of an output

  private def withAssets(out: FlatTxOut, assets: Map[Bytes, Map[Bytes, BigInt]]): FlatTxOut =
    out.copy(value = out.value.copy(assets = assets))

  private lazy val recordedOutputs: Vector[FlatTxOut] =
    EraCorpus
      .shelleyBlocks(Vector("fixtures/eras/blocks.hex"))
      .filter(b => eras.exists(_.era == b.era))
      .flatMap(b =>
        b.transactions.flatMap(t => right("body")(TxBody.decode(t.body, b.era)).outputs)
      )

  test("the least coin of Shelley and Allegra is the minimum UTxO value, as the flat path's"):
    val ada = recordedOutputs.find(_.value.assets.isEmpty).getOrElse(fail("no ada-only output"))
    Vector(BigInt(0), BigInt(10), BigInt(1000000)).foreach { min =>
      val p = stored(2).copy(minUTxOValue = min)
      val s =
        ShelleyTxOut.getMinCoinTxOut(shelley.params(p), right("out")(ShelleyTxOut.fromStored(ada)))
      val a = AllegraTxOut.getMinCoinTxOut(
        allegra.params(p.copy(protocolMajor = 3)),
        right("out")(AllegraTxOut.fromStored(ada))
      )
      assertEquals(s, Coin(min))
      assertEquals(a, Coin(min))
      assertEquals(s.value, TxChecks.minUTxO[Shelley](p, ada)(using ShelleyBasedEra.SShelley))
      assertEquals(a.value, TxChecks.minUTxO[Allegra](p, ada)(using ShelleyBasedEra.SAllegra))
    }

  recordedTest(
    "mary-least-coin",
    "Mary's least coin is the minimum UTxO value scaled to the value, as the flat path's"
  ):
    val base = recordedOutputs.headOption.getOrElse(fail("no output"))
    val p1 = Bytes(Vector.fill(28)(1.toByte))
    val p2 = Bytes(Vector.fill(28)(2.toByte))
    val outputs = Vector(
      withAssets(base, Map.empty),
      withAssets(base, Map(p1 -> Map(Bytes(Vector(1)) -> BigInt(1)))),
      withAssets(
        base,
        Map(p1 -> Map(Bytes(Vector.empty) -> BigInt(5), Bytes(Vector(2)) -> BigInt(7)))
      ),
      withAssets(
        base,
        Map(
          p1 -> Map(Bytes(Vector.fill(32)(9.toByte)) -> BigInt(1)),
          p2 -> Map(Bytes(Vector.fill(32)(9.toByte)) -> BigInt(2), Bytes(Vector(3)) -> BigInt(3))
        )
      )
    ) ++ recordedOutputs
    // a minimum below 27 makes a cost per word of none, and a minimum of a million one of 37037
    val cases = for
      min <- Vector(BigInt(0), BigInt(10), BigInt(26), BigInt(27), BigInt(1000000))
      (out, i) <- outputs.zipWithIndex
    yield
      val p = stored(4).copy(minUTxOValue = min)
      val least = MaryTxOut.getMinCoinTxOut(mary.params(p), right("out")(MaryTxOut.fromStored(out)))
      recordedAs(
        s"minimum $min output $i",
        Vector(xyz.kd5ujc.scarab.ledger.FlatRecording.cell(least))
      )
      assertEquals(
        least.value,
        TxChecks.minUTxO[Mary](p, out)(using ShelleyBasedEra.SMary),
        (min, out)
      )
      (min, out.value.assets.isEmpty, least.value)
    // an ada-only value takes the minimum itself; a multi-asset one at least that much
    cases.foreach((min, adaOnly, least) => assert(if adaOnly then least == min else least >= min))
    assert(cases.exists((min, adaOnly, least) => !adaOnly && least > min && min > 0))
    // one asset of one policy and a name of one byte: (1000000 quot 27) * (27 + 6 + ceil((12 + 1 +
    // 28) / 8)) words
    val oneAsset = Coin(BigInt(37037) * (27 + 6 + 6))
    assertEquals(
      MaryTxOut.scaledMinDeposit(MultiAssetValue.of(outputs(1).value), Coin(1000000)),
      oneAsset
    )

  // ---- Alonzo's upgrade from Mary and downgrade to it

  test(
    "Alonzo's upgrade of Mary's parameters is the translation's, and its downgrade gives them back"
  ):
    // Mary's parameters as the node keeps them, with no cost per word (Alonzo's field), and an
    // Alonzo genesis whose cost per word is 34482
    val p =
      stored(4).copy(coinsPerUTxOWord = 0, costModels = Map(0 -> Vector.tabulate(166)(BigInt(_))))
    val pp = mary.params(p)
    def r(n: Long, d: Long) = xyz.kd5ujc.scarab.codec.Rational(n, d)
    def unit(n: Long, d: Long) = UnitInterval.boundRational(r(n, d)).getOrElse(fail("unit"))
    def nonNegative(n: Long, d: Long) =
      NonNegativeInterval.boundRational(r(n, d)).getOrElse(fail("non-negative"))
    def units(mem: Long, steps: Long) =
      ExUnits.from(xyz.kd5ujc.scarab.plutus.ExUnits(mem, steps)).getOrElse(fail("units"))
    val v1 = CostModel
      .lookupCostModel[Language.PlutusV1](right("models")(CostModels.from(p.costModels)))
      .getOrElse(fail("no PlutusV1 cost model"))
    val upgrade = UpgradeAlonzoPParams[Identity](
      CoinPerWord(Coin(34482)),
      v1,
      Prices(nonNegative(577, 10000), nonNegative(721, 10000000)),
      units(10000000L, 10000000000L),
      units(50000000L, 40000000000L),
      Unsigned.lit[W32](5000),
      Unsigned.lit[Unsigned.Width.W16](150),
      Unsigned.lit[Unsigned.Width.W16](3)
    )
    // Alonzo's record written out field by field: Mary's fields of `stored(4)` but the minimum UTxO
    // value, and the upgrade's
    val expected = AlonzoPParams[Identity](
      CoinPerByte(CompactCoin.fromUnsigned(1L)),
      CompactCoin.fromUnsigned(100L),
      Unsigned.lit[W32](65536),
      Unsigned.lit[W32](16384),
      Unsigned.lit[Unsigned.Width.W16](1100),
      CompactCoin.fromUnsigned(2000000L),
      CompactCoin.fromUnsigned(500000000L),
      xyz.kd5ujc.scarab.ledger.state.EpochInterval.fromWord32(Unsigned.lit[W32](18)),
      Unsigned.lit[Unsigned.Width.W16](3),
      nonNegative(3, 10),
      unit(3, 1000),
      unit(1, 5),
      unit(1, 2),
      Nonce.Hash(hex("ab" * 32)),
      ProtVer(Version.lit(4), Unsigned.lit[W32](1)),
      CompactCoin.fromUnsigned(340000000L),
      CoinPerWord(Coin(34482)),
      CostModels.singleton(v1),
      Prices(nonNegative(577, 10000), nonNegative(721, 10000000)),
      OrdExUnits(units(10000000L, 10000000000L)),
      OrdExUnits(units(50000000L, 40000000000L)),
      Unsigned.lit[W32](5000),
      Unsigned.lit[Unsigned.Width.W16](150),
      Unsigned.lit[Unsigned.Width.W16](3)
    )
    assertEquals(AlonzoPParams.upgradePParams(upgrade, pp).hkd, expected)
    // the translation of a Mary state into Alonzo (`Translate.maryToAlonzo`) with this upgrade as
    // its context, its parameters read into Alonzo's record
    val globals = xyz.kd5ujc.scarab.ledger.rules.NativeRules.globals(
      xyz.kd5ujc.scarab.ledger.rules.NativeRules.ledgerGlobals.copy(alonzo = upgrade)
    )
    val translated = right("translation")(
      xyz.kd5ujc.scarab.ledger.rules.Translate.maryToAlonzo(
        globals,
        xyz.kd5ujc.scarab.ledger.rules.NativeRules.stateUnder[Mary](p, Vector.empty)
      )
    )
    val gov = translated.es.ls.utxo.gov
    Vector(gov.curPParams, gov.prevPParams).foreach { q =>
      assertEquals(right("Alonzo")(AlonzoPParams.fromStored(q)), expected)
      assertEquals(q.minUTxOValue, BigInt(0))
    }
    assertEquals(
      AlonzoPParams.downgradePParams(
        DowngradeAlonzoPParams[Identity](CompactCoin.fromUnsigned(1000000L)),
        PParams[Alonzo](expected)
      ),
      pp
    )

  property("Alonzo's upgrade of a Mary update drops the minimum UTxO value and keeps the rest"):
    forAll(genShelleyFields(mary.maxMajor)) { fields =>
      val ppu = mary.updateOf(fields)
      val up = AlonzoPParams.upgradePParamsUpdate(UpgradeAlonzoPParams.emptyUpdate, ppu)
      // the upgraded update is Alonzo's reading of the fields but key 15
      given DecodeAt = DecodeAt(DecoderVersion.of(ProtocolEra.Alonzo), DecodeField.ParameterUpdate)
      val kept = fields.filter((k, _) => k != 15)
      assertEquals(
        Right(up),
        CborRead
          .decode(hex(map(kept.map((k, v) => uint(k) -> v))))
          .flatMap(PParamsUpdate.decodePParamsUpdate[Alonzo](_))
      )
      assertEquals(
        AlonzoPParams.downgradePParamsUpdate(
          DowngradeAlonzoPParams[StrictMaybe](ppu.hkd.minUTxOValue),
          up
        ),
        ppu
      )
    }

  property(
    "the flat translation of a pending Mary proposal into Alonzo is the era types' upgrade, its other bytes kept"
  ):
    forAll(genShelleyFields(mary.maxMajor)) { fields =>
      val stored = ParamUpdate(fields.map((k, v) => k -> hex(v)).toMap)
      val translated = ParamUpdate.toAlonzo(stored)
      // the bytes of every field but the minimum UTxO value, as they were stored
      assertEquals(translated.fields, stored.fields - 15)
      // read as Alonzo's, the upgrade of Mary's reading (`upgradePParamsUpdate def`)
      assertEquals(
        KeptPParamsUpdate.fromStored[Alonzo](translated).map(_.update),
        Right(
          AlonzoPParams.upgradePParamsUpdate(
            UpgradeAlonzoPParams.emptyUpdate,
            mary.updateOf(fields)
          )
        )
      )
    }
