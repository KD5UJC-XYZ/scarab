// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.fuzz

import xyz.kd5ujc.scarab.protocol.ReferenceBuild
import xyz.kd5ujc.scarab.storage.haskell.state.ReferenceLayout
import cats.syntax.all.*
import fs2.Chunk
import java.nio.file.Files
import scala.annotation.tailrec
import scala.jdk.CollectionConverters.*
import xyz.kd5ujc.scarab.codec.{Bytes, Cbor}
import xyz.kd5ujc.scarab.crypto.Blake2b
import xyz.kd5ujc.scarab.protocol.*
import xyz.kd5ujc.scarab.protocol.ChainSync.{DecodeResult, Point, Tip, UInt64}
import xyz.kd5ujc.scarab.protocol.CardanoBlockFetch.RawNtNBlock
import xyz.kd5ujc.scarab.ledger.{Block, Header}
import xyz.kd5ujc.scarab.ledger.*
import xyz.kd5ujc.scarab.ledger.TestLedger
import xyz.kd5ujc.scarab.ledger.testByteStrings
import xyz.kd5ujc.scarab.ledger.byron.{ByronAddress, ByronBody, ByronTransport}
import xyz.kd5ujc.scarab.node.mempool.{
  GenTx,
  GenTxId,
  LocalSubmission,
  MempoolState,
  RelayedTransactions
}
import xyz.kd5ujc.scarab.node.AnnouncedHeaders
import xyz.kd5ujc.scarab.node.ntc.NtcQuery
import xyz.kd5ujc.scarab.plutus.PlutusData

/** One decoder entry point under test: the seeds its inputs are mutated from, and the property. A
  * target whose case costs far more than a decoder's runs one `share` of the run's cases.
  */
final case class Target(
    name: String,
    corpus: () => Vector[Array[Byte]],
    check: Input => Unit,
    share: Int = 1
)

/** Registered decoder targets for peer, client, block and persisted inputs. Each probe checks
  * bounded time and allocation without unexpected exceptions; targets with writers also check
  * round-trip values or canonical encoding, according to their wire contract.
  */
