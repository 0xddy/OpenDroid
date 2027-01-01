"""Reconstruct which task occupied a woken thread's eventual CPU."""
import argparse
from pathlib import Path
from analysis import Trace, Timeline, events
from analyze import write_rows


def report(trace, name, snapshot, game, worker, ledger=None):
    rows = [line.split() for line in snapshot.read_text().splitlines()]
    app, = [pid for pid, tid, *rest in rows if tid==pid and 'o.opendroid.app' in rest[-1]]
    observer = [int(r[1]) for r in rows if r[0]==app and 'FileObserver' in r[-1]]
    dispatch = [int(r[1]) for r in rows if r[0]==app and 'DefaultDispatch' in r[-1]]
    obs = ','.join(map(str,observer)) or '-1'
    pool = ','.join(map(str,dispatch)) or '-1'
    sql = f"""
    CREATE PERFETTO TABLE occupied AS
    SELECT s.ts,s.dur,s.cpu,t.tid AS occupant,
        CASE WHEN t.tid=0 THEN 'idle'
        WHEN t.tid IN ({obs}) THEN 'observer'
        WHEN t.tid IN ({pool}) THEN 'dispatcher'
        WHEN t.tid={game} THEN 'game'
        WHEN t.tid={worker} THEN 'worker'
        WHEN t.name IN ('pidof','cut','sh','head','tail','grep','logcat') THEN t.name
        ELSE 'other' END AS label
    FROM sched s JOIN thread t USING(utid) WHERE s.dur>0;
    """
    for k,tid in [('game',game), ('worker',worker)]:
        sql += f"""
        CREATE PERFETTO TABLE {k}_waits AS WITH times AS (
            SELECT ts,dur,state,lead(cpu) OVER w AS cpu, lag(state) OVER w AS prev,
                   lag(ts+dur) OVER w AS prior_end, lead(ts) OVER w AS next
            FROM thread_state JOIN thread t USING(utid) WHERE t.tid={tid} AND dur>0
            WINDOW w AS (ORDER BY ts))
        SELECT ts,dur,cpu FROM times WHERE prev IN ('D','S') AND state='R'
           AND cpu IS NOT NULL AND prior_end=ts AND next=ts+dur;
        CREATE VIRTUAL TABLE {k}_by_task USING SPAN_JOIN(
            {k}_waits PARTITIONED cpu, occupied PARTITIONED cpu);
        """
    if ledger is not None:
        raw = events(trace.path.with_suffix('.guest').read_bytes())
        marks = [e.t+trace.offset for e in raw if e.kind==4 and not e.b and e.tid==game
                 and trace.left <= e.t <= trace.right]
        spans = trace.query(sql + """
            SELECT 'game',ts,dur,label FROM game_by_task WHERE label IN ('pidof','cut')
            UNION ALL SELECT 'worker',ts,dur,label FROM worker_by_task WHERE label IN ('pidof','cut')""")
        for role in ('game','worker'):
            line = Timeline([(int(ts),int(ts)+int(dur),k) for who,ts,dur,k in spans if who==role])
            for i,(a,b) in enumerate(zip(marks,marks[1:]),1):
                ledger.setdefault((name,i),dict(window=name,game_n=i))[role+'_pid_ns'] = sum(line.times(a,b).values())
    sql += f"""
    SELECT 'running',label,count(distinct occupant),sum(dur) FROM occupied GROUP BY 2
    UNION ALL SELECT 'game',label,0,sum(dur) FROM game_by_task GROUP BY 2
    UNION ALL SELECT 'worker',label,0,sum(dur) FROM worker_by_task GROUP BY 2
    UNION ALL SELECT 'dispatch_to_observer','wakes',count(*),0 FROM thread_state s
      JOIN thread t ON s.utid=t.utid JOIN thread w ON s.waker_utid=w.utid
      WHERE t.tid IN ({obs}) AND w.tid IN ({pool}) AND s.state='R'
    UNION ALL SELECT 'observer_to_dispatch','wakes',count(*),0 FROM thread_state s
      JOIN thread t ON s.utid=t.utid JOIN thread w ON s.waker_utid=w.utid
      WHERE t.tid IN ({pool}) AND w.tid IN ({obs}) AND s.state='R'"""
    return [dict(window=name, kind=kind, task=label, count=int(n), time_ns=int(nanoseconds))
            for kind,label,n,nanoseconds in trace.query(sql)]


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--tp', required=True)
    parser.add_argument('--threads', type=Path, required=True)
    parser.add_argument('--game', type=int, required=True)
    parser.add_argument('--worker', type=int, required=True)
    parser.add_argument('--out', type=Path, required=True)
    parser.add_argument('prefixes', nargs='+', type=Path)
    args = parser.parse_args()
    data, ledger = [], {}
    for prefix in args.prefixes:
        data.extend(report(Trace(args.tp, prefix),prefix.name,args.threads,args.game,args.worker,ledger))
    write_rows(args.out,data)
    write_rows(args.out.with_suffix('.overlap.csv'), list(ledger.values()))
