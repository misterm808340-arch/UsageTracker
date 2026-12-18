package com.usagetracker.app.ui.blocker

import android.app.Application
import android.content.Intent
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.usagetracker.app.data.local.entity.AppInfoEntity
import com.usagetracker.app.data.local.entity.BlockedAppEntity
import com.usagetracker.app.data.local.entity.LaunchLimitEntity
import com.usagetracker.app.data.repository.BlockerRepositoryImpl
import com.usagetracker.app.data.repository.SettingsRepositoryImpl
import com.usagetracker.app.data.repository.UsageRepositoryImpl
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.concurrent.TimeUnit

data class BlockerUiState(
    val loading: Boolean = false,
    val hasOverlay: Boolean = false,
    val hasUsageAccess: Boolean = false,
    val hasDndAccess: Boolean = false,
    val hasPostNotifications: Boolean = false,
    val blockNotifications: Boolean = false,
    // v1.4.0 STRICT MODE
    val strictModeEnabled: Boolean = false,      // preference for the NEXT session
    val strictSessionActive: Boolean = false,    // live session from blocked_apps (focusMode=true)
    val strictSessionStartMs: Long? = null,
    val strictSessionEndMs: Long? = null,
    val blocked: List<BlockedAppEntity> = emptyList(),
    val limits: List<LaunchLimitEntity> = emptyList(),
)

class BlockerViewModel(
    app: Application,
    private val blockerRepo: BlockerRepositoryImpl,
    private val settingsRepo: SettingsRepositoryImpl,
    private val usageRepo: UsageRepositoryImpl,
) : AndroidViewModel(app) {

    private val _state = MutableStateFlow(BlockerUiState())
    val state: StateFlow<BlockerUiState> = _state.asStateFlow()

    // v1.3.0-fix: a manual trigger flow that lets us recompute the permission
    // flags when the user returns from a system Settings screen (the original
    // combine only re-emits when blocked/limits/blockNotifications change, so
    // granting a permission in Settings did NOT refresh the cards). The trigger
    // is bumped from the screen's lifecycle-on-resume hook.
    private val permissionRefreshTick = MutableStateFlow(0L)

    init {
        viewModelScope.launch {
            combine(
                blockerRepo.observeBlocked(),
                blockerRepo.observeLimits(),
                settingsRepo.blockNotifications,
                settingsRepo.strictMode,
                permissionRefreshTick,
            ) { blocked, limits, blockNotif, strictPref, _ ->
                // v1.4.0: derive the live Strict Mode session from the
                // persisted blocked_apps rows (focusMode = true and expiry in
                // the future). This state survives process death, navigation
                // and reboot because it is recomputed from the DB on every
                // emission — never cached in memory as a Boolean.
                val now = System.currentTimeMillis()
                val strictRows = blocked.filter { it.focusMode && it.expiresAtMs > now }
                BlockerUiState(
                    loading = false,
                    hasOverlay = settingsRepo.hasOverlayPermission(),
                    hasUsageAccess = settingsRepo.hasUsageAccess(),
                    hasDndAccess = settingsRepo.hasDndAccess(),
                    hasPostNotifications = settingsRepo.hasPostNotifications(),
                    blockNotifications = blockNotif,
                    strictModeEnabled = strictPref,
                    strictSessionActive = strictRows.isNotEmpty(),
                    strictSessionStartMs = strictRows.minOfOrNull { it.startedAtMs },
                    strictSessionEndMs = strictRows.maxOfOrNull { it.expiresAtMs },
                    blocked = blocked,
                    limits = limits,
                )
            }.collect { _state.value = it }
        }

        // v1.4.0: periodic cleanup of expired rows so the session state can
        // never be stuck by a missed countdown callback (covers the
        // "timer expires while the app is closed" edge case even when the
        // foreground service is not running).
        viewModelScope.launch {
            kotlinx.coroutines.delay(5_000L)
            while (isActive) {
                blockerRepo.expireDue()
                kotlinx.coroutines.delay(60_000L)
            }
        }
    }

    /**
     * v1.3.0-fix: re-check all four permission flags. Called by BlockerScreen's
     * ON_RESUME observer so the permission cards update immediately when the
     * user returns from system Settings.
     */
    fun refreshPermissions() {
        permissionRefreshTick.value = permissionRefreshTick.value + 1L
    }

    fun blockApp(pkg: String, label: String, minutes: Int) {
        viewModelScope.launch {
            // v1.4.0 STRICT MODE: the focusMode flag doubles as the strict
            // marker. When the Strict Mode preference is on, the new block is
            // created as a strict block (unblock refused until expiry). The
            // repository also rejects conflicting sessions while a strict
            // session is already running.
            val strict = try {
                settingsRepo.strictMode.first()
            } catch (t: Throwable) { false }
            blockerRepo.blockApp(pkg, label, TimeUnit.MINUTES.toMillis(minutes.toLong()), focusMode = strict)
            startBlockerService()
        }
    }
    fun unblock(pkg: String) {
        viewModelScope.launch {
            // v1.4.0: goes through the repository's strict enforcement — active
            // Strict Mode blocks are refused (force defaults to false here).
            blockerRepo.unblock(pkg)
        }
    }
    fun setBlockNotifications(v: Boolean) {
        viewModelScope.launch { settingsRepo.setBlockNotifications(v) }
    }

    /**
     * v1.4.0 STRICT MODE toggle.
     *  - Enabling stores the preference (a confirmation dialog is shown by the
     *    UI before this is called).
     *  - Disabling is REFUSED while an active Strict Mode session is running —
     *    the user cannot turn it off mid-session to weaken the lock.
     */
    fun setStrictMode(v: Boolean) {
        viewModelScope.launch {
            if (!v && state.value.strictSessionActive) return@launch
            settingsRepo.setStrictMode(v)
        }
    }
    fun setLimit(pkg: String, label: String, limit: Int, enabled: Boolean) {
        viewModelScope.launch { blockerRepo.setLimit(pkg, label, limit, enabled) }
    }
    fun removeLimit(pkg: String) {
        viewModelScope.launch { blockerRepo.removeLimit(pkg) }
    }

    /**
     * v1.4.1-fix: the picker now FORCE-refreshes the installed-app table
     * (bypassing the 5-minute throttle) and the table always contains ALL
     * apps (system + user) — see UsageRepositoryImpl.refreshInstalledApps.
     * Previously the throttle could return a stale table that had been wiped
     * of system apps by an earlier Overview/Apps refresh, so the picker showed
     * only a subset of installed apps.
     */
    suspend fun listInstalledForPicker(): List<AppInfoEntity> {
        usageRepo.refreshInstalledApps(force = true)
        // Direct DAO one-shot:
        return com.usagetracker.app.data.local.UsageDatabase.get(getApplication()).appInfoDao().getAll()
    }

    private fun startBlockerService() {
        val ctx = getApplication<Application>()
        val svc = Intent(ctx, com.usagetracker.app.service.BlockerService::class.java)
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
            ctx.startForegroundService(svc)
        } else {
            ctx.startService(svc)
        }
    }
}
