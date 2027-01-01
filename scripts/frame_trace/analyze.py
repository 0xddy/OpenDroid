#!/usr/bin/env python3
"""Export anonymous ledgers. Durations in ns, counts suffixed _n."""
import argparse
from collections import defaultdict
import csv
from math import ceil
from pathlib import Path
from statistics import mean, median

from analysis import Trace, Window, host_frames
import dispatch


def write_rows(path, rows):
    keys = list(dict.fromkeys(k for row in rows for k in row))
    with path.open('w', newline='') as out:
        writer = csv.DictWriter(out, keys, lineterminator='\n')
        writer.writeheader()
        writer.writerows(rows)


def quantile(xs, q):
    return sorted(xs)[ceil(len(xs)*q)-1]


def process(tp, prefix, out, snapshot=None, native_tid=None):
    name = prefix.name
    if prefix.with_suffix('.guest').exists():
        w = Window(tp, prefix)
        tr, frames = w.trace, [e.t for e in w.releases]
        game = list(w.production())
        screen = list(w.display())
        roles = dict(game=w.game.tid, worker=w.game.worker, sf=w.sf.tid, render=w.sf.worker)
        write_rows(out / f'{name}.display.csv', screen)
        print('shown', len(screen), 'linked', sum('step_n' in r for r in screen),
              'long', sum(r['period'] > 50_000_000 for r in screen),
              'clock median absolute residual (ns)', median(w.clocks))
    else:
        tr = Trace(tp, prefix)
        tid, frames, game = host_frames(tr, native_tid)
        roles = dict(game=tid)
    print(name, 'clock range (ns)', tr.jitter, 'production', len(game))
    sched, events = dispatch.analyze(tr, roles, frames, snapshot)
    for i, row in enumerate(game):
        row['window'] = name
        for role, costs in sched.items():
            for k, v in costs[i].items():
                row[role + '_' + k] = v
    write_rows(out / f'{name}.game.csv', game)
    groups = defaultdict(list)
    for role, _, dur, cpu, prev, entry, waker in events:
        groups[role, 'entry', entry].append(dur)
        groups[role, 'waker', waker].append(dur)
        groups[role, 'cluster', dispatch.cluster(cpu)].append(dur)
        groups[role, 'all', 'all'].append(dur)
        if prev is not None:
            groups[role, 'migration', 'different' if prev != cpu else 'same'].append(dur)
    dist = [dict(window=name, role=r, group=g, value=k, wake_n=len(v), total=sum(v),
                 avg=round(mean(v)), p50=quantile(v,.5), p95=quantile(v,.95), p99=quantile(v,.99))
            for (r,g,k), v in sorted(groups.items())]
    write_rows(out / f'{name}.wake.csv', dist)


if __name__ == '__main__':
    cli = argparse.ArgumentParser(description=__doc__)
    cli.add_argument('--tp', required=True, help='Perfetto trace_processor executable')
    cli.add_argument('--threads', type=Path, help='optional filtered ps snapshot, PID TID PRI NI PCY COMM')
    cli.add_argument('--native-tid', type=int, help='native game thread, default most eglSwapBuffers')
    cli.add_argument('--out', type=Path, required=True)
    cli.add_argument('prefixes', nargs='+', type=Path)
    args = cli.parse_args()
    args.out.mkdir(exist_ok=True, parents=True)
    for p in args.prefixes:
        process(args.tp, p, args.out, args.threads, args.native_tid)
