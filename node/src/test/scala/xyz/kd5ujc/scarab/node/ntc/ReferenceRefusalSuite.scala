// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node.ntc

import xyz.kd5ujc.scarab.protocol.{
  ReferenceBuild,
  ReferenceBuildNotYet,
  StateLayout,
  UnknownReferenceBuild
}
import xyz.kd5ujc.scarab.node.mempool.LocalSubmission.message
import cats.Show
import cats.syntax.all.*
import io.circe.{Decoder, KeyDecoder, parser}
import java.nio.file.{Files, Path}
import java.security.MessageDigest
import munit.FunSuite
import scala.jdk.CollectionConverters.*
import xyz.kd5ujc.scarab.codec.{Bytes, Cbor, Value}
import xyz.kd5ujc.scarab.ledger.{ConfigError, LedgerDecodeError, LedgerDefect, TxIn, TxOut, Utxo}
import xyz.kd5ujc.scarab.ledger.rules.{EraNes, Sts, Tick, TickFailure}
import xyz.kd5ujc.scarab.ledger.state.{
  Allegra,
  Alonzo,
  Babbage,
  Conway,
  EraTag,
  Mary,
  NewEpochState,
  Shelley,
  ShelleyBasedEra,
  SlotNo,
  UtxoTables
}
import xyz.kd5ujc.scarab.protocol.Era
import xyz.kd5ujc.scarab.models.runtime.DecodeError
import xyz.kd5ujc.scarab.node.RecordedLeiosSetup
import xyz.kd5ujc.scarab.node.mempool.{
  PoolLedger,
  LocalSubmission,
  MempoolEnv,
  ConwayPoolLedger,
  MempoolState,
  Rejection,
  Source
}
import xyz.kd5ujc.scarab.storage.haskell.state.{
  HaskellLedgerFile,
  HaskellState,
  LedgerFileCodecs,
  UtxoCodecs
}

/** The reference-refusal corpus (#401, `fixtures/reference/refusals`): transactions the Haskell
  * node refused, each with the complete rejection it sent over LocalTxSubmission (every accumulated
  * predicate failure, in its order), and the ledger state, UTxO and genesis it was judged against.
  * `scripts/devnet/refusalcorpus.py` records them on the devnet; nothing here is written by hand.
  *
  * Each Conway case puts the submitted bytes through Scarab's own path: `LocalSubmission.unwrap`, a
  * mempool whose ledger is the reference's state ticked to the successor of the recorded tip, which
  * Conway's era rules judge ([[ConwayPoolLedger]]), `MempoolState.add`, and
  * `LocalSubmission.reasonItem`, which writes Conway's refusal by its era encoder. The bytes must
  * equal the reference's. An earlier-era case goes the same path, its pool's ledger the era's
  * ([[replayPreConway]], #934). A case the reference judged after admitting other transactions on
  * the same connection (`before`) is judged after Scarab's mempool admits them too, each of which
  * it must admit ([[admitted]]). Every difference fails its case. A family the manifest requires
  * for an era and no case covers fails that era's coverage test (an incomplete gate is never a
  * pass).
  *
  * Each corpus is replayed under the rules of the reference build that recorded it
  * ([[recordedBuild]]): `NodeSetup.fromFiles` with that build, which sets the ledger's build
  * through `NodeSetup.mirroring` as `follow --reference-build` does (`fromConfigFile`,
  * `fromDirectory`), and the state read in that build's layout. [[buildSensitive]] names cases
  * whose refusal another build's rules would not send, so the replay is seen to follow the corpus's
  * build.
  */
