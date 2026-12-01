# OFFICE relay — contract between the app and OFFICE (v1)

*Fork (firefountain).* OFFICE (Windows, NVIDIA GPU, on ZeroTier) downloads a source chosen in the app,
transcodes it to a phone-sized file, and serves it back. Each Nuvio **profile** has its own queue and
files. The app finds OFFICE through a **plugin repository** installed in that profile, so it syncs to
every device signed into the profile.

## Identity and transport

* Service `NuvioRelay` on OFFICE, HTTP on port **8792**, reachable on ZeroTier (`10.242.0.0/16`) and
  the home LAN only (Windows Firewall rule), never the internet.
* One **profile token** per Nuvio profile: 32 random bytes, base64url (43 chars), created in the OFFICE
  admin page. The token *is* the credential and appears only in the URL path (`/p/{token}/…`).
  Unknown token → `404` (not 401, so tokens cannot be probed). Tokens are never logged; logs use the
  profile name.
* Plugin URL a profile installs: `http://<office-ip>:8792/p/{token}/manifest.json`.

## Plugin manifest — `GET /p/{token}/manifest.json`

A normal Nuvio plugin repository manifest plus one extra field the fork reads (upstream builds ignore it):

```json
{
  "name": "OFFICE",
  "version": "1.0.0",
  "description": "Downloads and shrinks videos on OFFICE for <profile name>",
  "author": "OFFICE",
  "scrapers": [
    { "id": "office-library", "name": "OFFICE", "version": "1.0.0", "filename": "office.js",
      "supportedTypes": ["movie", "tv"], "enabled": true }
  ],
  "nuvioRelay": { "version": 1, "api": "http://<office-ip>:8792/p/{token}/api/v1", "profile": "<profile name>" }
}
```

`office.js` (served at `/p/{token}/office.js`) is a scraper that returns streams for *ready* OFFICE files
of the requested title, so finished transcodes can also be streamed at home.

## Jobs

### Create — `POST {api}/jobs`
```json
{
  "clientJobId": "uuid from the app (idempotency: same id → same job, 200 instead of 201)",
  "source": { "url": "https://…direct link…", "headers": { "User-Agent": "…" } },
  "meta": {
    "type": "movie | series", "parentMetaId": "tt0903747", "videoId": "tt0903747:1:2",
    "title": "Breaking Bad", "season": 1, "episode": 2, "episodeTitle": "Cat's in the Bag…",
    "poster": "https://…", "background": "https://…", "logo": "https://…", "episodeThumbnail": "https://…"
  },
  "quality": "720p-hevc",
  "subtitles": [ { "url": "https://…srt", "language": "en", "name": "English" } ]
}
```
→ `201` (or `200` for a repeated `clientJobId`) with the job object. `400` on invalid input (only
`http`/`https` sources, size limits on fields). Source URLs and headers are secrets: stored only in the
job file on OFFICE, never logged, never returned by the API.

### List — `GET {api}/jobs?since=<epochMs>`
`{ "jobs": [job, …], "serverTime": epochMs }` — this profile's jobs updated after `since` (all if absent).

### Job object
```json
{
  "id": "j_01HV…", "clientJobId": "…", "createdAt": 0, "updatedAt": 0,
  "state": "queued | downloading | transcoding | ready | failed | cancelled",
  "progress": 0.0, "stageProgress": 0.0, "message": "human-readable status or error",
  "meta": { …as submitted… }, "quality": "720p-hevc",
  "file": {
    "url": "http://<office-ip>:8792/p/{token}/files/{id}/Breaking.Bad.S01E02.mp4",
    "name": "Breaking.Bad.S01E02.mp4", "size": 412345678, "sha256": "…", "etag": "\"…\"",
    "durationSec": 2880, "width": 1280, "height": 720, "videoCodec": "hevc", "audioCodec": "aac",
    "subtitles": [ { "url": ".../files/{id}/Breaking.Bad.S01E02.en.srt", "language": "en", "name": "English" } ]
  },
  "deliveredTo": ["device-id", …]
}
```
`file` is present only when `state == "ready"`.

### Cancel / delete — `DELETE {api}/jobs/{id}`
Stops work and deletes the job's files. `204`.

### Delivered — `POST {api}/jobs/{id}/delivered` `{ "deviceId": "…" }`
The phone finished downloading the file. OFFICE keeps files for `retention_days` (default 14) after the
last delivery, then deletes them.

## Files — `GET /p/{token}/files/{id}/{name}`
Static file with `Accept-Ranges: bytes`, strong `ETag`, `Last-Modified`, `Content-Length`, correct
206/416 handling and `If-Range` — the app's resumable downloader relies on this.

