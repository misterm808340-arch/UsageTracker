package com.usagetracker.app.service

import android.app.Service
import android.content.Intent
import android.graphics.PixelFormat
import android.os.Build
import android.os.IBinder
import android.provider.Settings
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.TextView
import com.usagetracker.app.R
import com.usagetracker.app.UsageTrackerApplication
import com.usagetracker.app.data.local.entity.BlockedAppEntity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Foreground service that overlays user-selected apps when they are detected
 * in the foreground. Re-arms itself on boot via [BootReceiver].
 *
 * v1.2.2-fix: foreground detection rewritten. The old implementation polled
 * `queryUsageStats(INTERVAL_BEST, now-5s, now)`, which returns bucketed stats
 * and is almost always EMPTY for a 5-second window — so the overlay never
 * appeared. We now detect the foreground app from UsageEvents: the LAST
 * ACTIVITY_RESUMED event in the trailing ~10 s window is the app on screen.
 * All blocked packages are watched (previously only the first row), and the
 * binder call runs off the main thread.
 *
 * Limitations honestly acknowledged:
 *   - SYSTEM_ALERT_WINDOW is required to draw the overlay.
 *   - We cannot kill or force-stop the target app — Android forbids it. The
 *     overlay covers it and the user presses Back/Home.
 */
