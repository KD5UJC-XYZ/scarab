#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Compare the Scala node's ledger state with the Haskell node's at epoch boundaries (roadmap K1).

    oracle_compare.py project SNAPSHOT [--full]      the comparable projection of a db-analyser snapshot directory
    oracle_compare.py compare SNAPSHOT DIGEST        diff a snapshot against a `follow --dump-state` digest file
    oracle_compare.py reference ...          db-analyser over a ChainDB: the Haskell state at the start of every
                                             epoch, projected (parallel chains; Preview, Preprod, Mainnet)
    oracle_compare.py diff ...               pair those projections with `follow --dump-state` digests and compare
    oracle_compare.py export ...             write the Scala node's immutable store as a Haskell ImmutableDB

For a devnet cluster use `devnet.py e2e --oracle` / `devnet.py oracle`. The Haskell side is the reference
image's db-analyser (`cardano-reference-11.1.3:local`), run in Docker, or with `--reference-build 11.2` or `12.0` the
one of 11.2.4 or 12.0.1, given with `--analyser`; everything else is standard library.
"""
import argparse
import json
import pathlib
import sys

sys.path.insert(0, str(pathlib.Path(__file__).resolve().parent))

from devnet.nodebuilds import DEFAULT  # noqa: E402
from oracle import analyse, compare, export, ledger, reference  # noqa: E402


def layout_of(args):
    """The layout of the `state` files of `--reference-build`."""
    return next(release.layout for build, release in analyse.ANALYSERS.items() if build.value == args.reference_build)


def project(args):
    if args.full:
        s = ledger.Snapshot(args.snapshot, layout_of(args))
        s.table_entries()  # the UTxO is not printed, but its file has to be whole
        view = s.projection(with_utxo=False)
        print(json.dumps({**view, **({"notProjected": s.not_projected} if s.not_projected else {})}, indent=1))
    else:
        print(json.dumps(ledger.reduced(args.snapshot, layout=layout_of(args)), indent=1))


def compare_cmd(args):
    reference = ledger.reduced(args.snapshot, layout=layout_of(args))
    differences = compare.compare_files(reference, args.digest)
    print(json.dumps({"matched": not differences, "differenceCount": len(differences),
                      "differences": [{"path": p, "reference": str(a)[:400], "scala": str(b)[:400]}
                                      for p, a, b in differences[:50]], **compare.not_projected(reference),
                      "neverCompared": compare.never_compared()}, indent=1))
    sys.exit(0 if not differences else 1)


def reference_cmd(args):
    try:
        release = analyse.release_for(args.reference_build, args.analyser)
    except analyse.NoAnalyser as error:
        raise SystemExit(str(error)) from error
    try:
        rows = reference_rows(args, release)
    except (analyse.NoAnalyser, reference.OtherSource, reference.UnsafeSource, ledger.OldProjection) as error:
        raise SystemExit(str(error)) from error
    except reference.NotProjected as error:
        print(json.dumps({"failed": error.args[0]}), flush=True)
        raise SystemExit("the reference's states were not all projected") from error
    print(json.dumps({"epochsProjected": len(rows)}))


def reference_rows(args, release):
    return reference.run(args.config, args.db, args.work, args.out, args.epoch_slots, args.first_epoch,
                         args.last_epoch, jobs=args.jobs, seed_every=args.seed_every, cpus=args.cpus,
                         memory=args.memory, live=args.live, log=lambda m: print(json.dumps(m), flush=True),
                         network_none=args.network_none, full_ledger_validation=args.full_ledger_validation,
                         byron_epochs=args.byron_epochs, byron_epoch_slots=args.byron_epoch_slots,
                         release=release, analyser=args.analyser and pathlib.Path(args.analyser).resolve(),
                         threshold=args.threshold)


def export_cmd(args):
    n = export.export(args.scala_immutable, args.out, args.chunk_slots, args.magic_file, upto_slot=args.upto_slot,
                      log=lambda m: print(json.dumps(m), flush=True))
    print(json.dumps({"blocks": n}))
    if args.verify_against:
        bad = export.verify(args.out, args.verify_against, args.verify_chunks)
        print(json.dumps({"verifiedChunks": args.verify_chunks, "differingFiles": bad}))
        sys.exit(1 if bad else 0)


def diff_cmd(args):
    try:
        summary = compare.compare_dirs(args.reference, args.dump, args.results, args.expected_epochs)
    except ledger.OldProjection as error:
        raise SystemExit(str(error)) from error
    print(json.dumps(summary, indent=1))
    passed = summary["complete"] if args.require_complete or args.expected_epochs is not None else summary["mismatched"] == 0
    sys.exit(0 if passed else 1)


def positive_int(value):
    n = int(value)
    if n < 1:
        raise argparse.ArgumentTypeError("must be positive")
    return n


def main():
    p = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    sub = p.add_subparsers(dest="command", required=True)
    pr = sub.add_parser("project")
    pr.add_argument("snapshot")
    pr.add_argument("--full", action="store_true", help="unreduced projection without the UTxO")
    pr.set_defaults(run=project)
    c = sub.add_parser("compare")
    c.add_argument("snapshot")
    c.add_argument("digest")
    c.set_defaults(run=compare_cmd)
    rf = sub.add_parser("reference", help="project the Haskell ledger state at the start of each epoch of a ChainDB "
                                          "(db-analyser, in Docker) into --out")
    rf.add_argument("--config", required=True, help="node configuration directory (config.json and genesis files)")
    rf.add_argument("--db", required=True, help="ChainDB directory holding immutable/ (a node's, or an export)")
    rf.add_argument("--work", required=True, help="working directory (ChainDBs of links to --db, snapshots); outside --db")
    rf.add_argument("--out", required=True, help="output directory of the projections and index.jsonl")
    rf.add_argument("--epoch-slots", type=int, required=True,
                    help="slots per epoch after the Byron epochs (Preview 86400, preprod and mainnet 432000)")
    rf.add_argument("--byron-epochs", type=int, default=0,
                    help="Byron epochs at the start of the chain (Preview 0, preprod 4, mainnet 208)")
    rf.add_argument("--byron-epoch-slots", type=int, default=0,
                    help="slots per Byron epoch: ten times the Byron genesis's k (preprod and mainnet 21600)")
    rf.add_argument("--first-epoch", type=int, default=1)
    rf.add_argument("--last-epoch", type=int, default=100000, help="stop here (default: the end of the chain)")
    rf.add_argument("--jobs", type=int, default=4, help="parallel segments")
    rf.add_argument("--seed-every", type=int, default=50, help="epochs per segment")
    rf.add_argument("--cpus", type=int, default=2, help="CPUs per db-analyser")
    rf.add_argument("--memory", default="16g", help="memory per db-analyser")
    rf.add_argument("--live", action="store_true", help="--db is a running node's: leave out its newest chunk, which it appends to")
    rf.add_argument("--network-none", action="store_true", help="run db-analyser with Docker networking disabled")
    rf.add_argument("--full-ledger-validation", action="store_true",
                    help="db-analyser applies every block with the full ledger rules instead of reapplying it")
    rf.add_argument("--threshold", type=float, help="db-analyser's --threshold, the share of a window's blocks one "
                                                    "Byron delegate may sign (default: db-analyser's own)")
    rf.add_argument("--analyser", metavar="FILE", help="the db-analyser of --reference-build, when it is not the image's")
    rf.set_defaults(run=reference_cmd)
    for command in (pr, c, rf):
        command.add_argument("--reference-build", choices=[b.value for b in analyse.ANALYSERS], default=DEFAULT.value,
                             help="the build whose db-analyser wrote, or is to write, the states (default 11.1)")
    ex = sub.add_parser("export", help="write the Scala node's immutable store (--db <dir>/immutable) as a Haskell "
                                       "ImmutableDB")
    ex.add_argument("--scala-immutable", required=True, help="the immutable/ directory of the Scala node's --db")
    ex.add_argument("--out", required=True, help="output ChainDB directory (gets immutable/ and protocolMagicId)")
    ex.add_argument("--chunk-slots", type=int, required=True,
                    help="slots per chunk: ten times the security parameter of the Byron genesis (Preview 4320)")
    ex.add_argument("--magic-file", help="a protocolMagicId file to copy (a Haskell node's; the decimal magic)")
    ex.add_argument("--upto-slot", type=int, help="export blocks up to this slot")
    ex.add_argument("--verify-against", help="a Haskell node's ChainDB directory: compare the first chunks byte for byte")
    ex.add_argument("--verify-chunks", type=int, default=100)
    ex.set_defaults(run=export_cmd)
    df = sub.add_parser("diff", help="compare the projections of `reference` with the Scala digests")
    df.add_argument("--reference", required=True, help="the --out directory of `reference`")
    df.add_argument("--dump", required=True, help="directory of the Scala node's --dump-state digests")
    df.add_argument("--results", required=True, help="JSON file to write")
    df.add_argument("--require-complete", action="store_true",
                    help="require a nonempty reference, one entry per epoch and every exact block matched")
    df.add_argument("--expected-epochs", type=positive_int,
                    help="require complete comparison of exactly this many reference epochs")
    df.set_defaults(run=diff_cmd)
    args = p.parse_args()
    args.run(args)


if __name__ == "__main__":
    main()
