// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node

import cats.Monad
import cats.effect.Ref
import cats.syntax.all.*
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.consensus.VolatileChain
import xyz.kd5ujc.scarab.consensus.leios.{
  AnnouncementFields,
  LeiosRollForward,
  LeiosValidClaims,
  TipCommittee
}
import xyz.kd5ujc.scarab.consensus.state.ChainDepState
import xyz.kd5ujc.scarab.crypto.bls.{Certificate, RbHash}
import xyz.kd5ujc.scarab.ledger.{Block, Header, LeiosCertificationDefect}
import xyz.kd5ujc.scarab.protocol.LeiosWord.Word64

/** The claim recording of the certificate precheck (`precheckLeiosCert`, ouroboros-consensus
  * 2416493b `Storage/ChainDB/Impl/ChainSel.hs:762-835`), run on a block added to the received log
  * before chain selection reaches it, as `chainSelAddBlock` runs it after `putBlock` (`:484-506`).
  *
  * A certifying block's claim is decided ([[LeiosValidClaims.decide]]) against what is known of its
  * predecessor, the announcing block, and an established claim is recorded with what that block
  * announced, which the `leiosFocus` thread ([[LeiosFocus]]) turns into an endorser block to fetch.
  *
  * Only established claims are acted on here. The reference also refuses a block whose claim is
  * rejected, at arrival; here the certificate stays the block application's to refuse
  * ([[MirrorDijkstra.certify]]), as before. That is a Gap of issue 1566: the committee is known
  * only for an announcing block on the selection, where its state is held, and a refusal on a
  * committee not known exactly could part the node from the reference.
  */
object LeiosClaimCheck:
  /** The announcing block of a block whose predecessor is `previous`, when it is on `chain`, its
    * anchor (the immutable tip, whose state the chain keeps) included: its slot, hash and state.
    * None at genesis or for a predecessor off the selection.
    */
  def onSelection[S](chain: VolatileChain[S], previous: Bytes): Option[(Word64, RbHash, S)] =
    val anchor = chain.anchor.block.map(_ -> chain.anchor.state)
    (anchor.toVector ++ chain.blocks)
      .findLast(_._1.hash == previous)
      .flatMap((ref, state) =>
        RbHash.fromBytes(ref.hash).map(rb => (Word64.clamped(ref.slot), rb, state))
      )

  /** What the announcing block announced (`biLeiosAnnouncedEb` of its VolatileDB `BlockInfo`, read
    * from its chain-dependent state, `protocolStateLeiosAnnouncement`): none for a state of another
    * protocol than Praos2's, or one that announced nothing.
    */
  def announced(dep: ChainDepState): Option[AnnouncementFields] = dep match
    case ChainDepState.Praos2(s) => LeiosRollForward.stateAnnouncement(s)
    case ChainDepState.Praos(_) | ChainDepState.TPraos(_) | ChainDepState.PBft(_) => None

  /** The certificate of a Dijkstra block whose header says its body carries one, decoded from its
    * body; none otherwise, and none where the body does not decode (block fetch has checked it, and
    * chain selection reports what the rules make of it).
    */
  def certificate(header: Header, raw: Bytes): Option[Certificate] =
    LeiosChainSync
      .leiosHeader(header)
      .filter(_.leios.blockBodyContainsLeiosCert)
      .flatMap(_ => FetchedBlockIntegrity.check(header, raw).toOption)
      .flatMap {
        case b: Block.Dijkstra                 => b.block.leiosCertificate.map(_.certificate)
        case _: Block.Shelley | _: Block.Byron => None
      }

  /** What a recording did, for the trace. */
  enum Outcome derives CanEqual:
    /** The block carries no certificate. */
    case NotCertifying

    /** The announcing block is not on the selection: its committee is not known here. */
    case AnnouncerUnknown

    /** The claim is established and recorded, the claims numbering `size`. */
    case Recorded(announcing: Word64, announcingHash: RbHash, size: Int)

    /** A verdict that records nothing: the claim was recorded already, or is not established. */
    case Decided(verdict: LeiosValidClaims.Verdict)

    /** The committee or the BLS backend failed: no verdict, nothing recorded. */
    case Undecided(defect: Either[LeiosCertificationDefect, Throwable])

  /** The precheck of a block `header` with body `raw`: its certificate, if it carries one,
    * [[recorded]]. `committee` is the committee of a state of the selection (the rules'
    * `committeeOf`).
    */
  def precheck[F[_]: Monad, S](
      claims: Ref[F, LeiosValidClaims],
      chain: F[VolatileChain[S]],
      protocol: S => ChainDepState,
      committee: S => F[Option[Either[LeiosCertificationDefect, Option[TipCommittee]]]]
  )(header: Header, raw: Bytes): F[Outcome] =
    certificate(header, raw).fold(Outcome.NotCertifying.pure[F])(
      recorded(claims, chain, protocol, committee)(_, header.prevHash)
    )

  /** The claim of a block certifying with `cert`, whose predecessor is `previous`, decided against
    * that predecessor where it is on the selection, and recorded in `claims` if established.
    */
  def recorded[F[_]: Monad, S](
      claims: Ref[F, LeiosValidClaims],
      chain: F[VolatileChain[S]],
      protocol: S => ChainDepState,
      committee: S => F[Option[Either[LeiosCertificationDefect, Option[TipCommittee]]]]
  )(cert: Certificate, previous: Option[Bytes]): F[Outcome] =
    def decided(slot: Word64, rbHash: RbHash, state: S): F[Outcome] =
      committee(state).flatMap {
        case Some(Left(defect)) => Outcome.Undecided(Left(defect)).pure[F]
        case found =>
          val seated = found.flatMap(_.toOption.flatten)
          claims.get.flatMap(held =>
            LeiosValidClaims.decide(
              held,
              LeiosValidClaims.Announcing.Block(slot, rbHash, seated),
              cert
            ) match
              case Left(native) => Outcome.Undecided(Right(native.cause)).pure[F]
              case Right(LeiosValidClaims.Verdict.Established(at, rb)) =>
                claims
                  .updateAndGet(_.inserted(at, announced(protocol(state)), rb))
                  .map(now => Outcome.Recorded(at, rb, now.size))
              case Right(other) => Outcome.Decided(other).pure[F]
          )
      }
    chain.flatMap(c =>
      previous.flatMap(onSelection(c, _)) match
        case None                        => Outcome.AnnouncerUnknown.pure[F]
        case Some((slot, rbHash, state)) =>
          // a recorded claim is not checked again, nor its committee asked for (`decideClaim`)
          claims.get.flatMap(held =>
            if held.contains(rbHash) then
              Outcome.Decided(LeiosValidClaims.Verdict.AlreadyEstablished).pure[F]
            else decided(slot, rbHash, state)
          )
    )
