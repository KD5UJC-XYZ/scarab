-- SPDX-License-Identifier: Apache-2.0
module Main where

import Control.Concurrent.Class.MonadSTM.Strict
import Control.Monad.Class.MonadTime.SI
import Control.Monad.IOSim (IOSim, runSimOrThrow)
import Data.List (intercalate)
import Data.List.NonEmpty (NonEmpty (..))
import Data.Map.Strict qualified as Map
import Data.ByteString.Char8 qualified as BS
import Network.Mux.Egress.Bucket qualified as B
import Network.Mux.Types (MiniProtocolNum (..), Rank (..))
import Ouroboros.Network.Diffusion.PoolAllowances qualified as P
import Ouroboros.Network.PeerSelection.RelayAccessPoint (RelayAccessPoint (..))

relay :: String -> NonEmpty RelayAccessPoint
relay name = RelayAccessDomain (BS.pack name) 3001 :| []

at :: Integer -> Time
at t = Time (fromInteger t / 1000000)

main :: IO ()
main = mapM_ (putStrLn . intercalate "\t") (runSimOrThrow observe)

observe :: IOSim s [[String]]
observe = do
  fresh <- newTVarIO (P.Fresh 0)
  maximumBytes <- newTVarIO (P.Allowance 100)
  pools <- P.newPoolAllowances (readTVar maximumBytes) (readTVar fresh) 887
  records <- newTVarIO []
  let row name values = modifyTVar records (++ [name : values])
      owner = Map.fromList [(1::Int,[0]),(2,[0]),(3,[1])]
      quota = P.UnchargedQuota 200000 5000
      free = [MiniProtocolNum 8, MiniProtocolNum 18]
      register address t = P.mkEgressRule pools free quota address (const (pure P.Other)) (at t)
      sample label time rules = atomically $ do
        ranks <- mapM ($ at time) rules
        row label [show tier | Rank tier <- ranks]
  atomically $ row "standing-matrix" [show tier | standing <- [P.LocalRoot,P.Partner,P.Other],
        own <- [False,True], held <- [Nothing,Just False,Just True],
        let Rank tier = P.rankFor standing own held]
  kept0 <- atomically (P.rebuild pools [relay "alpha",relay "beta"] owner)
  (one, charge) <- register 1 0
  (two, _) <- register 2 0
  (three, _) <- register 3 0
  atomically $ row "initial-kept" [show kept0]
  sample "new-pools-empty" 0 [one,two,three]
  atomically $ writeTVar fresh (P.Fresh 100)
  sample "fresh-refill" 0 [one,two,three]
  atomically $ do
    rank <- one (at 0)
    charge (at 0) rank (Map.fromList [(MiniProtocolNum 8,100000),(MiniProtocolNum 18,100000)])
  sample "free-burst" 0 [one,two,three]
  atomically $ do
    rank <- one (at 1000000)
    charge (at 1000000) rank (Map.fromList [(MiniProtocolNum 18,5001),(MiniProtocolNum 3,148)])
  sample "fraction-of-credit-remains" 1000000 [one,two,three]
  atomically $ do
    rank <- one (at 1000000)
    charge (at 1000000) rank (Map.singleton (MiniProtocolNum 8) 1)
  sample "shared-credit-consumed" 1000000 [one,two,three]
  kept <- atomically (P.rebuild pools [relay "beta",relay "alpha"]
                        (Map.fromList [(1,[1]),(2,[1]),(3,[0])]))
  atomically $ row "reordered-kept" [show kept]
  sample "reordered-credit" 1000000 [one,two,three]
  atomically $ P.patchIndex pools [(1,[0]),(3,[])]
  sample "patched-owners" 1000000 [one,two,three]
  (stranger, _) <- register 4 0
  sample "locked" 886999999 [stranger]
  atomically $ writeTVar fresh (P.Fresh 110)
  sample "opened-empty" 887000000 [stranger]
  atomically $ writeTVar fresh (P.Fresh 120)
  sample "own-refill" 888000000 [stranger]
  (reconnect, _) <- register 4 888000000
  sample "reconnect" 888000000 [stranger,reconnect]
  let atomicGrant label remapFirst = do
        meter <- newTVarIO (P.Fresh 0)
        policy <- P.newPoolAllowances (pure (P.Allowance 100)) (readTVar meter) 887
        _ <- atomically (P.rebuild policy [relay "alpha",relay "beta"] owner)
        (rank, sink) <- P.mkEgressRule policy free quota 1 (const (pure P.Other)) (at 0)
        (a, _) <- P.mkEgressRule policy free quota 2 (const (pure P.Other)) (at 0)
        (b, _) <- P.mkEgressRule policy free quota 3 (const (pure P.Other)) (at 0)
        bucket <- B.newBucket 1000000 262144 Nothing
        h <- B.registerBearer bucket
        atomically $ B.setRankSource h rank >> writeTVar meter (P.Fresh 6)
        let reindex = atomically $ P.patchIndex policy [(1,[1])]
            grant = B.awaitGrantCharged Nothing 0 0
                      (\now granted -> sink now granted (Map.singleton (MiniProtocolNum 3) 10)) h 10
        (source, Rank tier) <- if remapFirst then reindex >> grant else grant <* reindex
        atomically $ do
          Rank ra <- a (at 0)
          Rank rb <- b (at 0)
          row label [show source,show tier,show ra,show rb]
  atomicGrant "grant-then-reindex" False
  atomicGrant "reindex-then-grant" True
  readTVarIO records
