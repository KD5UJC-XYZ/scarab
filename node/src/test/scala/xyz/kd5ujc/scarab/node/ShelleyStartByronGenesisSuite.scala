// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node

import xyz.kd5ujc.scarab.protocol.ReferenceBuild
import java.nio.file.{Files, Path}
import munit.FunSuite
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.ledger.{
  Block,
  ByronFieldError,
  ByronGenesisField,
  ByronSpan,
  ConfigError,
  ConfigProblem,
  Header
}
import xyz.kd5ujc.scarab.ledger.json.CanonicalJson

/** A chain that starts in Shelley (Preview, `TestShelleyHardForkAtEpoch: 0`) still has its Byron
  * genesis read whole, as `readGenesisData` reads it at the reference's start-up (#734): a Byron
  * genesis the reference refuses does not start the node, though no Byron block will be read.
  */
class ShelleyStartByronGenesisSuite extends FunSuite:
  private val dir = Path.of("fixtures/preview/genesis")

  /** The Preview files, the configured Byron hash left out unless `keepHash`. */
  private def setup(
      byron: String => String,
      keepHash: Boolean = false
  ): Either[ConfigError, NodeSetup] =
    NodeSetup.fromFiles(ReferenceBuild.Default) { name =>
      Option.when(Files.exists(dir.resolve(name))) {
        val bytes = Files.readAllBytes(dir.resolve(name))
        name match
          case "config.json" if !keepHash =>
            new String(bytes, "UTF-8")
              .replaceAll("\\s*\"ByronGenesisHash\":\\s*\"[0-9a-f]+\",", "")
              .getBytes("UTF-8")
          case "byron-genesis.json" => byron(new String(bytes, "UTF-8")).getBytes("UTF-8")
          case _                    => bytes
      }
    }

  test("the unedited Byron genesis of a chain that starts in Shelley is read") {
    val read = setup(identity).fold(e => fail(e.message), identity)
    assertEquals(read.config.firstShelleyEpoch, Some(BigInt(0)))
    assertEquals(read.byronParams.map(_.securityParam), Some(BigInt(432)))
  }

  test("a peer's Byron header has the slot the Byron genesis gives, on a chain without Byron") {
    val read = setup(identity).fold(e => fail(e.message), identity)
    val geometry = read.geometry
    // ten times k = 432, and 20 s
    assertEquals(geometry.byron, ByronSpan(0, 4320, 20000))
    val raw = Bytes
      .fromHex(Files.readAllLines(Path.of("fixtures/mainnet/byron-tx-blocks.hex")).get(1).trim)
      .fold(e => fail(e.toString), identity)
    Block.decode(raw, geometry.byron.epochSlots, ReferenceBuild.Default).map(_.header) match
      case Right(h: Header.Byron) =>
        // mainnet's block of epoch 20, slot 1, read as this chain's
        assertEquals((h.epoch, h.slotInEpoch), (BigInt(20), BigInt(1)))
        assertEquals(h.slot, BigInt(20 * 4320 + 1))
      case other => fail(s"not a Byron header: $other")
  }

  test("the lengths of an absent Byron move no slot, epoch or time of the chain") {
    val geometry = setup(identity).fold(e => fail(e.message), identity).geometry
    val bare = geometry.copy(byron = ByronSpan.Absent)
    val size = geometry.epochSize
    assertEquals((geometry.firstShelleyEpoch, geometry.firstShelleySlot), (BigInt(0), BigInt(0)))
    Vector[BigInt](0, 1, 4319, 4320, size - 1, size, size * 7 + 3).foreach { slot =>
      assertEquals(geometry.isByronSlot(slot), false)
      assertEquals(geometry.epochOf(slot), bare.epochOf(slot))
      assertEquals(geometry.slotOffsetMillis(slot), bare.slotOffsetMillis(slot))
    }
    Vector[BigInt](0, 1, 7).foreach { epoch =>
      assertEquals(geometry.firstSlot(epoch), bare.firstSlot(epoch))
      assertEquals(geometry.epochSlots(epoch), bare.epochSlots(epoch))
    }
  }

  private val edited = (text: String) =>
    assertEquals(text.split("\"startTime\": 1666656000", -1).length, 2)
    text.replace("\"startTime\": 1666656000", "\"startTime\": \"1666656000\"")

  private val refusal = Left(
    ConfigProblem.ByronGenesisValue(
      ByronGenesisField.StartTime,
      ByronFieldError.Kind(CanonicalJson.Kind.Number, CanonicalJson.Kind.String)
    )
  )

  test("a Byron genesis the reference refuses does not start a chain that begins in Shelley") {
    assertEquals(setup(edited).left.map(_.problem), refusal)
  }

  test("the schema is read before the configured hash is compared, as readGenesis does") {
    assertEquals(setup(edited, keepHash = true).left.map(_.problem), refusal)
  }
