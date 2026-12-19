# UsageTracker v1.4.1 — Bug-Fix Release

## 1. Usage time inflated (23 h shown vs 4 h actually used) — FIXED

Root cause: many OEM ROMs (Samsung One UI included) do **not** emit an
`ACTIVITY_PAUSED` event when the screen turns off. The last app's session
kept "running" through the whole screen-off/idle period until the next app
was resumed, so idle time was counted as usage.

Fix — sessions are now **screen-aware** and count screen-on time per app:

- `SCREEN_NON_INTERACTIVE` / `KEYGUARD_SHOWN` (event codes 16 / 17) close the
  current counted session immediately.
- `SCREEN_INTERACTIVE` / `KEYGUARD_HIDDEN` (codes 15 / 18) re-open
  the same app's session when the screen comes back on and no other app was
  resumed in between.
- `ACTIVITY_STOPPED` (code 23, API 31+) also closes the counted session.
- The event-type mapping was verified against AOSP `UsageEvents.java`; the
  old mapping had screen events wired to codes 8/9 (actually
  SHORTCUT_INVOCATION / CHOOSER_ACTION), so they never fired.

Daily bars are also rebuilt from the full persisted session table instead of
the last sync window, so history no longer shows partial-window artifacts.

The old 6-hour anti-stuck cap is kept as belt-and-braces.

## 2. Blocker app picker missing apps — FIXED

Root cause: the installed-app table was refreshed with whatever subset the
last caller requested. Overview/Apps screens refresh with "show system apps"
OFF, and the refresh **deleted every system app row** from the table. The
blocker picker then read the table within the 5-minute refresh throttle and
saw only user apps (or a stale subset).

Fix:

- The table now ALWAYS stores the complete installed-app list (system +
  user); screens that hide system apps filter at display time.
- The picker force-refreshes (bypasses the throttle), so newly installed
  apps appear immediately.
- Dead code removed from the installed-apps data source.

## 3. Other fixes

- Settings → "Delete all data" now actually clears active blocks (the old
  code iterated a hardcoded empty list — a no-op). Strict sessions are also
  cleared, since the user explicitly requested a full wipe.
- Daily aggregate consistency: touched days are rebuilt from all persisted
  sessions for that day, not just the buckets of the current sync window.

## Build

- `versionCode = 18`, `versionName = "1.4.1"`
- Signed with the upload keystore.

## Artifacts

- `UsageTracker-v1.4.1.aab` — Android App Bundle for Play Console upload
- `UsageTracker-v1.4.1.apk` — signed universal APK for direct sideload
