# SPDX-License-Identifier: Apache-2.0
"""The monitoring server's alert delivery (ops/monitoring/README.md, "Pool alerts"; #1938): Loki's ruler sends its
alerts to the stack's Alertmanager, as Prometheus does.
Run from the repository root:  python3 -m unittest discover -s scripts/tests -v
"""
import pathlib
import sys
import unittest

ROOT = pathlib.Path(__file__).resolve().parents[2]
SERVER = ROOT / "ops" / "monitoring" / "server"
sys.path.insert(0, str(ROOT / "scripts"))
from check_ci_parity import read_yaml  # noqa: E402


class LokiRulerTest(unittest.TestCase):

    def test_the_ruler_sends_to_the_stacks_alertmanager(self):
        loki = read_yaml((SERVER / "loki" / "loki.yaml").read_text())
        prometheus = read_yaml((SERVER / "prometheus" / "prometheus.yml").read_text())
        targets = [target for manager in prometheus["alerting"]["alertmanagers"]
                   for config in manager["static_configs"] for target in config["targets"]]
        self.assertEqual(targets, ["alertmanager:9093"])
        self.assertEqual(loki.get("ruler", {}).get("alertmanager_url"), "http://alertmanager:9093",
                         "Loki's ruler does not send to the Alertmanager Prometheus sends to")

    def test_the_operators_log_rules_are_under_the_data_directory(self):
        """README.md, "The operator's own files": Loki's rule files are in data/loki/rules/, never shipped."""
        loki = read_yaml((SERVER / "loki" / "loki.yaml").read_text())
        compose = read_yaml((SERVER / "compose.yaml").read_text())
        self.assertEqual(loki["common"]["storage"]["filesystem"]["rules_directory"], "/loki/rules")
        self.assertIn("${DATA_DIR:-./data}/loki:/loki", compose["services"]["loki"]["volumes"])
        self.assertIs(loki["auth_enabled"], False, "the rule directory's tenant `fake` is that of no authentication")


if __name__ == "__main__":
    unittest.main()
