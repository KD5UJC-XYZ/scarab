// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.fuzz

import xyz.kd5ujc.scarab.ledger.EraDefaultReaders.*
import xyz.kd5ujc.scarab.codec.{Bytes, Cbor, Node, Value}
import xyz.kd5ujc.scarab.ledger.Credential
import xyz.kd5ujc.scarab.ledger.era.{EraTx, EraTxBody, TxLevel}
import xyz.kd5ujc.scarab.ledger.era.allegra.{
  AllegraTimelock,
  AllegraTx,
  AllegraTxBody,
  AllegraTxWits
}
import xyz.kd5ujc.scarab.ledger.era.alonzo.{AlonzoTx, AlonzoTxBody}
import xyz.kd5ujc.scarab.ledger.era.babbage.{BabbageTx, BabbageTxBody}
import xyz.kd5ujc.scarab.ledger.era.conway.{ConwayTx, ConwayTxBody}
import xyz.kd5ujc.scarab.ledger.era.mary.{MaryTimelock, MaryTx, MaryTxBody, MaryTxWits}
import xyz.kd5ujc.scarab.ledger.era.shelley.{ShelleyTx, ShelleyTxBody}
import xyz.kd5ujc.scarab.ledger.rules.Convert
import xyz.kd5ujc.scarab.ledger.state.EraTag
import xyz.kd5ujc.scarab.protocol.{Era, HfcHeader, StateLayout}
import munit.ScalaCheckSuite
import org.scalacheck.Gen
import org.scalacheck.Prop.forAll

/** Corpus guards check seed acceptance and allocation bounds. Generated properties exercise
  * alternate wire forms independently of the mutation corpus.
  */
