package com.nuvio.app.features.downloads

import com.nuvio.app.core.logging.InAppLogger
import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.get
import kotlinx.cinterop.reinterpret
import kotlinx.coroutines.runBlocking
import nuvio.composeapp.generated.resources.Res
import nuvio.composeapp.generated.resources.downloads_error_finalize_file_failed
import org.jetbrains.compose.resources.getString
import platform.Foundation.NSData
import platform.Foundation.NSDate
import platform.Foundation.NSError
import platform.Foundation.NSHTTPURLResponse
import platform.Foundation.NSMutableURLRequest
import platform.Foundation.NSNotificationCenter
import platform.Foundation.NSNumber
import platform.Foundation.NSOperationQueue
import platform.Foundation.NSURL
import platform.Foundation.NSURLErrorBackgroundTaskCancelledReasonKey
import platform.Foundation.NSURLErrorDomain
import platform.Foundation.NSURLRequestReloadIgnoringLocalCacheData
import platform.Foundation.NSURLSession
import platform.Foundation.NSURLSessionConfiguration
import platform.Foundation.NSURLSessionDownloadDelegateProtocol
import platform.Foundation.NSURLSessionDownloadTask
import platform.Foundation.NSURLSessionDownloadTaskResumeData
import platform.Foundation.NSURLSessionTask
import platform.Foundation.NSURLSessionTaskStateRunning
import platform.Foundation.NSURLSessionTaskStateSuspended
import platform.Foundation.setHTTPMethod
import platform.Foundation.setValue
import platform.Foundation.timeIntervalSince1970
import platform.Foundation.valueForHTTPHeaderField
import platform.UIKit.UIApplicationDidBecomeActiveNotification
import platform.darwin.DISPATCH_TIME_NOW
import platform.darwin.NSObject
import platform.darwin.dispatch_after
import platform.darwin.dispatch_async
import platform.darwin.dispatch_get_main_queue
import platform.darwin.dispatch_time

// Fork (firefountain): background URLSession coordinator.
//
// What changed compared with upstream, and why (see fork-docs/DOWNLOADS.md):
//  * Every transfer gets a journal record before its task starts, so a file that finishes while the
//    app is not running is finalised from the journal instead of being deleted.
//  * At launch the session is recreated immediately and its tasks are enumerated before anything
//    new is started: live tasks are adopted (no duplicate transfers), orphans and duplicates left
//    by older builds are cancelled.
//  * Resume data is only deleted once the resumed task has actually received bytes, failed resumes
//    are retried with backoff instead of restarting from zero, and a restart from zero is always
//    reported with its reason.
//  * All in-memory state is confined to the main thread; delegate callbacks do their file work
//    synchronously (the system deletes the temporary file when the callback returns) and then
//    hand over to the main thread.

private const val TAG = "Downloads/iOS"
private const val DOWNLOAD_RESOURCE_TIMEOUT_SECONDS = 24.0 * 60.0 * 60.0
internal const val PROGRESS_MIN_INTERVAL_SECONDS = 0.5
private const val STORAGE_SAFETY_MARGIN_BYTES = 200L * 1024L * 1024L
private const val MAX_RESUME_DATA_ATTEMPTS = 3
/** Completed journal records only bridge "finished while not running" until the list catches up. */
private const val JOURNAL_COMPLETED_RETENTION_MS = 60L * 24L * 60L * 60L * 1000L

internal class DownloadCallbacks(
    val onProgress: (downloadedBytes: Long, totalBytes: Long?) -> Unit,
    val onSuccess: (localFileUri: String, totalBytes: Long?) -> Unit,
    val onFailure: (message: String) -> Unit,
)

private enum class TransferOrigin { Fresh, ResumeData, Adopted, RangeResume }

/** Main-thread only. */
private class ActiveTransfer(
    val downloadId: String,
    val fileName: String,
    val request: DownloadPlatformRequest?,
    val task: NSURLSessionDownloadTask,
    var callbacks: DownloadCallbacks?,
    val allowsCellular: Boolean,
    val origin: TransferOrigin,
    var deliberatelyCancelled: Boolean = false,
    var receivedBytes: Boolean = false,
)

private class PendingPause(val fileName: String) {
    var discard: Boolean = false
    var deferredStart: (() -> Unit)? = null
}

private class ScheduledRetry(
    val request: DownloadPlatformRequest,
    val callbacks: DownloadCallbacks?,
    val dueAtEpochMs: Long,
)

/** Response details captured on the delegate queue for the main thread. */
private class ResponseInfo(
    val statusCode: Int,
    val acceptRanges: String?,
    val validators: ResourceValidators,
)

private sealed interface FinishOutcome {
    class Completed(val localFileUri: String, val sizeBytes: Long?, val restartReason: String?) : FinishOutcome
    class HttpFailure(val statusCode: Int) : FinishOutcome
    class Discarded(val reason: String) : FinishOutcome
    data object FinalizeFailed : FinishOutcome
    data object Untracked : FinishOutcome
}

internal fun onMainThread(block: () -> Unit) {
    dispatch_async(dispatch_get_main_queue()) { block() }
}

internal val IosBackgroundDownloads: IosBackgroundDownloadsImpl by lazy { IosBackgroundDownloadsImpl() }

@OptIn(ExperimentalForeignApi::class)
internal class IosBackgroundDownloadsImpl : NSObject(), NSURLSessionDownloadDelegateProtocol {
    private val retryPolicy = DownloadRetryPolicy()

    // ---- main thread state ----
    private var session: NSURLSession? = null
    private val active = mutableMapOf<String, ActiveTransfer>()
    private val pendingPauses = mutableMapOf<String, PendingPause>()
    private val scheduledRetries = mutableMapOf<String, ScheduledRetry>()
    private val retryAttempts = mutableMapOf<String, Int>()
    /** Native tasks found at launch that no download has claimed yet. */
    private val liveTasks = mutableMapOf<String, NSURLSessionDownloadTask>()
    /** Status of each restored download, used to pause native tasks the user had paused. */
    private val desiredStatus = mutableMapOf<String, DownloadStatus>()
    private var enumeration = Enumeration.NotStarted
    /** Starts requested before the launch reconciliation finished, by download id. */
    private val deferredStarts = linkedMapOf<String, () -> Unit>()
    private var observingForeground = false

