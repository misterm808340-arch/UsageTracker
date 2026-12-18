package com.usagetracker.app.data.datasource

import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.os.Build
import com.usagetracker.app.data.local.entity.AppInfoEntity

/**
 * Wraps [PackageManager] for enumerating installed apps.
 *
 * v1.4.1-fix: ALWAYS returns the complete installed app list (system + user).
 * The old includeSystem flag filtered system apps out at the data-source
 * level, and the result was persisted via deleteMissing — so a single
 * refresh with includeSystem=false wiped every system app from the app_info
 * table and the blocker picker showed only user apps. Display-time filtering
 * (Settings → "Show system apps") is handled by the UI / SystemPackageFilter
 * via the isSystem flag on each row.
 *
 * Package visibility on Android 11+ is governed by the <queries> declaration
 * in the manifest (MAIN/LAUNCHER), so every user-visible launcher app is
 * included.
 *
 * INFERRED — NOT VERIFIED.
 */
class InstalledAppsDataSource(private val context: Context) {

    private val pm: PackageManager get() = context.packageManager

    data class InstalledApp(
        val packageName: String,
        val label: String,
        val isSystem: Boolean,
        val versionName: String?,
        val versionCode: Long,
        val firstInstallTimeMs: Long,
        val lastUpdateTimeMs: Long,
    )

    fun listInstalled(): List<InstalledApp> {
        val flags = PackageManager.GET_META_DATA
        val infos = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.getInstalledApplications(PackageManager.ApplicationInfoFlags.of(flags.toLong()))
        } else {
            @Suppress("DEPRECATION") pm.getInstalledApplications(flags)
        }
        return infos.mapNotNull { ai ->
            val isSystem = (ai.flags and ApplicationInfo.FLAG_SYSTEM) != 0
            if (ai.packageName == context.packageName) return@mapNotNull null
            val label = try { pm.getApplicationLabel(ai).toString() } catch (t: Throwable) { ai.packageName }
            val pInfo = try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    pm.getPackageInfo(ai.packageName, PackageManager.PackageInfoFlags.of(0L))
                } else {
                    @Suppress("DEPRECATION") pm.getPackageInfo(ai.packageName, 0)
                }
            } catch (t: Throwable) { null }
            InstalledApp(
                packageName = ai.packageName,
                label = label,
                isSystem = isSystem,
                versionName = pInfo?.versionName,
                versionCode = pInfo?.let {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) it.longVersionCode
                    else @Suppress("DEPRECATION") it.versionCode.toLong()
                } ?: 0L,
                firstInstallTimeMs = pInfo?.firstInstallTime ?: 0L,
                lastUpdateTimeMs = pInfo?.lastUpdateTime ?: 0L,
            )
        }.distinctBy { it.packageName }
    }

    fun toEntity(app: InstalledApp, now: Long): AppInfoEntity = AppInfoEntity(
        packageName = app.packageName,
        label = app.label,
        isSystem = app.isSystem,
        versionName = app.versionName,
        versionCode = app.versionCode,
        firstInstallTimeMs = app.firstInstallTimeMs,
        lastUpdateTimeMs = app.lastUpdateTimeMs,
        lastSeenMs = now,
    )
}
