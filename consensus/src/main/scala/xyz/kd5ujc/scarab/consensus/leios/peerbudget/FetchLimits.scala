// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.consensus.leios.peerbudget

import xyz.kd5ujc.scarab.consensus.leios.{BytesSize, IsBigLedgerPeer}

/** The limits the decision holds its requests to (`LeiosFetchStaticEnv`, ouroboros-consensus
  * ea09ca5b `MiniProtocol/LeiosFetch/Decision.hs:760-785`). The two caps of a peer are hard: a
  * request is made only if it fits in what remains of its peer's.
  *
  * @param maxRequestedPerPeer
  *   the most bytes in flight from a peer that is not a big-ledger peer
  * @param maxRequestedPerBigLedgerPeer
  *   the most bytes in flight from a big-ledger peer, at most what the LeiosFetch ingress queue
  *   holds
  * @param maxRequest
  *   the most bytes of a request, unless one job is larger
  * @param maxJob
  *   the most bytes of a job, unless one transaction is larger
  * @param maxJobTxCount
  *   the most transactions of a job
  */
final case class FetchLimits(
    maxRequestedPerPeer: BytesSize,
    maxRequestedPerBigLedgerPeer: BytesSize,
    maxRequest: BytesSize,
    maxJob: BytesSize,
    maxJobTxCount: Int
) derives CanEqual:
  /** The most bytes in flight from such a peer (`cap`, `Decision.hs:878-880` at ea09ca5b). */
  def cap(isBig: IsBigLedgerPeer): BytesSize = isBig match
    case IsBigLedgerPeer.BigLedgerPeer    => maxRequestedPerBigLedgerPeer
    case IsBigLedgerPeer.NotBigLedgerPeer => maxRequestedPerPeer

object FetchLimits:
  /** `maxLeiosTxsRequestBytesSize` (ouroboros-consensus ea09ca5b
    * `MiniProtocol/LeiosFetch/Type.hs:218-219`).
    */
  val MaxTxsRequest: BytesSize = BytesSize.wrap(500L * 1000L)

  /** `maxLeiosFetchIngressBytes` (ouroboros-consensus ea09ca5b
    * `ouroboros-consensus-diffusion/src/ouroboros-consensus-diffusion/Ouroboros/Consensus/Network/LeiosFetch.hs:35-36`):
    * the payload the LeiosFetch ingress queue has room for.
    */
  val MaxIngress: BytesSize = BytesSize.wrap(5L * 12L * 1000L * 1000L)

  /** `defaultLeiosFetchStaticEnv maxLeiosFetchIngressBytes` (`Decision.hs:788-801` at ea09ca5b),
    * what the node runs with
    * (`ouroboros-consensus-diffusion/src/ouroboros-consensus-diffusion/Ouroboros/Consensus/NodeKernel.hs:565`
    * there).
    */
  val default: FetchLimits = FetchLimits(
    maxRequestedPerPeer = BytesSize.wrap(5L * 1000L * 1000L),
    maxRequestedPerBigLedgerPeer = MaxIngress,
    maxRequest = MaxTxsRequest,
    maxJob = BytesSize.wrap(64L * 1024L),
    maxJobTxCount = 20000
  )
