// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.network

import cats.effect.IO
import cats.syntax.all.*
import fs2.Chunk
import xyz.kd5ujc.scarab.protocol.{Handshake, Mux as WireMux}

import Peers.typed

/** [[LeiosChainProbe]] 's connection: its chain mini-protocols at any version, and LeiosNotify and
  * LeiosFetch only from 16, as rc-2026w51 has them (`versionHasLeios`, ouroboros-consensus ee9649b0
  * `ouroboros-consensus-diffusion/src/ouroboros-consensus-diffusion/Ouroboros/Consensus/Network/NodeToNode.hs:1693-1714`).
  */
class LeiosChainProbeSuite extends FailsOnUncaught:
  private val suite = Handshake.Suite.LeiosNodeToNode
  private val chain = Vector(Protocols.ChainSync, Protocols.BlockFetch, Protocols.KeepAlive)
  private val leios = Vector(Protocols.LeiosNotify, Protocols.LeiosFetch)

  /** Whether each of `protocols` has a client on the probe's connection, agreed at `version`. */
  private def clients(version: Int, protocols: Vector[Int]) =
    val offers = Vector(version -> Handshake.Data(42L, initiatorOnly = true))
    val accepted = Handshake
      .clientStart(suite, offers)
      .flatMap((_, proposal) => Handshake.responder(suite, offers, proposal))
      .flatMap((answer, _) => Handshake.encode(suite, answer))
      .fold(e => fail(e.message), identity)
    val sdu = WireMux
      .encode(WireMux.Sdu(0, Protocols.Handshake, WireMux.Direction.Responder, accepted))
      .fold(e => fail(e.message), b => Chunk.array(b.toArray))
    typed {
      Bearer.inMemory[IO]().flatMap { (ours, raw) =>
        raw.write(sdu) *>
          LeiosChainProbe
            .connect(ours, 42L, version)
            .use(connection =>
              protocols.traverse(protocol =>
                typed(connection.mux.channel(protocol, Mux.Role.Initiator)).map(_.isRight)
              )
            )
      }
    }

  test("at version 16 the probe has the clients of the chain and of LeiosNotify and LeiosFetch") {
    clients(16, chain ++ leios).map(open =>
      assertEquals(open, Right(Vector.fill(chain.size + leios.size)(true)))
    )
  }

  test("at version 15 the probe has the clients of the chain but neither Leios mini-protocol") {
    clients(15, chain ++ leios).map(open =>
      assertEquals(open, Right(Vector.fill(chain.size)(true) ++ Vector.fill(leios.size)(false)))
    )
  }
