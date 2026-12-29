// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node.forge

import java.nio.file.Path
import munit.FunSuite
import xyz.kd5ujc.scarab.ledger.EraDefaultReaders.*
import xyz.kd5ujc.scarab.ledger.{Block, EraBlocks, HeaderVrf}
import xyz.kd5ujc.scarab.protocol.Era

final class EraBlockBuilderSuite extends FunSuite:
  test(
    "the forger rebuilds each Shelley through Conway block of the Haskell era walk byte for byte"
  ) {
    val blocks = EraBlocks.lines(Path.of("fixtures", "eras", "blocks.hex")).map(EraBlocks.hex)
    val counts = blocks.flatMap { raw =>
      Block.decode(raw, EraBlocks.ByronEpochSlots).fold(e => fail(e.message), identity) match
        case b: Block.Shelley =>
          val h = b.header
          val body = BlockBuilder.body(b.transactions.map(BlockBuilder.piece))
          val (assembly, vrf) = (b.era, h.vrf) match
            case (
                  era @ (Era.Shelley | Era.Allegra | Era.Mary | Era.Alonzo),
                  HeaderVrf.TPraos(nonce, leader)
                ) =>
              (BlockBuilder.Assembly.InTPraos(era, body, nonce), leader)
            case (era @ (Era.Babbage | Era.Conway), HeaderVrf.Praos(leader)) =>
              (BlockBuilder.Assembly.InPraos(era, body), leader)
            case _ => fail(s"unexpected header for ${b.era} at block ${h.blockNo}")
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
          assertEquals(BigInt(assembly.size), h.bodySize)
          assertEquals(signed, h.signable)
          assertEquals(assembly.block(signed, h.kesSignature), raw)
          Some(b.era -> b.transactions.size)
        case _ => None
    }
    val byEra = counts.toVector.groupMap(_._1)(_._2)
    assertEquals(
      byEra.keySet,
      Set(Era.Shelley, Era.Allegra, Era.Mary, Era.Alonzo, Era.Babbage, Era.Conway)
    )
    byEra.foreach { (era, sizes) =>
      assert(sizes.contains(0), era.toString)
      if era != Era.Conway then assert(sizes.exists(_ > 0), era.toString)
    }
  }