    private enum class Enumeration { NotStarted, Running, Done }

    // ---- delegate queue state (serial queue, never touched elsewhere) ----
    private val progressDispatchedAt = mutableMapOf<ULong, Double>()

    fun ensureSessionCreated(): NSURLSession {
        session?.let { return it }
        val configuration = NSURLSessionConfiguration.backgroundSessionConfigurationWithIdentifier(
            DOWNLOAD_SESSION_IDENTIFIER,
        ).apply {
            timeoutIntervalForResource = DOWNLOAD_RESOURCE_TIMEOUT_SECONDS
            allowsCellularAccess = true // Each request carries the Wi-Fi-only rule; the session is created once.
            sessionSendsLaunchEvents = true
            // Transfers the user starts must not wait for "optimal" conditions. (Tasks created while
            // the app is in the background are still scheduled at the system's discretion; iOS
            // enforces that and it cannot be overridden.)
            discretionary = false
        }
        val created = NSURLSession.sessionWithConfiguration(
            configuration = configuration,
            delegate = this,
            delegateQueue = NSOperationQueue().apply { maxConcurrentOperationCount = 1 },
        )
        session = created
        return created
    }

    /**
     * Called at app launch (and on background relaunch): reconnects to the background session and
     * reconciles its tasks before anything new is started.
     */
    fun bootstrap() {
        observeForeground()
        ensureEnumerated()
    }

    private fun observeForeground() {
        if (observingForeground) return
        observingForeground = true
        NSNotificationCenter.defaultCenter.addObserverForName(
            name = UIApplicationDidBecomeActiveNotification,
            `object` = null,
            queue = NSOperationQueue.mainQueue,
        ) { _ -> fireDueRetries() }
    }

    private fun ensureEnumerated() {
        if (enumeration != Enumeration.NotStarted) return
        enumeration = Enumeration.Running
        ensureSessionCreated().getAllTasksWithCompletionHandler { tasks ->
            val downloadTasks = tasks.orEmpty().filterIsInstance<NSURLSessionDownloadTask>()
            onMainThread { onTasksEnumerated(downloadTasks) }
        }
    }

    private fun onTasksEnumerated(tasks: List<NSURLSessionDownloadTask>) {
        val journal = IosTransferJournal.all().associateBy { it.downloadId }
        val snapshots = tasks.mapNotNull { task ->
            val id = task.taskDescription ?: return@mapNotNull null
            task to NativeTaskSnapshot(
                downloadId = id,
                taskIdentifier = task.taskIdentifier.toLong(),
                isLive = task.isLive(),
                bytesReceived = task.countOfBytesReceived,
                bytesExpected = task.countOfBytesExpectedToReceive.takeIf { it > 0L },
            )
        }
        val knownIds = journal.values.filter { it.journalState != JournalState.Completed }.map { it.downloadId }.toSet()
        val toCancel = DownloadStartPlanner.tasksToCancel(snapshots.map { it.second }, knownIds).toSet()
        var adopted = 0
        snapshots.forEach { (task, snapshot) ->
            when {
                snapshot in toCancel -> {
                    InAppLogger.info(TAG, "cancelling orphan or duplicate native task ${snapshot.taskIdentifier} for ${snapshot.downloadId}")
                    task.cancel()
                }
                snapshot.isLive -> {
                    liveTasks[snapshot.downloadId] = task
                    adopted += 1
                    IosTransferJournal.update(snapshot.downloadId) { it.copy(taskIdentifier = snapshot.taskIdentifier) }
                }
            }
        }
        InAppLogger.info(
            TAG,
            "background session reconnected: ${tasks.size} native task(s), $adopted live, ${toCancel.size} cancelled, ${journal.size} journal record(s)",
        )
        enumeration = Enumeration.Done
        desiredStatus.forEach { (id, status) -> applyDesiredStatus(id, status) }
        val starts = deferredStarts.values.toList()
        deferredStarts.clear()
        starts.forEach { it() }
        IosDownloadQuarantine.prune()
        pruneOldJournalRecords(journal.values)
    }

    /** Records how the download list sees a download; pauses native work the user had paused. */
    fun noteRestoredStatus(downloadId: String, status: DownloadStatus) {
        desiredStatus[downloadId] = status
        if (enumeration == Enumeration.Done) applyDesiredStatus(downloadId, status)
    }

    private fun applyDesiredStatus(downloadId: String, status: DownloadStatus) {
        if (status == DownloadStatus.Downloading || status == DownloadStatus.Queued) return
        val task = liveTasks.remove(downloadId) ?: return
        val record = IosTransferJournal.load(downloadId) ?: run { task.cancel(); return }
        InAppLogger.info(TAG, "pausing native task for $downloadId, which the download list has as $status")
        task.cancelByProducingResumeData { data ->
            onMainThread {
                if (data != null) writeResumeData(record.fileName, data, record.allowsCellular)
                IosTransferJournal.update(downloadId) { it.copy(state = JournalState.Paused.name) }
            }
        }
    }

    private fun pruneOldJournalRecords(records: Collection<IosTransferRecord>) {
        val cutoff = DownloadsClock.nowEpochMs() - JOURNAL_COMPLETED_RETENTION_MS
        records
            .filter { it.journalState == JournalState.Completed && it.updatedAtEpochMs < cutoff }
            .forEach { IosTransferJournal.delete(it.downloadId) }
    }

    // ------------------------------------------------------------------ start / adopt / resume

