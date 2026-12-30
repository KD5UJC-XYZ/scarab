# SPDX-License-Identifier: Apache-2.0
"""The node-to-client battery at each era step of the `e2e` walk: the same-point rounds of the `ntc` scenario
(`ntcqueries.same_point`), asked of each follower's local socket and of the reference node in every Shelley-based era.

The walk asks for a round after each epoch's transaction batch (`request`), so every era step (an era at one protocol
major version, an epoch at least) gets one; a thread of its own runs one complete round per follower at its tip then,
the followers' at once, so that the walk's timed actions are not delayed and an era of one epoch has the time of its
epoch for all of them. A round's era and protocol major version are those of the reference's state at its point, and
it asks again at `ntcqueries.LEGACY_VERSION` the forms whose encoding the version changes there.

Each row is judged as `ntcqueries.judge` says. A query both nodes answer must have the same bytes, and a query both
refuse in the era is the same refusal. A query whose reference behaviour the Scala node does not have yet
(`implemented` False) is incomplete: never compared, never a pass. Anything else fails the run, in a round that
ended early too, and so does the query such a round ended on, whatever later rounds find; so does a request without
a complete round in `ATTEMPTS` (one the run's end cut short is reported as cancelled instead) and a Shelley-based era
with no complete round. The battery's `verdict` for a follower is `failed` when anything failed, else `incomplete`
when a row is incomplete, else `passed`.

The incomplete rows are held to a ratchet (`ratchet`, against `ntcqueries.INCOMPLETE_BEFORE_CONWAY`): a row that is
incomplete where that expectation does not list it (the set grows) fails the run, and so does a row the battery treats
as answered that is not compared (it falls back); a row the expectation lists that is compared and matched is reported
(`shrinks`), so that the expectation can be lowered, and fails nothing.
"""
import concurrent.futures
import queue
import threading
import time
import traceback

from . import compare, ntcqueries
from .nodebuilds import DEFAULT, ERA_QUERIES
from .ntcqueries import Outcome

ERA_NAMES = {1: "shelley", 2: "allegra", 3: "mary", 4: "alonzo", 5: "babbage", 6: "conway"}
ATTEMPTS = 4  # rounds a request tries, each at a new point, before it is given up
RETRY_PAUSE = 1  # seconds between two attempts of a request
SHORT = 256  # an answer of at most this many bytes that differs is kept in the report as hex
COUNTS = ("matched", "differs", "incomplete", "refusedByBoth", "unexpected")
NAMED = ("incompleteRows", "refusedByBothRows")


def row_key(row):
    """The name of a row in a round's report: its label and the version it was asked at."""
    return f"{row.label}@v{row.version}"


def round_report(rnd, dump=None, ended=None):
    """The report of one round (`ntcqueries.Round`): its step (era and protocol major version), every row's outcome
    and sizes, the counts (`compared` is the rows whose answers were compared), the rows of each class that is not
    compared, and the failures. A row whose answers differ keeps both in the directory `dump` when it is given, and
    in the report their hex when they are short. `ended`, the `RoundError` of a round that ended early: its rows are
    judged all the same, the query it ended on fails, and the round is `partial`."""
    era, major = ERA_NAMES[rnd.era], rnd.major
    rows, failures = {}, []
    counts = dict.fromkeys(COUNTS, 0)
    named = {k: [] for k in NAMED}
    for row in rnd.rows:
        outcome, verdict = ntcqueries.judge(row)
        key = row_key(row)
        entry = {"outcome": outcome.value, "implemented": row.implemented, "tag": row.tag,
                 "referenceBytes": None if row.reference is None else len(row.reference),
                 "scalaBytes": None if row.scala is None else len(row.scala)}
        counts[outcome.value if outcome.value in COUNTS else "unexpected"] += 1
        if outcome is Outcome.INCOMPLETE:
            named["incompleteRows"].append(key)
        elif outcome is Outcome.REFUSED_BY_BOTH:
            named["refusedByBothRows"].append(key)
        elif outcome is Outcome.DIFFERS:
            entry["firstDifference"] = compare.first_difference(row.reference, row.scala)
            if verdict is not None and verdict.problems:
                entry["problems"] = verdict.problems
            if len(row.reference) <= SHORT and len(row.scala) <= SHORT:
                entry["referenceHex"], entry["scalaHex"] = row.reference.hex(), row.scala.hex()
            if dump is not None:
                dump.mkdir(parents=True, exist_ok=True)
                stem = dump / f"{era}-{major}-{rnd.point[0]}-{row.label.replace('/', '_')}-v{row.version}"
                stem.with_suffix(".reference").write_bytes(row.reference)
                stem.with_suffix(".scala").write_bytes(row.scala)
                entry["kept"] = str(stem)
        if outcome.fails:
            failures.append(f"{era} (protocol {major}) {key}: {outcome.value}")
        rows[key] = entry
    if ended is not None:
        key = f"{ended.form[0]}@v{ended.version}"
        rows[key] = {"outcome": "roundEnded", "implemented": ended.form[2],
                     "tag": ntcqueries.inner(ntcqueries.inner_of(ended.form[1]))[0], "error": str(ended)[:300]}
        counts["unexpected"] += 1
        failures.append(f"{era} (protocol {major}) {key}: the round ended on it: {str(ended)[:200]}")
    report = {"era": era, "eraIndex": rnd.era, "protocolMajor": major, "point": compare.point_json(rnd.point),
              "version": rnd.version, "seconds": rnd.seconds, "refusedConnects": rnd.refused_connects,
              "partial": ended is not None, "compared": counts["matched"] + counts["differs"], **counts, **named,
              "rows": rows, "failures": failures}
    if ended is not None:
        report["endedOn"] = str(ended)[:300]
    return report


