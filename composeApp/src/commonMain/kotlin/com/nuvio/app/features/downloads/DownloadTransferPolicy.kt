package com.nuvio.app.features.downloads

import kotlin.math.max
import kotlin.math.min
import kotlin.random.Random
import kotlinx.serialization.Serializable

// Fork (firefountain): platform-neutral transfer rules used by the iOS downloader. Everything in
// this file is pure logic so it can be unit tested without a device, a network or a URLSession.

/**
 * Fine-grained transfer phase. [DownloadStatus] stays the coarse persisted state (older builds and
 * Android only know those five values); the phase adds what the user needs to see on top of it.
 * It is stored as a string so an unknown phase written by a newer build never makes an older build
 * drop the whole download record.
 */
enum class DownloadPhase(val status: DownloadStatus?) {
    Queued(DownloadStatus.Queued),
    /** OFFICE is downloading/shrinking the file; the phone fetches it when it is ready. */
    OnOffice(DownloadStatus.Queued),
    WaitingForNetwork(DownloadStatus.Queued),
    Starting(DownloadStatus.Downloading),
    Resuming(DownloadStatus.Downloading),
    Downloading(DownloadStatus.Downloading),
    Retrying(DownloadStatus.Downloading),
    Finalizing(DownloadStatus.Downloading),
    Pausing(DownloadStatus.Paused),
    Paused(DownloadStatus.Paused),
    Completed(DownloadStatus.Completed),
    Failed(DownloadStatus.Failed),

    /** Terminal: the record and its files are removed, so this phase is never persisted. */
    Cancelled(null);

    companion object {
        fun parse(value: String?): DownloadPhase? = entries.firstOrNull { it.name == value }
    }
}

/** Which phase changes are legal. Illegal ones are logged and ignored instead of corrupting state. */
object DownloadStateMachine {
    private val transitions: Map<DownloadPhase, Set<DownloadPhase>> = mapOf(
        DownloadPhase.OnOffice to setOf(
            DownloadPhase.Queued, DownloadPhase.Starting, DownloadPhase.Paused, DownloadPhase.Failed,
            DownloadPhase.Cancelled,
        ),
        DownloadPhase.Queued to setOf(
            DownloadPhase.OnOffice, DownloadPhase.Starting, DownloadPhase.Resuming, DownloadPhase.WaitingForNetwork,
            DownloadPhase.Paused, DownloadPhase.Completed, DownloadPhase.Failed, DownloadPhase.Cancelled,
        ),
        DownloadPhase.WaitingForNetwork to setOf(
            DownloadPhase.Queued, DownloadPhase.Starting, DownloadPhase.Resuming, DownloadPhase.Downloading,
            DownloadPhase.Paused, DownloadPhase.Failed, DownloadPhase.Cancelled,
        ),
        DownloadPhase.Starting to setOf(
            DownloadPhase.Downloading, DownloadPhase.WaitingForNetwork, DownloadPhase.Retrying,
            DownloadPhase.Pausing, DownloadPhase.Paused, DownloadPhase.Queued, DownloadPhase.Finalizing,
            DownloadPhase.Completed, DownloadPhase.Failed, DownloadPhase.Cancelled,
        ),
        DownloadPhase.Resuming to setOf(
            DownloadPhase.Downloading, DownloadPhase.Starting, DownloadPhase.WaitingForNetwork,
            DownloadPhase.Retrying, DownloadPhase.Pausing, DownloadPhase.Paused, DownloadPhase.Queued,
            DownloadPhase.Finalizing, DownloadPhase.Completed, DownloadPhase.Failed, DownloadPhase.Cancelled,
        ),
        DownloadPhase.Downloading to setOf(
            DownloadPhase.WaitingForNetwork, DownloadPhase.Retrying, DownloadPhase.Pausing,
            DownloadPhase.Paused, DownloadPhase.Queued, DownloadPhase.Finalizing, DownloadPhase.Completed,
            DownloadPhase.Failed, DownloadPhase.Cancelled, DownloadPhase.Starting, DownloadPhase.Resuming,
        ),
        DownloadPhase.Retrying to setOf(
            DownloadPhase.Starting, DownloadPhase.Resuming, DownloadPhase.Downloading,
            DownloadPhase.WaitingForNetwork, DownloadPhase.Paused, DownloadPhase.Queued,
            DownloadPhase.Failed, DownloadPhase.Cancelled,
        ),
        DownloadPhase.Finalizing to setOf(
            DownloadPhase.Completed, DownloadPhase.Failed, DownloadPhase.Retrying, DownloadPhase.Starting,
            DownloadPhase.Cancelled,
        ),
        DownloadPhase.Pausing to setOf(DownloadPhase.Paused, DownloadPhase.Cancelled, DownloadPhase.Queued),
        DownloadPhase.Paused to setOf(
            DownloadPhase.OnOffice, DownloadPhase.Queued, DownloadPhase.Resuming, DownloadPhase.Starting, DownloadPhase.Cancelled,
            DownloadPhase.Completed,
        ),
        DownloadPhase.Failed to setOf(
            DownloadPhase.OnOffice, DownloadPhase.Queued, DownloadPhase.Resuming, DownloadPhase.Starting, DownloadPhase.Cancelled,
            DownloadPhase.Completed,
        ),
        DownloadPhase.Completed to setOf(DownloadPhase.Cancelled),
        DownloadPhase.Cancelled to emptySet(),
    )