    fun start(downloadId: String, request: DownloadPlatformRequest, callbacks: DownloadCallbacks?) {
        ensureEnumerated()
        if (enumeration != Enumeration.Done) {
            deferredStarts[downloadId] = { start(downloadId, request, callbacks) }
            return
        }
        active[downloadId]?.let { existing ->
            existing.callbacks = callbacks ?: existing.callbacks
            return
        }
        pendingPauses[downloadId]?.let { pending ->
            pending.deferredStart = { start(downloadId, request, callbacks) }
            return
        }
        scheduledRetries.remove(downloadId)

        val fileName = request.destinationFileName
        resolveDownloadsBaseDirectory().withAccess { directory ->
            val destinationPath = "$directory/$fileName"
            val partPath = "$destinationPath.part"
            if (!fileExists(destinationPath) && IosDownloadQuarantine.restoreInto(downloadId, destinationPath)) {
                InAppLogger.info(TAG, "$downloadId: recovered a finished file that had arrived without a journal record")
            }
            val record = IosTransferJournal.load(downloadId)?.takeIf { it.fileName == fileName }
            val liveTask = liveTasks[downloadId]
            val resumeData = peekResumeData(fileName)?.takeIf { (record?.resumeDataAttempts() ?: 0) < MAX_RESUME_DATA_ATTEMPTS }
            val partBytes = fileSizeOrNull(partPath) ?: 0L
            val plan = DownloadStartPlanner.plan(
                nativeTask = liveTask?.let {
                    NativeTaskSnapshot(downloadId, it.taskIdentifier.toLong(), it.isLive(), it.countOfBytesReceived, null)
                },
                journal = record?.snapshot(),
                finalFileExists = fileExists(destinationPath),
                hasResumeData = resumeData != null,
                partialFileBytes = partBytes,
                partialFileVerifiable = record?.validators?.canValidateResume == true,
            )
            InAppLogger.info(TAG, "start $downloadId: ${plan.describe()}")
            when (plan) {
                StartPlan.AlreadyCompleted -> completeFromDisk(downloadId, destinationPath, callbacks)
                is StartPlan.AdoptNativeTask -> adopt(downloadId, fileName, request, liveTask!!, record, callbacks)
                StartPlan.ResumeFromData -> resumeWithData(downloadId, request, resumeData!!, record, callbacks)
                is StartPlan.RangeResume -> startRequest(downloadId, request, callbacks, plan.offset, record, null)
                is StartPlan.StartFresh -> {
                    if (record?.resumeDataAttempts() ?: 0 >= MAX_RESUME_DATA_ATTEMPTS) removeResumeData(fileName)
                    val reason = if (plan.lostBytes > 0L) {
                        when {
                            (record?.resumeDataAttempts() ?: 0) >= MAX_RESUME_DATA_ATTEMPTS ->
                                "saved progress failed to resume $MAX_RESUME_DATA_ATTEMPTS times"
                            partBytes > 0L -> "the partial file could not be verified against the server"
                            record?.resumeSupported == false -> "the server does not support resuming"
                            else -> "no resumable progress was left (iOS may have discarded it)"
                        }
                    } else {
                        null
                    }
                    if (partBytes > 0L) removePathIfExists(partPath)
                    startRequest(downloadId, request, callbacks, 0L, record, reason)
                }
            }
        }
    }

    private fun completeFromDisk(downloadId: String, destinationPath: String, callbacks: DownloadCallbacks?) {
        val uri = NSURL.fileURLWithPath(destinationPath).absoluteString ?: "file://$destinationPath"
        val size = fileSizeOrNull(destinationPath)
        IosTransferJournal.update(downloadId) {
            it.copy(state = JournalState.Completed.name, localFileUri = uri, bytesReceived = size ?: it.bytesReceived)
        }
        InAppLogger.info(TAG, "$downloadId was already finalised on disk; marking it completed")
        onMainThread { callbacks?.onSuccess?.invoke(uri, size) }
    }

    private fun adopt(
        downloadId: String,
        fileName: String,
        request: DownloadPlatformRequest,
        task: NSURLSessionDownloadTask,
        record: IosTransferRecord?,
        callbacks: DownloadCallbacks?,
    ) {
        liveTasks.remove(downloadId)
        active[downloadId] = ActiveTransfer(
            downloadId = downloadId,
            fileName = fileName,
            request = request,
            task = task,
            callbacks = callbacks,
            allowsCellular = record?.allowsCellular ?: (task.originalRequest?.allowsCellularAccess ?: true),
            origin = TransferOrigin.Adopted,
            receivedBytes = task.countOfBytesReceived > 0L,
        )
        if (task.state == NSURLSessionTaskStateSuspended) task.resume()
        reportPhase(downloadId, DownloadPhase.Downloading)
    }

    private fun resumeWithData(
        downloadId: String,
        request: DownloadPlatformRequest,
        resumeData: Pair<NSData, Boolean>,
        record: IosTransferRecord?,
        callbacks: DownloadCallbacks?,
    ) {
        val (data, allowsCellular) = resumeData
        val now = DownloadsClock.nowEpochMs()
        // Counted before the task is created: if resuming this data ever crashes the process, the
        // counter stops it from being tried forever.
        val base = record ?: newRecord(downloadId, request.destinationFileName, allowsCellular, now)
        IosTransferJournal.save(
            base.copy(
                state = JournalState.Active.name,
                allowsCellular = allowsCellular,
                mode = IosTransferRecord.MODE_BACKGROUND,
                lastError = base.lastError,
                updatedAtEpochMs = now,
            ).withResumeDataAttempts(base.resumeDataAttempts() + 1),
        )
        val task = ensureSessionCreated().downloadTaskWithResumeData(data)
        task.taskDescription = downloadId
        IosTransferJournal.update(downloadId) { it.copy(taskIdentifier = task.taskIdentifier.toLong()) }
        active[downloadId] = ActiveTransfer(
            downloadId = downloadId,
            fileName = request.destinationFileName,
            request = request,
            task = task,
            callbacks = callbacks,
            allowsCellular = allowsCellular,
            origin = TransferOrigin.ResumeData,
        )
        reportPhase(downloadId, DownloadPhase.Resuming)
        if (record != null && record.bytesReceived > 0L) {
            callbacks?.onProgress?.invoke(record.bytesReceived, record.totalBytes)
        }
        task.resume()
    }

