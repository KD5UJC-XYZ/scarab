-- SPDX-License-Identifier: Apache-2.0
{-# LANGUAGE DataKinds #-}
{-# LANGUAGE OverloadedStrings #-}
{-# LANGUAGE PackageImports #-}
{-# LANGUAGE FlexibleContexts #-}
{-# LANGUAGE TypeFamilies #-}
{-# LANGUAGE NoMonoLocalBinds #-}
{-# LANGUAGE TypeApplications #-}
module Main (main) where

import Cardano.Ledger.Alonzo (AlonzoEra)
import Cardano.Ledger.Alonzo.Core (AlonzoEraTx (..), collateralInputsTxBodyL)
import Cardano.Ledger.Alonzo.PParams (ppMaxValSizeL)
import Cardano.Ledger.Alonzo.Tx (IsPhase2Valid (..), Tx (MkAlonzoTx))
import Cardano.Ledger.Babbage.Tx (Tx (MkBabbageTx))
import Cardano.Ledger.Babbage (BabbageEra)
import Cardano.Ledger.BaseTypes (Globals (..), Network (Testnet), ProtVer (..), boundRational, mkActiveSlotCoeff, unsafeNonZero)
import qualified Cardano.Ledger.Binary as B
import Cardano.Ledger.Coin (Coin (..))
import Cardano.Ledger.Core
import Cardano.Ledger.Shelley.API.Mempool (ApplyTx (mkStAnnTx), applyTxWithFullValidation)
import Cardano.Ledger.Shelley.LedgerState (lsUTxOStateL, smartUTxOState, utxosUtxo)
import Cardano.Ledger.Shelley.Rules (LedgerEnv (..), UtxoEnv (..))
import Cardano.Ledger.State (UTxO (..), ChainAccountState (..))
import Cardano.Ledger.Val (inject)
import Cardano.Slotting.EpochInfo (fixedEpochInfo)
import Cardano.Slotting.Slot (EpochNo (..), EpochSize (..))
import Cardano.Slotting.Time (SystemStart (..), mkSlotLength)
import Control.Monad.Reader (runReader)
import Control.State.Transition.Extended (TRC (..), reapplySTS)
import Data.Aeson (encode, object, (.=))
import qualified "base16-bytestring" Data.ByteString.Base16 as Hex
import qualified Data.ByteString.Lazy.Char8 as LBS
import Data.Default (def)
import Data.Foldable (toList)
import qualified Data.Map.Strict as Map
import qualified Data.Set as Set
import Data.Time.Clock.POSIX (posixSecondsToUTCTime)
import Lens.Micro ((&), (.~), (^.))
import qualified Ouroboros.Consensus.Ledger.Tables.Diff as Diff
import System.Environment (getArgs)
import System.Exit (die)

globals :: Globals
globals = Globals (fixedEpochInfo (EpochSize 1000) (mkSlotLength 1)) 100 100 100
  (unsafeNonZero 5) 62 5 45000000000000000
  (mkActiveSlotCoeff (maybe (error "invalid active slot coefficient") id (boundRational 0.5)))
  Testnet (SystemStart (posixSecondsToUTCTime 0))

main :: IO ()
main = do
  args <- getArgs
  path <- case args of
    [input] -> pure input
    _ -> die "usage: prepared-table-diffs TRANSACTIONS.hex"
  pair <- lines <$> readFile path
  (parentHex, childHex) <- case pair of
    [p, c] -> pure (p, c)
    _ -> die "expected two signed transactions"
  let bytes = either error LBS.fromStrict . Hex.decode . LBS.toStrict . LBS.pack
      parent eraVersion = B.decodeFullAnnotator eraVersion "parent" B.decCBOR (bytes parentHex)
  a <- fmap MkAlonzoTx $ either (die . show) pure (parent (B.natVersion @6))
  b <- fmap MkBabbageTx $ either (die . show) pure (parent (B.natVersion @8))
  child <- fmap MkBabbageTx $ either (die . show) pure (B.decodeFullAnnotator (B.natVersion @8) "child" B.decCBOR (bytes childHex))
  paymentA <- either (die . show) pure (B.decodeFullAnnotator (B.natVersion @6) "payment" B.decCBOR (bytes childHex))
  paymentB <- either (die . show) pure (B.decodeFullAnnotator (B.natVersion @8) "payment" B.decCBOR (bytes childHex))
  funding <- case toList (a ^. bodyTxL . outputsTxBodyL) of
    first : _ -> pure (first ^. addrTxOutL)
    [] -> die "the parent has no funding address"
  -- These two externally supplied evaluation outcomes deliberately distinguish table provenance.
  -- Native UTXO reapplication consumes the recorded outcome and executes the era's state update.
  let ppA = emptyPParams @AlonzoEra
      ppB = emptyPParams @BabbageEra
      bodyA = a ^. bodyTxL
      sourceInputs = bodyA ^. inputsTxBodyL <> bodyA ^. collateralInputsTxBodyL
      preA = UTxO (Map.fromSet (const (mkBasicTxOut funding (inject (Coin 10000000)))) sourceInputs)
      preB = UTxO (Map.fromSet (const (mkBasicTxOut funding (inject (Coin 10000000)))) sourceInputs)
      admitted = a & isPhase2ValidTxL .~ Phase2Invalid
      src = smartUTxOState ppA preA (Coin 0) (Coin 0) def (Coin 0)
      tar = smartUTxOState ppB preB (Coin 0) (Coin 0) def (Coin 0)
      ann pp utxo tx = mkStAnnTx (epochInfo globals) (systemStart globals) pp utxo mempty tx
      source = runReader (reapplySTS @(EraRule "UTXO" AlonzoEra) (TRC (UtxoEnv 1001 ppA def, src, ann ppA preA admitted))) globals
      target = runReader (reapplySTS @(EraRule "UTXO" BabbageEra) (TRC (UtxoEnv 1002 ppB def, tar, ann ppB preB b))) globals
      -- Restrict values to table membership for a comparison across era-indexed output types.
      rows = Map.map (const ()) . unUTxO
      first = Diff.diff (rows preA) (rows (utxosUtxo source))
      rematch = Diff.diff (rows preB) (rows (utxosUtxo target))
      next = (child :: Tx TopTx BabbageEra) ^. bodyTxL . inputsTxBodyL
      eligible d = next `Set.isSubsetOf` Map.keysSet (Diff.applyDiffForKeys (Map.restrictKeys (rows preB) next) next d)
  -- The ordinary key payment has no scripts. Perform full ledger admission on both sides
  -- and compare the actual inserted rows, without invoking the partial hard-fork projection.
  let paymentParams p v = p & ppProtocolVersionL .~ ProtVer v 0
                            & ppMaxTxSizeL .~ 16384 & ppMaxValSizeL .~ 5000
      payA = paymentParams ppA (B.natVersion @6)
      payB = paymentParams ppB (B.natVersion @8)
      env p = LedgerEnv 1002 (Just (EpochNo 1)) minBound p (ChainAccountState (Coin 0) (Coin 0))
      state p u = def & lsUTxOStateL .~ smartUTxOState p u (Coin 0) (Coin 0) def (Coin 0)
      changed p u t = fmap (unUTxO . utxosUtxo . (^. lsUTxOStateL) . fst) $
        applyTxWithFullValidation globals (env p) (state p u) t
  paymentBabbage <- either (die . show) pure (changed payB preB paymentB)
  paymentAlonzo <- either (die . show) pure (changed payA preA paymentA)
  let insB = Map.difference paymentBabbage (unUTxO preB)
      insA = Map.difference paymentAlonzo (unUTxO preA)
      outputBytes v = Map.map (B.serialize' v)
  LBS.putStrLn $ encode $ object
    [ "paymentInsertedRows" .= Map.size insB
    , "paymentOutputs" .= map (LBS.unpack . LBS.fromStrict . Hex.encode) (Map.elems (outputBytes (B.natVersion @6) insA))
    , "paymentRowBytesEqual" .= (outputBytes (B.natVersion @6) insA == outputBytes (B.natVersion @8) insB)
    , "admissionDeletes" .= Diff.numDeletes first, "admissionInserts" .= Diff.numInserts first
    , "rematchDeletes" .= Diff.numDeletes rematch, "rematchInserts" .= Diff.numInserts rematch
    , "childWithAdmission" .= eligible (mempty <> first), "childWithRematch" .= eligible (mempty <> rematch)
    , "childWithRejectedChunk" .= eligible mempty
    ]
