-- Run with the Perfetto trace processor against a separate in-game trace.
-- Confirm the thread IDs against a simultaneous schedstat snapshot. The
-- renderer process name is unavailable on some production Android builds.
CREATE PERFETTO TABLE game_submissions AS
SELECT tr.utid, s.ts, s.ts + s.dur AS end_ts
FROM slice AS s
JOIN thread_track AS tr ON tr.id = s.track_id
WHERE s.name = 'QueueSubmit' AND s.dur > 0;

-- A complete interval must contain adjacent sleep and runnable slices.
-- Never charge preemption, a missing switch, or an open interval to a wakeup.
CREATE PERFETTO TABLE game_wakes AS
WITH timeline AS (
  SELECT s.utid, s.waker_utid, s.ts, s.dur, s.state,
         lag(s.ts) OVER w AS start_ts,
         lag(s.dur) OVER w AS sleep_ns,
         lag(s.state) OVER w AS prev_state
  FROM thread_state AS s
  JOIN thread AS t USING (utid)
  WHERE t.name IN ('SDLThread', 'RenderEngine')
  WINDOW w AS (PARTITION BY s.utid ORDER BY s.ts, s.id)
)
SELECT utid, waker_utid, start_ts, ts AS wake_ts, sleep_ns, dur AS ready_ns
FROM timeline
WHERE state = 'R' AND prev_state = 'S' AND sleep_ns > 0 AND dur > 0
  AND start_ts + sleep_ns = ts
  AND waker_utid IN (SELECT utid FROM game_submissions);

-- Only count a host submit entirely within the blocked interval of the
-- thread it woke. This is a temporal correlation, not an API attribution.
WITH matched AS (
  SELECT w.utid, w.waker_utid, w.start_ts, w.sleep_ns, w.ready_ns,
         count(s.ts) AS submits, w.wake_ts - max(s.end_ts) AS after_ns
  FROM game_wakes AS w
  LEFT JOIN game_submissions AS s ON s.utid = w.waker_utid
       AND s.ts >= w.start_ts AND s.end_ts <= w.wake_ts
  GROUP BY w.utid, w.waker_utid, w.start_ts, w.sleep_ns, w.ready_ns, w.wake_ts
)
SELECT t.name AS role, t.tid AS tid, worker.tid AS waker,
       CASE WHEN submits = 0 THEN 'no_submit'
            WHEN after_ns > 5000000 THEN 'tail_gt5ms'
            ELSE 'tail_le5ms' END AS window,
       count(*) AS wakes, sum(submits) AS submits,
       round(sum(sleep_ns) / 1e6, 2) AS blocked_ms,
       round(sum(ready_ns) / 1e6, 2) AS runnable_ms,
       round(sum(after_ns) / 1e6, 2) AS after_submit_ms,
       round(max(after_ns) / 1e6, 2) AS max_after_submit_ms
FROM matched AS m
JOIN thread AS t ON t.utid = m.utid
JOIN thread AS worker ON worker.utid = m.waker_utid
GROUP BY t.name, t.tid, worker.tid, window
ORDER BY role, tid, waker, window;
