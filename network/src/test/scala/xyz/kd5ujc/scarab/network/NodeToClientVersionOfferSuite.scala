// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.network

import cats.effect.{IO, Outcome, Resource}
import cats.mtl.Handle
import xyz.kd5ujc.scarab.protocol.{Handshake, LocalTxSubmission, NtcVersionOffer, NtcVersionTable}
import xyz.kd5ujc.scarab.protocol.ChainSync.Role

/** The node-to-client server agrees the version its build's offer holds ([[NtcVersionOffer]]): the
  * Leios build with experimental protocols version 24, as the rc-2026w51 node does
  * (ouroboros-consensus ee9649b0
  * `ouroboros-consensus-cardano/src/ouroboros-consensus-cardano/Ouroboros/Consensus/Cardano/Node.hs:351-357`;
  * cardano-node 644be620 `cardano-node/src/Cardano/Node/Run.hs:592-602`), and 23 otherwise; the
  * 12.0 build version 24 without them (ouroboros-consensus ea09ca5b, the same file, 359-365).
  */
class NodeToClientVersionOfferSuite extends FailsOnUncaught:
  private val magic = 164L

  /** The version a client proposing `versions` of `suite` agrees with a server offering `offer`;
    * the client then ends its submission protocol, so the server ends by itself.
    */
  private def agreed(offer: NtcVersionOffer, suite: Handshake.Suite, versions: Vector[Int]) =
    Resource.eval(Bearer.inMemory[IO]()).use { (clientEnd, serverEnd) =>
      Handle
        .allow[NetworkError](
          NodeToClientServer
            .accept(
              serverEnd,
              magic,
              _ => IO.pure(LocalTxSubmissionServer.Response.Accepted),
              LocalTxSubmission.TxReader.whole,
              offer = offer
            )
            .map(Right(_))
        )
        .rescue(e => IO.pure(Left(e)))
        .start
        .flatMap { server =>
          Handle
            .allow[NetworkError] {
              Mux
                .resource(
                  clientEnd,
                  Set(0, 6),
                  Mux.Config.nodeToClient.copy(role = Mux.Role.Initiator)
                )
                .use { mux =>
                  for
                    hs <- mux.channel(0)
                    agreed <- HandshakeClient.run(
                      hs,
                      versions.map(v => v -> Handshake.Data(magic)),
                      suite = suite
                    )
                    tx <- mux.channel(6)
                    done <- LocalTxSubmission
                      .encode(
                        LocalTxSubmission.State.Idle,
                        Role.Client,
                        LocalTxSubmission.Message.Done
                      )
                      .fold(
                        error =>
                          Handle[IO, NetworkError].raise(
                            NetworkError.IllegalTransition(Protocols.LocalTxSubmission, error)
                          ),
                        IO.pure
                      )
                    _ <- tx.send(done)
                    _ <- tx.flush
                  yield agreed.version
                }
            }
            .rescue(e => IO.raiseError(NetworkError.InternalFailure(e)))
            .flatMap(version =>
              server.join.flatMap {
                case Outcome.Succeeded(ended) => ended.map(end => (version, end.isRight))
                case Outcome.Errored(error)   => IO.raiseError(error)
                case Outcome.Canceled()       => IO.pure((version, false))
              }
            )
        }
    }

  private val w51Client = (16 to 24).toVector

  test("the Leios build with experimental protocols agrees 24 with a w51 client") {
    agreed(
      NtcVersionOffer.of(NtcVersionTable.Leios, experimentalProtocols = true),
      Handshake.Suite.LeiosNodeToClient,
      w51Client
    ).assertEquals((24, true))
  }

  test("the Leios build without experimental protocols agrees 23") {
    agreed(
      NtcVersionOffer.of(NtcVersionTable.Leios, experimentalProtocols = false),
      Handshake.Suite.LeiosNodeToClient,
      w51Client
    ).assertEquals((23, true))
  }

  test("the 12.0 build agrees 24 with a w51 client, without experimental protocols") {
    agreed(
      NtcVersionOffer.of(NtcVersionTable.Node12, experimentalProtocols = false),
      Handshake.Suite.LeiosNodeToClient,
      w51Client
    ).assertEquals((24, true))
  }

  test("a release build agrees 23 with a client that knows 16 to 23") {
    agreed(NtcVersionOffer.Release, Handshake.Suite.NodeToClient, (16 to 23).toVector)
      .assertEquals((23, true))
  }
