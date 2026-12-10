-- SPDX-License-Identifier: Apache-2.0
{-# LANGUAGE DataKinds #-}
{-# LANGUAGE OverloadedStrings #-}
module Main (main) where

import Data.Aeson (encode, object, (.=))
import qualified Data.ByteString.Lazy.Char8 as LBS
import Data.SOP.BasicFunctors (K (..), unK)
import Data.SOP.Index (Index (..))
import Data.SOP.InPairs (Fn2 (..))
import qualified Data.SOP.Tails as Tails
import System.Environment (getArgs)
import System.Exit (die)

data Alonzo
data Babbage

type Eras = '[Alonzo, Babbage]

main :: IO ()
main = do
  args <- getArgs
  row <- case args of
    [encoding] -> pure encoding
    _ -> die "supply the common payment output encoding"
  let alonzo = IZ :: Index Eras Alonzo
      babbage = IS IZ :: Index Eras Babbage
      paths = Tails.mk2 (Fn2 (\(K bytes) -> K bytes))
      project :: Index Eras x -> Index Eras y -> String -> Maybe String
      project from to value = unK <$> Tails.extendWithTails from to paths (K value)
  LBS.putStrLn $ encode $ object
    [ "same" .= project babbage babbage row
    , "forward" .= project alonzo babbage row
    , "reverse" .= project babbage alonzo row
    ]