    private fun startRequest(
        downloadId: String,
        request: DownloadPlatformRequest,
        callbacks: DownloadCallbacks?,
        offset: Long,
        record: IosTransferRecord?,
        restartReason: String?,
    ) {
        val validators = record?.validators?.takeIf { offset > 0L }
        val nativeRequest = buildDownloadRequest(request, offset.takeIf { it > 0L }, validators?.ifRangeValue())
        val task = ensureSessionCreated().downloadTaskWithRequest(nativeRequest)
        task.taskDescription = downloadId
        val now = DownloadsClock.nowEpochMs()
        // The journal record must exist before the task can finish, or a completion delivered after a
        // relaunch could not be matched to its file.
        val base = record ?: newRecord(downloadId, request.destinationFileName, nativeRequest.allowsCellularAccess, now)
        IosTransferJournal.save(
            base.copy(
                taskIdentifier = task.taskIdentifier.toLong(),
                state = JournalState.Active.name,
                mode = IosTransferRecord.MODE_BACKGROUND,
                allowsCellular = nativeRequest.allowsCellularAccess,
                bytesReceived = offset,
                validators = validators,
                updatedAtEpochMs = now,
            ).withResumeDataAttempts(0),
        )
        active[downloadId] = ActiveTransfer(
            downloadId = downloadId,
            fileName = request.destinationFileName,
            request = request,
            task = task,
            callbacks = callbacks,
            allowsCellular = nativeRequest.allowsCellularAccess,
            origin = if (offset > 0L) TransferOrigin.RangeResume else TransferOrigin.Fresh,
        )
        if (restartReason != null) {
            InAppLogger.warn(TAG, "$downloadId restarts from the beginning: $restartReason")
        }
        reportTransfer(downloadId) {
            it.copy(
                phase = (if (offset > 0L) DownloadPhase.Resuming else DownloadPhase.Starting).name,
                restartReason = restartReason ?: it.restartReason,
                nextRetryAtEpochMs = null,
            )
        }
        callbacks?.onProgress?.invoke(offset, record?.totalBytes?.takeIf { offset > 0L })
        task.resume()
    }

    // ------------------------------------------------------------------ pause / cancel / discard

    /** Pause (or the first half of a delete): stop the task and keep its resume data. */
    fun cancel(downloadId: String) {
        deferredStarts.remove(downloadId)
        scheduledRetries.remove(downloadId)
        retryAttempts.remove(downloadId)
        val transfer = active.remove(downloadId)
        transfer?.deliberatelyCancelled = true
        val task = transfer?.task ?: liveTasks.remove(downloadId) ?: return
        val fileName = transfer?.fileName ?: IosTransferJournal.load(downloadId)?.fileName
        if (fileName == null) {
            task.cancel()
            return
        }
        val allowsCellular = transfer?.allowsCellular ?: mobileDataAllowed()
        val receivedBytes = transfer?.receivedBytes ?: (task.countOfBytesReceived > 0L)
        val pending = PendingPause(fileName)
        pendingPauses[downloadId] = pending
        task.cancelByProducingResumeData { resumeData ->
            onMainThread {
                if (pendingPauses[downloadId] === pending) pendingPauses.remove(downloadId)
                if (!pending.discard) {
                    if (resumeData != null) {
                        writeResumeData(fileName, resumeData, allowsCellular)
                        IosTransferJournal.update(downloadId) {
                            it.copy(state = JournalState.Paused.name, bytesReceived = task.countOfBytesReceived)
                        }
                    } else {
                        IosTransferJournal.update(downloadId) { it.copy(state = JournalState.Paused.name) }
                        if (receivedBytes) {
                            InAppLogger.warn(TAG, "$downloadId paused without resume data: the server does not support resuming")
                            reportTransfer(downloadId) { it.copy(resumeSupported = false) }
                        }
                    }
                }
                pending.deferredStart?.invoke()
            }
        }
    }

    /** Second half of a delete: forget everything about the transfer. */
    fun discard(fileName: String) {
        pendingPauses.values.filter { it.fileName == fileName }.forEach { it.discard = true }
        removeResumeData(fileName)
        val record = IosTransferJournal.findByFileName(fileName) ?: return
        val id = record.downloadId
        deferredStarts.remove(id)
        scheduledRetries.remove(id)
        retryAttempts.remove(id)
        liveTasks.remove(id)?.cancel()
        active.remove(id)?.let { transfer ->
            transfer.deliberatelyCancelled = true
            transfer.task.cancel()
        }
        IosTransferJournal.delete(id)
        IosDownloadQuarantine.remove(id)
    }

    // ------------------------------------------------------------------ retries

    private fun scheduleRetry(transfer: ActiveTransfer, attempt: Int, error: String) {
        val request = transfer.request ?: return fail(transfer, error)
        val id = transfer.downloadId
        val delay = retryPolicy.delayMs(attempt)
        val due = DownloadsClock.nowEpochMs() + delay
        retryAttempts[id] = attempt
        scheduledRetries[id] = ScheduledRetry(request, transfer.callbacks, due)
        IosTransferJournal.update(id) { it.copy(state = JournalState.Interrupted.name, retryCount = attempt, lastError = error) }
        InAppLogger.warn(TAG, "$id interrupted ($error); retry $attempt/${retryPolicy.maxAttempts} in ${delay / 1000}s")
        reportTransfer(id) {
            it.copy(
                phase = DownloadPhase.Retrying.name,
                retryAttempt = attempt,
                maxRetryAttempts = retryPolicy.maxAttempts,
                nextRetryAtEpochMs = due,
                lastError = error,
            )
        }
        dispatch_after(dispatch_time(DISPATCH_TIME_NOW, delay * 1_000_000L), dispatch_get_main_queue()) {
            fireRetry(id, due)
        }
    }

