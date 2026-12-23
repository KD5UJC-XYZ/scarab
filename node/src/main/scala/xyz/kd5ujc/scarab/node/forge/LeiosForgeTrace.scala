// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node.forge

import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.ledger.NodeError
import xyz.kd5ujc.scarab.protocol.EbPoint

/** The Leios lines of the forger, the cases of `TraceLeiosKernel` the reference's forge loop and
  * `forgeShelleyBlock` trace (ouroboros-consensus 2416493b
  * `ouroboros-consensus/src/ouroboros-consensus/LeiosDemoTypes.hs:1621-1720`), with their `kind` s
  * (`:1980-2140`), the forge's `TraceForgeNoLeiosCert` of rc-2026w49, and the reasons rc-2026w51's
  * `prepareBlock` gives for a block that certifies nothing, or nothing more.
  */
enum LeiosForgeTrace:
  /** The node aggregated no certificate for the endorser block the block of `slot` and hash
    * `announcing` announced, whether it holds its closure or not (`TraceForgeNoLeiosCert`,
    * ouroboros-consensus a65b396b
    * `ouroboros-consensus-diffusion/src/ouroboros-consensus-diffusion/Ouroboros/Consensus/NodeKernel.hs:1081`;
    * its rendering, `tracing/Ouroboros/Consensus/Tracing/Consensus.hs:1628-1632, 1915-1916, 1948`).
    */
  case NoLeiosCert(slot: BigInt, announcing: Bytes)

  /** The node aggregated a certificate of the endorser block at `point` but does not hold its
    * closure, so the forged block certifies nothing (`TraceNoEndorserBlock`, ouroboros-consensus
    * ee9649b0
    * `ouroboros-consensus-diffusion/src/ouroboros-consensus-diffusion/Ouroboros/Consensus/Node/Tracers.hs:462-465`).
    */
  case NoEndorserBlock(point: EbPoint)

  /** The node holds the closure of the certified endorser block at `point`, but it does not apply,
    * so the forged block certifies nothing (`TraceEndorserBlockNotApplicable`,
    * `Node/Tracers.hs:466-469` at ee9649b0).
    */
  case EndorserBlockNotApplicable(point: EbPoint, cause: NodeError)

  /** Applying the closure of the endorser block at `point` ran into the slot, so the block
    * certifies it without transactions (`TraceEndorserBlockCutShort`, `Node/Tracers.hs:470-472` at
    * ee9649b0).
    */
  case EndorserBlockCutShort(point: EbPoint)

  /** The block forged in `atSlot` certifies the endorser block at `point`
    * (`TraceLeiosBlockCertified`, `NodeKernel/Forge.hs:379-383`, ouroboros-consensus 2416493b).
    */
  case BlockCertified(atSlot: BigInt, point: EbPoint)

  /** An endorser block forged in `slot` (`TraceLeiosBlockForged`, `Shelley/Ledger/Forge.hs:202-208`
    * of ouroboros-consensus-cardano at 2416493b): its transactions, its encoded size and its
    * closure's bytes; the mempool's rest the reference writes as zero (its `FIXME`) is written so
    * here.
    */
  case BlockForged(slot: BigInt, point: EbPoint, txs: Int, ebSize: Long, closureSize: Long)

  /** The ranking block `rbHash` announces the endorser block at `point`
    * (`TraceLeiosBlockAnnounced`, `Shelley/Ledger/Forge.hs:130-134`, ouroboros-consensus 2416493b).
    */
  case BlockAnnounced(rbHash: Bytes, point: EbPoint)

  /** The ranking block `rbHash`, forged in `atSlot`, both certifies an endorser block and announces
    * one (`TraceLeiosCertifiedAndAnnounced`, `Shelley/Ledger/Forge.hs:135-137`, ouroboros-consensus
    * 2416493b).
    */
  case CertifiedAndAnnounced(atSlot: BigInt, rbHash: Bytes)
