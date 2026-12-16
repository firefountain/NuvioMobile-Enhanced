package com.nuvio.app.features.downloads

import com.nuvio.app.core.logging.InAppLogger
import kotlinx.cinterop.BetaInteropApi
import kotlinx.cinterop.CPointer
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.ObjCObjectVar
import kotlinx.cinterop.alloc
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.value
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.convert
import kotlinx.cinterop.usePinned
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import nuvio.composeapp.generated.resources.Res
import nuvio.composeapp.generated.resources.download_failed
import nuvio.composeapp.generated.resources.downloads_error_finalize_file_failed
import nuvio.composeapp.generated.resources.downloads_error_open_partial_file_failed
import nuvio.composeapp.generated.resources.downloads_error_partial_file_not_open
import nuvio.composeapp.generated.resources.downloads_error_write_partial_file_failed
import nuvio.composeapp.generated.resources.network_request_failed_http
import org.jetbrains.compose.resources.getString
import platform.Foundation.NSDate
import platform.Foundation.NSError
import platform.Foundation.NSFileManager
import platform.Foundation.NSHTTPURLResponse
import platform.Foundation.NSHomeDirectory
import platform.Foundation.NSData
import platform.Foundation.NSNumber
import platform.Foundation.NSURLErrorDomain
import platform.Foundation.dataWithContentsOfFile
import platform.Foundation.writeToFile
import platform.Foundation.NSOperationQueue
import platform.Foundation.NSURL
import platform.Foundation.NSURLIsExcludedFromBackupKey
import platform.Foundation.NSURLSession
import platform.Foundation.NSURLSessionConfiguration
import platform.Foundation.NSURLResponse
import platform.Foundation.NSURLSessionDataDelegateProtocol
import platform.Foundation.NSURLSessionDataTask
import platform.Foundation.NSURLSessionTask
import platform.Foundation.NSURLVolumeAvailableCapacityForImportantUsageKey
import platform.Foundation.timeIntervalSince1970
import platform.Foundation.valueForHTTPHeaderField
import platform.UIKit.UIApplication
import platform.darwin.NSObject
import platform.posix.FILE
import platform.posix.fclose
import platform.posix.fflush
import platform.posix.fopen
import platform.posix.fread
import platform.posix.fwrite

private const val TAG = "Downloads/iOS"
private const val DOWNLOAD_RESOURCE_TIMEOUT_SECONDS = 24.0 * 60.0 * 60.0
private const val LEGACY_DOWNLOAD_REQUEST_TIMEOUT_SECONDS = 60.0
// A torrent stream can legitimately go quiet while the engine waits for pieces, so it gets longer
// than an HTTP source before the request is considered dead.
private const val TORRENT_DOWNLOAD_REQUEST_TIMEOUT_SECONDS = 5.0 * 60.0

internal val backgroundSessionCompletionHandlers = mutableMapOf<String, () -> Unit>()

/**
 * Addon subtitles are fetched alongside the video. The download itself runs on a background
 * NSURLSession with no coroutine of its own, so the subtitle fetch gets a scope here and is
 * tracked per download so cancelling the download cancels it too.
 */
private val subtitlePreparationScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
private val subtitlePreparationJobs = mutableMapOf<String, Job>()

@OptIn(ExperimentalForeignApi::class)
private fun prepareDownloadSubtitles(downloadId: String, request: DownloadPlatformRequest) {
    subtitlePreparationJobs.remove(downloadId)?.cancel()
    val destinationUri = resolveDownloadsBaseDirectory().withAccess { downloadsDirectory ->
        NSURL.fileURLWithPath("$downloadsDirectory/${request.destinationFileName}").absoluteString
    } ?: return
    val job = subtitlePreparationScope.launch {
        try {
            DownloadSubtitles.prepare(request.item, destinationUri)
        } catch (error: CancellationException) {
            throw error
        } catch (_: Throwable) {
            // Bundled subtitles are best effort; never fail the video download over them.
        }
    }
    subtitlePreparationJobs[downloadId] = job
    job.invokeOnCompletion { subtitlePreparationJobs.remove(downloadId) }
}

private fun cancelDownloadSubtitles(downloadId: String) {
    subtitlePreparationJobs.remove(downloadId)?.cancel()
}

fun handleDownloadsBackgroundEvents(
    identifier: String,
    completionHandler: () -> Unit,
) {
    backgroundSessionCompletionHandlers[identifier] = completionHandler
    // Fork (firefountain): multi-connection parts run in their own background session.
    if (identifier == SEGMENT_SESSION_IDENTIFIER) IosSegmentedDownloads.bootstrap() else IosBackgroundDownloads.bootstrap()
}

/**
 * Fork (firefountain): called from application(_:didFinishLaunchingWithOptions:). Reconnects to the
 * background URLSession straight away so events for transfers that progressed or finished while the
 * app was not running are delivered and reconciled before any download is (re)started.
 */
fun startDownloadsBackgroundSession() {
    IosBackgroundDownloads.bootstrap()
    IosSegmentedDownloads.bootstrap()
}

