// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.network

import xyz.kd5ujc.scarab.protocol.{Handshake, ReferenceBuild}
import xyz.kd5ujc.scarab.protocol.Mux as WireMux
import xyz.kd5ujc.scarab.crypto.pq.PqCrypto

/** How many bytes a peer may have sent on one mini-protocol that the protocol has not read yet (the
  * multiplexer's ingress queue limit). The multiplexer never waits for a slow reader: a peer that
  * goes past the limit has broken the protocol, and the connection ends with
  * [[NetworkError.IngressLimit]] (`Network.Mux.Ingress.demuxer`, `IngressQueueOverRun`).
  *
  * The limits are those of the reference, derived from what the protocol itself allows a well
  * behaved peer to have in flight (`Cardano.Network.NodeToNode`, `chainSyncProtocolLimits` and its
  * neighbours, ouroboros-network 1.2.0.0, the version cardano-node 11.1.3 pins, with network-mux
  * 0.11.0.0; the same functions are in 1.3.0.0). Derived queue budgets hold `x + x / 10`
  * (`addSafetyMargin`) of the worst case; handshake, discovery and local-interface budgets use
  * their explicit bounds below.
  *
  * The `11.2` build has the limits of cardano-node 11.2.4 (ouroboros-network f4bf3dd0, network-mux
  * 1.2.0.0, cardano-diffusion 1.4.1.0): each mini-protocol has one limit for what the local
  * initiator receives and one for what the local responder receives, each message is budgeted with
  * the SDU headers it takes (`framedSize`), and the multiplexer counts each SDU's header toward the
  * limit ([[Accounting.Framed]]). The `11.1` and Leios builds keep the limits above, the same for
  * both sides, whose count is of payload bytes only.
  */
