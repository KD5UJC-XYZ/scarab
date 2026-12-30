// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.consensus.engine

import munit.FunSuite
import xyz.kd5ujc.scarab.codec.{Bytes, Rational}
import xyz.kd5ujc.scarab.consensus.BlockRef
import xyz.kd5ujc.scarab.crypto.vrf.PraosVrfCertificate as Vrf
import xyz.kd5ujc.scarab.crypto.vrf.PraosLeaderThreshold as Leader
import xyz.kd5ujc.scarab.ledger.{
  EnvelopeError,
  GenDelegPair,
  HeaderBodyEncoding,
  HeaderVrf,
  OCertError,
  PoolDistribution,
  PraosError,
  TPraosError,
  VrfCert
}
import xyz.kd5ujc.scarab.ledger.state.{EraTag, ShelleyBasedEra}

/** Headers signed again after a change, so that the changed part alone is wrong, and each pair of
  * changes together: the refusal is the one the reference reaches first. The order is read from its
  * source (`validateEnvelope`, `HeaderValidation.hs:355-384`, then `updateChainDepState`:
  * `Praos.hs` 481-486 of ouroboros-consensus 82ecba32, and `TPraos/Rules/{Overlay,Prtcl}.hs` of
  * cardano-ledger f649f975). No reference verdict on such a header is recorded.
  */
