#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Build the fleet dashboard from the pinned Musashi JSONs and Intersect's metric panels."""
import argparse
import hashlib
import itertools
import json
import re
import urllib.request
from pathlib import Path

MUSASHI = "f29ddfb0e04ee76d80a2b95898e36c2fc410f35f"
RAW = "https://raw.githubusercontent.com"
CARDANO_NODE = "78843ec2cf0b43fd323387224c60df66acc636c5"
TOPICS = ("throughput", "forging", "voting", "diffusion", "txsubmission", "leiosdb", "call-trace")
PROM = {"type": "prometheus", "uid": "prometheus"}
UID = "scarab-leios"
OUTPUT = Path(__file__).resolve().parents[1] / "server/grafana/dashboards/scarab-leios.json"
NODE = 'environment="leios", instance=~"$instance"'


INPUT_SHA256 = {
    "w49-call-trace": "976256d36102d893b1055d45ae4f3476039cf9b8812fc408024d99672fe9cf90",
    "w49-diffusion": "39e1412cc72adef06c03f52524f68ffd574b16d6dd3a5f85b84b2721ce18c9e6",
    "w49-forging": "487adba8f588c6180245fb5e0b1abfe322a15996b3a4c71a288817369b87eb49",
    "w49-leiosdb": "34627f67583f8c3fca8a01d8336afe790731bd1b6b2c8619ad5c81e35da0b625",
    "w49-throughput": "bae86eea26df88b67419d13dfe27c31df5bb1095b9426102b96feec31d46f74b",
    "w49-txsubmission": "f0d9e9b77fe7909c853de0801f1ff7b05231105df1320f0310456b6db4d7b9e0",
    "w49-voting": "b45b986df848b8d6d9b2d4af14735eef5f05dc6e583add6909941ec8334e63ff",
    "node-metrics": "addb2d1e3c63f5978c3098e00c9bc62c35155911289b27b7734120a1ba290a33",
}


def inputs(directory, name, url):
    if directory:
        data = (directory / f"{name}.json").read_bytes()
    else:
        with urllib.request.urlopen(url, timeout=30) as response:
            data = response.read()
    if hashlib.sha256(data).hexdigest() != INPUT_SHA256[name]:
        raise ValueError(f"{name} does not match the pinned dashboard input")
    return json.loads(data)


def objects(value):
    if isinstance(value, list):
        for child in value:
            yield from objects(child)
    if isinstance(value, dict):
        yield value
        for child in value.values():
            yield from objects(child)


def scope(expr):
    """Restrict node observations to this fleet. The load generator is a separate network input."""
    def selector(match):
        labels = match[1]
        if not re.match(r'(?:\w+\s*(?:=|!))', labels):
            return match[0]  # LogQL templates and Grafana variable interpolation
        if 'environment=' not in labels:
            labels += ', environment="leios"'
        if 'instance=' not in labels and 'service="tx-' not in labels:
            labels += ', instance=~"$instance"'
        return "{" + labels + "}"
    if re.fullmatch(r"cardano_node_metrics_\w+", expr):
        return expr + "{" + NODE + "}"
    return re.sub(r"(?<![{$])\{([^{}]+)\}", selector, expr)


def panel(title, expr, unit="short", legend="{{instance}}"):
    return {"type": "timeseries", "title": title, "datasource": PROM,
            "targets": [{"refId": "A", "datasource": PROM, "expr": expr, "legendFormat": legend}],
            "fieldConfig": {"defaults": {"unit": unit, "custom": {"spanNulls": False}}, "overrides": []}}


