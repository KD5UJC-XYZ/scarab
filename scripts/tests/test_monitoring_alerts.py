# SPDX-License-Identifier: Apache-2.0
"""The monitoring server's alert delivery (ops/monitoring/README.md, "Pool alerts"; #1938): Loki's ruler sends its
alerts to the stack's Alertmanager, as Prometheus does, and each ntfy webhook the Alertmanager example shows carries
the compact templates and an alert cap, under which no notification can pass ntfy's limits.

The size bound is computed from the templates, not sampled: they are read as Go text/template (actions, trim markers,
if/with/range blocks), every action that writes something needs a known worst case (a `trunc`, a `substr` or a field
of fixed form), a `range .alerts` counts max_alerts times and an if or with its longest branch. A field written whole,
such as the source URL with the rule's whole expression that ntfy's predefined template wrote, has no bound and fails.
ntfy's limits are those of its server (v2.39.0): a rendered message or title over message-size-limit (4096 bytes by
default) is refused with 40041 (server/server_template.go), a title parameter over 1024 bytes with 40057
(server/server.go) and a template over 32 KiB with 40056.
Run from the repository root:  python3 -m unittest discover -s scripts/tests -v
"""
import itertools
import pathlib
import re
import subprocess
import sys
import unittest
import urllib.parse

ROOT = pathlib.Path(__file__).resolve().parents[2]
SERVER = ROOT / "ops" / "monitoring" / "server"
ALERTMANAGER = SERVER / "alertmanager"
EXAMPLE = ALERTMANAGER / "alertmanager.example.yml"
sys.path.insert(0, str(ROOT / "scripts"))
sys.path.insert(0, str(ALERTMANAGER))
from check_ci_parity import read_yaml  # noqa: E402
import ntfy_webhook  # noqa: E402

MESSAGE_LIMIT = 4096
TITLE_PARAMETER_LIMIT = 1024
TEMPLATE_LIMIT = 32 * 1024
TOPIC = "http://<ntfy host>:<port>/<topic>"

# The worst case of each field the templates write whole: Alertmanager's times are RFC 3339 with nanoseconds and an
# offset; ntfy reads the payload as untyped JSON, so a count prints as Go's fmt prints a float64 (sprig's `sub` gives
# an int64, shorter); the receiver is the operator's name for it, up to 64 bytes here.
FIELD_BOUNDS = {
    ".status | title": len("Resolved"),
    ".startsAt": len("2006-01-02T15:04:05.999999999-07:00"),
    ".endsAt": len("2006-01-02T15:04:05.999999999-07:00"),
    ".receiver": 64,
    "sub $n 1": len("-1.2345678901234567e+308"),
}
COUNT = len("-1.2345678901234567e+308")
ACTION = re.compile(r"\{\{(-[ \t\r\n])?(.*?)([ \t\r\n]-)?\}\}", re.S)
SPACE = " \t\r\n"


class Unbounded(Exception):
    pass


def tree(text: str) -> list:
    """The template as nodes: ("text", bytes), ("output", action) and ("block", head, [branch, ...]), with Go's trim
    markers applied to the text beside them."""
    root: list = []
    stack, blocks, position, trim = [root], [], 0, False
    for match in ACTION.finditer(text):
        literal = text[position:match.start()]
        literal = literal.lstrip(SPACE) if trim else literal
        literal = literal.rstrip(SPACE) if match.group(1) else literal
        stack[-1].append(("text", len(literal.encode())))
        action, trim, position = match.group(2).strip(), bool(match.group(3)), match.end()
        if action.split(" ", 1)[0] in ("if", "with", "range"):
            block = ("block", action, [[]])
            stack[-1].append(block)
            blocks.append(block)
            stack.append(block[2][0])
        elif action == "else":
            blocks[-1][2].append([])
            stack[-1] = blocks[-1][2][-1]
        elif action == "end":
            stack.pop()
            blocks.pop()
        else:
            stack[-1].append(("output", action))
    if blocks:
        raise Unbounded(f"unclosed {blocks[-1][1]}")
    tail = text[position:]
    stack[-1].append(("text", len((tail.lstrip(SPACE) if trim else tail).encode())))
    return root


