package com.usagetracker.app.data.datastore

import android.content.Context
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.first

private val Context.syncStateDataStore by preferencesDataStore(name = "usage_sync_state")

/**
 * v1.4.2 — persisted state of the incremental usage sync.
 *
 * The old sync was stateless: every pass re-derived usage from whatever
 * events the UsageStatsManager ring buffer still held. The buffer evicts old
 * events, so morning usage vanished and ongoing sessions never continued
 * across syncs ("4 hours used, 1 hour shown").
 *
 * This store carries the detector's open session across syncs and process
 * deaths, so every sync processes only NEW events and stitches the previous
 * open session back in. See [SessionDetector.detectWithState].
 */
class UsageSyncStateStore(private val context: Context) {

    data class SyncState(
        /** Earliest timestamp the incremental state covers (backfills stop here). */
        val stateBeginMs: Long,
        /** Newest event timestamp processed so far. */
        val lastEventTsMs: Long,
        /** Package still foreground at the end of the last sync (null = none). */
        val openPkg: String?,
        /** Start of the counted segment, or -1 when screen-closed / not counting. */
        val openStartMs: Long,
    )

    private object Keys {
        val STATE_BEGIN = longPreferencesKey("state_begin_ms")
        val LAST_EVENT = longPreferencesKey("last_event_ts_ms")
        val OPEN_PKG = stringPreferencesKey("open_pkg")
        val OPEN_START = longPreferencesKey("open_start_ms")
    }

    suspend fun load(): SyncState? {
        val prefs = context.syncStateDataStore.data.first()
        val begin = prefs[Keys.STATE_BEGIN] ?: return null
        val last = prefs[Keys.LAST_EVENT] ?: return null
        return SyncState(
            stateBeginMs = begin,
            lastEventTsMs = last,
            openPkg = prefs[Keys.OPEN_PKG]?.takeIf { it.isNotEmpty() },
            openStartMs = prefs[Keys.OPEN_START] ?: -1L,
        )
    }

    suspend fun save(state: SyncState) {
        context.syncStateDataStore.edit {
            it[Keys.STATE_BEGIN] = state.stateBeginMs
            it[Keys.LAST_EVENT] = state.lastEventTsMs
            it[Keys.OPEN_PKG] = state.openPkg ?: ""
            it[Keys.OPEN_START] = state.openStartMs
        }
    }

    suspend fun clear() {
        context.syncStateDataStore.edit { it.clear() }
    }
}
