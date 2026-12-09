// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node.forge

import java.nio.file.Path
import munit.FunSuite
import xyz.kd5ujc.scarab.ledger.{Block, EraBlocks, HeaderVrf}
import xyz.kd5ujc.scarab.protocol.Era

final class BabbageBlockBuilderSuite extends FunSuite:
  test("the forger rebuilds each Babbage block of the Haskell era walk byte for byte") {
    val blocks = EraBlocks.lines(Path.of("fixtures", "eras", "blocks.hex")).map(EraBlocks.hex)
    val counts = blocks.flatMap { raw =>
      Block.decode(raw, EraBlocks.ByronEpochSlots).fold(e => fail(e.message), identity) match
        case b: Block.Shelley if b.era == Era.Babbage =>
          val h = b.header
          val body = BlockBuilder.body(b.transactions.map(BlockBuilder.piece))
          val assembly = BlockBuilder.Assembly.InPraos(Era.Babbage, body)
          val vrf = h.vrf match
            case HeaderVrf.Praos(result) => result
            case _                       => fail(s"Babbage block ${h.blockNo} has a TPraos VRF")
          val signed = assembly.headerBody(
            h.blockNo,
            h.slot,
            h.prevHash,
            h.issuerVkey,
            h.vrfVkey,
            vrf,
            h.opCert,
            h.protocolVersion
          )
          assertEquals(body.hash, h.bodyHash)
          assertEquals(BigInt(body.size), h.bodySize)
          assertEquals(signed, h.signable)
          assertEquals(assembly.block(signed, h.kesSignature), raw)
          Some(b.transactions.size)
        case _ => None
    }
    assert(counts.contains(0))
    assert(counts.exists(_ > 0))
  }
