package com.nuvio.app.features.downloads

import kotlinx.cinterop.BetaInteropApi
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.usePinned
import kotlinx.coroutines.runBlocking
import platform.Foundation.NSData
import platform.Foundation.NSFileManager
import platform.Foundation.NSHTTPURLResponse
import platform.Foundation.NSTemporaryDirectory
import platform.Foundation.NSURL
import platform.Foundation.NSURLSession
import platform.Foundation.NSUUID
import platform.Foundation.create
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * Upstream's audit of resumed iOS downloads that completed while still incomplete
 * (luqmanfadlli/NuvioMobile-Enhanced b057e1944, f76b1f5cc), ported onto the fork's in-process
 * downloader: a body that stops short of what the response promised must fail, keeping the bytes
 * for the retry, and a 416 body must not hide the status.
 */
@OptIn(BetaInteropApi::class, ExperimentalForeignApi::class)
class IosDownloadCompletionTest {
    private val validators = ResourceValidators(etag = "\"v1\"", lastModified = null, totalBytes = 10L)

    @Test
    fun shortPartialResponseFailsAndKeepsBytesForRetry() = runBlocking {
        withPartialFile { path ->
            val failure = assertFailsWith<LegacyAttemptFailure> {
                receiveRange(path, offset = 5, range = "bytes 5-7/10", body = "678")
            }
            assertEquals(DownloadFailureKind.Network, failure.kind)
            assertEquals(8L, partialFileSize(path))

            // The retry resumes from the kept bytes and finishes the file.
            assertEquals(206, receiveRange(path, offset = 8, range = "bytes 8-9/10", body = "90").statusCode)
            assertEquals(10L, partialFileSize(path))
        }
    }

    @Test
    fun partialResponseWithUnknownTotalDoesNotComplete() = runBlocking {
        withPartialFile { path ->
            // "bytes 5-7/*": Content-Length proves only the chunk arrived, never the whole file.
            assertFailsWith<LegacyAttemptFailure> {
                receiveRange(path, offset = 5, range = "bytes 5-7/*", body = "678")
            }
        }
    }

    @Test
    fun responseBodyDoesNotHideUnsatisfiedRangeStatus() = runBlocking {
        withPartialFile { path ->
            val result = receiveRange(
                path = path,
                offset = 10,
                range = "bytes */5",
                body = "Range not satisfiable",
                statusCode = 416,
            )
            assertEquals(416, result.statusCode)
            // The error body must never be appended to the partial file.
            assertEquals(5L, partialFileSize(path))
        }
    }

    private suspend fun withPartialFile(block: suspend (String) -> Unit) {
        val path = "${NSTemporaryDirectory().trimEnd('/')}/${NSUUID().UUIDString}.part"
        try {
            assertTrue(NSFileManager.defaultManager.createFileAtPath(path, contents = "12345".asData(), attributes = null))
            block(path)
        } finally {
            NSFileManager.defaultManager.removeItemAtPath(path, null)
        }
    }

    private suspend fun receiveRange(
        path: String,
        offset: Long,
        range: String,
        body: String,
        statusCode: Long = 206,
    ): LegacyDownloadResult {
        val url = NSURL(string = "https://example.com/video.mp4")
        val session = NSURLSession.sharedSession
        val task = session.dataTaskWithURL(url)
        val delegate = LegacyDownloadDelegate(
            downloadId = "test-${NSUUID().UUIDString}",
            resumeFromBytes = offset,
            storedValidators = validators,
            tempPath = path,
            onProgress = { _, _ -> },
        )
        val data = body.asData()
        val response = NSHTTPURLResponse(
            uRL = url,
            statusCode = statusCode,
            HTTPVersion = "HTTP/1.1",
            headerFields = mapOf(
                "Content-Range" to range,
                "Content-Length" to data.length.toString(),
                "ETag" to "\"v1\"",
            ),
        )

        try {
            delegate.URLSession(session, task, response) {}
            delegate.URLSession(session, task, data)
            delegate.URLSession(session, task, didCompleteWithError = null)
            return delegate.awaitCompletion()
        } finally {
            task.cancel()
        }
    }

    private fun partialFileSize(path: String): Long? =
        (NSFileManager.defaultManager.attributesOfItemAtPath(path, error = null)?.get("NSFileSize") as? Number)?.toLong()

    private fun String.asData(): NSData {
        val bytes = encodeToByteArray()
        return bytes.usePinned { NSData.create(bytes = it.addressOf(0), length = bytes.size.toULong()) }
    }
}
