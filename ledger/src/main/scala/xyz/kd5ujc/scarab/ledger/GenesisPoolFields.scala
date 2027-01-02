// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger

import cats.syntax.all.*
import io.circe.{ACursor, Json, JsonObject}
import xyz.kd5ujc.scarab.codec.{Bytes, Cbor, DomainError, Node, Value}
import xyz.kd5ujc.scarab.crypto.bls.{
  BlsError,
  FnDsaVotes,
  ProofOfPossession,
  VerificationKey,
  VoteScheme
}
import xyz.kd5ujc.scarab.ledger.json.{
  BoundedRatio,
  FromJson,
  JsonPreview,
  NumberError,
  Scientific,
  StrictBase64
}
import xyz.kd5ujc.scarab.protocol.{ReferenceBuild, StateLayout}

/** The genesis `StakePoolParams` as the reference's `FromJSON` reads it (cardano-ledger f649f975,
  * `State/StakePool.hs:293-360,467-483`). JSON names and URLs are unrestricted Text, unlike their
  * protocol-versioned CBOR decoders (`BaseTypes.hs:674-701`).
  */
object GenesisPoolFields:
  enum Error extends DomainError:
    case Port(value: Json, cause: NumberError)
    case Ipv4(value: String)
    case Ipv6(value: String)
    case Encoding(cause: Cbor.Error)
    case Number(field: String, cause: NumberError)

    /** A voting key field whose bytes `rawDecodeFixedSized` refuses: not of the size, or not a
      * point of the group (cardano-ledger 9df9f98c `State/StakePool.hs:517-530`).
      */
    case BlsKey(field: String, cause: BlsError)

    /** A field of Dingo's `leiosKey` that is not standard base64 with padding. */
    case Base64Text(field: String, value: String)

    /** A key of `staking.pools` that is not a pool's key hash. */
    case PoolId(value: String)
    def message: String = this match
      // the value may nest without a limit ([[JsonPreview]])
      case Port(value, cause) => s"Port(${JsonPreview.of(value)},$cause)"
      case other              => other.toString

  /** The parameters of the pool under genesis key `id`. The operator is the inner `poolId` (or its
    * old name `publicKey`), which `mkStakePoolState` drops; the state is keyed by `id`
    * (`Shelley/Transition.hs:526-543`). `publicKey` and `rewardAccount` are tried after any failure
    * of `poolId` and `accountAddress`, not only an absent one (`<|>`,
    * `State/StakePool.hs:467-481`). Coins are aeson's `Integer` (`Coin.hs:93-103`): any sign, and
    * no refusal of a negative pledge or cost anywhere on the genesis path (`mkStakePoolState`,
    * `State/StakePool.hs:256-270`).
    */
  def pool(id: String, j: Json)(using ReferenceBuild): Either[ConfigError, (Bytes, PoolParams)] =
    val c = j.hcursor
    for
      key <- GenesisState.hex28(id)
      operator <- hash(c, "poolId", 28).orElse(hash(c, "publicKey", 28))
      vrf <- hash(c, "vrf", 32)
      pledge <- number(c, "pledge")(FromJson.integer)
      cost <- number(c, "cost")(FromJson.integer)
      margin <- number(c, "margin")(BoundedRatio.Unit.fromJson)
      account <- rewardAccount(c.downField("accountAddress"))
        .orElse(rewardAccount(c.downField("rewardAccount")))
      owners <- GenesisState.get[Vector[Json]](c, "owners").flatMap(_.traverse(hex(_, 28)))
      fields <- read(c)
    yield key -> PoolParams(
      operator,
      vrf,
      pledge,
      cost,
      margin,
      account,
      owners.toSet,
      fields._1,
      fields._2
    )

  /** The voting key of the genesis pool `j` as the build of `layout` reads it. The 11.1 build's
    * `StakePoolParams` has no such field and ignores a `blsKey` (cardano-ledger f649f975
    * `State/StakePool.hs:467-483`). The Leios build's reads it with `.:? "blsKey" .!= SNothing`
    * (9df9f98c `State/StakePool.hs:604-619`): absent or `null` is no key; anything else must be the
    * `BlsKey` object, its two fields hex text that `rawDecodeFixedSized` takes (cardano-ledger
    * cf400247 `State/StakePool.hs:560-575`): the key 192 bytes and the proof 96, uncompressed
    * (cardano-base 3446787a), each kept as its point's own encoding.
    */
  def blsKey(layout: StateLayout, j: Json): Either[ConfigError, state.PoolParamsBlsKey] =
    blsKey(layout, VoteScheme.Bls, j)

  /** The BLS voting key of the genesis pool `j` on a network of votes of `scheme`: on a BLS network
    * as [[blsKey]] reads it; on an FN-DSA-512 network Dingo's `leiosKey` is the pool's FN-DSA-512
    * key, which the pool state cannot hold ([[fnDsaVoteKeys]]), so the pool holds no BLS key, and a
    * pool without one holds the `blsKey` it has, which seats it keyless
    * ([[state.LeiosVoteKeys.seatKeys]]). Dingo takes a pool's `leiosKey` before its `blsKey`
    * (gouroboros bf8e7766 `ledger/common/certs.go:1851-1861`).
    */
  def blsKey(
      layout: StateLayout,
      scheme: VoteScheme,
      j: Json
  ): Either[ConfigError, state.PoolParamsBlsKey] =
    layout match
      case StateLayout.Node11_1 => Right(state.PoolParamsBlsKey.Node11_1)
      case StateLayout.Leios =>
        scheme match
          case VoteScheme.Bls =>
            present(j, "blsKey")
              .traverse(leiosKey)
              .flatMap(
                _.fold(present(j, "leiosKey").traverse(dingoLeiosKey))(key => Right(Some(key)))
              )
              .map(state.PoolParamsBlsKey.Leios(_))
          case VoteScheme.FnDsa512 =>
            present(j, "leiosKey")
              .fold(present(j, "blsKey").traverse(leiosKey))(_ => Right(None))
              .map(state.PoolParamsBlsKey.Leios(_))

  private def present(j: Json, field: String): Option[Json] =
    j.hcursor.downField(field).focus.filterNot(_.isNull)

  /** The Leios voting keys of the network whose Shelley genesis is `shelley`
    * ([[state.LeiosVoteKeys]]): BLS keys unless its genesis chooses FN-DSA-512 votes
    * ([[GenesisPqCrypto.voteScheme]]), and then the keys of the pools of `staking.pools` whose
    * `leiosKey` is an FN-DSA-512 key whose proof of possession verifies (`verifiedPQLeiosKey`,
    * dingo 679bebd `ledger/leios/pq.go:160-184`, the genesis pools' keys registered in epoch 0,
    * `ledger/genesis_set.go:137-142`). A key that does not is left out, its pool keyless, as Dingo
    * leaves it (`resolveOnChainPQKeys`, `ledger/leios/manager.go:2236-2262`). Each field is Go's
    * JSON form of a byte string, standard base64 with padding, as [[dingoLeiosKey]] reads it.
    */
  def leiosVoteKeys(shelley: Json)(using ReferenceBuild): Either[ConfigError, state.LeiosVoteKeys] =
    GenesisPqCrypto.voteScheme(shelley).flatMap {
      case VoteScheme.Bls      => Right(state.LeiosVoteKeys.Bls)
      case VoteScheme.FnDsa512 => fnDsaVoteKeys(shelley).map(state.LeiosVoteKeys.FnDsa512(_))
    }

  private def fnDsaVoteKeys(
      shelley: Json
  ): Either[
    ConfigError,
    Map[state.KeyHash[state.StakePool], xyz.kd5ujc.scarab.crypto.bls.FnDsaVoteKey]
  ] =
    shelley.hcursor
      .downField("staking")
      .downField("pools")
      .focus
      .flatMap(_.asObject)
      .fold(Vector.empty[(String, Json)])(_.toVector)
      .traverseFilter { (id, pool) =>
        present(pool, "leiosKey")
          .traverse { key =>
            val c = key.hcursor
            def bytes(field: String): Either[ConfigError, Bytes] =
              GenesisState
                .get[String](c, field)
                .flatMap(text =>
                  StrictBase64.decode(text).toRight(failure(Error.Base64Text(field, text)))
                )
            for
              hash <- GenesisState
                .hex28(id)
                .flatMap(
                  state.KeyHash
                    .fromBytes[state.StakePool](_)
                    .leftMap(_ => failure(Error.PoolId(id)))
                )
              keyBytes <- bytes("publicKey")
              proofBytes <- bytes("possessionProof")
            yield FnDsaVotes.verifiedKey(keyBytes, proofBytes).toOption.map(hash -> _)
          }
          .map(_.flatten)
      }
      .map(_.toMap)

  /** The voting key as Dingo's post-quantum prototype writes it in `staking.pools`, read when the
    * pool has no `blsKey`: `leiosKey {publicKey, possessionProof}`, each Go's JSON form of a byte
    * string, standard base64 with padding (gouroboros 21e6ecb575 `ledger/common/certs.go:640-644`,
    * read by `PoolRegistrationCertificate.UnmarshalJSON`, `:1617-1621`; written by dingo 615343434b
    * `internal/test/devnet/pqnet/generate.go:241-252`). The sizes are the uncompressed pair's
    * (`DijkstraBlsKeyEncodingOf`, `certs.go:653-675`); the compressed and post-quantum pairs it
    * also takes are refused here. [[StrictBase64]] also refuses padding bits that are not zero,
    * which Go's decoder takes.
    */
  private def dingoLeiosKey(j: Json): Either[ConfigError, state.BlsKey] =
    val c = j.hcursor
    def bytes(field: String): Either[ConfigError, Bytes] =
      GenesisState
        .get[String](c, field)
        .flatMap(text => StrictBase64.decode(text).toRight(failure(Error.Base64Text(field, text))))
    for
      keyBytes <- bytes("publicKey")
      proofBytes <- bytes("possessionProof")
      key <- VerificationKey
        .fromBytes(keyBytes)
        .leftMap(e => failure(Error.BlsKey("publicKey", e)))
      proof <- ProofOfPossession
        .fromBytes(proofBytes)
        .leftMap(e => failure(Error.BlsKey("possessionProof", e)))
    yield state.BlsKey(key.bytes, proof.bytes)

  private def leiosKey(j: Json): Either[ConfigError, state.BlsKey] =
    val c = j.hcursor
    def bytes(field: String): Either[ConfigError, Bytes] =
      GenesisState
        .get[String](c, field)
        .flatMap(Bytes.fromHex(_).leftMap(e => ConfigError(ConfigProblem.Hex(e))))
    for
      _ <- GenesisState.get[JsonObject](Json.obj("blsKey" -> j).hcursor, "blsKey")
      keyBytes <- bytes("blsPubKey")
      proofBytes <- bytes("blsPossessionProof")
      key <- VerificationKey
        .fromBytes(keyBytes)
        .leftMap(e => failure(Error.BlsKey("blsPubKey", e)))
      proof <- ProofOfPossession
        .fromBytes(proofBytes)
        .leftMap(e => failure(Error.BlsKey("blsPossessionProof", e)))
    yield state.BlsKey(key.bytes, proof.bytes)

  private def number[A](c: ACursor, field: String)(
      read: Json => Either[NumberError, A]
  ): Either[ConfigError, A] =
    GenesisState.get[Json](c, field).flatMap(read(_).leftMap(e => failure(Error.Number(field, e))))

  /** A `Hash` from hex text of exactly `size` bytes, either case (`hashFromTextAsHex`). */
  private def hex(j: Json, size: Int): Either[ConfigError, Bytes] =
    for
      text <- j
        .as[String]
        .leftMap(e => ConfigError(ConfigProblem.JsonField("genesis pool", "hash", e)))
      bytes <- Bytes.fromHex(text).leftMap(e => ConfigError(ConfigProblem.Hex(e)))
      _ <- Either.cond(
        bytes.size == size,
        (),
        ConfigError(ConfigProblem.ByteLength("hash", size, bytes.size))
      )
    yield bytes

  private def hash(c: ACursor, field: String, size: Int): Either[ConfigError, Bytes] =
    GenesisState.get[Json](c, field).flatMap(hex(_, size))

  /** `FromJSON AccountAddress` (`Address.hs:231-237`): a `Network` (`Testnet` or `Mainnet`) and a
    * credential, whose script forms are tried before its key forms, each after any failure of the
    * one before (`Credential.hs:159-165`).
    */
  private def rewardAccount(c: ACursor): Either[ConfigError, RewardAccount] =
    val cred = c.downField("credential")
    for
      network <- GenesisState.get[String](c, "network").flatMap {
        case "Testnet" => Right(0)
        case "Mainnet" => Right(1)
        case other =>
          Left(ConfigError(ConfigProblem.Selection("network", other, Set("Testnet", "Mainnet"))))
      }
      _ <- GenesisState.get[JsonObject](c, "credential")
      credential <- hash(cred, "scriptHash", 28)
        .orElse(hash(cred, "script hash", 28))
        .map(Credential.Script(_))
        .orElse(hash(cred, "keyHash", 28).orElse(hash(cred, "key hash", 28)).map(Credential.Key(_)))
    yield RewardAccount(network, credential)

  /** The encoded relays and optional metadata of a genesis pool. No relays is `Bytes.empty`, the
    * form the snapshot codec reads an empty sequence back as (`NodeTypeCodecs.relays`).
    */
  def read(c: ACursor): Either[ConfigError, (Bytes, Option[Bytes])] =
    for
      relays <- GenesisState.get[Vector[Json]](c, "relays").flatMap(_.traverse(relay))
      metadata <- GenesisState.get[Json](c, "metadata").flatMap { j =>
        if j.isNull then Right(None)
        else
          for
            url <- GenesisState.get[String](j.hcursor, "url")
            hex <- GenesisState.get[String](j.hcursor, "hash")
            hash <- Bytes.fromHex(hex).leftMap(e => ConfigError(ConfigProblem.Hex(e)))
            encoded <- Cbor
              .encode(
                Value.Arr(
                  Vector(
                    Node(Value.Text(url), Bytes.empty),
                    Node(Value.ByteString(hash), Bytes.empty)
                  )
                ),
                Cbor.Limits(
                  maxInputBytes = Int.MaxValue,
                  maxItems = Int.MaxValue,
                  maxStringBytes = Int.MaxValue
                )
              )
              .leftMap(e => failure(Error.Encoding(e)))
          yield Some(encoded)
      }
    yield (if relays.isEmpty then Bytes.empty else PoolRelays.encode(relays)) -> metadata

  private def failure(e: Error): ConfigError = ConfigError(ConfigProblem.GenesisPool(e))

  private def relay(j: Json): Either[ConfigError, PoolRelay] =
    def fields(name: String) = GenesisState.get[JsonObject](j.hcursor, name).map(_.toJson.hcursor)
    def port(c: ACursor): Either[ConfigError, Option[RelayPort]] =
      c.downField("port")
        .as[Option[Json]]
        .leftMap(e => ConfigError(ConfigProblem.JsonField("genesis pool relay", "port", e)))
        .flatMap(_.traverse { value =>
          // `FromJSON Word16`: `toBoundedInteger` of the Scientific as written.
          FromJson
            .word(16)(value)
            .flatMap(n =>
              RelayPort.fromInt(n.toInt).toRight(NumberError.NotWord(16, Scientific(n, 0)))
            )
            .leftMap(e => failure(Error.Port(value, e)))
        })
    def ip[A](c: ACursor, name: String, parse: String => Option[A], error: String => Error) =
      c.downField(name)
        .as[Option[String]]
        .leftMap(e => ConfigError(ConfigProblem.JsonField("genesis pool relay", name, e)))
        .flatMap(_.traverse(s => Either.fromOption(parse(s), failure(error(s)))))
    val address = fields("single host address").flatMap { c =>
      (port(c), ip(c, "IPv4", ipv4, Error.Ipv4(_)), ip(c, "IPv6", ipv6, Error.Ipv6(_)))
        .mapN(PoolRelay.SingleHostAddr(_, _, _))
    }
    // The reference's `asum` tries the next variant after any failure, including a malformed
    // value under an earlier variant's key. Extra object fields do not select a different sum.
    address
      .orElse {
        fields("single host name").flatMap(c =>
          (port(c), GenesisState.get[String](c, "dnsName")).mapN(PoolRelay.SingleHostName(_, _))
        )
      }
      .orElse {
        fields("multi host name")
          .flatMap(GenesisState.get[String](_, "dnsName"))
          .map(PoolRelay.MultiHostName(_))
      }

  /** cardano-base 0.1.6.0 `IP.hs` delegates to iproute 1.7.15 `Addr.hs:513-546`: four decimal
    * octets, no leading zeros, and ASCII spaces before/after the address.
    */
  private def ipv4(s: String): Option[Ipv4] =
    val parts = s.dropWhile(_ == ' ').reverse.dropWhile(_ == ' ').reverse.split("\\.", -1).toVector
    Option
      .when(parts.sizeIs == 4)(parts)
      .flatMap(_.traverse { p =>
        Option
          .when(
            p.nonEmpty && p.length <= 3 && p.forall(c => c >= '0' && c <= '9') &&
              (p.length == 1 || p.head != '0')
          )(p)
          .flatMap(_.toIntOption)
          .filter(_ <= 255)
      })
      .map(_.foldLeft(0)((acc, octet) => (acc << 8) | octet))
      .map(Ipv4(_))

  /** The IPv6 alternatives in iproute `Addr.hs:553-640`, including the IPv4 tail. `readMaybe`
    * consumes trailing whitespace for the hex form; the embedded IPv4 parser terminates itself.
    */
  private def ipv6(s: String): Option[Ipv6] =
    def whitespace(c: Char): Boolean =
      c == ' ' || (c >= '\t' && c <= '\r') || Character.getType(c) == Character.SPACE_SEPARATOR
    val text = s.dropWhile(_ == ' ')
    val expanded =
      if text.contains('.') then
        val colon = text.lastIndexOf(':')
        Option.when(colon >= 0)(colon).flatMap { i =>
          ipv4(text.drop(i + 1)).filter(_ => !text.drop(i + 1).startsWith(" ")).map { v4 =>
            text.take(
              i + 1
            ) + ((v4.word >>> 16) & 0xffff).toHexString + ":" + (v4.word & 0xffff).toHexString
          }
        }
      else Some(text.reverse.dropWhile(whitespace).reverse)
    def words(part: String): Option[Vector[Int]] =
      if part.isEmpty then Some(Vector.empty)
      else
        part.split(":", -1).toVector.traverse { p =>
          Option
            .when(
              p.nonEmpty && p.length <= 4 && p.forall(c =>
                (c >= '0' && c <= '9') || (c >= 'a' && c <= 'f') || (c >= 'A' && c <= 'F')
              )
            )(p)
            .map(Integer.parseInt(_, 16))
        }
    expanded
      .flatMap { value =>
        value.split("::", -1).toVector match
          case Vector(full) => words(full).filter(_.sizeIs == 8)
          case Vector(before, after) =>
            (words(before), words(after)).tupled
              .filter((a, b) => a.size + b.size < 8)
              .map((a, b) => a ++ Vector.fill(8 - a.size - b.size)(0) ++ b)
          case _ => None
      }
      .map { groups =>
        def half(xs: Vector[Int]) = xs.foldLeft(0L)((acc, n) => (acc << 16) | n.toLong)
        Ipv6(half(groups.take(4)), half(groups.drop(4)))
      }
