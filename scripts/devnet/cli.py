# SPDX-License-Identifier: Apache-2.0
"""Local devnet: a 3-pool reference cluster plus the Scala node, all in Docker.

    devnet.py up                   create genesis and start the reference cluster
    devnet.py tip [--node N]       reference tip as JSON
    devnet.py follow [--seconds N] run the Scala follower against node1 (logs to the run dir); --reference-build
                                   names the cluster's build to the node (leios-rc-2026w51 for up-dijkstra)
    devnet.py load [--seconds N]   submit randomized ADA transfers between wallets
    devnet.py compare              compare the Scala ledger with the reference at one block
    devnet.py soak [--seconds N]   up + follow + load + periodic compare, then a summary
    devnet.py peercut              up + the Scala node with two peers, one slow then silent mid-sync (issue 130)
    devnet.py inbound-flood        up + the Scala node listening; one address opens silent inbound connections while another connects
    devnet.py governor             up + the Scala node with the three pools as public roots (one through a slow proxy),
                                   targets of 3/3/2 and churn every few seconds: the targets, the churn rounds, the
                                   demotion by the peer metrics, a silent peer lost and coming back (G1.2)
    devnet.py relay [--seconds N]  up + the Scala node as a relay (follows the pools, serves a
                                   Haskell relay) + load through that relay; tips and propagation
    devnet.py pool [--seconds N]   the Scala node as one of the three block-producing pools: it takes
                                   pool 1's keys (pool 1's Haskell node is never started), forges in
                                   its leader slots, and the Haskell pools adopt its blocks; with
                                   --plutus-load also Plutus transactions, each script's verdict
                                   carried into the blocks it forges as their validity flag
    devnet.py kes-rotate [--seconds N]
                                   pool, with the KES key and operational certificate rotated unattended by
                                   scripts/pool/rotate_kes.py (SIGHUP reload): no restart, forging continues, the
                                   certificate counter goes up, the Haskell pools adopt every block
    devnet.py dynamic-forging [--seconds N]
                                   pool, with the credential files moved away and SIGHUP sent (forging stops: no
                                   block in a leader slot, no key written back), then put back and SIGHUP sent again
                                   (forging starts), as cardano-node's dynamic block forging
    devnet.py solo [--seconds N]   the Scala node forges alone on a fresh one-pool network (create-env, magic 42, no
                                   peer, no Haskell node); a genesis-funded ADA transfer goes through its local socket
                                   with cardano-cli and must reach a block it forged (#1630)
    devnet.py ntc [--seconds N]    the Scala node's node-to-client interface against the reference node's:
                                   LocalStateQuery, local ChainSync and LocalTxMonitor byte for byte, `cardano-cli query`, refused transactions
    devnet.py up-eras              reference cluster that walks Byron, Shelley ... Conway
    devnet.py capture-eras         capture the up-eras chain as test fixtures (fixtures/eras)
    devnet.py sample-chain-dep     next to up-eras: the reference's DebugChainDepState answers at chosen tips
    devnet.py assemble-chain-dep   write answers.json of the sampled points that are in the captured chain
    devnet.py up-dijkstra          REFERENCE ONLY: a cluster of the Leios testnet build (rc-2026w51) that starts in
                                   Conway, forks into Dijkstra and includes one Dijkstra transaction; no Scala node
    devnet.py capture-dijkstra     REFERENCE ONLY: capture the up-dijkstra chain as fixtures (fixtures/dijkstra-devnet-w51)
    devnet.py leios-traffic        the up-dijkstra cluster with BLS-registered pools and a load past the ranking block;
                                   requires an endorser block announced, votes and a certifying block on every node's
                                   chain; reference only, unless --follow: then the Scala node follows the cluster too,
                                   and its chain, endorser-block store, log and ledger state are judged
    devnet.py leios-regimes        the leios-traffic cluster with the Scala node as one forging pool, BLS keys
                                   registered in two waves (no quorum possible, then a quorate committee), adaptive
                                   endorsements on and a load soon after Dijkstra starts: no producer may announce an
                                   endorser block while no quorum is possible though ranking blocks overflow, and
                                   the Scala node and the reference producers must announce one once it is quorate
    devnet.py leios-elections      the leios-traffic cluster with the Scala node as one forging and voting pool and
                                   a slot coefficient at which two pools often lead one slot, so elections compete:
                                   no producer, the Scala node included, may vote twice in an election, judged from
                                   every producer's log
    devnet.py e2e [--keep]         up-eras + Scala follower from Origin; assert every era and
                                   era transition was followed with no validation error
    devnet.py refusal-corpus       the reference-refusal corpus (#401): each transaction of `refusalcases` submitted to the
                                   reference over LocalTxSubmission; its complete rejection, the ledger state and UTxO
                                   it was judged against and the genesis go to fixtures/reference/refusals
    devnet.py refused-fixture      write fixtures/devnet/refused-txs.jsonl from a finished
                                   `soak --governance-extended` run directory
    devnet.py oracle               compare the Scala node's epoch-boundary state digests (written by
                                   `e2e --oracle`, `soak --oracle` or `follow --dump-state`) with the
                                   Haskell ledger state db-analyser stores in the reference container
    devnet.py restart              up + follow --db, stop it with SIGTERM (the JVM must exit within 30 s, issue 89),
                                   start it again (it must restore the snapshot, and the files are V9)
    devnet.py faults --seed N      the Scala node as pool 1 next to two Haskell pools, under a seeded schedule of network faults
                                   (tc netem latency and loss, partitions and heals, node crashes and restarts);
                                   convergence, growth, no fatal outcome and rejoin are checked, and the schedule
                                   is written to the run directory (issue 224; the nightly randomized run)
    devnet.py down                 remove containers and the run directory

Run data lives in ${SCARAB_DATA_DIR:-/tmp/scarab}/<name>. The Scala node shares the
reference container's network namespace because the reference nodes bind to loopback.
A command that starts a run first refuses when the data directory's file system has less than
--min-free-gib free, and prints the size of the run directory when it ends.
"""
import argparse
import os
import sys
from .chaindep import assemble, sample
from .cluster import down, tip, up, up_eras
from .compare import compare
from .dijkstra import DEFAULT_FIXTURE as DIJKSTRA_OUT, capture_dijkstra, up_dijkstra
from .follower import follow
from .load import govload, load
from .oracle_cmd import oracle
from .refused_fixture import DEFAULT_OUT, refused_fixture
from .refusalcorpus import BUILDS as REFUSAL_BUILDS, DEFAULT_BUILD as REFUSAL_DEFAULT_BUILD, DEFAULT_OUT as REFUSALS_OUT, refusal_corpus
from .scenarios.faults import faults
from .scenarios.e2e import CONWAY_EPOCHS, capture_eras, e2e
from .scenarios.governor import governor
from .scenarios.ntc import ntc
from .scenarios.peercut import peercut
from .scenarios.inbound_flood import inbound_flood
from .scenarios.leios_traffic import leios_traffic
from .scenarios.leios_regimes import leios_regimes
from .scenarios.leios_elections import leios_elections
from .scenarios.pool_eras import pool_eras
from .scenarios.pool import dynamic_forging_scenario, kes_rotate_scenario, pool
from .scenarios.relay import relay
from .scenarios.peer_sharing import peer_sharing
from .scenarios.restart import restart
from .scenarios.v1context import v1_context
from .scenarios.soak import soak
from .scenarios.solo import solo
from .util import GIB, PLUTUS_VMS, REPO, data_root, free_space_shortfall, human_bytes, tree_size, validate_run_name

