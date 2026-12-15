package com.nuvio.app.features.streams

import com.nuvio.app.features.debrid.DebridStreamFacts
import com.nuvio.app.features.debrid.DebridStreamMetadata
import com.nuvio.app.features.debrid.DebridStreamPreferences
import com.nuvio.app.features.debrid.DirectDebridPlaybackResolver
import com.nuvio.app.features.downloads.DownloadPreferredResolution
import com.nuvio.app.features.downloads.isSupportedDownloadUrl
import com.nuvio.app.features.downloads.isDownloadableDirectUrl

internal data class StreamSelectionResult(
    val stream: StreamItem,
    val facts: DebridStreamFacts,
    val sizeBytes: Long?,
    /** Fork (firefountain): a size limit was set and no source of known size fitted it. */
    val exceedsSizeLimit: Boolean = false,
)

/**
 * Picks the source to download for each episode of a batch download.
 *
 * Only download-capable streams are considered. Among them it prefers, in order:
 * 1. the smallest stream at or above the preferred resolution;
 * 2. otherwise the highest lower resolution, smallest first;
 * 3. otherwise, when no resolution is known, the smallest stream.
 * A known size beats an unknown one, and ties keep the input order.
 *
 * Fork (firefountain): with a size limit, the same rules run over the streams whose known size fits
 * it, so a small 720p is chosen over a 1 GB 1080p. When nothing fits, the smallest stream of known
 * size is taken and the result says so.
 *
 * Fork (firefountain): sources are also ranked by how reliably they deliver. A file the debrid
 * service already holds (a Usenet link, or one its availability check reports cached) comes first,
 * then torrents relayed on demand by seeder count. A torrent with almost no seeders is only used
 * when nothing else exists: the relay waits for the swarm, so such a download can sit for hours
 * without a byte. The size limit still comes first: a fitting healthy torrent beats an oversized
 * Usenet file.
 */
internal object StreamSourcePrefillSelector {

    private const val MIN_VALID_FILE_SIZE_BYTES = 10_000_000L
    private const val MAX_VALID_FILE_SIZE_BYTES = 250_000_000_000L

    private val smallestFirst = compareBy<Candidate> { it.size == null }
        .thenBy { it.size ?: Long.MAX_VALUE }
        .thenBy { it.index }

    /** Debrid links count as eligible because they are resolved when the download is queued. */
    fun selectForBatch(
        streams: List<StreamItem>,
        preferredResolution: DownloadPreferredResolution = DownloadPreferredResolution.DEFAULT,
        maxSizeBytes: Long? = null,
    ): StreamSelectionResult? {
        val candidates = streams
            .filter(::isDownloadCapable)
            .mapIndexed { index, stream ->
                Candidate(
                    index = index,
                    stream = stream,
                    facts = DebridStreamMetadata.facts(stream, DebridStreamPreferences()),
                    size = sizeBytes(stream),
                    reliability = reliability(stream),
                )
            }
        // Dead torrents only when nothing else can be downloaded.
        val usable = candidates.filter { it.reliability != SourceReliability.DeadTorrent }.ifEmpty { candidates }
        val tiers = SourceReliability.entries.map { tier -> usable.filter { it.reliability == tier } }

        val preferred = preferredResolution.resolution
        if (maxSizeBytes != null) {
            for (tier in tiers) {
                val fitting = tier.filter { it.size != null && it.size <= maxSizeBytes }
                pick(fitting, preferred)?.let { return it.toResult() }
            }
            // Over the limit anyway: the smallest file wins, reliability breaks ties.
            val smallestKnown = usable.filter { it.size != null }.minWithOrNull(
                compareBy<Candidate> { it.size }.thenBy { it.reliability }.thenBy { it.index },
            )
            if (smallestKnown != null) return smallestKnown.toResult(exceedsSizeLimit = true)
        }
        return tiers.firstNotNullOfOrNull { pick(it, preferred) }?.toResult()
    }

    /** How dependably a source delivers its bytes; declaration order is preference order. */
    internal enum class SourceReliability { Held, HealthyTorrent, WeakTorrent, DeadTorrent }

    private const val HEALTHY_SEEDERS = 10
    private const val WEAK_SEEDERS = 3

