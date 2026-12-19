#!/usr/bin/env python3
"""Create the v1.4.1 GitHub release and upload AAB + APK assets.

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
TAG = "v1.4.1"
NAME = "v1.4.1 — Usage accuracy + picker fixes"
ASSETS = [
    ("/home/z/my-project/download/v1.4.1/UsageTracker-v1.4.1.aab", "UsageTracker-v1.4.1.aab",
     "application/octet-stream"),
    ("/home/z/my-project/download/v1.4.1/UsageTracker-v1.4.1.apk", "UsageTracker-v1.4.1.apk",
     "application/vnd.android.package-archive"),
]

BODY = """## 1. Usage time inflated (23 h shown vs 4 h actually used) — FIXED

**Root cause:** many OEM ROMs (Samsung One UI included) do **not** emit an `ACTIVITY_PAUSED` event when the screen turns off. The last app's session kept "running" through the whole screen-off/idle period until the next app was resumed — so idle time was counted as usage.

**Fix — sessions are now screen-aware and count screen-on time per app:**

- `SCREEN_NON_INTERACTIVE` (16) / `KEYGUARD_SHOWN` (17) close the current counted session immediately.
- `SCREEN_INTERACTIVE` (15) / `KEYGUARD_HIDDEN` (18) re-open the same app's session when the screen comes back on and no other app was resumed in between.
- `ACTIVITY_STOPPED` (23, API 31+) also closes the counted session.
- The event-type mapping was verified against AOSP `UsageEvents.java`; the old mapping had screen events wired to codes 8/9 (actually SHORTCUT_INVOCATION / CHOOSER_ACTION), so they never fired.
- Daily bars are rebuilt from the full persisted session table instead of the last sync window, so history no longer shows partial-window artifacts.
- The old 6-hour anti-stuck cap is kept as belt-and-braces.

## 2. Blocker app picker missing apps — FIXED

**Root cause:** the installed-app table was refreshed with whatever subset the last caller requested. Overview/Apps screens refresh with "show system apps" OFF, and that refresh **deleted every system app row** from the table. The blocker picker then read the table within the 5-minute refresh throttle and saw only user apps (or a stale subset).

**Fix:**

- The table now ALWAYS stores the complete installed-app list (system + user); screens that hide system apps filter at display time.
- The picker force-refreshes (bypasses the throttle), so newly installed apps appear immediately.
- Dead code removed from the installed-apps data source.

## 3. Other fixes

- Settings → "Delete all data" now actually clears active blocks (the old code iterated a hardcoded empty list — a no-op). Strict sessions are also cleared, since the user explicitly requested a full wipe.
- Daily aggregate consistency: touched days are rebuilt from all persisted sessions for that day, not just the buckets of the current sync window.

## Build

- `versionCode = 18`, `versionName = "1.4.1"`
- Signed with the upload keystore.

## Artifacts

- `UsageTracker-v1.4.1.aab` — Android App Bundle for Play Console upload
- `UsageTracker-v1.4.1.apk` — signed universal APK for direct sideload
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