class ReferenceRefusalSuite extends FunSuite:
  import ReferenceRefusalSuite.*

  private val root = Path.of("fixtures/reference/refusals")

  private val loaded: Either[CorpusProblem, Loaded] = load(root)

  test("a corpus that names no build is 11.1's, and its node must be of the 11.1 line") {
    assertEquals(recordedBuild(None), Right(ReferenceBuild.Release11_1))
    assertEquals(recordedBuild(Some("leios-rc-2026w51")), Right(ReferenceBuild.Leios))
    // former names of the same layout, the first of which the active corpus was recorded under
    // (#1799, #1865)
    assertEquals(recordedBuild(Some("leios-rc-2026w49")), Right(ReferenceBuild.Leios))
    assertEquals(recordedBuild(Some("leios-rc-2026w50")), Right(ReferenceBuild.Leios))
    // the Leios build's former names before rc-2026w49 (#1365): rc-2026w49 changed the layout
    // (#1573), so no build reads them
    Vector("leios-b004fe0c", "leios-rc-2026w47").foreach(name =>
      assertEquals(recordedBuild(Some(name)), Left(UnknownReferenceBuild(name)))
    )
    assert(
      recordedBuild(Some("11.1.3")) match {
        case Left(UnknownReferenceBuild(_)) => true
        case _                              => false
      },
      "a patch release is not a build name"
    )
    val leiosNode = "cardano-node 11.3.0.164 - linux-x86_64 - ghc-9.6"
    val leiosRevision = ReferenceBuild.Leios.pins.node
    val current = Some(ReferenceBuild.Leios.name)
    val w44 = "b004fe0c50913dcdaa827a98e68a43d0ccce152a"
    assert(
      recordedBy(
        ReferenceBuild.Release11_1,
        None,
        "cardano-node 11.1.3 - linux-x86_64 - ghc-9.6",
        ""
      )
    )
    assert(!recordedBy(ReferenceBuild.Release11_1, None, leiosNode, leiosRevision))
    assert(recordedBy(ReferenceBuild.Leios, current, leiosNode, leiosRevision))
    assert(!recordedBy(ReferenceBuild.Leios, current, leiosNode, leiosRevision.take(8)))
    // a corpus names its node by the name it was recorded under: the current name the current
    // pin's commit in full, never a former build's
    assert(!recordedBy(ReferenceBuild.Leios, current, leiosNode, w44))
    // a corpus recorded under a former name names the commit that name stood for, not the current pin
    val w49 = Some("leios-rc-2026w49")
    assert(
      recordedBy(ReferenceBuild.Leios, w49, leiosNode, "2d43d1c55d653dcdea665f638d24bc5a5349391a")
    )
    assert(!recordedBy(ReferenceBuild.Leios, w49, leiosNode, leiosRevision))
    // every former name has its commit (#1799)
    assertEquals(formerCommits.keySet, ReferenceBuild.renamed.keySet)
  }

  loaded match
    case Left(problem) =>
      test("the refusal corpus reads")(fail(problem.show))
    case Right(corpus) =>
      test("the refusal corpus reads, every file matching its recorded hash") {
        assert(corpus.corpora.nonEmpty, "the manifest lists no corpus")
        assert(corpus.corpora.forall(c => !Retired.contains(c.path)), "a retired corpus reads")
        assertEquals(EraOnly -- corpus.corpora.map(_.path), Set.empty[String], "EraOnly names")
        buildSensitive.foreach { b =>
          val named =
            corpus.corpora.filter(_.path == b.corpus).flatMap(_.cases).count(_.label == b.label)
          assertEquals(named, 1, s"${b.corpus}/${b.label} names one case")
        }
      }
      test(
        "a corpus recorded under a name no build reads is refused by that name, and only those"
      ) {
        assertEquals(
          corpus.refused.map(r => r.path -> r.cause).toMap,
          Retired.map((path, name) => path -> UnknownReferenceBuild(name))
        )
      }
      test("the retired W44 case retains its original judgments across all six flat recordings") {
        val originals = Vector(
          (
            "certs-judgments.jsonl",
            1,
            "c425e984f83f73ff59c94eb364b0f712adcdff017984b11ef63d040069b12093"
          ),
          (
            "gov-judgments.jsonl",
            2,
            "7fd6bb47d7cec44ec5c3a309190119111a969f80863babdf5df3153bb1ca50f2"
          ),
          (
            "ledger-checks.jsonl",
            1,
            "1336a1e5b47764046cf39e1e54514d77d8be2666e3e6c08f1686cd9359bc976f"
          ),
          (
            "ledger-judgments.jsonl",
            1,
            "13946f9de12457488a6508b998ef4963b5a0b30e185422680d950d37b991e3bc"
          ),
          (
            "mempool-run.jsonl",
            1,
            "279e430e080ca455d475bb37a342256607102cb4216dd71112dd1faaa6b60b6f"
          ),
          (
            "utxo-judgments.jsonl",
            6,
            "dff11ecd69ab4f8853d498619f027221c1f782415beae179e88e85d08d4e3707"
          )
        )
        originals.foreach { (file, count, digest) =>
          val rows = FlatRecordings.archivedRows(file)
          assertEquals(rows.size, count, file)
          assertEquals(
            sha256(rows.mkString("", "\n", "\n").getBytes(java.nio.charset.StandardCharsets.UTF_8)),
            digest,
            file
          )
        }
      }
      corpus.corpora.foreach { c =>
        test(s"${c.path}: recorded by the node of its build, ${c.build.describe}") {
          assert(
            recordedBy(c.build, c.recordedAs, c.node, c.revision),
            s"${c.node} at ${c.revision} is not ${c.build.describe}"
          )
        }
        c.states.foreach { (file, bytes) =>
          test(s"${c.path}: the reference's state $file reads and writes back byte for byte") {
            val codecs = stateCodecs(c.build).fold(e => fail(e.message), identity)
            c.era match
              case RefusalEra.Shelley => roundTrip[Shelley](codecs, bytes)
              case RefusalEra.Allegra => roundTrip[Allegra](codecs, bytes)
              case RefusalEra.Mary    => roundTrip[Mary](codecs, bytes)
              case RefusalEra.Alonzo  => roundTrip[Alonzo](codecs, bytes)
              case RefusalEra.Babbage => roundTrip[Babbage](codecs, bytes)
              case RefusalEra.Conway  => roundTrip[Conway](codecs, bytes)
          }
        }
        c.utxos.foreach { (file, bytes) =>
          test(s"${c.path}: the reference's UTxO $file reads and writes back byte for byte") {
            val utxo = UtxoCodecs.utxo.decodeBytes(bytes).fold(e => fail(e.render), identity)
            assertEquals(UtxoCodecs.utxo.write(utxo).map(_.hex), Right(bytes.hex))
          }
        }
        c.cases.foreach { rc =>
          test(s"${c.path}/${rc.label} [${rc.families.mkString(" ")}]") {
            replay(c, rc, c.build) match
              case Left(problem) => fail(problem.show)
              case Right(Judgement.Refused(reason)) =>
                assertEquals(reason.hex, rc.reason.hex, difference(reason, rc))
              case Right(other) => fail(s"Scarab ${other.show}; the reference refused it")
          }
        }
      }
      buildSensitive.foreach { b =>
        test(s"${b.corpus}/${b.label} under the rules of ${b.other.describe} is not its refusal") {
          val found = corpus.corpora
            .find(_.path == b.corpus)
            .flatMap(c => c.cases.find(_.label == b.label).map(c -> _))
          found match
            case None => fail(s"${b.corpus}/${b.label} is not in the corpus")
            case Some((c, rc)) =>
              assertNotEquals(b.other, c.build, "the other build is the corpus's own")
              replay(c, rc, b.other) match
                case Left(problem) => fail(problem.show)
                case Right(Judgement.Refused(reason)) =>
                  assertNotEquals(reason.hex, rc.reason.hex)
                  // Both nodes have an independent capture of the same bootstrap-attribute
                  // condition in Conway, so the complete alternate-build response is known.
                  val bootstrap = Set(W49Bootstrap, "conway-bootstrap-attributes")
                  if bootstrap(c.path) then
                    val other = corpus.corpora
                      .filter(o => o.build == b.other && bootstrap(o.path))
                      .flatMap(_.cases)
                      .filter(_.label == b.label)
                    assertEquals(other.map(_.reason.hex), Vector(reason.hex), b.other.describe)
                case Right(other) => fail(s"Scarab ${other.show}; the reference refused it")
        }
      }
      // The manifest's coverage is what the 11.1 corpus must hold: a case recorded from another build
      // covers none of it.
      corpus.coverage.toVector.sortBy(_._1.ordinal).foreach { (era, required) =>
        test(s"coverage: every required $era family has a reference refusal") {
          val covered =
            corpus.corpora
              .filter(_.build == ReferenceBuild.Release11_1)
              .flatMap(_.cases)
              .filter(_.era == era)
              .flatMap(_.families)
              .toSet
          val missing = required.filterNot(covered)
          assert(
            missing.isEmpty,
            s"incomplete: no $era case covers ${missing.mkString(", ")}"
          )
        }
      }

  private def roundTrip[E <: EraTag](codecs: LedgerFileCodecs, bytes: Bytes)(using
      ShelleyBasedEra[E]
  ): Unit =
    val codec = codecs.newEpochState[E]
    val nes = codec.decodeBytes(bytes, HaskellState.limits).fold(e => fail(e.render), identity)
    assertEquals(codec.write(nes).map(_.hex), Right(bytes.hex))

  /** What Scarab answers for one case, from the recorded state, under the rules of `rules`. */
  private def replay(
      c: Corpus,
      rc: RefusalCase,
      rules: ReferenceBuild
  ): Either[ReplayProblem, Judgement] = rc.era match
    case RefusalEra.Shelley => replayPreConway[Shelley](c, rc, rules)
    case RefusalEra.Allegra => replayPreConway[Allegra](c, rc, rules)
    case RefusalEra.Mary    => replayPreConway[Mary](c, rc, rules)
    case RefusalEra.Alonzo  => replayPreConway[Alonzo](c, rc, rules)
    case RefusalEra.Babbage => replayPreConway[Babbage](c, rc, rules)
    case RefusalEra.Conway  => replayConway(c, rc, rules)

  /** A pre-Conway case through Scarab's own path, as a Conway case goes: `LocalSubmission.unwrap`,
    * a mempool whose ledger is the reference's state ticked to the successor of the recorded tip
    * (the pool's ledger of the era, [[PoolLedger.of]], whose rule is the era's LEDGER on the era's
    * types), `MempoolState.add`, and `LocalSubmission.reasonItem` in the era's encoding.
    */
  private def replayPreConway[E <: EraTag](c: Corpus, rc: RefusalCase, rules: ReferenceBuild)(using
      era: ShelleyBasedEra[E]
  ): Either[ReplayProblem, Judgement] =
    for
      at <- recorded[E](c, rc, rules)
      env = at.env
      slot <- SlotNo
        .fromBigInt(rc.tipSlot + 1)
        .leftMap(e => ReplayProblem.Tick(TickFailure.Vocab(e)))
      ticked <- Sts(Tick.sts[E])(env.rules, (), at.nes, slot).leftMap(ReplayProblem.Tick(_))
      of <- PoolLedger.of(EraNes.InEra(era, ticked), rules).leftMap(ReplayProblem.Pool(_))
      ledger <- of.leftMap(ReplayProblem.NoLedger(_))
      pool <- admitted(MempoolState.empty(Right(ledger), rc.tipSlot, None), rc, env, rc.era.wire)
    yield submitted(pool, rc, env, rc.era.wire)

  private def replayConway(
      c: Corpus,
      rc: RefusalCase,
      rules: ReferenceBuild
  ): Either[ReplayProblem, Judgement] =
    for
      at <- recorded[Conway](c, rc, rules)
      env = at.env
      slot <- SlotNo
        .fromBigInt(rc.tipSlot + 1)
        .leftMap(e => ReplayProblem.Tick(TickFailure.Vocab(e)))
      ticked <- Sts(Tick.sts[Conway])(env.rules, (), at.nes, slot).leftMap(ReplayProblem.Tick(_))
      ledger <- ConwayPoolLedger.of(ticked).leftMap(ReplayProblem.Params(_))
      pool <- admitted(MempoolState.empty(Right(ledger), rc.tipSlot, None), rc, env, Era.Conway)
    yield submitted(pool, rc, env, Era.Conway)

  /** The mempool after the transactions the reference admitted before the case (`before`), each put
    * through Scarab's path in turn, as the reference's mempool held them when it judged the case.
    */
  private def admitted(
      pool: MempoolState,
      rc: RefusalCase,
      env: MempoolEnv,
      era: Era
  ): Either[ReplayProblem, MempoolState] =
    rc.before.zipWithIndex.foldLeftM(pool) { case (held, (raw, index)) =>
      LocalSubmission
        .unwrap(raw)
        .flatMap(held.add(_, env, Source.Local))
        .bimap(rejection => ReplayProblem.Before(index, judge(rejection, era)), _._1)
    }

  /** What Scarab answers for the case's item, put to `pool` through its node-to-client path. */
  private def submitted(pool: MempoolState, rc: RefusalCase, env: MempoolEnv, era: Era): Judgement =
    LocalSubmission
      .unwrap(rc.item)
      .flatMap(submission => pool.add(submission, env, Source.Local).map(_ => ()))
      .fold(judge(_, era), _ => Judgement.Accepted)

  /** Where the two refusals part: the failure counts and the first failure that differs. */
  private def difference(scarab: Bytes, rc: RefusalCase): String =
    val ours = failures(scarab)
    val theirs = failures(rc.reason)
    val first = ours.zip(theirs).indexWhere(_ != _)
    val at = if first >= 0 then first else math.min(ours.size, theirs.size)
    s"Scarab's refusal differs from the reference's: Scarab reports ${ours.size} failure(s), the " +
      s"reference ${theirs.size} (${rc.families.mkString(", ")}); they part at failure ${at + 1}"

  private def judge(rejection: Rejection, era: Era): Judgement =
    LocalSubmission
      .reasonItem(rejection, Some(era))
      .fold(Judgement.Unavailable(_), Judgement.Refused(_))

