-- SPDX-License-Identifier: Apache-2.0
{-# LANGUAGE DataKinds #-}
{-# LANGUAGE LambdaCase #-}
{-# LANGUAGE NumericUnderscores #-}
{-# LANGUAGE OverloadedStrings #-}
{-# LANGUAGE PackageImports #-}
{-# LANGUAGE ScopedTypeVariables #-}
{-# LANGUAGE TypeApplications #-}

-- What the unchanged ledger answers on Dijkstra transactions, each in the form of a submission and in that of a block.
--
-- The state is the one the reference makes of a chain that is in Dijkstra from its genesis (`createInitialState`,
-- then `injectIntoTestState`), with outputs of the keys below, ticked to the slot by TICK. A submission is decoded as a
-- `MempoolTx` and goes to `applyTxWithFullValidation` with the environment and the state the ledger makes of the
-- `NewEpochState` (`mkMempoolEnv`, `mkMempoolState`). A block's transaction goes through LEDGERS alone: what LEDGERS
-- adds to LEDGER, the block's limits, must not be what refuses a case.
module Main (main) where

import Cardano.Crypto.DSIGN (deriveVerKeyDSIGN, genKeyDSIGN, signedDSIGN)
import Cardano.Crypto.Hash (castHash)
import Cardano.Crypto.Seed (mkSeedFromBytes)
import Cardano.Ledger.Alonzo.Genesis (AlonzoGenesis)
import Cardano.Ledger.BaseTypes (EpochNo (..), Globals (..), Network (..), StrictMaybe (..), mkTxIxPartial, textToUrl)
import Cardano.Ledger.Address (DirectDeposits (..))
import Cardano.Ledger.Allegra.Scripts (ValidityInterval (..))
import Cardano.Ledger.Api.Tx.Body (currentTreasuryValueTxBodyL, networkIdTxBodyL, proposalProceduresTxBodyL, referenceInputsTxBodyL, treasuryDonationTxBodyL, vldtTxBodyL, votingProceduresTxBodyL)
import Cardano.Ledger.Binary (DecCBOR (..), EncCBOR, decodeFullAnnotator, serialize')
import qualified Cardano.Ledger.Binary.Plain as Plain
import Cardano.Ledger.Coin (Coin (..))
import Cardano.Ledger.Conway.Genesis (ConwayGenesis)
import Cardano.Ledger.Conway.Governance (Anchor (..), GovAction (..), GovActionId (..), GovActionIx (..), ProposalProcedure (..), Vote (..), Voter (..), VotingProcedure (..), VotingProcedures (..))
import qualified Cardano.Ledger.Conway.Rules as Conway
import Cardano.Ledger.Conway.TxCert
import Cardano.Ledger.DRep (DRep (..))
import Cardano.Ledger.Hashes (unsafeMakeSafeHash)
import Cardano.Ledger.Core hiding (Value)
import Cardano.Ledger.Credential (Credential (..), StakeReference (..))
import Cardano.Ledger.Dijkstra (DijkstraEra)
import Cardano.Ledger.Dijkstra.Genesis (DijkstraGenesis)
import Cardano.Ledger.Dijkstra.TxBody (DijkstraEraTxBody (..))
import Cardano.Ledger.Dijkstra.Tx (Tx (MkDijkstraTx), decodeDijkstraTopTxInBlock)
import Cardano.Ledger.Genesis (NoGenesis (..))
import Cardano.Ledger.Keys (DSIGN, VKey (..), WitVKey (..), asWitness)
import Cardano.Ledger.Shelley.API (applyTickNoEvents)
import Cardano.Ledger.Shelley.API.Mempool (ApplyTxError, MempoolTx, applyTxWithFullValidation, mkMempoolEnv, mkMempoolState)
import Cardano.Ledger.Shelley.Genesis (ShelleyGenesis (..), fromNominalDiffTimeMicro, mkShelleyGlobals)
import Cardano.Ledger.Shelley.LedgerState (LedgerState, NewEpochState (..), curPParamsEpochStateL, EpochState (..), esLStateL, nesEsL)
import qualified Cardano.Ledger.Shelley.Rules as Shelley
import Cardano.Ledger.Shelley.Transition (EraTransition (..), createInitialState, mkShelleyTransitionConfig)
import Cardano.Ledger.State (UTxO (..), utxoL)
import Cardano.Ledger.TxIn (TxId (..), TxIn (..))
import Cardano.Ledger.Val (inject)
import Cardano.Slotting.EpochInfo (fixedEpochInfo)
import Cardano.Slotting.Slot (SlotNo (..))
import Cardano.Slotting.Time (mkSlotLength)
import Control.Monad (foldM)
import Control.Monad.Reader (runReader)
import Control.State.Transition.Extended (TRC (..), applySTS)
import Data.Aeson (FromJSON, Value, eitherDecodeFileStrict, encode, object, (.=))
import qualified Data.ByteString as BS
import qualified "base16-bytestring" Data.ByteString.Base16 as Hex
import qualified Data.ByteString.Lazy as LBS
import qualified Data.ByteString.Lazy.Char8 as LBS8
import Data.Bifunctor (first)
import Data.Foldable (toList)
import Data.List (isInfixOf)
import Data.List.NonEmpty (NonEmpty)
import Data.Maybe (fromJust)
import qualified Data.Map.Strict as Map
import qualified Data.OMap.Strict as OMap
import qualified Data.OSet.Strict as OSet
import qualified Data.Sequence as Seq
import qualified Data.Sequence.Strict as SSeq
import qualified Data.Set as Set
import Data.Text (Text)
import qualified Data.Text.Encoding as Text
import Data.Word (Word8)
import Lens.Micro ((%~), (&), (.~), (^.))
import System.Environment (getArgs)
import System.Exit (die)
import System.FS.API.Types (MountPoint (..))
import System.FS.IO (ioHasFS)

type E = DijkstraEra

hex :: BS.ByteString -> Text
hex = Text.decodeUtf8 . Hex.encode

-- | The encoding at the era's version.
enc :: EncCBOR a => a -> BS.ByteString
enc = serialize' (eraProtVerLow @E)

data Key = Key { secret :: Word8 }

vkey :: Key -> VKey kr
vkey = VKey . deriveVerKeyDSIGN . genKeyDSIGN @DSIGN . mkSeedFromBytes . BS.replicate 32 . secret

keyAddress :: Network -> Key -> Addr
keyAddress network k = Addr network (KeyHashObj (hashKey (vkey k))) StakeRefNull

-- | The first of these holds the outputs a case spends.
alice, bob :: Key
alice = Key 1
bob = Key 2

-- | The input a state is given its `n`th output at.
funds :: Word8 -> TxIn
funds n = TxIn (TxId (hashAnnotated (mkBasicTxBody @E @TopTx & feeTxBodyL .~ Coin (toInteger n)))) (mkTxIxPartial 0)

signed :: [Key] -> Tx TopTx E -> Tx TopTx E
signed keys tx = tx & witsTxL . addrTxWitsL .~ Set.fromList (map (witnessOf (extractHash (hashAnnotated (tx ^. bodyTxL)))) keys)

witnessOf :: Hash HASH EraIndependentTxBody -> Key -> WitVKey Witness
witnessOf digest k =
  WitVKey (asWitness (vkey k)) (signedDSIGN () digest (genKeyDSIGN (mkSeedFromBytes (BS.replicate 32 (secret k)))))

signedSub :: [Key] -> Tx SubTx E -> Tx SubTx E
signedSub keys tx = tx & witsTxL . addrTxWitsL .~ Set.fromList (map (witnessOf (extractHash (hashAnnotated (tx ^. bodyTxL)))) keys)

globalsOf :: ShelleyGenesis -> Globals
globalsOf sg =
  mkShelleyGlobals sg (fixedEpochInfo (sgEpochLength sg) (mkSlotLength (fromNominalDiffTimeMicro (sgSlotLength sg))))

-- | What one entry must answer, so that a case cannot be recorded for another reason than its own: a refusal names a
-- constructor its failures must show.
data Expect = Accepts | Refuses String | Malformed

data Case = Case
  { name :: Text
  , submission :: BS.ByteString
  , block :: BS.ByteString
  , whenSubmitted :: Expect
  , whenInBlock :: Expect
  }

-- | The transaction as a client submits it, and as a block holds it.
forms :: Tx TopTx E -> (BS.ByteString, BS.ByteString)
forms tx = (BS.concat [BS.singleton 0x83, body, wits, nil], BS.concat [BS.singleton 0x84, body, wits, nil, BS.singleton 0xf5])
  where
    body = enc (tx ^. bodyTxL)
    wits = enc (tx ^. witsTxL)
    nil = BS.singleton 0xf6

both :: Text -> Tx TopTx E -> Expect -> Case
both n tx expected = apart n tx expected expected

apart :: Text -> Tx TopTx E -> Expect -> Expect -> Case
apart n tx = Case n s b where (s, b) = forms tx

-- | The outputs every case starts from: ten of ten ada and three of a million, `alice`'s.
utxo :: Network -> UTxO E
utxo network =
  UTxO (Map.fromList [(funds n, mkBasicTxOut (keyAddress network alice) (inject (Coin v))) | (n, v) <- [(n, 10_000_000) | n <- [0 .. 9]] <> [(n, million) | n <- [10 .. 12]]])

-- | Spends the inputs, pays `bob` the value and leaves the fee.
paying :: Network -> [TxIn] -> Coin -> Coin -> TxBody TopTx E
paying network ins value fee =
  mkBasicTxBody
    & inputsTxBodyL .~ Set.fromList ins
    & outputsTxBodyL .~ SSeq.singleton (mkBasicTxOut (keyAddress network bob) (inject value))
    & feeTxBodyL .~ fee

-- | A sub-transaction that spends the input and pays `bob` the value.
sub :: Network -> [Key] -> TxIn -> Coin -> Tx SubTx E
sub network keys input value =
  signedSub keys . mkBasicTx $
    mkBasicTxBody
      & inputsTxBodyL .~ Set.singleton input
      & outputsTxBodyL .~ SSeq.singleton (mkBasicTxOut (keyAddress network bob) (inject value))

cases :: Network -> [Case]
cases network =
  [ both "payment" good Accepts
  , both "payment-unsigned" (mkBasicTx body) (Refuses "MissingVKeyWitnessesUTXOW")
  , both "payment-signed-by-another" (signed [bob] (mkBasicTx body)) (Refuses "MissingVKeyWitnessesUTXOW")
  , both "payment-wrong-signature" (good & bodyTxL .~ pay [funds 0] 9_000_001 999_999) (Refuses "InvalidWitnessesUTXOW")
  , both "value-not-conserved" (ok (pay [funds 0] 9_000_000 1_000_001)) (Refuses "ValueNotConservedUTxO")
  , both "fee-too-small" (ok (pay [funds 0] 9_999_999 1)) (Refuses "FeeTooSmallUTxO")
  , both "two-failures" (mkBasicTx (pay [funds 0] 9_999_999 2)) (Refuses "MissingVKeyWitnessesUTXOW")
  , apart "every-input-spent" (ok (pay [spent] 9_000_000 1_000_000)) (Refuses "AllInputsAreSpent") (Refuses "BadInputsUTxO")
  , both "one-input-spent" (ok (pay [funds 0, spent] 9_000_000 1_000_000)) (Refuses "BadInputsUTxO")
  , both "expired" (ok (body & vldtTxBodyL .~ ValidityInterval SNothing (SJust (SlotNo 10)))) (Refuses "OutsideValidityIntervalUTxO")
  , both "not-yet-valid" (ok (body & vldtTxBodyL .~ ValidityInterval (SJust (SlotNo 11)) SNothing)) (Refuses "OutsideValidityIntervalUTxO")
  , both "last-valid-slot" (ok (body & vldtTxBodyL .~ ValidityInterval (SJust (SlotNo 10)) (SJust (SlotNo 11)))) Accepts
  , both "treasury-mismatch" (ok (body & currentTreasuryValueTxBodyL .~ SJust (Coin 1))) (Refuses "DijkstraTreasuryValueMismatch")
  , both "sub-payment" (ok (with [sub network [alice] (funds 1) (Coin 10_000_000)])) Accepts
  , both "sub-payments-two" (ok (with [sub network [alice] (funds n) (Coin 10_000_000) | n <- [1, 2]])) Accepts
  , both "sub-unsigned" (ok (with [sub network [] (funds 1) (Coin 10_000_000)])) (Refuses "SubUtxowFailure")
  , both "sub-input-spent" (ok (with [sub network [alice] spent (Coin 10_000_000)])) (Refuses "DijkstraSubLedgersFailure")
  , both "sub-spends-the-top-input" (ok (with [sub network [alice] (funds 0) (Coin 10_000_000)])) (Refuses "BadInputsUTxO")
  , both "sub-unbalanced-top-pays" (ok (pay [funds 0] 8_000_000 1_000_000 & subs [sub network [alice] (funds 1) (Coin 11_000_000)])) Accepts
  , Case "submission-true-flag" (BS.concat [BS.singleton 0x84, encBody, encWits, BS.pack [0xf5, 0xf6]]) goodBlock Accepts Accepts
  , Case "false-flag" (BS.concat [BS.singleton 0x84, encBody, encWits, BS.pack [0xf4, 0xf6]]) (BS.init goodBlock <> BS.singleton 0xf4) Malformed (Refuses "ValidationTagMismatch")
  , Case "forms-exchanged" goodBlock goodSubmission Malformed Malformed
  , Case "a-byte-too-many" (BS.snoc goodSubmission 0) (BS.snoc goodBlock 0) Malformed Malformed
  , Case "a-byte-too-few" (BS.init goodSubmission) (BS.init goodBlock) Malformed Malformed
  ]
    <> entities network
  where
    pay ins value fee = paying network ins (Coin value) (Coin fee)
    ok = signed [alice] . mkBasicTx
    body = pay [funds 0] 9_000_000 1_000_000
    good = ok body
    (goodSubmission, goodBlock) = forms good
    encBody = enc (good ^. bodyTxL)
    encWits = enc (good ^. witsTxL)
    subs txs = subTransactionsTxBodyL .~ OMap.fromFoldable txs
    with txs = body & subs txs
    spent = funds 200

-- | A million ada, of `alice`.
million :: Integer
million = 1_000_000_000_000

-- | A body that spends one of `alice`'s million ada and leaves `more` (deposits, or what it puts in accounts) and the fee
-- out of its output.
rich :: Network -> Word8 -> Integer -> (TxBody TopTx E -> TxBody TopTx E) -> Tx TopTx E
rich network n more change =
  signed [alice] . mkBasicTx . change $ paying network [funds n] (Coin (million - 1_000_000 - more)) (Coin 1_000_000)

credential :: Key -> Credential kr
credential = KeyHashObj . hashKey . vkey

account :: Network -> Key -> AccountAddress
account network = AccountAddress network . AccountId . credential

pool :: Key -> KeyHash StakePool
pool = hashKey . vkey

anchor :: Anchor
anchor = Anchor (fromJust (textToUrl 64 "https://example.com")) (unsafeMakeSafeHash (castHash (extractHash (hashAnnotated (mkBasicTxBody @E @TopTx)))))

info :: Network -> Integer -> Key -> ProposalProcedure E
info network deposit k = ProposalProcedure (Coin deposit) (account network k) InfoAction anchor

stakeDeposit, drepDeposit, actionDeposit :: Integer
stakeDeposit = 2_000_000
drepDeposit = 500_000_000
actionDeposit = 100_000_000_000

-- | Two transactions before the cases: `alice` has a stake account of five ada and is a DRep, and an action is open.
preparations :: Network -> [Tx TopTx E]
preparations network =
  [ rich network 11 (stakeDeposit + drepDeposit) $
      certsTxBodyL .~ SSeq.fromList [RegDepositTxCert (credential alice) (Coin stakeDeposit), RegDRepTxCert (credential alice) (Coin drepDeposit) SNothing]
  , rich network 12 (5_000_000 + actionDeposit) $
      (directDepositsTxBodyL .~ DirectDeposits (Map.singleton (account network alice) (Coin 5_000_000)))
        . (proposalProceduresTxBodyL .~ OSet.singleton (info network actionDeposit alice))
  ]

-- | Certificates, withdrawals, deposits into accounts, proposals, votes, native scripts and the limits of an output.
entities :: Network -> [Case]
entities network =
  [ certs "register" stakeDeposit [RegDepositTxCert (credential bob) (Coin stakeDeposit)] [bob] Accepts
  , certs "register-wrong-deposit" 1 [RegDepositTxCert (credential bob) (Coin 1)] [bob] (Refuses "DepositIncorrectDELEG")
  , certs "register-again" stakeDeposit [RegDepositTxCert (credential alice) (Coin stakeDeposit)] [] (Refuses "DelegAccountAlreadyRegistered")
  , certs "register-unsigned" stakeDeposit [RegDepositTxCert (credential bob) (Coin stakeDeposit)] [] (Refuses "MissingVKeyWitnessesUTXOW")
  , certs "unregister-unknown" (negate stakeDeposit) [UnRegDepositTxCert (credential bob) (Coin stakeDeposit)] [bob] (Refuses "StakeKeyNotRegisteredDELEG")
  , certs "unregister-with-a-balance" (negate stakeDeposit) [UnRegDepositTxCert (credential alice) (Coin stakeDeposit)] [] (Refuses "StakeKeyHasNonZeroAccountBalanceDELEG")
  , certs "delegate-to-abstain" 0 [DelegTxCert (credential alice) (DelegVote DRepAlwaysAbstain)] [] Accepts
  , certs "delegate-to-a-drep" 0 [DelegTxCert (credential alice) (DelegVote (DRepKeyHash (hashKey (vkey alice))))] [] Accepts
  , certs "delegate-to-no-drep" 0 [DelegTxCert (credential alice) (DelegVote (DRepKeyHash (hashKey (vkey bob))))] [] (Refuses "DelegateeDRepNotRegisteredDELEG")
  , certs "delegate-to-no-pool" 0 [DelegTxCert (credential alice) (DelegStake (pool bob))] [] (Refuses "DelegateeStakePoolNotRegisteredDELEG")
  , certs "register-and-delegate" stakeDeposit [RegDepositDelegTxCert (credential bob) (DelegVote DRepAlwaysNoConfidence) (Coin stakeDeposit)] [bob] Accepts
  , certs "register-drep" drepDeposit [RegDRepTxCert (credential bob) (Coin drepDeposit) (SJust anchor)] [bob] Accepts
  , certs "register-drep-again" drepDeposit [RegDRepTxCert (credential alice) (Coin drepDeposit) SNothing] [] (Refuses "DRepAlreadyRegistered")
  , certs "register-drep-wrong-deposit" 1 [RegDRepTxCert (credential bob) (Coin 1) SNothing] [bob] (Refuses "DRepIncorrectDeposit")
  , certs "unregister-drep" (negate drepDeposit) [UnRegDRepTxCert (credential alice) (Coin drepDeposit)] [] Accepts
  , certs "unregister-drep-wrong-refund" (-1) [UnRegDRepTxCert (credential alice) (Coin 1)] [] (Refuses "DRepIncorrectRefund")
  , certs "update-drep" 0 [UpdateDRepTxCert (credential alice) (SJust anchor)] [] Accepts
  , certs "update-no-drep" 0 [UpdateDRepTxCert (credential bob) SNothing] [bob] (Refuses "DRepNotRegistered")
  , certs "authorize-no-member" 0 [AuthCommitteeHotKeyTxCert (credential bob) (credential alice)] [bob] (Refuses "CommitteeIsUnknown")
  , certs "retire-no-pool" 0 [RetirePoolTxCert (pool bob) (EpochNo 1)] [bob] (Refuses "StakePoolNotRegisteredOnKeyPOOL")
  , both "withdraw-all" (rich network 10 (-5_000_000) (withdraw alice 5_000_000)) Accepts
  , both "withdraw-a-part" (rich network 10 (-1) (withdraw alice 1)) Accepts
  , both "withdraw-nothing" (rich network 10 0 (withdraw alice 0)) Accepts
  , both "withdraw-too-much" (rich network 10 (-5_000_001) (withdraw alice 5_000_001)) (Refuses "WithdrawalAmountsExceedingOriginalBalance")
  , both "withdraw-from-no-account" (also [bob] (rich network 10 0 (withdraw bob 0))) (Refuses "WithdrawalAccountsMissing")
  , both "withdraw-wrong-network" (rich network 10 0 (withdrawalsTxBodyL .~ Withdrawals (Map.singleton (account other alice) (Coin 0)))) (Refuses "WithdrawalAddressesWithWrongNetwork")
  , both "deposit" (rich network 10 7 (deposit network alice 7)) Accepts
  , both "deposit-to-no-account" (rich network 10 7 (deposit network bob 7)) (Refuses "DirectDepositAccountsMissing")
  , both "deposit-wrong-network" (rich network 10 7 (deposit other alice 7)) (Refuses "DirectDepositAddressesWithWrongNetwork")
  , both "propose" (rich network 10 actionDeposit (proposalProceduresTxBodyL .~ OSet.singleton (info network actionDeposit alice))) Accepts
  , both "propose-wrong-deposit" (rich network 10 1 (proposalProceduresTxBodyL .~ OSet.singleton (info network 1 alice))) (Refuses "ProposalDepositIncorrect")
  , both "propose-return-to-no-account" (rich network 10 actionDeposit (proposalProceduresTxBodyL .~ OSet.singleton (info network actionDeposit bob))) (Refuses "ProposalReturnAccountDoesNotExist")
  , both "vote" (rich network 10 0 (votes (DRepVoter (credential alice)) open)) Accepts
  , both "vote-of-no-drep" (also [bob] (rich network 10 0 (votes (DRepVoter (credential bob)) open))) (Refuses "VotersDoNotExist")
  , both "vote-on-no-action" (rich network 10 0 (votes (DRepVoter (credential alice)) (open {gaidGovActionIx = GovActionIx 1}))) (Refuses "GovActionsDoNotExist")
  , both "donation" (rich network 10 9 (treasuryDonationTxBodyL .~ Coin 9)) Accepts
  , both "network-id" (rich network 10 0 (networkIdTxBodyL .~ SJust network)) Accepts
  , both "network-id-wrong" (rich network 10 0 (networkIdTxBodyL .~ SJust other)) (Refuses "WrongNetworkInTxBody")
  , both "output-wrong-network" (rich network 10 2_000_000 (outputsTxBodyL %~ (SSeq.|> to other 2_000_000))) (Refuses "WrongNetwork")
  , both "output-too-small" (rich network 10 1 (outputsTxBodyL %~ (SSeq.|> to network 1))) (Refuses "BabbageOutputTooSmallUTxO")
  , both "reference-input" (rich network 10 0 (referenceInputsTxBodyL .~ Set.singleton (funds 1))) Accepts
  , both "reference-input-spent" (rich network 10 0 (referenceInputsTxBodyL .~ Set.singleton (funds 200))) (Refuses "BadInputsUTxO")
  , both "reference-input-also-spent" (rich network 10 0 (referenceInputsTxBodyL .~ Set.singleton (funds 10))) Accepts
  , both "sub-register" (subbed [bob] (certsTxBodyL .~ SSeq.singleton (RegDepositTxCert (credential bob) (Coin stakeDeposit))) stakeDeposit) Accepts
  , both "sub-register-again" (subbed [] (certsTxBodyL .~ SSeq.singleton (RegDepositTxCert (credential alice) (Coin stakeDeposit))) stakeDeposit) (Refuses "DelegAccountAlreadyRegistered")
  , both "sub-withdraw" (subbed [] (withdraw alice 5_000_000) (-5_000_000)) Accepts
  , both "sub-deposit" (subbed [] (deposit network alice 7) 7) Accepts
  , both "sub-deposit-to-no-account" (subbed [] (deposit network bob 7) 7) (Refuses "SubDirectDepositAccountsMissing")
  , both "sub-vote" (subbed [] (votes (DRepVoter (credential alice)) open) 0) Accepts
  , both "sub-vote-of-no-drep" (subbed [bob] (votes (DRepVoter (credential bob)) open) 0) (Refuses "VotersDoNotExist")
  , both "sub-treasury-mismatch" (subbed [] (currentTreasuryValueTxBodyL .~ SJust (Coin 1)) 0) (Refuses "SubTreasuryValueMismatch")
  ]
  where
    other = if network == Testnet then Mainnet else Testnet
    also keys tx = signed (alice : keys) (tx & witsTxL .~ mkBasicTxWits)
    certs n more list keys = both n (also keys (rich network 10 more (certsTxBodyL .~ SSeq.fromList list)))
    withdraw :: Key -> Integer -> TxBody l E -> TxBody l E
    withdraw k amount = withdrawalsTxBodyL .~ Withdrawals (Map.singleton (account network k) (Coin amount))
    deposit :: Network -> Key -> Integer -> TxBody l E -> TxBody l E
    deposit at k amount = directDepositsTxBodyL .~ DirectDeposits (Map.singleton (account at k) (Coin amount))
    votes :: Voter -> GovActionId -> TxBody l E -> TxBody l E
    votes voter action = votingProceduresTxBodyL .~ VotingProcedures (Map.singleton voter (Map.singleton action (VotingProcedure VoteYes SNothing)))
    open = GovActionId (txIdTx (preparations network !! 1)) (GovActionIx 0)
    to at value = mkBasicTxOut (keyAddress at bob) (inject (Coin value))
    -- a sub-transaction that spends an output of ten ada and changes accounts; the top one pays what it lacks
    subbed :: [Key] -> (TxBody SubTx E -> TxBody SubTx E) -> Integer -> Tx TopTx E
    subbed keys change more =
      rich network 10 more $
        subTransactionsTxBodyL
          .~ OMap.fromFoldable
            [ signedSub (alice : keys) . mkBasicTx . change $
                mkBasicTxBody & inputsTxBodyL .~ Set.singleton (funds 1) & outputsTxBodyL .~ SSeq.singleton (to network 10_000_000)
            ]

-- | The entry's answer, or why it is not the one the case is for.
checked :: Expect -> Answer -> Either String Value
checked expected found = case (expected, found) of
  (Accepts, Accepted st) -> Right (object ["accepted" .= hex st])
  (Refuses part, Refused fs shown) | part `isInfixOf` shown -> Right (object ["refused" .= map hex fs, "shown" .= shown])
  (Malformed, Unread e) -> Right (object ["malformed" .= e])
  (_, other) -> Left (take 1500 (describe other))
  where
    describe = \case
      Accepted _ -> "accepted"
      Refused _ shown -> "refused: " <> shown
      Unread e -> "malformed: " <> e

data Answer = Accepted BS.ByteString | Refused [BS.ByteString] String | Unread String

stateWith :: NewEpochState E -> LedgerState E -> BS.ByteString
stateWith nes ls = Plain.serialize' (nes & nesEsL . esLStateL .~ ls)

submitted :: Globals -> SlotNo -> NewEpochState E -> BS.ByteString -> Answer
submitted globals slot nes raw =
  case decodeFullAnnotator (eraProtVerLow @E) "MempoolTx" decCBOR (LBS.fromStrict raw) of
    Left e -> Unread (show e)
    Right (tx :: MempoolTx E) ->
      case applyTxWithFullValidation globals (mkMempoolEnv nes slot) (mkMempoolState nes) tx of
        Right (st, _) -> Accepted (stateWith nes st)
        Left (e :: ApplyTxError E) -> Refused [enc e] (show e)

inBlock :: Globals -> SlotNo -> NewEpochState E -> BS.ByteString -> Answer
inBlock globals slot nes raw =
  case decodeFullAnnotator (eraProtVerLow @E) "DijkstraTx" decodeDijkstraTopTxInBlock (LBS.fromStrict raw) of
    Left e -> Unread (show e)
    Right tx ->
      either ((\fs -> Refused (map enc fs) (show fs)) . map bare . toList) (Accepted . Plain.serialize') $
        applied globals slot nes (MkDijkstraTx tx)
  where
    bare = \case
      Conway.LedgerFailureInLedgers f -> f
      limit -> error ("a limit of the block: " <> show limit)

-- | LEDGERS of a block that holds this transaction alone.
applied :: Globals -> SlotNo -> NewEpochState E -> Tx TopTx E -> Either (NonEmpty (Conway.ConwayLedgersPredFailure E)) (NewEpochState E)
applied globals slot nes tx =
  fmap (\ls -> nes & nesEsL . esLStateL .~ ls) $
    runReader
      ( applySTS @(Conway.LEDGERS E)
          ( TRC
              ( Shelley.LedgersEnv slot (nesEL nes) (nes ^. nesEsL . curPParamsEpochStateL) (esChainAccountState (nesEs nes))
              , nes ^. nesEsL . esLStateL
              , Seq.singleton tx
              )
          )
      )
      globals

main :: IO ()
main =
  getArgs >>= \case
    [shelley, alonzo, conway, dijkstra] -> do
      sg <- readGenesis shelley
      ag :: AlonzoGenesis <- readGenesis alonzo
      cg :: ConwayGenesis <- readGenesis conway
      dg :: DijkstraGenesis <- readGenesis dijkstra
      let tc =
            mkTransitionConfig @E dg . mkTransitionConfig cg . mkTransitionConfig NoGenesis . mkTransitionConfig ag
              . mkTransitionConfig NoGenesis . mkTransitionConfig NoGenesis $ mkShelleyTransitionConfig sg
          globals = globalsOf sg
          network = sgNetworkId sg
          slot = SlotNo 10
      genesis <- injectIntoTestState (ioHasFS (MountPoint "/nonexistent")) tc (createInitialState tc)
      nes <-
        foldM
          (\before tx -> either (die . ("a preparation is refused: " <>) . show) pure (applied globals slot before tx))
          (applyTickNoEvents globals (genesis & utxoL .~ utxo network) slot)
          (preparations network)
      let
          one c = (,) <$> entry "submitted" whenSubmitted (submitted globals slot nes (submission c)) c
                      <*> entry "in a block" whenInBlock (inBlock globals slot nes (block c)) c
          entry side expected found c = first (\e -> show (name c) <> " " <> side <> ": " <> e) (checked (expected c) found)
          results = [(c, one c) | c <- cases network]
      case [e | (_, Left e) <- results] of
        [] -> pure ()
        wrong -> die (unlines wrong)
      LBS8.putStrLn (encode (object ["slot" .= unSlotNo slot, "state" .= hex (Plain.serialize' nes)]))
      sequence_
        [ LBS8.putStrLn . encode $
            object
              ["name" .= name c, "submission" .= hex (submission c), "submitted" .= s', "block" .= hex (block c), "inBlock" .= b']
        | (c, Right (s', b')) <- results
        ]
    _ -> die "arguments: the Shelley, Alonzo, Conway and Dijkstra genesis files"
  where
    readGenesis :: FromJSON g => FilePath -> IO g
    readGenesis f = either (die . ((f <> ": ") <>)) pure =<< eitherDecodeFileStrict f
