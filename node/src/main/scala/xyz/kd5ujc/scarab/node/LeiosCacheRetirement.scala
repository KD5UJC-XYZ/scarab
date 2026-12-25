// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node

import cats.FlatMap
import cats.mtl.Raise
import cats.syntax.all.*
import xyz.kd5ujc.scarab.protocol.{EbPoint, ReferenceBuild}
import xyz.kd5ujc.scarab.protocol.LeiosWord.Word64
import xyz.kd5ujc.scarab.storage.{LeiosStore, LeiosStoreError}

/** `store`, whose every promotion first has `cache` forget the points older than the slot it
  * promotes to (`withCacheRetirement`, `Storage/LeiosDB/Cache.hs:9-21` at ouroboros-consensus
  * ee9649b0). The cache then never names a point the promotion retires as the place to copy a
  * transaction from, nor takes one back: a receipt that comes late records nothing at such a point,
  * where it could replace the newer place of a transaction two endorser blocks share. What was
  * evicted stays so if the promotion fails or is canceled. The cache's update is over before the
  * store is called, and it deletes nothing the store holds.
  *
  * The chain database is given this store and not the one it wraps, as it alone promotes. The fetch
  * state's pruning evicts too, as the ledger's immutable tip moves ([[leiosfetch.FetchKernel]]).
  */
final class LeiosCacheRetirement[F[_]: FlatMap](cache: LeiosTxCache[F], store: LeiosStore[F])
    extends LeiosStore[F]:
  // Named, not `*`: the forwarders of a wildcard export were emitted in an order that changed from
  // one compilation to the next, so the release build was not reproducible. A member the store
  // gains and this list lacks leaves the class abstract, which does not compile.
  export store.{
    submit,
    trySubmit,
    flush,
    writerFailure,
    lookupEbBody,
    lookupEbClosure,
    batchRetrieveTxs,
    foldTxBatches,
    scanEbPoints,
    scanCompleteEbClosuresNotOlderThanSlot,
    garbageCollect,
    truncateImmutable,
    isImmutable,
    chainMark,
    markChain
  }

  def promoteToImmutable(slot: Word64, points: Vector[EbPoint])(using
      Raise[F, LeiosStoreError]
  ): F[Unit] =
    cache.evictOlderThan(slot) *> store.promoteToImmutable(slot, points)

object LeiosCacheRetirement:
  /** The store the chain database of a node of `build` promotes with: `store` under the retirement,
    * or `store` itself where the build has none. cardano-node 12.0.0 has none (its
    * `Storage/LeiosDB` has no `Cache.hs` at ouroboros-consensus ea09ca5b): there only the pruning
    * of the fetch state evicts (`MiniProtocol/LeiosFetch/Kernel.hs:658`), and a place it no longer
    * holds only costs a fetch (`Leios/TxCache/API.hs:105-107`).
    */
  def under[F[_]: FlatMap](build: ReferenceBuild)(
      cache: LeiosTxCache[F],
      store: LeiosStore[F]
  ): LeiosStore[F] = build match
    case ReferenceBuild.Release11_1 | ReferenceBuild.Release11_2 | ReferenceBuild.Leios =>
      LeiosCacheRetirement(cache, store)
    case ReferenceBuild.Release12_0 => store
