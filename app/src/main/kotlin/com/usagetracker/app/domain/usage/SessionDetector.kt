package com.usagetracker.app.domain.usage

import com.usagetracker.app.domain.model.UsageBucket
import com.usagetracker.app.domain.model.UsageEventRecord

/**
 * Turns a flat stream of [UsageEventRecord]s into foreground [UsageBucket]s.
 *
 * Rules (mirror common Android usage-engine behavior):
 *   - A bucket starts on ACTIVITY_RESUMED.
 *   - It ends on the next ACTIVITY_PAUSED / ACTIVITY_STOPPED for the SAME
 *     package, OR on the next ACTIVITY_RESUMED for a DIFFERENT package
 *     (whichever first).
 *   - Buckets with duration < MIN_DURATION_MS are dropped (short UI flickers
 *     such as notification taps, permission dialogs, etc.).
 *   - Buckets that span a day boundary are split at midnight local time, so
 *     the daily aggregate belongs to the correct day.
 *   - Duplicate consecutive RESUMED events for the same package are merged.
 *
 * v1.4.1-fix — SCREEN-AWARE SESSIONS (the "23 hours shown vs 4 hours used" bug):
 *
 *   Many OEM ROMs (Samsung One UI, Xiaomi MIUI, etc.) do NOT emit
 *   ACTIVITY_PAUSED when the screen turns off. The last app's session then
 *   keeps "running" through the whole screen-off/idle period until the next
 *   app is resumed — inflating daily totals by many hours.
 *
 *   Fix: usage time counts SCREEN-ON time per app:
 *   - SCREEN_NON_INTERACTIVE / KEYGUARD_SHOWN close the current counted
 *     session immediately.
 *   - SCREEN_INTERACTIVE / KEYGUARD_HIDDEN re-open the SAME app's session
 *     at the screen-on timestamp if no other app was resumed in between.
 *   - ACTIVITY_STOPPED (API 31+) also closes the counted session.
 *
 * v1.4.2-fix — INCREMENTAL / SEEDED DETECTION (the "4 hours used, 1 hour
 * shown" bug):
 *
 *   v1.4.1 made detection STATELESS per sync: every sync re-derived the whole
 *   day from whatever events the UsageStatsManager ring buffer still held.
 *   Android's event log is a bounded ring buffer shared system-wide, and the
 *   screen/keyguard events added in v1.4.1 dramatically raise event volume —
 *   so morning events get EVICTED within a few hours. Consequences:
 *     - a sync late in the day sees only the recent tail (Overview showed 1 h
 *       for a 4 h day);
 *     - an ONGOING session whose opening RESUMED was evicted is invisible to
 *       every later sync, so its continuation was never persisted.
 *
 *   Fix: detection is now STATEFUL. [detectWithState] accepts a SEED — the
 *   foreground session (package + start) carried over from the previous sync
 *   — and RETURNS the open session state at the end of the stream, which the
 *   caller persists (UsageSyncStateStore). Each sync processes only NEW
 *   events (from lastEventTs - overlap), stitches the seed into the stream,
 *   and the trailing open bucket is closed at `end` and REPLACEd (same
 *   primary key) on the next sync — so long sessions accumulate correctly
 *   across syncs even when their opening event has long been evicted.
 *
 *   Adjacent same-package buckets separated by <= MERGE_GAP_MS are merged, so
 *   the small overlap window between syncs cannot produce split rows.
 *
 * INFERRED — NOT VERIFIED.
 */
object SessionDetector {

    private const val MIN_DURATION_MS = 1_000L        // 1 second
    private const val MAX_SINGLE_BUCKET_MS = 6L * 60L * 60L * 1000L  // 6h cap (anti-stuck)
    private const val MERGE_GAP_MS = 2_000L           // glue gap across sync overlaps

    /**
     * Result of one detection pass.
     *
     * [openPkg] is the package still considered foreground at the end of the
     * stream (null when the user left the app). [openStartMs] is the start of
     * the currently COUNTED segment, or -1 when the session was closed by a
     * screen-off/keyguard event and the same app is still foreground (it will
     * be re-opened by the next screen-on event, or by the next RESUMED).
     */
    data class DetectResult(
        val buckets: List<UsageBucket>,
        val openPkg: String?,
        val openStartMs: Long,
    )

    /** Stateless convenience entry point (no seed). */
    fun detect(events: List<UsageEventRecord>, rangeStartMs: Long, rangeEndMs: Long): List<UsageBucket> =
        detectWithState(events, rangeStartMs, rangeEndMs, null, -1L).buckets