    private fun fireRetry(downloadId: String, due: Long) {
        val retry = scheduledRetries[downloadId] ?: return
        if (retry.dueAtEpochMs != due) return
        scheduledRetries.remove(downloadId)
        start(downloadId, retry.request, retry.callbacks)
    }

    /** Timers do not run while the app is suspended; catch up when it comes back. */
    private fun fireDueRetries() {
        val now = DownloadsClock.nowEpochMs()
        scheduledRetries.filterValues { it.dueAtEpochMs <= now }.forEach { (id, retry) -> fireRetry(id, retry.dueAtEpochMs) }
    }

    private fun fail(transfer: ActiveTransfer, message: String) {
        val id = transfer.downloadId
        active.remove(id)
        retryAttempts.remove(id)
        IosTransferJournal.update(id) { it.copy(state = JournalState.Failed.name, lastError = message) }
        InAppLogger.warn(TAG, "$id failed: $message")
        transfer.callbacks?.onFailure?.invoke(message)
    }

    // ------------------------------------------------------------------ delegate (delegate queue)

    override fun URLSession(
        session: NSURLSession,
        downloadTask: NSURLSessionDownloadTask,
        didResumeAtOffset: Long,
        expectedTotalBytes: Long,
    ) {
        val offset = didResumeAtOffset
        val total = expectedTotalBytes.takeIf { it > 0L }
        onMainThread {
            val transfer = activeFor(downloadTask) ?: return@onMainThread
            val record = IosTransferJournal.load(transfer.downloadId)
            if (offset == 0L && (record?.bytesReceived ?: 0L) > 0L) {
                val reason = "the server did not accept the resume request (the file may have changed)"
                InAppLogger.warn(TAG, "${transfer.downloadId} restarted from the beginning: $reason")
                reportTransfer(transfer.downloadId) { it.copy(restartReason = reason) }
            }
            transfer.callbacks?.onProgress?.invoke(offset, total)
        }
    }

    override fun URLSession(
        session: NSURLSession,
        downloadTask: NSURLSessionDownloadTask,
        didWriteData: Long,
        totalBytesWritten: Long,
        totalBytesExpectedToWrite: Long,
    ) {
        // Throttled here, before anything reaches the main thread: at most two updates a second.
        val key = downloadTask.taskIdentifier
        val now = NSDate().timeIntervalSince1970
        val last = progressDispatchedAt[key]
        val reachedEnd = totalBytesExpectedToWrite > 0L && totalBytesWritten >= totalBytesExpectedToWrite
        if (last != null && !reachedEnd && now - last < PROGRESS_MIN_INTERVAL_SECONDS) return
        progressDispatchedAt[key] = now
        val response = if (last == null) downloadTask.response?.toResponseInfo() else null
        val offset = rangeOffset(downloadTask)
        val written = totalBytesWritten
        val expected = totalBytesExpectedToWrite
        onMainThread { handleProgress(downloadTask, offset + written, expected.takeIf { it > 0L }?.let { offset + it }, response) }
    }

    override fun URLSession(
        session: NSURLSession,
        downloadTask: NSURLSessionDownloadTask,
        didFinishDownloadingToURL: NSURL,
    ) {
        // Runs on the delegate queue and must move the file before returning.
        val outcome = finalizeDownload(downloadTask, didFinishDownloadingToURL.path.orEmpty())
        onMainThread { handleFinished(downloadTask, outcome) }
    }

    override fun URLSession(
        session: NSURLSession,
        task: NSURLSessionTask,
        didCompleteWithError: NSError?,
    ) {
        progressDispatchedAt.remove(task.taskIdentifier)
        val error = didCompleteWithError ?: return
        val downloadId = task.taskDescription ?: return
        val resumeData = error.userInfo[NSURLSessionDownloadTaskResumeData] as? NSData
        val cancelReason = (error.userInfo[NSURLErrorBackgroundTaskCancelledReasonKey] as? NSNumber)?.longLongValue
        val isUrlError = error.domain == NSURLErrorDomain
        val code = error.code
        val description = error.localizedDescription
        // Persist resume data right here: after a force quit or a system interruption this callback
        // is delivered at the next launch, possibly before any download is restored.
        if (resumeData != null) {
            IosTransferJournal.load(downloadId)?.let { record ->
                writeResumeData(record.fileName, resumeData, record.allowsCellular)
                IosTransferJournal.save(
                    record.copy(
                        state = JournalState.Interrupted.name,
                        lastError = description,
                        bytesReceived = maxOf(record.bytesReceived, task.countOfBytesReceived),
                        updatedAtEpochMs = DownloadsClock.nowEpochMs(),
                    ),
                )
            }
        }
        if (cancelReason != null) {
            InAppLogger.info(TAG, "$downloadId interrupted by iOS (reason ${cancelReason.describeCancelReason()}), resume data kept: ${resumeData != null}")
        }
        onMainThread { handleTaskError(task, isUrlError, code, description, resumeData != null, cancelReason) }
    }

    override fun URLSessionDidFinishEventsForBackgroundURLSession(session: NSURLSession) {
        val identifier = session.configuration.identifier ?: return
        // Apple requires the stored completion handler to be called on the main thread.
        onMainThread { backgroundSessionCompletionHandlers.remove(identifier)?.invoke() }
    }

    // ------------------------------------------------------------------ handlers (main thread)

    private fun activeFor(task: NSURLSessionTask): ActiveTransfer? {
        val downloadId = task.taskDescription ?: return null
        val transfer = active[downloadId] ?: return null
        return transfer.takeIf { it.task.taskIdentifier == task.taskIdentifier }
    }

