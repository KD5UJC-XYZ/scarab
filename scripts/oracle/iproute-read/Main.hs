-- SPDX-License-Identifier: Apache-2.0
-- What the reference's `readMaybe` makes of a relay's address (README.md).
module Main (main) where

import qualified Data.ByteString as BS
import qualified Data.ByteString.Char8 as BSC
import Data.Char (digitToInt, isHexDigit)
import Data.IP (IP (..), fromIPv4, fromIPv6b)
import Text.Printf (printf)
import Text.Read (readMaybe)

-- One input a line, as the hex of its bytes; one line out for each: the input's hex, a tab, and
-- `v4 <hex>` or `v6 <hex>` of the address's bytes, or `-` when `readMaybe` reads none.
main :: IO ()
main = interact (unlines . map answer . lines)

answer :: String -> String
answer line = line ++ "\t" ++ maybe "-" render (readMaybe (BSC.unpack (unhex line)))

render :: IP -> String
render (IPv4 ip) = "v4 " ++ concatMap (printf "%02x") (fromIPv4 ip)
render (IPv6 ip) = "v6 " ++ concatMap (printf "%02x") (fromIPv6b ip)

unhex :: String -> BS.ByteString
unhex = BS.pack . go
  where
    go (a : b : rest) | isHexDigit a && isHexDigit b = fromIntegral (digitToInt a * 16 + digitToInt b) : go rest
    go _ = []

