// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger

import xyz.kd5ujc.scarab.crypto.pq.PqCrypto
import xyz.kd5ujc.scarab.plutus.PlutusBackend
import xyz.kd5ujc.scarab.protocol.ReferenceBuild
import xyz.kd5ujc.scarab.uplc.PlutusRelease

/** The plutus release each reference build links, read from the build's own binary: the
  * `plutus-ledger-api-<version>` and `plutus-core-<version>` units it is linked with, which the
  * build's cabal plan resolves from CHaP at its index-state (there is no source-repository-package
  * for plutus in any of them). The node evaluates every script with the release of the build it
  * mirrors ([[backend]]), as the build itself does.
  */
object PlutusReleases:

  /** The release `build` links:
    *
    *   - 11.1: cardano-node 11.1.3 links plutus 1.70.0.0, whose verdicts below protocol 12 are
    *     1.71.0.0's ([[PlutusRelease.Plutus1_71]]);
    *   - 11.2: cardano-node 11.2.1 links plutus 1.71.0.0 (ADR 0027, amendment of 2026-11-15);
    *   - Leios: the re-cut rc-2026w49 (cardano-node 78843ec2, CHaP index-state
    *     2026-12-01T19:19:30Z, cardano-ledger fa5547e6 asking for `plutus-ledger-api >=1.73`) links
    *     plutus 1.73.0.0, CHaP's revision `88917934`. Its first cut (cardano-node 2570ee81) linked
    *     1.72.0.0 and the builds up to rc-2026w48 1.71.0.0; the build value follows the release it
    *     is pinned at (#1573).
    */
  def of(build: ReferenceBuild): PlutusRelease = build match
    case ReferenceBuild.Release11_1 => PlutusRelease.Plutus1_71
    case ReferenceBuild.Release11_2 => PlutusRelease.Plutus1_71
    case ReferenceBuild.Leios       => PlutusRelease.Plutus1_73

  /** The node's backend for `build`, a network whose post-quantum setting is `network` and a
    * maximum heap of `maxHeap` bytes ([[PlutusBackend.forHeap]]): the Plutus builtins are the
    * reference's, and on a network of Dingo's post-quantum prototype whose genesis opens them the
    * CIP-0206 prototype's too ([[PqCrypto.scriptBuiltins]]).
    */
  def backend(build: ReferenceBuild, network: PqCrypto, maxHeap: Long): PlutusBackend =
    PlutusBackend.forHeap(maxHeap, of(build), network.scriptBuiltins)

  /** A backend for `build` whose program cache is not sized for a heap, for the tools and the
    * suites ([[PlutusBackend.forRelease]]).
    */
  def unsized(build: ReferenceBuild): PlutusBackend = PlutusBackend.forRelease(of(build))
