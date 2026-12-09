-- SPDX-License-Identifier: Apache-2.0
module Main where

import Control.Concurrent.Class.MonadSTM.Strict
import Control.Monad (forM, forM_)
import Control.Monad.Class.MonadAsync (async, wait)
import Control.Monad.Class.MonadTime.SI
import Control.Monad.Class.MonadTimer.SI (threadDelay)
import Control.Monad.IOSim (runSimOrThrow)
import Data.List (intercalate)
import Data.Word (Word8)
import Network.Mux.Egress.Bucket qualified as B
import Network.Mux.Types (MiniProtocolDir (..), MiniProtocolNum (..), Rank (..))
import PinnedPolicy (laneOf, uncharged)

row :: [String] -> IO ()
row = putStrLn . intercalate "\t"

picos :: Time -> Integer
picos (Time t) = round (t * 1000000000000)

atPicos :: Integer -> Time
atPicos n = Time (fromInteger n / 1000000000000)

tokens :: IO ()
tokens = do
  row ["#token", "rate_Bps", "capacity_B", "full_ps", "now_ps", "request_B", "new_rate_Bps",
       "grant", "time_ps", "wake_ps", "charged_full_ps", "new_rate_full_ps"]
  forM_ samples $ \(rate, cap, full, now, n, rate') -> do
    let f = atPicos full
        t = atPicos now
        (verdict, bound) = case B.grantAt rate cap f t n of
          B.Ready a -> ("ready", a)
          B.NotReady a -> ("waiting", a)
    row ["token", show rate, show cap, show full, show now, show n, show rate', verdict,
         show (picos bound), show (picos (B.wakeAt t bound)), show (picos (B.chargeAt rate f t n)),
         show (picos (B.atRate rate rate' cap t f))]
  where
    samples = [(0,100,0,12,120,10),(-1,100,0,12,120,10),(1000,100,0,0,100,0),
               (1000,100,100000000000,0,1,250),(1000,100,100000000000,1000000000,1,250),
               (1000,100,0,0,150,2000),(1000,100,150000000000,0,1,2000),
               (31250000,262144,9000000000,12345,131072,15625000),
               (3000001,10,3333332,0,10,6000002),(1000,100,0,1000000000000,0,0)]

ranks :: IO ()
ranks = do
  row ["#rank", "seed", "period_us", "turns_from", "bearer", "tier", "now_us", "key"]
  forM_ [(42,599000000,4),(17,0,3),(133,1000,2)] $ \(seed, period, turns) ->
    forM_ [(0,0,0),(2,1,0),(9,1,0),(9,1,period),(9,2,period+1),(9,4,0),(5,255,0)] $
      \(bearer, tier, t) -> do
        let rot = B.Rotation seed (fromInteger period / 1000000) turns
            key = B.queueRank (Just rot) bearer (Rank tier) (atPicos (t * 1000000))
        row ["rank", show seed, show period, show turns, show bearer, show tier, show t, show key]

data Worker = Worker Word8 Bool Integer [Int]
data Scenario = Scenario String Double Int Int Double Double [Worker]

workload :: Scenario -> IO ()
workload (Scenario name rate cap debt floorShare sliceRate workers) = do
  let starts = [intercalate "," [show tier, if slice then "slice" else "budget", show start,
                                 intercalate "+" (map show sizes)]
               | Worker tier slice start sizes <- workers]
      grants = runSimOrThrow $ do
        budget <- B.newBucket rate cap Nothing
        slice <- B.newBucket sliceRate cap Nothing
        B.attachFloor budget floorShare
        now <- getMonotonicTime
        atomically (B.takeOnCredit budget now debt)
        trace <- newTVarIO []
        actions <- forM (zip [0::Int ..] workers) $ \(peer, Worker tier useSlice start sizes) -> do
          handle <- B.registerBearer (if useSlice then slice else budget)
          atomically (B.setRank handle (Rank tier))
          async $ do
            threadDelay (fromInteger start / 1000000)
            forM_ sizes $ \n -> do
              source <- B.awaitGrantWaited (if useSlice then Just budget else Nothing) 0 0 handle n
              done <- getMonotonicTime
              atomically (modifyTVar trace ((peer, picos done, n, source):))
        mapM_ wait actions
        reverse <$> readTVarIO trace
      observation (peer,t,n,source) = intercalate "," [show peer, show t, show n, show source]
  row ["workload", name, show rate, show cap, show debt, show floorShare, show sliceRate,
       intercalate ";" starts, intercalate ";" (map observation grants)]

workloads :: IO ()
workloads = do
  row ["#workload", "name", "rate_Bps", "capacity_B", "initial_credit_B", "floor_share",
       "slice_Bps", "workers(tier,lane,start_us,bytes+...)", "grants(worker,t_ps,bytes,source)"]
  mapM_ workload
    [ Scenario "oversize-refill" 1000 100 0 0 0 [Worker 4 False 0 [150,50,100]]
    , Scenario "local-roots-take-turns" 1000 100 100 0 0
        [Worker 0 False 0 [100,100,100], Worker 0 False 1000 [100,100]]
    , Scenario "later-credited-displaces-rest" 1000 100 100 0 0
        [Worker 4 False 0 [100,100], Worker 1 False 1000 [100,100]]
    , Scenario "floor-during-budget-debt" 1000 100 1000 0.1 0
        [Worker 0 False 0 [100,100], Worker 2 False 1000 [50,50]]
    , Scenario "slice-borrows-idle-budget" 1000 100 0 0 100
        [Worker 4 True 0 [100,100,100]]
    , Scenario "slice-respects-budget-waiters" 1000 100 100 0 100
        [Worker 0 False 0 [100,100,100], Worker 4 True 1000 [100,100]]
    ]

main :: IO ()
main = do
  tokens
  ranks
  workloads
  row ["#lane", "protocol", "direction", "lane", "credit_quota_eligible"]
  forM_ [2,3,4,8,10,16,17,18,19] $ \n ->
    forM_ [InitiatorDir, ResponderDir] $ \dir ->
      let num = MiniProtocolNum n in
      row ["lane", show n, show dir, show (laneOf num dir), show (uncharged num)]
