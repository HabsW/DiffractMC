#!/usr/bin/env python3
"""One line per run: tick times, TPS, CPU, RAM (RSS and live heap after GC) for runs matching a tag.

usage: report.py <runs/busy dir> <tag> [--md]
Heap after GC is read from out/gc.log (unified JVM logging, "123M->45M(1200M)") inside the measure window
(first host.tsv row with measuring=1 until summary.json was written).
"""
import json, os, re, statistics as st, sys, datetime

root, tag = sys.argv[1], sys.argv[2]
md = '--md' in sys.argv
GC = re.compile(r'^\[([0-9T:.+-]+)\].*Pause.* (\d+)M->(\d+)M\((\d+)M\)')


def measure_window(out):
    t0 = None
    try:
        for line in open(os.path.join(out, 'host.tsv')):
            p = line.split('\t')
            if p[0] != 't' and p[1] == '1':
                t0 = float(p[0])
                break
    except OSError:
        pass
    t1 = os.path.getmtime(os.path.join(out, 'summary.json'))
    return t0, t1


def heap_after_gc(out, t0, t1):
    vals = []
    try:
        for line in open(os.path.join(out, 'gc.log'), errors='replace'):
            m = GC.match(line)
            if not m:
                continue
            ts = datetime.datetime.fromisoformat(m.group(1)).timestamp()
            if t0 is not None and not (t0 <= ts <= t1):
                continue
            vals.append(int(m.group(3)))
    except OSError:
        pass
    return vals


def net_kbps(run):
    """Server -> bots traffic over the last 60 s of loadgen's cumulative rxMB lines (10 s apart)."""
    try:
        pts = [(int(m.group(1)), float(m.group(2))) for m in
               (re.search(r't=(\d+)s .*rxMB=([0-9.]+)', l) for l in open(os.path.join(run, 'loadgen.log'))) if m]
    except OSError:
        return None
    if len(pts) < 7:
        return None
    (t0, r0), (t1, r1) = pts[-7], pts[-1]
    return round((r1 - r0) * 1024 / max(1, t1 - t0))


rows = []
for d in sorted(os.listdir(root)):
    if not d.startswith(tag + '-'):
        continue
    out = os.path.join(root, d, 'out')
    try:
        s = json.load(open(os.path.join(out, 'summary.json')))
    except OSError:
        rows.append((d, None))
        continue
    h = {}
    try:
        h = json.load(open(os.path.join(out, 'host-summary.json')))
    except OSError:
        pass
    t0, t1 = measure_window(out)
    hv = heap_after_gc(out, t0, t1)
    name = d[len(tag) + 1:]
    name = re.sub(r'^\d{8}T\d{6}-', '', name)
    name = re.sub(r'-\d{8}T\d{6}$', '', name)
    rows.append((name, dict(mean=s['meanMs'], p99=s['p99Ms'], p999=s['p999Ms'], tps=s['tps'], cpu=s['processCpuCores'],
                            rss=h.get('rssMeanMB'), heap=round(st.mean(hv)) if hv else None, heapmax=max(hv) if hv else None,
                            gc=s['gcCount'], gcms=s['gcTimeMs'], foreign=h.get('foreignCoresMean'),
                            dr=h.get('diskReadMB'), dw=h.get('diskWriteMB'), net=net_kbps(out))))

hdr = ['run', 'mean ms', 'p99', 'p99.9', 'TPS', 'CPU cores', 'RSS MB', 'heap after GC MB (mean/max)', 'GCs', 'GC ms',
       'disk R/W MB', 'net KB/s', 'foreign']
if md:
    print('| ' + ' | '.join(hdr) + ' |')
    print('|' + '---|' * len(hdr))
for name, r in rows:
    if r is None:
        print(f'{name}: no result')
        continue
    cells = [name, f"{r['mean']:.1f}", f"{r['p99']:.1f}", f"{r['p999']:.1f}", f"{r['tps']:.2f}", f"{r['cpu']:.2f}",
             str(r['rss']), f"{r['heap']}/{r['heapmax']}", str(r['gc']), f"{r['gcms']:.0f}", f"{r['dr']}/{r['dw']}",
             str(r['net']), str(r['foreign'])]
    if md:
        print('| ' + ' | '.join(cells) + ' |')
    else:
        print('  '.join(f'{c:>10s}' if i else f'{c:28s}' for i, c in enumerate(cells)))
