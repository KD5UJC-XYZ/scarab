-- SPDX-License-Identifier: Apache-2.0
{-# LANGUAGE OverloadedStrings #-}
{-# OPTIONS_GHC -fno-full-laziness #-}
-- | The time the reference's evaluator takes for the programs `BuiltinTimeMain export` writes:
-- `deserialiseScript` and `evaluateScriptRestricting`, as the ledger evaluates a script. A pass runs
-- every program once; the passes given first are warm-up and not reported. The exit status is nonzero
-- when any program fails or spends other units than its request says, or there is none.
module Main (main) where

import Control.Exception (evaluate)
import Control.Monad (foldM, forM_, when)
import Control.Monad.Except (runExceptT)
import Control.Monad.Writer.Strict (runWriter)
import Data.Aeson (FromJSON (..), eitherDecode, encode, object, withObject, (.:), (.=))
import qualified Data.ByteString.Base16 as Hex
import qualified Data.ByteString.Char8 as BS
import qualified Data.ByteString.Lazy.Char8 as BL
import qualified Data.ByteString.Short as SBS
import Data.Int (Int64)
import Data.List (transpose)
import Data.Word (Word64)
import GHC.Clock (getMonotonicTimeNSec)
import qualified PlutusLedgerApi.Common as C
import qualified PlutusLedgerApi.V1 as V1
import qualified PlutusLedgerApi.V2 as V2
import qualified PlutusLedgerApi.V3 as V3
import System.Environment (getArgs)
import System.Exit (die, exitFailure)

data Request = Request
  { requestId :: String
  , requestLanguage :: Int
  , requestProtocol :: Int
  , requestScript :: String
  , requestCostModel :: [Int64]
  , requestCpu :: Integer
  , requestMemory :: Integer
  , requestSpentCpu :: Integer
  , requestSpentMemory :: Integer
  }

instance FromJSON Request where
  parseJSON = withObject "timing request" $ \o -> Request
    <$> o .: "id" <*> o .: "language" <*> o .: "protocol" <*> o .: "script" <*> o .: "costModel"
    <*> o .: "cpu" <*> o .: "memory" <*> o .: "spentCpu" <*> o .: "spentMemory"

data Prepared = Prepared Request C.PlutusLedgerLanguage C.EvaluationContext SBS.ShortByteString

budget :: Integer -> Integer -> C.ExBudget
budget cpu memory = C.ExBudget (C.ExCPU (fromInteger cpu)) (C.ExMemory (fromInteger memory))

prepare :: Request -> Either String Prepared
prepare request = do
  (language, make) <- case requestLanguage request of
    1 -> Right (C.PlutusV1, V1.mkEvaluationContext)
    2 -> Right (C.PlutusV2, V2.mkEvaluationContext)
    3 -> Right (C.PlutusV3, V3.mkEvaluationContext)
    other -> Left ("language " ++ show other)
  bytes <- Hex.decode (BS.pack (requestScript request))
  context <- either (Left . show) Right (fst (runWriter (runExceptT (make (requestCostModel request)))))
  pure (Prepared request language context (SBS.toShort bytes))

-- | One evaluation from the script's bytes; the unused pass number keeps the runs apart.
run :: Int -> Prepared -> Either String C.ExBudget
run _ (Prepared request language context bytes) = do
  let protocol = C.MajorProtocolVersion (requestProtocol request)
  script <- either (Left . show) Right (C.deserialiseScript language protocol bytes)
  either (Left . show) Right . snd $
    C.evaluateScriptRestricting language protocol C.Verbose context
      (budget (requestCpu request) (requestMemory request)) script []
{-# NOINLINE run #-}

timed :: Int -> Prepared -> IO (Either String Word64)
timed n prepared@(Prepared request _ _ _) = do
  began <- getMonotonicTimeNSec
  result <- evaluate (run n prepared)
  spent <- traverse evaluate result
  ended <- getMonotonicTimeNSec
  pure $ case spent of
    Left err -> Left (take 200 err)
    Right units
      | units == budget (requestSpentCpu request) (requestSpentMemory request) -> Right (ended - began)
      | otherwise -> Left ("spent " ++ show units)

main :: IO ()
main = do
  args <- getArgs
  (warmUp, passes) <- case map reads args of
    [[(w, "")], [(p, "")]] | w >= 0 && p > 0 -> pure (w, p :: Int)
    _ -> die "usage: timing <warm-up passes> <passes> < requests.jsonl"
  requests <- either die pure . traverse eitherDecode . BL.lines =<< BL.getContents
  let prepared = [(requestId r, prepare r) | r <- requests]
      one n = traverse (either (pure . Left) (timed n) . snd) prepared
  forM_ prepared $ \(_, p) -> evaluate (either length (\(Prepared _ _ _ b) -> SBS.length b) p)
  _ <- foldM (\n _ -> n + 1 <$ one n) (0 :: Int) (replicate warmUp ())
  runs <- traverse one (take passes [warmUp ..])
  let rows = [(name, sequence results) | ((name, _), results) <- zip prepared (transpose runs)]
  forM_ rows $ \(name, results) ->
    BL.putStrLn . encode . object $ ("name" .= name) : case results of
      Left err -> ["error" .= err]
      Right nanos -> ["nanos" .= nanos]
  -- no program timed, or one that failed or spent other units, is no comparison
  when (null rows || or [True | (_, Left _) <- rows]) exitFailure
