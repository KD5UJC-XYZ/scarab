-- SPDX-License-Identifier: Apache-2.0
{-# LANGUAGE BangPatterns #-}
{-# LANGUAGE DataKinds #-}
{-# LANGUAGE OverloadedStrings #-}
{-# LANGUAGE ScopedTypeVariables #-}
{-# LANGUAGE TypeApplications #-}

-- The reference side of the endorser-block closure benchmark (#1380), for rc-2026w49: the ledger
-- calls of the voter's check (`validateEraEndorserBlock`, ouroboros-consensus d6856cd1
-- `ouroboros-consensus-cardano/src/shelley/Ouroboros/Consensus/Shelley/Leios.hs:200-271`) on the
-- input `ClosureBench --export` writes, timed per run.
--
-- Inside the timed span, as `validateEraEndorserBlock` does inside the voter's timer
-- (`Ouroboros/Consensus/Leios/Voting.hs:423-447`): the references and every transaction are decoded
-- (`decodeEndorserBlock`, `Leios.hs:117-129`), the re-builder is made on the state
-- (`mkInitEbReBuilderState`, cardano-ledger 7e72138b
-- `eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Block/Endorser/ReBuilder.hs:204-252`), each
-- transaction is taken in order (`snocTxEbReBuilder`, `:272-412`): at a position the cache holds, as
-- the token `unsafeMakeValidatedTx` makes on the state it meets (`supply`, `Leios.hs:264-268`),
-- otherwise in full; then `finalizeEbReBuilder` (`:254-270`). The final UTxO is forced.
--
-- Outside it, as the voter's state comes to it: the state is ticked to the slot
-- (`applyTickNoEvents`), the endorser block's announcement is set at that slot, as its announcing
-- block leaves it, and the UTxO holds only the outputs the closure spends from before it, as
-- `readTables` of the block's keys gives consensus (`Leios.hs:205-207`). The tables' read itself
-- and the cache's bookkeeping are not timed.
--
-- Arguments: <shelley-genesis.json> <export dir> <runs>. The export dir holds `nes.cbor`,
-- `utxo.cbor`, `closure.cbor` (an array of the transactions' bytes), `references.cbor`,
-- `cached.json` and `slot.txt`. Each run prints one JSON line.
module Main (main) where

import Cardano.Crypto.Hash (castHash)
import Cardano.Ledger.BaseTypes (Globals, StrictMaybe (..), natVersion)
import qualified Cardano.Ledger.Binary as Binary
import Cardano.Ledger.Block (EbReferencesAnnouncement (..))
import Cardano.Ledger.Core (Tx, TxLevel (..), TxOut)
import Cardano.Ledger.Dijkstra (DijkstraEra)
import Cardano.Ledger.Dijkstra.Block.Endorser (EbReferences)
import Cardano.Ledger.Dijkstra.Block.Endorser.ReBuilder
  ( EbReBuilderResult (..)
  , EraEndorserBlockReBuilder (..)
  )
import Cardano.Ledger.Hashes (extractHash, hashAnnotated, unsafeMakeSafeHash)
import Cardano.Ledger.Shelley.API.Mempool (mkMempoolEnv, mkMempoolState, unsafeMakeValidatedTx)
import Cardano.Ledger.Shelley.API.Validation (applyTickNoEvents)
import Cardano.Ledger.Shelley.Genesis (ShelleyGenesis (..), fromNominalDiffTimeMicro, mkShelleyGlobals)
import Cardano.Ledger.Shelley.LedgerState
  ( LedgerState (..)
  , NewEpochState
  , UTxOState (..)
  , esLStateL
  , lsLastEbAnnouncementL
  , nesEsL
  )
import Cardano.Ledger.State (EbAnnouncement (..), UTxO (..), utxoL)
import Cardano.Ledger.TxIn (TxIn)
import Cardano.Slotting.EpochInfo (fixedEpochInfo)
import Cardano.Slotting.Slot (SlotNo (..))
import Cardano.Slotting.Time (mkSlotLength)
import Control.DeepSeq (force)
import Control.Exception (evaluate)
import Data.Aeson (eitherDecodeFileStrict, encode, object, (.=))
import qualified Data.ByteString.Lazy as LBS
import qualified Data.ByteString.Lazy.Char8 as LBS8
import qualified Data.IntSet as IntSet
import qualified Data.Map.Strict as Map
import GHC.Clock (getMonotonicTimeNSec)
import Lens.Micro ((&), (.~), (^.), over)
import System.Environment (getArgs)
import System.Exit (die)

type Era = DijkstraEra

main :: IO ()
main = do
  args <- getArgs
  case args of
    [genesisFile, dir, runsText] -> run genesisFile dir (read runsText)
    _ -> die "usage: scarab-leios-closure-bench <shelley-genesis.json> <export dir> <runs>"

decoded :: String -> Either Binary.DecoderError a -> IO a
decoded what = either (die . ((what <> ": ") <>) . show) pure

run :: FilePath -> FilePath -> Int -> IO ()
run genesisFile dir runs = do
  genesis <- either die pure =<< eitherDecodeFileStrict @ShelleyGenesis genesisFile
  let globals =
        mkShelleyGlobals
          genesis
          (fixedEpochInfo (sgEpochLength genesis) (mkSlotLength (fromNominalDiffTimeMicro (sgSlotLength genesis))))
  nes <- decoded "nes" . Binary.decodeFull (natVersion @12) =<< LBS.readFile (dir <> "/nes.cbor")
  spent <- decoded "utxo" . Binary.decodeFull (natVersion @12) =<< LBS.readFile (dir <> "/utxo.cbor")
  closureBytes <- LBS.readFile (dir <> "/closure.cbor")
  referencesBytes <- LBS.readFile (dir <> "/references.cbor")
  cached <- either die (pure . IntSet.fromList) =<< eitherDecodeFileStrict @[Int] (dir <> "/cached.json")
  slot <- SlotNo . read <$> readFile (dir <> "/slot.txt")
  -- the announcement the announcing block leaves: of these references, at the slot
  refs <- decoded "references" (decodeReferences referencesBytes)
  let ticked = applyTickNoEvents globals (withSpent spent nes) slot
      refsHash = hashAnnotated refs
      announcement =
        EbAnnouncement
          { ebAnnouncement = EbReferencesAnnouncement refsHash (fromIntegral (LBS.length referencesBytes))
          , ebAnnouncementSlotNo = slot
          , ebAnnouncedInBlockHeader = unsafeMakeSafeHash (castHash (extractHash refsHash))
          , ebIsApplied = False
          }
      announced = ticked & nesEsL . esLStateL . lsLastEbAnnouncementL .~ SJust announcement
  _ <- evaluate (force (announced, closureBytes, referencesBytes, cached))
  mapM_ (\r -> timed globals slot cached announced referencesBytes closureBytes r >>= LBS8.putStrLn) [1 .. runs]

withSpent :: Map.Map TxIn (TxOut Era) -> NewEpochState Era -> NewEpochState Era
withSpent spent = over (nesEsL . esLStateL) (\ls -> ls {lsUTxOState = (lsUTxOState ls) {utxosUtxo = UTxO spent}})

decodeReferences :: LBS.ByteString -> Either Binary.DecoderError (EbReferences Era)
decodeReferences = Binary.decodeFullAnnotator (natVersion @12) "EndorserBlock" Binary.decCBOR

decodeClosure :: LBS.ByteString -> Either Binary.DecoderError [Tx TopTx Era]
decodeClosure = Binary.decodeFullAnnotator (natVersion @12) "closure" (sequence <$> Binary.decodeList Binary.decCBOR)

-- | How a run ends.
data Outcome = Valid Int Int | Refused String

timed :: Globals -> SlotNo -> IntSet.IntSet -> NewEpochState Era -> LBS.ByteString -> LBS.ByteString -> Int -> IO LBS.ByteString
timed globals slot cached nes referencesBytes closureBytes r = do
  start <- getMonotonicTimeNSec
  outcome <- case (,) <$> decodeReferences referencesBytes <*> decodeClosure closureBytes of
    Left err -> pure (Refused ("undecodable: " <> show err))
    Right (refs, txs) -> case mkInitEbReBuilderState nes refs of
      Left err -> pure (Refused ("init: " <> show err))
      Right reBuilder0 -> do
        let supply reBuilder i tx
              | i `IntSet.member` cached =
                  let st = getEbReBuilderStateNewEpochState reBuilder
                   in Left (unsafeMakeValidatedTx globals (mkMempoolEnv st slot) (mkMempoolState st) tx)
              | otherwise = Right tx
            go !reBuilder !reapplied !applied [] = case finalizeEbReBuilder reBuilder of
              Left err -> Left ("finalize: " <> show err)
              Right (_, st) -> Right (st, reapplied, applied)
            go !reBuilder !reapplied !applied ((i, tx) : rest) =
              case snocTxEbReBuilder globals reBuilder (supply reBuilder i tx) of
                EbReBuilderSuccess reBuilder' _
                  | i `IntSet.member` cached -> go reBuilder' (reapplied + 1) applied rest
                  | otherwise -> go reBuilder' reapplied (applied + 1) rest
                EbReBuilderError err _ -> Left ("at " <> show i <> ": " <> take 2000 (show err))
                EbReBuilderTxError ix err -> Left ("tx " <> show ix <> ": " <> take 2000 (show err))
        case go reBuilder0 (0 :: Int) (0 :: Int) (zip [0 ..] txs) of
          Right (st, reapplied, applied) -> do
            _ <- evaluate (force (st ^. utxoL))
            pure (Valid reapplied applied)
          Left e -> pure (Refused e)
  end <- getMonotonicTimeNSec
  let seconds = fromIntegral (end - start) / 1e9 :: Double
  pure . encode $ case outcome of
    Valid reapplied applied ->
      let n = reapplied + applied
       in object
            [ "closureBenchReference" .= ("run" :: String)
            , "run" .= r
            , "verdict" .= ("valid" :: String)
            , "transactions" .= n
            , "reapplied" .= reapplied
            , "applied" .= applied
            , "seconds" .= seconds
            , "msPerTx" .= (1000 * seconds / fromIntegral n)
            ]
    Refused e ->
      object
        [ "closureBenchReference" .= ("run" :: String)
        , "run" .= r
        , "verdict" .= ("refused: " <> e)
        , "seconds" .= seconds
        ]
