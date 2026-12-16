package com.nuvio.app.features.downloads

import com.nuvio.app.core.logging.InAppLogger
import kotlinx.cinterop.BetaInteropApi
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.convert
import kotlinx.cinterop.usePinned
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import platform.Foundation.NSData
import platform.Foundation.NSDate
import platform.Foundation.NSError
import platform.Foundation.NSFileManager
import platform.Foundation.NSHTTPURLResponse
import platform.Foundation.NSHomeDirectory
import platform.Foundation.NSNumber
import platform.Foundation.NSOperationQueue
import platform.Foundation.NSString
import platform.Foundation.NSURL
import platform.Foundation.NSURLErrorBackgroundTaskCancelledReasonKey
import platform.Foundation.NSURLErrorDomain
import platform.Foundation.NSURLResponse
import platform.Foundation.NSURLSession
import platform.Foundation.NSURLSessionConfiguration
import platform.Foundation.NSURLSessionDataDelegateProtocol
import platform.Foundation.NSURLSessionDataTask
import platform.Foundation.NSURLSessionDownloadDelegateProtocol
import platform.Foundation.NSURLSessionDownloadTask
import platform.Foundation.NSURLSessionDownloadTaskResumeData
import platform.Foundation.NSURLSessionTask
import platform.Foundation.NSURLSessionTaskStateRunning
import platform.Foundation.NSURLSessionTaskStateSuspended
import platform.Foundation.NSUTF8StringEncoding
import platform.Foundation.create
import platform.Foundation.dataUsingEncoding
import platform.Foundation.dataWithContentsOfFile
import platform.Foundation.setValue
import platform.Foundation.timeIntervalSince1970
import platform.Foundation.valueForHTTPHeaderField
import platform.Foundation.writeToFile
import platform.darwin.DISPATCH_TIME_NOW
import platform.darwin.NSObject
import platform.darwin.dispatch_after
import platform.darwin.dispatch_get_main_queue
import platform.darwin.dispatch_time
import platform.posix.fclose
import platform.posix.fflush
import platform.posix.fopen
import platform.posix.fread
import platform.posix.fwrite

// Fork (firefountain): multi-connection ("segmented") downloads on iOS.
//
// A large file whose server serves byte ranges is fetched as SegmentedDownloadPlanner.SEGMENT_COUNT
// contiguous parts, each by its own background URLSession download task, and the parts are joined
// in order when all of them have finished. Everything else (small files, servers without ranges, a
// probe that fails or times out, a segment answered with anything but the exact 206 it asked for)
// goes through the single-connection engine in IosBackgroundDownloads exactly as before.
//
// The segments use their own background session, so the single-connection engine never sees their
// tasks (its launch reconciliation would cancel them as orphans). State is journalled per download
// with every segment's range and whether its part has arrived; each segment keeps its own resume
// data, so pause/resume, force quit, eviction and relaunch lose at most the bytes iOS could not
// save for a segment. A finished download also gets a Completed record in IosTransferJournal, which
// is what restoreItem reads to mark downloads that finished while the app was not running.

internal const val SEGMENT_SESSION_IDENTIFIER = "com.nuvio.app.downloads.segments"

private const val TAG = "Downloads/iOS"
private const val PROBE_TIMEOUT_SECONDS = 20.0
private const val SEGMENT_TIMEOUT_SECONDS = 24.0 * 60.0 * 60.0
private const val PROGRESS_INTERVAL_SECONDS = 0.5
/** Parts and the joined file exist side by side for a moment, so twice the file must fit. */
private const val ASSEMBLY_SAFETY_MARGIN_BYTES = 300L * 1024L * 1024L
private const val TASK_SEPARATOR = "#seg"

@Serializable
internal data class SegmentRecord(
    val index: Int,
    val start: Long,
    val endInclusive: Long,
    val done: Boolean = false,
    val bytesReceived: Long = 0L,
    val taskIdentifier: Long? = null,
) {
    val span: ByteSpan get() = ByteSpan(start, endInclusive)
}

/** States of a segmented download, stored by name. */
internal enum class SegmentedState {
    Active,
    Paused,
    Interrupted,
    Failed,
    Completed,
    /** Segmentation was abandoned; the download belongs to the single-connection engine. */
    Disabled,
}

@Serializable
internal data class SegmentedTransferRecord(
    val downloadId: String,
    val fileName: String,
    val totalBytes: Long,
    val validators: ResourceValidators? = null,
    val allowsCellular: Boolean = true,
    val state: String = SegmentedState.Active.name,
    val segments: List<SegmentRecord>,
    val lastError: String? = null,
    val createdAtEpochMs: Long,
    val updatedAtEpochMs: Long,
) {
    val segmentedState: SegmentedState
        get() = SegmentedState.entries.firstOrNull { it.name == state } ?: SegmentedState.Interrupted

    /** Still owned by the segmented engine and worth continuing. */
    val isResumable: Boolean
        get() = segmentedState in setOf(SegmentedState.Active, SegmentedState.Paused, SegmentedState.Interrupted, SegmentedState.Failed)

    fun withSegment(index: Int, transform: (SegmentRecord) -> SegmentRecord): SegmentedTransferRecord =
        copy(segments = segments.map { if (it.index == index) transform(it) else it })
}

@OptIn(ExperimentalForeignApi::class, BetaInteropApi::class)
internal object IosSegmentJournal {
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    private val directory: String by lazy {
        val path = "${NSHomeDirectory().trimEnd('/')}/Library/Application Support/nuvio_download_segments"
        NSFileManager.defaultManager.createDirectoryAtPath(path, true, null, null)
        path
    }

    private fun pathFor(downloadId: String): String =
        "$directory/${downloadId.replace(Regex("[^A-Za-z0-9._-]"), "_")}.json"

