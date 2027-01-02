// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.storage.haskell.state

import cats.syntax.all.*
import java.nio.file.{Files, Path}
import munit.ScalaCheckSuite
import org.scalacheck.Gen
import org.scalacheck.Prop.forAll
import xyz.kd5ujc.scarab.codec.{Bytes, Cbor, Node, Value}
import xyz.kd5ujc.scarab.consensus.Praos2
import xyz.kd5ujc.scarab.ledger.Nonce
import xyz.kd5ujc.scarab.consensus.state.{StateGen as _, *}
import xyz.kd5ujc.scarab.ledger.state.*
import xyz.kd5ujc.scarab.models.runtime.{Codec, DecodeError, Writer}
import xyz.kd5ujc.scarab.protocol.{DijkstraNotYet, Era, StateLayout}
import xyz.kd5ujc.scarab.models.runtime.ConstraintViolation

import DecodeError.{Arity, Kind}

/** The `state` layout of the Leios build (#826 step b): the laws of each record it writes
  * differently from 11.1 on generated values, hand-derived bytes of its envelopes, the refusal of
  * each layout's values by the other's codec, and the `state` files captured from a Leios devnet
  * (`fixtures/leios/state-w49`): the last Conway state read and written byte for byte and refused
  * by the 11.1 layout, and the parts of the first Dijkstra state that are not Dijkstra's own.
  */
