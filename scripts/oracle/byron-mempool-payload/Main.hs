-- SPDX-License-Identifier: Apache-2.0
{-# LANGUAGE LambdaCase #-}
{-# LANGUAGE OverloadedStrings #-}

-- | What the released Byron ledger answers on a payload submitted to the mempool.
--
-- `decodeByronGenTx` (`Ouroboros/Consensus/Byron/Ledger/Mempool.hs:338-360`, ouroboros-consensus
-- 82ecba32) reads the payload, encodes the value again and annotates it with that encoding;
-- `applyByronGenTx` runs `applyMempoolPayload` on it (cardano-ledger f649f975) against the state
-- ticked to the pool's slot. `canonicalise` below is that function's body; everything else is the
-- released ledger's own code.
--
-- The network, its keys and every payload are made here from fixed seeds. The output is one JSON
-- object a line: the genesis; the state made by hand; the cases, each with its payload as submitted,
-- the canonical bytes and id, the verdict and, for an accepted one, the parts of the state that are
-- others after it; and `widened`, some of the payloads with one CBOR head at a time written longer
-- than it needs to be. A case starts from the state some earlier accepted case left, from the state
-- made by hand, or from the genesis.
module Main (main) where

import qualified Cardano.Chain.Block as CC
import qualified Cardano.Chain.Byron.API as API
import Cardano.Chain.Common
import qualified Cardano.Chain.Delegation as Delegation
import qualified Cardano.Chain.Delegation.Validation.Activation as Activation
import qualified Cardano.Chain.Delegation.Validation.Interface as DI
import qualified Cardano.Chain.Delegation.Validation.Scheduling as Scheduling
import qualified Cardano.Chain.Genesis as Genesis
import qualified Cardano.Chain.MempoolPayload as CC
import Cardano.Chain.Slotting (EpochNumber (..), SlotNumber (..))
import Cardano.Chain.UTxO hiding (toList)
import qualified Cardano.Chain.UTxO as Utxo
import Cardano.Chain.Update hiding (body)
import qualified Cardano.Chain.Update.Proposal as Proposal
import qualified Cardano.Chain.Update.Validation.Endorsement as Endorsement
import qualified Cardano.Chain.Update.Validation.Interface as UPI
import qualified Cardano.Chain.Update.Validation.Registration as Registration
import qualified Cardano.Chain.Update.Vote as Vote
import qualified Cardano.Chain.ValidationMode as CC
import Cardano.Crypto
import Cardano.Ledger.Binary (
  ByteSpan,
  DecCBOR (..),
  DecoderError,
  EncCBOR,
  byronProtVer,
  decodeFullDecoder,
  serialize,
  serialize',
  slice,
  unsafeDeserialize,
 )
import Control.Monad.Except (runExcept)
import Data.Aeson
import Data.Aeson.Types (Pair)
import Data.Bits (shiftL, shiftR, (.&.), (.|.))
import qualified Data.ByteString as BS
import qualified Data.ByteString.Base16 as Base16
import qualified Data.ByteString.Lazy as LBS
import Data.Digest.CRC32 (crc32)
import Data.Foldable (toList)
import Data.List.NonEmpty (NonEmpty (..))
import qualified Data.Map.Strict as Map
import Data.Maybe (fromMaybe)
import qualified Data.Set as Set
import qualified Data.Text as T
import qualified Data.Text.Encoding as TE
import Data.Time.Clock.POSIX (posixSecondsToUTCTime)
import qualified Data.Vector as V
import Data.Word (Word64, Word8)

-- ---------------------------------------------------------------- the network

magic :: ProtocolMagicId
magic = ProtocolMagicId 4242

network :: NetworkMagic
network = NetworkTestnet 4242

keys :: Word8 -> (VerificationKey, SigningKey)
keys n = deterministicKeyGen (BS.replicate 32 n)

-- | The three genesis keys, their delegates, a delegate to come and two owners of outputs.
g1, g2, g3, d1, d2, d3 :: (VerificationKey, SigningKey)
g1 = keys 1
g2 = keys 2
g3 = keys 3
d1 = keys 11
d2 = keys 12
d3 = keys 13

genesisKeys, delegates :: [(VerificationKey, SigningKey)]
genesisKeys = [g1, g2, g3]
delegates = [d1, d2, d3]

newDelegate, alice, bob :: (VerificationKey, SigningKey)
newDelegate = keys 21
alice = keys 31
bob = keys 32

redeemer :: (RedeemVerificationKey, RedeemSigningKey)
redeemer = fromMaybe (error "redeem key") (redeemDeterministicKeyGen (BS.replicate 32 41))

safe :: SigningKey -> SafeSigner
safe = noPassSafeSigner

coin :: Word64 -> Lovelace
coin = either (error . show) id . mkLovelace

portion :: Rational -> LovelacePortion
portion = rationalToLovelacePortion

-- | `k` 2: an epoch has 20 slots and a certificate takes effect after 4.
securityParam :: BlockCount
securityParam = BlockCount 2

parameters :: ProtocolParameters
parameters =
  ProtocolParameters
    { ppScriptVersion = 0
    , ppSlotDuration = 1000
    , ppMaxBlockSize = 20000
    , ppMaxHeaderSize = 2000
    , ppMaxTxSize = 1024
    , ppMaxProposalSize = 700
    , ppMpcThd = portion 0.02
    , ppHeavyDelThd = portion 0.0003
    , ppUpdateVoteThd = portion 0.001
    , ppUpdateProposalThd = portion 0.1
    , ppUpdateProposalTTL = SlotNumber 100
    , ppSoftforkRule = SoftforkRule (portion 0.9) (portion 0.6) (portion 0.05)
    , ppTxFeePolicy = TxFeePolicyTxSizeLinear (TxSizeLinear (coin 1000) 43.946)
    , ppUnlockStakeEpoch = EpochNumber maxBound
    }

aliceAddress, bobAddress, redeemAddress, hdAddress :: Address
aliceAddress = makeVerKeyAddress network (fst alice)
bobAddress = makeVerKeyAddress network (fst bob)
redeemAddress = makeRedeemAddress network (fst redeemer)
hdAddress = makeVerKeyHdwAddress network (HDAddressPayload (BS.replicate 28 7)) (fst alice)

config :: Genesis.Config
config =
  Genesis.Config
    { Genesis.configGenesisData =
        Genesis.GenesisData
          { Genesis.gdGenesisKeyHashes = Genesis.GenesisKeyHashes (Set.fromList (map (hashKey . fst) genesisKeys))
          , Genesis.gdHeavyDelegation = either (error . show) id (Genesis.mkGenesisDelegation certificates)
          , Genesis.gdStartTime = posixSecondsToUTCTime 0
          , Genesis.gdNonAvvmBalances =
              Genesis.GenesisNonAvvmBalances
                (Map.fromList [(aliceAddress, coin 1000000), (bobAddress, coin 2000000), (hdAddress, coin 3000000)])
          , Genesis.gdProtocolParameters = parameters
          , Genesis.gdK = securityParam
          , Genesis.gdProtocolMagicId = magic
          , Genesis.gdAvvmDistr =
              Genesis.GenesisAvvmBalances (Map.singleton (toCompactRedeemVerificationKey (fst redeemer)) (coin 500000))
          }
    , Genesis.configGenesisHash = Genesis.GenesisHash (hashRaw "genesis")
    , Genesis.configReqNetMagic = RequiresMagic
    , Genesis.configUTxOConfiguration = defaultUTxOConfiguration
    }

certificates :: [Delegation.Certificate]
certificates =
  [ Delegation.signCertificate magic (fst d) (EpochNumber 0) (safe (snd g))
  | (g, d) <- zip genesisKeys delegates
  ]

origin :: CC.ChainValidationState
origin = either (error . show) id (runExcept (CC.initialChainValidationState config))

-- | The genesis state with an adopted script version and an application's version at the greatest of
-- their types.
greatest :: CC.ChainValidationState
greatest =
  origin
    { CC.cvsUpdateState =
        up
          { UPI.adoptedProtocolParameters = (UPI.adoptedProtocolParameters up) {ppScriptVersion = maxBound}
          , UPI.appVersions = Map.singleton (ApplicationName "scarab") (Registration.ApplicationVersion maxBound (SlotNumber 0) Map.empty)
          }
    }
  where
    up = CC.cvsUpdateState origin

-- ---------------------------------------------------------------- payloads

enc :: EncCBOR a => a -> BS.ByteString
enc = serialize' byronProtVer

payment :: Tx -> [TxInWitness] -> BS.ByteString
payment tx ws = enc (CC.MempoolTx (mkTxAux tx (V.fromList ws)))

-- | A payment whose transaction is written as `body`.
sent :: BS.ByteString -> [TxInWitness] -> BS.ByteString
sent body ws = BS.concat [BS.pack [0x82, 0x00, 0x82], body, enc (V.fromList ws)]

certificate :: Delegation.Certificate -> BS.ByteString
certificate = enc . CC.MempoolDlg

proposal :: Proposal.Proposal -> BS.ByteString
proposal = enc . CC.MempoolUpdateProposal

vote :: Vote.Vote -> BS.ByteString
vote = enc . CC.MempoolUpdateVote

genesisInput :: Address -> TxIn
genesisInput address = case Utxo.toList (Utxo.fromTxOut (TxOut address (coin 0))) of
  (i, _) : _ -> i
  [] -> error "an output has an input"

plain :: [TxIn] -> [TxOut] -> Tx
plain (i : is) (o : os) = UnsafeTx (i :| is) (o :| os) (mkAttributes ())
plain _ _ = error "a transaction has inputs and outputs"

byKey :: (VerificationKey, SigningKey) -> Tx -> TxInWitness
byKey (vk, sk) tx = VKWitness vk (sign magic SignTx sk (TxSigData (serializeCborHash tx)))

-- | A signature over the hash of a transaction's bytes as they are.
signedBytes :: (VerificationKey, SigningKey) -> BS.ByteString -> TxInWitness
signedBytes (vk, sk) body = VKWitness vk (sign magic SignTx sk (TxSigData (unsafeHashFromBytes (hashToBytes (hashRaw (LBS.fromStrict body))))))

byRedeemKey :: Tx -> TxInWitness
byRedeemKey tx = RedeemWitness (fst redeemer) (redeemSign magic SignRedeemTx (snd redeemer) (TxSigData (serializeCborHash tx)))

attributes :: h -> [(Word8, Int)] -> Attributes h
attributes h xs = Attributes h (UnparsedFields (Map.fromList [(k, LBS.replicate (fromIntegral n) 5) | (k, n) <- xs]))

noUpdate :: ProtocolParametersUpdate
noUpdate =
  ProtocolParametersUpdate
    Nothing Nothing Nothing Nothing Nothing Nothing Nothing Nothing Nothing Nothing Nothing Nothing Nothing Nothing

-- | Every parameter, each changed from the adopted one.
fullUpdate :: ProtocolParametersUpdate
fullUpdate =
  ProtocolParametersUpdate
    { ppuScriptVersion = Just 1
    , ppuSlotDuration = Just 2000
    , ppuMaxBlockSize = Just 30000
    , ppuMaxHeaderSize = Just 3000
    , ppuMaxTxSize = Just 2048
    , ppuMaxProposalSize = Just 800
    , ppuMpcThd = Just (portion 0.03)
    , ppuHeavyDelThd = Just (portion 0.0004)
    , ppuUpdateVoteThd = Just (portion 0.002)
    , ppuUpdateProposalThd = Just (portion 0.2)
    , ppuUpdateProposalTTL = Just (SlotNumber 200)
    , ppuSoftforkRule = Just (SoftforkRule (portion 0.8) (portion 0.5) (portion 0.04))
    , ppuTxFeePolicy = Just (TxFeePolicyTxSizeLinear (TxSizeLinear (coin 1100) 44.5))
    , ppuUnlockStakeEpoch = Just (EpochNumber 9)
    }

proposed :: ProtocolVersion -> ProtocolParametersUpdate -> T.Text -> NumSoftwareVersion -> [T.Text] -> ProposalBody
proposed v u app n tags =
  ProposalBody v u (SoftwareVersion (ApplicationName app) n) (Map.fromList [(SystemTag t, InstallerHash (hashRaw (LBS.fromStrict (TE.encodeUtf8 t)))) | t <- tags])

signed :: (VerificationKey, SigningKey) -> ProposalBody -> Proposal.Proposal
signed (_, sk) body = Proposal.signProposal magic body (safe sk)

upIdOf :: Proposal.Proposal -> UpId
upIdOf = serializeCborHash

voted :: (VerificationKey, SigningKey) -> UpId -> Vote.Vote
voted (_, sk) i = Vote.signVote magic i True (safe sk)

-- ---------------------------------------------------------------- the pool

read' :: BS.ByteString -> Either DecoderError (CC.AMempoolPayload ByteSpan)
read' = decodeFullDecoder byronProtVer "GenTx" decCBOR . LBS.fromStrict

-- | `decodeByronGenTx`'s `canonicalise`.
canonicalise :: CC.AMempoolPayload ByteSpan -> CC.AMempoolPayload BS.ByteString
canonicalise mp = LBS.toStrict . slice canonicalBytes <$> mp'
  where
    canonicalBytes = serialize byronProtVer (() <$ mp)
    mp' = unsafeDeserialize byronProtVer canonicalBytes

-- | `applyByronGenTx` on the state ticked to the slot.
judge :: Word64 -> CC.ChainValidationState -> CC.AMempoolPayload BS.ByteString -> Either API.ApplyMempoolPayloadErr CC.ChainValidationState
judge slot st p =
  runExcept
    $ API.applyMempoolPayload
      (CC.ValidationMode CC.BlockValidation Utxo.TxValidation)
      config
      (SlotNumber slot)
      p
      (API.applyChainTick config (SlotNumber slot) st)

idOf :: CC.AMempoolPayload BS.ByteString -> T.Text
idOf = \case
  CC.MempoolTx p -> hashText (hashDecoded (aTaTx p))
  CC.MempoolDlg p -> hashText (Delegation.recoverCertificateId p)
  CC.MempoolUpdateProposal p -> hashText (Proposal.recoverUpId p)
  CC.MempoolUpdateVote p -> hashText (Vote.recoverVoteId p)

-- ---------------------------------------------------------------- output

hex :: BS.ByteString -> T.Text
hex = TE.decodeUtf8 . Base16.encode

hashText :: AbstractHash algo a -> T.Text
hashText = hex . abstractHashToBytes

keyHashText :: KeyHash -> T.Text
keyHashText (KeyHash h) = hashText h

versionJson :: ProtocolVersion -> Value
versionJson (ProtocolVersion a b c) = toJSON [toInteger a, toInteger b, toInteger c]

slotJson :: SlotNumber -> Value
slotJson (SlotNumber s) = toJSON s

utxoJson :: Utxo.UTxO -> Value
utxoJson u =
  toJSON
    [ object ["id" .= hashText i, "index" .= ix, "address" .= hex (enc a), "value" .= unsafeGetLovelace v]
    | (TxInUtxo i ix, TxOut a v) <- Utxo.toList u
    ]

metadataJson :: Registration.Metadata -> Value
metadataJson m = toJSON [object ["tag" .= getSystemTag t, "hash" .= hashText h] | (t, InstallerHash h) <- Map.toList m]

-- | The parameters as the encoding of an update that sets each of them.
parametersJson :: ProtocolParameters -> Value
parametersJson p =
  toJSON
    . hex
    . enc
    $ ProtocolParametersUpdate
      (Just (ppScriptVersion p))
      (Just (ppSlotDuration p))
      (Just (ppMaxBlockSize p))
      (Just (ppMaxHeaderSize p))
      (Just (ppMaxTxSize p))
      (Just (ppMaxProposalSize p))
      (Just (ppMpcThd p))
      (Just (ppHeavyDelThd p))
      (Just (ppUpdateVoteThd p))
      (Just (ppUpdateProposalThd p))
      (Just (ppUpdateProposalTTL p))
      (Just (ppSoftforkRule p))
      (Just (ppTxFeePolicy p))
      (Just (ppUnlockStakeEpoch p))

-- | The parts of a state.
sections :: CC.ChainValidationState -> [Pair]
sections st =
    [ "utxo" .= utxoJson (CC.cvsUtxo st)
    , "delegation"
        .= object
          [ "scheduled"
              .= [ toJSON (slotJson s, keyHashText g, keyHashText d)
                 | Scheduling.ScheduledDelegation s g d <- toList (Scheduling.scheduledDelegations (DI.schedulingState dlg))
                 ]
          , "keyEpochs"
              .= [toJSON (e, keyHashText g) | (EpochNumber e, g) <- Set.toList (Scheduling.keyEpochDelegations (DI.schedulingState dlg))]
          , "map"
              .= [ toJSON (keyHashText g, keyHashText d)
                 | (g, _) <- Map.toList (Activation.delegationSlots (DI.activationState dlg))
                 , (_, dk) <- delegates ++ genesisKeys ++ [newDelegate]
                 , let d = hashKey (toVerification dk)
                 , (g, d) `Delegation.pairMember` DI.delegationMap dlg
                 ]
          , "slots" .= [toJSON (keyHashText g, slotJson s) | (g, s) <- Map.toList (Activation.delegationSlots (DI.activationState dlg))]
          ]
    , "update"
        .= object
          [ "adoptedVersion" .= versionJson (UPI.adoptedProtocolVersion up)
          , "adoptedParameters" .= parametersJson (UPI.adoptedProtocolParameters up)
          , "candidates"
              .= [ toJSON (slotJson (Endorsement.cpuSlot c), versionJson (Endorsement.cpuProtocolVersion c))
                 | c <- UPI.candidateProtocolUpdates up
                 ]
          , "applications"
              .= [ object ["name" .= unApplicationName n, "number" .= k, "slot" .= slotJson s, "metadata" .= metadataJson m]
                 | (n, Registration.ApplicationVersion k s m) <- Map.toList (UPI.appVersions up)
                 ]
          , "protocol"
              .= [ object ["id" .= hashText i, "version" .= versionJson v, "parameters" .= parametersJson p]
                 | (i, Registration.ProtocolUpdateProposal v p) <- Map.toList (UPI.registeredProtocolUpdateProposals up)
                 ]
          , "software"
              .= [ object ["id" .= hashText i, "name" .= unApplicationName n, "number" .= k, "metadata" .= metadataJson m]
                 | (i, Registration.SoftwareUpdateProposal (SoftwareVersion n k) m) <- Map.toList (UPI.registeredSoftwareUpdateProposals up)
                 ]
          , "confirmed" .= [toJSON (hashText i, slotJson s) | (i, s) <- Map.toList (UPI.confirmedProposals up)]
          , "votes" .= [toJSON (hashText i, map keyHashText (Set.toList ks)) | (i, ks) <- Map.toList (UPI.proposalVotes up)]
          , "endorsements" .= Set.size (UPI.registeredEndorsements up)
          , "registered" .= [toJSON (hashText i, slotJson s) | (i, s) <- Map.toList (UPI.proposalRegistrationSlot up)]
          ]
    ]
  where
    dlg = CC.cvsDelegationState st
    up = CC.cvsUpdateState st

-- | The constructor of the rule's error.
refusal :: API.ApplyMempoolPayloadErr -> T.Text
refusal = \case
  API.MempoolTxErr (UTxOValidationTxValidationError e) -> case e of
    TxValidationLovelaceError t l -> "Lovelace " <> t <> " " <> constructor l
    _ -> constructor e
  API.MempoolTxErr (UTxOValidationUTxOError e) -> constructor e
  API.MempoolDlgErr e -> constructor e
  API.MempoolUpdateProposalErr (UPI.Registration e) -> case e of
    Registration.SystemTagError s -> constructor s
    Registration.SoftwareVersionError (SoftwareVersionApplicationNameError s) -> constructor s
    _ -> constructor e
  API.MempoolUpdateProposalErr e -> "unexpected " <> constructor e
  API.MempoolUpdateVoteErr (UPI.Voting e) -> constructor e
  API.MempoolUpdateVoteErr e -> "unexpected " <> constructor e
  where
    constructor :: Show e => e -> T.Text
    constructor = T.takeWhile (/= ' ') . T.pack . show

-- ---------------------------------------------------------------- cases

-- | A name, the case whose state after this one starts from, the genesis if there is none, the slot
-- and the payload.
data Case = Case T.Text (Maybe T.Text) Word64 BS.ByteString

cName :: Case -> T.Text
cName (Case name _ _ _) = name

cPayload :: Case -> BS.ByteString
cPayload (Case _ _ _ bytes) = bytes

run :: Map.Map T.Text CC.ChainValidationState -> [Case] -> [Value]
run _ [] = []
run known (Case name from slot bytes : rest) =
  object (["name" .= name, "from" .= from, "slot" .= slot, "payload" .= hex bytes] <> fields) : run known' rest
  where
    start = maybe origin (\f -> fromMaybe (error ("no state after " <> T.unpack f)) (Map.lookup f known)) from
    (fields, known') = case read' bytes of
      Left e -> (["malformed" .= T.takeWhile (/= '\n') (T.pack (show e))], known)
      Right raw ->
        let p = canonicalise raw
            shown = ["canonical" .= hex (enc (() <$ p)), "id" .= idOf p]
         in case judge slot start p of
              Left e -> (shown <> ["refused" .= refusal e, "error" .= show e], known)
              Right st -> (shown <> ["after" .= object [s | (s, old) <- zip (sections st) (sections start), s /= old]], Map.insert name st known)

cases :: [Case]
cases =
  payments <> delegations <> proposals <> votes <> canonical
  where
    at name slot = Case name Nothing slot
    from name before slot = Case name (Just before) slot

    -- payments
    aliceIn = genesisInput aliceAddress
    bobIn = genesisInput bobAddress
    hdIn = genesisInput hdAddress
    redeemIn = genesisInput redeemAddress
    toBob n = TxOut bobAddress (coin n)
    pay = plain [aliceIn] [toBob 900000]
    longer = snd (write 1 0 (fst (parse (enc pay))))
    second = plain [TxInUtxo (serializeCborHash pay) 0] [TxOut aliceAddress (coin 800000)]
    two = plain [aliceIn, bobIn] [toBob 1000000, TxOut hdAddress (coin 1900000)]
    twice = plain [aliceIn, aliceIn] [toBob 900000]
    redeemed = plain [redeemIn] [toBob 500000]
    mixed = plain [redeemIn, aliceIn] [toBob 1500000]
    withAttributes n = UnsafeTx (aliceIn :| []) (toBob 900000 :| []) (attributes () [(3, n)])
    unknownAddress n = Address (addrRoot bobAddress) (attributes (attrData (addrAttributes bobAddress)) [(9, n)]) (addrType bobAddress)
    otherNetwork = makeVerKeyAddress (NetworkTestnet 4243) (fst bob)
    mainNetwork = makeVerKeyAddress NetworkMainOrStage (fst bob)
    payments =
      [ at "payment" 1 (payment pay [byKey alice pay])
      , from "payment of a payment" "payment" 1 (payment second [byKey bob second])
      , from "payment again" "payment" 1 (payment pay [byKey alice pay])
      , at "payment of two inputs" 1 (payment two [byKey alice two, byKey bob two])
      , at "payment with an input twice" 1 (payment twice [byKey alice twice, byKey alice twice])
      , at "payment with one witness for two inputs" 1 (payment two [byKey alice two])
      , at "payment with no witness" 1 (payment pay [])
      , at "payment with a witness too many" 1 (payment pay [byKey alice pay, byKey bob second])
      , at "payment from an address with a path" 1 (let t = plain [hdIn] [toBob 2900000] in payment t [byKey alice t])
      , at "redemption" 1 (payment redeemed [byRedeemKey redeemed])
      , at "redemption with a payment" 1 (payment mixed [byRedeemKey mixed, byKey alice mixed])
      , at "payment with 127 bytes of attributes" 1 (let t = withAttributes 127 in payment t [byKey alice t])
      , at "payment with 128 bytes of attributes" 1 (let t = withAttributes 128 in payment t [byKey alice t])
      , at "payment to 127 bytes of address attributes" 1 (let t = plain [aliceIn] [TxOut (unknownAddress 127) (coin 900000)] in payment t [byKey alice t])
      , at "payment to 128 bytes of address attributes" 1 (let t = plain [aliceIn] [TxOut (unknownAddress 128) (coin 900000)] in payment t [byKey alice t])
      , at "payment to another network" 1 (let t = plain [aliceIn] [TxOut otherNetwork (coin 900000)] in payment t [byKey alice t])
      , at "payment to the main network" 1 (let t = plain [aliceIn] [TxOut mainNetwork (coin 900000)] in payment t [byKey alice t])
      , at "payment of a missing input" 1 (let t = plain [TxInUtxo (serializeCborHash pay) 0] [toBob 1] in payment t [byKey alice t])
      , at "payment with a longer head, signed as it is encoded again" 1 (sent longer [byKey alice pay])
      , at "payment with a longer head, signed as it is sent" 1 (sent longer [signedBytes alice longer])
      , at "payment signed for another transaction" 1 (payment pay [byKey alice second])
      , at "payment signed by another key" 1 (payment pay [byKey bob pay])
      , at "payment signed by a redeem key" 1 (payment pay [byRedeemKey pay])
      , at "payment of no fee" 1 (let t = plain [aliceIn] [toBob 1000000] in payment t [byKey alice t])
      , at "payment of more than its input" 1 (let t = plain [aliceIn] [toBob 1000001] in payment t [byKey alice t])
      , at "payment of more than all lovelace" 1 (let t = plain [aliceIn] [toBob 45000000000000000, toBob 1] in payment t [byKey alice t])
      , at "payment too large" 1 (let t = plain [aliceIn] (replicate 20 (toBob 1000)) in payment t [byKey alice t])
      , at "payment of value zero" 1 (let t = plain [aliceIn] [toBob 900000, toBob 0] in payment t [byKey alice t])
      ]

    -- certificates
    certify g d e = certificate (Delegation.signCertificate magic (fst d) (EpochNumber e) (safe (snd g)))
    forged = Delegation.unsafeCertificate (EpochNumber 0) (fst g1) (fst newDelegate) (Delegation.signature (Delegation.signCertificate magic (fst d2) (EpochNumber 0) (safe (snd g1))))
    delegations =
      [ at "certificate of the next epoch" 5 (certify g1 newDelegate 1)
      , at "certificate of the present epoch" 25 (certify g1 newDelegate 1)
      , at "certificate of the genesis epoch" 5 (certify g1 newDelegate 0)
      , at "certificate of a past epoch" 25 (certify g1 newDelegate 0)
      , at "certificate of an epoch too far" 5 (certify g1 newDelegate 2)
      , at "certificate of the greatest epoch" 5 (certify g1 newDelegate maxBound)
      , from "certificate again" "certificate of the next epoch" 6 (certify g1 newDelegate 1)
      , from "certificate again in its slot" "certificate of the present epoch" 25 (certify g1 d2 2)
      , from "certificate of another genesis key" "certificate of the next epoch" 5 (certify g2 d2 1)
      , at "certificate of no genesis key" 5 (certify d1 newDelegate 1)
      , at "certificate with a wrong signature" 25 (certificate forged {Delegation.aEpoch = Delegation.aEpoch (Delegation.signCertificate magic (fst newDelegate) (EpochNumber 1) (safe (snd g1)))})
      , at "certificate that would take effect past the last slot" (maxBound - 1) (certify g1 newDelegate (maxBound `div` 20))
      , at "certificate in the last slot" maxBound (certify g1 newDelegate (maxBound `div` 20))
      , from "certificate to a key that is a delegate" "certificate of the next epoch" 9 (certify g2 newDelegate 1)
      ]

    -- proposals
    v1 = ProtocolVersion 0 1 0
    full = proposed v1 fullUpdate "scarab" 1 ["linux64", "win64"]
    software n = proposed (ProtocolVersion 0 0 0) noUpdate "scarab" n ["linux64"]
    protocolOnly v u = proposed v u "scarab" 0 []
    propose name slot body = at name slot (proposal (signed d1 body))
    proposals =
      [ propose "proposal" 5 full
      , propose "proposal of software" 5 (software 1)
      , propose "proposal of software number 0" 5 (software 0)
      , propose "proposal of software number 2" 5 (software 2)
      , from "proposal again" "proposal" 6 (proposal (signed d1 full))
      , from "proposal of the same version" "proposal" 6 (proposal (signed d2 (proposed v1 noUpdate "other" 1 [])))
      , from "proposal of the same software" "proposal of software" 6 (proposal (signed d2 (proposed (ProtocolVersion 1 0 0) noUpdate "scarab" 1 [])))
      , from "proposal of other software" "proposal of software" 6 (proposal (signed d2 (proposed (ProtocolVersion 0 0 0) noUpdate "other" 1 ["b", "a"])))
      , propose "proposal of version 1.0.0" 5 (protocolOnly (ProtocolVersion 1 0 0) noUpdate)
      , propose "proposal of version 0.2.0" 5 (protocolOnly (ProtocolVersion 0 2 0) noUpdate)
      , propose "proposal of version 0.0.1" 5 (protocolOnly (ProtocolVersion 0 0 1) noUpdate)
      , propose "proposal of the adopted version with other parameters" 5 (protocolOnly (ProtocolVersion 0 0 0) noUpdate {ppuMaxTxSize = Just 1000})
      , at "proposal by a genesis key" 5 (proposal (signed g1 full))
      , at "proposal with a wrong signature" 5 (proposal (Proposal.unsafeProposal full (fst d1) (Proposal.signature (signed d1 (software 1)))))
      , propose "proposal with too large a block" 5 (protocolOnly v1 noUpdate {ppuMaxBlockSize = Just 40001})
      , propose "proposal with twice the block" 5 (protocolOnly v1 noUpdate {ppuMaxBlockSize = Just 40000})
      , propose "proposal with too large a transaction" 5 (protocolOnly v1 noUpdate {ppuMaxTxSize = Just 20000})
      , propose "proposal with script version 2" 5 (protocolOnly v1 noUpdate {ppuScriptVersion = Just 2})
      , propose "proposal with sizes past 64 bits" 5 (protocolOnly v1 noUpdate {ppuMaxHeaderSize = Just (2 ^ (64 :: Int)), ppuMaxProposalSize = Just (2 ^ (64 :: Int) - 1)})
      , from "proposal of the script version after the greatest" "greatest" 5 (proposal (signed d1 (protocolOnly v1 noUpdate {ppuScriptVersion = Just 0})))
      , from "proposal of the script version before the greatest" "greatest" 5 (proposal (signed d1 (protocolOnly v1 noUpdate {ppuScriptVersion = Just (maxBound - 1)})))
      , from "proposal of the software version after the greatest" "greatest" 5 (proposal (signed d1 (software 0)))
      , from "proposal of software version 1 after the greatest" "greatest" 5 (proposal (signed d1 (software 1)))
      , propose "proposal too large" 5 (proposed v1 fullUpdate "scarab" 1 ["a", "b", "c", "d"])
      , propose "proposal with a long tag" 5 (proposed v1 noUpdate "scarab" 1 ["elevenchars"])
      , propose "proposal with a tag that is not ASCII" 5 (proposed v1 noUpdate "scarab" 1 ["\233"])
      , propose "proposal with a long name" 5 (proposed v1 noUpdate "thirteenchars" 1 [])
      , propose "proposal with a name that is not ASCII" 5 (proposed v1 noUpdate "caf\233" 1 [])
      ]

    -- votes
    softwareId = upIdOf (signed d1 (software 1))
    fullId = upIdOf (signed d1 full)
    wrongVote = Vote.unsafeVote (fst d1) softwareId (Vote.signature (voted d1 fullId))
    votes =
      [ from "vote" "proposal of software" 6 (vote (voted d1 softwareId))
      , from "vote of another delegate" "vote" 7 (vote (voted d2 softwareId))
      , from "vote after the confirmation" "vote of another delegate" 8 (vote (voted d3 softwareId))
      , from "vote again" "vote" 7 (vote (voted d1 softwareId))
      , at "vote for no proposal" 6 (vote (voted d1 softwareId))
      , from "vote by a genesis key" "proposal of software" 6 (vote (voted g1 softwareId))
      , from "vote with a wrong signature" "proposal of software" 6 (vote wrongVote)
      , from "vote for a protocol update" "proposal" 6 (vote (voted d1 fullId))
      , from "vote by a replaced delegate" "proposal after a certificate" 9 (vote (voted d1 softwareId2))
      , from "vote by the new delegate" "proposal after a certificate" 9 (vote (voted newDelegate softwareId2))
      , from "vote by the new delegate too early" "proposal after a certificate" 8 (vote (voted newDelegate softwareId2))
      ]
    softwareId2 = upIdOf (signed d2 (software 1))

    -- what the encoding replaces
    replaced old new bytes =
      let (a, b) = BS.breakSubstring old bytes
       in if BS.null b then error "nothing to replace" else a <> new <> BS.drop (BS.length old) b
    zero = enc (hashRaw "\NUL")
    withFee :: Integer -> Integer -> BS.ByteString
    withFee summand multiplier =
      let policy = BS.pack [0x82] <> enc summand <> enc multiplier
       in replaced
            (enc (ppuTxFeePolicy fullUpdate))
            (BS.pack [0x81, 0x82, 0x00, 0xd8, 0x18] <> enc policy)
            (proposal (signed d1 full))
    canonical =
      [ at "proposal with other installer hashes" 5 (replaced (BS.pack [0x84] <> zero) (BS.pack [0x84, 0x43, 1, 2, 3]) (proposal (signed d1 full)))
      , at "proposal with a summand of a fraction" 5 (replaced (enc (1100000000000 :: Integer)) (enc (1099999999600 :: Integer)) (proposal (signed d1 full)))
      , at "proposal with a summand of a half" 5 (replaced (enc (1100000000000 :: Integer)) (enc (1100500000000 :: Integer)) (proposal (signed d1 full)))
      , at "proposal with a bignum size" 5 (replaced (enc (30000 :: Integer)) (BS.pack [0xc2, 0x43, 0, 0x75, 0x30]) (proposal (signed d1 full)))
      , from "vote with no as its decision" "proposal of software" 6 (let b = vote (voted d1 softwareId) in replaced (BS.pack [0xf5, 0x58, 0x40]) (BS.pack [0xf4, 0x58, 0x40]) b)
      , at "proposal with a summand of 2^64 lovelace" 5 (withFee (2 ^ (64 :: Int) * 1000000000) (44500000000))
      , at "proposal with a summand past all lovelace" 5 (withFee (45000000000000001 * 1000000000) (44500000000))
      , at "proposal with a summand below zero that rounds to it" 5 (withFee (-400000000) (44500000000))
      , at "proposal with a multiplier below zero" 5 (withFee (1100000000000) (-2 ^ (64 :: Int) - 1))
      , propose "proposal with tags past the basic plane" 5 (proposed v1 noUpdate "scarab" 1 ["\65536", "\65533"])
      , at "payload with a byte after it" 1 (payment pay [byKey alice pay] <> BS.pack [0])
      , at "payload of kind 4" 1 (BS.pack [0x82, 4, 0])
      ]

-- | The order the votes need: the proposal by the second delegate after the certificate.
ordered :: [Case]
ordered =
  let (before, after) = break ((== "vote") . cName) cases
      body = ProposalBody (ProtocolVersion 0 0 0) noUpdate (SoftwareVersion (ApplicationName "scarab") 1) (Map.fromList [(SystemTag "linux64", InstallerHash (hashRaw "linux64"))])
      extra = Case "proposal after a certificate" (Just "certificate of the next epoch") 6 (proposal (signed d2 body))
   in before <> [extra] <> after

-- ---------------------------------------------------------------- longer heads

data Item
  = Leaf Word8 Word8 Word64
  | Bytes Word8 Word64 Inside
  | Items Word8 Word64 [Item]
  | Endless Word8 [Item]

data Inside = Raw BS.ByteString | Nested Item

parse :: BS.ByteString -> (Item, BS.ByteString)
parse bs = case BS.uncons bs of
  Nothing -> error "no item"
  Just (b, rest)
    | info == 31 -> let (xs, r) = untilBreak rest in (Endless major xs, r)
    | major == 2 || major == 3 -> let (c, r) = BS.splitAt (fromIntegral n) tl in (Bytes major n (Raw c), r)
    | major == 4 -> let (xs, r) = times n tl in (Items major n xs, r)
    | major == 5 -> let (xs, r) = times (2 * n) tl in (Items major n xs, r)
    | major == 6 -> case parse tl of
        (Bytes 2 l (Raw c), r) | n == 24 -> (Items major n [Bytes 2 l (Nested (fst (parse c)))], r)
        (x, r) -> (Items major n [x], r)
    | otherwise -> (Leaf major info n, tl)
    where
      major = shiftR b 5
      info = b .&. 31
      width = if info < 24 then 0 else shiftL 1 (fromIntegral info - 24) :: Int
      (arg, tl) = BS.splitAt width rest
      n = if info < 24 then fromIntegral info else BS.foldl' (\a x -> shiftL a 8 .|. fromIntegral x) 0 arg
  where
    times :: Word64 -> BS.ByteString -> ([Item], BS.ByteString)
    times 0 r = ([], r)
    times k r = let (x, r') = parse r; (xs, r'') = times (k - 1) r' in (x : xs, r'')
    untilBreak r = case BS.uncons r of
      Just (0xff, r') -> ([], r')
      _ -> let (x, r') = parse r; (xs, r'') = untilBreak r' in (x : xs, r'')

-- | A head `extra` sizes longer than the shortest that holds the argument, if there is one.
headBytes :: Word8 -> Word64 -> Int -> BS.ByteString
headBytes major n extra =
  if size == 0 then BS.pack [shiftL major 5 .|. fromIntegral n] else BS.cons (shiftL major 5 .|. (23 + fromIntegral size)) big
  where
    least
      | n < 24 = 0
      | n < 256 = 1
      | n < 65536 = 2
      | n < 4294967296 = 3
      | otherwise = 4 :: Int
    size = min 4 (least + extra)
    big = BS.pack [fromIntegral (shiftR n (8 * i)) | i <- reverse [0 .. shiftL 1 (size - 1) - 1]]

-- | The item with its head number `target` written one size longer, and the count of its heads.
-- The checksum of an address is made again, so that what is refused is the head and not the sum.
write :: Int -> Int -> Item -> (Int, BS.ByteString)
write target i = \case
  Leaf 7 info n -> (i, if info < 24 then BS.pack [shiftL 7 5 .|. info] else error ("a simple value " <> show n))
  Leaf major _ n -> (i + 1, headBytes major n (at i))
  Bytes major n (Raw c) -> (i + 1, headBytes major n (at i) <> c)
  Bytes major _ (Nested x) ->
    let (j, c) = write target (i + 1) x in (j, headBytes major (fromIntegral (BS.length c)) (at i) <> c)
  Items 4 2 [Items 6 24 [Bytes 2 _ (Nested body)], Leaf 0 _ _] ->
    let (j, c) = write target (i + 3) body
     in ( j + 1
        , headBytes 4 2 (at i)
            <> headBytes 6 24 (at (i + 1))
            <> headBytes 2 (fromIntegral (BS.length c)) (at (i + 2))
            <> c
            <> headBytes 0 (fromIntegral (crc32 c)) (at j)
        )
  Items major n xs -> let (j, bs) = several (i + 1) xs in (j, headBytes major n (at i) <> bs)
  Endless major xs -> let (j, bs) = several i xs in (j, BS.pack [shiftL major 5 .|. 31] <> bs <> BS.pack [0xff])
  where
    at k = if k == target then 1 else 0
    several k [] = (k, BS.empty)
    several k (x : xs) = let (j, b) = write target k x; (j', bs) = several j xs in (j', b <> bs)

widened :: [Value]
widened =
  [ object (["of" .= cName c, "head" .= n] <> patch (cPayload c) bytes <> answer c bytes)
  | c <- ordered
  , cName c `elem` ["payment to 127 bytes of address attributes", "redemption", "certificate of the next epoch", "proposal", "vote"]
  , let item = fst (parse (cPayload c))
  , let (heads, same) = write (-1) 0 item
  , same == cPayload c || error ("not written back: " <> T.unpack (cName c))
  , n <- [0 .. heads - 1]
  , let bytes = snd (write n 0 item)
  , bytes /= cPayload c
  ]
  where
    -- the bytes of the case that stay before and after, and what is between them now
    patch old new =
      let before = length (takeWhile id (BS.zipWith (==) old new))
          rest = BS.drop before
          after = length (takeWhile id (BS.zipWith (==) (BS.reverse (rest old)) (BS.reverse (rest new))))
       in [ "before" .= before
          , "after" .= after
          , "between" .= hex (BS.dropEnd after (rest new))
          ]
    answer c bytes = case (read' bytes, read' (cPayload c)) of
      (Left _, _) -> ["read" .= False]
      (Right a, Right b) -> ["read" .= True, "sameAsOf" .= (enc (() <$ canonicalise a) == enc (() <$ canonicalise b))]
      (_, Left _) -> error "the case itself is read"

main :: IO ()
main =
  mapM_ (LBS.putStr . (<> "\n") . encode)
    $ [ object
          [ "genesis"
              .= object
                [ "protocolMagic" .= unProtocolMagicId magic
                , "k" .= unBlockCount securityParam
                , "genesisKeys" .= [keyHashText (hashKey (fst g)) | g <- genesisKeys]
                , "certificates" .= [hex (enc c) | c <- certificates]
                , "parameters" .= parametersJson parameters
                , "state" .= object (sections origin)
                ]
          ]
      , object ["greatest" .= object (sections greatest)]
      ]
    <> [object ["case" .= c] | c <- run (Map.singleton "greatest" greatest) ordered]
    <> [object ["widened" .= w] | w <- widened]
