-- SPDX-License-Identifier: Apache-2.0
{-# LANGUAGE DataKinds #-}
{-# LANGUAGE LambdaCase #-}
{-# LANGUAGE NumericUnderscores #-}
{-# LANGUAGE OverloadedStrings #-}
{-# LANGUAGE PackageImports #-}
{-# LANGUAGE PartialTypeSignatures #-}
{-# LANGUAGE ScopedTypeVariables #-}
{-# LANGUAGE TypeApplications #-}
{-# OPTIONS_GHC -Wno-partial-type-signatures #-}

-- What the unchanged ledger answers on Dijkstra transactions, each in the form of a submission and in that of a block.
--
-- The state is the one the reference makes of a chain that is in Dijkstra from its genesis (`createInitialState`,
-- then `injectIntoTestState`), with outputs of the keys below, ticked to the slot by TICK. A submission is decoded as a
-- `MempoolTx` and goes to `applyTxWithFullValidation` with the environment and the state the ledger makes of the
-- `NewEpochState` (`mkMempoolEnv`, `mkMempoolState`). A block's transaction goes through LEDGERS alone: what LEDGERS
-- adds to LEDGER, the block's limits, must not be what refuses a case.
module Main (main) where

import Cardano.Crypto.DSIGN (deriveVerKeyDSIGN, genKeyDSIGN, signedDSIGN)
import Cardano.Crypto.Seed (mkSeedFromBytes)
import Cardano.Ledger.Alonzo.Genesis (AlonzoGenesis)
import Cardano.Ledger.BaseTypes (Globals (..), Network, ShelleyBase, StrictMaybe (..), mkTxIxPartial)
import Cardano.Ledger.Allegra.Scripts (ValidityInterval (..))
import Cardano.Ledger.Api.Tx.Body (currentTreasuryValueTxBodyL, vldtTxBodyL)
import Cardano.Ledger.Binary (DecCBOR (..), EncCBOR, decodeFullAnnotator, serialize')
import qualified Cardano.Ledger.Binary.Plain as Plain
import Cardano.Ledger.Coin (Coin (..))
import Cardano.Ledger.Conway.Genesis (ConwayGenesis)
import qualified Cardano.Ledger.Conway.Rules as Conway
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
import qualified Data.Map.Strict as Map
import qualified Data.OMap.Strict as OMap
import qualified Data.Sequence as Seq
import qualified Data.Sequence.Strict as SSeq
import qualified Data.Set as Set
import Data.Text (Text)
import qualified Data.Text.Encoding as Text
import Data.Word (Word8)
import Lens.Micro ((&), (.~), (^.))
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

-- | The outputs every case starts from: ten of ten ada, `alice`'s.
utxo :: Network -> UTxO E
utxo network =
  UTxO (Map.fromList [(funds n, mkBasicTxOut (keyAddress network alice) (inject (Coin 10_000_000))) | n <- [0 .. 9]])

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
      either ((\fs -> Refused (map enc fs) (show fs)) . map bare . toList) (Accepted . stateWith nes) $
        runReader
          ( applySTS @(Conway.LEDGERS E)
              ( TRC
                  ( Shelley.LedgersEnv slot (nesEL nes) (nes ^. nesEsL . curPParamsEpochStateL) (esChainAccountState (nesEs nes))
                  , nes ^. nesEsL . esLStateL
                  , Seq.singleton (MkDijkstraTx tx)
                  )
              ) ::
              ShelleyBase (Either _ (LedgerState E))
          )
          globals
  where
    bare = \case
      Conway.LedgerFailureInLedgers f -> f
      other -> error ("a limit of the block: " <> show other)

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
      let nes = applyTickNoEvents globals (genesis & utxoL .~ utxo network) slot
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
