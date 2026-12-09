-- SPDX-License-Identifier: Apache-2.0
{-# LANGUAGE DataKinds #-}
{-# LANGUAGE OverloadedStrings #-}
{-# LANGUAGE PackageImports #-}
{-# LANGUAGE TypeApplications #-}
module Main (main) where

import Cardano.Crypto.Hash (hashToTextAsHex)
import Cardano.Ledger.BaseTypes (ProtVer (..), natVersion)
import Cardano.Ledger.Binary (decCBOR, decodeFullAnnotator)
import Cardano.Ledger.Chain (ChainChecksPParams (..))
import Cardano.Protocol.Crypto (StandardCrypto)
import qualified Cardano.Protocol.Leios.BlockHeader as H
import Control.Monad.Except (runExcept)
import Data.Aeson (Value, eitherDecode, encode, object, (.=))
import qualified "base16-bytestring" Data.ByteString.Base16 as Hex
import qualified Data.ByteString.Lazy.Char8 as LBS
import Data.Text (Text)
import Data.Text.Encoding (encodeUtf8)
import Data.Word (Word16, Word32)
import Ouroboros.Consensus.Shelley.Protocol.EnvelopeChecks
import System.Exit (die)

-- The native decoder and codec supply the values for envelopeChecksPolyPraos
-- (ouroboros-consensus d6856cd1, Shelley/Protocol/Praos.hs). Widths are tiny
-- in the fixture. Limits at, above and below the native size are explicit outputs.
probe :: (Text, Text, Bool, Bool) -> Either String [Value]
probe (name, raw, historical, obsolete) = do
  bytes <- Hex.decode (encodeUtf8 raw)
  h <- either (Left . show) Right
    (decodeFullAnnotator (natVersion @12) "Leios header" decCBOR (LBS.fromStrict bytes))
  let size = H.headerSize (h :: H.Header StandardCrypto)
      body = fromIntegral (H.hbBodySize (H.headerBody h)) :: Word32
      maxMajor = if obsolete then natVersion @11 else natVersion @12
      view = EnvelopeHeaderView (natVersion @12) size body
      limits :: [(Text, Word16, Word32)]
      limits
        | historical = [("header-size-before-body", 0, 0)]
        | otherwise = [ ("exact", fromIntegral size, body)
                      , ("header-short", fromIntegral (size - 1), body)
                      , ("body-short", fromIntegral size, if body == 0 then 0 else body - 1)
                      , ("both-short", fromIntegral (size - 1), if body == 0 then 0 else body - 1)
                      ]
      row (label, maxH, maxB) =
        let result = runExcept (envelopeCheck maxMajor (ChainChecksPParams maxH maxB (ProtVer (natVersion @12) 0)) view)
            verdict = case result of
              Right () -> object ["tag" .= ("Accepted" :: Text), "args" .= ([] :: [Integer])]
              Left (HeaderSizeTooLarge n m) -> object ["tag" .= ("HeaderSizeTooLarge" :: Text), "args" .= [toInteger n, toInteger m]]
              Left (BlockSizeTooLarge n m) -> object ["tag" .= ("BlockSizeTooLarge" :: Text), "args" .= [toInteger n, toInteger m]]
              Left (ObsoleteNode n m) -> object ["tag" .= ("ObsoleteNode" :: Text), "args" .= [n, m]]
         in object [ "header" .= name, "case" .= label, "point" .= hashToTextAsHex (H.headerHash h)
                   , "size" .= size, "bodySize" .= body, "maxMajor" .= maxMajor
                   , "headerLimit" .= maxH, "bodyLimit" .= maxB, "verdict" .= verdict ]
  pure (map row limits)

main :: IO ()
main = do
  rows <- LBS.getContents >>= either die pure . eitherDecode
  results <- either die pure (traverse probe (rows :: [(Text, Text, Bool, Bool)]))
  mapM_ (LBS.putStrLn . encode) (concat results)