def build(directory=None):
    counter = itertools.count(1)
    fleet = 'label_values(up{job="integrations/cardano-node",environment="leios"},instance)'
    variables = {"instance": {"name": "instance", "label": "Nodes", "type": "query", "datasource": PROM,
                              "query": {"query": fleet, "qryType": 1, "refId": "nodes"},
                              "refresh": 2, "multi": True, "includeAll": True,
                              "current": {"text": ["All"], "value": ["$__all"]}}}
    panels = []
    links = []
    y = 0

    def section(title, children, collapsed=True):
        nonlocal y
        row = {"type": "row", "title": title, "id": next(counter), "collapsed": collapsed,
               "gridPos": {"x": 0, "y": y, "w": 24, "h": 1}, "panels": []}
        panels.append(row)
        y += 1
        for i, p in enumerate(children):
            if "id" not in p:
                p["id"] = next(counter)
            p["gridPos"] = {"x": 12 * (i % 2), "y": y + 9 * (i // 2), "w": 12, "h": 9}
        if collapsed:
            row["panels"] = children
        else:
            panels.extend(children)
            y += 9 * ((len(children) + 1) // 2)

    node = "{" + NODE + "}"
    cmp = '{job="leios-cmp",node=~"$instance"}'
    section("Selected nodes", [
        panel("Metrics endpoint up", 'up{job="integrations/cardano-node",' + NODE + '}'),
        panel("Chain tip", "cardano_node_metrics_blockNum_int" + node),
        panel("Mempool size", "cardano_node_metrics_mempoolBytes_int" + node, "bytes"),
        panel("Votes by outcome (1 h)", "sum by (node, outcome, reason) (increase(leioscmp_votes_total" + cmp + "[1h]))",
              legend="{{node}} {{outcome}} {{reason}}"),
        panel("Endorser block stages (1 h)", 'sum by (node, stage) (increase(leioscmp_stage_events_total{job="leios-cmp",kind="eb",node=~"$instance"}[1h]))',
              legend="{{node}} {{stage}}"),
        panel("Median endorser block validation time", "histogram_quantile(0.5, sum by (le,node) (rate(leioscmp_eb_validation_seconds_bucket" + cmp + "[15m])))",
              "s", "{{node}}")], False)

    section("Observed forging and transaction load", [
        panel("Blocks forged by kind (1 h)", "sum by (node,kind) (increase(leioscmp_forged_total" + cmp + "[1h]))",
              legend="{{node}} {{kind}}"),
        panel("Transactions in forged ranking blocks (1 h)", "increase(leioscmp_forged_rb_txs_total" + cmp + "[1h])",
              legend="{{node}}"),
        panel("Transactions in forged endorser blocks (1 h)", "increase(leioscmp_forged_eb_txs_total" + cmp + "[1h])",
              legend="{{node}}"),
        panel("Forged endorser block closure bytes (1 h)", "increase(leioscmp_forged_eb_bytes_total" + cmp + "[1h])",
              "bytes", "{{node}}"),
        panel("New mempool transactions per second", "rate(leioscmp_mempool_added_total" + cmp + "[5m])",
              "ops", "{{node}}"),
        panel("Adaptive endorser block capacity scale", "leioscmp_eb_capacity_scale" + cmp,
              "percentunit", "{{node}}")])

    for topic in TOPICS:
        source = inputs(directory, "w49-" + topic, f"{RAW}/input-output-hk/ouroboros-leios/{MUSASHI}/demo/proto-devnet/config/dashboards/cardano-leios-{topic}.json")
        for obj in objects(source):
            if obj.get("uid") == "mimir":
                obj["uid"] = "prometheus"
        if topic == "voting":
            for link in source.get("links", []):
                link["url"] = link["url"].replace("/d/cardano-leios-voting/", "/d/" + UID + "/")
                links.append(link)
        for var in source["templating"]["list"]:
            if var["name"] not in variables:
                query = var.get("query")
                if isinstance(query, dict) and "stream" in query:
                    query["stream"] = scope(query["stream"])
                if var["name"] == "threshold":
                    for obj, field in ((var, "definition"), (query, "query")):
                        obj[field] = obj[field].replace("leios_logmetrics_leios_vote_threshold",
                                                        'leios_logmetrics_leios_vote_threshold{environment="leios"}')
                variables[var["name"]] = var
        # Preserve every data panel, its transforms, expression targets and local panel references.
        children = []
        group = ""
        for p in source["panels"]:
            if p["type"] == "row":
                group = p["title"].split(" — ")[0]
                children.extend((group, child) for child in p.get("panels", []))
            else:
                children.append((group, p))
        ids = {}
        for _, p in children:
            # The upstream throughput file assigns the same ID to two unrelated panels.
            old = p["id"]
            p["id"] = next(counter)
            ids[old] = p["id"] if old not in ids else None
        for group, p in children:
            if topic == "forging" and group:
                p["title"] = group + " · " + p["title"]
            if topic == "voting" and p["title"] == "Accepted votes per seat":
                # Grafana dispatches a non-mixed panel through its panel-level datasource.
                p["datasource"] = p["targets"][0]["datasource"]
            if topic == "voting" and p["title"] in {"Best EB tally in flight (rolling)", "Per-EB peak tally over time"}:
                # Grafana field thresholds are fixed numbers. Display the measured quorum in the description.
                p["description"] = p["description"].split("The dashed line")[0] + (
                    "The dashed line is a fixed 75% guide. The observed certification threshold is ${threshold}."
                )
            for obj in objects(p):
                if isinstance(obj.get("expr"), str):
                    expr = obj["expr"]
                    # The upstream per-instance target for ranking-block CPU points at endorser blocks.
                    if topic == "forging" and group == "Ranking Block" and p["title"].endswith("Total Tx Time"):
                        expr = expr.replace("Forge_endorser_block_", "Forge_ranking_block_")
                    if topic == "voting" and p["title"] == "Accepted votes per seat":
                        expr = expr.replace('$__rate_interval', '$__auto').replace('instance=~"$instance"', 'instance="$tallyInstance"')
                    obj["expr"] = scope(expr)
                if "panelId" in obj:
                    obj["panelId"] = ids[obj["panelId"]]
                    if obj["panelId"] is None:
                        raise ValueError(f"ambiguous upstream panel reference in {topic}")
                if isinstance(obj.get("url"), str) and "/d/cardano-leios-voting" in obj["url"]:
                    url = obj["url"].replace("/d/cardano-leios-voting", "/d/" + UID)
                    obj["url"] = re.sub(r"viewPanel=(\d+)", lambda m: f"viewPanel={ids[int(m[1])]}", url)
        section(source["title"].removeprefix("Cardano Leios - "), [p for _, p in children])

    source = inputs(directory, "node-metrics", f"{RAW}/IntersectMBO/cardano-node/{CARDANO_NODE}/bench/grafana-datasource/dashboards/node-metrics.json")
    metrics = []
    for p in source["panels"]:
        if p["type"] == "timeseries":
            metric = p["targets"][0]["queryText"].split("[")[0]
            metrics.append(panel(p["title"], metric + node, p["fieldConfig"]["defaults"]["unit"]))
    metrics.append(panel("Node uptime", "time() - process_start_time_seconds" + node, "s"))
    section("Intersect cardano-node metrics", metrics)
    return {"uid": UID, "title": "Leios", "schemaVersion": 40, "version": 1, "timezone": "browser",
            "description": "Musashi W49 Leios measurements for the selected nodes. Load-generator rates describe the network input. Single-observer tally and fan-in tables use their own source selector. Missing samples mean the source did not report the measurement.",
            "links": links, "tags": ["scarab", "leios"], "editable": False, "refresh": "30s",
            "time": {"from": "now-1h", "to": "now"}, "templating": {"list": list(variables.values())},
            "panels": panels}


if __name__ == "__main__":
    cli = argparse.ArgumentParser(description=__doc__)
    cli.add_argument("--inputs", type=Path, help="offline directory of w49-<topic>.json and node-metrics.json")
    cli.add_argument("--output", type=Path, default=OUTPUT)
    args = cli.parse_args()
    args.output.write_text(json.dumps(build(args.inputs), indent=2, ensure_ascii=False) + "\n")
