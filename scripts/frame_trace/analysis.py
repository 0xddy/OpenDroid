#!/usr/bin/env python3
"""Analyze a frame window offline. All joins use nanoseconds, not sample indices."""
from bisect import bisect_right
from collections import Counter, defaultdict, namedtuple
import csv
import io
from itertools import permutations
import statistics
import struct
import subprocess

MS = 1_000_000
Event = namedtuple('Event', 't a b c tid pid kind commit')
LAYOUT = struct.Struct('<QQQQIIII')


def events(data):
    enabled, cursor = struct.unpack_from('<II', data)
    if enabled or len(data) != 64 + cursor * LAYOUT.size or len(data) > 64 << 20:
        raise ValueError('incomplete, armed or overflowing trace')
    result = []
    for i, rec in enumerate(LAYOUT.iter_unpack(memoryview(data)[64:]), 1):
        item = Event(*rec)
        if item.commit != i:
            raise ValueError('incomplete record')
        result.append(item)
    return sorted(result)


def clip(start, end, left, right):
    return max(0, min(end, right) - max(start, left))


class Timeline:
    """A single thread's non-overlapping scheduler states, or an interval union."""
    def __init__(self, spans):
        self.spans = sorted(spans)
        self.ends = [x[1] for x in self.spans]
        if any(a[1] > b[0] for a, b in zip(self.spans, self.spans[1:])):
            raise ValueError("overlapping spans")

    def times(self, left, right):
        out = Counter()
        i = bisect_right(self.ends, left)
        while i < len(self.spans):
            a, b, state = self.spans[i]
            if a >= right:
                break
            out[state] += clip(a, b, left, right)
            i += 1
        return out


class Trace:
    def __init__(self, tp, prefix):
        self.tp, self.path = tp, prefix.with_suffix('.pftrace')
        rows = self.query("""SELECT ts-clock_value FROM clock_snapshot WHERE clock_id=3""")
        samples = [int(x[0]) for x in rows]
        self.offset = int(statistics.median(samples))
        self.jitter = max(samples) - min(samples)
        if self.jitter > 100_000:
            raise ValueError('clock discontinuity')
        self.loss = self.query("""SELECT name, value FROM stats
                                  WHERE severity='data_loss' AND value>0""")
        if self.loss:
            raise ValueError(self.loss)
        left, right = self.query("SELECT start_ts,end_ts FROM trace_bounds")[0]
        self.left = int(left) - self.offset
        self.right = int(right) - self.offset

    def query(self, sql):
        job = subprocess.run([self.tp, 'query', '--format', 'csv', self.path, sql],
                             capture_output=True, text=True, check=False)
        if job.returncode:
            raise RuntimeError(job.stderr)
        return list(csv.reader(io.StringIO(job.stdout)))[1:]

    def scheduler(self, tids):
        data = defaultdict(list)
        ids = ','.join(str(int(x)) for x in sorted(set(tids)))
        for tid, ts, dur, state in self.query(f"""
            SELECT t.tid,s.ts,s.dur,s.state FROM thread_state s JOIN thread t USING(utid)
            WHERE t.tid in ({ids}) AND s.dur>0 ORDER BY s.ts"""):
            a = int(ts) - self.offset
            category = 'run' if state == 'Running' else ('ready' if state.startswith('R') else 'blocked')
            data[int(tid)].append((a, a + int(dur), category))
        return {key: Timeline(spans) for key, spans in data.items()}


def host_frames(trace, tid=None):
    rows = trace.query("""SELECT t.tid,sl.ts,sl.dur,sl.name FROM slice sl
        JOIN thread_track tt ON sl.track_id=tt.id JOIN thread t ON t.utid=tt.utid
        WHERE sl.depth=0 AND sl.dur>0 AND sl.name IN ('eglSwapBuffers','dequeueBuffer')
        ORDER BY sl.ts""")
    tids = Counter(int(tid) for tid, _, _, name in rows if name == 'eglSwapBuffers')
    tid = tid or tids.most_common(1)[0][0]
    thread = trace.scheduler([tid])[tid]
    swap = []
    spans = []
    for t, ts, dur, name in rows:
        if int(t) != tid:
            continue
        a = int(ts) - trace.offset
        b = a + int(dur)
        spans.append((a, b, name))
        if name == 'eglSwapBuffers':
            swap.append(b)
    api = Timeline(spans)
    rows = []
    for i, (a, b) in enumerate(zip(swap, swap[1:]), 1):
        states = thread.times(a, b)
        calls = api.times(a, b)
        rows.append(dict(game_n=i, period=b-a, run=states['run'], ready=states['ready'],
                         blocked=states['blocked'], dequeue=calls['dequeueBuffer'],
                         swap=calls['eglSwapBuffers'], uncovered=b-a-sum(states.values())))
    return tid, swap, rows


