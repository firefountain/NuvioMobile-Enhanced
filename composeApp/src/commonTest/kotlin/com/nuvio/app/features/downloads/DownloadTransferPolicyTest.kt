package com.nuvio.app.features.downloads

import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** The shape of a download record as an older build (or upstream) reads it. */
@Serializable
private data class OldItem(val id: String, val status: DownloadStatus, val fileName: String)

@Serializable
private data class OldPayload(val items: List<OldItem>)

// Fork (firefountain): tests for the platform-neutral download transfer rules.
class DownloadTransferPolicyTest {

    // ---------------------------------------------------------------- state machine

    @Test fun stateMachineAllowsTheNormalLifecycle() {
        val path = listOf(
            DownloadPhase.Queued, DownloadPhase.Starting, DownloadPhase.Downloading, DownloadPhase.Pausing,
            DownloadPhase.Paused, DownloadPhase.Resuming, DownloadPhase.Downloading, DownloadPhase.Retrying,
            DownloadPhase.Resuming, DownloadPhase.Downloading, DownloadPhase.Finalizing, DownloadPhase.Completed,
            DownloadPhase.Cancelled,
        )
        path.zipWithNext().forEach { (from, to) ->
            assertTrue(DownloadStateMachine.canTransition(from, to), "$from -> $to should be allowed")
        }
    }

    @Test fun stateMachineRejectsImpossibleTransitions() {
        assertFalse(DownloadStateMachine.canTransition(DownloadPhase.Completed, DownloadPhase.Downloading))
        assertFalse(DownloadStateMachine.canTransition(DownloadPhase.Cancelled, DownloadPhase.Queued))
        assertFalse(DownloadStateMachine.canTransition(DownloadPhase.Paused, DownloadPhase.Downloading))
        assertFalse(DownloadStateMachine.canTransition(DownloadPhase.Queued, DownloadPhase.Finalizing))
    }

    @Test fun everyPhaseExceptCancelledMapsToAPersistedStatus() {
        DownloadPhase.entries.forEach { phase ->
            if (phase == DownloadPhase.Cancelled) assertNull(phase.status) else assertTrue(phase.status != null)
        }
    }

    @Test fun phaseFallsBackToStatusWhenMissingUnknownOrStale() {
        assertEquals(DownloadPhase.Downloading, DownloadStateMachine.phaseOf(item(status = DownloadStatus.Downloading)))
        assertEquals(
            DownloadPhase.Paused,
            DownloadStateMachine.phaseOf(item(status = DownloadStatus.Paused, phase = "SomeFuturePhase")),
        )
        // A phase that contradicts the persisted status (e.g. written before a crash) is ignored.
        assertEquals(
            DownloadPhase.Failed,
            DownloadStateMachine.phaseOf(item(status = DownloadStatus.Failed, phase = DownloadPhase.Downloading.name)),
        )
        assertEquals(
            DownloadPhase.Retrying,
            DownloadStateMachine.phaseOf(item(status = DownloadStatus.Downloading, phase = DownloadPhase.Retrying.name)),
        )
    }

    // ---------------------------------------------------------------- retry policy

    @Test fun retryDelaysGrowExponentiallyWithinJitterBoundsAndCap() {
        val policy = DownloadRetryPolicy(maxAttempts = 10, baseDelayMs = 1_000L, maxDelayMs = 30_000L)
        val random = Random(42)
        for (attempt in 1..10) {
            val cap = minOf(30_000L, 1_000L shl (attempt - 1))
            repeat(50) {
                val delay = policy.delayMs(attempt, random)
                assertTrue(delay in cap / 2..cap, "attempt $attempt delay $delay outside [${cap / 2}, $cap]")
            }
        }
    }

    @Test fun retryDelaysAreJittered() {
        val policy = DownloadRetryPolicy()
        val delays = (1..20).map { policy.delayMs(4, Random(it)) }.toSet()
        assertTrue(delays.size > 5, "expected different delays, got $delays")
    }

