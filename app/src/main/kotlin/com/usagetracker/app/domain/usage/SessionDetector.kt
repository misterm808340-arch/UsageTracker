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
 *   app is resumed — inflating daily totals by many hours (user: 4 h real
 *   usage shown as 23 h).
 *
 *   Fix: usage time now counts SCREEN-ON time per app:
 *   - SCREEN_NON_INTERACTIVE / KEYGUARD_SHOWN closes the current counted
 *     session immediately (the app may stay "foreground" in the system's
 *     view, but it is no longer in use).
 *   - SCREEN_INTERACTIVE / KEYGUARD_HIDDEN re-opens the SAME app's session
 *     at the screen-on timestamp if no other app was resumed in between
 *     (no new ACTIVITY_RESUMED event fires when the user returns to the
 *     already-foreground app).
 *   - ACTIVITY_STOPPED (API 31+) also closes the counted session — on AOSP
 *     devices screen-off stops the activity, providing the missing pause.
 *
 *   On devices that DO emit ACTIVITY_PAUSED on screen-off (clean AOSP), the
 *   session is already closed before the screen event arrives, so the screen
 *   events are harmless no-ops — behavior is unchanged there.
 *
 *   If a device emits no screen events at all, we fall back to the legacy
 *   behavior (session runs until next RESUMED/PAUSED, capped at 6 h).
 *
 * INFERRED — NOT VERIFIED.
 */
object SessionDetector {

    private const val MIN_DURATION_MS = 1_000L        // 1 second
    private const val MAX_SINGLE_BUCKET_MS = 6L * 60L * 60L * 1000L  // 6h cap (anti-stuck)

    fun detect(events: List<UsageEventRecord>, rangeStartMs: Long, rangeEndMs: Long): List<UsageBucket> {
        if (events.isEmpty()) return emptyList()

        val sorted = events.sortedBy { it.timestampMs }
        val buckets = ArrayList<UsageBucket>(sorted.size / 2 + 1)

        var currentPkg: String? = null
        var currentStart: Long = -1L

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
                    // v1.4.1: screen went off / lockscreen shown — stop counting
                    // the current app immediately. KEEP currentPkg: on OEMs that
                    // never send ACTIVITY_PAUSED the app is still "foreground"
                    // and will be re-opened by the next screen-on event.
                    if (currentPkg != null && currentStart >= 0L) {
                        closeBucket(buckets, currentPkg!!, currentStart, ev.timestampMs)
                        currentStart = -1L
                    }
                }
                UsageEventRecord.Type.SCREEN_INTERACTIVE,
                UsageEventRecord.Type.KEYGUARD_HIDDEN -> {
                    // v1.4.1: screen came back on and the same app is still
                    // foreground (no RESUMED fired in between) — start counting
                    // again from the screen-on timestamp.
                    if (currentPkg != null && currentStart < 0L) {
                        currentStart = ev.timestampMs
                    }
                }
                else -> { /* ignore */ }
            }
        }
        // Trailing open bucket — cap at rangeEndMs (and at wall-clock now).
        // If the session was closed by a screen-off event (currentStart == -1),
        // nothing is open — no phantom hours are added.
        if (currentPkg != null && currentStart >= 0L) {
            closeBucket(buckets, currentPkg!!, currentStart, rangeEndMs.coerceAtMost(System.currentTimeMillis()))
        }

        return buckets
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
}
