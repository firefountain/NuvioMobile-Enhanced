package com.nuvio.app.features.downloads

import com.nuvio.app.core.logging.InAppLogger
import com.nuvio.app.features.debrid.DirectDebridPlayableResult
import com.nuvio.app.features.debrid.DirectDebridPlaybackResolver
import com.nuvio.app.features.streams.StreamItem
import com.nuvio.app.features.streams.StreamSourceLoader
import com.nuvio.app.features.streams.StreamSourcePrefillSelector
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import nuvio.composeapp.generated.resources.Res
import nuvio.composeapp.generated.resources.downloads_fork_stalled_no_alternative
import nuvio.composeapp.generated.resources.downloads_fork_stalled_switching
import org.jetbrains.compose.resources.getString

/**
 * Fork (firefountain): moves a download that receives nothing to the episode's next-best source.
 *
 * Torrents relayed on demand by a debrid add-on (Deepbrid's `stream_magnet` links, for one) answer
 * only once the swarm delivers, so a source with one or two seeders can hold a download slot for
 * hours without a byte. Such a download is stopped, the episode's sources are loaded again and the
 * picker chooses among the ones not tried yet.
 */
internal object DownloadStallWatch {

    /** How long a transfer may run without any byte before it is given up on. */
    const val NO_FIRST_BYTE_LIMIT_MS = 4 * 60_000L

    /** How long a transfer that has received bytes may then receive none. */
    const val NO_PROGRESS_LIMIT_MS = 10 * 60_000L

    /** Source switches per download before it is left failed. */
    const val MAX_SWITCHES = 2

    private const val CHECK_INTERVAL_MS = 30_000L
    private const val SOURCE_LOAD_TIMEOUT_MS = 30_000L

    internal data class Mark(val startBytes: Long, val bytes: Long, val atMs: Long)

    private val marks = mutableMapOf<String, Mark>()
    private val triedSources = mutableMapOf<String, MutableSet<String>>()
    private val switchCounts = mutableMapOf<String, Int>()
    private var job: Job? = null

    /** Whether a transfer marked [mark] counts as stalled at [nowMs]. */
    internal fun isStalled(mark: Mark, nowMs: Long): Boolean {
        val idleMs = nowMs - mark.atMs
        return if (mark.bytes <= mark.startBytes) idleMs >= NO_FIRST_BYTE_LIMIT_MS else idleMs >= NO_PROGRESS_LIMIT_MS
    }

    fun started(downloadId: String, downloadedBytes: Long) {
        val bytes = downloadedBytes.coerceAtLeast(0L)
        marks[downloadId] = Mark(startBytes = bytes, bytes = bytes, atMs = DownloadsClock.nowEpochMs())
    }

    fun progressed(downloadId: String, downloadedBytes: Long) {
        val mark = marks[downloadId] ?: return
        if (downloadedBytes > mark.bytes) marks[downloadId] = mark.copy(bytes = downloadedBytes, atMs = DownloadsClock.nowEpochMs())
    }

    fun forget(downloadId: String) {
        marks.remove(downloadId)
    }

    fun start(scope: CoroutineScope) {
        if (job?.isActive == true) return
        job = scope.launch {
            var lastTickMs = DownloadsClock.nowEpochMs()
            while (true) {
                delay(CHECK_INTERVAL_MS)
                val now = DownloadsClock.nowEpochMs()
                // The app was suspended: its transfers may have run without reporting. Restart the clocks.
                if (now - lastTickMs > CHECK_INTERVAL_MS * 3) {
                    marks.keys.toList().forEach { id -> marks[id] = marks.getValue(id).copy(atMs = now) }
                }
                lastTickMs = now
                val stalled = marks.filter { (_, mark) -> isStalled(mark, now) }.keys.toList()
                stalled.forEach { id -> rescue(scope, id, now) }
            }
        }
    }