def output_bound(action: str, withs: tuple[str, ...]) -> int:
    if action.startswith("/*") or re.fullmatch(r"\$\w+ := .+", action):
        return 0
    if limit := re.fullmatch(r"trunc (\d+) .+", action) or re.fullmatch(r"substr 0 (\d+) .+", action):
        return int(limit.group(1))
    if action == "." and withs[-1:] == ("with .truncatedAlerts",):
        return COUNT
    if action in FIELD_BOUNDS:
        return FIELD_BOUNDS[action]
    raise Unbounded(f"{{{{ {action} }}}} has no bound")


def bound(nodes: list, max_alerts: int, withs: tuple[str, ...] = ()) -> int:
    """The most bytes the nodes can write when an alert list holds at most max_alerts alerts."""
    total = 0
    for node in nodes:
        if node[0] == "text":
            total += node[1]
        elif node[0] == "output":
            total += output_bound(node[1], withs)
        elif node[1].startswith("range "):
            if node[1] != "range .alerts" or len(node[2]) != 1:
                raise Unbounded(f"{{{{ {node[1]} }}}} ranges over something without a cap")
            total += max_alerts * bound(node[2][0], max_alerts, withs)
        else:
            inner = withs + (node[1],) if node[1].startswith("with ") else withs
            total += max(bound(branch, max_alerts, inner) for branch in node[2])
    return total


def example_receivers() -> list:
    """The receivers the example's comment shows, read as YAML (each line less its `#   `)."""
    lines = EXAMPLE.read_text().splitlines()
    start = next(i for i, line in enumerate(lines) if line.startswith("#   - name: "))
    block = itertools.takewhile(lambda line: line.startswith("#   "), lines[start:])
    return read_yaml("\n".join(line[4:] for line in block) + "\n")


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


class NtfyWebhookTest(unittest.TestCase):

    def test_the_example_sends_nothing_as_shipped(self):
        config = read_yaml(EXAMPLE.read_text())
        self.assertEqual([sorted(receiver) for receiver in config["receivers"]], [["name"]] * 3)
        self.assertNotIn("template=alertmanager", EXAMPLE.read_text())

    def test_each_ntfy_webhook_of_the_example_has_the_templates_and_the_cap(self):
        """Each receiver an alert is routed to has a webhook in the example's comment, and each such webhook is the
        one ntfy_webhook.py writes: the templates inline and max_alerts."""
        config = read_yaml(EXAMPLE.read_text())
        routed = {route["receiver"] for route in config["route"]["routes"]} - {config["route"]["receiver"]}
        receivers = example_receivers()
        self.assertEqual({receiver["name"] for receiver in receivers}, routed)
        encoded = {f"<ntfy/{name}>": urllib.parse.quote(ntfy_webhook.template(name), safe="")
                   for name in ("title.tpl", "message.tpl")}
        for receiver in receivers:
            for hook in receiver["webhook_configs"]:
                with self.subTest(receiver["name"]):
                    shown = re.fullmatch(r"<topic URL>\?priority=(\w+)&template=yes&t=<ntfy/title\.tpl>"
                                         r"&m=<ntfy/message\.tpl>", hook["url"])
                    self.assertIsNotNone(shown, f"not the compact templates: {hook['url']}")
                    self.assertEqual(hook.get("max_alerts"), ntfy_webhook.MAX_ALERTS)
                    self.assertIs(hook.get("send_resolved"), True)
                    url = hook["url"].replace("<topic URL>", TOPIC)
                    for placeholder, text in encoded.items():
                        url = url.replace(placeholder, text)
                    self.assertEqual(read_yaml(ntfy_webhook.webhook(TOPIC, shown.group(1))), [dict(hook, url=url)])

    def test_the_webhook_carries_the_templates_without_their_licence_line(self):
        url = ntfy_webhook.webhook_url("https://ntfy.example.invalid/alerts?auth=token&tpl=alertmanager&p=5&title=x",
                                       "high")
        parts = urllib.parse.urlsplit(url)
        self.assertEqual((parts.scheme, parts.netloc, parts.path, parts.fragment),
                         ("https", "ntfy.example.invalid", "/alerts", ""))
        query = urllib.parse.parse_qsl(parts.query, keep_blank_values=True)
        self.assertEqual([key for key, _ in query], ["auth", "priority", "template", "t", "m"],
                         "a parameter set here is kept from the topic URL, or the topic's own is dropped")
        values = dict(query)
        self.assertEqual((values["auth"], values["priority"], values["template"]), ("token", "high", "yes"))
        for key, name in (("t", "title.tpl"), ("m", "message.tpl")):
            source = (ALERTMANAGER / "ntfy" / name).read_text()
            self.assertTrue(source.startswith(ntfy_webhook.LICENCE), f"{name} lost its licence line")
            self.assertEqual(values[key], source.removeprefix(ntfy_webhook.LICENCE).rstrip("\n"))
            self.assertNotIn("SPDX", values[key])

    def test_the_script_refuses_what_is_not_an_ntfy_topic(self):
        script = str(ALERTMANAGER / "ntfy_webhook.py")
        for argv in (["ftp://ntfy.example.invalid/alerts", "urgent"], ["https://ntfy.example.invalid/", "urgent"],
                     ["https://ntfy.example.invalid/alerts#x", "urgent"], ["https://ntfy.example.invalid/alerts", "loud"]):
            done = subprocess.run([sys.executable, "-I", script, *argv], capture_output=True, text=True, timeout=60)
            self.assertEqual((done.returncode, done.stdout), (2, ""), argv)
        done = subprocess.run([sys.executable, "-I", script, "https://ntfy.example.invalid/alerts", "urgent"],
                              capture_output=True, text=True, timeout=60, check=True)
        self.assertEqual(read_yaml(done.stdout)[0]["max_alerts"], ntfy_webhook.MAX_ALERTS)