    fun canTransition(from: DownloadPhase, to: DownloadPhase): Boolean =
        from == to || to in transitions[from].orEmpty()

    /** The phase implied by a record that predates phases (or was written by Android/upstream). */
    fun phaseOf(item: DownloadItem): DownloadPhase =
        DownloadPhase.parse(item.transfer.phase)?.takeIf { it.status == item.status }
            ?: when (item.status) {
                DownloadStatus.Queued -> DownloadPhase.Queued
                DownloadStatus.Downloading -> DownloadPhase.Downloading
                DownloadStatus.Paused -> DownloadPhase.Paused
                DownloadStatus.Completed -> DownloadPhase.Completed
                DownloadStatus.Failed -> DownloadPhase.Failed
            }
}

/** Transfer details persisted next to a download so they survive relaunch. All fields optional. */
@Serializable
data class DownloadTransferInfo(
    val phase: String? = null,
    val retryAttempt: Int = 0,
    val maxRetryAttempts: Int = 0,
    val nextRetryAtEpochMs: Long? = null,
    /** null while unknown; false once the server is known not to support resuming. */
    val resumeSupported: Boolean? = null,
    val lastError: String? = null,
    /** Why already-downloaded bytes had to be discarded. Shown to the user, never silent. */
    val restartReason: String? = null,
)

/** Why a transfer stopped, which decides whether it is retried automatically. */
enum class DownloadFailureKind(val retryable: Boolean) {
    Network(true),
    ServerTemporary(true),
    /** The system interrupted a background transfer (force quit, low resources); resume data kept. */
    SystemInterrupted(true),
    SourceExpired(false),
    RangeNotSatisfiable(false),
    ResumeDataInvalid(false),
    InsufficientStorage(false),
    FileSystem(false),
    HttpPermanent(false),
    Cancelled(false),
    Unknown(false),
}

/** NSURLError* codes, duplicated here so the classification is testable off-device. */
object UrlErrorCodes {
    const val Cancelled = -999L
    const val BackgroundSessionWasDisconnected = -997L
    const val BackgroundSessionInUseByAnotherProcess = -996L
    const val TimedOut = -1001L
    const val CannotFindHost = -1003L
    const val CannotConnectToHost = -1004L
    const val NetworkConnectionLost = -1005L
    const val DnsLookupFailed = -1006L
    const val HttpTooManyRedirects = -1007L
    const val ResourceUnavailable = -1008L
    const val NotConnectedToInternet = -1009L
    const val InternationalRoamingOff = -1018L
    const val CallIsActive = -1019L
    const val DataNotAllowed = -1020L
    const val SecureConnectionFailed = -1200L
    const val CannotCreateFile = -3000L
    const val CannotOpenFile = -3001L
    const val CannotCloseFile = -3002L
    const val CannotWriteToFile = -3003L
    const val CannotRemoveFile = -3004L
    const val CannotMoveFile = -3005L
    const val DownloadDecodingFailedMidStream = -3006L
    const val DownloadDecodingFailedToComplete = -3007L
}

object DownloadFailureClassifier {
    fun fromHttpStatus(statusCode: Int): DownloadFailureKind? = when (statusCode) {
        in 200..299 -> null
        408, 425, 429, 500, 502, 503, 504, 520, 521, 522, 523, 524 -> DownloadFailureKind.ServerTemporary
        401, 403, 404, 410, 451 -> DownloadFailureKind.SourceExpired
        416 -> DownloadFailureKind.RangeNotSatisfiable
        else -> DownloadFailureKind.HttpPermanent
    }

