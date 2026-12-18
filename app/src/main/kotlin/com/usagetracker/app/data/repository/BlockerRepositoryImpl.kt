package com.usagetracker.app.data.repository

import android.content.Context
import com.usagetracker.app.data.local.UsageDatabase
import com.usagetracker.app.data.local.entity.BlockedAppEntity
import com.usagetracker.app.data.local.entity.LaunchLimitEntity
import com.usagetracker.app.domain.policy.NotificationPolicyController
import kotlinx.coroutines.flow.Flow

/**
 * Blocker state — actively blocked apps + daily launch limits.
 * INFERRED — NOT VERIFIED.
 */
class BlockerRepositoryImpl(
    private val context: Context,
    private val db: UsageDatabase,
) {

    private val npc = NotificationPolicyController(context)

    fun observeBlocked(): Flow<List<BlockedAppEntity>> = db.blockedAppDao().observeAll()
    fun observeLimits(): Flow<List<LaunchLimitEntity>> = db.launchLimitDao().observeAll()

    /**
     * Block an app. `focusMode` doubles as the STRICT MODE flag:
     *  - focusMode = false → normal block (user can unblock anytime)
     *  - focusMode = true  → STRICT block (unblock refused until expiry)
     *
     * v1.4.0: guards against conflicting sessions — while an active Strict
     * Mode session exists, new blocks are rejected so the UI can never create
     * a second, shorter session that would undermine the running one.
     */
    suspend fun blockApp(packageName: String, label: String, durationMs: Long, focusMode: Boolean) {
        val now = System.currentTimeMillis()
        if (hasActiveStrictSession()) return
        db.blockedAppDao().upsert(
            BlockedAppEntity(
                packageName = packageName,
                label = label,
                startedAtMs = now,
                expiresAtMs = now + durationMs,
                focusMode = focusMode,
            )
        )
    }

    /**
     * Unblock an app.
     *
     * v1.4.0 STRICT MODE enforcement at the data layer — this is the real
     * enforcement, not a UI-only guard. When [force] is false (all user-facing
     * unblock paths) and the row is an active Strict Mode block
     * (focusMode = true, not yet expired), the unblock is REFUSED silently.
     * The service's own expiry timer and expireDue() cleanup call this with
     * force = true so the session still ends exactly at expiry.
     */
    suspend fun unblock(packageName: String, force: Boolean = false) {
        val row = db.blockedAppDao().get(packageName)
        if (!force && row?.focusMode == true && row.expiresAtMs > System.currentTimeMillis()) {
            return
        }
        db.blockedAppDao().delete(packageName)
    }

    /**
     * v1.4.0: whether an active Strict Mode session exists (any blocked row
     * with focusMode = true whose expiry is still in the future).
     */
    suspend fun hasActiveStrictSession(): Boolean =
        activeStrictSessionEndMs() != null

    /**
     * v1.4.0: the end timestamp of the currently active Strict Mode session
     * (the furthest expiry among all strict rows), or null if none is active.
     * Persisted state — survives process death, navigation, and reboot.
     */
    suspend fun activeStrictSessionEndMs(): Long? {
        val now = System.currentTimeMillis()
        return db.blockedAppDao().getAll()
            .filter { it.focusMode && it.expiresAtMs > now }
            .maxOfOrNull { it.expiresAtMs }
    }

    /**
     * v1.4.0: the start timestamp of the currently active Strict Mode session
     * (the earliest start among all strict rows), or null if none is active.
     */
    suspend fun activeStrictSessionStartMs(): Long? {
        val now = System.currentTimeMillis()
        return db.blockedAppDao().getAll()
            .filter { it.focusMode && it.expiresAtMs > now }
            .minOfOrNull { it.startedAtMs }
    }

    suspend fun expireDue() = db.blockedAppDao().deleteExpired(System.currentTimeMillis())

    /**
     * v1.4.1: remove every active block (normal AND strict). Used by
     * Settings → "Delete all data", where the user explicitly asked for a
     * full wipe — the strict refusal must not stand in the way there.
     */
    suspend fun clearBlocks() {
        db.blockedAppDao().clear()
    }

    suspend fun setLimit(packageName: String, label: String, limit: Int, enabled: Boolean) {
        db.launchLimitDao().upsert(
            LaunchLimitEntity(
                packageName = packageName,
                label = label,
                limit = limit,
                enabled = enabled,
                updatedAtMs = System.currentTimeMillis(),
            )
        )
    }

    suspend fun removeLimit(packageName: String) = db.launchLimitDao().delete(packageName)

    suspend fun activeBlocksFor(pkg: String): BlockedAppEntity? = db.blockedAppDao().get(pkg)

    suspend fun enabledLimits(): List<LaunchLimitEntity> = db.launchLimitDao().getEnabled()

    // DND policy
    fun dndAccessGranted(): Boolean = npc.hasAccess()
    fun enableDnd(): Boolean = npc.enableDnd()
    fun restoreDnd(): Boolean = npc.restoreFilter()
}