    internal fun reliability(stream: StreamItem): SourceReliability {
        val cacheState = stream.debridCacheStatus?.state
        if (cacheState == StreamDebridCacheState.CACHED) return SourceReliability.Held
        // Add-ons that list the swarm next to a debrid-cached link mark the link "[RD+]", "[AD+]"...
        val texts = listOfNotNull(stream.name, stream.title, stream.description)
        if (texts.any { cachedMarkerRegex.containsMatchIn(it) }) return SourceReliability.Held
        val seeders = seedersFromText(stream)
        val group = stream.behaviorHints.bingeGroup.orEmpty().lowercase()
        val url = stream.url.orEmpty().lowercase()
        val isRelayedTorrent = seeders != null ||
            cacheState == StreamDebridCacheState.NOT_CACHED ||
            "torrent" in group ||
            "stream_magnet" in url
        return when {
            !isRelayedTorrent -> SourceReliability.Held
            seeders == null -> SourceReliability.WeakTorrent
            seeders >= HEALTHY_SEEDERS -> SourceReliability.HealthyTorrent
            seeders >= WEAK_SEEDERS -> SourceReliability.WeakTorrent
            else -> SourceReliability.DeadTorrent
        }
    }

    private val cachedMarkerRegex = Regex("""\[[A-Z]{2,3}\+]""")

    // "👥 48", "👤 12", "🌱 7" or "Seeders: 30", as stream add-ons write them.
    private val seedersRegex = Regex("""(?:👥|👤|🌱|\bseeders?\b:?)\s?(\d{1,6})""", RegexOption.IGNORE_CASE)

    internal fun seedersFromText(stream: StreamItem): Int? {
        val text = listOfNotNull(stream.title, stream.description, stream.name).joinToString("\n")
        return seedersRegex.find(text)?.groupValues?.get(1)?.toIntOrNull()
    }

    private fun pick(candidates: List<Candidate>, preferred: Int): Candidate? =
        candidates.filter { it.resolution >= preferred }.minWithOrNull(smallestFirst)
            ?: candidates.filter { it.resolution in 1 until preferred }
                .minWithOrNull(compareByDescending<Candidate> { it.resolution }.then(smallestFirst))
            ?: candidates.minWithOrNull(smallestFirst)

    private fun Candidate.toResult(exceedsSizeLimit: Boolean = false) = StreamSelectionResult(
        stream = stream,
        facts = facts,
        sizeBytes = size,
        exceedsSizeLimit = exceedsSizeLimit,
    )

    private fun isDownloadCapable(stream: StreamItem): Boolean {
        return isDownloadableDirectUrl(stream.playableDirectUrl) ||
            DirectDebridPlaybackResolver.shouldResolveToPlayableStream(stream)
    }

    private data class Candidate(
        val index: Int,
        val stream: StreamItem,
        val facts: DebridStreamFacts,
        val size: Long?,
        val reliability: SourceReliability,
    ) {
        val resolution: Int get() = facts.resolution.value
    }

    private fun isPlausibleFileSize(size: Long): Boolean =
        size in MIN_VALID_FILE_SIZE_BYTES..MAX_VALID_FILE_SIZE_BYTES

    fun sizeBytes(stream: StreamItem): Long? =
        stream.clientResolve?.stream?.raw?.size?.takeIf(::isPlausibleFileSize)
            ?: stream.behaviorHints.videoSize?.takeIf(::isPlausibleFileSize)
            // Fork (firefountain): most add-ons only state the size in their text ("💾 1.2 GB"),
            // and debrid availability checks report the cached file's size.
            ?: stream.debridCacheStatus?.cachedSize?.takeIf(::isPlausibleFileSize)
            ?: sizeFromText(stream)?.takeIf(::isPlausibleFileSize)

    // A number and a byte unit as a whole word, so "5 Mbps" or "MB/s" rates are not read as sizes.
    private val sizeTextRegex = Regex(
        """(?<![\w.])(\d{1,4}(?:[.,]\d{1,3})?)\s?(TB|TiB|GB|GiB|MB|MiB)(?![\w/])""",
        RegexOption.IGNORE_CASE,
    )

    /** The first size written in the stream's texts; for a pack listing "1.2 GB / 30 GB" that is the file. */
    internal fun sizeFromText(stream: StreamItem): Long? {
        val text = listOfNotNull(stream.title, stream.description, stream.name).joinToString("\n")
        val match = sizeTextRegex.find(text) ?: return null
        val number = match.groupValues[1].replace(',', '.').toDoubleOrNull() ?: return null
        val multiplier = when (match.groupValues[2].lowercase()) {
            "tb" -> 1e12
            "tib" -> 1_099_511_627_776.0
            "gb" -> 1e9
            "gib" -> 1_073_741_824.0
            "mb" -> 1e6
            else -> 1_048_576.0
        }
        return (number * multiplier).toLong()
    }
}

fun StreamItem.isResolverDependent(): Boolean =
    isDirectDebridStream || needsLocalDebridResolve