object ReferenceRefusalSuite:
  /** The corpora recorded for the era rules alone (#85 stage 3, slice C2c): this suite binds the
    * era rules to them, and the suites that compare the era rules with the flat ones leave them out
    * of those comparisons, which stage 3 retires, and of the bytes the flat encoder wrote before it
    * was deleted (`fixtures/conway-flat-refusals`), and keep them in their era rules' own
    * assertions. On these corpora the flat rules differed from the reference where the era rules do
    * not: the flat GOV, deleted since, listed a refusal's votes, voters and accounts in the order
    * the body's maps arrived in
    * (https://github.com/KD5UJC-XYZ/scarab/issues/85#issuecomment-7054122427). A case judged after
    * items the reference admitted first (`before`) is not one a single rule can judge from the
    * recorded state, so a suite judging one rule leaves those out too.
    */
  val EraOnly: Set[String] =
    Set(
      "conway-constructors",
      "conway-gov-order",
      "conway-mempool",
      "conway-constructors-v11",
      W49Bootstrap
    )

  /** Whether the case labelled `corpus/label` is of a corpus of [[EraOnly]]: the flat comparisons
    * leave it out, the era rules' own assertions keep it.
    */
  def eraOnly(label: String): Boolean = EraOnly.exists(c => label.startsWith(s"$c/"))

  /** A case whose refusal the rules of `other`, a build other than its corpus's, would not send:
    * replayed under them, Scarab's refusal must differ from the recorded one. Each shows that the
    * replay follows the corpus's build.
    */
  final case class BuildSensitive(corpus: String, label: String, other: ReferenceBuild)

  /** The withdrawals 11.1 refuses in CERTS below version 11, recorded at version 10, which the
    * Leios build's LEDGER refuses at every version (`MovedWithdrawals`,
    * https://github.com/KD5UJC-XYZ/scarab/issues/85#issuecomment-7055304484): replayed under the
    * Leios build's rules, the mempool sends LEDGER's refusal, not the recorded one.
    */
  private val movedWithdrawals: Vector[BuildSensitive] =
    Vector(
      "withdrawal-more-than-balance",
      "withdrawal-unregistered-account",
      "withdrawal-network-flag-true"
    ).map(BuildSensitive("conway-devnet", _, ReferenceBuild.Leios))

  /** The bootstrap-attribute case (#832), refused as `OutputBootAddrAttrsTooBig` by the Leios build
    * and as `OutputTooBigUTxO` by 11.1 from Allegra on (the injection each era's LEDGER selects by
    * the build, `LedgerMempoolEra.injectShelley`): each corpus that holds it, against the other
    * build. The W49 capture supplements the original W44 corpus, whose build name is retired.
    */
  val buildSensitive: Vector[BuildSensitive] =
    val label = "utxo-bootstrap-attributes-too-big"
    Vector("allegra", "mary", "alonzo", "babbage", "conway").map(era =>
      BuildSensitive(s"$era-bootstrap-attributes", label, ReferenceBuild.Leios)
    ) ++ Vector(
      BuildSensitive(W49Bootstrap, label, ReferenceBuild.Release11_1)
    ) ++ movedWithdrawals

  /** The build a corpus was recorded from: the one its `corpus.json` names (`referenceBuild`), and
    * 11.1 for a corpus that names none, as every corpus recorded before corpora named their build
    * (#826) is. [[recordedBy]] checks either against the node that recorded the corpus.
    */
  def recordedBuild(named: Option[String]): Either[UnknownReferenceBuild, ReferenceBuild] =
    named.fold(Right(ReferenceBuild.Release11_1))(ReferenceBuild.recorded)

  /** The node commit each former name of a build stood for (`ReferenceBuild.renamed`), as the
    * corpora recorded under it name it in full (`refusalcorpus.RENAMED`): rc-2026w49's node and
    * rc-2026w50's, whose layout rc-2026w50 and rc-2026w51 kept (#1799, #1865). The names before
    * them are of the layout before rc-2026w49's, which no build reads (#1573).
    */
  val formerCommits: Map[String, String] =
    Map(
      "leios-rc-2026w49" -> "2d43d1c55d653dcdea665f638d24bc5a5349391a",
      "leios-rc-2026w50" -> "abef1282d116c90edf22b16b859412eb19dc345d"
    )

  /** The active W49 recording of the bootstrap-attribute case. */
  final val W49Bootstrap = "conway-bootstrap-attributes-leios-w49"

  /** The corpora recorded under a name no build reads, by path, with that name: the Leios build's
    * former name `leios-b004fe0c` (rc-2026w44), whose layout rc-2026w49 changed (#1573). [[load]]
    * refuses each by its name and reads the rest; any other corpus it cannot read fails the load.
    */
  val Retired: Map[String, String] =
    Map("conway-bootstrap-attributes-leios-b004fe0c" -> "leios-b004fe0c")

  /** Whether the node that recorded a corpus, by its `cardano-node --version` line `node` and its
    * revision, is `build` under the name the corpus records, `recordedAs`: a stable build by its
    * release line, an unstable one by its full commit, the current pin's under the current name and
    * the one a former name stood for under that name ([[formerCommits]]).
    */
  def recordedBy(
      build: ReferenceBuild,
      recordedAs: Option[String],
      node: String,
      revision: String
  ): Boolean =
    build.stability match
      case ReferenceBuild.Stability.Stable | ReferenceBuild.Stability.PreRelease =>
        node.startsWith(s"cardano-node ${build.name}.")
      case ReferenceBuild.Stability.Unstable =>
        recordedAs.flatMap(formerCommits.get).fold(revision == build.pins.node)(_ == revision)

  /** The codecs of the reference's state in the layout `build` writes, or why there are none. */
  def stateCodecs(build: ReferenceBuild): Either[ReferenceBuildNotYet, LedgerFileCodecs] =
    StateLayout.of(build).map(HaskellLedgerFile.codecs)

  /** The failures of a Conway `ApplyTxErr` `[[era, [failure, ...]]]`, as their bytes; none when the
    * item is not one.
    */
  private def failures(reason: Bytes): Vector[Bytes] =
    Cbor.decode(reason).toOption.map(_.value).toVector.flatMap {
      case Value.Arr(Vector(outer)) =>
        outer.value match
          case Value.Arr(Vector(_, list)) =>
            list.value match
              case Value.Arr(fs) => fs.map(_.original)
              case _             => Vector.empty
          case _ => Vector.empty
      case _ => Vector.empty
    }

  /** The eras the manifest can require coverage of. */
  enum RefusalEra(val wire: Era):
    case Shelley extends RefusalEra(Era.Shelley)
    case Allegra extends RefusalEra(Era.Allegra)
    case Mary extends RefusalEra(Era.Mary)
    case Alonzo extends RefusalEra(Era.Alonzo)
    case Babbage extends RefusalEra(Era.Babbage)
    case Conway extends RefusalEra(Era.Conway)

  object RefusalEra:
    private val byName = values.map(e => e.toString.toLowerCase -> e).toMap
    given Decoder[RefusalEra] = Decoder.decodeString.emap(n => byName.get(n).toRight(s"era $n"))
    given KeyDecoder[RefusalEra] = KeyDecoder.instance(byName.get)

  /** The rule a predicate failure belongs to, as `refusalcorpus.family` reads it from the
    * reference's constructor tags.
    */
  enum Family:
    case UTXO, UTXOW, UTXOS, PPUP, LEDGER, CERTS, DELEGS, DELEG, POOL, GOVCERT, GOV, MEMPOOL

  object Family:
    private val byName = values.map(f => f.toString -> f).toMap
    given Decoder[Family] = Decoder.decodeString.emap(n => byName.get(n).toRight(s"family $n"))

  /** The reference's state with its UTxO, which UTxO-HD keeps out of `DebugNewEpochState`. */
  private[ntc] def withUtxo[E <: EraTag](
      nes: NewEpochState[E],
      utxo: Map[TxIn, TxOut]
  ): NewEpochState[E] =
    NewEpochState
      .ledger[E]
      .modify(ls => ls.copy[E](utxo = ls.utxo.copy(utxo = UtxoTables(Utxo.fromMap(utxo)))))(nes)

  /** A case's recorded state, with its UTxO, and the environment of the corpus genesis. */
  final case class Recorded[E <: EraTag](nes: NewEpochState[E], env: MempoolEnv)

  /** The recorded state of a case of era `E`, with its UTxO, read in the layout of the corpus's
    * build, and the environment of its genesis with the ledger following `rules`.
    */
  def recorded[E <: EraTag](c: Corpus, rc: RefusalCase, rules: ReferenceBuild)(using
      ShelleyBasedEra[E]
  ): Either[ReplayProblem, Recorded[E]] =
    for
      setup <- RecordedLeiosSetup
        .fromFiles(c.build)(name => c.genesis.get(name).map(_.toArray))
        .leftMap(ReplayProblem.Genesis(_))
      state <- c.states.get(rc.state).toRight(ReplayProblem.NoFile(rc.state))
      utxoBytes <- c.utxos.get(rc.utxo).toRight(ReplayProblem.NoFile(rc.utxo))
      codecs <- stateCodecs(c.build).leftMap(ReplayProblem.Layout(_))
      nes <- codecs
        .newEpochState[E]
        .decodeBytes(state, HaskellState.limits)
        .leftMap(ReplayProblem.State(_))
      utxo <- UtxoCodecs.utxo.decodeBytes(utxoBytes).leftMap(ReplayProblem.Utxo(_))
    yield Recorded(
      withUtxo(nes, utxo),
      MempoolEnv(
        setup.mirroring(rules).globals,
        setup.geometry,
        xyz.kd5ujc.scarab.plutus.ScarabEvaluator.default,
        xyz.kd5ujc.scarab.plutus.ScarabEvaluator.defaultDecoder
      )
    )

  enum Judgement:
    case Refused(reason: Bytes)
    case Accepted
    case Unavailable(failure: xyz.kd5ujc.scarab.node.mempool.LocalSubmission.NoReply)
    case NotRefused(defect: LedgerDefect)

  object Judgement:
    given Show[Judgement] = Show.show {
      case Refused(r)     => s"refused it with ${r.hex}"
      case Accepted       => "accepted it"
      case Unavailable(f) => s"could not judge it: ${f.message}"
      case NotRefused(f)  => s"did not judge it: ${f.message}"
    }

  enum ReplayProblem:
    case Genesis(error: ConfigError)
    case Layout(cause: ReferenceBuildNotYet)
    case NoFile(file: String)
    case State(error: DecodeError)
    case Utxo(error: DecodeError)
    case Tick(failure: TickFailure)
    case Params(error: xyz.kd5ujc.scarab.ledger.era.PParamsError)
    case Pool(failure: PoolLedger.Failure)
    case NoLedger(why: xyz.kd5ujc.scarab.node.read.ConwayView.Unavailable)
    case Item
    case Transaction(error: LedgerDecodeError)
    case Before(index: Int, judgement: Judgement)

  object ReplayProblem:
    given Show[ReplayProblem] = Show.show {
      case Genesis(e)     => s"the corpus genesis does not set up a node: ${e.message}"
      case Layout(e)      => s"the corpus's build has no state layout here: ${e.message}"
      case NoFile(f)      => s"the case names $f, which the corpus does not hold"
      case State(e)       => s"the reference's state does not decode: ${e.render}"
      case Utxo(e)        => s"the reference's UTxO does not decode: ${e.render}"
      case Tick(f)        => s"the state does not tick to the next slot: ${f.show}"
      case Params(e)      => s"the parameters in force are not Conway's: $e"
      case Pool(f)        => s"the pool has no ledger of the state: $f"
      case NoLedger(why)  => s"the pool has no ledger of the state: $why"
      case Item           => "the case's item is not `[expected era index, #6.24(tx)]`"
      case Transaction(e) => s"Scarab does not decode the transaction: ${e.message}"
      case Before(i, j) =>
        s"the reference admitted transaction ${i + 1} before the case, and Scarab ${j.show}"
    }

  enum CorpusProblem:
    case UnknownBuild(file: Path, cause: UnknownReferenceBuild)
    case Unreadable(file: Path)
    case Json(file: Path, error: io.circe.Error)
    case HashMismatch(file: Path, recorded: String, actual: String)
    case Unlisted(file: Path)
    case Hex(file: Path, field: String)
    case UnsupportedFormat(file: Path, version: Int)

  object CorpusProblem:
    given Show[CorpusProblem] = Show.show {
      case UnknownBuild(f, cause)  => s"$f: ${cause.message}"
      case Unreadable(f)           => s"$f cannot be read"
      case Json(f, e)              => s"$f: ${e.getMessage}"
      case HashMismatch(f, r, a)   => s"$f has sha256 $a, the corpus records $r"
      case Unlisted(f)             => s"$f is in the corpus but not listed in its corpus.json"
      case Hex(f, field)           => s"$f: $field is not hexadecimal"
      case UnsupportedFormat(f, v) => s"$f: unsupported corpus format $v"
    }

  private final case class ManifestEntry(path: String, sha256: String) derives Decoder
  private final case class Manifest(
      format: Int,
      coverage: Map[RefusalEra, Vector[Family]],
      corpora: Vector[ManifestEntry]
  ) derives Decoder
  private final case class CaseEntry(file: String, sha256: String) derives Decoder
  private final case class ReferenceNode(node: String, revision: String) derives Decoder
  private final case class Provenance(reference: ReferenceNode) derives Decoder
  private final case class CorpusFile(
      format: Int,
      era: RefusalEra,
      referenceBuild: Option[String],
      provenance: Provenance,
      genesis: Map[String, String],
      cases: Vector[CaseEntry]
  ) derives Decoder
  private final case class Tip(slot: BigInt, hash: String) derives Decoder
  private final case class CaseFile(
      label: String,
      era: RefusalEra,
      families: Vector[Family],
      item: String,
      tip: Tip,
      state: String,
      utxo: String,
      reason: String,
      before: Option[Vector[String]]
  ) derives Decoder

  /** One recorded refusal: the submitted LocalTxSubmission item and the reference's reason item,
    * and the items the reference admitted on the same connection just before it (`before`), whose
    * mempool it judged the case against.
    */
  final case class RefusalCase(
      label: String,
      era: RefusalEra,
      families: Vector[Family],
      item: Bytes,
      before: Vector[Bytes],
      tipSlot: BigInt,
      state: String,
      utxo: String,
      reason: Bytes
  )

  /** A corpus directory: its cases and the content-addressed states and UTxOs they name, the build
    * that recorded it and that node's version line and revision.
    */
  final case class Corpus(
      path: String,
      era: RefusalEra,
      build: ReferenceBuild,
      recordedAs: Option[String],
      node: String,
      revision: String,
      cases: Vector[RefusalCase],
      states: Map[String, Bytes],
      utxos: Map[String, Bytes],
      genesis: Map[String, Bytes]
  )

  /** A corpus of [[Retired]], refused by the name it was recorded under. */
  final case class Refused(path: String, cause: UnknownReferenceBuild)

  final case class Loaded(
      coverage: Map[RefusalEra, Vector[Family]],
      corpora: Vector[Corpus],
      refused: Vector[Refused]
  )

  private def sha256(bytes: Array[Byte]): String =
    MessageDigest.getInstance("SHA-256").digest(bytes).map("%02x".format(_)).mkString

  private def read(file: Path): Either[CorpusProblem, Array[Byte]] =
    Either
      .catchOnly[java.io.IOException](Files.readAllBytes(file))
      .leftMap(_ => CorpusProblem.Unreadable(file))

  private def pinned(file: Path, recorded: String): Either[CorpusProblem, Array[Byte]] =
    read(file).flatMap { bytes =>
      val actual = sha256(bytes)
      Either.cond(actual == recorded, bytes, CorpusProblem.HashMismatch(file, recorded, actual))
    }

  private def json[A: Decoder](file: Path, bytes: Array[Byte]): Either[CorpusProblem, A] =
    parser.decode[A](new String(bytes, "UTF-8")).leftMap(CorpusProblem.Json(file, _))

  private def hex(file: Path, field: String, text: String): Either[CorpusProblem, Bytes] =
    Bytes.fromHex(text).leftMap(_ => CorpusProblem.Hex(file, field))

  /** The files of `dir` (relative to `base`), sorted; none when it does not exist. */
  private def listed(base: Path, dir: String): Either[CorpusProblem, Vector[String]] =
    val d = base.resolve(dir)
    if !Files.isDirectory(d) then Right(Vector.empty)
    else
      Either
        .catchOnly[java.io.IOException](
          Files.list(d).iterator().asScala.map(p => s"$dir/${p.getFileName}").toVector.sorted
        )
        .leftMap(_ => CorpusProblem.Unreadable(d))

  /** Files whose name is the sha256 of their content. */
  private def addressed(base: Path, dir: String): Either[CorpusProblem, Map[String, Bytes]] =
    listed(base, dir).flatMap(_.traverse { name =>
      val file = base.resolve(name)
      pinned(file, file.getFileName.toString.stripSuffix(".cbor")).map(b =>
        name -> Bytes.fromArray(b)
      )
    }.map(_.toMap))

  private def corpus(root: Path, entry: ManifestEntry): Either[CorpusProblem, Corpus] =
    val base = root.resolve(entry.path)
    val meta = base.resolve("corpus.json")
    for
      bytes <- pinned(meta, entry.sha256)
      file <- json[CorpusFile](meta, bytes)
      _ <- Either.cond(
        file.format == 1 || file.format == 2,
        (),
        CorpusProblem.UnsupportedFormat(meta, file.format)
      )
      // Genesis files are shared between corpora, stored once under their pinned hash.
      genesis <- file.genesis.toVector
        .traverse((name, h) =>
          pinned(root.resolve("genesis").resolve(s"$h-$name"), h)
            .map(b => name -> Bytes.fromArray(b))
        )
        .map(_.toMap)
      present <- listed(base, "cases")
      _ <- present
        .find(p => !file.cases.exists(_.file == p))
        .map(base.resolve)
        .map(CorpusProblem.Unlisted(_))
        .toLeft(())
      cases <- file.cases
        .traverse { e =>
          val path = base.resolve(e.file)
          for
            raw <- pinned(path, e.sha256)
            records <-
              if file.format == 1 then json[CaseFile](path, raw).map(Vector(_))
              else
                new String(raw, "UTF-8").linesIterator.toVector
                  .traverse(line => json[CaseFile](path, line.getBytes("UTF-8")))
            decoded <- records.traverse { c =>
              for
                item <- hex(path, "item", c.item)
                before <- c.before.combineAll.traverse(hex(path, "before", _))
                reason <- hex(path, "reason", c.reason)
              yield RefusalCase(
                c.label,
                c.era,
                c.families,
                item,
                before,
                c.tip.slot,
                c.state,
                c.utxo,
                reason
              )
            }
          yield decoded
        }
        .map(_.flatten)
      states <- addressed(base, "states")
      utxos <- addressed(base, "utxo")
      _ <- cases.traverse_ { c =>
        Either.cond(
          states.contains(c.state),
          (),
          CorpusProblem.Unreadable(base.resolve(c.state))
        ) *>
          Either.cond(utxos.contains(c.utxo), (), CorpusProblem.Unreadable(base.resolve(c.utxo)))
      }
      build <- recordedBuild(file.referenceBuild).leftMap(CorpusProblem.UnknownBuild(meta, _))
    yield Corpus(
      entry.path,
      file.era,
      build,
      file.referenceBuild,
      file.provenance.reference.node,
      file.provenance.reference.revision,
      cases,
      states,
      utxos,
      genesis
    )

  /** The manifest and every corpus it lists, each file checked against its recorded hash; a corpus
    * of [[Retired]] recorded under a name no build reads is refused by that name, not read.
    */
  def load(root: Path): Either[CorpusProblem, Loaded] =
    val file = root.resolve("manifest.json")
    for
      bytes <- read(file)
      manifest <- json[Manifest](file, bytes)
      outcomes <- manifest.corpora.traverse(e =>
        corpus(root, e) match
          case Left(CorpusProblem.UnknownBuild(_, cause)) if Retired.contains(e.path) =>
            Right(Left(Refused(e.path, cause)))
          case other => other.map(Right(_))
      )
    yield Loaded(
      manifest.coverage,
      outcomes.flatMap(_.toOption),
      outcomes.flatMap(_.left.toOption)
    )
