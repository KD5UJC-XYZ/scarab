// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.era

import java.security.MessageDigest
import xyz.kd5ujc.scarab.codec.{Bytes, Cbor, Node, Value}
import xyz.kd5ujc.scarab.crypto.Blake2b
import xyz.kd5ujc.scarab.ledger.{Block, TestLedger, Verdicts}
import xyz.kd5ujc.scarab.ledger.era.conway.{ConwayPParams, ConwayTx}
import xyz.kd5ujc.scarab.ledger.era.rules.{
  AlonzoUtxow,
  BabbageUtxow,
  ConwayUtxowPredFailure,
  ShelleyUtxow
}
import xyz.kd5ujc.scarab.ledger.rules.Test
import xyz.kd5ujc.scarab.ledger.state.Conway
import xyz.kd5ujc.scarab.plutus.PlutusLanguage
import xyz.kd5ujc.scarab.protocol.StateLayout

/** The UTXOW predicates on the era types (`era/rules/Utxow.scala`) and the script integrity they
  * check (`era/ScriptIntegrity.scala`), against the flat checks the eras before Conway run, on
  * every recorded Conway transaction: the predicates that need only the transaction, by the keys
  * and hashes they report, and the integrity's bytes for every set of languages. The recorded
  * blocks have no UTxO set, so the scripts a transaction needs are not known here;
  * `ConwayUtxowChecksSuite` (node) compares the verdicts on the refusal corpus, with its UTxO sets.
  */
