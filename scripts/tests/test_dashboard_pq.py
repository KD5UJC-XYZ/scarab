# SPDX-License-Identifier: Apache-2.0
"""Tests of the post-quantum prototype's dashboard and collector (`ops/monitoring/pq`): the generated JSON is the
committed JSON, every query selects the devnet's `environment`, every metric read is one Scarab exports
(`Catalogue.scala`), one listed for Dingo or a standard exporter's, and neither the general dashboards' provider nor
their directory holds the dashboard, whose series the collector keeps apart from theirs.

Run from the repository root:  python3 -m unittest scripts.tests.test_dashboard_pq -v
"""
import importlib.util
import json
import pathlib
import re
import unittest

ROOT = pathlib.Path(__file__).resolve().parents[2]
MONITORING = ROOT / "ops" / "monitoring"
GRAFANA = MONITORING / "server" / "grafana"
PROVIDERS = GRAFANA / "provisioning" / "dashboards"
CATALOGUE = ROOT / "node" / "src" / "main" / "scala" / "xyz" / "kd5ujc" / "scarab" / "node" / "metrics" / "Catalogue.scala"

spec = importlib.util.spec_from_file_location("pq_dashboard", MONITORING / "pq" / "build_dashboard.py")
pq = importlib.util.module_from_spec(spec)
spec.loader.exec_module(pq)

ENVIRONMENT = 'environment="quantum-dingo"'
SELECTOR = re.compile(r"([A-Za-z_:][A-Za-z0-9_:]*)\{([^{}]*)\}")
# cAdvisor's, the JVM and Go clients' and the process collectors' names the dashboard reads
STANDARD = re.compile(r"up|container_[a-z_]+|process_[a-z_]+|jvm_memory_bytes_used|go_memstats_[a-z_]+|go_gc_duration_seconds")
SUFFIXES = ("_bucket", "_sum", "_count")
# PromQL's own words in these queries; anything else outside a selector would be a metric read without one
WORDS = {"sum", "max", "min", "by", "rate", "increase", "deriv", "scalar", "histogram_quantile", "ignoring",
         "group_left", "le", "node", "fields", "certificate", "operation", "stage", "container", "peer", "result",
         "window", "work"}


def exprs(dashboard):
    return [(p["title"], t["expr"]) for p in dashboard["panels"] for t in p.get("targets", [])]


def base(name):
    return next((name[:-len(s)] for s in SUFFIXES if name.endswith(s)), name)


