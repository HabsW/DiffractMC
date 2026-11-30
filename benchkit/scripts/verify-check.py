#!/usr/bin/env python3
"""Release gate for verify runs: every '[Diffluence] verify' line must report semFail=0.
usage: verify-check.py <run dir>... ; exits 1 if any run has no verify lines or any semFail > 0."""
import pathlib, re, sys
bad = False
for d in sys.argv[1:]:
    log = pathlib.Path(d) / 'out' / 'server.log'
    lines = [l.split('] verify ', 1)[1] for l in log.read_text(errors='replace').splitlines() if '[Diffluence] verify ' in l] if log.exists() else []
    fails = [int(x) for l in lines for x in re.findall(r'semFail=(\d+)', l)]
    ok = bool(lines) and all(f == 0 for f in fails)
    bad |= not ok
    print(('OK  ' if ok else 'FAIL'), pathlib.Path(d).name)
    for l in lines:
        print('     ', l)
sys.exit(1 if bad else 0)