    fun load(downloadId: String): SegmentedTransferRecord? {
        val data = NSData.dataWithContentsOfFile(pathFor(downloadId)) ?: return null
        val text = NSString.create(data = data, encoding = NSUTF8StringEncoding)?.toString() ?: return null
        return runCatching { json.decodeFromString<SegmentedTransferRecord>(text) }
            .onFailure { InAppLogger.warn(TAG, "segment record for $downloadId is unreadable: ${it.message}") }
            .getOrNull()
    }

    fun save(record: SegmentedTransferRecord): Boolean {
        val text = json.encodeToString(SegmentedTransferRecord.serializer(), record)
        val data = NSString.create(string = text).dataUsingEncoding(NSUTF8StringEncoding) ?: return false
        return data.writeToFile(pathFor(record.downloadId), atomically = true).also { ok ->
            if (!ok) InAppLogger.warn(TAG, "could not write segment record for ${record.downloadId}")
        }
    }

    fun update(downloadId: String, transform: (SegmentedTransferRecord) -> SegmentedTransferRecord): SegmentedTransferRecord? {
        val current = load(downloadId) ?: return null
        val updated = transform(current).copy(updatedAtEpochMs = DownloadsClock.nowEpochMs())
        save(updated)
        return updated
    }

    fun delete(downloadId: String) {
        val path = pathFor(downloadId)
        if (NSFileManager.defaultManager.fileExistsAtPath(path)) NSFileManager.defaultManager.removeItemAtPath(path, null)
    }

    fun all(): List<SegmentedTransferRecord> {
        @Suppress("UNCHECKED_CAST")
        val names = NSFileManager.defaultManager.contentsOfDirectoryAtPath(directory, null) as? List<String> ?: return emptyList()
        return names.filter { it.endsWith(".json") }.mapNotNull { load(it.removeSuffix(".json")) }
    }
}

internal fun segmentPartPath(directory: String, fileName: String, index: Int): String = "$directory/$fileName.seg$index"

/** Resume data is filed per segment under this name (see writeResumeData). */
internal fun segmentResumeKey(fileName: String, index: Int): String = "$fileName.seg$index"

private fun taskDescriptionFor(downloadId: String, index: Int): String = "$downloadId$TASK_SEPARATOR$index"

private fun parseTaskDescription(description: String?): Pair<String, Int>? {
    val value = description ?: return null
    val at = value.lastIndexOf(TASK_SEPARATOR)
    if (at <= 0) return null
    val index = value.substring(at + TASK_SEPARATOR.length).toIntOrNull() ?: return null
    return value.substring(0, at) to index
}

/** Main-thread only. */
private class SegmentedTransfer(
    val downloadId: String,
    val fileName: String,
    val request: DownloadPlatformRequest,
    var callbacks: DownloadCallbacks?,
    /** Indexed by segment index (segments are numbered 0 until n in file order). */
    val spans: List<ByteSpan>,
    val totalBytes: Long,
) {
    val tasks = mutableMapOf<Int, NSURLSessionDownloadTask>()
    /**
     * Tasks created from resume data or adopted after a relaunch: their responses may describe only
     * the resumed remainder, so they are not checked against the span (the finished part's status
     * and exact length still are).
     */
    val unvalidatedTaskIds = mutableSetOf<ULong>()
    /** Tasks that have delivered bytes in this process. */
    val receivingTaskIds = mutableSetOf<ULong>()
    val written = mutableMapOf<Int, Long>()
    val finished = mutableSetOf<Int>()
    var stopping = false
    var receivedBytes = false
    var lastProgressAt = 0.0
    var fallingBack = false

    fun progress(): Long = SegmentedDownloadPlanner.aggregateProgress(spans, finished, written)
}

private sealed interface SegmentFinish {
    data object PartStored : SegmentFinish
    class Assembled(val localFileUri: String, val sizeBytes: Long) : SegmentFinish
    class Mismatch(val reason: String) : SegmentFinish
    data object AssemblyFailed : SegmentFinish
    data object Untracked : SegmentFinish
}

internal val IosSegmentedDownloads: IosSegmentedDownloadsImpl by lazy { IosSegmentedDownloadsImpl() }

@OptIn(ExperimentalForeignApi::class)
internal class IosSegmentedDownloadsImpl : NSObject(), NSURLSessionDownloadDelegateProtocol {
    private val retryPolicy = DownloadRetryPolicy()

    // ---- main thread state ----
    private var session: NSURLSession? = null
    private val active = mutableMapOf<String, SegmentedTransfer>()
    private val probes = mutableMapOf<String, SegmentProbe>()
    private val retryAttempts = mutableMapOf<String, Int>()
    /** Segment tasks found at launch, by task description, until their download claims them. */
    private val liveTasks = mutableMapOf<String, NSURLSessionDownloadTask>()
    private val desiredStatus = mutableMapOf<String, DownloadStatus>()
    /** Pauses still waiting for resume data, per download; a start waits for them. */
    private val pendingPauses = mutableMapOf<String, Int>()
    private val startsAfterPause = mutableMapOf<String, () -> Unit>()
    private val deferredStarts = linkedMapOf<String, () -> Unit>()
    private var enumeration = Enumeration.NotStarted

    private enum class Enumeration { NotStarted, Running, Done }

    // ---- delegate queue state ----
    private val progressDispatchedAt = mutableMapOf<ULong, Double>()

