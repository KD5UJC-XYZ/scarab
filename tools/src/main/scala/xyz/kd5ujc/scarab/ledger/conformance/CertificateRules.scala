// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.conformance

import cats.syntax.all.*
import java.time.Instant
import xyz.kd5ujc.scarab.codec.{Bytes, DomainError, Node, Value}
import xyz.kd5ujc.scarab.ledger.{
  EpochGeometry,
  KesParameters,
  LedgerDefect,
  LedgerGlobals,
  SystemStart,
  TestGeometry,
  TestLedger
}
import xyz.kd5ujc.scarab.ledger.conformance.SpecCertificates as S
import xyz.kd5ujc.scarab.ledger.conformance.SpecRealisation.{Unsupported, Unwritable}
import xyz.kd5ujc.scarab.ledger.era.{ConwayDelegCert, EraCertsRun, EraTxError, PoolCert}
import xyz.kd5ujc.scarab.ledger.era.conway.{ConwayTx, ConwayTxCert}
import xyz.kd5ujc.scarab.ledger.era.rules.{
  CertEnv,
  CertsEnv,
  ConwayDelegEnv,
  ConwayGovCertEnv,
  PoolEnv
}
import xyz.kd5ujc.scarab.ledger.rules.Globals
import xyz.kd5ujc.scarab.ledger.state.{Conway, ConwayCertState, EpochNo, Network, PState, Word64}
import xyz.kd5ujc.scarab.protocol.{ReferenceBuild, StateLayout}

/** One case of the certificate rules of r2rationality/cardano-ledger-dataset judged by Scarab's own
  * era rules (`era.rules.CERTS`, `CERT`, `DELEG`, `POOL` and `GOVCERT`, run in one judgment each by
  * [[EraCertsRun]]): the inputs read as the dataset's schema writes them ([[SpecCertificates]]),
  * realised in Scarab's types ([[SpecRealisation]]), the rule run, and its successor written back
  * as the spec state. Nothing here reads a case's expected state, or whether it is a valid or an
  * invalid case.
  *
  * A report, never a gate: the dataset's expectations follow the Agda specification, not the
  * reference Scarab follows, so a difference is an observation to classify.
  */
