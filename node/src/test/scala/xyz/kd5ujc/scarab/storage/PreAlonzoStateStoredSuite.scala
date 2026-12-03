// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.storage

import cats.Monoid
import java.nio.file.{Files, Path}
import munit.FunSuite
import xyz.kd5ujc.scarab.codec.{Bytes, Cbor, Node, Rational, Value}
import xyz.kd5ujc.scarab.consensus.state.MirrorStep
import xyz.kd5ujc.scarab.ledger.{Nonce, ProtocolParams, UpdateChecks}
import xyz.kd5ujc.scarab.ledger.era.{
  EraAccounts,
  EraGov,
  EraPParams,
  KeptProposedPPUpdates,
  Obligations,
  ShelleyEraAccounts,
  ShelleyGovStateRecord
}
import xyz.kd5ujc.scarab.ledger.era.rules.ShelleyPpup
import xyz.kd5ujc.scarab.ledger.rules.{EraLedger, EraNes, ShelleyCertOps}
import xyz.kd5ujc.scarab.ledger.state.{
  Allegra,
  EraTag,
  FuturePParams as StoredFuturePParams,
  Mary,
  NewEpochState,
  Shelley,
  ShelleyAccounts,
  ShelleyBasedEra,
  ShelleyCertState,
  ShelleyGovState as StoredShelleyGovState,
  Sorted,
  Word64
}
import xyz.kd5ujc.scarab.models.runtime.Codec
import xyz.kd5ujc.scarab.node.read.ErasStates
import xyz.kd5ujc.scarab.protocol.Era
import xyz.kd5ujc.scarab.storage.haskell.state.{
  HaskellState,
  HaskellStateCodecs,
  NativeStateCodecs,
  ReferenceLayout
}

/** Shelley's, Allegra's and Mary's state classes over every recorded state of those eras the
  * repository holds, against the flat state the node keeps: the Haskell states `shelley-1000`,
  * `allegra-1800` and `mary-2308`, the native V10 snapshots of the three eras, and every state of
  * the era-walking capture after a block of each ([[ErasStates]]), as `BabbageStateStoredSuite`
  * holds Babbage's.
  *
  *   - The governance state is read into the era's record (`ShelleyGovStateRecord.fromStored`) and
  *     written back identical: the flat record, and the state's bytes the codec writes, over the
  *     record and over parameters holding none of the era's values (a sentinel), so a field the
  *     glue dropped would show.
  *   - Each proposal keeps its stored bytes, and applied to the current parameters sets what the
  *     flat update sets; a timely vote on the record's proposals, at every quorum from one to one
  *     past their number, is written back as the flat rule's (`UpdateChecks.voted`).
  *   - The accounts read through the era's accounts classes are the flat ones, and unregistering
  *     and registering each account gives what the flat DELEG's functions give.
  *
  * Each corpus's counts are asserted, so that a state holding nothing is seen as such.
  */