fun pauseDownloadsForAppBackground() {
    if (legacyDownloadsEnabled()) {
        DownloadsRepository.pauseActiveDownloads()
    }
}

/**
 * Fork (firefountain): called from applicationWillEnterForeground by upstream's app delegate, which
 * expects upstream's hybrid engine (it ends the background task that hands in-app transfers off).
 * This fork has no such task: transfers live in the background session, and IosBackgroundDownloads
 * fires due retries on didBecomeActive. Downloads paused on backgrounding in legacy mode stay paused
 * until the user resumes them, as before. Kept so upstream's Swift merges unchanged.
 */
fun resumeDownloadsForAppForeground() = Unit

private fun legacyDownloadsEnabled(): Boolean {
    DownloadsSettingsRepository.ensureLoaded()
    // Upstream renamed this switch (legacyDownloads -> backgroundDownloads, inverted): off means
    // "download in-app", which is what this fork's legacy path does.
    return !DownloadsSettingsRepository.backgroundDownloads.value
}

@OptIn(ExperimentalForeignApi::class)
internal actual object DownloadsPlatformDownloader {
    // A running task's bytes live only in its resume data, which carries the task's cellular rule.
    // So a transfer started under Wi-Fi-only stays Wi-Fi-only until it finishes, even after mobile
    // data is allowed; restarting it under the new rule would discard its progress.
    actual val restartKeepsProgress: Boolean
        get() = legacyDownloadsEnabled()

    actual fun start(
        request: DownloadPlatformRequest,
        onProgress: (downloadedBytes: Long, totalBytes: Long?) -> Unit,
        onSuccess: (localFileUri: String, totalBytes: Long?) -> Unit,
        onFailure: (message: String) -> Unit,
        onPaused: () -> Unit,
        onQueued: () -> Unit,
    ): DownloadsTaskHandle {
        // Fork (firefountain): OFFICE names its subtitle files only once the file is ready; a held
        // wait-file download saves them when it completes (DownloadsRepository).
        if (!request.item.isOfficeWait) prepareDownloadSubtitles(request.item.id, request)
        // Torrent streams are served by the in-app P2P engine, which the background session cannot
        // reach: it transfers out of process and keeps running while the app is suspended, with no
        // engine to read from. Those downloads therefore always run in-app, as upstream does.
        if (legacyDownloadsEnabled() || request.item.torrentSource != null) {
            return startLegacyDownload(request, onProgress, onSuccess, onFailure)
        }
        // Fork (firefountain): large files whose server serves byte ranges download over several
        // connections; everything else is handed on to IosBackgroundDownloads unchanged.
        IosSegmentedDownloads.start(
            downloadId = request.item.id,
            request = request,
            callbacks = DownloadCallbacks(onProgress, onSuccess, onFailure),
        )
        return IosDownloadsTaskHandle(request.item.id)
    }

    /**
     * Fork (firefountain): a download that was running when the app stopped stays "Downloading" so
     * the queue picks it straight back up (attaching to the still-running system transfer or
     * continuing from its resume data). Upstream turned it into "Paused", which made the user
     * restart it by hand and, with the system transfer still running, started a second copy.
     * A download whose file was finalised while the app was not running is marked completed.
     */
    actual fun restoreItem(item: DownloadItem): DownloadItem {
        if (item.status != DownloadStatus.Completed) {
            IosTransferJournal.load(item.id)
                ?.takeIf { it.fileName == item.fileName && it.journalState == JournalState.Completed }
                ?.let { record ->
                    val uri = resolveLocalFileUri(record.localFileUri, item.fileName)
                    if (uri != null) {
                        InAppLogger.info(TAG, "${item.id} finished while the app was not running")
                        return item.copy(
                            status = DownloadStatus.Completed,
                            localFileUri = uri,
                            downloadedBytes = record.bytesReceived.takeIf { it > 0L } ?: item.downloadedBytes,
                            totalBytes = record.totalBytes ?: item.totalBytes,
                            errorMessage = null,
                            transfer = item.transfer.copy(phase = DownloadPhase.Completed.name, nextRetryAtEpochMs = null),
                        )
                    }
                }
        }
        IosBackgroundDownloads.noteRestoredStatus(item.id, item.status)
        IosSegmentedDownloads.noteRestoredStatus(item.id, item.status)
        return if (item.status == DownloadStatus.Downloading) {
            item.copy(errorMessage = null, transfer = item.transfer.copy(phase = DownloadPhase.Resuming.name))
        } else {
            item
        }
    }

    actual fun pauseRestoredItem(item: DownloadItem) = Unit

    actual fun clearUnfinishedTransfers() = Unit

    actual fun removeFile(localFileUri: String?): Boolean {
        if (localFileUri.isNullOrBlank()) return false
        return resolveDownloadsBaseDirectory().withAccess { downloadsDirectory ->
            val path = localFileUri.toLocalPath() ?: return@withAccess false
            if (NSFileManager.defaultManager.fileExistsAtPath(path)) {
                return@withAccess removePathIfExists(path)
            }

            val fileName = path.substringAfterLast('/').takeIf { it.isNotBlank() } ?: return@withAccess false
            removePathIfExists("$downloadsDirectory/$fileName")
        }
    }

    /** Explicit delete only: removes partial bytes, resume data, journal record and native task. */
    actual fun removePartialFile(destinationFileName: String): Boolean =
        resolveDownloadsBaseDirectory().withAccess { downloadsDirectory ->
            val destinationPath = "$downloadsDirectory/$destinationFileName"
            NSURL.fileURLWithPath(destinationPath).absoluteString?.let { uri ->
                DownloadSubtitleStorage(uri).remove()
            }
            IosBackgroundDownloads.discard(destinationFileName)
            IosSegmentedDownloads.discard(destinationFileName)
            removePathIfExists("$destinationPath.part")
        }

    actual fun resolveLocalFileUri(localFileUri: String?, destinationFileName: String): String? =
        resolveDownloadsBaseDirectory().withAccess { downloadsDirectory ->
            localFileUri?.toLocalPath()
                ?.takeIf { NSFileManager.defaultManager.fileExistsAtPath(it) }
                ?.let { path ->
                    return@withAccess NSURL.fileURLWithPath(path).absoluteString ?: "file://$path"
                }

            val fileName = destinationFileName.trim().takeIf { it.isNotBlank() }
                ?: localFileUri?.toLocalPath()?.substringAfterLast('/')?.takeIf { it.isNotBlank() }
                ?: return@withAccess null
            val currentPath = "$downloadsDirectory/$fileName"
            if (NSFileManager.defaultManager.fileExistsAtPath(currentPath)) {
                NSURL.fileURLWithPath(currentPath).absoluteString ?: "file://$currentPath"
            } else {
                null
            }
        }

    actual fun openDownloadsDirectory(): Boolean =
        resolveDownloadsBaseDirectory().withAccess { downloadsDirectory ->
            val fileUrl = NSURL.fileURLWithPath(downloadsDirectory).absoluteString
                ?.takeIf { it.startsWith("file://") }
                ?: return@withAccess false
            val url = NSURL(string = "shareddocuments://" + fileUrl.removePrefix("file://"))
            val application = UIApplication.sharedApplication
            if (!application.canOpenURL(url)) return@withAccess false

            application.openURL(
                url = url,
                options = emptyMap<Any?, Any>(),
                completionHandler = null,
            )
            true
        }
}