object CertificateRules:

  /** A rule of the dataset this runs: its directory, the name `verify.py --rule` takes, and the
    * types of its state, environment and signal (`scripts/conway.py`'s `rules`).
    */
  enum Rule(
      val directory: String,
      val name: String,
      val stateType: String,
      val environmentType: String,
      val signalType: Option[String]
  ):
    case Deleg extends Rule("deleg", "DELEG", "deleg-state", "deleg-env", Some("spec-certificate"))
    case Pool
        extends Rule("pool", "POOL", "pool-state", "protocol-parameters", Some("spec-certificate"))
    case GovCert
        extends Rule("govcert", "GOVCERT", "cert-state", "cert-env", Some("spec-certificate"))
    case Cert extends Rule("cert", "CERT", "cert-state", "cert-env", Some("spec-certificate"))
    case PreCert extends Rule("pre-cert", "PRE-CERT", "cert-state", "cert-env", None)
    case Certs extends Rule("certs", "CERTS", "cert-state", "cert-env", Some("spec-certificates"))

    /** The input files of a case, `role.type.cbor`. */
    def inputFiles: Vector[String] =
      Vector(s"environment.$environmentType.cbor", s"state.$stateType.cbor") ++
        signalType.map(t => s"signal.$t.cbor")

    /** The file of an accepted case's successor. */
    def stateFile: String = s"state.$stateType.cbor"

  object Rule:
    def of(name: String): Option[Rule] = values.find(r => r.name == name || r.directory == name)

  /** A case's inputs, by role. */
  final case class Inputs(environment: Bytes, state: Bytes, signal: Option[Bytes])

  /** Why a case has no verdict that Scarab is held to. */
  enum Unsupportable extends DomainError:
    case Realisation(cause: Unsupported)

    /** The input is not a value of its schema, as the dataset's reader would refuse it (the
      * dataset's "unsupported input").
      */
    case Malformed(cause: S.Malformed)

    /** The certificate is not of the rule's kind (the replay's "outside native certificate signal
      * type", `Certificates.hs:142`, cardano-ledger-dataset f8ee225f).
      */
    case OutsideRule(rule: Rule)

    /** The input state is not what its realisation writes back. */
    case Lossy(rule: Rule)

    /** The action index of a vote does not fit the `Word16` of a governance action id. */
    case ActionIndex(index: BigInt)

    /** A vote with an anchor: the replay drops it (`votes`, `Common.hs:157-162`,
      * cardano-ledger-dataset f8ee225f), and no vote of the dataset at that commit has one.
      */
    case BallotAnchor(vote: S.GovVote)

    /** Two votes of one voter on one action: the replay keeps one, and no case of the dataset at
      * f8ee225f has such a pair.
      */
    case RepeatedVote(vote: S.GovVote)

    /** A vote of a voter after a vote of another voter that follows the voter's earlier one: the
      * transaction groups each voter's votes, so the order of such a sequence would be lost, and
      * two different sequences would be one transaction. No case of the dataset at f8ee225f has
      * more than one vote.
      */
    case BallotOrder(vote: S.GovVote)

    /** CERT or GOVCERT given votes or withdrawals: the replay's environments of both rules have no
      * place for them (`runCert`, `Certificates.hs:139-141`, cardano-ledger-dataset f8ee225f), and
      * no case of either rule of the dataset at that commit has any.
      */
    case UnreadEnvironment(rule: Rule)

    def message: String = this match
      case Realisation(cause) => cause.message
      case Malformed(cause)   => s"the input does not read: ${cause.message}"
      case OutsideRule(rule)  => s"the certificate is not one ${rule.name} takes"
      case Lossy(rule) =>
        s"the input ${rule.stateType} does not survive its realisation in Scarab's types"
      case ActionIndex(i)  => s"the governance action index $i does not fit a Word16"
      case BallotAnchor(v) => s"the vote of ${v.voter} on ${v.action} has an anchor"
      case RepeatedVote(v) => s"${v.voter} votes twice on ${v.action}"
      case BallotOrder(v) =>
        s"the vote of ${v.voter} on ${v.action} follows another voter's after its own earlier vote"
      case UnreadEnvironment(rule) =>
        s"the environment's votes or withdrawals, which ${rule.name} does not read"

  /** A case that could not be judged: its input does not read, the rule ends with a defect, or the
    * successor has no spec form.
    */
  enum Failure extends DomainError:
    case MissingSignal(rule: Rule)
    case MissingInput(rule: Rule)
    case Defect(cause: LedgerDefect)
    case Unwritten(cause: Unwritable)
    case Transaction(cause: EraTxError)
    case Encode(cause: xyz.kd5ujc.scarab.codec.Cbor.Error)

    def message: String = this match
      case MissingSignal(r) => s"${r.name} has a signal and none was given"
      case MissingInput(r) =>
        s"the input has no ${r.environmentType} environment or no ${r.stateType} state"
      case Defect(cause)      => s"the rule ended with a defect: $cause"
      case Unwritten(cause)   => s"the successor has no spec form: ${cause.message}"
      case Transaction(cause) => s"the transaction of the environment does not decode: $cause"
      case Encode(cause)      => s"the encoder refuses the written value: $cause"

  /** The outcome of a case, as `verify.py` reads it. */
  enum Outcome:
    case Accepted(state: Bytes)
    case Rejected
    case Skipped(cause: Unsupportable)
    case Failed(cause: Failure)

  private type Step[A] = Either[Either[Unsupportable, Failure], A]

  private def read[A](r: S.Read[A]): Step[A] = r.leftMap(m => Left(Unsupportable.Malformed(m)))
  private def realised[A](r: SpecRealisation.Realised[A]): Step[A] =
    r.leftMap(u => Left(Unsupportable.Realisation(u)))
  private def written[A](r: SpecRealisation.Written[A]): Step[A] =
    r.leftMap(u => Right(Failure.Unwritten(u)))
  private def skip[A](u: Unsupportable): Step[A] = Left(Left(u))

  private def decoded[A](bytes: Bytes)(reader: Node => S.Read[A]): Step[A] =
    read(S.item(bytes).flatMap(reader))

  /** `globals` (`Common.hs:81-84`, cardano-ledger-dataset f8ee225f): the test network, 4,320 slots
    * an epoch of one second, the security parameter 1, the active slot coefficient 1/20 and the
    * maximum supply 1; and the 11.1 build, whose CERTS checks the withdrawals below protocol
    * version 11 as the Agda PRE-CERT does.
    */
  val globals: Globals = Globals(
    LedgerGlobals(
      maxSupply = BigInt(1),
      epochLength = BigInt(4320),
      activeSlotsCoeff = xyz.kd5ujc.scarab.codec.Rational(1, 20),
      network = Network.Testnet,
      systemStart = SystemStart(Instant.EPOCH),
      updateQuorum = Word64.fromUnsigned(1L),
      stabilityWindow = BigInt(10),
      referenceBuild = ReferenceBuild.Release11_1,
      alonzo = TestLedger.alonzoUpgrade,
      kes = KesParameters.Mainnet
    ),
    EpochGeometry(
      Instant.EPOCH,
      1000L,
      TestGeometry.slots(4320L),
      TestGeometry.k(1L),
      TestGeometry.f(xyz.kd5ujc.scarab.codec.Rational(1, 20))
    )
  )

  /** The outcome of a judgment: its failures a rejection, its state written back by `back`. */
  private def judged[S0, Rec, Ev](
      result: Either[LedgerDefect, Either[cats.data.NonEmptyChain[Rec], (S0, cats.data.Chain[Ev])]]
  )(back: S0 => SpecRealisation.Written[Node]): Step[Outcome] =
    result match
      case Left(defect)   => Left(Right(Failure.Defect(defect)))
      case Right(Left(_)) => Right(Outcome.Rejected)
      case Right(Right((s, _))) =>
        written(back(s)).flatMap(n =>
          S.bytes(n).bimap(e => Right(Failure.Encode(e)), Outcome.Accepted(_))
        )

  /** The state written back from its realisation is the input state, so that no part of it is lost
    * before the rule sees it.
    */
  private def lossless[A](rule: Rule, input: A, back: SpecRealisation.Written[A]): Step[Unit] =
    written(back).flatMap(b => if b == input then Right(()) else skip(Unsupportable.Lossy(rule)))

  private def signal(rule: Rule, inputs: Inputs): Step[Bytes] =
    inputs.signal.toRight(Right(Failure.MissingSignal(rule)))

  /** The outcome of `rule` on `inputs`. */
  def run(rule: Rule, inputs: Inputs): Outcome =
    val step: Step[Outcome] = rule match
      case Rule.Deleg   => deleg(inputs)
      case Rule.Pool    => pool(inputs)
      case Rule.GovCert => certRule(rule, inputs)
      case Rule.Cert    => certRule(rule, inputs)
      case Rule.PreCert => certs(rule, inputs, Right(Vector.empty))
      case Rule.Certs =>
        certs(rule, inputs, signal(rule, inputs).flatMap(b => decoded(b)(S.certificates)))
    step.fold(_.fold(Outcome.Skipped(_), Outcome.Failed(_)), identity)

  private def deleg(inputs: Inputs): Step[Outcome] =
    for
      env <- decoded(inputs.environment)(S.delegEnv)
      state <- decoded(inputs.state)(S.delegState)
      cert <- signal(Rule.Deleg, inputs).flatMap(b => decoded(b)(S.certificate))
      pp <- realised(SpecRealisation.pparams(env.pparams))
      deps <- realised(SpecRealisation.deposits(env.pparams))
      (cs, pools) <- realised(SpecRealisation.delegCertState(state, env, deps))
      _ <- lossless(Rule.Deleg, state, SpecRealisation.delegStateBack(cs.dState))
      c <- realised(SpecRealisation.certificate(cert))
      dc <- c match
        case ConwayTxCert.ConwayTxCertDeleg(d) => Right(d)
        case _ => skip[ConwayDelegCert](Unsupportable.OutsideRule(Rule.Deleg))
      out <- judged(EraCertsRun.deleg(globals, ConwayDelegEnv[Conway](pp, pools), cs, dc))(
        (s: ConwayCertState) => SpecRealisation.delegStateBack(s.dState).map(S.delegStateNode)
      )
    yield out

  /** POOL at epoch 2, as the replay runs it (`S.PoolEnv (EpochNo 2) pp`, `Certificates.hs:137-138`,
    * cardano-ledger-dataset f8ee225f): the spec's POOL has no epoch.
    */
  private def pool(inputs: Inputs): Step[Outcome] =
    for
      pp0 <- decoded(inputs.environment)(S.protocolParameters)
      state <- decoded(inputs.state)(S.poolState)
      cert <- signal(Rule.Pool, inputs).flatMap(b => decoded(b)(S.certificate))
      pp <- realised(SpecRealisation.pparams(pp0))
      deps <- realised(SpecRealisation.deposits(pp0))
      ps <- realised(SpecRealisation.poolPState(state, deps))
      _ <- lossless(Rule.Pool, state, SpecRealisation.poolStateBack(ps))
      c <- realised(SpecRealisation.certificate(cert))
      pc <- c match
        case ConwayTxCert.ConwayTxCertPool(p) => Right(p)
        case _ => skip[PoolCert](Unsupportable.OutsideRule(Rule.Pool))
      out <- judged(
        EraCertsRun.pool(globals, PoolEnv[Conway](EpochNo.fromUnsigned(2L), pp), ps, pc)
      )((s: PState) => SpecRealisation.poolStateBack(s).map(S.poolStateNode))
    yield out

  /** What CERT, GOVCERT and CERTS share: the environment and the state, realised. */
  private final case class Realised(
      env: S.CertEnv,
      pp: xyz.kd5ujc.scarab.ledger.era.PParams[Conway],
      epoch: EpochNo,
      committee: xyz.kd5ujc.scarab.ledger.Committee,
      state: ConwayCertState
  )

  private def certInputs(rule: Rule, inputs: Inputs): Step[Realised] =
    for
      env <- decoded(inputs.environment)(S.certEnv)
      state <- decoded(inputs.state)(S.certState)
      pp <- realised(SpecRealisation.pparams(env.pparams))
      deps <- realised(SpecRealisation.deposits(env.pparams))
      epoch <- realised(SpecRealisation.epoch(env.epoch))
      committee <- realised(SpecRealisation.committee(env.coldCreds))
      cs <- realised(SpecRealisation.certState(state, deps))
      _ <- lossless(rule, state, SpecRealisation.certStateBack(cs))
    yield Realised(env, pp, epoch, committee, cs)

  private val certStateBack: ConwayCertState => SpecRealisation.Written[Node] =
    s => SpecRealisation.certStateBack(s).map(S.certStateNode)

  /** CERT and GOVCERT (`runCert`, `Certificates.hs:134-142`, cardano-ledger-dataset f8ee225f): the
    * environment's votes and withdrawals are CERTS's, not theirs, so a case that has any is
    * unsupported rather than judged without them.
    */
  private def certRule(rule: Rule, inputs: Inputs): Step[Outcome] =
    for
      r <- certInputs(rule, inputs)
      _ <-
        if r.env.votes.isEmpty && r.env.withdrawals.isEmpty then Right(())
        else skip[Unit](Unsupportable.UnreadEnvironment(rule))
      cert <- signal(rule, inputs).flatMap(b => decoded(b)(S.certificate))
      c <- realised(SpecRealisation.certificate(cert))
      out <- rule match
        case Rule.GovCert =>
          c match
            case ConwayTxCert.ConwayTxCertGov(g) =>
              judged(
                EraCertsRun.govCert(
                  globals,
                  ConwayGovCertEnv[Conway](r.pp, r.epoch, Some(r.committee), Map.empty),
                  r.state,
                  g
                )
              )(certStateBack)
            case _ => skip[Outcome](Unsupportable.OutsideRule(rule))
        case _ =>
          judged(
            EraCertsRun.cert(
              globals,
              CertEnv[Conway](r.pp, r.epoch, Some(r.committee), Map.empty),
              r.state,
              c
            )
          )(certStateBack)
    yield out

  /** CERTS on the certificates, and PRE-CERT as CERTS on none (`certRow`,
    * `Certificates.hs:126-133`, cardano-ledger-dataset f8ee225f): the environment's withdrawals and
    * votes are its transaction's ([[transaction]]).
    */
  private def certs(
      rule: Rule,
      inputs: Inputs,
      certificates: Step[Vector[S.Certificate]]
  ): Step[Outcome] =
    for
      r <- certInputs(rule, inputs)
      spec <- certificates
      cs <- spec.traverse(c => realised(SpecRealisation.certificate(c)))
      tx <- transaction(r.env)
      out <- judged(
        EraCertsRun.certs(
          globals,
          CertsEnv[Conway](tx, r.pp, r.epoch, Some(r.committee), Map.empty),
          r.state,
          cs
        )
      )(certStateBack)
    yield out

  // ---- the transaction of CERTS's environment

  private def node(v: Value): Node = Node(v, Bytes.empty)
  private def nat(n: BigInt): Node = node(Value.UInt(n))
  private def bytesNode(b: Bytes): Node = node(Value.ByteString(b))
  private def arr(xs: Node*): Node = node(Value.Arr(xs.toVector))

  /** The bytes of a credential's hash. */
  private def hash(c: S.Credential): Step[(Boolean, Bytes)] = c match
    case S.Credential.KeyHashObj(id) => realised(SpecRealisation.hashAt(28, id)).map(false -> _)
    case S.Credential.ScriptObj(id)  => realised(SpecRealisation.hashAt(28, id)).map(true -> _)

  /** A reward account's bytes: the header `0xe0` (key) or `0xf0` (script) with the network, then
    * the credential's hash (`account`, `Common.hs:135-137`, cardano-ledger-dataset f8ee225f).
    */
  private def rewardAccount(a: S.RewardAddress): Step[Node] =
    for
      net <- realised(SpecRealisation.network(a.network))
      (script, h) <- hash(a.stake)
    yield
      val header = (if script then 0xf0 else 0xe0) | net.wire
      bytesNode(Bytes.wrap(Array(header.toByte) ++ h.toArray))

  /** A voter (`voterOf`, `Common.hs:145-149`, cardano-ledger-dataset f8ee225f): a committee
    * member's hot credential, a DRep's credential, or a pool's key hash.
    */
  private def voter(v: S.GovVote): Step[Node] =
    hash(v.voter).flatMap { (script, h) =>
      v.role match
        case S.Role.CC   => Right(arr(nat(if script then 1 else 0), bytesNode(h)))
        case S.Role.DRep => Right(arr(nat(if script then 3 else 2), bytesNode(h)))
        case S.Role.SPO =>
          if script then realised(Left(Unsupported.ScriptPoolVoter(v.voter)))
          else Right(arr(nat(4), bytesNode(h)))
    }

  private def actionId(v: S.GovVote): Step[Node] =
    val (txId, index) = v.action
    for
      id <- realised(SpecRealisation.hashAt(32, txId))
      ix <- Either.cond(index <= 65535, index, Left(Unsupportable.ActionIndex(index)))
    yield arr(bytesNode(id), nat(ix))

  /** The transaction of CERTS's environment (`tx`, `Certificates.hs:155-157`,
    * cardano-ledger-dataset f8ee225f): a body with the environment's withdrawals (key 5) and votes
    * (key 19, `votes`, `Common.hs:157-162`), no inputs, no outputs and no fee, read by Conway's own
    * decoder in the 11.1 layout. The certificate rules read only its withdrawals and votes. What
    * the replay's `votes` drops, an anchor or a second vote of a voter on an action, is
    * unsupported, as is a sequence whose order the grouping by voter would lose and a withdrawal
    * past the wire's `Word64`.
    */
  def transaction(env: S.CertEnv): Step[ConwayTx] =
    for
      withdrawals <- env.withdrawals.toVector.traverse((a, c) =>
        (rewardAccount(a), realised(SpecRealisation.compact(c))).tupled.map((acc, _) =>
          acc -> nat(c)
        )
      )
      votes <- env.votes.traverse(v =>
        if v.anchor.isDefined then skip(Unsupportable.BallotAnchor(v))
        else (voter(v), actionId(v)).tupled.map(_ -> v)
      )
      byVoter <- votes.foldLeftM(Vector.empty[(Node, Vector[(Node, Node)])]) {
        case (acc, ((who, gid), v)) =>
          val procedure = arr(nat(v.vote), node(Value.Null))
          acc.indexWhere(_._1 == who) match
            case -1 => Right(acc :+ (who -> Vector(gid -> procedure)))
            case i =>
              val (w, entries) = acc(i)
              if entries.exists(_._1 == gid) then skip(Unsupportable.RepeatedVote(v))
              else if i != acc.size - 1 then skip(Unsupportable.BallotOrder(v))
              else Right(acc.updated(i, (w, entries :+ (gid -> procedure))))
      }
      body = Vector(
        Some(nat(0) -> arr()),
        Some(nat(1) -> arr()),
        Some(nat(2) -> nat(0)),
        Option.when(withdrawals.nonEmpty)(nat(5) -> node(Value.Map(withdrawals))),
        Option.when(byVoter.nonEmpty)(
          nat(19) -> node(Value.Map(byVoter.map((w, es) => w -> node(Value.Map(es)))))
        )
      ).flatten
      tx = arr(
        node(Value.Map(body)),
        node(Value.Map(Vector.empty)),
        node(Value.Bool(true)),
        node(Value.Null)
      )
      encoded <- S.bytes(tx).leftMap(e => Right(Failure.Encode(e)))
      decoded <- ConwayTx
        .fromEnvelope(encoded, StateLayout.Node11_1)
        .leftMap(e => Right(Failure.Transaction(e)))
    yield decoded
