// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger

import munit.FunSuite
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.crypto.Blake2b
import xyz.kd5ujc.scarab.crypto.witness.VerificationError
import xyz.kd5ujc.scarab.ledger.era.{EraGovRun, EraTxChecks}
import xyz.kd5ujc.scarab.protocol.Era
import xyz.kd5ujc.scarab.ledger.era.rules.ConwayGov
import xyz.kd5ujc.scarab.ledger.rules.CertLens
import xyz.kd5ujc.scarab.ledger.state.{CommitteeState, Conway, Empty, ShelleyBasedEra}

/** The order of the items a refusal lists, where the reference lists the items of a set: the keys
  * of the vkey witnesses that do not verify (`validateVerifiedWits`,
  * `Shelley/Rules/Utxow.hs:390-407`, cardano-ledger f649f975) and the unelected committee voters
  * (`unelectedCommitteeVoters`, `Conway/Rules/Gov.hs:652-665`, cardano-ledger f649f975), whatever
  * order the transaction gives them in.
  */
class RefusalOrderSuite extends FunSuite:
  private def filled(n: Int, b: Int): Bytes = Bytes(Vector.fill(n)(b.toByte))

  /** The transaction of the flat test body `body`, encoded with a time to live (which Shelley's
    * body must have), with the key witnesses `vkeys` in their order, as an era's decoder reads it.
    */
  private def parts(body: TestLedger.Body, vkeys: Vector[(Bytes, Bytes)]): EraTxChecks.Read =
    EraTxChecks.Read.Parts(
      Block.Transaction(
        era.babbage.BabbageTestKit.body(body.copy(ttl = Some(BigInt(100))), legacy = true),
        era.babbage.BabbageTestKit.witnessSet(vkeys),
        None,
        isValid = true
      )
    )

  private def idOf(r: EraTxChecks.Read): Bytes = r match
    case EraTxChecks.Read.Parts(p)    => p.id
    case EraTxChecks.Read.Envelope(_) => fail("not parts")

  test("the keys of failing vkey witnesses are listed by their hashes, whatever their order"):
    val keys = Vector(1, 2, 3, 4).map(filled(32, _))
    // the order of `Ord WitVKey` for distinct keys: the key's hash, unsigned and lexicographic
    val byHash = keys.sortBy(k => Blake2b.hash224.hash(k))
    assertNotEquals(byHash, keys, "the keys' own order is not their hashes' order")
    val body = TestLedger.body("refusal-order", Vector.empty, Vector.empty, 0)
    // the era's UTXOW's `validateVerifiedWits`, at Shelley and at Conway, on the transaction whose
    // key witnesses are in the order `order`
    for e <- Vector(Era.Shelley, Era.Conway); order <- Vector(keys, keys.reverse) do
      assertEquals(
        EraTxChecks
          .invalidWitnesses(e, parts(body, order.map(_ -> filled(64, 0))), Verdicts.Direct),
        Right(Vector(byHash)),
        s"$e"
      )

  test("unelected committee voters are listed once each, a script before a key, then by hash"):
    val cert = Empty.certState[Conway](using ShelleyBasedEra.SConway)
    // a script and a key twice each: the reference's set holds each once
    val voters = Vector(
      Voter.CommitteeHot(Credential.Key(filled(28, 2))),
      Voter.CommitteeHot(Credential.Script(filled(28, 5))),
      Voter.CommitteeHot(Credential.Key(filled(28, 1))),
      Voter.CommitteeHot(Credential.Script(filled(28, 3))),
      Voter.CommitteeHot(Credential.Key(filled(28, 2))),
      Voter.CommitteeHot(Credential.Script(filled(28, 5)))
    )
    // Conway's GOV on the era types (`ConwayGov.unelectedCommitteeVoters`), the votes read as
    // Conway's decoder reads them; with no committee every hot credential is unelected
    def unelected(vs: Vector[Voter]) =
      EraGovRun
        .signalFromFlat(vs.map(_ -> Vector.empty), Vector.empty, Vector.empty)
        .fold(
          e => fail(s"the votes: $e"),
          signal =>
            ConwayGov
              .unelectedCommitteeVoters[Conway](
                None,
                CommitteeState(CertLens.committee.get(cert)),
                signal.gsVotingProcedures
              )
              .toVector
        )
    assertEquals(
      unelected(voters),
      Vector(
        Credential.Script(filled(28, 3)),
        Credential.Script(filled(28, 5)),
        Credential.Key(filled(28, 1)),
        Credential.Key(filled(28, 2))
      )
    )
    // the votes reach GOV as a map by voter (`VotingProcedures`), so the reversed and repeated
    // voters above are one map: the order and the duplicates are the decoder's, not the rule's
    assertEquals(unelected(voters.reverse), unelected(voters))
    // one unelected voter that votes on two distinct actions is listed once, in its place among
    // the others: the reference's fold collects a `Set` (`Conway/Rules/Gov.hs:652-665`,
    // cardano-ledger f649f975)
    val twice = Voter.CommitteeHot(Credential.Key(filled(28, 4)))
    val votes = Vector(0, 1).map(i =>
      GovActionId(filled(32, 7), BigInt(i)) -> VotingProcedure(Vote.Yes, None)
    )
    val signal = EraGovRun
      .signalFromFlat(voters.map(_ -> Vector.empty) :+ (twice -> votes), Vector.empty, Vector.empty)
      .fold(e => fail(s"the votes: $e"), identity)
    assertEquals(signal.gsVotingProcedures.unVotingProcedures.values.map(_.size).max, 2)
    assertEquals(
      ConwayGov
        .unelectedCommitteeVoters[Conway](
          None,
          CommitteeState(CertLens.committee.get(cert)),
          signal.gsVotingProcedures
        )
        .toVector,
      Vector(
        Credential.Script(filled(28, 3)),
        Credential.Script(filled(28, 5)),
        Credential.Key(filled(28, 1)),
        Credential.Key(filled(28, 2)),
        Credential.Key(filled(28, 4))
      )
    )

  test("a verifier that fails is reported for the first witness in the reference's order"):
    val keys = Vector(1, 2, 3, 4).map(filled(32, _))
    val first = keys.minBy(k => Blake2b.hash224.hash(k))
    assertNotEquals(first, keys.head, "the first key read is not the first by hash")
    val body = TestLedger.body("refusal-order-defect", Vector.empty, Vector.empty, 0)
    // each witness's verifier fails with a defect of its own
    val defects: Map[Bytes, ProviderDefect] = keys
      .map(k =>
        k -> ProviderDefect.Ed25519(
          VerificationError.ImplementationFailure(new IllegalStateException(k.hex))
        )
      )
      .toMap
    val verdicts = new Verdicts:
      export Verdicts.Direct.{keyHash, opCert, praosVrf, takePrepared, tpraosVrf}
      def witness(vkey: Bytes, signature: Bytes, message: Bytes): Either[ProviderDefect, Boolean] =
        Left(defects(vkey))
    val read = parts(body, keys.map(_ -> filled(64, 0)))
    for e <- Vector(Era.Shelley, Era.Conway) do
      assertEquals(
        EraTxChecks.invalidWitnesses(e, read, verdicts),
        Left(LedgerFailure.Unverifiable(idOf(read), defects(first))),
        s"$e"
      )