object IngressLimits:
  /** The parameters the limits are derived from (`defaultMiniProtocolParameters`).
    * @param chainSyncPipeliningHighMark
    *   `chainSyncPipeliningHighMark`: the most ChainSync requests the client keeps pipelined.
    * @param blockFetchPipeliningMax
    *   `blockFetchPipeliningMax`: the most blocks in one BlockFetch request.
    * @param maxUnacknowledgedTxIds
    *   `maxUnacknowledgedTxIds` of `defaultTxDecisionPolicy`.
    * @param chainSyncHeaderBytes
    *   the largest roll-forward of ChainSync ([[ChainSyncHeaderBytes]]).
    * @param leiosNotifyReplyBytes
    *   the largest reply of LeiosNotify (`maxLeiosNotifyReplyBytes`).
    * @param leiosNotifyDepth
    *   `leiosNotifyPipelineDepth`: the most LeiosNotify requests the client leaves outstanding.
    * @param setting
    *   the network's post-quantum setting these parameters were sized for ([[sized]]).
    */
  final case class Parameters(
      chainSyncPipeliningHighMark: Int = 300,
      blockFetchPipeliningMax: Int = 100,
      maxUnacknowledgedTxIds: Int = 10,
      chainSyncHeaderBytes: Long = ChainSyncHeaderBytes,
      leiosNotifyReplyBytes: Int = xyz.kd5ujc.scarab.protocol.LeiosNotify.MaxReplyBytes,
      leiosNotifyDepth: Int = LeiosNotifyServer.PipelineDepth,
      setting: PqCrypto = PqCrypto.Disabled
  ):
    /** The parameters of a network with the post-quantum setting `setting`. Where it is on, a
      * header is over 20 KB and a reply of LeiosNotify that announces one as large, so the node's
      * clients leave fewer requests outstanding and the queues stay at a few megabytes:
      *   - ChainSync: the budget of Dingo's prototype, 3,604,480 bytes with the margin
      *     (`PostQuantumMaxPendingMessageBytes`, gouroboros 21e6ecb575
      *     `protocol/chainsync/chainsync.go:242, 249-252`), which is the same on every such
      *     network, whatever its `maxBlockHeaderSize`. That prototype counts it as 100 headers of
      *     32 KiB; a network may allow larger ones (a message is bounded at 65,535 bytes there too,
      *     `SmallMaxPendingMessageBytes`, `chainsync.go:270-275`), so this node's client leaves at
      *     most [[Parameters.PostQuantumPipelineLimit]] requests outstanding, the number of largest
      *     replies the budget holds;
      *   - LeiosNotify: a reply of up to one segment's payload, 65,535 bytes, which is that
      *     prototype's bound of a block announcement (`MaxBlockAnnouncementBytes`,
      *     `protocol/leiosnotify/messages.go:47-50`; there on every network, here only where the
      *     setting is on) and above any header (`maxBlockHeaderSize` is a `Word16`), and at most
      *     [[Parameters.PostQuantumNotifyDepth]] requests, the most that prototype lets a client
      *     pipeline (`MaxPipelineLimit`, `protocol/leiosnotify/leiosnotify.go:134`, its budget
      *     `PipelineLimit * MaxBlockAnnouncementBytes`, `:142-150`; Dingo's own client leaves one
      *     outstanding, dingo 615343434b `ouroboros/leiosnotify.go:1445-1448`): 7,208,850 bytes
      *     with the margin, where the reference's depth of 1000 would make it 72 MB.
      */
    def sized(setting: PqCrypto): Parameters = setting match
      case PqCrypto.Disabled => this
      case _: PqCrypto.Enabled =>
        copy(
          chainSyncPipeliningHighMark =
            chainSyncPipeliningHighMark.min(Parameters.PostQuantumPipelineLimit),
          chainSyncHeaderBytes = Parameters.PostQuantumHeaderBytes,
          leiosNotifyReplyBytes = Parameters.PostQuantumAnnouncementBytes,
          leiosNotifyDepth = leiosNotifyDepth.min(Parameters.PostQuantumNotifyDepth),
          setting = setting
        )

  object Parameters:
    val PostQuantumHeaderBytes: Long = 64L * 1024L
    val PostQuantumAnnouncementBytes: Int = 65535
    val PostQuantumPipelineLimit: Int = 50
    val PostQuantumNotifyDepth: Int = 100

    /** The parameters of a node whose ChainSync client keeps up to `requests` requests in flight:
      * the reference's high mark of 300, or more when the window asks for more.
      */
    def window(requests: Int): Parameters =
      Parameters(chainSyncPipeliningHighMark = requests.max(300))

  /** `addSafetyMargin`: ten percent more. */
  def withMargin(x: Long): Long = x + x / 10

  /** The largest message ChainSync carries is a roll-forward with a block header; 1400 bytes is the
    * reference's bound (`maxBlockHeaderSize` of the genesis).
    */
  val ChainSyncHeaderBytes = 1400L

  /** The largest block of BlockFetch's bound per block (88 KiB plus the envelope) and the byron
    * era's bound of ten blocks of two MiB, whichever is larger (`blockFetchProtocolLimits`).
    */
  val BlockFetchBlockBytes = 90112L
  val BlockFetchByronBytes = 10L * 2097154L

  /** `max_TX_SIZE` (`TxSubmission/Inbound/V2/Policy.hs`) and the 44 bytes a reply to one id adds.
    */
  val TxBytes = 65540L
  val TxIdReplyBytes = 44L

  /** KeepAlive: one small outstanding message. */
  val KeepAliveBytes = 1280L

  /** LeiosNotify and LeiosFetch (protocols 18 and 19) come from the Leios build, not from
    * ouroboros-network: `leiosNotifyProtocolLimits`, a reply to every request the client may leave
    * outstanding, `leiosNotifyPipelineDepth` of them, each of `maxLeiosNotifyReplyBytes`
    * (ouroboros-consensus a65b396b
    * `ouroboros-consensus-diffusion/src/ouroboros-consensus-diffusion/Ouroboros/Consensus/Network/NodeToNode/LeiosNotify.hs:267-277`),
    * and `leiosFetchProtocolLimits`, `maxLeiosFetchIngressBytes`, the bytes of five closures of 12
    * MB (`Network/NodeToNode/LeiosFetch.hs:181-184`, `Network/LeiosFetch.hs:39-40`), each with the
    * margin added.
    */
  def leiosNotifyBytes(parameters: Parameters): Long =
    parameters.leiosNotifyDepth.toLong * parameters.leiosNotifyReplyBytes

  val LeiosNotifyBytes: Long = leiosNotifyBytes(Parameters())
  val LeiosFetchBytes: Long = 5L * 12L * 1000L * 1000L

  /** How a mini-protocol's queued bytes are counted against its limit. */
  enum Accounting:
    /** The payloads only: network-mux 0.11.0.0 adds each SDU's payload to the queue's count
      * (`Network/Mux/Ingress.hs`, `demuxer`, ouroboros-network c45735a5).
      */
    case Payload

    /** The payloads and each SDU's 8-byte header: network-mux 1.2.0.0 adds `msHeaderLength` to the
      * count of every SDU (`Network/Mux/Ingress.hs:148`, ouroboros-network f4bf3dd0, from
      * f824fb8a).
      */
    case Framed

    /** The bytes one SDU adds to the count beside its payload. */
    def perSdu: Long = this match
      case Payload => 0L
      case Framed  => WireMux.HeaderBytes.toLong

  /** What the demuxer does with data for an initiator, which a node starts eagerly, while it is not
    * running: before it is started (its channel taken), or after its run ended.
    */
  enum IdleInitiator:
    /** Queued for its next run, up to its limit: network-mux 0.11.0.0 queues every SDU of a known
      * mini-protocol (`Network/Mux/Ingress.hs`, `demuxer`, ouroboros-network c45735a5).
      */
    case Queued

    /** Refused with [[NetworkError.UnexpectedIngress]], which ends the connection, and so are bytes
      * left unread when a run ends: network-mux 1.2.0.0 (`Network/Mux/Ingress.hs:138-143` and
      * `Network/Mux.hs:375-380`, ouroboros-network f4bf3dd0, from e7d41c0c). A run that does not
      * end, cancelled from outside, keeps its status (the killed status of 6e16532b is not yet
      * mirrored).
      */
    case Refused

  /** The ingress limits of one connection: the most bytes a mini-protocol may have queued, by its
    * number and the side that receives them ([[Mux.Role]]), how they are counted, and what an
    * initiator that is not running does with data.
    */
  final case class Ingress(
      limit: (Int, Mux.Role) => Long,
      accounting: Accounting,
      idleInitiator: IdleInitiator
  )

  object Ingress:
    /** The same limit for both sides, counted in payload bytes, everything queued. */
    def symmetric(limit: Int => Long): Ingress =
      Ingress((protocol, _) => limit(protocol), Accounting.Payload, IdleInitiator.Queued)

  /** The node-to-node limits of `build`. */
  def nodeToNode(build: ReferenceBuild, parameters: Parameters = Parameters()): Ingress =
    build match
      case ReferenceBuild.Release11_1 | ReferenceBuild.Leios =>
        Ingress.symmetric(release11_1(parameters))
      case ReferenceBuild.Release11_2 =>
        Ingress(directional(parameters), Accounting.Framed, IdleInitiator.Refused)

  /** `smallByteLimit` (`Ouroboros/Network/Protocol/Limits.hs:109`, ouroboros-network f4bf3dd0). */
  val SmallByteLimit = 0xffffL

  /** The largest SDU payload a node-to-node socket bearer sends (`framedSize`'s 12,288). */
  val SduPayloadBytes = 12288L

  /** `framedSize`: `payload` with the header of every SDU it takes when sent alone
    * (`cardano-diffusion/lib/Cardano/Network/NodeToNode.hs:350-352`, ouroboros-network f4bf3dd0).
    */
  def framedSize(payload: Long): Long =
    payload + divRoundUp(payload, SduPayloadBytes) * WireMux.HeaderBytes.toLong

  private def divRoundUp(n: Long, d: Long): Long = (n + d - 1) / d

  /** The limits of cardano-node 11.2.4 by mini-protocol and side (`chainSyncProtocolLimits` and its
    * neighbours, `cardano-diffusion/lib/Cardano/Network/NodeToNode.hs:338-516`, ouroboros-network
    * f4bf3dd0), by the local side that receives: the initiator's limit bounds what the peer's
    * responder sends it, the responder's what the peer's initiator sends it (in TxSubmission2 the
    * responder asks and the initiator answers).
    */
  def directional(parameters: Parameters = Parameters()): (Int, Mux.Role) => Long =
    (protocol, role) =>
      def bySide(initiator: => Long, responder: => Long): Long = role match
        case Mux.Role.Initiator => initiator
        case Mux.Role.Responder => responder
      protocol match
        case Protocols.Handshake => Handshake.MaxMessageBytes.toLong
        case Protocols.ChainSync =>
          // the server receives one whole MsgFindIntersect, which also covers 300 separately
          // framed MsgRequestNext
          val requests = withMargin(framedSize(SmallByteLimit))
          bySide(
            withMargin(
              parameters.chainSyncPipeliningHighMark.toLong * framedSize(
                parameters.chainSyncHeaderBytes
              )
            ),
            requests
          )
        case Protocols.BlockFetch =>
          // MsgStartBatch, MsgBlock and MsgBatchDone may each come in an SDU of its own
          def blockInBatch(size: Long) = framedSize(2) + framedSize(size) + framedSize(2)
          val rangeSize = 90L
          val rangeRequests =
            math.max(
              divRoundUp(SmallByteLimit, rangeSize),
              parameters.blockFetchPipeliningMax.toLong
            )
          bySide(
            withMargin(
              math.max(
                10L * blockInBatch(2097154L),
                parameters.blockFetchPipeliningMax.toLong * blockInBatch(BlockFetchBlockBytes)
              )
            ),
            withMargin(rangeRequests * framedSize(rangeSize))
          )
        case Protocols.TxSubmission2 =>
          // a body request, an acknowledgement and a replacement request per window entry
          val requests = List(4L + 44L, 5L, 5L)
          val window = math.max(
            divRoundUp(SmallByteLimit, requests.sum),
            parameters.maxUnacknowledgedTxIds.toLong
          )
          // the inbound side receives every id in a singleton reply of 48 bytes, and every body
          // of `max_TX_SIZE`
          val replies = withMargin(
            parameters.maxUnacknowledgedTxIds.toLong * (framedSize(48) + framedSize(TxBytes))
          )
          bySide(withMargin(window * requests.map(framedSize).sum), replies)
        case Protocols.KeepAlive => withMargin(framedSize(KeepAliveBytes))
        // four 1,440-byte TCP segments for a reply; one segment for a request
        case Protocols.PeerSharing => bySide(4L * 1440L, withMargin(1440L))
        case Protocols.LeiosNotify => withMargin(leiosNotifyBytes(parameters))
        case Protocols.LeiosFetch  => withMargin(LeiosFetchBytes)
        case Protocols.LocalChainSync | Protocols.LocalTxSubmission | Protocols.LocalStateQuery |
            Protocols.LocalTxMonitor =>
          NodeToClientBytes
        case _ => 4L * 1440L

  /** The limits of cardano-node 11.1.3, the same for both sides: byte budgets by mini-protocol
    * number, with a small fallback for protocols without a dedicated formula. This function does
    * not register protocols: [[Mux]] separately rejects SDUs for channels that the connection has
    * not opened.
    */
  def release11_1(parameters: Parameters = Parameters()): Int => Long = {
    case Protocols.Handshake => Handshake.MaxMessageBytes.toLong
    case Protocols.ChainSync =>
      withMargin(parameters.chainSyncPipeliningHighMark.toLong * parameters.chainSyncHeaderBytes)
    case Protocols.BlockFetch =>
      withMargin(
        math.max(
          BlockFetchByronBytes,
          parameters.blockFetchPipeliningMax.toLong * BlockFetchBlockBytes
        )
      )
    case Protocols.TxSubmission2 =>
      withMargin(parameters.maxUnacknowledgedTxIds.toLong * (TxIdReplyBytes + TxBytes))
    case Protocols.KeepAlive   => withMargin(KeepAliveBytes)
    case Protocols.LeiosNotify => withMargin(leiosNotifyBytes(parameters))
    case Protocols.LeiosFetch  => withMargin(LeiosFetchBytes)
    // the protocol numbers of node-to-client never share a connection with these (see below)
    case Protocols.LocalChainSync | Protocols.LocalTxSubmission | Protocols.LocalStateQuery |
        Protocols.LocalTxMonitor =>
      NodeToClientBytes
    // PeerSharing (10) is `4 * 1440`, one round trip of TCP segments.
    case _ => 4L * 1440L
  }

  /** Node-to-client: every queue is as large as the field can say (`maximumMiniProtocolLimits`,
    * `0xffffffff`). The peer is a local process, not a network peer. Counted in payload bytes under
    * every build.
    */
  val nodeToClient: Int => Long = _ => NodeToClientBytes

  /** The limits of a connection the node accepts. A duplex connection's initiator may run on it
    * ([[NodeToNode.attach]]), so under the `11.2` build they are those of an outbound connection
    * with the same parameters, the node's ChainSync window among them. Under `11.1` and Leios an
    * accepted connection keeps the default parameters, as it did before; where the network's
    * post-quantum setting is on, the default parameters as that setting sizes them
    * ([[Parameters.sized]]).
    */
  def accepted(build: ReferenceBuild, parameters: Parameters): Ingress = build match
    case ReferenceBuild.Release11_2 => nodeToNode(build, parameters)
    case ReferenceBuild.Release11_1 | ReferenceBuild.Leios =>
      parameters.setting match
        case PqCrypto.Disabled    => nodeToNode(build)
        case on: PqCrypto.Enabled => nodeToNode(build, Parameters().sized(on))

  val NodeToClientBytes = 0xffffffffL
