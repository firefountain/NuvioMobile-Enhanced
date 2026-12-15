# iOS downloads — root causes and the fork's design

*Fork (firefountain). Analysis of upstream `luqmanfadlli/NuvioMobile-Enhanced` at commit
[`56242eb0c`](https://github.com/luqmanfadlli/NuvioMobile-Enhanced/tree/56242eb0c82df75d501d395a0af081b988594c4c)
(1.1.0-beta.4, build 162). Line links below point at that commit.*

[`up`]: https://github.com/luqmanfadlli/NuvioMobile-Enhanced/blob/56242eb0c82df75d501d395a0af081b988594c4c/composeApp/src/iosMain/kotlin/com/nuvio/app/features/downloads/DownloadsPlatformDownloader.ios.kt

## Architecture (as found)

| Layer | Where | Notes |
|---|---|---|
| Kotlin Multiplatform, Compose Multiplatform UI | `composeApp/src/commonMain` | shared download list, queue, UI |
| Download list + queue | `DownloadsRepository.kt`, `DownloadQueuePolicy.kt` | `StateFlow` in memory, persisted as one JSON blob in profile-scoped `NSUserDefaults` (`DownloadsStorage.ios.kt`), progress saved at most every 5 s |
| iOS transfer engine | `DownloadsPlatformDownloader.ios.kt` | **NSURLSession background configuration** `com.nuvio.app.downloads` with `NSURLSessionDownloadTask`; optional "legacy" mode with an in-process `NSURLSessionDataTask` writing a `.part` file |
| Swift glue | `iosApp/iosApp/OrientationLockCoordinator.swift` | forwards `handleEventsForBackgroundURLSession` |
| HTTP client | Ktor is used elsewhere in the app; downloads use URLSession directly | |
| Range / resume | background: URLSession resume data (`cancelByProducingResumeData`); legacy: manual `Range` header | no `If-Range`, no validator storage |
| Files | `Documents/nuvio_downloads` (excluded from backup), resume data in `Library/Application Support/nuvio_download_resume` | durable locations — kept |

Lifecycle: `enqueueFromStream` → `advanceDownloadQueue` (concurrency policy) → `startDownload` →
`DownloadsPlatformDownloader.start` → background download task → delegate callbacks → `onProgress` /
`onSuccess` / `onFailure` → repository state → UI. Pause = cancel the task with resume data. Resume =
re-queue → start again → resume data. Delete = cancel + remove files.

## Preliminary findings — verified against the source

| Preliminary finding | Verdict | Evidence |
|---|---|---|
| Active download state kept only in memory | **Confirmed** | `activeDownloads` / `tasksByDownloadId` maps ([L263–266][L263]); "alive only as long as this process is" ([L243][L243]) |
| Background tasks not reconciled after relaunch | **Confirmed** | the session is created lazily, only when a download starts or iOS delivers events ([L109–115][L109], [L275–291][L275]); `getAllTasks` is never called |
| Temporary file deleted when its request is unknown | **Confirmed** | `didFinishDownloadingToURL` deletes the finished file when no in-memory entry matches ([L427–433][L427]) — every download that finished while the app was not running was thrown away |
| Resume failures fall back to byte zero | **Confirmed** | a resumed task failing for any non-cancel reason restarts with `rangeStart = 0` and discards the error's new resume data ([L519–523][L519]); HTTP 416 deletes the partial and restarts ([L443–456][L443], legacy [L803–815][L803]) |
| Upstream issue about reduced throughput | **Partly** | [NuvioMedia/NuvioMobile#1604](https://github.com/NuvioMedia/NuvioMobile/issues/1604) blamed per-chunk persistence; persistence is now throttled to 5 s, but see *Performance* |

## Root causes (with evidence)

1. **Relaunch turns running downloads into "Paused" and loses the native task.**
   `restoreItem` maps `Downloading → Paused` ([L157–162][L157]). The system transfer keeps running in
   `nsurlsessiond`, but no code reattaches to it.
2. **Resuming such a download starts a second transfer from zero.** No resume data exists (the task was
   never cancelled) and background mode has no `.part` file, so `startOrResume` builds a fresh request
   ([L331–352][L331]). Both transfers now compete for bandwidth; the orphan's progress callbacks are
   ignored and its finished file is deleted (root cause 3). This matches the reports in
   [#105](https://github.com/luqmanfadlli/NuvioMobile-Enhanced/issues/105) ("restart starts over, then jumps
   to a higher percentage", "continues downloading after the crash").
3. **Completed-in-background files are deleted** ([L427–433][L427]) because completion is matched only
   against the in-memory map, which is empty after iOS terminated the process.
4. **Resume data is deleted before it is used.** `takeResumeData` removes the file before the new task
   has produced a byte ([L762–771][L762]). If the app is killed or the resumed task fails, the progress is
   gone; combined with (5) the download restarts from zero.
5. **Failures restart from zero instead of retrying.** See [L519–523][L519]; network errors on non-resumed
   tasks go straight to *Failed* with no automatic retry ([L524–527][L524]).
6. **Partial content is appended without verification.** On HTTP 206 the body is appended to `.part`
   without checking that `Content-Range` starts at the requested byte or that the resource is unchanged
   (no ETag/Last-Modified/If-Range): background [L466–474][L466], legacy [L909–923][L909]. A changed
   remote file silently produces a corrupt video.
7. **Thread-unsafe state.** Delegate callbacks run on a private `NSOperationQueue` ([L287][L287]) and
   mutate the same maps that `start`/`cancel` mutate on the main thread (e.g. [L445–446][L445] vs
   [L299–376][L299]) — a data race that can crash or lose entries. The background-session completion
   handler is also invoked off the main thread ([L530–533][L530]); Apple requires the main thread.
8. **Progress floods the main thread at high speed.** The throttle passes an update when *either*
   512 KB *or* 0.5 s has elapsed ([L548–556][L548]), i.e. ~100 updates/s at 50 MB/s. Each update
   rebuilds the list, re-encodes the Live Activity payload, rewrites `NSUserDefaults` and posts a
   notification that updates the Live Activity (`DownloadsLiveStatusPlatform.ios.kt`).
9. **Smaller defects:** `copyByAppending` ignores `fwrite` results, so a full disk can yield a truncated
   "completed" file ([L637][L637]); legacy mode `fflush`es every network chunk ([L954][L954]); there is no
   free-space check.

[L109]: https://github.com/luqmanfadlli/NuvioMobile-Enhanced/blob/56242eb0c82df75d501d395a0af081b988594c4c/composeApp/src/iosMain/kotlin/com/nuvio/app/features/downloads/DownloadsPlatformDownloader.ios.kt#L109-L115
[L157]: https://github.com/luqmanfadlli/NuvioMobile-Enhanced/blob/56242eb0c82df75d501d395a0af081b988594c4c/composeApp/src/iosMain/kotlin/com/nuvio/app/features/downloads/DownloadsPlatformDownloader.ios.kt#L157-L162
[L243]: https://github.com/luqmanfadlli/NuvioMobile-Enhanced/blob/56242eb0c82df75d501d395a0af081b988594c4c/composeApp/src/iosMain/kotlin/com/nuvio/app/features/downloads/DownloadsPlatformDownloader.ios.kt#L243
[L263]: https://github.com/luqmanfadlli/NuvioMobile-Enhanced/blob/56242eb0c82df75d501d395a0af081b988594c4c/composeApp/src/iosMain/kotlin/com/nuvio/app/features/downloads/DownloadsPlatformDownloader.ios.kt#L263-L266
[L275]: https://github.com/luqmanfadlli/NuvioMobile-Enhanced/blob/56242eb0c82df75d501d395a0af081b988594c4c/composeApp/src/iosMain/kotlin/com/nuvio/app/features/downloads/DownloadsPlatformDownloader.ios.kt#L275-L291
[L287]: https://github.com/luqmanfadlli/NuvioMobile-Enhanced/blob/56242eb0c82df75d501d395a0af081b988594c4c/composeApp/src/iosMain/kotlin/com/nuvio/app/features/downloads/DownloadsPlatformDownloader.ios.kt#L287
[L299]: https://github.com/luqmanfadlli/NuvioMobile-Enhanced/blob/56242eb0c82df75d501d395a0af081b988594c4c/composeApp/src/iosMain/kotlin/com/nuvio/app/features/downloads/DownloadsPlatformDownloader.ios.kt#L299-L376
[L331]: https://github.com/luqmanfadlli/NuvioMobile-Enhanced/blob/56242eb0c82df75d501d395a0af081b988594c4c/composeApp/src/iosMain/kotlin/com/nuvio/app/features/downloads/DownloadsPlatformDownloader.ios.kt#L331-L352
[L427]: https://github.com/luqmanfadlli/NuvioMobile-Enhanced/blob/56242eb0c82df75d501d395a0af081b988594c4c/composeApp/src/iosMain/kotlin/com/nuvio/app/features/downloads/DownloadsPlatformDownloader.ios.kt#L427-L433
[L443]: https://github.com/luqmanfadlli/NuvioMobile-Enhanced/blob/56242eb0c82df75d501d395a0af081b988594c4c/composeApp/src/iosMain/kotlin/com/nuvio/app/features/downloads/DownloadsPlatformDownloader.ios.kt#L443-L456
[L445]: https://github.com/luqmanfadlli/NuvioMobile-Enhanced/blob/56242eb0c82df75d501d395a0af081b988594c4c/composeApp/src/iosMain/kotlin/com/nuvio/app/features/downloads/DownloadsPlatformDownloader.ios.kt#L445-L446
[L466]: https://github.com/luqmanfadlli/NuvioMobile-Enhanced/blob/56242eb0c82df75d501d395a0af081b988594c4c/composeApp/src/iosMain/kotlin/com/nuvio/app/features/downloads/DownloadsPlatformDownloader.ios.kt#L466-L474
[L519]: https://github.com/luqmanfadlli/NuvioMobile-Enhanced/blob/56242eb0c82df75d501d395a0af081b988594c4c/composeApp/src/iosMain/kotlin/com/nuvio/app/features/downloads/DownloadsPlatformDownloader.ios.kt#L519-L523
[L524]: https://github.com/luqmanfadlli/NuvioMobile-Enhanced/blob/56242eb0c82df75d501d395a0af081b988594c4c/composeApp/src/iosMain/kotlin/com/nuvio/app/features/downloads/DownloadsPlatformDownloader.ios.kt#L524-L527
[L530]: https://github.com/luqmanfadlli/NuvioMobile-Enhanced/blob/56242eb0c82df75d501d395a0af081b988594c4c/composeApp/src/iosMain/kotlin/com/nuvio/app/features/downloads/DownloadsPlatformDownloader.ios.kt#L530-L533
[L548]: https://github.com/luqmanfadlli/NuvioMobile-Enhanced/blob/56242eb0c82df75d501d395a0af081b988594c4c/composeApp/src/iosMain/kotlin/com/nuvio/app/features/downloads/DownloadsPlatformDownloader.ios.kt#L548-L556
[L637]: https://github.com/luqmanfadlli/NuvioMobile-Enhanced/blob/56242eb0c82df75d501d395a0af081b988594c4c/composeApp/src/iosMain/kotlin/com/nuvio/app/features/downloads/DownloadsPlatformDownloader.ios.kt#L637
[L762]: https://github.com/luqmanfadlli/NuvioMobile-Enhanced/blob/56242eb0c82df75d501d395a0af081b988594c4c/composeApp/src/iosMain/kotlin/com/nuvio/app/features/downloads/DownloadsPlatformDownloader.ios.kt#L762-L771
[L803]: https://github.com/luqmanfadlli/NuvioMobile-Enhanced/blob/56242eb0c82df75d501d395a0af081b988594c4c/composeApp/src/iosMain/kotlin/com/nuvio/app/features/downloads/DownloadsPlatformDownloader.ios.kt#L803-L815
[L909]: https://github.com/luqmanfadlli/NuvioMobile-Enhanced/blob/56242eb0c82df75d501d395a0af081b988594c4c/composeApp/src/iosMain/kotlin/com/nuvio/app/features/downloads/DownloadsPlatformDownloader.ios.kt#L909-L923
[L954]: https://github.com/luqmanfadlli/NuvioMobile-Enhanced/blob/56242eb0c82df75d501d395a0af081b988594c4c/composeApp/src/iosMain/kotlin/com/nuvio/app/features/downloads/DownloadsPlatformDownloader.ios.kt#L954

### Why the user saw "slow" downloads

* **Duplicate transfers after a relaunch** (root cause 2) split the bandwidth between two copies of the same
  file, and the orphan's bytes were then thrown away.
* **Restarts from zero** (causes 3–5) make the *effective* speed far lower than the line speed even when
  each byte arrives quickly.
* **Main-thread load** (cause 8) does not throttle the background transfer itself (it runs out of process),
  but makes the UI and Live Activity stutter while downloading quickly.

## Performance measurements

Harness: a Swift program reproducing the app's URLSession configuration (background session, 24 h
resource timeout, `reloadIgnoringLocalCacheData`, serial delegate queue), compared with curl. macOS host
(Apple Silicon), Nov 30 2026. **Not measured on an iPhone.**

| Test | curl | URLSession default, download task | URLSession background, download task |
|---|---|---|---|
| Local test server, 1 GiB (2 runs) | 0.73–2.39 GB/s | 250–370 MB/s | 155–224 MB/s |
| `proof.ovh.net` 100 MB (2 runs) | 6.1–6.9 MB/s | 2.9–4.7 MB/s | 2.8–5.6 MB/s |
| `fsn1-speed.hetzner.com` 100 MB | 3.1–5.4 MB/s | fails immediately (`-1005 network connection lost`) | — |

Findings:

* Background vs default URLSession: **no measurable difference** beyond run-to-run noise. Over the internet
  the variance between runs (2×) exceeds any difference between clients.
* Locally both download-task variants are bounded by writing to disk (~150–370 MB/s) — far above any real
  Wi-Fi/debrid throughput, so the session type is **not** the bottleneck.
* URLSession produced up to ~9 000 progress callbacks per 100 MB; this is why the progress throttle matters.
* One CDN (Hetzner) rejects URLSession connections that curl completes. This is server/protocol specific;
  if a debrid host behaves like this, the error now surfaces as a retryable network error with its message.
* **Segmented/parallel range downloads were not implemented**: a single connection already matches the
  independent client on the same path, and parallel ranges are incompatible with background download tasks
  (each would need its own resume data and reassembly) and with per-connection limits of debrid services.

iOS-specific scheduling the app cannot override (documented, not "fixed"):

* Tasks created while the app is in the background are *discretionary*: iOS may defer them (Wi-Fi, power).
  The fork sets `discretionary = false` for tasks the user starts in the foreground.
* After the user **force-quits** the app, iOS cancels its background transfers. They are resumed (from
  resume data where the server supports it) the next time the app is opened.

## The fork's design

```
             ┌─────────────── main thread ───────────────┐
 UI ─► DownloadsRepository ─► DownloadsPlatformDownloader ─► IosBackgroundDownloads (coordinator)
             ▲   (list, queue, NSUserDefaults)                 │  start / adopt / resume / cancel / retry
             │                                                 ▼
             └──── progress, success, failure,      background URLSession "com.nuvio.app.downloads"
                   transfer info (phase, retry,                 │ delegate queue (serial)
                   resume support, restart reason)              ▼
                                         IosTransferJournal (Application Support/nuvio_download_journal/<id>.json)
                                         resume data        (Application Support/nuvio_download_resume)
                                         final files        (Documents/nuvio_downloads, no backup)
                                         unclaimed files    (Application Support/nuvio_download_unclaimed, 7 days)
```

* **Journal** (`IosTransferJournal.ios.kt`): one JSON record per download — download id, file name, session
  id, task id, state (`Active/Paused/Interrupted/Completed/Failed`), mode, cellular rule, bytes, total,
  validators (ETag/Last-Modified/size), resume support, retry count, resume attempts, last error, final URI,
  timestamps. Written atomically *before* a task can finish. **No URLs or headers** (they can carry debrid
  tokens) — those stay where upstream already kept them.
* **Launch** (`startDownloadsBackgroundSession`, called from `didFinishLaunching`): recreate the session,
  enumerate its tasks, adopt live ones, cancel orphans (no journal record) and duplicates (keep the one with
  most bytes), pause tasks the list has as paused, then run any starts that arrived meanwhile.
* **Start planning** (`DownloadStartPlanner`, pure and unit-tested): finished file → mark completed; live task
  → adopt (never a second task); resume data → resume; verifiable `.part` → `Range` + `If-Range`; otherwise
  start fresh and *report the reason* if earlier progress existed.
* **Completion**: finalised on the delegate queue from the journal (works with no UI loaded), moved
  atomically, journal set to `Completed`; the list is updated now, or on the next load via `restoreItem`.
  Unmatched finished bodies are parked for 7 days instead of being deleted.
* **Resume data**: written atomically, validated (must be a property list — corrupt data never reaches
  URLSession), kept until the resumed task receives bytes, attempt-counted so data that crashes the
  process is dropped after 3 tries.
* **Range responses** (`RangeResumeValidator`): append only for 206 at exactly the requested offset with
  matching validators; 200 replaces the partial file; 416 completes only when the partial is the whole file;
  everything else discards the partial **with a visible reason**.
* **Retries** (`DownloadRetryPolicy`): network errors, 408/429/5xx and system interruptions retry with
  exponential backoff and jitter (2 s base, 5 min cap, 6 attempts); 401/403/404/410 ("link expired"),
  disk-full and file-system errors fail immediately. Timers that iOS suspended are caught up when the app
  becomes active.
* **State**: `DownloadStatus` (5 values, persisted, understood by older builds and Android) plus a
  `DownloadPhase` string (`Queued, WaitingForNetwork, Starting, Resuming, Downloading, Retrying,
  Finalizing, Pausing, Paused, Completed, Failed, Cancelled`) with an explicit transition table.
* **Threading**: all coordinator state on the main thread; delegate callbacks do file work synchronously
  then hop to main; progress throttled on the delegate queue to 2 Hz per download; Live Activity
  progress-only updates at most every 2 s.

## In-app mode (upstream's "legacy" switch)

The in-app transfer path is kept, for TrollStore setups where moving files out of the system temp folder
fails and for torrent downloads. It stores validators, resumes with `Range` + `If-Range`, validates
206/200/416 like the background path, retries with backoff and no longer `fflush`es every chunk. In-app
transfers still stop when iOS suspends the app (it pauses them on backgrounding, as upstream did).

Since the sync of upstream `641e0c9d92` the switch is upstream's **Continue downloads in background**
(`ios_background_downloads`), which is the same choice with the opposite polarity: off = download in-app.
The fork defaults it to **on**; upstream defaults it to off. Two kinds of download always run in-app,
whatever the switch says:

* **Torrents.** The stream comes from the in-app P2P engine, which the out-of-process background session
  cannot reach — it keeps transferring while the app is suspended, with no engine to read from. Their
  requests also get 5 minutes rather than 60 seconds, because a torrent stream goes quiet while the engine
  waits for pieces.

A resumed in-app transfer is only called finished when the bytes on disk reach the size `Content-Range`
states. `Content-Length` is not enough: on a resumed request it covers the chunk, not the file, so a
response that stops early used to be finalised as a complete (truncated) video. A refused response's body
(416, an HTTP error, a changed file) is dropped rather than treated as a file error, so the status decides
the outcome and the transfer stays retryable.
