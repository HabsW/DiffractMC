#!/usr/bin/env python3
"""Paired comparison of an interleaved campaign: every config vs. the baseline config of the same rep.

usage: paired.py <runs/busy dir> <tag[,tag...]> [baseline=stock] [--md] [--max-foreign=CORES]
Prints, per config and metric, the median ratio over reps (config/baseline), min..max, and how many reps
improved. A feature passes the gate when every rep improved (or the median gain exceeds the spread).
Several comma-separated tags pool their reps (a supplementary campaign with the same config names).
--max-foreign drops every rep in which any run saw more than CORES of foreign CPU load on the server's CPU
set (hostnoise.py), so a rep disturbed by other desktop work is excluded as a whole and pairing is kept.
"""
import json, pathlib, re, statistics, sys

root, tags = pathlib.Path(sys.argv[1]), sys.argv[2].split(',')
base = sys.argv[3] if len(sys.argv) > 3 and not sys.argv[3].startswith('--') else 'stock'
md = '--md' in sys.argv
maxf = next((float(a.split('=', 1)[1]) for a in sys.argv if a.startswith('--max-foreign=')), None)
runs, foreign = {}, {}
for ti, tag in enumerate(tags):
    for s in root.glob(f'{tag}*/out/summary.json'):
        name = s.parent.parent.name
        m = re.match(re.escape(tag) + r'-\d{8}T\d{6}-(.+)-r(\d+)-\d{8}T\d{6}$', name) or re.match(re.escape(tag) + r'.*?-(.+)-r(\d+)-\d{8}T\d{6}$', name)
        if not m:
            continue
        cfg, rep = m.group(1), (ti, int(m.group(2)))
        runs.setdefault(cfg, {})[rep] = json.loads(s.read_text())
        h = s.parent / 'host-summary.json'
        f = json.loads(h.read_text()).get('foreignCoresMean', 0.0) if h.exists() else 0.0
        foreign[rep] = max(foreign.get(rep, 0.0), f)
if maxf is not None:
    bad = {r for r, f in foreign.items() if f > maxf}
    if bad:
        print(f'excluded {len(bad)} rep(s) with foreign load > {maxf}: ' + ', '.join(f'{tags[t]} r{r} ({foreign[(t, r)]:.2f})' for t, r in sorted(bad)), file=sys.stderr)
    for cfg in runs:
        runs[cfg] = {r: v for r, v in runs[cfg].items() if r not in bad}
if base not in runs:
    sys.exit(f'no baseline config {base!r} in {sorted(runs)}')
metrics = [('meanMs', 'mean'), ('p50Ms', 'p50'), ('p99Ms', 'p99'), ('p999Ms', 'p99.9'), ('maxMs', 'max')]
rows = []
for cfg in sorted(runs, key=lambda c: (c != base, c)):
    reps = sorted(set(runs[cfg]) & set(runs[base]))
    if not reps:
        continue
    row = {'cfg': cfg, 'n': len(reps)}
    for k, label in metrics:
        vals = [runs[cfg][r][k] for r in reps]
        ratios = [runs[cfg][r][k] / runs[base][r][k] for r in reps]
        row[label] = (statistics.median(vals), statistics.median(ratios), min(ratios), max(ratios), sum(x < 1 for x in ratios))
    rows.append(row)
if md:
    print('| config | n | mean ms (vs %s) | p50 | p99 | p99.9 | max |' % base)
    print('|---|---:|---:|---:|---:|---:|---:|')
    for r in rows:
        cells = []
        for _, label in metrics:
            v, med, lo, hi, better = r[label]
            cells.append(f'{v:.1f}' if r['cfg'] == base else f'{v:.1f} ({(med - 1) * 100:+.1f}%, {better}/{r["n"]})')
        print(f"| {r['cfg']} | {r['n']} | " + ' | '.join(cells) + ' |')
else:
    print(f"{'config':16s} n   " + '   '.join(f'{l:>28s}' for _, l in metrics))
    for r in rows:
        cells = []
        for _, label in metrics:
            v, med, lo, hi, better = r[label]
            cells.append(f'{v:6.1f} {(med - 1) * 100:+6.1f}% [{(lo - 1) * 100:+5.1f},{(hi - 1) * 100:+5.1f}] {better}/{r["n"]}')
        print(f"{r['cfg']:16s} {r['n']}  " + '  '.join(cells))
