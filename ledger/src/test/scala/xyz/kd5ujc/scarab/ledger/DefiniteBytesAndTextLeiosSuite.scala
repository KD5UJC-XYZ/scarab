// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger

import cats.syntax.show.*
import munit.FunSuite
import xyz.kd5ujc.scarab.ledger.EraDefaultReaders.*
import xyz.kd5ujc.scarab.codec.{Bytes, Node}
import xyz.kd5ujc.scarab.ledger.dijkstra.{DijkstraBlsKey, DijkstraCert, DijkstraRelay, V12}
import xyz.kd5ujc.scarab.ledger.era.EraTxError
import xyz.kd5ujc.scarab.ledger.era.conway.ConwayTx
import xyz.kd5ujc.scarab.ledger.era.dijkstra.{DijkstraTx, EbReferences}
import xyz.kd5ujc.scarab.protocol.{Era, ReferenceBuild, StateLayout}

/** Definite-length byte strings, byte arrays and text strings at every decoder version under
  * `ReferenceBuild.Leios` (rc-2026w51, cardano-ledger 8261c3ff, cardano-ledger#6326), while
  * preserving the pinned version-12 rules of `Release11_1` (cardano-ledger-binary 048b78d2: chunked
  * bytes at v12, definite text at every version) and `Release11_2` (cardano-ledger 29a7d656:
  * chunked bytes and chunked text at v12), together with the `AssetName` > 32 bytes diagnostic
  * (`Mary/Value.hs`, `mkAssetName` at 8261c3ff vs `DecCBOR AssetName` at f649f975 / 29a7d656).
  */