private class IosDownloadsTaskHandle(
    private val downloadId: String,
) : DownloadsTaskHandle {
    override fun cancel() {
        cancelDownloadSubtitles(downloadId)
        if (!IosSegmentedDownloads.cancel(downloadId)) IosBackgroundDownloads.cancel(downloadId)
    }
}

/** Pushes transfer details to the download list (main thread). */
internal fun reportTransfer(downloadId: String, transform: (DownloadTransferInfo) -> DownloadTransferInfo) {
    onMainThread { DownloadsRepository.updateTransfer(downloadId, transform) }
}

internal fun reportPhase(downloadId: String, phase: DownloadPhase) =
    reportTransfer(downloadId) { it.copy(phase = phase.name) }

// ---------------------------------------------------------------------- files

/**
 * Moves [fromPath] to [toPath]; a rename on the same volume, so it is atomic. When a move is not
 * allowed (other volume, some sideloading setups) the copy goes to a temporary name first and is
 * renamed into place, so a half-copied file never appears under the final name.
 */
@OptIn(ExperimentalForeignApi::class, BetaInteropApi::class)
internal fun moveOrCopy(fromPath: String, toPath: String): Boolean {
    val manager = NSFileManager.defaultManager
    val moveError = memScoped {
        val error = alloc<ObjCObjectVar<NSError?>>()
        if (manager.moveItemAtPath(fromPath, toPath, error.ptr)) return true
        error.value
    }
    InAppLogger.warn(
        TAG,
        "move failed to=${toPath.substringAfterLast('/')} domain=${moveError?.domain} code=${moveError?.code} ${moveError?.localizedDescription}",
    )
    val stagingPath = "$toPath.copying"
    removePathIfExists(stagingPath)
    val copyError = memScoped {
        val error = alloc<ObjCObjectVar<NSError?>>()
        if (manager.copyItemAtPath(fromPath, stagingPath, error.ptr) && manager.moveItemAtPath(stagingPath, toPath, null)) {
            manager.removeItemAtPath(fromPath, null)
            return true
        }
        error.value
    }
    InAppLogger.warn(
        TAG,
        "copy failed to=${toPath.substringAfterLast('/')} domain=${copyError?.domain} code=${copyError?.code} ${copyError?.localizedDescription}",
    )
    removePathIfExists(stagingPath)
    if (!copyByAppending(fromPath, stagingPath)) {
        removePathIfExists(stagingPath)
        return false
    }
    return manager.moveItemAtPath(stagingPath, toPath, null)
}