    private fun ensureSessionCreated(): NSURLSession {
        session?.let { return it }
        val configuration = NSURLSessionConfiguration.backgroundSessionConfigurationWithIdentifier(SEGMENT_SESSION_IDENTIFIER).apply {
            timeoutIntervalForResource = SEGMENT_TIMEOUT_SECONDS
            allowsCellularAccess = true // each request carries the Wi-Fi-only rule
            sessionSendsLaunchEvents = true
            discretionary = false
            HTTPMaximumConnectionsPerHost = (SegmentedDownloadPlanner.SEGMENT_COUNT * 2).toLong()
        }
        val created = NSURLSession.sessionWithConfiguration(
            configuration = configuration,
            delegate = this,
            delegateQueue = NSOperationQueue().apply { maxConcurrentOperationCount = 1 },
        )
        session = created
        return created
    }

    fun bootstrap() {
        ensureEnumerated()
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
        val records = IosSegmentJournal.all().associateBy { it.downloadId }
        var adopted = 0
        var cancelled = 0
        tasks.forEach { task ->
            val description = task.taskDescription
            val parsed = parseTaskDescription(description)
            val record = parsed?.let { records[it.first] }
            val segment = parsed?.let { (_, index) -> record?.segments?.firstOrNull { it.index == index } }
            val keep = record != null && record.isResumable && segment != null && !segment.done &&
                task.isLiveTask() && description !in liveTasks
            if (keep) {
                liveTasks[description!!] = task
                adopted += 1
            } else {
                task.cancel()
                cancelled += 1
            }
        }
        InAppLogger.info(TAG, "segment session reconnected: ${tasks.size} task(s), $adopted live, $cancelled cancelled, ${records.size} record(s)")
        enumeration = Enumeration.Done
        desiredStatus.forEach { (id, status) -> applyDesiredStatus(id, status) }
        val starts = deferredStarts.values.toList()
        deferredStarts.clear()
        starts.forEach { it() }
        pruneFinishedRecords(records.values)
    }

    private fun pruneFinishedRecords(records: Collection<SegmentedTransferRecord>) {
        records.filter { it.segmentedState == SegmentedState.Completed || it.segmentedState == SegmentedState.Disabled }
            .filter { it.downloadId !in active }
            .forEach { IosSegmentJournal.delete(it.downloadId) }
    }

    fun noteRestoredStatus(downloadId: String, status: DownloadStatus) {
        desiredStatus[downloadId] = status
        if (enumeration == Enumeration.Done) applyDesiredStatus(downloadId, status)
    }

    private fun applyDesiredStatus(downloadId: String, status: DownloadStatus) {
        if (status == DownloadStatus.Downloading || status == DownloadStatus.Queued) return
        if (liveTasks.keys.none { parseTaskDescription(it)?.first == downloadId }) return
        InAppLogger.info(TAG, "pausing segment tasks for $downloadId, which the download list has as $status")
        pause(downloadId)
    }

    // ------------------------------------------------------------------ routing

