// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.protocol

import xyz.kd5ujc.scarab.codec.{Bytes, Value}

import LeiosWord.Word32

/** Endorser blocks as bytes, for the suites of the codec and its users: the references in a
  * definite map, each hash a byte string and each size in its shortest head, as the ledger encodes
  * them (`encodeEndorserBlock`), whatever the number of entries or the lengths of their hashes.
  */
object LeiosEbBytes:
  def of(entries: Vector[(LeiosTxHash, Word32)]): Bytes =
    LeiosWire
      .encode(
        Value.Map(
          entries.map((hash, size) =>
            LeiosWire.nodeOf(Value.ByteString(hash.bytes)) ->
              LeiosWire.nodeOf(Value.UInt(BigInt(size.toLong)))
          )
        ),
        LeiosWire.EncodingLimits
      )
      .fold(error => throw new AssertionError(error.toString), identity)
