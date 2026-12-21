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
# the container of a selected node: the devnet names a node's container qd-<node>
NODE_CONTAINERS = ENVIRONMENT + ', container=~"qd-$node"'
WINDOW = "$window"
SCARAB = 'implementation="scarab"'
G1_PAUSES = 'gc=~"G1 (Young|Old) Generation"'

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
    "dingo_blockfetch_block_delay_seconds": "histogram; kind",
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
    "cardano_node_metrics_connectionManager_incomingConns": "gauge",
    "cardano_node_metrics_connectionManager_outgoingConns": "gauge",
    "cardano_node_metrics_peerSelection_KnownPeers": "gauge",
    "cardano_node_metrics_peerSelection_EstablishedPeers": "gauge",
    "cardano_node_metrics_peerSelection_ActivePeers": "gauge",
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
    """The share of a delay histogram's observations at or under a whole number of seconds that is one of its
    buckets. The bound is matched in both of its spellings: a node serves `le="1"` or `le="1.0"`, and the series
    stored are of the second."""
    bound = f'le=~"{seconds}|{seconds}[.]0"'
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
    verify = "scarab_header_verify_seconds"
    header_work = [
        (mean(verify, "node, work"), "{{node}} {{work}} mean"),
        (quantile(0.99, verify, "node, work"), "{{node}} {{work}} p99")]
    header_work_desc = (
        "One check of a header's operational certificate, KES signature and VRF proof, per peer that announces "
        "the header. Verified: when the check began, no operational certificate verdict was kept or being "
        "computed for the header and no other check of it was under way, so the signatures were verified. "
        "Reused: the verdict was kept, or another check of the header was under way, and this one found its "
        "verdicts or waited for them.")
    applied = f"sum by (node) ({rate('scarab_blocks_applied_total')})"
    verified = 'work="Verified"'
    header_per_block = [
        (f"sum by (node) ({rate(verify + '_sum', verified)}) / {applied}",
         "{{node}} seconds of verification per applied block"),
        (f"sum by (node, work) ({rate(verify + '_count')}) / ignoring (work) group_left {applied}",
         "{{node}} {{work}} checks per applied block")]
    header_per_block_desc = (
        "The time of the checks that verified signatures, and the number of checks of each kind, over the blocks "
        "applied in the same window. A header whose block is not applied (a fork's) is in the numerator only.")
    process_desc = (
        "From a block reaching the block rules to the event of its commit: the rules, the write of the block to "
        "the store and the publication of the new chain. Blocks committed together share the commit, so in a "
        "catch-up an earlier block of a batch also waits for the rules of the later ones.")
    p.line(
        (12, series("Scarab: block validation and application", spread("scarab_block_apply_seconds"), "s")),
        (12, series("Scarab: header checks by the work they did", header_work, "s", header_work_desc)))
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
    p.line(
        (12, series("Scarab: header verification per applied block", header_per_block, "none",
                    header_per_block_desc)),
        (12, series("Scarab: one block from validation to commit", spread("scarab_block_process_seconds"), "s",
                    process_desc)))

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
    for title, name in (("BlockFetch delivery", "scarab_blockfetch_block_delay_seconds"),
                        ("arrival at validation", "scarab_block_arrival_delay_seconds"),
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

    p.row("Dingo beside Scarab (same host)")
    both = "{{node}} ({{implementation}})"
    p.line(
        (8, series("Both: blocks behind the highest tip among the selected nodes", [
            (f"scalar(max({tip_block})) - {tip_block}", both)], "short",
            "The highest tip block number among the nodes selected less each node's own, both from "
            "cardano_node_metrics_blockNum_int, which each implementation sets to its ledger tip's block number.")),
        (8, series("Both: slots behind the highest tip among the selected nodes", [
            (f"scalar(max({tip_slot})) - {tip_slot}", both)], "short",
            "The highest tip slot among the nodes selected less each node's own, both from "
            "cardano_node_metrics_slotNum_int, the slot of each node's tip.")),
        (8, series("Both: growth of the tip block number, blocks per minute", [
            (f"60 * deriv({sel('cardano_node_metrics_blockNum_int')}[{WINDOW}])", both)], "short",
            "The slope of each node's tip block number over the rate window, the same gauge on both; a rollback "
            "lowers it. Neither node's own counter of applied blocks is used: Dingo's counts a block again when "
            "its apply is retried, Scarab's leaves out the replay at a start.")))
    adoption = ("scarab_block_adoption_delay_seconds", "dingo_ledger_block_adoption_delay_seconds")
    p.line(
        (8, series("Both: switches to another fork since each process started", [
            (sel("cardano_node_metrics_forks_counter"), both), (sel("cardano_node_metrics_forks_int"), both)],
            "short",
            "Scarab counts every rollback of its chain of at least one block; Dingo counts each time it admits a "
            "header after a rollback of its ChainSync client. Both start at zero when the process starts, so "
            "compare changes, not totals, between processes of different ages.")),
        (8, series("Both: slot start to adoption, p50 and p95", [
            (quantile(q, name), f"{{{{node}}}} p{round(q * 100)}") for name in adoption for q in (0.5, 0.95)], "s",
            "Wall clock less the start of the block's slot when the block is the node's ledger tip: Scarab once "
            "the block is applied to the ledger state, for a block applied within ten minutes of its slot; Dingo "
            "once the committed tip is visible, while it is at the tip. The two histograms have different "
            "buckets, so a quantile is the upper bound of a different bucket on each.")),
        (8, series("Both: share of blocks adopted within 1, 3 and 5 s", [
            (within(s, name), f"{{{{node}}}} within {s} s") for name in adoption for s in (1, 3, 5)],
            "percentunit",
            "The same two adoption delays, read at the bounds 1, 3 and 5 s, which are buckets of both histograms.")))
    delivery = ("scarab_blockfetch_block_delay_seconds", "dingo_blockfetch_block_delay_seconds")
    p.line(
        (8, series("Both: slot start to BlockFetch delivery, p50 and p95", [
            (quantile(q, name), f"{{{{node}}}} p{round(q * 100)}") for name in delivery for q in (0.5, 0.95)], "s",
            "Wall clock less the start of the block's slot when the BlockFetch client delivers the block, before "
            "it is validated, on both. Scarab leaves out a block delivered more than ten minutes after its slot; "
            "Dingo observes only while it is at the tip. Scarab's buckets are Dingo's and one more at 600 s.")),
        (8, series("Both: share of blocks delivered within 1, 3 and 5 s", [
            (within(s, name), f"{{{{node}}}} within {s} s") for name in delivery for s in (1, 3, 5)],
            "percentunit",
            "The same two delivery delays, read at the bounds 1, 3 and 5 s, which are buckets of both histograms.")),
        (8, series("Both: connections by who opened them", [
            (sel("scarab_connections_opened", 'opener="Peer"'), "{{node}} opened by the peer"),
            (sel("scarab_connections_opened", 'opener="Us"'), "{{node}} opened by the node"),
            (sel("cardano_node_metrics_connectionManager_incomingConns"), "{{node}} opened by the peer"),
            (sel("cardano_node_metrics_connectionManager_outgoingConns"), "{{node}} opened by the node")], "short",
            "Node-to-node connections counted once each, by the side that opened them. Scarab counts a "
            "connection from its negotiation until it starts to close; Dingo while its connection manager "
            "tracks it.")))
    p.line(
        (6, series("Scarab: connections by use", [
            (sel("cardano_node_metrics_connectionManager_inboundConns_int"), "{{node}} inbound"),
            (sel("cardano_node_metrics_connectionManager_outboundConns_int"), "{{node}} outbound")], "short",
            "Counted by what a connection is used for now, as the Haskell node counts: a duplex connection both "
            "sides use is in both series, so their sum can exceed the number of connections. Dingo exports no "
            "such count.")),
        (6, series("Scarab: header checks by the work they did", header_work, "s", header_work_desc)),
        (6, series("Scarab: header verification per applied block", header_per_block, "none",
                   header_per_block_desc)),
        (6, series("Dingo: header verification stages of one block", [
            (expr, legend) for stage in ("header_verify", "deferred_header_verify")
            for expr, legend in spread("dingo_ledger_block_stage_duration_seconds", "{{node}} {{stage}}", (0.99,),
                                       "node, stage", f'stage="{stage}"')], "s",
            "header_verify: the VRF, KES and signature checks of a fetched block's header on its arrival, or "
            "only the checks against state when ChainSync verified that header already. deferred_header_verify: "
            "the check, and the verification where it was left to the apply. Each once per block.")))
    p.line(
        (8, series("Scarab: validation and application of one block", spread("scarab_block_apply_seconds",
                                                                              quantiles=(0.99,)), "s",
                   "The time of the block rules for one block: its validation and its application to the ledger "
                   "state, without the commit.")),
        (8, series("Scarab: one block from validation to commit",
                   spread("scarab_block_process_seconds", quantiles=(0.99,)), "s", process_desc)),
        (8, series("Dingo: apply of one committed batch of blocks",
                   spread("dingo_ledger_block_apply_batch_latency_seconds", quantiles=(0.99,)), "s",
                   "From the start of applying a batch of blocks in one database transaction to its tip being "
                   "published, the commit included; a batch is one block at the tip and up to 50 in a catch-up. "
                   "At the tip it is the pair of Scarab's validation to commit; in a catch-up it covers a batch.")))
    p.line(
        (8, series("Both: peers known, established and active", [
            (sel(f"cardano_node_metrics_peerSelection_{kind}Peers{suffix}"), "{{node}} " + kind.lower())
            for suffix in ("_int", "") for kind in ("Known", "Established", "Active")], "short",
            "The outbound governor's counts on both, under the Haskell node's names: known is every peer it "
            "holds, established those with a connection (warm or hot), active the hot ones.")),
        (8, series("Both: CPU of the process and of its container (cores)", [
            (rate("process_cpu_seconds_total"), "{{node}} process"),
            (f"sum by (container) ({rate('container_cpu_usage_seconds_total', scope=NODE_CONTAINERS)})",
             "{{container}} container")], "none",
            "Process: the CPU time each process reports of itself. Container: the CPU time Docker accounts to "
            "the node's container, the same source for both implementations.")),
        (8, series("Both: memory of the process and of its container", [
            (sel("process_resident_memory_bytes"), "{{node}} process resident"),
            (f"sum by (container) ({sel('container_memory_rss', scope=NODE_CONTAINERS)})",
             "{{container}} container anonymous"),
            (f"sum by (container) ({sel('container_memory_working_set_bytes', scope=NODE_CONTAINERS)})",
             "{{container}} container working set")], "bytes",
            "Resident: the process's resident set as it reports it. Anonymous: the container's memory not backed "
            "by a file. Working set: the container's usage less inactive file pages, so it counts the page "
            "cache in use.")))
    p.line(
        (8, series("Both: heap in use, by each runtime's own accounting", [
            (sel("jvm_memory_bytes_used", 'area="heap"'), "{{node}} JVM heap used"),
            (sel("go_memstats_heap_alloc_bytes"), "{{node}} Go heap objects")], "bytes",
            "JVM: the heap the JVM reports as used. Go: the bytes of allocated heap objects. Each includes "
            "garbage not yet collected, and neither includes memory outside the heap (JVM metaspace and code, "
            "Go stacks, memory a native library or a mapped file holds).")),
        (8, series("Both: share of time in garbage collection pauses", [
            (f"sum by (node) ({rate('jvm_gc_collection_seconds_total', G1_PAUSES)})",
             "{{node}} JVM, G1 young and old collections"),
            (rate("go_gc_duration_seconds_sum"), "{{node}} Go, stop-the-world pauses")], "percentunit",
            "Go: the runtime's total stop-the-world pause time. JVM: the collection time of G1's young and old "
            "collectors, whose collections stop the application; the concurrent collector's time is left out. "
            "The JVM's figure is in whole milliseconds per collector.")),
        (8, series("Both: network and block IO of each container", [
            (f"sum by (container) ({rate('container_network_receive_bytes_total', scope=NODE_CONTAINERS)})",
             "{{container}} received"),
            (f"sum by (container) ({rate('container_network_transmit_bytes_total', scope=NODE_CONTAINERS)})",
             "{{container}} sent"),
            (f"sum by (container) ({rate('container_fs_reads_bytes_total', scope=NODE_CONTAINERS)})",
             "{{container}} read from disk"),
            (f"sum by (container) ({rate('container_fs_writes_bytes_total', scope=NODE_CONTAINERS)})",
             "{{container}} written to disk")], "Bps",
            "Bytes on all of the container's network interfaces and bytes read from and written to block "
            "devices, as Docker accounts them to each container; the same source for both implementations.")))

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
