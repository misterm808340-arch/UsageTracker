#!/usr/bin/env python3
"""1:1 port of SessionDetector.detectWithState + the incremental sync loop
(UsageRepositoryImpl.syncFreshOrIncrementalLocked) to validate the v1.4.2
algorithm against the exact reported bug scenarios."""
import bisect

MIN_DURATION_MS = 1_000
MAX_SINGLE_BUCKET_MS = 6 * 60 * 60 * 1000
MERGE_GAP_MS = 2_000
SYNC_OVERLAP_MS = 2_000
FRESH_WINDOW_MS = 60_000

# event type constants (mirror UsageEventRecord.Type)
RESUMED, PAUSED, STOPPED = "RESUMED", "PAUSED", "STOPPED"
SCR_ON, SCR_OFF = "SCR_ON", "SCR_OFF"

def end_of_day_split(pkg, start, end, out):
    # single-day test data; treat each bucket as-is (day-split tested separately)
    out.append((pkg, start, end))

def close_bucket(out, pkg, start, end):
    safe_end = max(end, start + 1)
    dur = safe_end - start
    if dur < MIN_DURATION_MS: return
    capped_end = start + MAX_SINGLE_BUCKET_MS if dur > MAX_SINGLE_BUCKET_MS else safe_end
    end_of_day_split(pkg, start, capped_end, out)

def merge_adjacent(buckets):
    if len(buckets) <= 1: return buckets
    buckets = sorted(buckets, key=lambda b: b[1])
    out = []
    cur = buckets[0]
    for b in buckets[1:]:
        if b[0] == cur[0] and b[1] - cur[2] <= MERGE_GAP_MS:
            cur = (cur[0], cur[1], max(cur[2], b[2]))
        else:
            out.append(cur); cur = b
    out.append(cur)
    return out

def detect_with_state(events, range_start, range_end, seed_pkg=None, seed_start=-1):
    buckets = []
    cur_pkg = seed_pkg
    cur_start = seed_start if seed_pkg is not None else -1
    for pkg, ts, typ in sorted(events, key=lambda e: e[1]):
        if typ == RESUMED:
            if cur_pkg is not None and cur_pkg != pkg:
                if cur_start >= 0: close_bucket(buckets, cur_pkg, cur_start, ts)
                cur_pkg, cur_start = pkg, ts
            elif cur_pkg is None:
                cur_pkg, cur_start = pkg, ts
            elif cur_start < 0:
                cur_start = ts
        elif typ in (PAUSED, STOPPED):
            if cur_pkg == pkg and cur_start >= 0:
                close_bucket(buckets, cur_pkg, cur_start, ts)
                cur_pkg, cur_start = None, -1
        elif typ == SCR_OFF:
            if cur_pkg is not None and cur_start >= 0:
                close_bucket(buckets, cur_pkg, cur_start, ts)
                cur_start = -1
        elif typ == SCR_ON:
            if cur_pkg is not None and cur_start < 0:
                cur_start = ts
    if cur_pkg is not None and cur_start >= 0:
        close_bucket(buckets, cur_pkg, cur_start, min(range_end, NOW_CEIL))
    return merge_adjacent(buckets), cur_pkg, cur_start

NOW_CEIL = 0  # set per scenario

# ---------------- incremental sync simulation ----------------
class DB:
    """sessions table: PK=(pkg,start) with REPLACE; mirrors Room."""
    def __init__(self): self.rows = {}
    def insert_all(self, buckets):
        for pkg, s, e in buckets:
            self.rows[(pkg, s)] = e
    def total(self, pkg=None):
        return sum(e - s for (p, s), e in self.rows.items() if pkg is None or p == pkg)

class RingBuffer:
    """UsageStatsManager event log: evicts events older than `keep_ms`."""
    def __init__(self, keep_ms): self.events = []; self.keep_ms = keep_ms
    def add(self, e): self.events.append(e)
    def evict(self, now):
        cutoff = now - self.keep_ms
        self.events = [e for e in self.events if e[1] >= cutoff]
    def query(self, begin, end):
        return [e for e in self.events if begin <= e[1] <= end]

def run_sync(db, buffer, state, begin_requested, end, now):
    """Mirrors syncFreshOrIncrementalLocked."""
    if state is None:
        events = buffer.query(begin_requested, end)
        buckets, open_pkg, open_start = detect_with_state(events, begin_requested, end)
        db.insert_all(buckets)
        state = dict(state_begin=begin_requested,
                     last_ts=max([e[1] for e in events], default=begin_requested),
                     open_pkg=open_pkg, open_start=open_start)
        return state
    begin = max(state["last_ts"] - SYNC_OVERLAP_MS, state["state_begin"] - SYNC_OVERLAP_MS)
    events = buffer.query(begin, end)
    buckets, open_pkg, open_start = detect_with_state(events, begin, end, state["open_pkg"], state["open_start"])
    db.insert_all(buckets)
    max_ts = max([e[1] for e in events], default=state["last_ts"])
    state = dict(state_begin=state["state_begin"],
                 last_ts=max(state["last_ts"], max_ts),
                 open_pkg=open_pkg, open_start=open_start)
    return state