    fun fromUrlError(code: Long, systemCancelReason: Long? = null): DownloadFailureKind = when (code) {
        UrlErrorCodes.Cancelled ->
            if (systemCancelReason != null) DownloadFailureKind.SystemInterrupted else DownloadFailureKind.Cancelled
        UrlErrorCodes.TimedOut,
        UrlErrorCodes.CannotFindHost,
        UrlErrorCodes.CannotConnectToHost,
        UrlErrorCodes.NetworkConnectionLost,
        UrlErrorCodes.DnsLookupFailed,
        UrlErrorCodes.ResourceUnavailable,
        UrlErrorCodes.NotConnectedToInternet,
        UrlErrorCodes.InternationalRoamingOff,
        UrlErrorCodes.CallIsActive,
        UrlErrorCodes.DataNotAllowed,
        UrlErrorCodes.SecureConnectionFailed,
        UrlErrorCodes.BackgroundSessionWasDisconnected,
        -> DownloadFailureKind.Network
        UrlErrorCodes.CannotCreateFile,
        UrlErrorCodes.CannotOpenFile,
        UrlErrorCodes.CannotCloseFile,
        UrlErrorCodes.CannotWriteToFile,
        UrlErrorCodes.CannotRemoveFile,
        UrlErrorCodes.CannotMoveFile,
        -> DownloadFailureKind.FileSystem
        else -> DownloadFailureKind.Unknown
    }
}

/**
 * Exponential backoff with jitter: attempt n waits a random time in [cap/2, cap] where
 * cap = min(maxDelay, baseDelay * 2^(n-1)). Bounded attempts, so a broken source never loops forever.
 */
data class DownloadRetryPolicy(
    val maxAttempts: Int = 6,
    val baseDelayMs: Long = 2_000L,
    val maxDelayMs: Long = 5 * 60_000L,
) {
    fun shouldRetry(attempt: Int, kind: DownloadFailureKind): Boolean = kind.retryable && attempt <= maxAttempts

    /** Delay before retry number [attempt] (1-based). */
    fun delayMs(attempt: Int, random: Random = Random.Default): Long {
        val exponent = (attempt - 1).coerceIn(0, 20)
        val cap = min(maxDelayMs, baseDelayMs * (1L shl exponent))
        val floor = cap / 2
        return floor + random.nextLong(cap - floor + 1)
    }
}

/** A parsed `Content-Range: bytes start-end/total` header (total null for `*`). */
data class ContentRange(val start: Long, val end: Long, val total: Long?) {
    companion object {
        fun parse(header: String?): ContentRange? {
            val value = header?.trim().orEmpty()
            if (!value.startsWith("bytes", ignoreCase = true)) return null
            val spec = value.substring(5).trim()
            val slash = spec.lastIndexOf('/')
            if (slash <= 0) return null
            val range = spec.substring(0, slash).trim()
            val total = spec.substring(slash + 1).trim().let { if (it == "*") null else it.toLongOrNull() ?: return null }
            if (range == "*") return null
            val dash = range.indexOf('-')
            if (dash <= 0) return null
            val start = range.substring(0, dash).toLongOrNull() ?: return null
            val end = range.substring(dash + 1).toLongOrNull() ?: return null
            if (start < 0 || end < start) return null
            if (total != null && end >= total) return null
            return ContentRange(start, end, total)
        }

        /** The total from an unsatisfied-range header (`bytes * /total`), used with HTTP 416. */
        fun parseUnsatisfiedTotal(header: String?): Long? {
            val value = header?.trim().orEmpty()
            if (!value.startsWith("bytes", ignoreCase = true)) return null
            val spec = value.substring(5).trim()
            if (!spec.startsWith("*/")) return null
            return spec.removePrefix("*/").trim().toLongOrNull()?.takeIf { it >= 0L }
        }
    }
}

/** Validators captured from the response that produced a partial file. */
@Serializable
data class ResourceValidators(
    val etag: String? = null,
    val lastModified: String? = null,
    val totalBytes: Long? = null,
) {
    val strongEtag: String?
        get() = etag?.trim()?.takeIf { it.isNotEmpty() && !it.startsWith("W/", ignoreCase = true) }

    /** Value for `If-Range`: a strong ETag, else Last-Modified. Weak ETags are not allowed there. */
    fun ifRangeValue(): String? = strongEtag ?: lastModified?.trim()?.takeIf { it.isNotEmpty() }

    val canValidateResume: Boolean
        get() = ifRangeValue() != null
}

