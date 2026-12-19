#!/usr/bin/env python3
"""Create the v1.4.0 GitHub release and upload AAB + APK assets.

Reads the token from $GH_TOKEN (never printed). Idempotent: if a release
for tag v1.4.0 already exists, reuses it.
"""
import json
import os
import sys
import urllib.request
import urllib.error

OWNER = "misterm808340-arch"
REPO = "UsageTracker"
TAG = "v1.4.0"
NAME = "v1.4.0 — Strict Mode"
ASSETS = [
    ("/home/z/my-project/download/v1.4.0/UsageTracker-v1.4.0.aab", "UsageTracker-v1.4.0.aab",
     "application/octet-stream"),
    ("/home/z/my-project/download/v1.4.0/UsageTracker-v1.4.0.apk", "UsageTracker-v1.4.0.apk",
     "application/vnd.android.package-archive"),
]

BODY = """## Highlights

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
"""

def api(method, url, body=None, content_type="application/json"):
    headers = {
        "Authorization": f"token {os.environ['GH_TOKEN']}",
        "X-GitHub-Api-Version": "2022-11-28",
        "Accept": "application/vnd.github+json",
        "User-Agent": "usage-tracker-release-script",
    }
    data = None
    if body is not None:
        if isinstance(body, (dict, list)):
            data = json.dumps(body).encode("utf-8")
        else:
            data = body
            headers["Content-Type"] = content_type
    req = urllib.request.Request(url, data=data, method=method, headers=headers)
    try:
        with urllib.request.urlopen(req) as r:
            text = r.read().decode("utf-8")
            return r.status, text
    except urllib.error.HTTPError as e:
        return e.code, e.read().decode("utf-8")

def upload_asset(upload_url, file_path, name, content_type):
    with open(file_path, "rb") as f:
        data = f.read()
    url = upload_url.replace("{?name,label}", f"?name={name}")
    headers = {
        "Authorization": f"token {os.environ['GH_TOKEN']}",
        "X-GitHub-Api-Version": "2022-11-28",
        "Accept": "application/vnd.github+json",
        "User-Agent": "usage-tracker-release-script",
        "Content-Type": content_type,
        "Content-Length": str(len(data)),
    }
    req = urllib.request.Request(url, data=data, method="POST", headers=headers)
    try:
        with urllib.request.urlopen(req) as r:
            return r.status, r.read().decode("utf-8")
    except urllib.error.HTTPError as e:
        return e.code, e.read().decode("utf-8")

def main():
    # 1. Check if release exists; create if not
    status, text = api("GET",
        f"https://api.github.com/repos/{OWNER}/{REPO}/releases/tags/{TAG}")
    if status == 200:
        release = json.loads(text)
        print(f"Reusing existing release id={release['id']} html_url={release['html_url']}")
    elif status == 404:
        body = {
            "tag_name": TAG,
            "name": NAME,
            "body": BODY,
            "draft": False,
            "prerelease": False,
            "make_latest": "true",
        }
        status, text = api("POST",
            f"https://api.github.com/repos/{OWNER}/{REPO}/releases", body)
        if status != 201:
            print(f"Failed to create release: {status}\n{text}", file=sys.stderr)
            sys.exit(1)
        release = json.loads(text)
        print(f"Created release id={release['id']} html_url={release['html_url']}")
    else:
        print(f"Unexpected status {status}\n{text}", file=sys.stderr)
        sys.exit(1)

    upload_url = release["upload_url"]
    release_id = release["id"]

    # 2. Check existing assets, delete any with same name (for idempotent re-upload)
    status, text = api("GET",
        f"https://api.github.com/repos/{OWNER}/{REPO}/releases/{release_id}/assets")
    if status == 200:
        existing = json.loads(text)
        for a in existing:
            for _, name, _ in ASSETS:
                if a["name"] == name:
                    print(f"  deleting existing asset {a['name']} (id={a['id']})")
                    api("DELETE",
                        f"https://api.github.com/repos/{OWNER}/{REPO}/releases/assets/{a['id']}")

    # 3. Upload assets
    for path, name, ctype in ASSETS:
        print(f"  uploading {name} ({os.path.getsize(path)} bytes)...")
        status, text = upload_asset(upload_url, path, name, ctype)
        if status != 201:
            print(f"  FAILED: {status}\n{text}", file=sys.stderr)
            sys.exit(1)
        print(f"  ok: {json.loads(text)['browser_download_url']}")

    print(f"\nRelease: {release['html_url']}")

if __name__ == "__main__":
    main()
