// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node.forge

import java.nio.file.{Files, Path}
import munit.FunSuite
import xyz.kd5ujc.scarab.codec.{Bytes, Cbor, Value}
import xyz.kd5ujc.scarab.consensus.Praos2
import xyz.kd5ujc.scarab.consensus.state.{ChainDepState, PraosState, ProtocolState}
import xyz.kd5ujc.scarab.crypto.Blake2b
import xyz.kd5ujc.scarab.crypto.pq.{
  PqCrypto,
  PqKesScheme,
  PqOpCerts,
  VrfParamsSeed,
  PqPlutusBuiltins
}
import xyz.kd5ujc.scarab.ledger.{Header, LeiosBlock, LeiosExtension, LeiosHeader, Nonce}
import xyz.kd5ujc.scarab.ledger.state.{BlockIssuer, Hash32, KeyHash, Sorted, WithOrigin, Word64}
import xyz.kd5ujc.scarab.node.{DijkstraHeadersOf, LeiosWire, RecordedLeiosSetup}
import xyz.kd5ujc.scarab.protocol.Era

/** The Dijkstra headers this node's forger writes on a network of Dingo's post-quantum prototype
  * ([[Forger.issuance]], [[BlockBuilder.LeiosFields]], [[DijkstraHeadersOf]]), against the blocks
  * of the public devnet in `fixtures/pq/quantum-dingo` (provenance in `fixtures/pq/README.md`),
  * which Dingo forged outside its Leios run mode under operational certificate reuse.
  */
