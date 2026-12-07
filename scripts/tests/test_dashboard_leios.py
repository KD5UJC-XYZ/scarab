# SPDX-License-Identifier: Apache-2.0
"""Exercise the assembly of independently numbered Grafana dashboards without network access."""
import importlib.util
import json
import subprocess
from pathlib import Path
import tempfile
import sys
import unittest
from unittest.mock import patch

ROOT = Path(__file__).resolve().parents[2]
spec = importlib.util.spec_from_file_location("leios_dashboard", ROOT / "ops/monitoring/leios/build_dashboard.py")
dashboard = importlib.util.module_from_spec(spec)
spec.loader.exec_module(dashboard)

with patch.dict(sys.modules, {"build_dashboard": dashboard}):
    spec = importlib.util.spec_from_file_location("collector", ROOT / "ops/monitoring/leios/collector.py")
    collector = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(collector)


def source(_directory, name, _url):
    if name == "node-metrics":
        return {"panels": [{"type": "timeseries", "title": "Node height", "targets": [{"queryText": "height[range]"}],
                            "fieldConfig": {"defaults": {"unit": "short"}}}]}
    rows = [{"id": 7, "type": "timeseries", "title": name,
             "targets": [{"expr": 'rate(bytes{instance=~"$instance"}[5m])'}]}]
    if name == "w49-throughput":
        rows.append({"id": 7, "title": "Second panel with ID 7", "type": "stat", "targets": [{"expr": "cardano_node_metrics_size"}]})
    if name == "w49-voting":
        rows.append({"type": "row", "title": "Tally", "panels": [
            {"id": 8, "type": "table", "title": "Peak tally", "targets": [{"panelId": 7}]}]})
    return {"title": name, "templating": {"list": []}, "panels": rows}


class LeiosDashboardTest(unittest.TestCase):
    def test_scopes_preserve_fleet_input_and_log_template_fields(self):
        log = '{kind="Call"} | label_format t=`{{ .thread }}`'
        self.assertEqual(dashboard.scope(log), '{kind="Call", environment="leios", instance=~"$instance"} | label_format t=`{{ .thread }}`')
        generator = 'rate(bytes{environment="leios", service="tx-firehose"}[${window}s])'
        self.assertEqual(dashboard.scope(generator), generator)
        observer = '{kind="LeiosVoteAcquired", instance="$tallyInstance"}'
        self.assertEqual(dashboard.scope(observer), '{kind="LeiosVoteAcquired", instance="$tallyInstance", environment="leios"}')

    def test_merge_preserves_panel_identity_and_all_source_sections(self):
        with patch.object(dashboard, "inputs", side_effect=source):
            model = dashboard.build()
        picker = model["templating"]["list"][0]
        self.assertTrue(picker["multi"] and picker["includeAll"])
        sections = {p["title"]: p["panels"] for p in model["panels"] if p["type"] == "row"}
        for topic in dashboard.TOPICS:
            self.assertIn("w49-" + topic, sections)
        self.assertEqual(len(sections["w49-throughput"]), 2)
        all_panels = model["panels"] + [p for children in sections.values() for p in children]
        self.assertEqual(len({p["id"] for p in all_panels}), len(all_panels))
        observed, shared = sections["w49-voting"]
        self.assertEqual(shared["targets"][0]["panelId"], observed["id"])
        self.assertIn('environment="leios"', observed["targets"][0]["expr"])

    def test_voting_deduplicates_observers_and_preserves_filter_reset(self):
        def voting_inputs(directory, name, url):
            data = source(directory, name, url)
            if name == "w49-voting":
                data["links"] = [{"url": "/d/cardano-leios-voting/?${__url_time_range}&${instance:queryparam}&var-rbHash=.%2B"}]
                data["panels"].append({"id": 22, "type": "timeseries", "title": "Accepted votes per seat",
                    "datasource": dashboard.PROM,
                    "targets": [{"datasource": {"uid": "loki", "type": "loki"}, "expr": 'rate({kind="LeiosVoteAcquired",instance=~"$instance"}[$__rate_interval])'}]})
                data["panels"].append({"id": 23, "type": "timeseries", "title": "Per-EB peak tally over time",
                    "description": "A peak. The dashed line is the certification threshold.", "targets": []})
            return data

        with patch.object(dashboard, "inputs", side_effect=voting_inputs):
            model = dashboard.build()
        row = next(row for row in model["panels"] if row["title"] == "w49-voting")
        votes = row["panels"][-2]
        self.assertEqual(votes["datasource"], votes["targets"][0]["datasource"])
        rate = votes["targets"][0]["expr"]
        self.assertIn('instance="$tallyInstance"', rate)
        self.assertNotIn('$instance', rate)
        self.assertIn('[$__auto]', rate)
        description = row["panels"][-1]["description"].replace('${threshold}', '0.80')
        self.assertIn('fixed 75%', description)
        self.assertIn('0.80', description)
        self.assertEqual(model["links"][0]["url"], "/d/scarab-leios/?${__url_time_range}&${instance:queryparam}&var-rbHash=.%2B")

    def test_a_substituted_offline_dashboard_is_refused(self):
        with tempfile.TemporaryDirectory() as scratch:
            directory = Path(scratch)
            (directory / "w49-throughput.json").write_text("{}")
            with self.assertRaisesRegex(ValueError, "does not match the pinned"):
                dashboard.inputs(directory, "w49-throughput", "")