class Index:
    def __init__(self, items):
        self.items = sorted(items)
        self.ts = [e.t for e in self.items]

    def between(self, left, right):
        """(left, right] is one complete production interval."""
        return self.items[bisect_right(self.ts, left):bisect_right(self.ts, right)]

    def before(self, t):
        i = bisect_right(self.ts, t)
        return self.items[i-1] if i else None

    def after(self, t):
        i = bisect_right(self.ts, t)
        return self.items[i] if i < len(self.items) else None


def group(items, func):
    data = defaultdict(list)
    for e in items:
        data[func(e)].append(e)
    return {key: Index(values) for key, values in data.items()}


def unique(items, key):
    out = {}
    for e in items:
        k = key(e)
        if k in out:
            raise ValueError(f'duplicate key {k}')
        out[k] = e
    return out


def wire(e):
    return e.a, e.b


def owner(guest, host):
    # Determine the process-specific stream by a large set of matching wire
    # keys. The same sequence number in another process is not an identity.
    sent = {wire(e): e.t for e in guest if e.kind == 5}
    hits = Counter(e.c for e in host if e.kind == 10 and
                   wire(e) in sent and e.t >= sent[wire(e)])
    most = hits.most_common(2)
    if not most or most[0][1] < len(sent) * 0.95 or (len(most) > 1 and most[1][1] > len(sent)*0.05):
        raise ValueError('ambiguous decoder')
    return most[0][0]


OP = {20038: 'status', 20037: 'reset', 20039: 'wait', 20326: 'buffer',
      20057: 'view', 20342: 'export', 20019: 'idle'}


class Calls:
    """One encoding thread. Charge only time spent inside its actual reads."""
    def __init__(self, tid, guest, host):
        self.tid = tid
        entries = [e for e in guest if e.tid == tid]
        self.index = Index(entries)
        self.owner = owner(entries, host)
        keys = {wire(e) for e in entries if e.kind == 5}
        dec = [e for e in host if e.kind in (10, 11, 12) and e.c == self.owner and wire(e) in keys]
        self.begin, self.ready, self.end = [
            unique((e for e in dec if e.kind == kind), wire) for kind in (10, 11, 12)]
        workers = Counter(e.tid for e in self.begin.values())
        self.workers = set(workers)
        self.worker = workers.most_common(1)[0][0]
        self.fence = {}
        self.read = {}
        pending = {}
        for e in entries:
            if e.kind == 5:
                pending = e
            elif e.kind == 6 and pending and pending.t <= e.a:
                self.read[e.commit] = pending

        # A reset attempt or destroy invalidates a generation. Count repeated
        # queries only when the preceding successful dispatch was observed.
        submitted, seen, current = {}, Counter(), {}
        for e in host:
            if e.kind == 10:
                current[e.tid] = e
            if e.tid not in workers:
                continue
            req = current.get(e.tid)
            if not req or req.c != self.owner:
                continue
            if e.kind in (14, 15):
                submitted.pop(e.a, None)
            if e.kind == 23 and not e.c and e.b:
                submitted[e.b] = e.t
            if e.kind == 13 and req.b == 20038:
                gen = submitted.get(e.a)
                if gen:
                    seen[gen] += 1
                self.fence[wire(req)] = (e.b, bool(gen), bool(gen and seen[gen] > 1))

    def costs(self, left, right, scheduler):
        thread = scheduler[self.tid]
        cost = Counter(thread.times(left, right))
        cost['uncovered'] = right-left-sum(cost.values())
        first = set()
        for e in self.index.between(left, right):
            if e.kind == 5:
                cost['packets_n'] += 1
                cost[OP.get(e.b, 'other') + '_n'] += 1
                if wire(e) in self.fence:
                    status, valid, repeat = self.fence[wire(e)]
                    cost['not_ready_n'] += status == 1
                    cost['known_n'] += valid
                    cost['repeat_n'] += repeat
                    cost['success_n'] += status == 0
                continue
            if e.kind == 9:
                cost['input_wait'] += clip(left, right, e.a, e.t)
            if e.kind != 6:
                continue
            a, b = max(e.a, left), e.t
            cost['read'] += b-a
            for state, dur in thread.times(a, b).items():
                cost['read_' + state] += dur
            request = self.read.get(e.commit)
            if not request:
                cost['unknown'] += b-a
                continue
            key = wire(request)
            if key not in first:
                first.add(key)
                cost['reply_n'] += 1
            cost[OP.get(request.b, 'other')] += b-a
            start, gate, end = (lookup.get(key) for lookup in (self.begin, self.ready, self.end))
            if not start or not gate or not end or start.t < request.t or end.t < start.t:
                cost['unknown'] += b-a
                continue
            cost['before'] += clip(a, b, a, start.t)
            cost['gate'] += clip(a, b, start.t, gate.t)
            cost['decode'] += clip(a, b, gate.t, end.t)
            cost['after'] += clip(a, b, end.t, b)
            worker = scheduler[start.tid]
            for state, dur in worker.times(a, min(b, start.t)).items():
                cost['before_worker_' + state] += dur
            for state, dur in thread.times(max(a, end.t), b).items():
                cost['after_reader_' + state] += dur
        if sum(cost[k] for k in ('before','gate','decode','after','unknown')) != cost['read']:
            raise ValueError('reply ledger did not balance')
        return cost


