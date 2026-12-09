#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Print a Haskell observer of the pinned pure fresh-byte decisions for runghc."""

import argparse
import hashlib
from pathlib import Path


def verified(path, sha):
    raw = path.read_bytes()
    if hashlib.sha256(raw).hexdigest() != sha:
        raise ValueError(f"{path.name} differs from consensus d6856cd1")
    return raw.decode()


def between(source, start, end):
    return source[source.index(start):source.index(end, source.index(start))]


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("consensus", type=Path)
    root = parser.parse_args().consensus / "ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/Leios"
    meter = verified(root / "FreshBytes.hs", "ddc68dc925820ef380d1dcf72f9c0cba5dbe86747c9a135e3426be56a3538808")
    origins = verified(root / "Acquisitions.hs", "4cb73393cf466ba73e010f66010b215a188ce9647fc4e944c3cf03bfa220aee5")
    print("""module Main where
import Cardano.Slotting.Slot (SlotNo(..), WithOrigin(..))
import Cardano.Slotting.Time (RelativeTime(..), diffRelativeTime)
import Data.Maybe.Strict (StrictMaybe(..))
import Data.Time.Clock (NominalDiffTime)
-- WallClock/Types.hs reexports the slotting types and defines this alias.
diffRelTime = diffRelativeTime""")
    print(between(origins, "data AcquiredFrom", "-- | A broadcast"))
    print(between(meter, "freshWindow ::", "-- | The window,"))
    print(between(meter, "adoptedBytes ::", "-- | Add what"))
    print(between(meter, "closureCredit ::", "-- | Add bytes"))
    print("""main :: IO ()
main = do
  let history = [[(SlotNo 3,19,30),(SlotNo 2,20,20),(SlotNo 1,21,10)],
                 [(SlotNo 3,19,900)], [], [(SlotNo 4,18,40),(SlotNo 3,19,30)],
                 [(SlotNo 6,41,60)]]
      step (total, prev) chain = let (added, tip) = adoptedBytes freshWindow prev chain
                                 in (total + added, tip)
  print (map fst (drop 1 (scanl step (0, At (SlotNo 1)) history)))
  let now = RelativeTime 22
      at t = AcquiredFetched (SJust (RelativeTime t))
  print [closureCredit freshWindow now source 33 |
         source <- [AcquiredForged, AcquiredFetched SNothing, at 2, at 1.999999999, at 23]]""")


if __name__ == "__main__":
    main()