    private fun rescue(scope: CoroutineScope, downloadId: String, nowMs: Long) {
        val mark = marks.remove(downloadId) ?: return
        val minutes = ((nowMs - mark.atMs) / 60_000L).toInt().coerceAtLeast(1)
        val item = DownloadsRepository.uiState.value.items.firstOrNull { it.id == downloadId } ?: return
        if (item.status != DownloadStatus.Downloading || item.office != null || item.torrentSource != null) return

        val switches = switchCounts[item.logicalContentKey] ?: 0
        val tried = triedSources.getOrPut(item.logicalContentKey) { mutableSetOf() }
        item.sourceUrl.takeIf { it.isNotBlank() }?.let(tried::add)
        InAppLogger.warn("Downloads/Stall", "No data for $minutes min from ${item.title} ${item.videoId}; switch ${switches + 1}/$MAX_SWITCHES")

        if (switches >= MAX_SWITCHES) {
            scope.launch { DownloadsRepository.abandonStalledDownload(downloadId, getString(Res.string.downloads_fork_stalled_no_alternative, minutes)) }
            return
        }
        switchCounts[item.logicalContentKey] = switches + 1
        scope.launch {
            DownloadsRepository.abandonStalledDownload(downloadId, getString(Res.string.downloads_fork_stalled_switching, minutes))
            val replacement = withContext(Dispatchers.Default) { findReplacement(item, tried) }
            if (replacement == null) {
                DownloadsRepository.abandonStalledDownload(downloadId, getString(Res.string.downloads_fork_stalled_no_alternative, minutes))
                return@launch
            }
            replacement.url?.let(tried::add)
            val result = DownloadsRepository.enqueueFromStream(
                contentType = item.contentType,
                videoId = item.videoId,
                parentMetaId = item.parentMetaId,
                parentMetaType = item.parentMetaType,
                title = item.title,
                logo = item.logo,
                poster = item.poster,
                background = item.background,
                seasonNumber = item.seasonNumber,
                episodeNumber = item.episodeNumber,
                episodeTitle = item.episodeTitle,
                episodeThumbnail = item.episodeThumbnail,
                stream = replacement,
            )
            InAppLogger.info("Downloads/Stall", "Switched ${item.videoId} to another source: $result")
        }
    }

    private suspend fun findReplacement(item: DownloadItem, tried: Set<String>): StreamItem? {
        val streams = runCatching {
            StreamSourceLoader.loadStreams(
                type = item.parentMetaType.ifBlank { item.contentType },
                videoId = item.videoId,
                season = item.seasonNumber,
                episode = item.episodeNumber,
                embeddedStreams = emptyList(),
                timeoutMs = SOURCE_LOAD_TIMEOUT_MS,
            )
        }.getOrElse { return null }
        var remaining = streams.filterNot { stream -> stream.url != null && stream.url in tried }
        val preferredResolution = DownloadsSettingsRepository.preferredResolution.value
        val maxSizeBytes = DownloadsSettingsRepository.maxEpisodeSize.value.bytes
        // Try the picker's choices in turn until one resolves to a downloadable link.
        repeat(MAX_SWITCHES + 2) {
            val pick = StreamSourcePrefillSelector.selectForBatch(remaining, preferredResolution, maxSizeBytes)?.stream ?: return null
            remaining = remaining.filterNot { it === pick }
            val resolved = when {
                isDownloadableDirectUrl(pick.playableDirectUrl) -> pick
                DirectDebridPlaybackResolver.shouldResolveToPlayableStream(pick) ->
                    (DirectDebridPlaybackResolver.resolveToPlayableStream(pick, item.seasonNumber, item.episodeNumber) as? DirectDebridPlayableResult.Success)
                        ?.stream
                        ?.takeIf { isDownloadableDirectUrl(it.playableDirectUrl) && it.playableDirectUrl !in tried }
                else -> null
            }
            if (resolved != null) return resolved
        }
        return null
    }

    /** Clears every record; used on sign-out and profile switches. */
    fun reset() {
        marks.clear()
        triedSources.clear()
        switchCounts.clear()
    }
}