class EraBattery:
    """The battery of the `e2e` walk for its followers (`sites`): `request` after an epoch's batch, then, once the
    thread (`thread`, joined with the load threads) has ended, `report`, `failures`, `incomplete` and `verdict` per
    follower. `stop` is the load's stop event: once the thread has seen it, no request is taken, and each one taken
    before and not judged yet is cancelled, so that every request taken ends judged, without a complete round, or
    cancelled, for each follower. The reports only grow: a later round never replaces an earlier one."""

    def __init__(self, name, root, sites, stop, log=lambda m: None, rounds=ntcqueries.same_point, build=DEFAULT):
        self.name, self.root, self.sites, self.stop, self.log = name, root, sites, stop, log
        self.build = build  # of the reference node asked (`nodebuilds.NodeBuild`)
        self.rounds = rounds
        self.requests = queue.Queue()
        self.requested = 0
        self.closed = False  # set, under `lock`, when the thread stops taking requests
        self.cancelled = {site: [] for site in sites}  # the requests the run's end cut short
        self.reports = {site: [] for site in sites}  # every round's report, in order, partial ones too
        self.unjudged = {site: [] for site in sites}  # the requests without a complete round, with their errors
        self.lock = threading.Lock()
        self.thread = threading.Thread(target=self.run, name="ntc-eras", daemon=True)

    def request(self, era):
        """Ask for a round in the walk's era `era` (a name of `util.ERAS`); never blocks. A request is taken, and
        counted, only while the thread takes them."""
        if era not in ERA_NAMES.values():
            return
        with self.lock:
            if self.closed or self.stop.is_set():
                return
            self.requested += 1
            self.requests.put(era)

    def run(self):
        while not self.stop.is_set():
            try:
                era = self.requests.get(timeout=1)
            except queue.Empty:
                continue
            try:
                self.step(era)
            except (Exception, SystemExit) as e:  # a thread ends silently on SystemExit (#591): report it instead
                self.log({"ntcEras": era, "defect": repr(e), "traceback": traceback.format_exc()[-1500:]})
                with self.lock:
                    for site in self.sites:
                        self.unjudged[site].append({"era": era,
                                                    "attemptErrors": [{"error": repr(e)[:300], "kind": "defect"}]})
        with self.lock:
            self.closed = True
            while True:
                try:
                    era = self.requests.get_nowait()
                except queue.Empty:
                    return
                for site in self.sites:
                    self.cancelled[site].append(era)

    def step(self, era):
        """A request made in the walk's era `era`: one complete round for each follower, all at once."""
        with concurrent.futures.ThreadPoolExecutor(max_workers=len(self.sites)) as pool:
            for future in [pool.submit(self.attempt, site, era) for site in self.sites]:
                future.result()

    def attempt(self, site, era):
        """At most `ATTEMPTS` rounds for one follower, each at its tip then, until one is complete."""
        socket = str(site.directory(self.root, "scala-sock") / "node.socket")
        dump = site.directory(self.root, "ntc-eras")
        tag = {} if site.key is None else {"follower": site.key}
        errors = []
        for attempt in range(ATTEMPTS):
            if self.stop.is_set():
                break
            if attempt:
                time.sleep(RETRY_PAUSE)
            try:
                report = round_report(self.rounds(self.name, compare.reference_socket(), socket,
                                                  **round_options(self.build)), dump)
            except ntcqueries.Incomparable as e:
                errors.append({"attempt": attempt, "error": repr(e)[:300], "kind": "incomparable"})
                break
            except ntcqueries.RoundError as e:  # its rows and the query it ended on are judged; the request goes on
                partial = round_report(e.round, dump, ended=e)
                with self.lock:
                    self.reports[site].append(partial)
                errors.append({"attempt": attempt, "error": str(e)[:300], "kind": "roundError"})
                self.log({"ntcEras": partial["era"], "protocolMajor": partial["protocolMajor"], **tag,
                          "partial": partial["endedOn"], "failures": partial["failures"][:5]})
                continue
            except (Exception, SystemExit) as e:  # a point lost, a deadline, a closed connection: a new point
                errors.append({"attempt": attempt, "error": repr(e)[:300], "kind": compare.failure_kind(e)})
                continue
            report["attempts"], report["attemptErrors"] = attempt + 1, errors
            if report["era"] != era:
                report["requestedIn"] = era
            with self.lock:
                self.reports[site].append(report)
            self.log({"ntcEras": report["era"], "protocolMajor": report["protocolMajor"], **tag,
                      **{k: report[k] for k in ("compared", *COUNTS)}, "seconds": report["seconds"],
                      "refusedConnects": report["refusedConnects"], "failures": report["failures"][:5]})
            return
        with self.lock:
            if self.stop.is_set() and (not errors or errors[-1]["kind"] != "incomparable"):
                self.cancelled[site].append(era)
                return
            self.unjudged[site].append({"era": era, "attemptErrors": errors})
        self.log({"ntcEras": era, **tag, "notJudged": errors[-1:]})

    def report(self, site):
        """The follower's verdict, its rounds, the requests without a complete round, the cancelled ones, the
        requests neither judged nor cancelled (`unaccounted`, none once the thread has ended), and per era the
        protocol versions of its complete rounds (`steps`), their number, counts and rows of each class that is not
        compared, summed."""
        with self.lock:
            reports, unjudged = list(self.reports[site]), list(self.unjudged[site])
            cancelled, requested = list(self.cancelled[site]), self.requested
        per_era = {}
        for era in ERA_NAMES.values():
            judged = [r for r in reports if r["era"] == era and not r["partial"]]
            per_era[era] = {"steps": sorted({r["protocolMajor"] for r in judged}), "rounds": len(judged),
                            "partialRounds": sum(1 for r in reports if r["era"] == era and r["partial"]),
                            **{k: sum(r[k] for r in judged) for k in ("compared", *COUNTS)},
                            **{k: sorted({row for r in judged for row in r[k]}) for k in NAMED}}
        complete = sum(1 for r in reports if not r["partial"])
        out = {"requested": requested, "cancelled": cancelled, "unaccounted": requested - complete - len(unjudged)
               - len(cancelled), "perEra": per_era, "ratchet": ratchet(reports), "notJudged": unjudged,
               "rounds": reports, "build": self.build.value, "notAsked": not_asked(self.build)}
        out["verdict"] = self.verdict_of(out)
        return out

    def failures(self, site):
        """What fails the run for the follower: a row of any round that fails, the query a round ended on, the
        ratchet's growth and fall-backs (`ratchet`), a request without a complete round, a request neither judged nor
        cancelled, and a Shelley-based era with no complete round. Nothing when the walk asked for none (no load or no
        comparisons)."""
        return self.failures_of(self.report(site))

    @staticmethod
    def failures_of(report):
        if not report["requested"]:
            return []
        out = [f for r in report["rounds"] for f in r["failures"]]
        out += ratchet_failures(report["ratchet"])
        out += [f"node-to-client battery: a {u['era']} request without a complete round: {u['attemptErrors'][-1:]}"
                for u in report["notJudged"]]
        if report["unaccounted"]:
            out.append(f"node-to-client battery: {report['unaccounted']} requests neither judged nor cancelled")
        out += [f"node-to-client battery: no complete round in {era}"
                for era, row in report["perEra"].items() if not row["rounds"]]
        return out

    def incomplete(self, site):
        """The follower's incomplete gate, empty when it has none: the rows of its rounds whose queries the Scala node
        does not implement yet, per era (CNF-2: they are not compared and the battery does not pass)."""
        return self.incomplete_of(self.report(site))

    @staticmethod
    def incomplete_of(report):
        eras = {era: len(row["incompleteRows"]) for era, row in report["perEra"].items() if row["incompleteRows"]}
        if not eras:
            return []
        rows = sum(r["incomplete"] for r in report["rounds"])
        return [f"node-to-client battery: {rows} incomplete rows, the queries the Scala node does not implement yet "
                f"(distinct per era: {eras}); they are not compared, and the battery does not pass"]

    @classmethod
    def verdict_of(cls, report):
        if cls.failures_of(report):
            return "failed"
        return "incomplete" if cls.incomplete_of(report) else "passed"


