package com.nuvio.app.features.downloads

import com.nuvio.app.core.logging.InAppLogger
import kotlinx.cinterop.BetaInteropApi
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import platform.Foundation.NSData
import platform.Foundation.NSFileManager
import platform.Foundation.NSHomeDirectory
import platform.Foundation.NSString
import platform.Foundation.NSUTF8StringEncoding
import platform.Foundation.create
import platform.Foundation.dataUsingEncoding
import platform.Foundation.dataWithContentsOfFile
import platform.Foundation.writeToFile

// Fork (firefountain): durable per-download record of the native transfer.
//
// The download list itself lives in profile-scoped NSUserDefaults and is only loaded once the UI
// is up. iOS can relaunch the app in the background to deliver a finished transfer before that
// happens, so the native layer keeps its own small journal: enough to finalise a file, find its
// resume data and reconcile with the download list later. One JSON file per download, written
// atomically. Request URLs and headers are deliberately NOT stored here (they can carry tokens);
// they stay in the download list, which already held them before this change.

internal const val DOWNLOAD_SESSION_IDENTIFIER = "com.nuvio.app.downloads"

@Serializable
internal data class IosTransferRecord(
    val downloadId: String,
    val fileName: String,
    val sessionIdentifier: String = DOWNLOAD_SESSION_IDENTIFIER,
    val taskIdentifier: Long? = null,
    /** One of [JournalState] names. */
    val state: String = JournalState.Active.name,
    /** "background" (URLSession download task) or "legacy" (in-process data task). */
    val mode: String = MODE_BACKGROUND,
    val allowsCellular: Boolean = true,
    val bytesReceived: Long = 0L,
    val totalBytes: Long? = null,
    val validators: ResourceValidators? = null,
    val resumeSupported: Boolean? = null,
    val retryCount: Int = 0,
    /** Times the saved resume data was handed to URLSession without producing bytes yet. */
    val resumeAttempts: Int = 0,
    val lastError: String? = null,
    val localFileUri: String? = null,
    val createdAtEpochMs: Long,
    val updatedAtEpochMs: Long,
) {
    val journalState: JournalState
        get() = JournalState.entries.firstOrNull { it.name == state } ?: JournalState.Interrupted

    fun snapshot(): JournalSnapshot = JournalSnapshot(downloadId, fileName, journalState, bytesReceived)

    companion object {
        const val MODE_BACKGROUND = "background"
        const val MODE_LEGACY = "legacy"
    }
}

@OptIn(ExperimentalForeignApi::class, BetaInteropApi::class)
internal object IosTransferJournal {
    private const val TAG = "Downloads/iOS"
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    private val directory: String by lazy {
        val path = "${NSHomeDirectory().trimEnd('/')}/Library/Application Support/nuvio_download_journal"
        NSFileManager.defaultManager.createDirectoryAtPath(path, true, null, null)
        path
    }

    private fun pathFor(downloadId: String): String =
        "$directory/${downloadId.replace(Regex("[^A-Za-z0-9._-]"), "_")}.json"

    fun load(downloadId: String): IosTransferRecord? {
        val data = NSData.dataWithContentsOfFile(pathFor(downloadId)) ?: return null
        val text = NSString.create(data = data, encoding = NSUTF8StringEncoding)?.toString() ?: return null
        return runCatching { json.decodeFromString<IosTransferRecord>(text) }
            .onFailure { InAppLogger.warn(TAG, "journal record for $downloadId is unreadable: ${it.message}") }
            .getOrNull()
    }

    /** Atomic write (temp file + rename), so a crash never leaves half a record behind. */
    fun save(record: IosTransferRecord): Boolean {
        val text = json.encodeToString(IosTransferRecord.serializer(), record)
        val data = NSString.create(string = text).dataUsingEncoding(NSUTF8StringEncoding) ?: return false
        val ok = data.writeToFile(pathFor(record.downloadId), atomically = true)
        if (!ok) InAppLogger.warn(TAG, "could not write journal record for ${record.downloadId}")
        return ok
    }

    fun update(downloadId: String, transform: (IosTransferRecord) -> IosTransferRecord): IosTransferRecord? {
        val current = load(downloadId) ?: return null
        val updated = transform(current).copy(updatedAtEpochMs = DownloadsClock.nowEpochMs())
        save(updated)
        return updated
    }

    fun delete(downloadId: String) {
        val path = pathFor(downloadId)
        if (NSFileManager.defaultManager.fileExistsAtPath(path)) {
            NSFileManager.defaultManager.removeItemAtPath(path, null)
        }
    }

    fun all(): List<IosTransferRecord> {
        @Suppress("UNCHECKED_CAST")
        val names = NSFileManager.defaultManager.contentsOfDirectoryAtPath(directory, null) as? List<String>
            ?: return emptyList()
        return names
            .filter { it.endsWith(".json") }
            .mapNotNull { name -> load(name.removeSuffix(".json")) }
    }

    fun findByFileName(fileName: String): IosTransferRecord? = all().firstOrNull { it.fileName == fileName }
}