    private fun handleProgress(task: NSURLSessionDownloadTask, downloaded: Long, total: Long?, response: ResponseInfo?) {
        val transfer = activeFor(task) ?: return
        // Fork (firefountain): OFFICE's "not ready yet" answer is a few bytes of JSON, not the file.
        if (transfer.request?.sourceUrl?.let(::isOfficeWaitFileUrl) == true &&
            ((task.response as? NSHTTPURLResponse)?.statusCode?.toInt() ?: 200) !in 200..299
        ) {
            return
        }
        if (!transfer.receivedBytes || response != null) {
            val firstBytes = !transfer.receivedBytes
            transfer.receivedBytes = true
            onFirstResponse(transfer, response, downloaded, total, firstBytes)
            if (activeFor(task) == null) return // stopped by the storage check
        }
        transfer.callbacks?.onProgress?.invoke(downloaded, total)
    }

    private fun onFirstResponse(
        transfer: ActiveTransfer,
        response: ResponseInfo?,
        downloaded: Long,
        total: Long?,
        firstBytes: Boolean,
    ) {
        val id = transfer.downloadId
        val resumeSupported = response?.let {
            RangeResumeValidator.supportsResume(it.statusCode, it.acceptRanges)
        }
        if (resumeSupported == false) {
            InAppLogger.warn(TAG, "$id: server does not advertise byte ranges (no Accept-Ranges), so it cannot resume")
        }
        IosTransferJournal.update(id) { record ->
            record.copy(
                state = JournalState.Active.name,
                totalBytes = total ?: record.totalBytes,
                validators = response?.validators?.copy(totalBytes = total) ?: record.validators,
                resumeSupported = resumeSupported ?: record.resumeSupported,
                lastError = null,
            ).withResumeDataAttempts(0)
        }
        if (firstBytes && transfer.origin == TransferOrigin.ResumeData) {
            // The resumed task now owns the bytes; the old resume data is no longer needed.
            removeResumeData(transfer.fileName)
        }
        retryAttempts.remove(id)
        reportTransfer(id) {
            it.copy(
                phase = DownloadPhase.Downloading.name,
                resumeSupported = resumeSupported ?: it.resumeSupported,
                retryAttempt = 0,
                nextRetryAtEpochMs = null,
                lastError = null,
            )
        }
        checkStorage(transfer, downloaded, total)
    }

    private fun checkStorage(transfer: ActiveTransfer, downloaded: Long, total: Long?) {
        val remaining = (total ?: return) - downloaded
        if (remaining <= 0L) return
        val free = availableStorageBytes() ?: return
        if (free >= remaining + STORAGE_SAFETY_MARGIN_BYTES) return
        val message = "Not enough free storage: ${formatBytesPlain(remaining)} still needed, ${formatBytesPlain(free)} available"
        InAppLogger.warn(TAG, "${transfer.downloadId}: $message")
        val task = transfer.task
        transfer.deliberatelyCancelled = true
        val fileName = transfer.fileName
        val allowsCellular = transfer.allowsCellular
        task.cancelByProducingResumeData { data ->
            onMainThread { if (data != null) writeResumeData(fileName, data, allowsCellular) }
        }
        fail(transfer, message)
    }

    private fun handleFinished(task: NSURLSessionDownloadTask, outcome: FinishOutcome) {
        val id = task.taskDescription ?: return
        val transfer = activeFor(task)
        when (outcome) {
            is FinishOutcome.Completed -> {
                active.remove(id)
                retryAttempts.remove(id)
                reportTransfer(id) {
                    it.copy(
                        phase = DownloadPhase.Completed.name,
                        restartReason = outcome.restartReason ?: it.restartReason,
                        nextRetryAtEpochMs = null,
                        lastError = null,
                    )
                }
                if (transfer?.callbacks != null) {
                    transfer.callbacks?.onSuccess?.invoke(outcome.localFileUri, outcome.sizeBytes)
                } else {
                    // Finished while nothing in this process was tracking it (e.g. after a relaunch).
                    DownloadsRepository.reconcileFinishedDownload(id, outcome.localFileUri, outcome.sizeBytes)
                }
            }
            is FinishOutcome.HttpFailure -> {
                if (outcome.statusCode == 503 && askOfficeAgain(task, id, transfer)) return
                transfer ?: return
                active.remove(id)
                val kind = DownloadFailureClassifier.fromHttpStatus(outcome.statusCode) ?: DownloadFailureKind.Unknown
                if (outcome.statusCode == 410 && transfer.request?.sourceUrl?.let(::isOfficeWaitFileUrl) == true) {
                    return fail(transfer, "OFFICE could not make this download")
                }
                val message = httpFailureMessage(outcome.statusCode, kind)
                val attempt = (retryAttempts[id] ?: 0) + 1
                if (retryPolicy.shouldRetry(attempt, kind)) scheduleRetry(transfer, attempt, message) else fail(transfer, message)
            }
            is FinishOutcome.Discarded -> {
                transfer ?: return
                active.remove(id)
                val request = transfer.request ?: return fail(transfer, outcome.reason)
                val attempt = (retryAttempts[id] ?: 0) + 1
                if (attempt > retryPolicy.maxAttempts) return fail(transfer, outcome.reason)
                retryAttempts[id] = attempt
                InAppLogger.warn(TAG, "$id: partial file discarded (${outcome.reason}); restarting from the beginning")
                startRequest(id, request, transfer.callbacks, 0L, IosTransferJournal.load(id), outcome.reason)
            }
            FinishOutcome.FinalizeFailed -> {
                transfer ?: return
                fail(transfer, runBlocking { getString(Res.string.downloads_error_finalize_file_failed) })
            }
            FinishOutcome.Untracked -> Unit
        }
    }

