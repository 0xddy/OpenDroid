"""Attribute scheduler delays to observed states of the CPU that ran the task."""
from bisect import bisect_right
from collections import Counter, defaultdict
from itertools import groupby

from analysis import Timeline, clip


def cluster(cpu):
    return 'little' if cpu < 4 else 'big' if cpu < 7 else 'prime'


def instance_threads(path):
    """Label siblings as instance threads, never as the observed peer."""
    threads = {}
    for line in path.read_text().splitlines():
        fields = line.split(maxsplit=5)
        if len(fields) >= 5:
            threads[int(fields[1])] = 'instance'
    return threads


def runs(trace, tids):
    ids = ','.join(map(str, tids))
    q = f"""SELECT t.tid,s.ts,s.dur,s.state,IFNULL(s.cpu,-1),IFNULL(w.tid,-1)
        FROM thread_state s JOIN thread t USING(utid) LEFT JOIN thread w ON w.utid=s.waker_utid
        WHERE t.tid IN ({ids}) AND s.dur > 0 ORDER BY t.tid,s.ts"""
    for tid, rows in groupby(trace.query(q), lambda x: int(x[0])):
        yield tid, [(int(ts)-trace.offset, int(dur), state, int(cpu), int(waker))
                    for _, ts, dur, state, cpu, waker in rows]


def busy(trace, roles):
    data = defaultdict(list)
    for cpu, ts, dur, tid in trace.query("""SELECT s.cpu,s.ts,s.dur,t.tid FROM sched s
                     JOIN thread t USING(utid) WHERE s.dur>0 ORDER BY s.ts"""):
        a = int(ts) - trace.offset
        role = 'idle' if int(tid) == 0 else roles.get(int(tid), 'other')
        data[int(cpu)].append((a, a+int(dur), role))
    return {cpu: Timeline(items) for cpu, items in data.items()}


def levels(trace, name):
    data = defaultdict(list)
    for cpu, ts, value in trace.query(f"""SELECT t.cpu,c.ts,CAST(c.value AS INT) FROM counter c
                 JOIN cpu_counter_track t ON c.track_id=t.id WHERE t.name='{name}' ORDER BY c.ts"""):
        data[int(cpu)].append((int(ts)-trace.offset, int(value)))
    return {cpu: Timeline([(a,b,v) for (a,v),(b,_) in zip(rows,rows[1:]+[(trace.right,0)])])
            for cpu,rows in data.items()}


def overlaps(cpu, start, end, tasks, idle):
    occup = tasks[cpu].times(start, end)
    # A short window can contain no idle transition at all on a busy core.
    levels = idle[cpu].times(start, end) if cpu in idle else Counter()
    row = Counter({'on_idle': occup['idle'], 'unseen': end-start-sum(occup.values()),
                   'in_c0': levels[0], 'in_c1': levels[1],
                   'idle_unobserved': end-start-sum(levels.values())})
    for role, time in occup.items():
        if role != 'idle':
            row['on_' + role] += time
    return row


def analyze(trace, roles, frames, snapshot=None):
    """Partition wake-to-run intervals at sched_wakeup when available.

    'on_*' describes the eventual CPU. 'stable_*' requires the actual
    sched_wakeup target to agree and counts only wakeup -> running.
    """
    names = {tid: role for role, tid in roles.items()}
    if snapshot and snapshot.exists():
        names = {**instance_threads(snapshot), **names}
    tasks = busy(trace, names)
    idle = levels(trace, 'cpuidle')
    freq = levels(trace, 'cpufreq')
    targets = defaultdict(list)
    ids = ','.join(map(str, roles.values()))
    for tid, ts, cpu in trace.query(f"""SELECT extract_arg(arg_set_id,'pid') AS dest,ts,
                extract_arg(arg_set_id,'target_cpu') FROM ftrace_event
                WHERE name='sched_wakeup' AND dest IN ({ids}) ORDER BY ts"""):
        targets[int(tid)].append((int(ts)-trace.offset, int(cpu)))
    batches = {role: [Counter() for _ in frames[1:]] for role in roles}
    events = []
    for tid, states in runs(trace, roles.values()):
        role = names[tid]
        rows = batches[role]
        last_cpu = None
        for i, (a,d,state,cpu,waker) in enumerate(states):
            b = a+d
            if state == 'Running':
                last_cpu = cpu
            if b < frames[0] or a >= frames[-1]:
                continue
            first = max(0, bisect_right(frames, a)-1)
            last = min(len(rows)-1, bisect_right(frames, b-1)-1)
            if state == 'Running':
                for j in range(first, last+1):
                    x, y = max(frames[j], a), min(frames[j+1], b)
                    row = rows[j]
                    row['run'] += y-x
                    row[cluster(cpu)] += y-x
                    if cpu in freq:
                        times = freq[cpu].times(x,y)
                        row['freq_covered'] += sum(times.values())
                        row['cycles_k'] += sum(k*v for k,v in times.items()) / 1e9
                continue
            if not state.startswith('R') or not i or i+1 >= len(states):
                continue
            next_t,_,next_state,dst,_ = states[i+1]
            pt,pd,prev,_,_ = states[i-1]
            if b != next_t or next_state != 'Running' or pt+pd != a:
                continue
            wake = prev in ('S','D') and state == 'R'
            activation, target = None, None
            if wake:
                pos = bisect_right(targets[tid], (b, 100))-1
                if pos >= 0 and targets[tid][pos][0] >= a:
                    activation, target = targets[tid][pos]
            for j in range(first, last+1):
                x, y = max(frames[j], a), min(frames[j+1], b)
                row = rows[j]
                if not wake:
                    row['requeue'] += y-x
                    continue
                row['wake'] += y-x
                row['wake_n'] += x == a
                row['tail'] += (y-x) if d >= 1_000_000 else 0
                row['from_peer'] += (y-x) if (role,names.get(waker)) in (
                    ('game','worker'), ('worker','game'), ('sf','render'), ('render','sf')) else 0
                row['changed_cpu_n'] += x == a and last_cpu is not None and last_cpu != dst
                row.update(overlaps(dst, x, y, tasks, idle))
                if activation is not None:
                    row['activation'] += clip(x,y,a,activation)
                    row['target_n'] += x == a
                    if target == dst:
                        row['same_n'] += x == a
                        if activation < y:
                            cut = max(x,activation)
                            row['stable'] += y-cut
                            for k,v in overlaps(dst,cut,y,tasks,idle).items():
                                row['stable_'+k] += v
                    else:
                        row['moved'] += clip(x,y,activation,b)
            if wake and a>=frames[0] and b<=frames[-1]:
                entry = 'unobserved'
                if activation is not None:
                    entry = 'moved'
                    if target == dst:
                        level = idle[dst].times(activation, activation+1) if dst in idle else Counter()
                        state_at = tasks[dst].times(activation, activation+1)
                        entry = ('c1' if level[1] else 'c0' if level[0] else
                                 'idle' if state_at['idle'] else 'busy' if state_at else 'unobserved')
                events.append((role,first+1,d,dst,last_cpu,entry,names.get(waker,'other')))
    return batches, events
