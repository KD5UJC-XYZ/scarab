#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Counts mainnet's registered pools by number of owners, from the public Koios API.

    python3 mainnet_owners.py fetch SNAPSHOT.json    # pool_list (registered) and pool_info, as returned
    python3 mainnet_owners.py table SNAPSHOT.json    # prints mainnet-owners.tsv

The snapshot is not published: it holds every pool's metadata. The table depends on the epoch it was read in."""
import collections
import json
import sys
import time
import urllib.request

API = "https://api.koios.rest/api/v1"


def call(url, body=None):
    data = json.dumps(body).encode() if body is not None else None
    req = urllib.request.Request(url, data=data, headers={"content-type": "application/json", "accept": "application/json"})
    with urllib.request.urlopen(req, timeout=60) as r:
        return json.load(r)


def fetch(path):
    tip = call(API + "/tip")[0]
    ids, offset = [], 0
    while True:
        page = call(f"{API}/pool_list?select=pool_id_bech32&pool_status=eq.registered&offset={offset}&limit=1000")
        ids += [p["pool_id_bech32"] for p in page]
        if len(page) < 1000:
            break
        offset += 1000
    pools = []
    for i in range(0, len(ids), 50):
        pools += call(API + "/pool_info", {"_pool_bech32_ids": ids[i : i + 50]})
        time.sleep(0.3)
    with open(path, "w") as f:
        json.dump({"epoch": tip["epoch_no"], "block_time": tip["block_time"], "pools": pools}, f)


def table(path):
    with open(path) as f:
        snap = json.load(f)
    pools = snap["pools"]
    stake = lambda p: int(p.get("active_stake") or 0)
    total = sum(stake(p) for p in pools)
    by = collections.defaultdict(list)
    for p in pools:
        by[len(p.get("owners") or [])].append(p)
    print(f"# mainnet, Koios pool_list (pool_status registered) and pool_info, epoch {snap['epoch']}, {len(pools)} pools")
    print("owners\tpools\tpools_with_at_least\tactive_stake_lovelace\tactive_stake_share_with_at_least")
    for k in sorted(by):
        at_least = [p for n, ps in by.items() if n >= k for p in ps]
        share = sum(stake(p) for p in at_least) / total
        print(f"{k}\t{len(by[k])}\t{len(at_least)}\t{sum(stake(p) for p in by[k])}\t{share:.4f}")


if __name__ == "__main__":
    {"fetch": fetch, "table": table}[sys.argv[1]](sys.argv[2])