    /**
     * Fork (firefountain): OFFICE held a wait-file request until its time ran out and answered
     * "not ready yet" (503). Asks again at once, also when iOS woke the app in the background for
     * this: the new request is queued before iOS is told the session's events are handled, so the
     * wait goes on without the app being opened and without any notification.
     */
    private fun askOfficeAgain(task: NSURLSessionDownloadTask, id: String, transfer: ActiveTransfer?): Boolean {
        val original = task.originalRequest ?: return false
        val url = original.URL?.absoluteString ?: return false
        if (!isOfficeWaitFileUrl(url)) return false
        if (transfer?.deliberatelyCancelled == true) {
            active.remove(id)
            return true
        }
        retryAttempts.remove(id)
        val request = transfer?.request
        if (transfer != null && request != null) {
            active.remove(id)
            InAppLogger.info(TAG, "$id: OFFICE is still working; waiting again")
            startRequest(id, request, transfer.callbacks, 0L, IosTransferJournal.load(id), null)
            return true
        }
        if (active[id] != null) return true // a newer request already took over
        val record = IosTransferJournal.load(id) ?: return true // deleted meanwhile
        if (desiredStatus[id] == DownloadStatus.Paused) return true
        // Woken after a relaunch: nothing tracks this download yet. Queue the same request again
        // and leave the new task for the download to adopt when it is restored.
        val again = ensureSessionCreated().downloadTaskWithRequest(original)
        again.taskDescription = id
        IosTransferJournal.save(
            record.copy(
                taskIdentifier = again.taskIdentifier.toLong(),
                state = JournalState.Active.name,
                bytesReceived = 0L,
                updatedAtEpochMs = DownloadsClock.nowEpochMs(),
            ),
        )
        liveTasks[id] = again
        InAppLogger.info(TAG, "$id: OFFICE is still working; waiting again (in the background)")
        again.resume()
        return true
    }

    private fun handleTaskError(
        task: NSURLSessionTask,
        isUrlError: Boolean,
        code: Long,
        description: String,
        hadResumeData: Boolean,
        cancelReason: Long?,
    ) {
        val transfer = activeFor(task) ?: return // not tracked here: the journal already holds the outcome
        val id = transfer.downloadId
        if (transfer.deliberatelyCancelled) {
            active.remove(id)
            return
        }
        val kind = if (isUrlError) {
            DownloadFailureClassifier.fromUrlError(code, cancelReason)
        } else {
            DownloadFailureKind.FileSystem
        }
        if (transfer.origin == TransferOrigin.ResumeData && !transfer.receivedBytes && !hadResumeData &&
            kind != DownloadFailureKind.Network && kind != DownloadFailureKind.SystemInterrupted
        ) {
            // The system rejected the saved resume data (its temporary file was purged, or the
            // data is corrupt). This is the one case where starting over is unavoidable.
            active.remove(id)
            removeResumeData(transfer.fileName)
            val reason = "saved progress could not be used by iOS ($description)"
            val request = transfer.request ?: return fail(transfer, reason)
            startRequest(id, request, transfer.callbacks, 0L, IosTransferJournal.load(id), reason)
            return
        }
        active.remove(id)
        val attempt = (retryAttempts[id] ?: 0) + 1
        if (retryPolicy.shouldRetry(attempt, kind)) {
            scheduleRetry(transfer, attempt, description)
        } else {
            fail(transfer, if (attempt > retryPolicy.maxAttempts && kind.retryable) "$description (gave up after ${retryPolicy.maxAttempts} retries)" else description)
        }
    }

    // ------------------------------------------------------------------ file finalisation (delegate queue)

    private fun finalizeDownload(task: NSURLSessionDownloadTask, temporaryPath: String): FinishOutcome {
        val downloadId = task.taskDescription
        val record = downloadId?.let(IosTransferJournal::load)
        val http = task.response as? NSHTTPURLResponse
        val statusCode = http?.statusCode?.toInt() ?: 200
        val offset = rangeOffset(task)
        if (downloadId == null || record == null) {
            // Nothing claims this file (its download was deleted, or the record was lost). A complete
            // body is kept for a few days instead of being destroyed; error pages and partial bodies
            // are useless on their own and are removed.
            if (statusCode == 200 && offset == 0L) {
                IosDownloadQuarantine.keep(temporaryPath, downloadId ?: "task-${task.taskIdentifier}")
            } else {
                removePathIfExists(temporaryPath)
            }
            return FinishOutcome.Untracked
        }
        return resolveDownloadsBaseDirectory().withAccess { directory ->
            val destinationPath = "$directory/${record.fileName}"
            val partPath = "$destinationPath.part"
            if (offset > 0L) {
                val decision = RangeResumeValidator.decide(
                    requestedStart = offset,
                    statusCode = statusCode,
                    contentRangeHeader = http?.valueForHTTPHeaderField("Content-Range"),
                    responseEtag = http?.valueForHTTPHeaderField("ETag"),
                    responseLastModified = http?.valueForHTTPHeaderField("Last-Modified"),
                    stored = record.validators,
                )
                when (decision) {
                    RangeResumeDecision.Append -> {
                        if (!copyByAppending(temporaryPath, partPath)) return@withAccess FinishOutcome.FinalizeFailed
                        promote(record, partPath, destinationPath, null)
                    }
                    is RangeResumeDecision.ReplaceWithFullBody -> {
                        removePathIfExists(partPath)
                        promote(record, temporaryPath, destinationPath, decision.reason)
                    }
                    RangeResumeDecision.AlreadyComplete -> {
                        removePathIfExists(temporaryPath)
                        promote(record, partPath, destinationPath, null)
                    }
                    is RangeResumeDecision.Discard -> {
                        removePathIfExists(temporaryPath)
                        removePathIfExists(partPath)
                        FinishOutcome.Discarded(decision.reason)
                    }
                    is RangeResumeDecision.HttpFailure -> {
                        removePathIfExists(temporaryPath)
                        FinishOutcome.HttpFailure(decision.statusCode)
                    }
                }
            } else if (statusCode !in 200..299) {
                removePathIfExists(temporaryPath) // an error page, not media
                FinishOutcome.HttpFailure(statusCode)
            } else {
                promote(record, temporaryPath, destinationPath, null)
            }
        }
    }