class GuardSuite extends ScalaCheckSuite:
  private val unknownEra = Gen.choose(HfcHeader.DijkstraIndex + 1, 23)

  private def leiosLikelihood(weight: String): Bytes =
    val original = Bytes.wrap(
      java.nio.file.Files.readAllBytes(
        java.nio.file.Path.of("fixtures/leios/state-w49/conway-197/state")
      )
    )
    val sample = "fa40eba34c"
    assert(original.hex.contains(sample), "the fixture must contain the likelihood sample")
    Bytes
      .fromHex(original.hex.replaceFirst(sample, s"fa$weight"))
      .fold(e => fail(e.toString), identity)

  for (name, weight) <- Vector(
      "NaN" -> "7fc00000",
      "positive infinity" -> "7f800000",
      "negative infinity" -> "ff800000"
    )
  do
    test(s"Leios state fuzzing preserves a $name likelihood without numeric equality") {
      import xyz.kd5ujc.scarab.protocol.StateLayout
      import xyz.kd5ujc.scarab.storage.haskell.state.HaskellLedgerFile

      val bytes = leiosLikelihood(weight)
      val file = HaskellLedgerFile
        .decode(bytes, StateLayout.Leios)
        .fold(e => fail(e.render), identity)
      assertEquals(HaskellLedgerFile.encode(file, StateLayout.Leios), Right(bytes))
      val target = Targets.all.find(_.name == "leios-state").getOrElse(fail("missing target"))
      target.check(new Input(bytes.toArray))
    }

  test("Leios state fuzzing accepts the signaling NaN likelihood found by seed 2") {
    import xyz.kd5ujc.scarab.protocol.StateLayout
    import xyz.kd5ujc.scarab.storage.haskell.state.HaskellLedgerFile

    val bytes = leiosLikelihood("7fa2c7ed")
    assert(HaskellLedgerFile.decode(bytes, StateLayout.Leios).isRight)
    val target = Targets.all.find(_.name == "leios-state").getOrElse(fail("missing target"))
    target.check(new Input(bytes.toArray))
  }

  private def checkUnknownEnvelope(era: Int, payload: Bytes, value: Value): Bytes =
    val envelope = Bytes.wrap(Array(((4 << 5) | 2).toByte, era.toByte)) ++ payload
    val header = HfcHeader.decode(envelope).fold(e => fail(e.toString), identity)
    assertEquals(header, HfcHeader.Unrecognised(BigInt(era), payload))
    assertEquals(Cbor.decode(payload).map(_.value), Right(value))
    val target =
      Targets.all.find(_.name == "leios-header-envelope").getOrElse(fail("missing target"))
    val input = new Input(envelope.toArray)
    Probe.run(target.name, input)(target.check(input))
    HfcHeader.encode(header).fold(e => fail(e.toString), identity)

  property("generated padded tags and integers preserve their values through envelope encoding") {
    forAll(unknownEra, Gen.chooseNum(0, Int.MaxValue), Gen.chooseNum(0, Int.MaxValue)) {
      (era, tag, number) =>
        val payload = Bytes.wrap(Mutate.head8(6, tag.toLong) ++ Mutate.head8(0, number.toLong))
        val value = Value.Tag(BigInt(tag), Node(Value.UInt(BigInt(number)), Bytes.empty))
        val encoded = checkUnknownEnvelope(era, payload, value)
        assert(encoded.size < payload.size + 2)
    }
  }

  // Lengths from the first extended CBOR head through the envelope's item budget: both
  // indefinite and definite container heads occupy two bytes, so canonicalization cannot shrink.
  private def containerEntries(map: Boolean): Gen[List[Int]] =
    Gen
      .choose(24, 30)
      .flatMap(size => Gen.listOfN(size * (if map then 2 else 1), Gen.choose(0, 23)))

  property("generated indefinite arrays retain values when canonicalization keeps the size") {
    forAll(unknownEra, containerEntries(map = false)) { (era, entries) =>
      val payload = Bytes.wrap(((((4 << 5) | 31) :: entries) :+ 255).map(_.toByte).toArray)
      val value = Value.Arr(entries.map(n => Node(Value.UInt(BigInt(n)), Bytes.empty)).toVector)
      val encoded = checkUnknownEnvelope(era, payload, value)
      assertEquals(encoded.size, payload.size + 2)
      assertNotEquals(encoded.drop(2), payload)
    }
  }

  property("generated indefinite maps retain entries when canonicalization keeps the size") {
    forAll(unknownEra, containerEntries(map = true)) { (era, entries) =>
      val payload = Bytes.wrap(((((5 << 5) | 31) :: entries) :+ 255).map(_.toByte).toArray)
      val nodes = entries.map(n => Node(Value.UInt(BigInt(n)), Bytes.empty))
      val value = Value.Map(
        nodes
          .zip(nodes.drop(1))
          .zipWithIndex
          .collect {
            case (pair, index) if index % 2 == 0 => pair
          }
          .toVector
      )
      val encoded = checkUnknownEnvelope(era, payload, value)
      assertEquals(encoded.size, payload.size + 2)
      assertNotEquals(encoded.drop(2), payload)
    }
  }

  test("early-era whole transactions have nonempty inputs and outputs decoded in their era") {
    for era <- Vector(Era.Shelley, Era.Allegra, Era.Mary) do
      val seeds = Corpus.transactionsOf(era)
      assert(seeds.nonEmpty, s"$era needs valid whole-transaction seeds")
      seeds.foreach { seed =>
        val bytes = Bytes.fromArray(seed)
        Cbor.decode(bytes).fold(e => fail(e.toString), _.value) match
          case Value.Arr(fields) => assertEquals(fields.size, 3, s"$era original envelope")
          case other             => fail(s"$era transaction is not an array: $other")
        assertEquals(
          Corpus.asTransaction(bytes, Era.Alonzo),
          None,
          s"$era is not a four-field transaction"
        )
        val parts = Corpus
          .asTransaction(bytes, era)
          .getOrElse(fail(s"$era seed is not a whole transaction"))
        val layout = StateLayout.Node11_1
        def check[E <: EraTag](tx: xyz.kd5ujc.scarab.ledger.era.Tx[TxLevel.Top, E])(using
            x: EraTx[E]
        ): Unit =
          given x.bodyOf.Level[TxLevel.Top] = x.bodyOf.top
          val body = x.body[TxLevel.Top](tx)
          assert(x.bodyOf.inputs[TxLevel.Top](body).nonEmpty, s"$era seed has no inputs")
          assert(x.bodyOf.outputs[TxLevel.Top](body).nonEmpty, s"$era seed has no outputs")
        era match
          case Era.Shelley =>
            check[xyz.kd5ujc.scarab.ledger.state.Shelley](
              ShelleyTx.decode(parts, layout).fold(e => fail(s"$era seed: $e"), identity)
            )(using EraTx.shelley)
          case Era.Allegra =>
            check[xyz.kd5ujc.scarab.ledger.state.Allegra](
              AllegraTx.decode(parts, layout).fold(e => fail(s"$era seed: $e"), identity)
            )(using EraTx.allegra)
          case Era.Mary =>
            check[xyz.kd5ujc.scarab.ledger.state.Mary](
              MaryTx.decode(parts, layout).fold(e => fail(s"$era seed: $e"), identity)
            )(using EraTx.mary)
          case _ => fail(s"unexpected early era: $era")
      }
  }

  test("every era's transaction-body corpus includes both sides of the pool metadata hash limit") {
    val layout = StateLayout.Node11_1
    for era <- Vector(Era.Shelley, Era.Allegra, Era.Mary, Era.Alonzo, Era.Babbage, Era.Conway) do
      def metaBytes[E <: EraTag](
          body: xyz.kd5ujc.scarab.ledger.era.TxBody[TxLevel.Top, E]
      )(using b: EraTxBody[E]): Vector[Bytes] =
        given b.Level[TxLevel.Top] = b.top
        b.certs[TxLevel.Top](body)
          .flatMap(c => b.certsOf.getRegPoolTxCert(c))
          .flatMap(_.metadata.map(_.bytes))
      val sizes = Corpus
        .txBodies(era)
        .flatMap { raw =>
          val bs = Bytes.fromArray(raw)
          val metas = era match
            case Era.Shelley =>
              ShelleyTxBody
                .decode(bs, layout)
                .toOption
                .toVector
                .flatMap(
                  metaBytes[xyz.kd5ujc.scarab.ledger.state.Shelley](_)(using EraTxBody.shelley)
                )
            case Era.Allegra =>
              AllegraTxBody
                .decode(bs, layout)
                .toOption
                .toVector
                .flatMap(
                  metaBytes[xyz.kd5ujc.scarab.ledger.state.Allegra](_)(using EraTxBody.allegra)
                )
            case Era.Mary =>
              MaryTxBody
                .decode(bs, layout)
                .toOption
                .toVector
                .flatMap(metaBytes[xyz.kd5ujc.scarab.ledger.state.Mary](_)(using EraTxBody.mary))
            case Era.Alonzo =>
              AlonzoTxBody
                .decode(bs, layout)
                .toOption
                .toVector
                .flatMap(
                  metaBytes[xyz.kd5ujc.scarab.ledger.state.Alonzo](_)(using EraTxBody.alonzo)
                )
            case Era.Babbage =>
              BabbageTxBody
                .decode(bs, layout)
                .toOption
                .toVector
                .flatMap(
                  metaBytes[xyz.kd5ujc.scarab.ledger.state.Babbage](_)(using EraTxBody.babbage)
                )
            case Era.Conway =>
              ConwayTxBody
                .decode(bs, layout)
                .toOption
                .toVector
                .flatMap(
                  metaBytes[xyz.kd5ujc.scarab.ledger.state.Conway](_)(using EraTxBody.conway)
                )
            case Era.Byron | Era.Dijkstra => Vector.empty
          metas.flatMap { encoded =>
            Cbor
              .decode(encoded)
              .toOption
              .toVector
              .flatMap(_.value match
                case Value.Arr(Vector(_, hash)) =>
                  hash.value match
                    case Value.ByteString(bytes) => Vector(bytes.size)
                    case _                       => Vector.empty
                case _ => Vector.empty)
          }
        }
        .toSet
      assert(sizes.contains(32) && sizes.contains(33), s"$era pool metadata fuzz seeds: $sizes")
  }

  test(
    "the certificate targets' seeds hold the recorded unregistrations of a key's and a script's credential"
  ) {
    def hash(h: String) = Bytes.fromHex(h).fold(e => fail(e.toString), identity)
    val layout = StateLayout.Node11_1
    for era <- Vector(Era.Shelley, Era.Allegra, Era.Mary) do
      val unregistered = Corpus.recordedUnregistrations
        .flatMap { list =>
          val raw = Targets.EarlyEras.base ++ Bytes.fromArray(list)
          era match
            case Era.Shelley =>
              ShelleyTxBody
                .decode(raw, layout)
                .fold(
                  e => fail(s"$era: $e"),
                  b =>
                    EraTxBody.shelley
                      .certs[TxLevel.Top](b)(using EraTxBody.shelley.top)
                      .flatMap(EraTxBody.shelley.certsOf.getUnRegTxCert)
                )
            case Era.Allegra =>
              AllegraTxBody
                .decode(raw, layout)
                .fold(
                  e => fail(s"$era: $e"),
                  b =>
                    EraTxBody.allegra
                      .certs[TxLevel.Top](b)(using EraTxBody.allegra.top)
                      .flatMap(EraTxBody.allegra.certsOf.getUnRegTxCert)
                )
            case Era.Mary =>
              MaryTxBody
                .decode(raw, layout)
                .fold(
                  e => fail(s"$era: $e"),
                  b =>
                    EraTxBody.mary
                      .certs[TxLevel.Top](b)(using EraTxBody.mary.top)
                      .flatMap(EraTxBody.mary.certsOf.getUnRegTxCert)
                )
            case _ => Vector.empty
        }
        .map(Convert.back)
      assertEquals(
        unregistered.toSet,
        Set(
          Credential.Key(hash("aa435a0bfc18164001791d78c56af1a6e15848b9e6d59bd9cb9a8c3a")),
          Credential.Key(hash("a3f0bddda4666031388ce8dddda3f75125c1e3f1762c9283db62e58d")),
          Credential.Script(hash("ae6ec5b9ded8ddbe1d0c1aaef68853e42ef8eb270b16df8be4874731"))
        ),
        s"$era"
      )
    for name <- Vector("shelley-tx-certs", "allegra-tx-certs", "mary-tx-certs") do
      val seeds = Targets.all.find(_.name == name).getOrElse(fail(s"missing $name")).corpus()
      Corpus.recordedUnregistrations.foreach(u =>
        assert(seeds.exists(_.sameElements(u)), s"$name lacks a recorded unregistration")
      )
  }

  test("Allegra's and Mary's targets have accepted seeds of the forms they name") {
    import xyz.kd5ujc.scarab.ledger.era.allegra.AllegraTxAuxData
    import xyz.kd5ujc.scarab.ledger.era.mary.MaryTxAuxData
    val layout = StateLayout.Node11_1
    def seeds(name: String) =
      Targets.all
        .find(_.name == name)
        .getOrElse(fail(s"missing $name"))
        .corpus()
        .map(Bytes.fromArray)
    val early = Targets.EarlyEras
    // a multi-asset value in an output, and a mint
    assert(
      seeds("mary-tx-value").exists(v =>
        MaryTxBody
          .decode(early.beforeValue ++ v ++ early.afterValue, layout)
          .exists(b =>
            EraTxBody.mary
              .outputs[TxLevel.Top](b)(using EraTxBody.mary.top)
              .exists(o => xyz.kd5ujc.scarab.ledger.era.EraTxOut.mary.value(o).assets.nonEmpty)
          )
      ),
      "no accepted multi-asset value"
    )
    assert(
      seeds("mary-tx-mint").exists(m =>
        MaryTxBody
          .decode(early.mintBase ++ m, layout)
          .exists(b => EraTxBody.mary.mint[TxLevel.Top](b)(using EraTxBody.mary.top).nonEmpty)
      ),
      "no accepted mint"
    )
    // a witness set with a time-lock script of each of the six forms, and native scripts in the
    // array form of auxiliary data
    assert(
      seeds("allegra-tx-witnesses").exists(w =>
        AllegraTxWits
          .decode(w)
          .exists(_.scripts.values.map(s => AllegraTimelock.rep(s).script.ordinal).toSet.size == 6)
      ),
      "Allegra: no accepted witness set with a time-lock script of each form"
    )
    assert(
      seeds("mary-tx-witnesses").exists(w =>
        MaryTxWits
          .decode(w)
          .exists(_.scripts.values.map(s => MaryTimelock.rep(s).script.ordinal).toSet.size == 6)
      ),
      "Mary: no accepted witness set with a time-lock script of each form"
    )
    assert(
      seeds("allegra-tx-aux").exists(a =>
        AllegraTxAuxData.decode(a).exists(_.rep.nativeScripts.nonEmpty)
      ),
      "Allegra: no accepted auxiliary data with a native script"
    )
    assert(
      seeds("mary-tx-aux").exists(a =>
        MaryTxAuxData.decode(a).exists(_.rep.nativeScripts.nonEmpty)
      ),
      "Mary: no accepted auxiliary data with a native script"
    )
  }

  /** Whether target `name` accepts `seed`: both decoders read it, alike field by field. */
  private def accepts(name: String, seed: Array[Byte]): Boolean =
    val t = Targets.all.find(_.name == name).getOrElse(fail(s"missing $name"))
    val before = Option(Targets.accepted.get(name)).fold(0L)(_.sum())
    t.check(new Input(seed))
    Option(Targets.accepted.get(name)).fold(0L)(_.sum()) > before

  private def corpusOf(name: String): Vector[Array[Byte]] =
    Targets.all.find(_.name == name).getOrElse(fail(s"missing $name")).corpus()

  test("the early eras' transactions with detached records reach the in-block comparison") {
    for era <- Vector(Era.Shelley, Era.Allegra, Era.Mary) do
      val prefix = era.toString.toLowerCase
      val detached = Corpus
        .referenceCases(era, Corpus.CaseKind.Transaction)
        .filter(c => c.accepted && c.name.contains("detached"))
      val names = detached.map(_.name).toSet
      assert(names.contains(s"$prefix transaction detached records"), s"$era: $names")
      if era != Era.Shelley then
        assert(names.contains(s"$prefix transaction detached records and auxiliary data"), s"$era")
      val seeds = corpusOf(s"$prefix-tx-whole-in-block")
      detached.foreach { c =>
        assert(seeds.exists(_.sameElements(c.bytes)), s"$era ${c.name}: not a seed")
        assert(
          Corpus.asTransaction(Bytes.fromArray(c.bytes), era).isDefined,
          s"${c.name}: not split"
        )
        assert(accepts(s"$prefix-tx-whole-in-block", c.bytes), s"${c.name}: not compared")
      }
  }

  test(
    "the block-tx-verdict targets seed every body and whole transaction of the reference's corpora, and read each whole one the reference accepts"
  ) {
    import cats.syntax.all.*
    import xyz.kd5ujc.scarab.ledger.ReferenceCorpus
    // the ledger's inventory, loaded apart from the seeds
    val typed = ReferenceCorpus.Corpus.values.toVector
      .flatTraverse(ReferenceCorpus.load)
      .fold(e => fail(e.toString), identity)
    val eras = Vector(Era.Shelley, Era.Allegra, Era.Mary, Era.Alonzo, Era.Babbage, Era.Conway)
    val (unseeded, unread) = eras.foldMap { era =>
      val name = s"block-tx-verdict-${era.toString.toLowerCase}"
      val seeds = corpusOf(name)
      def seeded(bytes: Array[Byte]) = seeds.exists(_.sameElements(bytes))
      val rows = typed.filter(_.era == era)
      val unseeded = rows.flatMap(r =>
        r.kind match
          case ReferenceCorpus.Kind.Body =>
            Option.unless(seeded(Corpus.aroundBody(era)(r.raw.toArray)))(s"$name: ${r.id}")
          case ReferenceCorpus.Kind.Transaction =>
            Option.unless(seeded(r.raw.toArray))(s"$name: ${r.id}")
          case ReferenceCorpus.Kind.Witnesses => None
      ) ++
        Corpus
          .referenceCases(era, Corpus.CaseKind.Body)
          .flatMap(c =>
            Option.unless(seeded(Corpus.aroundBody(era)(c.bytes)))(s"$name: ${c.name}")
          ) ++
        Corpus
          .referenceCases(era, Corpus.CaseKind.Transaction)
          .flatMap(c => Option.unless(seeded(c.bytes))(s"$name: ${c.name}"))
      val accepted =
        rows
          .filter(r => r.accepted && r.kind == ReferenceCorpus.Kind.Transaction)
          .map(r => r.id -> r.raw.toArray) ++
          Corpus
            .referenceCases(era, Corpus.CaseKind.Transaction)
            .filter(_.accepted)
            .map(c => c.name -> c.bytes)
      val unread = accepted.collect { case (id, bytes) if !accepts(name, bytes) => s"$name: $id" }
      (unseeded, unread)
    }
    assertEquals(unseeded, Vector.empty[String], "rows of the corpora that are no seed")
    assertEquals(
      unread,
      Vector.empty[String],
      "transactions the reference accepts that are not read"
    )
  }

  test("the Dijkstra block-tx-verdict target reads a seed with the block decoder of every build") {
    val name = "block-tx-verdict-dijkstra"
    val target = Targets.all.find(_.name == name).getOrElse(fail(s"missing $name"))
    val builds = xyz.kd5ujc.scarab.protocol.ReferenceBuild.values.toVector
    // the counters are the process's, so a fuzz run before this test may have moved them already
    def read(build: xyz.kd5ujc.scarab.protocol.ReferenceBuild): Long =
      Option(Targets.accepted.get(s"$name $build")).fold(0L)(_.sum())
    val before = builds.map(b => b -> read(b)).toMap
    target.corpus().foreach(seed => target.check(new Input(seed)))
    builds.foreach { build =>
      assert(read(build) > before(build), s"$name: no seed is read by the block decoder of $build")
    }
  }

  test("each early era's block target has an accepted block with transactions, and detached ones") {
    for (era, tag) <- Vector(Era.Shelley -> 0x02, Era.Allegra -> 0x03, Era.Mary -> 0x04) do
      val name = s"${era.toString.toLowerCase}-block-body"
      val seeds = corpusOf(name)
      assert(
        seeds.exists(b =>
          xyz.kd5ujc.scarab.ledger.Block.decodeShelley(Bytes.fromArray(b)).toOption.exists {
            case s: xyz.kd5ujc.scarab.ledger.Block.Shelley =>
              s.era == era && s.transactions.nonEmpty
            case _ => false
          } && accepts(name, b)
        ),
        s"$era: no accepted block with a transaction"
      )
      // the reference's recorded block bodies, those with detached records among them, after a
      // recorded header: each accepted, its hash and size those of its own segments
      val recorded = Corpus.referenceBlocks(era, tag.toByte)
      assert(recorded.nonEmpty, s"$era: no recorded block body")
      recorded.foreach(b =>
        assert(seeds.exists(_.sameElements(b)), s"$era: a recorded block body is not a seed")
      )
      val detached = Corpus
        .referenceCases(era, Corpus.CaseKind.BlockBody)
        .zip(recorded)
        .filter((c, _) => c.name.contains("detached"))
      assert(detached.nonEmpty, s"$era: no recorded block body with detached records")
      detached.foreach((c, b) => assert(accepts(name, b), s"$era ${c.name}: not accepted"))
  }

  test("every target accepts a seed from its corpus in this run") {
    val cold = Targets.all
      .filter { t =>
        val before = Option(Targets.accepted.get(t.name)).fold(0L)(_.sum())
        t.corpus().foreach(c => Probe.run(t.name, new Input(c))(t.check(new Input(c))))
        val after = Option(Targets.accepted.get(t.name)).fold(0L)(_.sum())
        after == before
      }
      .map(_.name)
    assertEquals(cold, Vector.empty, "targets that accepted none of their seeds in this run")
  }

  test("the integer-multiplication seeds reach each method of the dispatch") {
    import xyz.kd5ujc.scarab.uplc.builtin.core.Multiplication.Method
    val target =
      Targets.all.find(_.name == "integer-multiplication").getOrElse(fail("missing target"))
    val reached = target.corpus().map(IntegerTargets.method).map {
      case Method.Library         => "library"
      case Method.Pieces(_, _, _) => "pieces"
      case Method.Transform(_)    => "transform"
    }
    assertEquals(
      reached.toSet,
      Set("library", "pieces", "transform"),
      "the methods the seeds reach"
    )
  }

  test("the integer-division seeds reach each method of the dispatch") {
    import xyz.kd5ujc.scarab.uplc.builtin.core.Division.Method
    val target = Targets.all.find(_.name == "integer-division").getOrElse(fail("missing target"))
    val reached = target.corpus().flatMap(DivisionTargets.dispatched).map {
      case Method.Library  => "library"
      case Method.Limbs(_) => "limbs"
    }
    assertEquals(reached.toSet, Set("library", "limbs"), "the methods the seeds reach")
  }

  test(
    "integer-multiplication: a payload of 65,536 bytes split at 0x8000 is two halves, compared"
  ) {
    val in = IntegerTargets.halfSplit
    assertEquals(in.length - 4, 65536, "the payload's length")
    assertEquals(in(2) & 0xff, 0x80, "the split's high byte")
    assertEquals(in(3) & 0xff, 0, "the split's low byte")
    assertEquals(IntegerTargets.operandBytes(in), (32768, 32768), "the operands' lengths")
    assertEquals(IntegerTargets.compares(in), true, "the transform route's comparison ran")
  }

  test("generic engine targets accept exact upstream ChainSync and BlockFetch mock-domain seeds") {
    for name <- Vector("chainsync-engine-opaque", "blockfetch-engine-opaque") do
      val target = Targets.all.find(_.name == name).getOrElse(fail(s"missing $name target"))
      val before = Option(Targets.accepted.get(name)).fold(0L)(_.sum())
      target.corpus().foreach { bytes =>
        val input = new Input(bytes)
        Probe.run(name, input)(target.check(input))
      }
      val after = Option(Targets.accepted.get(name)).fold(0L)(_.sum())
      assert(after > before, s"pinned upstream fixture seeds were not accepted by $name")
  }

  test("previously missing imported CDDL modules supply every constructor without dropped seeds") {
    val rules = Vector(
      "chainsync-header:header" -> (0 to 7).toSet,
      "leios-fetch:leiosBlockFetchMessage" -> (0 to 4).toSet,
      "leios-notify:leiosNotifyMessage" -> (0 to 7).toSet
    )
    rules.foreach { (rule, expected) =>
      val samples = Corpus.sampled(rule, count = 120)
      assertEquals(samples.size, 120, rule)
      val tags = samples.map { bytes =>
        Cbor.decode(Bytes.fromArray(bytes)).fold(e => fail(e.toString), identity).value match
          case Value.Arr(fields) =>
            fields.headOption.map(_.value) match
              case Some(Value.UInt(tag)) => tag.toInt
              case other                 => fail(s"$rule has no constructor tag: $other")
          case other => fail(s"$rule is not an array: $other")
      }.toSet
      assertEquals(tags, expected, rule)
    }
  }

  test("unknown modules, missing rules and unsupported standalone groups fail the seed gate") {
    Vector("missing:rule", "conway:missing_rule", "conway:pool_params").foreach { rule =>
      intercept[munit.FailException](Corpus.sampled(rule, count = 4))
    }
    assertEquals(Corpus.sampled("conway:transaction_input", count = 4).size, 4)
  }

  private def hex(s: String): Input = new Input(
    Bytes.fromHex(s).fold(e => fail(e.toString), _.toArray)
  )

  test(
    "wide snapshot tables keep the fuzz round-trip property within its linear allocation budget"
  ) {
    val target =
      Targets.all.find(_.name == "snapshot-tables").getOrElse(fail("snapshot-tables target"))
    target.corpus()
    val entry = Array[Byte](0x58, 0x22) ++ Array.fill[Byte](34)(0) ++ Array[Byte](0x41, 0)
    val bytes =
      Array[Byte](0x81.toByte, 0xbf.toByte) ++ Array.fill(4096)(entry).flatten ++ Array[Byte](
        0xff.toByte
      )
    target.check(new Input(bytes))
  }

  private def muxStream: Target =
    Targets.all.find(_.name == "mux-stream").getOrElse(fail("mux-stream target"))

  test("many small mux frames keep the mux-stream round trip within its linear allocation budget") {
    // the shape that nightly seed 20751332 found (800,016 bytes before shrinking): `00 82`
    // repeated, 5,797 frames of 138 bytes with header 00820082 0082 0082, cut 1 and 16 bytes at a time
    val bytes = Array.fill(400008)(Array[Byte](0x00, 0x82.toByte)).flatten
    muxStream.check(new Input(bytes))
  }

  test("mux frames of 4096 bytes fed a byte at a time stay within the linear allocation budget") {
    // every byte of the first header is 0 modulo 23, so the target feeds the stream a byte at a time
    val first = Array[Byte](0, 0, 0, 0, 0, 0, 0, 0xfd.toByte) ++ Array.fill[Byte](253)(1)
    val frame = Array[Byte](0, 0, 0, 0, 0, 0, 0x10, 0) ++ Array.fill[Byte](4096)(1)
    muxStream.check(new Input(first ++ Array.fill(64)(frame).flatten))
  }

  /** Short inputs whose heads declare 2^60 (or 2^63, 2^32) elements or bytes, alone and nested. */
  private val declaring: Vector[Input] =
    val counts = Vector(
      "1000000000000000",
      "ffffffffffffffff",
      "0000000100000000",
      "7fffffffffffffff",
      "00000000ffffffff"
    )
    for
      c <- counts
      major <- 2 to 6
      prefix <- Vector(
        "",
        "82",
        "8200",
        "83010a",
        "8200a1",
        "d818",
        "d9010280",
        "9f",
        "c2",
        "8280",
        "bf00"
      )
    yield hex(prefix + "%02x".format((major << 5) | 27) + c)

  test(
    "a short input declaring 2^60 elements or bytes fails fast, without allocating, in every decoder"
  ) {
    val limit = 4L * 1024 * 1024
    // two rounds: the first loads the classes of each refusal; each target's own probe still bounds
    // it by the input's size, so a target builds its once-only state outside its probe
    (1 to 2).foreach { round =>
      for t <- Targets.all; in <- declaring do
        if round == 1 then Probe.run(t.name, in, Long.MaxValue)(t.check(in))
        else Probe.run(t.name, in, limit)(t.check(in))
    }
  }

  test(
    "every head in the seeds, rewritten to declare 2^60, 2^32 or 2^31 items, is refused without allocating"
  ) {
    Targets.all.foreach { t =>
      val seeds = t.corpus().sortBy(_.length).take(6)
      seeds.foreach { s =>
        for v <- Seq(1L << 60, 1L << 32, 1L << 31, 0x7fffffffL); m <- Mutate.inflated(s, v, 25) do
          val in = new Input(m)
          Probe.run(t.name, in)(t.check(in))
      }
    }
  }

  test(
    "auxiliary fuzz seeds reach the public transaction decoder with accepted and refused envelopes"
  ) {
    for era <- Vector(Era.Shelley, Era.Allegra, Era.Mary, Era.Alonzo, Era.Babbage, Era.Conway) do
      val seeds = Corpus.auxiliaryTransactions(era)
      assert(seeds.nonEmpty)
      val parts = seeds.map(bytes =>
        Corpus
          .asTransaction(Bytes.fromArray(bytes), era)
          .getOrElse(fail(s"auxiliary seed lost its transaction envelope: $era"))
      )
      assert(parts.forall(_.auxiliaryData.nonEmpty))
      val layout = StateLayout.Node11_1
      val verdicts = parts.map { p =>
        era match
          case Era.Shelley => ShelleyTx.decode(p, layout)
          case Era.Allegra => AllegraTx.decode(p, layout)
          case Era.Mary    => MaryTx.decode(p, layout)
          case Era.Alonzo  => AlonzoTx.decode(p, layout)
          case Era.Babbage => BabbageTx.decode(p, layout)
          case Era.Conway  => ConwayTx.decode(p, layout)
          case _           => fail(s"unexpected era: $era")
      }
      assert(verdicts.exists(_.isRight), s"$era has no accepted auxiliary seeds")
      assert(verdicts.exists(_.isLeft), s"$era has no refused auxiliary seeds")
  }
