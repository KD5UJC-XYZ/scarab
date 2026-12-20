# SPDX-License-Identifier: Apache-2.0
"""The containers' resources read from the Docker API (ops/monitoring/pq/docker_stats_exporter.py)."""

import importlib.util
import pathlib
import re
import unittest

ROOT = pathlib.Path(__file__).resolve().parents[2]
PQ = ROOT / "ops" / "monitoring" / "pq"
spec = importlib.util.spec_from_file_location("docker_stats_exporter", PQ / "docker_stats_exporter.py")
exporter = importlib.util.module_from_spec(spec)
spec.loader.exec_module(exporter)

V2 = {
    "cpu_stats": {"cpu_usage": {"total_usage": 2_500_000_000}},
    "memory_stats": {"usage": 1000, "stats": {"inactive_file": 300, "anon": 600}},
    "networks": {"eth0": {"rx_bytes": 10, "tx_bytes": 20}, "eth1": {"rx_bytes": 1, "tx_bytes": 2}},
    "blkio_stats": {"io_service_bytes_recursive": [
        {"major": 8, "minor": 0, "op": "read", "value": 7}, {"major": 8, "minor": 0, "op": "write", "value": 9},
        {"major": 8, "minor": 16, "op": "Read", "value": 1}]},
}


class SamplesTest(unittest.TestCase):
    def test_a_cgroup_v2_answer(self):
        self.assertEqual(exporter.samples(V2), {
            "container_cpu_usage_seconds_total": 2.5,
            "container_memory_working_set_bytes": 700.0,
            "container_memory_rss": 600.0,
            "container_network_receive_bytes_total": 11.0,
            "container_network_transmit_bytes_total": 22.0,
            "container_fs_reads_bytes_total": 8.0,
            "container_fs_writes_bytes_total": 9.0,
        })

    def test_a_cgroup_v1_answer_names_the_same_values_otherwise(self):
        v1 = dict(V2, memory_stats={"usage": 1000, "stats": {"total_inactive_file": 250, "rss": 500}})
        got = exporter.samples(v1)
        self.assertEqual(got["container_memory_working_set_bytes"], 750.0)
        self.assertEqual(got["container_memory_rss"], 500.0)

    def test_what_the_answer_lacks_is_left_out_not_zero(self):
        # a container in another's network namespace has no networks; one that did no block I/O has a null list
        got = exporter.samples({"cpu_stats": {"cpu_usage": {"total_usage": 1}}, "memory_stats": {},
                                "blkio_stats": {"io_service_bytes_recursive": None}})
        self.assertEqual(set(got), {"container_cpu_usage_seconds_total"})
        self.assertEqual(exporter.samples({}), {})
        self.assertEqual(exporter.samples({"cpu_stats": {"cpu_usage": {"total_usage": "7"}}, "networks": {}}), {})

    def test_the_working_set_is_never_negative(self):
        got = exporter.samples({"memory_stats": {"usage": 10, "stats": {"inactive_file": 30}}})
        self.assertEqual(got["container_memory_working_set_bytes"], 0.0)


class RenderedTest(unittest.TestCase):
    def test_the_text_names_each_container_under_name(self):
        text = exporter.rendered({"qd-b": {"container_memory_rss": 2.0}, "qd-a": {"container_memory_rss": 1.0,
                                                                                    "container_fs_usage_bytes": 5.0}})
        self.assertEqual(text.splitlines(), [
            "# HELP container_memory_rss Anonymous memory.",
            "# TYPE container_memory_rss gauge",
            'container_memory_rss{name="qd-a"} 1.0',
            'container_memory_rss{name="qd-b"} 2.0',
            "# HELP container_fs_usage_bytes Size of the writable layer.",
            "# TYPE container_fs_usage_bytes gauge",
            'container_fs_usage_bytes{name="qd-a"} 5.0',
        ])
        self.assertEqual(exporter.rendered({}), "\n")

    def test_a_label_value_is_escaped(self):
        self.assertIn('{name="a\\"b\\\\c"}', exporter.rendered({'a"b\\c': {"container_memory_rss": 1.0}}))


class NamesTest(unittest.TestCase):
    def test_only_names_that_match_in_full(self):
        collector = exporter.Collector("/nowhere", re.compile("qd-.*"))
        listed = [{"Id": "1", "Names": ["/qd-pool"]}, {"Id": "2", "Names": ["/not-qd-pool"]},
                  {"Id": "3", "Names": ["/other", "/qd-alias"]}, {"Names": ["/qd-no-id"]}, "junk"]
        self.assertEqual(collector.names(listed), {"qd-pool": "1", "qd-alias": "3"})
        self.assertEqual(collector.names(None), {})

    def test_no_socket_gives_no_container(self):
        self.assertEqual(exporter.Collector("/nowhere", re.compile("qd-.*")).collect(), {})


class DashboardTest(unittest.TestCase):
    def test_every_container_metric_of_the_dashboard_is_served(self):
        source = (PQ / "build_dashboard.py").read_text()
        read = set(re.findall(r"\'(container_[a-z_]+)\'", source))
        self.assertTrue(read)
        self.assertEqual(read, {name for name, _, _ in exporter.METRICS})


if __name__ == "__main__":
    unittest.main()
