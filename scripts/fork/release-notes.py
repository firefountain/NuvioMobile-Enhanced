#!/usr/bin/env python3
"""Fork (firefountain): release notes and a SideStore/AltStore source for a fork release.

The source is published as a release asset, so this stable URL always points at the newest one:
  https://github.com/<repo>/releases/latest/download/source.json
"""

import argparse
import json
import subprocess
from datetime import datetime, timezone

UPSTREAM = "luqmanfadlli/NuvioMobile-Enhanced"


def git(*args):
    try:
        return subprocess.run(["git", *args], check=True, capture_output=True, text=True).stdout.strip()
    except subprocess.CalledProcessError:
        return ""


def fork_commits(tag):
    previous = git("describe", "--tags", "--abbrev=0", "--match", "v*-fork.*", f"{tag}^")
    rng = f"{previous}..{tag}" if previous else tag
    # Only the fork's own commits: upstream merges and upstream history are summarised separately.
    log = git("log", "--no-merges", "--format=- %s (%h)", rng, "--not", "refs/remotes/upstream/enhanced") \
        or git("log", "--no-merges", "--format=- %s (%h)", "-n", "30", rng)
    return previous, log


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--build-info", required=True)
    parser.add_argument("--repository", required=True)
    parser.add_argument("--notes-out", required=True)
    parser.add_argument("--source-out", required=True)
    args = parser.parse_args()

    info = json.load(open(args.build_info))
    tag = info["tag"]
    repo = args.repository
    ipa_url = f"https://github.com/{repo}/releases/download/{tag}/{info['ipa']}"
    previous, commits = fork_commits(tag)

    notes = f"""**Nuvio Enhanced {info['displayVersion']}** — private fork of [{UPSTREAM}](https://github.com/{UPSTREAM}) (GPL-3.0), focused on reliable iOS downloads.

| | |
|---|---|
| Upstream version | {info['upstreamVersion']} (build {info['upstreamBuild']}) |
| Fork revision | {info['forkRevision']} |
| iOS version / build | {info['bundleShortVersion']} / {info['bundleVersion']} |
| Bundle identifier | `{info['bundleIdentifier']}` (stable — never changes) |
| IPA | `{info['ipa']}` (unsigned; your sideloading tool signs it) |
| SHA-256 | `{info['sha256']}` |
| Source | [{info['commit'][:12]}](https://github.com/{repo}/tree/{info['commit']}) |

### Download fixes in this fork
- Downloads running when iOS terminates the app are reattached on the next launch instead of being restarted, and no duplicate transfer is started.
- Files that finish downloading while the app is not running are kept and shown as completed (upstream deleted them).
- Pause/resume keeps progress: resume data is stored durably and only discarded after the resumed transfer is receiving data.
- Network failures retry automatically with exponential backoff and jitter (bounded); expired links and other permanent errors fail with a clear message.
- Partial files are only continued after the server proves it is the same file (HTTP 206 + Content-Range + ETag/Last-Modified via If-Range); otherwise they are discarded and the reason is shown.
- Disk space is checked before large downloads; finished files are moved into place atomically.
- Progress updates are throttled (max 2/s per download) to stop UI and Live Activity churn at high speeds.
- The downloads list shows speed, size, percentage, time left, retry status, "waiting for Wi-Fi", and whether a server can resume.

### Fork commits{f' since {previous}' if previous else ''}
{commits or '- (none)'}

### Install (first time)
1. Delete any other build of Nuvio Enhanced that uses a different bundle identifier only if you no longer need it — this fork installs as a separate app (`{info['bundleIdentifier']}`).
2. Download `{info['ipa']}` and check it: `shasum -a 256 {info['ipa']}` must print `{info['sha256']}`.
3. Sideload it with Sideloadly (or SideStore/AltStore). Keep the bundle ID as `{info['bundleIdentifier']}`.

### Update (keeps downloads and settings)
Install the new IPA **over** the existing app with the **same Apple ID** and the **same bundle ID** in your sideloading tool. Do not delete the app first. See [FORK.md](https://github.com/{repo}/blob/main/FORK.md#updating-without-losing-data) for the exact conditions.

SideStore/AltStore users can add this source to get updates on the phone: `https://github.com/{repo}/releases/latest/download/source.json`

### Known limitations
- iOS does not continue downloads after you **force-quit** the app (swipe it away). Progress is kept and the download resumes when you open the app again, if the server supports resuming.
- Downloads started while the app is in the background are scheduled by iOS at its discretion (it may wait for Wi-Fi/charging).
- Servers without Range/ETag support cannot resume; those downloads restart from the beginning and say so.
- Trakt/SIMKL/MDBList sign-in needs API keys supplied through the `NUVIO_LOCAL_PROPERTIES_BASE64` secret; without it those integrations are unavailable in this build.
- Physical-device behaviour must be verified with the checklist in `fork-docs/DEVICE-TEST-CHECKLIST.md`.
"""
    with open(args.notes_out, "w") as handle:
        handle.write(notes)

    source = {
        "name": "Nuvio Enhanced (firefountain fork)",
        "identifier": f"{info['bundleIdentifier']}.source",
        "subtitle": "Private family build with reliable iOS downloads",
        "website": f"https://github.com/{repo}",
        "apps": [
            {
                "name": "Nuvio Enhanced",
                "bundleIdentifier": info["bundleIdentifier"],
                "developerName": f"firefountain (fork of {UPSTREAM})",
                "localizedDescription": "Nuvio Enhanced with reliable background downloads, pause/resume and update-safe data.",
                "iconURL": "https://nuvio.tv/assets/nuvio-app-logo.webp",
                "versions": [
                    {
                        "version": info["bundleShortVersion"],
                        "buildVersion": info["bundleVersion"],
                        "date": datetime.now(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ"),
                        "localizedDescription": f"{info['displayVersion']} — see the GitHub release notes.",
                        "downloadURL": ipa_url,
                        "size": info["sizeBytes"],
                        "sha256": info["sha256"],
                        "minOSVersion": "16.1",
                    }
                ],
                "appPermissions": {"entitlements": [], "privacy": {}},
            }
        ],
        "news": [],
    }
    with open(args.source_out, "w") as handle:
        json.dump(source, handle, indent=2)


if __name__ == "__main__":
    main()