    @Test fun retriesStopAtTheLimitAndNeverRetryPermanentErrors() {
        val policy = DownloadRetryPolicy(maxAttempts = 3)
        assertTrue(policy.shouldRetry(1, DownloadFailureKind.Network))
        assertTrue(policy.shouldRetry(3, DownloadFailureKind.ServerTemporary))
        assertFalse(policy.shouldRetry(4, DownloadFailureKind.Network))
        assertFalse(policy.shouldRetry(1, DownloadFailureKind.SourceExpired))
        assertFalse(policy.shouldRetry(1, DownloadFailureKind.InsufficientStorage))
        assertFalse(policy.shouldRetry(1, DownloadFailureKind.Cancelled))
    }

    @Test fun boundedRetryLoopTerminates() {
        val policy = DownloadRetryPolicy()
        var attempt = 0
        var retries = 0
        while (true) {
            attempt += 1
            if (!policy.shouldRetry(attempt, DownloadFailureKind.Network)) break
            retries += 1
            assertTrue(retries < 100)
        }
        assertEquals(policy.maxAttempts, retries)
    }

    // ---------------------------------------------------------------- classification

    @Test fun httpStatusesAreClassified() {
        assertNull(DownloadFailureClassifier.fromHttpStatus(200))
        assertNull(DownloadFailureClassifier.fromHttpStatus(206))
        assertEquals(DownloadFailureKind.ServerTemporary, DownloadFailureClassifier.fromHttpStatus(503))
        assertEquals(DownloadFailureKind.ServerTemporary, DownloadFailureClassifier.fromHttpStatus(429))
        assertEquals(DownloadFailureKind.SourceExpired, DownloadFailureClassifier.fromHttpStatus(403))
        assertEquals(DownloadFailureKind.SourceExpired, DownloadFailureClassifier.fromHttpStatus(410))
        assertEquals(DownloadFailureKind.RangeNotSatisfiable, DownloadFailureClassifier.fromHttpStatus(416))
        assertEquals(DownloadFailureKind.HttpPermanent, DownloadFailureClassifier.fromHttpStatus(400))
    }

    @Test fun urlErrorsAreClassified() {
        assertEquals(DownloadFailureKind.Network, DownloadFailureClassifier.fromUrlError(UrlErrorCodes.NetworkConnectionLost))
        assertEquals(DownloadFailureKind.Network, DownloadFailureClassifier.fromUrlError(UrlErrorCodes.NotConnectedToInternet))
        assertEquals(DownloadFailureKind.Network, DownloadFailureClassifier.fromUrlError(UrlErrorCodes.TimedOut))
        assertEquals(DownloadFailureKind.Cancelled, DownloadFailureClassifier.fromUrlError(UrlErrorCodes.Cancelled))
        assertEquals(
            DownloadFailureKind.SystemInterrupted,
            DownloadFailureClassifier.fromUrlError(UrlErrorCodes.Cancelled, systemCancelReason = 0L),
        )
        assertEquals(DownloadFailureKind.FileSystem, DownloadFailureClassifier.fromUrlError(UrlErrorCodes.CannotWriteToFile))
        assertEquals(DownloadFailureKind.Unknown, DownloadFailureClassifier.fromUrlError(-1L))
    }

    // ---------------------------------------------------------------- Content-Range

    @Test fun contentRangeParsing() {
        assertEquals(ContentRange(100, 199, 1000), ContentRange.parse("bytes 100-199/1000"))
        assertEquals(ContentRange(0, 9, null), ContentRange.parse("bytes 0-9/*"))
        assertNull(ContentRange.parse("bytes */1000"))
        assertNull(ContentRange.parse("bytes 200-100/1000"))
        assertNull(ContentRange.parse("bytes 0-1000/1000"))
        assertNull(ContentRange.parse("items 0-9/10"))
        assertNull(ContentRange.parse(null))
        assertEquals(1000L, ContentRange.parseUnsatisfiedTotal("bytes */1000"))
        assertNull(ContentRange.parseUnsatisfiedTotal("bytes 0-9/10"))
    }

