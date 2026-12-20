#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Writes the dashboard of the post-quantum prototype's devnet (`scarab-pq`) from this file.

Edit here and rerun (`python3 ops/monitoring/pq/build_dashboard.py`); the JSON is generated, not hand-edited. It is
written beside the general dashboards' provisioning, outside the directory their provider reads, and a provider of
its own (`provisioning/dashboards/pq.yaml`) serves it in the folder "Scarab PQ prototype".

Every query selects `environment="quantum-dingo"`, the label the devnet's collector (`collector.alloy`) puts on
every series. The Scarab names are those of `docs/running/metrics.md`; `DINGO` lists the names read from a Dingo
node, each found in Dingo's source.
"""
import argparse
import importlib.util
import json
import pathlib

HERE = pathlib.Path(__file__).resolve().parent
GRAFANA = HERE.parent / "server" / "grafana"
OUTPUT = GRAFANA / "provisioning" / "dashboards-pq" / "scarab-pq.json"
UID = "scarab-pq"
ENVIRONMENT = 'environment="quantum-dingo"'
NODE = ENVIRONMENT + ', node=~"$node"'
CONTAINERS = ENVIRONMENT + ', container=~"qd-.*"'
WINDOW = "$window"
SCARAB = 'implementation="scarab"'

# What a Dingo node exports of the names below (type; labels), as registered in its source.
DINGO = {
    "dingo_metrics_forgedBlockSize_bytes": "histogram",
    "dingo_ledger_block_transactions_total": "counter; era",
    "dingo_ledger_block_stage_duration_seconds": "histogram; stage",
    "dingo_ledger_block_apply_batch_latency_seconds": "histogram",
    "dingo_database_size_bytes": "gauge; store",
    "dingo_tip_gap_slots": "gauge",
    "dingo_chainsync_blockfetch_latency_seconds": "gauge; peer, connection_id",
    "dingo_ledger_block_adoption_delay_seconds": "histogram",
    "dingo_metrics_blockForgingLatency_seconds": "histogram",
    "dingo_metrics_leader_vrf_eval_duration_seconds": "histogram",
    "dingo_forge_slot_battle_outcomes_total": "counter; result",
    "cardano_node_metrics_blockNum_int": "gauge",
    "cardano_node_metrics_slotNum_int": "gauge",
    "cardano_node_metrics_forks_int": "gauge",
    "cardano_node_metrics_blockfetchclient_blockdelay_s": "gauge",
    "cardano_node_metrics_blockfetchclient_blockdelay_cdfOne": "gauge",
    "cardano_node_metrics_blockfetchclient_blockdelay_cdfThree": "gauge",
    "cardano_node_metrics_blockfetchclient_blockdelay_cdfFive": "gauge",
    "cardano_node_metrics_blockfetchclient_lateblocks": "counter",
    "cardano_node_metrics_Forge_node_is_leader_int": "counter",
    "cardano_node_metrics_Forge_forged_int": "counter",
    "cardano_node_metrics_Forge_adopted_int": "counter",
    "cardano_node_metrics_Forge_could_not_forge_int": "counter",
    "cardano_node_metrics_currentKESPeriod_int": "gauge",
    "cardano_node_metrics_remainingKESPeriods_int": "gauge",
}

spec = importlib.util.spec_from_file_location("build_dashboards", GRAFANA / "build_dashboards.py")
ui = importlib.util.module_from_spec(spec)
spec.loader.exec_module(ui)


def sel(name, extra="", scope=NODE):
    return name + "{" + scope + (", " + extra if extra else "") + "}"


def rate(name, extra="", scope=NODE):
    return f"rate({sel(name, extra, scope)}[{WINDOW}])"


def increase(name, extra=""):
    return f"increase({sel(name, extra)}[{WINDOW}])"


def mean(name, by="node", extra=""):
    return (f"sum by ({by}) ({rate(name + '_sum', extra)}) / "
            f"sum by ({by}) ({rate(name + '_count', extra)})")


def quantile(q, name, by="node", extra=""):
    return f"histogram_quantile({q}, sum by ({by}, le) ({rate(name + '_bucket', extra)}))"


def within(seconds, name):
    """The share of a delay histogram's observations at or under a bound that is one of its buckets."""
    bound = 'le="' + str(seconds) + '"'
    return (f"sum by (node) ({rate(name + '_bucket', bound)}) / "
            f"sum by (node) ({rate(name + '_count')})")


def spread(name, legend="{{node}}", quantiles=(0.5, 0.99), by="node", extra=""):
    """A histogram's mean and quantiles as one panel's queries."""
    return [(mean(name, by, extra), legend + " mean")] + [
        (quantile(q, name, by, extra), f"{legend} p{round(q * 100)}") for q in quantiles]