def ev(dur, pkg, ts): return (pkg, ts, dur)

# ======================================================================
def scenario_a():
    """THE BUG: one 4-hour session (09:00-13:00) in app X, no screen-off,
    ring buffer keeps only 1h of events, syncs every 15 min."""
    global NOW_CEIL
    NOW_CEIL = 13 * 3600 * 1000
    H = 3600 * 1000
    buf = RingBuffer(keep_ms=1 * H)          # aggressive eviction
    db = DB()
    state = None
    events_added = 0
    for t in range(9 * H, 13 * H + 1, 15 * 60 * 1000):
        if events_added == 0:
            buf.add(ev(RESUMED, "X", 9 * H)); events_added = 1
        buf.evict(t)                          # system evicts old events
        state = run_sync(db, buf, state, 8 * H, t, t)   # 8h = day start / requested begin
    total_h = db.total("X") / H
    print(f"A: 4h session, buffer keeps 1h -> app shows {total_h:.2f}h  {'PASS' if abs(total_h - 4) < 0.01 else 'FAIL'}")

def scenario_b():
    """Screen-aware counting: 09:00-10:00 use, screen off 10:00-11:00,
    11:00-12:00 same app again (no RESUMED re-emit on OEM). Total = 2h."""
    global NOW_CEIL
    H = 3600 * 1000
    NOW_CEIL = 12 * H
    db = DB(); state = None
    buf = RingBuffer(keep_ms=24 * H)
    buf.add(ev(RESUMED, "X", 9 * H))
    for t in [9*H+15*60*1000*k for k in range(4)]:
        buf.evict(t); state = run_sync(db, buf, state, 8 * H, t, t)
    buf.add(ev(SCR_OFF, "screen", 10 * H)); buf.add(ev(SCR_ON, "screen", 11 * H))
    for t in [11*H+15*60*1000*k for k in range(1, 5)]:
        buf.evict(t); state = run_sync(db, buf, state, 8 * H, t, t)
    total_h = db.total("X") / H
    print(f"B: 2h screen-on (off 10-11)  -> app shows {total_h:.2f}h  {'PASS' if abs(total_h - 2) < 0.01 else 'FAIL'}")

def scenario_c():
    """App switch: X 09:00-09:30, Y 09:30-10:00. No overlap, no double count."""
    global NOW_CEIL
    H = 3600 * 1000
    NOW_CEIL = 10 * H
    db = DB(); state = None
    buf = RingBuffer(keep_ms=24 * H)
    buf.add(ev(RESUMED, "X", 9 * H)); buf.add(ev(RESUMED, "Y", 9 * H + 30 * 60 * 1000))
    for t in [9*H + k*15*60*1000 for k in range(1, 5)]:
        buf.evict(t); state = run_sync(db, buf, state, 8 * H, t, t)
    tx, ty = db.total("X") / (30*60*1000), db.total("Y") / (30*60*1000)
    print(f"C: switch X 30m / Y 30m      -> X={tx*30:.0f}m Y={ty*30:.0f}m  {'PASS' if abs(tx-1)<0.01 and abs(ty-1)<0.01 else 'FAIL'}")

def scenario_d():
    """Screen-off mid-session, PAUSED after: no phantom continuation.
    X 09:00-09:30, screen off 09:30, user leaves via PAUSED 09:31 (OEM late pause),
    screen on 09:35 straight into Z. X must count exactly 30m (+1s noise max)."""
    global NOW_CEIL
    H = 3600 * 1000
    NOW_CEIL = 10 * H
    db = DB(); state = None
    buf = RingBuffer(keep_ms=24 * H)
    buf.add(ev(RESUMED, "X", 9 * H))
    buf.add(ev(SCR_OFF, "screen", 9 * H + 30 * 60 * 1000))
    buf.add(ev(PAUSED, "X", 9 * H + 31 * 60 * 1000))
    buf.add(ev(SCR_ON, "screen", 9 * H + 35 * 60 * 1000))
    buf.add(ev(RESUMED, "Z", 9 * H + 35 * 60 * 1000 + 1))
    for t in [9*H + k*10*60*1000 for k in range(1, 6)]:
        buf.evict(t); state = run_sync(db, buf, state, 8 * H, t, t)
    tx = db.total("X") / (30*60*1000)
    print(f"D: 30m session closed on scr-off -> X={tx*30:.1f}m  {'PASS' if abs(tx-1) < 0.02 else 'FAIL'}")

scenario_a(); scenario_b(); scenario_c(); scenario_d()