/** Appends [fromPath] to [toPath]; checks every write so a full disk never yields a truncated file. */
@OptIn(ExperimentalForeignApi::class)
internal fun copyByAppending(fromPath: String, toPath: String): Boolean {
    val input = fopen(fromPath, "rb") ?: return false
    val output = fopen(toPath, "ab")
    if (output == null) {
        fclose(input)
        return false
    }

    var ok = true
    val buffer = ByteArray(1024 * 1024)
    buffer.usePinned { pinned ->
        while (true) {
            val read = fread(pinned.addressOf(0), 1uL, buffer.size.convert(), input).toLong()
            if (read <= 0L) break
            val written = fwrite(pinned.addressOf(0), 1uL, read.convert(), output).toLong()
            if (written != read) {
                ok = false
                break
            }
        }
    }

    fclose(input)
    if (fflush(output) != 0) ok = false
    if (fclose(output) != 0) ok = false
    if (ok) {
        NSFileManager.defaultManager.removeItemAtPath(fromPath, null)
    }
    return ok
}

internal data class DownloadsBaseDirectory(val path: String, val scopedUrl: NSURL?)

@OptIn(ExperimentalForeignApi::class)
private fun downloadsDirectoryPath(): String {
    val root = NSHomeDirectory().trimEnd('/')
    val path = "$root/Documents/nuvio_downloads"
    NSFileManager.defaultManager.createDirectoryAtPath(
        path = path,
        withIntermediateDirectories = true,
        attributes = null,
        error = null,
    )
    excludeFromBackupOnce(path)
    return path
}

private var downloadsExcludedFromBackup = false

/**
 * Downloads can be many GB and can be downloaded again, so they must not be part of iCloud or
 * computer backups. The flag is set on the folder and covers everything inside it, files that
 * were downloaded before this change included.
 */
@OptIn(ExperimentalForeignApi::class)
private fun excludeFromBackupOnce(path: String) {
    if (downloadsExcludedFromBackup) return
    val excluded = NSURL.fileURLWithPath(path)
        .setResourceValue(true, forKey = NSURLIsExcludedFromBackupKey, error = null)
    if (excluded) downloadsExcludedFromBackup = true
}

@OptIn(ExperimentalForeignApi::class)
internal fun resolveDownloadsBaseDirectory(): DownloadsBaseDirectory {
    val bookmarkBase64 = DownloadsSettingsRepository.downloadLocationUri.value
    val resolvedUrl = bookmarkBase64?.let(::resolveDownloadLocationBookmark)
    val resolvedPath = resolvedUrl?.path
    return if (resolvedUrl != null && resolvedPath != null) {
        DownloadsBaseDirectory(resolvedPath, resolvedUrl)
    } else {
        DownloadsBaseDirectory(downloadsDirectoryPath(), null)
    }
}

internal fun <T> DownloadsBaseDirectory.withAccess(block: (String) -> T): T {
    val started = scopedUrl?.startAccessingSecurityScopedResource() ?: false
    try {
        return block(path)
    } finally {
        if (started) scopedUrl?.stopAccessingSecurityScopedResource()
    }
}

@OptIn(ExperimentalForeignApi::class)
internal fun removePathIfExists(path: String): Boolean {
    if (!NSFileManager.defaultManager.fileExistsAtPath(path)) return true
    return NSFileManager.defaultManager.removeItemAtPath(path, null)
}

internal fun fileExists(path: String): Boolean = NSFileManager.defaultManager.fileExistsAtPath(path)

@OptIn(ExperimentalForeignApi::class)
internal fun fileSizeOrNull(path: String): Long? {
    val attrs = NSFileManager.defaultManager.attributesOfItemAtPath(path, error = null)
    val value = attrs?.get("NSFileSize")
    return when (value) {
        is Long -> value
        is Number -> value.toLong()
        else -> null
    }
}

/** Free space the system is willing to give for user-initiated work, in the downloads folder. */
@OptIn(ExperimentalForeignApi::class)
internal fun availableStorageBytes(): Long? = runCatching {
    resolveDownloadsBaseDirectory().withAccess { directory ->
        val values = NSURL.fileURLWithPath(directory)
            .resourceValuesForKeys(listOf(NSURLVolumeAvailableCapacityForImportantUsageKey), null)
        (values?.get(NSURLVolumeAvailableCapacityForImportantUsageKey) as? NSNumber)?.longLongValue
    }
}.getOrNull()?.takeIf { it > 0L }

private fun String.toLocalPath(): String? {
    val value = trim()
    if (value.startsWith("file:")) {
        return NSURL(string = value).path ?: value.removePrefix("file://")
    }
    return value.takeIf { it.isNotBlank() }
}

// ---------------------------------------------------------------------- resume data

@OptIn(ExperimentalForeignApi::class)
private fun resumeDataDirectoryPath(): String {
    val path = "${NSHomeDirectory().trimEnd('/')}/Library/Application Support/nuvio_download_resume"
    NSFileManager.defaultManager.createDirectoryAtPath(
        path = path,
        withIntermediateDirectories = true,
        attributes = null,
        error = null,
    )
    return path
}

internal fun mobileDataAllowed(): Boolean {
    DownloadsSettingsRepository.ensureLoaded()
    return DownloadsSettingsRepository.allowMobileDataDownloads.value
}