# the subcommands that start containers and fill a run directory: the free-space check and the size report apply
RUNS = frozenset({"up", "up-eras", "capture-eras", "up-dijkstra", "capture-dijkstra", "leios-traffic", "leios-regimes", "leios-elections", "e2e", "follow", "soak", "relay", "peer-sharing", "peercut",
                  "inbound-flood", "governor", "ntc", "pool", "pool-eras", "solo", "kes-rotate", "dynamic-forging", "faults", "restart",
                  "v1-context"})
DEFAULT_MIN_FREE_GIB = 5.0
RUN_MARKER = "SCARAB_DEVNET_RUN"


def run_size_line(root, size=tree_size):
    """The line printed when a run ends: the size of its run directory, or that it is gone."""
    measured = size(root)
    return (f"run directory {root}: removed" if measured is None
            else f"run directory {root}: {human_bytes(measured)}")


def run(args, out=sys.stderr, shortfall=free_space_shortfall, size=tree_size, env=os.environ):
    """`args.run(args)`, preceded for a run by the free-space check and followed (also on failure) by the
    size of its run directory on stderr. A `devnet.py` a run starts (its follower, its load) inherits
    `RUN_MARKER` and is neither checked nor measured again."""
    if args.command not in RUNS or env.get(RUN_MARKER):
        return args.run(args)
    root = data_root(args.name)
    low = shortfall(root, int(args.min_free_gib * GIB)) if args.min_free_gib > 0 else None
    if low is not None:
        raise SystemExit(low.message())
    env[RUN_MARKER] = args.name
    try:
        return args.run(args)
    finally:
        print(run_size_line(root, size), file=out, flush=True)


