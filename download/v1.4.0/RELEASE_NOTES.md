# UsageTracker v1.4.0 — Strict Mode

## Highlights

**Strict Mode** — a tamper-resistant focus session that prevents you from bypassing your own blocking timers.

When Strict Mode is on, every blocking session you start becomes a **strict session**:

- You **cannot unblock** individual apps from the Blocker screen until the timer ends.
- You **cannot turn Strict Mode off** while a session is running.
- You **cannot start a new, shorter session** that would undermine the running one.
- The blocker overlay shows a **live HH:MM:SS countdown** and the exact end clock ("Ends at 5:42 PM").
- The foreground notification switches to a **"Strict Mode Active"** title with the end time.
- Sessions **survive process death, navigation, app restarts, and device reboots** — state is persisted in the Room `blocked_apps` table (the new `focusMode` column).
- When the timer ends, the session is automatically dismissed and a "Focus session completed!" toast greets you.

## How it works

- **Data layer**: `BlockedAppEntity.focusMode` doubles as the strict flag. `BlockerRepositoryImpl.unblock(force = false)` silently refuses to unblock a strict row whose `expiresAtMs` is still in the future. Only the service's own expiry timer and the periodic `expireDue()` cleanup call `unblock(force = true)`.
- **Service**: `BlockerService` re-reads strict rows from the DB on every emission, computes the furthest strict expiry, and renders strict-specific overlay + notification content. The expiry timer always passes `force = true` so strict blocks can actually end.
- **Boot recovery**: `BootReceiver` listens for `BOOT_COMPLETED` / `LOCKED_BOOT_COMPLETED` / `MY_PACKAGE_REPLACED` and re-arms `BlockerService`, which re-reads the strict rows from the DB and resumes enforcement with the original `expiresAtMs`. No clock skew — the timer uses absolute timestamps, not elapsed time.
- **UI**: `BlockerScreen` derives `strictSessionActive` from the DB on every emission (never cached in memory as a Boolean, so it survives process death). A live 1-second tick refreshes countdowns. The "Choose apps" button and the Strict Mode toggle Switch are both disabled while a session runs. Two confirmation dialogs (enable + start) explain the lock before you commit.
- **Periodic cleanup**: A `viewModelScope` job runs `blockerRepo.expireDue()` every 60 seconds (after a 5-second initial delay) so the session state can never get stuck if a countdown callback is missed while the app is closed.

## Honest limitations (please read)

Strict Mode is **strong** but **not absolute**. We do not, and cannot on a non-rooted device, claim it is impossible to bypass:

- A determined user can still go to **Settings → Apps → UsageTracker** and Force Stop the app, or revoke `SYSTEM_ALERT_WINDOW` / `PACKAGE_USAGE_STATS` to disable the overlay. Strict Mode cannot prevent this — Android does not let any app block its own uninstallation or force-stop. What we *do* prevent is the "easy" bypass: tapping Unblock in our own UI, toggling Strict Mode off, or starting a new shorter session.
- Rebooting the device will, after the `BootReceiver` fires, re-arm the blocker — but there is a small window before the foreground service starts where the locked apps are briefly openable.
- The overlay cannot kill or force-stop the target app (Android forbids it). It covers the screen and you press Back/Home to leave.
- If the user changes the device clock backward, the absolute-expiry timer still honors the new (longer) effective remaining time. We do not implement monotonic-clock enforcement.

## Build

- `versionCode = 17`, `versionName = "1.4.0"`
- `compileSdk = 36`, `targetSdk = 36`, `minSdk = 26`
- Signed with the upload keystore (`UsageTracker-upload.jks`).

## Artifacts

- `UsageTracker-v1.4.0.aab` — Android App Bundle for Play Console upload
- `UsageTracker-v1.4.0.apk` — signed universal APK for direct sideload
