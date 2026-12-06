# SPDX-License-Identifier: Apache-2.0
"""Exercise the assembly of independently numbered Grafana dashboards without network access."""
import importlib.util
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch

ROOT = Path(__file__).resolve().parents[2]
spec = importlib.util.spec_from_file_location("leios_dashboard", ROOT / "ops/monitoring/leios/build_dashboard.py")
dashboard = importlib.util.module_from_spec(spec)
spec.loader.exec_module(dashboard)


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

    def test_a_substituted_offline_dashboard_is_refused(self):
        with tempfile.TemporaryDirectory() as scratch:
            directory = Path(scratch)
            (directory / "w49-throughput.json").write_text("{}")
            with self.assertRaisesRegex(ValueError, "does not match the pinned"):
                dashboard.inputs(directory, "w49-throughput", "")
