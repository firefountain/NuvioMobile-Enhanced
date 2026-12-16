package com.nuvio.app.features.downloads

// Fork (firefountain): multi-connection ("segmented") downloads.
//
// Debrid servers limit the speed of each connection, not of the account: one Usenet link measured
// 13.4 MB/s over one connection and about 22 MB/s over four parallel Range requests. A large file
// whose server serves byte ranges is therefore split into a few contiguous parts, each fetched by
// its own background transfer, and the parts are joined in order once all of them have finished.
// This file holds the platform-free rules; the iOS engine lives in IosSegmentedDownloads.ios.kt.

/** An inclusive byte range `[start, endInclusive]` of the file. */
data class ByteSpan(val start: Long, val endInclusive: Long) {
    init {
        require(start >= 0L && endInclusive >= start) { "invalid span $start-$endInclusive" }
    }

    val length: Long get() = endInclusive - start + 1

    /** The `Range` request header value for this span. */
    fun rangeHeader(): String = "bytes=$start-$endInclusive"
}

/** What a probe of the source learned about it: enough to decide whether to split it. */
data class SegmentProbeResult(
    val statusCode: Int,
    val acceptRanges: String?,
    val contentRange: String?,
    val contentLength: Long?,
    val etag: String?,
    val lastModified: String?,
) {
    /** The whole file's size: Content-Range's total for a 206, Content-Length for a 200. */
    val totalBytes: Long?
        get() = when (statusCode) {
            206 -> ContentRange.parse(contentRange)?.total
            in 200..299 -> contentLength
            else -> null
        }?.takeIf { it > 0L }

    val validators: ResourceValidators
        get() = ResourceValidators(etag = etag, lastModified = lastModified, totalBytes = totalBytes)
}

/** Why a segment's response cannot be used as that segment's bytes. */
sealed interface SegmentResponseCheck {
    data object Ok : SegmentResponseCheck
    data class Mismatch(val reason: String) : SegmentResponseCheck
}

object SegmentedDownloadPlanner {
    const val SEGMENT_COUNT = 4

    /** Below this, a single connection finishes quickly enough that splitting is not worth it. */
    const val MIN_SEGMENTED_BYTES = 200L * 1000L * 1000L

    private val seedersRegex = Regex("""(?:👥|👤|🌱|\bseeders?\b:?)\s?\d""", RegexOption.IGNORE_CASE)

    /**
     * Fork (firefountain): a torrent that a debrid add-on relays on demand (Deepbrid's `stream_magnet`
     * links, sources listing seeders) serves each range only once the swarm delivers it. Measured:
     * two of four parts sat at 0 bytes, holding back the whole file. Such sources use one connection.
     */
    fun isRelayedTorrent(sourceUrl: String, streamTexts: List<String?>): Boolean =
        "stream_magnet" in sourceUrl.lowercase() ||
            streamTexts.any { it != null && seedersRegex.containsMatchIn(it) }

    /** Whether a source with this probe result should be fetched in [SEGMENT_COUNT] parts. */
    fun shouldSegment(probe: SegmentProbeResult): Boolean {
        val total = probe.totalBytes ?: return false
        if (total < MIN_SEGMENTED_BYTES) return false
        return RangeResumeValidator.supportsResume(probe.statusCode, probe.acceptRanges)
    }

    /**
     * Splits [totalBytes] into [count] contiguous spans that cover the file exactly; the last one
     * takes the remainder.
     */
    fun plan(totalBytes: Long, count: Int = SEGMENT_COUNT): List<ByteSpan> {
        require(totalBytes > 0L) { "totalBytes must be positive" }
        val parts = count.coerceIn(1, totalBytes.coerceAtMost(Int.MAX_VALUE.toLong()).toInt())
        val size = totalBytes / parts
        return List(parts) { index ->
            val start = index * size
            val end = if (index == parts - 1) totalBytes - 1 else start + size - 1
            ByteSpan(start, end)
        }
    }

    /**
     * Checks the response to a segment's `Range` request. Only a 206 for exactly the requested span
     * of a file of the expected size is usable: a 200 means the server sent the whole file (it
     * ignored the range, or If-Range found the file changed).
     */
    fun checkResponse(span: ByteSpan, statusCode: Int, contentRangeHeader: String?, expectedTotal: Long): SegmentResponseCheck {
        if (statusCode != 206) return SegmentResponseCheck.Mismatch("HTTP $statusCode instead of 206 for ${span.rangeHeader()}")
        val range = ContentRange.parse(contentRangeHeader)
            ?: return SegmentResponseCheck.Mismatch("206 without a valid Content-Range ($contentRangeHeader)")
        if (range.start != span.start || range.end != span.endInclusive) {
            return SegmentResponseCheck.Mismatch("server sent bytes ${range.start}-${range.end}, asked for ${span.start}-${span.endInclusive}")
        }
        if (range.total != null && range.total != expectedTotal) {
            return SegmentResponseCheck.Mismatch("file is now ${range.total} bytes, expected $expectedTotal")
        }
        return SegmentResponseCheck.Ok
    }

    /**
     * The finished parts in file order, or null when they do not cover `[0, totalBytes)` exactly
     * once (a part is missing, overlaps another or has the wrong length).
     */
    fun <T> assemblyOrder(parts: List<Pair<ByteSpan, T>>, partLength: (T) -> Long?, totalBytes: Long): List<T>? {
        val sorted = parts.sortedBy { it.first.start }
        var next = 0L
        for ((span, part) in sorted) {
            if (span.start != next) return null
            if (partLength(part) != span.length) return null
            next = span.endInclusive + 1
        }
        return if (next == totalBytes) sorted.map { it.second } else null
    }

    /** Bytes received so far: finished parts count in full, running ones by what they wrote. */
    fun aggregateProgress(spans: List<ByteSpan>, finished: Set<Int>, written: Map<Int, Long>): Long =
        spans.indices.sumOf { index ->
            if (index in finished) spans[index].length else (written[index] ?: 0L).coerceIn(0L, spans[index].length)
        }
}
