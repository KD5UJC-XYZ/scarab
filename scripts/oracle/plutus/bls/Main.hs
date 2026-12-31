-- SPDX-License-Identifier: Apache-2.0
{-# LANGUAGE OverloadedStrings #-}
-- | Answers BLS12-381 expressions with the reference's own builtin modules: one JSON request a line
-- on standard input, one answer a line on standard output, in the same order. With @--self-test@ it reads
-- nothing and checks instead that an exception in any computation reached becomes a tool error.
module Main (main) where

import Control.Exception (Exception, SomeException (..), displayException, evaluate, throw, try)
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
import System.Environment (getArgs)
import System.Exit (die)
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
  , gEqual :: p -> p -> Bool
  , gAdd :: p -> p -> p
  , gNeg :: p -> p
  , gMul :: Integer -> p -> p
  , gMulBounded :: Integer -> p -> BuiltinResult p
  , gMsm :: [Integer] -> [p] -> BuiltinResult p
  , gHash :: BS.ByteString -> BS.ByteString -> Either BLS12_381_Error p
  , gName :: Text
  }

group1 :: Group G1.Element
group1 = Group G1.uncompress G1.compress (==) G1.add G1.neg G1.scalarMul G1.scalarMulE G1.multiScalarMul G1.hashToGroup "G1"

group2 :: Group G2.Element
group2 = Group G2.uncompress G2.compress (==) G2.add G2.neg G2.scalarMul G2.scalarMulE G2.multiScalarMul G2.hashToGroup "G2"

-- | The builtins of both groups and of the pairing.
data Library p1 p2 ml = Library
  { lG1 :: Group p1
  , lG2 :: Group p2
  , lMillerLoop :: p1 -> p2 -> ml
  , lMulMlResult :: ml -> ml -> ml
  , lFinalVerify :: ml -> ml -> Bool
  }

reference :: Library G1.Element G2.Element Pairing.MlResult
reference = Library group1 group2 Pairing.millerLoop Pairing.mulMlResult Pairing.finalVerify

-- | A computed value, evaluated before the evaluation goes on: a refusal later in the case must not
-- discard a computation that would have raised an exception.
reached :: a -> Result a
reached a = a `seq` Right a

decoded :: Either BLSTError p -> Result p
decoded = either (Left . refusal) reached
  where
    refusal BLST_BAD_ENCODING = Refused BadEncoding
    refusal BLST_POINT_NOT_ON_CURVE = Refused PointNotOnCurve
    refusal BLST_POINT_NOT_IN_GROUP = Refused PointNotInGroup
    refusal other = Unmapped ("uncompress: " <> show other)

hashed :: Either BLS12_381_Error p -> Result p
hashed (Right p) = reached p
hashed (Left HashToCurveDstTooBig) = Left (Refused DstTooBig)
hashed (Left BadCompressedData) = Left (Unmapped "hashToGroup: BadCompressedData")

-- | The bound's refusal has no constructor of its own: it is 'BuiltinEvaluationFailure' with one log
-- line, which 'fail' writes. Only that constructor with exactly the operation's line is the refusal.
bounded :: Text -> BuiltinResult p -> Result p
bounded operation result = case result of
  BuiltinSuccess p -> reached p
  BuiltinSuccessWithLogs logs _ -> Left (Unmapped (Text.unpack operation <> " logged " <> show (toList logs)))
  BuiltinFailure logs BuiltinEvaluationFailure
    | toList logs == ["Scalar exceeds 512-byte bound for " <> operation] -> Left (Refused ScalarOutOfBounds)
  BuiltinFailure logs err -> Left (Unmapped (Text.unpack operation <> ": " <> show err <> " " <> show (toList logs)))

-- | Arguments first, from left to right, each evaluated before the next; the first refusal ends it.
evalPoint :: Group p -> PointExpr -> Result p
evalPoint g = go
  where
    go expr = case expr of
      Uncompress b -> decoded (gUncompress g b)
      Add a b -> do
        p <- go a
        q <- go b
        reached (gAdd g p q)
      Neg a -> go a >>= reached . gNeg g
      Mul k a -> go a >>= reached . gMul g k
      MulBounded k a -> go a >>= bounded (gName g <> ".scalarMul") . gMulBounded g k
      Msm ks ps -> traverse go ps >>= bounded (gName g <> ".multiScalarMul") . gMsm g ks
      Hash message dst -> hashed (gHash g message dst)

