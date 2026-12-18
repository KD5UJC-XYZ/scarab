// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.consensus

import xyz.kd5ujc.scarab.node.RecordedLeiosSetup
import io.circe.{Decoder, Json, parser}
import java.nio.file.{Files, Path}
import scala.jdk.CollectionConverters.*
import xyz.kd5ujc.scarab.codec.{Bytes, Rational}
import xyz.kd5ujc.scarab.consensus.state.{ChainDepState, ProtocolState}
import xyz.kd5ujc.scarab.crypto.Blake2b
import xyz.kd5ujc.scarab.crypto.vrf.PraosLeaderThreshold
import xyz.kd5ujc.scarab.crypto.kes.Sum6Kes
import xyz.kd5ujc.scarab.crypto.vrf.PraosVrfCertificate as Vrf
import xyz.kd5ujc.scarab.ledger.{Header, Praos2Defect, ProviderDefect, Verdicts}
import xyz.kd5ujc.scarab.ledger.{
  EnvelopeError,
  LeiosHeader,
  Nonce,
  OCertError,
  Praos2Error,
  PraosError
}
import xyz.kd5ujc.scarab.ledger.state.{
  BlockIssuer,
  BlockNo,
  EpochNo,
  KeyHash,
  ProtVer,
  SlotNo,
  StakePool,
  VRFVerKeyHash,
  Word64,
  WithOrigin
}
import xyz.kd5ujc.scarab.node.read.ChainRead.given
import xyz.kd5ujc.scarab.node.read.InEra
import xyz.kd5ujc.scarab.protocol.{Era, HfcHeader}
import xyz.kd5ujc.scarab.protocol.LeiosWord.{Word16, Word32}

/** Historical W44 native validateHeader/tickHeaderState at consensus 2416493b. The test supplies
  * W44's header identity and forecast to the protocol rules under test. It compares all recorded
  * native states and refusal arguments. The live W49 header identity has a separate chain capture
  * in `fixtures/leios/testnet-w49`.
  */