sealed interface RangeResumeDecision {
    /** 206 for exactly the requested offset of the same resource: append. */
    data object Append : RangeResumeDecision

    /** 200: the server sent the whole (possibly changed) resource; replace the partial file. */
    data class ReplaceWithFullBody(val reason: String) : RangeResumeDecision

    /** 416 and the partial file already holds the whole resource. */
    data object AlreadyComplete : RangeResumeDecision

    /** The partial file cannot be continued safely; it must be discarded (explicitly). */
    data class Discard(val reason: String) : RangeResumeDecision

    /** Not a success response at all; handled as an HTTP failure. */
    data class HttpFailure(val statusCode: Int) : RangeResumeDecision
}

/**
 * Decides what to do with the response to `Range: bytes=[requestedStart]-` (+ `If-Range`). Never
 * appends unless the server proves the bytes continue the same resource at the right offset.
 */
object RangeResumeValidator {
    fun decide(
        requestedStart: Long,
        statusCode: Int,
        contentRangeHeader: String?,
        responseEtag: String?,
        responseLastModified: String?,
        stored: ResourceValidators?,
    ): RangeResumeDecision {
        when (statusCode) {
            206 -> {
                val range = ContentRange.parse(contentRangeHeader)
                    ?: return RangeResumeDecision.Discard("206 response without a valid Content-Range")
                if (range.start != requestedStart) {
                    return RangeResumeDecision.Discard(
                        "server resumed at byte ${range.start}, expected $requestedStart",
                    )
                }
                if (stored != null) {
                    val storedEtag = stored.strongEtag
                    val newEtag = responseEtag?.trim()?.takeIf { it.isNotEmpty() }
                    if (storedEtag != null && newEtag != null && storedEtag != newEtag) {
                        return RangeResumeDecision.Discard("remote file changed (ETag differs)")
                    }
                    if (storedEtag == null) {
                        val storedModified = stored.lastModified?.trim()
                        val newModified = responseLastModified?.trim()
                        if (storedModified != null && newModified != null && storedModified != newModified) {
                            return RangeResumeDecision.Discard("remote file changed (Last-Modified differs)")
                        }
                    }
                    if (stored.totalBytes != null && range.total != null && stored.totalBytes != range.total) {
                        return RangeResumeDecision.Discard("remote file size changed")
                    }
                    if (!stored.canValidateResume) {
                        return RangeResumeDecision.Discard(
                            "server gave no ETag or Last-Modified, so the partial file cannot be verified",
                        )
                    }
                } else {
                    return RangeResumeDecision.Discard("no validators stored for the partial file")
                }
                return RangeResumeDecision.Append
            }
            200 -> return RangeResumeDecision.ReplaceWithFullBody(
                if (requestedStart > 0L) {
                    "server ignored the resume request or the file changed; downloading it again"
                } else {
                    "full response"
                },
            )
            416 -> {
                val total = ContentRange.parseUnsatisfiedTotal(contentRangeHeader)
                return if (total != null && total == requestedStart) {
                    RangeResumeDecision.AlreadyComplete
                } else {
                    RangeResumeDecision.Discard("server rejected the resume position (HTTP 416)")
                }
            }
            else -> return RangeResumeDecision.HttpFailure(statusCode)
        }
    }

    /**
     * Whether the server accepts byte ranges, so a paused transfer can continue: a 206, or
     * `Accept-Ranges: bytes`. This drives the "server can't resume" label only. Whether a partial
     * file can be verified is decided per resume by [decide], and a resume that has to restart
     * says why. Requiring an ETag or Last-Modified here labelled debrid hosts "can't resume"
     * while their transfers resumed fine.
     */
    fun supportsResume(statusCode: Int, acceptRanges: String?): Boolean {
        if (statusCode == 206) return true
        return acceptRanges?.trim()?.lowercase() == "bytes"
    }
}

/** What a native transfer layer reports about one download when it is (re)started. */
data class NativeTaskSnapshot(
    val downloadId: String,
    val taskIdentifier: Long,
    val isLive: Boolean,
    val bytesReceived: Long,
    val bytesExpected: Long?,
)

enum class JournalState { Active, Paused, Interrupted, Completed, Failed }

data class JournalSnapshot(
    val downloadId: String,
    val fileName: String,
    val state: JournalState,
    val bytesReceived: Long,
)

sealed interface StartPlan {
    /** The final file is already in place (finished while the app was not running). */
    data object AlreadyCompleted : StartPlan