class LeiosLayoutSuite extends ScalaCheckSuite:
  private val conway = fixture("conway-197")
  private val dijkstra = fixture("dijkstra-207")

  private def fixture(name: String): Bytes =
    Bytes.wrap(Files.readAllBytes(Path.of(s"fixtures/leios/state-w49/$name/state")))

  private def hex(s: String): Bytes =
    Bytes.fromHex(s.filterNot(_.isWhitespace)).fold(e => fail(e.toString), identity)

  private def bytesOf(body: Writer => Unit): Bytes = StateGen.item(body)

  private def read[A](codec: Codec[A], bytes: Bytes): Either[DecodeError, A] =
    codec.decodeBytes(bytes, HaskellState.limits)

  private def readOk[A](codec: Codec[A], bytes: Bytes): A =
    read(codec, bytes).fold(e => fail(e.render), identity)

  private def failure[A](codec: Codec[A], bytes: Bytes): DecodeError =
    read(codec, bytes).fold(identity, a => fail(s"decoded $a"))

  /** The items of an array node. */
  private def items(n: Node): Vector[Node] = n.value match
    case Value.Arr(xs) => xs
    case other         => fail(s"not an array: $other")

  private def tree(bytes: Bytes): Node =
    Cbor.decode(bytes, HaskellState.limits).fold(e => fail(e.toString), identity)

  /** The two laws of a codec on its generator, and that what is generated is writable. */
  private def laws[A](name: String, gen: Gen[A], codec: Codec[A]): Unit =
    property(s"$name (Leios): decode after encode is the identity, and encode after decode too") {
      forAll(gen) { a =>
        assertEquals(codec.check(a), None, "a generated value is writable")
        val bytes = codec.encodeUnchecked(a)
        val back = readOk(codec, bytes)
        assertEquals(back, a)
        assertEquals(codec.encodeUnchecked(back), bytes)
      }
    }

  private given ProtVer = Versions.eraLow(ShelleyBasedEra.SConway)

  private val bound = Envelope.bound(StateLayout.Leios)

  // ---- the laws of each record of the Leios layout

  laws("BlsKeyState", LeiosGen.blsKeyState, LeiosStateCodecs.blsKeyState)
  laws("LeiosCommittee", LeiosGen.committee, LeiosStateCodecs.leiosCommittee)
  laws("StakePoolState", LeiosGen.stakePoolState, LeiosStateCodecs.stakePoolState)
  laws("StakePoolSnapShot", LeiosGen.stakePoolSnapShot, LeiosStateCodecs.stakePoolSnapShot)
  laws("SnapShots", LeiosGen.snapShots, LeiosStateCodecs.snapShots)
  laws("Bound", LeiosGen.leiosBound, bound)
  laws("PerasState", LeiosGen.perasState, LeiosStateCodecs.perasState)
  laws(
    "PolyPraosState (Praos2)",
    xyz.kd5ujc.scarab.consensus.state.StateGen.praos2State,
    LeiosStateCodecs.praos2State
  )

  private def era[E <: EraTag](name: String)(using ShelleyBasedEra[E]): Unit =
    laws(
      s"NewEpochState[$name]",
      LeiosGen.newEpochState[E],
      LeiosStateCodecs.newEpochState[E]
    )

  era[Shelley]("Shelley")
  era[Allegra]("Allegra")
  era[Mary]("Mary")
  era[Alonzo]("Alonzo")
  era[Babbage]("Babbage")
  era[Conway]("Conway")

  property("a state file (Leios) round-trips in every era before Dijkstra, and 11.1 refuses it") {
    forAll(LeiosGen.file) { file =>
      val bytes =
        HaskellLedgerFile
          .encode(file, StateLayout.Leios)
          .fold(e => fail(e.violation.render), identity)
      val back =
        HaskellLedgerFile.decode(bytes, StateLayout.Leios).fold(e => fail(e.render), identity)
      assert(back === file)
      assertEquals(HaskellLedgerFile.encode(back, StateLayout.Leios), Right(bytes))
      // a value of the Leios layout is not written in the 11.1 layout: there is no conversion
      assert(HaskellLedgerFile.encode(file, StateLayout.Node11_1) match {
        case Left(StateNotWritable(_)) => true
        case _                         => false
      })
    }
  }

  property("a value of the 11.1 layout is not written in the Leios layout, nor the converse") {
    forAll(StateGen.newEpochState[Conway], LeiosGen.newEpochState[Conway]) { (node11, leios) =>
      assert(LeiosStateCodecs.newEpochState[Conway].write(node11) match {
        case Left(ConstraintViolation(_, _, _, _)) => true
        case _                                     => false
      })
      assert(HaskellStateCodecs.newEpochState[Conway].write(leios) match {
        case Left(ConstraintViolation(_, _, _, _)) => true
        case _                                     => false
      })
    }
  }

  test("each layout part of another layout is refused, naming where it is") {
    val pool = StateGen.stakePoolState.sample.getOrElse(fail("no sample"))
    assertEquals(
      LeiosStateCodecs.stakePoolState.check(pool).map(_.path),
      Some(List("blsKey"))
    )
    val leiosPool = pool.copy(blsKey = PoolBlsKey.Leios(None))
    assertEquals(
      HaskellStateCodecs.stakePoolState.check(leiosPool).map(_.path),
      Some(List("blsKey"))
    )
    val b = Bound(3, 5, 1, Bound.Layout.Node11_1(None))
    assert(bound.check(b).isDefined)
    assert(Envelope.bound(StateLayout.Node11_1).check(LeiosGen.bound(b)).isDefined)
  }

  // ---- hand-derived bytes

  test("Bound (Leios): three items are round zero, four are always written (Summary.hs:573-601)") {
    // ouroboros-consensus 2416493b writes `encodeListLen 4` and reads three or four items
    val three = hex("83030501")
    val zero = readOk(bound, three)
    assertEquals(zero.layout, Bound.Layout.Leios(PerasRoundNo(Word64.zero)))
    assertEquals(bound.encodeUnchecked(zero), hex("8403050100"))
    val four = hex("8403050107")
    assertEquals(
      readOk(bound, four).layout,
      Bound.Layout.Leios(PerasRoundNo(Word64.fromUnsigned(7L)))
    )
    assertEquals(bound.encodeUnchecked(readOk(bound, four)), four)
    Vector("820305", "850305010700").foreach { refused =>
      assert(failure(bound, hex(refused)).kind.isInstanceOf[Kind.BadArity], refused)
    }
  }

  test("PerasState: the constant of this build, an error state, and a refused epoch context") {
    // `[[1, NoPerasEnabled, NoPerasEnabled], SNothing]` (Ledger/Peras.hs:76-101,
    // Peras/Context.hs:288-301, ouroboros-consensus 2416493b): every state of the captures ends in
    // it
    val constant = hex("828301808080")
    assertEquals(readOk(LeiosStateCodecs.perasState, constant), PerasState.default)
    assertEquals(LeiosStateCodecs.perasState.encodeUnchecked(PerasState.default), constant)
    // `[[0, reason], [round]]`: the resolver's error state, with the bytes of its reason
    val failed = hex("82 82 00 43 616263 81 05")
    val state = readOk(LeiosStateCodecs.perasState, failed)
    assertEquals(
      state,
      PerasState(
        PerasResolver.Failed(hex("616263")),
        Some(PerasRoundNo(Word64.fromUnsigned(5L)))
      )
    )
    assertEquals(LeiosStateCodecs.perasState.encodeUnchecked(state), failed)
    // a tag and length the resolver does not have
    assert(
      failure(LeiosStateCodecs.perasState, hex("82 82 01 80 80")).kind
        .isInstanceOf[Kind.LiteralMismatch]
    )
    // an epoch context `[start, end, [committee, params]]`, the committee `[era, committee]`:
    // Conway's committee is `Void`, refused as the reference refuses it; Dijkstra's, the WFALS
    // committee, is not read yet: Peras is off in the build and its states hold none
    def withCommittee(era: Int) =
      hex(s"82 83 01 81 83 00 01 82 82 0$era f6 f6 80 80")
    assertEquals(
      failure(LeiosStateCodecs.perasState, withCommittee(6)).kind,
      Kind.Unsupported("a Peras voting committee of Conway (Void)")
    )
    assertEquals(
      failure(LeiosStateCodecs.perasState, withCommittee(7)).kind,
      Kind.Domain(DijkstraNotYet.PerasEpochContext)
    )
    // in either slot of the resolver, the current and the previous epoch's context
    val previous = hex("82 83 01 80 81 83 00 01 82 82 07 f6 f6 80")
    val e = failure(LeiosStateCodecs.perasState, previous)
    assertEquals(e.kind, Kind.Domain(DijkstraNotYet.PerasEpochContext))
    assertEquals(e.path.take(2), List("resolver", "previous"))
  }

  test("a voting key is a valid point, and definite below version 12 (decodeFixedSized)") {
    val key = LeiosGen.keys.head
    val good = LeiosStateCodecs.blsKey.encodeUnchecked(key)
    assertEquals(readOk(LeiosStateCodecs.blsKey, good), key)
    // not an uncompressed point of the curve: refused as `rawDecodeFixedSized` refuses it
    // (cardano-base 3446787a `BLS12381/Internal.hs:470-478`)
    val zero = bytesOf { w =>
      w.arrayHead(2); w.bytes(Bytes.wrap(new Array[Byte](192))); w.bytes(key.proofOfPossession)
    }
    failure(LeiosStateCodecs.blsKey, zero).kind match
      case Kind.Domain(_: xyz.kd5ujc.scarab.ledger.LedgerDecodeError.LeiosCertificate) => ()
      case other => fail(s"not refused as a BLS point: $other")
    // a chunked byte string is read from version 12 on only (`decodeBytes`, Decoder.hs:355-363,
    // cardano-ledger f649f975)
    val chunked = bytesOf { w =>
      w.arrayHead(2)
      w.raw(Bytes.wrap(Array(0x5f.toByte)))
      w.bytes(key.key.take(40)); w.bytes(key.key.drop(40))
      w.raw(Bytes.wrap(Array(0xff.toByte)))
      w.bytes(key.proofOfPossession)
    }
    assert(failure(LeiosStateCodecs.blsKey, chunked).kind.isInstanceOf[Kind.TypeMismatch], "v9")
    val v12 = Versions.eraLow(ShelleyBasedEra.SDijkstra)
    assertEquals(read(LeiosStateCodecs.blsKey(using v12), chunked), Right(key))
  }

  test(
    "a registered BLS key is written as before the FN-DSA-512 key had its place, byte for byte"
  ) {
    val key = LeiosGen.keys.head.key
    val state = BlsKeyState.bls(key, EpochNo.fromUnsigned(7L))
    // `[key, epoch]`, the key a definite byte string of 192 bytes: the bytes every state written
    // before this change holds, which the state files of `fixtures/leios` read back byte for byte
    val written = bytesOf { w =>
      w.arrayHead(2); w.bytes(key); w.uint(BigInt(7))
    }
    assertEquals(hex("82 58 c0") ++ key ++ hex("07"), written)
    assertEquals(LeiosStateCodecs.blsKeyState.encodeUnchecked(state), written)
    assertEquals(readOk(LeiosStateCodecs.blsKeyState, written), state)
  }

  test("an FN-DSA-512 key is a byte string of its object, read back as the key it is") {
    val key = LeiosGen.fnDsaKeys.head
    val state = BlsKeyState(PoolVoteKey.FnDsa512(key), EpochNo.fromUnsigned(0L))
    val written = LeiosStateCodecs.blsKeyState.encodeUnchecked(state)
    // the object of 901 bytes, a definite byte string (`59 0385`), then the epoch
    assertEquals(key.bytes.size, 901)
    assertEquals(written, hex("82 59 0385") ++ key.bytes ++ hex("00"))
    assertEquals(readOk(LeiosStateCodecs.blsKeyState, written), state)
    // a chunked one, as a chunked BLS key, from version 12 only
    val chunked = bytesOf { w =>
      w.arrayHead(2)
      w.raw(Bytes.wrap(Array(0x5f.toByte)))
      w.bytes(key.bytes.take(400)); w.bytes(key.bytes.drop(400))
      w.raw(Bytes.wrap(Array(0xff.toByte)))
      w.uint(BigInt(0))
    }
    assert(failure(LeiosStateCodecs.blsKeyState, chunked).kind.isInstanceOf[Kind.TypeMismatch])
    val v12 = Versions.eraLow(ShelleyBasedEra.SDijkstra)
    assertEquals(read(LeiosStateCodecs.blsKeyState(using v12), chunked), Right(state))
  }

  test("bytes that are neither key are refused as a BLS key's were") {
    def keyOf(b: Bytes) = bytesOf { w =>
      w.arrayHead(2); w.bytes(b); w.uint(BigInt(1))
    }
    // of another size: the BLS reading's size refusal, as before
    val short = failure(LeiosStateCodecs.blsKeyState, keyOf(Bytes.wrap(new Array[Byte](100))))
    assertEquals(short.kind, Kind.BadSize("192", 100L))
    // an object of another kind or scheme: a signature object of Dingo's, an ML-DSA-44 key
    val notKeys = xyz.kd5ujc.scarab.crypto.bls.DingoFnDsaVoteVectors.registrations
      .map(_.proof)
      .take(1) ++ xyz.kd5ujc.scarab.crypto.bls.DingoFnDsaVoteVectors.keyCases
      .filter(_.name.startsWith("ML-DSA-44"))
      .map(_.publicKey)
    assertEquals(notKeys.size, 2)
    notKeys.foreach(b =>
      assert(
        failure(LeiosStateCodecs.blsKeyState, keyOf(b)).kind.isInstanceOf[Kind.BadSize],
        s"not refused: ${b.size} bytes"
      )
    )
    // 192 bytes are a BLS key whatever they hold, and refused if they are no point
    failure(LeiosStateCodecs.blsKeyState, keyOf(Bytes.wrap(new Array[Byte](192)))).kind match
      case Kind.Domain(_: xyz.kd5ujc.scarab.ledger.LedgerDecodeError.LeiosCertificate) => ()
      case other => fail(s"not refused as a BLS point: $other")
  }

  test("a pool holding an FN-DSA-512 key is written and read back, and holds no BLS key hash") {
    val fnDsa = PoolBlsKey.Leios(
      Some(BlsKeyState(PoolVoteKey.FnDsa512(LeiosGen.fnDsaKeys.head), EpochNo.fromUnsigned(0L)))
    )
    val pool = LeiosGen.stakePoolState.sample.getOrElse(fail("no sample")).copy(blsKey = fnDsa)
    val written = LeiosStateCodecs.stakePoolState.encodeUnchecked(pool)
    assertEquals(readOk(LeiosStateCodecs.stakePoolState, written), pool)
    val id = KeyHash
      .fromBytes[StakePool](Bytes.wrap(new Array[Byte](28)))
      .fold(e => fail(e.toString), identity)
    val ps = PState.populateBlsKeyHashes(
      PState(
        Sorted.empty,
        Sorted.map(List(id -> pool)),
        Sorted.empty,
        Sorted.empty,
        Sorted.emptySet
      )
    )
    assertEquals(ps.blsKeyHashes, Sorted.emptySet[BlsVerKeyHash])
  }

  private def indefiniteAt(n: Node, path: List[Int]): Bytes = bytesOf { w =>
    val xs = items(n)
    path match
      case Nil =>
        w.indefiniteArray()
        xs.foreach(x => w.raw(x.original))
        w.break()
      case index :: rest =>
        w.arrayHead(xs.size)
        xs.zipWithIndex.foreach { (x, i) =>
          w.raw(if i == index then indefiniteAt(x, rest) else x.original)
        }
  }

  // Consensus uses decodeListLen/enforceSize; ledger decodeRecordNamedT permits indefinite arrays.
  private def consensusPaths(versioned: Boolean) =
    val ledger = List(1, 0, 6, 1)
    val praos = List(1, 1, 1, 6, 1)
    val ledgerState = if versioned then ledger :+ 1 else ledger
    val praosState = if versioned then praos :+ 1 else praos
    Vector(
      "version" -> List.empty[Int],
      "extended state" -> List(1),
      "ledger telescope" -> List(1, 0),
      "past" -> List(1, 0, 0),
      "bound" -> List(1, 0, 0, 0),
      "current ledger" -> List(1, 0, 6),
      "Shelley ledger state" -> ledgerState,
      "ledger tip maybe" -> (ledgerState :+ 0),
      "Shelley tip" -> (ledgerState ++ List(0, 0)),
      "header state" -> List(1, 1),
      "header tip maybe" -> List(1, 1, 0),
      "header tip era" -> List(1, 1, 0, 0),
      "header tip" -> List(1, 1, 0, 0, 1),
      "header telescope" -> List(1, 1, 1),
      "current header" -> List(1, 1, 1, 6),
      "Praos state" -> praosState,
      "Praos last slot" -> (praosState :+ 0)
    ) ++ (if versioned then Vector("ledger version" -> ledger, "Praos version" -> praos)
          else Vector.empty)
  private val perasPaths = Vector(
    "Peras state" -> List(1, 2),
    "Peras resolver" -> List(1, 2, 0),
    "current Peras context" -> List(1, 2, 0, 1),
    "previous Peras context" -> List(1, 2, 0, 2),
    "Peras round" -> List(1, 2, 1)
  )
  (consensusPaths(versioned = false) ++ perasPaths).foreach { (label, path) =>
    test(s"Leios consensus $label requires a definite array") {
      val bytes = indefiniteAt(tree(conway), path)
      assert(
        failure(LeiosStateCodecs.haskellLedgerFile, bytes).kind.isInstanceOf[Kind.TypeMismatch],
        label
      )
    }
  }

  test("Leios ledger records retain the reference's indefinite-array acceptance") {
    val bytes = indefiniteAt(tree(conway), List(1, 0, 6, 1, 1))
    assert(read(LeiosStateCodecs.haskellLedgerFile, bytes).isRight, "NewEpochState")
  }

  private def stableFixture(name: String): Bytes =
    Bytes.wrap(Files.readAllBytes(Path.of(s"fixtures/haskell-state/$name/state")))

  private val stableConway = stableFixture("conway-4593")
  private val stableShelley = stableFixture("shelley-1000")

  consensusPaths(versioned = true).foreach { (label, path) =>
    test(s"11.1 consensus $label requires a definite array") {
      val bytes = indefiniteAt(tree(stableConway), path)
      assert(
        failure(HaskellStateCodecs.haskellLedgerFile, bytes).kind.isInstanceOf[Kind.TypeMismatch],
        label
      )
    }
  }

  Vector(
    "TPraos version" -> List(1, 1, 1, 1, 1),
    "TPraos state" -> List(1, 1, 1, 1, 1, 1),
    "TPraos last slot" -> List(1, 1, 1, 1, 1, 1, 0)
  ).foreach { (label, path) =>
    test(s"11.1 consensus $label requires a definite array") {
      val bytes = indefiniteAt(tree(stableShelley), path)
      assert(
        failure(HaskellStateCodecs.haskellLedgerFile, bytes).kind.isInstanceOf[Kind.TypeMismatch],
        label
      )
    }
  }

  Vector(
    ("Conway", stableConway, List(1, 0, 6, 1, 1, 1)),
    ("Shelley", stableShelley, List(1, 0, 1, 1, 1, 1))
  ).foreach { (era, fixture, path) =>
    test(s"11.1 $era ledger records retain the reference's indefinite-array acceptance") {
      val bytes = indefiniteAt(tree(fixture), path)
      assert(read(HaskellStateCodecs.haskellLedgerFile, bytes).isRight, "NewEpochState")
    }
  }

  // ---- the captured state files

  test("slot 197, the last Conway state, is read in the Leios layout and written byte for byte") {
    val file =
      HaskellLedgerFile.decode(conway, StateLayout.Leios).fold(e => fail(e.render), identity)
    assertEquals(file.era, Era.Conway)
    assertEquals(file.layout, ExtLedgerState.Layout.Leios(PerasState.default))
    file.ext.map(_.ledgerState.state) match
      case Some(EraLedgerState.InShelleyEra(_, s)) =>
        assert(s.layout.stateLayout == StateLayout.Leios)
        assertEquals(s.nes.layout, NewEpochState.Layout.Leios(SlotNo.fromUnsigned(197)))
        // the mark snapshot of a Conway state: epoch, committee size and key age zero, and the
        // set snapshot's committee empty (`State/SnapShots.hs:386-432`, cardano-ledger 9df9f98c)
        assertEquals(
          s.nes.es.snapshots.layout,
          SnapShots.Layout.Leios(EpochNo.fromUnsigned(0L), 0, 0, LeiosCommittee.empty)
        )
      case other => fail(s"not a Shelley-based state: $other")
    assertEquals(HaskellLedgerFile.encode(file, StateLayout.Leios), Right(conway))
  }

  test("W49 refuses the version-1 Leios snapshots at the outer version") {
    Vector("conway-195", "dijkstra-203", "testnet-2168639").foreach { name =>
      val bytes = Bytes.wrap(Files.readAllBytes(Path.of(s"fixtures/leios/state/$name/state")))
      val error = failure(LeiosStateCodecs.haskellLedgerFile, bytes)
      assertEquals(error.kind, Kind.LiteralMismatch("2", "1"), name)
      assertEquals(error.path, List("version"), name)
    }
  }

  test("slot 197 is refused by the 11.1 layout at its snapshot version") {
    val e = HaskellLedgerFile.decode(conway).fold(identity, f => fail(s"decoded $f"))
    assertEquals(e.kind, Kind.LiteralMismatch("1", "2"))
  }

  test("an extended state of two parts is read with the default Peras state, written with three") {
    // 2416493b `Ledger/Extended.hs:477-505`: two parts read `defaultPerasState`; the encoder
    // always writes three (`:427-442`), so the two-part slot 197 is written as the captured one
    val parts = items(items(tree(conway))(1))
    val two = bytesOf { w =>
      w.arrayHead(2); w.uint(2L); w.arrayHead(2); w.raw(parts(0).original); w.raw(parts(1).original)
    }
    val file = HaskellLedgerFile.decode(two, StateLayout.Leios).fold(e => fail(e.render), identity)
    assertEquals(file.layout, ExtLedgerState.Layout.Leios(PerasState.default))
    assertEquals(HaskellLedgerFile.encode(file, StateLayout.Leios), Right(conway))
    val four = bytesOf { w =>
      w.arrayHead(2); w.uint(2L); w.arrayHead(4); parts.foreach(p => w.raw(p.original)); w.nul()
    }
    assertEquals(
      HaskellLedgerFile.decode(four, StateLayout.Leios).map(_ => ()).leftMap(_.kind),
      Left(Kind.BadArity(Arity.Range(2, Some(3)), 4))
    )
  }

  /** Slot 207's chain-dependent state: the header state's chain-dependent telescope holds seven
    * past eras, then Dijkstra's current state (`[bound, state]`), at /1.1.1.7.1 of the file.
    */
  private def dijkstraChainDep: Node =
    items(items(items(items(items(tree(dijkstra))(1))(1))(1))(7))(1)

  test("slot 207's chain-dependent state, Praos2's, is read and written byte for byte") {
    val current = dijkstraChainDep
    // W49 PolyPraos writes the nine fields directly. These values come from the raw state.
    assertEquals(items(current).size, 9)
    val state = readOk(LeiosStateCodecs.praos2State, current.original)
    def nonce(h: String): Nonce = Nonce.Hash(hex(h))
    def issuer(h: String): KeyHash[BlockIssuer] =
      KeyHash.fromBytes[BlockIssuer](hex(h)).fold(e => fail(e.toString), identity)
    val p = state.praos
    assertEquals(p.lastSlot, WithOrigin.At(SlotNo.fromUnsigned(207)))
    assertEquals(
      p.ocertCounters.toVector,
      Vector(
        issuer("1f329d9dafe52116cb85a6870b5427e0c0de7ac98c5336abd06ec5c1"),
        issuer("a2ca34c7aa85e2c39931f57bcbb7a47efb8fdfde97dd638bea819ab5"),
        issuer("fa8c47965651f5a2287e73e63c13ae5e74c4ad61f034350589f275c5")
      ).map(_ -> Word64.zero)
    )
    assertEquals(
      p.evolvingNonce,
      nonce("8ec804d63601303166cc327cc3e0610597e779206fe40f62d289404782a8f5bd")
    )
    assertEquals(
      p.candidateNonce,
      nonce("8ec804d63601303166cc327cc3e0610597e779206fe40f62d289404782a8f5bd")
    )
    assertEquals(
      p.epochNonce,
      nonce("6252fa4e67a792cf1f26eece4028e3cff9e3fa4abc683c454076bb6ff8490f08")
    )
    assertEquals(
      p.previousEpochNonce,
      nonce("ca7ddaf0f8fd418cb59467568ceb1e6a7983a0d3e99a430d457410737ca3c4bc")
    )
    assertEquals(
      p.labNonce,
      nonce("fd8936aaba42c54cae49cff2ad775dac79a5263f97dfbce3866875d5ea3879d6")
    )
    assertEquals(
      p.lastEpochBlockNonce,
      nonce("9ccc912ac980f51e25babba7cfe3537a73813e18beb76056ddba267bfd65633c")
    )
    assertEquals(state.announcement, None)
    assertEquals(LeiosStateCodecs.praos2State.write(state), Right(current.original))
    // Dijkstra's state is Praos2's in the Leios layout
    val dep = LeiosStateCodecs.chainDepStateOf(Era.Dijkstra)
    assertEquals(readOk(dep, current.original), ChainDepState.Praos2(state))
    assertEquals(dep.write(ChainDepState.Praos2(state)), Right(current.original))
    // 11.1 has no Praos2: its Dijkstra state is Praos's, at version 0, and a Praos2 state is not
    // written
    assertEquals(
      read(HaskellStateCodecs.chainDepStateOf(Era.Dijkstra), current.original)
        .leftMap(_.kind)
        .map(_ => ()),
      Left(Kind.BadArity(Arity.Exactly(2), 9))
    )
    assert(HaskellStateCodecs.praos2State.write(state) match {
      case Left(ConstraintViolation(_, _, _, _)) => true
      case _                                     => false
    })
    assert(
      HaskellStateCodecs.chainDepStateOf(Era.Dijkstra).write(ChainDepState.Praos2(state)) match {
        case Left(ConstraintViolation(_, _, _, _)) => true
        case _                                     => false
      }
    )
  }

  test(
    "what a Praos2 state leaves certifiable is [0], [1], [2, [issuer, hash, size]] or [3], its size a Word32"
  ) {
    val issuer = Bytes.wrap(Array.fill[Byte](28)(7))
    val hash = Bytes.wrap(Array.fill[Byte](32)(9))
    val announced = Praos2.AnnouncedBy(
      KeyHash.fromBytes[BlockIssuer](issuer).fold(e => fail(e.toString), identity),
      xyz.kd5ujc.scarab.ledger
        .EbAnnouncement(xyz.kd5ujc.scarab.protocol.EbHash.fromBytes(hash), 0xffffffffL)
    )
    val base = readOk(LeiosStateCodecs.praos2State, dijkstraChainDep.original)
    def ninth(state: Praos2.State): Bytes =
      val written = LeiosStateCodecs.praos2State.write(state).fold(e => fail(e.render), identity)
      assertEquals(readOk(LeiosStateCodecs.praos2State, written), state)
      // `[last slot, counters, six nonces, certifiable]`, unversioned (PolyPraos.hs:385-427,
      // ouroboros-consensus e22007791db8)
      items(tree(written))(8).original
    val withAnnouncement = base.copy(certifiable = Praos2.Certifiable.Announced(announced))
    // encodeCertifiable (PolyPraos.hs:436-441, e22007791db8)
    assertEquals(
      ninth(withAnnouncement),
      hex(s"82 02 83 581c${issuer.hex} 5820${hash.hex} 1affffffff")
    )
    import xyz.kd5ujc.scarab.ledger.WhyNotCertifiable.*
    List(
      NothingAnnounced -> "81 00",
      AnnouncedInPreviousEra -> "81 01",
      AnnouncedInPreviousEpoch -> "81 03"
    )
      .foreach { (why, bytes) =>
        assertEquals(
          ninth(base.copy(certifiable = Praos2.Certifiable.NotCertifiable(why))),
          hex(bytes)
        )
      }
    // PolyPraos.hs:443-452 (ouroboros-consensus d6856cd1) selects on the full word and array length.
    val fields = items(dijkstraChainDep).take(8)
    for low <- 0 to 3 do
      val tag = (1L << 32) + low
      val malformed = bytesOf { w =>
        w.arrayHead(9)
        fields.foreach(field => w.raw(field.original))
        w.arrayHead(if low == 2 then 2 else 1)
        w.uint(tag)
        if low == 2 then w.raw(items(tree(ninth(withAnnouncement)))(1).original)
      }
      val error = failure(LeiosStateCodecs.praos2State, malformed)
      assert(error.kind match
        case Kind.OutOfRange(_, actual) => actual == BigInt(tag)
        case _                          => false)
    // a size past a Word32, or a hash of another size, is not written
    def announcing(a: xyz.kd5ujc.scarab.ledger.EbAnnouncement) =
      base.copy(certifiable = Praos2.Certifiable.Announced(announced.copy(announcement = a)))
    assertEquals(
      LeiosStateCodecs.praos2State
        .check(announcing(announced.announcement.copy(size = 0x100000000L)))
        .map(_.path),
      Some(List("certifiable", "announcement", "size"))
    )
    val shortHash = xyz.kd5ujc.scarab.protocol.EbHash.fromBytes(Bytes.wrap(Array.fill[Byte](31)(9)))
    assertEquals(
      LeiosStateCodecs.praos2State
        .check(announcing(announced.announcement.copy(hash = shortHash)))
        .map(_.path),
      Some(List("certifiable", "announcement", "hash"))
    )
  }

  /** A whole state file in Dijkstra, read in the Leios layout and written again byte for byte. */
  private def dijkstraFile(bytes: Bytes): HaskellLedgerFile =
    val file =
      HaskellLedgerFile.decode(bytes, StateLayout.Leios).fold(e => fail(e.render), identity)
    assertEquals(file.era, Era.Dijkstra)
    assertEquals(file.layout, ExtLedgerState.Layout.Leios(PerasState.default))
    file.ext match
      case Some(ext) =>
        assertEquals(ext.ledgerState.era, Era.Dijkstra)
        assertEquals(ext.headerState.chainDep.era, Era.Dijkstra)
        assert(ext.headerState.chainDep.current.state match
          case ChainDepState.Praos2(_) => true
          case _                       => false)
        ext.headerState.tip match
          case WithOrigin.At(AnnTip(_, _, TipInfo.ShelleyBasedTip(ShelleyBasedEra.SDijkstra, _))) =>
            ()
          case other => fail(s"not a Dijkstra tip: $other")
      case None => fail("not a Shelley-based state")
    assertEquals(HaskellLedgerFile.encode(file, StateLayout.Leios), Right(bytes))
    file

  test(
    "slot 207, the first Dijkstra state, is read in the Leios layout and written byte for byte"
  ) {
    val file = dijkstraFile(dijkstra)
    file.ext.map(_.headerState.tip) match
      case Some(WithOrigin.At(tip)) =>
        assertEquals(tip.slot, SlotNo.fromUnsigned(207))
        assertEquals(tip.blockNo, BlockNo.fromUnsigned(36))
      case other => fail(s"no tip: $other")
    val parts = items(items(tree(dijkstra))(1))
    assertEquals(parts.size, 3)
    // the Peras state: this build's constant
    assertEquals(readOk(LeiosStateCodecs.perasState, parts(2).original), PerasState.default)
    assertEquals(LeiosStateCodecs.perasState.encodeUnchecked(PerasState.default), parts(2).original)
    // the bounds of the seven past eras of the ledger telescope, and of the header state's
    // chain-dependent telescope: four items each, written as read
    val ledgerPasts = items(parts(0)).init
    val chainDepPasts = items(items(parts(1))(1)).init
    assertEquals((ledgerPasts.size, chainDepPasts.size), (7, 7))
    (ledgerPasts ++ chainDepPasts).flatMap(items).foreach { b =>
      assertEquals(items(b).size, 4)
      assertEquals(bound.encodeUnchecked(readOk(bound, b.original)), b.original)
    }
    // Dijkstra started at slot 200, epoch 1, the next Peras round still zero
    assertEquals(
      readOk(bound, items(ledgerPasts.last)(1).original),
      Bound(
        BigInt("20000000000000"),
        200,
        1,
        Bound.Layout.Leios(PerasRoundNo(Word64.zero))
      )
    )
  }

  test(
    "the public testnet's state at slot 505,431 is read in the Leios layout and written byte for byte"
  ) {
    val file = dijkstraFile(fixture("testnet-505431"))
    file.ext.map(_.headerState.tip) match
      case Some(WithOrigin.At(tip)) => assertEquals(tip.slot, SlotNo.fromUnsigned(505431))
      case other                    => fail(s"no tip: $other")
    // its Praos2 state holds an announcement, `[2, [issuer, hash, size]]`, and 132 issuers' counters
    file.header.chainDep.current.state match
      case ChainDepState.Praos2(state) =>
        assertEquals(state.praos.ocertCounters.size, 132)
        assertEquals(
          state.announcement.map(a =>
            (a.issuer.bytes, a.announcement.hash.bytes, a.announcement.size)
          ),
          Some(
            (
              hex("0dafcb86434b789db530e7c2dd48fa50eb87a82148b885b0ac373eb3"),
              hex("ab5ad71251d8867dcc63f94c3bf7fbe3d7c209fa88a2307f3ba837a06726611d"),
              45661L
            )
          )
        )
      case other => fail(s"not a Praos2 state: $other")
  }

  test("a Dijkstra state file is refused by the 11.1 layout, at its telescope and its tip") {
    // W49 snapshots use version 2. The 11.1 reader expects version 1.
    assertEquals(
      HaskellLedgerFile.decode(dijkstra).leftMap(_.kind).map(_ => ()),
      Left(Kind.LiteralMismatch("1", "2"))
    )
    // the ledger and header states alone, as the 11.1 layout frames them: its Dijkstra telescope
    // is refused
    val parts = items(items(tree(dijkstra))(1))
    val two = bytesOf { w =>
      w.arrayHead(2); w.uint(1L); w.arrayHead(2); w.raw(parts(0).original); w.raw(parts(1).original)
    }
    val e = HaskellLedgerFile.decode(two).fold(identity, f => fail(s"decoded $f"))
    assertEquals(e.kind, Kind.Domain(DijkstraNotYet.LedgerState))
    assertEquals(e.path, List("ledgerState"))
    // the header state's tip `[7, [slot, hash, block]]`, and its chain-dependent telescope
    val tip = items(items(parts(1))(0))(0).original
    assertEquals(
      read(HaskellStateCodecs.annTip, tip).leftMap(_.kind).map(_ => ()),
      Left(Kind.Domain(DijkstraNotYet.LedgerState))
    )
    assertEquals(
      read(
        Envelope.telescope(StateLayout.Node11_1, HaskellStateCodecs.chainDepStateOf),
        items(parts(1))(1).original
      )
        .leftMap(_.kind)
        .map(_ => ()),
      Left(Kind.Domain(DijkstraNotYet.LedgerState))
    )
    // and the Leios layout's state, read, is not written in the 11.1 layout: no conversion
    val file = dijkstraFile(dijkstra)
    assert(
      (HaskellLedgerFile
        .encode(file.copy(layout = ExtLedgerState.Layout.Node11_1), StateLayout.Node11_1)) match {
        case Left(StateNotWritable(ConstraintViolation(_, _, _, _))) => true
        case _                                                       => false
      }
    )
    val header = file.header
    assert(HaskellStateCodecs.headerState.write(header) match {
      case Left(ConstraintViolation(_, _, _, _)) => true
      case _                                     => false
    })
    header.tip match
      case WithOrigin.At(tip) => assert(HaskellStateCodecs.annTip.check(tip).isDefined)
      case WithOrigin.Origin  => fail("no tip")
  }
