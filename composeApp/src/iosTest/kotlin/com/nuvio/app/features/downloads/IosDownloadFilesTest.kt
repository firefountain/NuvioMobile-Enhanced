package com.nuvio.app.features.downloads

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.get
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.usePinned
import platform.Foundation.NSData
import platform.Foundation.NSFileManager
import platform.Foundation.NSHomeDirectory
import platform.Foundation.NSPropertyListBinaryFormat_v1_0
import platform.Foundation.NSPropertyListSerialization
import platform.Foundation.create
import platform.Foundation.dataWithContentsOfFile
import platform.Foundation.writeToFile
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

// Fork (firefountain): on-simulator tests for the iOS download journal and file handling.
@OptIn(ExperimentalForeignApi::class)
class IosDownloadFilesTest {
    private val scratch = "${NSHomeDirectory()}/tmp/nuvio-download-tests"

    @BeforeTest fun setUp() {
        NSFileManager.defaultManager.removeItemAtPath(scratch, null)
        NSFileManager.defaultManager.createDirectoryAtPath(scratch, true, null, null)
        IosTransferJournal.all().filter { it.downloadId.startsWith("test-") }.forEach { IosTransferJournal.delete(it.downloadId) }
    }

    @AfterTest fun tearDown() {
        NSFileManager.defaultManager.removeItemAtPath(scratch, null)
    }

    @Test fun journalRecordsSurviveAReloadAndCanBeFoundByFile() {
        val record = IosTransferRecord(
            downloadId = "test-1",
            fileName = "Movie_test-1.mkv",
            taskIdentifier = 12,
            bytesReceived = 500,
            totalBytes = 1000,
            validators = ResourceValidators(etag = "\"v1\""),
            createdAtEpochMs = 1,
            updatedAtEpochMs = 1,
        )
        assertTrue(IosTransferJournal.save(record))
        assertEquals(record, IosTransferJournal.load("test-1"))
        assertEquals("test-1", IosTransferJournal.findByFileName("Movie_test-1.mkv")?.downloadId)

        val updated = IosTransferJournal.update("test-1") { it.copy(state = JournalState.Completed.name) }
        assertEquals(JournalState.Completed, updated?.journalState)
        assertEquals(JournalState.Completed, IosTransferJournal.load("test-1")?.journalState)

        IosTransferJournal.delete("test-1")
        assertNull(IosTransferJournal.load("test-1"))
    }

    @Test fun journalToleratesUnknownStatesAndFields() {
        val record = IosTransferRecord(downloadId = "test-2", fileName = "f", state = "FutureState", createdAtEpochMs = 1, updatedAtEpochMs = 1)
        IosTransferJournal.save(record)
        assertEquals(JournalState.Interrupted, IosTransferJournal.load("test-2")?.journalState)
        IosTransferJournal.delete("test-2")
    }

    @Test fun moveOrCopyMovesWholeFiles() {
        val from = writeFile("from.bin", 300_000)
        assertTrue(moveOrCopy(from, "$scratch/to.bin"))
        assertFalse(fileExists(from))
        assertEquals(300_000L, fileSizeOrNull("$scratch/to.bin"))
        assertFalse(fileExists("$scratch/to.bin.copying"))
    }

    @Test fun copyByAppendingAppendsExactly() {
        val first = writeFile("part.bin", 1_000, offset = 0)
        val second = writeFile("rest.bin", 2_345, offset = 1_000)
        assertTrue(copyByAppending(second, first))
        assertEquals(3_345L, fileSizeOrNull(first))
        assertTrue(contentMatchesPattern(first, 3_345))
        assertFalse(fileExists(second))
    }

    @Test fun corruptResumeDataIsRejectedAndRemovedButValidDataIsOnlyPeeked() {
        val fileName = "Resume_test-3.mkv"
        removeResumeData(fileName)
        writeResumeData(fileName, bytes(100), cellular = false)
        assertNull(peekResumeData(fileName), "random bytes must never reach URLSession")
        assertNull(peekResumeData(fileName))

        val plist = NSPropertyListSerialization.dataWithPropertyList(
            mapOf("NSURLSessionResumeBytesReceived" to 500, "NSURLSessionDownloadURL" to "https://example.test/x"),
            NSPropertyListBinaryFormat_v1_0,
            0uL,
            null,
        )!!
        writeResumeData(fileName, plist, cellular = false)
        assertNotNull(peekResumeData(fileName))
        assertNotNull(peekResumeData(fileName), "peeking must not delete resume data")
        removeResumeData(fileName)
        assertNull(peekResumeData(fileName))
    }

    @Test fun unclaimedFinishedFilesAreKeptAndRestored() {
        val tmp = writeFile("CFNetworkDownload.tmp", 4_096)
        IosDownloadQuarantine.keep(tmp, "test-4")
        assertFalse(fileExists(tmp))
        val destination = "$scratch/Restored_test-4.mkv"
        assertTrue(IosDownloadQuarantine.restoreInto("test-4", destination))
        assertEquals(4_096L, fileSizeOrNull(destination))
        assertFalse(IosDownloadQuarantine.restoreInto("test-4", "$scratch/again.mkv"))
    }

    @Test fun plannerAndJournalAgreeOnAFinalisedDownload() {
        val record = IosTransferRecord(downloadId = "test-5", fileName = "f", state = JournalState.Completed.name, createdAtEpochMs = 1, updatedAtEpochMs = 1)
        assertEquals(
            StartPlan.AlreadyCompleted,
            DownloadStartPlanner.plan(null, record.snapshot(), finalFileExists = true, hasResumeData = false, 0, false),
        )
    }

    // ---------------------------------------------------------------- helpers

    private fun writeFile(name: String, size: Int, offset: Int = 0): String {
        val path = "$scratch/$name"
        val bytes = ByteArray(size) { i -> patternByte(offset + i) }
        bytes.toNSData().writeToFile(path, atomically = true)
        return path
    }

    private fun bytes(size: Int) = ByteArray(size) { (it * 7).toByte() }.toNSData()

    private fun ByteArray.toNSData(): NSData = usePinned { NSData.create(bytes = it.addressOf(0), length = size.toULong()) }
}

internal fun patternByte(index: Long): Byte = ((index * 31 + 7) % 251).toByte()
internal fun patternByte(index: Int): Byte = patternByte(index.toLong())

/** True when the file holds exactly the test server's deterministic byte stream. */
@OptIn(ExperimentalForeignApi::class)
internal fun contentMatchesPattern(path: String, expectedSize: Long): Boolean {
    val data = NSData.dataWithContentsOfFile(path) ?: return false
    if (data.length.toLong() != expectedSize) return false
    if (expectedSize == 0L) return true
    val bytes = data.bytes?.reinterpret<ByteVar>() ?: return false
    for (i in 0 until expectedSize) {
        if (bytes[i] != patternByte(i)) return false
    }
    return true
}
