-- SPDX-License-Identifier: Apache-2.0
{-# LANGUAGE DataKinds #-}
{-# LANGUAGE LambdaCase #-}
{-# LANGUAGE NumericUnderscores #-}
{-# LANGUAGE OverloadedStrings #-}
{-# LANGUAGE PackageImports #-}
{-# LANGUAGE PatternSynonyms #-}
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
import Cardano.Ledger.Alonzo.Scripts (AsIx (..))
import Cardano.Ledger.Alonzo.Tx (hashScriptIntegrity, mkScriptIntegrity)
import Cardano.Ledger.Alonzo.TxWits (AlonzoEraTxWits (..), Redeemers (..), TxDats (..))
import Cardano.Ledger.Api.Tx.Out (dataHashTxOutL, referenceScriptTxOutL)
import Cardano.Ledger.BaseTypes (EpochNo (..), Exclusive (..), Globals (..), Inclusive (..), Network (..), StrictMaybe (..), mkTxIxPartial, textToUrl)
import Cardano.Ledger.Address (DirectDeposits (..))
import Cardano.Ledger.Allegra.Scripts (ValidityInterval (..), pattern RequireTimeExpire, pattern RequireTimeStart)
import Cardano.Ledger.Api.Tx.Body (collateralInputsTxBodyL, collateralReturnTxBodyL, currentTreasuryValueTxBodyL, mintTxBodyL, networkIdTxBodyL, proposalProceduresTxBodyL, referenceInputsTxBodyL, scriptIntegrityHashTxBodyL, totalCollateralTxBodyL, treasuryDonationTxBodyL, vldtTxBodyL, votingProceduresTxBodyL)
import Cardano.Ledger.Binary (DecCBOR (..), EncCBOR, decodeFullAnnotator, serialize')
import qualified Cardano.Ledger.Binary.Plain as Plain
import Cardano.Ledger.Coin (Coin (..))
import Cardano.Ledger.Conway.Genesis (ConwayGenesis)
import Cardano.Ledger.Conway.Governance (Anchor (..), GovAction (..), GovActionId (..), GovActionIx (..), ProposalProcedure (..), Vote (..), Voter (..), VotingProcedure (..), VotingProcedures (..))
import qualified Cardano.Ledger.Conway.Rules as Conway
import Cardano.Ledger.Conway.PParams (ConwayEraPParams (..))
import Cardano.Ledger.Conway.TxCert
import Cardano.Ledger.DRep (DRep (..))
import Cardano.Ledger.Hashes (unsafeMakeSafeHash)
import Cardano.Ledger.Core hiding (Value)
import Cardano.Ledger.Credential (Credential (..), StakeReference (..))
import Cardano.Ledger.Dijkstra (DijkstraEra)
import Cardano.Ledger.Dijkstra.Genesis (DijkstraGenesis)
import Cardano.Ledger.Dijkstra.Scripts (AccountBalanceInterval (..), AccountBalanceIntervals (..), DijkstraPlutusPurpose (..), pattern RequireGuard)
import Cardano.Ledger.Dijkstra.TxBody (DijkstraEraTxBody (..))
import Cardano.Ledger.Dijkstra.Tx (Tx (MkDijkstraTx), decodeDijkstraTopTxInBlock)
import Cardano.Ledger.Genesis (NoGenesis (..))
import Cardano.Ledger.Mary.Value (AssetName, MaryValue (..), MultiAsset (..), PolicyID (..), mkAssetName)
import Cardano.Ledger.Plutus (Data (..), ExUnits (..), Language (..), hashData)
import Cardano.Ledger.Shelley.Scripts (pattern RequireAllOf, pattern RequireAnyOf, pattern RequireSignature)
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
import Data.Typeable (Typeable)
import Data.Word (Word32, Word8)
import qualified PlutusLedgerApi.Common as P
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

-- | Whose ledger this is: in a few cases the two answer differently.
data Build = Leios | Release12
  deriving (Eq)

data Case = Case
  { name :: Text
  , submission :: BS.ByteString
  , block :: BS.ByteString
  , whenSubmitted :: Expect
  , whenInBlock :: Expect
  }

-- | The transaction as a client submits it, and as a block holds it.
forms :: Tx TopTx E -> (BS.ByteString, BS.ByteString)
forms = flagged True

-- | The same, with the block's flag as given.
flagged :: Bool -> Tx TopTx E -> (BS.ByteString, BS.ByteString)
flagged valid tx = (BS.concat [BS.singleton 0x83, body, wits, nil], BS.concat [BS.singleton 0x84, body, wits, nil, BS.singleton (if valid then 0xf5 else 0xf4)])
  where
    body = enc (tx ^. bodyTxL)
    wits = enc (tx ^. witsTxL)
    nil = BS.singleton 0xf6

both :: Text -> Tx TopTx E -> Expect -> Case
both n tx expected = apart n tx expected expected

apart :: Text -> Tx TopTx E -> Expect -> Expect -> Case
apart n tx = Case n s b where (s, b) = forms tx

-- | The outputs every case starts from: ten of ten ada and three of a million, `alice`'s, and those of `scriptOutputs`.
utxo :: Network -> UTxO E
utxo network =
  UTxO . (<> Map.fromList (scriptOutputs network)) $ (Map.fromList [(funds n, mkBasicTxOut (keyAddress network alice) (inject (Coin v))) | (n, v) <- [(n, 10_000_000) | n <- [0 .. 9]] <> [(n, million) | n <- [10 .. 12]]])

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

cases :: Build -> PParams E -> Network -> [Case]
cases build pp network =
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
    <> natives pp network
    <> plutuses build pp network
    <> balances network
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

data Lock = Runs Language | Fails Language | Native (NativeScript E)

-- | The script itself. The two Plutus ones are the shortest that take the arguments of an output with a datum and
-- give unit or the error.
scriptOf :: Lock -> Script E
scriptOf = \case
  Runs l -> plutus l (if l < PlutusV3 then [0x46, 1, 0, 0, 0x22, 0x24, 0x99] else [0x45, 1, 1, 0, 0x24, 0x99])
  Fails l -> plutus l (if l < PlutusV3 then [0x46, 1, 0, 0, 0x22, 0x26, 0x01] else [0x45, 1, 1, 0, 0x26, 0x01])
  Native n -> fromNativeScript n

-- | The script of these bytes, by the ledger's own reader.
plutus :: Language -> [Word8] -> Script E
plutus l = plutusOf l . BS.pack

plutusOf :: Language -> BS.ByteString -> Script E
plutusOf l bytes =
  either (error . show) id . decodeFullAnnotator (eraProtVerLow @E) "Script" decCBOR . LBS.fromStrict $
    BS.concat [BS.pack [0x82, fromIntegral (fromEnum l) + 1], enc bytes]

datum :: Data E
datum = Data (P.I 42)

lockedBy :: Network -> Lock -> TxOut E
lockedBy network l =
  mkBasicTxOut (Addr network (ScriptHashObj (hashScript (scriptOf l))) StakeRefNull) (inject (Coin 10_000_000)) & case l of
    Native _ -> id
    _ -> dataHashTxOutL .~ SJust (hashData datum)

-- | `alice`'s output that holds the script.
holding :: Network -> Script E -> TxOut E
holding network s = mkBasicTxOut (keyAddress network alice) (inject (Coin 10_000_000)) & referenceScriptTxOutL .~ SJust s

ofBob, early, late, guarded, guardedByScript, nothing, never :: NativeScript E
ofBob = RequireSignature (hashKey (vkey bob))
early = RequireTimeExpire (SlotNo 20)
late = RequireTimeStart (SlotNo 5)
guarded = RequireGuard (credential bob)
guardedByScript = RequireGuard (ScriptHashObj (hashScript (scriptOf (Native nothing))))
nothing = RequireAllOf mempty
never = RequireAnyOf mempty

locks :: [(Word8, Lock)]
locks =
  zip [20 ..] (map Runs languages)
    <> zip [30 ..] (map Fails languages)
    <> zip [40 ..] (map Native [ofBob, early, late, guarded, guardedByScript])

languages :: [Language]
languages = [PlutusV1, PlutusV2, PlutusV3, PlutusV4]

scriptOutputs :: Network -> [(TxIn, TxOut E)]
scriptOutputs network =
  [(funds n, lockedBy network l) | (n, l) <- locks] <> [(funds 50, holding network (scriptOf (Runs PlutusV4)))]

-- | The input locked by the script.
lockOf :: Lock -> TxIn
lockOf l = funds (fromJust (lookup (hashScript (scriptOf l)) [(hashScript (scriptOf other), n) | (n, other) <- locks]))

-- | What a transaction gives to its scripts.
data Given = Given
  { provided :: [Script E]
  , redeemed :: [DijkstraPlutusPurpose AsIx E]
  , data' :: [Data E]
  , used :: [Language]
  , units :: ExUnits
  }

given :: Given
given = Given [] [] [] [] (ExUnits 200_000 200_000_000)

-- | An unsigned transaction with these witnesses and the hash over them.
scripting :: Typeable l => PParams E -> Given -> TxBody l E -> Tx l E
scripting pp g body = bare & bodyTxL . scriptIntegrityHashTxBodyL .~ (hashScriptIntegrity <$> mkScriptIntegrity pp bare (Set.fromList (used g)))
  where
    bare =
      mkBasicTx body
        & witsTxL . scriptTxWitsL .~ Map.fromList [(hashScript x, x) | x <- provided g]
        & witsTxL . rdmrsTxWitsL .~ Redeemers (Map.fromList [(r, (Data (P.I 1), units g)) | r <- redeemed g])
        & witsTxL . datsTxWitsL .~ TxDats (Map.fromList [(hashData d, d) | d <- data' g])

spending :: Word32 -> DijkstraPlutusPurpose AsIx E
spending = DijkstraSpending . AsIx

-- | Native scripts and guards.
natives :: PParams E -> Network -> [Case]
natives pp network =
  [ both "native-signature" (spend ofBob [bob] id) Accepts
  , both "native-signature-missing" (spend ofBob [] id) (Refuses "ScriptWitnessNotValidatingUTXOW")
  , both "native-expire" (spend early [] (vldtTxBodyL .~ ValidityInterval SNothing (SJust (SlotNo 20)))) Accepts
  , both "native-expire-open" (spend early [] id) (Refuses "ScriptWitnessNotValidatingUTXOW")
  , both "native-start" (spend late [] (vldtTxBodyL .~ ValidityInterval (SJust (SlotNo 5)) SNothing)) Accepts
  , both "native-start-open" (spend late [] id) (Refuses "ScriptWitnessNotValidatingUTXOW")
  , both "native-guard" (spend guarded [bob] (guards [credential bob])) Accepts
  , both "native-guard-absent" (spend guarded [bob] id) (Refuses "ScriptWitnessNotValidatingUTXOW")
  , both "native-guard-unsigned" (spend guarded [] (guards [credential bob])) (Refuses "MissingVKeyWitnessesUTXOW")
  , both "native-guard-script" (spendWith [nothing] guardedByScript [] (guards [scripted nothing])) Accepts
  , both "native-guard-script-missing" (spend guardedByScript [] (guards [scripted nothing])) (Refuses "MissingScriptWitnessesUTXOW")
  , both "native-script-missing" (signed [] (mkBasicTx (base ofBob))) (Refuses "MissingScriptWitnessesUTXOW")
  , both "native-script-extraneous" (spendWith [never] ofBob [bob] id) (Refuses "ExtraneousScriptWitnessesUTXOW")
  , both "guard-fails" (plain [never] [] (guards [scripted never])) (Refuses "ScriptWitnessNotValidatingUTXOW")
  , both "guard-redundant" (plain [] [bob] (guards [credential bob])) Accepts
  , both "guards-two" (plain [nothing] [bob] (guards [credential bob, scripted nothing])) Accepts
  , both "required-guard" (plain [] [bob] (guards [credential bob] . required [(credential bob, SNothing)])) Accepts
  , both "required-guard-absent" (plain [] [] (required [(credential bob, SNothing)])) (Refuses "MissingRequiredGuards")
  , both "required-guard-key-with-datum" (plain [] [bob] (guards [credential bob] . required [(credential bob, SJust datum)])) (Refuses "MalformedGuardDatums")
  , both "required-guard-native-with-datum" (plain [nothing] [] (guards [scripted nothing] . required [(scripted nothing, SJust datum)])) (Refuses "MalformedGuardDatums")
  , both "sub-requires-guard" (plain [] [bob] (guards [credential bob] . subs [requiring])) Accepts
  , both "sub-requires-guard-absent" (plain [] [] (subs [requiring])) (Refuses "MissingRequiredGuards")
  , both "sub-native" (plain [] [] (subs [subSpend [scriptOf (Native ofBob)] [bob]])) Accepts
  , both "sub-native-script-of-the-top" (plain [ofBob] [] (subs [subSpend [] [bob]])) Accepts
  , both "sub-native-script-missing" (plain [] [] (subs [subSpend [] [bob]])) (Refuses "MissingScriptWitnessesUTXOW")
  , both "sub-native-signature-of-the-top" (plain [] [bob] (subs [subSpend [scriptOf (Native ofBob)] []])) (Refuses "ScriptWitnessNotValidatingUTXOW")
  , both "mint" (minting [] (SJust ofBob) [bob]) Accepts
  , both "mint-script-missing" (minting [] SNothing [bob]) (Refuses "MissingScriptWitnessesUTXOW")
  ]
  where
    base l = paying network [lockOf (Native l)] (Coin 9_000_000) (Coin 1_000_000)
    spend = spendWith []
    spendWith more l keys change = signed keys (scripting pp given {provided = map (scriptOf . Native) (l : more)} (change (base l)))
    plain scripts keys change =
      signed (alice : keys) (scripting pp given {provided = map (scriptOf . Native) scripts} (change (paying network [funds 0] (Coin 9_000_000) (Coin 1_000_000))))
    scripted = ScriptHashObj . hashScript . scriptOf . Native
    requiring = signedSub [alice] . mkBasicTx $ subBody (funds 1) & required [(credential bob, SNothing)]
    subSpend scripts keys = signedSub keys (scripting pp given {provided = scripts} (subBody (lockOf (Native ofBob))))
    subBody input = mkBasicTxBody & inputsTxBodyL .~ Set.singleton input & outputsTxBodyL .~ SSeq.singleton (mkBasicTxOut (keyAddress network bob) (inject (Coin 10_000_000)))
    subs txs = subTransactionsTxBodyL .~ OMap.fromFoldable txs
    minting more script keys =
      let assets = MultiAsset (Map.singleton (PolicyID (hashScript (scriptOf (Native ofBob)))) (Map.singleton asset 5))
       in signed (alice : keys) . scripting pp given {provided = more <> foldMap (pure . scriptOf . Native) script} $
            paying network [funds 0] (Coin 0) (Coin 1_000_000)
              & outputsTxBodyL .~ SSeq.singleton (mkBasicTxOut (keyAddress network bob) (MaryValue (Coin 9_000_000) assets))
              & mintTxBodyL .~ assets

-- | The asset without a name.
asset :: AssetName
asset = fromJust (mkAssetName mempty)

guards :: [Credential Guard] -> TxBody l E -> TxBody l E
guards list = guardsTxBodyL .~ OSet.fromFoldable list

required :: [(Credential Guard, StrictMaybe (Data E))] -> TxBody l E -> TxBody l E
required list = requiredTopLevelGuardsTxBodyL .~ Map.fromList list

-- | Plutus scripts. Every one of these has `alice`'s ten ada as collateral.
plutuses :: Build -> PParams E -> Network -> [Case]
plutuses build pp network =
  concat
    [ [ both ("plutus" <> v) (spend (Runs l)) Accepts
      , unflagged ("plutus" <> v <> "-said-to-fail") (spend (Runs l)) Accepts mismatch
      , both ("plutus" <> v <> "-fails") (spend (Fails l)) mismatch
      , unflagged ("plutus" <> v <> "-fails-as-said") (spend (Fails l)) mismatch Accepts
      ]
    | (v, l) <- zip ["-v1", "-v2", "-v3", "-v4"] languages
    ]
    <> [ unflagged "collateral-return" (with v4Fails (collateralReturnTxBodyL .~ SJust (out 8_000_000)) id) mismatch Accepts
       , unflagged "collateral-return-and-total" (with v4Fails ((collateralReturnTxBodyL .~ SJust (out 8_000_000)) . (totalCollateralTxBodyL .~ SJust (Coin 2_000_000))) id) mismatch Accepts
       , both "collateral-total-wrong" (with v4 ((collateralReturnTxBodyL .~ SJust (out 8_000_000)) . (totalCollateralTxBodyL .~ SJust (Coin 2_000_001))) id) (Refuses "IncorrectTotalCollateralField")
       , both "collateral-none" (with v4 (collateralInputsTxBodyL .~ mempty) id) (Refuses "NoCollateralInputs")
       , both "collateral-too-little" (with v4 (collateralReturnTxBodyL .~ SJust (out 9_000_000)) id) (Refuses "InsufficientCollateral")
       , both "collateral-of-a-script" (with v4 (collateralInputsTxBodyL .~ Set.singleton (lockOf (Runs PlutusV3))) id) (Refuses "ScriptsNotPaidUTxO")
       , both "redeemer-missing" (with v4 id (\g -> g {redeemed = []})) (Refuses "MissingRedeemers")
       , both "redeemer-extra" (with v4 id (\g -> g {redeemed = [spending 0, spending 1]})) (Refuses "ExtraRedeemers")
       , both "units-too-many" (with v4 id (\g -> g {units = ExUnits 16_500_001 1})) (Refuses "ExUnitsTooBigUTxO")
       , both "units-too-few" (with v4 id (\g -> g {units = ExUnits 1 1})) mismatch
       , both "integrity-hash-missing" (signed [alice] (spend v4 & bodyTxL . scriptIntegrityHashTxBodyL .~ SNothing)) (Refuses "ScriptIntegrityHashMismatch")
       , both "integrity-hash-of-another-language" (with v4 id (\g -> g {used = [PlutusV3]})) (Refuses "ScriptIntegrityHashMismatch")
       , both "datum-missing" (with (Runs PlutusV2) id (\g -> g {data' = []})) (Refuses "MissingRequiredDatums")
       , both "datum-not-asked-for" (with v4 id (\g -> g {data' = [datum, Data (P.I 43)]})) (Refuses "NotAllowedSupplementalDatums")
       , both "script-missing" (with v4 id (\g -> g {provided = []})) (Refuses "MissingScriptWitnessesUTXOW")
       , both "script-referenced" (with v4 (referenceInputsTxBodyL .~ Set.singleton (funds 50)) unprovided) Accepts
       , both "script-of-its-own-output" (with v4 (outputsTxBodyL .~ SSeq.singleton (out 9_000_000 & referenceScriptTxOutL .~ SJust (scriptOf v4))) unprovided) Accepts
       , both "script-of-its-collateral-return" (with v4 (collateralReturnTxBodyL .~ SJust (out 8_000_000 & referenceScriptTxOutL .~ SJust (scriptOf v4))) unprovided) Accepts
       , both "script-of-a-sub-output" (with v4 (subs [subPaying [alice] (funds 2) (out 10_000_000 & referenceScriptTxOutL .~ SJust (scriptOf v4)) given]) unprovided) Accepts
       , both "script-referenced-and-spent-by-a-sub" (with v4 ((referenceInputsTxBodyL .~ Set.singleton (funds 50)) . subs [subPaying [alice] (funds 50) (out 10_000_000) given]) unprovided) Accepts
       , both "plutus-guard" (guarding PlutusV4 (Runs PlutusV4) id) Accepts
       , both "plutus-guard-required-with-datum" (guarding PlutusV4 (Runs PlutusV4) (required [(hashed v4, SJust datum)])) Accepts
       , both "plutus-guard-required-without-datum" (guarding PlutusV4 (Runs PlutusV4) (required [(hashed v4, SNothing)])) (Refuses "MalformedGuardDatums")
       , both "plutus-guard-fails" (guarding PlutusV4 (Fails PlutusV4) id) mismatch
       , unflagged "plutus-guard-fails-as-said" (guarding PlutusV4 (Fails PlutusV4) id) mismatch Accepts
       , both "plutus-guard-v3" (guarding PlutusV3 (Runs PlutusV3) id) (Refuses "GuardScriptHashesNotSupported")
       , both "v3-with-a-deposit" (signed [alice] (with v3 (directDepositsTxBodyL .~ DirectDeposits (Map.singleton (account network alice) (Coin 7)) ) id & bodyTxL . outputsTxBodyL .~ SSeq.singleton (out 8_999_993))) (Refuses "DirectDepositsNotSupported")
       , both "v3-with-a-balance-interval" (with v3 (accountBalanceIntervalsTxBodyL .~ intervals (AccountBalanceExact (Coin 5_000_000))) id) (Refuses "AccountBalanceIntervalsNotSupported")
       , both "v4-with-a-balance-interval" (with v4 (accountBalanceIntervalsTxBodyL .~ intervals (AccountBalanceExact (Coin 5_000_000))) id) Accepts
       , both "v3-with-a-sub" (with v3 (subs [subPaying [alice] (funds 2) (out 10_000_000) given]) id) Accepts
       , both "v3-unbalanced-without-its-sub" (signed [alice] (with v3 (subs [subPaying [alice] (funds 2) (out 9_000_000) given]) id & bodyTxL . outputsTxBodyL .~ SSeq.singleton (out 10_000_000))) (Refuses "ValueNotConservedInLegacyMode")
       , both "v3-withdraws-nothing" (with v3 (withdrawing 0) id) (if build == Leios then Refuses "WithdrawalAmountsInexactInLegacyMode" else Accepts)
       , both "v3-withdraws-a-part" (with v3 (withdrawing 1) id) (Refuses (if build == Leios then "WithdrawalAmountsInexactInLegacyMode" else "WithdrawalPositiveNonDrainingAmountsInLegacyMode"))
       , both "v4-withdraws-nothing" (with v4 (withdrawing 0) id) Accepts
       , both "sub-plutus" (subbed (Runs PlutusV4)) Accepts
       , unflagged "sub-plutus-said-to-fail" (subbed (Runs PlutusV4)) Accepts mismatch
       , both "sub-plutus-fails" (subbed (Fails PlutusV4)) mismatch
       , unflagged "sub-plutus-fails-as-said" (subbed (Fails PlutusV4)) mismatch Accepts
       , both "sub-plutus-v3" (subbed (Runs PlutusV3)) (Refuses "UnsupportedScriptInSubTx")
       , both "mint-plutus" minting Accepts
       ]
  where
    v3 = Runs PlutusV3
    v4 = Runs PlutusV4
    v4Fails = Fails PlutusV4
    mismatch = Refuses "ValidationTagMismatch"
    unprovided g = g {provided = []}
    out value = mkBasicTxOut (keyAddress network bob) (inject (Coin value))
    hashed = ScriptHashObj . hashScript . scriptOf
    unflagged n tx s b = let (submission', block') = flagged False tx in Case n submission' block' s b
    languageOf = \case
      Runs l -> l
      Fails l -> l
      Native _ -> error "no language"
    spend l = with l id id
    with l change more =
      signed [alice] . scripting pp (more given {provided = [scriptOf l], redeemed = [spending 0], data' = [datum], used = [languageOf l]}) . change $
        paying network [lockOf l] (Coin 9_000_000) (Coin 1_000_000) & collateralInputsTxBodyL .~ Set.singleton (funds 1)
    guarding l script change =
      signed [alice] . scripting pp given {provided = [scriptOf script], redeemed = [DijkstraGuarding (AsIx 0)], used = [l]} . change $
        paying network [funds 0] (Coin 9_000_000) (Coin 1_000_000)
          & collateralInputsTxBodyL .~ Set.singleton (funds 1)
          & guardsTxBodyL .~ OSet.singleton (hashed script)
    subs txs = subTransactionsTxBodyL .~ OMap.fromFoldable txs
    subPaying keys input to g =
      signedSub keys . scripting pp g $
        mkBasicTxBody & inputsTxBodyL .~ Set.singleton input & outputsTxBodyL .~ SSeq.singleton to
    subbed l =
      signed [alice] . mkBasicTx $
        paying network [funds 0] (Coin 9_000_000) (Coin 1_000_000)
          & collateralInputsTxBodyL .~ Set.singleton (funds 1)
          & subs [subPaying [] (lockOf l) (out 10_000_000) given {provided = [scriptOf l], redeemed = [spending 0], data' = [datum], used = [languageOf l]}]
    intervals i = AccountBalanceIntervals (Map.singleton (account network alice) i)
    withdrawing amount body =
      body
        & withdrawalsTxBodyL .~ Withdrawals (Map.singleton (account network alice) (Coin amount))
        & outputsTxBodyL .~ SSeq.singleton (out (9_000_000 + amount))
    minting =
      let assets = MultiAsset (Map.singleton (PolicyID (hashScript (scriptOf v4))) (Map.singleton asset 5))
       in signed [alice] . scripting pp given {provided = [scriptOf v4], redeemed = [DijkstraMinting (AsIx 0)], used = [PlutusV4]} $
            paying network [funds 0] (Coin 0) (Coin 1_000_000)
              & outputsTxBodyL .~ SSeq.singleton (mkBasicTxOut (keyAddress network bob) (MaryValue (Coin 9_000_000) assets))
              & mintTxBodyL .~ assets
              & collateralInputsTxBodyL .~ Set.singleton (funds 1)

-- | What a transaction says of the balance of accounts. `alice` has five ada.
balances :: Network -> [Case]
balances network =
  [ both "balance-exact" (rich network 10 0 (now alice (AccountBalanceExact (Coin 5_000_000)))) Accepts
  , both "balance-exact-wrong" (rich network 10 0 (now alice (AccountBalanceExact (Coin 4_999_999)))) (Refuses "BalancesOutsideAccountBalanceIntervals")
  , both "balance-at-least" (rich network 10 0 (now alice (AccountBalanceLowerBound (Inclusive (Coin 5_000_000))))) Accepts
  , both "balance-at-least-more" (rich network 10 0 (now alice (AccountBalanceLowerBound (Inclusive (Coin 5_000_001))))) (Refuses "BalancesOutsideAccountBalanceIntervals")
  , both "balance-below" (rich network 10 0 (now alice (AccountBalanceUpperBound (Exclusive (Coin 5_000_001))))) Accepts
  , both "balance-below-itself" (rich network 10 0 (now alice (AccountBalanceUpperBound (Exclusive (Coin 5_000_000))))) (Refuses "BalancesOutsideAccountBalanceIntervals")
  , both "balance-between" (rich network 10 0 (now alice (AccountBalanceBothBounds (Inclusive (Coin 5_000_000)) (Exclusive (Coin 5_000_001))))) Accepts
  , both "balance-of-no-account" (rich network 10 0 (now bob (AccountBalanceExact (Coin 0)))) (Refuses "MissingAccountsInAccountBalanceIntervals")
  , both "balance-wrong-network" (rich network 10 0 (accountBalanceIntervalsTxBodyL .~ on other alice (AccountBalanceExact (Coin 5_000_000)))) (Refuses "WrongNetworkInAccountBalanceIntervals")
  , both "starting-balance" (rich network 10 0 (start network alice 5_000_000)) Accepts
  , both "starting-balance-wrong" (rich network 10 0 (start network alice 5_000_007)) (Refuses "BalancesOutsideStartingAccountBalanceIntervals")
  , both "starting-balance-of-no-account" (rich network 10 0 (start network bob 0)) (Refuses "MissingAccountsInStartingAccountBalanceIntervals")
  , both "starting-balance-wrong-network" (rich network 10 0 (start other alice 5_000_000)) (Refuses "WrongNetworkInStartingAccountBalanceIntervals")
  , both "balances-around-a-sub-deposit" (rich network 10 7 (start network alice 5_000_000 . now alice (AccountBalanceExact (Coin 5_000_007)) . subs (deposits 7))) Accepts
  , both "balance-before-a-sub-deposit" (rich network 10 7 (now alice (AccountBalanceExact (Coin 5_000_000)) . subs (deposits 7))) (Refuses "BalancesOutsideAccountBalanceIntervals")
  , both "sub-balance" (rich network 10 0 (subs (now alice (AccountBalanceExact (Coin 5_000_000))))) Accepts
  , both "sub-balance-wrong" (rich network 10 0 (subs (now alice (AccountBalanceExact (Coin 1))))) (Refuses "BalancesOutsideAccountBalanceIntervals")
  ]
  where
    other = if network == Testnet then Mainnet else Testnet
    on at k i = AccountBalanceIntervals (Map.singleton (account at k) i)
    now :: Key -> AccountBalanceInterval E -> TxBody l E -> TxBody l E
    now k i = accountBalanceIntervalsTxBodyL .~ on network k i
    start at k amount = startingAccountBalanceIntervalsTxBodyL .~ on at k (AccountBalanceExact (Coin amount))
    deposits amount = directDepositsTxBodyL .~ DirectDeposits (Map.singleton (account network alice) (Coin amount))
    subs :: (TxBody SubTx E -> TxBody SubTx E) -> TxBody TopTx E -> TxBody TopTx E
    subs change =
      subTransactionsTxBodyL
        .~ OMap.singleton
          ( signedSub [alice] . mkBasicTx . change $
              mkBasicTxBody
                & inputsTxBodyL .~ Set.singleton (funds 1)
                & outputsTxBodyL .~ SSeq.singleton (mkBasicTxOut (keyAddress network bob) (inject (Coin 10_000_000)))
          )

-- | The limit of a transaction's reference scripts: outputs with one script of half the limit, one a byte longer.
-- These have a state of their own, as every state after holds the scripts.
sizeOutputs :: PParams E -> Network -> [(TxIn, TxOut E)]
sizeOutputs pp network =
  [(funds n, holding network (plutusOf PlutusV3 (BS.replicate size 0))) | (n, size) <- [(60, half), (61, half + 1)]]
  where
    half = fromIntegral (pp ^. ppMaxRefScriptSizePerTxG) `div` (2 :: Int)

sizes :: Network -> [Case]
sizes network =
  [ both "reference-scripts-at-the-limit" (referring [60] [60]) Accepts
  , both "reference-scripts-over-the-limit" (referring [60] [61]) (Refuses "TxRefScriptsSizeTooBig")
  ]
  where
    -- the sub-transaction refers to the second, so that the batch is counted whole
    referring top below =
      signed [alice] . mkBasicTx $
        paying network [funds 10] (Coin (million - 20_000_000)) (Coin 20_000_000)
          & referenceInputsTxBodyL .~ Set.fromList (map funds top)
          & subTransactionsTxBodyL
            .~ OMap.singleton
              ( signedSub [alice] . mkBasicTx $
                  mkBasicTxBody
                    & inputsTxBodyL .~ Set.singleton (funds 1)
                    & referenceInputsTxBodyL .~ Set.fromList (map funds below)
                    & outputsTxBodyL .~ SSeq.singleton (mkBasicTxOut (keyAddress network bob) (inject (Coin 10_000_000)))
              )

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
    [named, shelley, alonzo, conway, dijkstra] -> do
      build <- case named of
        "leios" -> pure Leios
        "12.0" -> pure Release12
        _ -> die "the build is leios or 12.0"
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
      let ticked outputs = applyTickNoEvents globals (genesis & utxoL .~ outputs) slot
          UTxO common = utxo network
          pp = ticked (utxo network) ^. nesEsL . curPParamsEpochStateL
      prepared <-
        foldM
          (\before tx -> either (die . ("a preparation is refused: " <>) . show) pure (applied globals slot before tx))
          (ticked (utxo network))
          (preparations network)
      recorded globals slot prepared (cases build pp network)
      recorded globals slot (ticked (UTxO (common <> Map.fromList (sizeOutputs pp network)))) (sizes network)
    _ -> die "arguments: leios or 12.0, and the Shelley, Alonzo, Conway and Dijkstra genesis files"
  where
    readGenesis :: FromJSON g => FilePath -> IO g
    readGenesis f = either (die . ((f <> ": ") <>)) pure =<< eitherDecodeFileStrict f

-- | A line with the state, and one for each case.
recorded :: Globals -> SlotNo -> NewEpochState E -> [Case] -> IO ()
recorded globals slot nes list = do
  case [e | (_, Left e) <- results] of
    [] -> pure ()
    wrong -> die (unlines wrong)
  LBS8.putStrLn (encode (object ["slot" .= unSlotNo slot, "state" .= hex (Plain.serialize' nes)]))
  sequence_
    [ LBS8.putStrLn . encode $
        object
          ["name" .= name c, "submission" .= hex (submission c), "submitted" .= s, "block" .= hex (block c), "inBlock" .= b]
    | (c, Right (s, b)) <- results
    ]
  where
    one c =
      (,)
        <$> entry "submitted" whenSubmitted (submitted globals slot nes (submission c)) c
        <*> entry "in a block" whenInBlock (inBlock globals slot nes (block c)) c
    entry side expected found c = first (\e -> show (name c) <> " " <> side <> ": " <> e) (checked (expected c) found)
    results = [(c, one c) | c <- list]