class PqForgedHeaderSuite extends FunSuite:
  private def get[E, A](e: Either[E, A]): A = e.fold(why => fail(why.toString), identity)

  private def stored(name: String): Bytes =
    Bytes.fromArray(Files.readAllBytes(Path.of("fixtures/pq/quantum-dingo", name)))
  private val names = List("block-0.cbor", "block-1.cbor", "block-642.cbor")
  private def block(name: String): LeiosBlock = get(LeiosBlock.decode(stored(name)))

  private def rebuilt(h: LeiosHeader, fields: BlockBuilder.LeiosFields): Bytes =
    BlockBuilder.Assembly.minimalDijkstra.headerBody(
      h.blockNo,
      h.slot,
      h.prevHash,
      h.issuerVkey,
      h.vrfVkey,
      h.vrf,
      h.opCert,
      (h.leios.versionInfo.highestSupportedMajor, h.leios.versionInfo.softwareTag),
      fields
    )

  test("the forger rebuilds a public block without transactions byte for byte, in ten fields") {
    val empty = names.map(n => n -> block(n)).filter(_._2.transactions.isEmpty)
    assert(empty.nonEmpty, "a fixture without transactions")
    empty.foreach { (name, b) =>
      val signed = rebuilt(b.header, BlockBuilder.LeiosFields.WithLeiosData)
      assertEquals(signed, b.header.signable, name)
      assertEquals(
        BlockBuilder.Assembly.minimalDijkstra.block(signed, b.header.kesSignature),
        stored(name),
        name
      )
    }
  }

  private def fieldsOf(headerBody: Bytes): Int =
    get(Cbor.decode(headerBody)).value match
      case Value.Arr(fields) => fields.size
      case other             => fail(s"a header body that is no list: $other")

  test("a header without Leios data has twelve fields unless the node runs no Leios wire") {
    val h = block(names.head).header
    val twelve = rebuilt(h, BlockBuilder.LeiosFields.Always)
    assertEquals(fieldsOf(twelve), 12)
    assertEquals(fieldsOf(rebuilt(h, BlockBuilder.LeiosFields.WithLeiosData)), 10)
    val read = get(LeiosHeader.decode(LeiosHeader.signed(twelve, h.kesSignature)))
    assertEquals(read.leios.extension, LeiosExtension.Present(false, None))
  }

  private val seed = VrfParamsSeed
    .fromBytes(Bytes(Vector.fill(32)(1.toByte)))
    .getOrElse(fail("the seed is not 32 bytes"))
  private def setting(certificates: PqOpCerts): PqCrypto =
    PqCrypto.Enabled(
      seed,
      PqKesScheme.HashedCompactSum6FnDsa512,
      certificates,
      PqPlutusBuiltins.Closed
    )

  test("the header's form follows the network's setting and the node's Leios wire") {
    import BlockBuilder.LeiosFields.{Always, WithLeiosData}
    import Forger.CounterRule.BeforeSigning
    assertEquals(
      DijkstraHeadersOf(PqCrypto.Disabled, LeiosWire.All),
      Forger.DijkstraHeaders.Reference
    )
    // a classical network's peers take twelve fields only, whatever this node's wire
    assertEquals(
      DijkstraHeadersOf(PqCrypto.Disabled, LeiosWire.Absent),
      Forger.DijkstraHeaders.Reference
    )
    assertEquals(
      DijkstraHeadersOf(setting(PqOpCerts.Reused), LeiosWire.Absent),
      Forger.DijkstraHeaders(PqOpCerts.Reused, WithLeiosData, BeforeSigning)
    )
    // a node that only answers the Leios protocols forges as one that runs neither
    assertEquals(
      DijkstraHeadersOf(setting(PqOpCerts.Reused), LeiosWire.Answer),
      DijkstraHeadersOf(setting(PqOpCerts.Reused), LeiosWire.Absent)
    )
    assertEquals(
      DijkstraHeadersOf(PqCrypto.Disabled, LeiosWire.Answer),
      Forger.DijkstraHeaders.Reference
    )
    assertEquals(
      DijkstraHeadersOf(setting(PqOpCerts.Reused), LeiosWire.All),
      Forger.DijkstraHeaders(PqOpCerts.Reused, Always, BeforeSigning)
    )
    assertEquals(
      DijkstraHeadersOf(setting(PqOpCerts.InEveryHeader), LeiosWire.Absent),
      Forger.DijkstraHeaders(PqOpCerts.InEveryHeader, WithLeiosData, BeforeSigning)
    )
  }

  private val praos = PraosState(
    WithOrigin.Origin,
    Sorted.empty,
    Nonce.Neutral,
    Nonce.Neutral,
    Nonce.Neutral,
    Nonce.Neutral,
    Nonce.Neutral,
    Nonce.Neutral
  )
  private lazy val extras = ProtocolState
    .initial(
      Era.Conway,
      get(
        RecordedLeiosSetup.fromConfigFile(Path.of("fixtures/leios/testnet/config/config.json"))
      ).identity.shelleyGenesis
    )
    .extras
  private def protocol(state: Praos2.State): ProtocolState =
    ProtocolState(ChainDepState.Praos2(state), extras)
  private val origin = Praos2.State(praos, None)

  private val coldVkey = Bytes(Vector.fill(901)(3.toByte))
  private val sigma = Bytes(Vector.fill(670)(4.toByte))
  private val pool = Blake2b.hash224.hash(coldVkey)
  private val signed = Header.OpCert(Bytes(Vector.fill(32)(5.toByte)), 1, 7, sigma)
  private val dijkstra = BlockBuilder.Assembly.minimalDijkstra
  private val reusing = Forger.DijkstraHeaders(
    PqOpCerts.Reused,
    BlockBuilder.LeiosFields.Always,
    Forger.CounterRule.BeforeSigning
  )

  /** The state after a block of the pool that carried `cert` in the reuse form. */
  private def after(state: Praos2.State, cert: Header.OpCert): Praos2.State =
    val issuer = get(KeyHash.fromBytes[BlockIssuer](pool))
    state.copy(
      praos = state.praos.copy(ocertCounters =
        state.praos.ocertCounters.updated(issuer, Word64.fromUnsigned(cert.sequence.toLong))
      ),
      lastOpCerts = state.lastOpCerts.updated(
        issuer,
        Praos2.LastOpCert(
          get(Hash32.fromBytes(cert.hotVkey)),
          Word64.fromUnsigned(cert.kesPeriod.toLong)
        )
      )
    )

  test(
    "under reuse the forger introduces its certificate, then reuses it while the chain shows it"
  ) {
    val introduced =
      signed.copy(auth = Header.OpCert.Auth.Introduced(coldVkey, sigma))
    val reused = signed.copy(auth = Header.OpCert.Auth.Reused)
    assertEquals(
      Forger.issuance(reusing, protocol(origin), dijkstra, coldVkey, signed),
      Right((pool, introduced))
    )
    val shown = after(origin, introduced)
    assertEquals(
      Forger.issuance(reusing, protocol(shown), dijkstra, coldVkey, signed),
      Right((pool, reused))
    )
    // the next certificate of the pool, or the same on a fork that never saw the first, is
    // introduced again
    val next = signed.copy(sequence = 2, kesPeriod = 9)
    assertEquals(
      Forger.issuance(reusing, protocol(shown), dijkstra, coldVkey, next),
      Right((pool, next.copy(auth = Header.OpCert.Auth.Introduced(coldVkey, sigma))))
    )
    // what the forger writes is what validation asks of the header
    assertEquals(Praos2.reuseAfter(shown, pool, reused), Right(Praos2.Reuse.Shown))
    assertEquals(Praos2.reuseAfter(origin, pool, reused), Right(Praos2.Reuse.NotShown))
  }

  test("a counter that does not follow the parent's declines the slot before anything is built") {
    import xyz.kd5ujc.scarab.ledger.{ForgeError, Praos2Error}
    def word(n: Long) = Word64.fromUnsigned(n)
    // the chain shows counter 1; a rollback below its block leaves the pool without one
    val shown = after(origin, signed.copy(auth = Header.OpCert.Auth.Reused))
    def at(state: Praos2.State, sequence: Int) =
      Forger.issuance(
        reusing,
        protocol(state),
        dijkstra,
        coldVkey,
        signed.copy(sequence = sequence)
      )
    assertEquals(
      at(origin, 2),
      Left(ForgeError.CertificateCounter(Praos2Error.CounterOverIncremented(word(0), word(2))))
    )
    assertEquals(
      at(shown, 0),
      Left(ForgeError.CertificateCounter(Praos2Error.CounterTooSmall(word(1), word(0))))
    )
    assertEquals(
      at(shown, 3),
      Left(ForgeError.CertificateCounter(Praos2Error.CounterOverIncremented(word(1), word(3))))
    )
    assert(
      at(origin, 0).isRight && at(origin, 1).isRight && at(shown, 1).isRight && at(shown, 2).isRight
    )
    // the reference's forge loop asks nothing of the counter before it signs
    val atAdoption = reusing.copy(counter = Forger.CounterRule.AtAdoption)
    assert(
      Forger
        .issuance(atAdoption, protocol(origin), dijkstra, coldVkey, signed.copy(sequence = 2))
        .isRight
    )
  }

  test("without reuse, and before Dijkstra, the header holds the cold key and the certificate") {
    val every =
      Forger.DijkstraHeaders(
        PqOpCerts.InEveryHeader,
        BlockBuilder.LeiosFields.WithLeiosData,
        Forger.CounterRule.AtAdoption
      )
    assertEquals(
      Forger.issuance(every, protocol(origin), dijkstra, coldVkey, signed),
      Right((coldVkey, signed))
    )
    val conway = BlockBuilder.Assembly.InPraos(Era.Conway, BlockBuilder.body(Vector.empty))
    assertEquals(
      Forger.issuance(reusing, protocol(origin), conway, coldVkey, signed),
      Right((coldVkey, signed))
    )
  }