## Health — `GET {api}/health`
`{ "ok": true, "version": "…", "gpuEncoder": "hevc_nvenc | libx265", "queue": { "queued": 0, "active": 0 }, "freeBytes": 0 }`

## Output format (720p-hevc)
MP4, `+faststart`, HEVC Main tagged `hvc1` (required for Apple players), max 1280×720 keeping aspect,
~1.2 Mbit/s target (constant-quality capped at 2.5 Mbit/s), AAC stereo 128 kbit/s from the default audio
track, text subtitles extracted to `.srt` sidecars (image subtitles skipped). Sources already at or below
the target are remuxed instead of re-encoded. Expect ~400–600 MB per 45-minute episode.

---

## v1.1 — automatic setup and choosing the device (supersedes manual token creation)

Nobody copies plugin URLs. OFFICE's address is built into the fork app
(`http://10.242.133.206:8792`, ZeroTier) and the app sets everything up itself.

### Provision — `POST /provision` (no token; reachable only from ZeroTier/LAN by firewall)
```json
{ "accountId": "<Nuvio account user id>", "profileIndex": 2, "profileName": "Ana",
  "deviceId": "<app installation id>", "deviceName": "Ana's iPhone", "platform": "ios" }
```
→ `200 { "token": "…", "pluginUrl": "http://…/p/{token}/manifest.json", "api": "http://…/p/{token}/api/v1", "profileName": "Ana" }`

* The **first** `accountId` that provisions becomes OFFICE's owner (persisted). Any other account → `403`.
  The owner can be reset from the dashboard.
* `(accountId, profileIndex)` always maps to the **same** token (stable across devices and reinstalls);
  `profileName` updates the stored name.
* Registers/updates the device (`deviceId` → name, platform, profile, lastSeen).
* The app then adds `pluginUrl` to that profile's plugins, so it syncs to the profile's other devices.
* Rate-limited; inputs length-limited; never logs ids beyond profile name and device name.

### Devices — `GET {api}/devices`
`{ "devices": [ { "id": "…", "name": "Ana's iPhone", "platform": "ios", "lastSeen": 0 } ] }` — this profile's devices.

### Jobs
* Create accepts optional `"targetDeviceIds": ["…"]`; absent/empty = every device of the profile.
  The job object echoes `targetDeviceIds`.
* `GET {api}/jobs?deviceId=…` returns only jobs for that device (targeted to it, or untargeted).
* `meta` is pass-through only (so the file shows with its title/artwork on the phone); OFFICE needs only
  `source` to work. No TMDB id is required.

---

## v1.2 — send from any Nuvio app (TV, computer, web) to a phone

Android TV (NuvioTV), the desktop app and webOS/Tizen all load Nuvio plugins, so the OFFICE plugin
(already installed in every profile automatically, see v1.1) is the interface there. No app changes.

### Profile add-ons — `PUT {api}/addons`
`{ "addons": [ { "manifestUrl": "https://…/manifest.json", "name": "Torrentio" } ] }` → `204`.
The fork iPhone app uploads the profile's enabled add-ons after provisioning and whenever they change.
Stored per profile, protected like tokens (URLs can embed debrid keys); never logged or returned.

### Scraper rows — `office.js`
For any movie/episode the scraper returns one stream row per device registered to the profile:
`name: "OFFICE"`, `title: "📥 Offline on <device name> (720p)"`,
`url: "http://<office>:8792/p/{token}/send?id=<id>&type=<movie|tv>&s=<season>&e=<episode>&device=<deviceId>"`.
Plugins receive an IMDb id (`tt…`) for most titles and a numeric TMDB id otherwise.

### Send — `GET /p/{token}/send?…` (opened by the TV/computer's player)
1. Deduplicates: the same (profile, title, episode, device) within 15 minutes reuses the existing job
   (players re-request URLs, including Range requests).
2. Resolves the IMDb id (numeric TMDB ids need the optional `tmdb_api_key`; without it → "can't send").
3. Queries the profile's add-ons with the Stremio protocol (`/stream/{movie|series}/{tt…[:s:e]}.json`),
   keeps direct `http(s)` URLs only (no magnets/infoHash), and picks the best: prefers 1080p then 720p,
   then 2160p, debrid-cached markers, then smaller size; follows the source's `behaviorHints.proxyHeaders`.
4. Fetches title/poster/episode title from Cinemeta (`https://v3-cinemeta.strem.io/meta/…`) for `meta`.
5. Creates the job with `targetDeviceIds: [device]`.
6. Answers with a short MP4 clip (Range-capable) saying "✓ Sent to <device>" or the reason it could
   not ("No downloadable source found", "Needs a TMDB API key for this title", …), so the person at the
   TV sees the outcome in the player. Clips are generated once per message with ffmpeg and cached.