def main():
    p = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    p.add_argument("--name", help="container and run-directory name (default scarab-devnet; scarab-eras for up-eras, capture-eras, e2e; scarab-dijkstra for up-dijkstra, capture-dijkstra; scarab-pool for pool; scarab-solo for solo)")
    p.add_argument("--min-free-gib", type=float, default=DEFAULT_MIN_FREE_GIB,
                   help=f"refuse to start a run when the file system of the run directory has less than this many "
                        f"GiB free (default {DEFAULT_MIN_FREE_GIB:g}; 0 skips the check)")
    scala_options = argparse.ArgumentParser(add_help=False)
    scala_options.add_argument("--scala-cpus", type=float, default=2,
                               help="CPUs of the Scala node's container (default 2; 1 shows how it behaves when the host is short of CPU)")
    scala_options.add_argument("--max-starvation-warnings", type=int, default=None,
                               help="fail when the Scala node logged more cats-effect CPU-starvation warnings than this "
                                    "(default: only report them)")
    scala_options.add_argument("--reference-build", metavar="BUILD",
                               help="the cardano-node build the Scala node mirrors, passed on as the node's own "
                                    "`follow --reference-build` (the node checks the value; without the flag, the "
                                    "node's default): the build the cluster's reference runs, as 11.2 with "
                                    "--node-image of cardano-node 11.2.4, or leios-rc-2026w51 for an `up-dijkstra` "
                                    "cluster, with --db for its endorser-block store")
    sub = p.add_subparsers(dest="command", required=True)
    u = sub.add_parser("up", help="create genesis and start the 3-pool reference cluster")
    u.add_argument("--node-image", action="append", metavar="[N=]IMAGE",
                   help="pool N (every pool without N=) runs the cardano-node of IMAGE, a reference image of "
                        "scripts/prepare_reference_image.py, and a cardano-cli on the PATH that reads pool N's socket "
                        "runs IMAGE's; genesis, configuration, cardano-testnet and its own CARDANO_CLI stay the "
                        "reference image's (repeatable)")
    u.set_defaults(run=up)
    def eras_options():
        # a fresh parser each time: `set_defaults` of the e2e subparser would otherwise change the shared
        # actions' defaults and turn the plain up-eras defaults into the e2e ones
        eras = argparse.ArgumentParser(add_help=False)
        eras.add_argument("--epoch-length", type=int, default=500, help="slots per epoch")
        eras.add_argument("--active-slots-coeff", type=float, default=0.2, help="Praos active slot coefficient f")
        eras.add_argument("--byron-epochs", type=int, default=1, help="epochs spent in Byron")
        eras.add_argument("--byron-slot-ms", type=int, default=1000, help="Byron slot length in milliseconds")
        eras.add_argument("--stall-seconds", type=int, default=90, help="fail when the chain does not grow for this long")
        eras.add_argument("--shelley-epochs", type=int, default=1,
                           help="epochs at protocol 2 (the fixture cluster has 1; e2e uses 3 so pre-Allegra rewards pay out)")
        eras.add_argument("--min-utxo-value", type=int, default=0,
                           help="Shelley genesis minUTxOValue (0 in the fixture cluster; e2e uses 1 ada)")
        eras.add_argument("--pool-margin", default="0",
                           help="margin of the three pools (0 in the fixture cluster; e2e uses 0.1)")
        eras.add_argument("--cross-rewards", action="store_true",
                           help="register the pools so reward accounts also delegate to other pools (e2e does)")
        return eras
    pe = sub.add_parser("pool-eras", parents=[eras_options(), scala_options],
                        help="start in Shelley and check Scala-forged blocks on a Haskell pool's chain by era")
    pe.add_argument("--check-era", choices=["shelley", "allegra", "mary", "alonzo", "babbage", "conway"],
                    action="append", help="require adopted blocks in this era (repeatable; default: Shelley..Babbage)")
    pe.add_argument("--plutus-vm", choices=PLUTUS_VMS,
                    help="Plutus evaluator for the Scala pool (`--plutus-vm`); with `scalus`, first asserts "
                         "that the shipping `Main` CLI refuses `--forge`, then runs the devnet-only test entry "
                         "point `DevnetScalusForgeMain`")
    pe.set_defaults(run=pool_eras, byron_epochs=0)
    ue = sub.add_parser("up-eras", parents=[eras_options()],
                        help="start in Byron and walk Shelley..Conway (one epoch per era step)")
    ue.add_argument("--final-era", choices=["shelley", "allegra", "mary", "alonzo", "babbage"],
                    help="stop walking in this era: no later hard fork is configured or proposed")
    ue.set_defaults(run=up_eras)
    ce = sub.add_parser("capture-eras", help="capture the running up-eras chain as fixtures")
    ce.add_argument("--out", default=str(REPO / "fixtures/eras"), help="fixture directory")
    ce.add_argument("--conway-blocks", type=int, default=3, help="Conway blocks to capture")
    ce.set_defaults(run=capture_eras)
    ud = sub.add_parser("up-dijkstra", help="REFERENCE ONLY (Scarab cannot follow Dijkstra yet): a Leios-build "
                        "cluster from Conway into Dijkstra with one Dijkstra transaction")
    ud.add_argument("--pools", type=int, default=3, help="block-producing reference pools")
    ud.add_argument("--epoch-length", type=int, default=200, help="slots per epoch")
    ud.add_argument("--slot-length", type=float, default=0.1, help="slot length in seconds")
    ud.add_argument("--active-slots-coeff", type=float, default=0.2, help="Praos active slot coefficient f")
    ud.add_argument("--security-param", type=int, default=5, help="security parameter k")
    ud.add_argument("--dijkstra-epoch", type=int, default=1, help="TestDijkstraHardForkAtEpoch (at least 1)")
    ud.add_argument("--genesis-protocol-major", type=int, default=12,
                    help="protocol major of the Shelley genesis, kept into Dijkstra (12 as on the Leios testnet)")
    ud.add_argument("--blocks-after", type=int, default=3,
                    help="blocks past the Dijkstra transaction's that must be immutable before it returns")
    ud.add_argument("--stall-seconds", type=int, default=60, help="fail when the chain does not grow for this long")
    ud.add_argument("--timeout", type=int, default=900, help="overall time limit in seconds")
    ud.add_argument("--conway-only", action="store_true",
                    help="return once the cluster forges Conway blocks, before Dijkstra (with a late --dijkstra-epoch, "
                         "a Leios-build Conway cluster for refusal-corpus --reference-build leios-rc-2026w51)")
    ud.set_defaults(run=up_dijkstra)
    cd = sub.add_parser("capture-dijkstra", help="REFERENCE ONLY: capture the running up-dijkstra chain as fixtures")
    cd.add_argument("--out", default=str(DIJKSTRA_OUT), help="fixture directory")
    cd.add_argument("--blocks-after", type=int, default=3, help="blocks kept past the Dijkstra transaction's")
    cd.set_defaults(run=capture_dijkstra)
    lt = sub.add_parser("leios-traffic",
                        help="a Leios-build cluster whose BLS-registered pools announce, vote on and certify endorser "
                             "blocks under a load past the ranking block; reference only unless --follow")
    lt.add_argument("--node-image", metavar="IMAGE",
                    help="every pool runs the cardano-node, and the scenario the cardano-cli, of IMAGE, a reference image "
                         "of scripts/prepare_reference_image.py for a release that knows Leios (12.0.0); the genesis "
                         "files and configuration stay the Leios image's, and --follow mirrors that release's build")
    lt.add_argument("--pools", type=int, default=5, help="block-producing reference pools, each with a BLS key "
                    "(any four of five equal pools reach the 0.75 quorum)")
    lt.add_argument("--undelegated-pool", action="store_true",
                    help="also register a pool with a BLS key that nobody delegates to and no node runs: the Leios build "
                         "seats it on the committee, cardano-node 12.0.0 does not (GetLeiosCommittee, with --follow)")
    lt.add_argument("--epoch-length", type=int, default=800, help="slots per epoch (twice 4k/f)")
    lt.add_argument("--slot-length", type=float, default=0.1,
                    help="slot length in seconds; the Leios periods are the testnet's scaled by it")
    lt.add_argument("--active-slots-coeff", type=float, default=0.05, help="Praos active slot coefficient f (the testnet's)")
    lt.add_argument("--security-param", type=int, default=5, help="security parameter k")
    lt.add_argument("--dijkstra-epoch", type=int, default=1, help="TestDijkstraHardForkAtEpoch (at least 1)")
    lt.add_argument("--genesis-protocol-major", type=int, default=12, help="protocol major of the Shelley genesis")
    lt.add_argument("--min-offer-lead", type=int, default=2,
                    help="LeiosMinOfferLead in slots, written to the cluster's configuration for images before "
                         "rc-2026w49; the rc-2026w49 nodes and the Scala node read no such key")
    lt.add_argument("--load-txs", type=int, default=400, help="padded load transactions built before the load")
    lt.add_argument("--load-tx-bytes", type=int, default=14000, help="the size of a load transaction, about")
    lt.add_argument("--overflow", type=float, default=1.5,
                    help="the mempool the load keeps, as a multiple of the ranking block's transaction bytes")
    lt.add_argument("--certificates", type=int, default=1,
                    help="certifying blocks the nodes' logs must show forged before the load stops")
    lt.add_argument("--check-seconds", type=float, default=10, help="seconds between looks at the nodes' logs")
    lt.add_argument("--timeout", type=int, default=1500, help="overall time limit in seconds")
    lt.add_argument("--cpus", type=int, default=6, help="CPUs of the reference container")
    lt.add_argument("--memory", default="12g", help="memory of the reference container")
    lt.add_argument("--work-size", default="4g", help="size of the reference container's /work tmpfs")
    lt.add_argument("--follow", action="store_true",
                    help="the Scala node follows the cluster (--reference-build leios, --db, --local-socket) "
                         "and is judged against it: its chain, the closures of the certified endorser blocks in its "
                         "store, its log and the same-point ledger state")
    lt.add_argument("--follow-node", type=int, default=1, help="with --follow: the reference node it follows")
    lt.add_argument("--scala-cpus", type=float, default=2, help="with --follow: CPUs of the Scala node's container")
    lt.add_argument("--follow-catch-up", type=int, default=300,
                    help="with --follow: seconds the follower may take to reach the block the reference nodes are "
                         "waited for once the load stops")
    lt.add_argument("--follow-vote", type=int, metavar="POOL",
                    help="with --follow: the follower also votes as pool POOL, with that pool's throwaway keys of the "
                         "run (`--forge --start-as-non-producing-node --shelley-bls-key`), and listens for the "
                         "reference nodes, which dial it; pool POOL's reference node runs without its BLS key, so "
                         "the follower is that seat's only voter; the judge requires a vote of the follower acquired "
                         "by a reference node")
    lt.add_argument("--quiet-pool", type=int, action="append", default=[], metavar="POOL",
                    help="with --follow-vote: pool POOL's reference node also runs without its BLS key (repeatable), "
                         "so that a quorum needs the follower's seat and every certificate must count it")
    lt.add_argument("--follow-forge", type=int, metavar="POOL",
                    help="with --follow: the follower is pool POOL, forging and voting with that pool's throwaway "
                         "keys of the run (`--forge --shelley-bls-key`), and pool POOL's reference node is not "
                         "started; the reference nodes dial it, and the judge requires its ranking blocks, endorser "
                         "blocks, votes and certifying blocks on every reference node's chain")
    lt.add_argument("--forge-seconds", type=float,
                    help="with --follow-forge: the longest the load runs, in seconds and within --timeout, for the "
                         "follower's chain to keep a certifying block it forged and one that certifies an endorser "
                         "block of its own (default: until --timeout, which leaves the judge no time, so the run "
                         "is incomplete); the judge then decides on what there is")
    lt.add_argument("--follow-restart", action="store_true",
                    help="with --follow: once a certifying block a reference node forged is on the follower's chain "
                         "within k blocks of its tip, stop the follower, remove its endorser-block store and start it "
                         "again on its database, so that its start resumes a certifying block whose closure it does "
                         "not hold (#1566); the judge then also requires the start to have parked it (volatileResumed "
                         "dropped), forgotten the certifying blocks it did not select (forgotLeiosCertBlocks) and "
                         "fetched the closures of those blocks again, and the follower to reach the cluster's chain")
    lt.add_argument("--snapshot-restart", action="store_true",
                    help="with --follow, also with --follow-vote or --follow-forge: during the load, stop the follower "
                         "and start it again on its database, its endorser-block store included, once it holds the closure "
                         "of an endorser block its chain certifies; a forging one is stopped once its chain has also "
                         "kept an announcing and a certifying block it forged, and the load runs until it forges again; "
                         "the judge then requires a snapshot of a Dijkstra state restored, the chain resumed whole, "
                         "the endorser blocks kept and not fetched again, and blocks followed, and forged, after the "
                         "restart")
    lt.add_argument("--egress-poll-interval", type=float, metavar="SECONDS",
                    help="EgressPollInterval of every node's configuration (absent by default, which is 0)")
    lt.add_argument("--keep", action="store_true",
                    help="keep the reference container and its nodes' databases (in its tmpfs) after the run, for a "
                         "later step such as a snapshot export or import against them; the run still stops every "
                         "node, however it ends, so start a node again to query it; with --follow the follower's "
                         "database stays in the run directory; `devnet.py --name <name> down` removes them (the "
                         "default name is scarab-leios)")
    lt.set_defaults(run=leios_traffic)
    lr = sub.add_parser("leios-regimes",
                        help="the leios-traffic cluster with the Scala node as one forging pool, driven through a "
                             "committee that cannot reach a quorum, then a quorate one, under adaptive endorsements "
                             "and a load past the ranking block; judged from every producer's log")
    lr.add_argument("--pools", type=int, default=5, help="block-producing pools of equal stake, the Scala node's among them")
    lr.add_argument("--forger", type=int, default=2, help="the pool the Scala node is, forging and voting with its "
                    "throwaway keys of the run; its reference node is not started (2..pools)")
    lr.add_argument("--keyed-early", type=int, action="append", default=[], metavar="POOL",
                    help="a pool whose BLS key is registered when the chain enters Dijkstra (repeatable; default "
                         "pool 1 and --forger); every other pool's is registered one epoch later. The early pools' "
                         "stake must stay below leiosQuorumStakeThreshold")
    lr.add_argument("--adaptive-endorsements", choices=["on", "off"], default="on",
                    help="LeiosAdaptiveEndorsements.Enabled of the nodes' configuration (on, as the testnet's)")
    lr.add_argument("--epoch-length", type=int, default=800, help="slots per epoch (twice 4k/f)")
    lr.add_argument("--slot-length", type=float, default=0.1,
                    help="slot length in seconds; the Leios periods are the testnet's scaled by it")
    lr.add_argument("--active-slots-coeff", type=float, default=0.05, help="Praos active slot coefficient f (the testnet's)")
    lr.add_argument("--security-param", type=int, default=5, help="security parameter k")
    lr.add_argument("--dijkstra-epoch", type=int, default=1, help="TestDijkstraHardForkAtEpoch (at least 1)")
    lr.add_argument("--genesis-protocol-major", type=int, default=12, help="protocol major of the Shelley genesis")
    lr.add_argument("--min-offer-lead", type=int, default=None,
                    help="LeiosMinOfferLead in slots, written to the cluster's configuration only when given: the "
                         "rc-2026w49 nodes and the Scala node read no such key, and a build that still reads it "
                         "takes 3,600 slots without it, as on the public Leios testnet (#1678)")
    lr.add_argument("--diffusion-seconds", type=float, default=90,
                    help="once both sides announced while quorate, the longest the run waits for a reference node "
                         "to certify an endorser block Scarab announced then")
    lr.add_argument("--load-txs", type=int, default=2400,
                    help="padded load transactions built before the load, enough to last into the quorate epochs")
    lr.add_argument("--load-tx-bytes", type=int, default=14000, help="the size of a load transaction, about")
    lr.add_argument("--build-parallelism", type=int, default=6, help="loops that build the load transactions at once")
    lr.add_argument("--overflow", type=float, default=1.75,
                    help="the mempool the load keeps, as a multiple of the ranking block's transaction bytes: under "
                         "the two ranking blocks a mempool holds while no quorum is possible")
    lr.add_argument("--check-seconds", type=float, default=15, help="seconds between looks at the nodes' logs")
    lr.add_argument("--timeout", type=int, default=1500, help="overall time limit in seconds")
    lr.add_argument("--cpus", type=int, default=6, help="CPUs of the reference container")
    lr.add_argument("--memory", default="12g", help="memory of the reference container")
    lr.add_argument("--work-size", default="4g", help="size of the reference container's /work tmpfs")
    lr.add_argument("--scala-cpus", type=float, default=2, help="CPUs of the Scala node's container")
    lr.add_argument("--rejudge", metavar="RUN_DIR",
                    help="start no devnet: judge again the logs a finished run left in RUN_DIR (its regimes.json, "
                         "node<N>.log and follower.jsonl) and print the verdict")
    lr.set_defaults(run=leios_regimes)
    le = sub.add_parser("leios-elections",
                        help="the leios-traffic cluster with the Scala node as one forging and voting pool, at a slot "
                             "coefficient at which elections compete; no producer may vote twice in an election, "
                             "judged from every producer's log")
    le.add_argument("--pools", type=int, default=5, help="block-producing pools of equal stake, the Scala node's among them")
    le.add_argument("--forger", type=int, default=2, help="the pool the Scala node is, forging and voting with its "
                    "throwaway keys of the run; its reference node is not started (2..pools)")
    le.add_argument("--epoch-length", type=int, default=800, help="slots per epoch (at least 4k/f)")
    le.add_argument("--slot-length", type=float, default=0.1,
                    help="slot length in seconds; the Leios periods are the testnet's scaled by it")
    le.add_argument("--active-slots-coeff", type=float, default=0.2,
                    help="Praos active slot coefficient f: four times the testnet's, so that two of five pools lead "
                         "about one slot in sixty")
    le.add_argument("--security-param", type=int, default=10,
                    help="security parameter k: 10, so that the forecast range 3k/f stays 150 slots at f 0.2")
    le.add_argument("--dijkstra-epoch", type=int, default=1, help="TestDijkstraHardForkAtEpoch (at least 1)")
    le.add_argument("--genesis-protocol-major", type=int, default=12, help="protocol major of the Shelley genesis")
    le.add_argument("--min-offer-lead", type=int, default=2,
                    help="LeiosMinOfferLead in slots: below the immutable tip's lag of about k/f slots")
    le.add_argument("--load-txs", type=int, default=2000, help="padded load transactions built before the load")
    le.add_argument("--load-tx-bytes", type=int, default=14000, help="the size of a load transaction, about")
    le.add_argument("--overflow", type=float, default=1.5,
                    help="the mempool the load keeps, as a multiple of the ranking block's transaction bytes")
    le.add_argument("--certificates", type=int, default=3,
                    help="certifying blocks the nodes' logs must show forged before the load stops")
    le.add_argument("--check-seconds", type=float, default=10, help="seconds between looks at the nodes' logs")
    le.add_argument("--timeout", type=int, default=1500, help="overall time limit in seconds")
    le.add_argument("--stall-seconds", type=int, default=60, help="fail when the chain does not grow for this long")
    le.add_argument("--cpus", type=int, default=6, help="CPUs of the reference container")
    le.add_argument("--memory", default="12g", help="memory of the reference container")
    le.add_argument("--work-size", default="4g", help="size of the reference container's /work tmpfs")
    le.add_argument("--scala-cpus", type=float, default=2, help="CPUs of the Scala node's container")
    le.add_argument("--follow-catch-up", type=int, default=300,
                    help="seconds the follower may take to reach the block the reference nodes are waited for once "
                         "the load stops")
    le.add_argument("--rejudge", metavar="RUN_DIR",
                    help="start no devnet: judge again the logs a finished run left in RUN_DIR (node<N>.log and "
                         "follower.jsonl) and print the verdict")
    le.set_defaults(run=leios_elections)
    sc = sub.add_parser("sample-chain-dep", help="next to up-eras: record the reference's DebugChainDepState answers at chosen tips")
    sc.add_argument("--out", required=True, help="JSON file of the recorded points")
    sc.add_argument("--interval", type=float, default=0.8, help="seconds between acquires")
    sc.add_argument("--spacing", type=int, default=100, help="slots between kept points inside an epoch")
    sc.add_argument("--dense-per-epoch", type=int, default=6,
                    help="tips kept while the clock is in an epoch the tip has not entered (after a hard fork, before the first block of the new era)")
    sc.add_argument("--byron-epochs", type=int, default=1, help="Byron epochs of the cluster (as up-eras)")
    sc.add_argument("--until-epoch", type=int, default=9, help="stop when the tip reaches this epoch")
    sc.add_argument("--timeout", type=int, default=1800, help="overall time limit in seconds")
    sc.set_defaults(run=sample)
    ac = sub.add_parser("assemble-chain-dep", help="write answers.json: the sampled points whose block is in a capture-eras chain")
    ac.add_argument("--points", required=True, help="the --out file of sample-chain-dep")
    ac.add_argument("--out", default=str(REPO / "fixtures/chain-dep"), help="the capture-eras directory (blocks.hex); answers.json goes here")
    ac.set_defaults(run=assemble)
    e2 = sub.add_parser("e2e", parents=[eras_options(), scala_options],
                        help="up-eras, follow from Origin, assert every era and transition")
    e2.add_argument("--timeout", type=int, default=1500, help="overall time limit in seconds")
    e2.add_argument("--until-epoch", type=int,
                    help=f"Conway epoch to reach (default: first Conway epoch + {CONWAY_EPOCHS})")
    e2.add_argument("--keep", action="store_true", help="leave the cluster running")
    e2.add_argument("--no-load", action="store_true", help="no era-specific transactions (blocks only)")
    e2.add_argument("--no-compare", action="store_true", help="skip the per-era ledger comparisons")
    e2.add_argument("--min-comparisons", type=int, default=3,
                    help="matched ledger comparisons required in each Shelley-based era")
    e2.add_argument("--oracle", action="store_true",
                    help="the follower writes a state digest at every epoch boundary; afterwards db-analyser "
                         "states of the reference node are compared with them (needs a reference container still up); "
                         "a --reference-build 11.2 needs --analyser, and a build without an analyser is refused")
    e2.add_argument("--plutus-vm", action="append", choices=PLUTUS_VMS, dest="plutus_vms",
                    help="Plutus evaluator to run (`--plutus-vm` of the node); repeatable to run one follower per "
                         "evaluator in the same cluster and cross-check them against each other")
    e2.add_argument("--node-image", action="append", metavar="[N=]IMAGE",
                    help="pool N (every pool without N=) runs the cardano-node of IMAGE, as with up --node-image; pool 1, "
                         "which the Scala node follows, has to run the build of --reference-build; 11.1.3 and the 11.2 "
                         "releases only")
    e2.set_defaults(run=e2e, shelley_epochs=3, min_utxo_value=1_000_000, pool_margin="0.1", cross_rewards=True)
    t = sub.add_parser("tip", help="print the reference tip as JSON")
    t.add_argument("--node", type=int, default=1, help="reference node 1..3")
    t.set_defaults(run=tip)
    f = sub.add_parser("follow", parents=[scala_options], help="run the Scala follower against a reference node (logs to the run dir)")
    f.add_argument("--seconds", type=int, help="stop after this long (default: until killed)")
    f.add_argument("--node", type=int, default=1, help="reference node the follower connects to")
    f.add_argument("--trust-node", action="store_true",
                   help="use the selected reference node as a trusted local root in this private devnet")
    f.add_argument("--dump-state", action="store_true",
                   help="write a ledger-state digest at every epoch boundary to <run dir>/dump (for `oracle`)")
    f.add_argument("--local-socket", action="store_true",
                   help="open a node-to-client socket in the run dir (`scala-sock/node.socket`), for same-point "
                        "ledger-state comparisons")
    f.add_argument("--plutus-vm", choices=PLUTUS_VMS,
                   help="Plutus evaluator passed to the node (`--plutus-vm`)")
    f.add_argument("--instance", choices=PLUTUS_VMS,
                   help="run as a keyed follower (`<name>-scala-<instance>`, ports and directories of its own) "
                        "so several followers can share a cluster")
    f.add_argument("--db", action="store_true",
                   help="keep the follower's chain database in the run directory (<run dir>/db), snapshots at each "
                        "epoch boundary, so that a second `follow --db` restarts from the snapshot")
    f.add_argument("--snapshot-every", help="with --db: the snapshot interval of the node (default 1epochs in the harness, to exercise snapshots and restarts; the node itself defaults to the reference policy)")
    f.add_argument("--classes", help="run the classes of an earlier build (the `classes` directory of another run) "
                                     "instead of the checkout's, to write a database in an older format "
                                     "(the environment variable SCARAB_FOLLOW_CLASSES does the same for the followers "
                                     "that other scenarios start, as `e2e --oracle`)")
    f.add_argument("--listen", metavar="HOST:PORT", help="accept node-to-node connections at this address")
    f.add_argument("--voter-keys", metavar="DIR",
                   help="a directory of a pool's `vrf.skey`, `kes.skey`, `opcert.cert` and `bls.skey`: the follower "
                        "is given them with --forge and --start-as-non-producing-node, so it votes with the BLS key "
                        "and forges nothing")
    f.add_argument("--voter-forges", action="store_true",
                   help="with --voter-keys: start forging at once (no --start-as-non-producing-node)")
    f.set_defaults(run=follow)
    ld = sub.add_parser("load", help="submit randomized ADA transfers, staking and certificates")
    ld.add_argument("--seconds", type=int, help="stop after this long (default: until killed)")
    ld.add_argument("--wallets", type=int, default=10, help="number of load wallets")
    ld.add_argument("--stakers", type=int, default=4, help="wallets that take part in staking actions")
    ld.add_argument("--stake-rate", type=float, default=0.3, help="share of iterations that submit a staking action")
    ld.add_argument("--interval", type=float, default=0.5, help="pause between transactions in seconds")
    ld.add_argument("--seed", type=int, default=1, help="random seed of the load")
    ld.add_argument("--max-out", type=int, default=200, help="largest output in ADA")
    ld.add_argument("--min-balance", type=int, default=300_000_000, help="minimum lovelace a wallet needs to be used as a sender")
    ld.add_argument("--fresh-wallets-only", action="store_true", help="skip the genesis utxo-keys wallets")
    ld.add_argument("--stats-every", type=int, default=20, help="print the running totals every N transactions")
    ld.add_argument("--socket", help="node socket (inside the reference container) to build and submit through")
    ld.add_argument("--mode", choices=["sequential", "parallel"], default="sequential",
                    help="sequential: one transaction at a time, each wallet waiting for its last to be confirmed; "
                         "parallel: bursts of independent transfers submitted at once")
    ld.add_argument("--burst-size", type=int, default=30, help="parallel: transactions per burst")
    ld.add_argument("--bursts", type=int, help="parallel: number of bursts (default: until --seconds or killed)")
    ld.add_argument("--burst-amount", type=int, default=5, help="parallel: ADA each burst transaction moves")
    ld.add_argument("--burst-parallelism", type=int, default=8,
                    help="parallel: submissions in flight at once (the node's local socket refuses many more)")
    ld.set_defaults(run=load)
    gl = sub.add_parser("govload", help="Conway governance and Plutus scenarios on a Conway-only cluster")
    gl.add_argument("--seconds", type=int, help="stop after this long (default: until killed)")
    gl.add_argument("--extended", action="store_true",
                    help="also run the extended scenarios of govextra.py (SPO default votes, committee rules, "
                         "script accounts and DReps, protocol-11 rules)")
    gl.set_defaults(run=govload)
    sub.add_parser("compare", help="compare the Scala ledger with the reference at one block").set_defaults(run=compare)
    sk = sub.add_parser("soak", parents=[scala_options], help="up + follow + load + periodic compare, then a summary")
    sk.add_argument("--seconds", type=int, default=600, help="load phase length")
    sk.add_argument("--every", type=int, default=20, help="seconds between ledger comparisons")
    sk.add_argument("--seed", type=int, default=1, help="random seed of the load")
    sk.add_argument("--governance-extended", action="store_true",
                    help="the governance load also runs the extended scenarios (about 16 epochs of 500 slots; use --seconds 900)")
    sk.add_argument("--oracle", action="store_true",
                    help="follower writes epoch-boundary state digests; compared with db-analyser at the end; needs "
                         "--analyser with --reference-build 11.2 or 12.0, is refused for a build without an analyser, "
                         "and when pool 1 does not run a node of that build")
    sk.add_argument("--node-image", action="append", metavar="[N=]IMAGE",
                    help="pool N (every pool without N=) runs the cardano-node of IMAGE, as with up --node-image")
    sk.set_defaults(run=soak)
    rl = sub.add_parser("relay", parents=[scala_options], help="Scala node as a relay serving a Haskell relay; load through the relay")
    rl.add_argument("--seconds", type=int, default=300, help="load phase length")
    rl.add_argument("--every", type=int, default=5, help="seconds between tip samples")
    rl.add_argument("--seed", type=int, default=1, help="random seed of the load")
    rl.add_argument("--interval", type=float, default=0.5, help="load generator pause between transactions")
    rl.add_argument("--peers", type=int, default=3, help="reference nodes the Scala node follows")
    rl.add_argument("--sync-timeout", type=int, default=240, help="seconds the Scala node may take to catch up")
    rl.add_argument("--relay-after-blocks", type=int, default=30,
                    help="start the Haskell relay once the Scala node has applied this many blocks")
    rl.add_argument("--min-epochs", type=int, default=4, help="epochs the run must cover")
    rl.add_argument("--relay-mode", choices=["InitiatorAndResponder", "InitiatorOnly"], default="InitiatorAndResponder",
                    help="diffusion mode of the Haskell relay")
    rl.add_argument("--no-peer-sharing", dest="peer_sharing", action="store_false",
                    help="leave PeerSharing off for the Scala node (it is on, as it is for the Haskell relay)")
    rl.add_argument("--max-ntn-version", type=int, choices=[15, 16], default=15,
                    help="highest node-to-node version the Scala node and the Haskell relay offer. 15 is the reference's "
                         "default (latestReleasedNodeVersion of cardano-node 11.1.3); 16 turns ExperimentalProtocolsEnabled on "
                         "in both configurations, which is how the reference offers it")
    rl.add_argument("--tx-submission-logic", choices=["V1", "V2"], default=None,
                    help="TxSubmissionLogicVersion of every reference node (the pools and the Haskell relay), with their "
                         "inbound TxSubmission2 traces at Debug; unset leaves the cluster's configuration as written")
    rl.add_argument("--node-image", action="append", metavar="[N=]IMAGE",
                    help="pool N (every pool without N=) runs the cardano-node of IMAGE, as with up --node-image; the "
                         "Haskell relay runs pool 1's")
    rl.add_argument("--keep", action="store_true", help="leave the cluster running")
    rl.add_argument("--keep-data", action="store_true", help="keep the run directory")
    rl.set_defaults(run=relay)
    ps = sub.add_parser("peer-sharing", parents=[scala_options],
                        help="bounded private two-way PeerSharing governor proof with one configured local root")
    ps.add_argument("--timeout", type=int, default=420, help="seconds after activation setup (default420; includes300s activation)")
    ps.set_defaults(run=peer_sharing, relay_mode="InitiatorAndResponder", peer_sharing=True, max_ntn_version=15)
    pc = sub.add_parser("peercut", parents=[scala_options],
                        help="Scala node with two upstream peers, one slow and then silent mid-sync; it must reach the tip (issue 130)")
    pc.add_argument("--backlog-blocks", type=int, default=150,
                    help="let the pools grow to this block before the Scala node starts, so it has a backlog to sync")
    pc.add_argument("--backlog-timeout", type=int, default=900, help="seconds the cluster may take to grow the backlog")
    pc.add_argument("--cut-after-blocks", type=int, default=30, help="silence the slow peer once the node has applied this many blocks")
    pc.add_argument("--delay", type=float, default=0.1, help="seconds the slow peer's proxy holds every chunk")
    pc.add_argument("--sync-timeout", type=int, default=240, help="seconds the node may take to reach the tip after the cut")
    pc.add_argument("--follow-seconds", type=int, default=30, help="seconds the node must keep extending at the tip")
    pc.add_argument("--stall-minutes", type=int, default=1, help="the node's --stall-minutes")
    pc.add_argument("--keep", action="store_true", help="leave the cluster running")
    pc.set_defaults(run=peercut)
    fl = sub.add_parser("inbound-flood", parents=[scala_options],
                        help="one address opens more silent inbound connections than the limit while another peer connects")
    fl.add_argument("--connections", type=int, default=64, help="connections the flooding address opens")
    fl.add_argument("--backlog-timeout", type=int, default=300, help="seconds the cluster may take to produce its first blocks")
    fl.add_argument("--keep", action="store_true", help="leave the cluster running")
    fl.set_defaults(run=inbound_flood)
    gv = sub.add_parser("governor", parents=[scala_options],
                        help="the peer governor with churn and the peer metrics against the three pools (G1.2)")
    gv.add_argument("--backlog-blocks", type=int, default=60, help="let the pools grow to this block before the Scala node starts")
    gv.add_argument("--backlog-timeout", type=int, default=900, help="seconds the cluster may take to grow the backlog")
    gv.add_argument("--delay", type=float, default=0.4, help="seconds the slow peer's proxy holds every chunk")
    gv.add_argument("--churn-interval", type=int, default=12, help="the node's --churn-interval in seconds")
    gv.add_argument("--rounds", type=int, default=5, help="churn rounds the run must show")
    gv.add_argument("--silent-timeout", type=int, default=420, help="seconds the node may take to lose the silent peer")
    gv.add_argument("--follow-seconds", type=int, default=20, help="seconds the node must keep extending after losing it")
    gv.add_argument("--backoff-timeout", type=int, default=300, help="seconds the lost peer may take to come back once released")
    gv.add_argument("--stall-minutes", type=int, default=10, help="the node's --stall-minutes")
    gv.add_argument("--keep", action="store_true", help="leave the cluster running")
    gv.set_defaults(run=governor)
    nt = sub.add_parser("ntc", parents=[scala_options], help="node-to-client: LocalStateQuery, local ChainSync, LocalTxMonitor and transaction rejections against the reference")
    nt.add_argument("--node-image", action="append", metavar="[N=]IMAGE",
                    help="pool N (every pool without N=) runs the cardano-node of IMAGE, as with up --node-image")
    nt.add_argument("--seconds", type=int, default=240, help="length of the LocalStateQuery comparison phase (with load)")
    nt.add_argument("--warmup", type=int, default=60, help="seconds of load before the first comparison round")
    nt.add_argument("--every", type=int, default=10, help="seconds between comparison rounds")
    nt.add_argument("--seed", type=int, default=1, help="random seed of the load")
    nt.add_argument("--chain-sync-blocks", type=int, default=60, help="blocks followed from Origin on both sockets")
    nt.add_argument("--monitor-burst", type=int, default=4, help="chained transactions per LocalTxMonitor burst")
    nt.set_defaults(run=ntc)
    def pool_flags(pl):
        pl.add_argument("--seconds", type=int, default=480, help="load phase length")
        pl.add_argument("--pool", type=int, choices=[1, 2, 3], default=1, help="the pool whose keys the Scala node takes")
        pl.add_argument("--every", type=int, default=5, help="seconds between tip samples")
        pl.add_argument("--compare-every", type=int, default=30, help="seconds between ledger comparisons")
        pl.add_argument("--epoch-length", type=int, default=500, help="slots per epoch")
        pl.add_argument("--start-delay", type=int, default=15, help="seconds from now to the system start")
        pl.add_argument("--byron-start-offset", type=int, default=0,
                        help="seconds the Byron genesis' startTime (the reference's clock) is set off the Shelley systemStart")
        pl.add_argument("--seed", type=int, default=1, help="random seed of the load")
        pl.add_argument("--interval", type=float, default=0.5, help="load generator pause between transactions")
        pl.add_argument("--min-comparisons", type=int, default=5, help="matched ledger comparisons required")
        pl.add_argument("--scala-flags", default="", help="extra flags for the Scala node, e.g. '--read-ahead 64' (to compare builds or settings)")
        pl.add_argument("--plutus-load", action="store_true",
                        help="beside the payment load, rounds of Plutus V1 and V2 transactions (scripts/devnet/eraplutus.py): "
                             "scripts that succeed, scripts that fail submitted with the validity flag false, and both "
                             "with the opposite flag, which the reference and the Scala node must refuse; the run then "
                             "requires a Scala-forged block with each of the first two and every flag on the chain right")
        pl.add_argument("--observability", type=int, choices=[1, 2, 3], metavar="TIER",
                        help="hold the Scala node's log in the reference's format to the performance observability "
                             "specification up to this tier, and to the Haskell pools' logs of the same run "
                             "(scripts/devnet/observability.py); every node writes what the benchmarking workbench asks")
        pl.add_argument("--node-image", action="append", metavar="[N=]IMAGE",
                        help="Haskell pool N (both without N=) runs the cardano-node of IMAGE, a reference image of "
                             "scripts/prepare_reference_image.py, and a cardano-cli on the PATH that reads pool N's "
                             "socket runs IMAGE's; genesis, configuration, cardano-testnet and its own CARDANO_CLI stay "
                             "the reference image's, as with up --node-image (repeatable)")
        pl.add_argument("--plutus-vm", choices=PLUTUS_VMS,
                        help="Plutus evaluator for the Scala pool (`--plutus-vm`); with `scalus`, first asserts "
                             "that the shipping `Main` CLI refuses `--forge`, then runs the devnet-only test entry "
                             "point `DevnetScalusForgeMain`")
        pl.add_argument("--keep", action="store_true", help="leave the cluster running")

    pl = sub.add_parser("pool", parents=[scala_options], help="the Scala node as a block-producing pool among two Haskell pools")
    pool_flags(pl)
    pl.set_defaults(run=pool)
    kr = sub.add_parser("kes-rotate", parents=[scala_options],
                        help="pool, with the KES key rotated unattended (scripts/pool/rotate_kes.py) while the node forges")
    pool_flags(kr)
    kr.add_argument("--max-kes-evolutions", type=int, default=24,
                    help="maxKESEvolutions of the genesis (the Haskell pools' certificates, which are not rotated, must outlast the run)")
    kr.add_argument("--rotate-threshold", type=int, default=21,
                    help="the driver rotates when this many KES periods or fewer are left (24 - 21: every 3 periods)")
    kr.add_argument("--rotate-every", type=float, default=10, help="seconds between runs of the driver")
    kr.add_argument("--min-rotations", type=int, default=2, help="reloads the run must show")
    kr.set_defaults(run=kes_rotate_scenario, seconds=300)
    df = sub.add_parser("dynamic-forging", parents=[scala_options],
                        help="pool, with the credential files moved away and back and SIGHUP sent: forging stops and "
                             "starts again, as cardano-node's dynamic block forging (#906)")
    pool_flags(df)
    df.add_argument("--disable-after", type=float, default=120,
                    help="seconds into the load phase at which the credential files are moved away and SIGHUP sent")
    df.add_argument("--disabled-seconds", type=float, default=90,
                    help="seconds forging stays disabled before the files are put back (several KES periods)")
    df.set_defaults(run=dynamic_forging_scenario, seconds=360)
    so = sub.add_parser("solo", parents=[scala_options],
                        help="the Scala node forges alone on a fresh one-pool network and a transfer reaches its block")
    so.add_argument("--seconds", type=int, default=120,
                    help="seconds of the observation window, in which the tip is watched once the transaction "
                         "landed or its wait ended")
    so.add_argument("--every", type=float, default=5, help="seconds between tip readings")
    so.add_argument("--slot-length", type=float, default=1.0, help="create-env --slot-length (seconds)")
    so.add_argument("--active-slots-coeff", type=float, default=1.0, help="create-env --active-slots-coeff")
    so.add_argument("--epoch-length", type=int, default=600, help="create-env --epoch-length (slots)")
    so.add_argument("--start-delay", type=int, default=15, help="seconds from now to the system start")
    so.add_argument("--min-blocks", type=int, default=10,
                    help="blocks the Scala node must have forged on its chain before the transaction is submitted")
    so.add_argument("--first-blocks-timeout", type=int, default=240,
                    help="seconds allowed for the first --min-blocks blocks, from the node's start")
    so.add_argument("--tx-timeout", type=int, default=120, help="seconds allowed for the transaction to reach a block")
    so.add_argument("--stall-limit", type=float, default=30,
                    help="the longest time, in seconds, the tip may go without growing in the observation window")
    so.add_argument("--min-epoch", type=int, default=0, help="the epoch the tip must have reached at the end")
    so.add_argument("--keep", action="store_true", help="leave the reference container running")
    so.set_defaults(run=solo)
    fl = sub.add_parser("faults", parents=[scala_options],
                        help="seeded network-fault run: tc netem latency and loss, partitions, crashes; checks convergence and growth (issue 224)")
    fl.add_argument("--seed", type=int, default=1, help="seed of the fault schedule; the same seed over the same genesis gives the same schedule")
    fl.add_argument("--duration", type=int, default=600, help="seconds of the schedule, from the moment the chain is running (at least 150)")
    fl.add_argument("--settle", type=int, default=90, help="seconds after the last heal in which all tips must become equal")
    fl.add_argument("--schedule", help="run this schedule file (the fault-schedule.json of an earlier run) instead of drawing one from the seed")
    # issue 527: the reference's own testers run restart and disconnect cases on a mainnet-like k and epoch, because
    # ouroboros-network's reconnection delays are tuned for them; at the devnet's k = 5 the reference fails these schedules
    fl.add_argument("--security-param", type=int, default=100, help="k of the Byron and Shelley genesis")
    fl.add_argument("--epoch-length", type=int, default=20000,
                    help="slots per epoch (default 10k/f at the default k and f = 0.05, the ratio of the public networks)")
    fl.add_argument("--kes-slots", type=int, default=1000,
                    help="slotsPerKESPeriod: the pools' 60 KES evolutions must outlast the run (100 s periods at 0.1 s slots)")
    fl.add_argument("--start-delay", type=int, default=15, help="seconds from now to the system start")
    fl.add_argument("--byron-start-offset", type=int, default=0, help="seconds the Byron genesis' startTime is set off the Shelley systemStart")
    fl.add_argument("--keep", action="store_true", help="leave the reference container running")
    fl.add_argument("--pool1", choices=("scala", "reference"), default="scala",
                    help="what runs pool 1: the Scala node, or (the control arm) the reference node with the same keys, port and links")
    fl.set_defaults(run=faults)
    rc = sub.add_parser("refusal-corpus", help="record the reference's complete refusals of the refusal corpus "
                                               "(on a cluster already `up` under this name)")
    rc.add_argument("--era", choices=["shelley", "allegra", "mary", "alonzo", "babbage", "conway"], default="conway",
                    help="the era of the cluster: conway (`up`) or an earlier era (`up-eras --final-era <era>`)")
    rc.add_argument("--corpus", help="the corpus directory to write under --out (default <era>-devnet)")
    rc.add_argument("--cases", help="another case builder, `module:function` in scripts/devnet, called with the "
                                    "devnet name and returning `refusalcases.Case`s")
    rc.add_argument("--reference-build", choices=sorted(REFUSAL_BUILDS), default=REFUSAL_DEFAULT_BUILD,
                    help="the build of the cluster's reference node, recorded in corpus.json and checked against the "
                         "node: 11.1 (`up`, `up-eras`) or leios-rc-2026w51 (`up-dijkstra --conway-only`)")
    rc.add_argument("--out", default=str(REFUSALS_OUT), help="the refusal corpus root (its manifest.json is updated)")
    rc.set_defaults(run=refusal_corpus)
    rf = sub.add_parser("refused-fixture", help="write fixtures/devnet/refused-txs.jsonl from the run directory of a "
                                                "`soak --governance-extended`")
    rf.add_argument("--out", default=str(DEFAULT_OUT), help="fixture file")
    rf.add_argument("--raw-plutus", action="store_true",
                    help="instead write fixtures/devnet/refused-raw-plutus.jsonl (the raw reasons of `e2e`'s Plutus and "
                         "witness refusals) from the run directory of a finished `e2e`")
    rf.add_argument("--redeemer-index", action="store_true",
                    help="instead write fixtures/devnet/redeemer-index.jsonl (every verdict of `e2e`'s redeemer-index "
                         "cases, accepted or refused) from the run directory of a finished `e2e`")
    rf.set_defaults(run=refused_fixture)
    rs = sub.add_parser("restart", parents=[scala_options],
                        help="up + follow --db, SIGTERM (must exit within 30 s), follow --db again (must restore the snapshot)")
    rs.add_argument("--seconds", type=int, default=20, help="seconds the follower runs after its first block, before each stop")
    rs.set_defaults(run=restart)
    vc = sub.add_parser("v1-context", help="the Plutus V1 script context case by case against the reference "
                                           "(reference inputs, reference scripts, inline datums, Byron addresses, "
                                           "both validity tags); writes v1-context-cases.json")
    vc.add_argument("--no-up", action="store_true", help="use the cluster that is already up under this name")
    vc.add_argument("--eras", action="store_true",
                    help="the cluster that walks Byron to Conway (no follower), the cases in every Alonzo, Babbage "
                         "and Conway protocol version")
    for opt, default, text in (("--epoch-length", 500, "slots per epoch"),
                               ("--active-slots-coeff", 0.2, "Praos active slot coefficient f"),
                               ("--byron-epochs", 1, "epochs spent in Byron"),
                               ("--byron-slot-ms", 1000, "Byron slot length in milliseconds"),
                               ("--stall-seconds", 90, "fail when the chain does not grow for this long"),
                               ("--shelley-epochs", 1, "epochs at protocol 2"),
                               ("--min-utxo-value", 0, "Shelley genesis minUTxOValue"),
                               ("--pool-margin", "0", "margin of the three pools")):
        vc.add_argument(opt, type=type(default), default=default, help=f"with --eras: {text}")
    vc.set_defaults(run=v1_context)
    oc = sub.add_parser("oracle", help="compare Scala state digests with db-analyser states of the reference node")
    oc.set_defaults(run=oracle)
    for judged in (sk, e2, oc):
        judged.add_argument("--analyser", metavar="FILE",
                            help="for the oracle: the db-analyser of 11.2.4 or 12.0.0, which no reference image has "
                                 "(`prepare_reference_image.py --release <version> --analyser <directory>`)")
    sub.add_parser("down", help="remove the containers and the run directory").set_defaults(run=down)
    for scenario in (f, sk, rl, e2, sub.choices["restart"]):
        scenario.add_argument("--consensus-mode", choices=["PraosMode", "GenesisMode"],
                              help="Scala consensus mode; reference pools retain their original configuration")
    args = p.parse_args()
    if args.name is None:
        args.name = ("scarab-dijkstra" if args.command in ("up-dijkstra", "capture-dijkstra") else "scarab-leios" if args.command in ("leios-traffic", "leios-regimes", "leios-elections") else "scarab-eras" if args.command in ("up-eras", "capture-eras", "e2e", "sample-chain-dep", "assemble-chain-dep") else "scarab-pool-eras" if args.command == "pool-eras" else "scarab-pool" if args.command == "pool" else "scarab-solo" if args.command == "solo" else "scarab-kes-rotate" if args.command == "kes-rotate" else "scarab-dynamic-forging" if args.command == "dynamic-forging" else "scarab-devnet")
    else:
        validate_run_name(args.name)
    run(args)