object Targets:
  // the node's transactions, as its TxSubmission2 reads them
  private given TxSubmission2.TransactionReader = RelayedTransactions
  private def raw(i: Input): Bytes = Bytes.fromArray(i.bytes)
  private def req(ok: Boolean, what: => String): Unit = if !ok then throw new Violation(what)

  /** Inputs each target accepted (decoded to a value): the seeds must be valid, or the fuzzing is
    * shallow.
    */
  val accepted =
    new java.util.concurrent.ConcurrentHashMap[String, java.util.concurrent.atomic.LongAdder]()
  private def hit(name: String): Unit =
    accepted.computeIfAbsent(name, _ => new java.util.concurrent.atomic.LongAdder).increment()
  private def seen(name: String, ok: Boolean): Unit = if ok then hit(name)

  private def probe(name: String)(body: Bytes => Unit): Input => Unit = in =>
    Probe.run(name, in)(body(raw(in)))

  // --- core: CBOR ----------------------------------------------------------------------------------

  private val cborSeeds: () => Vector[Array[Byte]] = () =>
    Corpus.tricky ++ Corpus.blocks ++ Corpus.headerEnvelopes.take(10) ++ Corpus.networkFixtures ++
      Corpus.sampled("conway:block", 10) ++ Corpus.sampled("conway:plutus_data", 30)

  private def cbor(
      name: String,
      limits: Cbor.Limits,
      seeds: () => Vector[Array[Byte]] = cborSeeds
  ): Target =
    Target(
      name,
      seeds,
      probe(name) { b =>
        Cbor.decode(b, limits).foreach { node =>
          hit(name)
          req(node.original.size <= b.size, "node original is longer than the input")
          Cbor.encode(node.value) match
            case Left(e) => throw new Violation(s"a decoded value does not re-encode: $e")
            case Right(encoded) =>
              val again = Cbor.decode(encoded, limits) match
                case Right(n) => n
                case Left(e)  => throw new Violation(s"the re-encoding does not decode: $e")
              req(again.original == encoded, "re-encoding is not decoded as itself")
              req(Cbor.encode(again.value) == Right(encoded), "encoding is not idempotent")
        }
      }
    )

  // --- network -------------------------------------------------------------------------------------

  /** Whether a LeiosFetch message read back is the one written. An endorser block is written again
    * from its term, as cborg's `encodeTerm` writes it, and that is not always a fixed point: a tag
    * 2 or 3 in a wider head is written as `0xc2` or `0xc3`, which `decodeTerm` then reads as an
    * integer, a bignum, and so refuses over anything but a definite byte string. Written again once
    * more, what it reads is a fixed point.
    */
  private def leiosFetchEquivalent(left: LeiosFetch.Message, right: LeiosFetch.Message): Boolean =
    left == right || (right match
      case LeiosFetch.Message.Block(eb) =>
        LeiosFetch
          .encode(right)
          .toOption
          .flatMap(bytes => LeiosFetch.decodePrefix(LeiosFetch.State.Block, bytes).toOption)
          .contains((LeiosFetch.Message.Block(eb), eb.size + 2))
      case _ => false)

  /** A round-trip target of a protocol's messages.
    *
    * @param refusable
    *   a message whose encoding the decoder may refuse, as the reference's does
    */
  private def roundTrip[S, R, M, E](
      name: String,
      states: Seq[S],
      roles: Seq[R],
      corpus: () => Vector[Array[Byte]],
      decode: (S, R, Bytes) => DecodeResult[M],
      encode: (S, R, M) => Either[E, Bytes],
      equivalent: (M, M) => Boolean = (left: M, right: M) => left == right,
      refusable: (M, DecodeResult[M]) => Boolean = (_: M, _: DecodeResult[M]) => false
  ): Target =
    Target(
      name,
      corpus,
      probe(name) { b =>
        for s <- states; r <- roles do
          decode(s, r, b) match
            case DecodeResult.Decoded(message, used) =>
              hit(name)
              req(used > 0 && used <= b.size, s"consumed $used of ${b.size} bytes")
              val prefix = b.take(used)
              req(
                decode(s, r, prefix) == DecodeResult.Decoded(message, used),
                s"prefix of $used bytes differs"
              )
              req(
                !decode(s, r, b.take(used - 1)).isInstanceOf[DecodeResult.Decoded[?]],
                "a shorter prefix decodes too"
              )
              encode(s, r, message) match
                case Left(e) => throw new Violation(s"$s/$r: decoded $message does not encode: $e")
                case Right(enc) =>
                  req(
                    decode(s, r, enc) match
                      case DecodeResult.Decoded(again, consumed) =>
                        consumed == enc.size && equivalent(message, again)
                      case refused => refusable(message, refused),
                    s"$s/$r: $message re-decodes differently"
                  )
            case _ => ()
      }
    )

  private def netCorpus(rules: String*): () => Vector[Array[Byte]] = () =>
    Corpus.tricky ++ Corpus.networkFixtures ++ rules.toVector.flatMap(Corpus.sampled(_, 80))

  private val chainSyncSeeds: () => Vector[Array[Byte]] = () =>
    val tip = Tip(
      Point.Block(UInt64.saturating(100), Bytes.fromArray(Array.fill(32)(7.toByte))),
      UInt64.saturating(5)
    )
    val state = ChainSync.State.values.head
    val forward = Corpus.headerEnvelopes.take(10).flatMap { env =>
      ChainSync
        .encode(
          ChainSync.State.NextCanAwait,
          ChainSync.Role.Server,
          ChainSync.Message
            .RollForward(NtNHeader.codec.decode(Bytes.fromArray(env)).toOption.get, tip),
          NtNHeader.codec
        )
        .toOption
        .map(_.toArray)
    }
    require(state != null)
    forward ++ netCorpus("chain-sync:chainSyncMessage")()

  private val blockFetchSeeds: () => Vector[Array[Byte]] = () =>
    val blocks = Corpus.blocks.take(12).flatMap { b =>
      BlockFetch
        .encode(
          BlockFetch.State.Streaming,
          BlockFetch.Role.Server,
          BlockFetch.Message.Block(RawNtNBlock.from(Bytes.fromArray(b)).toOption.get),
          CardanoBlockFetch.payloadCodec()
        )
        .toOption
        .map(_.toArray)
    }
    blocks ++ netCorpus("block-fetch:blockFetchMessage")()

  private val peerSharingSeeds: () => Vector[Array[Byte]] = () =>
    def word(i: Int) = PeerSharing.Word32.ofBits(i * 0x01010101)
    def port(i: Int) =
      PeerSharing.Port.from(i * 257 % 65536).fold(throw new IllegalStateException("port"))(identity)
    val addresses = Vector(
      PeerSharing.Address.V4(word(7), port(1)),
      PeerSharing.Address.V4(word(-1), port(255)),
      PeerSharing.Address.V6(word(0), word(0), word(0), word(1), port(11)),
      PeerSharing.Address.V6(word(-3), word(5), word(255), word(65535), port(0))
    )
    val replies = (0 to addresses.size).flatMap(n =>
      PeerSharing
        .encode(
          PeerSharing.State.Busy,
          PeerSharing.Role.Server,
          PeerSharing.Message.SharePeers(addresses.take(n))
        )
        .toOption
        .map(_.toArray)
    )
    replies.toVector ++ netCorpus("peer-sharing-v14:peerSharingMessage")()

  /** The Leios codecs return their own closed error; the round-trip probe reads the shared one. */
  private def leiosResult[M](r: Either[LeiosWireError, (M, Int)]): DecodeResult[M] = r match
    case Right((message, used))          => DecodeResult.Decoded(message, used)
    case Left(LeiosWireError.Incomplete) => DecodeResult.NeedMore
    case Left(e)                         => DecodeResult.Failed(ProtocolError.Leios(e))

  /** Fixed seed values must satisfy the same constructors as runtime values. */
  private def leiosSeed[A](value: Either[LeiosWireError, A]): A =
    value.fold(error => throw new AssertionError(error.toString), identity)

  /** The node's reader of announced headers; no fuzzed announcement is of the Byron era, so its
    * epoch length is not read.
    */
  private val announcedHeaders = AnnouncedHeaders(BigInt(21600))

  private val leiosFetchSeeds: () => Vector[Array[Byte]] = () =>
    val point = EbPoint(
      leiosSeed(LeiosWord.Word64.from(1455818L)),
      EbHash.fromBytes(Bytes.fromArray(Array.fill(32)(7.toByte)))
    )
    val bitmaps = TxBitmaps(
      Vector(0 -> BigInt(1), 3 -> BigInt("ffffffffffffffff", 16)).map((window, bits) =>
        leiosSeed(LeiosWord.Word16.from(window)) -> leiosSeed(LeiosWord.Word64.from(bits))
      )
    )
    val seeds = Vector(
      LeiosFetch.Message.Done,
      LeiosFetch.Message.BlockRequest(point),
      LeiosFetch.Message.Block(
        xyz.kd5ujc.scarab.storage.LeiosEb.encode(
          Vector(100L, 0xffffffffL).map(size =>
            LeiosTxHash.fromBytes(point.hash.bytes) -> leiosSeed(LeiosWord.Word32.from(size))
          )
        )
      ),
      LeiosFetch.Message.BlockTxsRequest(point, bitmaps),
      LeiosFetch.Message.BlockTxs(Corpus.transactions.take(3).map(Bytes.fromArray))
    )
    // requests at and past each bitmap rule of the reference decoder (zero bitmap, window 268, windows
    // that do not ascend, 269 entries, no entry, a bitmap not 8 bytes, definite and indefinite;
    // `decodeTxsBitmap`, ouroboros-consensus a65b396b `MiniProtocol/LeiosFetch/Type.hs:422-430`),
    // which the decoder refuses
    def b(xs: Int*): Array[Byte] = xs.map(_.toByte).toArray
    val header =
      LeiosFetch
        .encode(LeiosFetch.Message.BlockRequest(point))
        .toOption
        .fold(Array.emptyByteArray)(_.drop(2).toArray)
    def request(map: Array[Byte]): Array[Byte] = b(0x83, 0x03) ++ header ++ map
    def chunk(bits: Int): Array[Byte] = b(0x48, 0, 0, 0, 0, 0, 0, 0, bits)
    def entry(w: Int): Array[Byte] = b(0x19, w >> 8, w & 0xff) ++ chunk(1)
    def entries(n: Int): Array[Byte] = (0 until n).toArray.flatMap(entry)
    val bitmapRules = Vector(
      b(0xa1, 0x05) ++ chunk(0),
      b(0xbf, 0x05) ++ chunk(0) ++ b(0xff),
      b(0xa1) ++ entry(268),
      b(0xa2, 0x03) ++ chunk(1) ++ b(0x02) ++ chunk(1),
      b(0xbf, 0x03) ++ chunk(1) ++ b(0x03) ++ chunk(1) ++ b(0xff),
      b(0xb9, 269 >> 8, 269 & 0xff) ++ entries(269),
      b(0xbf) ++ entries(269) ++ b(0xff),
      b(0xa0),
      b(0xbf, 0xff),
      b(0xa1, 0x00, 0x47, 0, 0, 0, 0, 0, 0, 1),
      b(0xa1, 0x00, 0x01)
    ).map(request)
    seeds.flatMap(LeiosFetch.encode(_).toOption.map(_.toArray)) ++ bitmapRules ++
      netCorpus("leios-fetch:leiosBlockFetchMessage")()

  private val leiosNotifySeeds: () => Vector[Array[Byte]] = () =>
    val point = EbPoint(
      leiosSeed(LeiosWord.Word64.from(1455818L)),
      EbHash.fromBytes(Bytes.fromArray(Array.fill(32)(7.toByte)))
    )
    val seeds = Vector(
      LeiosNotify.Message.Done,
      LeiosNotify.Message.Quit,
      LeiosNotify.Message.Canceled,
      LeiosNotify.Message.RequestNext,
      LeiosNotify.Message.BlockOffer(point, leiosSeed(LeiosWord.Word32.from(199983L))),
      LeiosNotify.Message.BlockTxsOffer(point)
    )
    seeds.flatMap(LeiosNotify.encode(_).toOption.map(_.toArray)) ++
      Corpus.leiosEnvelopes.take(3).map(e => Array(0x82.toByte, 0x04.toByte) ++ e) ++
      netCorpus("leios-notify:leiosNotifyMessage")()

  private val txSubmissionSeeds: () => Vector[Array[Byte]] = () =>
    val replies = Corpus.transactions.take(6).flatMap { tx =>
      TxSubmission2
        .encode(
          TxSubmission2.State.Txs,
          ChainSync.Role.Client,
          TxSubmission2.Message.ReplyTxs(Vector(Bytes.fromArray(tx)))
        )
        .toOption
        .map(_.toArray)
    }
    replies ++ netCorpus("tx-submission2:txSubmission2Message")()

  private val txSubStates: Vector[TxSubmission2.State] =
    Vector(
      TxSubmission2.State.Init,
      TxSubmission2.State.Idle,
      TxSubmission2.State.Txs,
      TxSubmission2.State.Done,
      TxSubmission2.State.Ids(true),
      TxSubmission2.State.Ids(false)
    )

  private val monitorStates: Vector[LocalTxMonitor.State] =
    Vector(
      LocalTxMonitor.State.Idle,
      LocalTxMonitor.State.Acquiring,
      LocalTxMonitor.State.Acquired,
      LocalTxMonitor.State.Done
    ) ++ LocalTxMonitor.Kind.values.toVector.map(LocalTxMonitor.State.Busy(_))

  /** A ChainSync payload that is any single CBOR item, as the node-to-client ChainSync carries
    * blocks.
    */
  private val anyItem: ChainSync.PayloadCodec[Bytes] = new ChainSync.PayloadCodec[Bytes]:
    def encode(value: Bytes): Either[ProtocolError, Bytes] = Right(value)
    def decode(bytes: Bytes): Either[ProtocolError, Bytes] = Right(bytes)

  private val opaquePeer: PeerSharingEngine.PeerCodec[Bytes] =
    PeerSharingEngine.peerCodec[Bytes](Right(_), Right(_))
  private val opaquePoint: ChainSyncEngine.PointCodec[Bytes] =
    ChainSyncEngine.pointCodec[Bytes](Right(_), Right(_))
  private val opaqueTip: ChainSyncEngine.TipCodec[Bytes] =
    ChainSyncEngine.tipCodec[Bytes](Right(_), Right(_))
  private val opaqueChainPayload: ChainSyncEngine.PayloadCodec[Bytes] =
    ChainSyncEngine.payloadCodec[Bytes](Right(_), Right(_))
  private val opaqueFetchPoint: BlockFetchEngine.PointCodec[Bytes] =
    BlockFetchEngine.pointCodec[Bytes](Right(_), Right(_))
  private val opaqueFetchPayload: BlockFetchEngine.PayloadCodec[Bytes] =
    new BlockFetchEngine.PayloadCodec[Bytes]:
      def encode(value: Bytes): Either[ProtocolError, Bytes] = Right(value)
      def decode(item: Bytes): Either[ProtocolError, Bytes] = Right(item)

  private def pinnedLines(path: String): Vector[String] =
    Files.readAllLines(java.nio.file.Path.of(path)).asScala.toVector

  private def encodedSeed(value: Either[ProtocolError, Bytes]): Vector[Array[Byte]] =
    value.toOption.toVector.map(_.toArray)

  /** Exact opaque-item messages seeded from the pinned Haskell-generated mock-chain fixtures. */
  private val chainSyncEngineSeeds: () => Vector[Array[Byte]] = () =>
    val fixture = "fixtures/reference/ouroboros-network-protocol-codecs"
    val cases = pinnedLines(s"$fixture/chainsync-behavior-cases.tsv").map(_.split("\\t", -1))
    val blocks = pinnedLines(s"$fixture/chainsync-behavior-blocks.tsv").map(_.split("\\t", -1))
    val points = pinnedLines(s"$fixture/chainsync-behavior-points.tsv").map(_.split("\\t", -1))
    cases.take(12).flatMap { row =>
      val seed = row(1)
      val ordinal = row(2)
      val tip = Bytes.fromHex(row(8)).toOption
      val genesis = Bytes.fromHex(row(12)).toOption
      val candidates = points.collect {
        case p if p(1) == seed && p(2) == ordinal => Bytes.fromHex(p(4)).toOption
      }.flatten
      val payloads = blocks.collect {
        case b if b(1) == seed && b(2) == ordinal && b(3) == "producer" =>
          Bytes.fromHex(b(6)).toOption
      }.flatten
      val seeds = for
        serverTip <- tip
        genesisPoint <- genesis
        candidate <- candidates.headOption
        firstBlock <- payloads.headOption
      yield encodedSeed(
        ChainSyncEngine.encode(
          ChainSync.State.Idle,
          ChainSync.Role.Client,
          ChainSyncEngine.Message.FindIntersect(candidates.take(8)),
          opaquePoint,
          opaqueTip,
          opaqueChainPayload
        )
      ) ++
        encodedSeed(
          ChainSyncEngine.encode(
            ChainSync.State.Intersect,
            ChainSync.Role.Server,
            ChainSyncEngine.Message.IntersectFound(candidate, serverTip),
            opaquePoint,
            opaqueTip,
            opaqueChainPayload
          )
        ) ++
        encodedSeed(
          ChainSyncEngine.encode(
            ChainSync.State.NextCanAwait,
            ChainSync.Role.Server,
            ChainSyncEngine.Message.RollBackward(genesisPoint, serverTip),
            opaquePoint,
            opaqueTip,
            opaqueChainPayload
          )
        ) ++
        encodedSeed(
          ChainSyncEngine.encode(
            ChainSync.State.NextCanAwait,
            ChainSync.Role.Server,
            ChainSyncEngine.Message.RollForward(firstBlock, serverTip),
            opaquePoint,
            opaqueTip,
            opaqueChainPayload
          )
        )
      seeds.toVector.flatten
    }

  /** Exact upstream BlockFetch range endpoints and serialized block items seed the generic engine.
    */
  private val blockFetchEngineSeeds: () => Vector[Array[Byte]] = () =>
    val fixture =
      "network/src/test/resources/upstream/ouroboros-network-protocol-codecs/blockfetch-behavior-ranges.tsv"
    pinnedLines(fixture).take(24).flatMap { line =>
      val row = line.split("\\t", -1)
      val from = Bytes.fromHex(row(4)).toOption
      val to = Bytes.fromHex(row(5)).toOption
      val bodies = row.drop(7).flatMap(hex => Bytes.fromHex(hex).toOption).take(3)
      (from, to) match
        case (Some(first), Some(last)) =>
          encodedSeed(
            BlockFetchEngine.encode(
              BlockFetchEngine.State.Idle,
              BlockFetchEngine.Role.Client,
              BlockFetchEngine.Message.RequestRange(first, last),
              opaqueFetchPoint,
              opaqueFetchPayload
            )
          ) ++ bodies.toVector.flatMap { body =>
            encodedSeed(
              BlockFetchEngine.encode(
                BlockFetchEngine.State.Streaming,
                BlockFetchEngine.Role.Server,
                BlockFetchEngine.Message.Block(body),
                opaqueFetchPoint,
                opaqueFetchPayload
              )
            )
          }
        case _ => Vector.empty
    }

  /** A handshake term as it reads again once written: cborg writes the simple values 20 and 21 as
    * the booleans' heads (`simpleMP`, `Write.hs:563-566`, cborg 0.2.10.0), which read back as
    * booleans; every other term reads back as itself.
    */
  private def rewritten(term: Handshake.Term): Handshake.Term =
    import xyz.kd5ujc.scarab.codec.TreeFold
    import TreeFold.Step
    TreeFold.fold[Handshake.Term, Handshake.Term](term) {
      case Handshake.Term.Simple(20) => Step.Leaf(Handshake.Term.Bool(false))
      case Handshake.Term.Simple(21) => Step.Leaf(Handshake.Term.Bool(true))
      case Handshake.Term.Arr(items, definite) =>
        Step.Branch(items, built => Right(Handshake.Term.Arr(built, definite)))
      case Handshake.Term.Map(entries, definite) =>
        Step.Branch(
          TreeFold.flatten(entries),
          built => Right(Handshake.Term.Map(TreeFold.pairs(built), definite))
        )
      case Handshake.Term.Tag(number, value) =>
        Step.Branch(
          Vector(value),
          built => Right(Handshake.Term.Tag(number, built.headOption.getOrElse(value)))
        )
      case leaf => Step.Leaf(leaf)
    }

  private def handshake(name: String, suite: Handshake.Suite, rule: String): Target =
    Target(
      name,
      () => Corpus.tricky ++ Corpus.networkFixtures ++ Corpus.sampled(rule, 120),
      probe(name) { b =>
        for state <- Handshake.State.values do
          Handshake.decodePrefix(suite, state, b) match
            case Right((message, rest)) =>
              hit(name)
              req(rest.size < b.size, "decoded nothing")
              Handshake.encode(suite, message) match
                case Left(e) => throw new Violation(s"$state: decoded $message does not encode: $e")
                case Right(enc) =>
                  // the versions a refusal lists that we do not know are parsed, not re-encodable
                  val kept = message match
                    case Handshake.Message.Refuse(r: Handshake.Reason.VersionMismatch) =>
                      Handshake.Message.Refuse(r.copy(unknown = Vector.empty))
                    case other => other
                  // or with the simple values 20 and 21 read back as booleans, as in cborg; the
                  // rewritten message is built only when the first comparison fails
                  def rewrittenKept: Handshake.Message = kept match
                    case Handshake.Message.Propose(vs) =>
                      Handshake.Message.Propose(vs.map((v, t) => v -> rewritten(t)))
                    case Handshake.Message.Accept(v, t) => Handshake.Message.Accept(v, rewritten(t))
                    case Handshake.Message.QueryReply(vs) =>
                      Handshake.Message.QueryReply(vs.map((v, t) => v -> rewritten(t)))
                    case other => other
                  val again = Handshake.decode(suite, state, enc)
                  req(
                    again == Right(kept) || again == Right(rewrittenKept),
                    s"$state: $message re-decodes differently"
                  )
            case Left(_) => ()
      }
    )

  private enum MockVersion(val number: Int):
    case V0 extends MockVersion(0)
    case V1 extends MockVersion(1)
    case V2 extends MockVersion(2)
  private object MockVersion:
    given Ordering[MockVersion] = Ordering.by(_.number)
    given Handshake.VersionCodec[MockVersion] with
      def decode(wire: Int): Option[MockVersion] = MockVersion.values.find(_.number == wire)
      def encode(version: MockVersion): Either[ProtocolError, Int] = Right(version.number)

  private def genericHandshakeSeeds(file: String, column: Int): Vector[Array[Byte]] =
    pinnedLines(s"protocol/src/test/resources/upstream/generic-handshake/$file.tsv")
      .flatMap(row =>
        Bytes.fromHex(row.split('\t')(column)).toOption.map(_.toArray)
      ) ++ Corpus.tricky

  private def knownReason(
      reason: Handshake.WireReason[MockVersion]
  ): Handshake.WireReason[MockVersion] = reason match
    case mismatch: Handshake.WireReason.VersionMismatch[MockVersion] =>
      mismatch.copy(unknown = Vector.empty)
    case other => other

  private val genericHandshake: Target = Target(
    "handshake-generic",
    () => genericHandshakeSeeds("codec", 3),
    probe("handshake-generic") { b =>
      for state <- Handshake.State.values do
        Handshake.decodePrefix[MockVersion](state, b).foreach { case (message, rest) =>
          hit("handshake-generic")
          val used = b.size - rest.size
          req(used > 0, "decoded nothing")
          req(
            Handshake.decode[MockVersion](state, b.take(used)) == Right(message),
            "consumed prefix decodes differently"
          )
          req(
            Handshake.decode[MockVersion](state, b.take(used - 1)).isLeft,
            "a shorter prefix decodes too"
          )
          val kept = message match
            case Handshake.WireMessage.Refuse(reason) =>
              Handshake.WireMessage.Refuse(knownReason(reason))
            case other => other
          // or with the simple values 20 and 21 read back as booleans, as in cborg; the rewritten
          // message is built only when the first comparison fails
          def rewrittenKept: Handshake.WireMessage[MockVersion] = kept match
            case Handshake.WireMessage.Propose(vs) =>
              Handshake.WireMessage.Propose(vs.map((v, t) => v -> rewritten(t)))
            case Handshake.WireMessage.Accept(v, t) => Handshake.WireMessage.Accept(v, rewritten(t))
            case Handshake.WireMessage.QueryReply(vs) =>
              Handshake.WireMessage.QueryReply(vs.map((v, t) => v -> rewritten(t)))
            case other => other
          Handshake.encode(message) match
            case Left(e) => throw new Violation(s"$state: decoded $message does not encode: $e")
            case Right(encoded) =>
              val again = Handshake.decode[MockVersion](state, encoded)
              req(
                again == Right(kept) || again == Right(rewrittenKept),
                s"$state: $message re-decodes differently"
              )
        }
    }
  )

  private val handshakeReason: Target = Target(
    "handshake-refusal",
    () => genericHandshakeSeeds("refuse", 2),
    probe("handshake-refusal") { b =>
      Handshake.decodeReason[MockVersion](b).foreach { reason =>
        hit("handshake-refusal")
        Handshake.encodeReason(reason) match
          case Left(e) => throw new Violation(s"decoded $reason does not encode: $e")
          case Right(encoded) =>
            req(
              Handshake.decodeReason[MockVersion](encoded) == Right(knownReason(reason)),
              s"$reason re-decodes differently"
            )
      }
    }
  )

  private val network: Vector[Target] = Vector(
    cbor("cbor", Cbor.Limits()),
    cbor(
      "cbor-generic",
      Cbor.Limits(allowFloats = true, allowSimpleValues = true),
      () =>
        cborSeeds() ++ Vector(
          "e0",
          "f7",
          "f820",
          "f8ff",
          "f93c00",
          "fa80000000",
          "fb3ff0000000000000"
        )
          .map(hex => Bytes.fromHex(hex).fold(e => throw new Violation(e.toString), _.toArray))
    ),
    cbor(
      "cbor-tight-limits",
      Cbor.Limits(maxInputBytes = 300, maxDepth = 3, maxItems = 12, maxStringBytes = 20)
    ),
    handshake(
      "handshake-ntn",
      Handshake.Suite.NodeToNode,
      "handshake-node-to-node-v14:handshakeMessage"
    ),
    handshake(
      "handshake-ntc",
      Handshake.Suite.NodeToClient,
      "handshake-node-to-client:handshakeMessage"
    ),
    genericHandshake,
    handshakeReason,
    Target(
      "mux-header-and-sdu",
      () => Corpus.networkFixtures ++ Corpus.tricky,
      probe("mux-header-and-sdu") { b =>
        Mux.decodeHeader(b).foreach { h =>
          hit("mux-header-and-sdu")
          req(Mux.encodeHeader(h) == Right(b), "header does not re-encode to its input")
        }
        Mux.decode(b).foreach { sdu =>
          req(Mux.encode(sdu) == Right(b), "SDU does not re-encode to its input")
        }
      }
    ),
    Target(
      "mux-stream",
      () => Corpus.networkFixtures ++ Corpus.tricky,
      in =>
        // a frame of one byte costs an SDU, its header and a payload copy: linear, but a large constant
        Probe.run("mux-stream", in, perByte = 2000) {
          val b = raw(in)
          // cut the input into pieces at positions derived from its own bytes
          val cuts = in.bytes.take(8).map(x => (x & 0xff) % 23 + 1)
          var decoder = Mux.Decoder
            .create(Mux.Limits(maxPayloadBytes = 4096))
            .fold(e => throw new Violation(s"mux decoder limits refused: ${e.message}"), identity)
          var at = 0
          var i = 0
          val sdus = Vector.newBuilder[Mux.Sdu]
          var failed = false
          while at < b.size && !failed do
            val n = if cuts.isEmpty then b.size else cuts(i % cuts.length)
            i += 1
            decoder.feed(b.slice(at, at + n)) match
              case Right((next, out)) => decoder = next; sdus ++= out
              case Left(_)            => failed = true
            at += n
          if !failed then
            seen("mux-stream", sdus.result().nonEmpty)
            // Each re-encoded frame is compared with the input at its own offset. Joining the frames
            // first would copy the frames so far once per frame, quadratic in the frame count under
            // a linear budget (3,980 frames of 138 bytes cost 1.09 GB).
            val emitted = sdus.result().foldLeft(0) { (offset, sdu) =>
              val frame = Mux
                .encode(sdu)
                .fold(
                  e => throw new Violation(s"an emitted frame does not encode: ${e.message}"),
                  identity
                )
              req(
                frame == b.slice(offset, offset + frame.size),
                "emitted frames do not re-encode to the input"
              )
              offset + frame.size
            }
            req(
              emitted + decoder.pendingBytes == b.size,
              "emitted and pending bytes differ from the input"
            )
        }
    ),
    Target(
      "ntn-header",
      () => Corpus.headerEnvelopes ++ Corpus.tricky,
      probe("ntn-header") { b =>
        NtNHeader.codec.decode(b).foreach { h =>
          hit("ntn-header")
          req(
            NtNHeader.codec.encode(h).flatMap(NtNHeader.codec.decode) == Right(h),
            "header re-decodes differently"
          )
        }
      }
    ),
    Target(
      "chainsync-point-tip",
      netCorpus("network.base:tip", "network.base:point"),
      probe("chainsync-point-tip") { b =>
        seen("chainsync-point-tip", ChainSync.decodePoint(b).isInstanceOf[DecodeResult.Decoded[?]])
        ChainSync.decodeTip(b)
        ChainSync.decodePoint(b, ChainSync.Limits.NodeToClient)
      }
    ),
    roundTrip(
      "chainsync-ntn",
      ChainSync.State.values.toSeq,
      ChainSync.Role.values.toSeq,
      chainSyncSeeds,
      (s, r, b) => ChainSync.decodePrefix(s, r, b, NtNHeader.codec),
      (s, r, m) => ChainSync.encode(s, r, m, NtNHeader.codec)
    ),
    roundTrip(
      "chainsync-ntc",
      ChainSync.State.values.toSeq,
      ChainSync.Role.values.toSeq,
      () =>
        Corpus.blocks
          .take(8)
          .flatMap(blk =>
            ChainSync
              .encode(
                ChainSync.State.NextCanAwait,
                ChainSync.Role.Server,
                ChainSync.Message.RollForward(Bytes.fromArray(blk), Tip.Origin),
                anyItem,
                ChainSync.Limits.NodeToClient
              )
              .toOption
              .map(_.toArray)
          ) ++ chainSyncSeeds(),
      (s, r, b) => ChainSync.decodePrefix(s, r, b, anyItem, ChainSync.Limits.NodeToClient),
      (s, r, m) => ChainSync.encode(s, r, m, anyItem, ChainSync.Limits.NodeToClient)
    ),
    roundTrip(
      "chainsync-engine-opaque",
      ChainSync.State.values.toSeq,
      ChainSync.Role.values.toSeq,
      chainSyncEngineSeeds,
      (s, r, b) =>
        ChainSyncEngine.decodePrefix(s, r, b, opaquePoint, opaqueTip, opaqueChainPayload),
      (s, r, m) => ChainSyncEngine.encode(s, r, m, opaquePoint, opaqueTip, opaqueChainPayload)
    ),
    roundTrip(
      "blockfetch",
      BlockFetch.State.values.toSeq,
      BlockFetch.Role.values.toSeq,
      blockFetchSeeds,
      (s, r, b) => BlockFetch.decodePrefix(s, r, b, CardanoBlockFetch.payloadCodec()),
      (s, r, m) => BlockFetch.encode(s, r, m, CardanoBlockFetch.payloadCodec())
    ),
    roundTrip(
      "blockfetch-engine-opaque",
      BlockFetchEngine.State.values.toSeq,
      BlockFetchEngine.Role.values.toSeq,
      blockFetchEngineSeeds,
      (s, r, b) => BlockFetchEngine.decodePrefix(s, r, b, opaqueFetchPoint, opaqueFetchPayload),
      (s, r, m) => BlockFetchEngine.encode(s, r, m, opaqueFetchPoint, opaqueFetchPayload)
    ),
    roundTrip(
      "txsubmission2",
      txSubStates,
      ChainSync.Role.values.toSeq,
      txSubmissionSeeds,
      TxSubmission2.decodePrefix,
      TxSubmission2.encode
    ),
    roundTrip(
      "keepalive",
      KeepAlive.State.values.toSeq,
      KeepAlive.Role.values.toSeq,
      netCorpus("keep-alive:keepAliveMessage"),
      (s, r, b) => KeepAlive.decodePrefix(s, r, b),
      (s, r, m) => KeepAlive.encode(s, r, m)
    ),
    roundTrip(
      "peersharing",
      PeerSharing.State.values.toSeq,
      PeerSharing.Role.values.toSeq,
      peerSharingSeeds,
      (s, r, b) => PeerSharing.decoder(s, r)(b),
      (s, r, m) => PeerSharing.encode(s, r, m)
    ),
    roundTrip(
      "peersharing-engine",
      PeerSharing.State.values.toSeq,
      PeerSharing.Role.values.toSeq,
      () =>
        Files
          .readAllLines(
            java.nio.file.Path.of(
              "fixtures/reference/ouroboros-network-protocol-codecs/peersharing.tsv"
            )
          )
          .asScala
          .toVector
          .map(row =>
            Bytes
              .fromHex(row.split("\t", -1)(9))
              .fold(
                error => throw new Violation(s"invalid retained PeerSharing wire: $error"),
                _.toArray
              )
          ),
      (s, r, b) => PeerSharingEngine.decodePrefix(s, r, b, opaquePeer),
      (s, r, m) => PeerSharingEngine.encode(s, r, m, opaquePeer)
    ),
    roundTrip(
      "leios-fetch",
      LeiosFetch.State.values.toSeq,
      Seq(()),
      leiosFetchSeeds,
      (s, _, b) => leiosResult(LeiosFetch.decodePrefix(s, b)),
      (_, _, m) => LeiosFetch.encode(m),
      leiosFetchEquivalent,
      (message, refused) =>
        (message, refused) match
          case (
                LeiosFetch.Message.Block(_),
                DecodeResult.Failed(
                  ProtocolError.Leios(LeiosWireError.BadField(2, LeiosField.EndorserBlock))
                )
              ) =>
            true
          case _ => false
    ),
    roundTrip(
      "leios-notify",
      LeiosNotify.State.values.toSeq,
      Seq(()),
      leiosNotifySeeds,
      (s, _, b) => leiosResult(LeiosNotify.decodePrefix(s, b)(using announcedHeaders)),
      (_, _, m) => LeiosNotify.encode(m),
      (left, right) =>
        (left, right) match
          // The hard-fork wrapper is canonicalised; the era and original inner header stay exact.
          case (
                LeiosNotify.Message.BlockAnnouncement(a),
                LeiosNotify.Message.BlockAnnouncement(b)
              ) =>
            (HfcHeader.decode(a), HfcHeader.decode(b)) match
              case (Right(x), Right(y)) => x == y
              case _                    => false
          case _ => left == right
    ),
    roundTrip(
      "local-state-query",
      LocalStateQuery.State.values.toSeq,
      ChainSync.Role.values.toSeq,
      netCorpus("local-state-query:localStateQueryMessage"),
      (s, r, b) => LocalStateQuery.decodePrefix(s, r, b, NtcQuery.reader),
      (s, r, m) => LocalStateQuery.encode(s, r, m, NtcQuery.reader)
    ),
    roundTrip(
      "local-state-query-engine",
      LocalStateQuery.State.values.toSeq,
      ChainSync.Role.values.toSeq,
      () =>
        val original = Files
          .readAllLines(
            java.nio.file.Path.of(
              "network/src/test/resources/upstream/ouroboros-network-protocol-codecs/localsq-behavior-actions.tsv"
            )
          )
          .asScala
          .toVector
          .map(row =>
            Bytes
              .fromHex(row.split("\t", -1)(6))
              .fold(
                error => throw new Violation(s"invalid retained LSQ acquire: $error"),
                _.toArray
              )
          )
        original ++ netCorpus("local-state-query:localStateQueryMessage")()
      ,
      (s, r, b) =>
        LocalStateQueryEngine.decodePrefix(s, r, b, opaquePoint, LocalStateQuery.QueryReader.items),
      (s, r, m) => LocalStateQueryEngine.encode(s, r, m, opaquePoint)
    ),
    roundTrip(
      "local-tx-submission",
      LocalTxSubmission.State.values.toSeq,
      ChainSync.Role.values.toSeq,
      () =>
        Corpus.transactions
          .take(6)
          .flatMap(tx =>
            LocalTxSubmission
              .encode(
                LocalTxSubmission.State.Idle,
                ChainSync.Role.Client,
                LocalTxSubmission.Message.SubmitTx(Bytes.fromArray(tx))
              )
              .toOption
              .map(_.toArray)
          ) ++
          netCorpus("local-tx-submission:localTxSubmissionMessage")(),
      LocalTxSubmission.decodePrefix(_, _, _, GenTx.reader),
      LocalTxSubmission.encode
    ),
    Target(
      "local-tx-submission-incremental",
      netCorpus("local-tx-submission:localTxSubmissionMessage"),
      probe("local-tx-submission-incremental") { b =>
        for state <- LocalTxSubmission.State.values; role <- ChainSync.Role.values do
          val decoder = LocalTxSubmission.incremental(state, role, GenTx.reader)
          val chunk = 1 + b.headOption.fold(0)(v => (v & 0xff) % 23)
          // the verdict and the length of input it was given at
          @tailrec def feed(
              end: Int,
              cursor: decoder.Cursor
          ): (DecodeResult[LocalTxSubmission.Message], Int) =
            val (next, result) = decoder.resume(cursor, b.take(end))
            if end == b.size || result != DecodeResult.NeedMore then (result, end)
            else feed(math.min(b.size, end + chunk), next)
          val (result, end) = feed(0, decoder.initial)
          seen("local-tx-submission-incremental", result.isInstanceOf[DecodeResult.Decoded[?]])
          req(
            result == LocalTxSubmission.decodePrefix(state, role, b.take(end), GenTx.reader),
            "fragmented submission differs"
          )
          // the reader only ends a transaction it refuses before the rest arrives; any other
          // verdict is the one without it, and the one of the whole input
          result match
            case DecodeResult.Failed(ProtocolError.UndecodableTransaction(_)) => ()
            case other =>
              req(
                other == LocalTxSubmission.decodePrefix(state, role, b.take(end)),
                "the transaction reader changed another verdict"
              )
              req(
                other == LocalTxSubmission.decodePrefix(state, role, b),
                "fragmented submission differs from the whole input"
              )
      }
    ),
    roundTrip(
      "local-tx-monitor",
      monitorStates,
      ChainSync.Role.values.toSeq,
      netCorpus("local-tx-monitor:localTxMonitorMessage"),
      LocalTxMonitor.decodePrefix(_, _, _),
      LocalTxMonitor.encode
    )
  )

  // --- node: blocks, headers, transactions ---------------------------------------------------------

  // Dijkstra's transactions are not of the shape these decoders read: the `dijkstra-*` targets cover
  // them, and its header is the Leios header
  private val shelleyEras: Vector[Era] =
    Era.values.toVector.filter(e => e != Era.Byron && e != Era.Dijkstra)

  /** The decoding entry points of Dijkstra (#54): the block of tag 8 through the node's block
    * decoder, the header by its era, the transaction in its mempool and block forms, and its body
    * at each level and its witness set, each seeded with the Conway to Dijkstra devnet chain and
    * the Leios testnet's blocks and sampled from the pinned `dijkstra.cddl`.
    */
  private val dijkstra: Vector[Target] =
    import xyz.kd5ujc.scarab.ledger.era.IsPhase2Valid
    import xyz.kd5ujc.scarab.ledger.era.dijkstra.{DijkstraTx, DijkstraTxWits}
    def tree(name: String)(read: xyz.kd5ujc.scarab.codec.Node => Boolean): Input => Unit =
      probe(name)(b => Cbor.decode(b).foreach(n => seen(name, read(n))))
    def hexBytes(h: String): Bytes = Bytes.fromHex(h).fold(e => sys.error(e.toString), identity)
    // a body read by the era decoder at each level: at the top as a transaction's with an empty
    // witness set, at the sub-transaction level as the one sub-transaction of a minimal top body
    def topBody(body: Bytes) =
      Cbor.decode(hexBytes("84") ++ body ++ hexBytes("a0f6f5")).toOption.map(DijkstraTx.inBlock)
    def subBody(body: Bytes) =
      Cbor
        .decode(hexBytes("84a4008001800200178183") ++ body ++ hexBytes("a0f6a0f6f5"))
        .toOption
        .map(DijkstraTx.inBlock)
    Vector(
      Target(
        "dijkstra-block",
        () => Corpus.dijkstraBlocks ++ Corpus.sampled("dijkstra:block", 20) ++ Corpus.tricky,
        probe("dijkstra-block") { b =>
          val decoded = Block.decodeShelley(b)
          seen("dijkstra-block", decoded.isRight)
          decoded.foreach {
            case d: Block.Dijkstra =>
              req(d.header.era == Era.Dijkstra, "a Dijkstra block's header is of another era")
              req(
                LeiosBlock.decode(b) == Right(d.block),
                "the node's block decoder and the Leios block decoder disagree"
              )
            case _ => ()
          }
        }
      ),
      Target(
        "dijkstra-header",
        () => Corpus.dijkstraHeaders ++ Corpus.sampled("dijkstra:header", 40) ++ Corpus.tricky,
        probe("dijkstra-header") { b =>
          val decoded = Header.fromRaw(Era.Dijkstra, b)
          seen("dijkstra-header", decoded.isRight)
          decoded.foreach { h =>
            req(h.raw == b, "the header does not keep its original bytes")
            // the hash of a Leios header is over its body's original bytes and its raw KES
            // signature (`LeiosHeader.hashedBytes`, cardano-ledger cf400247), not the input
            req(
              h.hash == Blake2b.hash256.hash(h.signable ++ h.kesSignature),
              "the header hash is not over its body's bytes and its raw signature"
            )
            req(
              LeiosHeader.decode(b).map(_.dijkstraView) == decoded,
              "the header by its era is not the Leios header"
            )
          }
        }
      ),
      Target(
        "dijkstra-tx-submitted",
        () =>
          Corpus.dijkstraSubmitted ++ Corpus
            .sampled("dijkstra:mempool_transaction", 40) ++ Corpus.tricky,
        probe("dijkstra-tx-submitted") { b =>
          val decoded = DijkstraTx.fromSubmission(b)
          seen("dijkstra-tx-submitted", decoded.isRight)
          decoded.foreach(t =>
            req(
              DijkstraTx.isValid(t) == IsPhase2Valid.Phase2Valid,
              "a submitted transaction is not valid"
            )
          )
        }
      ),
      Target(
        "dijkstra-tx-in-block",
        () =>
          Corpus.dijkstraInBlock ++ Corpus
            .sampled("dijkstra:block_transaction", 40) ++ Corpus.tricky,
        tree("dijkstra-tx-in-block")(DijkstraTx.inBlock(_).isRight)
      ),
      Target(
        "dijkstra-tx-one-pass",
        () =>
          Corpus.dijkstraSubmitted ++ Corpus.sampled("dijkstra:block_transaction", 40) ++
            Corpus.sampled("dijkstra:mempool_transaction", 40) ++ Corpus.tricky,
        in =>
          Probe.run("dijkstra-tx-one-pass", in, perByte = 4000L) {
            // the era decoder reads a transaction in one pass (#85): every refusal is the
            // decoder's; a transaction read in its block form has its body's hash as its id, reads
            // again from its block inclusion to itself, and reads from its mempool form to itself
            // but for the flag; one of its mempool form is valid. At most five decodes of the
            // transaction and two of its CBOR, so five times the allocation of one decoder
            import xyz.kd5ujc.scarab.ledger.era.{EraTxError, IsPhase2Valid}
            import xyz.kd5ujc.scarab.ledger.era.dijkstra.DijkstraTx as EraTx
            def decoders(r: Either[EraTxError, ?], what: String): Unit = r.left.foreach {
              case EraTxError.Decode(_) => ()
              case other                => req(false, s"$what is refused by no decoder: $other")
            }
            val b = raw(in)
            val submitted = EraTx.fromSubmission(b)
            decoders(submitted, "a mempool form")
            submitted.foreach(t =>
              req(EraTx.isValid(t) == IsPhase2Valid.Phase2Valid, "a mempool form is not valid")
            )
            Cbor.decode(b).foreach { n =>
              val read = EraTx.inBlock(n)
              decoders(read, "a block form")
              for
                t <- read
                xs <- n.value match
                  case xyz.kd5ujc.scarab.codec.Value.Arr(xs) => Right(xs)
                  case _                                     => Left(())
              do
                req(
                  t.id == Blake2b.hash256.hash(xs(0).original),
                  "a block form's id is not its body's hash"
                )
                req(
                  Cbor.decode(EraTx.forBlockInclusion(t)).map(EraTx.inBlock) == Right(Right(t)),
                  "a block inclusion reads otherwise"
                )
                val mempool =
                  Bytes.wrap(Array(0x83.toByte)) ++ xs(0).original ++ xs(1).original ++
                    xs(2).original
                req(
                  EraTx.fromSubmission(mempool).map(EraTx.withIsValid(_, EraTx.isValid(t))) ==
                    Right(t),
                  "a block form reads otherwise in its mempool form"
                )
              seen("dijkstra-tx-one-pass", read.isRight || submitted.isRight)
            }
          }
      ),
      Target(
        "conway-tx-one-pass",
        () =>
          Corpus.transactionsOf(Era.Conway) ++ Corpus.sampled("conway:transaction", 40) ++
            Corpus.tricky,
        in =>
          Probe.run(
            "conway-tx-one-pass",
            in,
            perByte = 2500L * 4 * StateLayout.values.length
          ) {
            // Conway's era decoders read a transaction in one pass as the two passes they replaced
            // did (#85): the same transaction or the same refusal, in its mempool form and, when
            // its bytes split into parts, in its block form, at every layout. Four decodes of the
            // transaction at each layout, the two passes allocating most
            import xyz.kd5ujc.scarab.ledger.era.conway.ConwayTx
            val b = raw(in)
            val parts = DetachedRecords
              .read(b, Cbor.Limits.Unbounded, DetachedRecords.Shapes.transaction(Era.Conway))(
                LedgerDecodeError.Syntax(_)
              )(Tx.envelopeParts(_, Era.Conway))
              .toOption
            StateLayout.values.foreach { layout =>
              val submitted = ConwayTx.fromEnvelope(b, layout)
              req(
                submitted == ConwayTx.fromEnvelopeByFlat(b, layout),
                "a mempool form reads otherwise in one pass"
              )
              parts.foreach(t =>
                req(
                  ConwayTx.decode(t, layout) == ConwayTx.decodeByFlat(t, layout),
                  "a block form reads otherwise in one pass"
                )
              )
              seen("conway-tx-one-pass", submitted.isRight)
            }
          }
      ),
      Target(
        "dijkstra-tx-body",
        () =>
          Corpus.dijkstraParts(0) ++ Corpus.sampled("dijkstra:transaction_body", 60) ++
            Corpus.tricky,
        tree("dijkstra-tx-body") { n =>
          val top = topBody(n.original).getOrElse(Left(()))
          val sub = subBody(n.original).getOrElse(Left(()))
          // a top-level body requires the fee (key 2), which a sub-transaction's body may not hold,
          // so no body reads at both levels
          req(!(top.isRight && sub.isRight), "a body is read at both levels")
          top.isRight || sub.isRight
        }
      ),
      Target(
        "dijkstra-tx-witnesses",
        () =>
          Corpus.dijkstraParts(1) ++ Corpus.sampled("dijkstra:transaction_witness_set", 60) ++
            Corpus.tricky,
        tree("dijkstra-tx-witnesses")(DijkstraTxWits.decode(_).isRight)
      )
    )

  /** What the differential targets of Shelley's, Allegra's and Mary's era decoders (#85) share.
    * Each holds an era's decoder to the flat decoder at that era, the path the node runs for it, at
    * every layout: the two give the same verdict, a refusal of the era's decoder is a decoder's,
    * and an accepted value is the flat value field by field (the era's test kit's differences). The
    * refusal's case is not compared: the era's update decoder names its own site (the eras'
    * differential suites). Each reads its input once in the flat decoder and once in the era's at
    * each layout, within the allocation bound of those decoders (`perByte`).
    */
  private[fuzz] object EarlyEras:
    import xyz.kd5ujc.scarab.codec.Value
    import xyz.kd5ujc.scarab.ledger.era.{DecodedBlock, EraTxError, ShelleyBlockBody, TxLevel}
    import xyz.kd5ujc.scarab.ledger.era.Tx as LevelTx
    import xyz.kd5ujc.scarab.ledger.state.EraTag

    val layouts: Vector[StateLayout] = StateLayout.values.toVector
    val perByte: Long = 2500L * (1 + layouts.length)
    def hexBytes(h: String): Bytes = Bytes.fromHex(h).fold(e => sys.error(e.toString), identity)

    // the reference's body of one input, one output, a fee and a time to live, with key 4 added:
    // a certificate list read as a body's (`ShelleyTxDifferentialSuite`); Allegra's and Mary's
    // bodies read the time to live as their validity interval's end
    val base: Bytes = hexBytes(
      "a50081825820111111111111111111111111111111111111111111111111111111111111111100018182581d61" +
        "222222222222222222222222222222222222222222222222222222221a001e8480021a00030d40031903e804"
    )

    // the same body before and after its output's value: a value read as an output's
    val beforeValue: Bytes = hexBytes(
      "a40081825820111111111111111111111111111111111111111111111111111111111111111100018182581d61" +
        "22222222222222222222222222222222222222222222222222222222"
    )
    val afterValue: Bytes = hexBytes("021a00030d40031903e8")
    // `base` with key 9 in place of key 4: a mint read as a body's
    val mintBase: Bytes = base.take(base.size - 1) ++ hexBytes("09")

    /** The recorded blocks of `era` with transactions, and a few without (most of the era walk's
      * are empty), and the reference's recorded block bodies after a recorded header.
      */
    def recordedBlockSeeds(era: Era, blockTag: Byte): Vector[Array[Byte]] =
      val (full, empty) = Corpus
        .recordedBlocks(era)
        .partition(b =>
          Block.decodeShelley(Bytes.fromArray(b)).toOption.exists {
            case s: Block.Shelley => s.transactions.nonEmpty
            case _                => false
          }
        )
      full ++ empty.take(10) ++ Corpus.referenceBlocks(era, blockTag)

    /** The reference's rows of `era` and `kind` from the corpora the typed loader does not read. */
    def cases(era: Era, kind: Corpus.CaseKind): Vector[Array[Byte]] =
      Corpus.referenceCases(era, kind).map(_.bytes)

    /** The certificate lists of `bodies`, and the recorded lists that unregister a credential. */
    def certLists(bodies: Vector[Array[Byte]]): Vector[Array[Byte]] =
      Corpus.bodyField(bodies, 4) ++ Corpus.recordedUnregistrations

    /** The verdicts both ways: alike, a refusal of the era's a decoder's, and an accepted value the
      * flat one. Whether the era's decoder accepted.
      */
    def alike[A, F](name: String)(
        flat: Either[?, F],
        era: StateLayout => Either[EraTxError, A]
    )(differences: (A, F, StateLayout) => Vector[String]): Boolean =
      layouts
        .map { l =>
          val e = era(l)
          req(e.isRight == flat.isRight, s"$name: the flat decoder says $flat, the era's $e")
          e.left.foreach {
            case EraTxError.Decode(_) => ()
            case other                => req(false, s"$name: refused by no decoder: $other")
          }
          for a <- e; f <- flat do
            val d = differences(a, f, l)
            req(d.isEmpty, s"$name at $l: ${d.mkString("; ")}")
          e.isRight
        }
        .forall(identity)

    def target(name: String, seeds: () => Vector[Array[Byte]])(check: Bytes => Boolean): Target =
      Target(name, seeds, in => Probe.run(name, in, perByte = perByte)(seen(name, check(raw(in)))))

    /** A block of `era` read by the era's block body reader against the flat block's transactions:
      * alike, with the body's hash and size computed from the input's own segments apart from both
      * decoders, its size the flat block's, and each transaction the flat one field by field.
      */
    def blockBody[E <: EraTag](name: String, era: Era)(
        read: (DecodedBlock, StateLayout) => Either[EraTxError, ShelleyBlockBody[E]],
        txDifferences: (LevelTx[TxLevel.Top, E], Tx, StateLayout) => Vector[String]
    )(b: Bytes): Boolean =
      DecodedBlock.decode(b) match
        case Right(Right(d)) if d.block.era == era =>
          val flat = d.block.transactions.traverse(Tx.fromBlock(_, era))
          // the three segments after the header, from the input's own bytes (split as the
          // reference reads a block, its detached records among them, by the production shape of
          // a block, `DetachedRecords.Shapes.block`): the body's hash is the Blake2b-256 digest of
          // their digests (`hashShelleySegWits`,
          // `eras/shelley/impl/src/Cardano/Ledger/Shelley/BlockBody/Internal.hs:211-229`,
          // cardano-ledger f649f975), and its size their bytes' length, computed here apart from
          // both decoders
          val segments = DetachedRecords
            .read(b, Cbor.Limits.Unbounded, DetachedRecords.Shapes.block)(_ => ())(root =>
              root.value match
                case Value.Arr(Vector(_, block)) =>
                  block.value match
                    case Value.Arr(Vector(_, bodies, wits, aux)) =>
                      Right(Vector(bodies, wits, aux).map(_.original))
                    case _ => Left(())
                case _ => Left(())
            )
            .toOption
          alike(name)(flat, read(d, _)) { (body, txs, l) =>
            val hash = segments.fold(Vector("the block's segments are not read"))(segs =>
              Option
                .when(
                  body.hash.bytes != Blake2b.hash256.hash(
                    segs.map(Blake2b.hash256.hash).foldLeft(Bytes(Vector.empty[Byte]))(_ ++ _)
                  )
                )("the body's hash is not its segments'")
                .toVector
            )
            val size = segments.fold(Vector.empty[String])(segs =>
              Option
                .when(body.size != segs.map(_.size.toLong).sum)(
                  "the body's size is not its segments'"
                )
                .toVector
            ) ++ Option
              .when(body.size != d.block.bodySize)("the body's size is not the flat block's")
              .toVector
            val count = Option
              .when(body.txs.size != txs.size)("the transactions' count differs")
              .toVector
            hash ++ size ++ count ++ body.txs.zip(txs).flatMap(txDifferences(_, _, l))
          }
        case _ => false

  /** Shelley's era decoders (#85) against the flat decoder at Shelley ([[EarlyEras]]): its body,
    * its certificates in a body, its witness set, its auxiliary data, its transaction in its
    * submitted and its block form, and its block body.
    */
  private val shelley: Vector[Target] =
    import EarlyEras.*
    import xyz.kd5ujc.scarab.ledger.era.shelley.{
      ShelleyTestKit,
      ShelleyTx,
      ShelleyTxAuxData,
      ShelleyTxBody,
      ShelleyTxWits
    }
    def tag(rule: String) = s"shelley:$rule"
    // A whole transaction is read twice, as submitted and as a block carries it: two targets
    // (`shelley-tx-whole` and `shelley-tx-whole-in-block`) share these seeds, so each pass has the
    // allocation bound of the decoders it runs (`perByte`)
    def wholeTxSeeds: Vector[Array[Byte]] =
      Corpus.transactionsOf(Era.Shelley) ++ Corpus.auxiliaryTransactions(Era.Shelley) ++
        cases(Era.Shelley, Corpus.CaseKind.Transaction) ++
        Corpus.sampled(tag("transaction"), 40) ++ Corpus.tricky
    Vector(
      target(
        "shelley-tx-body",
        () =>
          Corpus.txBodies(Era.Shelley) ++ cases(Era.Shelley, Corpus.CaseKind.Body) ++
            Corpus.sampled(tag("transaction_body"), 60) ++ Corpus.tricky
      )(b =>
        alike("shelley-tx-body")(TxBody.decode(b, Era.Shelley), ShelleyTxBody.decode(b, _))(
          ShelleyTestKit.bodyDifferences
        )
      ),
      target(
        "shelley-tx-certs",
        () =>
          certLists(Corpus.txBodies(Era.Shelley)) ++
            Corpus.sampled(tag("certificate"), 60).map(c => Array(0x81.toByte) ++ c) ++
            Corpus.tricky
      ) { b =>
        val body = base ++ b
        alike("shelley-tx-certs")(TxBody.decode(body, Era.Shelley), ShelleyTxBody.decode(body, _))(
          ShelleyTestKit.bodyDifferences
        )
      },
      target(
        "shelley-tx-witnesses",
        () =>
          Corpus.txWitnesses(Era.Shelley) ++ cases(Era.Shelley, Corpus.CaseKind.Witnesses) ++
            Corpus.sampled(tag("transaction_witness_set"), 60) ++ Corpus.tricky
      )(b =>
        alike("shelley-tx-witnesses")(
          Witnesses.decode(b, Era.Shelley),
          _ => ShelleyTxWits.decode(b)
        )((w, f, _) => ShelleyTestKit.witsDifferences(w, f))
      ),
      target(
        "shelley-tx-aux",
        () =>
          Corpus.txAux(Era.Shelley) ++ cases(Era.Shelley, Corpus.CaseKind.Auxiliary) ++
            Corpus.sampled(tag("metadata"), 60) ++ Corpus.tricky
      )(b =>
        // the production flat reader's verdict; once both accept, the flat readers' projection
        // must read it too and hold the era's fields (`auxDifferences` names its refusal)
        alike("shelley-tx-aux")(
          ShelleyTestKit.flatAuxVerdict(b),
          _ => ShelleyTxAuxData.decode(b)
        )((a, _, _) => ShelleyTestKit.auxDifferences(a, b))
      ),
      target("shelley-tx-whole", () => wholeTxSeeds)(b =>
        alike("shelley-tx-whole")(Tx.fromEnvelope(b, Era.Shelley), ShelleyTx.fromEnvelope(b, _))(
          ShelleyTestKit.txDifferences
        )
      ),
      target("shelley-tx-whole-in-block", () => wholeTxSeeds)(b =>
        Corpus
          .asTransaction(b, Era.Shelley)
          .exists(t =>
            alike("shelley-tx-whole-in-block")(
              Tx.fromBlock(t, Era.Shelley),
              ShelleyTx.decode(t, _)
            )(ShelleyTestKit.txDifferences)
          )
      ),
      target(
        "shelley-block-body",
        () =>
          Corpus.blocksOf(Era.Shelley) ++ recordedBlockSeeds(Era.Shelley, 0x02.toByte) ++
            Corpus.sampled(tag("block"), 20).map(b => Array(0x82.toByte, 0x02.toByte) ++ b) ++
            Corpus.tricky
      )(
        blockBody("shelley-block-body", Era.Shelley)(
          ShelleyTestKit.blockBody,
          ShelleyTestKit.txDifferences
        )
      )
    )

  /** The seeds of Allegra's and Mary's targets ([[allegra]], [[mary]]): the recorded transactions
    * and blocks of the era, read whole, the reference CLI's seed, the reference's decoder corpora's
    * rows and historical auxiliary data, and the era's CDDL samples.
    */
  private final class AllegraMarySeeds(era: Era, prefix: String, blockTag: Byte):
    import xyz.kd5ujc.scarab.ledger.era.allegra.AllegraMaryTestKit.referenceRows
    private def tag(rule: String) = s"$prefix:$rule"
    private def recorded: Vector[Array[Byte]] =
      Corpus.transactionsOf(era) ++ Corpus.recordedTransactions(era)
    // a witness set of every time-lock form: a signature, a start, an end, all, any and at least
    // one of a signature (`AllegraMaryTxDifferentialSuite`'s crafted witness sets)
    private val timelocks: Vector[Array[Byte]] =
      val sig = "8200581c" + "22" * 28
      val scripts = Vector(sig, "820401", "82051864", s"820181$sig", s"820281$sig", s"83030181$sig")
      Vector(s"a10186${scripts.mkString}", s"a10181$sig")
        .map(h => EarlyEras.hexBytes(h).toArray)
    def bodies: Vector[Array[Byte]] =
      Corpus.txBodies(era) ++ Corpus.transactionParts(recorded, 0) ++
        referenceRows(era).bodies ++ EarlyEras.cases(era, Corpus.CaseKind.Body)
    def body: Vector[Array[Byte]] =
      bodies ++ Corpus.sampled(tag("transaction_body"), 60) ++ Corpus.tricky
    def certs: Vector[Array[Byte]] =
      EarlyEras.certLists(bodies) ++
        Corpus.sampled(tag("certificate"), 60).map(c => Array(0x81.toByte) ++ c) ++ Corpus.tricky
    def witnesses: Vector[Array[Byte]] =
      Corpus.txWitnesses(era) ++ Corpus.transactionParts(recorded, 1) ++
        referenceRows(era).witnesses ++ EarlyEras.cases(era, Corpus.CaseKind.Witnesses) ++
        timelocks ++
        Corpus.sampled(tag("transaction_witness_set"), 60) ++ Corpus.tricky
    def aux: Vector[Array[Byte]] =
      Corpus.txAux(era) ++ Corpus.auxiliaryData(era) ++
        EarlyEras.cases(era, Corpus.CaseKind.Auxiliary) ++
        Corpus.sampled(tag("auxiliary_data"), 60) ++ Corpus.tricky
    // A whole transaction is read twice, as submitted and as a block carries it: two targets share
    // these seeds, so each pass has the allocation bound of the decoders it runs (`perByte`)
    def wholeTx: Vector[Array[Byte]] =
      recorded ++ referenceRows(era).transactions ++
        EarlyEras.cases(era, Corpus.CaseKind.Transaction) ++
        Corpus.auxiliaryTransactions(era) ++ Corpus.sampled(tag("transaction"), 40) ++ Corpus.tricky
    def blocks: Vector[Array[Byte]] =
      Corpus.blocksOf(era) ++ EarlyEras.recordedBlockSeeds(era, blockTag) ++
        Corpus.sampled(tag("block"), 20).map(b => Array(0x82.toByte, blockTag) ++ b) ++
        Corpus.tricky

  /** Allegra's era decoders (#85) against the flat decoder at Allegra ([[EarlyEras]]): its body,
    * its certificates in a body, its witness set with its time-lock scripts, its auxiliary data
    * with the native scripts of its array form, its transaction in its submitted and its block
    * form, and its block body.
    */
  private val allegra: Vector[Target] =
    import EarlyEras.*
    import xyz.kd5ujc.scarab.ledger.era.allegra.{
      AllegraMaryTestKit,
      AllegraTx,
      AllegraTxAuxData,
      AllegraTxBody,
      AllegraTxWits
    }
    val seeds = AllegraMarySeeds(Era.Allegra, "allegra", 0x03.toByte)
    def body(name: String)(b: Bytes): Boolean =
      alike(name)(TxBody.decode(b, Era.Allegra), AllegraTxBody.decode(b, _))(
        AllegraMaryTestKit.allegraBodyDifferences
      )
    Vector(
      target("allegra-tx-body", () => seeds.body)(body("allegra-tx-body")),
      target("allegra-tx-certs", () => seeds.certs)(b => body("allegra-tx-certs")(base ++ b)),
      target("allegra-tx-witnesses", () => seeds.witnesses)(b =>
        alike("allegra-tx-witnesses")(
          Witnesses.decode(b, Era.Allegra),
          _ => AllegraTxWits.decode(b)
        )((w, f, _) => AllegraMaryTestKit.allegraWitsDifferences(w, f))
      ),
      target("allegra-tx-aux", () => seeds.aux)(b =>
        // the production flat reader's verdict; once both accept, the flat readers' projection
        // must read it too and hold the era's fields (`allegraAuxDifferences` names its refusal)
        alike("allegra-tx-aux")(
          AllegraMaryTestKit.flatAuxVerdict(b, Era.Allegra),
          _ => AllegraTxAuxData.decode(b)
        )((a, _, _) => AllegraMaryTestKit.allegraAuxDifferences(a, b))
      ),
      target("allegra-tx-whole", () => seeds.wholeTx)(b =>
        alike("allegra-tx-whole")(Tx.fromEnvelope(b, Era.Allegra), AllegraTx.fromEnvelope(b, _))(
          AllegraMaryTestKit.allegraTxDifferences
        )
      ),
      target("allegra-tx-whole-in-block", () => seeds.wholeTx)(b =>
        Corpus
          .asTransaction(b, Era.Allegra)
          .exists(t =>
            alike("allegra-tx-whole-in-block")(
              Tx.fromBlock(t, Era.Allegra),
              AllegraTx.decode(t, _)
            )(AllegraMaryTestKit.allegraTxDifferences)
          )
      ),
      target("allegra-block-body", () => seeds.blocks)(
        blockBody("allegra-block-body", Era.Allegra)(
          AllegraMaryTestKit.allegraBlockBody,
          AllegraMaryTestKit.allegraTxDifferences
        )
      )
    )

  /** Mary's era decoders (#85) against the flat decoder at Mary ([[EarlyEras]]): those of
    * [[allegra]], and its multi-asset value, in an output of a body, and its mint, in a body.
    */
  private val mary: Vector[Target] =
    import EarlyEras.*
    import xyz.kd5ujc.scarab.ledger.era.allegra.AllegraMaryTestKit
    import xyz.kd5ujc.scarab.ledger.era.mary.{MaryTx, MaryTxAuxData, MaryTxBody, MaryTxWits}
    val seeds = AllegraMarySeeds(Era.Mary, "mary", 0x04.toByte)
    def body(name: String)(b: Bytes): Boolean =
      alike(name)(TxBody.decode(b, Era.Mary), MaryTxBody.decode(b, _))(
        AllegraMaryTestKit.maryBodyDifferences
      )
    Vector(
      target("mary-tx-body", () => seeds.body)(body("mary-tx-body")),
      target("mary-tx-certs", () => seeds.certs)(b => body("mary-tx-certs")(base ++ b)),
      target(
        "mary-tx-value",
        () => Corpus.outputValues(seeds.bodies) ++ Corpus.sampled("mary:value", 60) ++ Corpus.tricky
      )(b => body("mary-tx-value")(beforeValue ++ b ++ afterValue)),
      target(
        "mary-tx-mint",
        () => Corpus.bodyField(seeds.bodies, 9) ++ Corpus.sampled("mary:mint", 60) ++ Corpus.tricky
      )(b => body("mary-tx-mint")(mintBase ++ b)),
      target("mary-tx-witnesses", () => seeds.witnesses)(b =>
        alike("mary-tx-witnesses")(
          Witnesses.decode(b, Era.Mary),
          _ => MaryTxWits.decode(b)
        )((w, f, _) => AllegraMaryTestKit.maryWitsDifferences(w, f))
      ),
      target("mary-tx-aux", () => seeds.aux)(b =>
        // the production flat reader's verdict; once both accept, the flat readers' projection
        // must read it too and hold the era's fields (`maryAuxDifferences` names its refusal)
        alike("mary-tx-aux")(
          AllegraMaryTestKit.flatAuxVerdict(b, Era.Mary),
          _ => MaryTxAuxData.decode(b)
        )((a, _, _) => AllegraMaryTestKit.maryAuxDifferences(a, b))
      ),
      target("mary-tx-whole", () => seeds.wholeTx)(b =>
        alike("mary-tx-whole")(Tx.fromEnvelope(b, Era.Mary), MaryTx.fromEnvelope(b, _))(
          AllegraMaryTestKit.maryTxDifferences
        )
      ),
      target("mary-tx-whole-in-block", () => seeds.wholeTx)(b =>
        Corpus
          .asTransaction(b, Era.Mary)
          .exists(t =>
            alike("mary-tx-whole-in-block")(Tx.fromBlock(t, Era.Mary), MaryTx.decode(t, _))(
              AllegraMaryTestKit.maryTxDifferences
            )
          )
      ),
      target("mary-block-body", () => seeds.blocks)(
        blockBody("mary-block-body", Era.Mary)(
          AllegraMaryTestKit.maryBlockBody,
          AllegraMaryTestKit.maryTxDifferences
        )
      )
    )

  private def eraSeeds(
      fixtures: Era => Vector[Array[Byte]],
      rule: String
  )(era: Era): () => Vector[Array[Byte]] = () =>
    fixtures(era) ++ Corpus.sampled(s"${era.toString.toLowerCase}:$rule", 40) ++ Corpus.tricky

  /** Transaction ids of a LocalTxMonitor `MsgHasTx`: `[era, h'32 bytes']` and `[era, chunked]` for
    * each of the eight eras, and Byron's `[0, [constructor, h'32 bytes']]` for constructors 0 to 4.
    */
  private def txIdSeeds: Vector[Array[Byte]] =
    val hash = Array.tabulate[Byte](32)(i => (i * 7 + 1).toByte)
    val chunked = Array[Byte](0x5f, 0x50) ++ hash.take(16) ++ Array[Byte](0x50) ++
      hash.drop(16) ++ Array[Byte](0xff.toByte)
    val eras = (0 to 7).toVector.flatMap { era =>
      Vector(
        Array[Byte](0x82.toByte, era.toByte, 0x58, 0x20) ++ hash,
        Array[Byte](0x82.toByte, era.toByte) ++ chunked
      )
    }
    val byron = (0 to 4).toVector.map(c =>
      Array[Byte](0x82.toByte, 0x00, 0x82.toByte, c.toByte, 0x58, 0x20) ++ hash
    )
    eras ++ byron

  /** Whether every part of the body of `b`, a block of Shelley, Allegra or Mary, is read by its
    * era's own decoder of it: each body, each witness set and each auxiliary data value of the
    * segments the block decoder read, in the pool parameters' layout of the `block` target; none
    * for a block of another era.
    */
  private def preAlonzoPartsRead(b: Block.Shelley): Option[Boolean] =
    import xyz.kd5ujc.scarab.ledger.era.EraTxError
    import xyz.kd5ujc.scarab.ledger.era.allegra.{AllegraTxAuxData, AllegraTxBody, AllegraTxWits}
    import xyz.kd5ujc.scarab.ledger.era.mary.{MaryTxAuxData, MaryTxBody, MaryTxWits}
    import xyz.kd5ujc.scarab.ledger.era.shelley.{ShelleyTxAuxData, ShelleyTxBody, ShelleyTxWits}
    val layout = xyz.kd5ujc.scarab.protocol.StateLayout.Node11_1
    def parts(
        body: Bytes => Either[EraTxError, ?],
        wits: Bytes => Either[EraTxError, ?],
        aux: Bytes => Either[EraTxError, ?]
    ): Boolean =
      def items(segment: Bytes): Vector[xyz.kd5ujc.scarab.codec.Node] =
        Cbor
          .decode(segment)
          .toOption
          .fold(Vector.empty)(_.value match
            case xyz.kd5ujc.scarab.codec.Value.Arr(xs) => xs
            case _                                     => Vector.empty)
      def values(segment: Bytes): Vector[xyz.kd5ujc.scarab.codec.Node] =
        Cbor
          .decode(segment)
          .toOption
          .fold(Vector.empty)(_.value match
            case xyz.kd5ujc.scarab.codec.Value.Map(kvs) => kvs.map(_._2)
            case _                                      => Vector.empty)
      b.segments match
        case Vector(bodies, witnesses, auxiliary) =>
          items(bodies).forall(n => body(n.original).isRight) &&
          items(witnesses).forall(n => wits(n.original).isRight) &&
          values(auxiliary).forall(n => aux(n.original).isRight)
        case _ => false
    b.era match
      case Era.Shelley =>
        Some(parts(ShelleyTxBody.decode(_, layout), ShelleyTxWits.decode, ShelleyTxAuxData.decode))
      case Era.Allegra =>
        Some(parts(AllegraTxBody.decode(_, layout), AllegraTxWits.decode, AllegraTxAuxData.decode))
      case Era.Mary =>
        Some(parts(MaryTxBody.decode(_, layout), MaryTxWits.decode, MaryTxAuxData.decode))
      case Era.Byron | Era.Alonzo | Era.Babbage | Era.Conway | Era.Dijkstra => None

  private val node: Vector[Target] =
    Vector(
      Target(
        "block",
        () => Corpus.blocks ++ Corpus.sampledEras("block", "alonzo") ++ Corpus.tricky,
        probe("block") { b =>
          seen("block", Block.decode(b, Corpus.byronEpochSlots).isRight)
          // The general decoder also admits Byron; compare the two Shelley-only contracts.
          val shelley =
            Block.decodeShelley(b).toOption.collect { case block: Block.Shelley => block }
          val prepared = xyz.kd5ujc.scarab.node.NodeRules
            .decodeShelley(b, xyz.kd5ujc.scarab.protocol.StateLayout.Node11_1)
          // A Shelley, Allegra or Mary block is prepared by its era's reader, which reads every part
          // of the body as the reference's block decoder does (#85, stage 5's switch): the block
          // decoder's reading where each part (every body, every witness set, every auxiliary
          // value, a dropped duplicate's among them) is read by the era's own decoder of it, and
          // none where one is not, both refusing such a block. Every other block is prepared as the
          // block decoder read it, or not at all where it refuses it.
          shelley.flatMap(b => preAlonzoPartsRead(b)) match
            case Some(true) =>
              req(
                prepared.map(_.envelope) == shelley,
                "a Shelley-era block whose parts its era reads is not prepared as decoded"
              )
            case Some(false) =>
              req(
                prepared.isEmpty,
                "a Shelley-era block a part of which its era refuses is prepared"
              )
            case None =>
              req(
                prepared.map(_.envelope) == shelley,
                "Shelley block decoding and preparation disagree"
              )
        }
      ),
      Target(
        "block-header-alone",
        () => Corpus.blocks ++ Corpus.sampledEras("block", "alonzo") ++ Corpus.tricky,
        in =>
          // Two decoder calls retain the normal linear allocation allowance per call.
          Probe.run("block-header-alone", in, perByte = 2000L) {
            val b = raw(in)
            val header = Block.decodeHeader(b, Corpus.byronEpochSlots)
            seen("block-header-alone", header.isRight)
            // the header read alone is the decoded block's header, and a refusal of it is decode's
            Block.decode(b, Corpus.byronEpochSlots) match
              case Right(block) =>
                req(header == Right(block.header), "the header read alone is not the block's")
              case Left(error) =>
                req(header.left.forall(_ == error), "the header read alone is refused otherwise")
          }
      ),
      Target(
        "block-decoder-version-12",
        () => Corpus.blocks ++ Corpus.sampledEras("block", "alonzo") ++ Corpus.tricky,
        probe("block-decoder-version-12") { b =>
          val decoded = Block.decodeShelley(b, _ => DecoderVersion.Dijkstra)
          seen("block-decoder-version-12", decoded.isRight)
          decoded.foreach {
            case block: Block.Shelley =>
              req(
                Header.fromRaw(block.era, block.header.raw, DecoderVersion.Dijkstra) ==
                  Right(block.header),
                "an explicit-version block and its header disagree"
              )
              block.transactions.foreach(t => Tx.fromBlock(t, block.era, DecoderVersion.Dijkstra))
            case _ => ()
          }
        }
      ),
      Target(
        "header-envelope",
        () =>
          Corpus.headerEnvelopes ++ Corpus.sampled("chainsync-header:header", 60) ++ Corpus.tricky,
        probe("header-envelope") { b =>
          seen("header-envelope", Header.fromEnvelope(b, Corpus.byronEpochSlots).isRight)
        }
      ),
      Target(
        "leios-header-envelope",
        () => Corpus.leiosEnvelopes ++ Corpus.headerEnvelopes.take(10) ++ Corpus.tricky,
        probe("leios-header-envelope") { b =>
          seen("leios-header-envelope", HfcHeader.decode(b).isRight)
          // The reference reads longer-than-shortest heads, so an input need not be its own
          // encoding. Known headers retain their raw bytes; unknown-era payloads are canonicalized
          // by HfcHeader.encode. Both forms must be stable after that first encoding.
          HfcHeader.decode(b).foreach { h =>
            HfcHeader.encode(h) match
              case Right(e) =>
                val again = HfcHeader.decode(e)
                (h, again) match
                  case (
                        HfcHeader.Unrecognised(index, payload),
                        Right(HfcHeader.Unrecognised(nextIndex, nextPayload))
                      ) =>
                    req(nextIndex == index, "the canonical envelope changes the era index")
                    val originalValue = Cbor.decode(payload).map(_.value)
                    val nextValue = Cbor.decode(nextPayload).map(_.value)
                    req(
                      originalValue.isRight && nextValue == originalValue,
                      "the canonical envelope changes the payload value"
                    )
                  case _ =>
                    req(again == Right(h), "the canonical envelope does not decode to its header")
                    // Known headers only canonicalize definite heads: equal size means equal bytes.
                    // Unknown payloads may instead replace indefinite containers without shrinking.
                    if b.size == e.size then
                      req(e == b, "a same-size envelope differs from its input")
                req(
                  again.toOption.map(HfcHeader.encode) == Some(Right(e)),
                  "the canonical envelope is not stable"
                )
              case Left(_) => req(false, "a decoded envelope does not encode")
          }
        }
      ),
      Target(
        "leios-header",
        () => Corpus.leiosHeaders ++ Corpus.tricky,
        probe("leios-header") { b =>
          seen("leios-header", LeiosHeader.decode(b).isRight)
          LeiosHeader.decode(b).foreach { h =>
            req(h.raw == b, "the header does not keep its original bytes")
            // the hash of a Leios header is over its body's original bytes and its raw KES
            // signature (`LeiosHeader.hashedBytes`, cardano-ledger cf400247), not the input
            req(
              h.hash == Blake2b.hash256.hash(h.signable ++ h.kesSignature),
              "the header hash is not over its body's bytes and its raw signature"
            )
          }
        }
      ),
      Target(
        "leios-block",
        () => Corpus.leiosBlocks ++ Corpus.tricky,
        probe("leios-block") { b =>
          val decoded = LeiosBlock.decode(b)
          seen("leios-block", decoded.isRight)
          decoded.foreach(_.faults)
        }
      ),
      Target(
        "header-byron",
        () => Corpus.byronHeaders ++ Corpus.tricky,
        probe("header-byron") { b =>
          seen("header-byron", Header.byronFromRaw(b, true, Corpus.byronEpochSlots).isRight)
          seen("header-byron", Header.byronFromRaw(b, false, Corpus.byronEpochSlots).isRight)
        }
      ),
      Target(
        "byron-body",
        () => Corpus.byronBodies ++ Corpus.tricky,
        probe("byron-body") { b => seen("byron-body", ByronBody.decode(b).isRight) }
      ),
      Target(
        "byron-address",
        () => Corpus.byronAddresses ++ Corpus.tricky,
        probe("byron-address") { b => seen("byron-address", ByronAddress.decode(b).isRight) }
      ),
      Target(
        "byron-mempool-payload",
        () => Corpus.byronPayloads ++ Corpus.tricky,
        probe("byron-mempool-payload") { b =>
          val read = ByronTransport.mempoolPayload(b)
          seen("byron-mempool-payload", read.isRight)
          // a payload read whole is read in a submission too, and gets the era mismatch there
          read.foreach(_ =>
            req(
              LocalSubmission
                .unwrap(Bytes(Vector(0x82.toByte, 0x00.toByte)) ++ b)
                .flatMap(
                  MempoolState.read(_, xyz.kd5ujc.scarab.protocol.ReferenceBuild.Release11_2)
                ) == Right(MempoolState.Read.Foreign(0)),
              "a payload the decoder reads is refused when submitted"
            )
          )
        }
      ),
      Target(
        "tx-submitted",
        () => Corpus.transactions ++ Corpus.sampled("conway:transaction", 40) ++ Corpus.tricky,
        probe("tx-submitted") { b => seen("tx-submitted", MempoolState.parse(b).isRight) }
      ),
      Target(
        "tx-local-submission-unwrap",
        () =>
          Corpus.transactions.take(10).flatMap { t =>
            Vector(
              Array(0x82.toByte, 0x06.toByte) ++ t,
              Array(0x82.toByte, 0x06.toByte, 0xd8.toByte, 0x18.toByte) ++ Bytes
                .fromArray(Array(0x58.toByte, t.length.min(255).toByte))
                .toArray ++ t.take(255)
            )
          } ++ Corpus.tricky,
        probe("tx-local-submission-unwrap") { b =>
          seen("tx-local-submission-unwrap", LocalSubmission.unwrap(b).isRight)
        }
      ),
      Target(
        "ntc-tx-id",
        () => txIdSeeds ++ Corpus.tricky,
        probe("ntc-tx-id") { b => seen("ntc-tx-id", GenTxId.decode(b).isRight) }
      ),
      Target(
        "ntc-query",
        () => Corpus.ntcQueries ++ Corpus.tricky,
        probe("ntc-query") { b => seen("ntc-query", NtcQuery.decode(b).isRight) }
      ),
      Target(
        "ntc-query-versioned",
        () => Corpus.ntcQueries ++ Corpus.tricky,
        in =>
          // One decoder call per build and version, each with the normal linear allocation
          // allowance.
          Probe.run(
            "ntc-query-versioned",
            in,
            perByte = 1000L * NtcVersion.All.size * StateLayout.values.length
          ) {
            val b = raw(in)
            val accepted =
              for
                layout <- StateLayout.values.toVector
                v <- NtcVersion.All
              yield NtcQuery.decode(b, layout, v).isRight
            seen("ntc-query-versioned", accepted.exists(identity))
          }
      ),
      Target(
        "plutus-data",
        () => Corpus.plutusData ++ Corpus.tricky,
        probe("plutus-data") { b => seen("plutus-data", PlutusData.decode(b).isRight) }
      ),
      Target(
        "address-and-output",
        () => Corpus.addresses ++ Corpus.sampled("conway:transaction_output", 60) ++ Corpus.tricky,
        probe("address-and-output") { b =>
          seen("address-and-output", Address.decode(b).isRight)
          RewardAccount.decode(b)
          Address.Mode.values.foreach { mode =>
            Address.decode(b, mode)
            TxOut.fromBytes(b, mode)
          }
        }
      ),
      Target(
        "param-update",
        () =>
          Corpus.sampled("conway:protocol_param_update", 80) ++ Corpus
            .sampled("alonzo:protocol_param_update", 40) ++ Corpus.tricky,
        probe("param-update") { b =>
          Cbor.decode(b).foreach { n =>
            n.value match
              case xyz.kd5ujc.scarab.codec.Value.Map(kvs) =>
                val fields = kvs.collect {
                  case (k, v)
                      if k.value.isInstanceOf[xyz.kd5ujc.scarab.codec.Value.UInt] && k.value
                        .asInstanceOf[xyz.kd5ujc.scarab.codec.Value.UInt]
                        .value
                        .isValidInt =>
                    k.value
                      .asInstanceOf[xyz.kd5ujc.scarab.codec.Value.UInt]
                      .value
                      .toInt -> v.original
                }.toMap
                val update = ParamUpdate(fields)
                val eras: Vector[(Int, xyz.kd5ujc.scarab.ledger.state.ShelleyBasedEra[?])] =
                  Vector(
                    6 -> xyz.kd5ujc.scarab.ledger.state.ShelleyBasedEra.SAlonzo,
                    8 -> xyz.kd5ujc.scarab.ledger.state.ShelleyBasedEra.SBabbage,
                    10 -> xyz.kd5ujc.scarab.ledger.state.ShelleyBasedEra.SConway
                  )
                eras.foreach { (major, era) =>
                  seen(
                    "param-update",
                    ProtocolParams.update(TestLedger.params(major), update)(using era).isRight
                  )
                }
              case _ => ()
          }
        }
      ),
      Target(
        "voting-procedures",
        () => Corpus.sampled("conway:voting_procedures", 40) ++ Corpus.tricky,
        probe("voting-procedures") { b =>
          Cbor
            .decode(b)
            .foreach(n =>
              seen(
                "voting-procedures",
                VotingProcedures
                  .decode(
                    n,
                    xyz.kd5ujc.scarab.ledger.DecoderVersion
                      .of(xyz.kd5ujc.scarab.protocol.Era.Conway)
                  )
                  .isRight
              )
            )
        }
      ),
      Target(
        "script",
        () =>
          Corpus.sampled("conway:native_script", 40) ++ Corpus
            .sampled("conway:script", 40) ++ Corpus.tricky,
        probe("script") { b =>
          xyz.kd5ujc.scarab.codec.Cbor.decode(b).foreach { n =>
            seen("script", Script.decode(n, ScriptKind.newestKnown).isRight)
            Script.decodeWrapped(n, ScriptKind.newestKnown)
            NativeScript.decode(n, NativeScript.Form.MultiSig)
            NativeScript.decode(n, NativeScript.Form.Timelock)
          }
        }
      )
    ) ++ shelleyEras.flatMap { era =>
      val tag = era.toString.toLowerCase
      // the era's other decoder versions give what its own gives, the same verdict, value and
      // refusal, as no decoder branches inside an era's range. A refusal of an auxiliary Plutus
      // script before its language's version names the version it was read at
      // (`AuxiliaryScriptProtocol`), so that number is left out of the comparison; a refusal is
      // compared by its rendering, which a NaN does not make unequal. Each other version is read
      // in a probe of its own, under the bounds of the era's own reading.
      val others = DecoderVersion.range(era).versions.filterNot(_ == DecoderVersion.of(era))
      def refusal(e: Any): String = e match
        case LedgerDecodeError.NumberOutOfRange(DecodeField.AuxiliaryScriptProtocol, _, min, max) =>
          s"an auxiliary script before protocol $min (of $max)"
        case other => other.toString
      def alike[A](name: String, in: Input)(read: Option[DecoderVersion] => A): Unit =
        if others.nonEmpty then
          val own = read(None)
          others.foreach(v =>
            Probe.run(name, in)(
              req(
                read(Some(v)) == own,
                s"$name at decoder version ${v.value} differs from ${DecoderVersion.of(era).value}"
              )
            )
          )
      def checked[A](name: String)(body: Bytes => Unit)(
          read: (Bytes, Option[DecoderVersion]) => A
      ): Input => Unit = in =>
        probe(name)(body)(in)
        alike(name, in)(read(raw(in), _))
      Vector(
        Target(
          s"tx-body-$tag",
          eraSeeds(Corpus.txBodies, "transaction_body")(era),
          checked(s"tx-body-$tag")(b => seen(s"tx-body-$tag", TxBody.decode(b, era).isRight))(
            (b, at) => at.fold(TxBody.decode(b, era))(TxBody.decode(b, era, _)).leftMap(refusal)
          )
        ),
        Target(
          s"tx-witnesses-$tag",
          eraSeeds(Corpus.txWitnesses, "transaction_witness_set")(era),
          checked(s"tx-witnesses-$tag")(b =>
            seen(s"tx-witnesses-$tag", Witnesses.decode(b, era).isRight)
          )((b, at) =>
            at.fold(Witnesses.decode(b, era))(Witnesses.decode(b, era, _)).leftMap(refusal)
          )
        ),
        Target(
          s"tx-whole-$tag",
          () => Corpus.transactionsOf(era) ++ Corpus.auxiliaryTransactions(era) ++ Corpus.tricky,
          checked(s"tx-whole-$tag") { b =>
            Corpus
              .asTransaction(b, era)
              .foreach(t => seen(s"tx-whole-$tag", Tx.fromBlock(t, era).isRight))
          }((b, at) =>
            Corpus
              .asTransaction(b, era)
              .map(t => at.fold(Tx.fromBlock(t, era))(Tx.fromBlock(t, era, _)).leftMap(refusal))
          )
        ),
        Target(
          s"block-header-$tag",
          () => Corpus.rawHeaders(era) ++ Corpus.sampled(s"$tag:header", 40) ++ Corpus.tricky,
          checked(s"block-header-$tag")(b =>
            seen(s"block-header-$tag", Header.fromRaw(era, b).isRight)
          )((b, at) => at.fold(Header.fromRaw(era, b))(Header.fromRaw(era, b, _)).leftMap(refusal))
        )
      )
    }

  /** What the node reads and writes again as the reference does
    * ([[xyz.kd5ujc.scarab.storage.haskell.state.ConwayCodecs]]): a metadatum read at Conway's
    * decoder version, and a Shelley-based block, whose writing is its header and the body segments
    * it was read with, each read back as itself.
    */
  private val reencoded: Vector[Target] =
    import xyz.kd5ujc.scarab.storage.haskell.state.ConwayCodecs
    val conway = DecoderVersion.of(Era.Conway)
    def metadatum(b: Bytes) = Cbor.decode(b).toOption.map(Metadatum.decode(_, conway))
    Vector(
      Target(
        "metadatum",
        () => Corpus.sampled("conway:metadatum", 60) ++ Corpus.tricky,
        in =>
          // three walks of an input as deep as it is long: read, written again and read back
          Probe.run("metadatum", in, perByte = 3000) {
            metadatum(raw(in)).foreach { read =>
              seen("metadatum", read.isRight)
              read.foreach(m =>
                req(
                  metadatum(ConwayCodecs.metadatum.encodeUnchecked(m)).contains(Right(m)),
                  "a metadatum written again does not read as itself"
                )
              )
            }
          }
      ),
      Target(
        "block-written-again",
        () => Corpus.blocks ++ Corpus.tricky,
        probe("block-written-again") { b =>
          Block.decodeShelley(b).toOption.collect { case s: Block.Shelley => s }.foreach { s =>
            hit("block-written-again")
            val again = Bytes.fromArray(Array(0x82.toByte, s.era.blockTag.toByte)) ++
              ConwayCodecs.block.encodeUnchecked(s)
            req(Block.decodeShelley(again) == Right(s), "a block written again reads otherwise")
          }
        }
      )
    )

  /** The relays of a pool registration and the big ledger peer snapshot file (G1.3): both are read
    * from data the node does not write. The seeds are real: the relays of the mainnet registration
    * in `fixtures/mainnet/shelley-pool-network-block.hex` and the other shapes of `StakePoolRelay`,
    * and the snapshot file of the Leios testnet.
    */
  private val ledgerPeers: Vector[Target] =
    import xyz.kd5ujc.scarab.ledger.{Ipv4, Ipv6, PoolRelay, PoolRelays, RelayPort}
    def relayBytes(rs: PoolRelay*): Array[Byte] = PoolRelays.encode(rs.toVector).toArray
    val port = RelayPort.fromInt(3001)
    Vector(
      Target(
        "pool-relays",
        () =>
          Vector(
            relayBytes(PoolRelay.SingleHostAddr(port, Some(Ipv4(0x03652f85)), None)),
            relayBytes(PoolRelay.SingleHostAddr(port, None, Some(Ipv6(0x20010db800000000L, 1L)))),
            relayBytes(
              PoolRelay.SingleHostName(port, "relay.example"),
              PoolRelay.SingleHostName(None, "srv.example")
            ),
            relayBytes(PoolRelay.MultiHostName("srv.example")),
            relayBytes()
          ) ++ Corpus.tricky,
        probe("pool-relays") { b =>
          PoolRelays.decode(b).foreach { rs =>
            hit("pool-relays")
            req(
              PoolRelays.decode(PoolRelays.encode(rs)) == Right(rs),
              "relays do not decode as themselves after encoding"
            )
            PoolRelays.ledgerRelays(rs)
          }
        }
      ),
      Target(
        "peer-snapshot",
        () =>
          Vector(
            java.nio.file.Files.readAllBytes(
              java.nio.file.Path.of("fixtures/leios/testnet/config/peer-snapshot.json")
            )
          ) ++ Corpus.tricky,
        probe("peer-snapshot") { b =>
          val text = new String(b.toArray, java.nio.charset.StandardCharsets.UTF_8)
          // the stakes are read with each build's aeson (#1547)
          ReferenceBuild.values.foreach(build =>
            seen(
              "peer-snapshot",
              xyz.kd5ujc.scarab.node.PeerSnapshot.decode(text)(using build).isRight
            )
          )
        }
      )
    )

  /** The MemPack `TxOut` of a LedgerDB `tables` file, in every era's grammar. The node imports and
    * exports this format; these seeds exercise externally produced snapshot values. The seeds are
    * the real outputs of the preprod snapshot in `fixtures/mempack`; an output that decodes must
    * pack and decode again to itself.
    */
  private val mempackTxOut: Vector[Target] =
    import scala.jdk.CollectionConverters.*
    import xyz.kd5ujc.scarab.ledger.mempack.TxOutMemPack
    import xyz.kd5ujc.scarab.ledger.state.{Alonzo, Conway, Mary, Shelley}
    def seeds: Vector[Array[Byte]] =
      java.nio.file.Files
        .readAllLines(java.nio.file.Path.of("fixtures/mempack/preprod-conway-sample.tsv"))
        .asScala
        .toVector
        .flatMap(line => Bytes.fromHex(line.split('\t')(2)).toOption.map(_.toArray))
    Vector(
      Target(
        "mempack-txout",
        () =>
          // build every seed's output once here: the first one pays for the class initialisation
          // of the hashing and script code, which the allocation bound of a probe is not for
          val all = seeds
          all.foreach(b =>
            TxOutMemPack.decodeParts[Conway](Bytes.fromArray(b)).foreach(TxOutMemPack.toTxOut)
          )
          all ++ Corpus.tricky
        ,
        probe("mempack-txout") { b =>
          TxOutMemPack.decodeParts[Conway](b).foreach { p =>
            hit("mempack-txout")
            req(
              TxOutMemPack
                .encodeParts[Conway](p)
                .flatMap(TxOutMemPack.decodeParts[Conway]) == Right(p),
              "a MemPack output does not decode as itself after packing"
            )
            TxOutMemPack.toTxOut(p)
          }
          // the other eras' grammars read the same bytes without an exception
          TxOutMemPack.decodeParts[Alonzo](b)
          TxOutMemPack.decodeParts[Mary](b)
          TxOutMemPack.decodeParts[Shelley](b)
          ()
        }
      )
    )

  private val snapshotMeta: Vector[Target] =
    import java.nio.charset.StandardCharsets.UTF_8
    import xyz.kd5ujc.scarab.storage.haskell.state.SnapshotMeta
    Vector(
      Target(
        "snapshot-meta",
        () =>
          val fixtures = Vector(
            "shelley-1000",
            "allegra-1800",
            "mary-2308",
            "alonzo-3013",
            "babbage-4000",
            "conway-4593"
          ).map(era =>
            java.nio.file.Files
              .readAllBytes(java.nio.file.Path.of("fixtures/haskell-state", era, "meta"))
          )
          fixtures ++ Vector(
            "{}",
            "[]",
            "{",
            """{"backend":"utxohd-mem","checksum":"1","tablesCodecVersion":1}"""
          )
            .map(_.getBytes(UTF_8)) ++ Corpus.tricky
        ,
        probe("snapshot-meta") { bytes =>
          SnapshotMeta.parse(new String(bytes.toArray, UTF_8)).foreach { meta =>
            hit("snapshot-meta")
            req(
              SnapshotMeta.encode(meta).flatMap(SnapshotMeta.parse) == Right(meta),
              "snapshot metadata round trip changes its fields"
            )
          }
        }
      )
    )

  private val snapshotTables: Vector[Target] =
    import xyz.kd5ujc.scarab.storage.haskell.state.SnapshotTables
    def seeds: Vector[Array[Byte]] =
      Vector(
        "shelley-1000",
        "allegra-1800",
        "mary-2308",
        "alonzo-3013",
        "babbage-4000",
        "conway-4593"
      )
        .map(era =>
          java.nio.file.Files
            .readAllBytes(java.nio.file.Path.of("fixtures/haskell-state", era, "tables"))
        )
    Vector(
      Target(
        "snapshot-tables",
        () =>
          val inputs = seeds
          inputs.foreach(b => SnapshotTables.decode(Bytes.fromArray(b)))
          inputs ++ Corpus.tricky
        ,
        probe("snapshot-tables") { bytes =>
          SnapshotTables.decode(bytes).foreach { (entries, summary) =>
            hit("snapshot-tables")
            val framed = for
              prefix <- SnapshotTables.prefix(summary.entries)
              encoded <- entries.traverse(SnapshotTables.encodeEntry)
            yield Bytes.wrap(
              Chunk
                .concat(
                  (prefix +: encoded :+ SnapshotTables.suffix(summary.entries))
                    .map(b => Chunk.array(b.unsafeArray, b.unsafeOffset, b.size))
                )
                .toArray
            )
            req(
              framed.flatMap(SnapshotTables.decode).map(_._1) == Right(entries),
              "tables reframing changes original keys or values"
            )
            val split = bytes.size / 2
            val incremental = for
              first <- SnapshotTables.decoder.feed(bytes.take(split))
              second <- first._1.feed(bytes.drop(split))
              complete <- second._1.finish
            yield (first._2 ++ second._2, complete.crc.value)
            req(
              incremental == Right((entries, summary.crc.value)),
              "tables chunk boundary changes decoding or original-byte CRC"
            )
          }
        }
      )
    )

  /** The `state` file in the layout of the Leios build (#826): the whole file, and the two
    * envelopes of the extended state that are the Leios layout's own (the Peras state, the bound).
    * What decodes is writable and its encoding is stable after another decode/write. Whole-file
    * domain equality is unsuitable here: likelihood equality normalises IEEE floats, including NaN.
    * Finite generated values also have a semantic equality law in LeiosLayoutSuite.
    */
  private val leiosState: Vector[Target] =
    import xyz.kd5ujc.scarab.protocol.StateLayout
    import xyz.kd5ujc.scarab.storage.haskell.state.{
      Envelope,
      HaskellLedgerFile,
      HaskellState,
      LeiosStateCodecs
    }
    def fixture(dir: String, name: String): Array[Byte] =
      java.nio.file.Files.readAllBytes(java.nio.file.Path.of(dir, name, "state"))
    def roundTrip[A](name: String, codec: xyz.kd5ujc.scarab.models.runtime.Codec[A])(
        bytes: Bytes
    ): Unit =
      codec.decodeBytes(bytes, HaskellState.limits).foreach { a =>
        hit(name)
        val written = codec.write(a).fold(e => throw new Violation(s"$name: $e"), identity)
        req(
          codec.decodeBytes(written, HaskellState.limits) == Right(a),
          s"$name: what decodes does not decode as itself after it is written"
        )
      }
    val bound = Envelope.bound(StateLayout.Leios)
    Vector(
      Target(
        "leios-state",
        () =>
          val seeds = Vector(fixture("fixtures/leios/state-w49", "conway-197")) ++
            Vector("shelley-1000", "conway-4593").map(fixture("fixtures/haskell-state", _))
          val dijkstra = fixture("fixtures/leios/state-w49", "dijkstra-207")
          req(
            Vector(seeds.head, dijkstra)
              .forall(s => HaskellLedgerFile.decode(Bytes.fromArray(s), StateLayout.Leios).isRight),
            "a Leios state seed does not decode"
          )
          seeds ++ Vector(dijkstra) ++ Corpus.tricky
        ,
        probe("leios-state") { bytes =>
          HaskellLedgerFile.decode(bytes, StateLayout.Leios).foreach { file =>
            hit("leios-state")
            val written = HaskellLedgerFile
              .encode(file, StateLayout.Leios)
              .fold(e => throw new Violation(s"leios-state: ${e.violation.render}"), identity)
            val back = HaskellLedgerFile
              .decode(written, StateLayout.Leios)
              .fold(e => throw new Violation(s"leios-state: ${e.render}"), identity)
            req(
              HaskellLedgerFile.encode(back, StateLayout.Leios) == Right(written),
              "leios-state: the whole-file encoding is not stable after decoding"
            )
            req(
              HaskellLedgerFile.encode(file, StateLayout.Node11_1).isLeft,
              "leios-state: the 11.1 writer accepts a Leios file"
            )
          }
        }
      ),
      Target(
        "leios-peras-state",
        () =>
          Vector("828301808080", "8282004361626381" + "05", "828301808081" + "07")
            .map(h => Bytes.fromHex(h).fold(e => throw new Violation(e.toString), _.toArray)) ++
            Corpus.tricky,
        probe("leios-peras-state")(roundTrip("leios-peras-state", LeiosStateCodecs.perasState))
      ),
      Target(
        "leios-pool-distribution",
        () =>
          val seeds = java.nio.file.Files
            .readString(
              java.nio.file.Path.of("fixtures/reference/pool-distribution-w49/cases.jsonl")
            )
            .linesIterator
            .filter(_.nonEmpty)
            .map(line =>
              io.circe.parser.parse(line).fold(e => throw new Violation(e.toString), _.hcursor)
            )
            .filter(_.get[String]("kind").contains("individual"))
            .map(_.get[String]("cbor").fold(e => throw new Violation(e.toString), identity))
            .map(h => Bytes.fromHex(h).fold(e => throw new Violation(e.toString), _.toArray))
            .toVector
          seeds ++ Corpus.tricky
        ,
        probe("leios-pool-distribution") { bytes =>
          given xyz.kd5ujc.scarab.ledger.state.ProtVer =
            xyz.kd5ujc.scarab.ledger.state.ProtVer(
              xyz.kd5ujc.scarab.ledger.state.Word64.fromUnsigned(12),
              xyz.kd5ujc.scarab.ledger.state.Word64.zero
            )
          roundTrip("leios-pool-distribution", LeiosStateCodecs.individualPoolStake)(bytes)
        }
      ),
      Target(
        "leios-bound",
        () =>
          Vector("83030501", "8403050107", "84c2490100000000000000000501" + "00")
            .map(h => Bytes.fromHex(h).fold(e => throw new Violation(e.toString), _.toArray)) ++
            Corpus.tricky,
        probe("leios-bound")(roundTrip("leios-bound", bound))
      )
    )

  private val sclsFraming: Vector[Target] =
    import xyz.kd5ujc.scarab.storage.scls.{SclsFraming, SclsKey, SclsRecord, SclsValidation}
    // Prepare immutable codec definitions with the targets; every input decode remains in Probe.
    val records = SclsRecord
    val keys = SclsKey
    val container = SclsValidation
    val limit = SclsFraming.Limit
      .fromInt(16 * 1024 * 1024 + 4096)
      .fold(
        error => throw new Violation(s"invalid SCLS fuzz limit: $error"),
        identity
      )
    Vector(
      Target(
        "scls-framing",
        () =>
          Vector(
            java.nio.file.Files.readAllBytes(
              java.nio.file.Path.of("fixtures/scls/conway-4593/reference.scls")
            )
          ) ++ Corpus.tricky,
        probe("scls-framing") { bytes =>
          SclsFraming.decode(bytes, limit).foreach { frames =>
            hit("scls-framing")
            val encoded = frames.traverse(SclsFraming.encode(_, limit)).map { records =>
              Bytes.wrap(
                Chunk
                  .concat(
                    records.map(record =>
                      Chunk.array(record.unsafeArray, record.unsafeOffset, record.size)
                    )
                  )
                  .toArray
              )
            }
            req(
              encoded == Right(bytes),
              "SCLS framing does not preserve exact original record bytes"
            )
            val split = bytes.size / 2
            val incremental = for
              first <- SclsFraming.decoder(limit).feed(bytes.take(split))
              last <- first._1.feed(bytes.drop(split))
              _ <- last._1.finish
            yield first._2 ++ last._2
            req(incremental == Right(frames), "SCLS input boundary changes record decoding")
          }
        }
      ),
      Target(
        "scls-records",
        () =>
          Vector(
            java.nio.file.Files
              .readAllBytes(java.nio.file.Path.of("fixtures/scls/conway-4593/reference.scls"))
          ) ++ Corpus.tricky,
        probe("scls-records") { bytes =>
          SclsFraming.decode(bytes, limit).foreach { frames =>
            frames.foreach { frame =>
              records.decode(frame).foreach { record =>
                hit("scls-records")
                req(
                  records.encode(record) == Right(frame),
                  "SCLS typed record changes original bytes"
                )
                record match
                  case chunk: SclsRecord.Record.Chunk =>
                    records
                      .foldEntries(chunk, 0L)((count, _) => count + 1)
                      .foreach { (count, _) =>
                        req(count == chunk.count, "SCLS entry fold changes count")
                      }
                  case _ => ()
              }
            }
          }
        }
      ),
      Target(
        "scls-keys",
        () =>
          val fixture = java.nio.file.Files
            .readString(
              java.nio.file.Path.of("fixtures/scls/conway-4593/entries.tsv")
            )
            .linesIterator
            .map { row =>
              val fields = row.split("\t")
              val namespace = SclsRecord.Namespace.values
                .find(_.name == fields(0))
                .getOrElse(throw new Violation("unknown SCLS fixture namespace"))
              val key = Bytes
                .fromHex(fields(1))
                .fold(error => throw new Violation(error.message), identity)
              (Bytes(Vector(namespace.ordinal.toByte)) ++ key).toArray
            }
            .toVector
          val widths = SclsRecord.Namespace.values.toVector.map { namespace =>
            Array(namespace.ordinal.toByte) ++ Array.fill(namespace.keySize)(0.toByte)
          }
          fixture ++ widths ++ Corpus.tricky
        ,
        probe("scls-keys") { bytes =>
          bytes.headOption.flatMap(b => SclsRecord.Namespace.values.lift(b & 255)).foreach {
            namespace =>
              val original = bytes.drop(1)
              keys.decode(namespace, original).foreach { key =>
                hit("scls-keys")
                req(key.namespace == namespace, "SCLS key changes its namespace")
                req(keys.encode(key) == Right(original), "SCLS key changes original bytes")
              }
          }
        }
      ),
      Target(
        "scls-container",
        () =>
          Vector(
            java.nio.file.Files
              .readAllBytes(java.nio.file.Path.of("fixtures/scls/conway-4593/reference.scls"))
          ) ++ Corpus.tricky,
        probe("scls-container") { bytes =>
          SclsFraming.decode(bytes, limit).foreach { frames =>
            container.validate(frames).foreach { verified =>
              hit("scls-container")
              req(verified.manifest.namespaces.size == 12, "SCLS profile namespace set changes")
            }
          }
        }
      )
    )

  /** Native snapshot payloads enter through storage as well as the recorded-data tools. Use
    * immutable current-format replacements from every era; their historical gaps are not rewritten
    * through the live writer (live provenance is separately tracked by #129).
    */
  private val nativeSnapshots: Vector[Target] =
    import cats.effect.{Sync, SyncIO}
    import cats.mtl.Ask
    import xyz.kd5ujc.scarab.consensus.state.ConsensusMirrorEnv
    import xyz.kd5ujc.scarab.node.NodeSetup
    import xyz.kd5ujc.scarab.storage.{
      Codec,
      FileLedgerSnapshots,
      SnapshotCheck,
      SnapshotSidecar,
      SnapshotV7,
      SnapshotV8,
      SnapshotV9,
      SnapshotV10
    }
    import scala.jdk.CollectionConverters.*
    lazy val env = NodeSetup
      .fromDirectory(ReferenceBuild.Default)(java.nio.file.Path.of("fixtures/eras/genesis"))
      .fold(e => throw new Violation(e.message), _.mirrorEnv())
    lazy val format =
      given Ask[SyncIO, ConsensusMirrorEnv] = Ask.const(env)
      SnapshotV10.format[SyncIO](SnapshotCheck.Full, ReferenceLayout.Release11_1)
    // The genesis and the format, more than 100 MB, are built on their first use: here, before the
    // probe, so that the first input probed is not charged for them whatever ran before it (the
    // corpus builds them too, but a guard may probe a target before it reads the corpus).
    def check(in: Input): Unit =
      val decoder = format
      probe("native-snapshot-v10") { bytes =>
        decoder.decode(bytes.toArray).unsafeRunSync().foreach { snapshot =>
          hit("native-snapshot-v10")
          val sidecar = SnapshotV10
            .sidecarOf(bytes.toArray)
            .fold(e => throw new Violation(e.message), identity)
          req(
            snapshot.anchor == sidecar.anchor,
            "native snapshot anchor differs from its sidecar"
          )
          val encoded = Codec.encode(sidecar)(using SnapshotSidecar.codec)
          req(
            Codec.decode(encoded)(using SnapshotSidecar.codec) == Right(sidecar),
            "native sidecar round trip drops state or gap metadata"
          )
        }
      }(in)
    Vector(
      Target(
        "native-snapshot-v10",
        () =>
          // Keep decoder allocations visible to Probe's caller-thread counter.
          val caller = Thread.currentThread()
          req(
            Sync[SyncIO].blocking(Thread.currentThread()).unsafeRunSync() eq caller,
            "snapshot fuzz interpreter moved off the allocation-guard thread"
          )
          val listing =
            java.nio.file.Files.list(java.nio.file.Path.of("fixtures/snapshot-v10/eras"))
          val eraSeeds =
            try
              listing.iterator.asScala.toVector.sorted.map { file =>
                FileLedgerSnapshots
                  .verified(java.nio.file.Files.readAllBytes(file))
                  .fold(e => throw new Violation(e.message), identity)
              }
            finally listing.close()
          val seeds = eraSeeds :+ SnapshotV7
            .fromV5(
              java.nio.file.Files.readAllBytes(
                java.nio.file.Path.of("node/src/test/resources/rewards-pending-v5.bin")
              )
            )
            .flatMap(SnapshotV8.fromV7)
            .flatMap(SnapshotV9.fromV8)
            .flatMap(SnapshotV10.fromV9)
            .fold(e => throw new Violation(e.message), identity)
          req(
            seeds.forall(b => format.decode(b).unsafeRunSync().isRight),
            "native snapshot seed does not decode"
          )
          seeds
        ,
        check
      )
    )

  private val ancillary: Vector[Target] =
    import xyz.kd5ujc.scarab.storage.haskell.state.AncillaryManifest
    Vector(
      Target(
        "ancillary-manifest",
        () =>
          val seeds = Vector(
            java.nio.file.Files.readAllBytes(
              java.nio.file.Path.of("fixtures/mempack/ancillary/preprod-manifest.json")
            )
          )
          seeds.foreach(b => AncillaryManifest.parse(new String(b, "UTF-8")).foreach(_.hash))
          seeds
        ,
        probe("ancillary-manifest") { bytes =>
          AncillaryManifest.parse(new String(bytes.toArray, "UTF-8")).foreach { manifest =>
            hit("ancillary-manifest")
            val again = AncillaryManifest.parse(AncillaryManifest.encode(manifest))
            req(again == Right(manifest), "manifest canonical JSON changes signed data")
            req(
              again.map(_.hash) == Right(manifest.hash),
              "manifest re-encoding changes the signed hash"
            )
            req(
              manifest.files.forall(f => AncillaryManifest.safePath(f.path)),
              "manifest admits an unsafe path"
            )
          }
        }
      ),
      Target(
        "ancillary-key",
        () =>
          val seeds = Vector(
            java.nio.file.Files
              .readAllBytes(java.nio.file.Path.of("fixtures/mempack/ancillary/preprod.vkey"))
          )
          seeds.foreach(b => AncillaryManifest.verificationKey(new String(b, "UTF-8")))
          seeds
        ,
        probe("ancillary-key") { bytes =>
          AncillaryManifest.verificationKey(new String(bytes.toArray, "UTF-8")).foreach { key =>
            hit("ancillary-key")
            req(key.bytes.size == 32, "ancillary key does not contain 32 octets")
          }
        }
      )
    )

  private val mithril: Vector[Target] =
    import xyz.kd5ujc.scarab.storage.mithril.MithrilClient
    val seed =
      """{"verified_db_directory":"/owned/db","certificate_network":"preview","certificate_hash":"bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb","certificate_epoch":1454,"certificate_merkle_root":"b84de351111675b2636e0f4b7a1dfadb2c55d89c8f7cb4137777f185e59fcba3"}"""
    Vector(
      Target(
        "mithril-receipt",
        () => Vector(seed.getBytes(java.nio.charset.StandardCharsets.UTF_8)),
        probe("mithril-receipt") { bytes =>
          MithrilClient.ReceiptKind.values.foreach { kind =>
            MithrilClient.receipt(new String(bytes.toArray, "UTF-8"), kind).foreach { receipt =>
              hit("mithril-receipt")
              req(receipt.artifact.text.length == 64, "verified artifact is not a SHA256 identity")
              req(receipt.certificate.text.length == 64, "certificate is not a SHA256 identity")
            }
          }
        }
      )
    )

  private val networkIdentity: Vector[Target] =
    val rawHash = Bytes.fromArray(Array.tabulate[Byte](32)(_.toByte))
    val identity = NetworkIdentity(
      42L,
      Bytes.fromArray(Array.fill[Byte](32)(1)),
      Some(Bytes.fromArray(Array.fill[Byte](32)(2))),
      GenesisFileHash(rawHash),
      GenesisFileHash(Bytes.fromArray(Array.fill[Byte](32)(3))),
      Some(GenesisFileHash(Bytes.fromArray(Array.fill[Byte](32)(4))))
    )
    val legacyV1 = identity.legacy.renderAs(FormatVersion.V1)
    val legacyV2 = identity.legacy.renderAs(FormatVersion.V2)
    val current = identity.renderAs(FormatVersion.V9)
    val confirmedMissing = identity.renderAs(
      FormatVersion.V9,
      IdentityProvenance.OperatorConfirmedMissing
    )
    val confirmedLegacy = identity.renderAs(
      FormatVersion.V9,
      IdentityProvenance.OperatorConfirmedLegacy(FormatVersion.V2, rawHash)
    )
    val beforeDijkstra = identity.renderAs(FormatVersion.V6)
    val withoutDijkstra = identity.copy(dijkstraGenesis = None).renderAs(FormatVersion.V9)
    val malformed = Vector(
      current.replace(
        "provenance fresh",
        "provenance operator-confirmed-legacy:v3:blake2b256=" + rawHash.hex
      ),
      current.replace("provenance fresh", "provenance operator-confirmed-legacy:v2"),
      current.replace("provenance fresh", "provenance operator-confirmed-legacy:v2:blake2b256=00")
    )
    val valid = Vector(
      legacyV1,
      legacyV2,
      current,
      confirmedMissing,
      confirmedLegacy,
      beforeDijkstra,
      withoutDijkstra
    )
    val seeds = valid ++ malformed
    Vector(
      Target(
        "network-identity-file",
        () => seeds.map(_.getBytes(java.nio.charset.StandardCharsets.UTF_8)),
        probe("network-identity-file") { bytes =>
          val text = new String(bytes.toArray, java.nio.charset.StandardCharsets.UTF_8)
          NetworkIdentity.parseVersioned("fuzz identity", text) match
            case Right(parsed) =>
              req(!malformed.contains(text), "malformed identity provenance was accepted")
              hit("network-identity-file")
              val canonical = parsed._2 match
                case StoredNetworkIdentity.Legacy(_, value) => value.renderAs(parsed._1)
                case StoredNetworkIdentity.BeforeDijkstra(value, provenance) =>
                  value.renderAs(parsed._1, provenance)
                case StoredNetworkIdentity.Complete(value, provenance) =>
                  value.renderAs(parsed._1, provenance)
              req(
                NetworkIdentity.parseVersioned("fuzz identity", canonical) == Right(parsed),
                "identity parse/render/parse changed its version or stored value"
              )
            case Left(_) => req(!valid.contains(text), "valid identity seed was refused")
        }
      )
    )

  /** The codec of the node's volatile-log records; the restart file reader applies it per record.
    * `VolatileStore.decodeAll` returns the valid prefix of a file. The seed log was written from
    * known records, so decoding it and encoding what came back must reproduce the seed byte for
    * byte: a reader that loses a field cannot agree with itself out of that. A damaged record must
    * be dropped without disturbing the records before it: the CRC-32 covers the header and the
    * payload, so flipping one bit of either must shorten the prefix by exactly that record.
    */
  private val volatileLog: Vector[Target] =
    import xyz.kd5ujc.scarab.consensus.BlockRef
    import xyz.kd5ujc.scarab.storage.{VolatileRecord, VolatileStore}
    def hash(byte: Int): Bytes = Bytes.fromArray(Array.fill[Byte](32)(byte.toByte))
    val records = Vector(
      VolatileRecord.Block(
        BlockRef(BigInt(1), hash(1), BigInt(1)),
        Bytes.fromArray(Array[Byte](0x82.toByte, 0x01, 0x02))
      ),
      VolatileRecord.Block(BlockRef(BigInt(2), hash(2), BigInt(2), boundary = true), Bytes.empty),
      VolatileRecord.Rollback(ChainSync.Point.Origin),
      VolatileRecord.Rollback(ChainSync.Point.Block(ChainSync.UInt64.saturating(2), hash(2)))
    )
    val log = records.map(VolatileStore.encode).reduce(_ ++ _)
    Vector(
      Target(
        "volatile-store-log",
        () =>
          Vector(log, log.take(log.length - 1), log.drop(VolatileStore.HeaderSize), log ++ log) ++
            Corpus.tricky,
        probe("volatile-store-log") { bytes =>
          val all = bytes.toArray
          val decoded = VolatileStore.decodeAll(all)
          // The seed is known, so its decode is an oracle that does not agree with itself: a reader
          // that loses the boundary flag, the slot, the hash or the payload re-encodes the seed to
          // bytes other than the ones it was written from.
          if java.util.Arrays.equals(all, log) then
            req(
              decoded.map(_._1) == records,
              "the seed log does not decode to the known records"
            )
            val reencoded = decoded.foldLeft(Array.emptyByteArray) { case (out, (record, _)) =>
              out ++ VolatileStore.encode(record)
            }
            req(
              java.util.Arrays.equals(reencoded, log),
              "the seed log does not decode to the records it was written from"
            )
          decoded.foreach { (record, end) =>
            val encoded = VolatileStore.encode(record)
            val again = VolatileStore.decodeAll(encoded)
            req(
              again.size == 1 && again.head._1 == record,
              s"a log record ending at $end of ${all.length} does not decode as itself"
            )
          }
          if decoded.nonEmpty then
            hit("volatile-store-log")
            val ends = decoded.map(_._2)
            val starts = 0 +: decoded.dropRight(1).map(_._2)
            ends.zip(starts).zipWithIndex.foreach { case ((end, start), index) =>
              // the last header byte, and the first payload byte when the record has a payload: the
              // CRC covers both, so either flip must drop this record and keep the ones before it
              val flips = Vector(start + VolatileStore.HeaderSize - 1) ++
                (if end > start + VolatileStore.HeaderSize then
                   Vector(start + VolatileStore.HeaderSize)
                 else Vector.empty)
              flips.foreach { at =>
                val damaged = all.clone()
                damaged(at) = (damaged(at) ^ 0x01.toByte).toByte
                req(
                  VolatileStore.decodeAll(damaged) == decoded.take(index),
                  s"damage at byte $at of record ${index + 1} of ${decoded.size} " +
                    "does not preserve exactly the preceding records and their end offsets"
                )
              }
            }
        }
      )
    )

  /** The operator's `config.json`, read as `cardano-node run` reads it. The run path is the strict
    * form (`NodeSetup`); the lenient one only defaults what strict requires, so a configuration
    * accepted strictly is accepted with the same value without those checks, but for one case: the
    * lenient form, a genesis directory's, refuses a cardano-config envelope (a top-level
    * `Configuration` key) under every build, where the strict form under the 11.1 build reads the
    * file flat, as cardano-node 11.1.3 does. This is a divergence guard between the two entry
    * points, not a second oracle for the value: both share one parse, and `strict` only adds the
    * trailing required-field checks and decides where the envelope is told apart.
    */
  private val nodeConfiguration: Vector[Target] =
    import java.nio.charset.StandardCharsets.UTF_8
    import xyz.kd5ujc.scarab.node.NodeConfig
    def fixture(path: String): Array[Byte] = Files.readAllBytes(java.nio.file.Path.of(path))
    val configs = Vector("mainnet", "preprod", "preview")
      .map(network => fixture(s"fixtures/$network/genesis/config.json")) :+
      fixture("fixtures/leios/testnet/config/config.json")
    val minimal = Vector("{}", "[]", "\"Cardano\"", "", "{\"Protocol\":\"Cardano\"}")
      .map(_.getBytes(UTF_8))
    // Valid documents that name none of the fields the strict path requires: strict refuses them
    // and the lenient path, which only defaults those fields, accepts them. Asserting both halves
    // is what makes the split falsifiable - a reader that refuses them either way, or accepts them
    // strictly, fails here.
    val strictRefused = Vector("{}", "{\"Protocol\":\"Cardano\"}").map(_.getBytes(UTF_8))
    Vector(
      Target(
        "node-config-strict",
        () => configs ++ minimal ++ Corpus.tricky,
        probe("node-config-strict") { bytes =>
          val text = new String(bytes.toArray, UTF_8)
          ReferenceBuild.values.foreach { build =>
            if strictRefused.exists(seed => java.util.Arrays.equals(bytes.toArray, seed)) then
              req(
                NodeConfig.parse(build)(text, strict = true).isLeft,
                "a configuration naming none of the required fields is accepted strictly, so the checks do not bite"
              )
              req(
                NodeConfig.parse(build)(text).isRight,
                "a configuration refused only for a missing required field is refused without the checks too"
              )
            NodeConfig.parse(build)(text, strict = true).foreach { config =>
              val lenient = NodeConfig.parse(build)(text)
              val envelope = io.circe.parser
                .parse(text)
                .toOption
                .flatMap(_.asObject)
                .exists(_.contains("Configuration"))
              if envelope then
                req(
                  lenient.left.map(_.problem) == Left(ConfigProblem.CardanoConfigEnvelope),
                  "a genesis directory reads a cardano-config envelope"
                )
              else
                req(
                  lenient == Right(config),
                  "a configuration read strictly is not read with the same value without the checks"
                )
              hit("node-config-strict")
            }
          }
        }
      )
    )

  /** The operator's `topology.json`, as the reference reads a P2P topology: whatever the input
    * mutates to, an accepted topology keeps as many access points as the document declares, group
    * by group - the document is counted from its JSON tree rather than from the parse under test,
    * so a reader that drops, invents or duplicates one disagrees here: every access point with an
    * address is one, whatever its name (#1555) - and a document that declares local roots or
    * bootstrap peers still yields roots. That last check guards `PeerNetwork.roots`, not the parse:
    * it builds the roots from those same two groups.
    */
  private val nodeTopologyFile: Vector[Target] =
    import java.nio.charset.StandardCharsets.UTF_8
    import xyz.kd5ujc.scarab.node.Topology
    val paths = Vector("mainnet", "preprod", "preview")
      .map(network => s"fixtures/$network/genesis/topology.json") :+
      "fixtures/leios/testnet/config/topology.json"
    val topologies = paths.map(path => Files.readAllBytes(java.nio.file.Path.of(path)))
    // The access points a document declares, counted straight from its JSON tree: every one with
    // an address, a domain, an IP address or an SRV domain alike.
    def fixedPoints(points: Vector[io.circe.Json]): Int =
      points.count(_.hcursor.downField("address").as[String].isRight)
    def pointsIn(c: io.circe.HCursor, name: String): Vector[io.circe.Json] =
      c.downField(name).as[Vector[io.circe.Json]].getOrElse(Vector.empty)
    def declaredCounts(text: String): Option[(Int, Int, Int)] =
      io.circe.parser.parse(text).toOption.map { json =>
        val c = json.hcursor
        val local =
          pointsIn(c, "localRoots").flatMap(root => pointsIn(root.hcursor, "accessPoints"))
        val bootstrap = pointsIn(c, "bootstrapPeers")
        val public =
          pointsIn(c, "publicRoots").flatMap(root => pointsIn(root.hcursor, "accessPoints"))
        (fixedPoints(local), fixedPoints(bootstrap), fixedPoints(public))
      }
    Vector(
      Target(
        "node-topology",
        () => topologies ++ Corpus.tricky,
        probe("node-topology") { bytes =>
          val text = new String(bytes.toArray, UTF_8)
          Topology.parse(text).foreach { topology =>
            hit("node-topology")
            val local = topology.localRoots.map(_.accessPoints.size).sum
            val bootstrap = topology.bootstrapPeers.getOrElse(Vector.empty).size
            val public = topology.publicRoots.map(_.accessPoints.size).sum
            declaredCounts(text).foreach {
              case (declaredLocal, declaredBootstrap, declaredPublic) =>
                req(
                  (local, bootstrap, public) == (declaredLocal, declaredBootstrap, declaredPublic),
                  s"the parse keeps $local/$bootstrap/$public access points where the document " +
                    s"declares $declaredLocal/$declaredBootstrap/$declaredPublic"
                )
            }
            if local + bootstrap > 0 then
              req(
                xyz.kd5ujc.scarab.node.PeerNetwork.roots(Nil, Some(topology)).hasPeers,
                "a topology that declares local roots or bootstrap peers has no root"
              )
          }
        }
      )
    )

  private val sclsValues: Target =
    import xyz.kd5ujc.scarab.storage.scls.{SclsRecord, SclsValue}
    val supported = Vector(
      SclsRecord.Namespace.Blocks,
      SclsRecord.Namespace.Utxo,
      SclsRecord.Namespace.Accounts,
      SclsRecord.Namespace.DReps,
      SclsRecord.Namespace.ProposalRoots,
      SclsRecord.Namespace.Proposals,
      SclsRecord.Namespace.CommitteeEntities,
      SclsRecord.Namespace.PParams,
      SclsRecord.Namespace.StakePools,
      SclsRecord.Namespace.StakePoolVrfHashes,
      SclsRecord.Namespace.Committee,
      SclsRecord.Namespace.Constitution
    )
    Target(
      "scls-values",
      () =>
        val fixture = java.nio.file.Files.readString(
          java.nio.file.Path.of("fixtures/scls/namespace-value-vectors/conway-f649.tsv")
        )
        val vectorSeeds = fixture.linesIterator
          .filter(_.nonEmpty)
          .map { line =>
            val hex = line.split("\\t", -1).last
            xyz.kd5ujc.scarab.codec.Bytes
              .fromHex(hex)
              .fold(e => throw new Violation(e.message), _.toArray)
          }
          .toVector
        val artifact = java.nio.file.Files
          .readString(java.nio.file.Path.of("fixtures/scls/conway-4593/entries.tsv"))
        val artifactSeeds = artifact.linesIterator.flatMap { line =>
          line.split("\\t", -1) match
            case Array(name, _, value) if supported.exists(_.name == name) =>
              Some(
                xyz.kd5ujc.scarab.codec.Bytes
                  .fromHex(value)
                  .fold(e => throw new Violation(e.message), _.toArray)
              )
            case _ => None
        }.toVector
        vectorSeeds ++ artifactSeeds
      ,
      probe("scls-values") { bytes =>
        supported.foreach { namespace =>
          SclsValue.decode(namespace, bytes).foreach { value =>
            hit("scls-values")
            val encoded = SclsValue.encode(value) match
              case Right(result) => result
              case Left(error) =>
                throw new Violation(s"decoded $namespace value does not encode: $error")
            req(
              SclsValue.decode(namespace, encoded) == Right(value),
              s"$namespace value changes after encoding"
            )
          }
        }
      }
    )

  private val injectionJson: Target =
    import xyz.kd5ujc.scarab.ledger.injection.InjectionJson
    Target(
      "injection-json",
      () =>
        scala.util.Using.resource(
          new java.util.zip.GZIPInputStream(
            Files.newInputStream(
              java.nio.file.Path.of("fixtures/reference/injection-json/cases.jsonl.gz")
            )
          )
        ) { in =>
          new String(in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8)
            .split("\n")
            .toVector
            .filter(_.nonEmpty)
            .map { line =>
              val json =
                io.circe.parser.parse(line).fold(e => throw new Violation(e.message), identity)
              val hex = json.hcursor
                .get[String]("inputHex")
                .fold(e => throw new Violation(e.message), identity)
              Bytes.fromHex(hex).fold(e => throw new Violation(e.toString), _.toArray)
            }
        },
      probe("injection-json") { bytes =>
        @scala.annotation.tailrec
        def loop(step: InjectionJson.Step, remaining: Bytes, empties: Int): Unit = step match
          case InjectionJson.Step.Entry(_, _, next) => loop(next.pull, remaining, empties)
          case InjectionJson.Step.NeedData(input) if remaining.nonEmpty =>
            loop(input.feed(remaining.take(65536)).pull, remaining.drop(65536), empties)
          case InjectionJson.Step.NeedData(input) if empties > 0 =>
            loop(input.feed(Bytes.empty).pull, remaining, empties - 1)
          case InjectionJson.Step.Done(_) => hit("injection-json")
          case _                          => ()
        loop(InjectionJson.initial.pull, bytes, 3)
      }
    )

  private val genesisInjections: Target =
    import io.circe.{Json, parser}
    import xyz.kd5ujc.scarab.ledger.GenesisState.{FundAddress, InjectionData}
    import xyz.kd5ujc.scarab.ledger.rules.GenesisInjections
    def readFixture(name: String): Json =
      val path = java.nio.file.Path.of("fixtures/devnet/lsq/genesis", s"$name-genesis.json")
      parser.parse(Files.readString(path)).fold(e => throw new Violation(e.message), identity)
    Target(
      "genesis-injections",
      () =>
        val fixture = Json.obj(
          "shelley" -> readFixture("shelley"),
          "alonzo" -> readFixture("alonzo"),
          "conway" -> readFixture("conway")
        )
        val address = "60" + "19" * 28
        val signed = Json.obj(
          "shelley" -> Json.obj(
            "networkId" -> Json.fromString("Testnet"),
            "initialFunds" -> Json.obj(address -> Json.fromInt(-1)),
            "extraConfig" -> Json.obj(
              "initialFunds" -> Json.obj(
                "file" -> Json.arr(Json.fromString("funds.json")),
                "hash" -> Json.fromString("00" * 32)
              )
            )
          ),
          "alonzo" -> Json.obj(),
          "conway" -> Json.obj()
        )
        Vector(fixture, signed).map(_.noSpaces.getBytes(java.nio.charset.StandardCharsets.UTF_8))
      ,
      probe("genesis-injections") { bytes =>
        val files = for
          json <- parser
            .parse(new String(bytes.toArray, java.nio.charset.StandardCharsets.UTF_8))
            .toOption
          shelley <- json.hcursor.get[Json]("shelley").toOption
          alonzo <- json.hcursor.get[Json]("alonzo").toOption
          conway <- json.hcursor.get[Json]("conway").toOption
        yield GenesisState.Files(
          shelley,
          alonzo,
          conway,
          xyz.kd5ujc.scarab.ledger.json.CanonicalJson.Obj(Vector.empty)
        )
        files
          .flatMap(
            GenesisInjections
              .read(StateLayout.Node11_1)(_)(using ReferenceBuild.Release11_1)
              .toOption
          )
          .foreach { parsed =>
            hit("genesis-injections")
            val embedded = parsed.initialFunds.extra match
              case InjectionData.Embedded(entries) => entries
              case _                               => Vector.empty
            (parsed.initialFunds.legacy ++ embedded).foreach { (address: FundAddress, _) =>
              req(
                GenesisState.address(address.canonicalBytes.hex) == Right(address),
                "canonical genesis address changed when parsed again"
              )
            }
          }
      }
    )

  private val nodeConfig: Target =
    import xyz.kd5ujc.scarab.node.NodeConfig
    Target(
      "node-config",
      () =>
        Vector(
          Files.readAllBytes(java.nio.file.Path.of("fixtures/leios/testnet/config/config.json")),
          "{}".getBytes(java.nio.charset.StandardCharsets.UTF_8),
          """{"LeiosMinOfferLead":10e9223372036854775807,"LeiosAdaptiveEndorsements":{"AliveWindow":-100e9223372036854775806}}"""
            .getBytes(java.nio.charset.StandardCharsets.UTF_8),
          """{"LeiosAdaptiveEndorsements":{"Enabled":false,"GainP":"+inf","AliveWindow":9223372036854775807},"LedgerDB":{"Snapshots":"Mithril"}}"""
            .getBytes(java.nio.charset.StandardCharsets.UTF_8),
          """{"LedgerDB":{"Backend":"V2LSM","QueryBatchSize":18446744073709551615,"Snapshots":{"SnapshotInterval":1,"RateLimit":-1,"MinDelay":-2,"MaxDelay":0}}}"""
            .getBytes(java.nio.charset.StandardCharsets.UTF_8)
        ),
      probe("node-config") { bytes =>
        val text = new String(bytes.toArray, java.nio.charset.StandardCharsets.UTF_8)
        ReferenceBuild.values.foreach { build =>
          NodeConfig.parse(build)(text).foreach { config =>
            hit("node-config")
            if !config.settings.experimentalHardForksEnabled then
              req(
                config.files.dijkstra.isEmpty && config.hashes.dijkstra.isEmpty &&
                  config.settings.dijkstraHardForkEpoch.isEmpty && config.settings.dijkstraHardForkVersion.isEmpty,
                "disabled Dijkstra fields were retained"
              )
          }
        }
      }
    )

  private val nativeJson: Target =
    import xyz.kd5ujc.scarab.ledger.json.{JsonValue, NativeJson}
    Target(
      "native-json",
      () =>
        scala.util.Using.resource(
          new java.util.zip.GZIPInputStream(
            Files.newInputStream(
              java.nio.file.Path.of("fixtures/reference/native-json/cases.jsonl.gz")
            )
          )
        ) { in =>
          new String(in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8)
            .split("\n")
            .toVector
            .filter(_.nonEmpty)
            .map { line =>
              val json =
                io.circe.parser.parse(line).fold(e => throw new Violation(e.message), identity)
              val hex = json.hcursor
                .get[String]("inputHex")
                .fold(e => throw new Violation(e.message), identity)
              Bytes.fromHex(hex).fold(e => throw new Violation(e.toString), _.toArray)
            }
        },
      probe("native-json") { bytes =>
        NativeJson.decodeStrict(bytes) match
          case Left(error) =>
            if error.message.isEmpty then throw new Violation("native-json: empty error text")
          case Right(value) =>
            if value.toString.isEmpty || cats.Order[JsonValue].compare(value, value) != 0 then
              throw new Violation("native-json: value not shown or not equal to itself")
            seen("native-json", true)
      }
    )

  private val genesisPoolFields: Target =
    import io.circe.parser
    Target(
      "genesis-pool-fields",
      () =>
        Files
          .readString(java.nio.file.Path.of("fixtures/reference/genesis-pool-fields/cases.jsonl"))
          .linesIterator
          .filter(_.nonEmpty)
          .map { line =>
            val row = parser.parse(line).fold(e => throw new Violation(e.message), identity)
            row.hcursor
              .get[String]("poolJson")
              .fold(e => throw new Violation(e.message), identity)
              .getBytes(java.nio.charset.StandardCharsets.UTF_8)
          }
          .toVector,
      probe("genesis-pool-fields") { bytes =>
        parser.parse(new String(bytes.toArray, java.nio.charset.StandardCharsets.UTF_8)).foreach {
          json =>
            seen(
              "genesis-pool-fields",
              GenesisPoolFields.pool("00" * 28, json)(using ReferenceBuild.Release11_1).isRight
            )
        }
      }
    )

  val all: Vector[Target] =
    network ++ node ++ dijkstra ++ shelley ++ allegra ++ mary ++ reencoded ++ ledgerPeers ++ mempackTxOut ++ snapshotMeta ++
      snapshotTables ++
      leiosState ++ sclsFraming ++
      Vector(
        sclsValues,
        genesisInjections,
        nodeConfig,
        nativeJson,
        injectionJson,
        genesisPoolFields
      ) ++ nativeSnapshots ++ ancillary ++ mithril ++ networkIdentity ++ volatileLog ++
      nodeConfiguration ++ nodeTopologyFile ++ UplcTargets.all ++
      CurveTargets.all ++ IntegerTargets.all