class Window:
    def __init__(self, tp, prefix):
        self.name = prefix.name
        self.trace = tr = Trace(tp, prefix)
        guest = events(prefix.with_suffix('.guest').read_bytes())
        host = events(prefix.with_suffix('.host').read_bytes())
        self.maps = group((e for e in guest if e.kind == 1), lambda e: (e.pid, e.a))
        self.g = [e for e in guest if tr.left <= e.t <= tr.right]
        self.h = [e for e in host if tr.left <= e.t <= tr.right]
        self.shown = sorted((e for e in self.h if e.kind == 34 and tr.left <= e.b <= tr.right),
                            key=lambda e: e.b)
        game_tid = Counter(e.tid for e in self.g if e.kind == 4).most_common(1)[0][0]
        sf_tid = Counter(e.tid for e in self.g if e.kind == 5 and e.tid != game_tid).most_common(1)[0][0]
        self.game = Calls(game_tid, self.g, self.h)
        self.sf = Calls(sf_tid, self.g, self.h)
        self.threads = tr.scheduler({game_tid, sf_tid} | self.game.workers | self.sf.workers)
        self.releases = [e for e in self.game.index.items if e.kind == 4 and not e.b]
        self.signals = {(e.tid, e.a): e.b for e in self.g if e.kind == 8 and e.b}
        self.fences = {}
        self.buffers = {}
        self.acquire = group((e for e in self.game.index.items if e.kind == 2), self.buffer)
        self.clocks = []
        for e in self.g + self.h:
            if e.kind in (3, 32):
                self.clocks.append(abs(e.c-e.t-tr.offset))
        if not self.clocks or statistics.median(self.clocks) > 100_000:
            raise ValueError('clock mismatch')
        entries = self.game.index
        for i, r in enumerate(self.releases):
            self.buffers[r.t] = self.buffer(r)
            prev = self.releases[i-1].t if i else tr.left
            marks = entries.between(prev, r.t)
            exports = [e for e in marks if e.kind == 7 and e.a == r.c]
            if len(exports) == 1:
                ns = self.signals.get((r.tid, exports[0].t))
                if ns:
                    self.fences[r.t] = ns
        self.by_buffer = group(self.releases, self.buffer)

    def buffer(self, e):
        mapping = self.maps.get((e.pid, e.a))
        row = mapping.before(e.t) if mapping else None
        return row.b if row else None

    def production(self):
        for i, (a, b) in enumerate(zip(self.releases, self.releases[1:]), 1):
            costs = self.game.costs(a.t, b.t, self.threads)
            row = dict(window=self.name, game_n=i, period=b.t-a.t)
            row.update(costs)
            starts = [e for e in self.game.index.between(a.t, b.t) if e.kind == 3 and e.a == b.a]
            acquisitions = [e for e in self.game.index.between(a.t, b.t) if e.kind == 2 and e.a == b.a]
            if len(starts) == 1:
                row['export_span'] = b.t-starts[0].t
            if len(acquisitions) == 1:
                cut = acquisitions[0].t
                row['to_acquire'] = cut-a.t
                row['to_acquire_read'] = sum(clip(e.a, e.t, a.t, cut)
                                               for e in self.game.index.between(a.t, cut) if e.kind == 6)
            if b.t in self.fences:
                row['gpu_tail'] = max(0, self.fences[b.t]-b.t)
            yield row

    def barrier_links(self):
        """Infer triple-buffer identities only when exactly one bijection fits.

        For these full-screen CLIENT passes the previous input stays with
        the consumer through the replacement composition. Reject a candidate
        if a producer acquired its slot before the replacement was submitted.
        """
        sf = self.sf.index
        exports = [e for e in sf.items if e.kind == 7]
        commits = Index(e for e in self.h if e.kind == 30)
        tx = unique((e for e in self.h if e.kind == 32), lambda e: e.a)
        shown = unique(self.shown, lambda e: e.a)
        passes = []
        for prev, end in zip(exports, exports[1:]):
            reads, writes = [], []
            for e in sf.between(prev.t, end.t):
                if e.kind != 24:
                    continue
                mapping = self.maps.get((e.pid, e.b))
                rec = mapping.before(e.t) if mapping else None
                if rec and e.c & 0xffffffff in (2, 5):
                    (reads if e.c & 0xffffffff == 5 else writes).append((e, rec.b))
            if len(reads) != 1 or len(writes) != 1 or reads[0][0].a != writes[0][0].a:
                raise ValueError('not a single-layer composition')
            passes.append((reads[0][0].t, reads[0][1], writes[0][1], end.t))
        identities = infer_slots(self.releases, self.game.index.items, passes, self.fences)
        self.slot_checks = identities[1]
        if identities[0] is None:
            return {}
        frames = group(self.releases, lambda e:e.a)
        index = {r.t:i for i,r in enumerate(self.releases)}
        out = {}
        for (start, src, dst, end), nxt in zip(passes, passes[1:]):
            g = frames[identities[0][src]].before(start)
            if not g or g.t not in self.fences:
                continue
            candidates = commits.between(end, nxt[0])
            if len(candidates) != 1:
                continue
            wl, = candidates
            apply = tx.get(wl.a)
            vis = shown.get(wl.a)
            if not apply or not vis or not dst == wl.b == apply.b or not wl.t <= apply.t <= vis.b:
                continue
            sf_cost = self.sf.costs(start, end, self.threads)
            ready = max(self.fences[g.t],g.t)
            out[wl.a] = dict(game_n=index[g.t], gpu_tail=ready-g.t,
                to_sf=start-ready, sf=end-start, to_wl=wl.t-end, bridge=apply.t-wl.t,
                scan=vis.b-apply.t, latency=vis.b-g.t, sf_read=sf_cost['read'],
                sf_view=sf_cost['view'], sf_status=sf_cost['status'], sf_input=sf_cost['input_wait'],
                sf_run=sf_cost['run'], sf_ready=sf_cost['ready'])
        return out

    def links(self):
        if not any(e.kind == 28 for e in self.sf.index.items):
            return self.barrier_links()
        # The sf fence can be synthetic. Its export brackets a CLIENT
        # composition, but its timestamp must not be used as GPU completion.
        marks = self.sf.index
        exports = [e for e in marks.items if e.kind == 7]
        commits = Index(e for e in self.h if e.kind == 30)
        tx = unique((e for e in self.h if e.kind == 32), lambda e:e.a)
        seen = unique(self.shown, lambda e:e.a)
        release = {e.t: (i, e) for i, e in enumerate(self.releases)}
        signals = defaultdict(list)
        for t, ns in self.fences.items():
            signals[ns].append(t)
        used = Counter()
        candidates = {}
        for prev, end, nxt in zip(exports, exports[1:], exports[2:]):
            inputs = [e for e in marks.between(prev.t, end.t) if e.kind == 28]
            next_inputs = [e for e in marks.between(end.t, nxt.t) if e.kind == 28]
            matched = [e for e in inputs if e.c in signals]
            if len(matched) != 1 or len(signals[matched[0].c]) != 1 or not next_inputs:
                continue
            token = matched[0]
            g, = signals[token.c]
            i, frame = release[g]
            used[i] += 1
            cb = self.buffer(frame)
            if not cb or cb not in self.acquire:
                continue
            reuse = self.acquire[cb].after(g)
            begin = min(e.a for e in inputs)
            if not g <= begin <= token.t or (reuse and reuse.t <= token.t):
                continue
            if token.c > token.t:
                continue
            bucket = commits.between(end.t, nxt.t)
            if len(bucket) != 1 or bucket[0].t > min(e.a for e in next_inputs):
                continue
            wl, = bucket
            apply = tx.get(wl.a)
            shown = seen.get(wl.a)
            if not apply or not shown or wl.b != apply.b or not wl.t <= apply.t <= shown.b:
                continue
            # Charge only the non-overlapping remainder after both the
            # producer and the imported fence are available.
            available = max(g, token.c)
            cut = max(available, begin)
            sf = self.sf.costs(begin, end.t, self.threads)
            candidates[wl.a] = dict(game_n=i, gpu_tail=available-g,
                to_sf=cut-available, sf=end.t-cut, to_wl=wl.t-end.t,
                bridge=apply.t-wl.t, scan=shown.b-apply.t, latency=shown.b-g,
                sf_read=sf['read'], sf_view=sf['view'], sf_status=sf['status'],
                sf_input=sf['input_wait'], sf_run=sf['run'], sf_ready=sf['ready'])
        return {k:v for k,v in candidates.items() if used[v['game_n']] == 1}

    def display(self):
        matches = self.links()
        for n, (a, b) in enumerate(zip(self.shown, self.shown[1:]),1):
            left, right = matches.get(a.a), matches.get(b.a)
            row = dict(window=self.name, display_n=n, period=b.b-a.b)
            if right:
                row.update(right)
            if left and right and left['game_n']<right['game_n']:
                i, j = left['game_n'], right['game_n']
                row['step_n'] = j-i
                row['production'] = self.releases[j].t-self.releases[i].t
                remaining = row['period']-row['production']
                for k in STAGES:
                    change = right[k]-left[k]
                    row['d_'+k] = change
                    remaining -= change
                if remaining != 0:
                    raise ValueError('presentation ledger did not balance')
            yield row


STAGES = ('gpu_tail', 'to_sf', 'sf', 'to_wl', 'bridge', 'scan')


def infer_slots(releases, events, passes, fences):
    images = group(releases, lambda e:e.a)
    acquire = group((e for e in events if e.kind==2), lambda e:e.a)
    sources = sorted({item[1] for item in passes})
    if len(images) != 3 or len(sources) != 3 or images.keys() != acquire.keys():
        return None, []
    accepted, scores = [], []
    for perm in permutations(sorted(images)):
        slots = dict(zip(sources,perm))
        late = early = duplicate = unsignaled = tested = 0
        used = set()
        for (t, src, _, _), nxt in zip(passes, passes[1:]):
            image = slots[src]
            release = images[image].before(t)
            if not release:
                continue
            key = release.t
            duplicate += key in used
            used.add(key)
            unsignaled += fences.get(key,0) > t
            reuse = acquire[image].after(key)
            if reuse:
                tested += 1
                late += reuse.t <= t
                early += reuse.t < nxt[3]
        scores.append((tested,late,duplicate,unsignaled,early))
        if tested and not (late or duplicate or unsignaled or early):
            accepted.append(slots)
    return (accepted[0] if len(accepted)==1 else None), scores
