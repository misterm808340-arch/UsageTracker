package com.usagetracker.app.domain.model

/**
 * A single normalized foreground/background transition parsed from
 * [android.app.usage.UsageEvents]. The original app likely had an equivalent
 * struct used by SessionDetector.
 *
 * INFERRED — NOT VERIFIED.
 */
data class UsageEventRecord(
    val packageName: String,
    val timestampMs: Long,
    val eventType: Type,
) {
    enum class Type {
        ACTIVITY_RESUMED,   // MOVE_TO_FOREGROUND
        ACTIVITY_PAUSED,    // MOVE_TO_BACKGROUND
        ACTIVITY_STOPPED,   // activity stopped (API 31+) — fires on screen-off on many devices
        SCREEN_INTERACTIVE,
        SCREEN_NON_INTERACTIVE,
        KEYGUARD_SHOWN,
        KEYGUARD_HIDDEN,
        USER_INTERACTION,
        OTHER;

        companion object {
            /**
             * v1.4.1-fix: the old mapping had SCREEN_* wired to codes 8/9, which are
             * actually SHORTCUT_INVOCATION / CHOOSER_ACTION. Verified against AOSP
             * UsageEvents.java (stable since API 30):
             *   ACTIVITY_RESUMED=1, ACTIVITY_PAUSED=2, END_OF_DAY=3,
             *   CONTINUE_PREVIOUS_DAY=4, USER_INTERACTION=7, NOTIFICATION_SEEN=10,
             *   SCREEN_INTERACTIVE=15, SCREEN_NON_INTERACTIVE=16,
             *   KEYGUARD_SHOWN=17, KEYGUARD_HIDDEN=18,
             *   ACTIVITY_STOPPED=23 (API 31+).
             */
            fun fromUsageEventsEventType(code: Int): Type = when (code) {
                1 -> ACTIVITY_RESUMED
                2 -> ACTIVITY_PAUSED
                7 -> USER_INTERACTION
                15 -> SCREEN_INTERACTIVE
                16 -> SCREEN_NON_INTERACTIVE
                17 -> KEYGUARD_SHOWN
                18 -> KEYGUARD_HIDDEN
                23 -> ACTIVITY_STOPPED
                else -> OTHER
            }
        }
    }
}