    /**
     * Entry point for every background-engine start. Continues a segmented download, hands
     * downloads the single-connection engine already knows to it, and probes new ones.
     */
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
        if ((pendingPauses[downloadId] ?: 0) > 0) {
            startsAfterPause[downloadId] = { start(downloadId, request, callbacks) }
            return
        }
        if (probes.containsKey(downloadId)) return
        val fileName = request.destinationFileName
        val record = IosSegmentJournal.load(downloadId)?.takeIf { it.fileName == fileName }
        when {
            record != null && record.isResumable -> resumeSegmented(record, request, callbacks)
            record?.segmentedState == SegmentedState.Disabled -> singleConnection(downloadId, request, callbacks)
            singleEngineKnows(downloadId, fileName) -> singleConnection(downloadId, request, callbacks)
            // Fork (firefountain): OFFICE holds this request until its file is ready; never probe it.
            isOfficeWaitFileUrl(request.item.sourceUrl) -> singleConnection(downloadId, request, callbacks)
            SegmentedDownloadPlanner.isRelayedTorrent(
                request.item.sourceUrl,
                listOf(request.item.streamTitle, request.item.streamSubtitle),
            ) -> singleConnection(downloadId, request, callbacks)
            else -> probe(downloadId, request, callbacks)
        }
    }

    private fun singleConnection(downloadId: String, request: DownloadPlatformRequest, callbacks: DownloadCallbacks?) {
        IosBackgroundDownloads.start(downloadId, request, callbacks)
    }

    /** Whether the single-connection engine holds a transfer, progress or a finished file for it. */
    private fun singleEngineKnows(downloadId: String, fileName: String): Boolean {
        if (IosTransferJournal.load(downloadId)?.fileName == fileName) return true
        if (peekResumeData(fileName) != null) return true
        return resolveDownloadsBaseDirectory().withAccess { directory ->
            fileExists("$directory/$fileName") || fileExists("$directory/$fileName.part")
        }
    }

    // ------------------------------------------------------------------ probe

    private fun probe(downloadId: String, request: DownloadPlatformRequest, callbacks: DownloadCallbacks?) {
        reportPhase(downloadId, DownloadPhase.Starting)
        val probe = SegmentProbe(downloadId) { result ->
            if (probes.remove(downloadId) == null) return@SegmentProbe // cancelled meanwhile
            decideAfterProbe(downloadId, request, callbacks, result)
        }
        probes[downloadId] = probe
        probe.run(request)
    }

    private fun decideAfterProbe(
        downloadId: String,
        request: DownloadPlatformRequest,
        callbacks: DownloadCallbacks?,
        result: SegmentProbeResult?,
    ) {
        val total = result?.totalBytes
        val segment = result != null && total != null && SegmentedDownloadPlanner.shouldSegment(result)
        if (!segment) {
            InAppLogger.info(TAG, "$downloadId: single connection (${result?.let { "HTTP ${it.statusCode}, ranges=${it.acceptRanges}, size=$total" } ?: "probe failed"})")
            return singleConnection(downloadId, request, callbacks)
        }
        val free = availableStorageBytes()
        if (free != null && free < total!! * 2 + ASSEMBLY_SAFETY_MARGIN_BYTES) {
            InAppLogger.info(TAG, "$downloadId: single connection (not enough free space to join parts)")
            return singleConnection(downloadId, request, callbacks)
        }
        startSegmented(downloadId, request, callbacks, total!!, result!!.validators)
    }

    // ------------------------------------------------------------------ start / resume

    private fun startSegmented(
        downloadId: String,
        request: DownloadPlatformRequest,
        callbacks: DownloadCallbacks?,
        total: Long,
        validators: ResourceValidators,
    ) {
        val spans = SegmentedDownloadPlanner.plan(total)
        val now = DownloadsClock.nowEpochMs()
        val record = SegmentedTransferRecord(
            downloadId = downloadId,
            fileName = request.destinationFileName,
            totalBytes = total,
            validators = validators,
            allowsCellular = mobileDataAllowed(),
            segments = spans.mapIndexed { index, span -> SegmentRecord(index, span.start, span.endInclusive) },
            createdAtEpochMs = now,
            updatedAtEpochMs = now,
        )
        IosSegmentJournal.save(record)
        InAppLogger.info(TAG, "$downloadId: downloading in ${spans.size} parts over separate connections ($total bytes)")
        val transfer = newTransfer(record, request, callbacks)
        active[downloadId] = transfer
        reportTransfer(downloadId) { it.copy(phase = DownloadPhase.Starting.name, resumeSupported = true, nextRetryAtEpochMs = null) }
        callbacks?.onProgress?.invoke(0L, total)
        record.segments.forEach { startSegmentTask(transfer, it.index, resumeData = null) }
    }

    private fun newTransfer(record: SegmentedTransferRecord, request: DownloadPlatformRequest, callbacks: DownloadCallbacks?) =
        SegmentedTransfer(
            downloadId = record.downloadId,
            fileName = record.fileName,
            request = request,
            callbacks = callbacks,
            spans = record.segments.sortedBy { it.index }.map { it.span },
            totalBytes = record.totalBytes,
        )

    private fun resumeSegmented(record: SegmentedTransferRecord, request: DownloadPlatformRequest, callbacks: DownloadCallbacks?) {
        val id = record.downloadId
        // A part marked done must still be on disk with its exact length; otherwise fetch it again.
        val checked = resolveDownloadsBaseDirectory().withAccess { directory ->
            record.copy(
                segments = record.segments.map { segment ->
                    val path = segmentPartPath(directory, record.fileName, segment.index)
                    if (segment.done && fileSizeOrNull(path) != segment.span.length) {
                        InAppLogger.warn(TAG, "$id: part ${segment.index} is missing or incomplete; fetching it again")
                        removePathIfExists(path)
                        segment.copy(done = false, bytesReceived = 0L)
                    } else {
                        segment
                    }
                },
                state = SegmentedState.Active.name,
                lastError = null,
            )
        }
        IosSegmentJournal.save(checked.copy(updatedAtEpochMs = DownloadsClock.nowEpochMs()))
        val transfer = newTransfer(checked, request, callbacks)
        active[id] = transfer
        checked.segments.forEach { segment ->
            if (segment.done) transfer.finished += segment.index else transfer.written[segment.index] = segment.bytesReceived
        }
        callbacks?.onProgress?.invoke(transfer.progress(), checked.totalBytes)
        if (checked.segments.all { it.done }) {
            InAppLogger.info(TAG, "$id: every part had arrived; joining them")
            return assembleAndFinish(transfer)
        }
        reportPhase(id, DownloadPhase.Resuming)
        var reused = 0
        checked.segments.filterNot { it.done }.forEach { segment ->
            val description = taskDescriptionFor(id, segment.index)
            val live = liveTasks.remove(description)
            if (live != null) {
                transfer.tasks[segment.index] = live
                transfer.unvalidatedTaskIds += live.taskIdentifier
                if (live.state == NSURLSessionTaskStateSuspended) live.resume()
                reused += 1
            } else {
                startSegmentTask(transfer, segment.index, peekResumeData(segmentResumeKey(record.fileName, segment.index))?.first)
            }
        }
        InAppLogger.info(TAG, "$id: continuing ${checked.segments.count { !it.done }} part(s), $reused still running")
    }

    private fun startSegmentTask(transfer: SegmentedTransfer, index: Int, resumeData: NSData?) {
        val span = transfer.spans[index]
        val task = if (resumeData != null) {
            ensureSessionCreated().downloadTaskWithResumeData(resumeData).also { transfer.unvalidatedTaskIds += it.taskIdentifier }
        } else {
            val record = IosSegmentJournal.load(transfer.downloadId)
            val nativeRequest = buildDownloadRequest(transfer.request, null, null)
            nativeRequest.setTimeoutInterval(SEGMENT_TIMEOUT_SECONDS)
            nativeRequest.setValue(span.rangeHeader(), forHTTPHeaderField = "Range")
            record?.validators?.ifRangeValue()?.let { nativeRequest.setValue(it, forHTTPHeaderField = "If-Range") }
            transfer.written[index] = 0L
            ensureSessionCreated().downloadTaskWithRequest(nativeRequest)
        }
        task.taskDescription = taskDescriptionFor(transfer.downloadId, index)
        transfer.tasks[index] = task
        IosSegmentJournal.update(transfer.downloadId) { record ->
            record.withSegment(index) { it.copy(taskIdentifier = task.taskIdentifier.toLong()) }
        }
        task.resume()
    }

    // ------------------------------------------------------------------ pause / discard

    /** True when the segmented engine was handling (or probing) this download. */
    fun cancel(downloadId: String): Boolean {
        deferredStarts.remove(downloadId)
        startsAfterPause.remove(downloadId)
        probes.remove(downloadId)?.let { probe ->
            probe.cancel()
            return true
        }
        return pause(downloadId)
    }

    private fun pause(downloadId: String): Boolean {
        val transfer = active.remove(downloadId)
        retryAttempts.remove(downloadId)
        val tasks = mutableMapOf<Int, NSURLSessionDownloadTask>()
        transfer?.let {
            it.stopping = true
            tasks.putAll(it.tasks)
        }
        liveTasks.keys.toList().forEach { description ->
            val (id, index) = parseTaskDescription(description) ?: return@forEach
            if (id == downloadId) liveTasks.remove(description)?.let { tasks[index] = it }
        }
        // A record that fell back to one connection (or finished) is not this engine's to pause.
        val record = IosSegmentJournal.load(downloadId)?.takeIf { it.isResumable }
        if (record == null) {
            tasks.values.forEach { it.cancel() }
            return transfer != null
        }
        IosSegmentJournal.update(downloadId) { it.copy(state = SegmentedState.Paused.name) }
        if (tasks.isEmpty()) return true
        pendingPauses[downloadId] = (pendingPauses[downloadId] ?: 0) + tasks.size
        tasks.forEach { (index, task) ->
            task.cancelByProducingResumeData { data ->
                onMainThread {
                    if (data != null) writeResumeData(segmentResumeKey(record.fileName, index), data, record.allowsCellular)
                    IosSegmentJournal.update(downloadId) { current ->
                        current.withSegment(index) { it.copy(bytesReceived = maxOf(it.bytesReceived, task.countOfBytesReceived)) }
                    }
                    val left = (pendingPauses[downloadId] ?: 1) - 1
                    if (left <= 0) {
                        pendingPauses.remove(downloadId)
                        startsAfterPause.remove(downloadId)?.invoke()
                    } else {
                        pendingPauses[downloadId] = left
                    }
                }
            }
        }
        return true
    }

    /** Explicit delete: forgets the parts, their resume data and the record. */
    fun discard(fileName: String) {
        val record = IosSegmentJournal.all().firstOrNull { it.fileName == fileName } ?: return
        val id = record.downloadId
        deferredStarts.remove(id)
        startsAfterPause.remove(id)
        probes.remove(id)?.cancel()
        retryAttempts.remove(id)
        active.remove(id)?.let { transfer ->
            transfer.stopping = true
            transfer.tasks.values.forEach { it.cancel() }
        }
        liveTasks.keys.filter { parseTaskDescription(it)?.first == id }.forEach { liveTasks.remove(it)?.cancel() }
        resolveDownloadsBaseDirectory().withAccess { directory ->
            record.segments.forEach { segment ->
                removePathIfExists(segmentPartPath(directory, fileName, segment.index))
                removeResumeData(segmentResumeKey(fileName, segment.index))
            }
            removePathIfExists("$directory/$fileName.assembling")
        }
        IosSegmentJournal.delete(id)
    }

    // ------------------------------------------------------------------ fallback / failure

    /** Abandons segmentation and restarts the download over one connection from the beginning. */
    private fun fallBackToSingleConnection(transfer: SegmentedTransfer, reason: String) {
        if (transfer.fallingBack) return
        transfer.fallingBack = true
        transfer.stopping = true
        val id = transfer.downloadId
        InAppLogger.warn(TAG, "$id: parts cannot be used ($reason); downloading over a single connection instead")
        active.remove(id)
        retryAttempts.remove(id)
        transfer.tasks.values.forEach { it.cancel() }
        resolveDownloadsBaseDirectory().withAccess { directory ->
            transfer.spans.indices.forEach { index ->
                removePathIfExists(segmentPartPath(directory, transfer.fileName, index))
                removeResumeData(segmentResumeKey(transfer.fileName, index))
            }
        }
        IosSegmentJournal.update(id) { it.copy(state = SegmentedState.Disabled.name, lastError = reason) }
        reportTransfer(id) { it.copy(restartReason = "multi-connection download not possible: $reason") }
        singleConnection(id, transfer.request, transfer.callbacks)
    }

    private fun failTransfer(transfer: SegmentedTransfer, message: String) {
        val id = transfer.downloadId
        // Keep the other parts' progress: a retry continues from their resume data.
        pause(id)
        IosSegmentJournal.update(id) { it.copy(state = SegmentedState.Failed.name, lastError = message) }
        InAppLogger.warn(TAG, "$id failed: $message")
        transfer.callbacks?.onFailure?.invoke(message)
    }

    // ------------------------------------------------------------------ delegate (delegate queue)

    override fun URLSession(
        session: NSURLSession,
        downloadTask: NSURLSessionDownloadTask,
        didWriteData: Long,
        totalBytesWritten: Long,
        totalBytesExpectedToWrite: Long,
    ) {
        val key = downloadTask.taskIdentifier
        val now = NSDate().timeIntervalSince1970
        val last = progressDispatchedAt[key]
        if (last != null && now - last < PROGRESS_INTERVAL_SECONDS) return
        progressDispatchedAt[key] = now
        val http = if (last == null) downloadTask.response as? NSHTTPURLResponse else null
        val status = http?.statusCode?.toInt()
        val contentRange = http?.valueForHTTPHeaderField("Content-Range")
        val written = totalBytesWritten
        onMainThread { handleProgress(downloadTask, written, status, contentRange) }
    }

    override fun URLSession(
        session: NSURLSession,
        downloadTask: NSURLSessionDownloadTask,
        didResumeAtOffset: Long,
        expectedTotalBytes: Long,
    ) {
        val offset = didResumeAtOffset
        onMainThread {
            val (transfer, index) = transferFor(downloadTask) ?: return@onMainThread
            transfer.written[index] = offset
        }
    }

    override fun URLSession(session: NSURLSession, downloadTask: NSURLSessionDownloadTask, didFinishDownloadingToURL: NSURL) {
        // Delegate queue: the temporary file is deleted when this returns, so it is moved here.
        val outcome = storeFinishedPart(downloadTask, didFinishDownloadingToURL.path.orEmpty())
        onMainThread { handleFinished(downloadTask, outcome) }
    }

    override fun URLSession(session: NSURLSession, task: NSURLSessionTask, didCompleteWithError: NSError?) {
        progressDispatchedAt.remove(task.taskIdentifier)
        val error = didCompleteWithError ?: return
        val (downloadId, index) = parseTaskDescription(task.taskDescription) ?: return
        val resumeData = error.userInfo[NSURLSessionDownloadTaskResumeData] as? NSData
        val cancelReason = (error.userInfo[NSURLErrorBackgroundTaskCancelledReasonKey] as? NSNumber)?.longLongValue
        val isUrlError = error.domain == NSURLErrorDomain
        val code = error.code
        val description = error.localizedDescription
        // Saved here: after a force quit this is delivered at the next launch, before any start.
        if (resumeData != null) {
            IosSegmentJournal.load(downloadId)?.let { record ->
                writeResumeData(segmentResumeKey(record.fileName, index), resumeData, record.allowsCellular)
                IosSegmentJournal.save(
                    record.withSegment(index) { it.copy(bytesReceived = maxOf(it.bytesReceived, task.countOfBytesReceived)) }
                        .copy(updatedAtEpochMs = DownloadsClock.nowEpochMs()),
                )
            }
        }
        onMainThread { handleTaskError(task, index, isUrlError, code, description, resumeData != null, cancelReason) }
    }

    override fun URLSessionDidFinishEventsForBackgroundURLSession(session: NSURLSession) {
        val identifier = session.configuration.identifier ?: return
        onMainThread { backgroundSessionCompletionHandlers.remove(identifier)?.invoke() }
    }

    /** Moves a finished part into place; joins the file when it was the last one. Delegate queue. */
    private fun storeFinishedPart(task: NSURLSessionDownloadTask, temporaryPath: String): SegmentFinish {
        val (downloadId, index) = parseTaskDescription(task.taskDescription) ?: run {
            removePathIfExists(temporaryPath)
            return SegmentFinish.Untracked
        }
        val record = IosSegmentJournal.load(downloadId)
        val segment = record?.segments?.firstOrNull { it.index == index }
        if (record == null || segment == null || !record.isResumable) {
            removePathIfExists(temporaryPath)
            return SegmentFinish.Untracked
        }
        val http = task.response as? NSHTTPURLResponse
        val status = http?.statusCode?.toInt() ?: 0
        val length = fileSizeOrNull(temporaryPath)
        if (status != 206 || length != segment.span.length) {
            removePathIfExists(temporaryPath)
            return SegmentFinish.Mismatch("part $index: HTTP $status with $length bytes, expected 206 with ${segment.span.length}")
        }
        val stored = resolveDownloadsBaseDirectory().withAccess { directory ->
            val partPath = segmentPartPath(directory, record.fileName, index)
            removePathIfExists(partPath)
            moveOrCopy(temporaryPath, partPath)
        }
        if (!stored) return SegmentFinish.AssemblyFailed
        val updated = IosSegmentJournal.update(downloadId) { current ->
            current.withSegment(index) { it.copy(done = true, bytesReceived = it.span.length, taskIdentifier = null) }
        } ?: return SegmentFinish.Untracked
        removeResumeData(segmentResumeKey(record.fileName, index))
        if (!updated.segments.all { it.done }) return SegmentFinish.PartStored
        return assemble(updated)
    }

    /**
     * Joins the parts in order into the final file. The parts are only deleted once the joined file
     * has exactly the expected size, so an interruption at any point can simply start over.
     */
    private fun assemble(record: SegmentedTransferRecord): SegmentFinish = resolveDownloadsBaseDirectory().withAccess { directory ->
        val destinationPath = "$directory/${record.fileName}"
        val stagingPath = "$destinationPath.assembling"
        val parts = record.segments.map { it.span to segmentPartPath(directory, record.fileName, it.index) }
        val ordered = SegmentedDownloadPlanner.assemblyOrder(parts, ::fileSizeOrNull, record.totalBytes)
            ?: return@withAccess SegmentFinish.AssemblyFailed.also {
                InAppLogger.warn(TAG, "${record.downloadId}: parts do not cover the file; cannot join them")
            }
        removePathIfExists(stagingPath)
        for (path in ordered) {
            if (!appendFileKeepingSource(path, stagingPath)) {
                removePathIfExists(stagingPath)
                InAppLogger.warn(TAG, "${record.downloadId}: writing the joined file failed")
                return@withAccess SegmentFinish.AssemblyFailed
            }
        }
        val size = fileSizeOrNull(stagingPath)
        if (size != record.totalBytes) {
            removePathIfExists(stagingPath)
            InAppLogger.warn(TAG, "${record.downloadId}: joined file has $size bytes, expected ${record.totalBytes}")
            return@withAccess SegmentFinish.AssemblyFailed
        }
        removePathIfExists(destinationPath)
        if (!NSFileManager.defaultManager.moveItemAtPath(stagingPath, destinationPath, null)) {
            removePathIfExists(stagingPath)
            return@withAccess SegmentFinish.AssemblyFailed
        }
        ordered.forEach(::removePathIfExists)
        val uri = NSURL.fileURLWithPath(destinationPath).absoluteString ?: "file://$destinationPath"
        val now = DownloadsClock.nowEpochMs()
        // The single-connection journal is what the download list reads after a relaunch.
        IosTransferJournal.save(
            IosTransferRecord(
                downloadId = record.downloadId,
                fileName = record.fileName,
                state = JournalState.Completed.name,
                allowsCellular = record.allowsCellular,
                bytesReceived = size,
                totalBytes = size,
                validators = record.validators,
                resumeSupported = true,
                localFileUri = uri,
                createdAtEpochMs = record.createdAtEpochMs,
                updatedAtEpochMs = now,
            ),
        )
        IosSegmentJournal.save(record.copy(state = SegmentedState.Completed.name, updatedAtEpochMs = now))
        InAppLogger.info(TAG, "${record.downloadId}: joined ${ordered.size} parts into the finished file ($size bytes)")
        SegmentFinish.Assembled(uri, size)
    }

    // ------------------------------------------------------------------ handlers (main thread)

    private fun transferFor(task: NSURLSessionTask): Pair<SegmentedTransfer, Int>? {
        val (id, index) = parseTaskDescription(task.taskDescription) ?: return null
        val transfer = active[id] ?: return null
        if (transfer.tasks[index]?.taskIdentifier != task.taskIdentifier) return null
        return transfer to index
    }

    private fun handleProgress(task: NSURLSessionDownloadTask, written: Long, status: Int?, contentRange: String?) {
        val (transfer, index) = transferFor(task) ?: return
        val validated = task.taskIdentifier !in transfer.unvalidatedTaskIds
        if (status != null && validated) {
            val check = SegmentedDownloadPlanner.checkResponse(transfer.spans[index], status, contentRange, transfer.totalBytes)
            if (check is SegmentResponseCheck.Mismatch) return fallBackToSingleConnection(transfer, check.reason)
        }
        if (transfer.receivingTaskIds.add(task.taskIdentifier) && !validated) {
            // The resumed task now owns those bytes; its old resume data is no longer needed.
            removeResumeData(segmentResumeKey(transfer.fileName, index))
        }
        transfer.written[index] = written
        if (!transfer.receivedBytes) {
            transfer.receivedBytes = true
            retryAttempts.remove(transfer.downloadId)
            IosSegmentJournal.update(transfer.downloadId) { it.copy(state = SegmentedState.Active.name, lastError = null) }
            reportTransfer(transfer.downloadId) {
                it.copy(phase = DownloadPhase.Downloading.name, resumeSupported = true, retryAttempt = 0, nextRetryAtEpochMs = null, lastError = null)
            }
        }
        reportProgress(transfer)
    }

    private fun reportProgress(transfer: SegmentedTransfer, force: Boolean = false) {
        val now = NSDate().timeIntervalSince1970
        if (!force && now - transfer.lastProgressAt < PROGRESS_INTERVAL_SECONDS) return
        transfer.lastProgressAt = now
        transfer.callbacks?.onProgress?.invoke(transfer.progress(), transfer.totalBytes)
    }

    private fun handleFinished(task: NSURLSessionDownloadTask, outcome: SegmentFinish) {
        val (downloadId, index) = parseTaskDescription(task.taskDescription) ?: return
        val transfer = active[downloadId]?.takeIf { it.tasks[index]?.taskIdentifier == task.taskIdentifier }
        when (outcome) {
            SegmentFinish.PartStored -> {
                transfer ?: return
                transfer.tasks.remove(index)
                transfer.finished += index
                reportProgress(transfer, force = true)
            }
            is SegmentFinish.Assembled -> finishSucceeded(downloadId, transfer, outcome.localFileUri, outcome.sizeBytes)
            is SegmentFinish.Mismatch -> transfer?.let { fallBackToSingleConnection(it, outcome.reason) }
            SegmentFinish.AssemblyFailed -> transfer?.let {
                it.tasks.remove(index)
                failTransfer(it, "Could not join the downloaded parts into one file")
            }
            SegmentFinish.Untracked -> Unit
        }
    }

    private fun finishSucceeded(downloadId: String, transfer: SegmentedTransfer?, uri: String, size: Long) {
        active.remove(downloadId)
        retryAttempts.remove(downloadId)
        reportTransfer(downloadId) { it.copy(phase = DownloadPhase.Completed.name, nextRetryAtEpochMs = null, lastError = null) }
        val callbacks = transfer?.callbacks
        if (callbacks != null) {
            callbacks.onSuccess(uri, size)
        } else {
            DownloadsRepository.reconcileFinishedDownload(downloadId, uri, size)
        }
    }

    /** Used when every part was already on disk at start: joins them off the main thread. */
    private fun assembleAndFinish(transfer: SegmentedTransfer) {
        val id = transfer.downloadId
        NSOperationQueue().addOperationWithBlock {
            val record = IosSegmentJournal.load(id)
            val outcome = if (record != null) assemble(record) else SegmentFinish.AssemblyFailed
            onMainThread {
                if (active[id] !== transfer) return@onMainThread
                when (outcome) {
                    is SegmentFinish.Assembled -> finishSucceeded(id, transfer, outcome.localFileUri, outcome.sizeBytes)
                    else -> failTransfer(transfer, "Could not join the downloaded parts into one file")
                }
            }
        }
    }

    private fun handleTaskError(
        task: NSURLSessionTask,
        index: Int,
        isUrlError: Boolean,
        code: Long,
        description: String,
        hadResumeData: Boolean,
        cancelReason: Long?,
    ) {
        val (transfer, _) = transferFor(task) ?: return
        if (transfer.stopping) return
        val id = transfer.downloadId
        transfer.tasks.remove(index)
        val kind = if (isUrlError) DownloadFailureClassifier.fromUrlError(code, cancelReason) else DownloadFailureKind.FileSystem
        val attempt = (retryAttempts[id] ?: 0) + 1
        retryAttempts[id] = attempt
        val resumedWithoutBytes = task.taskIdentifier in transfer.unvalidatedTaskIds && task.taskIdentifier !in transfer.receivingTaskIds
        if (resumedWithoutBytes && !hadResumeData && kind != DownloadFailureKind.Network && kind != DownloadFailureKind.SystemInterrupted) {
            // iOS rejected this part's saved progress; only this part starts over.
            removeResumeData(segmentResumeKey(transfer.fileName, index))
        }
        if (!retryPolicy.shouldRetry(attempt, kind)) {
            return failTransfer(transfer, if (attempt > retryPolicy.maxAttempts && kind.retryable) "$description (gave up after ${retryPolicy.maxAttempts} retries)" else description)
        }
        val delay = retryPolicy.delayMs(attempt)
        InAppLogger.warn(TAG, "$id part $index interrupted ($description); retry $attempt/${retryPolicy.maxAttempts} in ${delay / 1000}s")
        reportTransfer(id) {
            it.copy(
                phase = DownloadPhase.Retrying.name,
                retryAttempt = attempt,
                maxRetryAttempts = retryPolicy.maxAttempts,
                nextRetryAtEpochMs = DownloadsClock.nowEpochMs() + delay,
                lastError = description,
            )
        }
        dispatch_after(dispatch_time(DISPATCH_TIME_NOW, delay * 1_000_000L), dispatch_get_main_queue()) {
            if (active[id] !== transfer || transfer.stopping || transfer.tasks.containsKey(index)) return@dispatch_after
            startSegmentTask(transfer, index, peekResumeData(segmentResumeKey(transfer.fileName, index))?.first)
        }
    }
}

