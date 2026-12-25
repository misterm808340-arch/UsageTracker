package com.usagetracker.app.data.repository

import android.content.Context
import com.usagetracker.app.data.datasource.InstalledAppsDataSource
import com.usagetracker.app.data.datasource.UsageStatsDataSource
import com.usagetracker.app.data.datastore.UsageSyncStateStore
import com.usagetracker.app.data.local.UsageDatabase
import com.usagetracker.app.data.local.entity.AppInfoEntity
import com.usagetracker.app.data.local.entity.DailyUsageEntity
import com.usagetracker.app.data.local.entity.UsageSessionEntity
import com.usagetracker.app.domain.model.AppRanking
import com.usagetracker.app.domain.model.AppUsageInfo
import com.usagetracker.app.domain.model.DailyUsage
import com.usagetracker.app.domain.model.DaySlice
import com.usagetracker.app.domain.model.EpochDay
import com.usagetracker.app.domain.model.HourlyUsage
import com.usagetracker.app.domain.model.TimelineEntry
import com.usagetracker.app.domain.model.UsageBucket
import com.usagetracker.app.domain.usage.SessionDetector
import com.usagetracker.app.domain.usage.UsageAggregator
import com.usagetracker.app.domain.util.SystemPackageFilter
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Coordinates UsageStatsManager → SessionDetector → UsageAggregator → Room.
 *
 * v1.2.2-fix: all UsageStatsManager / PackageManager / aggregation work now runs
 * on Dispatchers.IO (previously it blocked the main thread), installed-app scans
 * are throttled, and range rankings reuse the Room-persisted sessions instead of
 * re-querying weeks of UsageEvents on every screen refresh.
 */