// Resume data keeps the request it was created with, including its cellular rule, so it is
// filed by that rule. Wi-Fi-only data is always safe to reuse; cellular data only while allowed.
private fun resumeDataPath(fileName: String, cellular: Boolean): String =
    "${resumeDataDirectoryPath()}/$fileName${if (cellular) "" else ".wifi"}.resumedata"

internal fun removeResumeData(fileName: String) {
    removePathIfExists(resumeDataPath(fileName, cellular = true))
    removePathIfExists(resumeDataPath(fileName, cellular = false))
}

@OptIn(ExperimentalForeignApi::class)
internal fun writeResumeData(fileName: String, data: NSData, cellular: Boolean) {
    // Written to a temporary file and renamed, so an interrupted write never replaces good data.
    val target = resumeDataPath(fileName, cellular)
    if (data.writeToFile(target, atomically = true)) {
        removePathIfExists(resumeDataPath(fileName, !cellular))
    } else {
        InAppLogger.warn(TAG, "could not save resume data for ${fileName.substringAfterLast('_')}")
    }
}

/**
 * Fork (firefountain): returns the saved resume data WITHOUT deleting it. Upstream deleted it before
 * the resumed task had produced a single byte, so any failure (or the app being killed) right after
 * resuming lost the progress for good. It is now deleted once the resumed task receives data.
 */
@OptIn(ExperimentalForeignApi::class)
internal fun peekResumeData(fileName: String): Pair<NSData, Boolean>? {
    val candidates = if (mobileDataAllowed()) listOf(true, false) else listOf(false)
    return candidates.firstNotNullOfOrNull { cellular ->
        val path = resumeDataPath(fileName, cellular)
        val data = NSData.dataWithContentsOfFile(path) ?: return@firstNotNullOfOrNull null
        if (!isPlausibleResumeData(data)) {
            InAppLogger.warn(TAG, "discarding corrupt resume data for ${fileName.substringAfterLast('_')}")
            removePathIfExists(path)
            return@firstNotNullOfOrNull null
        }
        data to cellular
    }
}

// ---------------------------------------------------------------------- legacy (in-process) downloads

private val legacyRetryPolicy = DownloadRetryPolicy()

internal class LegacyAttemptFailure(val kind: DownloadFailureKind, message: String) : IllegalStateException(message)