class CollectorJournalTest(unittest.TestCase):
    def test_log_discovery_survives_container_removal_or_replacement(self):
        with tempfile.TemporaryDirectory() as folder:
            root = Path(folder)
            inventory = root / "inventory.json"
            node = {"container": "healthy", "port": 101, "implementation": "reference"}
            nodes = {"bad": None, "bad-container": {**node, "container": None},
                     "missing": {**node, "container": "missing", "port": 102}, "healthy": node,
                     "duplicate-a": {**node, "container": "a", "port": 103},
                     "duplicate-b": {**node, "container": "b", "port": 103},
                     "wrong-binding": {**node, "container": "bridge", "port": 104},
                     "blocking": {**node, "container": "blocking", "port": 105},
                     "wrong-format": {**node, "container": "rfc5424", "port": 108},
                     "published": {**node, "container": "published", "port": 106},
                     "tracer": {**node, "container": "external", "port": 107, "externalMetrics": True}}
            inventory.write_text(json.dumps({"worker": "worker", "prometheus": "p", "loki": "l", "nodes": nodes}))
            def run(args, **kwargs):
                if args[1] == "compose":
                    return subprocess.CompletedProcess(args, 0)
                self.assertEqual(args[1], "inspect")
                if args[-1] == "missing":
                    raise subprocess.CalledProcessError(1, args)
                network = "bridge" if args[-1] in {"bridge", "published", "external"} else "host"
                bindings = {"9100/tcp": [{"HostIp": "127.0.0.1", "HostPort": "106"}]}
                return subprocess.CompletedProcess(args, 0, f"true\t{network}\t{json.dumps(bindings)}\t" + json.dumps({"Type": "syslog", "Config": {
                    "mode": "blocking" if args[-1] == "blocking" else "non-blocking",
                    "syslog-format": "rfc5424" if args[-1] == "rfc5424" else "",
                    "tag": "{{.Name}}", "syslog-address": collector.SYSLOG_ADDRESS}}))
            with patch.object(collector, "MODULES", ()), patch.object(collector, "journal_directory", return_value=root), \
                 patch.object(collector.subprocess, "run", side_effect=run), self.assertRaises(SystemExit) as error:
                collector.reconcile(inventory)
            self.assertIn('blocking: metrics available', str(error.exception))
            self.assertIn('wrong-format: metrics available', str(error.exception))
            self.assertIn('duplicate metrics port', str(error.exception))
            self.assertIn('not published', str(error.exception))
            metrics = json.loads((root / "collector/metrics.json").read_text())
            self.assertEqual([t["instance"] for t in metrics], ["healthy", "blocking", "wrong-format", "published", "tracer"])
            config = (root / "collector/config.alloy").read_text()
            self.assertIn('matches = "_UID=0 _COMM=dockerd SYSLOG_IDENTIFIER=missing"', config)
            self.assertIn('matches = "_UID=0 _COMM=dockerd SYSLOG_IDENTIFIER=healthy"', config)
            self.assertNotIn("bad-container", config)
            service = json.loads((root / "collector/compose.json").read_text())["services"]["alloy"]
            self.assertIn(f"{root}:/var/log/leios:ro", service["volumes"])
