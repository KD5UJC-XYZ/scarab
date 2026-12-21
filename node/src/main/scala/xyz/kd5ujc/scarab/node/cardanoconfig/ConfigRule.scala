// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node.cardanoconfig

import xyz.kd5ujc.scarab.codec.HaskellShow

/** A genesis file a section names with its hash, by the keys it is written under. */
enum GenesisKeys(val file: String, val hash: String):
  case Byron extends GenesisKeys("ByronGenesisFile", "ByronGenesisHash")
  case Shelley extends GenesisKeys("ShelleyGenesisFile", "ShelleyGenesisHash")
  case Alonzo extends GenesisKeys("AlonzoGenesisFile", "AlonzoGenesisHash")
  case Conway extends GenesisKeys("ConwayGenesisFile", "ConwayGenesisHash")
  case Dijkstra extends GenesisKeys("DijkstraGenesisFile", "DijkstraGenesisHash")

/** The validations cardano-config 2.2.3.0 runs in its codecs' `bimapCodec` s, each with the text it
  * fails with.
  */
enum ConfigRule:
  /** `snapshotIntervalCodec` (`File/Storage.hs`). */
  case NonPositiveInterval

  /** `SnapshotOptions`'s `validateDelays` (`File/Storage.hs`). */
  case DelayRange(minDelay: BigInt, maxDelay: BigInt)

  /** `ConsensusConfiguration`'s `toConfig` (`File/Consensus.hs`). */
  case GenesisOptionsWithoutGenesisMode

  /** `hashCodec` (`File/Protocol.hs`). */
  case InvalidHash

  /** `optionalHashedGenesisObjectCodec`'s `toG` (`File/Protocol.hs`). */
  case HashRequired(keys: GenesisKeys)
  case HashWithoutFile(keys: GenesisKeys)

  /** `ipCodec` (`Common.hs`): the text that does not read as an IP address. */
  case IpAddress(text: String)

  /** `toEndpoint` and `toTlsFiles` (`Common.hs`). */
  case GrpcSocketAndAddress
  case GrpcSocketAndPort
  case GrpcSocketAndTls
  case GrpcAddressWithoutPort
  case GrpcTlsWithoutPort
  case GrpcChainWithoutPair

  /** `sectionUserLayer` (`File/Merge.hs` at 6ab54503): a section whose value is not an object. */
  case SectionNotInline
  case GrpcCertificateAndKeyApart

  def message: String = this match
    case NonPositiveInterval => "Non-positive Interval: 0"
    case DelayRange(lo, hi)  => s"Invalid snapshot delay range, MinDelay > MaxDelay: $lo > $hi"
    case GenesisOptionsWithoutGenesisMode =>
      "LowLevelGenesisOptions is only valid when ConsensusMode is GenesisMode"
    case InvalidHash            => "invalid Blake2b_256 hash (expected a hex string)"
    case HashRequired(keys)     => s"${keys.hash} is required when ${keys.file} is provided"
    case HashWithoutFile(keys)  => s"${keys.hash} was given without ${keys.file}"
    case IpAddress(text)        => s"failed to parse the IP address ${HaskellShow.text(text)}"
    case GrpcSocketAndAddress   => "GrpcSocketPath and GrpcListenAddress are mutually exclusive"
    case GrpcSocketAndPort      => "GrpcSocketPath and GrpcListenPort are mutually exclusive"
    case GrpcSocketAndTls       => "GrpcSocketPath and the GrpcTls* keys are mutually exclusive"
    case GrpcAddressWithoutPort => "GrpcListenAddress requires GrpcListenPort to be set"
    case GrpcTlsWithoutPort     => "the GrpcTls* keys require GrpcListenPort to be set"
    case GrpcChainWithoutPair =>
      "GrpcTlsChainCertificateFiles requires GrpcTlsCertificateFile and GrpcTlsPrivateKeyFile to be set"
    case SectionNotInline =>
      "expected an inline configuration object. A path to a separate file is no longer accepted: copy that " +
        "file's contents in here."
    case GrpcCertificateAndKeyApart =>
      "GrpcTlsCertificateFile and GrpcTlsPrivateKeyFile must be set together"