@OptIn(ExperimentalForeignApi::class)
private fun startLegacyDownload(
    request: DownloadPlatformRequest,
    onProgress: (downloadedBytes: Long, totalBytes: Long?) -> Unit,
    onSuccess: (localFileUri: String, totalBytes: Long?) -> Unit,
    onFailure: (message: String) -> Unit,
): DownloadsTaskHandle {
    val job = SupervisorJob()
    val scope = CoroutineScope(job + Dispatchers.Default)
    val downloadId = request.item.id
    val handle = LegacyDownloadsTaskHandle(downloadId, job)

    scope.launch {
        val base = resolveDownloadsBaseDirectory()
        val scopedStarted = base.scopedUrl?.startAccessingSecurityScopedResource() ?: false
        val destinationPath = "${base.path}/${request.destinationFileName}"
        val tempPath = "$destinationPath.part"

        try {
            // Make sure no background-session transfer for the same download keeps running.
            onMainThread { IosBackgroundDownloads.cancel(downloadId) }
            removeResumeData(request.destinationFileName)
            val now = DownloadsClock.nowEpochMs()
            val record = IosTransferJournal.load(downloadId)?.takeIf { it.fileName == request.destinationFileName }
                ?: IosTransferRecord(downloadId, request.destinationFileName, createdAtEpochMs = now, updatedAtEpochMs = now)
            IosTransferJournal.save(record.copy(mode = IosTransferRecord.MODE_LEGACY, state = JournalState.Active.name, updatedAtEpochMs = now))

            if (fileExists(destinationPath) && !fileExists(tempPath)) {
                // Finalised before the process stopped, but the list never heard about it.
                val uri = NSURL.fileURLWithPath(destinationPath).absoluteString ?: "file://$destinationPath"
                onSuccess(uri, fileSizeOrNull(destinationPath))
                return@launch
            }

            var attempt = 0
            var restartReason: String? = null
            // The URL can differ per attempt: for a torrent the engine hands out a fresh local
            // stream URL every time it is opened, so the loop takes the request to use.
            suspend fun runAttempts(effectiveRequest: DownloadPlatformRequest) {
                while (true) {
                    val partialBytes = fileSizeOrNull(tempPath)?.coerceAtLeast(0L) ?: 0L
                    val validators = IosTransferJournal.load(downloadId)?.validators
                    if (partialBytes > 0L && validators?.canValidateResume != true) {
                        restartReason = "the partial file cannot be verified against the server"
                        InAppLogger.warn(TAG, "$downloadId: $restartReason; starting from the beginning")
                        removePathIfExists(tempPath)
                        reportTransfer(downloadId) { it.copy(restartReason = restartReason) }
                    }
                    val resumeFrom = fileSizeOrNull(tempPath)?.coerceAtLeast(0L) ?: 0L
                    reportPhase(downloadId, if (resumeFrom > 0L) DownloadPhase.Resuming else DownloadPhase.Starting)
                    val outcome = runCatching {
                        performLegacyDownloadRequest(
                            downloadId = downloadId,
                            request = effectiveRequest,
                            resumeFromBytes = resumeFrom,
                            validators = validators.takeIf { resumeFrom > 0L },
                            tempPath = tempPath,
                            handle = handle,
                            onProgress = onProgress,
                        )
                    }
                    val result = outcome.getOrNull()
                    val httpFailure = (result?.decision as? RangeResumeDecision.HttpFailure)?.let { failure ->
                        val kind = DownloadFailureClassifier.fromHttpStatus(failure.statusCode) ?: DownloadFailureKind.Unknown
                        LegacyAttemptFailure(kind, getString(Res.string.network_request_failed_http, failure.statusCode))
                    }
                    if (result != null && httpFailure == null) {
                        when (val decision = result.decision) {
                            is RangeResumeDecision.Discard -> {
                                removePathIfExists(tempPath)
                                restartReason = decision.reason
                                InAppLogger.warn(TAG, "$downloadId: ${decision.reason}; starting from the beginning")
                                reportTransfer(downloadId) { it.copy(restartReason = decision.reason) }
                                attempt += 1
                                if (attempt > legacyRetryPolicy.maxAttempts) error(decision.reason)
                                continue
                            }
                            is RangeResumeDecision.HttpFailure -> Unit // handled below with the retry policy
                            is RangeResumeDecision.ReplaceWithFullBody -> if (resumeFrom > 0L) {
                                restartReason = decision.reason
                                reportTransfer(downloadId) { it.copy(restartReason = decision.reason) }
                            }
                            RangeResumeDecision.Append, RangeResumeDecision.AlreadyComplete -> Unit
                        }
                        break
                    }
                    val error = httpFailure ?: outcome.exceptionOrNull()!!
                    if (error is CancellationException) throw error
                    val kind = (error as? LegacyAttemptFailure)?.kind ?: DownloadFailureKind.Unknown
                    attempt += 1
                    if (!legacyRetryPolicy.shouldRetry(attempt, kind)) throw error
                    val wait = legacyRetryPolicy.delayMs(attempt)
                    InAppLogger.warn(TAG, "$downloadId legacy attempt failed (${error.message}); retry $attempt in ${wait / 1000}s")
                    reportTransfer(downloadId) {
                        it.copy(
                            phase = DownloadPhase.Retrying.name,
                            retryAttempt = attempt,
                            maxRetryAttempts = legacyRetryPolicy.maxAttempts,
                            nextRetryAtEpochMs = DownloadsClock.nowEpochMs() + wait,
                            lastError = error.message,
                        )
                    }
                    delay(wait)
                }
            }

            val torrentSource = request.item.torrentSource
            if (torrentSource == null) {
                runAttempts(request)
            } else {
                transferFromTorrentStream(
                    item = request.item,
                    source = torrentSource,
                    partialBytes = { fileSizeOrNull(tempPath) ?: 0L },
                ) { streamUrl ->
                    runAttempts(DownloadPlatformRequest(request.item.copy(sourceUrl = streamUrl, sourceHeaders = emptyMap())))
                }
            }

            removePathIfExists(destinationPath)
            if (!moveOrCopy(tempPath, destinationPath)) {
                error(getString(Res.string.downloads_error_finalize_file_failed))
            }
            val finalSize = fileSizeOrNull(destinationPath)
            val localFileUri = NSURL.fileURLWithPath(destinationPath).absoluteString ?: "file://$destinationPath"
            IosTransferJournal.update(downloadId) {
                it.copy(state = JournalState.Completed.name, localFileUri = localFileUri, bytesReceived = finalSize ?: 0L)
            }
            if (restartReason != null) reportTransfer(downloadId) { it.copy(restartReason = restartReason) }
            onSuccess(localFileUri, finalSize)
        } catch (_: CancellationException) {
            handle.cancelNativeTask()
            IosTransferJournal.update(downloadId) { it.copy(state = JournalState.Paused.name) }
        } catch (error: Throwable) {
            InAppLogger.warn(TAG, "legacy download $downloadId failed: ${error.message}")
            IosTransferJournal.update(downloadId) { it.copy(state = JournalState.Failed.name, lastError = error.message) }
            onFailure(error.message ?: getString(Res.string.download_failed))
        } finally {
            if (scopedStarted) base.scopedUrl?.stopAccessingSecurityScopedResource()
        }
    }

    return handle
}

private class LegacyDownloadsTaskHandle(
    private val downloadId: String,
    private val job: Job,
) : DownloadsTaskHandle {
    private var task: NSURLSessionTask? = null
    private var session: NSURLSession? = null

    fun attach(task: NSURLSessionTask, session: NSURLSession) {
        this.task = task
        this.session = session
    }

    override fun cancel() {
        cancelDownloadSubtitles(downloadId)
        cancelNativeTask()
        job.cancel()
    }

    fun cancelNativeTask() {
        task?.cancel()
        session?.invalidateAndCancel()
        task = null
        session = null
    }
}

