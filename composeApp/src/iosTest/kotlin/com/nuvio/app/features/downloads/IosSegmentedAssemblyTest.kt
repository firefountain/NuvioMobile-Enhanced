package com.nuvio.app.features.downloads

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.usePinned
import platform.Foundation.NSData
import platform.Foundation.NSFileManager
import platform.Foundation.NSHomeDirectory
import platform.Foundation.create
import platform.Foundation.writeToFile
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

// Fork (firefountain): joining multi-connection parts on disk.
@OptIn(ExperimentalForeignApi::class)
class IosSegmentedAssemblyTest {
    private val scratch = "${NSHomeDirectory()}/tmp/nuvio-segment-tests"

    @BeforeTest fun setUp() {
        NSFileManager.defaultManager.removeItemAtPath(scratch, null)
        NSFileManager.defaultManager.createDirectoryAtPath(scratch, true, null, null)
    }

    @AfterTest fun tearDown() {
        NSFileManager.defaultManager.removeItemAtPath(scratch, null)
        IosSegmentJournal.all().filter { it.downloadId.startsWith("test-") }.forEach { IosSegmentJournal.delete(it.downloadId) }
    }

    @Test fun partsWrittenOutOfOrderJoinIntoTheOriginalBytes() {
        val total = 1_000_003L
        val spans = SegmentedDownloadPlanner.plan(total)
        // Parts arrive in any order; each holds exactly its span of the deterministic pattern.
        val parts = spans.indices.reversed().map { index ->
            val span = spans[index]
            spans[index] to writePart(segmentPartPath(scratch, "movie.mkv", index), span)
        }
        val ordered = assertNotNull(SegmentedDownloadPlanner.assemblyOrder(parts, ::fileSizeOrNull, total))
        val joined = "$scratch/movie.mkv"
        ordered.forEach { assertTrue(appendFileKeepingSource(it, joined)) }
        assertEquals(total, fileSizeOrNull(joined))
        assertTrue(contentMatchesPattern(joined, total))
        // Sources stay until the caller has verified the joined file.
        assertTrue(ordered.all { NSFileManager.defaultManager.fileExistsAtPath(it) })
    }

    @Test fun segmentRecordsSurviveAReload() {
        val spans = SegmentedDownloadPlanner.plan(800_000_000L)
        val record = SegmentedTransferRecord(
            downloadId = "test-seg-1",
            fileName = "episode.mkv",
            totalBytes = 800_000_000L,
            validators = ResourceValidators(etag = "\"v1\""),
            segments = spans.mapIndexed { i, span -> SegmentRecord(i, span.start, span.endInclusive) },
            createdAtEpochMs = 1L,
            updatedAtEpochMs = 1L,
        )
        assertTrue(IosSegmentJournal.save(record))
        IosSegmentJournal.update("test-seg-1") { it.withSegment(2) { s -> s.copy(done = true, bytesReceived = s.span.length) } }
        val loaded = assertNotNull(IosSegmentJournal.load("test-seg-1"))
        assertEquals(listOf(false, false, true, false), loaded.segments.map { it.done })
        assertEquals(SegmentedState.Active, loaded.segmentedState)
        assertTrue(loaded.isResumable)
        assertEquals(spans, loaded.segments.map { it.span })
    }

    private fun writePart(path: String, span: ByteSpan): String {
        val bytes = ByteArray(span.length.toInt()) { i -> patternByte(span.start + i) }
        bytes.usePinned { NSData.create(bytes = it.addressOf(0), length = bytes.size.toULong()) }.writeToFile(path, atomically = true)
        return path
    }
}