class PqDashboardTest(unittest.TestCase):
    dashboard = pq.build()

    def test_the_committed_json_is_what_the_generator_writes(self):
        committed = json.loads(pq.OUTPUT.read_text())
        self.assertEqual(committed, json.loads(json.dumps(self.dashboard)),
                         "scarab-pq.json is stale: rerun ops/monitoring/pq/build_dashboard.py")
        self.assertEqual((committed["uid"], committed["title"]), ("scarab-pq", "Scarab PQ prototype"))

    def test_ids_are_unique_and_the_grid_fits(self):
        ids = [p["id"] for p in self.dashboard["panels"]]
        self.assertEqual(len(ids), len(set(ids)))
        for p in self.dashboard["panels"]:
            self.assertLessEqual(p["gridPos"]["x"] + p["gridPos"]["w"], 24, p["title"])
            self.assertTrue(p["type"] == "row" or p["targets"], p["title"])

    def test_every_query_selects_the_environment(self):
        queries = exprs(self.dashboard)
        self.assertGreater(len(queries), 50)
        for title, expr in queries:
            selectors = SELECTOR.findall(expr)
            self.assertTrue(selectors, f"{title}: {expr}")
            for name, labels in selectors:
                self.assertIn(ENVIRONMENT, labels, f"{title}: {name} is read without the environment")
                self.assertNotRegex(labels, r"\b(host|role|job)\s*(=|!)", f"{title}: {name}")
            # no metric is read without a selector: outside the selectors only PromQL's words remain
            rest = re.sub(r"\[[^\]]*\]", "", SELECTOR.sub("", expr))
            self.assertLessEqual(set(re.findall(r"[A-Za-z_:][A-Za-z0-9_:]*", rest)), WORDS, f"{title}: {expr}")

    def test_the_comparison_row_describes_every_panel_and_reads_both_implementations(self):
        rows = [i for i, p in enumerate(self.dashboard["panels"]) if p["type"] == "row"]
        self.assertEqual(self.dashboard["panels"][rows[-1]]["title"], "Dingo beside Scarab (same host)")
        panels = self.dashboard["panels"][rows[-1] + 1:]
        self.assertGreater(len(panels), 10)
        for p in panels:
            self.assertTrue(p["description"], p["title"])
            self.assertRegex(p["title"], r"^(Both|Scarab|Dingo): ")
            names = {base(name) for t in p["targets"] for name, _ in SELECTOR.findall(t["expr"])}
            # the tip gauges are named alike on both; every other name of DINGO and the Go client's are Dingo's
            dingo = {n for n in names if n.startswith("go_") or (n in pq.DINGO and not n.endswith("Num_int"))}
            if p["title"].startswith("Scarab: "):
                self.assertEqual(dingo, set(), p["title"])
            if p["title"].startswith("Dingo: "):
                self.assertEqual(names - dingo, set(), p["title"])
            # a container's series are selected by the node's name
            for t in p["targets"]:
                self.assertNotIn('container=~"qd-.*"', t["expr"], p["title"])

    def test_the_quantities_both_export_at_the_same_point_are_paired_in_one_panel(self):
        panels = {p["title"]: p for p in self.dashboard["panels"] if p["type"] != "row"}

        def names(title):
            return {base(name) for t in panels[title]["targets"] for name, _ in SELECTOR.findall(t["expr"])}

        delivery = {"scarab_blockfetch_block_delay_seconds", "dingo_blockfetch_block_delay_seconds"}
        self.assertEqual(names("Both: slot start to BlockFetch delivery, p50 and p95"), delivery)
        shares = panels["Both: share of blocks delivered within 1, 3 and 5 s"]
        self.assertEqual(names(shares["title"]), delivery)
        # the bounds the shares are read at are buckets of both histograms
        bounds = re.search(r"Buckets\.of\(([^)]*600)\)", CATALOGUE.read_text()).group(1)
        scarab = {float(b) for b in bounds.split(",")}
        self.assertLessEqual({1.0, 3.0, 5.0}, scarab)
        self.assertEqual(sum(f'le=~"{s}|{s}[.]0"' in t["expr"] for t in shares["targets"] for s in (1, 3, 5)), 6)
        self.assertEqual(names("Both: connections by who opened them"),
                         {"scarab_connections_opened", "cardano_node_metrics_connectionManager_incomingConns",
                          "cardano_node_metrics_connectionManager_outgoingConns"})
        openers = [t["expr"] for t in panels["Both: connections by who opened them"]["targets"]]
        self.assertEqual(sum('opener="Peer"' in e for e in openers), 1)
        self.assertEqual(sum('opener="Us"' in e for e in openers), 1)
        self.assertEqual(names("Scarab: one block from validation to commit"), {"scarab_block_process_seconds"})

    def test_the_header_panels_split_the_checks_by_the_work_they_did(self):
        panels = {p["title"]: p for p in self.dashboard["panels"] if p["type"] != "row"}
        for t in panels["Scarab: header checks by the work they did"]["targets"]:
            self.assertIn("by (node, work", t["expr"])
        cost, counts = [t["expr"] for t in panels["Scarab: header verification per applied block"]["targets"]]
        self.assertIn('scarab_header_verify_seconds_sum{environment="quantum-dingo", node=~"$node", '
                      'work="Verified"}', cost)
        self.assertIn("scarab_blocks_applied_total", cost)
        self.assertIn("by (node, work)", counts)
        # no panel reads the header checks without the label that tells real work from a kept verdict
        for title, expr in exprs(self.dashboard):
            if "scarab_header_verify_seconds" in expr:
                self.assertIn("work", expr, title)

    def test_the_variables_read_only_the_environment(self):
        node, window = self.dashboard["templating"]["list"]
        self.assertEqual(node["query"]["query"], 'label_values(up{environment="quantum-dingo"}, node)')
        self.assertTrue(node["multi"])
        self.assertEqual((window["name"], window["type"]), ("window", "custom"))
        for p in self.dashboard["panels"]:
            self.assertEqual(p.get("datasource", {"uid": "prometheus"})["uid"], "prometheus", p["title"])

    def test_every_metric_is_exported_by_a_node_or_a_standard_exporter(self):
        scarab = set(re.findall(r'MetricName\("([A-Za-z0-9_:]+)"\)', CATALOGUE.read_text()))
        read = {base(name) for _, expr in exprs(self.dashboard) for name, _ in SELECTOR.findall(expr)}
        unknown = {n for n in read if n not in scarab and n not in pq.DINGO and not STANDARD.fullmatch(n)}
        self.assertEqual(unknown, set())
        self.assertEqual({n for n in pq.DINGO if n not in read}, set(), "a Dingo name the dashboard does not read")
        # the two implementations name the forging counters differently
        self.assertTrue({"cardano_node_metrics_Forge_forged_counter", "cardano_node_metrics_Forge_forged_int"} <= read)

    def test_the_general_provider_and_its_directory_do_not_hold_the_dashboard(self):
        general = (PROVIDERS / "dashboards.yaml").read_text()
        self.assertNotIn("pq", general.lower())
        self.assertIn("path: /var/lib/grafana/dashboards\n", general)
        served = GRAFANA / "dashboards"
        self.assertNotIn(served, pq.OUTPUT.parents)
        for path in served.rglob("*.json"):
            self.assertNotIn("scarab-pq", path.name)
            model = json.loads(path.read_text())
            self.assertNotEqual(model.get("uid"), "scarab-pq", path.name)
            self.assertNotIn("quantum-dingo", path.read_text(), path.name)

    def test_a_provider_of_its_own_serves_the_dashboard_outside_the_general_directory(self):
        own = (PROVIDERS / "pq.yaml").read_text()
        self.assertIn("name: scarab-pq\n", own)
        self.assertIn("folder: Scarab PQ prototype\n", own)
        path = re.search(r"^\s+path: (\S+)$", own, re.M)[1]
        self.assertFalse(path.startswith("/var/lib/grafana/dashboards"))
        # server/compose.yaml mounts grafana/provisioning at /etc/grafana/provisioning
        self.assertIn("./grafana/provisioning:/etc/grafana/provisioning:ro", (MONITORING / "server" / "compose.yaml").read_text())
        self.assertEqual(GRAFANA / "provisioning" / pathlib.PurePosixPath(path).relative_to("/etc/grafana/provisioning"),
                         pq.OUTPUT.parent)
        # the directory of provider files holds provider files only: Grafana reads every YAML file there
        self.assertEqual(sorted(p.name for p in PROVIDERS.iterdir()), ["dashboards.yaml", "pq.yaml"])