def round_options(build):
    """The options of `ntcqueries.same_point` for a reference node of `build` (`nodebuilds.ERA_QUERIES`)."""
    asked = ERA_QUERIES[build]
    return {"legacy": ntcqueries.legacy_battery if asked.offers_legacy else None, "retired": asked.drops_retired}


def not_asked(build):
    """{era: rows} of the battery that a reference node of `build` is not asked, because it does not offer their
    node-to-client version. The queries a build no longer reads are asked, and both nodes have to refuse them."""
    if ERA_QUERIES[build].offers_legacy:
        return {}
    return {name: [f"{label}@v{ntcqueries.LEGACY_VERSION}" for label, _, _ in ntcqueries.legacy_battery(era)]
            for era, name in ERA_NAMES.items()}


def ratchet(rounds):
    """The rows of `rounds` (round reports, partial ones too) held to the expected incomplete set
    (`ntcqueries.expected_incomplete`), as sorted "era row" names: `grows`, an incomplete row the expectation does not
    list; `fallsBack`, a row the battery treats as answered (marked implemented, or of a query
    `ntcqueries.ANSWERED_BEFORE_CONWAY` lists) that is not compared because the Scala node did not answer it or it is
    incomplete; `shrinks`, a row the expectation lists that was compared and matched, and `shrinkTags`, the queries of
    those rows."""
    grows, falls, shrinks, shrink_tags = set(), set(), set(), set()
    for r in rounds:
        era = r["eraIndex"]
        for key, row in r["rows"].items():
            name = f"{r['era']} {key}"
            expected = ntcqueries.expected_incomplete(row.get("tag"), era)
            treated_answered = row["implemented"] or (row.get("tag") in ntcqueries.ANSWERED_BEFORE_CONWAY)
            if row["outcome"] == Outcome.INCOMPLETE.value and not expected:
                grows.add(name)
            if treated_answered and row["outcome"] in (Outcome.INCOMPLETE.value, Outcome.SCALA_REFUSED.value):
                falls.add(name)
            if expected and row["outcome"] == Outcome.MATCHED.value:
                shrinks.add(name)
                shrink_tags.add(row["tag"])
    return {"grows": sorted(grows), "fallsBack": sorted(falls), "shrinks": sorted(shrinks),
            "shrinkTags": sorted(shrink_tags)}


