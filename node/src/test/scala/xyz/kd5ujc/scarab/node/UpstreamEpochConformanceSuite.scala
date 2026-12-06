// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node

import xyz.kd5ujc.scarab.ledger.TestGeometry
import java.nio.file.{Files, Path}
import java.security.MessageDigest
import java.time.Instant
import io.circe.Json
import io.circe.parser.parse
import munit.FunSuite
import xyz.kd5ujc.scarab.codec.{Bytes, Cbor, Rational, Value}
import xyz.kd5ujc.scarab.ledger.{EpochGeometry, LedgerGlobals}
import xyz.kd5ujc.scarab.ledger.rules.{ConwayEpoch, Globals, NewEpoch, Sts}
import xyz.kd5ujc.scarab.ledger.state.*
import xyz.kd5ujc.scarab.models.runtime.{Codec, DecodeError, Node, Writer}
import xyz.kd5ujc.scarab.storage.haskell.state.HaskellStateCodecs

import HaskellStateCodecs.given

/** Actual typed EPOCH and NEWEPOCH inputs from the pinned constrained generators. */
class UpstreamEpochConformanceSuite extends FunSuite:
  private val base = Path.of("node/src/test/resources/upstream/conway-epochs/cases")
  private given ProtVer = ProtVer(Word64.fromUnsigned(9), Word64.zero)

  private val globals = Globals(
    LedgerGlobals(
      BigInt("45000000000000000"),
      BigInt(100),
      Rational(9, 10),
      network = Network.Testnet,
      systemStart = xyz.kd5ujc.scarab.ledger.SystemStart(java.time.Instant.EPOCH),
      updateQuorum = Word64.fromUnsigned(5L),
      alonzo = xyz.kd5ujc.scarab.ledger.TestLedger.alonzoUpgrade,
      kes = xyz.kd5ujc.scarab.ledger.KesParameters.Mainnet
    ),
    EpochGeometry(
      Instant.EPOCH,
      1000L,
      TestGeometry.slots(100L),
      TestGeometry.k(10),
      TestGeometry.f("0.9")
    )
  )

  private def decode[A](seed: Long, name: String, codec: Codec[A]): A =
    val path = base.resolve(s"$seed/$name.cbor")
    val node = Cbor
      .decode(Bytes.fromArray(Files.readAllBytes(path)))
      .fold(e => fail(s"$path: $e"), identity)
    codec.decode(node).fold(e => fail(s"$path: ${e.render}"), identity)

  test("original bytes and upstream comparison failures remain bound to the manifest") {
    val manifest = parse(Files.readString(base.getParent.resolve("manifest.json")))
      .fold(e => fail(e.message), identity)
      .hcursor
    val cases = manifest.get[Vector[Json]]("cases").fold(e => fail(e.message), identity)
    assertEquals(cases.size, 2)
    cases.foreach { row =>
      val cursor = row.hcursor
      val seed = cursor.get[Long]("seed").fold(e => fail(e.message), identity)
      val expectedExit = if seed == 497101L then 1 else 0
      assertEquals(cursor.get[Int]("upstreamPropertyExitCode").toOption, Some(expectedExit))
      val files = cursor.get[Map[String, Json]]("files").fold(e => fail(e.message), identity)
      assertEquals(
        files.keySet,
        Set(
          "context.cbor",
          "environment.cbor",
          "state.cbor",
          "signal.cbor",
          "implementation-state.cbor",
          "result.txt"
        )
      )
      files.foreach { (name, descriptor) =>
        val bytes = Files.readAllBytes(base.resolve(s"$seed/$name"))
        val sha = MessageDigest
          .getInstance("SHA-256")
          .digest(bytes)
          .map(b => f"${b & 0xff}%02x")
          .mkString
        assertEquals(descriptor.hcursor.get[String]("sha256").toOption, Some(sha))
        assertEquals(descriptor.hcursor.get[Int]("bytes").toOption, Some(bytes.length))
      }
      assertEquals(
        Files.readString(base.resolve(s"$seed/result.txt")),
        "implementation-accepted\nagda-accepted\n"
      )
    }
  }

  test("EPOCH retains an upstream comparison failure and matches the native full state") {
    val seed = 497101L
    val codec = HaskellStateCodecs.epochState[Conway]
    val before = decode(seed, "state", codec)
    val expected = decode(seed, "implementation-state", codec)
    val epoch = decode(seed, "signal", summon[Codec[EpochNo]])
    val gov = before.ls.utxo.gov
    val pending = gov.drepPulsing.ratify
    assert(pending.enacted.isEmpty)
    assert(pending.expired.isEmpty)
    assertEquals(gov.futurePParams, FuturePParams.PotentialPParamsUpdate(None))
    assertEquals(gov.curPParams.rho, Rational(8606909, 10000000))
    assertEquals(
      pending.enact.params.rho,
      Rational(BigInt("633925279839594401"), BigInt("1250000000000000000"))
    )
    assertNotEquals(pending.enact.params, gov.curPParams)
    assertEquals(expected.ls.utxo.gov.curPParams, gov.curPParams)
    val actual = Sts
      .apply(ConwayEpoch.sts)(globals, (), before, epoch)
      .fold(e => fail(s"native-accepted EPOCH refused: $e"), identity)
    assertEquals(Diff[EpochState[Conway]].diff(actual, expected), None)
  }

  test("original size-zero NEWEPOCH matches its complete native non-boundary result") {
    val seed = 498101L
    def original(name: String): Node =
      Cbor
        .decode(Bytes.fromArray(Files.readAllBytes(base.resolve(s"$seed/$name.cbor"))))
        .fold(e => fail(e.message), identity)
    val before = original("state")
    val expected = original("implementation-state")
    val fields = before.value match
      case Value.Arr(xs) if xs.size == 7 => xs
      case other => fail(s"expected complete seven-field NEWEPOCH state, got $other")
    val epochCodec = summon[Codec[EpochNo]]
    val current = epochCodec.decode(fields(0)).fold(e => fail(e.render), identity)
    val signal = decode(seed, "signal", epochCodec)
    val esCodec = HaskellStateCodecs.epochState[Conway]
    val es = esCodec.decode(fields(3)).fold(e => fail(e.render), identity)
    val predicted = NewEpoch
      .withinEpoch(current, signal, es)
      .getOrElse(fail("original signal must select the production non-boundary rule"))
    val out = new Writer
    out.arrayHead(fields.size)
    fields.zipWithIndex.foreach { (field, index) =>
      if index == 3 then esCodec.encode(predicted, out) else out.raw(field.original)
    }
    assertEquals(
      out.result,
      expected.original,
      "complete native state bytes, including original zero pool stake"
    )
    assertEquals(NewEpoch.withinEpoch(current, current, es), Some(predicted))
    val next = current.next.getOrElse(fail("fixture epoch must have a successor"))
    assertEquals(NewEpoch.withinEpoch(current, next, es), None, "boundary must use the full rule")
    val skipped = next.next.getOrElse(fail("fixture epoch must have a second successor"))
    assertEquals(NewEpoch.withinEpoch(current, skipped, es), Some(predicted))
  }

  test("strict full-state decoding retains the original NEWEPOCH nonzero-stake refusal") {
    val seed = 498101L
    val codec = summon[Codec[NewEpochState[Conway]]]
    val path = base.resolve(s"$seed/state.cbor")
    val node = Cbor
      .decode(Bytes.fromArray(Files.readAllBytes(path)))
      .fold(e => fail(e.message), identity)
    codec.decode(node) match
      case Left(
            DecodeError(
              DecodeError.Kind.Domain(VocabError.Zero(VocabError.Kind.NonZero)),
              path,
              _,
              _
            )
          ) =>
        assertEquals(path, List("layout", "pd", "totalActiveStake"))
      case other => fail(s"expected the original zero total-active-stake domain gap, got $other")
  }