class PreAlonzoStateStoredSuite extends FunSuite:
  /** The era's governance family is Shelley's record, its accounts and their states Shelley's. */
  private type GovIs[E <: EraTag] =
    xyz.kd5ujc.scarab.ledger.era.ShelleyGovState[E] =:= xyz.kd5ujc.scarab.ledger.era.GovState[E]
  private type AccountsAre[E <: EraTag] = xyz.kd5ujc.scarab.ledger.state.Accounts[E] =:=
    ShelleyAccounts
  private type AccountIs[E <: EraTag] =
    xyz.kd5ujc.scarab.ledger.era.AccountState[E] =:=
      xyz.kd5ujc.scarab.ledger.state.ShelleyAccountState

  private def right[E, A](what: String)(e: Either[E, A]): A =
    e.fold(x => fail(s"$what: $x"), identity)

  private def items(n: Node): Vector[Node] = n.value match
    case Value.Arr(xs) => xs
    case other         => fail(s"not an array: $other")

  private def at(n: Node, path: Int*): Node = path.foldLeft(n)((m, i) => items(m)(i))

  private def decode(bytes: Bytes): Node = right("CBOR")(Cbor.decode(bytes, HaskellState.limits))

  /** The current era's index in the telescope (`[1, [telescope, ...]]`) and its `NewEpochState`. */
  private def current(root: Node): (Int, Node) =
    val telescope = items(at(root, 1, 0))
    val index = telescope.size - 1
    (index, at(root, 1, 0, index, 1, 1, 1))

  /** Parameters whose every field of Shelley's record is a value no recorded record holds. */
  private val sentinel: ProtocolParams = ProtocolParams.empty.copy(
    minFeeA = 987654321,
    minFeeB = 987654323,
    maxBlockBodySize = 987659,
    maxTxSize = 98761,
    maxBlockHeaderSize = 9871,
    keyDeposit = 987654327,
    poolDeposit = 987654329,
    eMax = 9873,
    nOpt = 9877,
    a0 = Rational(7, 13),
    rho = Rational(5, 17),
    tau = Rational(3, 19),
    d = Rational(2, 23),
    extraEntropy = Nonce.Hash(Bytes(Vector.fill[Byte](32)(0x5a))),
    protocolMajor = 1,
    protocolMinor = 9879,
    minUTxOValue = 987654337,
    minPoolCost = 987654331
  )

  /** The fields of Shelley's record (`Shelley/PParams.hs:98-133`, cardano-ledger f649f975), the
    * protocol version as its two fields.
    */
  private def shelleyFields(p: ProtocolParams): Vector[(String, String)] = Vector(
    "minFeeA" -> p.minFeeA.toString,
    "minFeeB" -> p.minFeeB.toString,
    "maxBlockBodySize" -> p.maxBlockBodySize.toString,
    "maxTxSize" -> p.maxTxSize.toString,
    "maxBlockHeaderSize" -> p.maxBlockHeaderSize.toString,
    "keyDeposit" -> p.keyDeposit.toString,
    "poolDeposit" -> p.poolDeposit.toString,
    "eMax" -> p.eMax.toString,
    "nOpt" -> p.nOpt.toString,
    "a0" -> p.a0.toString,
    "rho" -> p.rho.toString,
    "tau" -> p.tau.toString,
    "d" -> p.d.toString,
    "extraEntropy" -> p.extraEntropy.toString,
    "protocolMajor" -> p.protocolMajor.toString,
    "protocolMinor" -> p.protocolMinor.toString,
    "minUTxOValue" -> p.minUTxOValue.toString,
    "minPoolCost" -> p.minPoolCost.toString
  )

  /** What a state held: this epoch's and the next's proposals, whether its future parameters are a
    * prediction, its accounts and their pointers, and the timely votes cast on it.
    */
  final case class Counts(
      cur: Int,
      future: Int,
      futureParams: Int,
      accounts: Int,
      pointers: Int,
      votes: Int
  )

  private val none = Counts(0, 0, 0, 0, 0, 0)

  private def plus(a: Counts, b: Counts): Counts =
    Counts(
      a.cur + b.cur,
      a.future + b.future,
      a.futureParams + b.futureParams,
      a.accounts + b.accounts,
      a.pointers + b.pointers,
      a.votes + b.votes
    )

  /** How the suite reaches one era's flat records in its state. */
  final case class Access[E <: EraTag](
      gov: NewEpochState[E] => StoredShelleyGovState,
      withGov: (NewEpochState[E], StoredShelleyGovState) => NewEpochState[E],
      cert: NewEpochState[E] => ShelleyCertState
  )

  given Access[Shelley] = Access(
    _.es.ls.utxo.gov,
    (nes, g) =>
      nes.copy(es = nes.es.copy(ls = nes.es.ls.copy(utxo = nes.es.ls.utxo.copy(gov = g)))),
    _.es.ls.cert
  )
  given Access[Allegra] = Access(
    _.es.ls.utxo.gov,
    (nes, g) =>
      nes.copy(es = nes.es.copy(ls = nes.es.ls.copy(utxo = nes.es.ls.utxo.copy(gov = g)))),
    _.es.ls.cert
  )
  given Access[Mary] = Access(
    _.es.ls.utxo.gov,
    (nes, g) =>
      nes.copy(es = nes.es.copy(ls = nes.es.ls.copy(utxo = nes.es.ls.utxo.copy(gov = g)))),
    _.es.ls.cert
  )

  /** The governance state of a state read into the era's record and back, field by field against
    * the flat record, each proposal against the flat update, and voted at every quorum as the flat
    * rule votes; its counts.
    */
  private def governance[E <: EraTag](what: String, g: StoredShelleyGovState)(using
      r: ShelleyGovStateRecord[E],
      gov: EraGov[E],
      sbe: ShelleyBasedEra[E],
      gs: GovIs[E]
  ): Counts =
    given EraPParams[E] = r.pparamsOf
    val five = Word64.fromUnsigned(5L)
    val era = right(s"$what read")(ShelleyGovStateRecord.fromStored[E](g))
    assertEquals(ShelleyGovStateRecord.toStored[E](era, g, five), g, what)
    val sentinelBase = StoredShelleyGovState(
      Sorted.empty,
      Sorted.empty,
      sentinel,
      sentinel,
      StoredFuturePParams.map(g.futurePParams)(_ => sentinel)
    )
    val over = ShelleyGovStateRecord.toStored[E](era, sentinelBase, five)
    Vector(
      (
        r.storedPParams(gov.curPParamsGovStateL.get(gs(era)), sentinel),
        over.curPParams,
        g.curPParams
      ),
      (
        r.storedPParams(gov.prevPParamsGovStateL.get(gs(era)), sentinel),
        over.prevPParams,
        g.prevPParams
      )
    ).foreach { (viaLens, viaRecord, flat) =>
      shelleyFields(flat)
        .zip(shelleyFields(sentinel))
        .foreach((f, s) => assertNotEquals(f, s, s"$what: the sentinel holds a recorded value"))
      assertEquals(shelleyFields(viaLens), shelleyFields(flat), what)
      assertEquals(shelleyFields(viaRecord), shelleyFields(flat), what)
    }
    assertEquals(over.futurePParams.ordinal, g.futurePParams.ordinal, what)
    assertEquals(
      over.futurePParams.nextParams.map(shelleyFields),
      g.futurePParams.nextParams.map(shelleyFields),
      what
    )
    assertEquals(
      shelleyFields(r.storedPParams(EraGov.nextEpochPParams[E](gs(era)), sentinel)),
      shelleyFields(g.futurePParams.definite.getOrElse(g.curPParams)),
      what
    )
    assertEquals(gov.obligationGovState(gs(era)), Monoid[Obligations].empty, what)
    // each proposal keeps its bytes, and applied sets what the flat update sets
    Vector(era.sgsCurProposals -> g.curProposals, era.sgsFutureProposals -> g.futureProposals)
      .foreach { (kept, stored) =>
        assertEquals(kept.updates.keySet, stored.keySet, what)
        kept.updates.foreach { (genesis, u) =>
          assertEquals(u.stored, stored(genesis), what)
          assert(u.outside.isEmpty, s"$what: a recorded proposal holds no legacy form")
          val flat = right(s"$what flat update")(
            ProtocolParams.update[E](g.curPParams, stored(genesis))
          )
          val typed = r.storedPParams(
            r.pparamsOf.applyPPUpdates(era.sgsCurPParams, u.update),
            g.curPParams
          )
          assertEquals(typed, flat, what)
        }
      }
    // a timely update proposing nothing votes on the record's proposals as the flat rule votes, at
    // every quorum from one to one past their number
    val quorums = (1 to g.curProposals.size + 1).map(n => Word64.fromUnsigned(n.toLong))
    quorums.foreach { quorum =>
      val voted = ShelleyPpup
        .votedThisEpoch[E](era, KeptProposedPPUpdates.empty[E], era.sgsCurPParams, quorum)
      assertEquals(
        ShelleyGovStateRecord.toStored[E](voted, g, quorum),
        g.copy(futurePParams =
          StoredFuturePParams.PotentialPParamsUpdate(
            UpdateChecks.voted[E](
              g.curPParams,
              g.curProposals.iterator.map((k, u) => k.bytes -> u).toMap,
              quorum
            )
          )
        ),
        s"$what: voted at $quorum"
      )
    }
    Counts(
      g.curProposals.size,
      g.futureProposals.size,
      g.futurePParams match
        case StoredFuturePParams.NoPParamsUpdate => 0
        case StoredFuturePParams.DefinitePParamsUpdate(_) |
            StoredFuturePParams.PotentialPParamsUpdate(_) =>
          1
      ,
      0,
      0,
      quorums.size
    )

  /** The accounts of a state read through the era's accounts classes, and each account unregistered
    * and registered again by the reference's functions, against the flat DELEG's.
    */
  private def accounts[E <: EraTag](what: String, ls: EraLedger.type, nes: NewEpochState[E])(using
      a: ShelleyEraAccounts[E],
      access: Access[E],
      sbe: ShelleyBasedEra[E],
      ev: AccountsAre[E],
      st: AccountIs[E]
  ): Counts =
    val cs = access.cert(nes)
    val acc: ShelleyAccounts = cs.dState.accounts
    val accE = ev.flip(acc)
    assertEquals(
      a.accountsMapL.get(accE).unsorted.map((c, s) => c -> st(s)),
      acc.states.unsorted,
      what
    )
    assertEquals(a.accountsPtrsMapG.get(accE), acc.ptrs, what)
    assertEquals(
      EraAccounts.sumDepositsAccounts[E](accE).value,
      ls.keyDeposits(nes.es.ls),
      what
    )
    acc.states.foreach { (c, s) =>
      val (found, without) = ShelleyEraAccounts.unregisterShelleyAccount[E](c, accE)
      assertEquals(found.map(st(_)), Some(s), what)
      val flat = ShelleyCertOps.unregister(cs, c, s)
      assertEquals(ev(without), flat.dState.accounts, what)
      val again = ShelleyEraAccounts.registerShelleyAccount[E](c, s.ptr, s.deposit, None, without)
      assertEquals(
        ev(again),
        ShelleyCertOps.register(flat, c, s.ptr, s.deposit).dState.accounts,
        what
      )
    }
    Counts(0, 0, 0, acc.states.size, acc.ptrs.size, 0)

  /** A state whose bytes the codec read: read through the classes, and its governance state written
    * back over itself and over the sentinel's records, each written by the codec as the state's
    * bytes.
    */
  private def stored[E <: EraTag](what: String, codec: Codec[NewEpochState[E]], node: Node)(using
      r: ShelleyGovStateRecord[E],
      gov: EraGov[E],
      a: ShelleyEraAccounts[E],
      access: Access[E],
      sbe: ShelleyBasedEra[E],
      ev: AccountsAre[E],
      st: AccountIs[E],
      gs: GovIs[E]
  ): Counts =
    val nes = right(s"$what decode")(codec.decode(node))
    val g = access.gov(nes)
    val era = right(s"$what read")(ShelleyGovStateRecord.fromStored[E](g))
    val sentinelBase = g.copy(
      curPParams = sentinel,
      prevPParams = sentinel,
      futurePParams = StoredFuturePParams.map(g.futurePParams)(_ => sentinel)
    )
    Vector(g, sentinelBase).foreach(base =>
      assertEquals(
        codec.write(
          access.withGov(nes, ShelleyGovStateRecord.toStored[E](era, base, Word64.fromUnsigned(5L)))
        ),
        Right(node.original),
        what
      )
    )
    plus(governance[E](what, g), accounts[E](what, EraLedger, nes))

  private def haskell[E <: EraTag](dir: String, index: Int)(using
      ShelleyGovStateRecord[E],
      EraGov[E],
      ShelleyEraAccounts[E],
      Access[E],
      ShelleyBasedEra[E],
      AccountsAre[E],
      AccountIs[E],
      GovIs[E]
  ): Counts =
    val path = s"fixtures/haskell-state/$dir/state"
    val (i, nes) = current(decode(Bytes.wrap(Files.readAllBytes(Path.of(path)))))
    assertEquals(i, index, path)
    stored[E](path, HaskellStateCodecs.newEpochState[E], nes)

  private def native[E <: EraTag](name: String, index: Int)(using
      ShelleyGovStateRecord[E],
      EraGov[E],
      ShelleyEraAccounts[E],
      Access[E],
      ShelleyBasedEra[E],
      AccountsAre[E],
      AccountIs[E],
      GovIs[E]
  ): Counts =
    val path = s"fixtures/snapshot-v10/eras/$name.bin"
    val content = right(path)(FileLedgerSnapshots.verified(Files.readAllBytes(Path.of(path))))
    val (_, _, _, bytes) = right(path)(SnapshotV10.sections(content, ReferenceLayout.Release11_1))
    val (i, nes) = current(decode(bytes))
    assertEquals(i, index, path)
    stored[E](path, NativeStateCodecs.newEpochState[E], nes)

  private def walk[E <: EraTag](era: Era)(using
      ShelleyGovStateRecord[E],
      EraGov[E],
      ShelleyEraAccounts[E],
      AccountsAre[E],
      AccountIs[E],
      GovIs[E]
  )(using access: Access[E], sbe: ShelleyBasedEra[E]): (Int, Counts) =
    val states = ErasStates.samples
      .filter(_.era == era)
      .flatMap(s => MirrorStep.nesOf(s.mirror))
      .map { case i: EraNes.InEra[e] =>
        NewEpochState.retype(i.era, sbe)(i.nes).getOrElse(fail(s"not $era"))
      }
    val counts = states.zipWithIndex.map((nes, i) =>
      plus(
        governance[E](s"$era state $i", access.gov(nes)),
        accounts[E](s"$era state $i", EraLedger, nes)
      )
    )
    (states.size, counts.foldLeft(none)(plus))

  test("the recorded Haskell Shelley, Allegra and Mary states read through the classes") {
    assertEquals(
      Vector(
        haskell[Shelley]("shelley-1000", 1),
        haskell[Allegra]("allegra-1800", 2),
        haskell[Mary]("mary-2308", 3)
      ),
      Vector.fill(3)(Counts(3, 0, 1, 3, 3, 4))
    )
  }

  test("the native V10 Shelley, Allegra and Mary snapshots read through the classes") {
    assertEquals(
      Vector(
        native[Shelley]("shelley-51", 1),
        native[Shelley]("shelley-149", 1),
        native[Allegra]("allegra-151", 2),
        native[Allegra]("allegra-249", 2),
        native[Mary]("mary-251", 3),
        native[Mary]("mary-347", 3)
      ),
      // the first Shelley snapshot holds no account and no proposal yet; the first of Allegra and
      // of Mary, taken after the epoch boundary, no proposal
      Vector(
        Counts(0, 0, 1, 0, 0, 1),
        Counts(3, 0, 1, 3, 3, 4),
        Counts(0, 0, 1, 3, 3, 1),
        Counts(3, 0, 1, 3, 3, 4),
        Counts(0, 0, 1, 3, 3, 1),
        Counts(3, 0, 1, 3, 3, 4)
      )
    )
  }

  test(
    "every Shelley, Allegra and Mary state of the era-walking capture reads through the classes"
  ) {
    assertEquals(
      Vector(walk[Shelley](Era.Shelley), walk[Allegra](Era.Allegra), walk[Mary](Era.Mary)),
      // no state of the capture holds a proposal for the next epoch (`LegacyProposalRecordSuite`
      // writes those back)
      Vector(
        100 -> Counts(276, 0, 92, 285, 285, 376),
        100 -> Counts(294, 0, 100, 300, 300, 394),
        98 -> Counts(288, 0, 98, 294, 294, 386)
      )
    )
  }
