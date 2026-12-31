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
import Cardano.Ledger.BaseTypes (Globals (..), Network, ShelleyBase, mkTxIxPartial)
import Cardano.Ledger.Binary (DecCBOR (..), EncCBOR, decodeFullAnnotator, serialize')
import qualified Cardano.Ledger.Binary.Plain as Plain
import Cardano.Ledger.Coin (Coin (..))
import Cardano.Ledger.Conway.Genesis (ConwayGenesis)
import qualified Cardano.Ledger.Conway.Rules as Conway
import Cardano.Ledger.Core hiding (Value)
import Cardano.Ledger.Credential (Credential (..), StakeReference (..))
import Cardano.Ledger.Dijkstra (DijkstraEra)
import Cardano.Ledger.Dijkstra.Genesis (DijkstraGenesis)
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
import Data.Foldable (toList)
import qualified Data.Map.Strict as Map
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
signed keys tx = tx & witsTxL . addrTxWitsL .~ Set.fromList (map witness keys)
  where
    digest = extractHash (hashAnnotated (tx ^. bodyTxL))
    witness k = WitVKey (asWitness (vkey k)) (signedDSIGN () digest (genKeyDSIGN (mkSeedFromBytes (BS.replicate 32 (secret k)))))

globalsOf :: ShelleyGenesis -> Globals
globalsOf sg =
  mkShelleyGlobals sg (fixedEpochInfo (sgEpochLength sg) (mkSlotLength (fromNominalDiffTimeMicro (sgSlotLength sg))))

-- | A payment of `alice`'s first output to `bob`, the rest of it the fee's.
payment :: Network -> Coin -> Coin -> Tx TopTx E
payment network value fee =
  signed [alice] . mkBasicTx $
    mkBasicTxBody
      & inputsTxBodyL .~ Set.singleton (funds 0)
      & outputsTxBodyL .~ SSeq.singleton (mkBasicTxOut (keyAddress network bob) (inject value))
      & feeTxBodyL .~ fee

answer :: (EncCBOR f, Show f) => NewEpochState E -> Either [f] (LedgerState E) -> Value
answer nes = \case
  Right ls -> object ["accepted" .= hex (Plain.serialize' (nes & nesEsL . esLStateL .~ ls))]
  Left fs -> object ["refused" .= map (hex . enc) fs, "shown" .= map show fs]

submitted :: Globals -> SlotNo -> NewEpochState E -> BS.ByteString -> Value
submitted globals slot nes raw =
  case decodeFullAnnotator (eraProtVerLow @E) "MempoolTx" decCBOR (LBS.fromStrict raw) of
    Left e -> object ["malformed" .= show e]
    Right (tx :: MempoolTx E) ->
      case applyTxWithFullValidation globals (mkMempoolEnv nes slot) (mkMempoolState nes) tx of
        Right (st, _) -> object ["accepted" .= hex (Plain.serialize' (nes & nesEsL . esLStateL .~ st))]
        Left (e :: ApplyTxError E) -> object ["refused" .= hex (enc e), "shown" .= show e]

inBlock :: Globals -> SlotNo -> NewEpochState E -> BS.ByteString -> Value
inBlock globals slot nes raw =
  case decodeFullAnnotator (eraProtVerLow @E) "DijkstraTx" decodeDijkstraTopTxInBlock (LBS.fromStrict raw) of
    Left e -> object ["malformed" .= show e]
    Right tx ->
      answer nes . either (Left . map bare . toList) Right $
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
    [s, a, c, d] -> do
      sg <- readGenesis s
      ag :: AlonzoGenesis <- readGenesis a
      cg :: ConwayGenesis <- readGenesis c
      dg :: DijkstraGenesis <- readGenesis d
      let tc =
            mkTransitionConfig @E dg . mkTransitionConfig cg . mkTransitionConfig NoGenesis . mkTransitionConfig ag
              . mkTransitionConfig NoGenesis . mkTransitionConfig NoGenesis $ mkShelleyTransitionConfig sg
          globals = globalsOf sg
          network = sgNetworkId sg
          slot = SlotNo 10
      genesis <- injectIntoTestState (ioHasFS (MountPoint "/nonexistent")) tc (createInitialState tc)
      let start = genesis & utxoL .~ UTxO (Map.singleton (funds 0) (mkBasicTxOut (keyAddress network alice) (inject (Coin 10_000_000))))
          nes = applyTickNoEvents globals start slot
          tx = payment network (Coin 9_000_000) (Coin 1_000_000)
          body = enc (tx ^. bodyTxL)
          wits = enc (tx ^. witsTxL)
          submission = BS.concat [BS.singleton 0x83, body, wits, BS.singleton 0xf6]
          block = BS.concat [BS.singleton 0x84, body, wits, BS.pack [0xf6, 0xf5]]
      LBS8.putStrLn . encode $
        object
          [ "slot" .= unSlotNo slot
          , "state" .= hex (Plain.serialize' nes)
          , "submission" .= hex submission
          , "submitted" .= submitted globals slot nes submission
          , "block" .= hex block
          , "inBlock" .= inBlock globals slot nes block
          ]
    _ -> die "arguments: the Shelley, Alonzo, Conway and Dijkstra genesis files"
  where
    readGenesis :: FromJSON g => FilePath -> IO g
    readGenesis f = either (die . ((f <> ": ") <>)) pure =<< eitherDecodeFileStrict f
