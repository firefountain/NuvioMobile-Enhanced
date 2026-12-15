# Nuvio Enhanced — firefountain fork

A private family build of [luqmanfadlli/NuvioMobile-Enhanced](https://github.com/luqmanfadlli/NuvioMobile-Enhanced)
(itself a fork of [NuvioMedia/NuvioMobile](https://github.com/NuvioMedia/NuvioMobile)), focused on making
**iOS downloads reliable** and **updates safe for app data**. Everything else is upstream, unchanged.

> **Licence.** This is a modified version of a GPL-3.0 program and is distributed under the same licence
> ([LICENSE](LICENSE)). Modifications by firefountain, started 2026-11-30, are listed below, marked in the
> source with `Fork (firefountain)` comments, and visible in the git history on top of upstream's.

## What the fork changes

| Area | Files |
|---|---|
| iOS download engine: journal, launch reconciliation, adopt-don't-duplicate, durable resume data, validated Range/If-Range resume, retries with backoff, safe file finalisation, disk-space check, thread-safety, throttled progress | `composeApp/src/iosMain/.../downloads/IosBackgroundDownloads.ios.kt`, `IosTransferJournal.ios.kt`, `IosDownloadQuarantine.ios.kt`, `DownloadsPlatformDownloader.ios.kt`, `DownloadsLiveStatusPlatform.ios.kt` |
| Platform-neutral rules (state machine, retry policy, error classification, Range validation, start planner, throughput) | `composeApp/src/commonMain/.../downloads/DownloadTransferPolicy.kt` |
| Download list hooks (transfer info, reconcile finished downloads) | `DownloadsRepository.kt`, `DownloadsModels.kt` (optional `transfer` field) |
| Download UI: speed, size, %, ETA, retry status, waiting for Wi-Fi, resume support, restart reasons | `DownloadRows.kt`, `DownloadSpeeds.kt`, `values/strings_downloads_fork.xml` |
| Reconnect the background session at launch | `iosApp/iosApp/OrientationLockCoordinator.swift` (3 lines) |
| Stable bundle identifier | `iosApp/iosApp.xcodeproj/project.pbxproj` (4 lines) |
| Fork versioning + IPA build/verification | `scripts/fork/*`, `scripts/build-ios-ipa.sh` (2 optional env hooks) |
| Tests + controlled HTTP test server | `commonTest/.../DownloadTransferPolicyTest.kt`, `iosTest/.../downloads/*`, `scripts/download-test-server.py` |
| CI, releases, upstream sync | `.github/workflows/fork-ios.yml`, `.github/workflows/fork-upstream-sync.yml` |
| Documentation | this file, `fork-docs/` |

Root-cause analysis and design: [fork-docs/DOWNLOADS.md](fork-docs/DOWNLOADS.md).
Device test checklist: [fork-docs/DEVICE-TEST-CHECKLIST.md](fork-docs/DEVICE-TEST-CHECKLIST.md).

## Offline via OFFICE (smaller downloads)

OFFICE (the family's Windows PC with an RTX 3060, on ZeroTier `10.242.133.206`) runs **NuvioRelay**
(port 8792, from the `office-control` repository). It downloads a chosen source, shrinks it to 720p HEVC
on the GPU (an hour-long 1.2 GB episode became 243 MB in about 1.5 minutes) with text subtitles as
`.srt`, and hands it to the phone that should have it.

* **No setup on the phones.** With this app open on ZeroTier (or home Wi-Fi with the LAN rule), each profile
  registers itself with OFFICE, installs its private OFFICE plugin (synced to the profile's other
  devices), and shares its add-ons with OFFICE. The first Nuvio account that connects owns OFFICE.
* **From the iPhone:** long-press a source → *Download via OFFICE*, or *Queue on OFFICE* in the season
  picker → choose the device(s).
* **From Android TV, desktop or web:** the OFFICE plugin adds *📥 Offline on <device> (720p)* rows to the
  sources list; picking one plays a short confirmation clip and OFFICE does the rest. Needs the **full**
  NuvioTV build (the Play Store build has plugins disabled) and network access to OFFICE.
* Finished files arrive in that profile's Downloads the next time the app is open on ZeroTier/home
  (no push notifications without a paid Apple account). OFFICE deletes files 14 days after delivery.
* Contract between app and OFFICE: [fork-docs/OFFICE-RELAY-API.md](fork-docs/OFFICE-RELAY-API.md).

## App identity (do not change)

| | |
|---|---|
| Bundle identifier | `eu.firefountain.nuvioenhanced` |
| Widget extension | `eu.firefountain.nuvioenhanced.DownloadsWidgetExtension` |
| Background download session | `com.nuvio.app.downloads` (upstream value, namespaced per app by iOS) |
| App groups / keychain access groups / custom entitlements | none (keychain items use the default `TEAMID.bundleid` group) |
| Data locations | `Documents/nuvio_downloads` (videos, excluded from backup), `Library/Application Support/nuvio_download_*` (journal, resume data), `NSUserDefaults` (settings, download list, accounts), keychain |

The bundle identifier is defined once in `scripts/fork/fork.env` and in the Xcode project; the IPA build
fails if they disagree.

## Updating without losing data

iOS keeps an app's data (downloads, partial downloads, queue, settings, accounts, add-ons, library,
watch history) when a new build is installed **over** the existing app. That happens only when:

1. **The bundle identifier is identical** — `eu.firefountain.nuvioenhanced`. In Sideloadly, leave
   *Advanced options → Change bundle ID* off (or set it to exactly this value every time).
2. **It is signed by the same Apple ID (team).** iOS refuses to upgrade an app whose
   `application-identifier` (`TEAMID.bundleid`) changed; the only way forward would be deleting the app,
   which deletes its data. Use the same Apple ID for every update and every 7-day refresh on a given phone.
   Each phone can use its own Apple ID — just keep it the same for that phone.
3. **You do not delete the app first.** Install on top of it.
4. **The build number goes up.** Fork releases always increase `CFBundleVersion` (CI enforces it).

What survives what:

| Event | App data | Downloads in progress |
|---|---|---|
| Installing a newer fork IPA over the app (same Apple ID + bundle ID) | kept | kept; resumed on next launch (a transfer running at install time is restarted by iOS from its resume data or from the start) |
| 7-day signing refresh (Sideloadly/SideStore re-sign) | kept | kept |
| Certificate expired before refresh (app won't open) | kept — just refresh/re-install, **don't delete** | kept |
| Different Apple ID, changed bundle ID, or deleting the app | **lost** (iOS treats it as a different app) | lost |
| Sideloading tool set to "remove app extensions" | kept (the downloads Live Activity widget is not installed) | kept |

Keychain items (sign-in tokens) additionally depend on the team ID: they survive updates and refreshes with
the same Apple ID only. App data is never cleared by the app during updates; download-list migrations are
additive (new optional fields only).

## Sideloading

**Sideloadly (what you use now).** Works: drag in the IPA, choose your Apple ID, keep the bundle ID, install.
Enable Sideloadly's auto-refresh so the 7-day signature is renewed while the phone is on the same Wi-Fi as
the computer. A free Apple ID allows 3 sideloaded apps per phone and 10 new App IDs per 7 days; this app uses
2 App IDs (app + downloads widget).

**Worth considering: SideStore.** It refreshes the 7-day signature **on the phone** (no computer needed after
the initial pairing) and can install updates from a source URL. Each fork release publishes one:

```
https://github.com/firefountain/NuvioMobile-Enhanced/releases/latest/download/source.json
```

Add it in SideStore → Sources; family phones then see and install updates themselves. SideStore/AltStore
may append your team ID to the bundle ID — that is fine as long as it stays the same for every update on
that phone (rule 1 is about consistency). Do not mix tools on one phone: switching from Sideloadly to
SideStore changes how the app is signed and may require reinstalling (data loss) — decide once per phone.

## Releases and versioning

| | Example | Source |
|---|---|---|
| Upstream version | `1.1.0-beta.4` | `iosApp/Configuration/Version.xcconfig` `MARKETING_VERSION` (unchanged) |
| Upstream build | `162` | same file, `CURRENT_PROJECT_VERSION` |
| Fork revision | `1` | `scripts/fork/fork.env` `FORK_REVISION` |
| `CFBundleShortVersionString` | `1.1.0` | numeric part of the upstream version (Apple requires x.y.z) |
| `CFBundleVersion` | `162.1` | `<upstream build>.<fork revision>` — always increases |
| Shown in the app / tag | `1.1.0-beta.4-fork.1` / `v1.1.0-beta.4-fork.1` | |

`scripts/fork/version.sh` prints all of them.

To release: on `main`, bump `FORK_REVISION` (or leave it at 1 right after an upstream sync that changed the
build number), commit, then `git tag v<upstream version>-fork.<revision> && git push origin <tag>`.
The **Fork iOS** workflow runs the tests, builds and verifies the IPA, checks the build number increases and
publishes the release with the IPA, its SHA-256, `build-info.json`, release notes and `source.json`.

Local build: `./scripts/prepare-ios-dependencies.sh && ./scripts/fork/build-ipa.sh` → `build/fork-ipa/`.

Optional secret `NUVIO_LOCAL_PROPERTIES_BASE64` (base64 of a `local.properties` with your own
`TRAKT_CLIENT_ID`, `TRAKT_CLIENT_SECRET`, `SIMKL_CLIENT_ID`, `MDBLIST_CLIENT_ID`, … ) enables those sign-ins;
without it they are unavailable in the fork's builds. No other secrets, certificates or Apple accounts are
used by CI.

## Branches

| Branch | Purpose |
|---|---|
| `main` | the fork's stable branch (default). Releases are tagged here. Protected from force-pushes. |
| `enhanced` | untouched mirror of upstream `enhanced`, fast-forwarded by the sync workflow when it can (see *Syncing upstream*) |
| `upstream-sync/<sha>` | created by the sync workflow: `main` + merged upstream, reviewed through a PR |
| `fix/…`, `feat/…` | fork work, merged into `main` through PRs |

Upstream's own workflows are disabled in this repository (they need upstream's secrets and runners); the
fork's workflows are prefixed `fork-`.

## Syncing upstream

Automatic: **Fork upstream sync** runs daily. If upstream has new commits it merges them into
`upstream-sync/<sha>` (a merge commit — upstream history and authorship are preserved), resets
`FORK_REVISION` to 1 if the upstream build number changed, opens a PR into `main` listing upstream commits
and any fork-patched files the merge touched, and starts the tests. On conflicts it writes the conflicting
files to the run summary (and opens an issue when this repository has Issues enabled) and fails, so the
red run is the signal. Nothing reaches `main` without you merging the PR. If a run pushed the branch but
could not open the PR, the next run opens it. Every `gh` call is pinned with `GH_REPO`: with an
`upstream` remote present, `gh` in a fork otherwise targets the parent repository.

Two things the workflow deliberately does not do, because `GITHUB_TOKEN` cannot be granted the `workflows`
permission and therefore may not push anything under `.github/workflows`:

* **Upstream's workflow changes are dropped from the merge.** They are issue-triage bots this fork does not
  run; take one by hand if it ever matters.
* **The `enhanced` mirror is not fast-forwarded** when upstream's new commits touch workflow files; the run
  logs a notice and carries on. The sync itself reads `upstream/enhanced` from the remote, so it is unaffected. To
  keep the mirror byte-exact, give the workflow a PAT with the `workflow` scope instead of `GITHUB_TOKEN`.

Manual:

```sh
git fetch upstream
git switch main && git pull
git switch -c upstream-sync/manual
git merge upstream/enhanced          # resolve conflicts keeping the fork's download changes
./gradlew :composeApp:iosSimulatorArm64Test --tests 'com.nuvio.app.features.downloads.*'   # with scripts/download-test-server.py running
git push -u origin upstream-sync/manual && gh pr create --base main
```

Where conflicts are likely: `DownloadsPlatformDownloader.ios.kt` (rewritten by the fork) and
`DownloadsRepository.kt` (small hooks). Every fork change carries a `Fork (firefountain)` comment, so
`git grep "Fork (firefountain)"` lists them.

Three things recur in these merges, learned from the `641e0c9d92` sync:

* `DownloadsPlatformDownloader.ios.kt` is resolved **whole** (`git checkout --ours`), never hunk by hunk:
  a per-hunk resolution leaves upstream's own transfer machinery stranded in the fork's file, and it
  compiles. Then read upstream's commits for that file and port what is genuinely new by hand.
* Upstream writes `commonTest` names containing commas, which Kotlin/Native rejects with *Name contains
  illegal characters*. Drop the comma from the name.
* Run `:composeApp:iosSimulatorArm64Test` on the plain upstream commit too before blaming the merge:
  upstream's own suite has failures on this target.

## Local remotes

```
origin    https://github.com/firefountain/NuvioMobile-Enhanced.git
upstream  https://github.com/luqmanfadlli/NuvioMobile-Enhanced.git  (push disabled)
```
