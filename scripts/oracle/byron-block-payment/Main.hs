-- SPDX-License-Identifier: Apache-2.0
{-# LANGUAGE LambdaCase #-}
{-# LANGUAGE OverloadedStrings #-}

-- | What the released Byron ledger does with a block's payment whose bytes are not canonical.
--
-- One payment, with two inputs, two outputs and two attributes, is written once for each of its
-- CBOR heads with that head one size longer, and signed over those bytes. Each is read as a block
-- body's transaction and run through `updateUTxO` (cardano-ledger f649f975); an accepted one's
-- outputs are listed where they are not the canonical payment's, and its first one is then spent by
-- two payments: one names it by the hash of the bytes received, one by that of the canonical ones. The keys and payments are made here from fixed seeds.
module Main (main) where

import Cardano.Chain.Block (BlockValidationMode (..))
import Cardano.Chain.Common
import Cardano.Chain.Slotting (EpochNumber (..), SlotNumber (..))
import Cardano.Chain.UTxO hiding (toList)
import qualified Cardano.Chain.UTxO as Utxo
import Cardano.Chain.Update (ProtocolParameters (..), SoftforkRule (..))
import Cardano.Chain.ValidationMode (ValidationMode (..))
import Cardano.Crypto
import Cardano.Ledger.Binary (Annotated (..), EncCBOR, byronProtVer, decCBOR, decodeFullAnnotatedBytes, serialize')
import Control.Monad.Except (runExcept)
import Control.Monad.Reader (runReaderT)
import Data.Aeson
import Data.Bits (shiftL, shiftR, (.&.), (.|.))
import qualified Data.ByteString as BS
import qualified Data.ByteString.Base16 as Base16
import qualified Data.ByteString.Lazy as LBS
import Data.Digest.CRC32 (crc32)
import Data.List.NonEmpty (NonEmpty (..))
import qualified Data.Map.Strict as Map
import qualified Data.Text as T
import qualified Data.Text.Encoding as TE
import Data.Word (Word64, Word8)

magic :: ProtocolMagicId
magic = ProtocolMagicId 4242

keys :: Word8 -> (VerificationKey, SigningKey)
keys n = deterministicKeyGen (BS.replicate 32 n)

alice, bob :: (VerificationKey, SigningKey)
alice = keys 31
bob = keys 32

address :: (VerificationKey, SigningKey) -> Address
address = makeVerKeyAddress (NetworkTestnet 4242) . fst

-- | Bob's, with an attribute that the ledger does not interpret.
marked :: Address
marked = Address (addrRoot plain) (attributes (attrData (addrAttributes plain)) [(9, 40)]) (addrType plain)
  where
    plain = address bob

attributes :: h -> [(Word8, Int)] -> Attributes h
attributes h xs = Attributes h (UnparsedFields (Map.fromList [(k, LBS.replicate (fromIntegral n) 5) | (k, n) <- xs]))

coin :: Word64 -> Lovelace
coin = either (error . show) id . mkLovelace

parameters :: ProtocolParameters
parameters =
  ProtocolParameters
    { ppScriptVersion = 0
    , ppSlotDuration = 1000
    , ppMaxBlockSize = 20000
    , ppMaxHeaderSize = 2000
    , ppMaxTxSize = 1024
    , ppMaxProposalSize = 700
    , ppMpcThd = rationalToLovelacePortion 0.02
    , ppHeavyDelThd = rationalToLovelacePortion 0.0003
    , ppUpdateVoteThd = rationalToLovelacePortion 0.001
    , ppUpdateProposalThd = rationalToLovelacePortion 0.1
    , ppUpdateProposalTTL = SlotNumber 100
    , ppSoftforkRule =
        SoftforkRule
          (rationalToLovelacePortion 0.9)
          (rationalToLovelacePortion 0.6)
          (rationalToLovelacePortion 0.05)
    , ppTxFeePolicy = TxFeePolicyTxSizeLinear (TxSizeLinear (coin 1000) 43.946)
    , ppUnlockStakeEpoch = EpochNumber maxBound
    }

environment :: Utxo.Environment
environment =
  Utxo.Environment
    { Utxo.protocolMagic = AProtocolMagic (Annotated magic (enc magic)) RequiresMagic
    , Utxo.protocolParameters = parameters
    , Utxo.utxoConfiguration = defaultUTxOConfiguration
    }

enc :: EncCBOR a => a -> BS.ByteString
enc = serialize' byronProtVer

-- | Three payments before the one under test.
funds :: UTxO
funds =
  Utxo.fromList
    [ (TxInUtxo (unsafeHashFromBytes (BS.replicate 32 n)) i, TxOut a (coin v))
    | (n, i, a, v) <- [(1, 0, address alice, 1000000), (2, 300, address bob, 2000000), (3, 1, address alice, 7)]
    ]

payment :: Tx
payment =
  UnsafeTx
    (TxInUtxo (unsafeHashFromBytes (BS.replicate 32 1)) 0 :| [TxInUtxo (unsafeHashFromBytes (BS.replicate 32 2)) 300])
    (TxOut (address bob) (coin 900000) :| [TxOut marked (coin 1900000)])
    (attributes () [(3, 2), (200, 30)])

-- | `[body, witnesses]`, the body as given and signed as given.
signed :: BS.ByteString -> [(VerificationKey, SigningKey)] -> BS.ByteString
signed body by =
  BS.concat
    $ [BS.singleton 0x82, body, BS.singleton (0x80 .|. fromIntegral (length by))]
    <> [enc (VKWitness vk (sign magic SignTx sk (TxSigData (unsafeHashFromBytes (hashOf body))))) | (vk, sk) <- by]

hashOf :: BS.ByteString -> BS.ByteString
hashOf = hashToBytes . hashRaw . LBS.fromStrict

data Verdict = Unread | Refused T.Text | Accepted UTxO

judge :: UTxO -> BS.ByteString -> Verdict
judge utxo bytes = case decodeFullAnnotatedBytes byronProtVer "TxAux" decCBOR (LBS.fromStrict bytes) of
  Left _ -> Unread
  Right tx ->
    either (Refused . T.pack . show) Accepted
      . runExcept
      $ runReaderT (updateUTxO environment utxo [tx]) (ValidationMode BlockValidation TxValidation)

hex :: BS.ByteString -> T.Text
hex = TE.decodeUtf8 . Base16.encode

utxoJson :: UTxO -> Value
utxoJson u =
  toJSON
    [ object ["id" .= hex (hashToBytes i), "index" .= ix, "address" .= hex (enc a), "value" .= unsafeGetLovelace v]
    | (TxInUtxo i ix, TxOut a v) <- Utxo.toList u
    ]

-- | A payment of the first output by its owner, under the hash `i`, and its verdict.
spend :: UTxO -> BS.ByteString -> Value
spend utxo i = object ["tx" .= hex bytes, "verdict" .= verdict]
  where
    bytes = signed (enc tx) [bob]
    verdict = case judge utxo bytes of
      Unread -> error "the spending payment is read"
      Refused e -> T.takeWhile (/= ' ') (T.drop (T.length "UTxOValidationUTxOError (") e)
      Accepted _ -> "Accepted"
    tx = UnsafeTx (TxInUtxo (unsafeHashFromBytes i) 0 :| []) (TxOut (address alice) (coin 800000) :| []) (attributes () [])

-- | The outputs after the canonical payment.
expected :: UTxO
expected = case judge funds (signed (enc payment) [alice, bob]) of
  Accepted after -> after
  _ -> error "the canonical payment is accepted"

row :: T.Text -> BS.ByteString -> Value
row name body =
  object
    $ ["name" .= name, "tx" .= hex bytes]
    <> case judge funds bytes of
      Unread -> ["verdict" .= ("Unread" :: T.Text)]
      Refused e -> error ("refused: " <> T.unpack name <> ": " <> T.unpack e)
      Accepted after ->
        [ "verdict" .= ("Accepted" :: T.Text)
        , "utxo" .= if after == expected then toJSON ("canonical" :: T.Text) else utxoJson after
        , "spentByReceived" .= spend after (hashOf body)
        , "spentByCanonical" .= spend after (hashOf (enc payment))
        ]
  where
    bytes = signed body [alice, bob]

-- ---------------------------------------------------------------- longer heads

data Item
  = Leaf Word8 Word8 Word64
  | Bytes Word8 Word64 Inside
  | Items Word8 Word64 [Item]
  | Endless Word8 [Item]

data Inside = Raw BS.ByteString | Nested Item

parse :: BS.ByteString -> (Item, BS.ByteString)
parse bs = case BS.uncons bs of
  Nothing -> error "no item"
  Just (b, rest)
    | info == 31 -> let (xs, r) = untilBreak rest in (Endless major xs, r)
    | major == 2 || major == 3 -> let (c, r) = BS.splitAt (fromIntegral n) tl in (Bytes major n (Raw c), r)
    | major == 4 -> let (xs, r) = times n tl in (Items major n xs, r)
    | major == 5 -> let (xs, r) = times (2 * n) tl in (Items major n xs, r)
    | major == 6 -> case parse tl of
        (Bytes 2 l (Raw c), r) | n == 24 -> (Items major n [Bytes 2 l (Nested (fst (parse c)))], r)
        (x, r) -> (Items major n [x], r)
    | otherwise -> (Leaf major info n, tl)
    where
      major = shiftR b 5
      info = b .&. 31
      width = if info < 24 then 0 else shiftL 1 (fromIntegral info - 24) :: Int
      (arg, tl) = BS.splitAt width rest
      n = if info < 24 then fromIntegral info else BS.foldl' (\a x -> shiftL a 8 .|. fromIntegral x) 0 arg
  where
    times :: Word64 -> BS.ByteString -> ([Item], BS.ByteString)
    times 0 r = ([], r)
    times k r = let (x, r') = parse r; (xs, r'') = times (k - 1) r' in (x : xs, r'')
    untilBreak r = case BS.uncons r of
      Just (0xff, r') -> ([], r')
      _ -> let (x, r') = parse r; (xs, r'') = untilBreak r' in (x : xs, r'')

-- | A head `extra` sizes longer than the shortest that holds the argument, if there is one.
headBytes :: Word8 -> Word64 -> Int -> BS.ByteString
headBytes major n extra =
  if size == 0 then BS.pack [shiftL major 5 .|. fromIntegral n] else BS.cons (shiftL major 5 .|. (23 + fromIntegral size)) big
  where
    least
      | n < 24 = 0
      | n < 256 = 1
      | n < 65536 = 2
      | n < 4294967296 = 3
      | otherwise = 4 :: Int
    size = min 4 (least + extra)
    big = BS.pack [fromIntegral (shiftR n (8 * i)) | i <- reverse [0 .. shiftL 1 (size - 1) - 1]]

-- | The item with its head number `target` written one size longer, and the count of its heads.
-- The checksum of an address is made again, so that what is refused is the head and not the sum.
write :: Int -> Int -> Item -> (Int, BS.ByteString)
write target i = \case
  Leaf 7 info n -> (i, if info < 24 then BS.pack [shiftL 7 5 .|. info] else error ("a simple value " <> show n))
  Leaf major _ n -> (i + 1, headBytes major n (at i))
  Bytes major n (Raw c) -> (i + 1, headBytes major n (at i) <> c)
  Bytes major _ (Nested x) ->
    let (j, c) = write target (i + 1) x in (j, headBytes major (fromIntegral (BS.length c)) (at i) <> c)
  Items 4 2 [Items 6 24 [Bytes 2 _ (Nested body)], Leaf 0 _ _] ->
    let (j, c) = write target (i + 3) body
     in ( j + 1
        , headBytes 4 2 (at i)
            <> headBytes 6 24 (at (i + 1))
            <> headBytes 2 (fromIntegral (BS.length c)) (at (i + 2))
            <> c
            <> headBytes 0 (fromIntegral (crc32 c)) (at j)
        )
  Items major n xs -> let (j, bs) = several (i + 1) xs in (j, headBytes major n (at i) <> bs)
  Endless major xs -> let (j, bs) = several i xs in (j, BS.pack [shiftL major 5 .|. 31] <> bs <> BS.pack [0xff])
  where
    at k = if k == target then 1 else 0
    several k [] = (k, BS.empty)
    several k (x : xs) = let (j, b) = write target k x; (j', bs) = several j xs in (j', b <> bs)

main :: IO ()
main =
  mapM_ (LBS.putStr . (<> "\n") . encode)
    $ object ["funds" .= utxoJson funds, "after" .= utxoJson expected]
    : row "canonical" canonical
    : [ row ("head " <> T.pack (show n)) bytes
      | n <- [0 .. heads - 1]
      , let bytes = snd (write n 0 item)
      , bytes /= canonical
      ]
  where
    canonical = enc payment
    item = fst (parse canonical)
    heads = case write (-1) 0 item of
      (n, same) | same == canonical -> n
      _ -> error "not written back"
