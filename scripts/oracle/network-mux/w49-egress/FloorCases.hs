-- SPDX-License-Identifier: Apache-2.0
-- | The byte floor of ouroboros-network b658ab88 (`Network.Mux.Egress.Floor`, unmodified) on
-- generated workloads: at each step some classes wait and the pick is granted its bytes. A row
-- gives the bank, the steps (the tiers waiting, the bytes) and, for each, the tier picked and the
-- floor's virtual time after its grant.
module Main (main) where

import Data.List (intercalate)
import Data.Map.Strict qualified as Map
import Data.Maybe (mapMaybe)
import Network.Mux.Egress.Floor

-- | A linear congruential generator, so that the cases need no package.
next :: Int -> Int
next s = (s * 1103515245 + 12345) `mod` 2147483648

draws :: Int -> [Int]
draws = map (`div` 65536) . drop 1 . iterate next

steps :: [Int] -> [([Int], Int)]
steps (w : idle : b : rest) = (waiting, 1 + b `mod` 131072) : steps rest
  where
    -- one step in three only one class waits, so that the others fall behind
    waiting | idle `mod` 3 == 0 = [1 + w `mod` 3]
            | otherwise         = [ t | (t, bit) <- [(1, 1), (2, 2), (3, 4)]
                                      , ((1 + w `mod` 7) `div` bit) `mod` 2 == 1 ]
steps _ = []

run :: FloorState -> [([Int], Int)] -> [String]
run _ [] = []
run st ((waiting, bytes) : rest) =
  case floorPick st heads of
    Nothing     -> error "a step without a class"
    Just (c, t) -> let st' = floorGranted c bytes st
                   in (show t ++ "@" ++ show (fsVirtual st')) : run st' rest
  where
    heads = Map.fromList (mapMaybe (\t -> (\c -> (c, t)) <$> floorClass (fromIntegral t)) waiting)

main :: IO ()
main = mapM_ (putStrLn . row) [ (seed, bank) | bank <- [0, 1, 65536, 262144], seed <- [1 .. 6] ]
  where
    row (seed, bank) =
      let work = take 40 (steps (draws (seed * 7919 + bank)))
          step (ts, b) = intercalate "+" (map show ts) ++ ":" ++ show b
      in intercalate "\t" [ show bank, intercalate "," (map step work)
                          , intercalate "," (run (newFloorState bank) work) ]