class EraUtxowSuite extends munit.FunSuite with xyz.kd5ujc.scarab.ledger.FlatChecksRecorded:
  protected def recordingName: String = "era-utxow.jsonl"

  private val tx = EraTx.conway
  private val top: tx.bodyOf.Level[TxLevel.Top] = tx.bodyOf.top

  private lazy val transactions: Vector[Block.Transaction] =
    EraCorpus
      .shelleyBlocks(
        Vector(
          "fixtures/eras/blocks.hex",
          "fixtures/preview/conway.hex",
          "fixtures/preview/conway-governance.hex"
        )
      )
      .filter(_.era == xyz.kd5ujc.scarab.protocol.Era.Conway)
      .flatMap(_.transactions)

  private def decode(t: Block.Transaction): ConwayTx =
    ConwayTx.decode(t, StateLayout.Node11_1).toOption.get

  private def typedNeeded(c: ConwayTx): Vector[(Int, BigInt, Bytes)] =
    val u = EraUTxO.conway
    u.getScriptsNeeded[TxLevel.Top](UTxO[Conway](Map.empty), tx.body[TxLevel.Top](c)(using top))(
      using u.txOf.bodyOf.top
    ).unAlonzoScriptsNeeded
      .map { (purpose, hash) =>
        import xyz.kd5ujc.scarab.ledger.era.conway.ConwayPlutusPurpose.*
        val (tag, ix) = purpose match
          case ConwaySpending(a)    => (0, a.ix.value)
          case ConwayMinting(a)     => (1, a.ix.value)
          case ConwayCertifying(a)  => (2, a.ix.value)
          case ConwayWithdrawing(a) => (3, a.ix.value)
          case ConwayVoting(a)      => (4, a.ix.value)
          case ConwayProposing(a)   => (5, a.ix.value)
        (tag, ix, hash)
      }

  private def wireNeeded(t: Block.Transaction): Vector[(Int, BigInt, Bytes)] =
    def unwrapArr(n: Node): Vector[Node] = n.value match
      case Value.Tag(tag, inner) if tag == 258 => unwrapArr(inner)
      case Value.Arr(xs)                       => xs
      case other                               => fail(s"expected array: $other")
    def unwrapMap(n: Node): Vector[(Node, Node)] = n.value match
      case Value.Map(kvs) => kvs
      case other          => fail(s"expected map: $other")
    def scriptCred(n: Node): Option[Bytes] = n.value match
      case Value.Arr(Vector(tNode, hNode)) =>
        (tNode.value, hNode.value) match
          case (Value.UInt(t), Value.ByteString(h)) if t == 1 => Some(h)
          case _                                              => None
      case other => fail(s"expected credential: $other")
    val fields = unwrapMap(Cbor.decode(t.body).fold(e => fail(s"body cbor: $e"), identity))
    def field(k: Int): Option[Node] = fields.collectFirst {
      case (kn, v) if kn.value == Value.UInt(k) => v
    }
    val withdrawing = field(5).toVector.flatMap { wn =>
      val accts = unwrapMap(wn).map { (acctN, _) =>
        acctN.value match
          case Value.ByteString(bs) if bs.size == 29 =>
            val hdr = bs.byteOr(0)(0)(_ & 0xff)
            val net = hdr & 0x01
            val isScript = (hdr & 0x10) != 0
            val hash = bs.drop(1)
            (net, isScript, hash)
          case other => fail(s"expected reward account: $other")
      }
      val ord: Ordering[(Int, Boolean, Bytes)] = (a, b) =>
        val n = Integer.compare(a._1, b._1)
        if n != 0 then n
        else if a._2 != b._2 then if a._2 then -1 else 1
        else a._3.compareTo(b._3)
      accts.sorted(using ord).zipWithIndex.collect { case ((_, true, h), ix) =>
        (3, BigInt(ix), h)
      }
    }
    val certifying = field(4).toVector.flatMap { cn =>
      unwrapArr(cn).zipWithIndex.flatMap { (certN, ix) =>
        unwrapArr(certN) match
          case tagN +: credN +: _ =>
            tagN.value match
              case Value.UInt(tag) if tag == 1 || tag == 2 || (tag >= 7 && tag <= 18) =>
                scriptCred(credN).map(h => (2, BigInt(ix), h))
              case _ => None
          case _ => None
      }
    }
    val minting = field(9).toVector.flatMap { mn =>
      val policies = unwrapMap(mn).map { (pn, _) =>
        pn.value match
          case Value.ByteString(p) => p
          case other               => fail(s"expected policy id: $other")
      }
      policies.sorted.zipWithIndex.map { (p, ix) => (1, BigInt(ix), p) }
    }
    val voting = field(19).toVector.flatMap { vn =>
      val voters = unwrapMap(vn).map { (voterN, _) =>
        voterN.value match
          case Value.Arr(Vector(tNode, hNode)) =>
            (tNode.value, hNode.value) match
              case (Value.UInt(tag), Value.ByteString(h)) =>
                val (group, isScript) = tag.toInt match
                  case 0 => (0, false)
                  case 1 => (0, true)
                  case 2 => (1, false)
                  case 3 => (1, true)
                  case 4 => (2, false)
                  case o => fail(s"unknown voter tag: $o")
                (group, isScript, h)
              case other => fail(s"expected voter fields: $other")
          case other => fail(s"expected voter: $other")
      }
      val ord: Ordering[(Int, Boolean, Bytes)] = (a, b) =>
        val g = Integer.compare(a._1, b._1)
        if g != 0 then g
        else if a._2 != b._2 then if a._2 then -1 else 1
        else a._3.compareTo(b._3)
      voters.sorted(using ord).zipWithIndex.collect { case ((_, true, h), ix) =>
        (4, BigInt(ix), h)
      }
    }
    val proposing = field(20).toVector.flatMap { pn =>
      unwrapArr(pn).zipWithIndex.flatMap { (propN, ix) =>
        unwrapArr(propN) match
          case Vector(_, _, actionN, _) =>
            unwrapArr(actionN) match
              case Vector(tNode, _, _, polN) if tNode.value == Value.UInt(0) =>
                polN.value match
                  case Value.ByteString(h) => Some((5, BigInt(ix), h))
                  case _                   => None
              case Vector(tNode, _, polN) if tNode.value == Value.UInt(2) =>
                polN.value match
                  case Value.ByteString(h) => Some((5, BigInt(ix), h))
                  case _                   => None
              case _ => None
          case other => fail(s"expected proposal: $other")
      }
    }
    withdrawing ++ certifying ++ minting ++ voting ++ proposing

  test("getScriptsNeeded matches the transaction body on every recorded Conway transaction"):
    val needs = transactions.map { t =>
      val typed = typedNeeded(decode(t))
      val txId = Blake2b.hash256.hash(t.body).hex
      assertEquals(typed, wireNeeded(t), txId)
      typed
    }
    // the inputs, policies and certificates in an order a mistake would change are crafted
    // (`ConwayUtxowChecksSuite`), as no recorded transaction has them
    val patterns: Vector[(String, Vector[(Int, BigInt, Bytes)] => Boolean)] = Vector(
      "a withdrawal from a script's account" -> (_.exists(_._1 == 3)),
      "a script voter" -> (_.exists(_._1 == 4))
    )
    assertEquals(patterns.collect { case (what, p) if !needs.exists(p) => what }, Vector.empty)

  private def params(major: Int): PParams[Conway] =
    PParams[Conway](ConwayPParams.fromStored(TestLedger.params(major)).toOption.get)

  /** Every set of Conway's languages. */
  private val languageSets: Vector[Set[PlutusLanguage]] =
    PlutusLanguage.values.toSet.subsets().toVector

  private def integrity(c: ConwayTx, pp: PParams[Conway], langs: Set[PlutusLanguage]) =
    ScriptIntegrity.mkScriptIntegrity[Conway, TxLevel.Top](pp, c, langs)(using
      tx,
      summon[AlonzoEraPParams[Conway]],
      tx.witsOf,
      top
    )

  /** A UTXOW predicate's failures, through Conway's injection `inject`, in their order. */
  private def failuresOf[A](test: xyz.kd5ujc.scarab.ledger.rules.Test[A])(
      inject: A => ConwayUtxowPredFailure[Conway]
  ): Vector[ConwayUtxowPredFailure[Conway]] =
    Test.failures(test).toVector.flatMap(_.toNonEmptyVector.toVector).map(inject)

  /** The keys of the witnesses whose signatures fail, as each check reports them. */
  private def invalidKeys(fs: Vector[ConwayUtxowPredFailure[Conway]]): Vector[Bytes] =
    fs.flatMap {
      case ConwayUtxowPredFailure.InvalidWitnessesUTXOW(keys) => keys.toList
      case other => fail(s"not a witness failure: $other")
    }

  test("the corpus has Conway transactions, some with redeemers and some with datums") {
    val txs = transactions.map(decode)
    assert(txs.exists(_.wits.redeemers.entries.nonEmpty))
    assert(txs.exists(_.wits.datums.datums.nonEmpty))
  }

  recordedTest(
    "verified-wits",
    "validateVerifiedWits gives the flat check's recorded verdict on every recorded Conway transaction"
  ) {
    transactions.foreach { t =>
      val c = decode(t)
      val txId = Blake2b.hash256.hash(t.body)
      val judged =
        ShelleyUtxow.validateVerifiedWits[Conway, TxLevel.Top](c, Verdicts.Direct)(using tx, top)
      recordedAs(txId.hex, Vector(xyz.kd5ujc.scarab.ledger.FlatRecording.cell(judged)))
      // every recorded transaction's signatures verify
      assertEquals(
        judged.map(test => invalidKeys(failuresOf(test)(EraUtxoRun.shelleyW))),
        Right(Vector.empty),
        txId.hex
      )
    }
  }

  private def expectedLangViews(
      models: Map[Int, Vector[BigInt]],
      langs: Set[PlutusLanguage]
  ): Bytes =
    def leaf(v: Value): Node = Node(v, Bytes.empty)
    def enc(v: Value): Bytes =
      Cbor.encode(v, Cbor.Limits.Unbounded).fold(e => fail(s"cbor encode: $e"), identity)
    def encInt(n: BigInt): Bytes = enc(if n >= 0 then Value.UInt(n) else Value.NInt(n))
    def viewOf(lang: PlutusLanguage): (Bytes, Bytes) =
      val cm = models.get(lang.id) match
        case None => Bytes(Vector(0xf6.toByte))
        case Some(ps) =>
          if lang == PlutusLanguage.V1 then
            ps.foldLeft(Bytes(Vector(0x9f.toByte)))((acc, p) => acc ++ encInt(p)) ++
              Bytes(Vector(0xff.toByte))
          else enc(Value.Arr(ps.map(p => leaf(if p >= 0 then Value.UInt(p) else Value.NInt(p)))))
      lang match
        case PlutusLanguage.V1 => (enc(Value.ByteString(encInt(0))), enc(Value.ByteString(cm)))
        case _                 => (encInt(lang.id), cm)
    given Ordering[(Bytes, Bytes)] = (a, b) =>
      val t = a._1.compareTo(b._1)
      if t != 0 then t else a._2.compareTo(b._2)
    val shortLex: Ordering[Bytes] =
      (a, b) => if a.size != b.size then Integer.compare(a.size, b.size) else a.compareTo(b)
    val sorted = langs.toVector.map(viewOf).sorted.sortBy(_._1)(using shortLex)
    val header = Bytes(Vector((0xa0 | sorted.size).toByte))
    sorted.foldLeft(header)((acc, kv) => acc ++ kv._1 ++ kv._2)

  test("checkScriptIntegrityHash matches independent CBOR preimages for every set of languages") {
    for t <- transactions do
      val c = decode(t)
      val txId = Blake2b.hash256.hash(t.body)
      val witsFields = Cbor.decode(t.witnesses).fold(e => fail(s"wits cbor: $e"), _.value) match
        case Value.Map(kvs) => kvs
        case other          => fail(s"expected witness map: $other")
      def witsField(k: Int): Option[Node] = witsFields.collectFirst {
        case (kn, v) if kn.value == Value.UInt(k) => v
      }
      val rawRedeemers = witsField(5).map(_.original)
      val rawDatums = witsField(4).flatMap { dn =>
        val nonEmpty = dn.value match
          case Value.Tag(tag, inner) if tag == 258 =>
            inner.value match
              case Value.Arr(xs) => xs.nonEmpty
              case _             => false
          case Value.Arr(xs) => xs.nonEmpty
          case _             => false
        Option.when(nonEmpty)(dn.original)
      }
      for
        major <- Vector(9, 10, 11)
        langs <- languageSets
      do
        val pp = params(major)
        val si = integrity(c, pp, langs)
        val hasIntegrity = rawRedeemers.nonEmpty || rawDatums.nonEmpty || langs.nonEmpty
        val expectedBytes = Option.when(hasIntegrity) {
          val r = rawRedeemers.getOrElse(Bytes(Vector(0xa0.toByte)))
          val d = rawDatums.getOrElse(Bytes.empty)
          r ++ d ++ expectedLangViews(TestLedger.params(major).costModels, langs)
        }
        val expectedHash = expectedBytes.map(Blake2b.hash256.hash)
        val what = s"${txId.hex} at $major with $langs"
        assertEquals(si.map(ScriptIntegrity.originalBytes(_)), expectedBytes, what)
        assertEquals(si.map(ScriptIntegrity.hashScriptIntegrity(_)), expectedHash, what)
        val ours = failuresOf(
          AlonzoUtxow.checkScriptIntegrityHash[Conway, TxLevel.Top](c, pp, si)(using
            tx,
            summon[EraPParams[Conway]],
            summon[xyz.kd5ujc.scarab.ledger.era.Era[Conway]],
            top
          )
        )(EraUtxoRun.alonzoW)
        if expectedHash == c.body.scriptIntegrityHash then assertEquals(ours, Vector.empty, what)
        else if major < 11 then
          ours match
            case Vector(ConwayUtxowPredFailure.PPViewHashesDontMatch(m)) =>
              assertEquals(
                (m.supplied, m.expected),
                (c.body.scriptIntegrityHash, expectedHash),
                what
              )
            case other => fail(s"$what: $other")
        else
          ours match
            case Vector(ConwayUtxowPredFailure.ScriptIntegrityHashMismatch(m, bytes)) =>
              assertEquals(
                (m.supplied, m.expected, bytes),
                (c.body.scriptIntegrityHash, expectedHash, expectedBytes),
                what
              )
            case other => fail(s"$what: $other")
  }

  test("a language view matches independent CBOR encoding, with and without a cost model") {
    val pp = params(9)
    val all = Set(PlutusLanguage.V1, PlutusLanguage.V2, PlutusLanguage.V3)
    val encodedAll = LangDepView.encodeLangViews(all.map(LangDepView.getLanguageView(pp, _)))
    assertEquals(encodedAll, expectedLangViews(TestLedger.params(9).costModels, all))
    assertEquals(LangDepView.encodeLangViews(Set.empty), hex("a0"))
  }

  test("PlutusV1's view keeps the double-bagged tag and the indefinite list") {
    val pp = params(9)
    val v1 = LangDepView.getLanguageView(pp, PlutusLanguage.V1)
    assertEquals(v1.tag, Bytes.fromHex("4100").toOption.get)
    // bytes(9f 01 02 03 ff): the model `[1, 2, 3]` as an indefinite list, wrapped as bytes
    assertEquals(v1.params, Bytes.fromHex("459f010203ff").toOption.get)
    val v3 = LangDepView.getLanguageView(pp, PlutusLanguage.V3)
    assertEquals(
      v3,
      LangDepView(Bytes.fromHex("02").toOption.get, Bytes.fromHex("f6").toOption.get)
    )
  }

  test("a transaction with no redeemers, no datums and no language has no script integrity") {
    val pp = params(9)
    val plain = transactions
      .map(decode)
      .find(c => c.wits.redeemers.entries.isEmpty && c.wits.datums.datums.isEmpty)
    val c = plain.getOrElse(fail("no recorded transaction without redeemers and datums"))
    assertEquals(integrity(c, pp, Set.empty), None)
    assert(integrity(c, pp, Set(PlutusLanguage.V2)).nonEmpty)
  }

  test("babbageMissingScripts: the extraneous, then the missing, beside the reference scripts") {
    val pp = params(9)
    def h(b: Int) = Bytes(Vector.fill(28)(b.toByte))
    val result = failuresOf(
      BabbageUtxow.babbageMissingScripts[Conway](
        pp,
        sNeeded = Set(h(1), h(2), h(3)),
        sRefs = Set(h(2)),
        sReceived = Set(h(1), h(4))
      )
    )(EraUtxoRun.shelleyW)
    assertEquals(
      result.map {
        case ConwayUtxowPredFailure.ExtraneousScriptWitnessesUTXOW(hs) =>
          "extraneous" -> hs.toSortedSet.toSet
        case ConwayUtxowPredFailure.MissingScriptWitnessesUTXOW(hs) =>
          "missing" -> hs.toSortedSet.toSet
        case other => fail(s"not a script witness failure: $other")
      },
      Vector("extraneous" -> Set(h(4)), "missing" -> Set(h(3)))
    )
    assertEquals(
      failuresOf(
        BabbageUtxow.babbageMissingScripts[Conway](pp, Set(h(1), h(2)), Set(h(2)), Set(h(1)))
      )(EraUtxoRun.shelleyW),
      Vector.empty
    )
  }

  test("each era's protocol versions are the ones the flat decoders read it at") {
    import xyz.kd5ujc.scarab.ledger.DecoderVersion
    import xyz.kd5ujc.scarab.ledger.era.Era as EraVersions
    def versions[E <: xyz.kd5ujc.scarab.ledger.state.EraTag](using e: EraVersions[E]) =
      DecoderVersion.Range(e.eraProtVerLow.value, e.eraProtVerHigh.value)
    assertEquals(
      versions[xyz.kd5ujc.scarab.ledger.state.Allegra],
      DecoderVersion.range(xyz.kd5ujc.scarab.protocol.Era.Allegra)
    )
    assertEquals(
      versions[xyz.kd5ujc.scarab.ledger.state.Mary],
      DecoderVersion.range(xyz.kd5ujc.scarab.protocol.Era.Mary)
    )
    assertEquals(
      versions[xyz.kd5ujc.scarab.ledger.state.Babbage],
      DecoderVersion.range(xyz.kd5ujc.scarab.protocol.Era.Babbage)
    )
    assertEquals(versions[Conway], DecoderVersion.range(xyz.kd5ujc.scarab.protocol.Era.Conway))
    assertEquals(
      versions[xyz.kd5ujc.scarab.ledger.state.Dijkstra],
      DecoderVersion.range(xyz.kd5ujc.scarab.protocol.Era.Dijkstra)
    )
  }

  private def hex(s: String): Bytes = Bytes.fromHex(s).toOption.get

  /** Conway's parameters with the cost models `models`, by language tag. */
  private def withModels(models: Map[Int, Vector[BigInt]]): PParams[Conway] =
    PParams[Conway](
      ConwayPParams.fromStored(TestLedger.params(9).copy(costModels = models)).toOption.get
    )

  test("each language's view, with and without its cost model, written out (getLanguageView)") {
    val all =
      withModels(Map(0 -> Vector(1, 2, 3), 1 -> Vector(4, 5, 6, 7), 2 -> Vector(8, -1, 300)))
    val none = withModels(Map.empty)
    def view(pp: PParams[Conway], l: PlutusLanguage) = LangDepView.getLanguageView(pp, l)
    // PlutusV1: the tag serialised twice (`41 00`), the model an indefinite list serialised as bytes
    assertEquals(view(all, PlutusLanguage.V1), LangDepView(hex("4100"), hex("459f010203ff")))
    // a missing model is `null`, serialised as bytes for PlutusV1 (`Alonzo/PParams.hs:571-584`,
    // cardano-ledger f649f975)
    assertEquals(view(none, PlutusLanguage.V1), LangDepView(hex("4100"), hex("41f6")))
    // PlutusV2 and V3: the tag serialised once, the model a definite list
    assertEquals(view(all, PlutusLanguage.V2), LangDepView(hex("01"), hex("8404050607")))
    assertEquals(view(none, PlutusLanguage.V2), LangDepView(hex("01"), hex("f6")))
    assertEquals(view(all, PlutusLanguage.V3), LangDepView(hex("02"), hex("83082019012c")))
    assertEquals(view(none, PlutusLanguage.V3), LangDepView(hex("02"), hex("f6")))
    // the three in one map, in the short-lex order of their tags: V2, V3, then V1's two-byte tag
    assertEquals(
      LangDepView.encodeLangViews(
        Set(PlutusLanguage.V1, PlutusLanguage.V2, PlutusLanguage.V3).map(view(all, _))
      ),
      hex("a3" + "01" + "8404050607" + "02" + "83082019012c" + "4100" + "459f010203ff")
    )
    assertEquals(LangDepView.encodeLangViews(Set.empty), hex("a0"))
  }

  test("cost model integers encode in shortest heads for V1, V2, and V3") {
    // every width of head, each side of its bounds, positive and negative, to the ends of the
    // `Int64` a parameter is
    val bounds = Vector[BigInt](0, 23, 24, 255, 256, 65535, 65536, (BigInt(1) << 32) - 1)
      .flatMap(b => Vector(b, b + 1))
      .appended(BigInt(Long.MaxValue))
    val model: Vector[BigInt] =
      bounds ++ bounds.map(-1 - _) ++ Vector.tabulate(300)(i => BigInt(i) * 997 - 4000)
    val models = Map(0 -> model, 1 -> model, 2 -> model)
    val pp = withModels(models)
    def sha256Prefix(bs: Bytes): String =
      MessageDigest
        .getInstance("SHA-256")
        .digest(bs.toArray)
        .take(8)
        .map(b => f"${b & 0xff}%02x")
        .mkString
    val pinnedDigests: Map[Set[PlutusLanguage], String] = Map(
      Set.empty[PlutusLanguage] -> "c19a797fa1fd590c",
      Set(PlutusLanguage.V1) -> "3f20092c9a55ec72",
      Set(PlutusLanguage.V2) -> "507c041dc4087304",
      Set(PlutusLanguage.V3) -> "95cad6c9e15fa582",
      Set(PlutusLanguage.V4) -> "28aca0b21c23dae4",
      Set(PlutusLanguage.V1, PlutusLanguage.V2) -> "b4cce80d1d90dad9",
      Set(PlutusLanguage.V1, PlutusLanguage.V3) -> "25650f798b9323b1",
      Set(PlutusLanguage.V1, PlutusLanguage.V4) -> "82265af3e5357634",
      Set(PlutusLanguage.V2, PlutusLanguage.V3) -> "445fdd7c8173b681",
      Set(PlutusLanguage.V2, PlutusLanguage.V4) -> "bda589bb3e9ded4a",
      Set(PlutusLanguage.V3, PlutusLanguage.V4) -> "e51a078cbc2f9a9f",
      Set(PlutusLanguage.V1, PlutusLanguage.V2, PlutusLanguage.V3) -> "b52f2caad34fbb69",
      Set(PlutusLanguage.V1, PlutusLanguage.V2, PlutusLanguage.V4) -> "f6469c78d59fe844",
      Set(PlutusLanguage.V1, PlutusLanguage.V3, PlutusLanguage.V4) -> "1b246a64b2e63155",
      Set(PlutusLanguage.V2, PlutusLanguage.V3, PlutusLanguage.V4) -> "2178de1901074725",
      Set(PlutusLanguage.V1, PlutusLanguage.V2, PlutusLanguage.V3, PlutusLanguage.V4) ->
        "64d9ea923a98faea"
    )
    assertEquals(languageSets.toSet, pinnedDigests.keySet)
    languageSets.foreach { langs =>
      val actual = LangDepView.encodeLangViews(langs.map(LangDepView.getLanguageView(pp, _)))
      assertEquals(actual, expectedLangViews(models, langs), langs.toString)
      assertEquals(sha256Prefix(actual), pinnedDigests(langs), langs.toString)
    }
  }

  test("a run's language views are getLanguageView's, for its parameters and for others") {
    val all =
      withModels(Map(0 -> Vector(1, 2, 3), 1 -> Vector(4, 5, 6, 7), 2 -> Vector(8, -1, 300)))
    val other = withModels(Map(1 -> Vector(9)))
    val none = withModels(Map.empty)
    val views = LanguageViews.of(all)
    for
      pp <- Vector(all, other, none, all)
      lang <- PlutusLanguage.values.toVector
    do assertEquals(views.view(pp, lang), LangDepView.getLanguageView(pp, lang), s"$lang")
  }

  test("views of one tag are encoded in their derived order, whatever order the set was built in") {
    // `Set.toList` of the views in the derived (tag, parameters) order, then the stable sort by tag
    // (`Alonzo/PParams.hs:547-548, 587-597`, cardano-ledger f649f975)
    val a = LangDepView(hex("01"), hex("8102"))
    val b = LangDepView(hex("01"), hex("8101"))
    val expected = hex("a2" + "01" + "8101" + "01" + "8102")
    assertEquals(LangDepView.encodeLangViews(Set(a, b)), expected)
    assertEquals(LangDepView.encodeLangViews(Set(b, a)), expected)
    // a shorter tag first, whatever its bytes; and a shorter parameter first among equal tags
    assertEquals(
      LangDepView.encodeLangViews(
        Set(LangDepView(hex("4100"), hex("00")), LangDepView(hex("ff"), hex("00")))
      ),
      hex("a2" + "ff00" + "410000")
    )
    assertEquals(
      LangDepView.encodeLangViews(
        Set(LangDepView(hex("01"), hex("8101")), LangDepView(hex("01"), hex("81")))
      ),
      hex("a2" + "0181" + "018101")
    )
  }