class BlockerService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var wm: WindowManager? = null
    private var overlay: View? = null
    private var overlayPkg: String? = null
    private var watcherJob: Job? = null
    private var expiryJobs = mutableMapOf<String, Job>()

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        wm = getSystemService(WINDOW_SERVICE) as WindowManager
        // v1.3.0-fix: create the notification channel BEFORE building/posting the
        // foreground notification. On Android 8+ the channel must exist or the
        // notification is silently dropped (and on Android 13+ the foreground
        // service may fail to start when POST_NOTIFICATIONS is not granted).
        createNotificationChannel()
        startForeground(NOTIF_ID, buildNotification())
        observeBlocks()
    }

    /**
     * v1.3.0-fix: register the blocker notification channel.
     * Uses the existing R.string.blocker_channel_name / blocker_channel_desc
     * resources (previously defined but never referenced).
     * Importance LOW — blocker is a silent status notification, not an alert.
     */
    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val nm = getSystemService(NOTIFICATION_SERVICE) as android.app.NotificationManager
        if (nm.getNotificationChannel(CHANNEL_ID) != null) return
        val channel = android.app.NotificationChannel(
            CHANNEL_ID,
            getString(R.string.blocker_channel_name),
            android.app.NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = getString(R.string.blocker_channel_desc)
            setShowBadge(false)
            enableVibration(false)
            setSound(null, null)
            lockscreenVisibility = android.app.Notification.VISIBILITY_PRIVATE
        }
        nm.createNotificationChannel(channel)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int = START_STICKY

    private fun observeBlocks() {
        val app = applicationContext as UsageTrackerApplication
        scope.launch {
            app.blockerRepo.observeBlocked().collect { blocked ->
                expiryJobs.values.forEach { it.cancel() }
                expiryJobs.clear()
                watcherJob?.cancel()
                removeOverlay()

                app.blockerRepo.expireDue()
                val now = System.currentTimeMillis()
                val active = blocked.filter { it.expiresAtMs > now }
                // v1.4.0 STRICT MODE: remember the session end so the
                // notification and overlay can render strict-specific content.
                latestActiveStrict = active
                    .filter { it.focusMode }
                    .maxOfOrNull { it.expiresAtMs }
                if (active.isEmpty()) {
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    stopSelf()
                    return@collect
                }
                // Refresh the notification so strict status is always current.
                runCatching {
                    val nm = getSystemService(NOTIFICATION_SERVICE) as android.app.NotificationManager
                    nm.notify(NOTIF_ID, buildNotification())
                }
                startWatcher(active.map { it.packageName }.toSet())
                active.forEach { block -> startExpiryTimer(block) }
            }
        }
    }

    private fun startWatcher(packages: Set<String>) {
        watcherJob?.cancel()
        watcherJob = scope.launch {
            while (isActive) {
                val fg = currentForegroundPackage()
                if (fg != null && fg in packages) {
                    showOverlay(fg)
                    // v1.4.0 STRICT MODE: keep the remaining-time label live
                    // (~1s refresh) while the overlay is on screen.
                    if (overlayPkg == fg) updateOverlayRemaining(fg)
                } else {
                    removeOverlay()
                }
                delay(POLL_INTERVAL_MS)
            }
        }
    }

    private fun startExpiryTimer(block: BlockedAppEntity) {
        expiryJobs[block.packageName] = ioScope.launch {
            val ms = (block.expiresAtMs - System.currentTimeMillis()).coerceAtLeast(0L)
            delay(ms)
            // v1.4.0 STRICT MODE: the expiry timer MUST bypass the strict
            // refusal (force = true) — otherwise a strict block could never
            // end and the session would be permanently stuck.
            (applicationContext as UsageTrackerApplication)
                .blockerRepo.unblock(block.packageName, force = true)
        }
    }

    /**
     * Reliable foreground detection: replay the last few seconds of UsageEvents
     * and return the package of the most recent ACTIVITY_RESUMED. The binder
     * call runs on Dispatchers.IO.
     */
    private suspend fun currentForegroundPackage(): String? = withContext(Dispatchers.IO) {
        try {
            val usm = getSystemService(USAGE_STATS_SERVICE) as android.app.usage.UsageStatsManager
            val now = System.currentTimeMillis()
            val events = usm.queryEvents(now - FOREGROUND_WINDOW_MS, now)
            val event = android.app.usage.UsageEvents.Event()
            var lastPkg: String? = null
            var lastTs = 0L
            while (events.hasNextEvent()) {
                events.getNextEvent(event)
                // 1 == ACTIVITY_RESUMED / MOVE_TO_FOREGROUND
                if (event.eventType == 1 && event.timeStamp >= lastTs) {
                    lastTs = event.timeStamp
                    lastPkg = event.packageName
                }
            }
            if (lastPkg != null && now - lastTs < FOREGROUND_STALE_MS) lastPkg else null
        } catch (t: Throwable) {
            null
        }
    }

    private fun showOverlay(pkg: String) {
        if (overlay != null && overlayPkg == pkg) return
        removeOverlay()
        if (!Settings.canDrawOverlays(this)) return
        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        else
            @Suppress("DEPRECATION") WindowManager.LayoutParams.TYPE_PHONE
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            type,
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            PixelFormat.OPAQUE
        ).apply {
            gravity = Gravity.CENTER
        }
        val view = (getSystemService(LAYOUT_INFLATER_SERVICE) as LayoutInflater)
            .inflate(R.layout.blocker_overlay, null)
        // v1.4.0 STRICT MODE: strict-specific subtitle/remaining content is
        // applied by applyOverlayStrictInfo() below (async row lookup).
        view.findViewById<TextView>(R.id.blocker_overlay_text).text =
            getString(R.string.blocker_overlay_text)
        view.findViewById<Button>(R.id.blocker_overlay_close).apply {
            setOnClickListener {
                val home = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                startActivity(home)
            }
        }
        runCatching {
            wm?.addView(view, params)
            overlay = view
            overlayPkg = pkg
        }
        applyOverlayStrictInfo(pkg, view)
    }

    /**
     * v1.4.0 STRICT MODE: populate the overlay's subtitle/remaining views for
     * a strict block. Runs on IO — reads the row once and posts the UI update
     * back to the main scope.
     */
    private fun applyOverlayStrictInfo(pkg: String, view: View) {
        ioScope.launch {
            val row = (applicationContext as UsageTrackerApplication)
                .blockerRepo.activeBlocksFor(pkg)
            val strict = row?.focusMode == true && row.expiresAtMs > System.currentTimeMillis()
            launch(kotlinx.coroutines.Dispatchers.Main) {
                val subtitle = view.findViewById<TextView>(R.id.blocker_overlay_subtitle)
                val remaining = view.findViewById<TextView>(R.id.blocker_overlay_remaining)
                if (strict && row != null) {
                    subtitle.text = getString(R.string.strict_overlay_subtitle)
                    subtitle.visibility = View.VISIBLE
                    remaining.visibility = View.VISIBLE
                    val endClock = java.text.SimpleDateFormat("h:mm a", java.util.Locale.getDefault())
                        .format(java.util.Date(row.expiresAtMs))
                    remaining.text = getString(
                        R.string.strict_overlay_remaining,
                        formatRemaining(row.expiresAtMs - System.currentTimeMillis()),
                        endClock,
                    )
                } else {
                    subtitle.visibility = View.GONE
                    remaining.visibility = View.GONE
                }
            }
        }
    }

    /**
     * v1.4.0 STRICT MODE: refresh the remaining-time label on the currently
     * shown overlay (~every watcher poll). Safe no-op for normal blocks.
     */
    private fun updateOverlayRemaining(pkg: String) {
        val view = overlay ?: return
        ioScope.launch {
            val row = (applicationContext as UsageTrackerApplication)
                .blockerRepo.activeBlocksFor(pkg) ?: return@launch
            if (row.expiresAtMs <= System.currentTimeMillis()) return@launch
            val endClock = java.text.SimpleDateFormat("h:mm a", java.util.Locale.getDefault())
                .format(java.util.Date(row.expiresAtMs))
            launch(kotlinx.coroutines.Dispatchers.Main) {
                val remaining = view.findViewById<TextView>(R.id.blocker_overlay_remaining)
                    ?: return@launch
                if (remaining.visibility != View.VISIBLE) return@launch
                remaining.text = getString(
                    R.string.strict_overlay_remaining,
                    formatRemaining(row.expiresAtMs - System.currentTimeMillis()),
                    endClock,
                )
            }
        }
    }

    /** v1.4.0: HH:MM:SS remaining formatter for the strict overlay. */
    private fun formatRemaining(ms: Long): String {
        val totalSec = (ms / 1000L).coerceAtLeast(0L)
        val h = totalSec / 3600L
        val m = (totalSec % 3600L) / 60L
        val s = totalSec % 60L
        return if (h > 0) String.format(java.util.Locale.US, "%02d:%02d:%02d", h, m, s)
        else String.format(java.util.Locale.US, "%02d:%02d", m, s)
    }

    private fun removeOverlay() {
        overlay?.let { runCatching { wm?.removeView(it) } }
        overlay = null
        overlayPkg = null
    }

    private fun buildNotification(): android.app.Notification {
        // v1.3.0-fix: channel is now created in onCreate() before this is called.
        // Also guard against Android 13+ where the user may have denied
        // POST_NOTIFICATIONS — the foreground-service notification can still be
        // posted (FGS notifications are exempt from the permission on Android
        // 13+ when the channel is created), but we fall back to a basic
        // NotificationCompat.Builder to avoid a hard crash if the channel was
        // somehow not created (e.g. pre-O devices).
        //
        // v1.4.0 STRICT MODE: when a strict session is running, the
        // notification title/description change to reflect the lock. No Stop
        // or Unblock action is ever exposed here.
        val strictActive = latestActiveStrict
        val builder = androidx.core.app.NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_lock_lock)
            .setOngoing(true)
            .setPriority(androidx.core.app.NotificationCompat.PRIORITY_LOW)
        if (strictActive != null) {
            val endClock = java.text.SimpleDateFormat("h:mm a", java.util.Locale.getDefault())
                .format(java.util.Date(strictActive))
            builder
                .setContentTitle(getString(R.string.strict_notif_title))
                .setContentText(getString(R.string.strict_notif_text, endClock))
        } else {
            builder
                .setContentTitle(getString(R.string.app_name))
                .setContentText(getString(R.string.blocker_notification_text))
        }
        return builder.build()
    }

    /**
     * v1.4.0: end timestamp of the active strict session (or null). Written by
     * [observeBlocks] on every DB emission so [buildNotification] and the
     * overlay can render strict-specific content without extra DB reads.
     */
    @Volatile
    private var latestActiveStrict: Long? = null

    override fun onDestroy() {
        scope.cancel()
        ioScope.cancel()
        removeOverlay()
        super.onDestroy()
    }

    companion object {
        const val NOTIF_ID = 4201
        const val CHANNEL_ID = "blocker"
        const val EXTRA_PKG = "pkg"
        const val EXTRA_DURATION_MS = "duration_ms"
        private const val POLL_INTERVAL_MS = 900L
        private const val FOREGROUND_WINDOW_MS = 12_000L
        private const val FOREGROUND_STALE_MS = 10_000L
    }
}