class DefiniteBytesAndTextLeiosSuite extends FunSuite:
  private def hex(s: String): Bytes = Bytes.fromHex(s).fold(e => fail(e.toString), identity)

  private def node(raw: Bytes): Node =
    CborRead.decode(raw, V12.nestedLimits).fold(e => fail(e.toString), identity)

  private def head(major: Int, n: Int): Bytes =
    val tag = major << 5
    if n < 24 then Bytes.fromArray(Array((tag | n).toByte))
    else if n < 256 then Bytes.fromArray(Array((tag | 24).toByte, n.toByte))
    else Bytes.fromArray(Array((tag | 25).toByte, (n >> 8).toByte, (n & 0xff).toByte))

  private def defBytes(b: Bytes): Bytes = head(2, b.size) ++ b

  private def chunkedBytes(b: Bytes): Bytes =
    val cut = b.size / 2
    val a = b.take(cut)
    val c = b.drop(cut)
    hex("5f") ++ defBytes(a) ++ defBytes(c) ++ hex("ff")

  private def defText(s: String): Bytes =
    val utf8 = Bytes.wrap(s.getBytes(java.nio.charset.StandardCharsets.UTF_8))
    head(3, utf8.size) ++ utf8

  private def chunkedText(s: String): Bytes =
    val utf8 = Bytes.wrap(s.getBytes(java.nio.charset.StandardCharsets.UTF_8))
    val cut = utf8.size / 2
    hex("7f") ++ head(3, cut) ++ utf8.take(cut) ++ head(3, utf8.size - cut) ++ utf8.drop(cut) ++
      hex("ff")

  private def arr(xs: Bytes*): Bytes =
    head(4, xs.size) ++ xs.foldLeft(Bytes.empty)(_ ++ _)

  private def cborMap(kvs: (Bytes, Bytes)*): Bytes =
    head(5, kvs.size) ++ kvs.foldLeft(Bytes.empty)((acc, kv) => acc ++ kv._1 ++ kv._2)

  private def tag(t: Int, inner: Bytes): Bytes = head(6, t) ++ inner
  private def u(n: Int): Bytes = head(0, n)

  private val h28 = Bytes.fromArray(Array.fill[Byte](28)(0x22.toByte))
  private val h32 = Bytes.fromArray(Array.fill[Byte](32)(0x11.toByte))
  private val addr29 = hex("61") ++ h28
  private val acct29 = hex("e0") ++ h28
  private val vkey32 = Bytes.fromArray(Array.fill[Byte](32)(0x33.toByte))
  private val sig64 = Bytes.fromArray(Array.fill[Byte](64)(0x44.toByte))
  private val vrfOut64 = Bytes.fromArray(Array.fill[Byte](64)(0x55.toByte))
  private val vrfProof80 = Bytes.fromArray(Array.fill[Byte](80)(0x66.toByte))
  private val kes448 = Bytes.fromArray(Array.fill[Byte](448)(0x77.toByte))
  private val blsSig48 = Bytes.fromArray(Array.fill[Byte](48)(0x88.toByte))

  private def minBody(extra: (Int, Bytes)*): Bytes =
    val base = Map(
      0 -> arr(arr(defBytes(h32), u(0))),
      1 -> arr(arr(defBytes(addr29), u(1000000))),
      2 -> u(200000)
    ) ++ extra
    cborMap(base.toVector.sortBy(_._1).map((k, v) => u(k) -> v)*)

  private def blockTx(body: Bytes, wits: Bytes = cborMap(), aux: Bytes = hex("f6")): Bytes =
    arr(body, wits, aux, hex("f5"))

  // ---- multi-version ByteStrings & V12.text policy matrix

  test(
    "ByteStrings.forBuild enforces definite bytes at every version for Leios and v12 chunked for 11.1/11.2"
  ) {
    val preV12 = Vector(
      Era.Byron,
      Era.Shelley,
      Era.Allegra,
      Era.Mary,
      Era.Alonzo,
      Era.Babbage,
      Era.Conway
    ).map(DecoderVersion.of)
    val allBuilds =
      Vector(ReferenceBuild.Release11_1, ReferenceBuild.Release11_2, ReferenceBuild.Leios)
    preV12.foreach { v =>
      allBuilds.foreach { b =>
        assertEquals(ByteStrings.forBuild(v, b), ByteStrings.Definite, s"$v / $b")
      }
    }
    assertEquals(
      ByteStrings.forBuild(DecoderVersion.Dijkstra, ReferenceBuild.Release11_1),
      ByteStrings.Chunked
    )
    assertEquals(
      ByteStrings.forBuild(DecoderVersion.Dijkstra, ReferenceBuild.Release11_2),
      ByteStrings.Chunked
    )
    assertEquals(
      ByteStrings.forBuild(DecoderVersion.Dijkstra, ReferenceBuild.Leios),
      ByteStrings.Definite
    )
    assertEquals(
      ByteStrings.forLayout(DecoderVersion.Dijkstra, StateLayout.Node11_1),
      ByteStrings.Chunked
    )
    assertEquals(
      ByteStrings.forLayout(DecoderVersion.Dijkstra, StateLayout.Node11_2),
      ByteStrings.Chunked
    )
    assertEquals(
      ByteStrings.forLayout(DecoderVersion.Dijkstra, StateLayout.Leios),
      ByteStrings.Definite
    )
  }

  test("V12.text refuses chunked text under Leios and 11.1, and accepts it under 11.2") {
    val chunked = node(chunkedText("https://example.org"))
    val definite = node(defText("https://example.org"))
    assertEquals(
      V12.text(chunked, DecodeField.AnchorUrl, ReferenceBuild.Leios),
      Left(LedgerDecodeError.IndefiniteLength(DecodeField.AnchorUrl))
    )
    assertEquals(
      V12.text(chunked, DecodeField.AnchorUrl, ReferenceBuild.Release11_1),
      Left(LedgerDecodeError.IndefiniteLength(DecodeField.AnchorUrl))
    )
    assertEquals(
      V12.text(chunked, DecodeField.AnchorUrl, ReferenceBuild.Release11_2),
      Right("https://example.org")
    )
    Vector(ReferenceBuild.Release11_1, ReferenceBuild.Release11_2, ReferenceBuild.Leios).foreach {
      b =>
        assertEquals(
          V12.text(definite, DecodeField.AnchorUrl, b),
          Right("https://example.org"),
          b.toString
        )
    }
  }

  // ---- Dijkstra transactions (block and submitted forms)

  test(
    "chunked byte strings in a Dijkstra transaction are refused under Leios and read under 11.1 and 11.2"
  ) {
    val plutusProg = hex("4e4d01000022220011")
    val inlineDatumCbor = hex("182a")
    val refScriptInner = arr(u(4), defBytes(plutusProg))
    val refScriptChunkedProg = arr(u(4), chunkedBytes(plutusProg))

    val cases: Vector[(String, Bytes, DecodeSite)] = Vector(
      (
        "input id",
        blockTx(minBody(0 -> arr(arr(chunkedBytes(h32), u(0))))),
        DecodeField.InputId
      ),
      (
        "output address",
        blockTx(minBody(1 -> arr(arr(chunkedBytes(addr29), u(1000000))))),
        DecodeField.OutputAddress
      ),
      (
        "asset name",
        blockTx(
          minBody(
            1 -> arr(
              arr(
                defBytes(addr29),
                arr(
                  u(1000000),
                  cborMap(defBytes(h28) -> cborMap(chunkedBytes(hex("6162")) -> u(1)))
                )
              )
            )
          )
        ),
        DecodeField.OutputValue / DecodeSite.Qualifier.AssetName
      ),
      (
        "inline datum #6.24 wrapper",
        blockTx(
          minBody(
            1 -> arr(
              cborMap(
                u(0) -> defBytes(addr29),
                u(1) -> u(1000000),
                u(2) -> arr(u(1), tag(24, chunkedBytes(inlineDatumCbor)))
              )
            )
          )
        ),
        DecodeField.InlineDatum
      ),
      (
        "reference script #6.24 wrapper",
        blockTx(
          minBody(
            1 -> arr(
              cborMap(
                u(0) -> defBytes(addr29),
                u(1) -> u(1000000),
                u(3) -> tag(24, chunkedBytes(refScriptInner))
              )
            )
          )
        ),
        DecodeField.ReferenceScript
      ),
      (
        "reference script program",
        blockTx(
          minBody(
            1 -> arr(
              cborMap(
                u(0) -> defBytes(addr29),
                u(1) -> u(1000000),
                u(3) -> tag(24, defBytes(refScriptChunkedProg))
              )
            )
          )
        ),
        DecodeField.PlutusScript
      ),
      (
        "script integrity hash",
        blockTx(minBody(11 -> chunkedBytes(h32))),
        DecodeField.ScriptDataHash
      ),
      (
        "withdrawals account",
        blockTx(minBody(5 -> cborMap(chunkedBytes(acct29) -> u(10)))),
        DecodeField.Withdrawals
      ),
      (
        "witness vkey",
        blockTx(minBody(), wits = cborMap(u(0) -> arr(arr(chunkedBytes(vkey32), defBytes(sig64))))),
        DecodeField.Vkey
      ),
      (
        "witness Plutus V4 script",
        blockTx(minBody(), wits = cborMap(u(8) -> arr(chunkedBytes(plutusProg)))),
        DecodeField.PlutusScript
      ),
      (
        "auxiliary Plutus V3 script",
        blockTx(minBody(), aux = tag(259, cborMap(u(4) -> arr(chunkedBytes(plutusProg))))),
        DecodeField.PlutusScript
      )
    )

    cases.foreach { (label, raw, site) =>
      val n = node(raw)
      assertEquals(
        DijkstraTx.inBlockFor(ReferenceBuild.Leios)(n).left.toOption,
        Some(EraTxError.Decode(LedgerDecodeError.IndefiniteLength(site))),
        s"Leios inBlock: $label"
      )
      assert(
        DijkstraTx.inBlockFor(ReferenceBuild.Release11_2)(n).isRight,
        s"11.2 inBlock should accept $label: ${DijkstraTx.inBlockFor(ReferenceBuild.Release11_2)(n)}"
      )
      // Also check submitted form across Leios, 11.1, and 11.2
      val parts = n.value match
        case xyz.kd5ujc.scarab.codec.Value.Arr(xs) => xs.take(3).map(_.original)
        case other                                 => fail(s"$label: $other")
      val subNode = node(arr(parts*))
      assertEquals(
        DijkstraTx.submittedFor(ReferenceBuild.Leios)(subNode).left.toOption,
        Some(EraTxError.Decode(LedgerDecodeError.IndefiniteLength(site))),
        s"Leios submitted: $label"
      )
      // Release 11.1 does not carry Plutus V4 in key 8 or ref script tag 4, so check shared forms
      if !label.contains("V4") && !label.contains("reference script") then
        assert(
          DijkstraTx.submittedFor(ReferenceBuild.Release11_1)(subNode).isRight,
          s"11.1 submitted should accept $label: ${DijkstraTx.submittedFor(ReferenceBuild.Release11_1)(subNode)}"
        )
      assert(
        DijkstraTx.submittedFor(ReferenceBuild.Release11_2)(subNode).isRight,
        s"11.2 submitted should accept $label: ${DijkstraTx.submittedFor(ReferenceBuild.Release11_2)(subNode)}"
      )
    }
  }

  test(
    "chunked text in a Dijkstra transaction is refused under Leios and 11.1, and read under 11.2"
  ) {
    val drepRegCert = arr(
      u(16),
      arr(u(0), defBytes(h28)),
      u(500000000),
      arr(chunkedText("https://example.org/drep.json"), defBytes(h32))
    )
    val poolMetaCert = arr(
      u(3),
      defBytes(h28),
      defBytes(h32),
      u(0),
      u(0),
      tag(30, arr(u(0), u(1))),
      defBytes(acct29),
      arr(),
      arr(),
      arr(chunkedText("https://example.org/pool.json"), defBytes(h32))
    )
    val poolRelayCert = arr(
      u(3),
      defBytes(h28),
      defBytes(h32),
      u(0),
      u(0),
      tag(30, arr(u(0), u(1))),
      defBytes(acct29),
      arr(),
      arr(arr(u(2), chunkedText("relay.example.org"))),
      hex("f6")
    )

    val cases: Vector[(String, Bytes, DecodeSite)] = Vector(
      ("DRep anchor URL", drepRegCert, DecodeField.AnchorUrl),
      ("pool metadata URL", poolMetaCert, DecodeField.PoolMetadataURL),
      ("pool relay DNS name", poolRelayCert, DecodeField.PoolRelay)
    )

    cases.foreach { (label, cert, site) =>
      val tx = blockTx(minBody(4 -> arr(cert)))
      val n = node(tx)
      assertEquals(
        DijkstraTx.inBlockFor(ReferenceBuild.Leios)(n).left.toOption,
        Some(EraTxError.Decode(LedgerDecodeError.IndefiniteLength(site))),
        s"Leios tx: $label"
      )
      val tx3 = arr(minBody(4 -> arr(cert)), cborMap(), hex("f6"))
      assertEquals(
        DijkstraTx.inRelease11_1Block(node(tx3)).left.toOption,
        Some(EraTxError.Decode(LedgerDecodeError.IndefiniteLength(site))),
        s"11.1 inRelease11_1Block: $label"
      )
      assert(
        DijkstraTx.inBlockFor(ReferenceBuild.Release11_2)(n).isRight,
        s"11.2 tx should accept $label: ${DijkstraTx.inBlockFor(ReferenceBuild.Release11_2)(n)}"
      )
    }
  }

  test("chunked Metadatum and Plutus Data bytes stay accepted under Leios") {
    // Metadata.hs explicitly reads TypeBytesIndef and TypeStringIndef; Plutus Data uses cborg.
    val auxWithChunkedMeta =
      tag(
        259,
        cborMap(
          u(0) -> cborMap(
            u(1) -> chunkedBytes(hex("01020304")),
            u(2) -> chunkedText("hello world")
          )
        )
      )
    val datumWithChunkedBytes = chunkedBytes(hex("01020304"))
    val tx = blockTx(
      minBody(
        1 -> arr(
          cborMap(
            u(0) -> defBytes(addr29),
            u(1) -> u(1000000),
            u(2) -> arr(u(1), tag(24, defBytes(datumWithChunkedBytes)))
          )
        )
      ),
      wits = cborMap(u(4) -> arr(datumWithChunkedBytes)),
      aux = auxWithChunkedMeta
    )
    assert(
      DijkstraTx.inBlockFor(ReferenceBuild.Leios)(node(tx)).isRight,
      s"chunked Metadatum and Plutus Data should remain accepted: ${DijkstraTx.inBlockFor(ReferenceBuild.Leios)(node(tx))}"
    )
  }

  // ---- Dijkstra certificates

  test("chunked bytes and text in Dijkstra certificates are refused under Leios") {
    val certChunkedOp = arr(
      u(3),
      chunkedBytes(h28),
      defBytes(h32),
      u(0),
      u(0),
      tag(30, arr(u(0), u(1))),
      defBytes(acct29),
      arr(),
      arr(),
      hex("f6")
    )
    val certChunkedVrf = arr(
      u(3),
      defBytes(h28),
      chunkedBytes(h32),
      u(0),
      u(0),
      tag(30, arr(u(0), u(1))),
      defBytes(acct29),
      arr(),
      arr(),
      hex("f6")
    )
    val certChunkedRelayIp = arr(
      u(3),
      defBytes(h28),
      defBytes(h32),
      u(0),
      u(0),
      tag(30, arr(u(0), u(1))),
      defBytes(acct29),
      arr(),
      arr(arr(u(0), hex("f6"), chunkedBytes(hex("7f000001")), hex("f6"))),
      hex("f6")
    )
    val certChunkedRelayDns = arr(
      u(3),
      defBytes(h28),
      defBytes(h32),
      u(0),
      u(0),
      tag(30, arr(u(0), u(1))),
      defBytes(acct29),
      arr(),
      arr(arr(u(1), hex("f6"), chunkedText("pool.example.org"))),
      hex("f6")
    )
    val chunkedBls = arr(
      chunkedBytes(Bytes.fromArray(Array.fill[Byte](192)(0x01.toByte))),
      defBytes(Bytes.fromArray(Array.fill[Byte](96)(0x02.toByte)))
    )

    assertEquals(
      DijkstraCert.decode(node(certChunkedOp), ReferenceBuild.Leios),
      Left(LedgerDecodeError.IndefiniteLength(DecodeField.PoolOperator))
    )
    assertEquals(
      DijkstraCert.decode(node(certChunkedVrf), ReferenceBuild.Leios),
      Left(LedgerDecodeError.IndefiniteLength(DecodeField.PoolVrf))
    )
    assertEquals(
      DijkstraCert.decode(node(certChunkedRelayIp), ReferenceBuild.Leios),
      Left(LedgerDecodeError.IndefiniteLength(DecodeField.PoolRelay))
    )
    assertEquals(
      DijkstraCert.decode(node(certChunkedRelayDns), ReferenceBuild.Leios),
      Left(LedgerDecodeError.IndefiniteLength(DecodeField.PoolRelay))
    )
    assertEquals(
      DijkstraRelay.decode(
        node(arr(u(2), chunkedText("pool.example.org"))),
        ReferenceBuild.Leios
      ),
      Left(LedgerDecodeError.IndefiniteLength(DecodeField.PoolRelay))
    )
    assertEquals(
      DijkstraRelay.decode(
        node(arr(u(2), chunkedText("pool.example.org"))),
        ReferenceBuild.Release11_2
      ),
      Right(DijkstraRelay.MultiHostName("pool.example.org"))
    )
    assertEquals(
      DijkstraBlsKey.decode(node(chunkedBls))(using V12.byteStrings(ReferenceBuild.Leios)),
      Left(LedgerDecodeError.IndefiniteLength(DecodeField.BlsKey))
    )
  }

  // ---- Headers (LeiosHeader and Header.fromRaw at Dijkstra)

  private def leiosHeader(
      prev: Bytes = defBytes(h32),
      issuer: Bytes = defBytes(vkey32),
      vrfKey: Bytes = defBytes(vkey32),
      vrfOut: Bytes = defBytes(vrfOut64),
      vrfProof: Bytes = defBytes(vrfProof80),
      bodyHash: Bytes = defBytes(h32),
      hot: Bytes = defBytes(vkey32),
      sigma: Bytes = defBytes(sig64),
      announcement: Bytes = hex("f6"),
      kes: Bytes = defBytes(kes448)
  ): Bytes =
    val body = arr(
      u(1),
      u(20),
      prev,
      issuer,
      vrfKey,
      arr(vrfOut, vrfProof),
      u(100),
      bodyHash,
      arr(hot, u(0), u(0), sigma),
      arr(u(12), u(0)),
      hex("f4"),
      announcement
    )
    arr(body, kes)

  test("chunked byte strings in every Leios header field are refused under Leios") {
    assert(LeiosHeader.decode(leiosHeader()).isRight, "definite baseline header decodes")
    val ann = arr(defBytes(h32), u(1024))
    assert(
      LeiosHeader.decode(leiosHeader(announcement = ann)).isRight,
      "definite announcing header decodes"
    )

    val cases: Vector[(String, Bytes)] = Vector(
      ("KES signature", leiosHeader(kes = chunkedBytes(kes448))),
      ("previous hash", leiosHeader(prev = chunkedBytes(h32))),
      ("issuer key", leiosHeader(issuer = chunkedBytes(vkey32))),
      ("VRF key", leiosHeader(vrfKey = chunkedBytes(vkey32))),
      ("VRF output", leiosHeader(vrfOut = chunkedBytes(vrfOut64))),
      ("VRF proof", leiosHeader(vrfProof = chunkedBytes(vrfProof80))),
      ("body hash", leiosHeader(bodyHash = chunkedBytes(h32))),
      ("opCert hot key", leiosHeader(hot = chunkedBytes(vkey32))),
      ("opCert sigma", leiosHeader(sigma = chunkedBytes(sig64))),
      ("announcement EB hash", leiosHeader(announcement = arr(chunkedBytes(h32), u(1024))))
    )

    cases.foreach { (label, raw) =>
      assertEquals(
        LeiosHeader.decode(raw),
        Left(Header.fail(LedgerDecodeError.IndefiniteLength(DecodeField.Header))),
        s"LeiosHeader: $label"
      )
    }
  }

  test(
    "Header.fromRaw at Era.Dijkstra refuses chunked bytes under Leios and accepts them under 11.1 and 11.2"
  ) {
    val praosBody = arr(
      u(1),
      u(20),
      defBytes(h32),
      chunkedBytes(vkey32),
      defBytes(vkey32),
      arr(defBytes(vrfOut64), defBytes(vrfProof80)),
      u(100),
      defBytes(h32),
      arr(defBytes(vkey32), u(0), u(0), defBytes(sig64)),
      arr(u(12), u(0))
    )
    val raw = arr(praosBody, defBytes(kes448))
    assertEquals(
      Header
        .fromRaw(
          Era.Dijkstra,
          leiosHeader(issuer = chunkedBytes(vkey32)),
          DecoderVersion.Dijkstra,
          ReferenceBuild.Leios
        )
        .map(_ => ()),
      Left(Header.fail(LedgerDecodeError.IndefiniteLength(DecodeField.Header)))
    )
    assert(
      Header.fromRaw(Era.Dijkstra, raw, DecoderVersion.Dijkstra, ReferenceBuild.Release11_1).isRight
    )
    assert(
      Header.fromRaw(Era.Dijkstra, raw, DecoderVersion.Dijkstra, ReferenceBuild.Release11_2).isRight
    )
  }

  // ---- Block body (LeiosBlock and EbReferences)

  test(
    "chunked Peras certificate, Leios certificate and EB references are refused in a Dijkstra block body under Leios"
  ) {
    val hdr = leiosHeader()
    def leiosBlockRaw(leiosCert: Bytes, perasCert: Bytes): Bytes =
      arr(u(8), arr(hdr, arr(arr(), leiosCert, perasCert)))

    assert(LeiosBlock.decode(leiosBlockRaw(hex("f6"), hex("f6"))).isRight)
    assertEquals(
      LeiosBlock.decode(leiosBlockRaw(hex("f6"), chunkedBytes(hex("0102")))),
      Left(Header.fail(LedgerDecodeError.IndefiniteLength(DecodeField.PerasCertificate)))
    )
    assertEquals(
      LeiosBlock.decode(
        leiosBlockRaw(arr(chunkedBytes(hex("0102")), defBytes(blsSig48)), hex("f6"))
      ),
      Left(Header.fail(LedgerDecodeError.IndefiniteLength(DecodeField.LeiosCertificate)))
    )
    assertEquals(
      LeiosBlock.decode(
        leiosBlockRaw(arr(defBytes(hex("0102")), chunkedBytes(blsSig48)), hex("f6"))
      ),
      Left(Header.fail(LedgerDecodeError.IndefiniteLength(DecodeField.LeiosCertificate)))
    )

    val ebRefChunked = cborMap(chunkedBytes(h32) -> u(10))
    assertEquals(
      EbReferences.decode(ebRefChunked, ReferenceBuild.Leios),
      Left(
        LedgerDecodeError.IndefiniteLength(
          DecodeField.EndorserBlockReferences / DecodeSite.Qualifier.Key
        )
      )
    )
    assert(EbReferences.decode(ebRefChunked, ReferenceBuild.Release11_1).isRight)
    assert(EbReferences.decode(ebRefChunked, ReferenceBuild.Release11_2).isRight)
  }

  // ---- AssetName > 32 bytes diagnostic (#1871 checklist item)

  test("definite-length 33-byte AssetName is refused with each reference build's diagnostic") {
    val name32 = Bytes.fromArray(Array.fill[Byte](32)(0x01.toByte))
    val name33 = Bytes.fromArray(Array.fill[Byte](33)(0x01.toByte))

    def txWithAsset(assetCbor: Bytes): Bytes =
      blockTx(
        minBody(
          1 -> arr(
            arr(
              defBytes(addr29),
              arr(u(1000000), cborMap(defBytes(h28) -> cborMap(assetCbor -> u(1))))
            )
          )
        )
      )

    // 32-byte definite name is accepted on every build (11.1 via 3-element `inRelease11_1Block`)
    val okTx3 = node(
      arr(
        minBody(
          1 -> arr(
            arr(
              defBytes(addr29),
              arr(u(1000000), cborMap(defBytes(h28) -> cborMap(defBytes(name32) -> u(1))))
            )
          )
        ),
        cborMap(),
        hex("f6")
      )
    )
    assert(DijkstraTx.inRelease11_1Block(okTx3).isRight, "11.1 should accept 32-byte asset name")
    val okTx = node(txWithAsset(defBytes(name32)))
    Vector(ReferenceBuild.Release11_2, ReferenceBuild.Leios).foreach { b =>
      assert(DijkstraTx.inBlockFor(b)(okTx).isRight, s"$b should accept 32-byte asset name")
    }

    // Definite 33-byte name under Leios (rc-2026w51, cardano-ledger 8261c3ff `mkAssetName`)
    val tooLong = node(txWithAsset(defBytes(name33)))
    val expectedLeios = LedgerDecodeError.AssetNameLength(
      DecodeField.OutputValue,
      name33,
      ReferenceBuild.Leios
    )
    val leiosMsg = s"""AssetName exceeds 32 bytes: "${name33.hex}""""
    assertEquals(
      DijkstraTx.inBlockFor(ReferenceBuild.Leios)(tooLong),
      Left(EraTxError.Decode(expectedLeios))
    )
    assertEquals(expectedLeios.message, leiosMsg)
    assertEquals(expectedLeios.show, leiosMsg)
    assertEquals(expectedLeios.toString, leiosMsg)

    // Definite 33-byte name under Release11_1 (3-element block tx via `inRelease11_1Block`) and
    // Release11_2 (4-element block tx via `inBlockFor`), matching `DecCBOR AssetName` at
    // f649f975 / 29a7d656 and `cardano-binary` `FromCBOR.hs:135-144`
    val releaseMsg =
      s"An error occured while decoding asset name exceeds 32 bytes:.\nError: ${name33.hex}"
    val tooLong3 = node(
      arr(
        minBody(
          1 -> arr(
            arr(
              defBytes(addr29),
              arr(u(1000000), cborMap(defBytes(h28) -> cborMap(defBytes(name33) -> u(1))))
            )
          )
        ),
        cborMap(),
        hex("f6")
      )
    )
    val expected11_1 = LedgerDecodeError.AssetNameLength(
      DecodeField.OutputValue,
      name33,
      ReferenceBuild.Release11_1
    )
    assertEquals(DijkstraTx.inRelease11_1Block(tooLong3), Left(EraTxError.Decode(expected11_1)))
    assertEquals(expected11_1.message, releaseMsg)
    assertEquals(expected11_1.show, releaseMsg)

    val expected11_2 = LedgerDecodeError.AssetNameLength(
      DecodeField.OutputValue,
      name33,
      ReferenceBuild.Release11_2
    )
    assertEquals(
      DijkstraTx.inBlockFor(ReferenceBuild.Release11_2)(tooLong),
      Left(EraTxError.Decode(expected11_2))
    )
    assertEquals(expected11_2.message, releaseMsg)
    assertEquals(expected11_2.show, releaseMsg)

    // Pre-Dijkstra Mary..Conway Value.decode carries the build's diagnostic too
    val flatValueNode =
      node(arr(u(1000000), cborMap(defBytes(h28) -> cborMap(defBytes(name33) -> u(1)))))
    assertEquals(
      Value.decode(
        flatValueNode,
        DecodeField.OutputValue,
        Value.Decoding.Rejecting,
        ConwayParam.Records.Body,
        ReferenceBuild.Leios
      )(using ByteStrings.Definite),
      Left(LedgerDecodeError.AssetNameLength(DecodeField.OutputValue, name33, ReferenceBuild.Leios))
    )
    assertEquals(
      Value.decode(
        flatValueNode,
        DecodeField.OutputValue,
        Value.Decoding.Rejecting,
        ConwayParam.Records.Body,
        ReferenceBuild.Release11_1
      )(using ByteStrings.Definite),
      Left(
        LedgerDecodeError.AssetNameLength(
          DecodeField.OutputValue,
          name33,
          ReferenceBuild.Release11_1
        )
      )
    )

    // A chunked 33-byte name under Leios fails with IndefiniteLength before length validation,
    // distinguishing definite-length 33-byte AssetNameLength from chunked-bytes refusal
    val chunked33 = node(txWithAsset(chunkedBytes(name33)))
    assertEquals(
      DijkstraTx.inBlockFor(ReferenceBuild.Leios)(chunked33),
      Left(
        EraTxError.Decode(
          LedgerDecodeError.IndefiniteLength(
            DecodeField.OutputValue / DecodeSite.Qualifier.AssetName
          )
        )
      )
    )
    assertEquals(
      DijkstraTx.inBlockFor(ReferenceBuild.Release11_2)(chunked33),
      Left(
        EraTxError.Decode(
          LedgerDecodeError.AssetNameLength(
            DecodeField.OutputValue,
            name33,
            ReferenceBuild.Release11_2
          )
        )
      )
    )
  }

  test(
    "BlockTransport preserves the selected ReferenceBuild for fetched pre-Dijkstra transactions"
  ) {
    val name33 = Bytes.fromArray(Array.fill[Byte](33)(0x01.toByte))
    val txBody = minBody(
      1 -> arr(
        arr(
          defBytes(addr29),
          arr(u(1000000), cborMap(defBytes(h28) -> cborMap(defBytes(name33) -> u(1))))
        )
      )
    )
    val bodyHash = xyz.kd5ujc.scarab.crypto.Blake2b.hash256.hash(
      xyz.kd5ujc.scarab.crypto.Blake2b.hash256.hash(arr(txBody)) ++
        xyz.kd5ujc.scarab.crypto.Blake2b.hash256.hash(arr(cborMap())) ++
        xyz.kd5ujc.scarab.crypto.Blake2b.hash256.hash(cborMap()) ++
        xyz.kd5ujc.scarab.crypto.Blake2b.hash256.hash(arr())
    )
    val conwayHdrBody = arr(
      u(1),
      u(20),
      defBytes(h32),
      defBytes(vkey32),
      defBytes(vkey32),
      arr(defBytes(vrfOut64), defBytes(vrfProof80)),
      u(100),
      defBytes(bodyHash),
      arr(defBytes(vkey32), u(0), u(0), defBytes(sig64)),
      arr(u(10), u(0))
    )
    val hdrRaw = arr(conwayHdrBody, defBytes(kes448))
    val announced = Header
      .fromRaw(Era.Conway, hdrRaw, DecoderVersion.of(Era.Conway))
      .fold(e => fail(e.toString), identity)
    val blockRaw = arr(u(7), arr(hdrRaw, arr(txBody), arr(cborMap()), cborMap(), arr()))

    val leiosRes = BlockTransport.check(announced, blockRaw, ReferenceBuild.Leios)
    leiosRes match
      case Left(
            BlockTransportError.TransactionDecode(
              _,
              e @ LedgerDecodeError.AssetNameLength(
                DecodeField.OutputValue,
                n,
                ReferenceBuild.Leios
              )
            )
          ) =>
        assertEquals(n, name33)
        assertEquals(e.message, s"""AssetName exceeds 32 bytes: "${name33.hex}"""")
      case other => fail(s"expected Leios AssetNameLength from BlockTransport, got: $other")

    val releaseRes = BlockTransport.check(announced, blockRaw, ReferenceBuild.Release11_1)
    releaseRes match
      case Left(
            BlockTransportError.TransactionDecode(
              _,
              e @ LedgerDecodeError.AssetNameLength(
                DecodeField.OutputValue,
                n,
                ReferenceBuild.Release11_1
              )
            )
          ) =>
        assertEquals(n, name33)
        assertEquals(
          e.message,
          s"An error occured while decoding asset name exceeds 32 bytes:.\nError: ${name33.hex}"
        )
      case other => fail(s"expected Release11_1 AssetNameLength from BlockTransport, got: $other")
  }

  test(
    "ConwayTx explicit-version decoding at v12 enforces definite witnesses, aux scripts and certs under Leios"
  ) {
    val plutusProg = hex("4e4d01000022220011")
    val chunkedVkeyTx = arr(
      minBody(),
      cborMap(u(0) -> arr(arr(chunkedBytes(vkey32), defBytes(sig64)))),
      hex("f5"),
      hex("f6")
    )
    val chunkedPlutusTx = arr(
      minBody(),
      cborMap(u(7) -> arr(chunkedBytes(plutusProg))),
      hex("f5"),
      hex("f6")
    )
    val chunkedAuxScriptTx = arr(
      minBody(),
      cborMap(),
      hex("f5"),
      tag(259, cborMap(u(3) -> arr(chunkedBytes(plutusProg))))
    )
    val chunkedCertTx = arr(
      minBody(4 -> arr(arr(u(7), arr(u(0), chunkedBytes(h28)), u(2000000)))),
      cborMap(),
      hex("f5"),
      hex("f6")
    )
    val cases = Vector(
      ("witness vkey", chunkedVkeyTx, DecodeField.Vkey),
      ("witness Plutus script", chunkedPlutusTx, DecodeField.PlutusScript),
      ("aux Plutus script", chunkedAuxScriptTx, DecodeField.AuxiliaryPlutusScript),
      ("certificate credential", chunkedCertTx, DecodeField.CertificateCredential)
    )
    cases.foreach { (label, raw, site) =>
      assertEquals(
        ConwayTx.fromEnvelopeAt(raw, StateLayout.Leios, DecoderVersion.Dijkstra).left.toOption,
        Some(EraTxError.Decode(LedgerDecodeError.IndefiniteLength(site))),
        s"Leios ConwayTx at v12: $label"
      )
      assert(
        ConwayTx.fromEnvelopeAt(raw, StateLayout.Node11_1, DecoderVersion.Dijkstra).isRight,
        s"11.1 ConwayTx at v12 should accept $label"
      )
      val parts = TxEnvelope
        .parts(node(raw), Era.Conway)
        .fold(e => fail(s"$label: $e"), identity)
      assertEquals(
        ConwayTx.decodeAt(parts, StateLayout.Leios, DecoderVersion.Dijkstra).left.toOption,
        Some(EraTxError.Decode(LedgerDecodeError.IndefiniteLength(site))),
        s"Leios ConwayTx.decodeAt v12: $label"
      )
      assert(
        ConwayTx.decodeAt(parts, StateLayout.Node11_1, DecoderVersion.Dijkstra).isRight,
        s"11.1 ConwayTx.decodeAt v12 should accept $label"
      )
    }
  }

  test(
    "Block.decodeShelley dispatches 11.1 (3-element) and 11.2 (4-element) Dijkstra blocks with their byte/text rules"
  ) {
    val praosBody = arr(
      u(1),
      u(20),
      defBytes(h32),
      defBytes(vkey32),
      defBytes(vkey32),
      arr(defBytes(vrfOut64), defBytes(vrfProof80)),
      u(100),
      defBytes(h32),
      arr(defBytes(vkey32), u(0), u(0), defBytes(sig64)),
      arr(u(12), u(0))
    )
    val hdrRaw = arr(praosBody, defBytes(kes448))
    val bodyChunkedIn = minBody(0 -> arr(arr(chunkedBytes(h32), u(0))))
    val bodyChunkedUrl = minBody(
      4 -> arr(
        arr(
          u(16),
          arr(u(0), defBytes(h28)),
          u(500000000),
          arr(chunkedText("https://example.org/drep.json"), defBytes(h32))
        )
      )
    )
    def release11_1Block(txBody: Bytes): Bytes =
      arr(
        u(8),
        arr(hdrRaw, arr(hex("f6"), arr(arr(txBody, cborMap(), hex("f6"))), hex("f6"), hex("f6")))
      )
    def release11_2Block(txBody: Bytes): Bytes =
      arr(
        u(8),
        arr(hdrRaw, arr(arr(arr(txBody, cborMap(), hex("f6"), hex("f5"))), hex("f6"), hex("f6")))
      )

    // Release 11.1: accepts chunked bytes at v12, refuses chunked text at every version
    assert(Block.decodeShelley(release11_1Block(bodyChunkedIn), ReferenceBuild.Release11_1).isRight)
    assert(Block.decodeShelley(release11_1Block(bodyChunkedUrl), ReferenceBuild.Release11_1).isLeft)
    // Release 11.2: accepts both chunked bytes and chunked text at v12
    assert(Block.decodeShelley(release11_2Block(bodyChunkedIn), ReferenceBuild.Release11_2).isRight)
    assert(
      Block.decodeShelley(release11_2Block(bodyChunkedUrl), ReferenceBuild.Release11_2).isRight
    )
  }