    // ---------------------------------------------------------------- validators

    @Test fun ifRangePrefersStrongEtagAndNeverUsesWeakOnes() {
        assertEquals("\"abc\"", ResourceValidators(etag = "\"abc\"", lastModified = "lm").ifRangeValue())
        assertEquals("lm", ResourceValidators(etag = "W/\"abc\"", lastModified = "lm").ifRangeValue())
        assertNull(ResourceValidators(etag = "W/\"abc\"").ifRangeValue())
        assertFalse(ResourceValidators().canValidateResume)
    }

    @Test fun resumeSupportNeedsRangesAndAValidator() {
        val strong = ResourceValidators(etag = "\"v1\"")
        assertTrue(RangeResumeValidator.supportsResume(200, "bytes", strong))
        assertFalse(RangeResumeValidator.supportsResume(200, null, strong))
        assertFalse(RangeResumeValidator.supportsResume(200, "none", strong))
        assertFalse(RangeResumeValidator.supportsResume(200, "bytes", ResourceValidators()))
        assertTrue(RangeResumeValidator.supportsResume(206, null, strong))
    }

    // ---------------------------------------------------------------- Range responses

    private val stored = ResourceValidators(etag = "\"v1\"", lastModified = "Tue, 14 Nov 2023 22:13:20 GMT", totalBytes = 1000)

    private fun decide(status: Int, range: String?, etag: String? = "\"v1\"", lm: String? = stored.lastModified, validators: ResourceValidators? = stored) =
        RangeResumeValidator.decide(400, status, range, etag, lm, validators)

    @Test fun partialContentAtTheRightOffsetOfTheSameFileIsAppended() {
        assertEquals(RangeResumeDecision.Append, decide(206, "bytes 400-999/1000"))
    }

    @Test fun partialContentAtTheWrongOffsetIsDiscarded() {
        assertIs<RangeResumeDecision.Discard>(decide(206, "bytes 0-999/1000"))
        assertIs<RangeResumeDecision.Discard>(decide(206, null))
    }

    @Test fun changedRemoteResourceIsNeverAppended() {
        assertIs<RangeResumeDecision.Discard>(decide(206, "bytes 400-999/1000", etag = "\"v2\""))
        assertIs<RangeResumeDecision.Discard>(decide(206, "bytes 400-1199/1200"))
        val lmOnly = ResourceValidators(lastModified = "a", totalBytes = 1000)
        assertIs<RangeResumeDecision.Discard>(decide(206, "bytes 400-999/1000", etag = null, lm = "b", validators = lmOnly))
        assertEquals(RangeResumeDecision.Append, decide(206, "bytes 400-999/1000", etag = null, lm = "a", validators = lmOnly))
    }

    @Test fun partialFileWithoutValidatorsIsNotTrusted() {
        assertIs<RangeResumeDecision.Discard>(decide(206, "bytes 400-999/1000", validators = null))
        assertIs<RangeResumeDecision.Discard>(decide(206, "bytes 400-999/1000", validators = ResourceValidators(etag = "W/\"x\"")))
    }

    @Test fun fullResponseToARangeRequestReplacesThePartialFile() {
        val decision = decide(200, null)
        assertIs<RangeResumeDecision.ReplaceWithFullBody>(decision)
        assertTrue(decision.reason.contains("again"))
    }

    @Test fun rangeNotSatisfiableIsCompleteOnlyWhenTheFileIsWhole() {
        assertEquals(
            RangeResumeDecision.AlreadyComplete,
            RangeResumeValidator.decide(1000, 416, "bytes */1000", null, null, stored),
        )
        assertIs<RangeResumeDecision.Discard>(RangeResumeValidator.decide(1200, 416, "bytes */1000", null, null, stored))
        assertIs<RangeResumeDecision.Discard>(RangeResumeValidator.decide(1000, 416, null, null, null, stored))
    }

