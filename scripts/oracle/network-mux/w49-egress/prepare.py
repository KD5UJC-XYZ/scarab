#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Prepare a Cabal observer from the three W49 pins. The source trees are read only."""

import argparse
import hashlib
from pathlib import Path
import re
import shutil


def checked(path, expected):
    data = path.read_bytes()
    if hashlib.sha256(data).hexdigest() != expected:
        raise ValueError(f"{path.name} differs from its W49 source")
    return data.decode()


def unique(pattern, source):
    matches = re.findall(pattern, source, re.MULTILINE)
    if len(matches) != 1:
        raise ValueError(f"expected one upstream definition matching {pattern}")
    return matches[0]


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    for name in ["network", "node", "consensus", "output"]:
        parser.add_argument("--" + name, required=True, type=Path)
    parser.add_argument("--pool-rule", action="store_true", help="build the native pool allowance observer as well")
    args = parser.parse_args()
    net = args.network.resolve()
    # Fingerprint relative names and bytes of both complete local Cabal packages and their project.
    # This also checks Cabal flags, the mux's dependencies and the local monoidal-synchronisation.
    files = [net / "cabal.project", *(f for package in ["network-mux", "monoidal-synchronisation"]
            for f in (net / package).rglob("*") if f.is_file())]
    digest = hashlib.sha256()
    for f in sorted(files):
        digest.update(str(f.relative_to(net)).encode() + b"\0" + hashlib.sha256(f.read_bytes()).digest())
    if digest.hexdigest() != "ef861720fd3ddfbb54890bed3ddc8e95b6b551d11490e14f510dd123b3fc5a8a":
        raise ValueError("network-mux, monoidal-synchronisation or cabal.project differs from 7732e7ec")
    cardano = net / "cardano-diffusion/lib/Cardano/Network"
    config = checked(cardano / "Diffusion/Configuration.hs", "3fc8b332f734e7cabb0cca69cf1eb7effba283ad53f1e9e2664d32d03280faea")
    protocols = checked(cardano / "NodeToNode.hs", "42000c3fe0ea3d5f75d300716d959f3646610b6f04ee0bc13a38b2a8c43115eb")
    node = checked(args.node / "cardano-node/src/Cardano/Node/Run.hs", "7f1f2d468f9af28e3ad693f3011d47aead2a037b45a1b2703a2784e50dd4056b")
    notify = checked(args.consensus / "ouroboros-consensus-diffusion/src/ouroboros-consensus-diffusion/Ouroboros/Consensus/Network/LeiosNotify.hs",
                     "1a7b2f58834dc70ceff3911790f33f7a0536e29801ca158ff08c2fa0258c34cd")
    # Compile the actual local laneOf clauses and W49 node override. Their enclosing records
    # pull in node startup, ledger and P2P diffusion; those dependencies are outside this observer.
    lanes = "\n".join(line.strip() for line in config.splitlines() if line.startswith("    laneOf num "))
    if len(lanes.splitlines()) != 3:
        raise ValueError("unexpected Cardano lane function")
    names = ["txSubmissionMiniProtocolNum", "keepAliveMiniProtocolNum", "leiosNotifyMiniProtocolNum"]
    identifiers = [unique(r"^(" + name + r" = (?:Mux\.)?MiniProtocolNum \d+)$",
                          notify if name == names[-1] else protocols) for name in names]
    free = unique(r"Diffusion\.esUnchargedProtocols =\s*(\[[^\]]+\])", node)
    module = """-- Generated exclusively from the three pinned sources by prepare.py.
module PinnedPolicy (laneOf, uncharged) where
import Network.Mux qualified as Mx
import Network.Mux qualified as Mux
import Network.Mux.Types (MiniProtocolNum (..), MiniProtocolDir (..))

"""
    module += ", ".join(names) + " :: MiniProtocolNum\n" + "\n".join(identifiers) + "\n\n"
    module += "laneOf :: MiniProtocolNum -> MiniProtocolDir -> Mx.Lane\n" + lanes + "\n"
    module += "\nuncharged :: MiniProtocolNum -> Bool\nuncharged num = num `elem` " + free + "\n"
    out = args.output.resolve()
    out.mkdir(parents=True, exist_ok=False)
    for f in ["Main.hs", "egress-oracle.cabal"]:
        shutil.copyfile(Path(__file__).with_name(f), out / f)
    if args.pool_rule:
        for source, sha in [
            ("lib/Ouroboros/Network/Diffusion/PoolAllowances.hs", "e0ce70fb8014c87053e3f21957bf47d8273cbc7d2a647bccbf22f37efcaf2aa6"),
            ("api/lib/Ouroboros/Network/PeerSelection/RelayAccessPoint.hs", "faa856efb4b2bc05e98ce1691b74203495baaad48d44c489cbfb7fad06e05403"),
        ]:
            path = net / "ouroboros-network" / source
            checked(path, sha)
            dest = out / source.split("lib/", 1)[1]
            dest.parent.mkdir(parents=True, exist_ok=True)
            shutil.copyfile(path, dest)
        shutil.copyfile(Path(__file__).with_name("PoolRule.hs"), out / "PoolRule.hs")
        with (out / "egress-oracle.cabal").open("a") as cabal:
            cabal.write("""
executable pool-rule-oracle
  main-is: PoolRule.hs
  other-modules: Ouroboros.Network.Diffusion.PoolAllowances, Ouroboros.Network.PeerSelection.RelayAccessPoint
  default-language: Haskell2010
  default-extensions: ImportQualifiedPost
  ghc-options: -Wall -Werror
  build-depends: base, aeson, bytestring, cardano-binary, containers, deepseq, dns, io-classes:{io-classes, strict-stm, si-timers}, io-sim, iproute, network, network-mux, text
""")
    (out / "PinnedPolicy.hs").write_text(module)
    # Take the original secure repository keys and index-states. Build only the observer's dependencies.
    # The two source trees must be visible at these same locations when running Cabal.
    upstream = (net / "cabal.project").read_text()
    project = upstream.split("\npackages:")[0]
    project += f'\npackages: .\n          "{net}/network-mux"\n          "{net}/monoidal-synchronisation"\n'
    options = upstream.split("benchmarks: True", 1)[1]
    (out / "cabal.project").write_text(project + "\ntests: False\nbenchmarks: False\n" + options)


if __name__ == "__main__":
    main()
