#!/usr/bin/env python3
"""Sample host noise during a bench run's measure window.

usage: hostnoise.py <server_pid> <server.log> <out_dir> <cpu_list e.g. 0-7,16-23>
Writes out_dir/host.tsv (1 s samples) and out_dir/host-summary.json when summary.json appears.
foreign_cores = busy cores on the server CPU set minus the server process's own CPU.
"""
import os, sys, time, json

pid, log, out, cpus = sys.argv[1], sys.argv[2], sys.argv[3], sys.argv[4]
ids = []
for part in cpus.split(','):
    a, _, b = part.partition('-')
    ids += list(range(int(a), int(b or a) + 1))
hz = os.sysconf('SC_CLK_TCK')


def cpu_busy():
    busy = tot = 0
    with open('/proc/stat') as f:
        for line in f:
            if line.startswith('cpu') and line[3:4].isdigit():
                p = line.split()
                if int(p[0][3:]) in ids:
                    v = list(map(int, p[1:9]))
                    idle = v[3] + v[4]
                    busy += sum(v) - idle
                    tot += sum(v)
    return busy, tot


def proc_cpu():
    with open(f'/proc/{pid}/stat') as f:
        p = f.read().rsplit(')', 1)[1].split()
    return int(p[11]) + int(p[12])


def mem():
    """(VmRSS, VmHWM) of the server in MB."""
    rss = hwm = 0
    with open(f'/proc/{pid}/status') as f:
        for line in f:
            if line.startswith('VmRSS:'):
                rss = int(line.split()[1]) / 1024
            elif line.startswith('VmHWM:'):
                hwm = int(line.split()[1]) / 1024
    return rss, hwm


def io_bytes():
    """(read_bytes, write_bytes) of the server: real storage I/O."""
    r = w = 0
    with open(f'/proc/{pid}/io') as f:
        for line in f:
            if line.startswith('read_bytes:'):
                r = int(line.split()[1])
            elif line.startswith('write_bytes:'):
                w = int(line.split()[1])
    return r, w


def freq():
    vals = []
    for c in ids:
        try:
            vals.append(int(open(f'/sys/devices/system/cpu/cpu{c}/cpufreq/scaling_cur_freq').read()) / 1000)
        except OSError:
            pass
    return sum(vals) / max(1, len(vals))


measuring = False
rows = []
b0, t0 = cpu_busy()
p0 = proc_cpu()
w0 = time.time()
with open(os.path.join(out, 'host.tsv'), 'w') as tsv:
    tsv.write('t\tmeasuring\tccd_busy_cores\tserver_cores\tforeign_cores\tmhz\n')
    while True:
        time.sleep(1.0)
        if not os.path.exists(f'/proc/{pid}'):
            break
        try:
            b1, t1 = cpu_busy()
            p1 = proc_cpu()
        except (OSError, IndexError):
            break
        w1 = time.time()
        dt = w1 - w0
        busy_cores = (b1 - b0) / hz / dt
        srv = (p1 - p0) / hz / dt
        foreign = max(0.0, busy_cores - srv)
        mhz = freq()
        if not measuring:
            try:
                measuring = 'MEASURE start' in open(log, errors='replace').read()
            except OSError:
                pass
        tsv.write(f'{w1:.0f}\t{int(measuring)}\t{busy_cores:.2f}\t{srv:.2f}\t{foreign:.2f}\t{mhz:.0f}\n')
        tsv.flush()
        if measuring:
            try:
                rss, hwm = mem()
            except OSError:
                rss = hwm = 0
            try:
                io = io_bytes()
            except OSError:
                io = (0, 0)
            rows.append((foreign, mhz, srv, rss, hwm, io))
        b0, t0, p0, w0 = b1, t1, p1, w1
        if os.path.exists(os.path.join(out, 'summary.json')):
            break
if rows:
    n = len(rows)
    s = {'samples': n,
         'foreignCoresMean': round(sum(r[0] for r in rows) / n, 3),
         'foreignCoresP90': round(sorted(r[0] for r in rows)[int(n * 0.9) - 1 if n > 1 else 0], 3),
         'mhzMean': round(sum(r[1] for r in rows) / n),
         'serverCoresMean': round(sum(r[2] for r in rows) / n, 3),
         'rssMeanMB': round(sum(r[3] for r in rows) / n),
         'rssMaxMB': round(max(r[3] for r in rows)),
         'rssPeakMB': round(max(r[4] for r in rows)),
         'diskReadMB': round((rows[-1][5][0] - rows[0][5][0]) / 1048576, 1),
         'diskWriteMB': round((rows[-1][5][1] - rows[0][5][1]) / 1048576, 1)}
    json.dump(s, open(os.path.join(out, 'host-summary.json'), 'w'), indent=1)