    @Test fun errorStatusesOnResumeAreHttpFailures() {
        assertEquals(RangeResumeDecision.HttpFailure(403), decide(403, null))
        assertEquals(RangeResumeDecision.HttpFailure(503), decide(503, null))
    }

    // ---------------------------------------------------------------- start planning / reconciliation

    private fun task(id: String = "d1", taskId: Long = 1, live: Boolean = true, bytes: Long = 0) =
        NativeTaskSnapshot(id, taskId, live, bytes, null)

    private fun journal(state: JournalState = JournalState.Active, bytes: Long = 0) = JournalSnapshot("d1", "f.mkv", state, bytes)

    @Test fun finishedFileWinsSoFinishedDownloadsAreNotRedownloaded() {
        assertEquals(
            StartPlan.AlreadyCompleted,
            DownloadStartPlanner.plan(null, journal(JournalState.Completed), finalFileExists = true, hasResumeData = true, 0, false),
        )
        // Interrupted finalisation: the file was moved into place but the record still says active.
        assertEquals(
            StartPlan.AlreadyCompleted,
            DownloadStartPlanner.plan(null, journal(JournalState.Active), finalFileExists = true, hasResumeData = false, 0, false),
        )
    }

    @Test fun liveNativeTaskIsAdoptedInsteadOfStartingADuplicate() {
        assertEquals(
            StartPlan.AdoptNativeTask(7),
            DownloadStartPlanner.plan(task(taskId = 7), journal(), finalFileExists = false, hasResumeData = true, 500, true),
        )
    }

    @Test fun resumeDataIsPreferredOverRangeAndFreshStarts() {
        assertEquals(
            StartPlan.ResumeFromData,
            DownloadStartPlanner.plan(task(live = false), journal(bytes = 900), false, hasResumeData = true, 500, true),
        )
    }

    @Test fun verifiablePartialFileResumesWithRange() {
        assertEquals(StartPlan.RangeResume(500), DownloadStartPlanner.plan(null, journal(), false, false, 500, true))
    }

    @Test fun restartFromZeroIsLastResortAndReportsLostBytes() {
        assertEquals(StartPlan.StartFresh(0), DownloadStartPlanner.plan(null, null, false, false, 0, false))
        assertEquals(StartPlan.StartFresh(500), DownloadStartPlanner.plan(null, journal(), false, false, 500, false))
        assertEquals(StartPlan.StartFresh(800), DownloadStartPlanner.plan(null, journal(bytes = 800), false, false, 0, false))
    }

    @Test fun orphanAndDuplicateNativeTasksAreCancelledKeepingTheMostProgress() {
        val keep = task("d1", taskId = 2, bytes = 900)
        val duplicate = task("d1", taskId = 3, bytes = 100)
        val orphan = task("gone", taskId = 4)
        val other = task("d2", taskId = 5)
        val finishedOrphan = task("gone2", taskId = 6, live = false)
        val cancel = DownloadStartPlanner.tasksToCancel(listOf(keep, duplicate, orphan, other, finishedOrphan), setOf("d1", "d2"))
        assertEquals(setOf(duplicate, orphan), cancel.toSet())
    }

    // ---------------------------------------------------------------- throughput

    @Test fun throughputIsSmoothedAndEtaComputed() {
        val estimator = ThroughputEstimator(smoothing = 0.5, minSampleIntervalMs = 0L)
        assertNull(estimator.sample(0, 0))
        assertEquals(1_000_000L, estimator.sample(1_000_000, 1_000))
        // A burst to 3 MB/s moves the estimate halfway, not all the way.
        assertEquals(2_000_000L, estimator.sample(4_000_000, 2_000))
        assertEquals(5_000L, ThroughputEstimator.etaMs(10_000_000, 2_000_000))
        assertNull(ThroughputEstimator.etaMs(10, 0))
        assertEquals(0L, ThroughputEstimator.etaMs(0, 5))
    }

