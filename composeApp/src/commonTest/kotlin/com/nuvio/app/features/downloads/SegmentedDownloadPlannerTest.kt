package com.nuvio.app.features.downloads

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SegmentedDownloadPlannerTest {
    private fun probe(
        status: Int,
        acceptRanges: String? = null,
        contentRange: String? = null,
        contentLength: Long? = null,
    ) = SegmentProbeResult(status, acceptRanges, contentRange, contentLength, etag = "\"abc\"", lastModified = null)

    @Test fun `plan covers the file exactly with the remainder in the last part`() {
        val spans = SegmentedDownloadPlanner.plan(1_000_000_003L, 4)
        assertEquals(4, spans.size)
        assertEquals(0L, spans.first().start)
        assertEquals(1_000_000_002L, spans.last().endInclusive)
        spans.zipWithNext().forEach { (a, b) -> assertEquals(a.endInclusive + 1, b.start) }
        assertEquals(1_000_000_003L, spans.sumOf { it.length })
        assertEquals(250_000_003L, spans.last().length)
    }

    @Test fun `plan never makes empty parts`() {
        val spans = SegmentedDownloadPlanner.plan(3L, 4)
        assertEquals(3, spans.size)
        assertTrue(spans.all { it.length == 1L })
    }

    @Test fun `range header is inclusive`() {
        assertEquals("bytes=100-199", ByteSpan(100, 199).rangeHeader())
    }

    @Test fun `segments a large file served with byte ranges`() {
        assertTrue(SegmentedDownloadPlanner.shouldSegment(probe(206, contentRange = "bytes 0-0/682786297")))
        assertTrue(SegmentedDownloadPlanner.shouldSegment(probe(200, acceptRanges = "bytes", contentLength = 682_786_297)))
    }

    @Test fun `does not segment small files or servers without ranges`() {
        assertFalse(SegmentedDownloadPlanner.shouldSegment(probe(206, contentRange = "bytes 0-0/150000000")))
        assertFalse(SegmentedDownloadPlanner.shouldSegment(probe(200, contentLength = 900_000_000)))
        assertFalse(SegmentedDownloadPlanner.shouldSegment(probe(200, acceptRanges = "none", contentLength = 900_000_000)))
        assertFalse(SegmentedDownloadPlanner.shouldSegment(probe(206, contentRange = "bytes 0-0/*")))
        assertFalse(SegmentedDownloadPlanner.shouldSegment(probe(404, acceptRanges = "bytes", contentLength = 900_000_000)))
    }

    @Test fun `probe total comes from content range for a 206`() {
        assertEquals(682_786_297L, probe(206, contentRange = "bytes 0-0/682786297", contentLength = 1).totalBytes)
        assertEquals(42L, probe(200, contentLength = 42).totalBytes)
    }

    @Test fun `accepts only the exact requested range`() {
        val span = ByteSpan(250, 499)
        assertEquals(SegmentResponseCheck.Ok, SegmentedDownloadPlanner.checkResponse(span, 206, "bytes 250-499/1000", 1000))
        assertIs<SegmentResponseCheck.Mismatch>(SegmentedDownloadPlanner.checkResponse(span, 200, null, 1000))
        assertIs<SegmentResponseCheck.Mismatch>(SegmentedDownloadPlanner.checkResponse(span, 206, "bytes 250-999/1000", 1000))
        assertIs<SegmentResponseCheck.Mismatch>(SegmentedDownloadPlanner.checkResponse(span, 206, "bytes 0-249/1000", 1000))
        assertIs<SegmentResponseCheck.Mismatch>(SegmentedDownloadPlanner.checkResponse(span, 206, "bytes 250-499/2000", 1000))
        assertIs<SegmentResponseCheck.Mismatch>(SegmentedDownloadPlanner.checkResponse(span, 206, null, 1000))
    }

    @Test fun `assembly orders parts by position`() {
        val spans = SegmentedDownloadPlanner.plan(10L, 3)
        val parts = listOf(spans[2] to "c", spans[0] to "a", spans[1] to "b")
        val lengths = mapOf("a" to spans[0].length, "b" to spans[1].length, "c" to spans[2].length)
        assertEquals(listOf("a", "b", "c"), SegmentedDownloadPlanner.assemblyOrder(parts, { lengths[it] }, 10L))
    }

    @Test fun `assembly refuses missing or short parts`() {
        val spans = SegmentedDownloadPlanner.plan(10L, 3)
        val lengths = mapOf("a" to spans[0].length, "b" to spans[1].length, "c" to spans[2].length)
        assertNull(SegmentedDownloadPlanner.assemblyOrder(listOf(spans[0] to "a", spans[2] to "c"), { lengths[it] }, 10L))
        assertNull(SegmentedDownloadPlanner.assemblyOrder(listOf(spans[0] to "a", spans[1] to "b", spans[2] to "c"), { if (it == "b") 1L else lengths[it] }, 10L))
        assertNull(SegmentedDownloadPlanner.assemblyOrder(listOf(spans[0] to "a", spans[1] to "b", spans[2] to "c"), { lengths[it] }, 11L))
    }

    @Test fun `progress counts finished parts in full`() {
        val spans = SegmentedDownloadPlanner.plan(400L, 4)
        assertEquals(100L + 30L + 0L + 100L, SegmentedDownloadPlanner.aggregateProgress(spans, setOf(0, 3), mapOf(1 to 30L, 3 to 5L)))
        assertEquals(100L, SegmentedDownloadPlanner.aggregateProgress(spans, emptySet(), mapOf(0 to 500L)))
    }

    @Test fun `relayed torrents are not split`() {
        assertTrue(SegmentedDownloadPlanner.isRelayedTorrent("https://seed-1.example.test/stream_magnet?token=x", emptyList()))
        assertTrue(SegmentedDownloadPlanner.isRelayedTorrent("https://cdn.example.test/f.mkv", listOf("Deepbrid", "⚡Premium | H.264 | 600.2 MB · 👥48")))
        assertFalse(SegmentedDownloadPlanner.isRelayedTorrent("https://www.example.test/stremio/play/abc", listOf("Deepbrid 1080p", "⚡Premium / WEB-DL · 1.38 GB · MKV")))
    }
}
