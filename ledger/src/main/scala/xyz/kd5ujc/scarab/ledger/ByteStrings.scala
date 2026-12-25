// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger

import xyz.kd5ujc.scarab.codec.Node
import xyz.kd5ujc.scarab.protocol.{ReferenceBuild, StateLayout}

/** The encodings of a byte string a ledger decoder reads. The reference reads a byte string with
  * `decodeBytes` or `decodeByteArray`, which take a definite-length string below decoder version 12
  * and also an indefinite (chunked) one, its chunks joined, from 12 (`ifDecoderVersionAtLeast
  * (natVersion @12)`,
  * `libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Decoding/Decoder.hs:350-373` and
  * `1426-1448`, cardano-ledger f649f975). Below 12 cborg fails a chunked string with "expected
  * bytes" or "expected string". Plutus `Data` and transaction metadata read chunked strings in
  * every version and do not take this policy.
  *
  * A reader of a byte string takes a `ByteStrings` as a context parameter, and none is given by
  * default: a decoder of an era's blocks derives it from the era's [[DecoderVersion]], and a reader
  * of what the node stored itself names [[ByteStrings.Chunked]].
  */
enum ByteStrings:
  /** A definite-length string only: every decoder version below 12. */
  case Definite

  /** A definite string, or an indefinite one whose chunks are joined: decoder version 12 on, and
    * the outputs this node stored before it refused chunked strings in blocks, which must keep
    * reading (ADR 0006).
    */
  case Chunked

object ByteStrings:
  /** Whether the item may be read under this policy: a chunked string is refused unless the policy
    * is `Chunked`. `CborRead.bytes` and `NtcQuery.bytes` ask this, so the policy has one answer
    * rather than two expressions that can drift; the era-derived readers reach it only through
    * `CborRead.bytes`.
    */
  extension (policy: ByteStrings)
    def reads(n: Node): Boolean = policy match
      case Chunked  => true
      case Definite => !n.isIndefinite

  /** `ifDecoderVersionAtLeast (natVersion @12)`. The form test itself is
    * [[xyz.kd5ujc.scarab.codec.Node.isIndefinite]].
    */
  def of(version: DecoderVersion): ByteStrings =
    if version.atLeast(12) then Chunked else Definite

  /** The byte-string policy of `version` under `build`:
    *   - `Release11_1` (`cardano-ledger-binary` `048b78d2`, `Decoder.hs:355-373, 1429-1445`) and
    *     `Release11_2` (`29a7d656`, `Decoder.hs:358-363, 1379-1384`) accept chunked byte strings
    *     and byte arrays from version 12 (`ifDecoderVersionAtLeast (natVersion @12)`);
    *   - `Leios` (`cardano-ledger` `8261c3ff`, `rc-2026w51`, cardano-ledger#6326) reads definite
    *     byte strings and byte arrays only at every version.
    */
  def forBuild(version: DecoderVersion, build: ReferenceBuild): ByteStrings = build match
    case ReferenceBuild.Release11_1 | ReferenceBuild.Release11_2 => of(version)
    case ReferenceBuild.Leios | ReferenceBuild.Release12_0       => Definite

  /** [[forBuild]] selected from `layout`. */
  def forLayout(version: DecoderVersion, layout: StateLayout): ByteStrings =
    forBuild(version, buildOf(layout))

  /** The policy a pool's stored parameters are read under at `version` in `layout`. The 12.0
    * layout's is its build's, definite at every version (`decodeBytes` and `decodeByteArray`,
    * cardano-ledger 89d02d31 `Binary/Decoding/Decoder.hs:354-362, 1383-1384`); the other layouts
    * read what [[of]] takes.
    */
  def ofState(version: DecoderVersion, layout: StateLayout): ByteStrings = layout match
    case StateLayout.Node12 => forLayout(version, layout)
    case StateLayout.Node11_1 | StateLayout.Node11_2 | StateLayout.Leios => of(version)

  /** The reference build corresponding to `layout`. */
  private[ledger] def buildOf(layout: StateLayout): ReferenceBuild = layout match
    case StateLayout.Node11_1 => ReferenceBuild.Release11_1
    case StateLayout.Node11_2 => ReferenceBuild.Release11_2
    case StateLayout.Leios    => ReferenceBuild.Leios
    case StateLayout.Node12   => ReferenceBuild.Release12_0