    @Test fun closeSamplesAreMergedSoSpeedDoesNotFlicker() {
        val estimator = ThroughputEstimator(smoothing = 1.0, minSampleIntervalMs = 1_000L)
        estimator.sample(0, 0)
        assertNull(estimator.sample(5_000_000, 100)) // too soon: no estimate from a 100 ms burst
        assertEquals(1_000_000L, estimator.sample(1_000_000, 1_000))
    }

    @Test fun stalledTransferReportsZeroAndRestartResets() {
        val estimator = ThroughputEstimator(minSampleIntervalMs = 0L, stallAfterMs = 5_000L)
        estimator.sample(0, 0)
        estimator.sample(1_000_000, 1_000)
        assertTrue((estimator.tick(3_000) ?: 0L) > 0L)
        assertEquals(0L, estimator.tick(7_000))
        assertNull(estimator.sample(10, 8_000)) // bytes went backwards: a restart, start over
    }

    // ---------------------------------------------------------------- persistence compatibility

    @Test fun recordsWrittenBeforeTheForkStillDecode() {
        val legacy = """{"items":[{"id":"a","contentType":"movie","parentMetaId":"tt1","parentMetaType":"movie",""" +
            """"videoId":"tt1","title":"T","streamTitle":"s","providerName":"p","sourceUrl":"https://x/y.mkv",""" +
            """"fileName":"T_a.mkv","status":"Downloading","downloadedBytes":5,"createdAtEpochMs":1,"updatedAtEpochMs":2}]}"""
        val decoded = DownloadsCodec.decodePayload(legacy).items.single()
        assertEquals(DownloadStatus.Downloading, decoded.status)
        assertEquals(DownloadTransferInfo(), decoded.transfer)
    }

    @Test fun forkRecordsRoundTripAndUnknownFieldsAreIgnored() {
        val original = item(status = DownloadStatus.Downloading, phase = DownloadPhase.Retrying.name).let {
            it.copy(transfer = it.transfer.copy(retryAttempt = 2, resumeSupported = false, restartReason = "why"))
        }
        val encoded = DownloadsCodec.encodePayload(listOf(original))
        assertEquals(original, DownloadsCodec.decodePayload(encoded).items.single())
        val withFutureField = encoded.replace("\"retryAttempt\"", "\"someFutureField\":1,\"retryAttempt\"")
        assertEquals(original, DownloadsCodec.decodePayload(withFutureField).items.single())
    }

    @Test fun olderBuildsCanStillReadForkRecords() {
        val encoded = DownloadsCodec.encodePayload(listOf(item(status = DownloadStatus.Paused, phase = "Paused")))
        val old = Json { ignoreUnknownKeys = true }.decodeFromString(OldPayload.serializer(), encoded)
        assertEquals(DownloadStatus.Paused, old.items.single().status)
    }

    @Test fun oneCorruptRecordDoesNotDropTheOthers() {
        val good = DownloadsCodec.encodePayload(listOf(item(status = DownloadStatus.Completed)))
        val mixed = good.replace("{\"items\":[", "{\"items\":[{\"id\":\"broken\"},")
        assertEquals(listOf("a"), DownloadsCodec.decodePayload(mixed).items.map { it.id })
    }

    private fun item(status: DownloadStatus, phase: String? = null) = DownloadItem(
        id = "a",
        contentType = "movie",
        parentMetaId = "tt1",
        parentMetaType = "movie",
        videoId = "tt1",
        title = "T",
        streamTitle = "s",
        providerName = "p",
        sourceUrl = "https://x/y.mkv",
        fileName = "T_a.mkv",
        status = status,
        createdAtEpochMs = 1,
        updatedAtEpochMs = 2,
        transfer = DownloadTransferInfo(phase = phase),
    )
}