def series(title, exprs, unit="none", desc="", stack=False):
    return ui.series(title, ui.PROM, exprs, unit=unit, desc=desc, stack=stack)


def build():
    p = ui.Layout()
    form = "node, fields, certificate"
    form_legend = "{{node}} {{fields}} fields, {{certificate}}"
    shim = "scarab_pq_shim_seconds_total"
    calls = "scarab_pq_shim_calls_total"

    def per_call(extra=""):
        return (f"sum by (node, operation) ({rate(shim, extra)}) / "
                f"sum by (node, operation) ({rate(calls, extra)})")

    forging = 'operation=~"kes_key_update|kes_key_sign|vrf_prove"'

    p.row("Sizes")
    p.line(
        (8, series("Scarab: header size by form, mean", [(mean("scarab_header_bytes", form), form_legend)], "bytes",
                   "Headers of the blocks applied, by the number of fields of the header body and by how the "
                   "operational certificate's authority is shown (signed, introduced, reused).")),
        (8, series("Scarab: header size by form, p50 and p99", [
            (quantile(0.5, "scarab_header_bytes", form), form_legend + " p50"),
            (quantile(0.99, "scarab_header_bytes", form), form_legend + " p99")], "bytes",
            "Read from buckets: a value is the upper bound of its bucket at best.")),
        (8, series("Scarab: headers by form, in the window", [
            (f"sum by ({form}) ({increase('scarab_header_bytes_count')})", form_legend)], "short")))
    p.line(
        (8, series("Scarab: block body size", spread("scarab_block_body_bytes"), "bytes",
                   "As the header states it.")),
        (8, series("Scarab: block size", spread("scarab_block_bytes"), "bytes", "As the block was received.")),
        (8, series("Scarab: size of a transaction added to the mempool", spread("scarab_mempool_tx_bytes"), "bytes")))
    p.line(
        (12, series("Dingo: forged block size", spread("dingo_metrics_forgedBlockSize_bytes"), "bytes")),
        (12, series("Dingo: transactions in applied blocks, per second", [
            (f"sum by (node) ({rate('dingo_ledger_block_transactions_total')})", "{{node}}")], "ops")))

    p.row("Validation time and its parts")
    p.line(
        (12, series("Scarab: block validation and application", spread("scarab_block_apply_seconds"), "s")),
        (12, series("Scarab: header verification", spread("scarab_header_verify_seconds"), "s",
                    "The operational certificate, the KES signature and the VRF proof of one header, ahead of the "
                    "header rules.")))
    p.line(
        (12, series("Scarab: post-quantum library, mean time per call by operation", [
            (per_call(), "{{node}} {{operation}}")], "s")),
        (12, series("Scarab: post-quantum calls per second by operation, library and JVM", [
            (f"sum by (node, operation) ({rate(calls)})", "{{node}} library {{operation}}"),
            (f"sum by (node, operation) ({rate('scarab_pq_jvm_calls_total')})", "{{node}} jvm {{operation}}")],
            "ops", "The same operation names under either implementation (--pq-crypto); the JVM's calls are not "
                   "timed, and only it has vrf_output, an output without its proof.")))
    p.line(
        (12, series("Scarab: share of the post-quantum library's time by operation", [
            (f"sum by (node, operation) ({rate(shim)}) / ignoring (operation) group_left "
             f"sum by (node) ({rate(shim)})", "{{node}} {{operation}}")], "percentunit",
            "Of the time inside the library; vrf_verify and vrf_prove are the VRF's share.", stack=True)),
        (12, series("Scarab: post-quantum library time beside the process's CPU time", [
            (f"sum by (node) ({rate(shim)})", "{{node}} library seconds per second"),
            (f"sum by (node) ({rate('process_cpu_seconds_total', SCARAB)})",
             "{{node}} process CPU seconds per second")], "none",
            "The library measures elapsed time inside its calls, the process CPU time on all its threads.")))
    p.line(
        (8, series("Dingo: block stage duration by stage, mean", [
            (mean("dingo_ledger_block_stage_duration_seconds", "node, stage"), "{{node}} {{stage}}")], "s",
            "header_verify is the VRF, KES and signature checks on arrival; validate the ledger rules.")),
        (8, series("Dingo: block stage duration by stage, p99", [
            (quantile(0.99, "dingo_ledger_block_stage_duration_seconds", "node, stage"), "{{node}} {{stage}}")], "s")),
        (8, series("Dingo: block apply batch latency",
                   spread("dingo_ledger_block_apply_batch_latency_seconds"), "s")))

    p.row("Resources")
    p.line(
        (12, series("Containers: CPU (cores)", [
            (f"sum by (container) ({rate('container_cpu_usage_seconds_total', scope=CONTAINERS)})",
             "{{container}}")], "none")),
        (12, series("Containers: memory", [
            (f"sum by (container) ({sel('container_memory_working_set_bytes', scope=CONTAINERS)})",
             "{{container}} working set"),
            (f"sum by (container) ({sel('container_memory_rss', scope=CONTAINERS)})", "{{container}} RSS")],
            "bytes")))
    p.line(
        (8, series("Containers: disk", [
            (f"sum by (container) ({sel('container_fs_usage_bytes', scope=CONTAINERS)})", "{{container}} file system"),
            ], "bytes", "The container's writable layer; a volume is not counted here.")),
        (8, series("Containers: block IO", [
            (f"sum by (container) ({rate('container_fs_reads_bytes_total', scope=CONTAINERS)})", "{{container}} read"),
            (f"sum by (container) ({rate('container_fs_writes_bytes_total', scope=CONTAINERS)})",
             "{{container}} written")], "Bps")),
        (8, series("Containers: network", [
            (f"sum by (container) ({rate('container_network_receive_bytes_total', scope=CONTAINERS)})",
             "{{container}} received"),
            (f"sum by (container) ({rate('container_network_transmit_bytes_total', scope=CONTAINERS)})",
             "{{container}} sent")], "Bps")))
    p.line(
        (8, series("Processes: CPU (cores)", [(rate("process_cpu_seconds_total"), "{{node}} ({{implementation}})")],
                   "none", "As each node reports it.")),
        (8, series("Processes: memory", [
            (sel("process_resident_memory_bytes"), "{{node}} resident"),
            (sel("jvm_memory_bytes_used"), "{{node}} JVM {{area}}"),
            (sel("go_memstats_heap_inuse_bytes"), "{{node}} Go heap in use"),
            (sel("go_memstats_sys_bytes"), "{{node}} Go from the system")], "bytes")),
        (8, series("Dingo: database size", [(sel("dingo_database_size_bytes"), "{{node}} {{store}}")], "bytes")))

    p.row("Chain following")
    tip_block = sel("cardano_node_metrics_blockNum_int")
    tip_slot = sel("cardano_node_metrics_slotNum_int")
    p.line(
        (8, series("Tip block", [(tip_block, "{{node}}")], "short")),
        (8, series("Tip slot", [(tip_slot, "{{node}}")], "short")),
        (8, series("Difference between the selected nodes' tips", [
            (f"max({tip_block}) - min({tip_block})", "blocks"),
            (f"max({tip_slot}) - min({tip_slot})", "slots")], "short",
            "The highest tip less the lowest among the nodes selected; zero with one node.")))
    p.line(
        (8, series("Slots behind the peer's tip", [
            (f"max by (node) ({sel('scarab_peer_tip_slot')}) - max by (node) ({tip_slot})", "{{node}} (Scarab)"),
            (sel("dingo_tip_gap_slots"), "{{node}} (Dingo)")], "short",
            "Scarab: the tip its peer last announced less its own. Dingo: its own gauge.")),
        (8, series("Scarab: reconnections to the peer, in the window", [
            (increase("scarab_peer_reconnects_total"), "{{node}}")], "short")),
        (8, series("Dingo: forks", [(sel("cardano_node_metrics_forks_int"), "{{node}}")], "short")))
    p.line(
        (8, series("Scarab: ChainSync round", spread("scarab_chainsync_round_seconds", quantiles=(0.5, 0.95)), "s",
                   "A pipelined round from the first request to the last reply; it includes waiting at the tip.")),
        (8, series("Scarab: fetch of one block", spread("scarab_blockfetch_seconds", quantiles=(0.5, 0.95)), "s")),
        (8, series("Dingo: block fetch latency by peer", [
            (f"max by (node, peer) ({sel('dingo_chainsync_blockfetch_latency_seconds')})", "{{node}} {{peer}}")], "s")))

    p.row("Propagation")
    delays = "Blocks applied within ten minutes of their slot; a block of a catch-up is not observed."
    for title, name in (("arrival at validation", "scarab_block_arrival_delay_seconds"),
                        ("adoption", "scarab_block_adoption_delay_seconds")):
        p.line(
            (12, series(f"Scarab: slot start to {title}", [
                (quantile(q, name), f"{{{{node}}}} p{round(q * 100)}") for q in (0.5, 0.95, 0.99)], "s", delays)),
            (12, series(f"Scarab: share of blocks with {title} within 1, 3 and 5 s", [
                (within(s, name), f"{{{{node}}}} within {s} s") for s in (1, 3, 5)], "percentunit", delays)))
    p.line(
        (12, series("Dingo: slot time to adoption", [
            (quantile(q, "dingo_ledger_block_adoption_delay_seconds"), f"{{{{node}}}} p{round(q * 100)}")
            for q in (0.5, 0.95, 0.99)], "s")),
        (12, series("Dingo: share of blocks adopted within 1, 3 and 5 s", [
            (within(s, "dingo_ledger_block_adoption_delay_seconds"), f"{{{{node}}}} within {s} s")
            for s in (1, 3, 5)], "percentunit")))
    p.line(
        (8, series("Dingo: delay of the last fetched block", [
            (sel("cardano_node_metrics_blockfetchclient_blockdelay_s"), "{{node}}")], "s")),
        (8, series("Dingo: share of fetched blocks within 1, 3 and 5 s, as the node reports it", [
            (sel("cardano_node_metrics_blockfetchclient_blockdelay_cdf" + n), "{{node}} within " + s)
            for n, s in (("One", "1 s"), ("Three", "3 s"), ("Five", "5 s"))], "percentunit")),
        (8, series("Dingo: late blocks, in the window", [
            (increase("cardano_node_metrics_blockfetchclient_lateblocks"), "{{node}}")], "short")))

    p.row("Producer")
    p.line(
        (8, series("Scarab: leader slots and their outcomes, in the window", [
            (increase("cardano_node_metrics_Forge_" + name + "_counter"), "{{node}} " + legend)
            for name, legend in (("node_is_leader", "led"), ("forged", "forged"), ("adopted", "adopted"),
                                 ("didnt_adopt", "not adopted"))], "short")),
        (8, series("Dingo: leader slots and their outcomes, in the window", [
            (increase("cardano_node_metrics_Forge_" + name + "_int"), "{{node}} " + legend)
            for name, legend in (("node_is_leader", "led"), ("forged", "forged"), ("adopted", "adopted"),
                                 ("could_not_forge", "could not forge"))], "short")),
        (8, series("Scarab: leader slots in the schedule, by epoch", [
            (sel("scarab_forge_scheduled_leader_slots"), "{{node}} {{epoch}}")], "short")))
    p.line(
        (8, series("Scarab: leadership check to block signed", spread("scarab_forge_block_seconds"), "s",
                   "The check, the mempool snapshot, the body, the KES evolution if one is due and the signature.")),
        (8, series("Scarab: slot start to adoption of the forged block", spread("scarab_forge_adoption_seconds"), "s")),
        (8, series("KES periods", [
            (sel("cardano_node_metrics_currentKESPeriod_int"), "{{node}} current"),
            (sel("cardano_node_metrics_remainingKESPeriods_int"), "{{node}} remaining")], "short")))
    p.line(
        (12, series("Scarab: KES signing and evolution and VRF proving, mean time per call", [
            (per_call(forging), "{{node}} {{operation}}")], "s")),
        (12, series("Scarab: KES signing and evolution and VRF proving, calls per second", [
            (f"sum by (node, operation) ({rate(calls, forging)})", "{{node}} {{operation}}")], "ops")))
    p.line(
        (8, series("Dingo: block forging latency", spread("dingo_metrics_blockForgingLatency_seconds"), "s")),
        (8, series("Dingo: leader VRF evaluation", spread("dingo_metrics_leader_vrf_eval_duration_seconds"), "s")),
        (8, series("Dingo: slot battles by result, in the window", [
            (f"sum by (node, result) ({increase('dingo_forge_slot_battle_outcomes_total')})",
             "{{node}} {{result}}")], "short")))

    nodes = f"label_values(up{{{ENVIRONMENT}}}, node)"
    return {
        "uid": UID, "title": "Scarab PQ prototype", "tags": ["scarab", "pq"],
        "description": "The post-quantum devnet's nodes side by side: sizes, validation time and the post-quantum "
                       "library's part in it, resources, chain following, propagation and forging. A panel is empty "
                       "for a node that does not export its metric.",
        "editable": False, "graphTooltip": 1, "time": {"from": "now-1h", "to": "now"}, "refresh": "30s",
        "timepicker": {"refresh_intervals": ["10s", "30s", "1m", "5m", "15m"]},
        "templating": {"list": [
            {"name": "node", "label": "Node", "type": "query", "datasource": ui.PROM,
             "query": {"query": nodes, "refId": "node-variable"}, "definition": nodes,
             "refresh": 2, "includeAll": True, "multi": True,
             "current": {"text": ["All"], "value": ["$__all"]}, "sort": 1},
            {"name": "window", "label": "Rate window", "type": "custom", "query": "1m,5m,15m,1h",
             "options": [{"text": w, "value": w, "selected": w == "5m"} for w in ("1m", "5m", "15m", "1h")],
             "current": {"text": "5m", "value": "5m"}}]},
        "panels": p.panels, "schemaVersion": 39, "version": 1,
    }


if __name__ == "__main__":
    cli = argparse.ArgumentParser(description=__doc__)
    cli.add_argument("--output", type=pathlib.Path, default=OUTPUT)
    args = cli.parse_args()
    args.output.parent.mkdir(parents=True, exist_ok=True)
    args.output.write_text(json.dumps(build(), indent=2) + "\n")
    print("wrote", args.output)