class NotificationSizeTest(unittest.TestCase):

    def test_no_notification_passes_ntfys_limits(self):
        for name in ("title.tpl", "message.tpl"):
            template = ntfy_webhook.template(name)
            with self.subTest(name):
                self.assertLessEqual(len(template.encode()), TEMPLATE_LIMIT)
                try:
                    worst = bound(tree(template), ntfy_webhook.MAX_ALERTS)
                except Unbounded as e:
                    self.fail(f"{name}: {e}")
                self.assertLessEqual(worst, MESSAGE_LIMIT, f"{name} can write {worst} bytes for "
                                                           f"{ntfy_webhook.MAX_ALERTS} alerts")
        self.assertLessEqual(len(ntfy_webhook.template("title.tpl").encode()), TITLE_PARAMETER_LIMIT)

    def test_the_bound_reads_go_templates(self):
        """The reader the bound rests on, on templates whose bound is known."""
        cases = {
            "{{ range .alerts }}{{ trunc 5 .x }}, {{ end }}": 3 * 7,
            "{{ if .a }}abc{{ else }}abcdef{{ end }}": 6,
            "a \n {{- trunc 2 .x -}} \n b": 4,
            "{{- /* SPDX-License-Identifier: Apache-2.0 */ -}}\nok": 2,
            "{{ with .truncatedAlerts }}{{ . }} more{{ end }}": COUNT + 5,
            "{{ $n := len .alerts }}é{{ substr 0 16 .startsAt }}": 2 + 16,
        }
        for text, expected in cases.items():
            with self.subTest(text):
                self.assertEqual(bound(tree(text), 3), expected)
        for text in ("{{ .generatorURL }}", "{{ range .alerts }}{{ trunc 3 .x }}{{ end }}{{ . }}",
                     "{{ range .labels }}{{ trunc 3 . }}{{ end }}", "{{ if .a }}x"):
            with self.subTest(text), self.assertRaises(Unbounded):
                bound(tree(text), 3)


if __name__ == "__main__":
    unittest.main()