internal data class LegacyDownloadResult(
    val statusCode: Int,
    val decision: RangeResumeDecision,
)

@OptIn(ExperimentalForeignApi::class)
internal class LegacyDownloadDelegate(
    private val downloadId: String,
    private val resumeFromBytes: Long,
    private val storedValidators: ResourceValidators?,
    private val tempPath: String,
    private val onProgress: (downloadedBytes: Long, totalBytes: Long?) -> Unit,
) : NSObject(), NSURLSessionDataDelegateProtocol {
    private val completion = CompletableDeferred<LegacyDownloadResult>()
    private var result: LegacyDownloadResult? = null
    private var fileError: Throwable? = null
    private var outputFile: CPointer<FILE>? = null
    private var startingBytesForResponse = 0L
    private var bytesWrittenForResponse = 0L
    private var totalBytesForResponse: Long? = null
    /** Whole-file size as Content-Range states it; Content-Length only covers the chunk. */
    private var rangeTotalBytes: Long? = null
    /** False for a response whose body we refuse (416, HTTP error, changed file). */
    private var writingBody = false
    private var lastProgressTimestampSeconds = 0.0

    suspend fun awaitCompletion(): LegacyDownloadResult = completion.await()

    override fun URLSession(
        session: NSURLSession,
        dataTask: NSURLSessionDataTask,
        didReceiveResponse: NSURLResponse,
        completionHandler: (Long) -> Unit,
    ) {
        val http = didReceiveResponse as? NSHTTPURLResponse
        val statusCode = http?.statusCode?.toInt() ?: 200
        val etag = http?.valueForHTTPHeaderField("ETag")
        val lastModified = http?.valueForHTTPHeaderField("Last-Modified")
        val contentRange = http?.valueForHTTPHeaderField("Content-Range")
        val contentLength = http?.valueForHTTPHeaderField("Content-Length")?.toLongOrNull()?.takeIf { it > 0L }

        val decision = if (resumeFromBytes > 0L) {
            RangeResumeValidator.decide(resumeFromBytes, statusCode, contentRange, etag, lastModified, storedValidators)
        } else if (statusCode in 200..299) {
            RangeResumeDecision.ReplaceWithFullBody("full response")
        } else {
            RangeResumeDecision.HttpFailure(statusCode)
        }
        result = LegacyDownloadResult(statusCode, decision)

        val append = decision == RangeResumeDecision.Append
        if (decision is RangeResumeDecision.ReplaceWithFullBody || append) {
            startingBytesForResponse = if (append) resumeFromBytes else 0L
            bytesWrittenForResponse = 0L
            rangeTotalBytes = ContentRange.parse(contentRange)?.total
            totalBytesForResponse = rangeTotalBytes
                ?: contentLength?.let { startingBytesForResponse + it }
            if (!append) {
                // Validators for this exact response, so a later resume can prove it is the same file.
                val validators = ResourceValidators(etag, lastModified, totalBytesForResponse)
                val acceptRanges = http?.valueForHTTPHeaderField("Accept-Ranges")
                val resumable = RangeResumeValidator.supportsResume(statusCode, acceptRanges)
                IosTransferJournal.update(downloadId) {
                    it.copy(validators = validators, totalBytes = totalBytesForResponse, resumeSupported = resumable)
                }
                reportTransfer(downloadId) { it.copy(resumeSupported = resumable) }
                if (!resumable) InAppLogger.warn(TAG, "$downloadId: server does not advertise resumable transfers")
            }
            outputFile = fopen(tempPath, if (append) "ab" else "wb") ?: run {
                fileError = IllegalStateException(runBlocking { getString(Res.string.downloads_error_open_partial_file_failed) })
                null
            }
            writingBody = outputFile != null
            reportPhase(downloadId, DownloadPhase.Downloading)
            reportProgress(startingBytesForResponse, totalBytesForResponse, force = true)
            completionHandler(1L) // allow
        } else {
            // Discard / 416 / HTTP error: do not write the body into the partial file.
            completionHandler(0L) // cancel
        }
    }

    override fun URLSession(
        session: NSURLSession,
        dataTask: NSURLSessionDataTask,
        didReceiveData: NSData,
    ) {
        if (fileError != null) return
        // A refused response (416, an HTTP error, a changed file) is cancelled, but iOS can still
        // hand over bytes it had already buffered. Dropping them keeps the status as the outcome
        // instead of turning it into a file error, which would never be retried.
        if (!writingBody) return

        val file = outputFile ?: run {
            fileError = IllegalStateException(runBlocking { getString(Res.string.downloads_error_partial_file_not_open) })
            return
        }

        val bytesToWrite = didReceiveData.length.toLong()
        val wrote = fwrite(
            didReceiveData.bytes,
            1.convert(),
            bytesToWrite.convert(),
            file,
        ).toLong()
        if (wrote != bytesToWrite) {
            fileError = IllegalStateException(runBlocking { getString(Res.string.downloads_error_write_partial_file_failed) })
            return
        }

        bytesWrittenForResponse += bytesToWrite
        reportProgress(
            downloadedBytes = startingBytesForResponse + bytesWrittenForResponse,
            totalBytes = totalBytesForResponse,
        )
    }

    override fun URLSession(
        session: NSURLSession,
        task: NSURLSessionTask,
        didCompleteWithError: NSError?,
    ) {
        closeOutputFile()
        val decided = result
        val error = didCompleteWithError
        // We cancel the task ourselves for responses we refuse; that is a decision, not a failure.
        if (error != null && !(decided != null && decided.decision !is RangeResumeDecision.Append &&
                decided.decision !is RangeResumeDecision.ReplaceWithFullBody)
        ) {
            val kind = if (error.domain == NSURLErrorDomain) DownloadFailureClassifier.fromUrlError(error.code) else DownloadFailureKind.Unknown
            completion.completeExceptionally(LegacyAttemptFailure(kind, error.localizedDescription))
            return
        }

        fileError?.let {
            completion.completeExceptionally(LegacyAttemptFailure(DownloadFailureKind.FileSystem, it.message ?: "file error"))
            return
        }

        // A body that stops short of what the response promised must not count as finished: the
        // partial file is kept and the retry resumes from it. (Upstream audit of resumed iOS
        // downloads completing while incomplete, ported onto this engine.)
        val written = startingBytesForResponse + bytesWrittenForResponse
        if (decided?.decision == RangeResumeDecision.Append) {
            // Content-Length covers this chunk only, so the whole-file size has to come from
            // Content-Range. Without it the file cannot be shown to be complete.
            val expected = rangeTotalBytes
            if (expected == null) {
                completion.completeExceptionally(
                    LegacyAttemptFailure(
                        DownloadFailureKind.Network,
                        "the resumed response did not say how large the file is, so it cannot be verified",
                    ),
                )
                return
            }
            if (written < expected) {
                completion.completeExceptionally(
                    LegacyAttemptFailure(DownloadFailureKind.Network, "incomplete response: $written of $expected bytes"),
                )
                return
            }
        } else if (decided?.decision is RangeResumeDecision.ReplaceWithFullBody) {
            val expected = totalBytesForResponse
            if (expected != null && written < expected) {
                completion.completeExceptionally(
                    LegacyAttemptFailure(DownloadFailureKind.Network, "incomplete response: $written of $expected bytes"),
                )
                return
            }
        }

        completion.complete(decided ?: LegacyDownloadResult(200, RangeResumeDecision.ReplaceWithFullBody("full response")))
    }

    private fun closeOutputFile() {
        outputFile?.let { file ->
            fflush(file)
            fclose(file)
        }
        outputFile = null
    }

    /** Time-based throttle only: at most two updates a second, however fast the connection is. */
    private fun reportProgress(downloadedBytes: Long, totalBytes: Long?, force: Boolean = false) {
        val normalized = downloadedBytes.coerceAtLeast(0L)
        val now = NSDate().timeIntervalSince1970
        val reachedEnd = totalBytes != null && normalized >= totalBytes
        if (!force && !reachedEnd && now - lastProgressTimestampSeconds < PROGRESS_MIN_INTERVAL_SECONDS) return
        lastProgressTimestampSeconds = now
        onProgress(normalized, totalBytes)
    }
}