evalMiller :: Library p1 p2 ml -> MillerExpr -> Result ml
evalMiller l = go
  where
    go (Loop a b) = do
      p <- evalPoint (lG1 l) a
      q <- evalPoint (lG2 l) b
      reached (lMillerLoop l p q)
    go (MulMl a b) = do
      x <- go a
      y <- go b
      reached (lMulMlResult l x y)

evalQuery :: Library p1 p2 ml -> Query -> Result Value
evalQuery l q = case q of
  Compress G1 p -> compressed (lG1 l) p
  Compress G2 p -> compressed (lG2 l) p
  Equal G1 a b -> equal (lG1 l) a b
  Equal G2 a b -> equal (lG2 l) a b
  FinalVerify a b -> do
    x <- evalMiller l a
    y <- evalMiller l b
    verdict <$> reached (lFinalVerify l x y)
  where
    compressed g e = do
      p <- evalPoint g e
      encoded <- reached (gCompress g p)
      pure (object ["point" .= Text.decodeUtf8 (Hex.encode encoded)])
    equal g a b = do
      p <- evalPoint g a
      q' <- evalPoint g b
      verdict <$> reached (gEqual g p q')
    verdict v = object ["verdict" .= (v :: Bool)]

respond :: Library p1 p2 ml -> Text -> Query -> Value
respond l ident q = case evalQuery l q of
  Right result -> object ["id" .= ident, "answer" .= result]
  Left (Refused r) -> object ["id" .= ident, "answer" .= object ["refused" .= show r]]
  Left (Unmapped detail) -> toolError (String ident) detail

-- | The line of an answer, computed and encoded in full; an exception on the way is a tool error.
settle :: Value -> Value -> IO BL.ByteString
settle ident value = either raised id <$> try (evaluate (BL.length encoded `seq` encoded))
  where
    encoded = encode value
    raised (SomeException err) = encode (toolError ident (displayException err))

answer :: BL.ByteString -> IO BL.ByteString
answer line = case eitherDecode line of
  Left err -> settle Null (toolError Null err)
  Right value -> settle (identifier value) $ case parseEither request value of
    Left err -> toolError (identifier value) err
    Right (ident, q) -> respond reference ident q

toolError :: Value -> String -> Value
toolError ident detail = object ["id" .= ident, "toolError" .= detail]

-- | The id of a request that is not well formed, or null.
identifier :: Value -> Value
identifier (Object o) = maybe Null id (KeyMap.lookup "id" o)
identifier _ = Null

-- | The self-test: the reference with one operation whose result raises an exception when evaluated.
-- Every such operation is reached in a case that a later operand refuses, where only 'reached' sees it.
data Raised = Raised
  deriving Show

instance Exception Raised

raising :: a
raising = throw Raised

-- | Each operation of a group made to raise, with an expression that calls it. Refusals stay.
faults :: [(String, Group p -> Group p, PointExpr)]
faults =
  [ ("uncompress", \g -> g {gUncompress = fmap (const raising) . gUncompress g}, Uncompress infinity)
  , ("add", \g -> g {gAdd = \_ _ -> raising}, Add good good)
  , ("neg", \g -> g {gNeg = const raising}, Neg good)
  , ("mul", \g -> g {gMul = \_ _ -> raising}, Mul 2 good)
  , ("mulBounded", \g -> g {gMulBounded = \k p -> raising <$ gMulBounded g k p}, MulBounded 2 good)
  , ("msm", \g -> g {gMsm = \ks ps -> raising <$ gMsm g ks ps}, Msm [2] [good])
  , ("hash", \g -> g {gHash = \m d -> raising <$ gHash g m d}, good)
  ]
  where infinity = BS.cons 0xc0 (BS.replicate 47 0)

good, refused :: PointExpr
good = Hash "" ""
refused = Uncompress ""

selfTest :: IO ()
selfTest = do
  failures <- (<>) <$> (concat <$> traverse check (concat [ofGroup1, ofGroup2, ofPairing])) <*> (concat <$> traverse checkLast lasts)
  unless (null failures) (die (unlines failures))
  putStrLn "self-test passed"
  where
    ofGroup1 = [(name, respond reference {lG1 = fault group1}, atG1 e) | (name, fault, e) <- faults]
    ofGroup2 =
      [ (name, respond reference {lG2 = fault group2}, atG2 (widen e)) | (name, fault, e) <- faults]
    ofPairing =
      [ ("loop", respond reference {lMillerLoop = \_ _ -> raising}, atMiller loop)
      , ("mulMl", respond reference {lMulMlResult = \_ _ -> raising}, atMiller (MulMl loop loop))
      ]
    loop = Loop good good
    -- Infinity is twice as long in G2.
    widen (Uncompress b) = Uncompress (b <> BS.replicate 48 0)
    widen e = e
    atG1 e = atGroup G1 e
      <> [("loop", FinalVerify (Loop e refused) loop, FinalVerify (Loop refused refused) loop)]
    atG2 e = atGroup G2 e
      <> [("finalVerify", FinalVerify (Loop good e) (Loop refused good), FinalVerify (Loop refused e) loop)]
    -- A case that reaches the expression before a refusal, and one refused before it.
    atGroup c e =
      [ ("add", Compress c (Add e refused), Compress c (Add refused e))
      , ("equal", Equal c e refused, Equal c refused e)
      , ("msm", Compress c (Msm [1, 1] [e, refused]), Compress c (Msm [1, 1] [refused, e]))
      , ("bound", Compress c (Add (MulBounded (2 ^ (4096 :: Int)) e) good), Compress c (Neg refused))
      ]
    atMiller e =
      [ ("mulMl", FinalVerify (MulMl e (Loop refused good)) loop, FinalVerify (MulMl (Loop refused good) e) loop)
      , ("finalVerify", FinalVerify e (Loop refused good), FinalVerify (Loop refused good) e)
      ]
    -- The operations that end a case, whose results nothing follows.
    lasts =
      [ ("compress G1", respond reference {lG1 = group1 {gCompress = const raising}}, Compress G1 good, isPoint 48)
      , ("compress G2", respond reference {lG2 = group2 {gCompress = const raising}}, Compress G2 good, isPoint 96)
      , ("equal G1", respond reference {lG1 = group1 {gEqual = \_ _ -> raising}}, Equal G1 good good, isTrue)
      , ("equal G2", respond reference {lG2 = group2 {gEqual = \_ _ -> raising}}, Equal G2 good good, isTrue)
      , ("finalVerify", respond reference {lFinalVerify = \_ _ -> raising}, FinalVerify loop loop, isTrue)
      ]
    checkLast (name, faulty, q, expected) = do
      seen <- run faulty q
      sound <- run (respond reference) q
      pure $
        [name <> ": the exception was not seen: " <> BL.unpack seen | seen /= raisedLine]
          <> [name <> ": another answer without the exception: " <> BL.unpack sound | not (expected sound)]
    check (name, faulty, places) = concat <$> traverse (checkPlace name faulty) places
    checkPlace :: String -> (Text -> Query -> Value) -> (String, Query, Query) -> IO [String]
    checkPlace name faulty (place, before, after) = do
      seen <- run faulty before
      sound <- run (respond reference) before
      unreached <- run faulty after
      pure $
        [name <> " in " <> place <> ": the exception was not seen: " <> BL.unpack seen | seen /= raisedLine]
          <> [name <> " in " <> place <> ": no refusal without the exception" | not (isRefusal sound)]
          <> [name <> " in " <> place <> ": evaluated after a refusal" | not (isRefusal unreached)]
    run respondWith q = settle (String "self-test") (respondWith "self-test" q)
    -- The whole line that the recorder accepts: a boolean, and a point of the group's length.
    isTrue line = lineValue line == Right (answered (object ["verdict" .= True]))
    isPoint size line = case lineValue line of
      Right value@(Object o)
        | Just (Object inner) <- KeyMap.lookup "answer" o
        , Just (String hex) <- KeyMap.lookup "point" inner
        , Right encoded <- Hex.decode (Text.encodeUtf8 hex) ->
            BS.length encoded == size && value == answered (object ["point" .= Text.toLower hex])
      _ -> False
    answered result = object ["id" .= ident, "answer" .= result]
    lineValue line = eitherDecode line :: Either String Value
    isRefusal line = line `elem` [encode (object ["id" .= ident, "answer" .= object ["refused" .= show r]]) | r <- [BadEncoding, ScalarOutOfBounds]]
    raisedLine = encode (toolError (String ident) (displayException Raised))
    ident = "self-test" :: Text

main :: IO ()
main = getArgs >>= \args -> case args of
  [] -> do
    hSetBuffering stdout LineBuffering
    BL.getContents >>= traverse_ (answer >=> BL.putStrLn) . BL.lines
    hFlush stdout
  ["--self-test"] -> selfTest
  _ -> die "usage: scarab-plutus-oracle [--self-test]"