// ---------------------------------------------------------------------- probe

/**
 * Asks for the first byte of the source to learn its size and whether it serves byte ranges. The
 * response is all it needs, so the body is refused as soon as the headers arrive.
 */
@OptIn(ExperimentalForeignApi::class)
private class SegmentProbe(
    private val downloadId: String,
    private val onResult: (SegmentProbeResult?) -> Unit,
) : NSObject(), NSURLSessionDataDelegateProtocol {
    private var session: NSURLSession? = null
    private var delivered = false // main thread
    private var response: SegmentProbeResult? = null // delegate queue

    fun run(request: DownloadPlatformRequest) {
        val configuration = NSURLSessionConfiguration.ephemeralSessionConfiguration().apply {
            timeoutIntervalForRequest = PROBE_TIMEOUT_SECONDS
            timeoutIntervalForResource = PROBE_TIMEOUT_SECONDS
        }
        val created = NSURLSession.sessionWithConfiguration(configuration, this, NSOperationQueue().apply { maxConcurrentOperationCount = 1 })
        session = created
        val nativeRequest = buildDownloadRequest(request, null, null)
        nativeRequest.setTimeoutInterval(PROBE_TIMEOUT_SECONDS)
        nativeRequest.setValue("bytes=0-0", forHTTPHeaderField = "Range")
        created.dataTaskWithRequest(nativeRequest).resume()
        // Belt and braces: never leave a download waiting on a probe that does not answer.
        dispatch_after(dispatch_time(DISPATCH_TIME_NOW, ((PROBE_TIMEOUT_SECONDS + 5.0) * 1e9).toLong()), dispatch_get_main_queue()) {
            deliver(null)
        }
    }

    /** Stops the probe without reporting a result. */
    fun cancel() {
        delivered = true
        session?.invalidateAndCancel()
    }

    private fun deliver(result: SegmentProbeResult?) {
        if (delivered) return
        delivered = true
        session?.invalidateAndCancel()
        onResult(result)
    }

    override fun URLSession(
        session: NSURLSession,
        dataTask: NSURLSessionDataTask,
        didReceiveResponse: NSURLResponse,
        completionHandler: (Long) -> Unit,
    ) {
        val http = didReceiveResponse as? NSHTTPURLResponse
        response = http?.let {
            SegmentProbeResult(
                statusCode = it.statusCode.toInt(),
                acceptRanges = it.valueForHTTPHeaderField("Accept-Ranges"),
                contentRange = it.valueForHTTPHeaderField("Content-Range"),
                contentLength = it.valueForHTTPHeaderField("Content-Length")?.toLongOrNull(),
                etag = it.valueForHTTPHeaderField("ETag"),
                lastModified = it.valueForHTTPHeaderField("Last-Modified"),
            )
        }
        completionHandler(0L) // cancel: the headers are all the probe needs
        val result = response
        onMainThread { deliver(result) }
    }

    override fun URLSession(session: NSURLSession, task: NSURLSessionTask, didCompleteWithError: NSError?) {
        val result = response
        if (result == null && didCompleteWithError != null) {
            InAppLogger.info(TAG, "$downloadId: probe failed (${didCompleteWithError.localizedDescription})")
        }
        onMainThread { deliver(result) }
    }
}

// ---------------------------------------------------------------------- helpers

private fun NSURLSessionTask.isLiveTask(): Boolean =
    state == NSURLSessionTaskStateRunning || state == NSURLSessionTaskStateSuspended

/** Appends [fromPath] to [toPath] without deleting the source; checks every write. */
@OptIn(ExperimentalForeignApi::class)
internal fun appendFileKeepingSource(fromPath: String, toPath: String): Boolean {
    val input = fopen(fromPath, "rb") ?: return false
    val output = fopen(toPath, "ab")
    if (output == null) {
        fclose(input)
        return false
    }
    var ok = true
    val buffer = ByteArray(4 * 1024 * 1024)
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
    return ok
}