def ratchet_failures(held):
    """What fails the run in a `ratchet`: its growth and its fall-backs; its shrinkage fails nothing."""
    out = []
    if held["grows"]:
        out.append(f"node-to-client battery: the incomplete set grows, rows incomplete that "
                   f"ntcqueries.INCOMPLETE_BEFORE_CONWAY does not list: {held['grows'][:20]}")
    if held["fallsBack"]:
        out.append(f"node-to-client battery: rows the battery treats as answered fall back, not compared: "
                   f"{held['fallsBack'][:20]}")
    return out


def table(report):
    """The verdict and per-era counts of one follower's report, as printed at the end of the run."""
    lines = [f"same-point node-to-client battery: {report['verdict'].upper()}"
             + (" (incomplete rows are queries the Scala node does not implement yet: not compared, not a pass)"
                if report["verdict"] == "incomplete" else ""),
             "era       versions  rounds  compared  matched  differs  incomplete  refusedByBoth  unexpected"]
    for era, row in report["perEra"].items():
        versions = ",".join(str(v) for v in row["steps"]) or "-"
        lines.append(f"{era:<9} {versions:>8}  {row['rounds']:>6}  {row['compared']:>8}  {row['matched']:>7}  "
                     f"{row['differs']:>7}  {row['incomplete']:>10}  {row['refusedByBoth']:>13}  "
                     f"{row['unexpected']:>10}")
    skipped = sorted({row for rows in report["notAsked"].values() for row in rows})
    if skipped:
        lines.append(f"NOT ASKED of a {report['build']} node, which does not offer their version: {skipped}")
    if report["ratchet"]["shrinks"]:
        lines.append(f"RATCHET: compared and matched, so ntcqueries.INCOMPLETE_BEFORE_CONWAY can lose the queries "
                     f"{report['ratchet']['shrinkTags']}: {report['ratchet']['shrinks'][:20]}")
    return "\n".join(lines)
