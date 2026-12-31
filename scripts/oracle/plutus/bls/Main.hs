-- SPDX-License-Identifier: Apache-2.0
{-# LANGUAGE OverloadedStrings #-}
-- | Answers BLS12-381 expressions with the reference's own builtin modules: one JSON request a line
-- on standard input, one answer a line on standard output, in the same order.
module Main (main) where

import Control.Exception (SomeException, displayException, evaluate, try)
import Control.Monad (unless, (>=>))
import Data.Aeson (Value (..), eitherDecode, encode, object, parseJSON, withArray, withObject, withText, (.:), (.=))
import qualified Data.Aeson.Key as Key
import qualified Data.Aeson.KeyMap as KeyMap
import Data.Aeson.Types (Parser, parseEither)
import qualified Data.ByteString as BS
import qualified Data.ByteString.Base16 as Hex
import qualified Data.ByteString.Lazy.Char8 as BL
import Data.Char (isDigit)
import Data.Foldable (toList, traverse_)
import Data.Text (Text)
import qualified Data.Text as Text
import qualified Data.Text.Encoding as Text
import System.IO (BufferMode (..), hFlush, hSetBuffering, stdout)

import Cardano.Crypto.EllipticCurve.BLS12_381 (BLSTError (..))
import PlutusCore.Builtin (BuiltinError (..), BuiltinResult (..))
import PlutusCore.Crypto.BLS12_381.Error (BLS12_381_Error (..))
import qualified PlutusCore.Crypto.BLS12_381.G1 as G1
import qualified PlutusCore.Crypto.BLS12_381.G2 as G2
import qualified PlutusCore.Crypto.BLS12_381.Pairing as Pairing

data PointExpr
  = Uncompress BS.ByteString
  | Add PointExpr PointExpr
  | Neg PointExpr
  | Mul Integer PointExpr
  | MulBounded Integer PointExpr
  | Msm [Integer] [PointExpr]
  | Hash BS.ByteString BS.ByteString

data MillerExpr = Loop PointExpr PointExpr | MulMl MillerExpr MillerExpr

data Curve = G1 | G2

data Query
  = Compress Curve PointExpr
  | Equal Curve PointExpr PointExpr
  | FinalVerify MillerExpr MillerExpr

-- Reading. A request is read to its end before anything is computed, so a malformed part is a tool
-- error even where an earlier argument would have been refused.

-- | An object of one key, read by that key's parser.
tagged :: [(Text, Value -> Parser a)] -> Value -> Parser a
tagged table = withObject "node" $ \o -> case KeyMap.toList o of
  [(key, value)] ->
    maybe (fail ("unknown node " <> show key)) ($ value) (lookup (Key.toText key) table)
  keys -> fail (show (length keys) <> " keys, not one")

pair :: (a -> b -> c) -> (Value -> Parser a) -> (Value -> Parser b) -> Value -> Parser c
pair f first second = parseJSON >=> \(a, b) -> f <$> first a <*> second b

-- | An optional minus sign and decimal digits.
scalar :: Value -> Parser Integer
scalar = withText "scalar" $ \t ->
  let digits = maybe t id (Text.stripPrefix "-" t)
      value = read (Text.unpack digits)
  in if Text.null digits || not (Text.all isDigit digits)
       then fail "not a decimal scalar"
       else pure (if digits == t then value else negate value)

bytes :: Value -> Parser BS.ByteString
bytes = withText "bytes" $ \t ->
  if Text.toLower t /= t
    then fail "hex is not lower case"
    else either fail pure (Hex.decode (Text.encodeUtf8 t))

list :: (Value -> Parser a) -> Value -> Parser [a]
list item = withArray "array" (traverse item . toList)

curve :: Value -> Parser Curve
curve = withText "group" $ \t -> case t of
  "g1" -> pure G1
  "g2" -> pure G2
  _ -> fail "no such group"

point :: Value -> Parser PointExpr
point = tagged
  [ ("uncompress", fmap Uncompress . bytes)
  , ("add", pair Add point point)
  , ("neg", fmap Neg . point)
  , ("mul", pair Mul scalar point)
  , ("mulBounded", pair MulBounded scalar point)
  , ("msm", pair Msm (list scalar) (list point))
  , ("hash", pair Hash bytes bytes)
  ]

miller :: Value -> Parser MillerExpr
miller = tagged [("loop", pair Loop point point), ("mulMl", pair MulMl miller miller)]

query :: Value -> Parser Query
query = tagged
  [ ("compress", pair Compress curve point)
  , ("equal", parseJSON >=> \(g, a, b) -> Equal <$> curve g <*> point a <*> point b)
  , ("finalVerify", pair FinalVerify miller miller)
  ]

request :: Value -> Parser (Text, Query)
request = withObject "request" $ \o -> do
  unless (KeyMap.size o == 2) (fail "a request has an id and a query, nothing else")
  (,) <$> o .: "id" <*> (o .: "query" >>= query)

-- Computing.

data Refusal = BadEncoding | PointNotOnCurve | PointNotInGroup | DstTooBig | ScalarOutOfBounds
  deriving Show

data Stop = Refused Refusal | Unmapped String

type Result = Either Stop

-- | The builtins of one group.
data Group p = Group
  { gUncompress :: BS.ByteString -> Either BLSTError p
  , gCompress :: p -> BS.ByteString
  , gAdd :: p -> p -> p
  , gNeg :: p -> p
  , gMul :: Integer -> p -> p
  , gMulBounded :: Integer -> p -> BuiltinResult p
  , gMsm :: [Integer] -> [p] -> BuiltinResult p
  , gHash :: BS.ByteString -> BS.ByteString -> Either BLS12_381_Error p
  , gName :: Text
  }

group1 :: Group G1.Element
group1 = Group G1.uncompress G1.compress G1.add G1.neg G1.scalarMul G1.scalarMulE G1.multiScalarMul G1.hashToGroup "G1"

group2 :: Group G2.Element
group2 = Group G2.uncompress G2.compress G2.add G2.neg G2.scalarMul G2.scalarMulE G2.multiScalarMul G2.hashToGroup "G2"

decoded :: Either BLSTError p -> Result p
decoded = either (Left . refusal) Right
  where
    refusal BLST_BAD_ENCODING = Refused BadEncoding
    refusal BLST_POINT_NOT_ON_CURVE = Refused PointNotOnCurve
    refusal BLST_POINT_NOT_IN_GROUP = Refused PointNotInGroup
    refusal other = Unmapped ("uncompress: " <> show other)

hashed :: Either BLS12_381_Error p -> Result p
hashed (Right p) = Right p
hashed (Left HashToCurveDstTooBig) = Left (Refused DstTooBig)
hashed (Left BadCompressedData) = Left (Unmapped "hashToGroup: BadCompressedData")

-- | The bound's refusal has no constructor of its own: it is 'BuiltinEvaluationFailure' with one log
-- line, which 'fail' writes. Only that constructor with exactly the operation's line is the refusal.
bounded :: Text -> BuiltinResult p -> Result p
bounded operation result = case result of
  BuiltinSuccess p -> Right p
  BuiltinSuccessWithLogs logs _ -> Left (Unmapped (Text.unpack operation <> " logged " <> show (toList logs)))
  BuiltinFailure logs BuiltinEvaluationFailure
    | toList logs == ["Scalar exceeds 512-byte bound for " <> operation] -> Left (Refused ScalarOutOfBounds)
  BuiltinFailure logs err -> Left (Unmapped (Text.unpack operation <> ": " <> show err <> " " <> show (toList logs)))

evalPoint :: Group p -> PointExpr -> Result p
evalPoint g = go
  where
    go expr = case expr of
      Uncompress b -> decoded (gUncompress g b)
      Add a b -> gAdd g <$> go a <*> go b
      Neg a -> gNeg g <$> go a
      Mul k a -> gMul g k <$> go a
      MulBounded k a -> go a >>= bounded (gName g <> ".scalarMul") . gMulBounded g k
      Msm ks ps -> traverse go ps >>= bounded (gName g <> ".multiScalarMul") . gMsm g ks
      Hash message dst -> hashed (gHash g message dst)

evalMiller :: MillerExpr -> Result Pairing.MlResult
evalMiller (Loop a b) = Pairing.millerLoop <$> evalPoint group1 a <*> evalPoint group2 b
evalMiller (MulMl a b) = Pairing.mulMlResult <$> evalMiller a <*> evalMiller b

evalQuery :: Query -> Result Value
evalQuery q = case q of
  Compress G1 p -> compressed group1 p
  Compress G2 p -> compressed group2 p
  Equal G1 a b -> equal group1 a b
  Equal G2 a b -> equal group2 a b
  FinalVerify a b -> verdict <$> (Pairing.finalVerify <$> evalMiller a <*> evalMiller b)
  where
    compressed g p = (\e -> object ["point" .= Text.decodeUtf8 (Hex.encode (gCompress g e))]) <$> evalPoint g p
    equal g a b = verdict <$> ((==) <$> evalPoint g a <*> evalPoint g b)
    verdict v = object ["verdict" .= (v :: Bool)]

answer :: BL.ByteString -> Value
answer line = case eitherDecode line of
  Left err -> toolError Null err
  Right value -> case parseEither request value of
    Left err -> toolError (identifier value) err
    Right (ident, q) -> case evalQuery q of
      Right result -> object ["id" .= ident, "answer" .= result]
      Left (Refused r) -> object ["id" .= ident, "answer" .= object ["refused" .= show r]]
      Left (Unmapped detail) -> toolError (String ident) detail

toolError :: Value -> String -> Value
toolError ident detail = object ["id" .= ident, "toolError" .= detail]

-- | The id of a request that is not well formed, or null.
identifier :: Value -> Value
identifier (Object o) = maybe Null id (KeyMap.lookup "id" o)
identifier _ = Null

main :: IO ()
main = do
  hSetBuffering stdout LineBuffering
  BL.getContents >>= traverse_ one . BL.lines
  hFlush stdout
  where
    -- The answer is computed and encoded in full before any of its line is written.
    one line = do
      result <- try (evaluate (forced (encode (answer line))))
      BL.putStrLn (either (raised line) id result)
    raised line err = encode (toolError (either (const Null) identifier (eitherDecode line)) (displayException (err :: SomeException)))
    forced encoded = BL.length encoded `seq` encoded
