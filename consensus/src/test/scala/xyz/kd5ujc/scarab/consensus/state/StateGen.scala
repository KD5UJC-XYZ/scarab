// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.consensus.state

import cats.syntax.all.*
import org.scalacheck.{Arbitrary, Cogen, Gen}
import xyz.kd5ujc.scarab.consensus.{ByronState, Praos2}
import xyz.kd5ujc.scarab.ledger.{EbAnnouncement, Nonce, Proposals as StoredProposals}
import xyz.kd5ujc.scarab.ledger.state.{
  Allegra,
  Alonzo,
  Babbage,
  BlockIssuer,
  BlockNo,
  Canonical,
  Conway,
  Dijkstra,
  EpochNo,
  EraTag,
  Genesis,
  Hash32,
  KeyHash,
  Mary,
  NewEpochState,
  Shelley,
  ShelleyBasedEra,
  SlotNo,
  Sorted,
  WithOrigin,
  Word64
}
import xyz.kd5ujc.scarab.ledger.state.LedgerStateGen
import xyz.kd5ujc.scarab.ledger.state.VocabularyGen.{*, given}
import xyz.kd5ujc.scarab.protocol.{EbHash, Era}

/** Generators of the consensus tree of the mirror: small values, the interesting part being which
  * era each is in. Every era's state is generated for the era, so a telescope is built through its
  * smart constructor.
  */