class UsageRepositoryImpl(
    private val context: Context,
    private val db: UsageDatabase,
    private val usageStats: UsageStatsDataSource,
    private val installedApps: InstalledAppsDataSource,
    private val syncState: UsageSyncStateStore,
) {

    private val syncMutex = Mutex()
    private var lastInstalledScanMs = 0L
    @Volatile private var lastIncrementalAtMs = 0L

    /**
     * Throttled: full PackageManager scan at most once every 5 minutes.
     *
     * v1.4.1-fix — THE BLOCKER PICKER BUG: this method used to accept an
     * includeSystem parameter and stored only the requested subset into the
     * app_info table (deleteMissing wiped the rest). Any screen that refreshed
     * with includeSystem=false (Overview, Apps) removed every system app row;
     * the blocker picker then read the table within the throttle window and
     * saw only user apps. The table now ALWAYS stores the complete installed
     * app list (system + user); screens that hide system apps filter at
     * display time via the isSystem flag / SystemPackageFilter.
     *
     * [force] bypasses the throttle — used by the blocker picker so a freshly
     * installed app is immediately selectable.
     */
    suspend fun refreshInstalledApps(force: Boolean = false) = withContext(Dispatchers.IO) {
        val now = System.currentTimeMillis()
        if (!force && now - lastInstalledScanMs < INSTALLED_SCAN_THROTTLE_MS) return@withContext
        lastInstalledScanMs = now
        val list = installedApps.listInstalled()
        val entities = list.map { installedApps.toEntity(it, now) }
        db.appInfoDao().upsert(entities)
        db.appInfoDao().deleteMissing(list.map { it.packageName })
    }

    suspend fun appLabels(): Map<String, String> = withContext(Dispatchers.IO) {
        db.appInfoDao().getAll().associate { it.packageName to it.label }
    }

    suspend fun appSystemFlags(): Map<String, Boolean> = withContext(Dispatchers.IO) {
        db.appInfoDao().getAll().associate { it.packageName to it.isSystem }
    }

    fun observeApps(): Flow<List<AppInfoEntity>> = db.appInfoDao().observeAll()

    /**
     * Pull fresh events from [android.app.usage.UsageStatsManager], run the
     * session detector, persist sessions, recompute daily aggregates.
     * Runs entirely on IO; guarded by a mutex so parallel callers don't
     * duplicate work.
     *
     * v1.4.2-fix — INCREMENTAL SYNC (the "4 hours used, 1 hour shown" bug):
     *
     * The old sync was stateless — every pass re-derived the requested range
     * from whatever events the UsageStatsManager ring buffer still held. The
     * buffer evicts old events (much faster since v1.4.1 added screen/keyguard
     * events), so a late-day sync lost the morning, and an ongoing session
     * whose opening RESUMED had been evicted never continued — the Overview
     * showed 1 h for a 4 h day.
     *
     * Now:
     *   - "fresh" requests (end ≈ now) process only NEW events since the last
     *     sync, seeding the detector with the previously open session and
     *     saving its new state in [UsageSyncStateStore]; the trailing open
     *     bucket is REPLACEd (same primary key) on every sync, so long
     *     sessions accumulate correctly.
     *   - historical requests (end well before now) only process what the
     *     incremental state doesn't already cover — use [backfillHistory].
     *   - daily rows for each touched day are REBUILT from the full set of
     *     persisted session rows for that day (v1.4.1 fix, kept).
     */
    suspend fun syncRange(startMs: Long, endMs: Long): List<UsageBucket> = withContext(Dispatchers.IO) {
        syncMutex.withLock {
            val now = System.currentTimeMillis()
            val state = syncState.load()
            if (state == null || endMs >= now - FRESH_WINDOW_MS) {
                syncFreshOrIncrementalLocked(startMs, endMs, state, now)
            } else {
                syncHistoryLocked(startMs, endMs, state)
            }
        }
    }

    /**
     * Explicit one-time backfill of a historical range (e.g. the 7/30-day
     * views on a fresh install). Processes only what the incremental state
     * doesn't already cover, so it never double-counts.
     */
    suspend fun backfillHistory(rangeStartMs: Long): Unit = withContext(Dispatchers.IO) {
        syncMutex.withLock {
            val now = System.currentTimeMillis()
            val state = syncState.load()
            if (state != null) {
                val effectiveEnd = state.stateBeginMs - 1
                if (effectiveEnd <= rangeStartMs) return@withLock
                val events = usageStats.queryEvents(rangeStartMs, effectiveEnd)
                val result = SessionDetector.detectWithState(events, rangeStartMs, effectiveEnd, null, -1L)
                persistBuckets(result.buckets)
            } else {
                // No state yet — this backfill becomes the first sync: detect
                // everything up to now and adopt the resulting state.
                val events = usageStats.queryEvents(rangeStartMs, now)
                val result = SessionDetector.detectWithState(events, rangeStartMs, now, null, -1L)
                persistBuckets(result.buckets)
                syncState.save(
                    UsageSyncStateStore.SyncState(
                        stateBeginMs = rangeStartMs,
                        lastEventTsMs = maxOf(events.maxOfOrNull { it.timestampMs } ?: rangeStartMs, rangeStartMs),
                        openPkg = result.openPkg,
                        openStartMs = result.openStartMs,
                    )
                )
            }
        }
    }

    private suspend fun syncFreshOrIncrementalLocked(
        startMs: Long,
        endMs: Long,
        state: UsageSyncStateStore.SyncState?,
        now: Long,
    ): List<UsageBucket> {
        // Rapid repeated calls (Overview + hourly histogram refresh together)
        // don't need a second pass within a couple of seconds.
        if (state != null && now - lastIncrementalAtMs < 2_000L) return emptyList()
        lastIncrementalAtMs = now
        return if (state == null) {
            // First sync ever (or first after a data wipe): full-window detect,
            // then adopt the resulting state for future incremental syncs.
            val events = usageStats.queryEvents(startMs, endMs)
            val result = SessionDetector.detectWithState(events, startMs, endMs, null, -1L)
            persistBuckets(result.buckets)
            syncState.save(
                UsageSyncStateStore.SyncState(
                    stateBeginMs = startMs,
                    lastEventTsMs = maxOf(events.maxOfOrNull { it.timestampMs } ?: startMs, startMs),
                    openPkg = result.openPkg,
                    openStartMs = result.openStartMs,
                )
            )
            result.buckets
        } else {
            // Incremental: only events newer than the last processed one, with
            // a small overlap for timestamp jitter. The seed stitches the
            // previously open session into this window.
            val begin = (state.lastEventTsMs - SYNC_OVERLAP_MS).coerceAtLeast(state.stateBeginMs - SYNC_OVERLAP_MS)
            val events = usageStats.queryEvents(begin, endMs)
            val result = SessionDetector.detectWithState(events, begin, endMs, state.openPkg, state.openStartMs)
            persistBuckets(result.buckets)
            val maxTs = events.maxOfOrNull { it.timestampMs }
            syncState.save(
                UsageSyncStateStore.SyncState(
                    stateBeginMs = state.stateBeginMs,
                    lastEventTsMs = maxOf(state.lastEventTsMs, maxTs ?: state.lastEventTsMs),
                    openPkg = result.openPkg,
                    openStartMs = result.openStartMs,
                )
            )
            result.buckets
        }
    }

    /** Historical (not "now") request — only what the state doesn't cover. */
    private suspend fun syncHistoryLocked(
        startMs: Long,
        endMs: Long,
        state: UsageSyncStateStore.SyncState,
    ): List<UsageBucket> {
        val effectiveEnd = minOf(endMs, state.stateBeginMs - 1)
        if (effectiveEnd <= startMs) return emptyList()
        val events = usageStats.queryEvents(startMs, effectiveEnd)
        val result = SessionDetector.detectWithState(events, startMs, effectiveEnd, null, -1L)
        persistBuckets(result.buckets)
        return result.buckets
    }

    /**
     * Persist buckets and rebuild each touched day's daily rows from the full
     * sessions TABLE (not just this window's buckets).
     */
    private suspend fun persistBuckets(buckets: List<UsageBucket>) {
        if (buckets.isEmpty()) return
        db.usageSessionDao().insertAll(UsageAggregator.toSessionEntities(buckets))
        val tz = java.util.TimeZone.getDefault()
        val byDay: Map<Int, List<UsageBucket>> =
            buckets.groupBy { EpochDay.fromEpochMs(it.startTimeMs, tz) }
        val now = System.currentTimeMillis()
        for (day in byDay.keys) {
            val daySessions = db.usageSessionDao().forDay(day)
            val dailyEntities = UsageAggregator.dailyEntitiesFromSessions(daySessions, day, now)
            db.dailyUsageDao().upsertAll(dailyEntities)
        }
    }

    /**
     * One sync for "today so far" that returns BOTH the app ranking and the
     * hourly histogram.
     *
     * v1.4.2-fix: both are now aggregated from the PERSISTED SESSIONS TABLE
     * for today, not from this sync's returned buckets. The ring buffer only
     * holds the recent event tail, so bucket-based totals dropped hours of
     * already-persisted usage. The table is the single source of truth.
     */
    suspend fun todayOverview(includeSystem: Boolean): Pair<AppRanking, List<HourlyUsage>> =
        withContext(Dispatchers.IO) {
            val tz = java.util.TimeZone.getDefault()
            val dayStart = DaySlice.startOfDay(System.currentTimeMillis(), tz)
            syncRange(dayStart, System.currentTimeMillis())
            val day = EpochDay.today(tz)
            val sessions = db.usageSessionDao().forDay(day)
            val labels = appLabels()
            val sys = appSystemFlags()
            val items = sessions.groupBy { it.packageName }.map { (pkg, list) ->
                AppUsageInfo(
                    packageName = pkg,
                    label = labels[pkg] ?: pkg,
                    totalDurationMs = list.sumOf { it.durationMs },
                    sessionCount = list.size,
                    openCount = list.size,
                    firstUsedMs = list.minOfOrNull { it.startTimeMs },
                    lastUsedMs = list.maxOfOrNull { it.endTimeMs },
                    isSystem = sys[pkg] ?: false,
                )
            }.filter {
                SystemPackageFilter.isUserFacing(it.packageName, it.isSystem, includeSystem)
            }.sortedByDescending { it.totalDurationMs }
            val ranking = AppRanking(items, items.sumOf { it.totalDurationMs }, dayStart, System.currentTimeMillis())
            val hourly = UsageAggregator.hourlyHistogram(
                sessions.map { UsageBucket(it.packageName, it.startTimeMs, it.endTimeMs) },
                day,
            )
            Pair(ranking, hourly)
        }

    /** Aggregate for Overview "Today's usage" card. */
    suspend fun todaysRanking(includeSystem: Boolean): AppRanking =
        todayOverview(includeSystem).first

    suspend fun rangeRanking(startMs: Long, endMs: Long, includeSystem: Boolean): AppRanking =
        withContext(Dispatchers.IO) {
            val tz = java.util.TimeZone.getDefault()
            val todayStart = DaySlice.startOfDay(System.currentTimeMillis(), tz)
            if (endMs >= todayStart) {
                // Range includes today — today needs a live event sync.
                syncRange(todayStart, endMs)
            }
            if (startMs < todayStart) {
                // History beyond today: one-time backfill per process (the periodic
                // UsageSyncWorker only keeps the trailing 24 h fresh).
                backfillIfNeeded(startMs)
            }
            // Rankings come from the persisted sessions (cheap, indexed).
            val fromDay = EpochDay.fromEpochMs(startMs, tz)
            val toDay = EpochDay.fromEpochMs(endMs, tz)
            val sessions = db.usageSessionDao().forDayRange(fromDay, toDay)
                .filter { it.startTimeMs in startMs..endMs }
            val labels = appLabels()
            val sys = appSystemFlags()
            val items = sessions.groupBy { it.packageName }.map { (pkg, list) ->
                AppUsageInfo(
                    packageName = pkg,
                    label = labels[pkg] ?: pkg,
                    totalDurationMs = list.sumOf { it.durationMs },
                    sessionCount = list.size,
                    openCount = list.size,
                    firstUsedMs = list.minOfOrNull { it.startTimeMs },
                    lastUsedMs = list.maxOfOrNull { it.endTimeMs },
                    isSystem = sys[pkg] ?: false,
                )
            }.filter {
                SystemPackageFilter.isUserFacing(it.packageName, it.isSystem, includeSystem)
            }.sortedByDescending { it.totalDurationMs }
            AppRanking(items, items.sumOf { it.totalDurationMs }, startMs, endMs)
        }

    /** v1.4.2-fix: hourly histogram from the persisted sessions table, not the sync window. */
    suspend fun hourlyForToday(): List<HourlyUsage> {
        val tz = java.util.TimeZone.getDefault()
        val day = EpochDay.today(tz)
        val dayStart = EpochDay.toEpochMs(day, tz)
        syncRange(dayStart, System.currentTimeMillis())
        val sessions = db.usageSessionDao().forDay(day)
        return UsageAggregator.hourlyHistogram(
            sessions.map { UsageBucket(it.packageName, it.startTimeMs, it.endTimeMs) },
            day,
        )
    }

    /** Per-day totals computed from persisted daily_usage rows (no event re-query). */
    suspend fun dailyTotalsForRange(epochDayFrom: Int, epochDayTo: Int): List<DailyUsage> =
        withContext(Dispatchers.IO) {
            db.dailyUsageDao().forDayRange(epochDayFrom, epochDayTo).map {
                DailyUsage(
                    epochDay = it.epochDay,
                    packageName = it.packageName,
                    totalDurationMs = it.totalDurationMs,
                    sessionCount = it.sessionCount,
                    openCount = it.openCount,
                )
            }
        }

    suspend fun dailyForRange(epochDayFrom: Int, epochDayTo: Int): List<DailyUsage> =
        withContext(Dispatchers.IO) {
            val sessions = db.usageSessionDao().forDayRange(epochDayFrom, epochDayTo)
            UsageAggregator.dailyFromSessions(sessions)
        }

    /**
     * Timeline for one day — NEWEST FIRST (the UI used to render only the first 40
     * chronological entries, hiding everything after early morning). System apps
     * are filtered so launcher/systemui noise doesn't flood the list.
     *
     * Default `limit=60` keeps Overview's preview lightweight. History uses
     * [timelineForDayAll] to render EVERY session for the selected day.
     */
    suspend fun timelineForDay(day: Int, includeSystem: Boolean = false, limit: Int = 60): List<TimelineEntry> =
        withContext(Dispatchers.IO) {
            val sessions = db.usageSessionDao().forDay(day)
            val labels = appLabels()
            val sys = appSystemFlags()
            sessions.asSequence()
                .filter { SystemPackageFilter.isUserFacing(it.packageName, sys[it.packageName] ?: false, includeSystem) }
                .sortedByDescending { it.startTimeMs }
                .take(limit)
                .map {
                    TimelineEntry(
                        packageName = it.packageName,
                        label = labels[it.packageName] ?: it.packageName,
                        startTimeMs = it.startTimeMs,
                        endTimeMs = it.endTimeMs,
                        durationMs = it.durationMs,
                    )
                }
                .toList()
        }

    /**
     * Full timeline for one day — no [limit], newest first.
     *
     * Used by the History screen to display EVERY app usage session for the
     * selected date, as requested by the v1.2.8 timeline upgrade. System apps
     * are still filtered out unless [includeSystem] is true (same policy as
     * [timelineForDay]).
     */
    suspend fun timelineForDayAll(day: Int, includeSystem: Boolean = false): List<TimelineEntry> =
        withContext(Dispatchers.IO) {
            val sessions = db.usageSessionDao().forDay(day)
            val labels = appLabels()
            val sys = appSystemFlags()
            sessions.asSequence()
                .filter { SystemPackageFilter.isUserFacing(it.packageName, sys[it.packageName] ?: false, includeSystem) }
                .sortedByDescending { it.startTimeMs }
                .map {
                    TimelineEntry(
                        packageName = it.packageName,
                        label = labels[it.packageName] ?: it.packageName,
                        startTimeMs = it.startTimeMs,
                        endTimeMs = it.endTimeMs,
                        durationMs = it.durationMs,
                    )
                }
                .toList()
        }

    suspend fun timelineForRange(startMs: Long, endMs: Long): List<TimelineEntry> =
        withContext(Dispatchers.IO) {
            val sessions = db.usageSessionDao().range(startMs, endMs)
            val labels = appLabels()
            UsageAggregator.timelineFromSessions(sessions, labels)
        }

    suspend fun perAppHistory(packageName: String, fromDay: Int, toDay: Int): List<DailyUsage> =
        withContext(Dispatchers.IO) {
            db.usageSessionDao().forDayRange(fromDay, toDay)
                .filter { it.packageName == packageName }
                .let { UsageAggregator.dailyFromSessions(it) }
        }

    suspend fun clearAll() = withContext(Dispatchers.IO) {
        db.usageSessionDao().clear()
        db.dailyUsageDao().clear()
        db.appInfoDao().clear()
        syncState.clear()          // v1.4.2: wipe the sync state too, so the next sync re-detects from scratch
        lastIncrementalAtMs = 0L
    }

    suspend fun clearCache() = withContext(Dispatchers.IO) {
        db.usageSessionDao().clear()
        db.dailyUsageDao().clear()
        syncState.clear()          // v1.4.2: wipe the sync state too, so the next sync re-detects from scratch
        lastIncrementalAtMs = 0L
    }

    /**
     * One-time per-process backfill of historical usage events, so 7/30-day
     * views work on a fresh install. Guarded by a mutex + flag: repeated
     * range requests never re-query the same history twice.
     *
     * v1.4.2: calls [backfillHistory] (explicit history path) — the old call
     * to syncRange(…, now) would have been dispatched as a fresh sync and
     * silently skipped the historical range.
     */
    private suspend fun backfillIfNeeded(rangeStartMs: Long) {
        backfillMutex.withLock {
            if (hasBackfilled) return
            hasBackfilled = true
            backfillHistory(rangeStartMs)
        }
    }

    fun hasUsageAccess(): Boolean = usageStats.hasUsageAccess()

    companion object {
        private const val INSTALLED_SCAN_THROTTLE_MS = 5L * 60L * 1000L
        /** Ranges ending within this window of "now" are treated as fresh syncs. */
        private const val FRESH_WINDOW_MS = 60_000L
        /** Overlap between consecutive incremental syncs (timestamp jitter). */
        private const val SYNC_OVERLAP_MS = 2_000L
        private val backfillMutex = Mutex()
        @Volatile private var hasBackfilled = false
    }
}
