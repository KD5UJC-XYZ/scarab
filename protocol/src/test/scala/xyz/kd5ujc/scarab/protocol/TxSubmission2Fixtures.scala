// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.protocol

import xyz.kd5ujc.scarab.codec.Bytes

import ProtocolWire.{attempt, bad}

/** A [[TxSubmission2.TransactionReader]] for the suites of the protocols, which have no ledger: the
  * transaction `[body, witnesses, flag, aux]`, definite or indefinite (including `RecD` 's empty
  * indefinite `9f ff` prefix), read as a tree of items. The node's reader (`RelayedTransactions`)
  * runs full ledger decoding.
  */
object TxSubmission2Fixtures:
  private val wire = ProtocolWire.Limits(
    TxSubmission2.MaxOriginalBytes,
    TxSubmission2.MaxOriginalBytes,
    32,
    ProtocolWire.MaxItems,
    ProtocolWire.MaxItems
  )

  private enum FlagPolicy:
    case OmittedOnly
    case AnyBoolean
    case TrueOnly

  given structural: TxSubmission2.TransactionReader with
    private def readEnvelope(
        original: Bytes,
        flagPolicy: FlagPolicy
    ): Either[ProtocolError, Bytes] = attempt {
      val allowFlagged = flagPolicy != FlagPolicy.OmittedOnly
      val r = ProtocolWire.Reader(original, wire)
      // Pre-Alonzo `RecD` envelopes accept `9f ff` and reject non-empty indefinite lists
      // (`tx-envelope/README.md`).
      val emptyIndefinite =
        flagPolicy == FlagPolicy.OmittedOnly &&
          original.byteOr(0)(-1)(_ & 255) == 0x9f &&
          original.byteOr(1)(-1)(_ & 255) == 0xff
      val indefinite = allowFlagged && original.headOption.contains(0x9f.toByte)
      val declared =
        if emptyIndefinite then { r.read(); r.read(); None }
        else if indefinite then { r.read(); None }
        else Some(r.arrayLength())
      if declared.exists(n => n != 3 && !(allowFlagged && n == 4)) then
        bad(ProtocolError.ExpectedConwayTransactionMembers)
      val body = r.item()
      if !body.headOption.exists(b => (b & 0xe0) == 0xa0) then
        bad(ProtocolError.TransactionBodyIsNotAMap)
      r.item()
      val third = original.byteOr(r.position)(bad(ProtocolError.TruncatedCbor))(_ & 255)
      val flagged = third == 0xf4 || third == 0xf5
      if flagged then
        flagPolicy match
          case FlagPolicy.OmittedOnly =>
            bad(ProtocolError.ExpectedConwayTransactionMembers)
          case FlagPolicy.TrueOnly if third == 0xf4 =>
            bad(ProtocolError.ExpectedConwayTransactionMembers)
          case FlagPolicy.AnyBoolean | FlagPolicy.TrueOnly =>
            r.read()
      r.item()
      if declared.exists(_ != (if flagged then 4 else 3)) then
        bad(ProtocolError.ExpectedConwayTransactionMembers)
      if indefinite && r.read() != 0xff then bad(ProtocolError.ExpectedConwayTransactionMembers)
      if r.position != original.size then bad(ProtocolError.TrailingPayloadBytes)
      body
    }

    def body(original: Bytes): Either[ProtocolError, Bytes] =
      readEnvelope(original, FlagPolicy.AnyBoolean)

    // no ledger here: a reply's transaction is read as its envelope
    def read(original: Bytes): Either[ProtocolError, Bytes] = body(original)

    override def body(original: Bytes, era: Era): Either[ProtocolError, Bytes] = era match
      case Era.Byron => Left(ProtocolError.ExpectedShelleyBasedGenTx)
      case Era.Shelley | Era.Allegra | Era.Mary =>
        readEnvelope(original, FlagPolicy.OmittedOnly)
      case Era.Alonzo | Era.Babbage | Era.Conway =>
        readEnvelope(original, FlagPolicy.AnyBoolean)
      case Era.Dijkstra =>
        // `Dijkstra/Tx.hs:138-162`, cardano-ledger f649f975: omitted or explicit `true` only.
        readEnvelope(original, FlagPolicy.TrueOnly)

    override def read(original: Bytes, era: Era): Either[ProtocolError, Bytes] =
      body(original, era)
