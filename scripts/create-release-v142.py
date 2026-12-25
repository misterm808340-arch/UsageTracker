#!/usr/bin/env python3
"""Create the v1.4.2 GitHub release and upload AAB + APK assets.

Reads the token from $GH_TOKEN (never printed). Idempotent: reuses an
existing release for the tag and replaces same-named assets.
"""
import json
import os
import sys
import urllib.request
import urllib.error

OWNER = "misterm808340-arch"
REPO = "UsageTracker"
TAG = "v1.4.2"
NAME = "v1.4.2 — accurate usage time + instant blocking"
ASSETS = [
    ("/home/z/my-project/download/v1.4.2/UsageTracker-v1.4.2.aab", "UsageTracker-v1.4.2.aab",
     "application/octet-stream"),
    ("/home/z/my-project/download/v1.4.2/UsageTracker-v1.4.2.apk", "UsageTracker-v1.4.2.apk",
     "application/vnd.android.package-archive"),
]

BODY = """## 1. Usage time under-reported (4 h used, 1 h shown) — FIXED

v1.4.1 over-corrected. Root cause: the sync engine was **stateless** — every sync re-derived the day from whatever events Android's UsageStatsManager ring buffer still held. That buffer is a bounded, system-wide event log that **evicts old events** (much faster since v1.4.1 added screen/keyguard events). So a sync in the afternoon saw only the recent tail, and an ongoing session whose opening event had been evicted was invisible to every later sync — morning usage vanished from the totals.

**Fix — the sync is now incremental and stateful:**

- Each sync processes only events NEWER than the last processed event, with a 1–2 s overlap for timestamp jitter.
- The still-open session (package + start) is persisted across syncs and process deaths and stitched back into the next sync, so a session started at 09:00 keeps accumulating at 09:15, 10:00, 13:00… even if its opening event has long been evicted.
- The open session's bucket is closed at each sync's end and REPLACEd on the next sync (same primary key) — long sessions grow correctly instead of freezing.
- The Overview "Today" ranking and hourly histogram are now aggregated from the **persisted sessions table** (the single source of truth), not from the last sync's event window.
- Background sync interval reduced **6 h → 15 min** (WorkManager minimum) so data is persisted before the ring buffer can evict it; the schedule is updated on app upgrade.
- "Clear all data" / "Clear cache" now also reset the sync state, so a manual refresh re-detects from scratch instead of continuing the deleted state.
- Adjacent same-app buckets separated by ≤ 2 s are merged, so sync overlaps can never double-count.

## 2. Blocked app stays open for ~2 minutes — FIXED

Root cause: the blocker required the app's last `ACTIVITY_RESUMED` event to be **less than 10 seconds old**. But a foreground app emits that event exactly once — when it opens. After 10 seconds of simply using the app there was no "fresh" event, detection returned null, and the overlay only appeared after the user happened to switch apps back and forth (or after the device's event stream caught up — up to ~2 minutes on some Samsung/MIUI ROMs).

**Fix — the blocker service now tracks the foreground app statefully:**

- It processes only the events newer than the last poll (1 s overlap): a RESUMED sets the current foreground app, a PAUSED/STOPPED of that same app clears it. No staleness window, no re-emit needed.
- The overlay now appears **within ~0.9 s** of a blocked app coming to the front — every time, regardless of how long the session lasts.
- On service restart it looks back 5 minutes to re-acquire an already-running app.
- Stray PAUSED events from other apps can no longer reset the detection.

## Build

- `versionCode = 19`, `versionName = "1.4.2"`
- Signed with the upload keystore.

## Artifacts

- `UsageTracker-v1.4.2.aab` — Android App Bundle for Play Console upload
- `UsageTracker-v1.4.2.apk` — signed universal APK for direct sideload
"""

def api(method, url, body=None):
    headers = {
        "Authorization": f"token {os.environ['GH_TOKEN']}",
        "X-GitHub-Api-Version": "2022-11-28",
        "Accept": "application/vnd.github+json",
        "User-Agent": "usage-tracker-release-script",
    }
    data = None
    if body is not None:
        data = json.dumps(body).encode("utf-8")
    req = urllib.request.Request(url, data=data, method=method, headers=headers)
    try:
        with urllib.request.urlopen(req) as r:
            return r.status, r.read().decode("utf-8")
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

    status, text = api("GET",
        f"https://api.github.com/repos/{OWNER}/{REPO}/releases/{release_id}/assets")
    if status == 200:
        for a in json.loads(text):
            if any(a["name"] == name for _, name, _ in ASSETS):
                print(f"  deleting existing asset {a['name']} (id={a['id']})")
                api("DELETE",
                    f"https://api.github.com/repos/{OWNER}/{REPO}/releases/assets/{a['id']}")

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