class PqCollectorTest(unittest.TestCase):
    """What keeps the devnet's series out of the general dashboards (host=~"$host") and the pool rules."""
    # without its comments
    config = re.sub(r"(?m)^\s*//.*\n", "", (MONITORING / "pq" / "collector.alloy").read_text())

    def test_the_collector_labels_what_the_dashboard_selects(self):
        # nodes, containers (either source), logs
        self.assertEqual(self.config.count('replacement  = "quantum-dingo"'), 4)
        self.assertEqual(set(re.findall(r'job(?:_name)?\s*=\s*"([^"]+)"', self.config)), {"pq-prototype"})
        self.assertEqual(set(re.findall(r'target_label\s*=\s*"job"\s*replacement\s*=\s*"([^"]+)"', self.config)),
                         {"pq-prototype"})
        targets = json.loads((MONITORING / "pq" / "targets.example.json").read_text())
        for target in targets:
            self.assertEqual(set(target), {"__address__", "node", "implementation"})
            self.assertIn(target["implementation"], {"scarab", "dingo"})

    def test_the_containers_resources_come_from_one_source(self):
        kept = re.findall(r'source_labels = \["__tmp_container_source"\]\s*regex\s*=\s*"([^"]+)"\s*action\s*=\s*"keep"',
                          self.config)
        self.assertEqual(sorted(kept), ["cadvisor", "docker-stats"])
        self.assertEqual(self.config.count('replacement  = sys.env("PQ_CONTAINER_SOURCE")'), 2)
        # both end in the relabelling that keeps qd-* and names the container
        self.assertEqual(self.config.count("forward_to      = [prometheus.relabel.containers.receiver]"), 2)
        compose = (MONITORING / "pq" / "compose.yaml").read_text()
        self.assertIn("PQ_CONTAINER_SOURCE: ${PQ_CONTAINER_SOURCE:-cadvisor}", compose)
        self.assertIn("profiles: [docker-stats]", compose)
        self.assertIn('"--listen", "0.0.0.0:9417"', compose)
        self.assertIn('{"__address__" = "docker-stats:9417"}', self.config)

    def test_no_series_leaves_with_a_label_the_general_queries_select(self):
        self.assertNotRegex(self.config, r'target_label\s*=\s*"(host|role)"')
        self.assertNotIn("external_labels", self.config)
        self.assertEqual(len(re.findall(r'regex\s*=\s*"role\|host"\s*action\s*=\s*"labeldrop"', self.config)), 2)
        self.assertIn('regex  = "host|role|container"', self.config)
        for line in re.findall(r'regex\s*=\s*"([^"]*qd-[^"]*)"', self.config):
            self.assertIn(line, {"qd-.*", "/qd-.*"})

    def test_the_pool_rules_without_a_matcher_find_no_series_of_the_devnet(self):
        rules = (MONITORING / "server" / "prometheus" / "rules" / "pool.yml").read_text()
        blocks = re.findall(r"expr: (?:>-\n((?:\s{10}.*\n)+)|(.*)\n)", rules)
        scarab = set(re.findall(r'MetricName\("([A-Za-z0-9_:]+)"\)', CATALOGUE.read_text()))
        bare = set()
        for folded, line in blocks:
            expr = re.sub(r"\b(?:by|on)\s*\([^)]*\)", "", folded or line)
            rest = SELECTOR.sub("", expr)
            bare |= {n for n in re.findall(r"[A-Za-z_:][A-Za-z0-9_:]*", rest) if n in scarab or n in pq.DINGO}
        # every name a rule reads from any series at all, that a node of the devnet exports
        # process_start_time_seconds is only the right side of PoolNoBlocksFor48h's `and`, whose left side selects
        # role="pool": it can keep or remove a pool's sample, never add one
        self.assertEqual(bare, {"scarab_peer_tip_slot", "cardano_node_metrics_slotNum_int",
                                "cardano_node_metrics_peerSelection_Hot_int", "scarab_follower_stalled",
                                "process_start_time_seconds"},
                         "a pool rule reads another node metric without a matcher: see ops/monitoring/pq/README.md")
        dropped = re.search(r'regex\s*=\s*"([^"]+)"\s*action\s*=\s*"drop"', self.config)[1].split("|")
        self.assertEqual(sorted(dropped), ["cardano_node_metrics_peerSelection_Hot_int", "scarab_follower_stalled"])
        self.assertRegex(self.config, r'regex\s*=\s*"scarab_peer_tip_slot"\s*target_label\s*=\s*"container"\s*'
                                      r'replacement\s*=\s*"pq-peer-tip"')
        # the dashboard reads neither dropped name, and pairs the peer tip by node, not by container
        text = json.dumps(self.dashboard_exprs())
        for name in dropped:
            self.assertNotIn(name, text)
        self.assertIn("max by (node) (scarab_peer_tip_slot{", text)

    @staticmethod
    def dashboard_exprs():
        return [expr for _, expr in exprs(pq.build())]


if __name__ == "__main__":
    unittest.main()
