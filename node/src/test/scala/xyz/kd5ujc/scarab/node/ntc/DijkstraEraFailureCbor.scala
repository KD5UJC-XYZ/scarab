// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node.ntc

import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.ledger.era.{Mismatch, Relation}
import xyz.kd5ujc.scarab.ledger.era.rules.*
import xyz.kd5ujc.scarab.ledger.state.Dijkstra

/** The context errors' tags of this package's tests, those of the Leios build, whose vectors they
  * are.
  */
given leiosContextErrorTags: ContextErrorTags = ContextErrorTags.Leios

/** Dijkstra's BBODY and LEDGERS failures as the reference writes them (their `EncCBOR` instances,
  * `eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Rules/Bbody.hs` and
  * `eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Ledgers.hs`), for the suites that compare the
  * era rules with the Leios build's recorded refusals; LEDGER's failure and the rules below it are
  * written by the node's own encoder ([[DijkstraFailureCbor]]), which answers a refusal over
  * LocalTxSubmission. No transaction a client submits reaches BBODY or LEDGERS.
  */
object DijkstraEraFailureCbor:
  private type W = CborOut

  /** What this encoder does not write: values whose writer the node does not have. Each is a
    * failure no recorded case reaches.
    */
  enum NotEncoded:
    /** BBODY's `PerasCertValidationFailed`. */
    case PerasCertificate(failure: DijkstraBbodyPredFailure[Dijkstra])

    /** BBODY's `LeiosCertFailure`: LEIOSCERT's failures (cardano-ledger 2db03976). */
    case LeiosCertificate(failure: DijkstraBbodyPredFailure[Dijkstra])

  type Unencodable = NotEncoded | DijkstraFailureCbor.Unencodable

  type Result[A] = Either[Unencodable, A]

  // ---- helpers

  private def build(body: W => Unit): Bytes = CborOut.build(body)

  private def raw(w: W, b: Bytes): Unit = { w.raw(b); () }

  /** `Sum c tag !> To x`: `[tag, x]`, `x` already written. */
  private def sum(tag: Int)(payload: Bytes): Bytes = build(w => raw(w.array(2).uint(tag), payload))

  /** `To mm`: `[supplied, expected]`. */
  private def mismatch[R <: Relation, A](w: W, m: Mismatch[R, A])(each: (W, A) => Unit): Unit =
    w.array(2); each(w, m.supplied); each(w, m.expected)

  private def tagged(tag: Int)(body: W => Unit): Bytes = build { w =>
    w.array(2).uint(tag); body(w)
  }

  // ---- BBODY and LEDGERS

  /** `EncCBOR (DijkstraBbodyPredFailure era)` (`Dijkstra/Rules/Bbody.hs:150-169`, cardano-ledger
    * df9c5805): tags 0 to 9, each mismatch `To mm` (5's of two booleans), the other Leios
    * certificate's failures but LEIOSCERT's a constructor alone.
    */
  def bbody(f: DijkstraBbodyPredFailure[Dijkstra]): Result[Bytes] =
    import DijkstraBbodyPredFailure.*
    f match
      case WrongBlockBodySizeBBODY(m) =>
        Right(tagged(0)(mismatch(_, m)((k, n) => { k.int(n); () })))
      case InvalidBodyHashBBODY(m) =>
        Right(tagged(1)(mismatch(_, m)((k, h) => { k.bytes(h.bytes); () })))
      case LedgersFailure(l)               => ledgers(l).map(sum(2))
      case PerasCertValidationFailed(_, _) => Left(NotEncoded.PerasCertificate(f))
      case HeaderProtVerTooLow(m) =>
        Right(tagged(4)(mismatch(_, m)((k, v) => { k.uint(v.value); () })))
      case LeiosCertBlockHeaderFlagMismatch(m) =>
        Right(tagged(5)(mismatch(_, m)((k, b) => { k.bool(b); () })))
      case LeiosCertBlockBodyHasTxs()       => Right(build(_.array(1).uint(6)))
      case LeiosCertFailure(_)              => Left(NotEncoded.LeiosCertificate(f))
      case LeiosCertWithoutEbAnnouncement() => Right(build(_.array(1).uint(8)))
      case LeiosCertEbNotApplied()          => Right(build(_.array(1).uint(9)))

  /** `EncCBOR (ConwayLedgersPredFailure era)` (`Conway/Rules/Ledgers.hs:89-97`, cardano-ledger
    * cf400247): LEDGER's failure, 0, the block's units, 1, and its reference scripts, 2, each
    * mismatch `To mm`.
    */
  def ledgers(f: ConwayLedgersPredFailure[Dijkstra]): Result[Bytes] = f match
    case ConwayLedgersPredFailure.LedgerFailureInLedgers(l) =>
      DijkstraFailureCbor.ledger(l).map(sum(0))
    case ConwayLedgersPredFailure.TooManyExUnits(m) =>
      Right(tagged(1)(mismatch(_, m)((k, u) => { k.array(2).integer(u.mem).integer(u.steps); () })))
    case ConwayLedgersPredFailure.BodyRefScriptsSizeTooBig(m) =>
      Right(tagged(2)(mismatch(_, m)((k, n) => { k.int(n); () })))
