#!/usr/bin/env python3
"""One bounded, read-only scheduler probe for an already running OpenDroid game."""
import argparse
from pathlib import Path
import re
import subprocess

from analysis import Trace
from analyze import write_rows
from capture import APP
from dispatch import analyze
from occupants import report


def snapshot(adb):
    text = subprocess.check_output(adb + ['shell','-T','ps -A -T -o USER,PID,TID,PRI,NI,PCY,COMM'],
                                   text=True)
    rows = [s.split(maxsplit=6) for s in text.splitlines() if len(s.split()) >= 7]
    users = {r[0] for r in rows if r[1] == r[2] and r[-1].strip('[]') in (APP, APP[-15:])}
    if len(users) != 1:
        raise ValueError('cannot identify one OpenDroid UID from ps')
    uid, = users
    return ''.join(' '.join(r[1:])+'\n' for r in rows if r[0] == uid)


def collect(serial, prefix, seconds):
    adb = ['adb','-s',serial]
    focus = subprocess.check_output(adb+['shell','dumpsys','activity','activities'],text=True)
    if not re.search(r'topResumedActivity=.* '+re.escape(APP)+'/',focus):
        raise RuntimeError('OpenDroid must be in the foreground')
    threads = snapshot(adb)
    cfg = f"""
buffers: {{ size_kb: 32768 fill_policy: RING_BUFFER }}
duration_ms: {seconds * 1000}
write_into_file: true
file_write_period_ms: 2000
data_sources: {{
 config {{
  name: "linux.ftrace"
  ftrace_config {{
   ftrace_events: "sched/sched_switch"
   ftrace_events: "sched/sched_waking"
   ftrace_events: "sched/sched_wakeup"
   ftrace_events: "power/cpu_idle"
   ftrace_events: "power/cpu_frequency"
  }}
 }}
}}
"""
    prefix.parent.mkdir(parents=True,exist_ok=True)
    with prefix.with_suffix('.pftrace').open('xb') as out:
        prefix.with_suffix('.threads').write_text(threads)
        subprocess.run(adb+['shell','-T','perfetto --txt -c - -o -'], input=cfg.encode(),
                       stdout=out, check=True, timeout=seconds+45)


def pair(trace, threads):
    # Scope both endpoints to the app UID. Render threads can have empty comm.
    rows = [s.split(maxsplit=5) for s in threads.read_text().splitlines()]
    game = {int(r[1]) for r in rows if 'SDLThread' in r[-1]}
    pid = {r[0] for r in rows if r[0]==r[1] and 'libvine_kumquat' in r[-1]}
    workers = {int(r[1]) for r in rows if r[0] in pid}
    if not game or not workers:
        raise ValueError('expected a SuperTuxKart SDL thread and Kumquat')
    matches = trace.query(f"""SELECT g.tid,w.tid,count(*) n FROM thread_state s
        JOIN thread g ON g.utid=s.utid JOIN thread w ON w.utid=s.waker_utid
        WHERE s.state='R' AND g.tid IN ({','.join(map(str,game))})
          AND w.tid IN ({','.join(map(str,workers))}) GROUP BY 1,2 ORDER BY n DESC""")
    if not matches or (len(matches)>1 and int(matches[1][2])*2 >= int(matches[0][2])):
        raise ValueError('no unique game/decoder pair')
    return tuple(map(int,matches[0][:2]))


def summarize(tp, prefix):
    threads = prefix.with_suffix('.threads')
    trace = Trace(tp,prefix)
    game, worker = pair(trace, threads)
    by_role, _ = analyze(trace, dict(game=game, worker=worker), [trace.left,trace.right],threads)
    rows = [dict(role=role,observed_ns=trace.right-trace.left,**cost[0])
            for role,cost in by_role.items()]
    write_rows(prefix.with_suffix('.scheduler.csv'),rows)
    write_rows(prefix.with_suffix('.occupants.csv'),report(trace,prefix.name,threads,game,worker))
    for r in rows:
        print(f"{r['role']}  {r['wake_n']} wakes  {r['wake']/1e6:.1f} ms total")


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('prefix',type=Path)
    parser.add_argument('--tp',required=True)
    parser.add_argument('--serial',help='omit to analyze existing .pftrace and .threads')
    parser.add_argument('--seconds',type=int,default=15)
    args = parser.parse_args()
    if args.serial:
        if not 1 <= args.seconds <= 120:
            parser.error('use a bounded capture of 1–120 seconds')
        collect(args.serial,args.prefix,args.seconds)
    summarize(args.tp,args.prefix)
