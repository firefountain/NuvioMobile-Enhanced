# Physical iPhone test checklist (fork: firefountain)

Automated tests cover the transfer rules and the in-process downloader against a controlled server. What
only a real iPhone can show — background sessions, suspension, termination, reboot, signing refresh — is
checked here. **Record the result of every step; nothing here has been run until it is ticked.**

## Setup

* iPhone with the fork installed via your sideloading tool, signed with the Apple ID you will keep using.
* A large test file whose checksum you know. Easiest: run the controlled server on a Mac on the same Wi-Fi
  and use it as a direct stream URL, or use a large file from your usual source.
  ```sh
  python3 scripts/download-test-server.py --host 0.0.0.0 --port 18080
  # file:     http://<mac-ip>:18080/file/2147483648        (2 GiB, resumable)
  # checksum: curl http://<mac-ip>:18080/sha256/2147483648
  ```
* To compare checksums: Files app → *On My iPhone → Nuvio Enhanced → nuvio_downloads*, copy the file to the
  Mac (AirDrop/Finder) and run `shasum -a 256 <file>`.
* In-app logs: Settings → Advanced/Debug logs (tag `Downloads/iOS`) show adopt/resume/restart decisions.

Device: ________  iOS: ________  Build: ________  Tester: ________  Date: ________

| # | Step | Expected | Result |
|---|---|---|---|
| 1 | Start a large download in the foreground | speed, size, %, time left shown; speed close to the source's speed in Safari | ☐ |
| 2 | Lock the phone for 5 min, unlock | download continued; progress jumped forward, not reset | ☐ |
| 3 | Switch to another app for 5 min, return | continued; no "Paused", no second copy | ☐ |
| 4 | Leave the app in the background 30 min | continued or completed; on return state is correct | ☐ |
| 5 | Pause, wait 1 min, resume | resumes at the same size (not 0) | ☐ |
| 6 | Turn Wi-Fi off during a download (Wi-Fi-only mode) | shows *Waiting for Wi-Fi*; no mobile data used | ☐ |
| 7 | Turn Wi-Fi back on | continues from where it was | ☐ |
| 8 | Close the app normally (home), relaunch from the icon | download still running, attached (log: "attaching to live native task"), no duplicate | ☐ |
| 9 | System termination: start a download, open several heavy apps/games until Nuvio is evicted, wait, reopen | progress kept; if it finished meanwhile it shows *Completed* | ☐ |
| 10 | Force-quit (swipe away) during a download, reopen | iOS stopped it (expected); on reopen it resumes from saved progress if the server supports it, or says why it restarted | ☐ |
| 11 | Restart the iPhone during a download, unlock, open the app | resumes or restarts **with a visible reason**; never silently from 0 | ☐ |
| 12 | Start a download, background the app, let it finish while suspended | shows *Completed* on return; file plays | ☐ |
| 13 | Airplane mode, play a completed download | plays offline with subtitles | ☐ |
| 14 | Queue 4+ episodes | concurrency limits respected; each finishes; none duplicated | ☐ |
| 15 | Delete a partially downloaded item | removed; storage freed (Settings → Storage); other downloads untouched | ☐ |
| 16 | Install a newer fork IPA **over** the app (same Apple ID, same bundle ID) | installs without deleting | ☐ |
| 17 | After 16: settings, accounts, add-ons, library, completed downloads | all still there | ☐ |
| 18 | After 16: partial/queued downloads | still listed; resume (or restart with reason) | ☐ |
| 19 | Refresh signing with the sideloading tool (7-day refresh) | app opens | ☐ |
| 20 | After 19: everything from 17/18 | unchanged | ☐ |

Extra checks:

* Checksum of a completed large file equals the source's checksum (step 1 file): ☐
* A source that does not support resuming (`…/file/<n>?noranges=1`): pausing shows *server can't resume,
  will restart*: ☐
* A changed source (`…?changing=1&drop_after=50000000`): the app restarts with *Restarted: …* instead of
  producing a corrupt file; checksum still matches: ☐
* An expired link (`…?status=403`): fails quickly with "link expired or access denied", no endless retries: ☐
* Low storage: start a download larger than free space: fails with "Not enough free storage" before filling
  the disk: ☐
