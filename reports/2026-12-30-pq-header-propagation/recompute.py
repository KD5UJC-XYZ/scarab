#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""recompute.py [DIR]: prints every table of the README, and the supporting tables it cites, from the TSV files in DIR
(default: this script's directory). Standard library only. Percentiles are nearest-rank: the value at rank ceil(p * n) of
the sorted sample."""
import time, csv, math, os, sys, collections

DIR = sys.argv[1] if len(sys.argv) > 1 else os.path.dirname(os.path.abspath(__file__))
GENESIS = {'614780f0': 'DINGO-issued', '96f50359': 'BEAN-issued'}
SYSTEM_START = 1797584192  # 2026-12-18T08:56:32Z, 1-second slots


def tsv(name):
    with open(os.path.join(DIR, name)) as f:
        return list(csv.DictReader(f, delimiter='\t'))


def pct(v, p):
    v = sorted(v)
    return v[max(0, math.ceil(p * len(v)) - 1)] if v else None


def dist(v, ps=(0.5, 0.9, 0.95, 0.99)):
    return [len(v)] + [pct(v, p) for p in ps] + [max(v) if v else None]


def fmt(x):
    if x is None or x == '':
        return '-'
    if isinstance(x, float):
        return f'{x:,.0f}' if abs(x) >= 100 else f'{x:,.1f}'
    return f'{x:,}' if isinstance(x, int) else str(x)


def table(head, rows):
    print('| ' + ' | '.join(head) + ' |')
    print('|' + '---|' * len(head))
    for r in rows:
        print('| ' + ' | '.join(fmt(x) for x in r) + ' |')
    print()


def body_bin(b):
    b = int(b)
    return 'empty (4 B)' if b <= 4 else '5 B to 8 KiB' if b <= 8192 else '8-16 KiB' if b <= 16384 else '16-32 KiB' if b <= 32768 else 'over 32 KiB'


def day(slot):
    return time.strftime('%Y-%m-%d', time.gmtime(SYSTEM_START + int(slot)))


BINS = ['empty (4 B)', '5 B to 8 KiB', '8-16 KiB', '16-32 KiB', 'over 32 KiB']
pool_name = lambda i: GENESIS.get(i, 'other pools')

# ---------------------------------------------------------------- 0, 1. relay probe
probe = tsv('probe.tsv')
relays = {r['relay']: r for r in tsv('relays.tsv')}
live = [r for r, x in relays.items() if x['usedInLags'] == 'yes']
print('## 0. The relays\n')
table(['relay', 'public association', 'network holding the address', 'registry', 'keep-alive RTT median (ms)', 'kernel RTT median (ms)',
       'headers announced', 'in the lags'],
      [[x['relay'], x['association'], x['network'], x['registry'], x['rttMedianMs'], x['tcpSrttMedianMs'], x['headers'], x['usedInLags']]
       for x in relays.values()])
by_block = collections.defaultdict(dict)
meta = {}
for r in probe:
    if r['relay'] not in live or not r['rttMs'] or not r['firstReadMs']:
        continue
    by_block[r['hash']][r['relay']] = (float(r['firstReadMs']), float(r['rttMs']), float(r['fetchMs']) if r['fetchMs'] else None,
                                       float(r['callbackMs']) - float(r['firstReadMs']))
    meta[r['hash']] = r
LATE_MS = 30000  # an announcement this long after the first is a stall or a reconnection, not propagation
first_of, first_raw, lag_c, lag_u, at_first, at_last = {}, {}, collections.defaultdict(list), collections.defaultdict(list), {}, {}
for h, a in by_block.items():
    corr = {r: x[0] - x[1] / 2 for r, x in a.items()}
    f = min(corr, key=corr.get)
    corr = {r: c for r, c in corr.items() if c - corr[f] <= LATE_MS}
    first_of[h], at_first[h] = f, corr[f]
    first_raw[h] = min(corr, key=lambda r: a[r][0])
    if len(corr) == len(live):
        at_last[h] = max(corr.values())
    fu = min(a[r][0] for r in corr)
    for r in corr:
        if r != f:
            lag_c[(h, r)] = corr[r] - corr[f]
            lag_u[(h, r)] = a[r][0] - fu
gen = [h for h in by_block if meta[h]['issuer'] in GENESIS]
print(f'## 1. Relay probe: {len(by_block)} blocks, relays used {", ".join(live)}\n')
print('Estimated announcement at a relay = the read that returned the first mux header of its RollForward, less half the relay\'s '
      'nearest keep-alive RTT.\n')
print('### 1a. Which relay gave the earliest estimated announcement, by issuing pool\n')
pools = sorted({pool_name(meta[h]['issuer']) for h in by_block}, key=lambda p: (p == 'other pools', p))
rows = []
for p in pools:
    hs = [h for h in by_block if pool_name(meta[h]['issuer']) == p]
    c = collections.Counter(first_of[h] for h in hs)
    rows.append([p, len(hs)] + [c.get(r, 0) for r in live])
table(['issuing pool', 'blocks'] + [f'first at {r}' for r in live], rows)
ab_c = sum(1 for h in gen if first_of[h] in ('A', 'B'))
ab_u = sum(1 for h in gen if first_raw[h] in ('A', 'B'))
no_b = [h for h in gen if 'B' not in by_block[h]]
ab = [abs((by_block[h]['A'][0] - by_block[h]['A'][1] / 2) - (by_block[h]['B'][0] - by_block[h]['B'][1] / 2)) for h in gen
      if 'A' in by_block[h] and 'B' in by_block[h]]
print(f'Genesis pools\' blocks: A or B first for {ab_c} of {len(gen)} with the RTT/2 correction and {ab_u} of {len(gen)} without it. '
      f'B was not connected for {len(no_b)}; of those, first at ' +
      ', '.join(f'{r} {n}' for r, n in sorted(collections.Counter(first_of[h] for h in no_b).items())) +
      f'. On the {len(ab)} blocks seen at both A and B, the median absolute difference of their estimated announcements was {pct(ab, .5):.1f} ms.\n')
print('### 1b. Each relay\'s lag behind the earliest estimated announcement (ms), genesis pools\' blocks\n')
rows = []
for r in live:
    hs = [h for h in gen if (h, r) in lag_c]
    v = [lag_c[(h, r)] for h in hs]
    u = [lag_u[(h, r)] for h in hs]
    first_n = sum(1 for h in gen if first_of[h] == r)
    rows.append([r, relays[r]['association'], float(relays[r]['rttMedianMs']), first_n, len(v), pct(v, .5), pct(v, .9), pct(v, .99),
                 max(v) if v else None, pct(u, .5)])
table(['relay', 'public association', 'keep-alive RTT median', 'first', 'later', 'lag p50', 'p90', 'p99', 'max',
       'uncorrected p50, same rows'], rows)
print('### 1c. Slot start to the estimated announcement (ms, probe clock), genesis pools\' blocks\n')
rows = []
for p in [x for x in pools if x != 'other pools']:
    hs = [h for h in gen if pool_name(meta[h]['issuer']) == p]
    rows.append([p, 'first relay'] + dist([at_first[h] for h in hs]))
    hl = [h for h in hs if h in at_last]
    rows.append([p, f'last of the {len(live)} (blocks seen at all {len(live)})'] + dist([at_last[h] for h in hl]))
table(['issuing pool', 'relay', 'blocks', 'p50', 'p90', 'p95', 'p99', 'max'], rows)
cc = [h for h in gen if h in at_last]
print(f'Of the {len(cc)} genesis-pool blocks seen at all {len(live)} relays, {sum(1 for h in cc if at_last[h] <= 1000)} '
      f'({100 * sum(1 for h in cc if at_last[h] <= 1000) / len(cc):.1f}%) had their last estimated announcement within 1 s of the slot '
      f'start; the other {len(gen) - len(cc)} genesis-pool blocks were not seen at all {len(live)}.\n')
print('### 1d. By body size, genesis pools\' blocks: slot start to the first relay, and the last relay\'s lag behind it (ms)\n')
rows = []
for b in BINS:
    hs = [h for h in gen if body_bin(meta[h]['bodyBytes']) == b]
    if not hs:
        continue
    spread = [at_last[h] - at_first[h] for h in hs if h in at_last]
    rows.append([b, len(hs), pct([at_first[h] for h in hs], .5), pct([at_first[h] for h in hs], .9), len(spread), pct(spread, .5),
                 pct(spread, .9), max(spread) if spread else None])
table(['body', 'blocks', 'to first relay p50', 'p90', f'blocks seen at all {len(live)}', 'last relay lag p50', 'p90', 'max'], rows)
print('### 1e. Completed fetches, request to return (ms), all blocks\n')
rows = []
for r in live:
    v = [x[2] for h, a in by_block.items() for rr, x in a.items() if rr == r and x[2] is not None]
    rows.append([r, float(relays[r]['rttMedianMs'])] + dist(v)[:3] + [max(v) if v else None])
table(['relay', 'keep-alive RTT median', 'fetches', 'p50', 'p90', 'max'], rows)
print('### 1f. First mux-header read of a RollForward to its callback (ms), against the relay\'s keep-alive RTT\n')
rows = []
for r in live:
    v = [x[3] for a in by_block.values() for rr, x in a.items() if rr == r]
    rows.append([r, float(relays[r]['rttMedianMs'])] + dist(v)[:3] + [min(v) if v else None])
table(['relay', 'keep-alive RTT median', 'headers', 'p50', 'p90', 'min'], rows)
print('### 1h. Roll-backwards the relays announced during the probe\n')
forks = tsv('probe-forks.tsv')
by_relay = ', '.join(f'{r}: {n}' for r, n in sorted(collections.Counter(x['relay'] for x in forks).items()))
print(f'{len(forks)}' + (f' ({by_relay})' if by_relay else '') + '.\n')

# ---------------------------------------------------------------- 2. chain pairs
blocks = tsv('blocks.tsv')
off = tsv('offchain.tsv')
print(f'## 2. Consecutive chain pairs: {len(blocks):,} blocks, slots {blocks[0]["slot"]}-{blocks[-1]["slot"]}, all pools\n')


def count_pairs(keep):
    c = collections.Counter()
    for r in blocks[1:]:
        if keep(r):
            c[(r['prevIssuer'] != r['issuer'], int(r['gap']))] += 1
    return c


def tally(c, ds):
    return sum(c[(True, d)] for d in ds), sum(c[(False, d)] for d in ds)


pairs = count_pairs(lambda r: True)
LONG = range(11, 10 ** 6)
base_d, base_s = tally(pairs, LONG)
p0, n0 = base_d / (base_d + base_s), base_d + base_s


def diff_ci(nd, ns, q0, m0):
    """Difference of this share from the long-gap share, in percentage points, with a two-sample 95% interval (normal
    approximation, counts treated as independent)."""
    n = nd + ns
    p = nd / n
    se = math.sqrt(p * (1 - p) / n + q0 * (1 - q0) / m0)
    d = p - q0
    pts = lambda x: '0.0' if abs(x) < 0.0005 else f'{100 * x:+.1f}'
    return f'{pts(d)} ({pts(d - 1.96 * se)} to {pts(d + 1.96 * se)})', d / se


groups = [('1', [1]), ('2', [2]), ('3', [3]), ('4', [4]), ('5', [5]), ('1-3', [1, 2, 3]), ('6-10', range(6, 11)), ('over 10', LONG)]
rows = []
for name, ds in groups:
    nd, ns = tally(pairs, ds)
    rows.append([name, nd, ns, f'{100 * nd / (nd + ns):.1f}%', diff_ci(nd, ns, p0, n0)[0] if name != 'over 10' else 'reference'])
table(['gap d (s)', 'pairs by different pools', 'pairs by the same pool', 'share by different pools',
       'difference from over 10 s, points (95% interval)'], rows)
gp = count_pairs(lambda r: r['issuer'] in GENESIS and r['prevIssuer'] in GENESIS)
print('Genesis pools only (both blocks of the pair by DINGO or BEAN): ' + '; '.join(
    f'{name} s {nd:,} / {ns:,} ({100 * nd / (nd + ns):.1f}%)' for name, (nd, ns) in
    (('1', tally(gp, [1])), ('1-3', tally(gp, [1, 2, 3])), ('over 10', tally(gp, LONG)))) + '.\n')
slots = int(blocks[-1]['slot']) - int(blocks[0]['slot']) + 1
rates = [sum(1 for r in blocks if r['issuer'] == p) / slots for p in GENESIS]
print(f'Same-slot leadership in {slots:,} slots, taking each genesis pool\'s block rate as its leader rate ({rates[0]:.5f}, '
      f'{rates[1]:.5f}): the model gives {slots * rates[0] * rates[1]:,.0f} joint leads for DINGO and BEAN. Our records do not '
      f'identify how many such pairs occurred.\n')
print('### 2b. By direction, gaps 1-3 s\n')
rows = []
for a, b in (('614780f0', '96f50359'), ('96f50359', '614780f0')):
    for d in (1, 2, 3):
        nd = sum(1 for r in blocks[1:] if int(r['gap']) == d and r['prevIssuer'] == a and r['issuer'] == b)
        ns = sum(1 for r in blocks[1:] if int(r['gap']) == d and r['prevIssuer'] == b and r['issuer'] == b)
        rows.append([f'{GENESIS[a]} -> {GENESIS[b]}', d, nd, ns])
table(['earlier block -> next block', 'gap d', 'a -> b pairs', 'b -> b pairs'], rows)
print('### 2c. Gaps 1-3 s by the earlier block\'s body size, each against the same class above 10 s\n')
rows = []
prev_body = {i: blocks[i - 1]['bodyBytes'] for i in range(1, len(blocks))}
for b in BINS:
    sel = lambda lo, hi, diff: sum(1 for i, r in enumerate(blocks) if i and lo <= int(r['gap']) <= hi
                                   and (r['prevIssuer'] != r['issuer']) == diff and body_bin(prev_body[i]) == b)
    nd, ns, ld, ls = sel(1, 3, True), sel(1, 3, False), sel(11, 10 ** 6, True), sel(11, 10 ** 6, False)
    if nd + ns:
        txt, z = diff_ci(nd, ns, ld / (ld + ls), ld + ls)
        rows.append([b, nd, ns, f'{100 * nd / (nd + ns):.1f}%', f'{100 * ld / (ld + ls):.1f}% ({ld + ls:,})', txt, f'{z:+.1f}'])
table(['earlier block body', 'pairs by different pools', 'pairs by the same pool', 'share by different pools',
       'same class over 10 s (pairs)', 'difference, points (95% interval)', 'standard errors'], rows)
print('### 2d. Blocks our observers adopted that are not on the chain\n')
rows = [[o['slot'], o['issuer'], o['seenBy'], o['parentSlot'], o['rivalSlot'], o['rivalIssuer'], o['kind'], o['gap']] for o in off]
table(['slot', 'issuer', 'seen by', 'parent slot', 'chain block at that height: slot', 'its issuer', 'kind', 'slots apart'], rows)

# ---------------------------------------------------------------- 3. header sizes
print('## 3. Header size by observed tag (bytes, CBOR of [header_body, kes_signature])\n')
rows = []
for tag in sorted({r['tag'] for r in blocks}, key=lambda x: -sum(1 for r in blocks if r['tag'] == x)):
    v = [int(r['headerBytes']) for r in blocks if r['tag'] == tag]
    pools_ = sorted({r['issuer'] for r in blocks if r['tag'] == tag})
    rows.append([tag, ', '.join(pools_), len(v), min(v), pct(v, .5), max(v)])
table(['observed tag (protocol minor version)', 'pools', 'headers', 'min', 'median', 'max'], rows)
print('### 3b. Fields (bytes as encoded, CBOR heads included)\n')
fields = [('vrfVkeyB', 'VRF verification key (LaV128FS)'), ('vrfResB', 'VRF result [output, proof]'), ('kesSigB', 'KES signature'),
          ('opcertB', 'operational certificate'), ('restB', 'everything else')]
rows = []
for k, name in fields:
    v = [int(r[k]) for r in blocks]
    rows.append([name, min(v), pct(v, .5), max(v)])
v = [int(r['headerBytes']) for r in blocks]
rows.append(['whole header', min(v), pct(v, .5), max(v)])
table(['field', 'min', 'median', 'max'], rows)
oc = collections.Counter(int(r['opcertB']) for r in blocks)
share = lambda r: (int(r['vrfVkeyB']) + int(r['vrfResB'])) / int(r['headerBytes'])
plain = [share(r) for r in blocks if r['opcertB'] == '38']
intro = [share(r) for r in blocks if r['opcertB'] != '38']
whole = [int(r['headerBytes']) for r in blocks if r['opcertB'] == '38']
print('Operational certificate sizes: ' + ', '.join(f'{k:,} B x {n:,}' for k, n in sorted(oc.items())) +
      f'. Headers with the 38 B certificate: {len(whole):,}, {min(whole):,}-{max(whole):,} B; the VRF is '
      f'{100 * min(plain):.2f}-{100 * max(plain):.2f}% of each. In the {len(intro)} headers that introduce a cold credential it is '
      f'{100 * min(intro):.1f}-{100 * max(intro):.1f}%.\n')

# ---------------------------------------------------------------- 4. single observers
print('## 4. One observer each: slot start to adoption (ms, the observer host\'s clock)\n')
own = lambda r: r['ownBlock'] == '1'
rows = []
for obs, col in (('Scarab producer', 'scarabMs'), ('Dingo follower', 'dingoMs')):
    for p in ('DINGO-issued', 'BEAN-issued', 'other pools', 'all'):
        sel = [r for r in blocks if r[col] and not (own(r) and col == 'scarabMs') and (p == 'all' or pool_name(r['issuer']) == p)]
        v = [int(r[col]) for r in sel]
        rows.append([obs, p] + dist(v) + [sum(1 for x in v if x > 5000)])
table(['observer', 'issuing pool', 'blocks', 'p50', 'p90', 'p95', 'p99', 'max', 'over 5 s'], rows)
v = [int(r['scarabMs']) - int(r['dingoMs']) for r in blocks if r['scarabMs'] and r['dingoMs'] and not own(r)]
print(f'Scarab minus Dingo follower, same block: n {len(v):,}, p1 {pct(v, .01):,}, p50 {pct(v, .5):,}, p99 {pct(v, .99):,}, '
      f'min {min(v):,}, max {max(v):,} ms.\n')
print('### 4a. Adoptions over 5 s after the slot start, by observed circumstance\n')
late = lambda r, c: r[c] != '' and int(r[c]) > 5000
rows = []
for obs, col, other in (('Scarab producer', 'scarabMs', ('dingoMs', 'dingoHdrMs', 'dingoFetchMs')), ('Dingo follower', 'dingoMs', ('scarabMs',))):
    sel = [r for r in blocks if late(r, col) and not (own(r) and col == 'scarabMs')]
    fork = [r for r in sel if r['rivalSeen'] == '1']
    both = [r for r in sel if r['rivalSeen'] != '1' and any(late(r, c) for c in other)]
    rest = [r for r in sel if r['rivalSeen'] != '1' and not any(late(r, c) for c in other)]
    span = lambda rs: (time.strftime('%m-%d %H:%M', time.gmtime(SYSTEM_START + int(rs[0]['slot']))) + ' to ' +
                       time.strftime('%H:%M', time.gmtime(SYSTEM_START + int(rs[-1]['slot'])))) if rs else ''
    rows.append([obs, len(sel), len(fork), len(both), len(rest), span(rest)])
table(['observer', 'over 5 s', 'observer held a rival at that height', 'other observer also over 5 s (or the follower\'s header or body)',
       'other', 'others between (UTC)'], rows)
print('### 4b. Dingo follower: header arrival, body received, adoption (ms from slot start)\n')
rows = []
for k, name in (('dingoHdrMs', 'header arrival (earliest peer)'), ('dingoFetchMs', 'body received and decoded'), ('dingoMs', 'adopted')):
    v = [int(r[k]) for r in blocks if r[k]]
    rows.append([name] + dist(v))
v = [int(r['dingoMs']) - int(r['dingoHdrMs']) for r in blocks if r['dingoMs'] and r['dingoHdrMs']]
rows.append(['adopted minus header arrival'] + dist(v))
table(['instant', 'blocks', 'p50', 'p90', 'p95', 'p99', 'max'], rows)
print('### 4c. By body size, genesis pools\' blocks (ms, p50 / p90)\n')
rows = []
for b in BINS:
    sel = [r for r in blocks if r['issuer'] in GENESIS and body_bin(r['bodyBytes']) == b]
    s = [int(r['scarabMs']) for r in sel if r['scarabMs']]
    h = [int(r['dingoHdrMs']) for r in sel if r['dingoHdrMs']]
    d = [int(r['dingoMs']) for r in sel if r['dingoMs']]
    rows.append([b, len(sel), f'{pct(s, .5):,} / {pct(s, .9):,}', f'{pct(h, .5):,} / {pct(h, .9):,}', f'{pct(d, .5):,} / {pct(d, .9):,}'])
table(['body', 'blocks', 'Scarab adopted', 'Dingo header', 'Dingo adopted'], rows)
print('### 4d. Dingo follower: header arrival by issuing pool and gap to the previous block (ms from slot start)\n')
rows = []
for p, name in GENESIS.items():
    for gname, lo, hi in (('1 s', 1, 1), ('2 s', 2, 2), ('3-5 s', 3, 5), ('over 5 s', 6, 10 ** 6)):
        v = [int(r['dingoHdrMs']) for r in blocks if r['issuer'] == p and r['dingoHdrMs'] and lo <= int(r['gap']) <= hi]
        rows.append([name, gname, len(v), pct(v, .01), pct(v, .1), pct(v, .5), sum(1 for x in v if x < 150)])
v = [int(r['dingoHdrMs']) for r in blocks if r['dingoHdrMs']]
table(['issuing pool', 'gap', 'blocks', 'p1', 'p10', 'p50', 'under 150 ms'], rows)
print(f'All blocks: {sum(1 for x in v if x < 150):,} of {len(v):,} headers arrived under 150 ms after the slot start, the earliest at {min(v)} ms.\n')
print('### 4e. Dingo follower: header arrival by day, genesis pools\' blocks at gaps over 2 s (ms from slot start; blocks: p10 / p50)\n')
rows = []
for dy in sorted({day(r['slot']) for r in blocks}):
    row = [dy]
    for p in GENESIS:
        v = [int(r['dingoHdrMs']) for r in blocks if r['issuer'] == p and r['dingoHdrMs'] and int(r['gap']) > 2 and day(r['slot']) == dy]
        row.append(f'{len(v)}: {pct(v, .1)} / {pct(v, .5)}')
    rows.append(row)
po = tsv('probe-observers.tsv')
srt = sorted(po, key=lambda r: int(r['slot']))
po_gap = {r['hash']: int(r['slot']) - int(q['slot']) for q, r in zip(srt, srt[1:])}
row = ['probe window, the probe\'s blocks']
for p in GENESIS:
    v = [int(r['dingoHdrMs']) for r in po if r['hash'] in by_block and r['issuer'] == p and r['dingoHdrMs'] and po_gap.get(r['hash'], 0) > 2]
    row.append(f'{len(v)}: {pct(v, .1)} / {pct(v, .5)}')
rows.append(row)
table(['day (UTC)'] + list(GENESIS.values()), rows)

# ---------------------------------------------------------------- 1g. probe window: the same blocks at our observers
obsv = {r['hash']: r for r in po}
print(f'## 1g. Probe window: the probe\'s genesis-pool blocks at the first relay and at our two observers (ms from slot start; '
      f'{sum(1 for h in by_block if h in obsv)} of the probe\'s {len(by_block)} blocks matched)\n')
rows = []
for name, get in (('first relay, estimated announcement (probe clock)', lambda h: at_first.get(h)),
                  ('last relay, blocks seen at all six (probe clock)', lambda h: at_last.get(h)),
                  ('Dingo follower: header arrival', lambda h: float(obsv[h]['dingoHdrMs']) if h in obsv and obsv[h]['dingoHdrMs'] else None),
                  ('Dingo follower: adopted', lambda h: float(obsv[h]['dingoMs']) if h in obsv and obsv[h]['dingoMs'] else None),
                  ('Scarab producer: adopted', lambda h: float(obsv[h]['scarabMs']) if h in obsv and obsv[h]['scarabMs'] else None)):
    v = [get(h) for h in gen if get(h) is not None]
    rows.append([name] + dist(v))
table(['instant', 'blocks', 'p50', 'p90', 'p95', 'p99', 'max'], rows)
d = [float(obsv[h]['dingoHdrMs']) - at_first[h] for h in gen if h in obsv and obsv[h]['dingoHdrMs']]
print(f'Dingo follower header arrival minus the first estimated announcement, same block: n {len(d)}, p1 {fmt(pct(d, .01))}, '
      f'p5 {fmt(pct(d, .05))}, p50 {fmt(pct(d, .5))}, p95 {fmt(pct(d, .95))}, p99 {fmt(pct(d, .99))} ms. Scarab producer adoption p50: ' +
      ', '.join(f'{n} {pct([int(obsv[h]["scarabMs"]) for h in gen if meta[h]["issuer"] == p and h in obsv and obsv[h]["scarabMs"]], .5)} ms '
                f'in the probe window, {pct([int(r["scarabMs"]) for r in blocks if r["issuer"] == p and r["scarabMs"]], .5)} ms in the chain window'
                for p, n in GENESIS.items()) + '.\n')


# ---------------------------------------------------------------- 5. delay against body size: least-squares slope
def slope(xy):
    n = len(xy)
    mx, my = sum(x for x, _ in xy) / n, sum(y for _, y in xy) / n
    sxx = sum((x - mx) ** 2 for x, _ in xy)
    return sum((x - mx) * (y - my) for x, y in xy) / sxx if sxx else None


print('## 5. Unadjusted least-squares slope of delay on body size (ms per 1,000 B of body), genesis pools\' blocks\n')
rows = []
for name, col in (('Scarab producer: adopted (delays under 5 s)', 'scarabMs'), ('Dingo follower: header arrival (under 5 s)', 'dingoHdrMs'),
                  ('Dingo follower: body received (under 5 s)', 'dingoFetchMs'), ('Dingo follower: adopted (under 5 s)', 'dingoMs')):
    xy = [(int(r['bodyBytes']) / 1000, int(r[col])) for r in blocks if r['issuer'] in GENESIS and r[col] and int(r[col]) < 5000 and not own(r)]
    rows.append([name, len(xy), round(slope(xy), 2)])
xy = [(int(meta[h]['bodyBytes']) / 1000, at_last[h] - at_first[h]) for h in gen if h in at_last]
rows.append(['probe: last relay behind first (blocks seen at all six)', len(xy), round(slope(xy), 2)])
xy = [(int(meta[h]['bodyBytes']) / 1000, at_first[h]) for h in gen if at_first[h] < 5000]
rows.append(['probe: slot start to first relay', len(xy), round(slope(xy), 2)])
table(['delay', 'blocks', 'ms per 1,000 B'], rows)
