// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger

import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.ledger.byron.ByronVersion
import xyz.kd5ujc.scarab.ledger.state.{Babbage, Conway, Dijkstra, EraTag, ShelleyBasedEra}
import xyz.kd5ujc.scarab.protocol.{Era, ReferenceBuild}

/** Protocol-typed header for Byron PBFT rules (ouroboros-consensus 82ecba329
  * `Header (ByronBlock)`). Unpacked from the envelope ADT [[Header.Byron]] at the validation
  * boundary so PBFT rules never accept a Shelley/Praos header. Plain `final class` (no compiler
  * `Mirror`) so no caller can fabricate one bypassing [[PBftHeader.fromByron]].
  */
final class PBftHeader private (val header: Header.Byron):
  def era: Era = header.era
  def raw: Bytes = header.raw
  def hash: Bytes = header.hash
  def boundary: Boolean = header.boundary
  def epoch: BigInt = header.epoch
  def slotInEpoch: BigInt = header.slotInEpoch
  def epochSlots: BigInt = header.epochSlots
  def blockNo: BigInt = header.blockNo
  def prevHash: Option[Bytes] = header.prevHash
  def slot: BigInt = header.slot
  def slotEpoch: BigInt = header.slotEpoch
  def main: Option[Header.ByronMain] = header.main
  def blockVersion: ByronVersion = header.blockVersion
  def namesGenesis: Boolean = header.namesGenesis
  def predecessor: Option[Bytes] = header.predecessor

object PBftHeader:
  def fromByron(header: Header.Byron): PBftHeader = new PBftHeader(header)

/** Protocol-typed header for TPraos rules (Shelley..Alonzo; ouroboros-consensus 82ecba329
  * `TPraos/Header`). Guarantees by construction that both the era and the VRF evidence match TPraos
  * (`nonceCert` + `leaderCert`). Plain `final class` (no compiler `Mirror`) so `header` and its VRF
  * certificates cannot be decoupled.
  */
final class TPraosHeader private (
    val header: Header.Shelley,
    val nonceCert: VrfCert,
    val leaderCert: VrfCert
):
  def era: Era = header.era
  def raw: Bytes = header.raw
  def signable: Bytes = header.signable
  def hash: Bytes = header.hash
  def blockNo: BigInt = header.blockNo
  def slot: BigInt = header.slot
  def prevHash: Option[Bytes] = header.prevHash
  def issuerVkey: Bytes = header.issuerVkey
  def issuerHash: Bytes = header.issuerHash
  def vrfVkey: Bytes = header.vrfVkey
  def bodySize: BigInt = header.bodySize
  def bodyHash: Bytes = header.bodyHash
  def opCert: Header.OpCert = header.opCert
  def protocolVersion: (BigInt, BigInt) = header.protocolVersion
  def kesSignature: Bytes = header.kesSignature

object TPraosHeader:
  def fromShelley(header: Header.Shelley): Option[TPraosHeader] =
    header.era match
      case Era.Shelley | Era.Allegra | Era.Mary | Era.Alonzo =>
        header.vrf match
          case HeaderVrf.TPraos(nonceCert, leaderCert) =>
            Some(new TPraosHeader(header, nonceCert, leaderCert))
          case HeaderVrf.Praos(_) => None
      case Era.Byron | Era.Babbage | Era.Conway | Era.Dijkstra => None

/** Protocol-typed header for Praos rules (Babbage..Dijkstra Praos view; ouroboros-consensus
  * 82ecba329 `Praos/Header`), indexed by era `E` so validation pairs the header with the same era's
  * `EraConsensusConfig[E]`. Plain `final class` (no compiler `Mirror`) so `header`, `vrfCert`, and
  * `eraWitness` stay consistent by construction.
  */
final class PraosHeader[E <: EraTag] private (
    val eraWitness: ShelleyBasedEra[E],
    val header: Header.Shelley,
    val vrfCert: VrfCert
):
  def era: Era = header.era
  def raw: Bytes = header.raw
  def signable: Bytes = header.signable
  def hash: Bytes = header.hash
  def blockNo: BigInt = header.blockNo
  def slot: BigInt = header.slot
  def prevHash: Option[Bytes] = header.prevHash
  def issuerVkey: Bytes = header.issuerVkey
  def issuerHash: Bytes = header.issuerHash
  def vrfVkey: Bytes = header.vrfVkey
  def bodySize: BigInt = header.bodySize
  def bodyHash: Bytes = header.bodyHash
  def opCert: Header.OpCert = header.opCert
  def protocolVersion: (BigInt, BigInt) = header.protocolVersion
  def kesSignature: Bytes = header.kesSignature

