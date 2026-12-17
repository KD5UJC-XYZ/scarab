// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.conformance

import munit.ScalaCheckSuite
import org.scalacheck.{Gen, Prop}
import xyz.kd5ujc.scarab.codec.{Bytes, Node, Rational, Value}
import xyz.kd5ujc.scarab.ledger.conformance.CertificateRules.{Inputs, Outcome, Rule}
import xyz.kd5ujc.scarab.ledger.conformance.SpecCertificates as S
import xyz.kd5ujc.scarab.ledger.conformance.SpecRealisation.Unsupported
import xyz.kd5ujc.scarab.ledger.era.ConwayDelegCert
import xyz.kd5ujc.scarab.ledger.era.ConwayGovCert
import xyz.kd5ujc.scarab.ledger.era.conway.ConwayTxCert
import xyz.kd5ujc.scarab.ledger.state.CompactCoin

/** The adapter of the certificate rules of r2rationality/cardano-ledger-dataset: its reading and
  * canonical writing of the spec's values, the realisation of them in Scarab's types and its
  * inverse, and a few cases judged whole. Every value here is written by hand, none is taken from
  * the dataset.
  */
class CertificateRulesSuite extends ScalaCheckSuite:

  private def hex(s: String): Bytes =
    Bytes.fromHex(s.filterNot(_.isWhitespace)).fold(e => fail(s"bad hex: $e"), identity)

  private val deposits =
    SpecRealisation.Deposits(
      CompactCoin.fromUnsigned(2L),
      CompactCoin.fromUnsigned(5L),
      CompactCoin.fromUnsigned(3L)
    )

  // a cert-state in the dataset's canonical form: credential 1 registered with a balance of 0,
  // delegating to pool 8 and abstaining, script 9 registered with 5; pool 8 registered (owner 1,
  // cost 1, margin 1/10, pledge 1, reward account key 1) and retiring at 3; DRep 2 until 6; the
  // committee member 3 with the hot key 4, and 4 resigned
  private val delegStateHex = "83 a1 820001 8101 a1 820001 08 a2 820001 00 820109 05"
  private val poolStateHex = "83 a1 08 85 8101 01 d81e82010a 01 820001 a0 a1 08 03"
  private val govStateHex = "82 a1 820002 06 a2 820003 820004 820004 f6"
  private val certStateHex = s"83 $delegStateHex $poolStateHex $govStateHex"

  private def enc(n: Node): Bytes = S.bytes(n).fold(e => fail(s"not encoded: $e"), identity)

  private def read[A](bytes: Bytes)(reader: Node => S.Read[A]): A =
    S.item(bytes).flatMap(reader).fold(e => fail(e.message), identity)

  test("a cert-state reads, realises and is written back to the same bytes") {
    val bytes = hex(certStateHex)
    val spec = read(bytes)(S.certState)
    val realised = SpecRealisation.certState(spec, deposits).fold(e => fail(e.message), identity)
    val back = SpecRealisation.certStateBack(realised).fold(e => fail(e.message), identity)
    assertEquals(back, spec)
    assertEquals(enc(S.certStateNode(back)), bytes)
  }

  test("a deleg-state and a pool-state are written back to the same bytes") {
    val d = read(hex(delegStateHex))(S.delegState)
    val accounts = SpecRealisation.accounts(d, deposits.key).fold(e => fail(e.message), identity)
    val dBack = SpecRealisation
      .delegStateBack(
        xyz.kd5ujc.scarab.ledger.state.Empty
          .certState[xyz.kd5ujc.scarab.ledger.state.Conway]
          .dState
          .copy(accounts = accounts)
      )
      .fold(e => fail(e.message), identity)
    assertEquals(enc(S.delegStateNode(dBack)), hex(delegStateHex))
    val p = read(hex(poolStateHex))(S.poolState)
    val ps = SpecRealisation.poolPState(p, deposits).fold(e => fail(e.message), identity)
    val pBack = SpecRealisation.poolStateBack(ps).fold(e => fail(e.message), identity)
    assertEquals(enc(S.poolStateNode(pBack)), hex(poolStateHex))
  }

  test("the realisation gives each pool and DRep the accounts that delegate to it") {
    val spec = read(hex(certStateHex))(S.certState)
    val cs = SpecRealisation.certState(spec, deposits).fold(e => fail(e.message), identity)
    val one =
      SpecRealisation.credential[xyz.kd5ujc.scarab.ledger.state.Staking](S.Credential.KeyHashObj(1))
    assertEquals(
      cs.pState.stakePools.values.map(_.delegators.toList).toList,
      List(one.toOption.toList)
    )
    // the DRep 2 has no delegator: credential 1 abstains
    assertEquals(cs.vState.dreps.values.map(_.delegators.isEmpty).toList, List(true))
  }

  private def malformed[A](h: String)(reader: Node => S.Read[A]): Either[S.Malformed, A] =
    S.item(hex(h)).flatMap(reader)

  test("what the dataset's reader refuses does not read, each for its own reason") {
    import S.Malformed.*
    // rewards {[0,1]: 5} with 5 written as 18 05
    assertEquals(
      malformed("83 a0 a0 a1 820001 1805")(S.delegState),
      Left(NonMinimal("deleg-state"))
    )
    // an array length and a tag number written long
    assertEquals(malformed("98 03 a0 a0 a0")(S.delegState), Left(NonMinimal("deleg-state")))
    assertEquals(
      malformed("d8 02 49 010000000000000001")(S.unsigned("t")),
      Left(NonMinimal("t"))
    )
    // an indefinite record, and a bignum whose payload is an indefinite byte string
    assertEquals(malformed("9f a0 a0 a0 ff")(S.delegState), Left(Indefinite("deleg-state")))
    assertEquals(
      malformed("c2 5f 49 010000000000000001 ff")(S.unsigned("t")),
      Left(Indefinite("t"))
    )
    // rewards {[1,9]: 5, [0,1]: 0} with the larger key first, and {[0,1]: 0, [0,1]: 1}
    assertEquals(
      malformed("83 a0 a0 a2 820109 05 820001 00")(S.delegState),
      Left(Unordered("deleg-state"))
    )
    assertEquals(
      malformed("83 a0 a0 a2 820001 00 820001 01")(S.delegState),
      Left(RepeatedKey("deleg-state"))
    )
    // pool owners [1, 1], and the fraction 2/4
    assertEquals(
      malformed("85 820101 01 d81e82010a 01 820001")(S.poolParameters),
      Left(RepeatedMember("pool-parameters"))
    )
    assertEquals(malformed("d81e820204")(S.fraction("t")), Left(NotReduced("t")))
  }

  test("a state written by the node builders reads back to itself") {
    val d = S.DelegState(
      Map(S.Credential.KeyHashObj(1) -> S.VoteDelegation.VDelegAbstain),
      Map(S.Credential.ScriptObj(9) -> BigInt(8)),
      Map(S.Credential.KeyHashObj(1) -> BigInt(0), S.Credential.ScriptObj(9) -> BigInt(5))
    )
    assertEquals(S.delegState(S.delegStateNode(d)), Right(d))
  }

  test("a set reads in any order, and is written in the order of its members' bytes") {
    // pool 8 with the owners [2, 1]
    val p = read(hex("83 a1 08 85 820201 01 d81e82010a 01 820001 a0 a0"))(S.poolState)
    assertEquals(enc(S.poolStateNode(p)).hex, "83a1088582010201d81e82010a01820001a0a0")
  }

  test("a number outside its CDDL range does not read") {
    import S.Malformed.*
    val max64 = (BigInt(1) << 64) - 1
    // Retirepool 8 at the epoch 2^64
    assertEquals(
      malformed("83 04 08 c2 49 010000000000000000")(S.certificate),
      Left(Range("spec-certificate", max64 + 1, max64))
    )
    def withField(i: Int, n: Node) = enc(arr(pparamFields.updated(i, n)*))
    def params(b: Bytes) = S.item(b).flatMap(S.protocolParameters)
    assertEquals(
      params(withField(5, arr(big(BigInt(1) << 63), nat(10)))),
      Left(Range("execution-units", BigInt(1) << 63, (BigInt(1) << 63) - 1))
    )
    assertEquals(
      params(withField(7, arr(nat(13), nat(0)))),
      Left(Range("protocol-version", 13, 12))
    )
    assertEquals(
      params(withField(7, arr(nat(10), big(BigInt(1) << 32)))),
      Left(Range("protocol-version", BigInt(1) << 32, (BigInt(1) << 32) - 1))
    )
    assertEquals(
      params(withField(26, arr(arr(arr(nat(3), arr()))))),
      Left(UnknownConstructor("language", 3))
    )
  }

  test("parameters outside the replay's profile are unsupported before they are converted") {
    import SpecRealisation.ProfileField
    def realised(i: Int, n: Node) =
      S.item(enc(arr(pparamFields.updated(i, n)*)))
        .flatMap(S.protocolParameters)
        .fold(e => fail(e.message), SpecRealisation.pparams)
    assertEquals(realised(7, arr(nat(11), nat(0))), Left(Unsupported.ProtocolVersion(11, 0)))
    assertEquals(
      realised(17, nat(13)),
      Left(Unsupported.Profile(ProfileField.MaxRefScriptSizePerTx, 13))
    )
    assertEquals(
      realised(18, nat(17)),
      Left(Unsupported.Profile(ProfileField.MaxRefScriptSizePerBlock, 17))
    )
    assertEquals(
      realised(19, nat(6)),
      Left(Unsupported.Profile(ProfileField.RefScriptCostStride, 6))
    )
    assertEquals(realised(21, nat(1)), Left(Unsupported.Profile(ProfileField.MinUTxOValue, 1)))
    assert(realised(0, nat(1000)).isRight)
  }

  test("an integer past uint64 is a tag 2 bignum, read and written") {
    val big = (BigInt(1) << 64) + 1
    val bytes = hex("c2 49 010000000000000001")
    assertEquals(S.item(bytes).flatMap(S.unsigned("t")), Right(big))
    val d = S.DelegState(Map.empty, Map.empty, Map(S.Credential.KeyHashObj(1) -> big))
    assertEquals(enc(S.delegStateNode(d)).hex, "83a0a0a1820001c249010000000000000001")
    // which no account can hold
    assertEquals(
      SpecRealisation.accounts(d, deposits.key),
      Left(Unsupported.CoinRange(big))
    )
  }

  test("a delegation of a credential with no account is unsupported, not dropped") {
    val d = S.DelegState(Map.empty, Map(S.Credential.KeyHashObj(1) -> BigInt(8)), Map.empty)
    assertEquals(
      SpecRealisation.accounts(d, deposits.key),
      Left(Unsupported.UnregisteredDelegation(S.Credential.KeyHashObj(1)))
    )
  }

  property("identifiers 0 to 255 are hashes and back, and no other identifier is one") {
    Prop.forAll(Gen.choose(BigInt(-300), BigInt(600)), Gen.oneOf(28, 32)) { (n, width) =>
      val hashed = SpecRealisation.hashAt(width, n)
      if n >= 0 && n < 256 then
        hashed.flatMap(h =>
          SpecRealisation.identifier(h).left.map(_ => Unsupported.OutsideAlphabet(n))
        ) == Right(n)
      else hashed == Left(Unsupported.OutsideAlphabet(n))
    }
  }

  private val genId: Gen[BigInt] = Gen.choose(0, 20).map(BigInt(_))
  private val genCred: Gen[S.Credential] =
    Gen.oneOf(genId.map(S.Credential.KeyHashObj(_)), genId.map(S.Credential.ScriptObj(_)))
  private val genVote: Gen[S.VoteDelegation] = Gen.oneOf(
    genCred.map(S.VoteDelegation.VDelegCredential(_)),
    Gen.const(S.VoteDelegation.VDelegAbstain),
    Gen.const(S.VoteDelegation.VDelegNoConfidence)
  )
  private val genCoin: Gen[BigInt] = Gen.choose(0L, Long.MaxValue).map(BigInt(_))
  private val genPool: Gen[S.PoolParameters] =
    for
      owners <- Gen.containerOf[Set, BigInt](genId)
      cost <- genCoin
      d <- Gen.choose(1, 50)
      n <- Gen.choose(0, d)
      pledge <- genCoin
      reward <- genCred
    yield S.PoolParameters(owners, cost, Rational(n, d), pledge, reward)

  private def mapOf[K, V](k: Gen[K], v: Gen[V]): Gen[Map[K, V]] =
    Gen.listOf(Gen.zip(k, v)).map(_.toMap)

  /** A cert-state whose every delegation is of a registered credential: what the realisation holds.
    */
  private val genCertState: Gen[S.CertState] =
    for
      rewards <- mapOf(genCred, genCoin)
      stake <- Gen
        .someOf(rewards.keys.toSeq)
        .flatMap(cs => Gen.listOfN(cs.size, genId).map(cs.zip(_).toMap))
      votes <- Gen
        .someOf(rewards.keys.toSeq)
        .flatMap(cs => Gen.listOfN(cs.size, genVote).map(cs.zip(_).toMap))
      pools <- mapOf(genId, genPool)
      future <- mapOf(genId, genPool)
      retiring <- mapOf(genId, genCoin)
      dreps <- mapOf(genCred, genCoin)
      hot <- mapOf(genCred, Gen.option(genCred))
    yield S.CertState(
      S.DelegState(votes, stake, rewards),
      S.PoolState(pools, future, retiring),
      S.GovCertState(dreps, hot)
    )

  property("a cert-state survives its realisation, and its canonical bytes read back to it") {
    Prop.forAll(genCertState) { spec =>
      val bytes = enc(S.certStateNode(spec))
      val reread = S.item(bytes).flatMap(S.certState)
      val back = SpecRealisation
        .certState(spec, deposits)
        .toOption
        .flatMap(SpecRealisation.certStateBack(_).toOption)
      reread == Right(spec) && back.contains(spec) && enc(
        S.certStateNode(back.getOrElse(spec))
      ) == bytes
    }
  }

  test("certificates are realised as the dataset's replay maps them") {
    val one = S.Credential.KeyHashObj(1)
    def cert(c: S.Certificate) = SpecRealisation.certificate(c)
    assert(cert(S.Certificate.Reg(one, 0)) match
      case Right(ConwayTxCert.ConwayTxCertDeleg(ConwayDelegCert.ConwayRegCert(_, None))) => true
      case _                                                                             => false)
    assert(cert(S.Certificate.Delegate(one, None, Some(8), 2)) match
      case Right(ConwayTxCert.ConwayTxCertDeleg(ConwayDelegCert.ConwayRegDelegCert(_, _, _))) =>
        true
      case _ => false)
    assertEquals(cert(S.Certificate.Delegate(one, None, None, 2)), Left(Unsupported.NoDelegatee))
    assert(cert(S.Certificate.Regdrep(one, 0, SpecRealisation.FixtureAnchor)) match
      case Right(ConwayTxCert.ConwayTxCertGov(ConwayGovCert.ConwayUpdateDRep(_, None))) => true
      case _                                                                            => false)
    // the replay drops the anchor, so only the fixture's is taken
    assertEquals(
      cert(S.Certificate.Regdrep(one, 3, S.Anchor("urn:other", 12))),
      Left(Unsupported.DRepAnchor(S.Anchor("urn:other", 12)))
    )
    assert(cert(S.Certificate.Ccreghot(one, None)) match
      case Right(
            ConwayTxCert.ConwayTxCertGov(ConwayGovCert.ConwayResignCommitteeColdKey(_, None))
          ) =>
        true
      case _ => false)
  }

  // ---- cases judged whole

  private def node(v: Value): Node = Node(v, Bytes.empty)
  private def nat(n: Int): Node = node(Value.UInt(BigInt(n)))
  private def big(n: BigInt): Node =
    if n < (BigInt(1) << 64) then node(Value.UInt(n))
    else node(Value.Tag(2, node(Value.ByteString(Bytes.wrap(n.toByteArray.dropWhile(_ == 0))))))
  private def text(t: String): Node = node(Value.Text(t))
  private def arr(xs: Node*): Node = node(Value.Arr(xs.toVector))
  private def frac(n: Int, d: Int): Node = node(Value.Tag(30, arr(nat(n), nat(d))))
  private def map(kvs: (Node, Node)*): Node = node(Value.Map(kvs.toVector))

  /** The dataset's parameter profile, written by hand: key deposit 2, pool deposit 5, DRep deposit
    * 3, DRep activity 4, eMax 10, protocol version 10.0.
    */
  private lazy val pparams: Node = arr(pparamFields*)

  private lazy val pparamFields: Vector[Node] = Vector(
    nat(1000),
    nat(100),
    nat(100),
    nat(4),
    nat(1),
    arr(nat(10), nat(10)),
    arr(nat(15), nat(15)),
    arr(nat(10), nat(0)),
    nat(1),
    nat(5),
    nat(2),
    nat(5),
    frac(1, 5),
    frac(1, 10),
    nat(1),
    arr(),
    frac(3, 2),
    nat(12),
    nat(16),
    nat(5),
    frac(6, 5),
    nat(0),
    frac(1, 2),
    nat(10),
    nat(2),
    nat(150),
    arr(arr(arr(nat(0), arr()), arr(nat(1), arr()), arr(nat(2), arr()))),
    arr(Vector.fill(10)(frac(1, 2))*),
    arr(Vector.fill(5)(frac(1, 2))*),
    nat(3),
    nat(7),
    nat(3),
    nat(4),
    nat(1),
    nat(5)
  )

  private def certEnv(withdrawals: (Node, Node)*): Bytes = certEnvVoting(Vector.empty, withdrawals*)

  private def certEnvVoting(votes: Vector[Node], withdrawals: (Node, Node)*): Bytes =
    enc(arr(nat(2), pparams, arr(votes*), map(withdrawals*), arr(arr(nat(0), nat(3)))))

  private val emptyCertState = hex("83 83a0a0a0 83a0a0a0 82a0a0")

  test("CERT registers a fresh credential, and refuses to register it twice") {
    val reg = enc(arr(nat(0), arr(nat(0), nat(1)), nat(2)))
    CertificateRules.run(Rule.Cert, Inputs(certEnv(), emptyCertState, Some(reg))) match
      case Outcome.Accepted(state) =>
        assertEquals(state.hex, "83" + "83a0a0a182000100" + "83a0a0a0" + "82a0a0")
        assertEquals(
          CertificateRules.run(Rule.Cert, Inputs(certEnv(), state, Some(reg))),
          Outcome.Rejected
        )
      case other => fail(s"not accepted: $other")
  }

  test("PRE-CERT drains a withdrawal that empties its account, and refuses one that does not") {
    val registered = hex("83 83a0a0a1820001 07 83a0a0a0 82a0a0")
    // the reward address of credential 1 on the test network
    val account = arr(nat(0), arr(nat(0), nat(1)))
    CertificateRules.run(Rule.PreCert, Inputs(certEnv(account -> nat(7)), registered, None)) match
      case Outcome.Accepted(state) => assertEquals(state, emptyCertStateWithAccount)
      case other                   => fail(s"not accepted: $other")
    assertEquals(
      CertificateRules.run(Rule.PreCert, Inputs(certEnv(account -> nat(6)), registered, None)),
      Outcome.Rejected
    )
  }

  private val emptyCertStateWithAccount = hex("83 83a0a0a182000100 83a0a0a0 82a0a0")

  test("a certificate of another rule's kind is unsupported, never judged") {
    val reg = enc(arr(nat(0), arr(nat(0), nat(1)), nat(2)))
    assertEquals(
      CertificateRules.run(Rule.GovCert, Inputs(certEnv(), emptyCertState, Some(reg))),
      Outcome.Skipped(CertificateRules.Unsupportable.OutsideRule(Rule.GovCert))
    )
  }

  /** The vote of DRep key `drep` (Yes) on the action `(1, index)`, with no anchor. */
  private def ballot(drep: Int, index: Int): Node =
    arr(arr(nat(1), nat(index)), arr(nat(1), arr(nat(0), nat(drep))), nat(1), node(Value.Null))

  test("CERT and GOVCERT given a vote or a withdrawal are unsupported, not judged without them") {
    val reg = enc(arr(nat(0), arr(nat(0), nat(1)), nat(2)))
    val account = arr(nat(0), arr(nat(0), nat(1)))
    for
      rule <- List(Rule.Cert, Rule.GovCert)
      env <- List(certEnv(account -> nat(0)), certEnvVoting(Vector(ballot(2, 0))))
    do
      assertEquals(
        CertificateRules.run(rule, Inputs(env, emptyCertState, Some(reg))),
        Outcome.Skipped(CertificateRules.Unsupportable.UnreadEnvironment(rule))
      )
  }

  test("votes whose order grouping by voter would lose are unsupported") {
    // A0, B0, A1: A's second vote follows B's, so the transaction's A0, A1, B0 would lose the order
    def preCert(votes: Node*) =
      CertificateRules.run(
        Rule.PreCert,
        Inputs(certEnvVoting(votes.toVector), emptyCertState, None)
      )
    val a1 = S.GovVote((BigInt(1), BigInt(1)), S.Role.DRep, S.Credential.KeyHashObj(2), 1, None)
    assertEquals(
      preCert(ballot(2, 0), ballot(3, 0), ballot(2, 1)),
      Outcome.Skipped(CertificateRules.Unsupportable.BallotOrder(a1))
    )
    // A0, A1, B0 is the transaction's own order, and is judged
    preCert(ballot(2, 0), ballot(2, 1), ballot(3, 0)) match
      case Outcome.Skipped(cause) => fail(s"not judged: ${cause.message}")
      case _                      => ()
  }

  test("an input the dataset's reader refuses is written as unsupported, with its reason") {
    val reg = enc(arr(nat(0), arr(nat(0), nat(1)), nat(2)))
    val env = enc(arr(pparams, map(), arr()))
    // rewards {[0,1]: 5} with 5 written as 18 05
    val outcome =
      CertificateRules.run(Rule.Deleg, Inputs(env, hex("83 a0 a0 a1 820001 1805"), Some(reg)))
    assertEquals(
      outcome,
      Outcome.Skipped(
        CertificateRules.Unsupportable.Malformed(S.Malformed.NonMinimal("deleg-state"))
      )
    )
    val (name, contents) = LedgerDatasetMain.file(Rule.Deleg, outcome)
    assertEquals(name, "unsupported")
    assertEquals(
      new String(contents.toArray, java.nio.charset.StandardCharsets.UTF_8),
      "the input does not read: deleg-state: a head longer than its argument needs"
    )
    assertEquals(
      LedgerDatasetMain.Tally(0, 0, 0, 0).add(outcome),
      LedgerDatasetMain.Tally(0, 0, 1, 0)
    )
  }

  test("a withdrawal past Word64 is unsupported, not an error") {
    val registered = hex("83 83a0a0a1820001 07 83a0a0a0 82a0a0")
    val account = arr(nat(0), arr(nat(0), nat(1)))
    val huge = BigInt(1) << 64
    assertEquals(
      CertificateRules.run(Rule.PreCert, Inputs(certEnv(account -> big(huge)), registered, None)),
      Outcome.Skipped(CertificateRules.Unsupportable.Realisation(Unsupported.CoinRange(huge)))
    )
  }

  test("a vote with an anchor, and a second vote of a voter on an action, are unsupported") {
    // DRep key 2 votes Yes on action (1, 0)
    def vote(anchor: Node) =
      arr(arr(nat(1), nat(0)), arr(nat(1), arr(nat(0), nat(2))), nat(1), anchor)
    val plain = vote(node(Value.Null))
    val anchored = vote(arr(text("urn:fixture"), nat(12)))
    val spec = S.GovVote(
      (BigInt(1), BigInt(0)),
      S.Role.DRep,
      S.Credential.KeyHashObj(2),
      1,
      Some(S.Anchor("urn:fixture", 12))
    )
    assertEquals(
      CertificateRules
        .run(Rule.PreCert, Inputs(certEnvVoting(Vector(anchored)), emptyCertState, None)),
      Outcome.Skipped(CertificateRules.Unsupportable.BallotAnchor(spec))
    )
    assertEquals(
      CertificateRules.run(
        Rule.PreCert,
        Inputs(certEnvVoting(Vector(plain, plain)), emptyCertState, None)
      ),
      Outcome.Skipped(CertificateRules.Unsupportable.RepeatedVote(spec.copy(anchor = None)))
    )
  }