class RefusedHeadersSuite extends FunSuite:
  import HeaderKit.*

  /** A header still to be signed, with the ledger it is judged from. */
  private final case class Draft[E <: EraTag](
      fields: HeaderBodyEncoding.Fields,
      sequence: BigInt = 1,
      kesPeriod: BigInt = 0,
      certified: Boolean = true,
      signed: Boolean = true,
      ledger: Ledger[E] => Ledger[E] = (l: Ledger[E]) => l
  )

  /** One wrong part, and the refusal it gives. */
  private final case class Fault[E <: EraTag](
      name: String,
      change: Draft[E] => Draft[E],
      refusal: PartialFunction[HeaderRefusal, Unit]
  )

  private def flipped(b: Bytes): Bytes = Bytes((b.value.head ^ 1).toByte +: b.value.tail)

  private def onVrf(fields: HeaderBodyEncoding.Fields)(
      nonce: VrfCert => VrfCert,
      leader: VrfCert => VrfCert
  ): HeaderBodyEncoding.Fields =
    fields.copy(vrf = fields.vrf match
      case HeaderVrf.TPraos(n, l) => HeaderVrf.TPraos(nonce(n), leader(l))
      case HeaderVrf.Praos(c)     => HeaderVrf.Praos(leader(c)))

  /** A chain of `era` with half of its slots active, whose two blocks are pool one's with counter
    * 1, and a header after it that is valid.
    */
  private final class Scene[E <: EraTag](witness: ShelleyBasedEra[E]):
    val net: Net[E] = Net(
      witness,
      geometry("0.5"),
      pools = distribution(one -> Rational(1), two -> Rational(1))
    )

    private def judge(chain: Candidate, draft: Draft[E]): Either[NoVerdict, HeaderVerdict] =
      val certificate = one.certificate(draft.sequence, draft.kesPeriod)
      val fields = draft.fields.copy(opCert =
        if draft.certified then certificate
        else certificate.copy(sigma = flipped(certificate.sigma))
      )
      val header = one.signed(net.era, fields)
      // the signature of another body: one of another size
      val other = one.signed(net.era, fields.copy(bodySize = 1))
      val sent =
        if draft.signed then header
        else
          EncodedHeader(
            net.era,
            Bytes(header.bytes.value.dropRight(448) ++ other.bytes.value.takeRight(448))
          )
      chain.extend(net.anchor(chain.tip, draft.ledger), sent)

    /** The first draft from `slot` on that is valid, with the chain it makes. */
    private def elected(chain: Candidate, slot: Int): (Draft[E], Candidate) =
      Iterator
        .from(slot)
        .take(25)
        .map(s => Draft[E](net.fields(chain, s, one)))
        .map(draft => draft -> judge(chain, draft))
        .collectFirst { case (draft, Right(HeaderVerdict.Valid(next))) => draft -> next }
        .getOrElse(fail(s"no slot of ${net.era} from $slot"))

    val chain: Candidate = elected(elected(net.origin, 1)._2, 12)._2
    val parent: BlockRef = chain.tip.getOrElse(fail("no block"))
    val draft: Draft[E] = elected(chain, parent.slot.toInt + 1)._1

    def verdict(faults: Fault[E]*): Either[NoVerdict, HeaderVerdict] =
      judge(chain, faults.foldLeft(draft)((d, fault) => fault.change(d)))

    private def fields(
        name: String
    )(change: HeaderBodyEncoding.Fields => HeaderBodyEncoding.Fields)(
        refusal: PartialFunction[HeaderRefusal, Unit]
    ): Fault[E] = Fault(name, d => d.copy(fields = change(d.fields)), refusal)

    private def pools(name: String)(change: PoolDistribution => PoolDistribution)(
        refusal: PartialFunction[HeaderRefusal, Unit]
    ): Fault[E] =
      Fault(
        name,
        d => d.copy(ledger = d.ledger.andThen(l => l.copy(pools = change(l.pools)))),
        refusal
      )

    private val number = parent.blockNo
    private val slot = parent.slot
    private val hash = parent.hash
    private val other = bytes(3, 32)

    private val envelope: Vector[Fault[E]] = Vector(
      fields("block number")(_.copy(blockNo = number + 2)) {
        case HeaderRefusal.BlockNumber(actual, expected)
            if actual == number + 2 && expected == number + 1 =>
      },
      fields("slot")(_.copy(slot = slot)) {
        case HeaderRefusal.SlotNumber(actual, minimum) if actual == slot && minimum == slot + 1 =>
      },
      fields("previous hash")(_.copy(prevHash = Some(other))) {
        case HeaderRefusal.PreviousHash(actual, expected)
            if actual.contains(other) && expected.contains(hash) =>
      },
      Fault(
        "header size",
        d =>
          d.copy(ledger =
            d.ledger.andThen(l => l.copy(params = l.params.copy(maxBlockHeaderSize = 100)))
          ),
        { case HeaderRefusal.Envelope(EnvelopeError.HeaderSizeTooLarge(_, max)) if max == 100 => }
      ),
      fields("body size")(_.copy(bodySize = 65537)) {
        case HeaderRefusal.Envelope(EnvelopeError.BlockSizeTooLarge(size, _)) if size == 65537 =>
      }
    )

    /** The certificate's faults, for either protocol's way to name them. */
    private def certificate(
        name: PartialFunction[HeaderRefusal, OCertError]
    ): Vector[Fault[E]] =
      def of(expected: PartialFunction[OCertError, Unit]): PartialFunction[HeaderRefusal, Unit] =
        name.andThen(expected)
      Vector(
        Fault(
          "certificate of a later period",
          _.copy(kesPeriod = 1),
          of {
            case OCertError.KesPeriodOutsideWindow(period, start, _) if period == 0 && start == 1 =>
          }
        ),
        Fault(
          "cold signature",
          _.copy(certified = false),
          of { case OCertError.OpCertSignatureRejected => }
        ),
        Fault(
          "hot signature",
          _.copy(signed = false),
          of { case OCertError.KesSignatureRejected => }
        ),
        Fault(
          "counter",
          _.copy(sequence = 0),
          of {
            case OCertError.CounterTooSmall(current, got)
                if net.era.usesTPraos && current == 1 && got == 0 =>
            case OCertError.CounterOutOfRange(current, got)
                if !net.era.usesTPraos && current == 1 && got == 0 =>
          }
        )
      )

    private val tpraos: Vector[Fault[E]] = Vector(
      pools("pool without stake")(p => p.copy(stake = p.stake - one.id, vrf = p.vrf - one.id)) {
        case HeaderRefusal.TPraos(TPraosError.VrfKeyUnknown(id)) if id == one.id =>
      },
      fields("VRF key")(_.copy(vrfVkey = two.vrfKey)) {
        case HeaderRefusal.TPraos(TPraosError.VrfKeyWrong(id)) if id == one.id =>
      },
      fields("nonce proof")(onVrf(_)(c => c.copy(proof = flipped(c.proof)), identity)) {
        case HeaderRefusal.TPraos(TPraosError.BadNonceVrf(Vrf.Result.ProofRejected(_))) =>
      },
      fields("leader output")(onVrf(_)(identity, c => c.copy(output = flipped(c.output)))) {
        case HeaderRefusal.TPraos(TPraosError.BadLeaderVrf(Vrf.Result.OutputMismatch)) =>
      },
      pools("not elected")(p =>
        p.copy(stake = p.stake.map((k, s) => k -> s.copy(share = Rational.zero)))
      ) { case HeaderRefusal.TPraos(TPraosError.LeaderValueTooBig(_)) =>
      }
    ) ++ certificate { case HeaderRefusal.TPraos(TPraosError.OCert(e)) => e }

    private val praos: Vector[Fault[E]] = certificate {
      case HeaderRefusal.Praos(PraosError.OCert(e)) => e
    } ++ Vector(
      pools("pool without stake")(p => p.copy(stake = p.stake - one.id, vrf = p.vrf - one.id)) {
        case HeaderRefusal.Praos(PraosError.IssuerWithoutStake(id)) if id == one.id =>
      },
      fields("VRF key")(_.copy(vrfVkey = two.vrfKey)) {
        case HeaderRefusal.Praos(PraosError.VrfKeyMismatch(id, _, _)) if id == one.id =>
      },
      fields("proof")(onVrf(_)(identity, c => c.copy(proof = flipped(c.proof)))) {
        case HeaderRefusal.Praos(PraosError.VrfRejected(Vrf.Result.ProofRejected(_))) =>
      },
      pools("not elected")(p =>
        p.copy(stake = p.stake.map((k, s) => k -> s.copy(share = Rational.zero)))
      ) { case HeaderRefusal.Praos(PraosError.NotElected(_, Leader.Decision.Ineligible)) =>
      }
    )

    /** Every fault, in the order in which the reference meets them. */
    val faults: Vector[Fault[E]] = envelope ++ (if net.era.usesTPraos then tpraos else praos)

    /** The certificate of counter 3 after the one of counter 1. */
    val skipped: Fault[E] = Fault(
      "skipped counter",
      _.copy(sequence = 3),
      {
        case HeaderRefusal.Praos(PraosError.OCert(OCertError.CounterOutOfRange(current, got)))
            if current == 1 && got == 3 =>
      }
    )

    /** A changed output of the one Praos certificate, which the proof does not give. */
    val output: Fault[E] =
      fields("output")(onVrf(_)(identity, c => c.copy(output = flipped(c.output)))) {
        case HeaderRefusal.Praos(PraosError.VrfRejected(Vrf.Result.OutputMismatch)) =>
      }

  private def scenes: Vector[Scene[?]] = Vector(
    Scene(ShelleyBasedEra.SShelley),
    Scene(ShelleyBasedEra.SAllegra),
    Scene(ShelleyBasedEra.SMary),
    Scene(ShelleyBasedEra.SAlonzo),
    Scene(ShelleyBasedEra.SBabbage),
    Scene(ShelleyBasedEra.SConway)
  )

  private def refusedFor[E <: EraTag](
      scene: Scene[E],
      expected: Fault[E],
      faults: Fault[E]*
  ): Unit =
    val error = refusal(scene.verdict(faults*))
    assert(
      expected.refusal.isDefinedAt(error),
      s"${scene.net.era}, ${faults.map(_.name).mkString(" and ")}: $error"
    )

  test("a header with one wrong part is refused for it, in every era") {
    scenes.foreach { case scene: Scene[e] =>
      valid(scene.verdict())
      assertEquals(scene.faults.size, 14 - (if scene.net.era.usesTPraos then 0 else 1))
      scene.faults.foreach(fault => refusedFor(scene, fault, fault))
      if !scene.net.era.usesTPraos then refusedFor(scene, scene.output, scene.output)
    }
  }

  test("a counter that skips one: Praos refuses it and TPraos does not") {
    scenes.foreach { case scene: Scene[e] =>
      if scene.net.era.usesTPraos then assert(valid(scene.verdict(scene.skipped)).tip.isDefined)
      else refusedFor(scene, scene.skipped, scene.skipped)
    }
  }

  test("a header with two wrong parts is refused for the one the reference meets first") {
    scenes.foreach { case scene: Scene[e] =>
      scene.faults.combinations(2).foreach { pair =>
        refusedFor(scene, pair.head, pair*)
      }
    }
  }

  test("a configured checkpoint comes after the previous hash and before the era") {
    val net = Net(ShelleyBasedEra.SConway)
    val block = one.signed(net.era, net.fields(net.origin, 1))
    val hash = valid(net.origin.extend(net.anchor(None), block)).tip.map(_.hash).getOrElse(fail(""))
    def held(expected: Bytes) =
      val context = right(
        ConsensusContext.of(
          net.context.globals,
          net.geometry,
          net.context.forks,
          5,
          xyz.kd5ujc.scarab.consensus.HeaderCheckpoints(Map(BigInt(0) -> expected))
        )
      )
      right(
        right(Selection.start(context, Checkpoint.origin(context, genesisHash)))
          .forkAt(Points.of(None))
      )
    valid(held(hash).extend(net.anchor(None), block))
    val mismatch = HeaderRefusal.Envelope(EnvelopeError.CheckpointMismatch(0, bytes(1, 32), hash))
    assertEquals(refusal(held(bytes(1, 32)).extend(net.anchor(None), block)), mismatch)
    val babbage = one.signed(xyz.kd5ujc.scarab.protocol.Era.Babbage, net.fields(net.origin, 1))
    refusal(held(bytes(1, 32)).extend(net.anchor(None), babbage)) match
      case HeaderRefusal.Envelope(EnvelopeError.CheckpointMismatch(_, _, _)) => ()
      case other                                                             => fail(s"$other")
    val unlinked = one.signed(
      net.era,
      net.fields(net.origin, 1).copy(prevHash = Some(bytes(3, 32)))
    )
    assertEquals(
      refusal(held(bytes(1, 32)).extend(net.anchor(None), unlinked)),
      HeaderRefusal.PreviousHash(Some(bytes(3, 32)), None)
    )
    refusal(net.origin.extend(net.anchor(None), babbage)) match
      case HeaderRefusal.Envelope(EnvelopeError.WrongEra(_, _, _, _)) => ()
      case other                                                      => fail(s"$other")
  }

  test("the overlay schedule of TPraos: its delegates alone, and no block in its inactive slots") {
    val net = Net(ShelleyBasedEra.SShelley, geometry("0.5"))
    val genesis = bytes(4, 28)
    def judged(slot: Int, pair: GenDelegPair) =
      net.origin.extend(
        net.anchor(
          None,
          l =>
            l.copy(
              params = l.params.copy(d = Rational(1)),
              delegations = Map(genesis -> pair)
            )
        ),
        one.signed(net.era, net.fields(net.origin, slot))
      )
    val delegate = GenDelegPair(one.id, one.vrfHash)
    valid(judged(2, delegate))
    // with half of the slots active, every other overlay slot has no owner
    assertEquals(
      refusal(judged(3, delegate)),
      HeaderRefusal.TPraos(TPraosError.NotActiveOverlaySlot(3))
    )
    assertEquals(
      refusal(judged(2, delegate.copy(delegate = two.id))),
      HeaderRefusal.TPraos(TPraosError.WrongGenesisColdKey(one.id, two.id))
    )
    assertEquals(
      refusal(judged(2, delegate.copy(vrf = two.vrfHash))),
      HeaderRefusal.TPraos(TPraosError.WrongGenesisVrfKey(one.vrfHash, two.vrfHash))
    )
  }

  test("a version past the releases': the header's in TPraos, the ledger's in Praos") {
    def obsolete(error: HeaderRefusal): Unit =
      assertEquals(error, HeaderRefusal.Envelope(EnvelopeError.ObsoleteNode(12, 11)))
    val babbage = Net(ShelleyBasedEra.SBabbage)
    obsolete(
      refusal(
        babbage.origin.extend(
          babbage.anchor(None, l => l.copy(params = l.params.copy(protocolMajor = 12))),
          one.signed(babbage.era, babbage.fields(babbage.origin, 1))
        )
      )
    )
    val mary = Net(ShelleyBasedEra.SMary)
    obsolete(
      refusal(
        mary.origin.extend(
          mary.anchor(None),
          one.signed(
            mary.era,
            mary.fields(mary.origin, 1).copy(protocolVersion = (BigInt(12), BigInt(0)))
          )
        )
      )
    )
  }

  test("bytes that are no header of the era are malformed") {
    val net = Net(ShelleyBasedEra.SConway)
    val good = one.signed(net.era, net.fields(net.origin, 1)).bytes
    def malformed(era: xyz.kd5ujc.scarab.protocol.Era, raw: Bytes): Unit =
      net.origin.extend(net.anchor(None), EncodedHeader(era, raw)) match
        case Right(HeaderVerdict.Malformed(_)) => ()
        case other                             => fail(s"$other")
    malformed(net.era, Bytes(good.value.dropRight(1)))
    malformed(net.era, Bytes(good.value :+ 0.toByte))
    malformed(net.era, Bytes.empty)
    // a Praos header is none of TPraos
    malformed(xyz.kd5ujc.scarab.protocol.Era.Alonzo, good)
  }