    /** A native task for this download is still alive: attach to it instead of starting another. */
    data class AdoptNativeTask(val taskIdentifier: Long) : StartPlan

    /** Continue from system resume data. */
    data object ResumeFromData : StartPlan

    /** Continue a validated partial file with an HTTP Range request. */
    data class RangeResume(val offset: Long) : StartPlan

    /** Nothing to continue from. [lostBytes] > 0 means progress existed and is being discarded. */
    data class StartFresh(val lostBytes: Long) : StartPlan
}

/**
 * Chooses how to (re)start a download from everything that survived the last process. The order
 * matters: a finished file wins, then a live task (avoids duplicate transfers), then resume data,
 * then a verifiable partial file. Starting from zero is the last resort.
 */
object DownloadStartPlanner {
    fun plan(
        nativeTask: NativeTaskSnapshot?,
        journal: JournalSnapshot?,
        finalFileExists: Boolean,
        hasResumeData: Boolean,
        partialFileBytes: Long,
        partialFileVerifiable: Boolean,
    ): StartPlan {
        if (finalFileExists && (journal == null || journal.state == JournalState.Completed || nativeTask == null)) {
            return StartPlan.AlreadyCompleted
        }
        if (nativeTask != null && nativeTask.isLive) return StartPlan.AdoptNativeTask(nativeTask.taskIdentifier)
        if (hasResumeData) return StartPlan.ResumeFromData
        if (partialFileBytes > 0L && partialFileVerifiable) return StartPlan.RangeResume(partialFileBytes)
        val lost = max(partialFileBytes, journal?.bytesReceived ?: 0L)
        return StartPlan.StartFresh(lostBytes = lost)
    }

    /**
     * Native tasks to cancel at launch: tasks whose download no longer exists, and duplicates
     * (an earlier build could start a second task for the same download). For duplicates the task
     * with the most progress is kept.
     */
    fun tasksToCancel(tasks: List<NativeTaskSnapshot>, knownDownloadIds: Set<String>): List<NativeTaskSnapshot> {
        val (known, unknown) = tasks.partition { it.downloadId in knownDownloadIds }
        val duplicates = known
            .filter { it.isLive }
            .groupBy { it.downloadId }
            .values
            .flatMap { group ->
                if (group.size <= 1) emptyList() else {
                    val keep = group.maxWith(compareBy<NativeTaskSnapshot> { it.bytesReceived }.thenBy { it.taskIdentifier })
                    group.filter { it !== keep }
                }
            }
        return unknown.filter { it.isLive } + duplicates
    }
}

/**
 * Smoothed throughput and ETA. Samples closer together than [minSampleIntervalMs] are merged so
 * bursty callbacks do not make the speed jump around; a transfer with no new bytes for
 * [stallAfterMs] reports zero instead of a stale speed.
 */
class ThroughputEstimator(
    private val smoothing: Double = 0.3,
    private val minSampleIntervalMs: Long = 750L,
    private val stallAfterMs: Long = 8_000L,
) {
    private var lastBytes: Long = -1L
    private var lastAtMs: Long = 0L
    private var lastProgressAtMs: Long = 0L
    private var smoothed: Double? = null

    val bytesPerSecond: Long?
        get() = smoothed?.toLong()

    fun sample(bytes: Long, atMs: Long): Long? {
        if (lastBytes < 0L || bytes < lastBytes) {
            lastBytes = bytes
            lastAtMs = atMs
            lastProgressAtMs = atMs
            smoothed = null
            return null
        }
        if (bytes > lastBytes) lastProgressAtMs = atMs
        val elapsed = atMs - lastAtMs
        if (elapsed < minSampleIntervalMs) return bytesPerSecond
        val instant = (bytes - lastBytes).toDouble() * 1_000.0 / elapsed.toDouble()
        smoothed = smoothed?.let { it + smoothing * (instant - it) } ?: instant
        lastBytes = bytes
        lastAtMs = atMs
        return bytesPerSecond
    }

    /** Called periodically without new bytes so a stalled transfer stops showing a speed. */
    fun tick(atMs: Long): Long? {
        if (lastBytes >= 0L && atMs - lastProgressAtMs >= stallAfterMs) smoothed = 0.0
        return bytesPerSecond
    }

    companion object {
        fun etaMs(remainingBytes: Long, bytesPerSecond: Long?): Long? {
            val speed = bytesPerSecond?.takeIf { it > 0L } ?: return null
            if (remainingBytes <= 0L) return 0L
            return remainingBytes * 1_000L / speed
        }
    }
}