    /** Moves the finished bytes into place atomically and records completion in the journal. */
    private fun promote(record: IosTransferRecord, fromPath: String, destinationPath: String, restartReason: String?): FinishOutcome {
        removePathIfExists(destinationPath)
        if (!moveOrCopy(fromPath, destinationPath)) return FinishOutcome.FinalizeFailed
        val size = fileSizeOrNull(destinationPath)
        val expected = record.validators?.totalBytes ?: record.totalBytes
        if (expected != null && size != null && expected != size) {
            InAppLogger.warn(TAG, "${record.downloadId}: finished file has $size bytes, server announced $expected")
        }
        val uri = NSURL.fileURLWithPath(destinationPath).absoluteString ?: "file://$destinationPath"
        IosTransferJournal.save(
            record.copy(
                state = JournalState.Completed.name,
                localFileUri = uri,
                bytesReceived = size ?: record.bytesReceived,
                totalBytes = size ?: record.totalBytes,
                lastError = null,
                updatedAtEpochMs = DownloadsClock.nowEpochMs(),
            ),
        )
        removeResumeData(record.fileName)
        return FinishOutcome.Completed(uri, size, restartReason)
    }
}

// ---------------------------------------------------------------------- helpers

private fun NSURLSessionTask.isLive(): Boolean =
    state == NSURLSessionTaskStateRunning || state == NSURLSessionTaskStateSuspended

private fun platform.Foundation.NSURLResponse.toResponseInfo(): ResponseInfo? {
    val http = this as? NSHTTPURLResponse ?: return null
    return ResponseInfo(
        statusCode = http.statusCode.toInt(),
        acceptRanges = http.valueForHTTPHeaderField("Accept-Ranges"),
        validators = ResourceValidators(
            etag = http.valueForHTTPHeaderField("ETag"),
            lastModified = http.valueForHTTPHeaderField("Last-Modified"),
        ),
    )
}

/** Offset of a manual `Range` request (resume-data tasks report absolute totals themselves). */
private fun rangeOffset(task: NSURLSessionTask): Long {
    val header = task.originalRequest?.valueForHTTPHeaderField("Range") ?: return 0L
    return header.removePrefix("bytes=").substringBefore('-').toLongOrNull() ?: 0L
}

private fun Long.describeCancelReason(): String = when (this) {
    0L -> "user force-quit the app"
    1L -> "background updates disabled"
    2L -> "insufficient system resources"
    else -> "code $this"
}

private fun newRecord(downloadId: String, fileName: String, allowsCellular: Boolean, now: Long) = IosTransferRecord(
    downloadId = downloadId,
    fileName = fileName,
    allowsCellular = allowsCellular,
    createdAtEpochMs = now,
    updatedAtEpochMs = now,
)

private fun IosTransferRecord.resumeDataAttempts(): Int = resumeAttempts
private fun IosTransferRecord.withResumeDataAttempts(value: Int): IosTransferRecord = copy(resumeAttempts = value)

@OptIn(ExperimentalForeignApi::class)
internal fun buildDownloadRequest(request: DownloadPlatformRequest, rangeStart: Long?, ifRange: String?): NSMutableURLRequest {
    val nativeRequest = NSMutableURLRequest(
        uRL = NSURL(string = request.sourceUrl),
        cachePolicy = NSURLRequestReloadIgnoringLocalCacheData,
        timeoutInterval = DOWNLOAD_RESOURCE_TIMEOUT_SECONDS,
    )
    nativeRequest.setHTTPMethod("GET")
    request.sourceHeaders.forEach { (key, value) -> nativeRequest.setValue(value, forHTTPHeaderField = key) }
    if (rangeStart != null && rangeStart > 0L) {
        nativeRequest.setValue("bytes=$rangeStart-", forHTTPHeaderField = "Range")
        if (ifRange != null) nativeRequest.setValue(ifRange, forHTTPHeaderField = "If-Range")
    }
    nativeRequest.setAllowsCellularAccess(mobileDataAllowed())
    return nativeRequest
}

/**
 * Sanity-checks resume data before handing it to URLSession (corrupt data must never reach it).
 * URLSession resume data is a property list (binary, or XML on old systems), so the file must start
 * with that header. Parsing it is deliberately avoided: the format is private to the system and
 * full parsing proved unreliable from Kotlin/Native, which made valid progress look corrupt.
 */
@OptIn(ExperimentalForeignApi::class)
internal fun isPlausibleResumeData(data: NSData): Boolean {
    val length = data.length.toInt()
    if (length < 16) return false
    val bytes = data.bytes?.reinterpret<ByteVar>() ?: return false
    val header = ByteArray(8) { bytes[it] }.decodeToString()
    return header == "bplist00" || header.startsWith("<?xml")
}

internal fun formatBytesPlain(bytes: Long): String {
    val units = listOf("B", "KB", "MB", "GB", "TB")
    var value = bytes.toDouble()
    var unit = 0
    while (value >= 1024.0 && unit < units.lastIndex) {
        value /= 1024.0
        unit += 1
    }
    val rounded = (value * 10.0).toLong() / 10.0
    return "$rounded ${units[unit]}"
}

private fun StartPlan.describe(): String = when (this) {
    StartPlan.AlreadyCompleted -> "file already finalised"
    is StartPlan.AdoptNativeTask -> "attaching to live native task $taskIdentifier"
    StartPlan.ResumeFromData -> "resuming from saved resume data"
    is StartPlan.RangeResume -> "resuming partial file at byte $offset with a validated Range request"
    is StartPlan.StartFresh -> if (lostBytes > 0L) "starting from the beginning ($lostBytes bytes of earlier progress unusable)" else "starting"
}

private fun httpFailureMessage(statusCode: Int, kind: DownloadFailureKind): String = when (kind) {
    DownloadFailureKind.SourceExpired -> "The source link expired or access was denied (HTTP $statusCode). Pick the source again to refresh it."
    DownloadFailureKind.ServerTemporary -> "The server is temporarily unavailable (HTTP $statusCode)"
    DownloadFailureKind.RangeNotSatisfiable -> "The server rejected the resume position (HTTP 416)"
    else -> "Download failed (HTTP $statusCode)"
}
