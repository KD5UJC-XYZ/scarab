// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.plutus.scalus

/** Unwraps the outer definite-length CBOR byte string around a Flat-encoded Plutus script.
  *
  * Matches the ledger's `deserialiseScript`: an indefinite-length CBOR byte string or another major
  * type is refused before Flat decoding, and for V1/V2 before PV 9 trailing bytes after the outer
  * CBOR byte string are ignored while inside the byte string Flat remainder rules apply.
  */
private[scalus] object ScalusScriptBytes:
  /** Returns `(flatBytes, trailingBytesAfterCborItem)` if `bytes` begins with a well-framed
    * definite-length CBOR byte string; `None` otherwise.
    */
  def unwrapDefiniteByteString(bytes: Array[Byte]): Option[(Array[Byte], Int)] =
    length(bytes, 0).collect {
      case (n, from) if from.toLong + n <= bytes.length =>
        val end = from + n
        (bytes.slice(from, end), bytes.length - end)
    }

  private def length(bytes: Array[Byte], at: Int): Option[(Int, Int)] =
    if at >= bytes.length || (bytes(at) & 0xe0) != 0x40 then None
    else
      val info = bytes(at) & 0x1f
      if info < 24 then Some((info, at + 1))
      else
        val width = info match
          case 24 => 1
          case 25 => 2
          case 26 => 4
          case 27 => 8
          case _  => 0
        Option
          .when(width > 0 && at + 1 + width <= bytes.length) {
            (0 until width).foldLeft(0L)((acc, i) => (acc << 8) | (bytes(at + 1 + i) & 0xffL))
          }
          .filter(n => n >= 0 && n <= Int.MaxValue)
          .map(n => (n.toInt, at + 1 + width))
