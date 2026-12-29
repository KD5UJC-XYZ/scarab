// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node

import xyz.kd5ujc.scarab.codec.WordedError

/** The inbound side of TxSubmission2 a configuration asks for (`ncTxSubmissionLogic`, cardano-node
  * d9ee5c7a `Configuration/POM.hs:1127-1132`). The node runs the first logic whatever it asks for.
  */
enum TxSubmissionLogic:
  /** The default (`POM.hs:892` at d9ee5c7a); a window stated beside it has no effect. */
  case V1

  /** The second logic with the node's window, two `Word16`s as read, in no other way checked. */
  case V2(maxUnacknowledged: Int, maxToRequest: Int)

  /** `mkNodeTxDecisionPolicy`, which a node starts with or stops at (ouroboros-consensus ea09ca5b
    * `NodeKernel.hs:479`; ouroboros-network e1d9cb90
    * `cardano-diffusion/lib/Cardano/Network/NodeToNode.hs:474-484`), as far as a configuration can
    * fail it (`saneTxDecisionPolicy`, e1d9cb90 `TxSubmission/Inbound/V2/Policy.hs:335-381`): the
    * first logic takes a window of its own, and the reply to the largest batch fits its limit with
    * every window the first check admits.
    */
  def checked: Either[TxConfigurationError, Unit] = this match
    case V1 => Right(())
    case V2(window, request) =>
      import TxConfigurationError.*
      import TxSubmissionLogic.*
      for
        _ <- Either.cond(window >= 1, (), NumUnacknowledgedTxIdsTooSmall(window))
        _ <- Either.cond(
          RequestFraming + MaxTxIdSize * window <= IdleSizeLimit,
          (),
          NumUnacknowledgedTxIdsTooLarge(window)
        )
        _ <- Either.cond(request >= 1, (), MaxNumTxIdsToRequestTooSmall(request))
        _ <- Either.cond(
          MaxTxSize * request <= MaxSizeInBytes,
          (),
          MaxNumTxIdsToRequestTooLarge(request)
        )
      yield ()

object TxSubmissionLogic:
  /** `maxNumUnacknowledgedTxIds` and `maxNumTxIdsToRequest` of `defaultTxSubmissionConfigV2`
    * (ouroboros-network e1d9cb90 `TxSubmission/Inbound/V2/Policy.hs`).
    */
  val DefaultWindow: Int = 10

  // `msgRequestTxsFraming`, `max_TXID_SIZE`, `max_TX_SIZE` (`Policy.hs` at e1d9cb90), the `StIdle`
  // size limit (`smallByteLimit`, `Protocol/TxSubmission2/Codec.hs:58`) and a `Word32`'s greatest
  private val RequestFraming = 4L
  private val MaxTxIdSize = 44L
  private val MaxTxSize = 65540L
  private val IdleSizeLimit = 65535L
  private val MaxSizeInBytes = 0xffffffffL

/** Those of the reference's `TxConfigurationError` that a configuration can cause, in the words of
  * its `Show` (ouroboros-network e1d9cb90 `TxSubmission/Inbound/V2/Policy.hs`; the counts show
  * through `Quiet`, `Protocol/TxSubmission2/Type.hs:141-153`).
  */
enum TxConfigurationError extends WordedError:
  case NumUnacknowledgedTxIdsTooSmall(window: Int)
  case NumUnacknowledgedTxIdsTooLarge(window: Int)
  case MaxNumTxIdsToRequestTooSmall(request: Int)
  case MaxNumTxIdsToRequestTooLarge(request: Int)

  def message: String = this match
    case NumUnacknowledgedTxIdsTooSmall(n) =>
      s"NumUnacknowledgedTxIdsTooSmall (NumTxIdsToAck $n)"
    case NumUnacknowledgedTxIdsTooLarge(n) =>
      s"NumUnacknowledgedTxIdsTooLarge (NumTxIdsToAck $n)"
    case MaxNumTxIdsToRequestTooSmall(n) => s"MaxNumTxIdsToRequestTooSmall (NumTxIdsToReq $n)"
    case MaxNumTxIdsToRequestTooLarge(n) => s"MaxNumTxIdsToRequestTooLarge (NumTxIdsToReq $n)"