    /**
     * Stateful detection. [seedPkg]/[seedStartMs] describe the open session
     * carried over from the previous sync (null seed = fresh/full pass).
     */
    fun detectWithState(
        events: List<UsageEventRecord>,
        rangeStartMs: Long,
        rangeEndMs: Long,
        seedPkg: String?,
        seedStartMs: Long,
    ): DetectResult {
        val sorted = events.sortedBy { it.timestampMs }
        val buckets = ArrayList<UsageBucket>(sorted.size / 2 + 1)

        var currentPkg: String? = seedPkg
        var currentStart: Long = if (seedPkg != null) seedStartMs else -1L

        for (ev in sorted) {
            when (ev.eventType) {
                UsageEventRecord.Type.ACTIVITY_RESUMED -> {
                    if (currentPkg != null && currentPkg != ev.packageName) {
                        // Implicit pause for the previous pkg — close its bucket.
                        // (If its counted session was already closed by a screen-off
                        // event, currentStart is -1 and closeBucket is skipped.)
                        if (currentStart >= 0L) {
                            closeBucket(buckets, currentPkg!!, currentStart, ev.timestampMs)
                        }
                        currentPkg = ev.packageName
                        currentStart = ev.timestampMs
                    } else if (currentPkg == null) {
                        currentPkg = ev.packageName
                        currentStart = ev.timestampMs
                    } else if (currentStart < 0L) {
                        // Same app again after a screen-off close (no RESUMED was
                        // seen while the screen was off — e.g. unlocked straight
                        // back into the same app): start a fresh counted segment.
                        currentStart = ev.timestampMs
                    }
                    // Duplicate RESUMED for same pkg with an open session: ignore.
                }
                UsageEventRecord.Type.ACTIVITY_PAUSED,
                UsageEventRecord.Type.ACTIVITY_STOPPED -> {
                    if (currentPkg == ev.packageName && currentStart >= 0L) {
                        closeBucket(buckets, currentPkg!!, currentStart, ev.timestampMs)
                        currentPkg = null
                        currentStart = -1L
                    }
                }
                UsageEventRecord.Type.SCREEN_NON_INTERACTIVE,
                UsageEventRecord.Type.KEYGUARD_SHOWN -> {
                    // Screen went off / lockscreen shown — stop counting the
                    // current app immediately. KEEP currentPkg: on OEMs that
                    // never send ACTIVITY_PAUSED the app is still "foreground"
                    // and will be re-opened by the next screen-on event.
                    if (currentPkg != null && currentStart >= 0L) {
                        closeBucket(buckets, currentPkg!!, currentStart, ev.timestampMs)
                        currentStart = -1L
                    }
                }
                UsageEventRecord.Type.SCREEN_INTERACTIVE,
                UsageEventRecord.Type.KEYGUARD_HIDDEN -> {
                    // Screen came back on and the same app is still foreground
                    // (no RESUMED fired in between) — start counting again
                    // from the screen-on timestamp.
                    if (currentPkg != null && currentStart < 0L) {
                        currentStart = ev.timestampMs
                    }
                }
                else -> { /* ignore */ }
            }
        }

        // Trailing open bucket — close at the end of the window (capped at
        // wall-clock now). The caller persists it; the next sync seeds the
        // same session and REPLACEds the row with the extended duration.
        if (currentPkg != null && currentStart >= 0L) {
            closeBucket(buckets, currentPkg!!, currentStart, rangeEndMs.coerceAtMost(System.currentTimeMillis()))
        }

        return DetectResult(mergeAdjacent(buckets), currentPkg, currentStart)
    }

    private fun closeBucket(
        out: MutableList<UsageBucket>,
        pkg: String,
        start: Long,
        end: Long,
    ) {
        val safeEnd = end.coerceAtLeast(start + 1L)
        val duration = safeEnd - start
        if (duration < MIN_DURATION_MS) return
        val cappedEnd = if (duration > MAX_SINGLE_BUCKET_MS) start + MAX_SINGLE_BUCKET_MS else safeEnd
        // Split across day boundaries (local tz).
        splitAcrossDays(pkg, start, cappedEnd, out)
    }

    private fun splitAcrossDays(pkg: String, start: Long, end: Long, out: MutableList<UsageBucket>) {
        val tz = java.util.TimeZone.getDefault()
        var s = start
        while (s < end) {
            val dayEnd = com.usagetracker.app.domain.model.DaySlice.endOfDay(s, tz) + 1L
            val chunkEnd = minOf(end, dayEnd)
            out.add(UsageBucket(pkg, s, chunkEnd))
            s = chunkEnd
        }
    }

    /**
     * Merge adjacent same-package buckets separated by <= [MERGE_GAP_MS]
     * (e.g. the 1–2 s overlap between consecutive sync windows, or a blink of
     * a screen-off). Keeps daily totals free of split-row double counting.
     */
    private fun mergeAdjacent(buckets: List<UsageBucket>): List<UsageBucket> {
        if (buckets.size <= 1) return buckets
        val sorted = buckets.sortedBy { it.startTimeMs }
        val out = ArrayList<UsageBucket>(sorted.size)
        var cur = sorted[0]
        for (i in 1 until sorted.size) {
            val b = sorted[i]
            if (b.packageName == cur.packageName && b.startTimeMs - cur.endTimeMs <= MERGE_GAP_MS) {
                cur = UsageBucket(cur.packageName, cur.startTimeMs, maxOf(cur.endTimeMs, b.endTimeMs))
            } else {
                out.add(cur)
                cur = b
            }
        }
        out.add(cur)
        return out
    }
}
