package com.nuvio.app.features.downloads

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.usePinned
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import platform.Foundation.NSData
import platform.Foundation.NSURL
import platform.Foundation.create
import platform.Foundation.dataWithContentsOfURL
import platform.Foundation.writeToFile
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * Fork (firefountain): drives the real in-process ("legacy") downloader against the controlled test
 * server (scripts/download-test-server.py on 127.0.0.1:18080) and checks every byte of the result.
 *
 * The background-URLSession path cannot run here: background sessions need an installed app, and
 * these tests run as a bare executable in the simulator. That path is covered by the pure planner /
 * validator tests and by the physical-device checklist.
 *
 * Without the server these tests print "SKIPPED integration" and pass; CI starts the server and
 * fails the job if that marker appears.
 */
@OptIn(ExperimentalForeignApi::class)
class IosLegacyDownloadIntegrationTest {
    private val server = "http://127.0.0.1:18080"

    private fun serverAvailable(): Boolean {
        val data = NSURL.URLWithString("$server/health")?.let { NSData.dataWithContentsOfURL(it) }
        if (data == null) println("SKIPPED integration: download test server is not running on $server")
        return data != null
    }

    private sealed interface Result {
        data class Success(val uri: String, val bytes: Long?) : Result
        data class Failure(val message: String) : Result
    }

    private var counter = 0

    private fun item(query: String, size: Long, name: String): DownloadItem {
        counter += 1
        val id = "it-$name-${DownloadsClock.nowEpochMs()}-$counter"
        return DownloadItem(
            id = id,
            contentType = "movie",
            parentMetaId = "tt-$id",
            parentMetaType = "movie",
            videoId = id,
            title = name,
            streamTitle = "test",
            providerName = "test",
            sourceUrl = "$server/file/$size${if (query.isEmpty()) "" else "?$query"}",
            fileName = "${name}_$id.bin",
            status = DownloadStatus.Downloading,
            createdAtEpochMs = 1,
            updatedAtEpochMs = 1,
        )
    }

    private fun download(item: DownloadItem, timeoutMs: Long = 90_000): Result = runBlocking {
        DownloadsSettingsRepository.ensureLoaded()
        DownloadsSettingsRepository.setBackgroundDownloads(false)
        DownloadsSettingsRepository.setAllowMobileDataDownloads(true)
        val done = CompletableDeferred<Result>()
        DownloadsPlatformDownloader.start(
            request = DownloadPlatformRequest(item),
            onProgress = { _, _ -> },
            onSuccess = { uri, bytes -> done.complete(Result.Success(uri, bytes)) },
            onFailure = { message -> done.complete(Result.Failure(message)) },
            onPaused = {},
            onQueued = {},
        )
        withTimeout(timeoutMs) { done.await() }
    }

    private fun assertDownloaded(result: Result, size: Long) {
        val success = result as? Result.Success ?: fail("expected success, got $result")
        val path = NSURL(string = success.uri).path ?: fail("bad uri ${success.uri}")
        assertTrue(contentMatchesPattern(path, size), "downloaded bytes differ from the server's resource")
        DownloadsPlatformDownloader.removeFile(success.uri)
    }

    private fun partialPath(item: DownloadItem): String =
        resolveDownloadsBaseDirectory().withAccess { "$it/${item.fileName}.part" }

    private fun seedPartial(item: DownloadItem, bytes: Long, validators: ResourceValidators?) {
        val path = partialPath(item)
        val data = ByteArray(bytes.toInt()) { patternByte(it) }
        val nsData = data.usePinned { pinned -> NSData.create(bytes = pinned.addressOf(0), length = data.size.toULong()) }
        assertTrue(nsData.writeToFile(path, atomically = true), "could not seed the partial file")
        val now = DownloadsClock.nowEpochMs()
        IosTransferJournal.save(
            IosTransferRecord(
                downloadId = item.id,
                fileName = item.fileName,
                mode = IosTransferRecord.MODE_LEGACY,
                validators = validators,
                createdAtEpochMs = now,
                updatedAtEpochMs = now,
            ),
        )
    }

    @Test fun completeDownloadMatchesTheServerResource() {
        if (!serverAvailable()) return
        val size = 3_000_000L
        assertDownloaded(download(item("", size, "plain")), size)
    }

    @Test fun droppedConnectionIsRetriedAndResumedWithoutCorruption() {
        if (!serverAvailable()) return
        val size = 4_000_000L
        // The first two requests die mid-body; the retries resume with Range + If-Range.
        assertDownloaded(download(item("drop_after=1500000&drops=2", size, "drop")), size)
    }

    @Test fun temporaryServerErrorsAreRetried() {
        if (!serverAvailable()) return
        val size = 500_000L
        assertDownloaded(download(item("fail=2", size, "503")), size)
    }

    @Test fun expiredSourceFailsWithoutRetryingForever() {
        if (!serverAvailable()) return
        val result = download(item("status=403", 1_000, "expired"), timeoutMs = 20_000)
        assertTrue(result is Result.Failure, "a 403 must fail, got $result")
        assertTrue((result as Result.Failure).message.contains("403"))
    }

    @Test fun verifiedPartialFileIsResumedNotRestarted() {
        if (!serverAvailable()) return
        val size = 2_000_000L
        val item = item("", size, "resume")
        seedPartial(item, 1_200_000, ResourceValidators(etag = "\"v1-$size\"", totalBytes = size))
        assertDownloaded(download(item), size)
    }

    @Test fun partialFileOfAChangedResourceIsDiscardedNotAppended() {
        if (!serverAvailable()) return
        val size = 2_000_000L
        val item = item("etag=v2", size, "changed")
        // Partial bytes recorded against an older version of the resource.
        seedPartial(item, 700_000, ResourceValidators(etag = "\"v1\"", totalBytes = size))
        assertDownloaded(download(item), size)
    }

    @Test fun partialFileWithoutValidatorsIsNeverBlindlyAppended() {
        if (!serverAvailable()) return
        val size = 1_000_000L
        val item = item("", size, "unverified")
        seedPartial(item, 300_000, validators = null)
        assertDownloaded(download(item), size)
    }

    @Test fun serverWithoutRangeSupportStillCompletes() {
        if (!serverAvailable()) return
        val size = 1_500_000L
        val item = item("noranges=1&drop_after=600000", size, "noranges")
        assertDownloaded(download(item), size)
    }

    @Test fun alreadyCompletePartialFileIsFinalisedVia416() {
        if (!serverAvailable()) return
        val size = 800_000L
        val item = item("", size, "complete416")
        seedPartial(item, size, ResourceValidators(etag = "\"v1-$size\"", totalBytes = size))
        assertDownloaded(download(item), size)
    }

    @Test fun slowTransferCompletes() {
        if (!serverAvailable()) return
        val size = 400_000L
        assertDownloaded(download(item("rate=200000", size, "slow")), size)
    }

    @Test fun retryCountIsBounded() {
        if (!serverAvailable()) return
        val result = download(item("fail=100", 1_000, "alwaysdown"), timeoutMs = 600_000)
        assertTrue(result is Result.Failure, "a permanently failing server must eventually fail, got $result")
    }
}