object StateGen:
  private def arb[A: Arbitrary]: Gen[A] = Arbitrary.arbitrary[A]

  given Arbitrary[Nonce] = Arbitrary(
    Gen.oneOf(Gen.const(Nonce.Neutral), bytes(32).map(Nonce.Hash(_)))
  )
  given Arbitrary[Word32] = Arbitrary(arb[Int].map(Word32.fromUnsigned))
  given Arbitrary[PerasRoundNo] = Arbitrary(arb[Word64].map(PerasRoundNo(_)))
  given Arbitrary[ShelleyTip] = Arbitrary(
    for
      slot <- arb[SlotNo]
      blockNo <- arb[BlockNo]
      hash <- arb[Hash32]
    yield ShelleyTip(slot, blockNo, hash)
  )
  given Arbitrary[ShelleyTransition] = Arbitrary(arb[Word32].map(ShelleyTransition(_)))

  /** The parameters of an empty state of era `E`: Dijkstra's are upgraded by its genesis, the era's
    * governance record holding them at the era's types.
    */
  private def paramsOf[E <: EraTag](using era: ShelleyBasedEra[E]) = era match
    case ShelleyBasedEra.SDijkstra =>
      xyz.kd5ujc.scarab.ledger.dijkstra.DijkstraFixture.genesis.upgrade(LedgerStateGen.params)
    case _ => LedgerStateGen.params

  def newEpochState[E <: EraTag](using ShelleyBasedEra[E]): Gen[NewEpochState[E]] =
    arb[EpochNo].map(xyz.kd5ujc.scarab.ledger.state.Build.nesAt[E](_, paramsOf[E]))

  def shelleyLedgerState[E <: EraTag](using ShelleyBasedEra[E]): Gen[ShelleyLedgerState[E]] =
    for
      tip <- arb[WithOrigin[ShelleyTip]]
      nes <- newEpochState[E]
      transition <- arb[ShelleyTransition]
      peras <- Gen.option(arb[PerasRoundNo])
    yield ShelleyLedgerState[E](tip, nes, transition, ShelleyLedgerState.Layout.Node11_1(peras))

  /** The ledger state of `era`: Byron's, or a packed Shelley-based one. */
  def eraLedgerState(era: Era): Gen[EraLedgerState] =
    def packed[E <: EraTag](using ShelleyBasedEra[E]): Gen[EraLedgerState] =
      shelleyLedgerState[E].map(EraLedgerState.inEra[E](_))
    era match
      case Era.Byron =>
        Gen
          .oneOf(ByronState.initial, ByronState.initial.copy(firstShelleyEpoch = Some(BigInt(4))))
          .map(EraLedgerState.ByronCurrent(_))
      case Era.Shelley  => packed[Shelley]
      case Era.Allegra  => packed[Allegra]
      case Era.Mary     => packed[Mary]
      case Era.Alonzo   => packed[Alonzo]
      case Era.Babbage  => packed[Babbage]
      case Era.Conway   => packed[Conway]
      case Era.Dijkstra => packed[Dijkstra]

  private val nonce: Gen[Nonce] = arb[Nonce]
  private val lastSlot: Gen[WithOrigin[SlotNo]] = arb[WithOrigin[SlotNo]]

  private val ocertCounters
      : Gen[scala.collection.immutable.SortedMap[KeyHash[BlockIssuer], Word64]] =
    Gen
      .listOfN(3, arb[KeyHash[BlockIssuer]].flatMap(k => arb[Word64].map(k -> _)))
      .map(Sorted.map(_))

  val pbftState: Gen[PBftState] =
    Gen
      .listOf(arb[SlotNo].flatMap(slot => arb[KeyHash[Genesis]].map(PBftSigner(slot, _))))
      .map(window => PBftState.ofWindow(window.toVector))

  val tpraosState: Gen[TPraosState] =
    for
      slot <- lastSlot
      counters <- ocertCounters
      evolving <- nonce
      candidate <- nonce
      epoch <- nonce
      prevHash <- nonce
      lab <- nonce
    yield TPraosState(
      slot,
      TPraosLedgerState(
        PrtclState(counters, evolving, candidate),
        TicknState(epoch, prevHash),
        lab
      )
    )

  val praosState: Gen[PraosState] =
    for
      slot <- lastSlot
      counters <- ocertCounters
      evolving <- nonce
      candidate <- nonce
      epoch <- nonce
      previous <- nonce
      lab <- nonce
      lastEpochBlock <- nonce
    yield PraosState(slot, counters, evolving, candidate, epoch, previous, lab, lastEpochBlock)

  /** The announcement of a Praos2 state: an issuer, a 32-byte endorser block hash and a `Word32`
    * size.
    */
  val announcedBy: Gen[Praos2.AnnouncedBy] =
    for
      issuer <- arb[KeyHash[BlockIssuer]]
      hash <- arb[Hash32]
      size <- Gen.oneOf(Gen.const(0L), Gen.const(0xffffffffL), Gen.choose(0L, 0xffffffffL))
    yield Praos2.AnnouncedBy(issuer, EbAnnouncement(EbHash.fromBytes(Hash32.bytes(hash)), size))

  val praos2State: Gen[Praos2.State] =
    for
      praos <- praosState
      announcement <- Gen.option(announcedBy)
    yield Praos2.State(praos, announcement)

  /** The chain-dependent state of the protocol `era` runs. */
  def chainDepState(era: Era): Gen[ChainDepState] =
    if era == Era.Byron then pbftState.map(ChainDepState.PBft(_))
    else if era.usesTPraos then tpraosState.map(ChainDepState.TPraos(_))
    else if era == Era.Dijkstra then praos2State.map(ChainDepState.Praos2(_))
    else praosState.map(ChainDepState.Praos(_))

  given Arbitrary[Bound] = Arbitrary(
    for
      time <- Gen.choose(0L, 1000L)
      slot <- Gen.choose(0L, 1000L)
      epoch <- Gen.choose(0L, 1000L)
    yield Bound(BigInt(time), BigInt(slot), BigInt(epoch), Bound.Layout.Node11_1(None))
  )

  /** `n + 1` bounds, each after the one before. */
  def bounds(n: Int): Gen[Vector[Bound]] =
    Gen
      .listOfN(n + 1, Gen.choose(1L, 50L))
      .map(
        _.scanLeft(0L)(_ + _).tail.toVector
          .map(k => Bound(BigInt(k) * 1000, BigInt(k), BigInt(k / 10), Bound.Layout.Node11_1(None)))
      )

  /** A telescope in `era` (so with `era.index` past eras), its state from `state`. */
  def telescope[A: EraIndexed](era: Era, state: Era => Gen[A]): Gen[Telescope[A]] =
    for
      bs <- bounds(era.index)
      current <- state(era)
      past = bs.zip(bs.drop(1)).take(era.index).map((s, e) => Past(s, e))
    yield Telescope
      .make(past, Current(bs(era.index), current))
      .fold(e => sys.error(e.show), identity)

  /** An era a chain of this node can be in: not Dijkstra, which it does not enter yet (#54). */
  val anyEra: Gen[Era] = Gen.oneOf(Era.values.toSeq.filter(_ != Era.Dijkstra))

  val cardanoLedgerState: Gen[CardanoLedgerState] = anyEra.flatMap(telescope(_, eraLedgerState))

  val chainDepTelescope: Gen[Telescope[ChainDepState]] = anyEra.flatMap(telescope(_, chainDepState))

  val tipInfo: Gen[TipInfo] =
    Gen.oneOf(
      for
        hash <- arb[Hash32]
        ebb <- Gen.oneOf(IsEBB.values.toSeq)
      yield TipInfo.ByronTip(hash, ebb),
      arb[Hash32].map(TipInfo.ShelleyBasedTip(ShelleyBasedEra[Conway], _))
    )

  val annTip: Gen[AnnTip] =
    for
      slot <- arb[SlotNo]
      blockNo <- arb[BlockNo]
      info <- tipInfo
    yield AnnTip(slot, blockNo, info)

  val headerState: Gen[HeaderState] =
    for
      tip <- Gen.oneOf(Gen.const(WithOrigin.Origin), annTip.map(WithOrigin.At(_)))
      chainDep <- chainDepTelescope
    yield HeaderState(tip, chainDep)

  /** Both telescopes in the same era, as a node's state is. */
  val extLedgerState: Gen[ExtLedgerState] =
    for
      era <- anyEra
      ledger <- telescope(era, eraLedgerState)
      header <- headerState
      chainDep <- telescope(era, chainDepState)
    yield ExtLedgerState(ledger, header.copy(chainDep = chainDep), ExtLedgerState.Layout.Node11_1)

  // the instances of the tree
  given Arbitrary[NewEpochState[Conway]] = Arbitrary(newEpochState[Conway])
  given Arbitrary[ShelleyLedgerState[Conway]] = Arbitrary(shelleyLedgerState[Conway])
  given Arbitrary[EraLedgerState] = Arbitrary(anyEra.flatMap(eraLedgerState))
  given Arbitrary[ChainDepState] = Arbitrary(anyEra.flatMap(chainDepState))
  given Arbitrary[PraosState] = Arbitrary(praosState)
  given Arbitrary[AnnTip] = Arbitrary(annTip)
  given Arbitrary[HeaderState] = Arbitrary(headerState)
  given Arbitrary[ExtLedgerState] = Arbitrary(extLedgerState)
  given Arbitrary[Option[PerasRoundNo]] = Arbitrary(Gen.option(arb[PerasRoundNo]))
  given Arbitrary[ShelleyLedgerState.Layout] = Arbitrary(
    Gen.oneOf(
      Gen.option(arb[PerasRoundNo]).map(ShelleyLedgerState.Layout.Node11_1(_)),
      Gen.const(ShelleyLedgerState.Layout.Leios)
    )
  )
  given cardanoLedgerArbitrary: Arbitrary[Telescope[EraLedgerState]] = Arbitrary(cardanoLedgerState)
  given chainDepArbitrary: Arbitrary[Telescope[ChainDepState]] = Arbitrary(chainDepTelescope)

  given eqOriginAnnTip: cats.Eq[WithOrigin[AnnTip]] = cats.Eq.instance(StateEq.withOrigin(_, _))
  given eqOriginShelleyTip: cats.Eq[WithOrigin[ShelleyTip]] =
    cats.Eq.instance(StateEq.withOrigin(_, _))

  // a state that holds an epoch state is seen through `Canonical`, at every level around it
  private def parted[E <: EraTag](state: ShelleyLedgerState[E])(using
      ShelleyBasedEra[E]
  ): (ShelleyLedgerState[E], Option[StoredProposals]) =
    val (nes, proposals) = Canonical.parted(state.nes)
    (state.copy(nes = nes), proposals)
  private def partedEra(state: EraLedgerState): (EraLedgerState, Option[StoredProposals]) =
    state match
      case EraLedgerState.ByronCurrent(_) => (state, None)
      case EraLedgerState.InShelleyEra(era, held) =>
        val (rest, proposals) = parted(held)(using era)
        (EraLedgerState.InShelleyEra(era, rest), proposals)
  private def partedLedger(
      ledger: Telescope[EraLedgerState]
  ): (Telescope[EraLedgerState], Option[StoredProposals]) =
    val (state, proposals) = partedEra(ledger.state)
    (ledger.withState(state), proposals)

  private def cogen[A]: Cogen[A] = cogenHash
  given cogen1: Cogen[Bound] = cogen
  given cogen2: Cogen[Nonce] = cogen
  given cogen3: Cogen[NewEpochState[Conway]] = cogenHash.contramap(Canonical.parted)
  given cogen4: Cogen[ShelleyLedgerState[Conway]] = cogenHash.contramap(parted)
  given cogen5: Cogen[ShelleyTransition] = cogen
  given cogen6: Cogen[EraLedgerState] = cogenHash.contramap(partedEra)
  given cogen7: Cogen[ChainDepState] = cogen
  given cogen8: Cogen[PraosState] = cogen
  given cogen9: Cogen[HeaderState] = cogen
  given cogen10: Cogen[ExtLedgerState] = cogenHash.contramap { ext =>
    val (ledger, proposals) = partedLedger(ext.ledgerState)
    (ext.copy(ledgerState = ledger), proposals)
  }
  given cogen11: Cogen[Option[PerasRoundNo]] = cogen
  given cogen15: Cogen[ShelleyLedgerState.Layout] = cogen
  given cogen12: Cogen[WithOrigin[ShelleyTip]] = cogen
  given cogen13: Cogen[WithOrigin[SlotNo]] = cogen
  given cogen14: Cogen[WithOrigin[AnnTip]] = cogen
  given cardanoLedgerCogen: Cogen[Telescope[EraLedgerState]] = cogenHash.contramap(partedLedger)
  given chainDepCogen: Cogen[Telescope[ChainDepState]] = cogen
