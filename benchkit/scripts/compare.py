#!/usr/bin/env python3
"""Compare busy-bench runs: groups summary.json files by label prefix (before the timestamp).

usage: compare.py <runs/busy dir or run dirs...> [--match SUBSTR]
Prints per-config median and min..max over repeats for the key tick metrics.
"""
import json, sys, pathlib, statistics, re

args = [a for a in sys.argv[1:] if not a.startswith('--')]
match = None
if '--match' in sys.argv:
    match = sys.argv[sys.argv.index('--match') + 1]
paths = []
for a in args:
    p = pathlib.Path(a)
    if (p / 'out' / 'summary.json').exists():
        paths.append(p / 'out' / 'summary.json')
    else:
        paths += sorted(p.glob('*/out/summary.json'))
groups = {}
for s in paths:
    run = s.parent.parent.name
    if match and match not in run:
        continue
    label = re.sub(r'-\d{8}T\d{6}$', '', run)
    label = re.sub(r'-r\d+$', '', label)
    if match:
        label = label.split(match, 1)[-1].lstrip('-') or label
    d = json.loads(s.read_text())
    h = s.parent / 'host-summary.json'
    if h.exists():
        hs = json.loads(h.read_text())
        d['foreign'] = hs.get('foreignCoresMean', float('nan'))
        d['mhz'] = hs.get('mhzMean', float('nan'))
    groups.setdefault(label, []).append(d)

keys = [('meanMs', 'mean'), ('p50Ms', 'p50'), ('p99Ms', 'p99'), ('p999Ms', 'p99.9'), ('maxMs', 'max'),
        ('over50ms', '>50ms'), ('processCpuCores', 'cores'), ('gcCount', 'gc'), ('foreign', 'foreign'), ('mhz', 'MHz')]
print(f"{'config':34s} n  " + "  ".join(f"{k[1]:>17s}" for k in keys))
for label, ds in sorted(groups.items()):
    cells = []
    for k, _ in keys:
        vals = [d.get(k, float('nan')) for d in ds]
        vals = [v for v in vals if v == v] or [float('nan')]
        med = statistics.median(vals)
        cells.append(f"{med:7.2f} ({min(vals):5.1f}-{max(vals):5.1f})" if len(vals) > 1 else f"{med:17.2f}")
    print(f"{label:34s} {len(ds)}  " + "  ".join(cells))
    ents = [d['samples'][0].get('entities', 0) for d in ds if d.get('samples')]
    if ents:
        print(f"{'':34s}    entities@start median {statistics.median(ents):.0f}; players {ds[0].get('players')}")