object PraosHeader:
  /** Existential Praos header paired with its era witness. */
  enum InPraosEra:
    case Of[E <: EraTag](header: PraosHeader[E])

  def fromShelley(header: Header.Shelley): Option[InPraosEra] = header.era match
    case Era.Babbage =>
      header.vrf match
        case HeaderVrf.Praos(cert) =>
          Some(InPraosEra.Of(new PraosHeader[Babbage](ShelleyBasedEra.SBabbage, header, cert)))
        case HeaderVrf.TPraos(_, _) => None
    case Era.Conway =>
      header.vrf match
        case HeaderVrf.Praos(cert) =>
          Some(InPraosEra.Of(new PraosHeader[Conway](ShelleyBasedEra.SConway, header, cert)))
        case HeaderVrf.TPraos(_, _) => None
    case Era.Dijkstra =>
      header.vrf match
        case HeaderVrf.Praos(cert) =>
          Some(InPraosEra.Of(new PraosHeader[Dijkstra](ShelleyBasedEra.SDijkstra, header, cert)))
        case HeaderVrf.TPraos(_, _) => None
    case Era.Byron | Era.Shelley | Era.Allegra | Era.Mary | Era.Alonzo => None

  def fromShelley[E <: EraTag](
      header: Header.Shelley,
      era: ShelleyBasedEra[E]
  ): Option[PraosHeader[E]] = era match
    case ShelleyBasedEra.SBabbage =>
      header.era match
        case Era.Babbage =>
          header.vrf match
            case HeaderVrf.Praos(cert)  => Some(new PraosHeader[Babbage](era, header, cert))
            case HeaderVrf.TPraos(_, _) => None
        case Era.Byron | Era.Shelley | Era.Allegra | Era.Mary | Era.Alonzo | Era.Conway |
            Era.Dijkstra =>
          None
    case ShelleyBasedEra.SConway =>
      header.era match
        case Era.Conway =>
          header.vrf match
            case HeaderVrf.Praos(cert)  => Some(new PraosHeader[Conway](era, header, cert))
            case HeaderVrf.TPraos(_, _) => None
        case Era.Byron | Era.Shelley | Era.Allegra | Era.Mary | Era.Alonzo | Era.Babbage |
            Era.Dijkstra =>
          None
    case ShelleyBasedEra.SDijkstra =>
      header.era match
        case Era.Dijkstra =>
          header.vrf match
            case HeaderVrf.Praos(cert)  => Some(new PraosHeader[Dijkstra](era, header, cert))
            case HeaderVrf.TPraos(_, _) => None
        case Era.Byron | Era.Shelley | Era.Allegra | Era.Mary | Era.Alonzo | Era.Babbage |
            Era.Conway =>
          None
    case ShelleyBasedEra.SShelley | ShelleyBasedEra.SAllegra | ShelleyBasedEra.SMary |
        ShelleyBasedEra.SAlonzo =>
      None

  private[ledger] def fromValidatedView(header: LeiosHeader): PraosHeader[Dijkstra] =
    new PraosHeader[Dijkstra](ShelleyBasedEra.SDijkstra, header.dijkstraView, header.vrf)

/** Protocol-typed header for Praos2 (Dijkstra Leios). Alias of [[LeiosHeader]]. */
type Praos2Header = LeiosHeader

/** Unpacked Shelley-family wire header carrying its protocol-typed header. */
enum ShelleyProtocolHeader:
  case TPraos(header: TPraosHeader)
  case Praos[E <: EraTag](header: PraosHeader[E])

object ShelleyProtocolHeader:
  def fromShelley(header: Header.Shelley): Either[HeaderStructureProblem, ShelleyProtocolHeader] =
    header.era match
      case Era.Shelley | Era.Allegra | Era.Mary | Era.Alonzo =>
        TPraosHeader
          .fromShelley(header)
          .map(TPraos(_))
          .toRight(
            HeaderStructureProblem.HeaderProtocolMismatch(header.era, HeaderProtocolKind.TPraos)
          )
      case Era.Babbage | Era.Conway | Era.Dijkstra =>
        PraosHeader
          .fromShelley(header)
          .map { case PraosHeader.InPraosEra.Of(h) => Praos(h) }
          .toRight(
            HeaderStructureProblem.HeaderProtocolMismatch(header.era, HeaderProtocolKind.Praos)
          )
      case Era.Byron =>
        Left(HeaderStructureProblem.HeaderProtocolMismatch(header.era, HeaderProtocolKind.PBft))

/** Boundary union unpacking a wire [[Header]] into its protocol-typed header. */
enum ProtocolHeader:
  case PBft(header: PBftHeader)
  case TPraos(header: TPraosHeader)
  case Praos[E <: EraTag](header: PraosHeader[E])
  case Praos2(header: Praos2Header)

object ProtocolHeader:
  def fromHeader(
      header: Header,
      build: ReferenceBuild
  ): Either[HeaderStructureProblem, ProtocolHeader] = header match
    case b: Header.Byron => Right(PBft(PBftHeader.fromByron(b)))
    case s: Header.Shelley if s.era == Era.Dijkstra =>
      build match
        case ReferenceBuild.Leios =>
          LeiosHeader
            .decode(s.raw)
            .map(Praos2(_))
            .left
            .map(HeaderStructureProblem.LeiosHeaderUnread(_))
        case ReferenceBuild.Release11_1 | ReferenceBuild.Release11_2 =>
          Header
            .fromRaw(Era.Dijkstra, s.raw, DecoderVersion.of(Era.Dijkstra), build)
            .left
            .map(_ =>
              HeaderStructureProblem.HeaderProtocolMismatch(s.era, HeaderProtocolKind.Praos)
            )
            .flatMap(decoded =>
              ShelleyProtocolHeader.fromShelley(decoded).map {
                case ShelleyProtocolHeader.TPraos(h) => TPraos(h)
                case ShelleyProtocolHeader.Praos(h)  => Praos(h)
              }
            )
    case s: Header.Shelley =>
      ShelleyProtocolHeader.fromShelley(s).map {
        case ShelleyProtocolHeader.TPraos(h) => TPraos(h)
        case ShelleyProtocolHeader.Praos(h)  => Praos(h)
      }