class Praos2ReferenceSuite extends munit.FunSuite:
  private val source = Path.of("fixtures/leios/testnet")
  private val setup = RecordedLeiosSetup
    .fromConfigFile(source.resolve("config/config.json"))
    .fold(e => fail(e.message), identity)
  private val pools = setup.mirrorStart
    .ledger(None)
    .toOption
    .flatten
    .fold(fail("genesis ledger unavailable")) { case InEra.Of(_, ledger) =>
      ledger.leaderPools(nextEpoch = false)
    }
  private def word16(n: Int): Word16 = Word16.from(n).fold(e => fail(e.toString), identity)
  private def word32(n: Long): Word32 = Word32.from(n).fold(e => fail(e.toString), identity)
  private val view = Praos2.LedgerView(
    pools.stake.map { (id, amount) =>
      poolId(id) -> Praos2.PoolStake(
        Rational(amount, pools.total),
        vrfHash(pools.vrf.getOrElse(id, fail("missing genesis VRF key")))
      )
    },
    word16(1100),
    word32(90112),
    ProtVer(Word64.fromUnsigned(12), Word64.zero),
    word32(1000),
    word32(4000),
    word32(7000),
    word32(40000),
    word32(260000),
    Praos2.CommitteeSeats.Seated(xyz.kd5ujc.scarab.ledger.state.LeiosCommittee.empty),
    xyz.kd5ujc.scarab.codec.Rational.zero
  )
  private val config = Praos2.Config(
    setup.praos,
    Word64.fromUnsigned(12),
    Praos2.EpochInfo.fromGeometry(setup.praos.geometry)
  )
  private val initial = ProtocolState.initial(Era.Conway, setup.identity.shelleyGenesis).dep match
    case ChainDepState.Praos(p) => Praos2.ChainState(None, Praos2.State(p, None))
    case other                  => fail(s"unexpected initial protocol: $other")

  private val headers = Files
    .readAllLines(source.resolve("headers-from-origin.tsv"))
    .asScala
    .filter(l => l.nonEmpty && !l.startsWith("#"))
    .toVector
    .map { line =>
      val columns = line.split('\t')
      val envelope = Bytes.fromHex(columns(4)).fold(e => fail(e.message), identity)
      HfcHeader.decode(envelope) match
        case Right(HfcHeader.Dijkstra(raw)) =>
          val h = historicalHeader(raw)
          assertEquals(h.hash.hex, columns(3), s"recorded W44 header at slot ${columns(2)}")
          h
        case other => fail(s"unexpected header: $other")
    }

  private def nonce(n: Nonce): Json = n match
    case Nonce.Neutral => Json.Null
    case Nonce.Hash(h) => Json.fromString(h.hex)

  private def bytes(hex: String): Bytes = Bytes.fromHex(hex).fold(e => fail(e.message), identity)
  private def poolId(raw: Bytes): KeyHash[StakePool] =
    KeyHash.fromBytes[StakePool](raw).fold(e => fail(e.toString), identity)
  private def vrfHash(raw: Bytes): VRFVerKeyHash =
    VRFVerKeyHash.fromBytes(raw).fold(e => fail(e.toString), identity)
  private def field[A: Decoder](json: Json, key: String): A =
    json.hcursor.get[A](key).fold(e => fail(e.message), identity)
  private def optional[A: Decoder](json: Json, key: String): Option[A] =
    field[Option[A]](json, key)
  private def slot(n: BigInt): SlotNo = SlotNo.fromBigInt(n).fold(e => fail(e.toString), identity)
  private def word(n: BigInt): Word64 = Word64
    .fromBigInt(xyz.kd5ujc.scarab.ledger.state.VocabError.Kind.OcertCounter, n)
    .fold(e => fail(e.toString), identity)
  private def issuer(h: LeiosHeader): KeyHash[BlockIssuer] =
    KeyHash
      .fromBytes[BlockIssuer](Blake2b.hash224.hash(h.issuerVkey))
      .fold(e => fail(e.toString), identity)
  // At ledger 9df9f98c, Cardano.Protocol.Leios.BlockHeader:248-249 hashes the memoized
  // *complete header*. W49 hashes the signable body and raw KES signature instead.
  private def historicalHeader(raw: Bytes): LeiosHeader =
    LeiosHeader
      .decode(raw)
      .fold(e => fail(e.message), h => h.copy(hash = Blake2b.hash256.hash(raw)))
  private def readHeader(hex: String): LeiosHeader = historicalHeader(bytes(hex))

  private lazy val w49Envelopes = Files
    .readAllLines(Path.of("fixtures/reference/leios-praos2-envelope-w49/cases.jsonl"))
    .asScala
    .toVector
    .map(line => parser.parse(line).fold(e => fail(e.message), identity))

  test(
    "all 13 final W49 Dijkstra headers agree with the native codec and envelope size boundaries"
  ) {
    val recorded = Files
      .readAllLines(Path.of("fixtures/dijkstra-devnet-w49/headers.tsv"))
      .asScala
      .toVector
      .drop(1)
      .map(_.split('\t'))
      .filter(_(0) == "8")
    val inputs = recorded.map { row =>
      val header = LeiosHeader.decode(bytes(row(4))).fold(e => fail(e.message), identity)
      assertEquals(header.hash.hex, row(3))
      s"w49-block-${row(1)}" -> header
    }.toMap
    assertEquals(inputs.size, 13)
    val obsolete = inputs.getOrElse("w49-block-36", fail("missing first W49 Dijkstra header"))
    val cases =
      w49Envelopes.filterNot(row => field[String](row, "header") == "header-size-before-body")
    assertEquals(cases.size, 56)
    cases.foreach { row =>
      val id = field[String](row, "header")
      val h = if id == "w49-obsolete" then obsolete else inputs.getOrElse(id, fail(id))
      assertEquals(h.hash.hex, field[String](row, "point"), id)
      assertEquals(h.size, field[Int](row, "size"), id)
      assertEquals(h.bodySize, field[BigInt](row, "bodySize"), id)
      val ledger = testView(row)
      val cfg = testConfig(row)
      val actual = Praos2.additionalEnvelope(cfg, h, ledger) match
        case Right(()) => Json.obj("tag" -> Json.fromString("Accepted"), "args" -> Json.arr())
        case Left(e)   => verdict(Praos2Error.Envelope(e), h, initial.protocol, cfg, ledger)
      assertEquals(actual, field[Json](row, "verdict"), s"$id ${field[String](row, "case")}")
    }
  }

  private def testView(options: Json): Praos2.LedgerView =
    val distribution = optional[Vector[Json]](options, "poolOverride").fold(view.pools) { entries =>
      val total = entries.map(p => field[BigInt](p, "stake")).sum.max(BigInt(1))
      entries.map { p =>
        val share = optional[Json](p, "share").fold(Rational(field[BigInt](p, "stake"), total)) {
          r =>
            Rational(field[BigInt](r, "numerator"), field[BigInt](r, "denominator"))
        }
        poolId(bytes(field[String](p, "pool"))) -> Praos2.PoolStake(
          share,
          vrfHash(bytes(field[String](p, "vrf")))
        )
      }.toMap
    }
    view.copy(
      pools = distribution,
      protocolVersion =
        ProtVer(word(optional[BigInt](options, "major").getOrElse(BigInt(12))), Word64.zero),
      maxHeaderSize = word16(optional[Int](options, "headerLimit").getOrElse(1100)),
      maxBodySize = word32(optional[Long](options, "bodyLimit").getOrElse(90112L)),
      maxEbReferencesSize = word32(optional[Long](options, "ebLimit").getOrElse(40000L)),
      announcementPeriodMillis =
        word32(optional[Long](options, "announcementMillis").getOrElse(1000L)),
      votePeriodMillis = word32(optional[Long](options, "voteMillis").getOrElse(4000L)),
      diffusionPeriodMillis = word32(optional[Long](options, "diffusionMillis").getOrElse(7000L))
    )

  private def testConfig(options: Json): Praos2.Config =
    val info = config.epochInfo
    val modifiedInfo = new Praos2.EpochInfo:
      def epochOf(s: SlotNo): Either[Praos2Defect, EpochNo] = info.epochOf(s)
      def firstSlot(e: EpochNo): Either[Praos2Defect, SlotNo] = info.firstSlot(e)
      def epochSize(e: EpochNo): Either[Praos2Defect, Word64] = info.epochSize(e)
      def slotLengthMillis(s: SlotNo): Either[Praos2Defect, BigInt] =
        optional[BigInt](options, "slotMicros").fold(info.slotLengthMillis(s))(us =>
          Right(us / 1000)
        )
    config.copy(
      praos = config.praos.copy(
        slotsPerKesPeriod =
          optional[BigInt](options, "kesPeriodSlots").getOrElse(config.praos.slotsPerKesPeriod),
        maxKesEvolutions =
          optional[BigInt](options, "maxKesEvolutions").getOrElse(config.praos.maxKesEvolutions),
        checkpoints =
          optional[String](options, "checkpointHash").fold(HeaderCheckpoints.empty) { hash =>
            HeaderCheckpoints(
              Map(optional[BigInt](options, "checkpointBlock").getOrElse(BigInt(0)) -> bytes(hash))
            )
          }
      ),
      maxMajor = word(optional[BigInt](options, "maxMajor").getOrElse(BigInt(12))),
      epochInfo = modifiedInfo
    )

  private def testState(
      state: Praos2.ChainState,
      header: LeiosHeader,
      options: Json
  ): Praos2.ChainState =
    val p = state.protocol.praos
    val next = p.copy(
      lastSlot =
        if optional[Boolean](options, "originLastSlot").contains(true) then WithOrigin.Origin
        else optional[BigInt](options, "lastSlot").fold(p.lastSlot)(s => WithOrigin.At(slot(s))),
      epochNonce =
        optional[String](options, "epochNonce").fold(p.epochNonce)(h => Nonce.Hash(bytes(h))),
      ocertCounters = optional[BigInt](options, "counter").fold(p.ocertCounters)(n =>
        p.ocertCounters.updated(issuer(header), word(n))
      )
    )
    val announcement =
      if optional[Boolean](options, "clearAnnouncement").contains(true) then None
      else
        optional[String](options, "announcementHeader").fold(state.protocol.announcement) { raw =>
          val h = readHeader(raw)
          Some(
            Praos2.AnnouncedBy(
              issuer(h),
              h.leios.announcement.getOrElse(fail("missing supplied announcement"))
            )
          )
        }
    val tip =
      if optional[Boolean](options, "originTip").contains(true) then None
      else
        state.tip.map(t =>
          t.copy(
            blockNo = optional[BigInt](options, "tipBlock").fold(t.blockNo)(n =>
              BlockNo.fromBigInt(n).fold(e => fail(e.toString), identity)
            ),
            slot = optional[BigInt](options, "tipSlot").fold(t.slot)(slot)
          )
        )
    Praos2.ChainState(tip, Praos2.State(next, announcement))

  private def verdict(
      error: Praos2.Failure,
      header: LeiosHeader,
      state: Praos2.State,
      cfg: Praos2.Config,
      ledger: Praos2.LedgerView
  ): Json =
    def n(value: BigInt): Json = Json.fromBigInt(value)
    def h(value: Bytes): Json = Json.fromString(value.hex)
    def tagged(tag: String, args: Json*): Json =
      Json.obj("tag" -> Json.fromString(tag), "args" -> Json.arr(args*))
    error match
      case Praos2Error.UnexpectedBlockNo(wanted, got) =>
        tagged("UnexpectedBlockNo", n(wanted.toBigInt), n(got))
      case Praos2Error.UnexpectedSlotNo(wanted, got) =>
        tagged("UnexpectedSlotNo", n(wanted.toBigInt), n(got))
      case Praos2Error.UnexpectedPrevHash(wanted, got) =>
        tagged("UnexpectedPrevHash", wanted.fold(Json.Null)(h), got.fold(Json.Null)(h))
      case Praos2Error.Envelope(EnvelopeError.CheckpointMismatch(no, wanted, got)) =>
        tagged("CheckpointMismatch", n(no), h(wanted), h(got))
      case Praos2Error.Envelope(EnvelopeError.ObsoleteNode(v, bound)) =>
        tagged("ObsoleteNode", n(v), n(bound))
      case Praos2Error.Envelope(EnvelopeError.HeaderSizeTooLarge(size, bound)) =>
        tagged("HeaderSizeTooLarge", n(size), n(bound))
      case Praos2Error.Envelope(EnvelopeError.BlockSizeTooLarge(size, bound)) =>
        tagged("BlockSizeTooLarge", n(size), n(bound))
      case Praos2Error.LeiosEbTooBig(size, bound) =>
        tagged("LeiosEbTooBig", n(BigInt(size)), n(BigInt(bound.toLong)))
      case Praos2Error.LeiosCertWithoutAnnouncement(_, _, _) =>
        tagged("LeiosCertWithoutAnnouncement")
      case Praos2Error.LeiosCertTooYoung(a, s, first) =>
        tagged("LeiosCertTooYoung", n(a.toBigInt), n(s.toBigInt), n(first.toBigInt))
      case Praos2Error.KesBeforeStart(start, current) =>
        tagged("KESBeforeStartOCERT", n(start), n(current))
      case Praos2Error.KesAfterEnd(current, start, bound) =>
        tagged("KESAfterEndOCERT", n(current), n(start), n(bound))
      case Praos2Error.CounterTooSmall(old, fresh) =>
        tagged("CounterTooSmallOCERT", n(old.toBigInt), n(fresh.toBigInt))
      case Praos2Error.CounterOverIncremented(old, fresh) =>
        tagged("CounterOverIncrementedOCERT", n(old.toBigInt), n(fresh.toBigInt))
      case Praos2Error.Certificate(OCertError.NoCounter(key)) =>
        tagged("NoCounterForKeyHashOCERT", h(key))
      case Praos2Error.Certificate(OCertError.OpCertSignatureRejected) =>
        tagged("InvalidSignatureOCERT", n(header.opCert.sequence), n(header.opCert.kesPeriod))
      case Praos2Error.Certificate(OCertError.KesSignatureRejected) =>
        val current = header.slot / cfg.praos.slotsPerKesPeriod
        tagged(
          "InvalidKesSignatureOCERT",
          n(current),
          n(header.opCert.kesPeriod),
          n(current - header.opCert.kesPeriod),
          n(cfg.praos.maxKesEvolutions)
        )
      case Praos2Error.Praos(PraosError.IssuerWithoutStake(key)) => tagged("VRFKeyUnknown", h(key))
      case Praos2Error.Praos(PraosError.UnregisteredPool(key))   => tagged("VRFKeyUnknown", h(key))
      case Praos2Error.Praos(PraosError.VrfKeyMismatch(key, actual, registered)) =>
        assertEquals(registered.size, 1)
        tagged("VRFKeyWrongVRFKey", h(key), h(registered.toVector.head), h(actual))
      case Praos2Error.Praos(PraosError.VrfRejected(_)) =>
        tagged("VRFKeyBadProof", n(header.slot), nonce(state.praos.epochNonce))
      case Praos2Error.Praos(PraosError.NotElected(_, _)) =>
        val value =
          PraosLeaderThreshold.leaderValue(header.vrf.output).fold(e => fail(e.toString), identity)
        val share =
          ledger.pools.getOrElse(poolId(issuer(header).bytes), fail("missing elected pool")).share
        tagged(
          "VRFLeaderValueTooBig",
          n(value),
          Json.obj(
            "numerator" -> n(share.numerator),
            "denominator" -> n(share.denominator)
          ),
          Json.fromBigDecimal(BigDecimal("0.05"))
        )
      case other => fail(s"unexpected native comparison failure: $other")

  private def stateJson(state: Praos2.State): Json =
    val p = state.praos
    Json.obj(
      "lastSlot" -> (p.lastSlot match
        case WithOrigin.Origin => Json.Null
        case WithOrigin.At(s)  => Json.fromBigInt(s.toBigInt)),
      "counters" -> Json.obj(p.ocertCounters.toVector.map { (key, counter) =>
        key.bytes.hex -> Json.fromBigInt(counter.toBigInt)
      }*),
      "evolvingNonce" -> nonce(p.evolvingNonce),
      "candidateNonce" -> nonce(p.candidateNonce),
      "epochNonce" -> nonce(p.epochNonce),
      "previousEpochNonce" -> nonce(p.previousEpochNonce),
      "labNonce" -> nonce(p.labNonce),
      "lastEpochBlockNonce" -> nonce(p.lastEpochBlockNonce),
      "announcement" -> state.announcement.fold(Json.Null) { a =>
        Json.obj(
          "issuer" -> Json.fromString(a.issuer.bytes.hex),
          "hash" -> Json.fromString(a.announcement.hash.bytes.hex),
          "size" -> Json.fromLong(a.announcement.size)
        )
      }
    )

  test(
    "all 1100 recorded headers and every Praos2 state field agree with the executed native validator"
  ) {
    val expected = Files
      .readAllLines(Path.of("fixtures/reference/leios-praos2/headers.jsonl"))
      .asScala
      .toVector
      .map(line => parser.parse(line).fold(e => fail(e.message), identity))
    assertEquals(headers.size, 1100)
    assertEquals(expected.size, headers.size)
    val result = headers.zip(expected).zipWithIndex.foldLeft(initial) {
      case (state, ((header, native), index)) =>
        val slot = SlotNo.fromBigInt(header.slot).fold(e => fail(e.toString), identity)
        val ticked = Praos2.tick(config, view, slot, state).fold(e => fail(e.toString), identity)
        val next =
          Praos2.validate(config, header, ticked).fold(e => fail(s"header $index: $e"), identity)
        assertEquals(native.hcursor.get[Boolean]("accepted"), Right(true), index)
        assertEquals(native.hcursor.get[Int]("index"), Right(index))
        assertEquals(
          stateJson(next.protocol),
          native.hcursor.downField("state").focus.fold(fail("missing state"))(identity),
          index
        )
        next
    }
    assertNotEquals(result.protocol.praos.epochNonce, initial.protocol.praos.epochNonce)
  }

  Files
    .readAllLines(Path.of("fixtures/reference/leios-praos2/cases.jsonl"))
    .asScala
    .toVector
    .foreach { line =>
      val row = parser.parse(line).fold(e => fail(e.message), identity)
      test(field[String](row, "name")) {
        val header = readHeader(field[String](row, "header"))
        val options = field[Json](row, "options")
        val expected = field[Json](row, "result")
        val cfg = testConfig(options)
        val ledger = testView(options)
        val prefix = headers.take(field[Int](row, "context")).foldLeft(initial) { (state, h) =>
          val ticked =
            Praos2.tick(config, view, slot(h.slot), state).fold(e => fail(e.toString), identity)
          Praos2.validate(config, h, ticked).fold(e => fail(e.toString), identity)
        }
        val prior = testState(prefix, header, options)
        val actualTick =
          Praos2.tick(cfg, ledger, slot(header.slot), prior).fold(e => fail(e.toString), identity)
        val ticked =
          if optional[Boolean](options, "skipTick").contains(true) then
            actualTick.copy(chain = prior)
          else actualTick
        optional[String](options, "operation").getOrElse("validate") match
          case "certificationSlot" =>
            val millis = cfg.epochInfo
              .slotLengthMillis(slot(header.slot))
              .fold(e => fail(e.toString), identity)
            val first = Praos2
              .minCertificationSlot(
                millis,
                ledger,
                slot(optional[BigInt](options, "lastSlot").getOrElse(BigInt(0)))
              )
              .fold(e => fail(e.toString), identity)
            assertEquals(first.toBigInt, field[BigInt](expected, "earliest"))
          case operation =>
            val outcome = operation match
              case "validate" => Praos2.validate(cfg, header, ticked).map(_.protocol)
              case "protocol" => Praos2.validateProtocol(cfg, header, ticked).map(_.protocol)
              case "tick"     => Right(ticked.chain.protocol)
              case "reupdate" => Praos2.reupdate(cfg, header, ticked)
              case other      => fail(s"unknown fixture operation: $other")
            outcome match
              case Right(next) =>
                assertEquals(field[Boolean](expected, "accepted"), true)
                assertEquals(stateJson(next), field[Json](expected, "state"))
              case Left(error) =>
                assertEquals(field[Boolean](expected, "accepted"), false, error)
                val original = field[Json](field[Json](expected, "failure"), "verdict")
                val expectedVerdict =
                  if field[String](row, "name") == "header-size-before-body" then
                    // Both sizes are native observations of the same input. Retain the W44
                    // diagnostic as a historical control and compare the W49 rule with W49's.
                    assertEquals(field[String](original, "tag"), "HeaderSizeTooLarge")
                    assertEquals(field[Vector[Int]](original, "args"), Vector(header.raw.size, 0))
                    val matching = w49Envelopes
                      .filter(r => field[String](r, "header") == "header-size-before-body")
                    assertEquals(matching.size, 1)
                    val current = matching.head
                    assertEquals(field[Int](current, "size"), header.size)
                    field[Json](current, "verdict")
                  else original
                assertEquals(
                  verdict(error, header, ticked.chain.protocol, cfg, ledger),
                  expectedVerdict
                )
      }
    }

  test("tick asks only the old epoch forecast when entering the next epoch") {
    val old = EpochNo.fromUnsigned(0)
    val first = SlotNo.fromUnsigned(0)
    val limited = new Praos2.EpochInfo:
      def epochOf(s: SlotNo): Either[Praos2Defect, EpochNo] =
        Either.cond(s == first, old, Praos2Defect.SlotOutsideForecast(s))
      def firstSlot(e: EpochNo): Either[Praos2Defect, SlotNo] =
        Either.cond(e == old, first, Praos2Defect.EpochOutsideForecast(e))
      def epochSize(e: EpochNo): Either[Praos2Defect, Word64] =
        Either.cond(e == old, Word64.fromUnsigned(100), Praos2Defect.EpochOutsideForecast(e))
      def slotLengthMillis(s: SlotNo): Either[Praos2Defect, BigInt] =
        Left(Praos2Defect.SlotOutsideForecast(s))
    val previous = initial.protocol.praos.copy(lastSlot = WithOrigin.At(first))
    val result = Praos2
      .tick(
        config.copy(epochInfo = limited),
        view,
        SlotNo.fromUnsigned(100),
        initial.copy(protocol = initial.protocol.copy(praos = previous))
      )
      .fold(e => fail(e.toString), identity)
    assertEquals(
      result.chain.protocol.praos.epochNonce,
      previous.candidateNonce.combine(previous.lastEpochBlockNonce)
    )
    assertEquals(result.chain.protocol.praos.previousEpochNonce, previous.epochNonce)
    assertEquals(result.chain.protocol.praos.lastEpochBlockNonce, previous.labNonce)
  }

  test("missing epoch forecast is a defect before a header verdict") {
    val h = headers.head
    val missing = Praos2Defect.EpochOutsideForecast(EpochNo.fromUnsigned(0))
    val info = new Praos2.EpochInfo:
      def epochOf(s: SlotNo): Either[Praos2Defect, EpochNo] =
        Left(Praos2Defect.SlotOutsideForecast(s))
      def firstSlot(e: EpochNo): Either[Praos2Defect, SlotNo] =
        Left(Praos2Defect.EpochOutsideForecast(e))
      def epochSize(e: EpochNo): Either[Praos2Defect, Word64] =
        Left(Praos2Defect.EpochOutsideForecast(e))
      def slotLengthMillis(s: SlotNo): Either[Praos2Defect, BigInt] =
        Left(Praos2Defect.SlotOutsideForecast(s))
    assertEquals(
      Praos2.tick(config.copy(epochInfo = info), view, slot(h.slot), initial),
      Left(missing)
    )
  }

  test("a machine-word successor overflow has no header verdict") {
    val h = headers(5)
    val maximum = BigInt(2).pow(64) - 1
    val highNo =
      initial.copy(tip = Some(Praos2.Tip(Bytes.empty, BlockNo.fromUnsigned(-1L), slot(0))))
    val highSlot =
      initial.copy(tip = Some(Praos2.Tip(Bytes.empty, BlockNo.fromUnsigned(4), slot(maximum))))
    val blockResult = Praos2.validate(config, h, Praos2.Ticked(highNo, view))
    val slotResult = Praos2.validate(config, h, Praos2.Ticked(highSlot, view))
    assertEquals(
      blockResult,
      Left(Praos2Defect.SuccessorOverflow(xyz.kd5ujc.scarab.ledger.state.VocabError.Kind.BlockNo))
    )
    assertEquals(
      slotResult,
      Left(Praos2Defect.SuccessorOverflow(xyz.kd5ujc.scarab.ledger.state.VocabError.Kind.SlotNo))
    )
  }

  test("a zero slot length or KES period is a configuration defect") {
    assertEquals(
      Praos2.minCertificationSlot(0, view, slot(0)),
      Left(Praos2Defect.NonPositiveSlotLength(0))
    )
    val bad = config.copy(praos = config.praos.copy(slotsPerKesPeriod = 0))
    assertEquals(
      Praos2.validateProtocol(bad, headers.head, Praos2.Ticked(initial, view)),
      Left(Praos2Defect.NonPositiveKesPeriod(0))
    )
  }

  private def failingProvider(cert: Option[ProviderDefect], vrf: Option[Vrf.Result]): Verdicts =
    new Verdicts:
      export Verdicts.Direct.{witness, tpraosVrf, keyHash, takePrepared}
      def opCert(
          h: Header.Shelley,
          period: BigInt,
          evolutions: BigInt
      ): Either[OCertError | ProviderDefect, Unit] =
        cert.fold(Verdicts.Direct.opCert(h, period, evolutions))(Left(_))
      def praosVrf(input: Vrf.Input, key: Bytes, proof: Bytes, output: Bytes): Vrf.Result =
        vrf.getOrElse(Verdicts.Direct.praosVrf(input, key, proof, output))

  test("certificate and VRF provider defects keep their original typed causes") {
    val cause = new IllegalStateException("injected provider failure")
    val cert = ProviderDefect.Kes(Sum6Kes.Failure.Defect(cause))
    val vrf = Vrf.Result.InternalFailure(cause)
    val h = headers.head
    val ticked =
      Praos2.tick(config, view, slot(h.slot), initial).fold(e => fail(e.toString), identity)
    val certConfig =
      config.copy(praos = config.praos.copy(verdicts = failingProvider(Some(cert), Some(vrf))))
    val vrfConfig =
      config.copy(praos = config.praos.copy(verdicts = failingProvider(None, Some(vrf))))
    assertEquals(Praos2.validate(certConfig, h, ticked), Left(cert))
    assertEquals(Praos2.validate(vrfConfig, h, ticked), Left(ProviderDefect.VrfVerifier(vrf)))
  }

  // `validateAnnouncementChainDepState` (ouroboros-consensus 2416493b `Shelley/Ledger/Leios.hs`
  // 286-321): the relaxed checks of a header relayed as an announcement, over the recorded headers
  // and the native cases' headers and options
  private lazy val cases: Map[String, Json] = Files
    .readAllLines(Path.of("fixtures/reference/leios-praos2/cases.jsonl"))
    .asScala
    .toVector
    .map(line => parser.parse(line).fold(e => fail(e.message), identity))
    .map(row => field[String](row, "name") -> row)
    .toMap

  /** The announcement check of a native case's header, its state and view as the case sets them. */
  private def announcement(name: String): Either[Praos2.Failure, Praos2.OcinStaleness] =
    val row = cases.getOrElse(name, fail(s"no case $name"))
    val header = readHeader(field[String](row, "header"))
    val options = field[Json](row, "options")
    val cfg = testConfig(options)
    val ledger = testView(options)
    val prefix = headers.take(field[Int](row, "context")).foldLeft(initial) { (state, h) =>
      val ticked =
        Praos2.tick(config, view, slot(h.slot), state).fold(e => fail(e.toString), identity)
      Praos2.validate(config, h, ticked).fold(e => fail(e.toString), identity)
    }
    val ticked = Praos2
      .tick(cfg, ledger, slot(header.slot), testState(prefix, header, options))
      .fold(e => fail(e.toString), identity)
    Praos2.validateAnnouncement(cfg, header, ticked)

  test("an announcement of each recorded header is fresh against the state before it") {
    headers.take(200).foldLeft(initial) { (state, header) =>
      val ticked =
        Praos2.tick(config, view, slot(header.slot), state).fold(e => fail(e.toString), identity)
      assertEquals(
        Praos2.validateAnnouncement(config, header, ticked),
        Right(Praos2.OcinStaleness.Fresh)
      )
      Praos2.validate(config, header, ticked).fold(e => fail(e.toString), identity)
    }
  }

  // Dingo's prototype judges a reused certificate by the announcing header's own ancestors
  // (`opCertReuseLookupFor`, dingo 615343434b `ledger/opcert_reuse.go:241-264`)
  test("a reused certificate is judged against the state its header's predecessor left") {
    val h = headers(10)
    val reusing =
      h.copy(issuerVkey = h.issuerHash, opCert = h.opCert.copy(auth = Header.OpCert.Auth.Reused))
    val issuer = Praos.issuerOf(reusing.issuerHash).fold(e => fail(e.toString), identity)
    val sequence = Praos.counterOf(reusing.opCert.sequence).fold(e => fail(e.toString), identity)
    // the immutable tip's state, which no block of the pool in the reuse form has reached
    val tip = initial.protocol
    val parent = tip.copy(
      praos = tip.praos.copy(ocertCounters = tip.praos.ocertCounters.updated(issuer, sequence)),
      lastOpCerts = Praos2
        .recordedCert(tip.lastOpCerts, issuer, reusing.opCert)
        .fold(e => fail(e.toString), identity)
    )
    assertEquals(Praos2.reuseAfter(tip, reusing), Right(Praos2.Reuse.NotShown))
    assertEquals(Praos2.reuseAfter(parent, reusing), Right(Praos2.Reuse.Shown))
    // a header that shows the consent itself asks no state
    assertEquals(Praos2.reuseAfter(tip, h), Right(Praos2.Reuse.Shown))
    assertEquals(
      Praos2.notShown(reusing),
      Praos2Error.Certificate(OCertError.ReusedNotIntroduced(reusing.issuerHash))
    )
  }

  test("an announcement checks out of context: no chain extension, no certification gap") {
    // a header five past the state it is checked against: full validation refuses its block number
    val older = headers.take(5).foldLeft(initial) { (state, h) =>
      val ticked =
        Praos2.tick(config, view, slot(h.slot), state).fold(e => fail(e.toString), identity)
      Praos2.validate(config, h, ticked).fold(e => fail(e.toString), identity)
    }
    val later = headers(10)
    val ticked =
      Praos2.tick(config, view, slot(later.slot), older).fold(e => fail(e.toString), identity)
    assert(Praos2.validate(config, later, ticked) match {
      case Left(Praos2Error.UnexpectedBlockNo(_, _)) => true
      case _                                         => false
    })
    assertEquals(
      Praos2.validateAnnouncement(config, later, ticked),
      Right(Praos2.OcinStaleness.Fresh)
    )
    assertNotEquals(
      announcement("certificate-one-slot-too-young").left.toOption,
      Some(Praos2Error.LeiosCertTooYoung(slot(199), slot(212), slot(213)))
    )
    // the announcement's size is checked
    assertEquals(
      announcement("eb-size-before-missing-announcement"),
      Left(Praos2Error.LeiosEbTooBig(40001L, word32(40000)))
    )
  }

  test("a counter below the recorded one is stale, and one above it has no bound") {
    // full validation: CounterTooSmallOCERT, and CounterOverIncrementedOCERT
    assertEquals(announcement("counter-too-small"), Right(Praos2.OcinStaleness.Stale))
    assertEquals(announcement("signed-counter-over-increment"), Right(Praos2.OcinStaleness.Fresh))
    assertEquals(
      announcement("signed-counter-first-two-refused"),
      Right(Praos2.OcinStaleness.Fresh)
    )
  }

  test("an announcement's election proof precedes its signatures, which precede its counter") {
    // the VRF first: an unknown pool is VRFKeyUnknown, where full validation finds no counter
    assertEquals(
      announcement("no-counter-for-unknown-pool"),
      Left(
        Praos2Error.Praos(PraosError.IssuerWithoutStake(issuerOf("no-counter-for-unknown-pool")))
      )
    )
    // a bad signature refuses a header whose counter would only make it stale
    assertEquals(
      announcement("invalid-cold-signature-before-counter"),
      Left(Praos2Error.Certificate(OCertError.OpCertSignatureRejected))
    )
    assertEquals(
      announcement("invalid-kes-signature"),
      Left(Praos2Error.Certificate(OCertError.KesSignatureRejected))
    )
    assertEquals(
      announcement("vrf-proof-wrong-epoch-nonce").left.toOption.collect {
        case Praos2Error.Praos(_: PraosError.VrfRejected) => ()
      },
      Some(())
    )
  }

  private def issuerOf(name: String): Bytes =
    issuer(readHeader(field[String](cases(name), "header"))).bytes
