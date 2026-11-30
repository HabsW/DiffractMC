#!/usr/bin/env python3
"""Compare parity-plugin outcome counts: stock Paper reps vs Difflux reps.

usage: parity.py <runs dir> <name>     (reads parity-<name>-{stock,difflux}-r*.tsv)

Counts are normalised per 1000 ticks. A key is flagged when the Difflux mean differs from the stock mean by more
than the noise bound: 3 * sqrt(Poisson variance of both means) plus the stock rep-to-rep spread, and by > 10%.
"""
import glob, math, os, re, sys

d, name = sys.argv[1], sys.argv[2]
runs = {"stock": [], "difflux": []}
for p in sorted(glob.glob(os.path.join(d, f"parity-{name}-*-r*.tsv"))):
    kind = re.search(rf"parity-{re.escape(name)}-(stock|difflux)-r\d+\.tsv$", p)
    if not kind:
        continue
    vals = {}
    for line in open(p):
        k, v = line.rstrip("\n").split("\t")
        vals[k] = float(v)
    runs[kind.group(1)].append(vals)
if not runs["stock"] or not runs["difflux"]:
    sys.exit("need at least one stock and one difflux run")

def rate(r, k):
    return r.get(k, 0.0) * 1000.0 / max(1.0, r["ticks"])

keys = sorted(set().union(*[set(r) for rs in runs.values() for r in rs]) - {"ticks"})
flagged = 0
print(f"{'key':48} {'stock/1kt':>10} {'difflux/1kt':>12} {'diff':>8}  note")
for k in keys:
    s = [rate(r, k) for r in runs["stock"]]
    c = [rate(r, k) for r in runs["difflux"]]
    sm, cm = sum(s) / len(s), sum(c) / len(c)
    if max(sm, cm) < 0.5 and not k.startswith("alive."):
        continue
    st = sum(r["ticks"] for r in runs["stock"]) / 1000.0
    ct = sum(r["ticks"] for r in runs["difflux"]) / 1000.0
    noise = 3 * math.sqrt(sm / max(st, 1e-9) + cm / max(ct, 1e-9))
    spread = (max(s) - min(s)) if len(s) > 1 else 0.0
    diff = (cm - sm) / sm * 100 if sm > 0 else float("inf") if cm > 0 else 0.0
    bad = abs(cm - sm) > noise + spread and abs(diff) > 10 and not k.startswith("alive.")
    flagged += bad
    print(f"{k:48} {sm:10.2f} {cm:12.2f} {diff:+7.1f}%  {'<-- CHECK' if bad else ''}")
print(f"\nstock reps={len(runs['stock'])} difflux reps={len(runs['difflux'])} flagged={flagged}")
