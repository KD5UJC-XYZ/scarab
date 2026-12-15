// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.consensus

import munit.FunSuite

/** Compile-time negative witnesses proving each consensus rule family accepts only its own
  * protocol-typed header and typed chain-dependent state.
  */
class ProtocolHeaderTypesSuite extends FunSuite:
  test("ByronRules.validateHeader rejects Shelley-family headers and states at compile time") {
    val shelleyInByron = compileErrors(
      """
      import xyz.kd5ujc.scarab.consensus.state.PBftState
      import xyz.kd5ujc.scarab.ledger.TPraosHeader
      import xyz.kd5ujc.scarab.ledger.byron.DelegationState
      def check(h: TPraosHeader, s: PBftState, d: DelegationState, c: ByronRules.Config) =
        ByronRules.validateHeader(h, s, d, c)
      """
    )
    val praosInByron = compileErrors(
      """
      import xyz.kd5ujc.scarab.consensus.state.PBftState
      import xyz.kd5ujc.scarab.ledger.PraosHeader
      import xyz.kd5ujc.scarab.ledger.byron.DelegationState
      import xyz.kd5ujc.scarab.ledger.state.Conway
      def check(h: PraosHeader[Conway], s: PBftState, d: DelegationState, c: ByronRules.Config) =
        ByronRules.validateHeader(h, s, d, c)
      """
    )
    val wrongState = compileErrors(
      """
      import xyz.kd5ujc.scarab.consensus.state.TPraosState
      import xyz.kd5ujc.scarab.ledger.PBftHeader
      import xyz.kd5ujc.scarab.ledger.byron.DelegationState
      def check(h: PBftHeader, s: TPraosState, d: DelegationState, c: ByronRules.Config) =
        ByronRules.validateHeader(h, s, d, c)
      """
    )
    assert(shelleyInByron.contains("Found:"), shelleyInByron)
    assert(praosInByron.contains("Found:"), praosInByron)
    assert(wrongState.contains("Found:"), wrongState)
  }

  test("TPraos.update rejects PBft, Praos and Praos2 headers or states at compile time") {
    val pbftHeader = compileErrors(
      """
      import xyz.kd5ujc.scarab.consensus.state.TPraosState
      import xyz.kd5ujc.scarab.ledger.{LedgerView, PBftHeader}
      def check(s: TPraosState, h: PBftHeader, v: LedgerView, c: PraosConfig) =
        TPraos.update(s, h, v, c)
      """
    )
    val praosHeader = compileErrors(
      """
      import xyz.kd5ujc.scarab.consensus.state.TPraosState
      import xyz.kd5ujc.scarab.ledger.{LedgerView, PraosHeader}
      import xyz.kd5ujc.scarab.ledger.state.Conway
      def check(s: TPraosState, h: PraosHeader[Conway], v: LedgerView, c: PraosConfig) =
        TPraos.update(s, h, v, c)
      """
    )
    val praos2Header = compileErrors(
      """
      import xyz.kd5ujc.scarab.consensus.state.TPraosState
      import xyz.kd5ujc.scarab.ledger.{LedgerView, Praos2Header}
      def check(s: TPraosState, h: Praos2Header, v: LedgerView, c: PraosConfig) =
        TPraos.update(s, h, v, c)
      """
    )
    val praosState = compileErrors(
      """
      import xyz.kd5ujc.scarab.consensus.state.PraosState
      import xyz.kd5ujc.scarab.ledger.{LedgerView, TPraosHeader}
      def check(s: PraosState, h: TPraosHeader, v: LedgerView, c: PraosConfig) =
        TPraos.update(s, h, v, c)
      """
    )
    assert(pbftHeader.contains("Found:"), pbftHeader)
    assert(praosHeader.contains("Found:"), praosHeader)
    assert(praos2Header.contains("Found:"), praos2Header)
    assert(praosState.contains("Found:"), praosState)
  }

  test("Praos.validate and Praos.update enforce era-bound header, config and state") {
    val tpraosHeader = compileErrors(
      """
      import xyz.kd5ujc.scarab.consensus.state.PraosState
      import xyz.kd5ujc.scarab.ledger.{StakeView, TPraosHeader}
      import xyz.kd5ujc.scarab.ledger.state.Conway
      def check(
          s: PraosState,
          h: TPraosHeader,
          st: StakeView,
          c: PraosConfig
      )(using EraConsensusConfig[Conway]) = Praos.validate(s, h, st, c)
      """
    )
    val tpraosState = compileErrors(
      """
      import xyz.kd5ujc.scarab.consensus.state.TPraosState
      import xyz.kd5ujc.scarab.ledger.{PoolDistribution, PraosHeader}
      import xyz.kd5ujc.scarab.ledger.state.Conway
      def check(
          s: TPraosState,
          h: PraosHeader[Conway],
          p: PoolDistribution,
          c: PraosConfig
      )(using EraConsensusConfig[Conway]) = Praos.update(s, h, p, c)
      """
    )
    val missingConfig = compileErrors(
      """
      import xyz.kd5ujc.scarab.consensus.state.PraosState
      import xyz.kd5ujc.scarab.ledger.{PraosHeader, StakeView}
      import xyz.kd5ujc.scarab.ledger.state.EraTag
      def check[E <: EraTag](s: PraosState, h: PraosHeader[E], st: StakeView, c: PraosConfig) =
        Praos.validate(s, h, st, c)
      """
    )
    val mismatchedEra = compileErrors(
      """
      import xyz.kd5ujc.scarab.consensus.state.PraosState
      import xyz.kd5ujc.scarab.ledger.{PraosHeader, StakeView}
      import xyz.kd5ujc.scarab.ledger.state.{Babbage, Conway}
      def check(
          s: PraosState,
          h: PraosHeader[Babbage],
          st: StakeView,
          c: PraosConfig,
          conwayCfg: EraConsensusConfig[Conway]
      ) = Praos.validate(s, h, st, c)(using conwayCfg)
      """
    )
    assert(tpraosHeader.contains("Found:"), tpraosHeader)
    assert(tpraosState.contains("Found:"), tpraosState)
    assert(missingConfig.contains("No given instance"), missingConfig)
    assert(mismatchedEra.contains("Found:"), mismatchedEra)
  }

  test("Praos2.validate and Praos2.reupdate reject non-Praos2 headers or states at compile time") {
    val praosHeaderInPraos2 = compileErrors(
      """
      import xyz.kd5ujc.scarab.ledger.PraosHeader
      import xyz.kd5ujc.scarab.ledger.state.Conway
      def check(c: Praos2.Config, h: PraosHeader[Conway], t: Praos2.Ticked) =
        Praos2.validate(c, h, t)
      """
    )
    val praosStateInReupdate = compileErrors(
      """
      import xyz.kd5ujc.scarab.consensus.state.PraosState
      import xyz.kd5ujc.scarab.ledger.Praos2Header
      def check(c: Praos2.Config, h: Praos2Header, s: PraosState) =
        Praos2.reupdate(c, h, s)
      """
    )
    assert(praosHeaderInPraos2.contains("Found:"), praosHeaderInPraos2)
    assert(praosStateInReupdate.contains("Found:"), praosStateInReupdate)
  }

  test("protocol-typed headers have no Mirror.ProductOf or fromProduct bypass") {
    Vector(
      compileErrors("summon[scala.deriving.Mirror.ProductOf[xyz.kd5ujc.scarab.ledger.PBftHeader]]"),
      compileErrors(
        "summon[scala.deriving.Mirror.ProductOf[xyz.kd5ujc.scarab.ledger.TPraosHeader]]"
      ),
      compileErrors(
        "summon[scala.deriving.Mirror.ProductOf[xyz.kd5ujc.scarab.ledger.PraosHeader[xyz.kd5ujc.scarab.ledger.state.Conway]]]"
      )
    ).foreach(errs => assert(errs.contains("No given instance"), errs))
    val tpraosFromProduct =
      compileErrors("xyz.kd5ujc.scarab.ledger.TPraosHeader.fromProduct(EmptyTuple)")
    val praosFromProduct =
      compileErrors("xyz.kd5ujc.scarab.ledger.PraosHeader.fromProduct(EmptyTuple)")
    assert(tpraosFromProduct.contains("fromProduct"), tpraosFromProduct)
    assert(praosFromProduct.contains("fromProduct"), praosFromProduct)
  }

  test("Header.fromNtN and ProtocolHeader.fromHeader dispatch Dijkstra headers by ReferenceBuild") {
    import java.nio.file.{Files, Path}
    import scala.jdk.CollectionConverters.*
    import xyz.kd5ujc.scarab.codec.{Bytes, Cbor}
    import xyz.kd5ujc.scarab.ledger.{Block, Header, LeiosHeader, ProtocolHeader}
    import xyz.kd5ujc.scarab.protocol.{Era, HfcHeader, NtNHeader, ReferenceBuild}

    val conwayHex = Files
      .readAllLines(Path.of("fixtures/preview/conway.hex"))
      .asScala
      .find(_.nonEmpty)
      .getOrElse(fail("missing conway fixture line"))
    val conwayBytes = Bytes.fromHex(conwayHex).fold(e => fail(e.message), identity)
    val releasePraosRaw = Block
      .decodeShelley(conwayBytes)
      .fold(e => fail(e.message), _.header.raw)
    val releaseNtN = NtNHeader(Era.Dijkstra, releasePraosRaw, None)
    val releaseEnvelope =
      NtNHeader.codec.encode(releaseNtN).fold(e => fail(e.message), identity)

    val outer = Cbor
      .decode(releasePraosRaw)
      .toOption
      .flatMap(_.items)
      .map(_.toVector)
      .getOrElse(fail("missing outer list in conway header"))
    val bodyItems = outer(0).items
      .getOrElse(fail("missing header body items"))
      .map(_.original)
      .foldLeft(Bytes.empty)(_ ++ _)
    val kesBytes = outer(1).original
    val detachedRaw =
      Bytes.wrap(Array(0x9f.toByte, 0xff.toByte, 0x9f.toByte, 0xff.toByte)) ++ bodyItems ++ kesBytes
    val indefStart = Bytes.wrap(Array(0x9f.toByte))
    val indefBreak = Bytes.wrap(Array(0xff.toByte))
    val indefRaw =
      indefStart ++ indefStart ++ bodyItems ++ indefBreak ++ kesBytes ++ indefBreak

    val line = Files
      .readAllLines(Path.of("fixtures/leios/testnet/headers-from-origin.tsv"))
      .asScala
      .find(l => !l.startsWith("#") && l.nonEmpty)
      .getOrElse(fail("missing leios fixture line"))
    val envBytes = Bytes.fromHex(line.split('\t')(4)).fold(e => fail(e.message), identity)
    val dijkstraRaw = HfcHeader.decode(envBytes) match
      case Right(d: HfcHeader.Dijkstra) => d.raw
      case other                        => fail(other.toString)
    val leiosDecoded = LeiosHeader.decode(dijkstraRaw).fold(e => fail(e.message), identity)
    val leiosNtN = NtNHeader(Era.Dijkstra, dijkstraRaw, None)

    List(ReferenceBuild.Release11_1, ReferenceBuild.Release11_2).foreach { build =>
      val decoded = Header
        .fromNtN(releaseNtN, BigInt(21600), build)
        .fold(e => fail(e.message), ProtocolHeader.fromHeader(_, build))
      assert(
        decoded match
          case Right(ProtocolHeader.Praos(ph)) => ph.era == Era.Dijkstra
          case _                               => false
        ,
        s"$build rejected canonical 10-field Dijkstra NtN header: $decoded"
      )
      val fromEnv = Header
        .fromEnvelope(releaseEnvelope, BigInt(21600), build)
        .fold(e => fail(e.message), ProtocolHeader.fromHeader(_, build))
      assert(
        fromEnv match
          case Right(ProtocolHeader.Praos(ph)) => ph.era == Era.Dijkstra
          case _                               => false
        ,
        s"$build rejected canonical 10-field Dijkstra envelope: $fromEnv"
      )
      assert(
        Header.fromNtN(leiosNtN, BigInt(21600), build).isLeft,
        s"$build accepted 12-field Leios Dijkstra NtN header"
      )
      assert(
        ProtocolHeader.fromHeader(leiosDecoded.dijkstraView, build).isLeft,
        s"$build misclassified 12-field Leios Dijkstra header view as release Praos"
      )
      val tampered = Header
        .fromNtN(releaseNtN, BigInt(21600), build)
        .fold(e => fail(e.message), h => h.asInstanceOf[Header.Shelley])
      val forged = tampered.copy(slot = tampered.slot + 1)
      ProtocolHeader.fromHeader(forged, build) match
        case Right(ProtocolHeader.Praos(ph)) =>
          assertEquals(ph.slot, tampered.slot)
        case other => fail(s"$build failed tampered-slot release Dijkstra conversion: $other")
    }

    // All Praos eras (Babbage v7, Conway v9, Dijkstra v12) follow the build's Praos record rule:
    // Release 11.1 (`RecD`) accepts definite + detached 9f ff and rejects populated indefinite lists;
    // Release 11.2 reads as 11.1 below version 12 and, from 12 (`decodeRecordNamed`), accepts
    // definite + populated indefinite and rejects 9f ff;
    // Leios uses `decodeRecordNamed` in Babbage/Conway and 12-field LeiosHeader in Dijkstra.
    List(Era.Babbage, Era.Conway, Era.Dijkstra).foreach { praosEra =>
      val definiteNtN = NtNHeader(praosEra, releasePraosRaw, None)
      val detachedNtN = NtNHeader(praosEra, detachedRaw, None)
      val indefNtN = NtNHeader(praosEra, indefRaw, None)

      val rel11_1Def = Header
        .fromNtN(definiteNtN, BigInt(21600), ReferenceBuild.Release11_1)
        .fold(e => fail(e.message), ProtocolHeader.fromHeader(_, ReferenceBuild.Release11_1))
      assert(
        rel11_1Def match
          case Right(ProtocolHeader.Praos(ph)) => ph.era == praosEra
          case _                               => false
        ,
        s"Release11_1 rejected definite $praosEra header: $rel11_1Def"
      )
      val rel11_1Det = Header
        .fromNtN(detachedNtN, BigInt(21600), ReferenceBuild.Release11_1)
        .fold(e => fail(e.message), ProtocolHeader.fromHeader(_, ReferenceBuild.Release11_1))
      assert(
        rel11_1Det match
          case Right(ProtocolHeader.Praos(ph)) => ph.era == praosEra
          case _                               => false
        ,
        s"Release11_1 rejected RecD detached $praosEra header: $rel11_1Det"
      )
      assert(
        Header.fromNtN(indefNtN, BigInt(21600), ReferenceBuild.Release11_1).isLeft,
        s"Release11_1 accepted non-empty indefinite list in $praosEra header"
      )

      val rel11_2Def = Header
        .fromNtN(definiteNtN, BigInt(21600), ReferenceBuild.Release11_2)
        .fold(e => fail(e.message), ProtocolHeader.fromHeader(_, ReferenceBuild.Release11_2))
      assert(
        rel11_2Def match
          case Right(ProtocolHeader.Praos(ph)) => ph.era == praosEra
          case _                               => false
        ,
        s"Release11_2 rejected definite $praosEra header: $rel11_2Def"
      )
      // Release 11.2 reads below version 12 as 11.1 does (`RecD`) and from 12, Dijkstra's version,
      // with `decodeRecordNamed` (cardano-protocol 0.2.0.3, `526942ec` Praos/BlockHeader.hs:207-248)
      if praosEra == Era.Dijkstra then
        val rel11_2Indef = Header
          .fromNtN(indefNtN, BigInt(21600), ReferenceBuild.Release11_2)
          .fold(e => fail(e.message), ProtocolHeader.fromHeader(_, ReferenceBuild.Release11_2))
        assert(
          rel11_2Indef match
            case Right(ProtocolHeader.Praos(ph)) => ph.era == praosEra
            case _                               => false
          ,
          s"Release11_2 rejected indefinite-list $praosEra header: $rel11_2Indef"
        )
        assert(
          Header.fromNtN(detachedNtN, BigInt(21600), ReferenceBuild.Release11_2).isLeft,
          s"Release11_2 accepted RecD detached 9f ff $praosEra header"
        )
      else
        val rel11_2Det = Header
          .fromNtN(detachedNtN, BigInt(21600), ReferenceBuild.Release11_2)
          .fold(e => fail(e.message), ProtocolHeader.fromHeader(_, ReferenceBuild.Release11_2))
        assert(
          rel11_2Det match
            case Right(ProtocolHeader.Praos(ph)) => ph.era == praosEra
            case _                               => false
          ,
          s"Release11_2 rejected RecD detached $praosEra header: $rel11_2Det"
        )
        assert(
          Header.fromNtN(indefNtN, BigInt(21600), ReferenceBuild.Release11_2).isLeft,
          s"Release11_2 accepted non-empty indefinite list in $praosEra header"
        )

      if praosEra != Era.Dijkstra then
        val leiosPreDijkstraDef = Header
          .fromNtN(definiteNtN, BigInt(21600), ReferenceBuild.Leios)
          .fold(e => fail(e.message), ProtocolHeader.fromHeader(_, ReferenceBuild.Leios))
        assert(
          leiosPreDijkstraDef match
            case Right(ProtocolHeader.Praos(ph)) => ph.era == praosEra
            case _                               => false
          ,
          s"Leios rejected definite $praosEra header: $leiosPreDijkstraDef"
        )
        val leiosPreDijkstraIndef = Header
          .fromNtN(indefNtN, BigInt(21600), ReferenceBuild.Leios)
          .fold(e => fail(e.message), ProtocolHeader.fromHeader(_, ReferenceBuild.Leios))
        assert(
          leiosPreDijkstraIndef match
            case Right(ProtocolHeader.Praos(ph)) => ph.era == praosEra
            case _                               => false
          ,
          s"Leios rejected indefinite-list $praosEra header: $leiosPreDijkstraIndef"
        )
        assert(
          Header.fromNtN(detachedNtN, BigInt(21600), ReferenceBuild.Leios).isLeft,
          s"Leios accepted RecD detached 9f ff $praosEra header"
        )
    }

    val leiosDecodedHeader = Header
      .fromNtN(leiosNtN, BigInt(21600), ReferenceBuild.Leios)
      .fold(e => fail(e.message), ProtocolHeader.fromHeader(_, ReferenceBuild.Leios))
    assert(
      leiosDecodedHeader match
        case Right(ProtocolHeader.Praos2(lh)) => lh.hash == leiosDecoded.hash
        case _                                => false
      ,
      s"Leios rejected 12-field Leios Dijkstra NtN header: $leiosDecodedHeader"
    )
    assert(
      Header.fromNtN(releaseNtN, BigInt(21600), ReferenceBuild.Leios).isLeft,
      "Leios accepted 10-field release Dijkstra NtN header"
    )
    assert(
      Header.fromEnvelope(releaseEnvelope, BigInt(21600), ReferenceBuild.Leios).isLeft,
      "Leios accepted 10-field release Dijkstra envelope"
    )
    assert(
      Header
        .fromNtN(NtNHeader(Era.Dijkstra, detachedRaw, None), BigInt(21600), ReferenceBuild.Leios)
        .isLeft,
      "Leios accepted detached 10-field Dijkstra NtN header"
    )
    assert(
      Header
        .fromNtN(NtNHeader(Era.Dijkstra, indefRaw, None), BigInt(21600), ReferenceBuild.Leios)
        .isLeft,
      "Leios accepted indefinite 10-field Dijkstra NtN header"
    )

    // No-build compatibility overloads preserve historical era defaults:
    // Release11_1 (`RecD`) for Babbage/Conway and Leios (12-field) for Dijkstra.
    val defaultConwayEnv = NtNHeader.codec
      .encode(NtNHeader(Era.Conway, detachedRaw, None))
      .fold(e => fail(e.message), identity)
    assert(
      Header.fromNtN(NtNHeader(Era.Conway, detachedRaw, None), BigInt(21600)).isRight,
      "no-build Header.fromNtN should default Conway to Release11_1"
    )
    assert(
      Header.fromEnvelope(defaultConwayEnv, BigInt(21600)).isRight,
      "no-build Header.fromEnvelope should default Conway to Release11_1"
    )
    assert(
      Header.fromNtN(leiosNtN, BigInt(21600)).isRight,
      "no-build Header.fromNtN should default Dijkstra to Leios"
    )
    assert(
      Header.fromNtN(NtNHeader(Era.Dijkstra, detachedRaw, None), BigInt(21600)).isLeft,
      "no-build Header.fromNtN should reject 10-field release Dijkstra header under Leios default"
    )
  }

  test("Header.vrfCert follows version 12 record rule and 64-byte OutputVRF by ReferenceBuild") {
    import java.nio.file.{Files, Path}
    import scala.jdk.CollectionConverters.*
    import xyz.kd5ujc.scarab.codec.{Bytes, Cbor, Value}
    import xyz.kd5ujc.scarab.ledger.{Block, DecoderVersion, Header}
    import xyz.kd5ujc.scarab.protocol.{Era, HfcHeader, NtNHeader, ReferenceBuild}

    val conwayHex = Files
      .readAllLines(Path.of("fixtures/preview/conway.hex"))
      .asScala
      .find(_.nonEmpty)
      .getOrElse(fail("missing conway fixture line"))
    val conwayBytes = Bytes.fromHex(conwayHex).fold(e => fail(e.message), identity)
    val basePraosRaw = Block
      .decodeShelley(conwayBytes)
      .fold(e => fail(e.message), _.header.raw)
    val outer = Cbor
      .decode(basePraosRaw)
      .toOption
      .flatMap(_.items)
      .map(_.toVector)
      .getOrElse(fail("missing outer list"))
    val bodyNodes = outer(0).items.getOrElse(fail("missing body items")).toVector
    val vrfItems = bodyNodes(5).items.getOrElse(fail("missing vrfCert items")).toVector
    val out64 = vrfItems(0).original
    val proof80 = vrfItems(1).original
    val shortOut =
      Cbor
        .encode(Value.ByteString(Bytes(Vector.fill(63)(0x11.toByte))))
        .fold(e => fail(e.message), identity)

    def headerWithVrf(vrfBytes: Bytes): Bytes =
      val bodyPayload =
        bodyNodes.take(5).map(_.original).foldLeft(Bytes.empty)(_ ++ _) ++
          vrfBytes ++
          bodyNodes.drop(6).map(_.original).foldLeft(Bytes.empty)(_ ++ _)
      val bodyHeader = Bytes.wrap(Array(0x8a.toByte)) ++ bodyPayload
      Bytes.wrap(Array(0x82.toByte)) ++ bodyHeader ++ outer(1).original

    val indefValidVrf =
      Bytes.wrap(Array(0x9f.toByte)) ++ out64 ++ proof80 ++ Bytes.wrap(Array(0xff.toByte))
    val defShortVrf = Bytes.wrap(Array(0x82.toByte)) ++ shortOut ++ proof80
    val indefHeaderRaw = headerWithVrf(indefValidVrf)
    val shortOutHeaderRaw = headerWithVrf(defShortVrf)

    // Pre-v12 (Babbage v7, Conway v9) across all builds: enforceSize (definite only), any OutputVRF length.
    List(Era.Babbage, Era.Conway).foreach { era =>
      List(ReferenceBuild.Release11_1, ReferenceBuild.Release11_2, ReferenceBuild.Leios).foreach {
        build =>
          assert(
            Header.fromNtN(NtNHeader(era, indefHeaderRaw, None), BigInt(21600), build).isLeft,
            s"$build accepted indefinite VRF cert in $era (< v12)"
          )
          assert(
            Header.fromNtN(NtNHeader(era, shortOutHeaderRaw, None), BigInt(21600), build).isRight,
            s"$build rejected short OutputVRF in definite VRF cert in $era (< v12)"
          )
      }
    }

    // Dijkstra v12: Release11_1 keeps f649f975 enforceSize (definite only, any length);
    // Release11_2 and Leios apply 29a7d656/9df9f98c DecCBOR >= 12 (indefinite ok, 64-byte OutputVRF).
    assert(
      Header
        .fromNtN(
          NtNHeader(Era.Dijkstra, indefHeaderRaw, None),
          BigInt(21600),
          ReferenceBuild.Release11_1
        )
        .isLeft,
      "Release11_1 accepted indefinite VRF cert in Dijkstra v12"
    )
    assert(
      Header
        .fromNtN(
          NtNHeader(Era.Dijkstra, shortOutHeaderRaw, None),
          BigInt(21600),
          ReferenceBuild.Release11_1
        )
        .isRight,
      "Release11_1 rejected short OutputVRF in definite VRF cert in Dijkstra v12"
    )
    assert(
      Header
        .fromNtN(
          NtNHeader(Era.Dijkstra, indefHeaderRaw, None),
          BigInt(21600),
          ReferenceBuild.Release11_2
        )
        .isRight,
      "Release11_2 rejected populated indefinite 64-byte VRF cert in Dijkstra v12"
    )
    assert(
      Header
        .fromNtN(
          NtNHeader(Era.Dijkstra, shortOutHeaderRaw, None),
          BigInt(21600),
          ReferenceBuild.Release11_2
        )
        .isLeft,
      "Release11_2 accepted short 63-byte OutputVRF in Dijkstra v12"
    )

    val v12 = DecoderVersion.of(Era.Dijkstra)
    assert(
      Header.fromRaw(Era.Conway, indefHeaderRaw, v12, ReferenceBuild.Leios).isRight,
      "Leios rejected populated indefinite 64-byte VRF cert at v12"
    )
    assert(
      Header.fromRaw(Era.Conway, shortOutHeaderRaw, v12, ReferenceBuild.Leios).isLeft,
      "Leios accepted short 63-byte OutputVRF at v12"
    )

    val leiosLine = Files
      .readAllLines(Path.of("fixtures/leios/testnet/headers-from-origin.tsv"))
      .asScala
      .find(l => !l.startsWith("#") && l.nonEmpty)
      .getOrElse(fail("missing leios fixture line"))
    val leiosEnvBytes = Bytes.fromHex(leiosLine.split('\t')(4)).fold(e => fail(e.message), identity)
    val leiosRaw = HfcHeader.decode(leiosEnvBytes) match
      case Right(d: HfcHeader.Dijkstra) => d.raw
      case other                        => fail(other.toString)
    val leiosOuter = Cbor
      .decode(leiosRaw)
      .toOption
      .flatMap(_.items)
      .map(_.toVector)
      .getOrElse(fail("missing leios outer list"))
    val leiosBodyNodes = leiosOuter(0).items.getOrElse(fail("missing leios body items")).toVector
    def leiosWithVrf(vrfBytes: Bytes): Bytes =
      val bodyPayload =
        leiosBodyNodes.take(5).map(_.original).foldLeft(Bytes.empty)(_ ++ _) ++
          vrfBytes ++
          leiosBodyNodes.drop(6).map(_.original).foldLeft(Bytes.empty)(_ ++ _)
      val bodyHeader = Bytes.wrap(Array(0x8c.toByte)) ++ bodyPayload
      Bytes.wrap(Array(0x82.toByte)) ++ bodyHeader ++ leiosOuter(1).original
    assert(
      Header
        .fromNtN(
          NtNHeader(Era.Dijkstra, leiosWithVrf(indefValidVrf), None),
          BigInt(21600),
          ReferenceBuild.Leios
        )
        .isRight,
      "Leios rejected populated indefinite 64-byte VRF cert in Leios Dijkstra NtN header"
    )
    assert(
      Header
        .fromNtN(
          NtNHeader(Era.Dijkstra, leiosWithVrf(defShortVrf), None),
          BigInt(21600),
          ReferenceBuild.Leios
        )
        .isLeft,
      "Leios accepted short 63-byte OutputVRF in Leios Dijkstra NtN header"
    )
  }

  test(
    "Release 11.1 explicit v12 detached records agree between Header.fromRaw and Block.decodeShelley"
  ) {
    import java.nio.file.{Files, Path}
    import scala.jdk.CollectionConverters.*
    import xyz.kd5ujc.scarab.codec.{Bytes, Cbor, Value}
    import xyz.kd5ujc.scarab.ledger.{Block, DecoderVersion, DetachedRecords, Header}
    import xyz.kd5ujc.scarab.protocol.{Era, ReferenceBuild}

    val conwayHex = Files
      .readAllLines(Path.of("fixtures/preview/conway.hex"))
      .asScala
      .find(_.nonEmpty)
      .getOrElse(fail("missing conway fixture line"))
    val conwayRaw = Bytes.fromHex(conwayHex).fold(e => fail(e.message), identity)
    val outerBlock = Cbor.decode(conwayRaw).fold(e => fail(e.message), identity).items.get.toVector
    val blockParts = outerBlock(1).items.get.toVector
    val headerNode = blockParts(0)
    val headerOuter = headerNode.items.get.toVector
    val bodyItems = headerOuter(0).items.get.map(_.original).foldLeft(Bytes.empty)(_ ++ _)
    val detachedHeader =
      Bytes.wrap(Array(0x9f.toByte, 0xff.toByte, 0x9f.toByte, 0xff.toByte)) ++
        bodyItems ++ headerOuter(1).original
    val detachedConwayBlock =
      conwayRaw.take(headerNode.offset) ++ detachedHeader ++ conwayRaw.drop(
        headerNode.offset + headerNode.original.size
      )
    val tagNode = outerBlock(0)
    val babbageTag = Cbor.encode(Value.UInt(6)).fold(e => fail(e.message), identity)
    val detachedBabbageBlock =
      detachedConwayBlock.take(tagNode.offset) ++ babbageTag ++ detachedConwayBlock.drop(
        tagNode.offset + tagNode.original.size
      )

    val v12 = DecoderVersion.of(Era.Dijkstra)
    val atV12: Era => DecoderVersion = _ => v12
    assert(
      DetachedRecords.Shapes
        .header(Era.Conway, DecoderVersion.of(Era.Conway), ReferenceBuild.Release11_1)
        != DetachedRecords.Shape.Item
    )

    List(
      (Era.Babbage, detachedBabbageBlock),
      (Era.Conway, detachedConwayBlock)
    ).foreach { case (era, detachedBlock) =>
      // Release 11.1 (`f649f975` Praos/BlockHeader.hs:203-229) keeps `RecD` unconditionally,
      // both at the era's natural version and at explicit v12.
      val natural = DecoderVersion.of(era)
      assert(
        Header.fromRaw(era, detachedHeader, natural, ReferenceBuild.Release11_1).isRight,
        s"Header.fromRaw rejected detached $era header at ${natural.value} under Release11_1"
      )
      assert(
        Block.decodeShelley(detachedBlock, _ => natural, ReferenceBuild.Release11_1).isRight,
        s"Block.decodeShelley rejected detached $era header at ${natural.value} under Release11_1"
      )
      assert(
        Header.fromRaw(era, detachedHeader, v12, ReferenceBuild.Release11_1).isRight,
        s"Header.fromRaw rejected detached $era header at v12 under Release11_1"
      )
      assert(
        Block.decodeShelley(detachedBlock, atV12, ReferenceBuild.Release11_1).isRight,
        s"Block.decodeShelley rejected detached $era header in block at v12 under Release11_1"
      )

      // Release 11.2 keeps `RecD` below version 12 (cardano-protocol 0.2.0.3, `526942ec`
      // Praos/BlockHeader.hs:207-248, 97ec473d): it reads the detached header at the era's version.
      assert(
        Header.fromRaw(era, detachedHeader, natural, ReferenceBuild.Release11_2).isRight,
        s"Header.fromRaw rejected detached $era header at ${natural.value} under Release11_2"
      )
      assert(
        Block.decodeShelley(detachedBlock, _ => natural, ReferenceBuild.Release11_2).isRight,
        s"Block.decodeShelley rejected detached $era header at ${natural.value} under Release11_2"
      )
      // Leios uses `decodeRecordNamed` (`Item`) at every version, rejecting a detached header there.
      assert(
        Header.fromRaw(era, detachedHeader, natural, ReferenceBuild.Leios).isLeft,
        s"Header.fromRaw accepted detached $era header at ${natural.value} under Leios"
      )
      assert(
        Block.decodeShelley(detachedBlock, _ => natural, ReferenceBuild.Leios).isLeft,
        s"Block.decodeShelley accepted detached $era header at ${natural.value} under Leios"
      )
      // From version 12 release 11.2 and Leios both use `decodeRecordNamed` and reject it.
      List(ReferenceBuild.Release11_2, ReferenceBuild.Leios).foreach { build =>
        assert(
          Header.fromRaw(era, detachedHeader, v12, build).isLeft,
          s"Header.fromRaw accepted detached $era header at v12 under $build"
        )
        assert(
          Block.decodeShelley(detachedBlock, atV12, build).isLeft,
          s"Block.decodeShelley accepted detached $era header in block at v12 under $build"
        )
      }
    }
  }