@OptIn(ExperimentalForeignApi::class)
private suspend fun performLegacyDownloadRequest(
    downloadId: String,
    request: DownloadPlatformRequest,
    resumeFromBytes: Long,
    validators: ResourceValidators?,
    tempPath: String,
    handle: LegacyDownloadsTaskHandle,
    onProgress: (downloadedBytes: Long, totalBytes: Long?) -> Unit,
): LegacyDownloadResult {
    val requestTimeoutSeconds = if (request.item.torrentSource != null) {
        TORRENT_DOWNLOAD_REQUEST_TIMEOUT_SECONDS
    } else {
        LEGACY_DOWNLOAD_REQUEST_TIMEOUT_SECONDS
    }
    val nativeRequest = buildDownloadRequest(request, resumeFromBytes.takeIf { it > 0L }, validators?.ifRangeValue())
    nativeRequest.setTimeoutInterval(requestTimeoutSeconds)

    val delegate = LegacyDownloadDelegate(
        downloadId = downloadId,
        resumeFromBytes = resumeFromBytes,
        storedValidators = validators,
        tempPath = tempPath,
        onProgress = onProgress,
    )
    val configuration = NSURLSessionConfiguration.defaultSessionConfiguration().apply {
        timeoutIntervalForRequest = requestTimeoutSeconds
        timeoutIntervalForResource = DOWNLOAD_RESOURCE_TIMEOUT_SECONDS
        waitsForConnectivity = true
    }
    val session = NSURLSession.sessionWithConfiguration(
        configuration = configuration,
        delegate = delegate,
        delegateQueue = NSOperationQueue().apply { maxConcurrentOperationCount = 1 },
    )
    val task = session.dataTaskWithRequest(nativeRequest)

    handle.attach(task, session)
    onProgress(resumeFromBytes.coerceAtLeast(0L), null)
    task.resume()

    return try {
        delegate.awaitCompletion()
    } finally {
        session.finishTasksAndInvalidate()
    }
}
